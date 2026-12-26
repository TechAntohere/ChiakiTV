package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * A game's real icon, the one its PS5 tile shows: the catalog title's `localizedIcon0` (catalog/v2 titles/{id}/tmdb,
 * public, no account), not the store's MASTER art, which some games draw differently. Looked up by title id
 * ("PPSA08338" / "CUSA12345", from a product id or a console game), cached for a week (a miss for a day).
 */
object GameIcons {
    private const val TAG = "GameIcons"
    private const val PREFS = "game_icons_v1"
    private const val HIT_MS = 7L * 24 * 3600 * 1000
    private const val MISS_MS = 24L * 3600 * 1000
    private val titleIdPattern = Regex("([A-Z]{4}\\d{5})(?:_\\d{2})?")
    private val memory = ConcurrentHashMap<String, String>()   // title id -> url ("" = none)
    // a phone's Cloud library shows only these: more at once, so a page of them is in sooner
    private val gate = Semaphore(if (com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) 10 else 4)

    /** The title id in a product id ("EP9000-PPSA08338_00-..."), an entitlement id or a bare title id. */
    fun titleIdOf(id: String?): String? = id?.let { titleIdPattern.find(it)?.groupValues?.get(1) }

    /** Already known this run (or on disk): the icon, "" for none, null when it has to be looked up. */
    fun cached(ctx: Context, titleId: String): String? {
        memory[titleId]?.let { return it }
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(titleId, null) ?: return null
        val at = p.substringBefore('|').toLongOrNull() ?: return null
        val url = p.substringAfter('|', "")
        if (System.currentTimeMillis() - at > if (url.isEmpty()) MISS_MS else HIT_MS) return null
        memory[titleId] = url
        return url
    }

    /** The game's icon url, or null when the catalog has none (or didn't answer). */
    suspend fun icon(ctx: Context, titleId: String): String? {
        cached(ctx, titleId)?.let { return it.ifEmpty { null } }
        return gate.withPermit {
            cached(ctx, titleId)?.let { return@withPermit it.ifEmpty { null } }
            val url = withContext(Dispatchers.IO) { fetch(titleId) }
            if (url != null || lastAnswered) {
                memory[titleId] = url.orEmpty()
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(titleId, "${System.currentTimeMillis()}|${url.orEmpty()}").apply()
            }
            url
        }
    }

    /** Whether the last fetch got an answer (a miss worth remembering) rather than failing. */
    @Volatile private var lastAnswered = false

    private fun fetch(titleId: String): String? {
        lastAnswered = false
        val conn = (URL("https://m.np.playstation.com/api/catalog/v2/titles/${titleId}_00/tmdb").openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 6000
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            if (code == 404) { lastAnswered = true; return null }
            if (code !in 200..299) return null
            lastAnswered = true
            pick(JSONObject(conn.inputStream.bufferedReader().use { it.readText() }))
        } catch (e: Exception) {
            Log.w(TAG, "icon $titleId: ${e.javaClass.simpleName}")
            null
        } finally { conn.disconnect() }
    }

    /** localizedIcon0's url for the device's language, else its default language's, else any; else a plain icon0. */
    private fun pick(o: JSONObject): String? {
        o.optJSONObject("localizedIcon0")?.let { li ->
            val meta = li.optJSONObject("metadata")
            if (meta != null && meta.length() > 0) {
                val want = java.util.Locale.getDefault().toLanguageTag()
                val keys = meta.keys().asSequence().toList()
                val key = keys.firstOrNull { it.equals(want, true) }
                    ?: keys.firstOrNull { it.substringBefore('-').equals(want.substringBefore('-'), true) }
                    ?: li.optString("defaultLanguage").takeIf { it in keys } ?: keys.first()
                urlOf(meta.opt(key))?.let { return it }
            }
        }
        return urlOf(o.opt("icon0"))
    }

    private fun urlOf(v: Any?): String? = when (v) {
        is String -> v.takeIf { it.startsWith("http") }
        is JSONObject -> v.optString("url").takeIf { it.startsWith("http") }
        else -> null
    }
}
