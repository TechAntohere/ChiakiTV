package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import com.metallic.chiaki.cloudplay.api.HttpClient
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.Locale

/** PSN account game-list recency, mapped back onto cloud catalog product identifiers. */
class CloudLastPlayedRepository(context: Context, private val preferences: Preferences) {
    private val cache = File(context.cacheDir, "cloudpad-psn-last-played-v1.json")
    private val titlePattern = Regex("(?:PPSA|CUSA|NP[A-Z]{2}|BLUS|BLES|BCUS|BCES)\\d{5}(?:_00)?", RegexOption.IGNORE_CASE)

    fun cached(games: List<CloudGame>): Map<String, Long> = mapGames(games, readCache())

    /** PSN's times; without a connection (or PSN not answering) the saved ones. */
    suspend fun refresh(games: List<CloudGame>): Map<String, Long> = try { fetch(games) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            android.util.Log.w("CloudLastPlayed", "PSN's list not read: ${e.javaClass.simpleName}")
            withContext(Dispatchers.IO) { cached(games) }
        }

    private suspend fun fetch(games: List<CloudGame>): Map<String, Long> = withContext(Dispatchers.IO) {
        val epoch = Accounts.epoch
        val token = PsnTrophyTokenManager(preferences).getValidToken() ?: return@withContext cached(games)
        val times = linkedMapOf<String, Long>()
        var offset = 0
        var pages = 0
        while (pages++ < 20) {
            val response = HttpClient.get(
                "https://m.np.playstation.com/api/gamelist/v2/users/me/titles?limit=50&offset=$offset",
                mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
            )
            if (response.statusCode !in 200..299) return@withContext cached(games)
            val titles = JSONObject(response.body).optJSONArray("titles") ?: return@withContext cached(games)
            if (titles.length() == 0) break
            for (i in 0 until titles.length()) {
                val o = titles.optJSONObject(i) ?: continue
                val id = normalize(o.optString("titleId"))
                val played = runCatching { Instant.parse(o.optString("lastPlayedDateTime")).toEpochMilli() }.getOrDefault(0L)
                if (id.isNotBlank() && played > 0L) times.putIfAbsent(id, played)
            }
            offset += titles.length()
            if (titles.length() < 50) break
        }
        // a profile switch meanwhile: this is the previous profile's list, not to be saved under the new one
        if (epoch != Accounts.epoch) return@withContext emptyMap()
        if (times.isNotEmpty()) writeCache(times)
        mapGames(games, if (times.isNotEmpty()) times else readCache())
    }

    private fun mapGames(games: List<CloudGame>, times: Map<String, Long>): Map<String, Long> = games.associate { game ->
        val ids = listOf(game.productId, game.entitlementId, game.storeProductId)
            .flatMap { value -> titlePattern.findAll(value).map { normalize(it.value) }.toList() }
        game.productId to (ids.maxOfOrNull { times[it] ?: 0L } ?: 0L)
    }

    private fun normalize(value: String): String {
        val v = value.trim().uppercase(Locale.ROOT)
        return if ((v.startsWith("PPSA") || v.startsWith("CUSA")) && !v.endsWith("_00")) "${v.substringBefore('-')}_00" else v.substringBefore('-')
    }

    private fun readCache(): Map<String, Long> = runCatching {
        val o = JSONObject(cache.readText())
        o.keys().asSequence().associateWith { o.optLong(it) }
    }.getOrDefault(emptyMap())

    private fun writeCache(times: Map<String, Long>) = runCatching {
        cache.writeText(JSONObject().apply { times.forEach { (id, time) -> put(id, time) } }.toString())
    }.getOrNull()
}
