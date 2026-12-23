// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.api

import com.metallic.chiaki.common.LogRedact
import android.content.Context
import android.util.Log
import com.metallic.chiaki.cloudplay.DuidUtil
import com.metallic.chiaki.cloudplay.PsnApiConstants
import com.metallic.chiaki.cloudplay.model.CloudStreamSession
import com.metallic.chiaki.common.Preferences
import com.pylux.stream.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * CloudStreamingBackend - Orchestrates PlayStation Plus Cloud Gaming flow
 * 
 * This class is the main entry point for cloud gaming. It:
 * - Holds shared configuration (CloudConfig namespace)
 * - Orchestrates Kamaji authentication (PSKamajiSession) 
 * - Orchestrates Gaikai allocation (PSGaikaiStreaming)
 * - Provides a single unified API for the frontend
 * 
 * Architecture:
 *   CloudStreamingBackend (orchestrator)
 *     └─> PSKamajiSession (Steps 1-6: Kamaji auth)
 *     └─> PSGaikaiStreaming (Steps 7-13: Gaikai allocation)
 *     
 * Mirrors: gui/src/cloudstreamingbackend.cpp
 */
class CloudStreamingBackend(
	private val context: Context,
	private val preferences: com.metallic.chiaki.common.Preferences
)
{
	companion object
	{
		private const val TAG = "CloudStreamingBackend"
	}
	
	/**
	 * Configuration - Shared settings and values used by multiple classes
	 * Mirrors: CloudConfig namespace in cloudstreamingbackend.h
	 */
	object CloudConfig
	{
		const val ACCOUNT_BASE = "https://ca.account.sony.com/api"
	}
	
	/**
	 * MAIN ENTRY POINT - Single method to complete entire flow (Steps 1-13)
	 * 
	 * Parameters:
	 *   serviceType: "psnow" or "pscloud"
	 *   gameIdentifier: Product ID (PSNOW) or Entitlement ID (PSCLOUD)
	 * Platform is automatically detected from API response for PSNOW, or hardcoded to "ps5" for PSCLOUD
	 * 
	 * Mirrors: CloudStreamingBackend::startCompleteCloudSession()
	 */
	/** Kamaji's sign-in (the PS Now PC client) is refused since Dec 2026: PS4 titles go straight to Gaikai */
	private val KAMAJI_SKIPPED = true

	suspend fun startCompleteCloudSession(
		serviceType: String,
		gameIdentifier: String,
		gameName: String,
		npssoToken: String,
		ownedEntitlementId: String = "",
		ownedPlatform: String = "",
		onProgress: ((String) -> Unit)? = null,
		isCancelled: () -> Boolean = { false }
	): Result<CloudStreamSession> = withContext(Dispatchers.IO)
	{
		if (BuildConfig.CLOUD_LOCK_URL.isBlank())
			return@withContext Result.failure(GaikaiAllocationException("Chiaki TV cloud launch server is not configured in this build."))

		try
		{
			Log.i(TAG, "=== Starting Complete Cloud Streaming Session ===")
			Log.i(TAG, "Service Type: $serviceType")
			Log.i(TAG, "Game Identifier: $gameIdentifier")
			Log.i(TAG, "Game Name: $gameName")
			
			// Normalize service type to lowercase
			val normalizedServiceType = serviceType.lowercase()
			
			// Validate parameters
			if (normalizedServiceType != "psnow" && normalizedServiceType != "pscloud")
			{
				Log.e(TAG, "Invalid serviceType: $normalizedServiceType. Must be 'psnow' or 'pscloud'")
				return@withContext Result.failure(Exception("Invalid serviceType: $normalizedServiceType"))
			}
			
			// Generate DUID once - shared between authorization check and session creation
			val sharedDuid = DuidUtil.generateDuid()
			Log.i(TAG, "Using DUID: ${LogRedact.id(sharedDuid)}")
			
			// Centralized authorization check for both PSNOW and PSCLOUD (Qt lines 91-119)
			// Keep this even for PS4 titles, where it always fails (Kamaji's client is refused since Dec 2026): skipping it
			// on 10 Dec 2026 made every PS4 launch fail at Gaikai step 8 (noGameForEntitlementId), FNAF included, which
			// had launched minutes before with it in place
			val authSuccess = checkAuthorization(normalizedServiceType, npssoToken, sharedDuid)
			if (!authSuccess)
			{
				/*
				 * NON-FATAL, deliberately.
				 *
				 * This is a pre-flight against ONE client_id/scope pair. It
				 * returns false for reasons that have nothing to do with the
				 * token being expired -- a client_id Sony has rotated, a scope
				 * not granted for this account tier, or a transient HTTP failure
				 * -- and treating it as fatal turns every one of those into
				 * "your NPSSO expired, please re-login" and throws the user out
				 * while their token is still perfectly valid.
				 *
				 * The official client logs exactly this as "Authorize check
				 * failed (non-fatal)" and carries on; it also retries Step 8a
				 * across several client_ids ("all client_id attempts failed"),
				 * which this implementation does not do yet.
				 *
				 * Continuing costs nothing: if the token really is dead, the
				 * Kamaji/Gaikai steps below fail with a specific error naming
				 * what actually broke, instead of a misleading one here.
				 */
				Log.w(TAG, "Authorization check failed (non-fatal) - continuing; " +
					"NPSSO may still be valid and the client_id/scope pair may simply be stale")
			}
			else
			{
				Log.i(TAG, "✓ Authorization check passed")
			}
			
			// Continue with cloud session setup
			val result = continueCloudSessionAfterAuth(
				serviceType = normalizedServiceType,
				gameIdentifier = gameIdentifier,
				gameName = gameName,
				npssoToken = npssoToken,
				sharedDuid = sharedDuid,
				ownedEntitlementId = ownedEntitlementId,
				ownedPlatform = ownedPlatform,
				onProgress = onProgress,
				isCancelled = isCancelled
			)
			
			result
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Complete cloud session error", e)
			Result.failure(e)
		}
	}
	
	/**
	 * Connection test (Settings and the getting-started tips): pings the datacenters a launch of this game would be
	 * offered, without allocating a server ([PSGaikaiStreaming.measureDatacenters]). The game is resolved like a launch:
	 * PS5 cloud goes straight to Gaikai, PS Now through Kamaji (the owned entitlement fast path when there is one).
	 * Returns the ping rows (dataCenter, rtt, mtu_in, mtu_out, ...).
	 * A PS4 title needs its streaming right, which a launch adds for free: a test adds nothing to the account, it fails
	 * with [NoStreamingRightException] instead and the caller tries another game.
	 */
	suspend fun measureConnection(
		serviceType: String,
		gameIdentifier: String,
		npssoToken: String,
		ownedEntitlementId: String = "",
		ownedPlatform: String = "",
		isCancelled: () -> Boolean = { false }
	): Result<org.json.JSONArray> = withContext(Dispatchers.IO)
	{
		if (BuildConfig.CLOUD_LOCK_URL.isBlank())
			return@withContext Result.failure(GaikaiAllocationException("Chiaki TV cloud launch server is not configured in this build."))

		try
		{
			val service = serviceType.lowercase()
			val duid = DuidUtil.generateDuid()
			var entitlementId = gameIdentifier
			var platform = if (service == "pscloud") "ps5" else "ps4"
			// PS4 titles skip Kamaji (its sign-in client lost its grant, Dec 2026): the library's entitlement goes to Gaikai
			// as it is, on the PS4 (Kratos) blade
			if (service == "psnow" && KAMAJI_SKIPPED)
			{
				com.metallic.chiaki.trophy.PsnTrophyTokenManager(preferences).ensureCountry()
				val found = PSKamajiSession(
					duid = duid, productId = gameIdentifier, accountBaseUrl = CloudConfig.ACCOUNT_BASE,
					redirectUri = PsnApiConstants.REDIRECT_URI, userAgent = PsnApiConstants.USER_AGENT, preferences = preferences
				).lookupStreamingEntitlement()
				entitlementId = found?.first ?: ownedEntitlementId.ifEmpty { gameIdentifier }
				platform = found?.second?.ifEmpty { null } ?: ownedPlatform.ifEmpty { "ps4" }
				// the account's own store edition, as a launch looks it up
				val country = preferences.accountCountry()
				val lookupCountry = com.metallic.chiaki.cloudplay.CloudLocale.psNowStoreCountry(country)
				if (country != lookupCountry || found == null)
					runCatching { PsPlusClaim.accountStoreStreaming(gameIdentifier, country, lookupCountry) }.getOrNull()
						?.let { entitlementId = it.first }
				if (PsPlusClaim.holdsStreaming(preferences, entitlementId) == false)
					return@withContext Result.failure(NoStreamingRightException())
			}
			else if (service == "psnow")
			{
				val kamaji = PSKamajiSession(
					duid = duid,
					productId = gameIdentifier,
					accountBaseUrl = CloudConfig.ACCOUNT_BASE,
					redirectUri = PsnApiConstants.REDIRECT_URI,
					userAgent = PsnApiConstants.USER_AGENT,
					preferences = preferences
				)
				if (ownedEntitlementId.isNotEmpty())
					kamaji.setOwnedEntitlementFastPath(ownedEntitlementId = ownedEntitlementId, ownedPlatform = ownedPlatform)
				val k = kamaji.startSessionCreation(npssoToken)
				if (!k.success) return@withContext Result.failure(Exception("Kamaji session failed: ${k.message}"))
				entitlementId = k.entitlementId
				platform = k.platform
			}
			val pings = PSGaikaiStreaming(
				context = context,
				duid = duid,
				serviceType = service,
				platform = platform,
				npssoToken = npssoToken,
				preferences = preferences,
				isCancelled = isCancelled
			).measureDatacenters(entitlementId)
				?: return@withContext Result.failure(Exception("The cloud servers didn't answer"))
			Result.success(pings)
		}
		catch (e: Exception)
		{
			Log.w(TAG, "Connection test error: ${e.message}")
			Result.failure(e)
		}
	}

	/**
	 * Continue cloud session after successful authorization
	 * Mirrors: CloudStreamingBackend::continueCloudSessionAfterAuth()
	 */
	private suspend fun continueCloudSessionAfterAuth(
		serviceType: String,
		gameIdentifier: String,
		gameName: String,
		npssoToken: String,
		sharedDuid: String,
		ownedEntitlementId: String = "",
		ownedPlatform: String = "",
		forceFullEntitlementFlow: Boolean = false,
		onProgress: ((String) -> Unit)? = null,
		isCancelled: () -> Boolean = { false }
	): Result<CloudStreamSession> = withContext(Dispatchers.IO)
	{
		try
		{
			// Determine service-specific configuration
			val redirectUri: String
			val userAgent: String
			val oauthApiPath: String
			
			if (serviceType == "pscloud")
			{
				redirectUri = GaikaiConsts.REDIRECT_URI
				userAgent = GaikaiConsts.USER_AGENT
				oauthApiPath = "/authz/v3"  // ACCOUNT_BASE already includes /api
			}
			else // psnow
			{
				redirectUri = PsnApiConstants.REDIRECT_URI
				userAgent = PsnApiConstants.USER_AGENT
				oauthApiPath = "/v1"  // ACCOUNT_BASE already includes /api
			}
			
			// Determine ChiakiTarget (device/console type used by Chiaki core).
			// PSCLOUD should be treated as PS5.
			// PSNOW target will be determined after platform is detected from API response.
			val initialPlatform = if (serviceType == "pscloud") "ps5" else "ps4"
			
			Log.i(TAG, "Determined initial platform: $initialPlatform")
			
			// For PSNOW: Create Kamaji session handler (Steps 0.5a-0.5d)
			// For PSCLOUD: Skip Kamaji entirely
			var finalEntitlementId = gameIdentifier
			var finalPlatform = initialPlatform
			var kamajiDiag = ""
			var usedFastPath = false

			if (serviceType == "psnow" && KAMAJI_SKIPPED)
			{
				// PS4 titles: no Kamaji (its sign-in client lost its authorization_code grant, Dec 2026: 400
				// unauthorized_client). The library's entitlement goes to Gaikai as it is, which signs in as the PS5 cloud
				// does and allocates on the PS4 (Kratos) blade as a ps5 / prospero PROSPERO_AGENT client
				com.metallic.chiaki.trophy.PsnTrophyTokenManager(preferences).ensureCountry()
				// the store product id isn't what Gaikai knows (noGameForEntitlementId): the product's streaming entitlement
				// from the PS Now store, which answers without Kamaji's session
				// (the library's id is the store product id too, so the lookup always runs)
				val found = PSKamajiSession(
					duid = sharedDuid, productId = gameIdentifier, accountBaseUrl = CloudConfig.ACCOUNT_BASE,
					redirectUri = redirectUri, userAgent = userAgent, preferences = preferences
				).lookupStreamingEntitlement()
				finalEntitlementId = found?.first ?: ownedEntitlementId.ifEmpty { gameIdentifier }
				finalPlatform = found?.second?.ifEmpty { null } ?: ownedPlatform.ifEmpty { "ps4" }
				// the streaming right (PSRSVD), granted free with Premium: Gaikai refuses the title without it
				// (002.2001 no-streaming-entitlement). Kamaji bought it on first play; now the PS App's cart does (PsPlusClaim)
				var streamingSku = found?.third.orEmpty()
				// the account's own store edition (it can differ from the PS Now store's: Miles Morales GB vs RO)
				// the account's country is in the PSN sign-in's id_token (legal_country): one fresh sign-in if not seen yet
				// (asked before the lookup above)
				val country = preferences.accountCountry()
				val lookupCountry = com.metallic.chiaki.cloudplay.CloudLocale.psNowStoreCountry(country)
				// also when the shared store didn't have it: the account's own store may
				if (country != lookupCountry || found == null)
				{
					val home = runCatching { PsPlusClaim.accountStoreStreaming(gameIdentifier, country, lookupCountry) }.getOrNull()
					Log.i(TAG, "PS Now streaming in the $country store: ${home ?: "none"} (PS Now store: $finalEntitlementId)")
					if (home != null)
					{
						finalEntitlementId = home.first
						streamingSku = home.second
					}
				}
				// PS4 titles' right is a PSRSVD entitlement, PS3 titles' a PSNW one (Toy Story Mania: -PSNW01, SKU -EC02)
				if ((finalEntitlementId.contains("PSRSVD") || finalEntitlementId.contains("-PSNW")) && streamingSku.isNotEmpty())
				{
					onProgress?.invoke("Adding to your library…")
					val outcome = runCatching { PsPlusClaim.grantStreaming(preferences, finalEntitlementId, streamingSku) }
						.getOrElse { PsPlusClaim.Outcome.Failed(it.message ?: "error") }
					Log.i(TAG, "PS Now streaming right for $finalEntitlementId: " + when (outcome) {
						is PsPlusClaim.Outcome.AlreadyOwned -> "already held"
						is PsPlusClaim.Outcome.Claimed -> "granted"
						is PsPlusClaim.Outcome.NotFree -> "not free (${outcome.detail})"
						is PsPlusClaim.Outcome.Failed -> "failed (${outcome.detail})"
					})
					if (outcome is PsPlusClaim.Outcome.NotFree && outcome.detail == PsPlusClaim.NOT_SOLD_HERE)
						return@withContext Result.failure(StoreRegionException("$gameName: the streaming version isn't sold in this store"))
				}
				Log.i(TAG, "=== PSNOW Flow: Kamaji skipped, Gaikai directly: id=$finalEntitlementId platform=$finalPlatform (store lookup ${if (found != null) "ok" else "failed"}) ===")
			}
			else if (serviceType == "psnow")
			{
				Log.i(TAG, "=== PSNOW Flow: Starting Kamaji Session ===")

			// Create Kamaji session with productId (will be converted to entitlementId)
			// Platform will be automatically detected from the API response
			val kamajiSession = PSKamajiSession(
				duid = sharedDuid,
				productId = gameIdentifier,
				accountBaseUrl = CloudConfig.ACCOUNT_BASE,
				redirectUri = redirectUri,
				userAgent = userAgent,
				preferences = preferences
			)

			if (!forceFullEntitlementFlow && ownedEntitlementId.isNotEmpty())
			{
				Log.i(
					TAG,
					"PSNOW owned fast-path: catalog entitlementId=$ownedEntitlementId platform=$ownedPlatform"
				)
				kamajiSession.setOwnedEntitlementFastPath(
					ownedEntitlementId = ownedEntitlementId,
					ownedPlatform = ownedPlatform
				)
			}
			else if (forceFullEntitlementFlow)
			{
				Log.i(TAG, "PSNOW: forcing full entitlement flow (fast-path retry fallback)")
			}

			// Start Kamaji session creation
			val kamajiResult = kamajiSession.startSessionCreation(npssoToken)
			usedFastPath = kamajiSession.usedEntitlementFastPath

				if (!kamajiResult.success)
				{
					Log.e(TAG, "Kamaji session creation failed: ${kamajiResult.message}")
					return@withContext Result.failure(Exception("Kamaji session failed: ${kamajiResult.message}"))
				}

				finalEntitlementId = kamajiResult.entitlementId
				finalPlatform = kamajiResult.platform
				kamajiDiag = kamajiResult.message

				Log.i(TAG, "✓ Kamaji session complete")
				Log.i(TAG, "  Entitlement ID: $finalEntitlementId")
				Log.i(TAG, "  Platform: $finalPlatform")
			}
			else
			{
				// PSCLOUD: Skip Kamaji, start directly with Gaikai (Qt lines 231-237)
				// PSCLOUD always uses PS5 platform, gameIdentifier is already an entitlementId
				Log.i(TAG, "=== PSCLOUD Flow: Skipping Kamaji, Starting Gaikai Directly ===")
				Log.i(TAG, "PSCLOUD primary id: $finalEntitlementId  fallback ent.id: $ownedEntitlementId")
			}

			// Start Gaikai allocation (Steps 7-13)
			Log.i(TAG, "=== Starting Gaikai Allocation ===")

			val gaikaiStreaming = PSGaikaiStreaming(
				context = context,
				duid = sharedDuid,
				serviceType = serviceType,
				platform = finalPlatform,
				npssoToken = npssoToken,
				preferences = preferences,
				onProgress = onProgress,
				isCancelled = isCancelled
			)

			val allocationResult = gaikaiStreaming.startAllocationFlow(finalEntitlementId)

			if (!allocationResult.success)
			{
				Log.e(TAG, "Gaikai allocation failed: ${allocationResult.message}")

				if (
					usedFastPath &&
					!forceFullEntitlementFlow &&
					isEntitlementRejectedError(allocationResult.message)
				)
				{
					Log.w(
						TAG,
						"Owned fast-path entitlement rejected by Gaikai; retrying once with the full entitlement flow"
					)

					return@withContext continueCloudSessionAfterAuth(
						serviceType = serviceType,
						gameIdentifier = gameIdentifier,
						gameName = gameName,
						npssoToken = npssoToken,
						sharedDuid = sharedDuid,
						ownedEntitlementId = "",
						ownedPlatform = "",
						forceFullEntitlementFlow = true,
						onProgress = onProgress,
						isCancelled = isCancelled
					)
				}

				// PSCLOUD: retry with the raw ent.id if the catalog productId is rejected.
				// Gaikai indexes games by the entitlement's id field, which can differ from
				// the imagic catalog productId or the entitlement's product_id field.
				if (serviceType == "pscloud" &&
					isEntitlementRejectedError(allocationResult.message) &&
					ownedEntitlementId.isNotEmpty() &&
					ownedEntitlementId != finalEntitlementId)
				{
					Log.w(TAG, "PSCLOUD: '$finalEntitlementId' rejected by Gaikai; retrying with ent.id '$ownedEntitlementId'")
					return@withContext continueCloudSessionAfterAuth(
						serviceType = serviceType,
						gameIdentifier = ownedEntitlementId,
						gameName = gameName,
						npssoToken = npssoToken,
						sharedDuid = sharedDuid,
						ownedEntitlementId = "",
						ownedPlatform = ownedPlatform,
						forceFullEntitlementFlow = forceFullEntitlementFlow,
						onProgress = onProgress,
						isCancelled = isCancelled
					)
				}

				val detail = if (kamajiDiag.isNotEmpty()) "${allocationResult.message} | Kamaji: $kamajiDiag" else allocationResult.message
				if (isEntitlementRejectedError(allocationResult.message))
					return@withContext Result.failure(GameNotStreamableException(detail))
				return@withContext Result.failure(Exception("Gaikai allocation failed: $detail"))
			}
			
			Log.i(TAG, "✓ Gaikai allocation complete")
			Log.i(TAG, "  Server IP: ${allocationResult.serverIp}")
			Log.i(TAG, "  Session ID: ${LogRedact.id(allocationResult.sessionId)}")
			
			// Create cloud stream session
			val streamSession = CloudStreamSession(
				serverIp = allocationResult.serverIp,
				serverPort = allocationResult.serverPort,
				handshakeKey = allocationResult.handshakeKey,
				launchSpec = allocationResult.launchSpec,
				sessionId = allocationResult.sessionId,
				entitlementId = finalEntitlementId,
				gameName = gameName,
				platform = finalPlatform,
				psnWrapperType = allocationResult.psnWrapperType,
				mtuIn = allocationResult.mtuIn,
				mtuOut = allocationResult.mtuOut,
				rttMs = allocationResult.rttMs,
				serviceType = serviceType
			)
			
			Log.i(TAG, "=== Cloud Streaming Session Ready ===")
			Result.success(streamSession)
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Cloud session continuation error", e)
			Result.failure(e)
		}
	}
	
	private fun isEntitlementRejectedError(error: String): Boolean =
		error.contains("noGameForEntitlement", ignoreCase = true)

	/**
	 * Centralized Authorization Check (used by both PSNOW and PSCLOUD)
	 * Mirrors: CloudStreamingBackend::checkAuthorization() (Qt lines 543-613)
	 */
	private suspend fun checkAuthorization(
		serviceType: String,
		npssoToken: String,
		duid: String
	): Boolean = withContext(Dispatchers.IO)
	{
		if (npssoToken.isEmpty())
		{
			Log.w(TAG, "Authorization check: NPSSO token is empty")
			return@withContext false
		}
		
		// Determine configuration based on service type
		val kamajiClientId: String
		val scopesStr: String
		val redirectUri: String
		val userAgent: String
		
		if (serviceType == "psnow")
		{
			// PSNOW configuration (matching PSKamajiSession)
			kamajiClientId = PsnApiConstants.CLIENT_ID
			scopesStr = PsnApiConstants.PS4_SCOPES
			redirectUri = PsnApiConstants.REDIRECT_URI
			userAgent = PsnApiConstants.USER_AGENT
		}
		else // pscloud
		{
			// PSCLOUD configuration (Qt lines 563-569)
			kamajiClientId = "19ae39c4-3f88-4d11-a792-94e4f52c996d"
			scopesStr = "id_token:psn.basic_claims kamaji:s2s.subscriptionsPremium.get id_token:duid id_token:online_id openid psn:s2s"
			redirectUri = GaikaiConsts.REDIRECT_URI
			userAgent = GaikaiConsts.USER_AGENT
		}
		
		try
		{
			Log.i(TAG, "=== Centralized Authorization Check ===")
			Log.i(TAG, "  Service Type: $serviceType")
			Log.i(TAG, "  Client ID: $kamajiClientId")
			
			// Create authorization check request (matching PSKamajiSession::step0_5a_AuthorizeCheck)
			val url = "${CloudConfig.ACCOUNT_BASE}/authz/v3/oauth/authorizeCheck"
			
			val body = org.json.JSONObject()
			body.put("client_id", kamajiClientId)
			body.put("scope", scopesStr)
			body.put("redirect_uri", redirectUri)
			body.put("response_type", "code")
			body.put("service_entity", "urn:service-entity:psn")
			body.put("duid", duid)
			
			val response = HttpClient.post(
				url = url,
				headers = mapOf(
					"Content-Type" to "application/json; charset=UTF-8",
					"User-Agent" to userAgent,
					"Cookie" to "npsso=$npssoToken"
				),
				body = body.toString()
			)
			
			if (response.statusCode == 200 || response.statusCode == 204)
			{
				Log.i(TAG, "✓ Authorization check passed (${response.statusCode})")
				return@withContext true
			}
			else
			{
				Log.w(TAG, "Authorization check failed: ${response.statusCode}")
				Log.w(TAG, "Response: ${LogRedact.text(response.body)}")
				return@withContext false
			}
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Authorization check error", e)
			return@withContext false
		}
	}
}

/** Connection test: the account doesn't hold this PS4 game's streaming right yet (its first launch adds it). */
class NoStreamingRightException : Exception("no streaming right yet")
