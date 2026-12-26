package com.metallic.chiaki.cloudpadui.ui

import com.metallic.chiaki.common.LogRedact
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.list.TvLazyRow
import androidx.compose.runtime.key
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.data.Console
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.friends.Friend
import com.metallic.chiaki.friends.FriendsRepository
import com.metallic.chiaki.friends.FriendsResult
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import com.metallic.chiaki.trophy.TrophyMatcher
import com.metallic.chiaki.trophy.TrophyRepository
import com.metallic.chiaki.trophy.TrophyService
import com.metallic.chiaki.trophy.model.TrophyAccountSummary
import com.metallic.chiaki.cloudplay.api.HttpClient
import android.util.Log
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.Brush
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import com.metallic.chiaki.cloudpadui.data.Notices
import com.metallic.chiaki.trophy.model.TrophyTitleSummary
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.Locale

/*
 * Debug preview (Debug > "Preview: Home tab"): a Home tab before Remote Play and Cloud, PS5 style. For now its widgets:
 * consoles, trophies (large or small), online friends, controllers. The recently played row and "Remote Play or
 * Stream?" come next.
 */

/** Trophies and friends, fetched once and kept for 5 minutes, so switching tabs doesn't ask PSN again each time. */
internal object HomeWidgetData {
    var trophies by mutableStateOf<TrophyAccountSummary?>(null)
    var friends by mutableStateOf<List<Friend>?>(null)
    var signedOut by mutableStateOf(false)
    private var fetchedAt = 0L

    /** Another profile: nothing of the previous one's stays, and the new one's is loaded at once. Main thread. */
    fun reset() {
        trophies = null; friends = null; wishlist = null; wishlistLoaded = false
        lastPlayed = null; lastPlayedLoaded = false; localLatest = null
        signedOut = false
        fetchedAt = 0L; friendsLiveAt = 0L; restored = false
    }

    /** Bumped each time the app comes back on screen (after a stream, say): Home reloads what a session changes. */
    var returns by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    fun returned() { returns++ }
    /** The last [returns] Home reloaded for (its forced reload runs once per return, not per tab switch). */
    var handledReturns = 0

    /** [force]: ignore the 5-minute cache (back from a session: play time, sessions and trophies have changed). */
    suspend fun refresh(prefs: Preferences, force: Boolean = false) {
        if (!force && fetchedAt != 0L && SystemClock.elapsedRealtime() - fetchedAt < 5 * 60_000L) return
        fetchedAt = SystemClock.elapsedRealtime()
        // signed out: nothing cached, so signing in shows the widgets at once (it used to stick on "Sign in" for good)
        if (!prefs.hasNpssoToken()) {
            signedOut = true; fetchedAt = 0L
            // nothing of the signed-out account's left on screen or on the device
            lastPlayed = null; trophies = null; saveCache()
            return
        }
        signedOut = false
        val epoch = com.metallic.chiaki.cloudpadui.data.Accounts.epoch
        /** still the profile this load was started for */
        fun mine() = epoch == com.metallic.chiaki.cloudpadui.data.Accounts.epoch
        // the token once first (a fresh sign-in refreshes it here), so the four loads below share it instead of racing
        val token = withContext(Dispatchers.IO) { runCatching { PsnTrophyTokenManager(prefs).getValidToken() }.getOrNull() }
        if (token == null) android.util.Log.w("HomeWidgets", "no valid PSN token")
        // side by side, each widget filled as soon as its own data is in: one after another, a slow friends list (every
        // friend's profile, on a fresh install) held recently played and the wishlist back
        kotlinx.coroutines.coroutineScope {
            launch {
                val summary = withContext(Dispatchers.IO) {
                    runCatching { PsnTrophyTokenManager(prefs).getValidToken()?.let { TrophyService.fetchTrophySummary(it) } }
                        .onFailure { android.util.Log.w("HomeWidgets", "trophies: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
                }
                if (summary != null && mine()) { trophies = summary; saveCache() }
            }
            launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { fetchOnlineFriends(prefs) }
                        .onFailure { android.util.Log.w("HomeWidgets", "friends: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
                }
                if (!mine()) return@launch
                if (result is FriendsResult.Success) friends = result.friends
                else android.util.Log.w("HomeWidgets", "friends: ${result?.javaClass?.simpleName}")
            }
            launch {
                val last = withContext(Dispatchers.IO) {
                    runCatching { fetchLastPlayed(prefs, force) }
                        .onFailure { android.util.Log.w("HomeWidgets", "recently played: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
                }
                if (!mine()) return@launch
                if (last != null) { lastPlayed = last; saveCache() } else android.util.Log.w("HomeWidgets", "recently played: nothing")
                lastPlayedLoaded = true
            }
            launch {
                val wishes = withContext(Dispatchers.IO) {
                    runCatching { fetchWishlist(prefs) }
                        .onFailure { android.util.Log.w("HomeWidgets", "wishlist: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
                }
                if (!mine()) return@launch
                if (wishes != null) wishlist = wishes else android.util.Log.w("HomeWidgets", "wishlist: nothing")
                wishlistLoaded = true
            }
        }
    }

    /**
     * The widget only shows who's online. The full list (FriendsRepository) asks for every friend's profile, one
     * request each, which took ages on the TV with an empty cache. Here: the friend ids, everyone's presence in one
     * call, then profiles for the online ones only. A fresh full cache is used as is; if presence fails, the full list.
     */
    /** Friends straight from PSN (not the 2-minute cache) when the side menu opens, at most every 15 s: the list only
     *  reloaded on Home every 5 minutes, so a friend who'd just come online wasn't in Online. */
    private var friendsLiveAt = 0L
    suspend fun refreshFriends(prefs: Preferences) {
        if (!prefs.hasNpssoToken()) return
        val now = SystemClock.elapsedRealtime()
        if (friendsLiveAt != 0L && now - friendsLiveAt < 15_000L) return
        friendsLiveAt = now
        val epoch = com.metallic.chiaki.cloudpadui.data.Accounts.epoch
        val r = withContext(Dispatchers.IO) {
            runCatching { fetchOnlineFriends(prefs, live = true) }
                .onFailure { android.util.Log.w("HomeWidgets", "friends (menu): ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
        }
        if (epoch != com.metallic.chiaki.cloudpadui.data.Accounts.epoch) return
        if (r is FriendsResult.Success) {
            friends = r.friends
            android.util.Log.i("HomeWidgets", "friends (menu): ${r.friends.count { it.isOnline }} online of ${r.friends.size}")
        } else android.util.Log.w("HomeWidgets", "friends (menu): ${r?.javaClass?.simpleName}")
    }

    private suspend fun fetchOnlineFriends(prefs: Preferences, live: Boolean = false): FriendsResult {
        if (!live && prefs.isFriendsCacheFresh) {
            val cached = prefs.getCachedFriendsJson()?.let { com.metallic.chiaki.friends.FriendsService.deserializeFriends(it) }
            if (!cached.isNullOrEmpty()) return FriendsResult.Success(cached)
        }
        val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return FriendsRepository(prefs).fetchFriends()
        val service = com.metallic.chiaki.friends.FriendsService
        val ids = service.fetchFriendAccountIds(token)
        if (ids.isEmpty()) return FriendsResult.Success(emptyList())
        val presences = service.fetchPresences(token, ids)
        if (presences.isEmpty()) return FriendsRepository(prefs).fetchFriends()
        val online = ids.filter { presences[it]?.isOnline == true }
        val profiles = kotlinx.coroutines.coroutineScope {
            online.map { id -> async { id to service.fetchProfile(token, id) } }.awaitAll()
        }.toMap()
        return FriendsResult.Success(ids.map { id ->
            val p = presences[id]
            val (onlineId, avatar) = profiles[id] ?: ("" to "")
            Friend(accountId = id, onlineId = onlineId, avatarUrl = avatar, isOnline = p?.isOnline ?: false,
                isBusy = p?.isBusy ?: false, currentGame = p?.currentGame ?: "", lastOnlineDateMs = p?.lastOnlineDateMs,
                currentTitleId = p?.titleId ?: "", currentPlatform = p?.platform ?: "", currentGameIconUrl = p?.iconUrl ?: "")
        })
    }

    /** A wishlisted game: its prices as the store shows them ("£39.99"), [discountedValue] in minor units for sorting. */
    class Wish(
        val id: String, val name: String, val artUrl: String?, val price: String, val basePrice: String,
        val discountText: String?, val discountedValue: Int?, val isFree: Boolean,
        /** The offer is PS Plus's (price.serviceBranding PS_PLUS): its tag is the PS Plus yellow; others are white. */
        val psPlus: Boolean = false
    ) {
        val onSale get() = !discountText.isNullOrBlank() || (price.isNotBlank() && basePrice.isNotBlank() && price != basePrice)
    }
    var wishlist by mutableStateOf<List<Wish>?>(null)
    var wishlistLoaded by mutableStateOf(false)
    var storeLocale = "en-US"
        private set

    /** The game the widget shows: the first one on sale, else the cheapest with a price, else the first. */
    val featuredWish: Wish? get() = wishlist?.let { l ->
        l.firstOrNull { it.onSale } ?: l.filter { it.isFree || (it.discountedValue ?: 0) > 0 }.minByOrNull { if (it.isFree) 0 else it.discountedValue!! }
            ?: l.firstOrNull()
    }

    // the PS App's wishlist query (26.1.0), as a persisted query: its hash is the SHA-256 of the query in Apollo's
    // normalised form (fields sorted, __typename first in every selection), the form chiaki core's .gql files use
    private const val WISHLIST_OP = "metGetStoreWishlist"
    private const val WISHLIST_HASH = "097dd599d9dcaa0fd23f18f7d3281e492d3631eb831c167a67b66564e064c5fb"

    private suspend fun fetchWishlist(prefs: Preferences): List<Wish>? {
        val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return null
        // the account's own store (its currency): the locale read from the PSN account at sign-in (en-RO -> lei), not
        // the cloud catalog's Store locale setting (en-GB showed pounds)
        val locale = runCatching { prefs.getRawStoredLocale() }.getOrNull()?.takeIf { Regex("[a-z]{2}-[A-Z]{2}").matches(it) }
            ?: runCatching { prefs.getCloudStoreLocale() }.getOrNull()?.ifBlank { null } ?: "en-US"
        storeLocale = locale
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val url = "https://m.np.playstation.com/api/graphql/v1/op?operationName=$WISHLIST_OP" +
            "&variables=" + enc("{}") +
            "&extensions=" + enc("{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"$WISHLIST_HASH\"}}")
        val response = HttpClient.get(url, mapOf(
            "Authorization" to "Bearer $token",
            "X-Psn-App-Ver" to "PlayStationApp/26.9.2",
            "apollographql-client-name" to "PlayStationApp",
            "apollographql-client-version" to "26.9.2",
            "disable_query_whitelist" to "false",
            "x-psn-store-locale-override" to locale,
            "Content-Type" to "application/json",
            "Accept" to "application/json"
        ))
        if (response.statusCode !in 200..299) {
            Log.w("HomeWidgets", "wishlist: HTTP ${response.statusCode} ${LogRedact.text(response.body.take(200))}")
            return null
        }
        val root = JSONObject(response.body)
        val arr = root.optJSONObject("data")?.optJSONArray("storeWishlist")
        if (arr == null) {
            Log.w("HomeWidgets", "wishlist: no data ${LogRedact.text(response.body.take(200))}")
            return null
        }
        val out = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val p = o.optJSONObject("price")
            fun str(k: String) = p?.optString(k)?.takeIf { it.isNotBlank() && it != "null" }
            Wish(
                id = o.optString("id"),
                name = o.optString("name").ifBlank { return@mapNotNull null },
                artUrl = o.optJSONObject("boxArt")?.optString("url")?.takeIf { it.isNotBlank() },
                price = str("discountedPrice") ?: str("basePrice") ?: "",
                basePrice = str("basePrice") ?: "",
                discountText = str("discountText"),
                discountedValue = p?.takeIf { it.has("discountedValue") && !it.isNull("discountedValue") }?.optInt("discountedValue"),
                isFree = p?.optBoolean("isFree") == true,
                psPlus = p?.optJSONArray("serviceBranding")?.let { b -> (0 until b.length()).any { b.optString(it) == "PS_PLUS" } } == true
            )
        }
        Log.i("HomeWidgets", "wishlist: ${out.size} games, ${out.count { it.onSale }} on sale")
        return out
    }

    /** The last game played on the account (any console or cloud): name, art, when, play time, sessions, trophies. */
    class LastPlayed(
        val name: String, val artUrl: String?, val lastPlayedMs: Long,
        val playMinutes: Long?, val sessions: Int?, val trophyTitle: TrophyTitleSummary?,
        /** the game's trophies from the saved copy (restored at launch, before PSN answers) */
        val cachedEarned: Int? = null, val cachedTotal: Int? = null
    ) {
        val trophiesEarned get() = trophyTitle?.earnedTrophies?.total ?: cachedEarned
        val trophiesTotal get() = trophyTitle?.definedTrophies?.total ?: cachedTotal
    }
    var lastPlayed by mutableStateOf<LastPlayed?>(null)
    var lastPlayedLoaded by mutableStateOf(false)

    /** The Recently played row's newest game (Home.kt), known the moment a game starts. */
    class LocalLatest(val name: String, val artUrl: String?, val lastPlayedMs: Long)
    var localLatest by mutableStateOf<LocalLatest?>(null)

    /** What the widget shows: PSN's last played, or the row's newest game when that's newer by over a minute and a
     *  different game (PSN only updates after the server closes the session). Play time, sessions and trophies come
     *  with PSN's entry, so a game PSN hasn't reported yet shows without them until it has. */
    val widgetLastPlayed: LastPlayed?
        get() {
            val psn = lastPlayed
            val local = localLatest
            val shown = if (local == null) psn else {
                // the same game whatever the spelling: PSN writes "ASTRO BOT", the row "Astro Bot™" or "... (PlayStation 5)";
                // a mismatch showed the row's entry (no play time or sessions) until PSN's caught up
                fun key(n: String) = com.metallic.chiaki.cloudpadui.data.PlayBaseline.norm(versionlessName(n))
                val same = psn != null && key(psn.name) == key(local.name)
                // the same game: PSN's play time, sessions and trophies, with whichever "last played" is newer (PSN's
                // trails a session that just ended)
                if (psn != null && same && local.lastPlayedMs > psn.lastPlayedMs)
                    LastPlayed(psn.name, psn.artUrl, local.lastPlayedMs, psn.playMinutes, psn.sessions, psn.trophyTitle, psn.cachedEarned, psn.cachedTotal)
                else if (psn != null && (same || local.lastPlayedMs <= psn.lastPlayedMs + 60_000L)) psn
                else LastPlayed(local.name, local.artUrl, local.lastPlayedMs, null, null, null)
            } ?: return null
            // a cloud game just played: its sessions (+1 each) and time (+ each session's length) counted on top of
            // where PSN stood when it started, until PSN's own numbers catch up (PlayBaseline)
            val b = com.metallic.chiaki.cloudpadui.data.PlayBaseline.current
            if (b == null || !b.known || b.addedSessions == 0 || com.metallic.chiaki.cloudpadui.data.PlayBaseline.norm(b.name) != com.metallic.chiaki.cloudpadui.data.PlayBaseline.norm(shown.name)) return shown
            return LastPlayed(shown.name, shown.artUrl, shown.lastPlayedMs, maxOf(shown.playMinutes ?: 0L, b.minutes),
                maxOf(shown.sessions ?: 0, b.sessions), shown.trophyTitle, shown.cachedEarned, shown.cachedTotal)
        }

    // ---- the widgets' last data, kept on the device: on launch they show it at once instead of "Loading..." until PSN
    // answers (replaced as soon as PSN does). Per account; cleared on sign-out ----
    private const val CACHE_FILE = "home_widget_cache"
    /** One saved copy per account: switching back shows that account's at once ("data": before they were per account). */
    private fun cacheKey() = com.metallic.chiaki.cloudpadui.data.Accounts.mainId.let { if (it.isBlank()) "data" else "data_$it" }
    private var appCtx: android.content.Context? = null
    private var restored = false

    fun restore(ctx: android.content.Context) {
        appCtx = ctx.applicationContext
        if (restored) return
        restored = true
        val saved = ctx.getSharedPreferences(CACHE_FILE, android.content.Context.MODE_PRIVATE)
        val s = saved.getString(cacheKey(), null) ?: saved.getString("data", null) ?: return
        runCatching {
            val o = JSONObject(s)
            val owner = o.optString("owner"); val me = com.metallic.chiaki.cloudpadui.data.Accounts.mainId
            if (owner.isNotBlank() && me.isNotBlank() && owner != me) return
            o.optJSONObject("last")?.let { l ->
                if (lastPlayed == null) lastPlayed = LastPlayed(l.getString("name"), l.optString("art").ifBlank { null }, l.optLong("at"),
                    l.optLong("min", -1L).takeIf { it >= 0 }, l.optInt("ses", -1).takeIf { it >= 0 }, null,
                    l.optInt("te", -1).takeIf { it >= 0 }, l.optInt("tt", -1).takeIf { it >= 0 })
            }
            o.optJSONObject("trophies")?.let { t ->
                if (trophies == null) trophies = TrophyAccountSummary(t.getInt("level"), t.getInt("pct"),
                    com.metallic.chiaki.trophy.model.TrophyCounts(t.getInt("b"), t.getInt("s"), t.getInt("g"), t.getInt("p")))
            }
        }.onFailure { android.util.Log.w("HomeWidgets", "cache: ${it.message}") }
    }

    private fun saveCache() {
        val ctx = appCtx ?: return
        val o = JSONObject().put("owner", com.metallic.chiaki.cloudpadui.data.Accounts.mainId)
        lastPlayed?.let { l ->
            o.put("last", JSONObject().put("name", l.name).put("art", l.artUrl ?: "").put("at", l.lastPlayedMs)
                .put("min", l.playMinutes ?: -1L).put("ses", l.sessions ?: -1)
                .put("te", l.trophiesEarned ?: -1).put("tt", l.trophiesTotal ?: -1))
        }
        trophies?.let { t ->
            o.put("trophies", JSONObject().put("level", t.level).put("pct", t.progressPercent).put("b", t.earnedTrophies.bronze)
                .put("s", t.earnedTrophies.silver).put("g", t.earnedTrophies.gold).put("p", t.earnedTrophies.platinum))
        }
        val p = ctx.getSharedPreferences(CACHE_FILE, android.content.Context.MODE_PRIVATE).edit()
        if (lastPlayed == null && trophies == null) p.remove(cacheKey()).remove("data") else p.putString(cacheKey(), o.toString())
        p.apply()
    }

    // the widest key art first (it sits behind the card's right side), the square icon last
    private val artTypes = listOf("GAMEHUB_COVER_ART", "BACKGROUND", "FOUR_BY_THREE_BANNER", "MASTER")

    /** PSN's game list (newest first) gives play time and sessions; the trophy titles give the game's trophies. */
    private suspend fun fetchLastPlayed(prefs: Preferences, force: Boolean = false): LastPlayed? {
        val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return null
        val response = HttpClient.get("https://m.np.playstation.com/api/gamelist/v2/users/me/titles?limit=5&offset=0",
            mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
        if (response.statusCode !in 200..299) return null
        val titles = JSONObject(response.body).optJSONArray("titles") ?: return null
        fun playedAt(o: JSONObject) = runCatching { Instant.parse(o.optString("lastPlayedDateTime")).toEpochMilli() }.getOrDefault(0L)
        val all = (0 until titles.length()).mapNotNull { titles.optJSONObject(it) }
        // PSN's sessions per game: once it has counted a cloud session the widget counted itself, PSN's numbers take over
        appCtx?.let { c -> com.metallic.chiaki.cloudpadui.data.PlayBaseline.reconcile(c, all.associate {
            com.metallic.chiaki.cloudpadui.data.PlayBaseline.norm(it.optString("localizedName").ifBlank { it.optString("name") }) to it.optInt("playCount", 0)
        }) }
        val t = all.maxByOrNull { playedAt(it) } ?: return null
        val name = t.optString("localizedName").ifBlank { t.optString("name") }.ifBlank { return null }
        val images = t.optJSONObject("media")?.optJSONArray("images")
        val byType = (0 until (images?.length() ?: 0)).mapNotNull { images?.optJSONObject(it) }
            .associate { it.optString("type") to it.optString("url") }
        Log.i("HomeWidgets", "last played \"$name\" art types: ${byType.keys}")
        val art = artTypes.firstNotNullOfOrNull { byType[it]?.takeIf(String::isNotBlank) }
            ?: t.optString("localizedImageUrl").ifBlank { t.optString("imageUrl") }.ifBlank { null }
        val minutes = runCatching { Duration.parse(t.optString("playDuration")).toMinutes() }.getOrNull()
        val sessions = t.optInt("playCount", -1).takeIf { it >= 0 }
        val platform = if (t.optString("category").startsWith("ps5", true) || t.optString("titleId").startsWith("PPSA", true)) "PS5" else "PS4"
        // after a session the trophy list is reloaded too (the cached one wouldn't have the trophies just earned)
        val repo = TrophyRepository(prefs)
        var trophy = runCatching { repo.fetchMyTrophyTitles(forceRefresh = force)?.let { TrophyMatcher.findBestMatch(name, platform, it) } }.getOrNull()
        // not in the cached list: a game whose first trophies came after it was saved (PS4 games showed no trophy badge);
        // the fresh list once
        if (trophy == null && !force)
            trophy = runCatching { repo.fetchMyTrophyTitles(forceRefresh = true)?.let { TrophyMatcher.findBestMatch(name, platform, it) } }.getOrNull()
        // still none: which trophy lists look like it, as the matcher sees them (names and platforms only)
        if (trophy == null) runCatching {
            val words = TrophyMatcher.normalize(name).split(" ").filter { it.length > 2 }.toSet()
            repo.fetchMyTrophyTitles(forceRefresh = false)?.filter { t -> TrophyMatcher.normalize(t.trophyTitleName).split(" ").count { it in words } >= 2 }
                ?.take(5)?.forEach { t -> Log.i("HomeWidgets", "no trophy match for \"$name\" ($platform): near \"${t.trophyTitleName}\" [${t.trophyTitlePlatform}] -> \"${TrophyMatcher.normalize(t.trophyTitleName)}\" vs \"${TrophyMatcher.normalize(name)}\"") }
        }
        return LastPlayed(name, art, playedAt(t), minutes, sessions, trophy)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)   // the row's bring-into-view responder
@Composable
internal fun HomeTabSection(
    hf: HomeFocus,
    consoles: List<Console>,
    controllers: List<ControllerUi>,
    prefs: Preferences,
    onOpenConsoles: () -> Unit,
    onOpenSideMenu: () -> Unit = {},
    /** The recently played row under the widgets (built in Home.kt, where the game tiles live). */
    gameRow: @Composable () -> Unit
) {
    // back on screen (a session just ended): reload at once, and again 90 s later, since PSN takes a little while to
    // record the session's play time and sync its trophies
    WidgetRefresh(prefs)
    val activity = LocalContext.current.findActivity()
    val scope = rememberCoroutineScope()
    val req = remember { HomeWidget.values().associateWith { FocusRequester() } }
    var hasFocus by remember { mutableStateOf(false) }

    // the order: the user's own (hold OK on a widget to move it), else the default with nobody online moving Friends last
    // shared with Settings > Home, so a change there shows here at once
    val saved = com.metallic.chiaki.cloudpadui.data.HomeLayout.order
    val friendsOnline = HomeWidgetData.friends?.any { it.isOnline } != false
    val order = remember(saved, friendsOnline) { widgetOrder(saved, friendsOnline) }
    var moving by remember { mutableStateOf<HomeWidget?>(null) }
    var armed by remember { mutableStateOf(false) }   // the OK press that started moving must be let go before OK ends it
    fun move(w: HomeWidget, by: Int) {
        val l = order.toMutableList()
        val i = l.indexOf(w); val j = i + by
        if (i < 0 || j !in l.indices) return
        l.removeAt(i); l.add(j, w)
        com.metallic.chiaki.cloudpadui.data.HomeLayout.setOrder(prefs, l.map { it.id })
    }
    fun startMoving(w: HomeWidget) {
        moving = w; armed = false
        Notices.info("Moving ${w.title}", "Left and right to move it, OK when done", Ic.home)
    }
    // the moved widget lands in another column (a new item, maybe off screen): bring it in, then put the focus back on it
    val scroll = rememberScrollState()
    val viewport = remember { intArrayOf(0) }
    // the screen's width in px: the warp's PS5-pixel scale (screen / 1920), as the selector uses
    val viewportScreen = LocalContext.current.resources.displayMetrics.widthPixels.toFloat()
    // Focus scrolling: a column is pulled to 45% of the row (the first two columns never scroll it, the third does),
    // aimed at a point the row can reach (clamped to its ends) and eased all the way. The TV list aimed past the ends
    // and stopped dead against them (column 3 -> 4, and 3 -> 2).
    val responder = remember(scroll) {
        object : androidx.compose.foundation.relocation.BringIntoViewResponder {
            // already handled here: the rect handed up is the visible start of the row, so nothing above scrolls it
            override fun calculateRectForParent(localRect: androidx.compose.ui.geometry.Rect) =
                androidx.compose.ui.geometry.Rect(scroll.value.toFloat(), localRect.top, scroll.value + 1f, localRect.bottom)
            override suspend fun bringChildIntoView(localRect: () -> androidx.compose.ui.geometry.Rect?) {
                val r = localRect() ?: return
                // the PS5 list rule (firmware ListPanelBase): scroll only to keep the focused column 150 px (1080p)
                // from the row's edges, over 250 ms on the PS5 list curve, never past the ends
                val margin = 150f * viewportScreen / 1920f
                val delta = psScrollDelta(r.left - scroll.value, r.right - scroll.value, viewport[0].toFloat(), margin)
                val target = (scroll.value + delta).toInt().coerceIn(0, scroll.maxValue)
                if (target == scroll.value) return
                scroll.animateScrollTo(target, tween(PS_LIST_SCROLL_MS, easing = PsListEasing))
            }
        }
    }
    LaunchedEffect(order) {
        val w = moving ?: return@LaunchedEffect
        repeat(5) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { req.getValue(w).requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }

    var opening by remember { mutableStateOf(false) }
    fun openLastPlayedTrophies() {
        val g = HomeWidgetData.widgetLastPlayed ?: return
        val title = g.trophyTitle
        if (title == null) { Notices.info(g.name, "No trophies found for this game", Ic.trophy); return }
        if (opening || activity == null) return
        opening = true
        scope.launch {
            // the trophy screen opens at once and says itself if the trophies can't be loaded
            TrophyGames.openGame(activity, prefs, title)
            opening = false
        }
    }

    Column(Modifier.onFocusChanged { hasFocus = it.hasFocus }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // PS5 style: small cards of one height, stacked in pairs, tall ones a column each. Wider than the screen, so
        // the row scrolls with the focus and fades at its edges like the game rows
        // the game rows' fades, gone at each end
        val leftFade by animateFloatAsState(if (scroll.value > 0) 1f else 0f, tween(220), label = "widgetsLeft")
        val rightFade by animateFloatAsState(if (scroll.canScrollForward) 1f else 0f, tween(220), label = "widgetsRight")
        val columns = remember(order) { widgetColumns(order) }
        Row(Modifier.fillMaxWidth().fadingEdges(left = leftFade, right = rightFade)
            .onSizeChanged { viewport[0] = it.width }
            .horizontalScroll(scroll)
            .bringIntoViewResponder(responder)
            .padding(horizontal = 6.dp)
            .onFocusChanged { if (it.hasFocus) hf.onTop = false }
            .onPreviewKeyEvent { e ->
                val w = moving ?: return@onPreviewKeyEvent false
                val code = e.nativeKeyEvent.keyCode
                val down = e.type == KeyEventType.KeyDown
                when (code) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_UP -> { if (down) move(w, -1) }
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) move(w, 1) }
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
                    android.view.KeyEvent.KEYCODE_NUMPAD_ENTER, android.view.KeyEvent.KEYCODE_BUTTON_A ->
                        if (down) armed = true else if (armed) moving = null
                    android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_BUTTON_B, android.view.KeyEvent.KEYCODE_ESCAPE ->
                        { if (!down) moving = null }
                    else -> return@onPreviewKeyEvent false
                }
                true
            },
            horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            columns.forEachIndexed { ci, column -> key(column.joinToString(",") { it.id }) {
                // a tab switch: the first column at once, the others a frame apart (a column of two small cards or one tall)
                Staged(ci, CARD_W + 12.dp, if (column.size > 1 || column[0].tall) CARD_H * 2 + 24.dp else CARD_H + 12.dp) { Column {
                    column.forEach { w ->
                        val slot = WidgetSlot(Modifier.focusRequester(req.getValue(w)), moving == w,
                            onLongClick = { if (moving == null) startMoving(w) }, onMove = { move(w, it) }, onDone = { moving = null })
                        when (w) {
                            HomeWidget.Consoles -> ConsolesWidget(consoles, slot, onOpenConsoles)
                            // opens the side menu with its Friends section open (who's online, party, invitations)
                            HomeWidget.Friends -> FriendsWidget(slot) { SidebarRequest.friends = true; onOpenSideMenu() }
                            HomeWidget.Trophies -> TrophiesWidget(slot) { activity?.let { TrophyGames.show(it, prefs) } }
                            HomeWidget.Recent -> RecentlyPlayedWidget(slot, ::openLastPlayedTrophies)
                            HomeWidget.Controllers -> ControllersWidget(controllers, slot, onOpenSideMenu)
                            HomeWidget.Wishlist -> WishlistWidget(slot) { activity?.let { openWishInStore(it) } }
                        }
                    }
                } }
            } }
        }
        gameRow()
    }
    val firstWidget by rememberUpdatedState(order.first())
    LaunchedEffect(hf.restoreTick) {
        restoreLoop(hf, { hasFocus }) {
            if (hf.onTop) runCatching { hf.top.requestFocus() } else runCatching { req.getValue(firstWidget).requestFocus() }
        }
    }
}

/** The Home tab's widgets; tall ones are two rows high. [id] is what the saved order stores. */
private enum class HomeWidget(val id: String, val title: String, val tall: Boolean) {
    Consoles("consoles", "Consoles", false),
    Friends("friends", "Online Friends", false),
    Trophies("trophies", "Trophies", true),
    Recent("recent", "Recently Played", true),
    Controllers("controllers", "Controllers", false),
    Wishlist("wishlist", "Wishlist", false)
}

/**
 * The saved order (widgets it doesn't know yet go last), else the default: controllers last (the side menu shows them
 * one press away), and with nobody online Friends swaps places with them so Recently Played comes into view.
 */
private fun widgetOrder(saved: String?, friendsOnline: Boolean): List<HomeWidget> {
    val parsed = saved?.split(',')?.mapNotNull { s -> HomeWidget.values().firstOrNull { it.id == s } }?.distinct().orEmpty()
    if (parsed.isNotEmpty()) return parsed + HomeWidget.values().filter { it !in parsed }
    return if (friendsOnline)
        listOf(HomeWidget.Consoles, HomeWidget.Friends, HomeWidget.Trophies, HomeWidget.Recent, HomeWidget.Controllers, HomeWidget.Wishlist)
    else
        listOf(HomeWidget.Consoles, HomeWidget.Controllers, HomeWidget.Trophies, HomeWidget.Recent, HomeWidget.Wishlist, HomeWidget.Friends)
}

/** Two small widgets in a row share a column; a tall one (or a lone small one) gets a column of its own. */
private fun widgetColumns(order: List<HomeWidget>): List<List<HomeWidget>> {
    val out = mutableListOf<MutableList<HomeWidget>>()
    for (w in order) {
        val last = out.lastOrNull()
        if (!w.tall && last != null && last.size == 1 && !last[0].tall) last.add(w) else out.add(mutableListOf(w))
    }
    return out
}

/** Keeps the widgets' data fresh while Home is on screen (the TV's widgets and the phone's). */
@Composable
private fun WidgetRefresh(prefs: Preferences) {
    val returns = HomeWidgetData.returns
    // the saved widgets at once (before PSN answers), and a cloud session the widget is still counting itself
    val widgetCtx = LocalContext.current
    remember { HomeWidgetData.restore(widgetCtx); com.metallic.chiaki.cloudpadui.data.PlayBaseline.load(widgetCtx.applicationContext) }
    LaunchedEffect(returns) {
        // after the tab's own cross-fade (400 ms): data landing mid-switch rebuilt the widgets during the animation
        kotlinx.coroutines.delay(450L)
        // and after a closing stream's dissolve: the widgets' data landing mid-animation stuttered it
        CloseDissolve.awaitIdle()
        // a forced reload once per return to the app (a session ended: play time and trophies changed), not on every
        // switch to this tab: this effect restarts each time Home is shown, and it used to refetch everything each time
        val fresh = returns > HomeWidgetData.handledReturns
        HomeWidgetData.handledReturns = returns
        HomeWidgetData.refresh(prefs, force = fresh)
        if (fresh) {
            kotlinx.coroutines.delay(90_000L)
            HomeWidgetData.refresh(prefs, force = true)
            // PSN still hasn't recorded the cloud session the widget is counting: every 2 minutes, for up to 10 more
            var tries = 0
            while (com.metallic.chiaki.cloudpadui.data.PlayBaseline.pending && tries < 5) {
                kotlinx.coroutines.delay(120_000L)
                HomeWidgetData.refresh(prefs, force = true)
                tries++
            }
        }
    }
    // signed out: watch for the sign-in (it happens in the side menu, without leaving Home) and load the widgets then
    if (HomeWidgetData.signedOut) LaunchedEffect(Unit) {
        while (!prefs.hasNpssoToken()) kotlinx.coroutines.delay(2_000L)
        HomeWidgetData.refresh(prefs, force = true)
    }
}

/** What every widget card gets from the section: its focus, whether it's being moved, and the move actions. */
private class WidgetSlot(
    val modifier: Modifier, val moving: Boolean,
    val onLongClick: () -> Unit, val onMove: (Int) -> Unit, val onDone: () -> Unit
)

/** The keys that press a card: the remote's OK / Enter and the pad's ✕ (BUTTON_A). */
internal val CONFIRM_KEYS = setOf(
    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
    android.view.KeyEvent.KEYCODE_NUMPAD_ENTER, android.view.KeyEvent.KEYCODE_BUTTON_A
)

private val CARD_W = 334.dp
private val CARD_H = 100.dp

/** A widget card: one height for all (100 dp, the side menu's cards), the console card's look and selector. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun WidgetCard(
    slot: WidgetSlot, tall: Boolean = false, onClick: () -> Unit = {},
    /** Drawn edge to edge under the content (the content keeps the card's padding). */
    backdrop: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    // a game's art behind Home (a recently played game selected): the cards see-through (Settings > Home "Widgets over
    // game art", 40 % by default), so it shows through; solid
    // again when it goes, at the art's own pace
    val cardA by animateFloatAsState(if (HomeArtBehind.shown) com.metallic.chiaki.cloudpadui.data.HomeLayout.widgetOpacity / 100f else 1f, tween(520), label = "widgetCardAlpha")
    // while being moved: lifted a little, the rest of its content dimmed, arrows on its sides (tappable on touch)
    val lift by animateFloatAsState(if (slot.moving) 1.04f else 1f, tween(180), label = "widgetLift")
    val press by rememberUpdatedState(if (slot.moving) slot.onDone else onClick)
    val longPress by rememberUpdatedState(slot.onLongClick)
    // ✕ / OK handled here, not by the TV Surface: with both a click and a long click on it, its own key handling never
    // clicked on the TV (✕ and the remote's OK did nothing). Press and release = click, held 0.5 s = move the widget.
    // Only a press that went down on this card counts (an OK that closed a pop-up mustn't click what's under it).
    val scope = rememberCoroutineScope()
    val keyState = remember { object { var down = false; var long = false; var job: kotlinx.coroutines.Job? = null } }
    Box(Modifier.graphicsLayer { scaleX = lift; scaleY = lift }, contentAlignment = Alignment.Center) {
        Surface(
            onClick = { press() },
            onLongClick = slot.onLongClick,
            modifier = slot.modifier.onPreviewKeyEvent { e ->
                    if (e.nativeKeyEvent.keyCode !in CONFIRM_KEYS) return@onPreviewKeyEvent false
                    when (e.type) {
                        KeyEventType.KeyDown -> {
                            if (e.nativeKeyEvent.repeatCount == 0) {
                                keyState.down = true; keyState.long = false
                                keyState.job?.cancel()
                                keyState.job = scope.launch {
                                    kotlinx.coroutines.delay(500)
                                    // its release goes to the row (move mode takes the keys), so nothing is left pressed here
                                    if (keyState.down) { keyState.long = true; keyState.down = false; longPress() }
                                }
                            }
                            true
                        }
                        KeyEventType.KeyUp -> {
                            keyState.job?.cancel()
                            val click = keyState.down && !keyState.long
                            keyState.down = false
                            if (click) press()
                            true
                        }
                        else -> false
                    }
                }
                .onFocusChanged { if (!it.isFocused) { keyState.down = false; keyState.job?.cancel() } }
                .padding(6.dp).width(CARD_W).height(if (tall) CARD_H * 2 + 12.dp else CARD_H)
                .pointerInput(Unit) { detectTapGestures(onTap = { press() }, onLongPress = { slot.onLongClick() }) }
                .onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Palette.Card.copy(alpha = cardA), focusedContainerColor = Palette.Card.copy(alpha = cardA),
                contentColor = Palette.Text, focusedContentColor = Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent))),
            glow = ClickableSurfaceDefaults.glow()
        ) {
            Box(Modifier.fillMaxSize()) {
                // a card's own art (Recently Played) stays as it is; only its card-coloured shading fades with the card
                backdrop?.invoke(this)
                Box(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 11.dp).alpha(if (slot.moving) 0.35f else 1f)) { content(focused) }
                if (slot.moving) {
                    MoveArrow(Modifier.align(Alignment.CenterStart), left = true) { slot.onMove(-1) }
                    MoveArrow(Modifier.align(Alignment.CenterEnd), left = false) { slot.onMove(1) }
                }
            }
        }
        PsFocusRing(focused || slot.moving, 22.dp, inset = 6.dp)
    }
}

/** Whether a game's art is behind Home right now (set where Home picks its backdrop): the widget cards go see-through. */
internal object HomeArtBehind {
    var shown by mutableStateOf(false)
    /** ...and it's the Recently Played widget's own game (the row's first): the widget's art fades out */
    var sameAsWidget by mutableStateOf(false)
}

@Composable
private fun MoveArrow(modifier: Modifier, left: Boolean, onTap: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    Box(modifier.padding(horizontal = 10.dp).size(36.dp).clip(CircleShape).background(Color(0x66000000))
        .pointerInput(Unit) { detectTapGestures(onTap = { tap() }) }, contentAlignment = Alignment.Center) {
        Icon(painterResource(Ic.chevronRight), if (left) "Move left" else "Move right",
            Modifier.size(18.dp).rotate(if (left) 180f else 0f), tint = Palette.Text)
    }
}

/**
 * A widget's emphasised texts (its title, its main value), by Debug "Widget text: <widget>": 0 Bold (as it has been:
 * W600 drew Noto's 700, the family has no 600), 1 a real Semibold, 2 Medium, 3 Regular. Merged over the text's style.
 */
private fun emphasis(id: String): androidx.compose.ui.text.TextStyle = when (DebugFlags.widgetWeight(id)) {
    1 -> androidx.compose.ui.text.TextStyle(fontFamily = com.metallic.chiaki.cloudpadui.ui.theme.NotoSansSemibold, fontWeight = FontWeight.W600)
    2 -> androidx.compose.ui.text.TextStyle(fontWeight = FontWeight.W500)
    3 -> androidx.compose.ui.text.TextStyle(fontWeight = FontWeight.W400)
    else -> androidx.compose.ui.text.TextStyle(fontWeight = FontWeight.W600)
}

@Composable
private fun WidgetHeader(icon: Int, title: String, modifier: Modifier = Modifier, em: androidx.compose.ui.text.TextStyle = emphasis(""),
                         iconSize: androidx.compose.ui.unit.Dp = 18.dp, iconWidth: androidx.compose.ui.unit.Dp = iconSize,
                         iconDrop: androidx.compose.ui.unit.Dp = 0.dp, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // a wide, short glyph (the controllers) reads small at 18 dp: drawn bigger, the row keeps its 18 dp height.
        // 25 dp makes the pads' glyph ~17 x 11 dp, centred like the trophy / heart / friends glyphs (at 22 dp, nudged
        // down, they read small and sat off from the other icons; 28 dp was too big)
        // iconWidth = the glyph's own drawn width: a glyph narrower than its box left a gap before the title
        Box(Modifier.height(18.dp).width(iconWidth), contentAlignment = Alignment.Center) {
            // iconDrop: a thin wide glyph centred on the line box sat above the title's letters, which sit low in it
            Icon(painterResource(icon), null, Modifier.offset(y = iconDrop).requiredSize(iconSize), tint = Palette.Text)
        }
        Text(title, style = MaterialTheme.typography.bodyMedium.merge(em), modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
private fun BoxScope.WidgetMessage(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.align(Alignment.BottomStart))

/**
 * Like a Remote Play console card, for every console at once: "Consoles", which platforms are ready, how many. Top
 * right: the main platform's icon (PS5 when one is ready), and a dimmer second one beside it: PS4 when both platforms
 * are linked here, else another PS5 when 2+ PS5s are ready. Opens the Remote Play tab.
 */
@Composable
private fun ConsolesWidget(consoles: List<Console>, slot: WidgetSlot, onClick: () -> Unit) {
    val ready = consoles.filter { it.status == "ready" }
    val standby = consoles.count { it.status == "standby" }
    val kinds = (ready.ifEmpty { consoles }).map { it.kind }.distinct()
    // both platforms linked here: both icons, PS5 in front, on or off (it used to need both ready at once, so a PS4
    // hardly ever showed while the line under it said "PS5 and PS4")
    val linkedKinds = consoles.filter { it.linked }.map { it.kind }.distinct()
    val bothLinked = "ps5" in linkedKinds && "ps4" in linkedKinds
    val main = if (bothLinked || "ps5" in kinds) "ps5" else kinds.firstOrNull() ?: "ps5"
    val second = when {
        bothLinked -> "ps4"
        ready.size >= 2 -> if ("ps5" in kinds && "ps4" in kinds) "ps4" else main
        else -> null
    }
    // the ready consoles' platforms, else every registered one's (offline too); nothing when none are registered
    val platforms = when {
        consoles.isEmpty() -> null
        "ps5" in kinds && "ps4" in kinds -> "PS5 and PS4"
        "ps4" in kinds -> "PS4"
        else -> "PS5"
    }
    val count = when {
        ready.isNotEmpty() -> "${ready.size} ${if (ready.size == 1) "Console" else "Consoles"} ready"
        standby > 0 -> if (consoles.size == 1) "In rest mode" else "$standby in rest mode"
        consoles.isEmpty() -> "No consoles yet"
        // not ready and not resting: the console is off / unreachable
        consoles.size == 1 -> "Offline"
        else -> "All offline"
    }
    WidgetCard(slot, onClick = onClick) { focused ->
        Box(Modifier.align(Alignment.TopEnd), contentAlignment = Alignment.TopEnd) {
            // the second sits behind and to the right of the main one, dimmer, as an unfocused card's icon
            if (second != null)
                Icon(painterResource(Ic.console(second)), null, Modifier.size(36.dp),
                    tint = Palette.Text.copy(alpha = if (focused) 0.3f else 0.15f))
            Icon(painterResource(Ic.console(main)), null, Modifier.padding(end = if (second != null) 20.dp else 0.dp).size(36.dp),
                tint = if (focused) Palette.Text else Palette.Text.copy(alpha = 0.3f))
        }
        Text("Consoles", style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.align(Alignment.TopStart))
        Column(Modifier.align(Alignment.BottomStart)) {
            if (platforms != null) Text(platforms, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
            // regular size and weight in every state: as a semibold title, "Offline" was the loudest text on Home
            RollingText(count, MaterialTheme.typography.bodyMedium)
        }
    }
}

/** "Just now", "12m ago", "1h ago", "3d ago", else the date. */
private fun ago(ms: Long): String {
    val min = (System.currentTimeMillis() - ms) / 60_000L
    return when {
        ms <= 0L -> ""
        min < 1 -> "Just now"
        min < 60 -> "${min}m ago"
        min < 24 * 60 -> "${min / 60}h ago"
        min < 30 * 24 * 60 -> "${min / (24 * 60)}d ago"
        else -> SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(ms))
    }
}

/** "71 hours", "1 hour", "25 minutes". */
private fun playTime(minutes: Long): String = when {
    minutes >= 120 -> "${minutes / 60} hours"
    minutes >= 60 -> "1 hour"
    minutes == 1L -> "1 minute"
    else -> "$minutes minutes"
}

/**
 * Two rows tall, as the PS5's: "Recently Played" and how long ago, the game's art behind the right side fading into the
 * card, then the name, time played, sessions played and (bottom right) its trophies earned of total.
 */
@Composable
private fun RecentlyPlayedWidget(slot: WidgetSlot, onClick: () -> Unit) {
    val g = HomeWidgetData.widgetLastPlayed
    val em = emphasis("recent")
    WidgetCard(slot, tall = true, onClick = onClick, backdrop = g?.artUrl?.let { url -> {
        // the art fades in when it arrives and cross-fades when the game changes (it used to just swap in)
        val ctx = LocalContext.current
        // card colour on the left where the text sits, the art showing through on the right, darker at the bottom.
        // Everything follows the card's own see-through (the Home setting, while a game's art is behind Home), the art too: at full
        // opacity its left edge showed against the see-through card
        val k by animateFloatAsState(if (HomeArtBehind.shown) com.metallic.chiaki.cloudpadui.data.HomeLayout.widgetOpacity / 100f else 1f, tween(520), label = "recentShade")
        // the same game's art behind Home (Debug "Preview: widget art fades for any game": any game's): the card without its own
        val artHidden = HomeArtBehind.shown && (HomeArtBehind.sameAsWidget || DebugFlags.recentArtFadeAny)
        val artK by animateFloatAsState(if (artHidden) 0f else 1f, tween(520), label = "recentArtFade")
        // the art AND its shading in one layer (its 78 % on the right) that fades as a whole, in from its left edge: the
        // shading drawn on its own stacked card colour over the see-through card, so its top / bottom bands and left
        // end still showed an edge where the art starts
        Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(0.78f)
            .graphicsLayer { alpha = k * artK; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.horizontalGradient(0.05f to Color.Transparent, 0.4f to Color.Black),
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
            }) {
            androidx.compose.animation.Crossfade(targetState = url, animationSpec = tween(450), label = "recentArt",
                modifier = Modifier.fillMaxSize()) { u ->
                AsyncImage(
                    remember(u) { coil.request.ImageRequest.Builder(ctx).data(u).crossfade(450).build() },
                    null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.Center)
            }
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                0f to Palette.Card, 0.103f to Palette.Card, 0.513f to Palette.Card.copy(alpha = 0.45f), 1f to Palette.Card.copy(alpha = 0.1f))))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to Palette.Card.copy(alpha = 0.55f), 0.3f to Color.Transparent, 0.7f to Color.Transparent, 1f to Palette.Card.copy(alpha = 0.75f))))
        }
    } }) { _ ->
        WidgetHeader(Ic.gamepad, "Recently Played", Modifier.align(Alignment.TopStart), em, iconSize = 22.5.dp, iconWidth = 16.dp) {
            if (g != null) Text(ago(g.lastPlayedMs), style = MaterialTheme.typography.bodyMedium, color = Palette.Text2)
        }
        if (g == null) {
            WidgetMessage(when {
                HomeWidgetData.signedOut -> "Sign in to PSN to see your games"
                HomeWidgetData.lastPlayedLoaded -> "No games played yet"
                else -> "Loading…"
            })
            return@WidgetCard
        }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.72f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(g.name, style = MaterialTheme.typography.titleMedium.merge(em), maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 3.dp))
            // always both rows ("–" until PSN has the game's numbers): without them the title dropped to the bottom and
            // jumped back up when PSN's entry came in
            RecentStat(Ic.clock, "Time played", g.playMinutes?.let { playTime(it) } ?: "–")
            RecentStat(Ic.gamepad, "Sessions played", g.sessions?.let { "$it" } ?: "–")
        }
        val total = g.trophiesTotal
        if (total != null && total > 0)
            Row(Modifier.align(Alignment.BottomEnd), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(painterResource(Ic.trophy), null, Modifier.size(16.dp), tint = Palette.Text)
                RollingText("${g.trophiesEarned ?: 0}/$total", MaterialTheme.typography.bodyMedium, color = Palette.Text)
            }
    }
}

/**
 * Text whose numbers roll when they change: each character that changed slides in from above while the old one drops
 * out below (an odometer), the first value just shows. Characters are matched from the right, so units roll under
 * units ("9 hours" -> "10 hours"); a short stagger from left to right.
 */
@Composable
internal fun RollingText(
    text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier,
    color: Color = Color.Unspecified, fontWeight: FontWeight? = null
) {
    Row(modifier) {
        val n = text.length
        text.forEachIndexed { i, ch ->
            key(n - i) {
                androidx.compose.animation.AnimatedContent(
                    targetState = ch,
                    transitionSpec = {
                        val delay = (i * 30).coerceAtMost(150)
                        androidx.compose.animation.ContentTransform(
                            androidx.compose.animation.slideInVertically(tween(420, delay, FastOutSlowInEasing)) { -it } +
                                androidx.compose.animation.fadeIn(tween(260, delay)),
                            androidx.compose.animation.slideOutVertically(tween(420, delay, FastOutSlowInEasing)) { it } +
                                androidx.compose.animation.fadeOut(tween(220, delay)),
                            0f, androidx.compose.animation.SizeTransform(clip = true)
                        )
                    },
                    modifier = Modifier.clipToBounds(), label = "roll"
                ) { c -> Text(c.toString(), style = style, color = color, fontWeight = fontWeight, maxLines = 1) }
            }
        }
    }
}

/** Icon, then the label over its value ("Time played" / "71 hours"). */
@Composable
private fun RecentStat(icon: Int, label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(painterResource(icon), null, Modifier.padding(top = 1.dp).size(15.dp), tint = Palette.Text)
        Column {
            Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.Text, lineHeight = 15.sp)
            RollingText(value, MaterialTheme.typography.bodySmall.copy(lineHeight = 15.sp), color = Palette.Text2)
        }
    }
}

private fun compact(n: Int): String = when {
    n >= 10_000 -> "${n / 1000}K"
    n >= 1000 -> "%.1fK".format(n / 1000f).replace(".0K", "K")
    else -> n.toString()
}

private val trophyIcons = listOf(
    com.pylux.stream.R.drawable.trophy_platinum, com.pylux.stream.R.drawable.trophy_gold,
    com.pylux.stream.R.drawable.trophy_silver, com.pylux.stream.R.drawable.trophy_bronze
)

private fun TrophyAccountSummary.counts() =
    listOf(earnedTrophies.platinum, earnedTrophies.gold, earnedTrophies.silver, earnedTrophies.bronze)

/** Two rows tall: "Trophies" and the total, the four kinds with their counts, the trophy level and progress to the next. */
@Composable
private fun TrophiesWidget(slot: WidgetSlot, onClick: () -> Unit) {
    val t = HomeWidgetData.trophies
    val em = emphasis("trophies")
    WidgetCard(slot, tall = true, onClick = onClick) { _ ->
        WidgetHeader(Ic.trophy, "Trophies", Modifier.align(Alignment.TopStart), em) {
            if (t != null) RollingText("Total: ${t.counts().sum()}", MaterialTheme.typography.bodyMedium.merge(em))
        }
        if (t == null) { WidgetMessage(if (HomeWidgetData.signedOut) "Sign in to PSN to see trophies" else "Loading…"); return@WidgetCard }
        Row(Modifier.align(Alignment.Center).fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            t.counts().forEachIndexed { i, c ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(painterResource(trophyIcons[i]), null, Modifier.size(46.dp))
                    RollingText(compact(c), MaterialTheme.typography.titleMedium.let { if (DebugFlags.widgetWeight("trophies") == 3) it.merge(em) else it }, Modifier.padding(top = 4.dp))
                }
            }
        }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RollingText("Level ${t.level}", MaterialTheme.typography.bodyMedium, Modifier.weight(1f))
                RollingText("${t.progressPercent}%", MaterialTheme.typography.bodyMedium, color = Palette.Text2)
            }
            Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                Box(Modifier.fillMaxWidth((t.progressPercent / 100f).coerceIn(0f, 1f)).height(3.dp).background(Palette.Text))
            }
        }
    }
}

/**
 * The PS5's Wishlist widget: heart and "Wishlist", the game's name, its price, its box art on the right. The game is the
 * first one on sale (sale price, the old one struck through, the discount), else the cheapest.
 */
@Composable
private fun WishlistWidget(slot: WidgetSlot, onClick: () -> Unit) {
    val w = HomeWidgetData.featuredWish
    val em = emphasis("wishlist")
    WidgetCard(slot, onClick = onClick) { _ ->
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                WidgetHeader(Ic.heart, "Wishlist", Modifier.align(Alignment.TopStart), em, iconWidth = 13.dp)
                if (w == null) {
                    WidgetMessage(when {
                        HomeWidgetData.signedOut -> "Sign in to PSN to see your wishlist"
                        !HomeWidgetData.wishlistLoaded -> "Loading…"
                        HomeWidgetData.wishlist == null -> "Couldn't load your wishlist"
                        else -> "Your wishlist is empty"
                    })
                    return@Box
                }
                Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(w.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (w.isFree) "Free" else w.price, style = MaterialTheme.typography.bodyMedium.merge(em), maxLines = 1)
                        if (w.onSale && w.basePrice.isNotBlank() && w.basePrice != w.price)
                            Text(w.basePrice, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1,
                                textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)
                        // the discount: PS Plus offers in the PS Plus yellow with its icon, a regular sale in white
                        w.discountText?.let { d ->
                            Row(Modifier.clip(RoundedCornerShape(4.dp)).background(if (w.psPlus) Color(0xFFFFC72C) else Color.White)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                if (w.psPlus) Icon(painterResource(Ic.plus), "PS Plus", Modifier.size(11.dp), tint = Color.Black)
                                Text(d, style = androidx.tv.material3.LocalTextStyle.current.merge(em), fontSize = 11.sp, color = Color.Black, maxLines = 1)
                            }
                        }
                    }
                }
            }
            if (w?.artUrl != null)
                AsyncImage(w.artUrl, w.name, Modifier.size(78.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x22FFFFFF)),
                    contentScale = ContentScale.Crop)
        }
    }
}

/** Opens the widget's game on the PlayStation Store website (the store's own page for it). */
private fun openWishInStore(activity: android.app.Activity) {
    val w = HomeWidgetData.featuredWish ?: return
    if (w.id.isBlank()) return
    val url = "https://store.playstation.com/${HomeWidgetData.storeLocale.lowercase()}/product/${w.id}"
    val opened = runCatching {
        activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
    }.isSuccess
    if (!opened) Notices.info(w.name, "No browser on this device to open the store", Ic.heart)
}

private val OnlineGreen = Palette.Green   // the online dot's green everywhere

/** Who is online: how many, their avatars, their names. */
@Composable
private fun FriendsWidget(slot: WidgetSlot, onClick: () -> Unit) {
    val online = HomeWidgetData.friends?.filter { it.isOnline }
    val em = emphasis("friends")
    WidgetCard(slot, onClick = onClick) { _ ->
        WidgetHeader(Ic.friends, "Online Friends", Modifier.align(Alignment.TopStart), em) {
            // the dot and the count only when someone is online ("No friends online" says the rest)
            if (!online.isNullOrEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(OnlineGreen))
                Text("${online.size}", style = MaterialTheme.typography.bodyMedium.merge(em))
            }
        }
        when {
            online == null -> WidgetMessage(if (HomeWidgetData.signedOut) "Sign in to PSN to see friends" else "Loading…")
            online.isEmpty() -> WidgetMessage("No friends online")
            else -> Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    online.take(10).forEach { f ->
                        AsyncImage(f.avatarUrl, f.onlineId, Modifier.size(24.dp).clip(CircleShape).background(Color(0x22FFFFFF)),
                            contentScale = ContentScale.Crop)
                    }
                }
                Text(online.joinToString(", ") { it.onlineId }, style = MaterialTheme.typography.bodySmall, color = Palette.Text2,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Each connected controller as a battery ring with its player number; one controller also shows its name. */
@Composable
private fun ControllersWidget(controllers: List<ControllerUi>, slot: WidgetSlot, onClick: () -> Unit) {
    val pads = controllers.take(4)
    val em = emphasis("controllers")
    WidgetCard(slot, onClick = onClick) { _ ->
        if (pads.isEmpty()) {
            WidgetHeader(Ic.dualsense, "Controllers", Modifier.align(Alignment.TopStart), em, iconSize = 22.5.dp, iconWidth = 16.dp)
            WidgetMessage("No controller connected")
            return@WidgetCard
        }
        if (pads.size == 1) {
            // one pad: the side menu card's ring, then its name, player and battery
            val p = pads[0]
            val colour = batteryColour(p)
            Row(Modifier.align(Alignment.CenterStart).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BatteryRing(p, colour)
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(p.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Player ${p.player}", style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
                    Text(batteryStatus(p), style = MaterialTheme.typography.bodySmall.merge(em), color = colour, maxLines = 1)
                }
            }
        } else {
            // several pads: a ring each with its battery under it
            Row(Modifier.align(Alignment.Center).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                pads.forEach { p ->
                    val colour = batteryColour(p)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        BatteryRing(p, colour)
                        Text(batteryShort(p), style = androidx.tv.material3.LocalTextStyle.current.merge(em), fontSize = 11.sp, lineHeight = 13.sp, color = colour, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** "82%", "Charging · 82%", "Charged", "Low · 9%" (on a cable only "Charging" under 80%, else just the level): the same wording as the side menu card. */
private fun batteryStatus(p: ControllerUi): String {
    val battery = p.pct?.let { "$it%" } ?: "Battery unknown"
    val full = (p.pct ?: 0) >= 100
    return when { p.wired -> if (p.charging && (p.pct ?: 100) < 80) "Charging · $battery" else battery; p.charging && full -> "Charged"; p.charging -> "Charging · $battery"; p.low -> "Low · $battery"; else -> battery }
}

/* ---------- the phone's widgets ---------- */

/** The row the phone's widgets are in: a selected one scrolls it. */
private val LocalWidgetRow = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.foundation.ScrollState> { error("no widget row") }

/** A widget's height, and its width: they're squares. Trophies is two of them and the gap between. */
@Composable
private fun widgetSide(): Dp = if (LocalPhone.current?.wide == true) 112.dp else 100.dp

/** The room over and under sideways Home's widgets for their shadow and the selector, which its fade would cut. */
internal val PhoneWidgetRoom = 10.dp

/** The phone's order: the one picked in Settings > Home, without Recently Played (the games are right under it). */
private fun phoneWidgetOrder(saved: String?, wide: Boolean): List<HomeWidget> {
    val base = if (wide) listOf(HomeWidget.Consoles, HomeWidget.Friends, HomeWidget.Trophies, HomeWidget.Controllers, HomeWidget.Wishlist)
        else listOf(HomeWidget.Consoles, HomeWidget.Friends, HomeWidget.Controllers, HomeWidget.Trophies, HomeWidget.Wishlist)
    val picked = saved?.split(',')?.mapNotNull { s -> base.firstOrNull { it.id == s } }?.distinct().orEmpty()
    return picked + base.filter { it !in picked }
}

private fun widgetBold(size: Float, line: Float, color: Color = Palette.Text) =
    phoneText(size, line, 600, color).copy(fontFamily = com.metallic.chiaki.cloudpadui.ui.theme.NotoSansSemibold)

private val WidgetDim = Color(0x59FFFFFF)
private val WidgetSoft = Color(0xFFC3C6CC)

/** One phone widget. Sideways a solid card like Remote Play's consoles; upright light glass over the game's art. */
@Composable
private fun PhoneWidget(onClick: () -> Unit, label: String, modifier: Modifier = Modifier, long: Boolean = false, backdrop: (@Composable BoxScope.() -> Unit)? = null,
                        content: @Composable BoxScope.() -> Unit) {
    val solid = LocalPhone.current?.wide == true
    val side = widgetSide()
    PhoneTap(onClick, modifier.clearInRow(LocalWidgetRow.current, after = if (solid) 56.dp else 20.dp).size(if (long) side * 2 + 12.dp else side, side), corner = 16.dp, label = label) {
        val shape = RoundedCornerShape(16.dp)
        Box(Modifier.fillMaxSize().then(if (solid) Modifier.phoneLift(16.dp, 6.dp).clip(shape).background(Brush.linearGradient(listOf(Color(0xFF2B2D34), Color(0xFF1E1F24))))
            else Modifier.clip(shape).background(Brush.linearGradient(listOf(Color.White.copy(alpha = .1625f), Color.White.copy(alpha = .091f)))))) { backdrop?.invoke(this) }
        Box(Modifier.fillMaxSize().phoneEdge(16.dp, 1.2f), content = content)
    }
}

/** A square one: its picture, a word and a line about it. */
@Composable
private fun PhoneSquare(onClick: () -> Unit, label: String, modifier: Modifier, title: String, sub: String, titleColour: Color = Palette.Text, dot: Boolean = false,
                        backdrop: (@Composable BoxScope.() -> Unit)? = null, picture: @Composable () -> Unit) {
    val side = widgetSide()
    PhoneWidget(onClick, label, modifier, backdrop = backdrop) {
        Box(Modifier.align(Alignment.TopCenter).padding(top = 12.dp).fillMaxWidth().height(side - 58.dp), contentAlignment = Alignment.Center) { picture() }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = widgetBold(13.5f, 18f, titleColour), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (dot) Box(Modifier.padding(end = 6.dp).size(7.dp).clip(CircleShape).background(OnlineGreen))
                Text(sub, style = phoneText(11.5f, 15f, 400, WidgetSoft), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A console's icon by its weight: neither drawing's middle is the middle of its file (the PS5's pad is at its right). */
@Composable
private fun WidgetConsole(kind: String, size: Dp, on: Boolean) =
    Icon(painterResource(Ic.console(kind)), null, Modifier.offset(x = size * when (kind) { "ps5" -> .046f; "ps4" -> -.0388f; else -> 0f }).size(size), tint = if (on) Color.White else WidgetDim)

/** A trophy's picture and where the cup is in it: each leaves different room around, a silver one came out smaller than a platinum. */
private class Cup(val picture: Int, val l: Int, val t: Int, val r: Int, val b: Int)
private val trophyCups = listOf(
    Cup(com.pylux.stream.R.drawable.trophy_platinum, 66, 26, 190, 222), Cup(com.pylux.stream.R.drawable.trophy_gold, 50, 31, 206, 221),
    Cup(com.pylux.stream.R.drawable.trophy_silver, 55, 41, 201, 221), Cup(com.pylux.stream.R.drawable.trophy_bronze, 55, 41, 201, 221))

/** The cups made so far: a few small pictures, by cup and height. */
private val cupPictures = HashMap<Pair<Int, Int>, androidx.compose.ui.graphics.ImageBitmap>()

/** One of the four cups, the cup itself [height] tall. Made smaller by halves first: straight down to a tag's size it came out jagged. */
@Composable
private fun TrophyCup(i: Int, height: Dp) {
    val cup = trophyCups[i]
    val res = LocalContext.current.resources
    val px = with(androidx.compose.ui.platform.LocalDensity.current) { height.roundToPx() }.coerceAtLeast(1)
    val ratio = (cup.r - cup.l) / (cup.b - cup.t).toFloat()
    val picture = remember(i, px) { cupPictures.getOrPut(i to px) {
        var p = android.graphics.Bitmap.createBitmap(android.graphics.BitmapFactory.decodeResource(res, cup.picture), cup.l, cup.t, cup.r - cup.l, cup.b - cup.t)
        while (p.height > px * 2) p = android.graphics.Bitmap.createScaledBitmap(p, (p.width / 2).coerceAtLeast(1), p.height / 2, true)
        android.graphics.Bitmap.createScaledBitmap(p, Math.round(px * ratio).coerceAtLeast(1), px, true).asImageBitmap()
    } }
    Image(picture, null, Modifier.size(height * ratio, height), contentScale = ContentScale.FillBounds)
}

private fun trophyTotal(t: TrophyAccountSummary) = String.format(Locale.US, "%,d", t.counts().sum())

/** "Ready", "Rest mode" or "Offline": the best any of them is. */
private fun consoleState(l: List<Console>) = when { l.any { it.status == "ready" } -> "Ready"; l.any { it.status == "standby" } -> "Rest mode"; else -> "Offline" }
private fun consoleName(kind: String) = kind.uppercase()

/**
 * Home's widgets on a phone, in one row that scrolls. Sideways with a game [picked] they make room for its logo and tags: small
 * pills, the console's only when that game is installed on one.
 */
@Composable
internal fun PhoneWidgets(consoles: List<Console>, controllers: List<ControllerUi>, prefs: Preferences, onOpenConsoles: () -> Unit, onOpenSideMenu: () -> Unit, picked: RecentGame? = null) {
    WidgetRefresh(prefs)
    val spots = remember { HomeWidget.values().associateWith { FocusRequester() } }
    if (LocalPhone.current?.wide != true) { PhoneSquares(consoles, controllers, prefs, spots, onOpenConsoles, onOpenSideMenu); return }
    val last = remember { arrayOfNulls<RecentGame>(1) }
    if (picked != null) last[0] = picked
    val game = picked ?: last[0]   // (the pills on their way out keep theirs)
    // a controller that comes up to the pills turns them into squares: its selector goes on to the same one
    var land by remember { mutableStateOf<HomeWidget?>(null) }
    LaunchedEffect(picked == null, land) {
        val to = land ?: return@LaunchedEffect
        if (picked != null) return@LaunchedEffect
        for (i in 0 until 8) { androidx.compose.runtime.withFrameNanos { }; if (runCatching { spots.getValue(to).requestFocus() }.isSuccess && i > 1) break }
        land = null
    }
    // 0 = pills, 1 = squares. Both stay built and only their opacity moves: building the squares as they came in held up the
    // very frames they were to fade in on. The two fades overlap, so there's never a moment with neither
    val big = picked == null
    val shown = animateFloatAsState(if (big) 1f else 0f, tween(340, easing = PhoneEase), label = "phoneWidgets")
    val squares by remember(big) { androidx.compose.runtime.derivedStateOf { big || shown.value > 0f } }
    val pills by remember(big) { androidx.compose.runtime.derivedStateOf { !big || shown.value < 1f } }
    // (the pills are lower than the squares: right over the games, the logo and tags are above them)
    Box(Modifier.fillMaxWidth().height(widgetSide() + PhoneWidgetRoom * 2)) {
        if (game != null) Box(Modifier.fillMaxSize().placedWhen { pills }.graphicsLayer { alpha = (1f - shown.value / .7f).coerceIn(0f, 1f) }, contentAlignment = Alignment.BottomStart) {
            // (the one the selector came up on keeps it until its square has it)
            PhonePills(game, consoles, controllers, prefs, !big || land != null, { land = it }, onOpenConsoles, onOpenSideMenu)
        }
        Box(Modifier.fillMaxSize().placedWhen { squares }.graphicsLayer { alpha = ((shown.value - .1f) / .9f).coerceIn(0f, 1f) }, contentAlignment = Alignment.BottomStart) {
            PhoneSquares(consoles, controllers, prefs, spots, onOpenConsoles, onOpenSideMenu, selectable = big)
        }
    }
}

/** Built and measured, but not on the screen (nor under a finger) while [on] is false. */
private fun Modifier.placedWhen(on: () -> Boolean): Modifier = layout { m, c -> val p = m.measure(c); layout(p.width, p.height) { if (on()) p.place(0, 0) } }

@Composable
private fun PhoneSquares(consoles: List<Console>, controllers: List<ControllerUi>, prefs: Preferences, spots: Map<HomeWidget, FocusRequester>, onOpenConsoles: () -> Unit, onOpenSideMenu: () -> Unit,
                         /** a controller can get to them */ selectable: Boolean = true) {
    val wide = LocalPhone.current?.wide == true
    val side = widgetSide()
    val activity = LocalContext.current.findActivity()
    val signedOut = HomeWidgetData.signedOut
    val order = phoneWidgetOrder(com.metallic.chiaki.cloudpadui.data.HomeLayout.order, wide)
    val row = rememberScrollState()
    // (sideways the row fades out at its right: the last widget rests before that)
    androidx.compose.runtime.CompositionLocalProvider(LocalWidgetRow provides row) {
    Row(Modifier.fillMaxWidth().horizontalScroll(row).padding(start = 20.dp, end = if (wide) 56.dp else 20.dp, top = if (wide) PhoneWidgetRoom else 0.dp, bottom = if (wide) PhoneWidgetRoom else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (w in order) key(w) {
            val at = Modifier.focusRequester(spots.getValue(w)).focusProperties { canFocus = selectable }
            when (w) {
            HomeWidget.Consoles -> {
                // PS5s first; the ones that aren't on are dimmed
                val all = consoles.sortedByDescending { it.kind }
                val ready = all.count { it.status == "ready" }
                val kinds = all.map { it.kind }.distinct()
                val title = when { all.isEmpty() -> "Add console"; all.size == 1 -> consoleName(all[0].kind); all.size == 2 && kinds.size == 2 -> kinds.joinToString(" + ") { consoleName(it) }; else -> "${all.size} consoles" }
                val sub = when {
                    all.isEmpty() -> "None yet"
                    all.size == 1 || ready == 0 -> consoleState(all)
                    ready == all.size -> if (ready == 2) "Both ready" else "All ready"
                    all.size == 2 && kinds.size == 2 -> "${consoleName(all.first { it.status == "ready" }.kind)} ready"
                    else -> "$ready ready"
                }
                PhoneSquare(onOpenConsoles, "Consoles: $title, $sub", at, title, sub) {
                    if (all.isEmpty()) Canvas(Modifier.size(side - 66.dp)) {
                        val a = size.width * 5 / 24; val z = size.width - a; val m = size.width / 2; val t = size.width * 1.7f / 24
                        drawLine(Color.White, Offset(a, m), Offset(z, m), t, StrokeCap.Round); drawLine(Color.White, Offset(m, a), Offset(m, z), t, StrokeCap.Round)
                    } else Row(horizontalArrangement = Arrangement.spacedBy(if (all.size > 2) 3.dp else 8.dp)) {
                        val icon = side - when (all.size) { 1 -> 67.dp; 2 -> 75.dp; else -> 82.dp }
                        all.take(3).forEach { WidgetConsole(it.kind, icon, it.status == "ready") }
                    }
                }
            }
            HomeWidget.Friends -> {
                val online = HomeWidgetData.friends?.filter { it.isOnline }
                val one = online?.singleOrNull()
                PhoneSquare({ SidebarRequest.friends = true; onOpenSideMenu() }, "Friends", at, one?.onlineId ?: "Friends",
                    when { online == null -> if (signedOut) "Sign in" else "Loading…"; online.isEmpty() -> "None online"; one != null -> "Online"; else -> "${online.size} online" }, dot = !online.isNullOrEmpty()) {
                    when {
                        online.isNullOrEmpty() -> Icon(painterResource(Ic.friends), null, Modifier.size(side - 76.dp), tint = WidgetDim)
                        one != null -> AsyncImage(one.avatarUrl, null, Modifier.size(side - 64.dp).clip(CircleShape).background(Color(0xFF34436A)), contentScale = ContentScale.Crop)
                        else -> FriendFaces(online, (side - 60.dp) * .72f, 14.dp)
                    }
                }
            }
            HomeWidget.Trophies -> {
                val t = HomeWidgetData.trophies
                PhoneWidget({ if (activity != null) TrophyGames.show(activity, prefs) }, "Trophies", at, long = true) {
                    val top = phoneText(11.5f, 16f, 500, Color(0xFFD3D5DA))
                    Text(if (t == null) "Trophies" else "Level ${t.level}", Modifier.align(Alignment.TopStart).padding(start = 13.dp, top = 10.dp), style = top, maxLines = 1)
                    if (t == null) Text(if (signedOut) "Sign in to see trophies" else "Loading…", Modifier.align(Alignment.BottomStart).padding(start = 13.dp, bottom = 10.dp), style = phoneText(11.5f, 15f, 400, WidgetSoft), maxLines = 1)
                    else {
                        Text("${trophyTotal(t)} trophies", Modifier.align(Alignment.TopEnd).padding(end = 13.dp, top = 10.dp), style = top, maxLines = 1)
                        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 15.dp, end = 15.dp, bottom = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            t.counts().forEachIndexed { i, c -> Column(Modifier.width(46.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                TrophyCup(i, side * .25f)
                                RollingText(compact(c), widgetBold(12.5f, 16f), Modifier.padding(top = 8.dp))
                            } }
                        }
                    }
                }
            }
            HomeWidget.Controllers -> {
                val low = controllers.filter { !it.wired }.minByOrNull { it.pct ?: 101 }
                val one = controllers.singleOrNull()
                PhoneSquare(onOpenSideMenu, "Controllers", at,
                    when { one != null -> one.pct?.let { "$it%" } ?: one.name; controllers.size == 2 -> controllers.joinToString(" · ") { c -> batteryShort(c) }; controllers.isEmpty() -> "Controller"; else -> "${controllers.size} controllers" },
                    when { one != null -> if (one.wired) (if (one.charging && (one.pct ?: 100) < 80) "Charging" else one.name) else if (one.charging) (if ((one.pct ?: 0) >= 100) "Charged" else "Charging") else if (one.pct == null) "Player ${one.player}" else one.name
                        controllers.size == 2 -> "2 controllers"; controllers.isEmpty() -> "Press PS"; else -> low?.pct?.let { "$it% lowest" } ?: "Connected" },
                    titleColour = if (one?.low == true && !one.wired) batteryColour(one) else Palette.Text) {
                    if (controllers.isEmpty()) Icon(painterResource(Ic.dualsense), null, Modifier.size(side - 62.dp), tint = WidgetDim)
                    else Row(horizontalArrangement = Arrangement.spacedBy(if (controllers.size > 2) 4.dp else 8.dp)) {
                        val ring = (side - when (controllers.size) { 1 -> 60.dp; 2 -> 72.dp; else -> 82.dp }).coerceAtLeast(24.dp)
                        controllers.take(3).forEach { PhoneRing(it, ring) }
                    }
                }
            }
            HomeWidget.Wishlist -> {
                val g = HomeWidgetData.featuredWish
                PhoneSquare({ if (activity != null) openWishInStore(activity) }, "Wishlist", at, "Wishlist", when {
                    g != null -> if (g.isFree) "Free now" else g.discountText?.takeIf { it.isNotBlank() }?.let { "$it now" } ?: g.price
                    signedOut -> "Sign in"; !HomeWidgetData.wishlistLoaded -> "Loading…"; HomeWidgetData.wishlist == null -> "Couldn't load"; else -> "Empty" },
                    backdrop = g?.artUrl?.let { url -> {
                        AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = androidx.compose.ui.BiasAlignment(0f, -.4f))
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.35f to Color(0x200D0E12), 1f to Color(0xEE0D0E12))))
                    } }) { if (g?.artUrl == null) Icon(painterResource(Ic.heart), null, Modifier.size(side - 74.dp), tint = WidgetDim) }
            }
            HomeWidget.Recent -> Unit
        } }
    }
    }
}

/** Up to three friends' pictures, each a little over the one before. */
@Composable
private fun FriendFaces(online: List<Friend>, size: Dp, over: Dp) = Row(horizontalArrangement = Arrangement.spacedBy(-over)) {
    online.take(3).forEach { f -> AsyncImage(f.avatarUrl, null, Modifier.size(size + 4.dp).clip(CircleShape).background(Color(0xFF24262C)).padding(2.dp).clip(CircleShape).background(Color(0xFF34436A)), contentScale = ContentScale.Crop) }
}

/** The widgets as small pills, while a game is picked sideways. */
@OptIn(androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
private fun PhonePills(game: RecentGame?, consoles: List<Console>, controllers: List<ControllerUi>, prefs: Preferences, selectable: Boolean, onSelect: (HomeWidget) -> Unit, onOpenConsoles: () -> Unit, onOpenSideMenu: () -> Unit) {
    val activity = LocalContext.current.findActivity()
    val row = rememberScrollState()
    androidx.compose.runtime.CompositionLocalProvider(LocalWidgetRow provides row) {
    Row(Modifier.fillMaxWidth().horizontalScroll(row).padding(start = 20.dp, end = 47.dp, top = PhoneWidgetRoom, bottom = PhoneWidgetRoom)) {
        for (w in phoneWidgetOrder(com.metallic.chiaki.cloudpadui.data.HomeLayout.order, true)) key(w) { when (w) {
            HomeWidget.Consoles -> {
                val on = consoles.filter { c -> game?.consoles?.any { it.first.id == c.id } == true }
                val kept = remember { arrayOf(on) }
                if (on.isNotEmpty()) kept[0] = on
                val shown = kept[0]
                androidx.compose.animation.AnimatedVisibility(on.isNotEmpty(), enter = fadeIn(tween(220)) + androidx.compose.animation.expandHorizontally(tween(260)),
                    exit = fadeOut(tween(140)) + androidx.compose.animation.shrinkHorizontally(tween(260))) {
                    val state = consoleState(shown)
                    PhonePill("Consoles, $state", selectable, { onSelect(w) }, onOpenConsoles) {
                        val best = shown.filter { consoleState(listOf(it)) == state }.map { it.kind }.distinct().sortedDescending()
                        best.forEach { Icon(painterResource(Ic.console(it)), null, Modifier.size(17.dp), tint = Color.White) }
                        PillText(state)
                    }
                }
            }
            HomeWidget.Friends -> HomeWidgetData.friends?.filter { it.isOnline }?.let { online ->
                PhonePill("Friends", selectable, { onSelect(w) }, { SidebarRequest.friends = true; onOpenSideMenu() }) {
                    if (online.isEmpty()) Icon(painterResource(Ic.friends), null, Modifier.size(16.dp), tint = WidgetDim) else FriendFaces(online, 22.dp, 7.dp)
                    PillText(if (online.isEmpty()) "None online" else "${online.size} online")
                }
            }
            HomeWidget.Trophies -> HomeWidgetData.trophies?.let { t ->
                PhonePill("Trophies", selectable, { onSelect(w) }, { if (activity != null) TrophyGames.show(activity, prefs) }) {
                    Row(Modifier.padding(end = 2.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) { for (i in 0..3) TrophyCup(i, 12.5.dp) }
                    PillText(trophyTotal(t))
                }
            }
            HomeWidget.Controllers -> if (controllers.isNotEmpty()) PhonePill("Controllers", selectable, { onSelect(w) }, onOpenSideMenu) {
                Icon(painterResource(Ic.dualsense), null, Modifier.size(18.dp), tint = Color.White)
                PillText(controllers.take(2).joinToString(" · ") { c -> batteryShort(c) }, controllers.singleOrNull()?.takeIf { it.low && !it.wired }?.let { batteryColour(it) } ?: Color.White)
            } else Unit
            HomeWidget.Wishlist, HomeWidget.Recent -> Unit
        } }
    }
    }
}

/** (it keeps the gap to the next one itself, so one that isn't there leaves none. No selector on it: that goes on to its square at once) */
@Composable
private fun PhonePill(label: String, selectable: Boolean, onSelect: () -> Unit, onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    PhoneTap(onClick, Modifier.padding(end = 9.dp).focusProperties { canFocus = selectable }.height(34.dp), corner = 17.dp, onFocus = { if (!PhoneUi.touching) onSelect() }, label = label, ring = false) {
        Row(Modifier.fillMaxHeight().clip(CircleShape).background(Color(0xD91E1F24)).phoneEdge(17.dp, 1.2f).padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp), content = content)
    }
}

@Composable
private fun PillText(text: String, colour: Color = Color.White) = Text(text, style = phoneText(12.5f, 17f, 500, colour), maxLines = 1)

/** The side menu's battery ring at a phone widget's size. */
@Composable
private fun PhoneRing(p: ControllerUi, size: Dp = 46.dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        val k = size / 64.dp
        Box(Modifier.requiredSize(64.dp).graphicsLayer { scaleX = k; scaleY = k }, contentAlignment = Alignment.Center) { BatteryRing(p, batteryColour(p)) }
    }
}
