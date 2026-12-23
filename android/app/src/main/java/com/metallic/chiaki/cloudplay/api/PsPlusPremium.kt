package com.metallic.chiaki.cloudplay.api

import com.metallic.chiaki.common.LogRedact
import android.util.Log
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Can this PSN account stream from the cloud? The PlayStation Portal's checkPremiumStatus (Qmaster):
 *  1. `subscriptions/v2/users/me/premium/features/cloudgame` -> `authorization` true = cloud streaming allowed (Premium);
 *  2. otherwise `subscriptions/v2/users/me/services/pssubscriptions?days=1&useTiers=true`: an active, SUBSCRIBED PSPLUS
 *     service on TIER_10 (Essential) / TIER_20 (Extra) can upgrade; anything else has no PS Plus.
 * Two small requests at most. null = couldn't tell (network / unknown host): callers must then not block anything.
 * Logged at W as "PsPlusPremium" (the subscriptions host is still being confirmed, so two are tried in order).
 */
object PsPlusPremium {
    private const val TAG = "PsPlusPremium"
    // the Portal's base is https://{platform}.np.playstation.net/api/subscriptions; ps5.np.playstation.net presents
    // Sony's private PS5 CA, which Android doesn't trust, so m.np.playstation.com
    private val BASES = listOf(
        "https://m.np.playstation.com/api/subscriptions",
    )
    @Volatile private var workingBase: String? = null

    enum class Access { PREMIUM, UPGRADE, NONE }

    /** [planIds] = the plans that grant cloud streaming (cloudgameOwnerInfos[0].benefitPlanIds), Premium only. */
    class Status(val access: Access, val tier: String?, val planIds: List<String> = emptyList())

    /** Blocking (network): call off the main thread. */
    fun check(prefs: Preferences): Status? {
        val token = PsnTrophyTokenManager(prefs).getValidToken()
            ?: run { Log.w(TAG, "no mobile PSN token (trophy token exchange failed)"); return null }
        val auth = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
        for (base in workingBase?.let { listOf(it) } ?: BASES) {
            val feature = try { HttpClient.get("$base/v2/users/me/premium/features/cloudgame", auth) }
                catch (e: Exception) { Log.w(TAG, "cloudgame feature $base failed: ${e.message}"); continue }
            Log.w(TAG, "cloudgame feature $base HTTP ${feature.statusCode} ${LogRedact.text(feature.body.take(300))}")
            if (feature.statusCode !in 200..299) continue
            workingBase = base
            val json = runCatching { JSONObject(feature.body) }.getOrNull() ?: return null
            if (json.optBoolean("authorization", false)) {
                val plans = json.optJSONArray("cloudgameOwnerInfos")?.optJSONObject(0)?.optJSONArray("benefitPlanIds")
                val planIds = (0 until (plans?.length() ?: 0)).mapNotNull { plans?.optString(it)?.takeIf { id -> id.isNotBlank() } }
                Log.w(TAG, "cloud streaming plans: ${planIds.ifEmpty { listOf("-") }.joinToString()}")
                return Status(Access.PREMIUM, null, planIds)
            }
            return tierOf(base, auth)
        }
        Log.w(TAG, "no subscriptions host answered")
        return null
    }

    /** No cloud streaming: on Essential / Extra (upgrade) or no PS Plus at all. */
    private fun tierOf(base: String, auth: Map<String, String>): Status? {
        val response = try { HttpClient.get("$base/v2/users/me/services/pssubscriptions?days=1&useTiers=true", auth) }
            catch (e: Exception) { Log.w(TAG, "pssubscriptions failed: ${e.message}"); return Status(Access.NONE, null) }
        Log.w(TAG, "pssubscriptions HTTP ${response.statusCode} ${LogRedact.text(response.body.take(400))}")
        if (response.statusCode !in 200..299) return Status(Access.NONE, null)
        val services: JSONArray = runCatching {
            val body = response.body.trim()
            if (body.startsWith("[")) JSONArray(body)
            else JSONObject(body).let { it.optJSONArray("services") ?: it.optJSONArray("subscriptions") ?: JSONArray() }
        }.getOrDefault(JSONArray())
        for (i in 0 until services.length()) {
            val s = services.optJSONObject(i) ?: continue
            if (s.optString("type") != "PSPLUS") continue
            val state = s.optJSONObject("state")
            val tier = s.optJSONObject("currentTier")?.optString("tierLabel")
            val subscribed = state?.optBoolean("active", false) == true && state.optString("status") == "SUBSCRIBED"
            if (subscribed && (tier == "TIER_10" || tier == "TIER_20")) return Status(Access.UPGRADE, tier)
        }
        return Status(Access.NONE, null)
    }
}
