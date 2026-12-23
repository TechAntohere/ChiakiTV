package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.util.Log
import com.metallic.chiaki.cloudpadui.ui.PresenceKind
import com.metallic.chiaki.cloudplay.api.HttpClient
import com.metallic.chiaki.friends.PsnFriendsConstants
import org.json.JSONObject

/**
 * Your online status on PSN (Online, Busy, Appear offline), with the calls the PlayStation App makes (read from its own
 * code: userProfile's userSettings, group std:userProfile). Two settings, each `{"settingValue": true|false}`:
 * `busy` and `appearOffline`. Setting a status writes both: Busy = busy true, Appear offline = appearOffline true,
 * Online = both false. Blocking calls: run them off the main thread.
 */
internal object OnlineStatusApi {
    private const val TAG = "OnlineStatus"
    private val base = PsnFriendsConstants.PROFILE_BASE + "/me/userSettings/"

    private fun token(ctx: Context): String? =
        runCatching { com.metallic.chiaki.trophy.PsnTrophyTokenManager(com.metallic.chiaki.common.Preferences(ctx)).getValidToken() }.getOrNull()

    private fun headers(token: String) = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")

    /** One setting's value, or null when it couldn't be read. */
    private fun read(token: String, key: String): Boolean? {
        val r = runCatching { HttpClient.get(base + key, headers(token)) }.getOrNull() ?: return null
        if (r.statusCode !in 200..299) { Log.w(TAG, "read $key: ${r.statusCode}"); return null }
        val v = runCatching { JSONObject(r.body).opt("settingValue") }.getOrNull()
        return when (v) { is Boolean -> v; is String -> v.equals("true", true); else -> null }
    }

    /** Your status as PSN has it, or null (signed out, no network, PSN refused). */
    fun current(ctx: Context): PresenceKind? {
        val t = token(ctx) ?: return null
        val offline = read(t, "appearOffline")
        val busy = read(t, "busy")
        if (offline == null && busy == null) return null
        return when { offline == true -> PresenceKind.Offline; busy == true -> PresenceKind.Busy; else -> PresenceKind.Online }
    }

    /** Sets your status on PSN; true when both settings were accepted. */
    fun set(ctx: Context, kind: PresenceKind): Boolean {
        val t = token(ctx) ?: return false
        fun put(key: String, on: Boolean): Boolean {
            val r = runCatching {
                HttpClient.put(base + key, JSONObject().put("settingValue", on).toString(),
                    headers(t) + ("Content-Type" to "application/json"))
            }.getOrNull()
            val ok = r != null && r.statusCode in 200..299
            if (!ok) Log.w(TAG, "set $key=$on: ${r?.statusCode}")
            return ok
        }
        // the PS App's order: busy first, then appear offline
        val busyOk = put("busy", kind == PresenceKind.Busy)
        val offOk = put("appearOffline", kind == PresenceKind.Offline)
        return busyOk && offOk
    }
}
