// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.api

import android.util.Log
import com.pylux.stream.BuildConfig
import com.metallic.chiaki.cloudplay.PsnApiConstants
import com.pylux.stream.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.TimeZone

/**
 * Gaikai-specific constants
 * Mirrors: GaikaiConsts in psgaikaistreaming.h
 */
object GaikaiConsts
{
	const val ACCOUNT_BASE = "https://ca.account.sony.com"
	
	// PSCLOUD URIs and headers
	const val REDIRECT_URI = "gaikai://local"
	val USER_AGENT: String = com.metallic.chiaki.cloudplay.UserAgents.CLOUD_PS5
	/** a physical PS4's agent (the Debug PS4-identity experiment for PS Now) */
	val ORBIS_USER_AGENT: String = com.metallic.chiaki.cloudplay.UserAgents.CLOUD_PS4
}

/**
 * PSGaikaiStreaming - Complete Gaikai streaming allocation flow (Steps 7-13)
 * Mirrors: gui/src/cloudstreaming/psgaikaistreaming.cpp
 * 
 * NOTE: This is a simplified implementation focusing on PSNOW PS4 games.
 * Full Qt implementation has extensive PS3/PS5/PSCLOUD support that can be added later.
 */
class PSGaikaiStreaming(
	context: android.content.Context,
	private val duid: String,
	private val serviceType: String,  // "psnow" or "pscloud"
	private var platform: String,      // "ps3", "ps4", or "ps5"
	private val npssoToken: String,
	private val preferences: com.metallic.chiaki.common.Preferences,
	private val onProgress: ((String) -> Unit)? = null,  // Progress callback (message)
	private val isCancelled: () -> Boolean = { false }  // Cancellation check
)
{
	companion object
	{
		private const val TAG = "PSGaikaiStreaming"
		// Allocation wait limits (Qt lines 141-142)
		private const val MAX_ALLOCATION_WAIT_SECONDS = 900  // 15 minutes (max)
		/** how often the place in the cloud queue is asked for (the server suggests 15 s) */
		private const val DEFAULT_ALLOCATION_WAIT_SECONDS = 300  // 5 minutes (fallback)
		// Lock session retry limit (Qt line 147)
		private const val MAX_LOCK_SESSION_RETRIES = 12  // Max retries for lock session

	}
	
	// Configuration
	private val virtType = when(platform)
	{
		"ps3" -> "konan"
		"ps4" -> "kratos"
		"ps5" -> "cronos"
		else -> "kratos"
	}
	
	private val accountBaseUrl = GaikaiConsts.ACCOUNT_BASE
	/* Signs in as the PS5 cloud does (qlite, gaikai://local, authz/v3, its scopes) for PS5 cloud titles only. Gaikai's
	 * PS4 (Kratos) client ids refuse those scopes (invalid_scope 4153) and still take the PS Now sign-in (pc:psnow, its
	 * redirect, sso:none): only Kamaji's own client lost its grant (Dec 2026), and Kamaji is skipped. A PS5 title on the
	 * PS Now route gets the PS5 (Cronos) client ids, which take only the cloud sign-in (the PS Now one: redirect_uri_mismatch
	 * / invalid_client). Checked against Sony on 10 Dec 2026 */
	private val authAsCloud = serviceType == "pscloud" || (serviceType == "psnow" && platform == "ps5")
	private val redirectUriUrl = if (authAsCloud) GaikaiConsts.REDIRECT_URI else PsnApiConstants.REDIRECT_URI
	/* TEMPORARY Debug experiment (PS Now test: PS4 identity + Takion v15): a PS4 title launched as a physical PS4 -
	 * the PS4 agent, orbis / ps4, rp4p.2.5.3, DS4, protocolVersion 15 - instead of a PS5 on Kratos */
	private val orbisTest = serviceType == "psnow" && platform == "ps4" &&
		com.metallic.chiaki.cloudpadui.data.DebugFlags.psNowOrbisTest
	private val userAgentString = if (orbisTest)
		GaikaiConsts.ORBIS_USER_AGENT
	else if (serviceType == "pscloud" ||
		(serviceType == "psnow" && platform == "ps4"))
		GaikaiConsts.USER_AGENT
	else
		PsnApiConstants.USER_AGENT
	private val oauthApiPath = if (authAsCloud) "/api/authz/v3" else "/api/v1"
	
	private val cloudLaunch = CloudLaunchClient.forSession(context)
	private val lockProfile = when {
		orbisTest -> "ps4"
		serviceType == "pscloud" || (serviceType == "psnow" && platform == "ps4") -> "ps5"
		else -> "pc"
	}

	// State management
	private var launchId = ""
	private var gkClientId = ""
	private var ps3GkClientId = ""
	private var streamServerClientId = ""
	private var gkCloudAuthCode = ""
	private var ps3AuthCode = ""
	private var streamServerAuthCode = ""
	private var datacenterSelection = JSONArray()
	private var selectedDatacenter = ""
	private var selectedDatacenterPort = 0
	private var selectedDatacenterPingResult = JSONObject()
	/* A PS5 streaming a PS4 title remains a Prospero client while the allocator
	 * selects the Kratos host class independently. */
	private val ps5ClientOnKratos = serviceType == "psnow" && (platform == "ps4" || platform == "ps5")
	
	// Allocation polling state (Qt lines 139-146)
	private var allocationWaitStartTime: Long = 0  // System.currentTimeMillis()
	private var allocationMaxWaitSeconds = 0  // Calculated from waitTimeEstimate
	private var allocationRetryCount = 0  // Counter for logging
	private var lockSessionRetryCount = 0  // Counter for lock session retries (Qt line 145)
	private var lastPollFrequency = 15
	private var step8ErrorDetails: String = ""  // Surfaced to the user when step8 fails
	
	/**
	 * Result class
	 */
	data class AllocationResult(
		val success: Boolean,
		val message: String,
		val serverIp: String = "",
		val serverPort: Int = 0,
		val handshakeKey: String = "",
		val launchSpec: String = "",
		val sessionId: String = "",
		val psnWrapperType: Int = 0,
		val mtuIn: Int = 0,
		val mtuOut: Int = 0,
		val rttMs: Int = 0
	)
	
	/** Verify the launch service can obtain datacenters without allocating a streaming slot. */
	suspend fun measureDatacenters(entitlementId: String): JSONArray? = withContext(Dispatchers.IO)
	{
		if (isCancelled() || !prepareLaunch(entitlementId) || isCancelled() || step8a_GetAuthCode() == null ||
			isCancelled() || step8b_GetServerAuthCode() == null || isCancelled()) return@withContext null
		lockLaunch()?.also { persistDatacenterPicker(it, JSONArray()) }
	}

	/**
	 * Start complete allocation flow
	 * Mirrors: PSGaikaiStreaming::StartAllocationFlow()
	 */
	suspend fun startAllocationFlow(entitlementId: String): AllocationResult = withContext(Dispatchers.IO)
	{
		try
		{
			Log.i(TAG, "=== Starting Gaikai Allocation Flow ===")
			Log.i(TAG, "Entitlement ID: $entitlementId")
			
			// Check cancellation before starting
			if (isCancelled()) {
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocation_cancelled))
			}

			onProgress?.invoke(preferences.getString(R.string.gaikai_progress_start_session))
			if (!prepareLaunch(entitlementId))
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_start_session, step8ErrorDetails))

			// Step 8a: Get gkClientId auth code
			onProgress?.invoke(preferences.getString(R.string.gaikai_progress_tokens))
			if (isCancelled()) {
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocation_cancelled))
			}
			step8a_GetAuthCode() ?: return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_auth_code))
			Log.i(TAG, "✓ Step 8a: Got gkClientId auth code")

			// Step 8b: Get ps3GkClientId/streamServerClientId auth code
			onProgress?.invoke(preferences.getString(R.string.gaikai_progress_server_tokens))
			if (isCancelled()) {
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocation_cancelled))
			}
			step8b_GetServerAuthCode() ?: return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_server_auth_code))
			Log.i(TAG, "✓ Step 8b: Got server auth code")

			onProgress?.invoke(preferences.getString(R.string.gaikai_progress_lock_session))
			val datacenters = lockLaunch() ?: return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_lock_session))
			if (isCancelled()) return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocation_cancelled))
			val datacenter = chooseDatacenter(datacenters) ?: return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_no_datacenters))
			onProgress?.invoke(preferences.getString(R.string.gaikai_progress_selecting_datacenter, datacenter))

			// Step 13: Allocate slot (with polling)
			if (allocationRetryCount == 0) {
				onProgress?.invoke(preferences.getString(R.string.gaikai_progress_allocating_slot))
			}
			if (isCancelled()) {
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocation_cancelled))
			}
			val allocation = step13_AllocateSlot() ?: return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_allocate_slot))
			Log.i(TAG, "✓ Step 13: Slot allocated!")
			
			// Parse allocation response - Match Qt exactly (lines 1694-1707)
			// Qt line 1609: allocation = jsonDoc.object() - the root JSON object IS the allocation
			val launchSlot = allocation.optJSONObject("launchSlot")
			if (launchSlot == null || launchSlot.length() == 0)
			{
				Log.e(TAG, "Allocation response missing launchSlot")
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_missing_launch_slot))
			}
			
			// Qt lines 1702-1707: Extract fields EXACTLY as Qt does
			val serverIp = launchSlot.optString("publicIp", "")
			val serverPort = launchSlot.optInt("port", 0)
			val privateIp = launchSlot.optString("privateIp", "")
			val handshakeKey = allocation.optString("handshakeKey", "")
			val launchSpec = allocation.optString("launchSpecification", "")
			val sessionId = allocation.optString("sessionId", "")

			/*
			 * VOCAB DUMP -- the allocator's own field names, free, every run.
			 *
			 * Ground truth, not guessing. `audioUpload` was found exactly this way: the
			 * server returns a grouped object we never send --
			 *   audioUpload { audioUploadEnabled, audioUploadSamplingFrequency,
			 *                 audioUploadNumChannels }
			 * -- and those three names then went into the request and are accepted. Any
			 * other group in the response we do not send is a candidate of the same
			 * quality, and it costs no session time to collect.
			 *
			 * Key PATHS and TYPES only, never values: this response carries the handshake
			 * key, session id and account-scoped data.
			 *
			 *   adb logcat | grep "VOCAB:"
			 * then diff against what buildRequestGameSpec() actually sends.
			 */
			logJsonVocabulary(allocation, "allocation")
			
			// Extract additional info (Qt lines 1734-1738)
			val timeLimit = allocation.optInt("timeLimit", 0)
			val startGameTimeout = allocation.optInt("startGameTimeout", 0)
			Log.d(TAG, "  timeLimit: $timeLimit minutes")
			Log.d(TAG, "  startGameTimeout: $startGameTimeout seconds")
			
			// Validate critical fields
			if (serverIp.isEmpty() || serverPort == 0 || launchSpec.isEmpty())
			{
				Log.e(TAG, "Allocation response missing critical fields:")
				Log.e(TAG, "  serverIp: '$serverIp'")
				Log.e(TAG, "  serverPort: $serverPort")
				Log.e(TAG, "  launchSpec length: ${launchSpec.length}")
				return@withContext AllocationResult(false, preferences.getString(R.string.gaikai_error_response_incomplete))
			}
			
			// Extract PSN wrapper type from private IP's last octet (Qt lines 1709-1722)
			var psnWrapperType = 0x01 // default fallback
			if (privateIp.isNotEmpty())
			{
				val lastOctet = privateIp.substringAfterLast('.')
				val octetValue = lastOctet.toIntOrNull()
				if (octetValue != null && octetValue in 0..255)
				{
					psnWrapperType = octetValue
					Log.d(TAG, "Private IP: $privateIp -> PSN wrapper type: 0x${psnWrapperType.toString(16).padStart(2, '0')}")
				}
			}
			
			Log.i(TAG, "Gaikai allocation successful")
			Log.i(TAG, "Time Limit: $timeLimit minutes")
			Log.i(TAG, "Start Timeout: $startGameTimeout seconds")
			Log.i(TAG, "PSN Wrapper Type: 0x${psnWrapperType.toString(16).padStart(2, '0')}")
			
			AllocationResult(
				success = true,
				message = "Success",
				serverIp = serverIp,
				serverPort = serverPort,
				handshakeKey = handshakeKey,
				launchSpec = launchSpec,
				sessionId = sessionId,
				psnWrapperType = psnWrapperType,
				mtuIn = selectedDatacenterPingResult.optInt("mtu_in", 1454),
				mtuOut = selectedDatacenterPingResult.optInt("mtu_out", 1254),
				rttMs = selectedDatacenterPingResult.optInt("rtt", 20)
			)
		}
		catch (e: PsPlusSubscriptionException)
		{
			// Re-throw specific exceptions so they bubble up to UI
			throw e
		}
		catch (e: PingTimeoutException)
		{
			// Re-throw ping timeout exception so it shows proper dialog
			throw e
		}
		catch (e: GaikaiAllocationException)
		{
			// Re-throw specific exceptions so they bubble up to UI
			throw e
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Gaikai allocation error", e)
			throw GaikaiAllocationException("Unexpected error: ${e.message}")
		}
	}
	
	private fun prepareLaunch(entitlementId: String): Boolean
	{
		val game = buildRequestGameSpec(entitlementId)
		val payload = JSONObject().put("requestGameSpecification", game)
		if (PADSPK_DECL && game.has("audioSettings"))
			payload.put("audioSettings", game.getJSONObject("audioSettings"))
		val result = cloudLaunch.prepare(lockProfile, virtType, authAsCloud, payload)
		val status = result.optInt("status", -1)
		if (status != 200)
		{
			step8ErrorDetails = "HTTP $status " + result.optString("error")
			return false
		}
		launchId = result.getString("launchId")
		val ids = result.getJSONObject("clientIds")
		gkClientId = ids.optString("gkClientId")
		ps3GkClientId = ids.optString("ps3GkClientId")
		streamServerClientId = ids.optString("streamServerClientId")
		return launchId.isNotBlank() && gkClientId.isNotBlank()
	}

	/**
	 * Step 8a: Get auth code
	 */
	private fun step8a_GetAuthCode(): Boolean?
	{
		try
		{
			// Build OAuth URL - matches Qt PSGaikaiStreaming::step8a_GetGkAuthCode()
			val params = mutableListOf(
				"response_type" to "code",
				"client_id" to gkClientId,
				"redirect_uri" to redirectUriUrl,
				"service_entity" to "urn:service-entity:psn",  // PSN not GK!
				"prompt" to "none",
				"duid" to duid
			)
			
			// Add service-specific parameters
			if (authAsCloud)
			{
				params.add("smcid" to "qlite")
				params.add("applicationId" to "qlite")
				params.add("mid" to "qlite")
				params.add("scope" to "id_token:psn.basic_claims kamaji:s2s.subscriptionsPremium.get id_token:duid id_token:online_id openid psn:s2s")
			}
			else // psnow
			{
				params.add("smcid" to "pc:psnow")
				params.add("applicationId" to "psnow")
				params.add("mid" to "PSNOW")
				params.add("scope" to "kamaji:commerce_native versa:user_update_entitlements_first_play kamaji:lists")
				params.add("renderMode" to "mobilePortrait")
				params.add("hidePageElements" to "forgotPasswordLink")
				params.add("displayFooter" to "none")
				params.add("disableLinks" to "qriocityLink")
				params.add("layout_type" to "popup")
				params.add("service_logo" to "ps")
				params.add("tp_psn" to "true")
				params.add("noEVBlock" to "true")
			}
			
			val query = params.joinToString("&") { (key, value) ->
				"$key=${URLEncoder.encode(value, "UTF-8")}"
			}
			
			val url = "$accountBaseUrl$oauthApiPath/oauth/authorize?$query"
			
			
			val headers = mapOf(
				"User-Agent" to userAgentString,
				"Cookie" to "npsso=$npssoToken"
			)
			
			val response = HttpClient.get(url, headers, followRedirects = false)
			
			if (response.statusCode != 302)
			{
				Log.e(TAG, "Step 8a failed: expected 302, got ${response.statusCode}")
				return null
			}
			
			val location = HttpClient.extractLocation(response.headers)
			if (location == null)
			{
				Log.e(TAG, "No Location header")
				return null
			}
			
			val codeRegex = Regex("[?&]code=([^&]+)")
			val match = codeRegex.find(location)
			gkCloudAuthCode = match?.groupValues?.get(1) ?: ""
			
			if (gkCloudAuthCode.isEmpty())
			{
				Log.e(TAG, "No code in redirect")
				return null
			}
			
			Log.d(TAG, "Step 8a: Got gkCloudAuthCode (${gkCloudAuthCode.length} chars)")
			return true
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Step 8a error", e)
			return null
		}
	}
	
	/**
	 * Step 8b: Get ps3GkClientId/streamServerClientId authorization code (serverAuthCode)
	 * Mirrors: PSGaikaiStreaming::step8b_GetPs3AuthCode()
	 */
	private fun step8b_GetServerAuthCode(): Boolean?
	{
		try
		{
			// Build OAuth URL - matches Qt PSGaikaiStreaming::step8b_GetPs3AuthCode()
			val params = mutableListOf(
				"response_type" to "code",
				"redirect_uri" to redirectUriUrl,
				"service_entity" to "urn:service-entity:psn",
				"prompt" to "none"
			)
			
			if (authAsCloud)
			{
				// PSCLOUD (PS5), and PS4 titles signed in the same way: Use streamServerClientId
				Log.d(TAG, "Step 8b: Using streamServerClientId for PSCLOUD")
				params.add("client_id" to streamServerClientId)
				params.add("smcid" to "qlite")
				params.add("applicationId" to "qlite")
				params.add("mid" to "qlite")
				params.add("scope" to "id_token:duid id_token:online_id openid oauth:create_authn_ticket_for_cloud_console_signin")
				params.add("duid" to duid)
			}
			else
			{
				// PSNOW (PS3/PS4): Use ps3GkClientId
				Log.d(TAG, "Step 8b: Using ps3GkClientId for PSNOW ($platform)")
				params.add("client_id" to ps3GkClientId)
				params.add("smcid" to "pc:psnow")
				params.add("applicationId" to "psnow")
				params.add("mid" to "PSNOW")
				
				// Platform-specific scope
				if (platform == "ps3")
				{
					params.add("scope" to "kamaji:commerce_native")
					// PS3: DO NOT include duid
				}
				else
				{
					// PS4
					params.add("scope" to "sso:none")
					params.add("duid" to duid)
				}
				
				params.add("renderMode" to "mobilePortrait")
				params.add("hidePageElements" to "forgotPasswordLink")
				params.add("displayFooter" to "none")
				params.add("disableLinks" to "qriocityLink")
				params.add("layout_type" to "popup")
				params.add("service_logo" to "ps")
				params.add("tp_psn" to "true")
				params.add("noEVBlock" to "true")
			}
			
			val query = params.joinToString("&") { (key, value) ->
				"$key=${URLEncoder.encode(value, "UTF-8")}"
			}
			
			val url = "$accountBaseUrl$oauthApiPath/oauth/authorize?$query"
			
			
			val headers = mapOf(
				"User-Agent" to userAgentString,
				"Cookie" to "npsso=$npssoToken"
			)
			
			val response = HttpClient.get(url, headers, followRedirects = false)
			
			if (response.statusCode != 302)
			{
				Log.e(TAG, "Step 8b failed: expected 302, got ${response.statusCode}")
				return null
			}
			
			val location = HttpClient.extractLocation(response.headers)
			if (location == null)
			{
				Log.e(TAG, "No Location header in Step 8b")
				return null
			}
			
			val codeRegex = Regex("[?&]code=([^&]+)")
			val match = codeRegex.find(location)
			val serverAuthCode = match?.groupValues?.get(1) ?: ""
			
			if (serverAuthCode.isEmpty())
			{
				Log.e(TAG, "No code in redirect for Step 8b")
				return null
			}
			
			// Set auth codes based on service type
			if (authAsCloud)
			{
				// PSCLOUD: Use serverAuthCode for streamServer, leave ps3AuthCode empty
				streamServerAuthCode = serverAuthCode
				ps3AuthCode = ""
				Log.d(TAG, "Step 8b: Got streamServerAuthCode (${streamServerAuthCode.length} chars)")
			}
			else
			{
				// PSNOW: Both ps3AuthCode AND streamServerAuthCode use the same code
				ps3AuthCode = serverAuthCode
				streamServerAuthCode = serverAuthCode
				Log.d(TAG, "Step 8b: Got ps3AuthCode (used for both, ${ps3AuthCode.length} chars)")
			}
			
			return true
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Step 8b error", e)
			return null
		}
	}
	
	private suspend fun lockLaunch(): JSONArray?
	{
		val codes = JSONObject().put("gkCloudAuthCode", gkCloudAuthCode)
			.put("ps3AuthCode", ps3AuthCode).put("streamServerAuthCode", streamServerAuthCode)
		repeat(MAX_LOCK_SESSION_RETRIES + 1) { attempt ->
			if (isCancelled()) return null
			val result = cloudLaunch.lock(launchId, if (attempt == 0) codes else null)
			val status = result.optInt("status", -1)
			if (status != 200)
			{
				val stage = result.optString("stage", "lock")
				throw GaikaiAllocationException("Cloud $stage failed (HTTP $status)")
			}
			if (result.optBoolean("lockAcquired")) return result.getJSONArray("datacenters")
			if (attempt < MAX_LOCK_SESSION_RETRIES)
			{
				onProgress?.invoke(preferences.getString(R.string.gaikai_progress_closing_old_session, attempt + 1))
				delay(result.optInt("pollFrequency", 10).coerceIn(1, 120) * 1000L)
			}
		}
		throw GaikaiAllocationException("Timed out waiting for the cloud session lock")
	}

	private fun chooseDatacenter(datacenters: JSONArray): String?
	{
		val available = (0 until datacenters.length()).mapNotNull { datacenters.optJSONObject(it) }
		if (available.isEmpty()) return null
		val preferred = if (serviceType == "pscloud") preferences.getCloudDatacenterPscloud()
			else preferences.getCloudDatacenterPsnow()
		val prior = if (serviceType == "pscloud") preferences.getCloudDatacentersJsonPscloud()
			else preferences.getCloudDatacentersJsonPsnow()
		val cached = runCatching { JSONArray(prior) }.getOrElse { JSONArray() }
		val measured = (0 until cached.length()).mapNotNull { cached.optJSONObject(it) }
			.filter { it.optInt("rtt") in 1..998 }.associateBy { it.optString("dataCenter") }
		val selected = if (preferred.isNotBlank() && !preferred.equals("Auto", ignoreCase = true)) {
			available.firstOrNull { it.optString("dataCenter") == preferred }
				?: throw GaikaiAllocationException("Selected datacenter '$preferred' is unavailable")
		} else {
			available.minBy { measured[it.optString("dataCenter")]?.optInt("rtt") ?: Int.MAX_VALUE }
		}

		// Sony's datacenter probe requires the launch key. Use a prior measurement when
		// available and the existing launch defaults otherwise, without saving synthetic RTTs.
		persistDatacenterPicker(datacenters, JSONArray())
		selectedDatacenter = selected.getString("dataCenter")
		selectedDatacenterPort = selected.getInt("port")
		val priorResult = measured[selectedDatacenter]
		val rtt = priorResult?.optInt("rtt", 20) ?: 20
		selectedDatacenterPingResult = JSONObject(selected.toString()).put("rtt", rtt)
			.put("rtts", JSONArray().put(rtt))
			.put("mtu_in", priorResult?.optInt("mtu_in", 1454)?.takeIf { it > 0 } ?: 1454)
			.put("mtu_out", priorResult?.optInt("mtu_out", 1254)?.takeIf { it > 0 } ?: 1254)
		datacenterSelection = JSONArray().put(selectedDatacenterPingResult)
		return selectedDatacenter
	}

	private fun persistDatacenterPicker(
		datacenters: JSONArray,
		pingResults: JSONArray,
		preferPrior: Boolean = false
	)
	{
		val priorJson = if (serviceType == "pscloud")
			preferences.getCloudDatacentersJsonPscloud()
		else
			preferences.getCloudDatacentersJsonPsnow()
		val merged = DatacenterPickerResults.merge(datacenters, pingResults, priorJson, preferPrior).toString()

		if (serviceType == "pscloud")
			preferences.setCloudDatacentersJsonPscloud(merged)
		else
			preferences.setCloudDatacentersJsonPsnow(merged)
		Log.i(TAG, "Saved merged datacenter picker results to settings")
	}
	
	/**
	 * Step 13: Allocate slot (with queued/data migration retry logic)
	 * Mirrors: PSGaikaiStreaming::step13_AllocateSlot() (Qt lines 1546-1688)
	 */
	/*
	 * ALLOCATION EXPERIMENT SELECTOR -- one field per run, no probing.
	 *
	 * This does NOT send extra requests. It changes ONE field in the real
	 * requestGameSpecification, so a run uses the ordinary launch route.
	 *
	 * Read the verdict from two log lines:
	 *   LAUNCHSPEC: fields=6 lens=[1/344/13/16/<body>/6]   <- did the allocator write MORE?
	 *   GRANT: lanes=[...] MONO(type1)=  PADSPK(types6-9)= <- did we get the mono lanes?
	 *
	 * BASELINE (2026-08-29, experiment 0):
	 *   LAUNCHSPEC: fields=6 lens=[1/344/13/16/5888/6]
	 *   GRANT: lanes=[0,2,3,4,5] count=5  MONO=no  PADSPK=no
	 *   (PS5 reference: body 9516 b64, lanes 0..9)
	 *
	 * GRANT is available ~2 s after connect -- type 1 starts unconditionally in
	 * the PS5 capture, so no gameplay is needed to judge a run.
	 *
	 * Candidates are Sony-sourced from the launchspec template in PS5 firmware
	 * block 0014d8045d, not guessed -- EXCEPT the "ds5"/"dualsense" spellings,
	 * which are guesses: the template only evidences xinput/ds3/ds4 and no PS5
	 * controller vocabulary exists anywhere in the firmware image.
	 *
	 * NOTE the Takion-side controller declaration is ALREADY maxed out and
	 * failing: the client sends 4x CONTROLLERCONNECTION type=6 (DUALSENSE)
	 * pre-STREAMINFO and still gets 5 lanes. Only the HTTP form below lands
	 * before the allocator seals the spec.
	 *
	 *   0 = baseline, unchanged
	 *   1 = connectedControllers: ["ds5"]
	 *   2 = connectedControllers: ["dualsense"]
	 *   3 = connectedControllers: ["ds4"]        (known-good token, control)
	 *   4 = controllers: ["d5"]                  (template shows ["d3"])
	 *   5 = audioEncoderProfile: "audio1"        (we always send "default")
	 *   6 = audioBypassModeEnabled: true
	 *   7 = audioResamplingEnabled: false
	 */
	/*
	 * RESULTS SO FAR (body = 5th field length, b64 chars):
	 *   0 baseline               body 5888   lanes [0,2,3,4,5] MONO=no
	 *     (reproduced twice, in separate sessions -- the length is STABLE,
	 *      which is what makes small deltas meaningful)
	 *   1 connectedControllers ["ds5"]   body 5848  (-40)  lanes unchanged
	 *     -> the allocator READ the field. First field ever shown to move the
	 *        sealed spec. Smaller, so "ds5" is probably not a valid token and
	 *        we replaced a longer default list with one short bad entry.
	 *   2 connectedControllers ["dualsense"]  body 5868  (-20)  lanes unchanged
	 *     -> different token, different body: the allocator PARSES the token,
	 *        it is not merely counting array entries. Still no mono lanes.
	 *        (Both shrank vs baseline, so the default list is longer than one
	 *         entry -- consistent with the template's ["xinput","ds3","ds4"].)
	 *
	 * audioEncoderProfile: the ONLY audioN token in the whole firmware image is
	 * "audio1" (2 hits). There is no audio2/audio3 anywhere.
	 *
	 * 2026-09-01 -- audioBypassModeEnabled (experiment 6) is PROMOTED to the next
	 * run. It was previously just a string carved out of a firmware config blob.
	 * We now have decrypted PS5 libSceAudioOut.sprx, and it contains a real
	 * internal function named sceAudioOutSetBypassMode (located by string xref at
	 * vaddr 0x12b8f; it logs its own name on the error path at source line 0x4bc,
	 * error codes 0x80261000 / 0x80261004). So the launchspec field name
	 * corresponds to an actual audio-routing entry point in the firmware rather
	 * than to an arbitrary token. See ../../PS5_LIBS_FINDINGS.md.
	 *
	 * That makes 6 the best-supported untested field we have. Run order from here:
	 *   6  audioBypassModeEnabled: true   <- firmware-corroborated name
	 *   3  connectedControllers ["ds4"]   <- CONTROL: calibrates the body oracle.
	 *      1 and 2 both shrank the body but by DIFFERENT amounts (-40 / -20), so
	 *      token content is parsed. We have never measured a KNOWN-GOOD single
	 *      token, so we cannot currently tell "invalid token" from "valid token,
	 *      shorter list". 3 supplies that reference point.
	 *   7  audioResamplingEnabled: false
	 *   5  audioEncoderProfile: "audio1"
	 *   4  controllers: ["d5"]
	 */
	/*
	 * ROOT-LEVEL allocation-body experiment (2026-09-04).
	 *
	 * remoteplay_server sub_189890 normalizes the LAUNCHSPEC. Its client-read key set is
	 * chiaki's launchspec verbatim (slotId, sessionId, requestGameSpecification,
	 * network{bwKbpsSent,bwLoss,mtu,rtt}, appSpecification, streamResolutions,
	 * videoCodec, dynamicRange) and the audio fields at the same level are:
	 *
	 *     audioChannels   audioSettings   audioChannelNumRP
	 *
	 * CORRECTION (2026-09-13): 0x189c9b does not read a client "avcap" field.
	 * It creates the literal value "avcap" and writes it under the generated
	 * videoSource and audioSource keys. avcap experiments 14-16 below are retained
	 * only as historical negative probes.
	 *
	 * audioChannelNumRP is type-checked as a NUMBER (cmp [rax+0x18], 3) and read
	 * as an int (vcvtsi2sd from [rax+0x28]): it is a channel COUNT. We are granted
	 * 5 lanes; the PS5 gets 10 (0-9, the mono pad lanes being 6-9).
	 *
	 * Earlier probes (ALLOC_EXPERIMENT 8-16) used spec.put(), putting these
	 * inside requestGameSpecification. The corrected 2026-09-15 audioSettings
	 * probe also put it at the /allocate body root; the allocator still returned
	 * only lanes 0,2,3,4,5. Request placement alone does not grant padspk.
	 *
	 *   1 = audioChannelNumRP: 10   2 = 4   3 = type probe ({} on a number field)
	 */
	/* Attach the full audio channel declaration to the cloud allocate request. */
	private val PADSPK_DECL = false

	/* Controlled cloud identity experiment. Keep the Portal HTTP user agent unchanged. */
	private val CLOUD_IDENTITY_MODEL = "ps5"
	private val CLOUD_IDENTITY_PLATFORM = "prospero"

	private val ALLOC_BODY_EXPERIMENT = 0

	/*
	 * protocolVersion sent in the /allocate requestGameSpecification.
	 * Must stay in step with CHIAKI_CLOUD_TAKION_VER (lib/include/chiaki/v23.h).
	 * 12 denies padspk (feature 10) at the allocator; 15..23 permit it.
	 */
	private val CLOUD_ALLOCATE_PROTOCOL_VERSION = 23

	private val ALLOC_EXPERIMENT = 0

	/*
	 * ============================================================
	 * NAME PROBE -- batch + bisect over the allocator's field namespace
	 * ============================================================
	 *
	 * DETECTOR (validated earlier this project, not assumed):
	 *   inside a NESTED object (audioStreamSettings / videoStreamSettings) the
	 *   allocator type-checks known fields but ignores unknown ones. So sending
	 *   a name with a deliberately wrong type ({} where a scalar belongs) gives:
	 *
	 *     name KNOWN    -> HTTP 400 {"code":400,"message":"Unable to process JSON"}
	 *     name UNKNOWN  -> HTTP 200, silently dropped
	 *
	 *   Binary, unambiguous, and it does not require the field to actually DO
	 *   anything -- only to exist in the schema. That is exactly what we need,
	 *   because we do not know the name yet.
	 *
	 *   Top level is loosely typed and will NOT produce a 400, which is why
	 *   candidates go inside audioStreamSettings. A field that only exists at
	 *   top level will therefore read as unknown here -- accepted limitation,
	 *   and the reason our target namespace is the audio object.
	 *
	 * WHY THIS IS WORTH RUNNING:
	 *   Three fields are now confirmed live -- connectedControllers (moves the
	 *   sealed body), language (visibly changes the game's language), and the
	 *   audio* fields we already send. The namespace is real and effective, so
	 *   enumerating it is not a fishing trip.
	 *
	 * PROCEDURE (bisect, ~6 launches per 64 names):
	 *   1. NAME_PROBE_START=0, NAME_PROBE_COUNT=64. Launch.
	 *   2. 400  -> at least one real name in [0,64). Halve COUNT, repeat.
	 *      200  -> all 64 are dead. START += 64, repeat.
	 *   3. Converge to COUNT=1. That name is in the schema.
	 *
	 *   A 400 means the SESSION WILL NOT START. That is the positive result,
	 *   not a bug -- the request is rejected before allocation, so it should not
	 *   consume anything.
	 *
	 * Set NAME_PROBE_START = -1 to disable entirely.
	 */
	/*
	 * CAPABILITY-TOKEN ORACLE -- the one namespace never tested for validation.
	 *
	 * Every probe so far has tested FIELD NAMES inside typed objects. `capabilities`
	 * is an ARRAY OF TOKENS and we have only ever put valid-looking values in it
	 * ("cronos", "cloudDrivenSenkushaTest", virtType). We do not know whether the
	 * allocator validates the tokens at all.
	 *
	 * That matters because a capability token is the natural shape for "this client
	 * can handle per-user mono audio / mixing-mode switching" -- a claim about the
	 * CLIENT rather than a request parameter, which is the one class of thing the
	 * field sweeps could never have found.
	 *
	 *   0 = off
	 *   1 = TYPE probe: push an object where a string belongs.
	 *       400 => the array is a typed string[] and IS parsed.
	 *       200 => not even the element type is checked.
	 *   2 = TOKEN probe: push a syntactically fine but meaningless token.
	 *       400 => tokens are validated against a whitelist. THE NAMESPACE IS
	 *              ENUMERABLE -- we can then hunt the audio capability by bisect,
	 *              exactly as the NAME_PROBE did for audioStreamSettings.
	 *       200 => unknown tokens are silently ignored; no oracle exists here and
	 *              the capability route is closed the same way the field route was.
	 *
	 * Run 2 first -- it is the decisive one. "cronos" is a known-good token that
	 * already returns 200, so a 400 on junk is unambiguous.
	 */
	/*
	 * CAP_PROBE = 3 candidate tokens, batched.
	 *
	 * PROVENANCE, stated honestly: there is NO Sony capability-token list anywhere.
	 * Searched 2.45M firmware strings ("capabilit*" -> 30 hits, all WebKit or UI
	 * localisation), all 275 3.20 library stubs, the allocation response, and both
	 * other open clients (Qt psgaikaistreaming.cpp, iOS Swift) -- every one carries
	 * only "cloudDrivenSenkushaTest" and "cronos". `additionalConfigForCronos`
	 * does ship empty, but the recovered Hermes program never reads or merges that
	 * key, so it is not evidence for a backend-supplied capability vocabulary.
	 * No console-side token list has been recovered.
	 *
	 * These tokens are therefore CONSTRUCTED. What makes them worth a run rather
	 * than noise is that each ROOT is real Sony audio vocabulary read out of the
	 * firmware or the server's own response -- padSpk / padJack / headphoneOutMode
	 * / 3d audio / hrtf / chat / routing / recMode / bypassMode all correspond to
	 * actual IPMI methods we decoded, and audioDownload is the symmetric
	 * counterpart of the server-authored audioUpload group. Only the token FORM is
	 * ours.
	 *
	 * Batched deliberately: one run tests all 48. A 400 means at least one is
	 * real and we bisect from there. Guessing is only expensive one-at-a-time.
	 */
	private val CAP_PROBE_NAMES = arrayOf(
		"audioDownload",
		"audioDownloadEnabled",
		"cloudDrivenAudioDownload",
		"padSpk",
		"padSpkAudio",
		"padSpkOutput",
		"padSpeakerAudio",
		"padSpeakerOutput",
		"padJack",
		"padJackAudio",
		"padHeadphone",
		"headphoneOutMode",
		"headphoneStatus",
		"headphoneDetect",
		"dynamicOutputMode",
		"audio3d",
		"threeDAudio",
		"hrtf",
		"assignHrtf",
		"chatAudio",
		"voiceChatAudio",
		"audioRouting",
		"audioRoutingMode",
		"audioMixMode",
		"audioMixingMode",
		"dynamicAudioMixing",
		"audioRecMode",
		"audioBypassMode",
		"monoAudio",
		"monoAudioChannels",
		"perUserAudio",
		"perUserAudioChannels",
		"multiUserAudio",
		"localMultiplayerAudio",
		"splitAudio",
		"privateAudio",
		"personalAudio",
		"userAudioChannels",
		"controllerAudio",
		"controllerSpeaker",
		"multiChannelAudio",
		"extendedAudioChannels",
		"audioChannelTypes",
		"supportedAudioChannelTypes",
		"dynamicAudioChannels",
		"cloudDrivenAudioTest",
		"cloudDrivenAudioMixing",
		"cloudDrivenChannelAlloc"
	)

	private val CAP_PROBE = 0
	private val NAME_PROBE_START = -1   // -3 = negative control, -2 = positive control, -1 = off, >=0 = probe slice  [DETECTOR VALIDATED: -2 => 400, -3 => 200. Slice [0,6) => 400 so >=1 of the six is real; audioSettings alone => 200, ruled out. Remaining: audioChannelSettings, audioChannelNumRP, mixToMain, profileEnumType, fecMode]
	private val NAME_PROBE_COUNT = 1

	/*
	 * Candidates follow Sony's observed naming conventions -- the max, preferred,
	 * supported and num prefixes, and the Enabled, Mode and Type suffixes.
	 * (Written out rather than globbed: an asterisk followed by a slash inside
	 *  a block comment closes it early and detonates the whole file.)
	 * Aimed at the five missing lanes:
	 * the mono downmix (type 1) and the four pad speakers (types 6-9).
	 */
	private val PROBE_NAMES = arrayOf(
		/*
		 * Slice [0,6) -- FIRMWARE-REAL launchspec keys, not guesses.
		 * remoteplay_server parses audioSettings -> audioChannels[].name via
		 * 0x21BC50 -> 0x1E69D0, the only code path that produces lane types 6-9.
		 * The question is whether the allocator knows these names in its REQUEST
		 * schema. audioChannels is deliberately omitted: it is already known-real,
		 * so a 400 caused by it would tell us nothing.
		 */
		"audioSettings", "audioChannelSettings", "audioChannelNumRP",
		"mixToMain", "profileEnumType", "fecMode",
		// --- mono / downmix (type 1 is controller-independent, so this class
		//     cannot be explained by any controller field) ---
		"monoEnabled", "monoAudioEnabled", "monoDownmixEnabled", "downmixEnabled",
		"audioDownmixEnabled", "monoMixEnabled", "enableMonoAudio", "monoChannelEnabled",
		"audioMonoEnabled", "downmixMode", "monoMode", "audioDownmixMode",
		// --- lanes / channel provisioning ---
		"audioLanes", "audioLaneCount", "maxAudioLanes", "numAudioLanes",
		"audioChannelCount", "numAudioChannels", "maxAudioStreams", "audioStreamCount",
		"additionalAudioChannels", "extraAudioChannels", "auxAudioChannels",
		"secondaryAudioEnabled", "multiChannelAudioEnabled", "audioChannelTypes",
		// --- pad / controller audio ---
		"padAudioEnabled", "padSpeakerEnabled", "controllerAudioEnabled",
		"controllerSpeakerEnabled", "speakerAudioEnabled", "padSpeakerAudioEnabled",
		"enablePadSpeaker", "enableControllerSpeaker", "padSpeakerChannels",
		"controllerSpeakerChannels", "numPadSpeakers", "maxPadSpeakers",
		"padAudioChannels", "controllerAudioChannels", "padSpeakerMode",
		"controllerAudioMode",
		// --- haptics siblings (haptics lanes we DO get -- their neighbours may
		//     name the speaker equivalent) ---
		"hapticsEnabled", "hapticsChannels", "numHapticsChannels", "maxHaptics",
		"hapticsMode", "hapticsAudioEnabled", "supportedHaptics",
		// --- capability-shaped ---
		"audioCapabilities", "controllerCapabilities", "padCapabilities",
		"supportedAudioChannelTypes", "supportedAudioFeatures", "audioFeatures",
		"clientAudioCapabilities", "deviceCapabilities",
		// --- pattern-mirrors of fields we KNOW exist ---
		"maxAudioLaneCount", "preferredAudioChannelTypes", "supportedAudioProfiles",
		"preferredAudioEncoderProfile", "supportedAudioEncoderProfiles",
		"maxControllerAudioChannels", "preferredNumberPadChannels"
	)

	/*
	 * Returns the probe's HTTP response when it SUCCEEDS, so the caller can use
	 * it as the real allocation instead of POSTing again.
	 *
	 * Learned the hard way: /allocate is state-changing. The first run probed
	 * `audioChannels`, got HTTP 200 with a full launchSpecification -- that WAS
	 * the session -- and the follow-up real POST then hit an already-allocated
	 * session and returned 500, killing the launch. An unvalidated field must
	 * therefore not cost the user their session: if the probe allocates, we keep
	 * that allocation (the junk value is ignored by definition, since being
	 * ignored is exactly what a 200 proves). Only a rejected probe falls through
	 * to a real allocation.
	 */
	/**
	 * Recursively log every key path and JSON type in a server response.
	 *
	 * Values are deliberately never logged -- allocation responses carry the
	 * handshake key, session id and account-scoped data. Paths and types are all
	 * we need: the point is to learn the allocator's vocabulary, and every name
	 * recovered here is Sony's own rather than one of our guesses.
	 */
	private fun logJsonVocabulary(obj: JSONObject, path: String)
	{
		val keys = obj.keys()
		while(keys.hasNext())
		{
			val k = keys.next()
			val v = obj.opt(k)
			val p = path + "." + k
			when(v)
			{
				is JSONObject ->
				{
					Log.i(TAG, "VOCAB: " + p + " : object(" + v.length() + ")")
					logJsonVocabulary(v, p)
				}
				is JSONArray ->
				{
					Log.i(TAG, "VOCAB: " + p + " : array[" + v.length() + "]")
					val first = if(v.length() > 0) v.opt(0) else null
					if(first is JSONObject) logJsonVocabulary(first, p + "[0]")
				}
				else -> Log.i(TAG, "VOCAB: " + p + " : " + (v?.javaClass?.simpleName ?: "null"))
			}
		}
	}

	private suspend fun step13_AllocateSlot(): JSONObject? = runCatching {
		// Build request body with game spec, datacenter, and network info (Qt lines 1558-1583)
		val body = JSONObject().put("dataCenter", selectedDatacenter)

		// See ALLOC_BODY_EXPERIMENT in the companion object: launchspec ROOT fields.
		when (ALLOC_BODY_EXPERIMENT)
		{
			1 -> body.put("audioChannelNumRP", 10)
			2 -> body.put("audioChannelNumRP", 4)
			3 -> body.put("audioChannelNumRP", JSONObject())
		}
		if (ALLOC_BODY_EXPERIMENT != 0)
			Log.i(TAG, "ALLOC_BODY_EXPERIMENT=" + ALLOC_BODY_EXPERIMENT + " applied to allocate body ROOT")
		
		// Network info from ping results
		val configuredBitrateKbps = if (serviceType == "pscloud")
		{
			preferences.getCloudBitratePscloud()
		}
		else
		{
			preferences.getCloudBitratePsnow()
		}
		val requestedBitrateKbps = if (preferences.isTvDevice()) configuredBitrateKbps.coerceAtMost(50_000) else configuredBitrateKbps

		val network = JSONObject()
		// TEST: cap this too. Gaikai may treat "sent" as server-to-client video bandwidth.
		network.put("bwKbpsSent", requestedBitrateKbps)
		network.put("bwLoss", 0.001)
		network.put("mtu", selectedDatacenterPingResult.optInt("mtu_in", 1454))
		network.put("rtt", selectedDatacenterPingResult.optInt("rtt", 25))
		network.put("port", selectedDatacenterPort)

		// This is the important one.
		// Do NOT advertise 200 Mbps if we want a 20 Mbps stream.
		network.put("bwKbpsReceived", requestedBitrateKbps)

		network.put("bwLossUpstream", 0)
		network.put("mtuUpstream", selectedDatacenterPingResult.optInt("mtu_out", 1254))
		body.put("network", network)

		Log.i(TAG, "Step 13: Requested receive bandwidth cap=${requestedBitrateKbps}kbps for serviceType=$serviceType platform=$platform")
		
		body.put("stateExecutionTime", 5974.7632)
		body.put("streamTestTime", 11262.8423)
		
		Log.d(TAG, "Step 13: Using network - RTT: ${network.getInt("rtt")}ms, MTU in: ${network.getInt("mtu")}, out: ${network.getInt("mtuUpstream")}")
		
		// Don't increment retry count here - only increment when we actually retry (matches Qt)
		Log.d(TAG, "Allocation attempt ${allocationRetryCount + 1}")

		val firstRequest = allocationRetryCount == 0
		val reply = cloudLaunch.connect(launchId, if (firstRequest) body else null,
			if (firstRequest) datacenterSelection else null)
		val status = reply.optInt("status", -1)
		if (allocationRetryCount > 0 && (status == 429 || status == 503))
		{
			if (isCancelled()) return@runCatching null
			if ((System.currentTimeMillis() - allocationWaitStartTime) / 1000 >= allocationMaxWaitSeconds)
				return@runCatching null
			delay(lastPollFrequency * 1000L)
			return@runCatching step13_AllocateSlot()
		}
		if (status != 200)
		{
			Log.e(TAG, "Cloud allocation failed (HTTP $status)")
			return@runCatching null
		}
		val allocation = reply.getJSONObject("allocation")

		// Check if we need to wait and retry (queued or data migration) - Qt lines 1616-1688
		val queued = allocation.optBoolean("queued", false)
		val dataMigration = allocation.optBoolean("dataMigration", false)
		val pollFrequency = allocation.optInt("pollFrequency", 15)  // Default 15 seconds (Qt line 1619)
		
		if (queued || dataMigration)
		{
			// Increment retry count when we actually need to retry (Qt line 1656)
			allocationRetryCount++
			
			// Initialize timer and calculate max wait time on first wait (Qt lines 1622-1639)
			if (allocationWaitStartTime == 0L)
			{
				allocationWaitStartTime = System.currentTimeMillis()
				
				// Calculate max wait time from waitTimeEstimate (multiply by 2 for safety, cap at 15 min, fallback to 5 min)
				val waitTimeEstimate = allocation.optInt("waitTimeEstimate", -1)
				if (waitTimeEstimate > 0)
				{
					allocationMaxWaitSeconds = waitTimeEstimate * 2  // Multiply by 2 for safety
					if (allocationMaxWaitSeconds > MAX_ALLOCATION_WAIT_SECONDS)
					{
						allocationMaxWaitSeconds = MAX_ALLOCATION_WAIT_SECONDS  // Cap at 15 minutes
					}
					Log.i(TAG, "Allocation queued/data migration. Using waitTimeEstimate: $waitTimeEstimate seconds (doubled to $allocationMaxWaitSeconds seconds for safety, max 15 min)")
				}
				else
				{
					allocationMaxWaitSeconds = DEFAULT_ALLOCATION_WAIT_SECONDS  // Fallback to 5 minutes
					Log.i(TAG, "Allocation queued/data migration. No waitTimeEstimate, using default: $allocationMaxWaitSeconds seconds (5 min)")
				}
			}
			
			val elapsedSeconds = (System.currentTimeMillis() - allocationWaitStartTime) / 1000
			
			// Check if we've exceeded max wait time (Qt lines 1643-1648)
			if (elapsedSeconds >= allocationMaxWaitSeconds)
			{
				Log.e(TAG, "Allocation wait timeout after $elapsedSeconds seconds (max: $allocationMaxWaitSeconds s)")
				return@runCatching null
			}
			
			lastPollFrequency = pollFrequency
			var waitTime = pollFrequency
			val remainingTime = allocationMaxWaitSeconds - elapsedSeconds
			if (waitTime > remainingTime)
			{
				waitTime = remainingTime.toInt()
			}
			
			// Build retry message with queue position or migration percentage (Qt lines 1656-1678)
			val retryMessage: String
			var queuePosition = -1
			if (dataMigration)
			{
				val migrationPercent = allocation.optInt("dataMigrationPercentageComplete", 0)
				retryMessage = preferences.getString(R.string.gaikai_progress_migrating_data, migrationPercent, allocationRetryCount)
				Log.i(TAG, "Data migration progress: $migrationPercent%")
			}
			else
			{
				// Extract queue position (prefer displayQueuePosition, fallback to queuePosition) - Qt lines 1664-1669
				if (allocation.has("displayQueuePosition"))
				{
					queuePosition = allocation.optInt("displayQueuePosition", -1)
				}
				else if (allocation.has("queuePosition"))
				{
					queuePosition = allocation.optInt("queuePosition", -1)
				}
				
				// Build retry message with queue position if available (Qt lines 1672-1676)
				retryMessage = if (queuePosition >= 0)
				{
					preferences.getString(R.string.gaikai_progress_allocating_slot_queue, queuePosition, allocationRetryCount)
				}
				else
				{
					preferences.getString(R.string.gaikai_progress_allocating_slot_attempt, allocationRetryCount)
				}
			}
			
			Log.i(TAG, "Allocation queued/data migration. Waiting $waitTime seconds before retry (elapsed: $elapsedSeconds s, remaining: $remainingTime s, max: $allocationMaxWaitSeconds s, attempt: $allocationRetryCount)")
			Log.i(TAG, retryMessage)
			
			// Emit progress message (Qt line 1678)
			onProgress?.invoke(retryMessage)
			
			// Check cancellation before retry
			if (isCancelled()) {
				return@runCatching null
			}
			
			// Wait and retry (Qt lines 1682-1686)
			delay(waitTime * 1000L)
			Log.i(TAG, "Retrying allocation request...")
			return@runCatching step13_AllocateSlot()  // Recursive retry
		}
		
		// Allocation successful - reset retry counter (Qt lines 1690-1691)
		allocationRetryCount = 0
		Log.i(TAG, "✓ Slot allocated!")
		
		return@runCatching allocation
	}.getOrNull()
	
	/**
	 * Build request game spec - Matches Qt buildRequestGameSpec exactly
	 */
	private fun buildRequestGameSpec(entitlementId: String): JSONObject
	{
		val spec = JSONObject()
		
		// Get system timezone
		val tzOffset = TimeZone.getDefault().getOffset(System.currentTimeMillis())
		val offsetHours = tzOffset / 3600000
		val offsetMinutes = kotlin.math.abs((tzOffset % 3600000) / 60000)
		val timezoneStr = if (offsetHours >= 0) {
			"UTC+%02d:%02d".format(offsetHours, offsetMinutes)
		} else {
			"UTC-%02d:%02d".format(kotlin.math.abs(offsetHours), offsetMinutes)
		}
		
		// ============================================================================
		// COMMON FIELDS (apply to both PSCLOUD and PSNOW)
		// ============================================================================
		
	// Core game configuration
	spec.put("entitlementId", entitlementId)
	spec.put("npEnv", "np")
	
	// Game language is separate from the store/catalog locale.
	// Empty game-language override means "follow store locale".
	val chosenLocale = preferences.getCloudGameLanguage()
		.ifEmpty { preferences.getCloudStoreLocale() }

	val language = com.metallic.chiaki.cloudplay.CloudLocale.gaikaiLanguageForLocale(chosenLocale)

	Log.i(TAG, "Cloud game language: chosenLocale=$chosenLocale -> gaikaiLanguage=$language")

	spec.put("language", language)
	
	spec.put("cloudEndpoint", "https://cc.prod.gaikai.com")
	spec.put("redirectUri", redirectUriUrl)
		
		// Video Resolution (read from settings based on service type)
		val configuredResolution = if (serviceType == "pscloud")
		{
			preferences.getCloudResolutionPscloud()  // PSCloud supports up to 4K
		}
		else
		{
			preferences.getCloudResolutionPsnow()  // PSNOW supports up to 1080p
		}
		val resolution = preferences.cloudResolutionCap(configuredResolution)
		
		val resolutionSetting: String
		val clientWidth: Int
		val clientHeight: Int
		when (resolution) {
			720 -> {
				resolutionSetting = "720"
				clientWidth = 1280
				clientHeight = 720
			}
			1440 -> {
				resolutionSetting = "1440"
				clientWidth = 2560
				clientHeight = 1440
			}
			2160 -> {
				resolutionSetting = "2160"
				clientWidth = 3840
				clientHeight = 2160
			}
			else -> {
				resolutionSetting = "1080"
				clientWidth = 1920
				clientHeight = 1080
			}
		}
		spec.put("resolutionSetting", resolutionSetting)
		spec.put("clientWidth", clientWidth)
		spec.put("clientHeight", clientHeight)
		spec.put("adaptiveStreamMode", "resize")
		spec.put("useClientBwLadder", true)

		val configuredBitrateKbps = if (serviceType == "pscloud")
		{
			preferences.getCloudBitratePscloud()
		}
		else
		{
			preferences.getCloudBitratePsnow()
		}
		val requestedBitrateKbps = if (preferences.isTvDevice()) configuredBitrateKbps.coerceAtMost(50_000) else configuredBitrateKbps

		spec.put("bwKbpsSent", requestedBitrateKbps)
		spec.put("maxBitrateKbps", requestedBitrateKbps)
		spec.put("bitrateKbps", requestedBitrateKbps)

		Log.i(TAG, "Game spec requested bitrate=${requestedBitrateKbps}kbps")
		
		// Audio Upload (common)
		spec.put("audioUploadEnabled", true)
		spec.put("audioUploadNumChannels", 1)
		spec.put("audioUploadSamplingFrequency", 48000)
		
		// Input Configuration (common)
		spec.put("acceptButton", "X")
		
		// Protocol (common)
		spec.put("encryptionSupported", true)
		
		// Timezone (common) - automatically detected from system
		spec.put("summerTime", 0)
		spec.put("timeZone", timezoneStr)
		
		// HTTP User Agent (common)
		
		// Auth Codes (common - updated later in step 9)
		spec.put("gkCloudAuthCode", gkCloudAuthCode)
		
		// Accessibility (common): the player's settings (Settings > Accessibility), as libchiaki-core sends them
		spec.put("accessibilityMarqueeSpeed", 0)
		spec.put("accessibilityLargeText", preferences.cloudTextSize)
		spec.put("accessibilityBoldText", if(preferences.cloudBoldText) 1 else 0)
		spec.put("accessibilityContrast", if(preferences.cloudHigherContrast) 1 else 0)
		spec.put("accessibilityTtsEnable", if(preferences.cloudScreenReader) 1 else 0)
		spec.put("accessibilityTtsSpeed", preferences.cloudScreenReaderSpeed)
		spec.put("accessibilityTtsVolume", preferences.cloudScreenReaderVolume)
		
		// Capability Flags (common)
		/*
		 * TEST: flipped from false. A real field we have always sent as false and
		 * never varied.
		 *
		 * Worth one launch because the mono lanes the PS5 gets (type 1 plus types
		 * 6-9, all 1ch/48 kHz) fit "four party members plus own-voice" as neatly
		 * as they fit "one per pad slot" -- and the per-pad reading is inferred,
		 * never confirmed. A party-capable client might be provisioned the voice
		 * lanes. If the advertisement stays at 5 channels, that reading is dead
		 * too and partyCapability is inert.
		 */
		spec.put("partyCapability", false)
		spec.put("homesharing", false)
		spec.put("isFirstBoot", false)
		spec.put("isPlusMember", true)
		spec.put("parentalLevel", 0)
		spec.put("yuvCoefficient", "")
		
		// Common Capabilities
		val capabilitiesArray = JSONArray()
		/*
		 * The REAL capability tokens, recovered from libScePSNowGkp.sprx (the cloud
		 * client, "Gaikai Player v.13.7.2") by resolving the pointer array at
		 * 0x3C1E80 through DT_RELA. Build site 0x0AEB88 passes exactly three char*.
		 * We had been sending only the first; the other two are Sony's, not guesses.
		 */
		capabilitiesArray.put("cloudDrivenSenkushaTest")
		capabilitiesArray.put("kratos")
		capabilitiesArray.put("connectionTestCaching")

		/*
		 * takionProcotolSupportData  (Sony's own typo -- "Procotol" -- is the wire key)
		 *
		 * libScePSNowGkp sub_0AD430 @0x0AF3C1 builds this object in the ALLOCATE
		 * request and fills takionProtocolSupportedProtocols from the table at
		 * 0x394D20 (13 dwords, loop bound 0x34/4):
		 *     [9,10,11,13,14,15,16,17,18,19,20,21,23]
		 * which is byte-identical to the TAKIONPROTOCOLREQUEST offer list decoded from
		 * the real PS5 cloud capture.
		 *
		 * This matters because the allocator SEALS the launchspec during /allocate --
		 * i.e. it knows the client's protocol tier BEFORE any Takion negotiation. That
		 * is why forcing Takion 16 at handshake time never moved the lane list: the
		 * launchspec had already been written. We have never declared protocol support
		 * at all, which is consistent with always receiving the 5-lane grant.
		 */
		val takionProtocols = JSONArray()
		for (v in intArrayOf(9, 10, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 23))
			takionProtocols.put(v)
		val takionSupportData = JSONObject()
			.put("takionProtocolSupportedProtocols", takionProtocols)
			.put("takionProcotoolSupportedProtocolsCount", 13)
			.put("takionProcotoolSupportedProtocolsDefault", 9)
		spec.put("takionProcotolSupportData", takionSupportData)
		Log.i(TAG, "Declared PS5 Takion support list (13 entries, default=9) + 3 capability tokens")
		
		// ============================================================================
		// PSCLOUD (PS5) SPECIFIC FIELDS
		// ============================================================================
		if (serviceType == "pscloud") {
			// Video Configuration
			spec.put("videoEncoderProfile", "hw5.0")
			
			// Input Configuration
			/*
			 * TEST: declare ONLY ds5, instead of ds4 + ds5 + xinput.
			 *
			 * The lanes are a capability allocated at session start and then left
			 * idle until a game mixes to them (same as the haptics lanes). So the
			 * server decides "haptics yes, speaker no" for us from the allocation
			 * request -- and this is the ONLY field in that request that is
			 * (a) known-real (a type error returns 400, so it is in the schema),
			 * (b) sent before STREAMINFO, and (c) never varied in its CONTENTS.
			 *
			 * Hypothesis: the capability set is the INTERSECTION over declared pad
			 * types. xinput has rumble but NO SPEAKER. Declaring it would grant
			 * haptics (all three have it) and suppress the speaker lanes -- which
			 * is exactly the split we observe: four haptics lanes, zero speaker.
			 *
			 * We cannot see what the real PS5 declares (its allocation body is
			 * HTTPS; zero plaintext in either capture), but we do not need to:
			 * the question is whether removing xinput changes OUR grant.
			 */
			val controllers = JSONArray()
			controllers.put("ds4")
			controllers.put("ds5")
			controllers.put("xinput")
			spec.put("connectedControllers", controllers)

			/*
			 * PROBE: does input.controllers accept richer entries than bare strings?
			 *
			 * Every client sends the same string list in two places --
			 * connectedControllers and input.controllers -- and a junk STRING in
			 * either is silently ignored, so neither list validates its contents.
			 * But `input` is a separate object rather than a bare array, which is
			 * an odd shape for something that only ever holds a duplicate of the
			 * list next to it. If it were only a mirror there would be no reason
			 * for the wrapper.
			 *
			 * So the string form may be the degenerate case of a richer per-pad
			 * entry. The mono 48 kHz lanes (types 6-9) arrive as one per pad slot,
			 * which is exactly what a per-pad capability declaration would drive.
			 *
			 * connectedControllers keeps the known-good string form so the pads are
			 * still declared if the object form is rejected outright.
			 *
			 * Reading the result:
			 *   named 400        -> the object form IS parsed; we have a live schema
			 *   silent + 5 chans -> ignored like everything else
			 *   MORE channels    -> the answer
			 */
			/*
			 * H3 (object-form input.controllers) is PARKED, not abandoned.
			 *
			 * With the object form live, a session that asked maxAudioChannels
			 * "7.1.4" came back with ONE 2ch alternative instead of the known-good
			 * four (12/8/6/2). Reverting to the string form isolates whether that
			 * shape change is what cost us the 12-channel bed.
			 *
			 * If the string form restores 12ch, the object form is not merely
			 * ignored -- it is parsed and consequential, which is the first
			 * evidence any controller declaration reaches the audio grant. Flip
			 * H3_OBJECT_CONTROLLERS to re-test deliberately, one variable at a time.
			 */
			val H3_OBJECT_CONTROLLERS = false  // OFF: result recorded (object accepted, ladder 4, no mono lanes). Leaving it ON sends input.controllers as ONE object instead of the string list, which appears to break pad registration.
			val inputObj = JSONObject()
			if (H3_OBJECT_CONTROLLERS) {
				val richControllers = JSONArray()
				richControllers.put(JSONObject().apply {
					put("type", "dualsense")   // was "ds5" -- WRONG token; chiaki-ng-cloud confirms "dualsense"
					put("id", 0)
					/*
					 * SPEAKER-KEY SWEEP (2026-08-31).
					 *
					 * The object form is accepted -- with the correct token the
					 * profileHeader ladder stays at 4, so unknown keys inside the
					 * object are tolerated without a 400. That lets us test many
					 * spellings of the pad-speaker capability in ONE run: we only
					 * care about the positive case (lanes 6-9 appear), and if it
					 * fires we bisect to find which key did it.
					 *
					 * "speaker" alone was tested and does NOT grant the lanes.
					 */
					put("speaker", true)
					put("padSpeaker", true)
					put("padspk", true)
					put("padSpk", true)
					put("spk", true)
					put("speakerEnabled", true)
					put("padSpeakerEnabled", true)
					put("hasSpeaker", true)
					put("speakerSupported", true)
					put("audioOut", true)
					put("padAudio", true)
					put("audioOutput", true)
					put("monoAudio", true)
					put("controllerSpeaker", true)
					put("haptics", true)
					put("triggerEffects", true)
					put("motion", true)
					put("touchpad", true)
					put("lightbar", true)
					put("mic", true)
				})
				inputObj.put("controllers", richControllers)
				Log.i(TAG, "CONTROLLER PROBE: input.controllers sent as OBJECTS")
			} else {
				inputObj.put("controllers", controllers)
				Log.i(TAG, "input.controllers sent as STRINGS (baseline shape)")
			}
			spec.put("input", inputObj)
			
			// Device/Platform Info
			spec.put("model", CLOUD_IDENTITY_MODEL)
			spec.put("platform", CLOUD_IDENTITY_PLATFORM)
			Log.i(TAG, "CLOUD IDENTITY: model=$CLOUD_IDENTITY_MODEL, platform=$CLOUD_IDENTITY_PLATFORM")
			
			// Protocol Settings
			spec.put("gaikaiPlayer", "16.4.0")
			/*
			 * The ALLOCATE-request protocolVersion, distinct from the Takion version
			 * negotiated later on the wire. This is the number the allocator has when
			 * it AUTHORS the launchspec -- including the audio lane list.
			 *
			 * The padspk gate is isValid(feature 10, version). Feature 10 is DENIED
			 * at category 12 (mask 0xDF rejects f >= 8) and permitted at 15..23. So
			 * while this said 12, the allocator would emit a lane list with no padspk
			 * no matter what Takion negotiated afterwards -- which is exactly the
			 * "5 lanes at every Takion version" result (12, 16, 19, 23 all tested).
			 *
			 * The real PS5 does not offer 12 at all (capture offers 9,10,11,13..21,23).
			 * Keep this in step with CHIAKI_CLOUD_TAKION_VER in lib/include/chiaki/v23.h.
			 */
			spec.put("protocolVersion", CLOUD_ALLOCATE_PROTOCOL_VERSION)
			
			// Auth Codes
			spec.put("ps3AuthCode", "")
			spec.put("streamServerAuthCode", streamServerAuthCode)
			
			// Capabilities
			capabilitiesArray.put("cronos")
			
			// Video Stream Settings (PSCLOUD only)
			val videoStreamSettings = JSONObject()
			videoStreamSettings.put("clientHeight", clientHeight)
			// The first-party cloud client's GetVideoStreamSettings HARDCODES
			// supportedMaxResolution=2160 (0x870) regardless of the display, and that
			// capability claim is what makes the allocator author the 4K/1440 ladder.
			// We were reporting our own height, capping ourselves. Declare full support;
			// preferredMaxResolution stays the height we actually want to receive.
			// ...but only when we actually want 1440p / 4K. Claiming 2160 for a 720p/1080p request made the server
			// send 3840x2160 anyway: a decoder configured for the requested size (an Amlogic TV here) took 14 frames,
			// output none and stalled — audio only, no picture. So never claim more than we are set up to receive.
			// Prefer HEVC / HDR: request exactly like the PS5's own GKP client (CLOUD_BLADE_GENERATION_CAPABILITIES):
			// supportedMaxResolution is ALWAYS 2160 there, preferredMaxResolution carries the user's choice, and both
			// hevc_hw4 + avc_hw4 are offered (the firmware has no other codec tokens; "hw5.0" is the client profile).
			// Claiming only 1080 kept the allocator on the AVC ladder; offering only hevc_hw4 found no datacenter.
			// HDR only at 1440p / 4K: at 1080p Sony sent H.264 SDR even with HEVC + HDR requested (tested 2026-10-17),
			// so "Prefer HEVC" is gone too (1440p / 4K claim 2160 below and get HEVC anyway)
			val hdr = preferences.cloudHdr && clientHeight >= 1440
			val preferHevc = hdr
			videoStreamSettings.put("supportedMaxResolution", if (preferHevc || clientHeight >= 1440) 2160 else clientHeight)
			val videoProfiles = JSONArray()
			videoProfiles.put("hevc_hw4")
			videoProfiles.put("avc_hw4")
			videoStreamSettings.put("supportedVideoEncoderProfiles", videoProfiles)
			// HDR exactly as a working client sends it (launch_spec.cpp): capital "HDR", plus top-level codec/range below
			videoStreamSettings.put("supportedDynamicRange", if (hdr) "HDR" else "sdr")
			videoStreamSettings.put("preferredMaxResolution", clientHeight)
			videoStreamSettings.put("preferredDynamicRange", if (hdr) "HDR" else "sdr")
			if (hdr) {
				spec.put("videoCodec", "hevc")
				spec.put("dynamicRange", "HDR")
			} else if (preferHevc) {
				// the working client's codec field (it sends it with HDR); for Prefer HEVC ask for HEVC explicitly too
				spec.put("videoCodec", "hevc")
			}
			videoStreamSettings.put("preferredMaxBitrate", requestedBitrateKbps / 1000)
			videoStreamSettings.put("hqMode", 1)
			spec.put("videoStreamSettings", videoStreamSettings)
			Log.w(TAG, "Cloud video request: ${clientWidth}x${clientHeight}, ${if (preferences.cloudHdr) "HDR" else "SDR"}, " +
				"profiles=${videoProfiles}, supportedMax=${videoStreamSettings.optInt("supportedMaxResolution")}, preferred=$clientHeight")
			
			// Audio Stream Settings (PSCLOUD only) - CRITICAL for PSCloud audio
			/*
			 * All THREE audio-channel fields must carry the layout enum together.
			 * The 12-channel result (log cloudpad-rx714.log, 2026-08-26) sent
			 * "7.1.4" in audioChannels, maxAudioChannels AND
			 * preferredNumberAudioChannels. Setting maxAudioChannels alone yields
			 * a single 2ch alternative -- max is only the ceiling; audioChannels
			 * and preferred select within it.
			 */
			val audioLayout = if (preferences.isTvDevice()) "2" else preferences.getCloudAudioLayout()
			spec.put("audioChannels", audioLayout)
			spec.put("audioEncoderProfile", "default")
			val audioStreamSettings = JSONObject()
			audioStreamSettings.put("audioEncoderProfile", "default")
			/*
			 * Layout ENUM, not a channel count: "2" -> 2ch, "5.1" -> 6ch,
			 * "7.1" -> 8ch, "7.1.4" -> 12ch (Atmos, 7+1+4). Passing a bare
			 * number like "12" throws a named 400 (numChannels is null), which
			 * is how the enum was discovered.
			 *
			 * 7.1.4 is the value that widened channel 0 to a 12-channel bed,
			 * measured at 2.86x bitrate and packet rate. Set back to "2" while
			 * documenting that result; restored here so pad-lane tests run under
			 * the same conditions as the PS5 capture.
			 *
			 * Note this controls channel 0's WIDTH only -- it has never produced
			 * the mono pad lanes (types 6-9), which are a separate grant.
			 */
			audioStreamSettings.put("maxAudioChannels", audioLayout)
			audioStreamSettings.put("preferredNumberAudioChannels", audioLayout)
			spec.put("audioStreamSettings", audioStreamSettings)
			Log.i(TAG, "Cloud audio layout request: $audioLayout")

			/*
			 * PADSPK: the declaration that produced TEN lanes on Remote Play.
			 *
			 * On RP the client authors the launchspec and the console accepts a
			 * full channel list; the two things that made it work were
			 *   - listing the ENTIRE set (the list REPLACES the defaults)
			 *   - "settings" as an ARRAY of profile alternatives, not an object
			 * (an object is a JSON type mismatch -> spec rejected -> "Nagare did
			 * not init!"). See PS5_PROGRESS.md section 22.
			 *
			 * On cloud the ALLOCATOR authors the launchspec, but it demonstrably
			 * builds it from what we request here (resolutions, codec and audio
			 * width all track the request). So offer it the same structure and
			 * see whether it emits padspk channels.
			 *
			 * Watch: HTTP status (400 = field/shape rejected, informative), the
			 * LAUNCHSPEC field-length line (did the allocator write MORE), and
			 * the STREAMINFO lane count.
			 */
			if (PADSPK_DECL)
			{
				/*
				 * 2026-09-11: same block as lib/src/launchspec.c, i.e. the shape
				 * that is proven CLEAN on local Remote Play (main enum 0 @ 64 kbit/s
				 * + padspk enum 5 @ 48 kbit/s, no voice, no explicit haptic,
				 * bitrate in KILOBITS). The earlier four-channel block sent here
				 * (section 25.5) carried bitrate 48000 = 48 Mbit/s per lane and an
				 * explicit haptic record; the allocator parsed it (+44 B) and only
				 * widened channel 0. This is the first cloud run of the corrected
				 * two-record shape.
				 */
				fun chan(name: String, ch: Int, rate: Int, spf: Int, kbps: Int, enumType: Int): JSONObject
				{
					val settings = JSONObject()
						.put("channels", ch)
						.put("sampleRate", rate)
						.put("samplesPerFrame", spf)
						.put("bitrate", kbps)
						.put("isRawPcm", false)
						.put("profileEnumType", enumType)
					return JSONObject()
						.put("name", name)
						.put("fecMode", 2)
						.put("settings", JSONArray().put(settings))
				}
				val audioSettings = JSONObject()
					.put("mixToMain", false)
					.put("audioChannels", JSONArray()
						.put(chan("main", 2, 48000, 480, 64, 0))
						.put(chan("padspk", 1, 48000, 480, 48, 5)))
				spec.put("audioSettings", audioSettings)
				Log.i(TAG, "PADSPK: audioSettings declaration attached (mixToMain=false, main enum0 64k + padspk enum5 48k)")
			}

			// ONE field per run. See ALLOC_EXPERIMENT in the companion object.
			when (ALLOC_EXPERIMENT)
			{
				1 -> spec.put("connectedControllers", JSONArray().put("ds5"))
				2 -> spec.put("connectedControllers", JSONArray().put("dualsense"))
				3 -> spec.put("connectedControllers", JSONArray().put("ds4"))
				4 -> spec.put("controllers", JSONArray().put("d5"))
				5 -> {
					spec.put("audioEncoderProfile", "audio1")
					audioStreamSettings.put("audioEncoderProfile", "audio1")
				}
				/*
				 * Top level, NOT inside audioStreamSettings: Sony's own template
				 * (firmware block 0014d8045d) places these next to
				 * minAllowedBitrate / badQualityBitrate, immediately before
				 * "launchSpecification" -- not in an audio sub-object.
				 */
				6 -> spec.put("audioBypassModeEnabled", true)
				7 -> spec.put("audioResamplingEnabled", false)
				/*
				 * 8-11: names taken from Sony's OWN cloud client,
				 * /system_ex/app/NPXS40074/gaikai-player.sprx (FW 12.40, 2026-09-03).
				 * That binary contains launchspec-shaped names we have never sent --
				 * audioChannelSettings, audioChannelNumRP, audioChannelType -- and,
				 * decisively, an array of four std::string channel-category names:
				 *
				 *     "main"  "voice"  "padspk"  "haptic"
				 *
				 * Those map straight onto the observed lanes: main = type 0,
				 * haptic = types 2-5, and padspk = the types 6-9 we have never been
				 * granted. audioChannels/maxAudioChannels only widen channel 0; this
				 * is the separate grant.
				 *
				 * Value shape is unknown, so 8-11 try the plausible ones. A 400 with a
				 * named error means the NAME is real and only the shape is wrong --
				 * that alone is the result worth having.
				 */
				8 -> spec.put("audioChannelSettings",
						JSONArray().put("main").put("voice").put("padspk").put("haptic"))
				9 -> spec.put("audioChannelSettings", "main,voice,padspk,haptic")
				10 -> audioStreamSettings.put("audioChannelSettings",
						JSONArray().put("main").put("voice").put("padspk").put("haptic"))
				11 -> spec.put("audioChannelNumRP", 4)
				/*
				 * 12-13: TYPE probe, using this codebase's proven oracle --
				 * a KNOWN field sent with the wrong type returns 400, an UNKNOWN
				 * field is silently ignored. Run 8 sent a well-formed array and got
				 * no 400 and no new lanes, which cannot distinguish "known but
				 * ignored" from "unknown". These do.
				 */
				12 -> spec.put("audioChannelSettings", JSONObject())
				13 -> spec.put("audioChannelNumRP", JSONObject())
				/*
				 * 14-16: historical "avcap" probes. Firmware re-read on 2026-09-13
				 * showed that 0x189c9b creates the literal source value "avcap" and
				 * writes it under videoSource/audioSource. It does not parse a client
				 * field of that name, so these cannot select the missing padspk reader.
				 *
				 * 14 remains useful only as a recorded allocator name probe.
				 */
				14 -> spec.put("avcap", JSONObject())
				15 -> spec.put("avcap", true)
				16 -> spec.put("avcap",
						JSONArray().put("main").put("voice").put("padspk").put("haptic"))
			}
			if (ALLOC_EXPERIMENT != 0)
				Log.i(TAG, "ALLOC_EXPERIMENT=$ALLOC_EXPERIMENT applied to requestGameSpecification")

			/*
			 * NAME PROBE injection. Each candidate goes in as a JSONObject --
			 * a deliberately wrong type -- inside audioStreamSettings, where the
			 * allocator type-checks. Known name => 400, unknown => ignored.
			 * See NAME_PROBE_START in the companion object.
			 */
			if (NAME_PROBE_START == -2)
			{
				/*
				 * POSITIVE CONTROL. Run this FIRST, before trusting any 200.
				 * maxAudioChannels is a known-real field, so an object value
				 * here MUST produce 400. If it returns 200 the detector is
				 * broken and every "all dead" result would be a false negative
				 * -- we would eliminate the whole namespace for nothing.
				 */
				audioStreamSettings.put("maxAudioChannels", JSONObject())
				Log.i(TAG, "NAME_PROBE: POSITIVE CONTROL (maxAudioChannels={}). " +
						"EXPECT 400. If this returns 200, the detector is dead " +
						"and no probe result can be trusted.")
			}
			else if (NAME_PROBE_START == -3)
			{
				/*
				 * NEGATIVE CONTROL. The positive control (-2) only proves the
				 * server rejects a KNOWN field with a wrong type. If it rejects
				 * an UNKNOWN one identically, a 400 carries no information and
				 * the whole name-probe method is void. This name cannot exist.
				 */
				audioStreamSettings.put("zzqNotARealFieldXyzzy", JSONObject())
				Log.i(TAG, "NAME_PROBE: NEGATIVE CONTROL (zzqNotARealFieldXyzzy={}). " +
						"EXPECT 200. A 400 here means unknown fields are rejected too " +
						"and no 400 from any slice can be trusted.")
			}
			else if (NAME_PROBE_START >= 0)
			{
				val lo = NAME_PROBE_START
				val hi = minOf(lo + NAME_PROBE_COUNT, PROBE_NAMES.size)
				for (i in lo until hi)
					audioStreamSettings.put(PROBE_NAMES[i], JSONObject())
				Log.i(TAG, "NAME_PROBE: injecting [$lo,$hi) of ${PROBE_NAMES.size} -> " +
						PROBE_NAMES.slice(lo until hi).joinToString(","))
				Log.i(TAG, "NAME_PROBE: 400 = at least one REAL name in this slice; " +
						"200 = all dead, advance START to $hi")
			}
		}
		// ============================================================================
		// PSNOW (PS3/PS4) SPECIFIC FIELDS
		// ============================================================================
		else {
			// Audio Configuration
			spec.put("audioChannels", "2.1")
			spec.put("audioEncoderProfile", "default")
			
			// Video Configuration
			spec.put("videoEncoderProfile", "hw4.1")
			
			// Input Configuration
			val controllers = JSONArray().put(if (orbisTest) "ds4" else if (ps5ClientOnKratos) "dualsense" else "xinput")
			spec.put("connectedControllers", controllers)
			val inputObj = JSONObject()
			inputObj.put("controllers", controllers)
			spec.put("input", inputObj)

			// Device/Platform Info
			spec.put("model", if (orbisTest) "ps4" else if (ps5ClientOnKratos) "ps5" else "WINDOWS")
			spec.put("platform", if (orbisTest) "orbis" else if (ps5ClientOnKratos) "prospero" else "PC")

			// Protocol Settings
			spec.put("gaikaiPlayer", if (orbisTest) "rp4p.2.5.3" else if (ps5ClientOnKratos) "16.4.0" else "12.5.0")
			spec.put("protocolVersion", if (orbisTest) 12 else if (ps5ClientOnKratos) 14 else 9)
			if (orbisTest)
				Log.i(TAG, "PS4 PROFILE: ps4/orbis, ORBIS_AGENT, DS4, rp4p.2.5.3, protocolVersion=12, full Takion ladder")
			else if (ps5ClientOnKratos)
				Log.i(TAG, "KRATOS PS5 PROFILE: ps5/prospero, DualSense, server-negotiated Takion/P-521, H.264 hw4.1")
			
			// Auth Codes
			spec.put("ps3AuthCode", ps3AuthCode)
			// (the same code both ways on the PS Now sign-in; only streamServerAuthCode on the cloud one)
			spec.put("streamServerAuthCode", streamServerAuthCode)
			
			// Capabilities — must match the virtType requested when fetching client IDs in
			// Step 0 (kratos/cronos/konan), or Gaikai rejects PS5 titles served via the psnow
			// entitlement flow with "noGameForEntitlementId" even though the entitlement is valid.
			capabilitiesArray.put(virtType)
		}
		
		when (CAP_PROBE)
		{
			1 -> {
				capabilitiesArray.put(org.json.JSONObject())
				Log.i(TAG, "CAP_PROBE=1 TYPE probe: object pushed into capabilities[]. 400 => array is parsed.")
			}
			3 -> {
				for (c in CAP_PROBE_NAMES) capabilitiesArray.put(c)
				Log.i(TAG, "CAP_PROBE=3 BATCH: " + CAP_PROBE_NAMES.size + " candidate tokens -> " +
						CAP_PROBE_NAMES.joinToString(","))
				Log.i(TAG, "CAP_PROBE=3: 400 => at least one is REAL, bisect. 200 => all dead.")
			}
			2 -> {
				capabilitiesArray.put("notARealCapabilityAtAll")
				Log.i(TAG, "CAP_PROBE=2 TOKEN probe: junk token in capabilities[]. " +
						"400 => tokens are whitelisted and the namespace is ENUMERABLE. " +
						"200 => unknown tokens ignored, capability route closed.")
			}
		}
		// Set capabilities (common, but content differs by service)
		spec.put("capabilities", capabilitiesArray)

		// Debug A/B for a PSN-backed cloud Player 2 (PSN_CLOUD_MULTIPLAYER_FINAL_HANDOFF_2026-10-18.md): the official
		// client always sends homeShare.accountIdList (decimal-string account ids) in the launch request; the test
		// predeclares P1 + P2 (A) or P1 only (B, the control) before /sessions/start. Only the mode and count are logged.
		// C = A plus a second controller entry at launch (connectedControllers / input.controllers), in the same order as
		// the accounts: the official serializer's only other launch-time correlation surface (12.20 GKP, by position).
		val homeShareMode = com.metallic.chiaki.cloudpadui.data.DebugFlags.homeShareTest
		if (homeShareMode == 1 || homeShareMode == 2 || homeShareMode == 3) {
			val accounts = com.metallic.chiaki.cloudpadui.data.Accounts
			val ids = JSONArray()
			accounts.mainId.takeIf { it.isNotBlank() }?.let { ids.put(it) }
			if (homeShareMode == 1 || homeShareMode == 3) {
				val p2 = accounts.player2()?.accountId?.takeIf { it.isNotBlank() && it != accounts.mainId }
				if (p2 != null) ids.put(p2)
				else Log.w(TAG, "homeShare test A: no Player 2 account (assign the second controller to another account) - P1 only")
			}
			spec.put("homeShare", JSONObject().put("accountIdList", ids))
			if (homeShareMode == 3) {
				// a second launch-time controller entry, same type as P1's, in both places the official request carries them
				fun twoOf(arr: JSONArray?): JSONArray? = arr?.takeIf { it.length() >= 1 }?.let { JSONArray().put(it.get(0)).put(it.get(0)) }
				twoOf(spec.optJSONArray("connectedControllers"))?.let { spec.put("connectedControllers", it) }
				spec.optJSONObject("input")?.let { input -> twoOf(input.optJSONArray("controllers"))?.let { input.put("controllers", it) } }
			}
			val label = when (homeShareMode) { 1 -> "A (P1 + P2)"; 2 -> "B (P1 only)"; else -> "C (P1 + P2, two controllers at launch)" }
			Log.w(TAG, "homeShare test $label: ${ids.length()} account id(s), " +
				"${spec.optJSONArray("connectedControllers")?.length() ?: 0} launch controller(s) declared")
		}

		return spec
	}
}
