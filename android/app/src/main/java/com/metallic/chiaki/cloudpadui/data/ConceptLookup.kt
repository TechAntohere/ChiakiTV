package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * A game's store concept id from its title id (CUSA00900_00, PPSA01234_00), for the art lookups (CloudScrape works by
 * concept). PS4 games often come without one: PSN's played-games list leaves the concept out for many of them, and a
 * PS4 has no installed-games list at all, so their art never loaded. PSN's catalog answers it:
 * GET m.np.playstation.com/api/catalog/v2/titles/{titleId}/concepts. Remembered in memory and on disk (a title's concept
 * doesn't change); a title the catalog doesn't know is remembered as unknown for this run only.
 */
object ConceptLookup {
    private const val TAG = "ConceptLookup"
    private val memo = ConcurrentHashMap<String, Long>()
    private val unknown = ConcurrentHashMap.newKeySet<String>()

    /** Already known (no network): for a click handler that can't wait. */
    fun cached(titleId: String?): Long? {
        val id = titleId?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        return memo[if (id.contains('_')) id else id + "_00"]
    }

    suspend fun forTitle(ctx: Context, titleId: String?): Long? = withContext(Dispatchers.IO) {
        val id = titleId?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return@withContext null
        // the catalog wants the full id with its edition suffix
        val full = if (id.contains('_')) id else id + "_00"
        memo[full]?.let { return@withContext it }
        if (full in unknown) return@withContext null
        val prefs = ctx.applicationContext.getSharedPreferences("concept_by_title", Context.MODE_PRIVATE)
        prefs.getLong(full, 0L).takeIf { it > 0L }?.let { memo[full] = it; return@withContext it }
        val token = runCatching {
            com.metallic.chiaki.trophy.PsnTrophyTokenManager(com.metallic.chiaki.common.Preferences(ctx)).getValidToken()
        }.getOrNull() ?: return@withContext null
        val loc = Locale.getDefault()
        val country = loc.country.ifBlank { "US" }
        val language = "${loc.language.ifBlank { "en" }}-$country"
        val url = "https://m.np.playstation.com/api/catalog/v2/titles/${java.net.URLEncoder.encode(full, "UTF-8")}/concepts" +
            "?age=99&country=$country&language=$language"
        var answered = false
        val concept = runCatching {
            val r = com.metallic.chiaki.cloudplay.api.HttpClient.get(url, mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
            // only PSN's own "no such title" counts as unknown: a dropped connection or an expired sign-in left the game
            // without art until the app was restarted
            answered = r.statusCode in 200..299 || r.statusCode == 404
            if (r.statusCode !in 200..299) { Log.w(TAG, "$full -> HTTP ${r.statusCode}"); return@runCatching null }
            val body = r.body.trim()
            // an array of concepts, or an object holding one / a list
            val first: JSONObject? = when {
                body.startsWith("[") -> JSONArray(body).optJSONObject(0)
                else -> JSONObject(body).let { o -> o.optJSONArray("concepts")?.optJSONObject(0) ?: o.takeIf { it.has("id") } }
            }
            first?.optLong("id")?.takeIf { it > 0L }
        }.getOrNull()
        if (concept != null) {
            memo[full] = concept
            prefs.edit().putLong(full, concept).apply()
        } else if (answered) unknown += full
        Log.i(TAG, "$full -> ${concept ?: "no concept"}")
        concept
    }
}
