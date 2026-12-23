package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The games you've played, from PSN's game list (gamelist v2, the one the Home widgets read): each game's 16:9 art for
 * a screen's backdrop (the trophy list) and your play time with it (the Cloud hero's play time tag). BACKGROUND is the
 * hero backdrop, GAMEHUB_COVER_ART the finished wide key art when there's no separate background. Matched by name
 * (trophy lists and cloud games carry no title id of the list's). Read once and kept for half an hour.
 */
object GameBackdrops {
    private const val TAG = "GameBackdrops"
    private const val KEEP_MS = 30 * 60_000L
    private val wide = listOf("BACKGROUND", "GAMEHUB_COVER_ART")

    private class Played(val art: String?, val minutes: Long?, val platform: String?)

    private val lock = Mutex()
    @Volatile private var byName: Map<String, Played> = emptyMap()
    @Volatile private var readAt = 0L

    /** "Grand Theft Auto V (PS5)" / "GRAND THEFT AUTO V™" -> "grandtheftautov" */
    private fun key(name: String): String =
        com.metallic.chiaki.cloudpadui.ui.versionKey(name).replace(Regex("[^a-z0-9]"), "")

    private suspend fun all(ctx: Context): Map<String, Played> = lock.withLock {
        if (System.currentTimeMillis() - readAt > KEEP_MS || byName.isEmpty())
            runCatching { read(ctx) }.onFailure { Log.w(TAG, "game list: ${it.javaClass.simpleName}") }
                .getOrNull()?.let { byName = it; readAt = System.currentTimeMillis() }
        byName
    }

    /** [name]'s backdrop at 1280 x 720, or null (not a game you've played, or PSN didn't answer). */
    suspend fun find(ctx: Context, name: String): String? = withContext(Dispatchers.IO) {
        val url = all(ctx)[key(name)]?.art ?: return@withContext null
        url + (if ('?' in url) "&" else "?") + "w=1280&h=720&thumb=1"
    }

    /** Your minutes with [name] as PSN counts them, or null (never played, or PSN didn't answer). */
    suspend fun playMinutes(ctx: Context, name: String): Long? = withContext(Dispatchers.IO) {
        all(ctx)[key(name)]?.minutes
    }

    /** "PS5" / "PS4": the version of [name] its [playMinutes] are for (the one played last), or null. */
    suspend fun playedPlatform(ctx: Context, name: String): String? = withContext(Dispatchers.IO) {
        all(ctx)[key(name)]?.platform
    }

    /** [playedPlatform] if the list is already here, without any I/O. */
    fun peekPlatform(name: String): String? = byName[key(name)]?.platform

    /** The last 200 games played: name key -> their widest art and play time. */
    private fun read(ctx: Context): Map<String, Played> {
        val prefs = com.metallic.chiaki.common.Preferences(ctx.applicationContext)
        val token = com.metallic.chiaki.trophy.PsnTrophyTokenManager(prefs).getValidToken() ?: return emptyMap()
        val out = HashMap<String, Played>()
        for (offset in listOf(0, 100)) {
            val r = com.metallic.chiaki.cloudplay.api.HttpClient.get(
                "https://m.np.playstation.com/api/gamelist/v2/users/me/titles?limit=100&offset=$offset",
                mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
            if (r.statusCode !in 200..299) break
            val titles = JSONObject(r.body).optJSONArray("titles") ?: break
            for (i in 0 until titles.length()) {
                val t = titles.optJSONObject(i) ?: continue
                val images = t.optJSONObject("media")?.optJSONArray("images")
                val byType = (0 until (images?.length() ?: 0)).mapNotNull { images?.optJSONObject(it) }
                    .associate { it.optString("type") to it.optString("url") }
                val art = wide.firstNotNullOfOrNull { byType[it]?.takeIf(String::isNotBlank) }
                val minutes = runCatching { java.time.Duration.parse(t.optString("playDuration")).toMinutes() }.getOrNull()
                // newest first, so a game played on both consoles keeps the version played last
                val id = t.optString("titleId").uppercase()
                val played = Played(art, minutes, if (id.startsWith("PPSA")) "PS5" else if (id.startsWith("CUSA")) "PS4" else null)
                for (n in listOf(t.optString("localizedName"), t.optString("name"))) {
                    if (n.isNotBlank()) out.putIfAbsent(key(n), played)
                }
            }
            if (titles.length() < 100) break
        }
        return out
    }
}
