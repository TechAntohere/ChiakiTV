package com.metallic.chiaki.cloudpadui.data

import com.metallic.chiaki.common.LogRedact
import android.content.Context
import android.util.Log
import com.metallic.chiaki.cloudplay.api.HttpClient
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.friends.Friend
import com.metallic.chiaki.friends.FriendsService
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * What the side menu's friend actions do, with the session manager calls libchiaki-core makes (its SessionInvitations,
 * PlayerSessions and CloudAssistedNavigation):
 *  - Join game: the friend's session for the game they're in (users/<id>/playerSessions, filtered by its title), read
 *    for room and its tokenizedPlayerGameIntent, which your PS5 joins with (a sendGameIntent command). Then Remote Play
 *    connects, as Quick launch does.
 *  - Invite to game: your own session for the game you're in (your presence names it), and an invitation to it.
 * Each returns the line the side menu shows.
 */
internal object FriendActions {
    private const val TAG = "FriendActions"
    private const val SM = "https://m.np.playstation.com/api/sessionManager"
    private const val FIELDS = "sessionId,createdTimestamp,maxPlayers,member(players),member(nonPsnPlayers),member(spectators)," +
        "supportedPlatforms,sessionName,leader,joinableUserType,invitableUserType,tokenizedPlayerGameIntent,tokenizedSpectatorGameIntent"

    /** A PS5 of yours that PSN can send commands to. */
    class Console(val id: String, val name: String, val duid: String)

    /** Set by Home: your PS5 (registered for Remote Play and known to PSN), and how to connect to it once joining. */
    @Volatile var homeConsole: (() -> Console?)? = null
    @Volatile var connect: ((String) -> Unit)? = null

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun headers(token: String) = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json",
        "Accept-Language" to java.util.Locale.getDefault().toLanguageTag())

    /** [accountId]'s game sessions for [titleId] (their ids). */
    private fun sessionsOf(token: String, accountId: String, titleId: String, platform: String): List<String> {
        val p = platform.ifBlank { "PS5" }
        val url = "$SM/v1/users/${enc(accountId)}/playerSessions?relatedCreatorNpTitleIdFilter=${enc(titleId)}" +
            "&platformFilter=${enc(p)}&deviceType=${enc(p)}"
        val r = HttpClient.get(url, headers(token))
        if (r.statusCode !in 200..299) { Log.w(TAG, "sessions of a player: ${r.statusCode}"); return emptyList() }
        val arr = runCatching { JSONObject(r.body).optJSONArray("playerSessions") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("sessionId")?.trim()?.ifEmpty { null } }
    }

    /** The sessions [ids] as the session manager describes them (the ids go in a header, as libchiaki-core does). */
    private fun readSessions(token: String, ids: List<String>): List<JSONObject> {
        if (ids.isEmpty()) return emptyList()
        val r = HttpClient.get("$SM/v1/playerSessions?fields=$FIELDS",
            headers(token) + ("X-PSN-SESSION-MANAGER-SESSION-IDS" to ids.take(10).joinToString(",")))
        if (r.statusCode !in 200..299) { Log.w(TAG, "read sessions: ${r.statusCode}"); return emptyList() }
        val arr = runCatching { JSONObject(r.body).optJSONArray("playerSessions") }.getOrNull() ?: JSONArray()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private fun players(s: JSONObject): List<String> {
        val ps = s.optJSONObject("member")?.optJSONArray("players") ?: return emptyList()
        return (0 until ps.length()).mapNotNull { ps.optJSONObject(it)?.optString("accountId")?.ifEmpty { null } }
    }

    /** Joins [f]'s game on your PS5, then connects to it. */
    suspend fun joinGame(ctx: Context, f: Friend): String = withContext(Dispatchers.IO) {
        val name = f.onlineId
        if (f.currentTitleId.isBlank()) return@withContext "$name isn't in a game you can join"
        val console = homeConsole?.invoke() ?: return@withContext "Joining needs your PS5: add it in Remote Play first"
        val prefs = Preferences(ctx)
        val token = runCatching { PsnTrophyTokenManager(prefs).getValidToken() }.getOrNull() ?: return@withContext "Sign in to PSN first"
        runCatching {
            val ids = sessionsOf(token, f.accountId, f.currentTitleId, f.currentPlatform)
            val sessions = readSessions(token, ids)
            if (sessions.isEmpty()) return@withContext "$name's game has no session you can join"
            val me = runCatching { FriendsService.fetchMyAccountId(token) }.getOrNull()
            val s = sessions.firstOrNull { it.optString("tokenizedPlayerGameIntent").isNotBlank() }
                ?: return@withContext "$name's session can't be joined from here"
            val who = players(s)
            val max = s.optInt("maxPlayers", 0)
            if (me != null && me in who) return@withContext "You're already in $name's game"
            if (max > 0 && who.size >= max) return@withContext "$name's game is full"
            when (val sent = ConsoleTitleLauncher.sendGameIntent(prefs, console.duid, "PS5", s.optString("tokenizedPlayerGameIntent"))) {
                is ConsoleTitleLauncher.Sent.Accepted -> {
                    // open Remote Play while the PS5 joins, as Quick launch does
                    withContext(Dispatchers.Main) { connect?.invoke(console.id) }
                    // followed in the background (logged), so the message shows at once
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { ConsoleTitleLauncher.follow(prefs, sent.commandId) }
                    "Joining $name in ${f.currentGame.ifBlank { "their game" }} on ${console.name}"
                }
                is ConsoleTitleLauncher.Sent.Refused -> "Couldn't join $name: PSN said ${sent.why}"
            }
        }.getOrElse { Log.w(TAG, "join: ${it.message}"); "Couldn't join $name: no answer from PSN" }
    }

    /** Invites [f] to the game you're in (your presence names it), on any of your devices. */
    suspend fun inviteToGame(ctx: Context, f: Friend): String = withContext(Dispatchers.IO) {
        val name = f.onlineId
        val token = runCatching { PsnTrophyTokenManager(Preferences(ctx)).getValidToken() }.getOrNull() ?: return@withContext "Sign in to PSN first"
        runCatching {
            val me = FriendsService.fetchMyAccountId(token) ?: return@withContext "Couldn't read your account from PSN"
            val mine = FriendsService.fetchPresences(token, listOf(me))[me]
            val title = mine?.titleId.orEmpty()
            if (title.isBlank()) return@withContext "Start a game first, then invite $name"
            val session = sessionsOf(token, me, title, mine?.platform.orEmpty()).firstOrNull()
                ?: return@withContext "Your game has no session to invite to"
            val body = JSONObject().put("invitations", JSONArray().put(JSONObject().put("to", JSONObject().put("accountId", f.accountId))))
            val r = HttpClient.post("$SM/v1/playerSessions/${enc(session)}/invitations", body.toString(),
                headers(token) + ("Content-Type" to "application/json; charset=utf-8"))
            if (r.statusCode in 200..299) "Invited $name to ${mine?.currentGame?.ifBlank { null } ?: "your game"}"
            else { Log.w(TAG, "invite: ${r.statusCode} ${LogRedact.text(r.body.take(200))}"); "Couldn't invite $name: PSN said HTTP ${r.statusCode}" }
        }.getOrElse { Log.w(TAG, "invite: ${it.message}"); "Couldn't invite $name: no answer from PSN" }
    }
}
