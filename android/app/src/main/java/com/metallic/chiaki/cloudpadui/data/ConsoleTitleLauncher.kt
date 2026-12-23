package com.metallic.chiaki.cloudpadui.data

import com.metallic.chiaki.common.LogRedact
import android.util.Log
import com.metallic.chiaki.cloudplay.api.HttpClient
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Starts an installed game on a PS5 through PSN - the PS App's "start on console" (Cloud Assisted Navigation), the
 * same request libchiaki-core's TitleStart makes: POST a launchTitle command for the console's DUID, then poll the
 * command until it completes or fails. Quick launch sends it, then connects with Remote Play while the game starts.
 * Uses the same PS App sign-in as the installed-games list ([ConsoleGamesRepository] reads .../clients).
 */
object ConsoleTitleLauncher {
    private const val TAG = "TitleLaunch"
    private const val COMMANDS = "https://web.np.playstation.com/api/cloudAssistedNavigation/v2/users/me/commands"
    private const val FREQUENCY_HEADER = "x-psn-can-frequency-control"
    private const val DEADLINE_MS = 45_000L

    sealed class Sent {
        data class Accepted(val commandId: String) : Sent()
        data class Refused(val why: String) : Sent()
    }

    /** "PPSA01234_00" -> "PPSA01234" (the launch id has no _00 suffix). */
    fun launchId(titleId: String): String = titleId.trim().removeSuffix("_00")

    /** Sends the launch command (network: call off the main thread). Accepted = PSN queued it for the console. */
    suspend fun send(prefs: Preferences, duid: String, titleId: String): Sent = withContext(Dispatchers.IO) {
        runCatching {
            val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return@runCatching Sent.Refused("not signed in")
            val body = JSONObject().put("commandDetail", JSONObject()
                .put("platform", "PS5")
                .put("duid", duid)
                .put("commandType", "launchTitle")
                .put("parameters", JSONObject().put("titleIds", JSONArray().put(launchId(titleId)))))
            val r = HttpClient.post(COMMANDS, body.toString(), headers(token) + ("Content-Type" to "application/json"))
            val commandId = runCatching { JSONObject(r.body).optString("commandId").trim() }.getOrDefault("")
            Log.w(TAG, "launch ${launchId(titleId)}: HTTP ${r.statusCode}" + if (commandId.isNotEmpty()) " command accepted" else " ${LogRedact.text(r.body.take(200))}")
            if (r.statusCode in 200..299 && commandId.isNotEmpty()) Sent.Accepted(commandId)
            else Sent.Refused("HTTP ${r.statusCode}")
        }.getOrElse { Log.w(TAG, "launch failed: ${it.message}"); Sent.Refused(it.message ?: "no answer") }
    }

    /**
     * Follows an accepted command until it completes or fails (or [DEADLINE_MS]), at the pace PSN asks for.
     * Returns "completed", "failed" or "timed out"; every state change is logged.
     */
    suspend fun follow(prefs: Preferences, commandId: String): String = withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + DEADLINE_MS
        var state = "pending"
        while (System.currentTimeMillis() < until) {
            var waitMs = 2_000L
            runCatching {
                val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return@withContext "failed"
                val url = "$COMMANDS?platform=PS5&commandIds=${java.net.URLEncoder.encode(commandId, "UTF-8")}" +
                    "&includeFields=actions,commandDetail&commandStatus=executing,completed"
                val r = HttpClient.get(url, headers(token))
                r.headers.entries.firstOrNull { it.key.equals(FREQUENCY_HEADER, ignoreCase = true) }
                    ?.value?.firstOrNull()?.trim()?.toLongOrNull()?.let { waitMs = (it * 1000).coerceIn(1_000, 10_000) }
                val command = runCatching {
                    val root = JSONObject(r.body)
                    root.optJSONArray("commands")?.optJSONObject(0) ?: root.optJSONObject("command") ?: root
                }.getOrNull()
                val status = command?.optString("commandStatus").orEmpty()
                val action = command?.optJSONArray("actions")?.optJSONObject(0)?.optJSONObject("action")?.optString("actionType").orEmpty()
                val next = when {
                    status.equals("completed", true) -> "completed"
                    status.equals("failed", true) -> "failed"
                    action.equals("command", true) && state == "pending" -> "starting"
                    else -> state
                }
                if (next != state) { state = next; Log.w(TAG, "command state: $state") }
                if (state == "completed" || state == "failed") return@withContext state
            }.onFailure { Log.w(TAG, "poll failed: ${it.message}") }
            delay(waitMs.coerceAtMost((until - System.currentTimeMillis()).coerceAtLeast(0)))
        }
        Log.w(TAG, "command still $state after ${DEADLINE_MS / 1000} s")
        "timed out"
    }

    private fun headers(token: String) = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")

    /** Sends a [commandType] command with [parameters] to the console [duid] (what the PS App sends as a mobile client:
     *  libchiaki-core's CloudAssistedNavigation adds X-Psn-Can-Mobile-App-Type: PSAPP). */
    private suspend fun command(prefs: Preferences, duid: String, platform: String, commandType: String, parameters: JSONObject): Sent =
        withContext(Dispatchers.IO) {
            runCatching {
                val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return@runCatching Sent.Refused("not signed in")
                val body = JSONObject().put("commandDetail", JSONObject()
                    .put("platform", platform.ifBlank { "PS5" })
                    .put("duid", duid)
                    .put("commandType", commandType)
                    .put("parameters", parameters))
                val r = HttpClient.post(COMMANDS, body.toString(),
                    headers(token) + ("Content-Type" to "application/json") + ("X-Psn-Can-Mobile-App-Type" to "PSAPP"))
                val commandId = runCatching { JSONObject(r.body).optString("commandId").trim() }.getOrDefault("")
                Log.w(TAG, "$commandType: HTTP ${r.statusCode}" + if (commandId.isNotEmpty()) " command accepted" else " ${LogRedact.text(r.body.take(200))}")
                if (r.statusCode in 200..299 && commandId.isNotEmpty()) Sent.Accepted(commandId)
                else Sent.Refused(if (r.statusCode == 403) "refused" else "HTTP ${r.statusCode}")
            }.getOrElse { Log.w(TAG, "$commandType failed: ${it.message}"); Sent.Refused(it.message ?: "no answer") }
        }

    /** Joins a game session on the console: [gameIntent] is the session's tokenizedPlayerGameIntent (libchiaki-core's
     *  TitleStart::join, a sendGameIntent command). */
    suspend fun sendGameIntent(prefs: Preferences, duid: String, platform: String, gameIntent: String): Sent =
        command(prefs, duid, platform, "sendGameIntent", JSONObject().put("gameIntent", gameIntent))

    /** Joins a party on the console (home PS5 only: PSN forbids it on cloud consoles). libchiaki-core's join_party: a
     *  party command, type sessionSharing, data = {"sessionId":...} as text. */
    suspend fun joinParty(prefs: Preferences, duid: String, platform: String, sessionId: String): Sent =
        command(prefs, duid, platform, "party", JSONObject().put("type", "sessionSharing")
            .put("typeParams", JSONObject().put("data", JSONObject().put("sessionId", sessionId).toString())))
}
