package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What you're playing now, from your own PSN status (basicPresences, the call the friends list makes for friends):
 * the game's name, title id and platform. The Remote Play tab reads it while it's on screen, at most every 25 s, so a
 * console card can say "In game" with that game's art and logo, and connecting to it shows the game (as quick launch).
 * PSN names the platform, not the console: it's matched to a console only when you have one of that kind.
 * Home reads it too: the game is first in its Recently played row while you're still in it ([latest]).
 */
object NowPlaying {
    private const val TAG = "NowPlaying"

    data class Info(val name: String, val titleId: String, val platform: String)

    var current by mutableStateOf<Info?>(null)
        private set

    /** The game last seen in [current] and when it was first seen there. Kept after it's closed: PSN's played list, which
     *  Home's row goes by, only gets the game once the console has closed it, and a bit later than this clears. */
    class Latest(val info: Info, val sinceMs: Long)
    var latest by mutableStateOf<Latest?>(null)
        private set

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var me: String? = null
    private var readAt = 0L

    /** Another profile: what the previous one was playing goes, and its account id is asked for again. Main thread. */
    fun reset() { current = null; latest = null; me = null; readAt = 0L }

    fun refresh(ctx: Context) {
        val epoch = Accounts.epoch
        val now = SystemClock.elapsedRealtime()
        if (readAt != 0L && now - readAt < 25_000L) return
        readAt = now
        val app = ctx.applicationContext
        io.launch {
            val info = runCatching {
                val token = com.metallic.chiaki.trophy.PsnTrophyTokenManager(com.metallic.chiaki.common.Preferences(app)).getValidToken()
                    ?: return@runCatching null
                val id = me ?: com.metallic.chiaki.friends.FriendsService.fetchMyAccountId(token)?.also { if (epoch == Accounts.epoch) me = it } ?: return@runCatching null
                val p = com.metallic.chiaki.friends.FriendsService.fetchPresences(token, listOf(id))[id] ?: return@runCatching null
                val plat = p.platform.uppercase()
                if (p.titleId.isBlank() || (plat != "PS5" && plat != "PS4")) null
                else Info(p.currentGame.ifBlank { "a game" }, p.titleId, plat)
            }.getOrElse { Log.w(TAG, "status: ${it.javaClass.simpleName}"); if (epoch == Accounts.epoch) readAt = 0L; return@launch }
            withContext(Dispatchers.Main) {
                if (epoch != Accounts.epoch) return@withContext
                // once per game, not on every read: a new value here puts Home's row in order again
                if (info != null && info.titleId != current?.titleId) latest = Latest(info, System.currentTimeMillis())
                current = info
            }
        }
    }

    /** A title id without the _00 edition suffix, upper case: presence and the console's game list spell them apart. */
    fun sameTitle(a: String?, b: String?): Boolean {
        fun n(s: String?) = s?.trim()?.uppercase()?.removeSuffix("_00").orEmpty()
        return n(a).isNotEmpty() && n(a) == n(b)
    }
}
