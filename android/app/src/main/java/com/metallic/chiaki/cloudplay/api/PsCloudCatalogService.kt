// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.api

import android.util.Log
import com.metallic.chiaki.cloudplay.CloudLocale
import com.metallic.chiaki.cloudplay.PsnApiConstants
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/** Membership collected from Sony's overlapping lists. Matching both the edition key and the
 * stable PPSA/CUSA token avoids losing PS Plus membership when two lists use different SKUs. */
internal class ListMembership
{
	val editionKeys = HashSet<String>()
	val stableKeys = HashSet<String>()

	fun matches(editionKey: String, stableKey: String?): Boolean =
		(editionKey.isNotEmpty() && editionKey in editionKeys) ||
			(stableKey != null && stableKey in stableKeys)
}

data class Ps5CloudCatalogResult(
	val browseGames: List<CloudGame>,
	val plusLibrarySupplement: List<CloudGame>,
	val productIdAliases: Map<String, String> = emptyMap(),
	val catalogFetchWarning: String? = null,
)

private data class CloudLaunchIdentity(
	val catalogProductId: String,
	val entitlementId: String,
	val titleId: String,
)

private data class AuthoritativeCloudCatalog(
	val keys: Set<String>,
	val launchByStableKey: Map<String, CloudLaunchIdentity>,
	/** concept id -> the account's own edition, for games whose edition differs from the shown store's */
	val launchByConcept: Map<String, CloudLaunchIdentity> = emptyMap(),
)

/**
 * PsCloudCatalogService - PS5 cloud catalog fetching (imagic gameslist).
 * Fetches PS4/PS5 streaming games from multiple Sony imagic category lists.
 * Mirrors: gui/src/cloudcatalogbackend.cpp
 */
class PsCloudCatalogService(private val preferences: Preferences)
{
	companion object
	{
		private const val TAG = "PsCloudCatalogService"
		private const val ACCOUNT_BASE = "https://ca.account.sony.com/api"
		private const val IMAGIC_GAMESLIST_BASE = "https://www.playstation.com/bin/imagic/gameslist"
		private const val FREE_TO_PLAY_LIST = "free-to-play-list"
		private const val CLOUDGAME_API = "https://m.np.playstation.com/api/catalog/v2/products/cloudgame"
		// m.np, not ps5.np.playstation.net: that host presents Sony's private PS5 CA (SCEI DNAS Root 05), Android
		// rejected it every time, and the commerce/v1 fallback has no streamingSupported - so owned games outside the
		// public list (Astro Bot) were never added. Same API on the public host (as PsPlusClaim uses).
		private const val PS5_ENTITLEMENTS_API = "https://m.np.playstation.com/api/entitlement/v2/users/me/internal/entitlements"
		private const val PREMIUM_PLAN_ID = "SUB001-SUBC00001_00-CMS9ADD4PT9IXKZ6"

		// Lists fetched in parallel. all-ps5-list is processed first so its productId wins
		// when a game appears in both the subscription lists and the full streaming catalog.
		// Subscription-list SKUs (e.g. GHOSTDCPS5PSPLUS) differ from what Gaikai indexes;
		// the all-ps5-list SKU (e.g. GHOSTDIRECTORPS5) is the one Gaikai actually knows.
		private val IMAGIC_CATEGORY_LISTS = listOf(
			"all-ps5-list",
			"plus-games-list",
			"ubisoft-classics-list",
			"plus-classics-list",
			"plus-monthly-games-list",
			FREE_TO_PLAY_LIST,
		)
	}

	suspend fun fetchPs5CloudCatalog(locale: String): Ps5CloudCatalogResult = coroutineScope {
		Log.i(TAG, "=== Fetching PS5/PS4 Game Catalog (${IMAGIC_CATEGORY_LISTS.size} imagic lists) ===")
		Log.i(TAG, "  Locale: $locale")

		val byEditionKey = LinkedHashMap<String, JSONObject>()
		val plusSupplementByProductId = LinkedHashMap<String, JSONObject>()
		val productIdAliases = LinkedHashMap<String, String>()
		// PPSA/CUSA numbers present in all-ps5-list (any streamingSupported value).
		// Supplement entries are gated on this: a game only belongs in the supplement if Sony
		// considers it part of the PS5 cloud universe. Games found only in subscription lists
		// (e.g. PS Plus Monthly claims not in all-ps5-list) are excluded — they are not
		// streamable via PS Cloud even when the user has featureType=3.
		val allPs5ListStableKeys = mutableSetOf<String>()
		// Sony's authenticated cloudgame API is authoritative for actual blade
		// availability. Imagic remains useful for names/artwork but has stale or
		// incomplete streamingSupported flags (notably GTA V and Ghost of Tsushima).
		val authoritativeCloudCatalog = runCatching { fetchAuthoritativeCloudCatalog(locale) }
			.onFailure { Log.w(TAG, "cloudgame membership unavailable; using Imagic fallback", it) }
			.getOrDefault(AuthoritativeCloudCatalog(emptySet(), emptyMap()))
		val psCatalogMembers = ListMembership()
		val freeToPlayMembers = ListMembership()
		var totalGames = 0
		val failedLists = mutableListOf<String>()

		IMAGIC_CATEGORY_LISTS.map { categoryList ->
			async {
				try
				{
					categoryList to fetchImagicCategoryList(locale, categoryList)
				}
				catch (e: Exception)
				{
					Log.w(TAG, "Imagic list '$categoryList' failed: ${e.message}")
					categoryList to null
				}
			}
		}.awaitAll().forEach { (categoryList, jsonArray) ->
			if (jsonArray == null)
			{
				failedLists.add(categoryList)
				return@forEach
			}
			totalGames += mergeImagicCategoryIntoMap(
				categoryList, jsonArray, byEditionKey, plusSupplementByProductId,
				productIdAliases, allPs5ListStableKeys, psCatalogMembers, freeToPlayMembers,
				authoritativeCloudCatalog
			)
		}

		if (failedLists.size == IMAGIC_CATEGORY_LISTS.size)
			throw Exception("All imagic category lists failed to load")

		flagListMembership(byEditionKey.values, psCatalogMembers, freeToPlayMembers)
		val browseGames = byEditionKey.values.mapNotNull { jsonToCloudGame(it) }
		val plusLibrarySupplement = plusSupplementByProductId.values.mapNotNull { jsonToCloudGame(it) }

		val catalogFetchWarning = if (failedLists.isEmpty()) null
			else "Some catalog lists failed (${failedLists.joinToString()}). Catalog may be incomplete."

		Log.i(TAG, "  Imagic rows scanned: $totalGames")
		Log.i(TAG, "  Streaming games (deduped by edition key): ${browseGames.size}")
		Log.i(TAG, "  Plus library supplement (streamingSupported=false): ${plusLibrarySupplement.size}")
		Log.i(TAG, "  Product ID aliases (same edition): ${productIdAliases.size}")
		if (catalogFetchWarning != null)
			Log.w(TAG, "  $catalogFetchWarning")

		Ps5CloudCatalogResult(browseGames, plusLibrarySupplement, productIdAliases, catalogFetchWarning)
	}

	/** The PS5 cloud games of one country's store, every page of it (the first 1000 products were all that was read). */
	private fun fetchCloudgameProducts(token: String, country: String, language: String): List<JSONObject>
	{
		val out = mutableListOf<JSONObject>()
		var offset = 0
		repeat(10)
		{
			val url = "$CLOUDGAME_API?country=$country&language=$language&age=99&limit=1000&offset=$offset" +
				"&benefitPlanIds=$PREMIUM_PLAN_ID&storeFront=PS5&homeshare=false&allowCronosHomeshare=false"
			val response = HttpClient.get(url, mapOf(
				"Authorization" to "Bearer $token",
				"Accept" to "application/json"
			))
			if (response.statusCode != 200)
			{
				if (out.isNotEmpty()) { Log.w(TAG, "cloudgame page at $offset: HTTP ${response.statusCode}"); return out }
				throw Exception("cloudgame HTTP ${response.statusCode}")
			}
			val json = JSONObject(response.body)
			val products = json.optJSONArray("productInfo") ?: return out
			for (i in 0 until products.length()) products.optJSONObject(i)?.let(out::add)
			val next = json.optInt("nextOffset", 0)
			if (products.length() == 0 || next <= offset) return out
			offset = next
		}
		return out
	}

	/** The account's own editions by concept id, for a store other than the shown one. Only concepts with a single cloud
	 *  edition there: several (TimeSplitters 1, 2, 3) can't be told apart. */
	private suspend fun homeEditions(home: Pair<String, String>, launch: Map<String, CloudLaunchIdentity>): Map<String, CloudLaunchIdentity>
	{
		val lists = fetchImagicCategoryList("${home.second}-${home.first.lowercase()}", "all-ps5-list")
		val byConcept = HashMap<String, MutableSet<CloudLaunchIdentity>>()
		for (i in 0 until lists.length())
		{
			val games = lists.optJSONObject(i)?.optJSONArray("games") ?: continue
			for (j in 0 until games.length())
			{
				val game = games.optJSONObject(j) ?: continue
				val identity = stableKeyOf(game.optString("productId", ""))?.let(launch::get) ?: continue
				val concept = game.optString("conceptId", "").takeIf { it.isNotBlank() && it != "null" } ?: continue
				byConcept.getOrPut(concept) { HashSet() }.add(identity)
			}
		}
		return byConcept.filterValues { it.size == 1 }.mapValues { it.value.first() }
	}

	private suspend fun fetchAuthoritativeCloudCatalog(locale: String): AuthoritativeCloudCatalog
	{
		val token = PsnTrophyTokenManager(preferences).getValidToken()
			?: throw Exception("No mobile PSN token")
		// the account's own country, like the PS5; a country without PS5 cloud streaming answers an empty list: the shown
		// store's then, as before
		val shown = CloudLocale.parseStorePath(locale)
		val home = CloudLocale.homeStore(preferences.accountCountry())
		var store = home
		var products = runCatching { fetchCloudgameProducts(token, home.first, home.second) }
			.onFailure { Log.w(TAG, "cloudgame of ${home.first}: ${it.message}") }.getOrDefault(emptyList())
		if (products.isEmpty() && shown != home)
		{
			store = shown
			products = fetchCloudgameProducts(token, shown.first, shown.second)
		}
		if (products.isEmpty()) throw Exception("cloudgame list is empty")

		val keys = linkedSetOf<String>()
		val launchByStableKey = linkedMapOf<String, CloudLaunchIdentity>()
		for (product in products)
		{
			val catalogProductId = product.optString("productId", "")
			if (catalogProductId.contains("PPSA01721") || catalogProductId.contains("PPSA05031") ||
				catalogProductId.contains("PPSA03208"))
				Log.i(TAG, "Cloud launch candidates: $product")
			stableKeyOf(catalogProductId)?.let(keys::add)
			val titles = product.optJSONArray("titles") ?: continue
			for (j in 0 until titles.length())
			{
				val title = titles.optJSONObject(j) ?: continue
				val titleId = title.optString("titleId", "")
				val entitlementId = title.optString("entitlementId", "")
				val identity = CloudLaunchIdentity(catalogProductId, entitlementId, titleId)
				stableKeyOf(titleId)?.let { key ->
					keys.add(key)
					launchByStableKey[key] = identity
				}
				stableKeyOf(entitlementId)?.let { key ->
					keys.add(key)
					launchByStableKey.putIfAbsent(key, identity)
				}
			}
		}
		val byConcept = if (store.first == shown.first) emptyMap()
			else runCatching { homeEditions(store, launchByStableKey) }
				.onFailure { Log.w(TAG, "editions of ${store.first}: ${it.message}") }.getOrDefault(emptyMap())
		Log.i(TAG, "Authoritative cloudgame membership (${store.first}/${store.second}): ${products.size} products, ${keys.size} title IDs, " +
			"${launchByStableKey.size} launch identities, ${byConcept.size} own editions")
		return AuthoritativeCloudCatalog(keys, launchByStableKey, byConcept)
	}

	private suspend fun fetchImagicCategoryList(locale: String, categoryList: String): JSONArray
	{
		val url = "$IMAGIC_GAMESLIST_BASE?locale=$locale&categoryList=$categoryList"
		val response = HttpClient.get(
			url = url,
			headers = mapOf(
				"Content-Type" to "application/json",
				"Accept" to "application/json",
				"User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
			)
		)

		if (response.statusCode != 200)
		{
			Log.e(TAG, "Imagic list '$categoryList' error: ${response.statusCode}")
			throw Exception("Failed to fetch imagic list $categoryList: HTTP ${response.statusCode}")
		}

		return JSONArray(response.body)
	}

	private fun mergeImagicCategoryIntoMap(
		categoryList: String,
		jsonArray: JSONArray,
		byEditionKey: LinkedHashMap<String, JSONObject>,
		plusSupplementByProductId: LinkedHashMap<String, JSONObject>,
		productIdAliases: LinkedHashMap<String, String>,
		allPs5ListStableKeys: MutableSet<String>,
		psCatalogMembers: ListMembership,
		freeToPlayMembers: ListMembership,
		authoritativeCloudCatalog: AuthoritativeCloudCatalog,
	): Int
	{
		val plusCatalog = isPlusCatalogList(categoryList)
		val isPs5List = categoryList == "all-ps5-list"
		var rows = 0
		for (i in 0 until jsonArray.length())
		{
			val games = jsonArray.getJSONObject(i).optJSONArray("games") ?: continue
			rows += games.length()
			for (j in 0 until games.length())
			{
				val gameObj = games.getJSONObject(j)
				// Accept PS4 and PS5 — the old PS5-only gate dropped PS4-only PS Plus titles
				if (!isCloudDeviceGame(gameObj))
					continue

				// The authenticated cloudgame title entry is the launch authority. Imagic's
				// productId is a store edition and may be rejected by /allocate.
				(stableKeyOf(gameObj.optString("productId", ""))?.let(authoritativeCloudCatalog.launchByStableKey::get)
					?: authoritativeCloudCatalog.launchByConcept[gameObj.optString("conceptId", "")])
					?.let { launch ->
						gameObj.put("cloudCatalogProductId", launch.catalogProductId)
						gameObj.put("cloudEntitlementId", launch.entitlementId)
						gameObj.put("cloudTitleId", launch.titleId)
					}

				if (plusCatalog) recordMembership(psCatalogMembers, gameObj)
				if (categoryList == FREE_TO_PLAY_LIST) recordMembership(freeToPlayMembers, gameObj)

				// Track every PPSA/CUSA stable key present in all-ps5-list (regardless of
				// streamingSupported) so supplement entries can be gated on presence in this list.
				if (isPs5List)
				{
					val pid = gameObj.optString("productId", "")
					val sk = Regex("(?:PPSA|CUSA)\\d+").find(pid)?.value
					if (sk != null) allPs5ListStableKeys.add(sk)
				}

				// Subscription titles with streamingSupported=false → library supplement only,
				// but only if the game also appears in all-ps5-list. Games found exclusively in
				// subscription lists (e.g. CoD MW3 only in plus-monthly-games-list) are not
				// streamable via PS Cloud and must not supplement the library.
				if (plusCatalog && !gameObj.optBoolean("streamingSupported", false))
				{
					val productId = gameObj.optString("productId", "")
					if (productId.isNotEmpty())
					{
						val stableKey = Regex("(?:PPSA|CUSA)\\d+").find(productId)?.value
						if (stableKey != null &&
							(stableKey in authoritativeCloudCatalog.keys || stableKey in allPs5ListStableKeys))
						{
							gameObj.put("plusCatalog", true)
							plusSupplementByProductId.putIfAbsent(productId, gameObj)
						}
					}
					continue
				}

				if (!isCloudStreamingGame(gameObj))
					continue

				val key = editionKey(gameObj)
				val productId = gameObj.optString("productId", "")
				if (key.isEmpty() || productId.isEmpty())
					continue

				if (byEditionKey.containsKey(key))
				{
					val existing = byEditionKey[key]
					val canonicalProductId = existing?.optString("productId", "") ?: ""
					if (canonicalProductId.isNotEmpty() && productId != canonicalProductId
						&& !productIdAliases.containsKey(productId))
					{
						productIdAliases[productId] = canonicalProductId
					}
					if (plusCatalog && existing != null && !existing.optBoolean("plusCatalog", false))
						existing.put("plusCatalog", true)
					continue
				}

				gameObj.put("plusCatalog", plusCatalog)
				byEditionKey[key] = gameObj
			}
		}
		return rows
	}

	private fun stableKeyOf(productId: String): String? =
		Regex("(?:PPSA|CUSA)\\d+").find(productId)?.value

	private fun recordMembership(members: ListMembership, gameObj: JSONObject)
	{
		val key = editionKey(gameObj)
		if (key.isNotEmpty()) members.editionKeys.add(key)
		stableKeyOf(gameObj.optString("productId", ""))?.let { members.stableKeys.add(it) }
	}

	internal fun flagListMembership(
		browse: Collection<JSONObject>,
		psCatalogMembers: ListMembership,
		freeToPlayMembers: ListMembership
	)
	{
		for (gameObj in browse)
		{
			val key = editionKey(gameObj)
			val stable = stableKeyOf(gameObj.optString("productId", ""))
			if (psCatalogMembers.matches(key, stable)) gameObj.put("psCatalog", true)
			if (freeToPlayMembers.matches(key, stable)) gameObj.put("freeToPlay", true)
		}
	}

	// Subscription catalog lists — NOT the full streamable universe (all-ps5-list is)
	private fun isPlusCatalogList(categoryList: String): Boolean =
		categoryList == "plus-games-list" || categoryList == "plus-classics-list" ||
			categoryList == "ubisoft-classics-list" || categoryList == "plus-monthly-games-list"

	private fun isCloudDeviceGame(gameObj: JSONObject): Boolean
	{
		val devices = gameObj.optJSONArray("device") ?: return false
		for (i in 0 until devices.length())
		{
			val d = devices.optString(i)
			if (d == "PS5" || d == "PS4") return true
		}
		return false
	}

	private fun isCloudStreamingGame(gameObj: JSONObject): Boolean
	{
		if (!gameObj.optBoolean("streamingSupported", false)) return false
		return isCloudDeviceGame(gameObj)
	}

	private fun conceptKey(gameObj: JSONObject): String
	{
		if (gameObj.has("conceptId") && !gameObj.isNull("conceptId"))
		{
			when (val raw = gameObj.get("conceptId"))
			{
				is Number -> return raw.toLong().toString()
				is String -> if (raw.isNotEmpty()) return raw
			}
		}
		return gameObj.optString("productId", "")
	}

	private fun platformTokenFromProductId(productId: String): String = when
	{
		productId.contains("PPSA") -> "ps5"
		productId.contains("CUSA") -> "ps4"
		else -> ""
	}

	private fun normalizeGameName(name: String): String =
		name.lowercase().filter { it.isLetterOrDigit() }

	// One entry per game per platform. Title is included so distinct games that share a Sony
	// conceptId (e.g. TimeSplitters 1, 2, Future Perfect) each get their own catalog slot,
	// while duplicate SKUs of the same game (same name) still deduplicate correctly.
	private fun editionKey(gameObj: JSONObject): String
	{
		val c = conceptKey(gameObj)
		if (c.isEmpty()) return ""
		val platform = platformTokenFromProductId(gameObj.optString("productId", ""))
		val title = normalizeGameName(gameObj.optString("name", ""))
		return "$c|$platform|$title"
	}

	private fun jsonToCloudGame(gameObj: JSONObject): CloudGame?
	{
		val productId = gameObj.optString("productId", "")
		if (productId.isEmpty()) return null

		val gameName = gameObj.optString("name", "Unknown")
		var conceptUrl = gameObj.optString("conceptUrl", "")
		if (conceptUrl.isEmpty()) conceptUrl = gameObj.optString("concept_url", "")
		if (conceptUrl.isEmpty()) conceptUrl = gameObj.optString("url", "")
		if (conceptUrl.isEmpty()) conceptUrl = gameObj.optString("storeUrl", "")
		if (conceptUrl.isEmpty()) conceptUrl = gameObj.optString("psStoreUrl", "")
		if (conceptUrl.isEmpty()) conceptUrl = gameObj.optString("concept", "")
		if (conceptUrl.isEmpty())
		{
			val links = gameObj.optJSONObject("links")
			if (links != null)
			{
				conceptUrl = links.optString("conceptUrl", "")
					.ifEmpty { links.optString("concept_url", "") }
					.ifEmpty { links.optString("url", "") }
			}
		}
		if (conceptUrl.isEmpty())
		{
			val concept = gameObj.optJSONObject("concept")
			if (concept != null)
			{
				conceptUrl = concept.optString("url", "")
					.ifEmpty { concept.optString("href", "") }
			}
		}

		val imageUrl = gameObj.optString("imageUrl", "")
		val (coverUrl, landscapeUrl) = if (imageUrl.isNotEmpty())
			Pair(imageUrl, imageUrl)
		else
			extractImageUrls(gameObj)

		fun https(url: String) = if (url.startsWith("http://")) url.replace("http://", "https://") else url
		fun strings(name: String): List<String> = gameObj.optJSONArray(name)?.let { array ->
			List(array.length()) { index -> array.optString(index) }.filter { it.isNotBlank() }
		}.orEmpty()

		return CloudGame(
			productId = productId,
			name = gameName,
			imageUrl = https(coverUrl),
			landscapeImageUrl = https(landscapeUrl),
			platform = platformTokenFromProductId(productId).ifEmpty { "ps5" },
			serviceType = "pscloud",
			conceptUrl = conceptUrl,
			conceptId = conceptKey(gameObj),
			isOwned = false,
			entitlementId = gameObj.optString("cloudEntitlementId", ""),
			storeProductId = gameObj.optString("cloudCatalogProductId", ""),
			plusCatalog = gameObj.optBoolean("plusCatalog", false),
			psCatalog = gameObj.optBoolean("psCatalog", false),
			freeToPlay = gameObj.optBoolean("freeToPlay", false),
			genres = strings("genre"),
			devices = strings("device")
		)
	}

	/**
	 * Fetch owned PS5 games for a user (library view), built directly from their entitlements —
	 * no public catalog cross-reference is needed for a game to show up correctly or stream, so
	 * there's nothing to hardcode per title. The public catalog is still fetched afterwards on a
	 * best-effort basis to upgrade box art and set the initial streamability badge (entitlements
	 * only carry a square icon and no streamability signal at all); if that fetch fails or a title
	 * has no catalog match, the entitlement icon is used as-is and the badge stays UNKNOWN.
	 *
	 * @param confirmedStreamableOverrides Real launch-attempt outcomes (productId -> streamable),
	 * which always win over the catalog-derived guess — see [PsCloudOwnership.applyStreamabilityHints].
	 */
	suspend fun fetchOwnedPs5Games(
		npssoToken: String,
		locale: String,
		confirmedStreamableOverrides: Map<String, Boolean> = emptyMap()
	): List<CloudGame>
	{
		if (npssoToken.isEmpty())
			throw Exception("NPSSO token is required for cloud play.")

		Log.i(TAG, "=== Fetching Owned PS5 Games ===")

		val rawEntitlements = fetchCurrentPs5Entitlements(npssoToken)
		val filtered = PsCloudOwnership.filterOwnedPs5Games(rawEntitlements)
		Log.i(TAG, "  Raw entitlements: ${rawEntitlements.size}, after feature_type filter: ${filtered.size}")

		val ownedGames = PsCloudOwnership.buildOwnedGamesFromEntitlements(filtered)

		val enrichedGames = try
		{
			val catalog = fetchPs5CloudCatalog(locale)
			val withArt = PsCloudOwnership.enrichWithCatalogArt(ownedGames, catalog.browseGames, catalog.plusLibrarySupplement)
			PsCloudOwnership.applyStreamabilityHints(withArt, catalog.browseGames, confirmedStreamableOverrides)
				.filter { it.streamableStatus == com.metallic.chiaki.cloudplay.model.StreamableStatus.STREAMABLE }
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Failed to enrich owned games with catalog data; using entitlement icons and unknown streamability", e)
			// Without Sony's streaming catalog, only retain titles proven by an earlier
			// successful launch. An arbitrary owned entitlement can be a PSVR2-only game.
			PsCloudOwnership.applyStreamabilityHints(ownedGames, emptyList(), confirmedStreamableOverrides)
				.filter { it.streamableStatus == com.metallic.chiaki.cloudplay.model.StreamableStatus.STREAMABLE }
		}

		Log.i(TAG, "  Owned streamable games: ${enrichedGames.size}")
		return enrichedGames
	}

	/**
	 * Cross-reference public catalog with owned entitlements to mark ownership status.
	 * Used for the "all games" view (shows everything, marks which are owned).
	 */
	suspend fun crossReferenceOwnedGamesForCatalog(
		npssoToken: String,
		locale: String,
		publicCatalog: List<CloudGame>,
		/** Called when the entitlements couldn't be read (the result then says "nothing owned", which isn't true). */
		onOwnershipFailed: () -> Unit = {},
		/** Called when only the commerce/v1 fallback answered: no streamingSupported, so owned games outside the public
		 *  list are missing - usable now, not worth caching for a day. */
		onOwnershipPartial: () -> Unit = {}
	): List<CloudGame>
	{
		if (npssoToken.isEmpty()) return publicCatalog.map { it.copy(isOwned = false) }

		try
		{
			val rawEntitlements = fetchCurrentPs5Entitlements(npssoToken)
			if (rawEntitlements.none { it.streamingSupported != null }) onOwnershipPartial()
			val filtered = PsCloudOwnership.filterOwnedPs5Games(rawEntitlements)

			val componentIds = mutableMapOf<String, MutableList<String>>()
			for (ent in rawEntitlements)
				if (ent.productId.isNotEmpty() && ent.id.isNotEmpty())
					componentIds.getOrPut(ent.productId) { mutableListOf() }.add(ent.id)

			val ownedGames = PsCloudOwnership.crossReferenceOwnedGames(
				filtered, publicCatalog, emptyList(), emptyMap(), componentIds
			)

			val catalogMerged = PsCloudOwnership.mergeOwnedIntoBrowseCatalog(
				publicCatalog, ownedGames, addUnmatched = false
			)
			// Owned games missing from the public list (ASTRO BOT, PPSA21567: "crossRef miss") are still added when
			// Sony's own entitlement says streamingSupported - the PS Portal's rule. Only those: PSVR2-only and
			// other non-streamable products don't carry the flag, so they stay out.
			val ownedNames = catalogMerged.filter { it.isOwned }.map { it.name.lowercase().filter(Char::isLetterOrDigit) }.toSet()
			val ownedIds = catalogMerged.filter { it.isOwned }.map { it.productId }.toSet()
			val streamableOutsideCatalog = PsCloudOwnership.buildOwnedGamesFromEntitlements(filtered).filter {
				it.streamableStatus == com.metallic.chiaki.cloudplay.model.StreamableStatus.STREAMABLE &&
					it.productId !in ownedIds && it.name.lowercase().filter(Char::isLetterOrDigit) !in ownedNames
			}
			if (streamableOutsideCatalog.isNotEmpty())
				Log.i(TAG, "  Owned, streamable, not in the public list: ${streamableOutsideCatalog.joinToString { it.name }}")
			val merged = catalogMerged + streamableOutsideCatalog
			// The public streaming catalog is the authority for this screen. Entitlements absent from it
			// include PSVR2-only and other non-streamable products, so never append them speculatively.
			Log.i(TAG, "  Owned PS5 cloud games: ${merged.count { it.isOwned }}")
			// PS Plus claims that are inactive (subscription lapsed): matched the same way, but only flagged
			// plusLocked — isOwned stays false so nothing tries to stream them.
			val lockedIds = runCatching {
				val locked = PsCloudOwnership.filterLockedPlusClaims(rawEntitlements)
				if (locked.isEmpty()) emptySet()
				else PsCloudOwnership.crossReferenceOwnedGames(locked, publicCatalog, emptyList(), emptyMap(), componentIds)
					.map { it.productId }.toSet()
			}.getOrDefault(emptySet())
			Log.i(TAG, "  Locked PS Plus claims matched: ${lockedIds.size}")
			// Not for a game the subscription catalog streams anyway (PS Plus Premium catalog, free-to-play): an old,
			// lapsed claim of it doesn't stop that, and flagging it blocked WALL-E with "PS Plus required". As
			// libchiaki-core does it, an inactive entitlement only means "not owned" (OwnedRecord: NotAGame::inactive).
			return if (lockedIds.isEmpty()) merged
				else merged.map {
					if (!it.isOwned && !it.plusCatalog && !it.psCatalog && !it.freeToPlay && it.productId in lockedIds)
						it.copy(plusLocked = true) else it
				}
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Failed to cross-reference ownership, returning games as not owned", e)
			onOwnershipFailed()
			return publicCatalog.map { it.copy(isOwned = false) }
		}
	}

	private suspend fun fetchOwnedGamesOAuthToken(npssoToken: String): String
	{
		Log.i(TAG, "=== Fetching OAuth token for owned games ===")

		val scope = "kamaji:get_internal_entitlements user:account.attributes.validate"
		val redirectUri = PsnApiConstants.REDIRECT_URI

		val url = java.net.URL("$ACCOUNT_BASE/v1/oauth/authorize")
		val query = "response_type=token&scope=${java.net.URLEncoder.encode(scope, "UTF-8")}&client_id=dc523cc2-b51b-4190-bff0-3397c06871b3&redirect_uri=${java.net.URLEncoder.encode(redirectUri, "UTF-8")}&service_entity=urn:service-entity:psn&prompt=none"
		val fullUrl = "$url?$query"

		val response = HttpClient.get(
			url = fullUrl,
			headers = mapOf(
				"Cookie" to "npsso=$npssoToken",
				"User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
			),
			followRedirects = false
		)

		if (response.statusCode != 302)
		{
			Log.e(TAG, "OAuth token fetch failed: ${response.statusCode}")
			throw Exception("Failed to fetch OAuth token: HTTP ${response.statusCode}")
		}

		val location = response.headers["Location"]?.firstOrNull()
			?: response.headers["location"]?.firstOrNull()
			?: ""

		if (location.isEmpty())
			throw Exception("No Location header in OAuth redirect")

		val tokenPattern = Regex("[#&]access_token=([^&]+)")
		val match = tokenPattern.find(location)
			?: throw Exception("Failed to extract OAuth token from response")

		val token = match.groupValues[1]
		Log.i(TAG, "✓ OAuth token obtained (${token.length} chars)")
		return token
	}

	private suspend fun fetchCurrentPs5Entitlements(npssoToken: String): List<PsCloudOwnership.Entitlement>
	{
		return try
		{
			fetchPs5EntitlementsPaginated()
		}
		catch (e: Exception)
		{
			Log.w(TAG, "PS5 entitlement/v2 unavailable; falling back to commerce/v1", e)
			val oauthToken = fetchOwnedGamesOAuthToken(npssoToken)
			kotlinx.coroutines.delay(PsCloudOwnership.PAGE_COOLDOWN_MS)
			fetchEntitlementsPaginated(oauthToken)
		}
	}

	/** Your active PS4 licences: only how each game was got (bought, PS Plus), Sony doesn't say here what streams. */
	suspend fun fetchPs4Licenses(): PsCloudOwnership.Ps4Licenses =
		PsCloudOwnership.ps4Licenses(fetchPs5EntitlementsPaginated("PS4GD"))

	private suspend fun fetchPs5EntitlementsPaginated(packageType: String = "PSGD"): List<PsCloudOwnership.Entitlement>
	{
		val token = PsnTrophyTokenManager(preferences).getValidToken()
			?: throw Exception("No mobile PSN bearer token")
		val all = mutableListOf<PsCloudOwnership.Entitlement>()
		val limit = 100
		var offset = 0
		val fields = java.net.URLEncoder.encode(
			"gameMeta,titleMeta,conceptMeta,streamingSupported,rewardMeta,rewardMeta.rewardMembershipType,isPlayTimeFullyConsumed",
			"UTF-8"
		)
		while (true)
		{
			val url = "$PS5_ENTITLEMENTS_API?isActive=true&gameMetaPackageType=$packageType&limit=$limit&offset=$offset&fields=$fields"
			val response = HttpClient.get(url, mapOf(
				"Authorization" to "Bearer $token",
				"Accept" to "application/json"
			))
			if (response.statusCode != 200)
				throw Exception("PS5 entitlements HTTP ${response.statusCode}")

			val rows = JSONObject(response.body).optJSONArray("entitlements") ?: JSONArray()
			for (i in 0 until rows.length())
				PsCloudOwnership.parsePs5Entitlement(rows.getJSONObject(i))?.let(all::add)
			if (rows.length() < limit) break
			offset += rows.length()
			kotlinx.coroutines.delay(PsCloudOwnership.PAGE_COOLDOWN_MS)
		}
		Log.i(TAG, "PS5 entitlement/v2 count ($packageType): ${all.size}, from PS Plus: ${all.count { it.membership == "PS_PLUS" }}")
		return all
	}

	private suspend fun fetchEntitlementsPaginated(oauthToken: String): List<PsCloudOwnership.Entitlement>
	{
		Log.i(TAG, "=== Fetching entitlements (paginated) ===")

		val all = mutableListOf<PsCloudOwnership.Entitlement>()
		var start = 0

		while (true)
		{
			val url = "https://commerce.api.np.km.playstation.net/commerce/api/v1/users/me/internal_entitlements?fields=game_meta&entitlement_type=5&start=$start&size=${PsCloudOwnership.PAGE_SIZE}"

			val response = HttpClient.get(
				url = url,
				headers = mapOf(
					"Authorization" to "Bearer $oauthToken",
					"Accept" to "application/json"
				)
			)

			if (response.statusCode != 200)
			{
				Log.e(TAG, "Entitlements fetch failed: ${response.statusCode}")
				throw Exception("Failed to fetch entitlements: HTTP ${response.statusCode}")
			}

			val jsonObj = JSONObject(response.body)
			val entitlementsArray = jsonObj.optJSONArray("entitlements") ?: JSONArray()
			val pageSize = entitlementsArray.length()

			for (i in 0 until pageSize)
			{
				PsCloudOwnership.parseEntitlement(entitlementsArray.getJSONObject(i))?.let { all.add(it) }
			}

			if (pageSize < PsCloudOwnership.PAGE_SIZE) break
			start += pageSize
			kotlinx.coroutines.delay(PsCloudOwnership.PAGE_COOLDOWN_MS)
		}

		Log.i(TAG, "  Entitlements count: ${all.size}")
		return all
	}

	private fun extractImageUrls(gameObj: JSONObject): Pair<String, String>
	{
		val imagesArray = gameObj.optJSONArray("images") ?: return Pair("", "")

		var coverUrl = ""
		var landscapeUrl = ""

		for (i in 0 until imagesArray.length())
		{
			val image = imagesArray.getJSONObject(i)
			val type = image.optInt("type", -1)
			val url = image.optString("url", "")

			if (url.isEmpty()) continue

			when (type)
			{
				10 -> if (coverUrl.isEmpty()) coverUrl = url
				12 -> if (landscapeUrl.isEmpty()) landscapeUrl = url
				13 -> if (landscapeUrl.isEmpty()) landscapeUrl = url
			}
		}

		if (landscapeUrl.isEmpty() && coverUrl.isNotEmpty()) landscapeUrl = coverUrl
		if (coverUrl.isEmpty() && landscapeUrl.isNotEmpty()) coverUrl = landscapeUrl

		return Pair(coverUrl, landscapeUrl)
	}
}
