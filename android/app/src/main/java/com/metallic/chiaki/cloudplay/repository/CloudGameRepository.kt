// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.repository

import android.content.Context
import android.util.Log
import com.metallic.chiaki.cloudplay.api.PsCloudCatalogService
import com.metallic.chiaki.cloudplay.api.PsCloudOwnership
import com.metallic.chiaki.cloudplay.api.PsnCatalogService
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.cloudplay.model.GameLicense
import com.metallic.chiaki.cloudplay.model.PsnResult
import com.metallic.chiaki.cloudplay.model.StreamableStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class CloudGameRepository(
	private val context: Context,
	private val preferences: com.metallic.chiaki.common.Preferences
)
{
	companion object
	{
		private const val TAG = "CloudGameRepository"
		private const val CACHE_DIR = "cloud_catalog_cache"
		private const val PSNOW_CACHE_FILE = "psnow_catalog.json"
		// v2 invalidates snapshots produced before list-membership and streamability were
		// persisted. Keeping the old filename made APK upgrades reuse the broken catalog
		// for 24 hours, hiding valid Plus titles and retaining entitlement-only VR games.
		private const val PSCLOUD_CACHE_FILE = "pscloud_catalog_v7.json"   // v7: v6 lists were cached while the entitlement host failed (no Astro Bot)
		private const val PS4_LICENSES_FILE = "ps4_licenses.json"
		private const val CACHE_DURATION_MS = 24 * 60 * 60 * 1000L // 24 hours

		fun invalidateCatalogCache(context: Context, reason: String = "")
		{
			try
			{
				val dirs = listOf(File(context.cacheDir, CACHE_DIR), File(context.filesDir, CACHE_DIR))
				// Delete only the cached files, not the directory itself — a repository instance's
				// `cacheDir` property creates the directory once (lazily) and never recreates it, so
				// removing the directory entry here would leave every later write failing silently
				// with ENOENT for the rest of that instance's lifetime.
				// the PS4 (PS Now) list stays: its store is GB / US by the account, not the Region setting, and with
				// PS Now's sign-in gone it takes the long public walk to build again (a Region change left 5 games)
				val keep = if (reason == "locale change") setOf(PSNOW_CACHE_FILE) else emptySet()
				dirs.forEach { dir -> dir.listFiles()?.forEach { if (it.name !in keep) it.delete() } }
				Log.i(TAG, "Catalog cache invalidated" + if (reason.isNotEmpty()) " ($reason)" else "")
			}
			catch (e: Exception)
			{
				Log.w(TAG, "Error invalidating catalog cache", e)
			}
		}
	}

	/** The profile this instance was made for: its lists aren't saved once another is active (a list still loading when the
	 *  profile was switched was written into the emptied folder, and the new profile showed it). */
	private val epoch = com.metallic.chiaki.cloudpadui.data.Accounts.epoch

	private val psnowCatalogService = PsnCatalogService(preferences)
	private val pscloudCatalogService = PsCloudCatalogService(preferences)
	private val cacheDir: File by lazy {
		File(context.filesDir, CACHE_DIR).apply {
			if (!exists()) mkdirs()
			// Preserve catalogs written by older builds, then keep future snapshots
			// outside Android's disposable cache directory.
			val legacy = File(context.cacheDir, CACHE_DIR)
			legacy.listFiles()?.forEach { old ->
				val target = File(this, old.name)
				if (!target.exists()) runCatching { old.copyTo(target, overwrite = false) }
			}
		}
	}

	/**
	 * Returns the last complete catalog snapshot without performing any network work.
	 * This is intentionally synchronous so a newly-created ViewModel can seed its
	 * first UI value before the refresh coroutine starts.
	 */
	/** Last PS Now (PS3/PS4) snapshot, expired or not, no network: shown next to a fresh PS5 list while it refreshes. */
	fun loadCachedPsnowCatalog(): List<CloudGame> = loadCachedGames(PSNOW_CACHE_FILE, acceptExpired = true).orEmpty()

	/** Last PS5 catalog snapshot (ownership included), expired or not, no network. */
	fun loadCachedPs5Catalog(): List<CloudGame> = loadCachedGames(PSCLOUD_CACHE_FILE, acceptExpired = true).orEmpty()

	fun loadCombinedCachedCatalog(): List<CloudGame>
	{
		val legacy = loadCachedGames(PSNOW_CACHE_FILE, acceptExpired = true).orEmpty()
			.map { it.copy(plusCatalog = true) }
		val current = loadCachedGames(PSCLOUD_CACHE_FILE, acceptExpired = true).orEmpty()
		return mergeCombinedCatalog(legacy + current)
	}

	/**
	 * Collapse alternate SKUs for one concept without allowing an arbitrary later store edition
	 * to replace the account's launchable entitlement. Sony commonly returns the owned/Plus SKU
	 * first and a generic store SKU later (GTA V and Ghost of Tsushima are concrete examples).
	 */
	fun mergeCombinedCatalog(games: Iterable<CloudGame>): List<CloudGame>
	{
		// PS4 games aren't judged by their id's region: 70 of the GB list are UP products sold worldwide (WALL-E, Sly 2, Jak
		// and Daxter) and were hidden. What Sony refused was the US store's offer (-UC01) on a GB account (-EC01); the list
		// and the offer both come from the account's own store now.
		val merged = LinkedHashMap<String, CloudGame>()
		val licenses = ps4Licenses()
		for (listed in games)
		{
			val game = if (PsCloudOwnership.streamServiceType(listed) != "psnow") listed
				else licenses.of(listed).let { if (it == listed.license) listed else listed.copy(license = it) }
			val key = combinedCatalogKey(game)
			val previous = merged[key]
			merged[key] = if (previous == null) game else mergeConceptEditions(previous, game)
		}
		// a catalog / free game is never "PS Plus required" (also undoes the flag in a list cached before that rule)
		return merged.values
			.map { if (it.plusLocked && (it.plusCatalog || it.psCatalog || it.freeToPlay)) it.copy(plusLocked = false) else it }
			.sortedBy { it.name.lowercase() }
	}

	private fun mergeConceptEditions(a: CloudGame, b: CloudGame): CloudGame
	{
		fun rank(game: CloudGame): Int =
			(if (game.isOwned) 1000 else 0) +
				(if (game.streamableStatus == StreamableStatus.STREAMABLE) 200 else 0) +
				(if (game.plusCatalog || game.psCatalog || game.freeToPlay) 100 else 0) +
				(if (!game.plusLocked) 10 else 0) +
				(if (game.entitlementId.isNotBlank()) 5 else 0)

		val preferred = if (rank(b) > rank(a)) b else a
		val other = if (preferred === a) b else a
		val status = when
		{
			a.streamableStatus == StreamableStatus.STREAMABLE ||
				b.streamableStatus == StreamableStatus.STREAMABLE -> StreamableStatus.STREAMABLE
			a.streamableStatus == StreamableStatus.NOT_STREAMABLE &&
				b.streamableStatus == StreamableStatus.NOT_STREAMABLE -> StreamableStatus.NOT_STREAMABLE
			else -> StreamableStatus.UNKNOWN
		}
		return preferred.copy(
			isOwned = a.isOwned || b.isOwned,
			plusCatalog = a.plusCatalog || b.plusCatalog,
			psCatalog = a.psCatalog || b.psCatalog,
			freeToPlay = a.freeToPlay || b.freeToPlay,
			// a lapsed PS Plus claim locks a game only when no edition of it is in the subscription catalog (or free):
			// the PS Now catalog edition of WALL-E merged with a locked one came out "PS Plus required"
			plusLocked = !a.isOwned && !b.isOwned && (a.plusLocked || b.plusLocked) &&
				!(a.plusCatalog || b.plusCatalog || a.psCatalog || b.psCatalog || a.freeToPlay || b.freeToPlay),
			genres = (preferred.genres + other.genres).distinct(),
			devices = (preferred.devices + other.devices).distinct(),
			streamableStatus = status,
			license = a.license.orStronger(b.license)
		)
	}

	@Volatile private var ps4LicensesRead: PsCloudOwnership.Ps4Licenses? = null

	/** The last PS4 licences loaded, no network. */
	private fun ps4Licenses(): PsCloudOwnership.Ps4Licenses = ps4LicensesRead ?: run {
		val read = runCatching {
			val obj = JSONObject(File(cacheDir, PS4_LICENSES_FILE).readText())
			fun map(name: String) = obj.getJSONObject(name).let { o -> o.keys().asSequence().associateWith { GameLicense.valueOf(o.getString(it)) } }
			PsCloudOwnership.Ps4Licenses(map("titles"), map("names"))
		}.getOrNull() ?: PsCloudOwnership.Ps4Licenses(emptyMap(), emptyMap())
		read.also { ps4LicensesRead = it }
	}

	/** Once a day, beside the PS4 catalog. Failing keeps the last ones: they only label games. */
	private suspend fun refreshPs4Licenses(forceRefresh: Boolean)
	{
		val file = File(cacheDir, PS4_LICENSES_FILE)
		if (!forceRefresh && file.exists() && System.currentTimeMillis() - file.lastModified() <= CACHE_DURATION_MS) return
		try
		{
			val fresh = pscloudCatalogService.fetchPs4Licenses()
			if (epoch != com.metallic.chiaki.cloudpadui.data.Accounts.epoch) return
			ps4LicensesRead = fresh
			fun obj(map: Map<String, GameLicense>) = JSONObject().also { o -> map.forEach { (k, v) -> o.put(k, v.name) } }
			file.writeText(JSONObject().put("titles", obj(fresh.byTitleId)).put("names", obj(fresh.byName)).toString())
		}
		catch (e: kotlinx.coroutines.CancellationException) { throw e }
		catch (e: Exception)
		{
			Log.w(TAG, "PS4 licences not loaded, keeping the last ones", e)
		}
	}

	/**
	 * A concept may have separate PSNow/PSCloud and PS4/PS5 streamable editions.
	 * Keep those launch routes distinct: collapsing on conceptId alone can replace a
	 * v9/H.264 PSNow entry with a v19/HEVC PSCloud entry carrying the same concept.
	 */
	fun combinedCatalogKey(game: CloudGame): String
	{
		val identity = game.conceptId.takeIf { it.isNotBlank() }
			?.let { "concept:$it" }
			?: "product:${game.productId.uppercase()}"
		return "${game.serviceType.lowercase()}|${game.platform.lowercase()}|$identity"
	}

	/** Is this PS4 list the one of the account's store? The US store's games are mostly UP, GB's mostly EP: a list walked
	 *  before the account's country was known is loaded again. */
	private fun fromAccountStore(games: List<CloudGame>): Boolean
	{
		val country = preferences.psnLegalCountry.ifEmpty { return true }
		val us = games.count { it.productId.startsWith("UP") } > games.count { it.productId.startsWith("EP") }
		return us == (com.metallic.chiaki.cloudplay.CloudLocale.psNowStoreCountry(country) == "US")
	}

	suspend fun fetchPsnowCatalog(npssoToken: String, forceRefresh: Boolean = false): PsnResult<List<CloudGame>>
	{
		return withContext(Dispatchers.IO)
		{
			if (npssoToken.isNotEmpty()) refreshPs4Licenses(forceRefresh)
			if (!forceRefresh)
			{
				// a list saved before the genres were read (none in it) counts as expired: loaded again once, the old
				// one shown until then
				val cachedGames = loadCachedGames(PSNOW_CACHE_FILE)
					?.takeIf { list -> list.any { it.genres.isNotEmpty() } && fromAccountStore(list) }
				if (cachedGames != null)
				{
					Log.i(TAG, "Returning ${cachedGames.size} PSNow games from cache")
					return@withContext PsnResult.Success(cachedGames)
				}
			}

			Log.i(TAG, "Fetching fresh PSNow catalog from network")
			val result = psnowCatalogService.fetchPsnowCatalog(npssoToken)

			if (result is PsnResult.Success)
				cacheGames(result.data, PSNOW_CACHE_FILE)

			if (result is PsnResult.Error) {
				loadCachedGames(PSNOW_CACHE_FILE, acceptExpired = true)
					?.let { PsnResult.Success(it) } ?: result
			} else result
		}
	}

	/**
	 * Fetch PS5 Cloud catalog (all games view) with ownership cross-reference.
	 */
	/** Age of the cached PS5 catalog (with ownership baked in), Long.MAX_VALUE when there is none. */
	fun ps5CatalogCacheAgeMs(): Long
	{
		val file = File(cacheDir, PSCLOUD_CACHE_FILE)
		return if (file.exists()) System.currentTimeMillis() - file.lastModified() else Long.MAX_VALUE
	}

	suspend fun fetchPs5CloudCatalog(npssoToken: String, forceRefresh: Boolean = false): PsnResult<List<CloudGame>>
	{
		return withContext(Dispatchers.IO)
		{
			if (!forceRefresh)
			{
				// saved before licences were read: owned games, none with one. Loaded again once, the old one shown until then
				val cachedGames = loadCachedGames(PSCLOUD_CACHE_FILE)
					?.takeIf { list -> list.none { it.isOwned } || list.any { it.license != GameLicense.NONE } }
				if (cachedGames != null)
				{
					Log.i(TAG, "Returning ${cachedGames.size} PS5 games from cache")
					return@withContext PsnResult.Success(cachedGames)
				}
			}

			Log.i(TAG, "Fetching fresh PS5 Cloud catalog from network")
			try
			{
				val localeSetting = preferences.getCloudStoreLocale()
				val locale = localeSetting.lowercase()

				val catalogResult = pscloudCatalogService.fetchPs5CloudCatalog(locale)
				val browseGames = catalogResult.browseGames

				var ownershipFailed = false
				var ownershipPartial = false
				val gamesWithOwnership = pscloudCatalogService.crossReferenceOwnedGamesForCatalog(
					npssoToken = npssoToken,
					locale = locale,
					publicCatalog = browseGames,
					onOwnershipFailed = { ownershipFailed = true },
					onOwnershipPartial = { ownershipPartial = true }
				)

				// A failed entitlement lookup returns every game as not owned. Cached, that hid owned games (Astro
				// Bot) for the cache's whole day; now the last good list stays, and nothing is cached so the next
				// start asks again.
				if (ownershipFailed)
				{
					val previous = loadCachedGames(PSCLOUD_CACHE_FILE, acceptExpired = true)
					if (previous != null && previous.any { it.isOwned })
					{
						Log.w(TAG, "Ownership lookup failed: keeping the last catalog (${previous.count { it.isOwned }} owned)")
						return@withContext PsnResult.Success(previous)
					}
					return@withContext PsnResult.Success(gamesWithOwnership)
				}
				// a list from the old fallback endpoint lacks owned games outside the public list: shown, but not cached,
				// so the next start asks the full endpoint again
				if (ownershipPartial) Log.w(TAG, "Ownership from the commerce/v1 fallback only: not caching this catalog")
				else cacheGames(gamesWithOwnership, PSCLOUD_CACHE_FILE)
				PsnResult.Success(gamesWithOwnership)
			}
			catch (e: Exception)
			{
				Log.e(TAG, "Failed to fetch PS5 catalog", e)
				loadCachedGames(PSCLOUD_CACHE_FILE, acceptExpired = true)
					?.let { PsnResult.Success(it) }
					?: PsnResult.Error("Failed to fetch PS5 catalog: ${e.message}", e)
			}
		}
	}

	/**
	 * Fetch owned PS5 games (user's library) — only games the user can stream.
	 */
	suspend fun fetchOwnedPs5Games(npssoToken: String, forceRefresh: Boolean = false): PsnResult<List<CloudGame>>
	{
		return withContext(Dispatchers.IO)
		{
			val OWNED_CACHE_FILE = "pscloud_owned_v2.json"

			if (!forceRefresh)
			{
				val cachedGames = loadCachedGames(OWNED_CACHE_FILE)
				if (cachedGames != null)
				{
					Log.i(TAG, "Returning ${cachedGames.size} owned PS5 games from cache")
					// A launch attempt may have recorded a confirmed override since this cache was
					// written — reconcile so it still takes effect without needing a full refetch.
					val overrides = preferences.getConfirmedStreamableOverrides()
					val reconciled = if (overrides.isEmpty()) cachedGames else cachedGames.map { game ->
						overrides[game.productId]?.let { streamable ->
							game.copy(streamableStatus = if (streamable) StreamableStatus.STREAMABLE else StreamableStatus.NOT_STREAMABLE)
						} ?: game
					}
					return@withContext PsnResult.Success(reconciled)
				}
			}

			Log.i(TAG, "Fetching owned PS5 games from network")
			try
			{
				val locale = preferences.getCloudStoreLocale().lowercase()
				val overrides = preferences.getConfirmedStreamableOverrides()
				val games = pscloudCatalogService.fetchOwnedPs5Games(npssoToken, locale, overrides)
				cacheGames(games, OWNED_CACHE_FILE)
				PsnResult.Success(games)
			}
			catch (e: Exception)
			{
				Log.e(TAG, "Failed to fetch owned PS5 games", e)
				PsnResult.Error("Failed to fetch owned PS5 games: ${e.message}", e)
			}
		}
	}

	private fun loadCachedGames(cacheFileName: String, acceptExpired: Boolean = false): List<CloudGame>?
	{
		try
		{
			val cacheFile = File(cacheDir, cacheFileName)

			if (!cacheFile.exists())
			{
				Log.d(TAG, "No cache file found: $cacheFileName")
				return null
			}

			val cacheAge = System.currentTimeMillis() - cacheFile.lastModified()
			if (cacheAge > CACHE_DURATION_MS && !acceptExpired)
			{
				Log.d(TAG, "Cache expired (age: ${cacheAge / 1000}s)")
				return null
			}

			val json = cacheFile.readText()
			val jsonArray = JSONArray(json)
			val games = mutableListOf<CloudGame>()

			for (i in 0 until jsonArray.length())
			{
				val obj = jsonArray.getJSONObject(i)
				val landscapeImageUrl = obj.optString("landscapeImageUrl", obj.getString("imageUrl"))

				val cachedEntitlementId = obj.optString("entitlementId", "")
				// Preserve PS5 account/region launch grants supplied by the authenticated
				// cloudgame endpoint. Dropping them silently reverted launches to Imagic SKUs.
				val entitlementId = cachedEntitlementId

				games.add(CloudGame(
					productId = obj.getString("productId"),
					name = obj.getString("name"),
					imageUrl = obj.getString("imageUrl"),
					landscapeImageUrl = landscapeImageUrl,
					thumbnailUrl = obj.optString("thumbnailUrl", obj.getString("imageUrl")),
					platform = obj.optString("platform", "ps4"),
					serviceType = obj.optString("serviceType", "psnow"),
					conceptUrl = obj.optString("conceptUrl", ""),
					conceptId = obj.optString("conceptId", ""),
					isOwned = obj.optBoolean("isOwned", false),
					entitlementId = entitlementId,
					storeProductId = obj.optString("storeProductId", ""),
					plusCatalog = obj.optBoolean("plusCatalog", false),
					psCatalog = obj.optBoolean("psCatalog", obj.optBoolean("plusCatalog", false)),
					freeToPlay = obj.optBoolean("freeToPlay", false),
					featureType = obj.optInt("featureType", 0),
					plusLocked = obj.optBoolean("plusLocked", false),
					genres = obj.optJSONArray("genres")?.let { array ->
						List(array.length()) { index -> array.optString(index) }.filter { it.isNotBlank() }
					}.orEmpty(),
					devices = obj.optJSONArray("devices")?.let { array ->
						List(array.length()) { index -> array.optString(index) }.filter { it.isNotBlank() }
					}.orEmpty(),
					streamableStatus = try {
						StreamableStatus.valueOf(obj.optString("streamableStatus", "UNKNOWN"))
					} catch (e: IllegalArgumentException) {
						StreamableStatus.UNKNOWN
					},
					license = GameLicense.entries.firstOrNull { it.name == obj.optString("license") } ?: GameLicense.NONE
				))
			}

			Log.i(TAG, "Loaded ${games.size} games from cache: $cacheFileName")
			return games
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Error loading cache: $cacheFileName", e)
			return null
		}
	}

	private fun cacheGames(games: List<CloudGame>, cacheFileName: String)
	{
		try
		{
			val jsonArray = JSONArray()

			for (game in games)
			{
				val obj = JSONObject()
				obj.put("productId", game.productId)
				obj.put("name", game.name)
				obj.put("imageUrl", game.imageUrl)
				obj.put("landscapeImageUrl", game.landscapeImageUrl)
				obj.put("thumbnailUrl", game.thumbnailUrl)
				obj.put("platform", game.platform)
				obj.put("serviceType", game.serviceType)
				obj.put("conceptUrl", game.conceptUrl)
				obj.put("conceptId", game.conceptId)
				obj.put("isOwned", game.isOwned)
				obj.put("entitlementId", game.entitlementId)
				obj.put("storeProductId", game.storeProductId)
				obj.put("plusCatalog", game.plusCatalog)
				obj.put("psCatalog", game.psCatalog)
				obj.put("freeToPlay", game.freeToPlay)
				obj.put("featureType", game.featureType)
				obj.put("plusLocked", game.plusLocked)
				obj.put("genres", JSONArray(game.genres))
				obj.put("devices", JSONArray(game.devices))
				obj.put("streamableStatus", game.streamableStatus.name)
				obj.put("license", game.license.name)
				jsonArray.put(obj)
			}

			if (epoch != com.metallic.chiaki.cloudpadui.data.Accounts.epoch) return
			val cacheFile = File(cacheDir, cacheFileName)
			cacheFile.writeText(jsonArray.toString())

			Log.i(TAG, "Cached ${games.size} games to: ${cacheFile.absolutePath}")
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Error caching games to $cacheFileName", e)
		}
	}

	fun clearCache()
	{
		try
		{
			cacheDir.listFiles()?.forEach { it.delete() }
			Log.i(TAG, "Cache cleared")
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Error clearing cache", e)
		}
	}
}
