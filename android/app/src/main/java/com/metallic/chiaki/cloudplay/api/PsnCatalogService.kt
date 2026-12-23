// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.api

import com.metallic.chiaki.common.LogRedact
import android.util.Log
import com.metallic.chiaki.cloudplay.DuidUtil
import com.metallic.chiaki.cloudplay.PsnApiConstants
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.cloudplay.model.PsnResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * PSN Catalog Service
 * Implements the complete PSNow catalog fetch flow matching Qt implementation
 */
class PsnCatalogService(
	private val preferences: com.metallic.chiaki.common.Preferences
)
{
	companion object
	{
		private const val TAG = "PsnCatalogService"
		private val CATEGORY_PATTERNS = listOf(
			"A - B", "C - D", "E - G", "H - L", "M - O", "P - R", "S", "T", "U - Z"
		)
		private var gameLogCounter = 0

		// Public APOLLOROOT fallback bounds (see fetchApolloFallbackCatalog).
		private const val APOLLO_MAX_CHILDREN = 40
		private const val APOLLO_US_PS3 = "STORE-MSF192018-APOLLOPS3GAMES"
		private const val APOLLO_PAGE_HARD_CAP = 10000
	}
	
	private var jsessionId: String? = null
	private var baseUrl: String? = null
	private var country: String? = null
	private var language: String? = null
	private val duid = DuidUtil.generateDuid()
	
	/**
	 * Fetch PSNow catalog with complete authentication flow
	 * Matches: CloudCatalogBackend::fetchPsnowCatalog()
	 */
	suspend fun fetchPsnowCatalog(npssoToken: String): PsnResult<List<CloudGame>> = withContext(Dispatchers.IO)
	{
		try
		{
			gameLogCounter = 0 // Reset counter for new catalog fetch
			Log.i(TAG, "=== Starting PSNow Catalog Fetch ===")
			
			// the public APOLLOROOT walk (below) when the signed-in browse can't start
			fun publicWalk(why: String): PsnResult<List<CloudGame>> {
				Log.w(TAG, "$why - falling back to the public APOLLOROOT walk")
				val fallback = fetchApolloFallbackCatalog()
				return if (fallback != null && fallback.isNotEmpty()) PsnResult.Success(fallback)
				else PsnResult.Error("$why, and the public catalog walk returned nothing")
			}

			// Step 1: OAuth authentication. The PS Now client lost its authorization_code grant (Dec 2026: 400
			// unauthorized_client 4151), so this fails for everyone now: the catalog is the public walk's
			val oauthCode = fetchOAuthCode(npssoToken)
				?: return@withContext publicWalk("PS Now sign-in refused")
			
			// Step 2: Create Kamaji session
			val sessionId = createKamajiSession(oauthCode)
				?: return@withContext publicWalk("No Kamaji session")
			
			jsessionId = sessionId
			
			/*
			 * Step 3: Fetch stores to get the container base URL.
			 *
			 * This 404s outright in countries with no classic PS Now storefront:
			 *   HTTP 404 {"status_code":"0x0006","message_key":"Storefront not found!"}
			 * (confirmed for RO). The account and token are fine -- the storefront
			 * simply does not exist for that country, so the whole browse flow
			 * below (root container -> categories) has nowhere to start.
			 *
			 * Fall back to the PUBLIC APOLLOROOT walk instead: an anonymous,
			 * region-generic browse of the classics store that needs no session
			 * and no storefront. Ported from Pylux (cloudcatalog_fetch.c,
			 * "Restore the full APOLLOROOT fallback walk (PS3+PS4) for fallback
			 * regions"), which measured US 853 titles / GB 786 with zero
			 * duplicates -- i.e. the real streamable catalog, not owned games.
			 */
			val storesBaseUrl = fetchStores()
			if(storesBaseUrl == null)
			{
				Log.w(TAG, "Storefront unavailable for this account's country - " +
					"falling back to the public APOLLOROOT walk")
				val fallback = fetchApolloFallbackCatalog()
				return@withContext if(fallback != null && fallback.isNotEmpty())
					PsnResult.Success(fallback)
				else
					PsnResult.Error("Storefront unavailable and the public catalog walk returned nothing")
			}

			baseUrl = storesBaseUrl
			
			// Step 4: Fetch root container to get category links
			val categoryUrls = fetchRootContainer()
				?: return@withContext PsnResult.Error("Failed to fetch root container")
			
			// Step 5: Fetch all category pages
			val allGames = mutableListOf<CloudGame>()
			for ((categoryName, categoryUrl) in categoryUrls)
			{
				Log.i(TAG, "Fetching category: $categoryName")
				val games = fetchCategoryGames(categoryUrl)
				allGames.addAll(games)
			}
			
			Log.i(TAG, "=== PSNow Catalog Fetch Complete: ${allGames.size} games ===")
			PsnResult.Success(allGames)
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Error fetching PSNow catalog", e)
			PsnResult.Error("Failed to fetch catalog: ${e.message}", e)
		}
	}
	
	/**
	 * Step 1: OAuth authentication with NPSSO token
	 * Matches: CloudCatalogBackend::fetchPsnowOAuthToken()
	 */
	private fun fetchOAuthCode(npssoToken: String): String?
	{
		try
		{
			// Build URL with proper encoding using Uri.Builder (matches Qt's QUrlQuery)
			val uri = android.net.Uri.parse("${PsnApiConstants.ACCOUNT_BASE}/v1/oauth/authorize")
				.buildUpon()
				.appendQueryParameter("smcid", "pc:psnow")
				.appendQueryParameter("applicationId", "psnow")
				.appendQueryParameter("response_type", "code")
				.appendQueryParameter("scope", PsnApiConstants.PS4_SCOPES)
				.appendQueryParameter("client_id", PsnApiConstants.CLIENT_ID)
				.appendQueryParameter("redirect_uri", PsnApiConstants.REDIRECT_URI)
				.appendQueryParameter("service_entity", "urn:service-entity:psn")
				.appendQueryParameter("prompt", "none")
				.appendQueryParameter("renderMode", "mobilePortrait")
				.appendQueryParameter("hidePageElements", "forgotPasswordLink")
				.appendQueryParameter("displayFooter", "none")
				.appendQueryParameter("disableLinks", "qriocityLink")
				.appendQueryParameter("mid", "PSNOW")
				.appendQueryParameter("duid", duid)
				.appendQueryParameter("layout_type", "popup")
				.appendQueryParameter("service_logo", "ps")
				.appendQueryParameter("tp_psn", "true")
				.appendQueryParameter("noEVBlock", "true")
				.build()
			
			val url = uri.toString()
			
			Log.d(TAG, "OAuth request URL: ${LogRedact.text(url)}")
			
			val headers = mapOf(
				"Cookie" to "npsso=$npssoToken"
			)
			
			val response = HttpClient.get(url, headers, followRedirects = false)
			
			Log.d(TAG, "OAuth response status: ${response.statusCode}")
			
			if (response.statusCode != 302)
			{
				Log.e(TAG, "OAuth failed: expected 302, got ${response.statusCode}")
				Log.e(TAG, "Response body: ${LogRedact.text(response.body)}")
				return null
			}
			
			// Extract code from Location header
			val location = HttpClient.extractLocation(response.headers)
			if (location == null)
			{
				Log.e(TAG, "No Location header in OAuth response")
				return null
			}
			
			Log.d(TAG, "OAuth redirect location: ${LogRedact.text(location)}")
			
			val codeRegex = Regex("[?&]code=([^&]+)")
			val match = codeRegex.find(location)
			val code = match?.groupValues?.get(1)
			
			if (code.isNullOrEmpty())
			{
				Log.e(TAG, "No OAuth code in redirect location")
				return null
			}
			
			Log.i(TAG, "[PSNOW] Got OAuth code, creating session...")
			return code
		}
		catch (e: Exception)
		{
			Log.e(TAG, "OAuth error", e)
			return null
		}
	}
	
	/**
	 * Step 2: Create Kamaji session
	 * Matches: CloudCatalogBackend::fetchPsnowSession()
	 */
	private fun createKamajiSession(oauthCode: String): String?
	{
		try
		{
			val url = "${PsnApiConstants.KAMAJI_BASE}/user/session"
			val body = "code=$oauthCode&client_id=${PsnApiConstants.CLIENT_ID}&duid=$duid"
			
			Log.i(TAG, "=== Creating Kamaji Session ===")
			Log.d(TAG, "POST ${LogRedact.text(url)}")
			Log.d(TAG, "Body: ${LogRedact.text(body)}")
			
			val headers = mapOf(
				"Content-Type" to "text/plain;charset=UTF-8",
				"X-Alt-Referer" to PsnApiConstants.REDIRECT_URI,
				"Origin" to PsnApiConstants.ORIGIN,
				"Referer" to PsnApiConstants.REFERER,
				"Accept" to "*/*"
			)
			
			val response = HttpClient.post(url, body, headers)
			
			Log.i(TAG, "=== Session Response ===")
			Log.d(TAG, "Status: ${response.statusCode}")
			Log.d(TAG, "Body: ${LogRedact.text(response.body)}")
			
			if (response.statusCode != 200)
			{
				Log.e(TAG, "Session creation failed: ${response.statusCode}")
				return null
			}
			
			// Parse JSON response
			val json = JSONObject(response.body)
			val header = json.optJSONObject("header")
			val data = json.optJSONObject("data")
			
			if (header?.optString("status_code") != "0x0000")
			{
				Log.e(TAG, "Session failed with status: ${header?.optString("status_code")}")
				return null
			}
			
		// Extract country and language from session data (Qt lines 432-433)
		val sessionCountry = data?.optString("country")
		val sessionLanguage = data?.optString("language")
		
		country = sessionCountry
		language = sessionLanguage
		
		// Save country and language to settings as locale (Qt lines 435-440)
		if (!sessionCountry.isNullOrEmpty() && !sessionLanguage.isNullOrEmpty())
		{
			preferences.setCloudStoreLocaleFromSession(sessionLanguage, sessionCountry)
			Log.i(TAG, "[PSNOW] Saved store locale from session: ${preferences.getCloudStoreLocale()}")
		}
		
		Log.i(TAG, "Extracted from session - country: $country, language: $language")
			
			// Extract JSESSIONID from Set-Cookie
			val sessionId = HttpClient.extractCookie(response.headers, "JSESSIONID")
			if (sessionId.isNullOrEmpty())
			{
				Log.e(TAG, "No JSESSIONID in session response")
				return null
			}
			
			Log.i(TAG, "[PSNOW] Session created successfully, JSESSIONID: ${LogRedact.id(sessionId)}")
			return sessionId
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Session creation error", e)
			return null
		}
	}
	
	/**
	 * Step 3: Fetch stores to get base URL
	 * Matches: CloudCatalogBackend::fetchPsnowStores()
	 */
	private fun fetchStores(): String?
	{
		try
		{
			val url = "${PsnApiConstants.KAMAJI_BASE}/user/stores"
			
			Log.i(TAG, "=== Fetching Stores ===")
			Log.d(TAG, "GET ${LogRedact.text(url)}")
			Log.d(TAG, "Using JSESSIONID: ${LogRedact.id(jsessionId)}")
			
			val headers = mapOf(
				"Cookie" to "JSESSIONID=$jsessionId",
				"Origin" to PsnApiConstants.ORIGIN,
				"Referer" to PsnApiConstants.REFERER,
				"Accept" to "application/json"
			)
			
			val response = HttpClient.get(url, headers)
			
			Log.i(TAG, "=== Stores Response ===")
			Log.d(TAG, "Status: ${response.statusCode}")
			Log.d(TAG, "Full Body: ${LogRedact.text(response.body)}")
			
			if (response.statusCode != 200)
			{
				Log.e(TAG, "Stores fetch failed: ${response.statusCode}")
				return null
			}
			
			// Parse JSON - match Qt structure: {header: {...}, data: {base_url: "..."}}
			val json = JSONObject(response.body)
			val header = json.optJSONObject("header")
			val data = json.optJSONObject("data")
			
			if (header?.optString("status_code") != "0x0000")
			{
				Log.e(TAG, "Stores failed with status: ${header?.optString("status_code")}")
				return null
			}
			
			val baseUrl = data?.optString("base_url")
			
			if (baseUrl.isNullOrEmpty())
			{
				Log.e(TAG, "No base_url in stores response data")
				return null
			}
			
			Log.i(TAG, "[PSNOW] Stores fetched successfully")
			Log.i(TAG, "Base URL from response: $baseUrl")
			saveResolvedStoreLocaleFromBaseUrl(baseUrl)
			return baseUrl
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Stores fetch error", e)
			return null
		}
	}
	
	/**
	 * Step 4: Fetch root container to get category URLs
	 * Matches: CloudCatalogBackend::fetchPsnowRootContainer()
	 */
	private fun fetchRootContainer(): Map<String, String>?
	{
		try
		{
			val url = "$baseUrl?size=100"
			
			Log.i(TAG, "=== Fetching Root Container ===")
			Log.d(TAG, "GET ${LogRedact.text(url)}")
			
			val headers = mapOf(
				"Cookie" to "JSESSIONID=$jsessionId",
				"Origin" to PsnApiConstants.ORIGIN,
				"Referer" to PsnApiConstants.REFERER,
				"Accept" to "application/json"
			)
			
			val response = HttpClient.get(url, headers)
			
			Log.i(TAG, "=== Root Container Response ===")
			Log.d(TAG, "Status: ${response.statusCode}")
			Log.d(TAG, "Full Body: ${LogRedact.text(response.body)}")
			
			if (response.statusCode != 200)
			{
				Log.e(TAG, "Root container fetch failed: ${response.statusCode}")
				return null
			}
			
			// Parse JSON
			val json = JSONObject(response.body)
			val links = json.optJSONArray("links")
			
			if (links == null)
			{
				Log.e(TAG, "No 'links' array in root container response")
				Log.d(TAG, "Available keys: ${json.keys().asSequence().toList()}")
				return null
			}
			
			Log.d(TAG, "Found ${links.length()} total links in response")
			
			// Extract category URLs matching the patterns
			val categoryUrls = mutableMapOf<String, String>()
			
			for (i in 0 until links.length())
			{
				val link = links.optJSONObject(i) ?: continue
				val name = link.optString("name")
				val url = link.optString("url")  // Field is "url", not "href"
				
				Log.d(TAG, "Link $i: name='$name', url='${LogRedact.text(url)}'")
				
				if (CATEGORY_PATTERNS.contains(name) && url.isNotEmpty())
				{
					categoryUrls[name] = url
					Log.i(TAG, "✓ Matched category: $name -> ${LogRedact.text(url)}")
				}
			}
			
			Log.i(TAG, "[PSNOW] Found ${categoryUrls.size} matching categories out of ${links.length()} total links")
			return categoryUrls
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Root container fetch error", e)
			return null
		}
	}
	
	/**
	 * Step 5: Fetch games from a category
	 * Matches: CloudCatalogBackend::fetchPsnowCategory()
	 */
	private fun fetchCategoryGames(categoryUrl: String): List<CloudGame>
	{
		val games = mutableListOf<CloudGame>()
		
		try
		{
			// Add query parameters as Qt does (start=0&size=500)
			val url = if (!categoryUrl.contains("?")) {
				"$categoryUrl?start=0&size=500"
			} else {
				"$categoryUrl&start=0&size=500"
			}
			
			Log.i(TAG, "=== Fetching Category ===")
			Log.d(TAG, "URL: ${LogRedact.text(url)}")
			
			val headers = mapOf(
				"Accept" to "application/json",
				"User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
			)
			
			val response = HttpClient.get(url, headers)
			
			Log.d(TAG, "Category response status: ${response.statusCode}")
			
			if (response.statusCode != 200)
			{
				Log.w(TAG, "Category fetch failed: ${response.statusCode}")
				return games
			}
			
			// Parse response - look for "links" array (matches Qt implementation)
			val json = JSONObject(response.body)
			val linksArray = json.optJSONArray("links")
			
			if (linksArray != null)
			{
				Log.d(TAG, "Found links array with ${linksArray.length()} items")
				
				for (i in 0 until linksArray.length())
				{
					val gameObj = linksArray.optJSONObject(i) ?: continue
					val game = parseGameObject(gameObj)
					if (game != null)
					{
						games.add(game)
						if (i < 3) // Log first 3 games
						{
							Log.d(TAG, "Parsed game: ${game.name} (${game.productId})")
						}
					}
				}
				Log.i(TAG, "Category complete: ${games.size} games")
			}
			else
			{
				Log.w(TAG, "No 'links' array in category response")
				Log.d(TAG, "Available keys: ${json.keys().asSequence().toList()}")
			}
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Error fetching category", e)
		}
		
		return games
	}
	
	/**
	 * Parse game object from API response
	 * Matches: CloudCatalogBackend::handlePsnowCategoryPageResponse()
	 */
	private fun parseGameObject(gameObj: JSONObject): CloudGame?
	{
		try
		{
			// Qt uses "id" field, not "product_id"
			val productId = gameObj.optString("id")
			val name = gameObj.optString("name")
			
			if (productId.isEmpty() || name.isEmpty())
				return null
			
			// Extract both cover and landscape image URLs
			val (coverUrl, landscapeUrl) = extractImageUrls(gameObj)
			
			// Fix: Replace HTTP with HTTPS to avoid Android cleartext traffic issues
			var imageUrl = coverUrl
			var landscapeImageUrl = landscapeUrl
			if (imageUrl.startsWith("http://"))
			{
				imageUrl = imageUrl.replace("http://", "https://")
				Log.d(TAG, "Converted HTTP to HTTPS for cover: $name")
			}
			if (landscapeImageUrl.startsWith("http://"))
			{
				landscapeImageUrl = landscapeImageUrl.replace("http://", "https://")
				Log.d(TAG, "Converted HTTP to HTTPS for landscape: $name")
			}
			
			// Determine platform - matches Qt CloudGameCard.qml getPlatform() function exactly
			// playable_platform is an array, not a string
			val playablePlatformArray = gameObj.optJSONArray("playable_platform")
			val platform = if (playablePlatformArray != null && playablePlatformArray.length() > 0) {
				// Check each platform in the array (matches Qt: for (let i = 0; i < platformArray.length; i++))
				var foundPlatform = "ps4" // Default to PS4
				for (i in 0 until playablePlatformArray.length()) {
					val platformStr = playablePlatformArray.optString(i, "").uppercase()
					// Qt checks: platform.indexOf("PS3") !== -1 and platform.indexOf("PS4") !== -1
					if (platformStr.contains("PS3")) {
						foundPlatform = "ps3"
						break // Qt returns immediately on PS3 match
					}
					if (platformStr.contains("PS4")) {
						foundPlatform = "ps4"
					}
				}
				foundPlatform
			} else {
				// Default to PS4 if playable_platform is missing or empty (matches Qt)
				"ps4"
			}
			
			// Dump raw catalog item JSON for container-type products so we can diagnose
			// what data is available (entitlement paths, child links, etc.).
			if (name.contains("Bloodborne", ignoreCase = true) ||
				gameObj.optJSONArray("links") != null && gameObj.optJSONArray("links")!!.length() > 0)
			{
				Log.i(TAG, "CATALOG ITEM '$name' raw JSON (first 3000): ${gameObj.toString().take(3000)}")
			}

			// Extract streaming entitlement (license_type==4) if present in the catalog game object.
			// Container products (e.g. Bloodborne) return a facets page when queried directly,
			// so carrying the entitlement from the catalog avoids that broken lookup at stream time.
			val entitlementId = extractStreamingEntitlementId(gameObj)
			if (entitlementId.isNotEmpty())
				Log.i(TAG, "Pre-extracted streaming entitlement for '$name': $entitlementId")

			return CloudGame(
				productId = productId,
				name = name,
				imageUrl = imageUrl,
				landscapeImageUrl = landscapeImageUrl,
				platform = platform,
				entitlementId = entitlementId,
				genres = storeGenres(gameObj)
			)
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Error parsing game object", e)
			return null
		}
	}
	
	private fun extractStreamingEntitlementId(gameObj: JSONObject): String
	{
		val result = extractStreamingEntitlementIdFromObject(gameObj)
		if (result.isNotEmpty()) return result

		// For container-type catalog items, check links[] children — the base game child
		// may carry the license_type==4 streaming entitlement even when the parent doesn't.
		val links = gameObj.optJSONArray("links")
		if (links != null)
		{
			for (i in 0 until links.length())
			{
				val child = links.optJSONObject(i) ?: continue
				val childResult = extractStreamingEntitlementIdFromObject(child)
				if (childResult.isNotEmpty()) return childResult
			}
		}
		return ""
	}

	private fun extractStreamingEntitlementIdFromObject(obj: JSONObject): String
	{
		val license4Ids = mutableListOf<String>()

		// Check default_sku.entitlements
		val defaultSku = obj.optJSONObject("default_sku")
		if (defaultSku != null)
		{
			val ents = defaultSku.optJSONArray("entitlements")
			if (ents != null)
			{
				for (i in 0 until ents.length())
				{
					val ent = ents.optJSONObject(i) ?: continue
					if (ent.optInt("license_type", -1) == 4)
					{
						val entId = ent.optString("id", "")
						if (entId.isNotEmpty()) license4Ids.add(entId)
					}
				}
			}
		}
		// Check skus[].entitlements
		val skus = obj.optJSONArray("skus")
		if (skus != null)
		{
			for (i in 0 until skus.length())
			{
				val sku = skus.optJSONObject(i) ?: continue
				val ents = sku.optJSONArray("entitlements") ?: continue
				for (j in 0 until ents.length())
				{
					val ent = ents.optJSONObject(j) ?: continue
					if (ent.optInt("license_type", -1) == 4)
					{
						val entId = ent.optString("id", "")
						if (entId.isNotEmpty()) license4Ids.add(entId)
					}
				}
			}
		}

		// Only pre-extract PSRSVD entitlements — the PS Plus Premium streaming format that Gaikai
		// accepts. Old PSNow standalone entitlements (e.g. PSNW01) share license_type==4 in the
		// Kamaji catalog API but are rejected by Gaikai for PS Plus Premium users.
		// Use contains("PSRSVD") rather than endsWith("PSRSVD0000000000") so that regional variants
		// (e.g. "PSRSVD0000000EU" from French/EU stores) are also pre-extracted correctly.
		// Games without any PSRSVD entitlement fall through to the PSN store lookup in step 0.5d.
		return license4Ids.firstOrNull { it.contains("PSRSVD") } ?: ""
	}

	private fun saveResolvedStoreLocaleFromBaseUrl(baseUrl: String)
	{
		val match = Regex("/container/([A-Za-z]{2})/([A-Za-z]{2,3})/")
			.find(baseUrl)

		if (match == null)
		{
			Log.w(TAG, "Could not parse resolved store locale from base_url: $baseUrl")
			return
		}

		val country = match.groupValues[1].uppercase()
		val language = match.groupValues[2].lowercase()

		preferences.setCloudResolvedStoreCountry(country)
		preferences.setCloudResolvedStoreLang(language)
		preferences.setCloudCatalogNativeMode(true)

		Log.i(TAG, "Resolved store locale from base_url: country=$country language=$language")
	}

	/**
	 * Extract both cover and landscape image URLs from game object
	 * Returns Pair<coverUrl, landscapeUrl>
	 */
	private fun extractImageUrls(gameObj: JSONObject): Pair<String, String>
	{
		val gameName = gameObj.optString("name", "Unknown")
		var coverUrl = ""
		var landscapeUrl = ""
		
		// Check for images array in the game object (matches Qt implementation)
		val images = gameObj.optJSONArray("images")
		if (images != null && images.length() > 0)
		{
			// Log available image types for debugging
			val availableTypes = mutableListOf<Int>()
			for (i in 0 until images.length())
			{
				val img = images.optJSONObject(i) ?: continue
				val type = img.optInt("type", -1)
				availableTypes.add(type)
				val url = img.optString("url")
				
				if (url.isEmpty()) continue
				
				// Type 10 = cover/box art
				if (type == 10 && coverUrl.isEmpty())
				{
					coverUrl = url
					Log.d(TAG, "Found type 10 (cover) image for: $gameName")
				}
				// Type 12 = landscape 1080p (preferred for landscape)
				else if (type == 12 && landscapeUrl.isEmpty())
				{
					landscapeUrl = url
					Log.d(TAG, "Found type 12 (landscape 1080p) image for: $gameName")
				}
				// Type 13 = landscape 720p (fallback for landscape)
				else if (type == 13 && landscapeUrl.isEmpty())
				{
					landscapeUrl = url
					Log.d(TAG, "Found type 13 (landscape 720p) image for: $gameName")
				}
			}
			
			// If no landscape found, try type 12 again (might have been found after type 13)
			if (landscapeUrl.isEmpty())
			{
				for (i in 0 until images.length())
				{
					val img = images.optJSONObject(i) ?: continue
					val type = img.optInt("type", -1)
					val url = img.optString("url")
					if (type == 12 && url.isNotEmpty())
					{
						landscapeUrl = url
						Log.d(TAG, "Found type 12 (landscape 1080p) image for: $gameName (second pass)")
						break
					}
				}
			}
			
			// Fallback: use cover for landscape if no landscape found
			if (landscapeUrl.isEmpty() && coverUrl.isNotEmpty())
			{
				landscapeUrl = coverUrl
				Log.d(TAG, "Using cover image as landscape fallback for: $gameName")
			}
			
			// Fallback: use landscape for cover if no cover found
			if (coverUrl.isEmpty() && landscapeUrl.isNotEmpty())
			{
				coverUrl = landscapeUrl
				Log.d(TAG, "Using landscape image as cover fallback for: $gameName")
			}
			
			if (coverUrl.isEmpty() && landscapeUrl.isEmpty())
			{
				Log.w(TAG, "No type 10/12/13 images for '$gameName', available types: $availableTypes")
			}
		}
		else
		{
			Log.w(TAG, "No images array for: $gameName")
		}
		
		// Check for direct imageUrl field as fallback
		if (coverUrl.isEmpty() && gameObj.has("imageUrl"))
		{
			val imageUrl = gameObj.optString("imageUrl")
			if (imageUrl.isNotEmpty())
			{
				coverUrl = imageUrl
				landscapeUrl = imageUrl
				Log.d(TAG, "Using direct imageUrl for both cover and landscape: $gameName")
			}
		}
		
		if (coverUrl.isEmpty() && landscapeUrl.isEmpty())
		{
			Log.w(TAG, "NO IMAGE FOUND for: $gameName")
		}

		return Pair(coverUrl, landscapeUrl)
	}

	// ------------------------------------------------------------------
	// Public APOLLOROOT fallback walk
	//
	// For accounts whose country has no classic PS Now storefront (RO returns
	// HTTP 404 "Storefront not found!"), the normal stores -> root -> categories
	// browse has nowhere to start. This walks Sony's public classics store
	// instead: anonymous, no session, no cookies, region-generic.
	//
	// Ported from Pylux lib/src/cloudcatalog_fetch.c (commit 79a105ec). Two
	// details there were learned the hard way and are kept deliberately:
	//
	//  * APOLLOROOT used to list product rows directly, but Sony restructured it
	//    into ONE level of category containers. Paginating the root alone now
	//    yields nothing, so every child must be walked.
	//  * Walking only the PS3 child gets the classics but misses the far larger
	//    PS4 catalogue, which lives in the genre/alphabetical children.
	//
	// Products repeat across children (genre lists overlap alphabetical ones),
	// so ids are deduped and the first occurrence wins.
	// ------------------------------------------------------------------

	/** Americas accounts browse the US classics store; everyone else uses GB. */
	private fun classicsStoreCountry(accountCountry: String?): String
	{
		val americas = setOf(
			"US", "CA", "MX", "BR", "AR", "CL", "CO", "PE", "EC", "BO",
			"PY", "UY", "CR", "GT", "HN", "NI", "PA", "SV", "DO"
		)
		return if (accountCountry?.uppercase() in americas) "US" else "GB"
	}

	private fun apolloRootContainerId(accountCountry: String?): String =
		if (classicsStoreCountry(accountCountry) == "US")
			"STORE-MSF192018-APOLLOROOT"
		else
			"STORE-MSF192014-APOLLOROOT"

	private fun fetchApolloFallbackCatalog(): List<CloudGame>?
	{
		// no Kamaji session to report it: the account's country from the PSN sign-in (id_token legal_country)
		// (asked for if not known yet: a first start walked the GB store for a US account)
		com.metallic.chiaki.trophy.PsnTrophyTokenManager(preferences).ensureCountry()
		val country = country ?: preferences.accountCountry()
		val storeCountry = classicsStoreCountry(country)
		val root = apolloRootContainerId(country)
		Log.i(TAG, "=== APOLLOROOT fallback: account country=${country ?: "?"} " +
			"-> store=$storeCountry root=$root ===")

		val seen = HashSet<String>()
		val games = mutableListOf<CloudGame>()
		val children = mutableListOf<String>()

		// Root pass: collect child container ids (and any products listed directly).
		if (!apolloWalkContainer(storeCountry, root, seen, games, children))
			Log.w(TAG, "APOLLOROOT root walk incomplete — serving what was collected")

		Log.i(TAG, "APOLLOROOT: ${children.size} child containers to walk")

		for (child in children.take(APOLLO_MAX_CHILDREN))
		{
			if (!apolloWalkContainer(storeCountry, child, seen, games, null))
				Log.w(TAG, "APOLLOROOT child $child incomplete")
		}

		Log.i(TAG, "=== APOLLOROOT fallback complete: ${games.size} games " +
			"(${games.count { it.platform == "ps4" }} ps4, " +
			"${games.count { it.platform == "ps3" }} ps3) ===")
		val complete = if (storeCountry == "US") games else fillPs3Genres(games)
		Log.i(TAG, "APOLLOROOT genres: ${complete.count { it.genres.isNotEmpty() }} of ${complete.size} games")
		return complete.ifEmpty { null }
	}

	/**
	 * Paginate one container. Product rows are appended to [games] (deduped via [seen]);
	 * container rows are recorded into [childIds] when given (root pass only — one level,
	 * matching the native walk). Returns false when completeness could not be confirmed,
	 * in which case whatever was collected is still kept.
	 */
	private fun apolloWalkContainer(
		storeCountry: String,
		containerId: String,
		seen: MutableSet<String>,
		games: MutableList<CloudGame>,
		childIds: MutableList<String>?
	): Boolean
	{
		val containerUrl = "https://psnow.playstation.com/store/api/pcnow/00_09_000" +
			"/container/$storeCountry/en/19/$containerId"

		var start = 0
		var total = -1

		while (true)
		{
			val url = "$containerUrl?useOffers=true&gkb=1&gkb2=1&start=$start&size=100"
			val response = try
			{
				HttpClient.get(
					url = url,
					headers = mapOf(
						"Accept" to "application/json",
						"User-Agent" to PsnApiConstants.USER_AGENT
					)
				)
			}
			catch (e: Exception)
			{
				Log.w(TAG, "APOLLO $containerId page start=$start threw: ${e.message}")
				return false
			}

			if (response.statusCode != 200)
			{
				Log.w(TAG, "APOLLO $containerId page start=$start -> HTTP ${response.statusCode}")
				return false
			}

			val obj = try { JSONObject(response.body) } catch (e: Exception)
			{
				Log.w(TAG, "APOLLO $containerId page start=$start unparseable")
				return false
			}

			if (total < 0 && obj.has("total_results"))
				total = obj.optInt("total_results", -1)

			val links = obj.optJSONArray("links") ?: JSONArray()
			var linkCount = 0

			for (i in 0 until links.length())
			{
				val row = links.optJSONObject(i) ?: continue
				linkCount++
				val id = row.optString("id", "")
				val ctype = row.optString("container_type", "")

				if (ctype.equals("product", ignoreCase = true))
				{
					if (id.isEmpty() || !seen.add(id)) continue
					apolloRowToGame(row, id)?.let { games.add(it) }
				}
				else if (childIds != null && ctype.equals("container", ignoreCase = true) && id.isNotEmpty())
				{
					if (!childIds.contains(id)) childIds.add(id)
				}
			}

			start += 100
			if (total >= 0 && start >= total)
				return true                       // server-confirmed end
			if (linkCount <= 0)
			{
				// Ran dry before the declared total, or no total_results at all.
				Log.w(TAG, "APOLLO $containerId ended at start=${start - 100} without a confirmed total")
				return false
			}
			if (start >= APOLLO_PAGE_HARD_CAP)
			{
				Log.w(TAG, "APOLLO $containerId hit the page cap at start=$start")
				return false
			}
		}
	}

	private fun apolloRowToGame(row: JSONObject, id: String): CloudGame?
	{
		val name = row.optString("name", "").ifEmpty { return null }
		val (cover, landscape) = extractImageUrls(row)

		// Platform from the NP title id inside the product id.
		val platform = when
		{
			Regex("PPSA\\d{5}").containsMatchIn(id) -> "ps5"
			Regex("CUSA\\d{5}").containsMatchIn(id) -> "ps4"
			Regex("(NP[UEJH][BA]|BL[UE]S|BC[UE]S)\\d{5}").containsMatchIn(id) -> "ps3"
			else -> "ps4"
		}

		return CloudGame(
			productId = id,
			name = name,
			imageUrl = cover,
			landscapeImageUrl = landscape.ifEmpty { cover },
			thumbnailUrl = cover,
			platform = platform,
			serviceType = "psnow",
			genres = storeGenres(row)
		)
	}

	/** A store row's genres (metadata.genre.values, e.g. ["ADVENTURE", "ACTION"]), in the store's order: the library's
	 *  genre filters. They were never read, so every PS Now title dropped out of any filter. */
	private fun storeGenres(row: JSONObject): List<String>
	{
		val metadata = row.optJSONObject("metadata") ?: return emptyList()
		val values = (metadata.optJSONObject("genre") ?: metadata.optJSONObject("game_genre"))
			?.optJSONArray("values") ?: return emptyList()
		return List(values.length()) { values.optString(it) }.filter { it.isNotBlank() }
	}

	/** The GB store has no genre for about a third of its PS3 games; the US store's PS3 list names it for some of them
	 *  (matched by name: the product ids differ). Nothing found, nothing changed. */
	private fun fillPs3Genres(games: List<CloudGame>): List<CloudGame>
	{
		if (games.none { it.platform == "ps3" && it.genres.isEmpty() }) return games
		fun key(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
		val us = mutableListOf<CloudGame>()
		apolloWalkContainer("US", APOLLO_US_PS3, HashSet(), us, null)
		val byName = us.filter { it.genres.isNotEmpty() }.associate { key(it.name) to it.genres }
		return games.map { g ->
			if (g.platform == "ps3" && g.genres.isEmpty()) byName[key(g.name)]?.let { g.copy(genres = it) } ?: g else g
		}
	}
}
