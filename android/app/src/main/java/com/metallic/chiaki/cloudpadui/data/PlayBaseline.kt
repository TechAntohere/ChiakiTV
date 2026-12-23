package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Duration

/**
 * The Recently Played widget's numbers for a cloud game just played, before PSN has them. PSN only records a session
 * (play time, sessions) a while after the server closes it, so the widget showed the old numbers or none.
 *
 * As a cloud stream connects, the game's stats as PSN has them now are fetched (the starting point: PSN can't have
 * counted this session yet, so it is never counted twice). Each session that ends adds one session and its length.
 * The widget shows starting point + added until PSN's own numbers reach that, then PSN's take over and this is
 * cleared. Remote Play isn't covered: the stream knows the console, not the game.
 */
internal object PlayBaseline {
    private const val FILE = "home_play_baseline"
    private const val KEY = "entry"
    private const val TAG = "PlayBaseline"

    /** [baseSessions] / [baseMinutes]: PSN's numbers before these sessions (-1 while not known yet: the fetch is
     *  running, or failed). [addedSessions] / [addedMs]: the sessions ended since, counted here. */
    class Entry(
        val name: String, val baseSessions: Int, val baseMinutes: Long,
        val addedSessions: Int, val addedMs: Long, val endedAt: Long
    ) {
        val known get() = baseSessions >= 0
        val sessions get() = baseSessions + addedSessions
        val minutes get() = baseMinutes + addedMs / 60_000L
    }

    var current by mutableStateOf<Entry?>(null)
        private set
    private var loaded = false
    /** Saved per profile: a cloud session one account is still counting isn't the next one's. */
    private fun key() = Accounts.mainId.let { if (it.isBlank()) KEY else "${KEY}_$it" }
    /** Another profile: its own saved count is read again. */
    fun reset() { current = null; loaded = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** True while the widget is showing numbers PSN hasn't confirmed yet (Home keeps checking PSN meanwhile). */
    val pending get() = current?.let { it.known && it.addedSessions > 0 } == true

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val s = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(key(), null) ?: return
        current = runCatching {
            val o = JSONObject(s)
            Entry(o.getString("name"), o.getInt("bs"), o.getLong("bm"), o.getInt("as"), o.getLong("am"), o.getLong("end"))
        }.getOrNull()?.takeIf { System.currentTimeMillis() - it.endedAt < 6 * 3600_000L }
    }

    private fun save(ctx: Context, e: Entry?) {
        current = e
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
        if (e == null) p.remove(key()) else p.putString(key(), JSONObject().put("name", e.name).put("bs", e.baseSessions)
            .put("bm", e.baseMinutes).put("as", e.addedSessions).put("am", e.addedMs).put("end", e.endedAt).toString())
        p.apply()
    }

    /** "Game Name™" and "game name" are the same game. */
    fun norm(s: String) = s.replace(Regex("[™®©]"), "").replace(Regex("\\s+"), " ").trim().lowercase()

    /** A cloud stream of [name] connected: fetch where PSN stands for it (kept if this game is already being counted). */
    fun sessionStarted(ctx: Context, name: String) {
        val app = ctx.applicationContext
        load(app)
        val cur = current
        if (cur != null && norm(cur.name) == norm(name) && cur.known) return
        save(app, Entry(name, -1, 0L, 0, 0L, System.currentTimeMillis()))
        val epoch = Accounts.epoch
        scope.launch {
            val base = runCatching { fetchStats(app, name) }
                .onFailure { Log.w(TAG, "starting point: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
            if (epoch != Accounts.epoch) return@launch
            val now = current ?: return@launch
            if (norm(now.name) != norm(name)) return@launch
            // not in PSN's list: never played before, it starts from nothing
            val (s, m) = base ?: (0 to 0L)
            save(app, Entry(now.name, s, m, now.addedSessions, now.addedMs, now.endedAt))
            Log.i(TAG, "starting point for \"$name\": $s sessions, $m min")
        }
    }

    /** The stream of [name] ended after [durationMs]: one more session, that much more time. */
    fun sessionEnded(ctx: Context, name: String, durationMs: Long) {
        val app = ctx.applicationContext
        load(app)
        val cur = current?.takeIf { norm(it.name) == norm(name) } ?: return
        save(app, Entry(cur.name, cur.baseSessions, cur.baseMinutes, cur.addedSessions + 1, cur.addedMs + durationMs.coerceAtLeast(0L),
            System.currentTimeMillis()))
    }

    /** PSN's game list came in: once its sessions for the game reach ours, its numbers are the real ones. */
    fun reconcile(ctx: Context, psnSessions: Map<String, Int>) {
        val cur = current ?: return
        val psn = psnSessions[norm(cur.name)]
        val caughtUp = cur.known && psn != null && psn >= cur.sessions
        val stale = System.currentTimeMillis() - cur.endedAt > 6 * 3600_000L
        if (caughtUp || stale) save(ctx.applicationContext, null)
    }

    /** The game's sessions and minutes in PSN's game list (the last 100 played), or null when it isn't there. */
    private fun fetchStats(ctx: Context, name: String): Pair<Int, Long>? {
        val prefs = com.metallic.chiaki.common.Preferences(ctx)
        val token = com.metallic.chiaki.trophy.PsnTrophyTokenManager(prefs).getValidToken() ?: throw IllegalStateException("no PSN token")
        val r = com.metallic.chiaki.cloudplay.api.HttpClient.get("https://m.np.playstation.com/api/gamelist/v2/users/me/titles?limit=100&offset=0",
            mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
        if (r.statusCode !in 200..299) throw IllegalStateException("game list ${r.statusCode}")
        val titles = JSONObject(r.body).optJSONArray("titles") ?: return null
        val want = norm(name)
        for (i in 0 until titles.length()) {
            val t = titles.optJSONObject(i) ?: continue
            val n = t.optString("localizedName").ifBlank { t.optString("name") }
            if (norm(n) != want) continue
            val minutes = runCatching { Duration.parse(t.optString("playDuration")).toMinutes() }.getOrDefault(0L)
            return t.optInt("playCount", 0) to minutes
        }
        return null
    }
}
