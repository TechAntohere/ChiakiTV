package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import com.metallic.chiaki.cloudplay.api.HttpClient
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale
import java.io.File

/** PS5 installed games enriched with the account's names, artwork and last-played data. */
class ConsoleGamesRepository(context: Context, private val preferences: Preferences) {
    private val cacheFile = File(context.filesDir, "cloudpad-ui/cloudpad-console-games-v1.json").apply {
        parentFile?.mkdirs()
        val legacy = File(context.cacheDir, name)
        if (!exists() && legacy.exists()) runCatching { legacy.copyTo(this, overwrite = false) }
    }
    data class Target(val id: String, val nickname: String, val duid: String?)

    private companion object { const val TAG = "CloudPadQuickLaunch" }

    suspend fun fetch(targets: List<Target>): Map<String, List<Game>> = withContext(Dispatchers.IO) {
        if (targets.isEmpty()) return@withContext emptyMap()
        val epoch = Accounts.epoch
        val token = PsnTrophyTokenManager(preferences).getValidToken()
            ?: return@withContext loadCached(targets).also { android.util.Log.w(TAG, "quick launch: no PSN token") }
        val headers = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
        val clients = fetchClients(headers)
        if (clients.isEmpty()) return@withContext loadCached(targets).also { android.util.Log.w(TAG, "quick launch: PSN returned no PS5 clients") }
        val installedIds = clients.values.flatMap { it.titles }.map { it.id }.toSet()
        val metadata = fetchMetadata(headers, installedIds)
        val matched = matchTargets(targets, clients)
        android.util.Log.w(TAG, "quick launch: targets=${targets.size} clients=${clients.size} matched=${matched.size} " +
            "installed=${installedIds.size} metadata=${metadata.size}")
        val result = targets.associate { target ->
            val client = matched[target.id]
            val installed = client?.titles.orEmpty()
            target.id to
            installed.mapNotNull { title ->
                val meta = metadata[title.id] ?: return@mapNotNull null
                if (meta.category.lowercase(Locale.ROOT).endsWith("_app")) return@mapNotNull null
                if (meta.name.isBlank() || meta.imageUrl.isBlank()) return@mapNotNull null
                Game(
                    name = meta.name,
                    plat = title.platform.ifBlank { platformFromId(title.id) },
                    genre = genreFromCategory(meta.category),
                    hue = 0xFF243B59,
                    imageUrl = meta.imageUrl,
                    titleId = meta.id,
                    conceptId = meta.conceptId,
                    lastPlayedMs = meta.lastPlayedMs,
                    consoleDuid = client?.duid
                )
            }.sortedWith(compareByDescending<Game> { it.lastPlayedMs > 0L }.thenByDescending { it.lastPlayedMs }.thenBy { it.name.lowercase() })
        }
        // a profile switch meanwhile: the previous profile's games are not saved under the new one
        if (epoch != Accounts.epoch) return@withContext emptyMap()
        saveCached(result)
        result
    }

    fun loadCached(targets: List<Target>): Map<String, List<Game>> {
        if (!cacheFile.exists()) return emptyMap()
        return runCatching {
            val root = JSONObject(cacheFile.readText())
            targets.associate { target ->
                val a = root.optJSONArray(target.id) ?: JSONArray()
                target.id to List(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    Game(
                        name = o.optString("name"), plat = o.optString("plat"), genre = o.optString("genre"),
                        hue = o.optLong("hue", 0xFF243B59), imageUrl = o.optString("imageUrl"),
                        titleId = o.optString("titleId"),
                        conceptId = o.optLong("conceptId").takeIf { it > 0L },
                        lastPlayedMs = o.optLong("lastPlayedMs"),
                        consoleDuid = o.optString("consoleDuid").takeIf { it.isNotBlank() }
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun saveCached(games: Map<String, List<Game>>) {
        runCatching {
            val root = JSONObject()
            games.forEach { (id, list) ->
                root.put(id, JSONArray().apply { list.forEach { g -> put(JSONObject().apply {
                    put("name", g.name); put("plat", g.plat); put("genre", g.genre); put("hue", g.hue)
                    put("imageUrl", g.imageUrl); put("titleId", g.titleId); put("lastPlayedMs", g.lastPlayedMs)
                    g.conceptId?.let { put("conceptId", it) }
                    put("consoleDuid", g.consoleDuid ?: "")
                }) } })
            }
            cacheFile.writeText(root.toString())
        }
    }

    private data class Installed(val id: String, val platform: String)
    private data class Client(val duid: String, val name: String, val titles: List<Installed>)
    private data class Meta(
        val id: String,
        val name: String,
        val imageUrl: String,
        val category: String,
        val conceptId: Long?,
        val lastPlayedMs: Long
    )

    private fun fetchClients(headers: Map<String, String>): Map<String, Client> {
        val out = linkedMapOf<String, Client>()
        var offset = 0
        while (true) {
            val url = "https://web.np.playstation.com/api/cloudAssistedNavigation/v2/users/me/clients" +
                "?platform=PS5&includeFields=device,systemData&limit=10&offset=$offset"
            val response = HttpClient.get(url, headers)
            if (response.statusCode !in 200..299) return emptyMap()
            val clients = JSONObject(response.body).optJSONArray("clients") ?: JSONArray()
            for (i in 0 until clients.length()) {
                val client = clients.optJSONObject(i) ?: continue
                val duid = client.optString("duid").trim().lowercase(Locale.ROOT)
                if (duid.isBlank()) continue
                val titles = client.optJSONObject("systemData")?.optJSONObject("installedTitles")?.optJSONArray("titles")
                    ?: JSONArray()
                val installed = List(titles.length()) { index ->
                    val title = titles.optJSONObject(index) ?: JSONObject()
                    Installed(
                        id = normalizeId(title.optString("npTitleId").ifBlank { title.optString("titleId") }),
                        platform = title.optString("psPlatform").uppercase(Locale.ROOT)
                    )
                }.filter { it.id.isNotBlank() }
                out[duid] = Client(
                    duid = duid,
                    name = client.optJSONObject("device")?.optString("name").orEmpty().trim(),
                    titles = installed
                )
            }
            if (clients.length() < 10) break
            offset += clients.length()
        }
        return out
    }

    private fun matchTargets(targets: List<Target>, clients: Map<String, Client>): Map<String, Client> {
        val remaining = clients.values.toMutableSet()
        val result = linkedMapOf<String, Client>()
        targets.forEach { target ->
            target.duid?.trim()?.lowercase(Locale.ROOT)?.let(clients::get)?.let { client ->
                result[target.id] = client
                remaining.remove(client)
            }
        }
        targets.filter { it.id !in result }.forEach { target ->
            val sameTargetName = targets.count { it.nickname.equals(target.nickname, true) }
            val candidates = remaining.filter { it.name.equals(target.nickname, true) }
            if (sameTargetName == 1 && candidates.size == 1) {
                result[target.id] = candidates.single()
                remaining.remove(candidates.single())
            }
        }
        val unmatched = targets.filter { it.id !in result }
        if (unmatched.size == 1 && remaining.size == 1)
            result[unmatched.single().id] = remaining.single()
        return result
    }

    private fun fetchMetadata(headers: Map<String, String>, wanted: Set<String>): Map<String, Meta> {
        val out = linkedMapOf<String, Meta>()
        var offset = 0
        while (wanted.any { it !in out }) {
            val response = HttpClient.get(
                "https://m.np.playstation.com/api/gamelist/v2/users/me/titles?limit=50&offset=$offset",
                headers
            )
            if (response.statusCode !in 200..299) return emptyMap()
            val titles = JSONObject(response.body).optJSONArray("titles") ?: return emptyMap()
            if (titles.length() == 0) break
            var added = 0
            for (i in 0 until titles.length()) {
                val title = titles.optJSONObject(i) ?: continue
                val id = normalizeId(title.optString("titleId"))
                if (id.isBlank() || id in out) continue
                out[id] = Meta(
                    id = id,
                    name = title.optString("localizedName").ifBlank { title.optString("name") },
                    imageUrl = title.optString("localizedImageUrl").ifBlank { title.optString("imageUrl") },
                    category = title.optString("category"),
                    conceptId = title.optLong("conceptId").takeIf { it > 0L }
                        ?: title.optJSONObject("concept")?.optLong("id")?.takeIf { it > 0L },
                    lastPlayedMs = runCatching { Instant.parse(title.optString("lastPlayedDateTime")).toEpochMilli() }.getOrDefault(0L)
                )
                added++
            }
            offset += titles.length()
            if (titles.length() < 50 || added == 0) break
        }
        return out
    }

    private fun normalizeId(value: String): String = value.trim().uppercase(Locale.ROOT)
    private fun platformFromId(id: String): String = if (id.startsWith("PPSA")) "PS5" else "PS4"
    private fun genreFromCategory(category: String): String = when {
        category.contains("racing", true) -> "racing"
        category.contains("sport", true) -> "sports"
        else -> "action"
    }
}
