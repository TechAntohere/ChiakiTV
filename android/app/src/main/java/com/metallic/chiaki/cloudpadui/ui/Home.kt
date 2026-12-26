package com.metallic.chiaki.cloudpadui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.list.TvLazyRow
import androidx.tv.foundation.lazy.list.items
import androidx.tv.foundation.lazy.list.itemsIndexed
import androidx.tv.foundation.lazy.list.rememberTvLazyListState
import androidx.tv.material3.*
import coil.compose.AsyncImage
import coil.imageLoader
import androidx.compose.ui.platform.LocalContext
import com.metallic.chiaki.cloudpadui.data.Accounts
import com.metallic.chiaki.cloudpadui.data.Settings
import com.metallic.chiaki.cloudpadui.data.Catalog
import com.metallic.chiaki.cloudpadui.data.CloudGame as ScrapedCloudGame
import com.metallic.chiaki.cloudpadui.data.CloudScrape
import com.metallic.chiaki.cloudpadui.data.GameArt
import com.metallic.chiaki.cloudpadui.data.CloudTitle
import com.metallic.chiaki.cloudpadui.data.Console
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.Game
import com.metallic.chiaki.cloudpadui.data.Library
import com.metallic.chiaki.cloudpadui.data.artUri
import com.metallic.chiaki.cloudpadui.data.stableImageRequest
import com.metallic.chiaki.cloudpadui.data.genreLabel
import com.metallic.chiaki.cloudpadui.ui.theme.Inter
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.cloudplay.model.CloudGame as PlayableCloudGame
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal enum class Tab { Home, RemotePlay, Cloud }

/** Screens drawn over Home (side menu, popups) keep controller focus inside: pressing past their top or bottom edge used
 *  to move focus onto Home behind them, which the controller then drove instead. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.focusTrap(active: Boolean = true): Modifier = this
    // not active = fading out: focus goes back to Home at once, and nothing can move into what's about to go
    .focusProperties {
        if (active) exit = { androidx.compose.ui.focus.FocusRequester.Cancel }
        else enter = { androidx.compose.ui.focus.FocusRequester.Cancel }
    }
    .focusGroup()

/** [value], or the equal one handed out before it: compared once per new instance, not on every recomposition. */
@Composable
private fun <T> sameInstance(value: T): T {
    val held = remember { object { var seen: Any? = value; var kept: Any? = value } }
    if (held.seen !== value) { held.seen = value; if (held.kept != value) held.kept = value }
    @Suppress("UNCHECKED_CAST") return held.kept as T
}

/** Controllers already asked "Who's playing?" while the app runs (Home restarts must not ask again). */
internal val whoIsPlayingAsked = mutableSetOf<String>()
/** descriptor -> device id of the connection it was last asked on (or let go on). A pad left without a profile of its
 *  own (skipped, let go by "Switch controllers", or sharing player 1's) is asked again only once it reconnects. */
internal val whoIsPlayingAskedOn = mutableMapOf<String, Int>()

@OptIn(ExperimentalTvMaterial3Api::class, androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
fun HomeScreen(
    consoles: List<Console> = Catalog.consoles,
    consoleGames: Map<String, List<Game>> = emptyMap(),
    cloudGames: List<PlayableCloudGame> = emptyList(),
    cloudLastPlayed: Map<String, Long> = emptyMap(),
    controllers: List<ControllerUi> = emptyList(),
    psnAvatarUrl: String = "",
    onConsoleConnect: (String) -> Unit = {},
    /** a console card's menu: Wake from rest mode (without connecting) and Remove console, by console id */
    onConsoleWake: (String) -> Unit = {},
    onConsoleRemove: (String) -> Unit = {},
    /** Play on a cloud game: the stream screen opens straight away and allocates the server behind [LaunchTarget]'s
     *  waiting scene (one screen, like Remote Play). */
    onCloudLaunch: (PlayableCloudGame, LaunchTarget) -> Unit = { _, _ -> }
) {
    val homeContext = LocalContext.current
    val homeImageLoader = homeContext.imageLoader
    // a reload with the same games keeps the list it had: as a new one, every update of Home compared the two game by game
    @Suppress("NAME_SHADOWING") val cloudGames = sameInstance(cloudGames)
    @Suppress("NAME_SHADOWING") val consoleGames = sameInstance(consoleGames)
    @Suppress("NAME_SHADOWING") val cloudLastPlayed = sameInstance(cloudLastPlayed)
    // Debug "Preview: extra PS4 console" (or "Play: rest mode wake"): a PS4 in rest mode after your own
    @Suppress("NAME_SHADOWING")
    val consoles = (if (com.metallic.chiaki.cloudpadui.data.DebugFlags.previewPs4Console || PreviewConsole.shown)
        consoles + PreviewConsole.console else consoles).let { list ->
        // Debug "Screenshots: consoles show online": every console as Ready (looks only)
        if (!com.metallic.chiaki.cloudpadui.data.DebugFlags.screenshotConsolesOnline) list
        else list.map { it.copy(status = "ready", label = "Ready", go = "Connect") }
    }
    // the Home tab is always there; the app opens on the tab chosen in Settings › Home ("Open on")
    val homeTab = true
    var tab by remember {
        mutableStateOf(when (com.metallic.chiaki.cloudpadui.data.HomeLayout.startTab) {
            1 -> Tab.RemotePlay; 2 -> Tab.Cloud; else -> Tab.Home
        })
    }
    /** The tab [step] places along from this one (L1 -1, R1 +1), stopping at the ends. */
    fun tabStep(step: Int): Tab {
        val tabs = if (homeTab) listOf(Tab.Home, Tab.RemotePlay, Tab.Cloud) else listOf(Tab.RemotePlay, Tab.Cloud)
        return tabs[(tabs.indexOf(tab) + step).coerceIn(0, tabs.size - 1)]
    }
    var focusedConsole by remember { mutableStateOf(consoles.firstOrNull()?.id.orEmpty()) }
    var cloudSel by remember { mutableIntStateOf(0) }
    // which way the Cloud row last moved (+1 right, -1 left): the hero art slides in from that side
    var cloudArtDir by remember { mutableIntStateOf(0) }
    var cloudArt by remember { mutableStateOf<GameArt?>(null) }
    /** the game whose Cloud backdrop is on screen (its transition started): the hero's logo and text follow it */
    var cloudShownConcept by remember { mutableStateOf<Long?>(null) }
    val hf = remember { HomeFocus() }
    // switching tabs lands in the content, never on the top bar: Remote Play -> the console card,
    // Cloud -> the game tile (first one, or the one you were on); the new section restores on first show
    fun switchTab(t: Tab) {
        if (t == tab) return
        // the gliding selector stays put while the old tab's content slides away, then warps to the new tab's item
        ActiveGlide.current?.detach()
        hf.forget()   // the new tab starts where switching puts it, not at a restore left over
        hf.onTop = false
        hf.pendingTab = true
        if (t == Tab.RemotePlay) hf.rpZone = "hero" else hf.cloudZone = "row"
        tab = t
    }
    var libraryOpen by remember { mutableStateOf(false) }
    var librarySearch by remember { mutableStateOf(false) }   // open Library with the search keyboard up
    var sidebarOpen by remember { mutableStateOf(false) }
    var homeHasFocus by remember { mutableStateOf(false) }
    var previewLaunch by remember { mutableStateOf<LaunchTarget?>(null) }
    // "Who's playing?" / add-account popup
    var accountPopup by remember { mutableStateOf<AccountPopupRequest?>(null) }
    var addConsoleOpen by remember { mutableStateOf(false) }
    // something opens over Home: where focus is now is where closing it goes back to (HomeFocus.restore)
    val overHome = sidebarOpen || libraryOpen || previewLaunch != null || accountPopup != null || addConsoleOpen
    LaunchedEffect(overHome) { if (overHome) hf.save() }
    LaunchedEffect(com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestAddConsole) {
        if (com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestAddConsole) {
            com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestAddConsole = false
            addConsoleOpen = true
        }
    }
    LaunchedEffect(com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestSignIn) {
        if (com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestSignIn) {
            com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestSignIn = false
            sidebarOpen = false
            accountPopup = AccountPopupRequest(startAdd = true)
        }
    }
    val popupPrefs = remember { com.metallic.chiaki.common.Preferences(homeContext) }
    val homeScope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        Settings.item("acc", 1).action = { sidebarOpen = false; accountPopup = AccountPopupRequest(startAdd = true) }
    }
    // player 1 = the controller on the main account, else the first one; only it drives the UI (InputGate)
    LaunchedEffect(controllers, Accounts.assignments, Accounts.mainId) {
        com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId =
            (controllers.firstOrNull { c -> Accounts.accountFor(c.descriptor)?.let { Accounts.isMain(it) } == true } ?: controllers.firstOrNull())?.deviceId
        android.util.Log.i("WhoIsPlaying", "player 1 = device ${com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId}; pads=" +
            controllers.joinToString { "${it.deviceId}:${it.colorName}->${Accounts.accountFor(it.descriptor)?.onlineId}" })
    }
    // "Who's playing?": which account a controller belongs to (a second player needs their own account). It used to ask
    // for every unassigned controller, even with one account or one controller, on top of other screens, and again
    // after every Home restart (sign-in, profile switch, permission) - so it popped up seemingly at random. Now:
    //  - one account, or one controller: nothing to choose - it is player 1, on this profile's account, silently;
    //  - two+ accounts and a second controller: player 1 stays on this profile, only the other one is asked;
    //  - only while Home itself is showing (no library / side menu / add console / sign-in / launch on top);
    //  - each controller once while the app runs ([whoIsPlayingAsked] outlives Home restarts).
    LaunchedEffect(controllers, Accounts.accounts, Accounts.assignments, Accounts.mainId, previewLaunch, accountPopup, sidebarOpen, libraryOpen, addConsoleOpen) {
        val main = Accounts.accounts.firstOrNull { Accounts.isMain(it) } ?: return@LaunchedEffect
        if (controllers.isEmpty()) return@LaunchedEffect
        val unassigned = controllers.filter { it.descriptor.isNotBlank() && it.descriptor !in Accounts.assignments }
        val playerOne = controllers.firstOrNull { c -> Accounts.accountFor(c.descriptor)?.let { Accounts.isMain(it) } == true }
            ?: controllers.first()
        if (Accounts.accounts.size == 1 || controllers.size == 1) {
            unassigned.forEach { Accounts.assign(homeContext, popupPrefs, it.descriptor, main) }
            return@LaunchedEffect
        }
        if (playerOne in unassigned) Accounts.assign(homeContext, popupPrefs, playerOne.descriptor, main)
        if (accountPopup != null || previewLaunch != null || sidebarOpen || libraryOpen || addConsoleOpen) return@LaunchedEffect
        // every pad besides player 1 is asked once per app run (as the PS5 asks each time a controller turns on), even
        // with an account saved from an earlier session - the popup focuses that one. Only asking pads without an
        // account meant a pad that had played before was never asked again.
        // A pad without a profile of its own (none, or player 1's - both pads on one profile happened when one got
        // the main profile automatically while the other still had it saved) is asked again on a new connection.
        val playerOneAccount = Accounts.assignments[playerOne.descriptor]
        val next = controllers.firstOrNull {
            if (it == playerOne || it.descriptor.isBlank()) return@firstOrNull false
            val ownProfile = it.descriptor in Accounts.assignments && Accounts.assignments[it.descriptor] != playerOneAccount
            it.descriptor !in whoIsPlayingAsked || (!ownProfile && whoIsPlayingAskedOn[it.descriptor] != it.deviceId)
        } ?: return@LaunchedEffect
        // let the connection settle (it can flicker in) and its DualSense reading arrive: asked after 600 ms, the
        // popup opened before the pad's colour was known (a new reading restarts this wait, so the ask carries it)
        kotlinx.coroutines.delay(1200)
        whoIsPlayingAsked += next.descriptor
        whoIsPlayingAskedOn[next.descriptor] = next.deviceId
        android.util.Log.i("WhoIsPlaying", "asking device ${next.deviceId} (${next.colorName})")
        accountPopup = AccountPopupRequest(controller = next)
    }
    // the last list handed out: a rebuild with the same games in the same order keeps it (a new list restarted everything
    // keyed on it, the image warm-up included, as a stream closed)
    val lastValidated = remember { arrayOfNulls<List<PlayableCloudGame>>(1) }
    val validatedCloudGames = remember(cloudGames, cloudLastPlayed) { android.os.Trace.beginSection("CP:validatedCloudGames"); try {
        // The Cloud row is the subscription/free streaming library. Do not collapse it to
        // the owned-entitlement subset merely because the account owns one game: that hid
        // valid catalog titles such as GTA V and Ghost of Tsushima. Conversely, an owned
        // entitlement alone is not proof of cloud support (PSVR2 titles are the counterexample).
        val availableCatalog = cloudGames.filter {
            (it.psCatalog || it.plusCatalog || it.freeToPlay) &&
                it.streamableStatus != com.metallic.chiaki.cloudplay.model.StreamableStatus.NOT_STREAMABLE
        }
        val provenOwnedFallback = cloudGames.filter {
            (it.isOwned && it.streamableStatus == com.metallic.chiaki.cloudplay.model.StreamableStatus.STREAMABLE) || it.plusLocked
        }
        // Owned PS5 games stream from the PS5 cloud whether or not a PS Plus catalog lists them (bought games like
        // Astro Bot are in no catalog, so the catalog filter above hid them everywhere). The PS Portal's rule
        // (isStreamableByEST): the owned entitlement's own streamingSupported - carried into STREAMABLE by
        // PsCloudOwnership - plus libchiaki-core's rule: every owned PS5 title unless known not to stream (a launch
        // Sony rejected). Owned games matched into the public streaming catalog (ASTRO BOT) carry no STREAMABLE
        // flag of their own; they used to be dropped the moment any other owned game had the flag.
        val ownedPs5 = cloudGames.filter {
            it.isOwned && it.platform.equals("ps5", ignoreCase = true) &&
                it.streamableStatus != com.metallic.chiaki.cloudplay.model.StreamableStatus.NOT_STREAMABLE
        }
		availableCatalog.ifEmpty { provenOwnedFallback }
            .let { listed -> (listed + ownedPs5 + cloudGames.filter { it.plusLocked }).distinctBy { it.productId } }
            // (each game's sort keys worked out once, not in every comparison)
            .map { g -> Triple(g, cloudLastPlayed[g.productId] ?: 0L, g.name.lowercase()) }
            .sortedWith(
                compareBy<Triple<PlayableCloudGame, Long, String>> { it.first.plusLocked }
                    .thenByDescending { it.first.platform.equals("ps5", ignoreCase = true) }
                    .thenByDescending { it.second }
                    .thenBy { it.third }
            )
            .map { it.first }
            .let { fresh -> lastValidated[0]?.takeIf { it == fresh } ?: fresh.also { lastValidated[0] = it } }
    } finally { android.os.Trace.endSection() } }

    // the recently played row's games, worked out here rather than inside the Home tab: the tab's content is rebuilt on
    // every switch to it, and so was this list (each cloud game's name normalised and matched against the consoles')
    val builtRecent = remember(validatedCloudGames, cloudLastPlayed, consoleGames, consoles) {
        android.os.Trace.beginSection("CP:buildRecentGames")
        try { buildRecentGames(consoles, consoleGames, validatedCloudGames, cloudLastPlayed) } finally { android.os.Trace.endSection() }
    }
    // the game you're in now (what the console's card says) goes by the time it was seen, so it's first while it's still
    // running: PSN's played list only has it once it's closed
    val inGame = com.metallic.chiaki.cloudpadui.data.NowPlaying.latest
    val allRecent = remember(builtRecent, inGame) { withInGame(builtRecent, inGame) }
    val recentGames = remember(allRecent) { allRecent.take(RECENT_MAX) }

    // the Cloud tab's row: a game's PS5 and PS4 versions are one tile, as in the library; pressing it asks which. A
    // version needing PS Plus keeps its own tile beside one that doesn't. What you played last comes first, PS5 or PS4,
    // by the same times as Home's Recently played (a PS4 game was behind every PS5 one, so never seen); then the games
    // not played yet, PS5 first. While PS5 cloud is unavailable (Ps5Cloud), games only on PS5 come after all of those that
    // can be streamed, played or not, so the first tile is always one you can start. The same list is kept while nothing moved: a new one restarts what's keyed on it
    val removedCtx = LocalContext.current
    var cloudRemoved by remember(com.metallic.chiaki.cloudpadui.data.Accounts.epoch) {
        mutableStateOf(com.metallic.chiaki.common.Preferences(removedCtx).getCloudRowRemoved())
    }
    val cloudEntries = sameInstance(remember(validatedCloudGames, allRecent, cloudRemoved) {
        fun ps5(g: PlayableCloudGame) = g.platform.equals("ps5", ignoreCase = true)
        val played = HashMap<String, Long>()
        allRecent.forEach { e -> e.clouds.forEach { played[it.productId] = e.lastPlayed } }
        groupVersions(validatedCloudGames)
            .flatMap { v -> if (v.distinctBy { it.plusLocked }.size > 1) v.map { listOf(it) } else listOf(v) }
            .map { v -> v to v.maxOf { maxOf(played[it.productId] ?: 0L, cloudLastPlayed[it.productId] ?: 0L) } }
            // taken off the row from its menu: back once it's played again
            .filterNot { (v, last) -> last <= (v.maxOf { cloudRemoved[it.productId] ?: 0L }.takeIf { it > 0L } ?: return@filterNot false) }
            .sortedWith(compareBy<Pair<List<PlayableCloudGame>, Long>> { it.first.first().plusLocked }
                .thenByDescending { it.first.any { g -> com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(g.platform) } }
                .thenByDescending { it.second }.thenByDescending { it.first.any(::ps5) })
            .map { it.first }
    })
    val cloudRow = remember(cloudEntries) { cloudEntries.map { it.first() } }
    val cloudVersions = remember(cloudEntries) { cloudEntries.filter { it.size > 1 }.associateBy { it.first().productId } }

    // the connection test borrows one of these for Sony's datacenter list (the same checked list as the Cloud row)
    LaunchedEffect(validatedCloudGames) { com.metallic.chiaki.cloudpadui.data.ConnectionTest.candidates = validatedCloudGames }

    // Bounded progressive cache: only the visible/near-visible rows. Do not crawl
    // the full catalog in the background; that was causing permanent decode churn.
    LaunchedEffect(consoleGames, validatedCloudGames) {
        val consoleVisible = consoleGames.values.flatten().take(12)
        val bundled = consoleVisible.flatMap { game ->
            game.artKey?.let { key -> listOf("cover", "icon", "logo", "bg", "char").map { artUri(key, it) } }.orEmpty()
        }
        bundled.distinct().forEach { url ->
            homeImageLoader.enqueue(stableImageRequest(homeContext, url, "bundled:$url"))
        }
        consoleVisible.forEach { game ->
            game.imageUrl?.takeIf(String::isNotBlank)?.let { url ->
                val id = game.titleId?.takeIf(String::isNotBlank) ?: game.name
                homeImageLoader.enqueue(stableImageRequest(homeContext, url, "console:$id:square"))
            }
        }
        // Give Home time to settle, then warm only the first cloud viewport.
        delay(1_500)
        cloudRow.take(10).forEach { game ->
            val id = game.conceptId.ifBlank { game.productId }
            if (game.imageUrl.isNotBlank())
                homeImageLoader.enqueue(stableImageRequest(homeContext, game.imageUrl, "cloud:$id:square"))
            if (game.landscapeImageUrl.isNotBlank())
                homeImageLoader.enqueue(stableImageRequest(homeContext, game.landscapeImageUrl, "cloud:$id:landscape", 1920, 1080))
        }
    }

    // Cloud launches open the stream screen straight away (onCloudLaunch): it allocates the server behind the waiting
    // scene and opens onto the live video. previewLaunch (Home's own copy of that scene) is no longer set by them.
    // Debug "Play: cloud queue screen": a pretend server queue (8, 7, 4, 3, 0 ahead, then the server is ready)
    var queueDemo by remember { mutableStateOf(false) }
    var demoStatus by remember { mutableStateOf<String?>(null) }
    var demoReady by remember { mutableStateOf<Boolean?>(null) }
    val closeLaunch = { previewLaunch = null; queueDemo = false; demoStatus = null; demoReady = null; hf.restore() }
    LaunchedEffect(queueDemo) {
        if (!queueDemo) return@LaunchedEffect
        demoReady = false
        for ((i, q) in listOf(8, 7, 4, 3, 0).withIndex()) {
            demoStatus = "Allocating streaming slot - Queue position: $q - Attempt ${i + 1}"
            kotlinx.coroutines.delay(if (q == 0) 4000 else 4500)
        }
        demoReady = true
    }

    // Debug previews of the stream's own animations, no stream (or PS Plus) needed
    val latestCloudGames = androidx.compose.runtime.rememberUpdatedState(validatedCloudGames)
    val latestCloudArt = androidx.compose.runtime.rememberUpdatedState(cloudArt)
    LaunchedEffect(Unit) {
        val dbx = com.metallic.chiaki.cloudpadui.data.Settings.cats.first { it.id == "dbx" }.items
        dbx.firstOrNull { it.title == "Play: cloud queue screen" }?.action = {
            sidebarOpen = false
            val g = latestCloudGames.value.firstOrNull()
            previewLaunch = LaunchTarget(
                title = g?.name ?: "Preview", mode = "cloud", kind = "cloud", artKey = null, hue = 0xFF2A6BFF,
                meta = "${g?.platform?.uppercase() ?: "PS5"} · Cloud", steps = listOf("Connecting", "Starting stream"),
                conceptId = g?.conceptId?.toLongOrNull(), productId = g?.productId,
                imageUrl = g?.landscapeImageUrl?.takeIf { it.isNotBlank() }
            )
            queueDemo = true
        }
        // the Remote Play connect screen: PS5, PS4, and a PS5 quick launch (a cloud game's art and logo)
        fun previewConsole(kind: String, quick: Boolean) {
            sidebarOpen = false
            val consoleName = consoles.firstOrNull { it.kind == kind }?.name ?: if (kind == "ps5") "PS5" else "PS4"
            val g = if (quick) latestCloudGames.value.firstOrNull { it.conceptId.toLongOrNull() != null } else null
            previewLaunch = LaunchTarget(
                title = g?.name ?: consoleName, mode = "con", kind = kind, artKey = null, hue = 0xFF2A6BFF,
                meta = (if (kind == "ps5") "PS5" else "PS4") + " · " + (if (g != null) consoleName else "Remote Play"),
                steps = listOf("Finding $consoleName", "Negotiating Remote Play", "Starting stream"),
                conceptId = g?.conceptId?.toLongOrNull()
            )
        }
        dbx.firstOrNull { it.title == "Play: Remote Play connect (PS5)" }?.action = { previewConsole("ps5", false) }
        dbx.firstOrNull { it.title == "Play: Remote Play connect (PS4)" }?.action = { previewConsole("ps4", false) }
        dbx.firstOrNull { it.title == "Play: Remote Play quick launch" }?.action = { previewConsole("ps5", true) }
        // a console waking from rest mode: the preview PS4 on the Remote Play tab, selected, plays the selector's colours
        dbx.firstOrNull { it.title == "Play: rest mode wake" }?.action = {
            PreviewConsole.shown = true
            focusedConsole = PreviewConsole.ID
            if (tab != Tab.RemotePlay) switchTab(Tab.RemotePlay)
            hf.forget(); hf.onTop = false; hf.rpZone = "hero"
            sidebarOpen = false
            // the Remote Play tab puts the selector on it once the side menu is away, then wakes it
            PreviewConsole.demoTick++
        }
        dbx.firstOrNull { it.title == "Play: stream launch animation" }?.action = {
            sidebarOpen = false
            val g = latestCloudGames.value.firstOrNull()
            previewLaunch = LaunchTarget(
                title = g?.name ?: "Preview", mode = "cloud", kind = "cloud", artKey = null, hue = 0xFF2A6BFF,
                meta = "${g?.platform?.uppercase() ?: "PS5"} · Cloud", steps = listOf("Connecting", "Starting stream"),
                conceptId = g?.conceptId?.toLongOrNull(), productId = g?.productId,
                imageUrl = g?.landscapeImageUrl?.takeIf { it.isNotBlank() }
            )
        }
        dbx.firstOrNull { it.title == "Play: cloud close dissolve" }?.action = {
            sidebarOpen = false
            // a cloud game's own art stands in for the stream's last frame (a screenshot of Home barely showed the effect);
            // Home itself only when there's no art
            // the Cloud hero's 1920 x 1080 key art (what a stream's frame looks like), else a game's landscape art;
            // either way centre-cropped to 16:9
            val art = latestCloudArt.value?.let { it.coverUrl(1920, 1080) ?: it.bg(1920, 1080) }
                ?: latestCloudGames.value.firstOrNull { it.landscapeImageUrl.isNotBlank() }?.landscapeImageUrl
            if (art != null) homeScope.launch {
                kotlinx.coroutines.delay(600)   // the side menu slides away first
                val r = homeImageLoader.execute(coil.request.ImageRequest.Builder(homeContext).data(art).size(1920, 1080)
                    .allowHardware(false).build())
                val src = (r.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return@launch
                val cw: Int; val ch: Int
                if (src.width * 9 > src.height * 16) { ch = src.height; cw = src.height * 16 / 9 } else { cw = src.width; ch = src.width * 9 / 16 }
                val crop = android.graphics.Bitmap.createBitmap(src, (src.width - cw) / 2, (src.height - ch) / 2, cw, ch)
                CloseDissolve.post(android.graphics.Bitmap.createScaledBitmap(crop, 1280, 720, true).copy(android.graphics.Bitmap.Config.ARGB_8888, false))
            } else (homeContext as? android.app.Activity)?.let { act -> act.window?.decorView?.postDelayed({
                val v = act.window.decorView
                if (v.width > 0 && v.height > 0) {
                    val bmp = android.graphics.Bitmap.createBitmap(640, (640f * v.height / v.width).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(act.window, bmp, { r ->
                        if (r == android.view.PixelCopy.SUCCESS) CloseDissolve.post(bmp)
                    }, android.os.Handler(android.os.Looper.getMainLooper()))
                }
            }, 600) }
        }
    }

    fun previewCloud(game: PlayableCloudGame) {
        if (game.plusLocked) return   // needs an active PS Plus subscription
        // no PS Plus Premium (known): explain instead of starting a launch Sony will refuse
        if (com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked) {
            (homeContext as? android.app.Activity)?.let(::showPremiumRequiredDialog)
            return
        }
        // the hero's cover is the hand-off frame only when the hero is what's on screen: from the library it isn't (the
        // stream screen fades in over the library instead), and handing off from it flashed Home's backdrop
        val shown = if (libraryOpen) null else cloudArt?.takeIf { it.conceptId.toString() == game.conceptId }
        val heroUrl = shown?.let { it.coverUrl(1920, 1080) ?: it.bg(1920, 1080) }
        // back from it, the Cloud row starts at its first tile (not under the library, which keeps its own place)
        if (tab == Tab.Cloud && !libraryOpen) hf.cloudLaunched = true
        onCloudLaunch(game, LaunchTarget(
            title = game.name,
            mode = "cloud",
            kind = "cloud",
            artKey = null,
            hue = 0xFF2A6BFF,
            meta = "${game.platform.uppercase()} · Cloud",
            steps = listOf("Connecting", "Starting stream"),
            // PS Now: the concept Home's hero looked up for the product (no concept id in the PS Now catalog)
            conceptId = game.conceptId.toLongOrNull() ?: CloudScrape.cachedConceptForProduct(homeContext, game.productId),
            productId = game.productId,
            // only the waiting scene's fallback art: no hand-off any more. The stream screen opens on the finished
            // waiting scene and fades in over Home, from the hero as from the library (the hand-off held Home's
            // cover full screen for a second before the scene built over it)
            imageUrl = heroUrl ?: game.landscapeImageUrl.takeIf { it.isNotBlank() }
                ?: game.imageUrl.takeIf { it.isNotBlank() },
            imageKey = null
        ))
    }

    // the side menu's Join game: your PS5 that PSN can send commands to (its id comes with its installed games), and
    // Remote Play to it once it's joining, as Quick launch does
    androidx.compose.runtime.SideEffect {
        com.metallic.chiaki.cloudpadui.data.FriendActions.homeConsole = {
            consoles.filter { it.kind == "ps5" }.firstNotNullOfOrNull { c ->
                consoleGames[c.id]?.firstNotNullOfOrNull { it.consoleDuid?.takeIf(String::isNotBlank) }
                    ?.let { com.metallic.chiaki.cloudpadui.data.FriendActions.Console(c.id, c.name, it) }
            }
        }
        com.metallic.chiaki.cloudpadui.data.FriendActions.connect = { id -> onConsoleConnect(id) }
    }
    // Quick launch: start the game on the console through PSN (the PS App's "start on console", libchiaki-core's
    // TitleStart), then connect with Remote Play while it starts. PS4 / unknown ids / PSN refusing: connect, start it there.
    fun launchOnConsoleResolved(console: Console, game: Game) {
        // the stream screen's connect scene shows this game's art (dimmed) and logo
        QuickLaunchStage.game = game
        val duid = game.consoleDuid
        val titleId = game.titleId
        val icon = Ic.setIcon("rp")
        if (console.kind == "ps5" && !duid.isNullOrBlank() && !titleId.isNullOrBlank()) {
            homeScope.launch {
                when (val sent = com.metallic.chiaki.cloudpadui.data.ConsoleTitleLauncher.send(popupPrefs, duid, titleId)) {
                    is com.metallic.chiaki.cloudpadui.data.ConsoleTitleLauncher.Sent.Accepted -> {
                        onConsoleConnect(console.id)
                        launch { com.metallic.chiaki.cloudpadui.data.ConsoleTitleLauncher.follow(popupPrefs, sent.commandId) }
                    }
                    is com.metallic.chiaki.cloudpadui.data.ConsoleTitleLauncher.Sent.Refused -> {
                        com.metallic.chiaki.cloudpadui.data.Notices.info("Couldn't start ${game.name}",
                            "Connecting to ${console.name}: start it from there", icon, alert = true)
                        onConsoleConnect(console.id)
                    }
                }
            }
        } else onConsoleConnect(console.id)
    }
    // a game without a concept id (PS4 ones, often): found from its title id first (1.5 s at most), so the connect
    // screen has its art and logo
    fun launchOnConsole(console: Console, game: Game) {
        if (game.conceptId != null || game.titleId.isNullOrBlank()) { launchOnConsoleResolved(console, game); return }
        homeScope.launch {
            val cid = kotlinx.coroutines.withTimeoutOrNull(1500) {
                com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(homeContext, game.titleId)
            }
            launchOnConsoleResolved(console, if (cid != null) game.copy(conceptId = cid) else game)
        }
    }

    // Home's recently played row: installed on 2+ consoles -> which one (ready ones first); on a console and in the
    // cloud -> Remote Play or Stream
    fun pickConsole(e: RecentGame) {
        val rank = mapOf("ready" to 0, "standby" to 1)
        val on = e.consoles.sortedBy { rank[it.first.status] ?: 2 }
        val act = homeContext as? android.app.Activity
        if (on.size == 1 || act == null) { on.firstOrNull()?.let { (c, g) -> launchOnConsole(c, g) }; return }
        // the logo names the game, so the message doesn't
        showCloudPadDialog(act, title = "Which console?",
            message = "It's installed on more than one console.",
            primary = DialogAction(on[0].first.name, Ic.console(on[0].first.kind)) { launchOnConsole(on[0].first, on[0].second) },
            secondary = DialogAction(on[1].first.name, Ic.console(on[1].first.kind)) { launchOnConsole(on[1].first, on[1].second) },
            game = e.dialogGame())
    }
    /** A version's button (as the library's): PS5 cloud streaming isn't available right now, so its button says so, and
     *  pressing it plays the waiting screen for its art, then the same message (StreamViewModel). */
    fun versionAction(g: PlayableCloudGame): DialogAction =
        DialogAction(if (!com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(g.platform)) "PS5 · Unavailable" else g.platform.uppercase(), Ic.platform(g.platform.uppercase())) { previewCloud(g) }
    // both cloud versions -> which one (as the library asks)
    fun pickVersion(e: RecentGame) {
        // one that can be streamed first (PS4 while PS5 cloud is unavailable)
        val v = e.clouds.sortedByDescending { com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(it.platform) }
        val act = homeContext as? android.app.Activity
        if (v.size < 2 || act == null) { v.firstOrNull()?.let { previewCloud(it) }; return }
        showCloudPadDialog(act, title = e.name, message = "Which version do you want to play?",
            primary = versionAction(v[0]), secondary = versionAction(v[1]),
            game = e.dialogGame())
    }
    fun playRecent(e: RecentGame) {
        val act = homeContext as? android.app.Activity
        when {
            e.clouds.isNotEmpty() && e.consoles.isNotEmpty() && act != null -> showCloudPadDialog(act, title = e.name,
                message = "It's on your console and in the cloud. How do you want to play?",
                primary = DialogAction("Remote Play", Ic.remotePlay) { pickConsole(e) },
                secondary = DialogAction("Stream", Ic.cloud) { pickVersion(e) },
                game = e.dialogGame())
            e.clouds.isNotEmpty() -> pickVersion(e)
            else -> pickConsole(e)
        }
    }

    // closing a stream always comes back to Home's own tab, whatever was open (the Cloud library, the Cloud tab, the side
    // menu): the dissolve lands in the New Gen Wave there instead of the drift-away variant elsewhere
    val seenDissolve = remember { longArrayOf(CloseDissolve.tick) }
    LaunchedEffect(CloseDissolve.tick) {
        if (CloseDissolve.tick == seenDissolve[0]) return@LaunchedEffect
        seenDissolve[0] = CloseDissolve.tick
        libraryOpen = false; sidebarOpen = false
        if (tab != Tab.Home) switchTab(Tab.Home)
    }
    BackHandler(enabled = previewLaunch != null || sidebarOpen || libraryOpen) {
        when {
            previewLaunch != null -> closeLaunch()   // also cancels a cloud allocation in progress
            sidebarOpen -> sidebarOpen = false
            libraryOpen -> libraryOpen = false
        }
        hf.restore()
    }

    // ○ / Back with nothing open: ask before leaving the app (it used to close straight away)
    BackHandler(enabled = previewLaunch == null && !sidebarOpen && !libraryOpen && accountPopup == null && !addConsoleOpen) {
        (homeContext as? android.app.Activity)?.let { act ->
            showCloudPadDialog(act, "Do you want to exit ${act.applicationInfo.loadLabel(act.packageManager)}?",
                primary = DialogAction("Exit") { act.finish() },
                secondary = DialogAction("Cancel") { hf.restore() },
                onCancel = { hf.restore() }, face = true)
        }
    }

    // PS button while nothing on Home has focus (e.g. right after a stream closed): CloudPadHomeActivity hands it here
    // instead of letting Android's fallback key take the user out of the app
    DisposableEffect(Unit) {
        HomeKeyFallback.onPsButton = {
            if (!libraryOpen && previewLaunch == null && accountPopup == null && !addConsoleOpen) {
                if (sidebarOpen) sidebarOpen = false else sidebarOpen = true
            }
            hf.restore()
        }
        // L1 / R1 / triangle with nothing focused (e.g. right after a tab switch, before the new tab's content took
        // focus): Home's onPreviewKeyEvent never sees them, so the bumpers only "sometimes" switched tabs. Same actions.
        HomeKeyFallback.onHomeKey = { code ->
            if (libraryOpen || sidebarOpen || previewLaunch != null || accountPopup != null || addConsoleOpen) false
            else when (code) {
                android.view.KeyEvent.KEYCODE_BUTTON_L1 -> { switchTab(tabStep(-1)); true }
                android.view.KeyEvent.KEYCODE_BUTTON_R1 -> { switchTab(tabStep(1)); true }
                android.view.KeyEvent.KEYCODE_BUTTON_Y -> { librarySearch = true; libraryOpen = true; true }
                // nothing on Home has focus (a popup closed and its focus went nowhere): the D-pad / ✕ moved nothing
                // and every pad looked dead. Put the selector back where it was.
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_BUTTON_A ->
                    if (!homeHasFocus) { android.util.Log.i("WhoIsPlaying", "key with nothing focused: restoring"); hf.restore(); true } else false
                else -> false
            }
        }
        onDispose { HomeKeyFallback.onPsButton = null; HomeKeyFallback.onHomeKey = null }
    }

    // coming back to Home (a stream closed, the app resumed): put focus back, so the pad always drives something
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val sidebarOpenNow = androidx.compose.runtime.rememberUpdatedState(sidebarOpen)
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
            // not under the side menu: it keeps its own focus (this pulled the selector out from behind it)
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                if (hf.cloudLaunched) { hf.cloudLaunched = false; hf.cloudToFirst = true }
                if (!sidebarOpenNow.value) hf.restore()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(consoles) {
        if (consoles.none { it.id == focusedConsole })
            focusedConsole = consoles.firstOrNull()?.id.orEmpty()
    }

    // The library fades in over Home and out again onto it. Its page is opaque, so once it has fully faded in Home isn't
    // composed at all (as before there was a fade): no drawing both, and the hero and particles stop.
    var libraryFullyIn by remember { mutableStateOf(false) }
    // (Debug "See-through, wave only": Home's background stays drawn under the library, its UI faded out and not drawn)
    // (blurred, the library has its still and Home can stop drawing as usual)
    val libraryCovers = libraryOpen && libraryFullyIn && !(BlurBackdrop.seeThrough && !LiveBlur.on)

    // the app opening animation waits for the game list (it arrived ~1 s after the rest and popped in after the slide)
    if (recentGames.isNotEmpty() && !PhoneUi.active) LaunchedEffect(Unit) { AppOpen.contentReady = true }
    // the order the row shows: a game started is recorded at once, so the row reordered while the stream covered Home and
    // the slide to the front was never seen. Held while Home is covered or a closing stream dissolves, then applied a
    // moment after Home's content is back, so the game just played slides to the front in view
    val shownRecent = remember { mutableStateOf(recentGames) }
    var homeResumed by remember { mutableStateOf(true) }
    val recentLifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(recentLifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) homeResumed = false
            else if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) homeResumed = true
        }
        recentLifecycle.lifecycle.addObserver(obs)
        onDispose { recentLifecycle.lifecycle.removeObserver(obs) }
    }
    // what you're playing, read while Home's own tab is on screen (the Remote Play tab reads it for its cards)
    val inGameCtx = LocalContext.current
    LaunchedEffect(tab == Tab.Home && homeResumed) {
        while (tab == Tab.Home && homeResumed) { com.metallic.chiaki.cloudpadui.data.NowPlaying.refresh(inGameCtx); delay(30_000) }
    }
    LaunchedEffect(recentGames, homeResumed, CloseDissolve.uiHidden) {
        if (!homeResumed || CloseDissolve.uiHidden || shownRecent.value === recentGames) return@LaunchedEffect
        // nothing shown yet (the app opening): at once, the opening animation waits for it
        // (a phone's Home stays hidden until its lists have settled: no waiting before that either)
        if (shownRecent.value.isNotEmpty() && (AppOpen.contentReady || !PhoneUi.active)) kotlinx.coroutines.delay(650)
        shownRecent.value = recentGames
    }
    // the Recently Played widget shows the row's newest game when PSN hasn't caught up yet (it only updates once the
    // server has closed the session), so the two always agree
    // with the same wide cover art PSN's entry uses (GAMEHUB_COVER_ART), not the row tile's square cover (or nothing,
    // for a game with bundled art): resolved from the store by concept, the tile's image only if that finds nothing
    val latest = shownRecent.value.firstOrNull()
    val latestConcept = latest?.let { e ->
        e.clouds.firstNotNullOfOrNull { it.conceptId.toLongOrNull() } ?: e.consoles.firstNotNullOfOrNull { it.second.conceptId }
    }
    val latestCtx = LocalContext.current
    fun wideArt(a: com.metallic.chiaki.cloudpadui.data.GameArt?) = a?.let { it.coverUrl(1280, 720) ?: it.bg(1280, 720) ?: it.masterUrl(720, 720) }
    // per game (produceState's value outlived a change of game: the next game kept the last one's art)
    val latestArtState = remember(latest?.key, latestConcept) {
        mutableStateOf(latestConcept?.let { wideArt(com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(it)) })
    }
    LaunchedEffect(latest?.key, latestConcept) {
        if (latest == null || latestArtState.value != null) return@LaunchedEffect
        latestArtState.value = latestConcept?.let { c -> wideArt(runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(latestCtx, c) }.getOrNull()) }
            ?: latest.imageUrl
    }
    HomeWidgetData.localLatest = latest?.let { HomeWidgetData.LocalLatest(it.name, latestArtState.value, it.lastPlayed) }
    // Debug "Preview: game art on Home": the focused Recently played game's wide art (store cover / background, or a
    // bundled game's own cover), never its square tile icon. Looked up after a short dwell, so scrolling along the row
    // doesn't fetch every game it passes
    var homeArtGame by remember { mutableStateOf<RecentGame?>(null) }
    // Settings > Home: "Game art behind the wave", "Wave tinted by game art"
    val homeArtShown = com.metallic.chiaki.cloudpadui.data.HomeLayout.gameArt
    val waveTintOn = com.metallic.chiaki.cloudpadui.data.HomeLayout.waveTint
    // the art is looked up for either option: shown behind the wave, or only lending the wave its colours
    val homeArtOn = homeArtShown || waveTintOn
    // the art shown stays until the next game's is known: reset per game, it went empty for a frame on every move,
    // which started a fade-out and the next picture just faded in instead of sliding
    val homeArtState = remember { mutableStateOf<String?>(null) }
    // which way the row moved to the game shown (+1 right, -1 left): its art slides in from that side, as on the PS5
    val homeArtDir = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val homeArtIndex = remember { androidx.compose.runtime.mutableIntStateOf(-1) }
    // the game whose art is up (it changes with the art, a moment after the focus)
    val homeArtKey = remember { mutableStateOf<String?>(null) }
    // the row's first game is the one the Recently Played widget shows, and its art is behind Home: the same picture
    // twice, so the widget's fades out
    val homeArtIsWidgets by remember { androidx.compose.runtime.derivedStateOf {
        val first = shownRecent.value.firstOrNull()
        val widget = HomeWidgetData.widgetLastPlayed?.name
        fun plain(n: String) = com.metallic.chiaki.cloudpadui.data.PlayBaseline.norm(versionlessName(n))
        first != null && widget != null && homeArtKey.value == first.key &&
            (first.key == recentNameKey(versionKey(widget)) || plain(first.name) == plain(widget))
    } }
    LaunchedEffect(homeArtGame?.key, homeArtOn) {
        val e = homeArtGame
        if (e == null || !homeArtOn) { homeArtState.value = null; homeArtIndex.intValue = -1; homeArtKey.value = null; return@LaunchedEffect }
        // focus has to rest on a game first (as on the Cloud tab): scrolling along the row changes nothing
        if (homeArtState.value != null) kotlinx.coroutines.delay(400)
        fun show(u: String?) {
            val i = shownRecent.value.indexOfFirst { it.key == e.key }
            val was = homeArtIndex.intValue
            homeArtDir.intValue = if (was < 0 || i < 0 || i == was) 0 else if (i > was) 1 else -1
            homeArtIndex.intValue = i
            homeArtKey.value = e.key
            homeArtState.value = u
        }
        recentArtMemo[e.key]?.let { show(it); return@LaunchedEffect }
        val peekConcept = recentConceptNow(e)
        // a wide picture only: a concept with nothing but its square art goes the long way (recentWideArt tries others)
        val peek = peekConcept?.let { com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(it) }?.let { it.coverUrl(1280, 720) ?: it.bg(1280, 720) }
        if (peek != null) { show(peek); return@LaunchedEffect }
        kotlinx.coroutines.delay(220)
        show(recentWideArt(latestCtx, e))
    }
    // Debug "Preview: wave tinted by game art": the focused game's colours for the wave's blue strands, from a 48 x 27
    // copy of its art. Back to the blues a moment after the row loses focus (moving between tiles doesn't flash blue)
    val tintArt = if (waveTintOn && tab == Tab.Home && homeArtGame != null) homeArtState.value else null
    LaunchedEffect(tintArt, homeArtGame?.key) {
        if (tintArt == null) {
            kotlinx.coroutines.delay(if (homeArtGame != null && waveTintOn) 900L else 250L)
            WaveTint.target = null
            return@LaunchedEffect
        }
        val bmp = runCatching {
            val r = latestCtx.imageLoader.execute(coil.request.ImageRequest.Builder(latestCtx).data(tintArt)
                .size(48, 27).allowHardware(false).memoryCacheKey("wave-tint:${tintArt.hashCode()}").build())
            (r as? coil.request.SuccessResult)?.drawable?.let { d ->
                (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    ?: android.graphics.Bitmap.createBitmap(48, 27, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                        d.setBounds(0, 0, 48, 27); d.draw(android.graphics.Canvas(b))
                    }
            }
        }.getOrNull() ?: return@LaunchedEffect
        WaveTint.target = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { WaveTint.paletteOf(bmp) }
    }
    DisposableEffect(Unit) { onDispose { WaveTint.target = null } }
    // the row's art looked up and decoded ahead (once Home has settled), so the first focus shows it at once: the
    // store lookup plus the download made the first try slow
    LaunchedEffect(homeArtOn, shownRecent.value.take(10).joinToString { it.key }) {
        if (!homeArtOn) return@LaunchedEffect
        CloseDissolve.awaitIdle()
        kotlinx.coroutines.delay(400)
        val loader = latestCtx.imageLoader
        // the first 12 at once: one at a time, a PS4 game's lookups (title / product, store, then the image) made the
        // later ones still loading when you got to them
        kotlinx.coroutines.coroutineScope {
            for (e in shownRecent.value.take(12)) launch {
                val u = recentWideArt(latestCtx, e) ?: return@launch
                runCatching { loader.execute(stableImageRequest(latestCtx, u, "home-art:${u.hashCode()}", 1280, 720)) }
            }
        }
    }
    // the phone layout: its own pages (PhoneHome); the windows over them are the same as here
    if (!libraryCovers && PhoneUi.active) {
        LaunchedEffect(consoleGames) { BuddyContext.installedKeys = remotePlayKeys(consoleGames) }
        LaunchedEffect(sidebarOpen, libraryOpen) {
            if ((sidebarOpen || libraryOpen) && CloseDissolve.current != null) CloseDissolve.quit = true
        }
        val musicLifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
        DisposableEffect(musicLifecycle) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
                if (ev == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) com.metallic.chiaki.cloudpadui.data.MenuMusic.stop()
            }
            musicLifecycle.addObserver(obs)
            onDispose { musicLifecycle.removeObserver(obs); com.metallic.chiaki.cloudpadui.data.MenuMusic.stop() }
        }
        val musicPlace = when (tab) { Tab.Home -> "home"; Tab.Cloud -> "cloud"; else -> "" }
        androidx.compose.runtime.SideEffect { com.metallic.chiaki.cloudpadui.data.MenuMusic.setPlace(musicPlace) }
        LaunchedEffect(shownRecent.value.size) { com.metallic.chiaki.cloudpadui.data.MenuMusic.setCacheLimit(homeContext, shownRecent.value.size) }
        // one game per entry, with its versions, in the shape Home's own games have
        val phoneCloud = remember(cloudEntries) { cloudEntries.take(60).map { v ->
            val g = v.first()
            RecentGame("cloud:" + versionKey(g.name) + g.productId, if (v.size > 1) versionlessName(g.name) else g.name, 0L, v.toMutableList(), mutableListOf(),
                g.imageUrl.takeIf { it.isNotBlank() }, null, "cloud:${g.conceptId.ifBlank { g.productId }}:square")
        } }
        val phoneCount = remember(validatedCloudGames) { cloudCountText(validatedCloudGames) }
        val phoneActions = PhoneActions(
            play = { e -> if (e.key.startsWith("cloud:")) pickVersion(e) else playRecent(e) }, remotePlay = { e -> pickConsole(e) },
            quickLaunch = { c, g -> focusedConsole = c.id; launchOnConsole(c, g) },
            connect = { c, g -> focusedConsole = c.id; if (g != null) QuickLaunchStage.game = g; onConsoleConnect(c.id) },
            wake = { onConsoleWake(it.id) }, removeConsole = { onConsoleRemove(it.id) },
            removeCloud = { e ->
                val now = System.currentTimeMillis()
                cloudRemoved = cloudRemoved + e.clouds.map { it.productId to now }
                com.metallic.chiaki.common.Preferences(removedCtx).setCloudRowRemoved(cloudRemoved)
            },
            library = { librarySearch = false; libraryOpen = true },
            // the library as it is: the keyboard only once the search field is tapped
            search = { librarySearch = false; libraryOpen = true },
            menu = { sidebarOpen = true }, addConsole = { addConsoleOpen = true }, signIn = { accountPopup = AccountPopupRequest(startAdd = true) })
        Box(Modifier.fillMaxSize().onFocusChanged { homeHasFocus = it.hasFocus }.onPreviewKeyEvent { event ->
            if (accountPopup != null || addConsoleOpen || libraryOpen) return@onPreviewKeyEvent false
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val code = event.nativeKeyEvent.keyCode
            if (code == android.view.KeyEvent.KEYCODE_BUTTON_MODE && previewLaunch == null) {
                if (event.nativeKeyEvent.repeatCount == 0) { if (sidebarOpen) { sidebarOpen = false; hf.restore() } else sidebarOpen = true }
                return@onPreviewKeyEvent true
            }
            if (sidebarOpen) return@onPreviewKeyEvent false
            when (code) {
                android.view.KeyEvent.KEYCODE_BUTTON_L1 -> { switchTab(tabStep(-1)); true }
                android.view.KeyEvent.KEYCODE_BUTTON_R1 -> { switchTab(tabStep(1)); true }
                android.view.KeyEvent.KEYCODE_BUTTON_Y -> { librarySearch = true; libraryOpen = true; true }
                else -> false
            }
        }) {
            PhoneHome(hf, tab, { switchTab(it) }, consoles, consoleGames, focusedConsole, { focusedConsole = it }, controllers, psnAvatarUrl, popupPrefs,
                shownRecent.value, phoneCloud, phoneCount, cloudAny = validatedCloudGames.isNotEmpty(),
                covered = sidebarOpen || libraryOpen || accountPopup != null || addConsoleOpen || previewLaunch != null, act = phoneActions)
            AnimatedVisibility(visible = sidebarOpen, enter = androidx.compose.animation.EnterTransition.None, exit = androidx.compose.animation.ExitTransition.None) {
                Box(Modifier.fillMaxSize().focusTrap()) {
                    Sidebar(controllers = controllers, psnAvatarUrl = psnAvatarUrl, onClose = { sidebarOpen = false; hf.restore() },
                        onAddAccount = { sidebarOpen = false; accountPopup = AccountPopupRequest(startAdd = true) },
                        onAssign = { c -> sidebarOpen = false; accountPopup = AccountPopupRequest(controller = c) }, stream = null)
                }
            }
            if (!libraryOpen) previewLaunch?.let { target ->
                LaunchOverlay(target = target, onClose = closeLaunch, onReady = closeLaunch,
                    statusText = if (queueDemo) demoStatus else null, connectionReady = if (queueDemo) demoReady else null)
            }
            val shownRequest = remember { arrayOfNulls<AccountPopupRequest>(1) }
            accountPopup?.let { shownRequest[0] = it }
            FadeLayer(visible = accountPopup != null) {
                Box(Modifier.fillMaxSize().focusTrap(active = accountPopup != null)) {
                    shownRequest[0]?.let { req -> key(req) { AccountPopup(req, popupPrefs, controllers, onClose = { accountPopup = null; hf.restore() }) } }
                }
            }
            FadeLayer(visible = addConsoleOpen, scaleIn = true) {
                Box(Modifier.fillMaxSize().focusTrap(active = addConsoleOpen)) {
                    AddConsolePopup(found = com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.addable, onClose = { addConsoleOpen = false; hf.restore() })
                }
            }
        }
    }
    if (!libraryCovers && !PhoneUi.active) Box(
        Modifier.fillMaxSize()
            .onFocusChanged { homeHasFocus = it.hasFocus }
            .onPreviewKeyEvent { event ->
                // PS button: open / close the side menu from anywhere on Home
                if (accountPopup != null || addConsoleOpen || libraryOpen) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_MODE && previewLaunch == null) {
                    // only the first down of a press: a slightly long press repeats KeyDown, which closed the menu it just opened
                    if (event.nativeKeyEvent.repeatCount == 0) { if (sidebarOpen) { sidebarOpen = false; hf.restore() } else sidebarOpen = true }
                    return@onPreviewKeyEvent true
                }
                if (event.type != KeyEventType.KeyDown || sidebarOpen || libraryOpen) return@onPreviewKeyEvent false
                when (event.nativeKeyEvent.keyCode) {
                    android.view.KeyEvent.KEYCODE_BUTTON_L1 -> { switchTab(tabStep(-1)); true }
                    android.view.KeyEvent.KEYCODE_BUTTON_R1 -> { switchTab(tabStep(1)); true }
                    // △ = search (opens Library with the on-screen keyboard)
                    android.view.KeyEvent.KEYCODE_BUTTON_Y -> { librarySearch = true; libraryOpen = true; true }
                    else -> false
                }
            }
    ) {
        // the XMB-style status wash (was RpBackdrop's own full-screen gradient, a GPU pass every frame on the TV): drawn
        // into the cached page layer below, which only redraws while its colour or strength animates. Full on Remote
        // Play and the Home tab's other backgrounds, 5% (Debug: 20%) behind the New Gen Wave, none on Cloud.
        val washAmb by androidx.compose.animation.animateColorAsState(
            Color(consoles.firstOrNull { it.id == focusedConsole }?.amb ?: 0xFF2A6BFF), tween(900, easing = FastOutSlowInEasing), label = "washAmb")
        var heroUp by remember { mutableStateOf(false) }   // the Cloud picture is on screen (it covers everything under it)
        val cloudK = animateFloatAsState(if (tab == Tab.Cloud) 1f else 0f, tween(400), label = "tabbg")
        val heroCovers: () -> Boolean = { heroUp && cloudK.value >= 1f }
        // Debug "Home background tint" + "tint brightness" (behind the New Gen Wave only): the status wash as before, a
        // strand-blue glow, or a deep strand-blue band; brightness 50% = today's strength
        // (two pages: this one, and the one behind everything else, below. Cloud keeps the one it came from: its picture
        // covers it)
        val pageTab = remember { arrayOf(Tab.Home) }
        if (tab != Tab.Cloud) pageTab[0] = tab
        val homeWave = pageTab[0] == Tab.Home && com.metallic.chiaki.cloudpadui.data.HomeLayout.background == 0
        val tint = com.metallic.chiaki.cloudpadui.data.DebugFlags.homeTint
        val tintLevel = com.metallic.chiaki.cloudpadui.data.DebugFlags.homeTintLevel / 50f
        val washTarget = when {
            tint != 0 -> 0f
            else -> (if (com.metallic.chiaki.cloudpadui.data.DebugFlags.homeWashDark) HOME_WAVE_WASH_DARK else HOME_WAVE_WASH) * tintLevel
        }
        val washK by animateFloatAsState(washTarget, tween(420, easing = FastOutSlowInEasing), label = "wash")
        val glowK by animateFloatAsState(if (tint == 1) tintLevel else 0f, tween(420, easing = FastOutSlowInEasing), label = "tintGlow")
        val deepK by animateFloatAsState(if (tint == 2) tintLevel else 0f, tween(420, easing = FastOutSlowInEasing), label = "tintDeep")
        // the page's always-on blue / purple glows: behind the New Gen Wave they follow the tint brightness too (they were
        // the blue left over at any setting), and Particles only has none
        val ambK by animateFloatAsState(if (tint == 3) 0f else tintLevel.coerceAtMost(2f), tween(420, easing = FastOutSlowInEasing), label = "ambGlow")
        // Page colour + always-on ambient glows + the status wash, drawn once into a cached layer: every frame then costs
        // one full-screen texture pass instead of four gradient passes (the TV's GPU was ~2.5 ms per full-screen pass).
        // Two of them, faded between (one over the other) when switching tabs: one page whose glows and wash faded was drawn
        // again, all its gradients, on every frame of the switch. Not drawn at all under Cloud's picture.
        val homePageK = animateFloatAsState(if (homeWave) 1f else 0f, tween(420, easing = FastOutSlowInEasing), label = "homePage")
        Box(Modifier.fillMaxSize().graphicsLayer {
                compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                alpha = if (homePageK.value >= 1f || heroCovers()) 0f else 1f
            }.homePage(washAmb, 1f, 1f, 0f, 0f))
        Box(Modifier.fillMaxSize().graphicsLayer {
                compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                alpha = if (heroCovers()) 0f else homePageK.value
            }.homePage(washAmb, washK, ambK, glowK, deepK))
        // the Cloud tab's first game: art and logo fetched and decoded while Home opens (after it has settled), so the first
        // switch to the tab shows the picture at once instead of the fallback, then the picture loading in and settling
        val heroCtx = LocalContext.current
        LaunchedEffect(cloudRow.firstOrNull()?.productId) {
            if (cloudArt != null) return@LaunchedEffect
            CloseDissolve.awaitIdle()
            kotlinx.coroutines.delay(1500)
            val g = cloudRow.getOrNull(cloudSel) ?: cloudRow.firstOrNull() ?: return@LaunchedEffect
            val cid = g.conceptId.toLongOrNull() ?: runCatching { CloudScrape.conceptIdForProduct(heroCtx, g.productId) }.getOrNull()
                ?: return@LaunchedEffect
            val art = runCatching { CloudScrape.fetchArt(heroCtx, cid) }.getOrNull() ?: return@LaunchedEffect
            // and the store catalogue the tab reads (a big file: parsed on the first switch, it competed with the animation)
            runCatching { CloudScrape.fetch(heroCtx) }
            val loader = heroCtx.imageLoader
            art.logoUrl(520)?.let { loader.execute(heroLogoRequest(heroCtx, it, "${art.conceptId}")) }
            (art.coverUrl(1920, 1080) ?: art.bg(1920, 1080))?.let {
                loader.execute(stableImageRequest(heroCtx, it, "cloud:${art.conceptId}:hero-bg", 1920, 1080))
            }
            if (cloudArt == null && tab != Tab.Cloud) cloudArt = art
        }
        // Debug "See-through blur": a blurred still of Home taken on the side menu's / library's first frame (before
        // either has drawn anything), cleared once both are closed
        val blurAct = LocalContext.current.findActivity()
        LaunchedEffect(sidebarOpen, libraryOpen) {
            if (libraryOpen && LiveBlur.on) { if (LiveBlur.image == null && blurAct != null) LiveBlur.captureOnce(blurAct) }
            else if (!libraryOpen) LiveBlur.clear()
        }
        // the close dissolve's last sparkles stopped (faded) when the side menu or the library opens over them
        LaunchedEffect(sidebarOpen, libraryOpen) {
            if ((sidebarOpen || libraryOpen) && CloseDissolve.current != null) CloseDissolve.quit = true
        }
        // Debug "See-through, wave only": the side menu and the library fade out under a trophy screen opened from them
        val underA by animateFloatAsState(if (BlurBackdrop.seeThrough && HomeHud.hidden > 0) 0f else 1f, tween(180), label = "under")
        // Debug "See-through, wave only": the UI fades out while the library, the side menu or a trophy screen is over it
        // (not under the side menu: Home stays as it is behind it)
        val hudA by animateFloatAsState(if (HomeHud.hidden > 0 || (BlurBackdrop.seeThrough && libraryOpen)) 0f else 1f,
            tween(200), label = "hud")
        // Settings > Home > Fade the wave over game art (out here so the veil merge below can see it; the wave's box reads it)
        val homeArtNow = if (homeArtShown && tab == Tab.Home && homeArtGame != null) homeArtState.value else null
        val waveFadeK by animateFloatAsState(
            if (com.metallic.chiaki.cloudpadui.data.HomeLayout.waveFade && homeArtNow != null) 1f else 0f,
            tween(520, easing = FastOutSlowInEasing), label = "waveFade")
        // The backdrop's veil, the bottom shadow and the top fade are three dark gradients drawn one right after the other.
        // Once the backdrop has settled they're drawn as one full-screen gradient of exactly their combined result (the
        // TV's GPU spent ~1.6 screens of passes on them every frame). Anything fading or blurring over the backdrop (tab
        // switch, the wave fading over art, the HUD fading, the system blur): drawn on their own again.
        val cloudNow = tab == Tab.Cloud
        var bgSettled by remember(cloudNow) { mutableStateOf(false) }
        LaunchedEffect(cloudNow) { delay(450); bgSettled = true }   // the tab Crossfade (400 ms) done
        val veilsMerged: () -> Boolean = {
            !cloudNow && bgSettled && waveFadeK <= 0.001f && hudA >= 1f && !(libraryOpen && SystemBlur.active)
        }
        // the game's menu music stops when Home goes to the background (a stream starting, the app leaving). Out here,
        // not in the Crossfade's Home branch: there it didn't exist on the Cloud tab (a cloud stream kept the music),
        // and switching tabs disposed it, stopping the song the Cloud tile had just asked for
        val musicLifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
        DisposableEffect(musicLifecycle) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
                if (ev == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) com.metallic.chiaki.cloudpadui.data.MenuMusic.stop()
            }
            musicLifecycle.addObserver(obs)
            onDispose { musicLifecycle.removeObserver(obs); com.metallic.chiaki.cloudpadui.data.MenuMusic.stop() }
        }
        // the tab on screen: only its tiles start a song, and one from the tab left behind stops with it
        val musicPlace = when (tab) { Tab.Home -> "home"; Tab.Cloud -> "cloud"; else -> "" }
        androidx.compose.runtime.SideEffect { com.metallic.chiaki.cloudpadui.data.MenuMusic.setPlace(musicPlace) }
        // backdrop crossfades on tab switch; the Cloud hero crossfades when the focused game changes
        // Home has the Remote Play background for now; between the two it stays put
        // under Cloud's picture: the background of the tab it came from (pageTab), kept while Cloud fades over it (Home's wave
        // also changed into Remote Play's light on the way out, two backgrounds' work during the switch)
        BackdropSwitch(cloud = tab == Tab.Cloud, k = cloudK, heroUp = { heroUp },
            // Debug "Live blur (system)": blurred live behind the Cloud library (in Home's window, so a GPU blur here)
            // nothing drawn under the side menu's opaque panel (SideCover)
            modifier = Modifier.drawWithContent { val r = if (underA >= 1f) SideCover.right(size.width) else size.width
                if (r < size.width) clipRect(right = r) { this@drawWithContent.drawContent() } else drawContent() }.graphicsLayer {
                renderEffect = if (libraryOpen && SystemBlur.active)
                    androidx.compose.ui.graphics.BlurEffect(SystemBlur.radiusPx * 0.5f, SystemBlur.radiusPx * 0.5f, androidx.compose.ui.graphics.TileMode.Clamp)
                else null
            }) { cloud ->
            if (!cloud) {
                val amb = consoles.firstOrNull { it.id == focusedConsole }?.amb ?: 0xFF2A6BFF
                val homeArt = if (homeArtShown && tab == Tab.Home && homeArtGame != null) homeArtState.value else null
                // the widget cards go see-through while it shows (WidgetCard)
                val sameArt = homeArt != null && homeArtIsWidgets
                SideEffect { HomeArtBehind.shown = homeArt != null; HomeArtBehind.sameAsWidget = sameArt }
                // the stream menu's buddy asks whether a cloud stream's game is installed on a console
                LaunchedEffect(consoleGames) { BuddyContext.installedKeys = remotePlayKeys(consoleGames) }
                val homeArtK by animateFloatAsState(if (homeArt != null) 1f else 0f, tween(520, easing = FastOutSlowInEasing), label = "homeArt")
                // the art first (under the wave), from game to game with the PS5's art ripple out of the focused tile
                // (Android 13+, not a TV: those cross-fade), faded out when the row loses focus
                val artRipple = remember { Ps5ArtRipple.supported(homeContext) }
                if (artRipple) {
                    if (homeArtShown || homeArtK > 0.001f) RippleArt(
                        url = homeArt,
                        request = { u -> stableImageRequest(homeContext, u, "home-art:${u.hashCode()}", 1280, 720) },
                        modifier = Modifier.fillMaxSize(),
                        // Settings > Home > Game art strength
                        alpha = { com.metallic.chiaki.cloudpadui.data.HomeLayout.artStrength / 100f },
                        direction = { homeArtDir.intValue }
                    )
                } else if (homeArtShown || homeArtK > 0.001f) ModulateCrossfade(targetState = homeArt, animationSpec = tween(520, easing = FastOutSlowInEasing), label = "homeArtX") { u ->
                    if (u != null) {
                        var loaded by remember(u) { mutableStateOf(false) }
                        val shownK by animateFloatAsState(if (loaded) 1f else 0f, tween(450, easing = FastOutSlowInEasing), label = "homeArtIn")
                        AsyncImage(
                            model = stableImageRequest(homeContext, u, "home-art:${u.hashCode()}", 1280, 720),
                            contentDescription = null, contentScale = ContentScale.Crop,
                            onSuccess = { loaded = true },
                            // Settings > Home > Game art strength, faded in once the picture is there
                            // (its fade on the draw itself, as the cross-fade around it: one picture, the same look)
                            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = com.metallic.chiaki.cloudpadui.data.HomeLayout.artStrength / 100f * shownK
                                compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }
                        )
                    }
                }
                // Debug "Release end card": its dark symbol backdrop over the art, under the wave
                ReleaseCardBackdrop()
                // the wave over it; Settings > Home > Fade the wave over game art: faded out entirely while the art shows
                // (not under the release end card: the wave is the card)
                Box(Modifier.fillMaxSize().graphicsLayer { val wf = waveFadeK * (1f - ReleaseCard.bgK); if (wf > 0.001f) alpha = 1f - wf }) {
                RpBackdrop(
                    amb,
                    consoles.indexOfFirst { it.id == focusedConsole }.coerceAtLeast(0),
                    isPs4 = com.metallic.chiaki.cloudpadui.data.DebugFlags.previewPs4Backdrop ||
                        consoles.firstOrNull { it.id == focusedConsole }?.kind == "ps4",
                    homeBackground = if (pageTab[0] == Tab.Home) com.metallic.chiaki.cloudpadui.data.HomeLayout.background else null,
                    veilMerged = veilsMerged
                )
                }
            } else {
                val art = cloudArt
                if (art != null && art.hasHero) {
                    // the PS5's art ripple from game to game (Android 13+, not a TV: those cross-fade)
                    if (remember { Ps5ArtRipple.supported(homeContext) }) {
                        DisposableEffect(Unit) { onDispose { heroUp = false } }
                        RippleHero(art, onShown = { cloudShownConcept = art.conceptId; heroUp = true }) { cloudArtDir }
                    }
                    else Crossfade(targetState = art, animationSpec = tween(650, easing = FastOutSlowInEasing), label = "hero") { frame ->
                        ScrapedHero(frame)
                    }
                } else {
                    val game = cloudRow.getOrNull(cloudSel.coerceIn(0, (cloudRow.size - 1).coerceAtLeast(0)))
                    if (game != null && game.landscapeImageUrl.isNotBlank()) {
                        AsyncImage(
                            model = stableImageRequest(
                                homeContext, game.landscapeImageUrl,
                                "cloud:${game.conceptId.ifBlank { game.productId }}:landscape", 1920, 1080
                            ),
                            contentDescription = game.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.62f }
                        )
                    } else {
                        Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF17304A), Palette.Page))))
                    }
                }
            }
        }

        // the veil + bottom shadow + top fade as one pass (see veilsMerged), clipped as the backdrop is under the side menu
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - ReleaseCard.bgK }.drawWithCache {
            val merged = mergedVeilBrush(size.height, BOTTOM_SHADOW_H.toPx(), TOP_FADE_H.toPx())
            onDrawBehind {
                if (!veilsMerged()) return@onDrawBehind
                val r = if (underA >= 1f) SideCover.right(size.width) else size.width
                drawRect(merged, size = Size(r, size.height))
            }
        })

        // bottom shadow: grounds the game row so the tiles stand out from the art
        Box(Modifier.fillMaxWidth().height(BOTTOM_SHADOW_H).align(Alignment.BottomCenter).graphicsLayer { alpha = hudA * (1f - ReleaseCard.bgK) }.drawBehind {
            if (!veilsMerged()) drawRect(BOTTOM_SHADOW)
        })

        // top screen-fade for pill legibility
        Box(Modifier.fillMaxWidth().height(TOP_FADE_H).align(Alignment.TopCenter).drawWithContent { val r = if (underA >= 1f) SideCover.right(size.width) else size.width
                if (r < size.width) clipRect(right = r) { this@drawWithContent.drawContent() } else drawContent() }.graphicsLayer { alpha = hudA * (1f - ReleaseCard.bgK) }.drawBehind {
            if (!veilsMerged()) drawRect(TOP_FADE)
        })

        // one gliding selector over the top bar, the tab content and the side menu (Debug switch; else a plain Box).
        // The launch scene and pop-ups sit outside it, so the ring never draws over them.
        GlideHost(Modifier.fillMaxSize(), homeHud = true) {
        // top 26 dp: the pills / search / avatar sat too tight to the screen edge
        // Debug app opening animation: the content only, the background stays (see appOpenReveal)
        // ...and hidden while a closing stream dissolves into the wave, sliding in once the sparkles have faded
        Column(Modifier.fillMaxSize().drawWithContent { val r = if (underA >= 1f) SideCover.right(size.width) else size.width
                if (r < size.width) clipRect(right = r) { this@drawWithContent.drawContent() } else drawContent() }.graphicsLayer { alpha = hudA }.drawWithContent { if (hudA > 0f) drawContent() }.appOpenReveal().dissolveReveal().padding(start = 36.dp, end = 36.dp, top = 26.dp, bottom = 14.dp)) {
            TopBar(tab, onTab = { switchTab(it) }, onSearch = { librarySearch = true; libraryOpen = true }, onProfile = { sidebarOpen = true }, avatarUrl = psnAvatarUrl, hf = hf)
            Spacer(Modifier.weight(1f))
            // foreground content slides + fades when swapping Remote Play <-> Cloud
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    val forward = targetState.ordinal > initialState.ordinal
                    val dir = if (forward) 1 else -1
                    // (the fade is below, on the content itself)
                    slideInHorizontally(tween(340, easing = FastOutSlowInEasing)) { w -> dir * w / 14 } togetherWith
                        slideOutHorizontally(tween(340, easing = FastOutSlowInEasing)) { w -> -dir * w / 14 } using
                        null   // no size animation: it re-measured both sections every frame of the switch
                },
                contentAlignment = Alignment.BottomStart,
                label = "tabcontent"
            ) { t ->
                // in over 260 ms, out over 200: applied to each draw instead of two nearly screen-sized copies every frame
                // (the State itself: read here, the whole tab was composed again on every frame of the fade)
                val fade = transition.animateFloat(transitionSpec = { tween(if (targetState == androidx.compose.animation.EnterExitState.Visible) 260 else 200) },
                    label = "tabFade") { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
                val leaving = transition.targetState != androidx.compose.animation.EnterExitState.Visible
                val leavingNow = rememberUpdatedState(leaving)
                val targetLeaving = { leavingNow.value }
                val switched = remember { transition.currentState != androidx.compose.animation.EnterExitState.Visible }
                Box(Modifier.graphicsLayer { alpha = fade.value; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha },
                    propagateMinConstraints = true) { StagedTab(staged = switched, gone = { targetLeaving() && fade.value <= 0f }) {
                when (t) {
                    Tab.Home -> HomeTabSection(
                        hf = hf, consoles = consoles, controllers = controllers, prefs = popupPrefs,
                        onOpenConsoles = { switchTab(Tab.RemotePlay) },
                        // the Controllers widget: each pad's card (battery, speaker, remap) lives in the side menu
                        onOpenSideMenu = { sidebarOpen = true },
                        gameRow = {
                            // every platform: console games (PSN's last played) and cloud games, one tile per game
                            val recent = shownRecent.value
                            if (recent.isNotEmpty()) {
                                SectionLabel("Recently played", "Consoles and cloud")
                                // fading edges like the other tabs' rows: the right one while more is off screen, the left once scrolled
                                val recentState = rememberTvLazyListState()
                                val recentLeftOn by remember { derivedStateOf { recentState.firstVisibleItemIndex > 0 || recentState.firstVisibleItemScrollOffset > 0 } }
                                val recentLeft by animateFloatAsState(if (recentLeftOn) 1f else 0f, tween(220), label = "recentLeft")
                                val recentRight by animateFloatAsState(if (recentState.canScrollForward) 1f else 0f, tween(220), label = "recentRight")
                                // a game just played moves to the front: the list kept the old first tile in place, so the row came
                                // back scrolled by one with the new game hidden off its left edge. Back to the start, and the
                                // selector (if it was in the row) onto that newest game.
                                val firstRecent = remember { FocusRequester() }
                                var recentHasFocus by remember { mutableStateOf(false) }
                                val newestKey = recent.first().key
                                // as many menu songs kept on the device as this row has game tiles
                                LaunchedEffect(recent.size) { com.metallic.chiaki.cloudpadui.data.MenuMusic.setCacheLimit(homeContext, recent.size) }
                                LaunchedEffect(newestKey) {
                                    if (recentState.firstVisibleItemIndex != 0 || recentState.firstVisibleItemScrollOffset != 0) recentState.scrollToItem(0)
                                    if (recentHasFocus) { androidx.compose.runtime.withFrameNanos { }; runCatching { firstRecent.requestFocus() } }
                                }
                                PsListScope(recentState) { psMod -> TvLazyRow(state = recentState, modifier = psMod.fadingEdges(left = recentLeft, right = recentRight).onFocusChanged {
                                        recentHasFocus = it.hasFocus
                                        // off the row: its game's art and music go
                                        if (!it.hasFocus) { homeArtGame = null; com.metallic.chiaki.cloudpadui.data.MenuMusic.leave(homeContext, "home") } },
                                    horizontalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)) {
                                    val keys = uniqueKeys(recent) { it.key }
                                    itemsIndexed(recent, key = { i, _ -> keys[i] }, contentType = { _, _ -> "tile" }) { i, e ->
                                        // the game just played slides from its old place to the front, the others shift along
                                        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
                                        // the front tile drawn above the rest: as tile 0 it was drawn first, so it slid behind the
                                        // ones shifting right instead of over them (as in the lab)
                                        Box(Modifier.zIndex(if (i == 0) 1f else 0f).animateItemPlacement(tween(450, easing = FastOutSlowInEasing))) { Staged(2 + i, TILE_SLOT, TILE_SLOT) {
                                        FocusTile(
                                            artKey = e.artKey, hue = 0xFF17233A, label = e.name, platform = null,
                                            modifier = if (i == 0) Modifier.focusRequester(firstRecent) else Modifier,
                                            onFocus = { hf.onTop = false; homeArtGame = e
                                                // its menu music (PS5 games in the music index), at half volume
                                                com.metallic.chiaki.cloudpadui.data.MenuMusic.focus(homeContext, e.titleId(), e.name, "home", e.ps4Id()) },
                                            onClick = { playRecent(e) },
                                            imageUrl = e.imageUrl, cacheKey = e.cacheKey,
                                            recentTag = e.tag,
                                            iconTitleId = e.titleId()
                                        )
                                        } }
                                    }
                                } }
                            }
                        }
                    )
                    Tab.RemotePlay -> RemotePlaySection(
                        hf = hf,
                        consoles = consoles,
                        gamesByConsole = consoleGames,
                        focusedConsole = focusedConsole,
                        onConsoleFocus = { focusedConsole = it },
                        // real Remote Play: wake/connect -> StreamActivity, whose CloudPad overlay runs the
                        // console connect animation on the live session and opens the blades onto the video
                        onConsoleConnect = onConsoleConnect,
                        onConsoleWake = onConsoleWake,
                        onConsoleRemove = onConsoleRemove,
                        // Quick launch: start the game on the console through PSN (the PS App's "start on console",
                        // libchiaki-core's TitleStart), then connect with Remote Play while it starts. It used to play
                        // a preview animation only. PS4 / unknown ids / PSN refusing: connect, start it there.
                        onGamePreview = { game ->
                            consoles.firstOrNull { it.id == focusedConsole }?.let { launchOnConsole(it, game) }
                        },
                        // new-style "Add a console" popup (was the legacy MainActivity flow)
                        onAddConsole = { addConsoleOpen = true }
                    )
                    Tab.Cloud -> CloudSection(
                        hf = hf,
                        initialSel = cloudSel,
                        cloudGames = cloudRow,
                        versions = cloudVersions,
                        allGames = validatedCloudGames,
                        onSelect = { if (it != cloudSel) cloudArtDir = if (it > cloudSel) 1 else -1; cloudSel = it },
                        onOpenLibrary = { librarySearch = false; libraryOpen = true },
                        onRemove = { game ->
                            val now = System.currentTimeMillis()
                            cloudRemoved = cloudRemoved + (cloudVersions[game.productId] ?: listOf(game)).map { it.productId to now }
                            com.metallic.chiaki.common.Preferences(removedCtx).setCloudRowRemoved(cloudRemoved)
                        },
                        // null = the signed-out empty state's "Sign in"
                        onLaunch = { game -> if (game != null) cloudVersions[game.productId]?.let { v ->
                                // both versions: which one
                                pickVersion(RecentGame("cloud:" + versionKey(game.name), versionlessName(game.name), 0L,
                                    v.toMutableList(), mutableListOf(), null, null, null))
                            } ?: previewCloud(game)
                            else accountPopup = AccountPopupRequest(startAdd = true) },
                        onHeroArt = { cloudArt = it },
                        // the ripple / slide backdrop reports when it switches; the TV's crossfade and art without a
                        // backdrop switch at once
                        shownConcept = {
                            val a = cloudArt
                            if (a != null && a.hasHero && Ps5ArtRipple.supported(homeContext)) cloudShownConcept else a?.conceptId
                        }
                    )
                }
                } }
            }
        }

        // the side menu: in its own window while a live blur is on (a copy of Home's window would contain the menu itself),
        // else drawn on Home; it animates its own scrim (fade) and panel (slide) on both open and close
        val sideWindowed = SystemBlur.active || LiveBlur.on
        val sideMenu: @Composable androidx.compose.animation.AnimatedVisibilityScope.() -> Unit = {
        Sidebar(
            controllers = controllers, psnAvatarUrl = psnAvatarUrl, onClose = { sidebarOpen = false; hf.restore() },
            onAddAccount = { sidebarOpen = false; accountPopup = AccountPopupRequest(startAdd = true) },
            onAssign = { c -> sidebarOpen = false; accountPopup = AccountPopupRequest(controller = c) },
            // Debug "Preview: stream side menu": as it looks during a cloud stream (Close does nothing but close it)
            stream = if (!com.metallic.chiaki.cloudpadui.data.DebugFlags.previewStreamMenu) null else validatedCloudGames.firstOrNull().let { g ->
                StreamMenu(
                    title = g?.name ?: "Preview game",
                    artUrl = g?.landscapeImageUrl?.takeIf { it.isNotBlank() },
                    onCloseStream = { sidebarOpen = false; hf.restore() },
                    picture = listOfNotNull(com.metallic.chiaki.cloudpadui.data.Settings.item("lib", 0)),
                    trophies = g?.let { StreamTrophies(it.name, it.landscapeImageUrl.takeIf { u -> u.isNotBlank() }) }
                )
            }
        )
        }
        AnimatedVisibility(visible = sidebarOpen && !sideWindowed, enter = androidx.compose.animation.EnterTransition.None, exit = androidx.compose.animation.ExitTransition.None) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = underA }.focusTrap()) { sideMenu(this@AnimatedVisibility) }
        }
        if (sideWindowed) HomeSideWindow(open = sidebarOpen, onClosed = { if (sidebarOpen) { sidebarOpen = false; hf.restore() } }, content = sideMenu)
        }   // GlideHost
        // the library draws its own launch while it's open
        if (!libraryOpen) previewLaunch?.let { target ->
            LaunchOverlay(target = target, onClose = closeLaunch, onReady = closeLaunch,
                statusText = if (queueDemo) demoStatus else null, connectionReady = if (queueDemo) demoReady else null)
        }
        // the request stays readable while the popup fades out
        val shownAccountRequest = remember { arrayOfNulls<AccountPopupRequest>(1) }
        accountPopup?.let { shownAccountRequest[0] = it }
        FadeLayer(visible = accountPopup != null) {
            Box(Modifier.fillMaxSize().focusTrap(active = accountPopup != null)) {
                shownAccountRequest[0]?.let { req ->
                    key(req) { AccountPopup(req, popupPrefs, controllers, onClose = { accountPopup = null; hf.restore() }) }
                }
            }
        }
        FadeLayer(visible = addConsoleOpen, scaleIn = true) {
            Box(Modifier.fillMaxSize().focusTrap(active = addConsoleOpen)) {
                AddConsolePopup(
                    found = com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.addable,
                    onClose = { addConsoleOpen = false; hf.restore() }
                )
            }
        }
    }

    FadeLayer(visible = libraryOpen, onFullyIn = { libraryFullyIn = it }) {
        // Debug "See-through, wave only": faded out under a trophy screen opened from it
        val libUnderA by animateFloatAsState(if (BlurBackdrop.seeThrough && HomeHud.hidden > 0) 0f else 1f, tween(180), label = "libUnder")
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = libUnderA }.focusTrap(active = libraryOpen)) {
            // same checked list as the Cloud row (owned-but-not-streamable games, e.g. PSVR2, left out): the library said
            // "53 streamable" where the row said "41 owned"
            GlideHost(Modifier.fillMaxSize(), homeHud = true) {
                LibraryScreen(cloudGames = validatedCloudGames, onBack = { libraryOpen = false; hf.restore() }, onLaunch = { game -> game?.let(::previewCloud) }, startSearch = librarySearch,
                    consoleGames = consoleGames,
                    // on a console and in the cloud: the recently played row's own choice (playRecent: Remote Play or
                    // Stream, then which console / which version), with the consoles that have the game
                    onPlayBoth = { versions ->
                        val on = consoles.mapNotNull { c ->
                            consoleGames[c.id]?.firstOrNull { g -> versions.any { v ->
                                (v.conceptId.isNotBlank() && v.conceptId == g.conceptId?.toString()) || versionKey(v.name) == versionKey(g.name)
                            } }?.let { c to it }
                        }
                        playRecent(RecentGame("library:" + versionKey(versions.first().name), versionlessName(versions.first().name),
                            0L, versions.toMutableList(), on.toMutableList(), null, null, null))
                    })
            }
            previewLaunch?.let { target ->
                LaunchOverlay(target = target, onClose = closeLaunch, onReady = closeLaunch,
                statusText = if (queueDemo) demoStatus else null, connectionReady = if (queueDemo) demoReady else null)
            }
        }
    }
}

/** "8 Owned · 41 PS Plus (locked)": what the Cloud tab's games are. */
internal fun cloudCountText(allGames: List<PlayableCloudGame>): String {
    // a game on both consoles counts once, as in the library
    val games = groupVersions(allGames)
    val licenses = games.groupingBy { licenseOf(it) }.eachCount()
    fun of(l: com.metallic.chiaki.cloudplay.model.GameLicense) = licenses[l] ?: 0
    // bought, free, or on the account without knowing how (a list saved before that was read): one "owned" count
    val owned = of(com.metallic.chiaki.cloudplay.model.GameLicense.PURCHASED) +
        of(com.metallic.chiaki.cloudplay.model.GameLicense.FREE) + games.count { v -> v.any { it.isOwned } && licenseOf(v).let {
        it == com.metallic.chiaki.cloudplay.model.GameLicense.NONE || it == com.metallic.chiaki.cloudplay.model.GameLicense.OTHER } }
    val locked = games.count { v -> v.any { it.plusLocked } }
    val claimed = of(com.metallic.chiaki.cloudplay.model.GameLicense.PLUS) + locked
    return if (owned + claimed == 0) "PS Plus catalog · ${allGames.size}"
    else listOfNotNull(
        "$owned Owned".takeIf { owned > 0 },
        ("$claimed PS Plus" + if (locked > 0 && locked == claimed) " (locked)" else if (locked > 0) " ($locked locked)" else "").takeIf { claimed > 0 }
    ).joinToString(" · ")
}

/** Where controller focus was on Home, so it comes back after the sidebar / library / a launch closes
 *  (and when switching tabs). Zones: "top" = top bar; per tab "hero" (consoles / Stream) or "row" (game row). */
/** Cloud launch without PS Plus Premium: what's missing, and a way to re-check after subscribing. */
fun showPremiumRequiredDialog(activity: android.app.Activity) {
    val upgrade = com.metallic.chiaki.cloudpadui.data.PremiumAccess.access ==
        com.metallic.chiaki.cloudplay.api.PsPlusPremium.Access.UPGRADE
    val plan = when (com.metallic.chiaki.cloudpadui.data.PremiumAccess.tier) {
        "TIER_10" -> "Essential"
        "TIER_20" -> "Extra"
        else -> null
    }
    showCloudPadDialog(activity,
        message = if (upgrade)
            "Your PlayStation Plus${plan?.let { " $it" }.orEmpty()} plan doesn't include cloud streaming. Upgrade to Premium in the PlayStation App or Store, then check again."
        else
            "Streaming games from the cloud needs a PlayStation Plus Premium subscription. Remote Play from your own console works without it.",
        title = if (upgrade) "Upgrade to PlayStation Plus Premium" else "PlayStation Plus Premium Required",
        primary = DialogAction("OK") {},
        secondary = DialogAction("Check again") {
            com.metallic.chiaki.cloudpadui.data.PremiumAccess.refresh(activity, force = true)
        })
}

/** Set by Home while it is shown; CloudPadHomeActivity calls it for a PS button nothing on screen consumed. */
object HomeKeyFallback {
    var onPsButton: (() -> Unit)? = null
    /** L1 / R1 / triangle nobody consumed: Home's own handler only runs while something on Home has focus. */
    var onHomeKey: ((Int) -> Boolean)? = null
}

internal class HomeFocus {
    var onTop by mutableStateOf(false)
    var rpZone by mutableStateOf("hero")
    var cloudZone by mutableStateOf("hero")
    var rpGame by mutableIntStateOf(0)
    var restoreTick by mutableIntStateOf(0)
    /** a game was launched from the Cloud tab: once Home is back on screen, [cloudToFirst] */
    var cloudLaunched = false
    /** the next restore puts the Cloud row back on its first tile */
    var cloudToFirst = false
    var pendingTab by mutableStateOf(false)   // a tab switch is moving focus into the new tab's content
    val top = FocusRequester()
    /** where focus was when something opened over Home (side menu, library, a popup) */
    private var saved: Triple<Boolean, String, String>? = null
    /** where the next restore goes: taken when it's asked for, so focus falling elsewhere meanwhile can't change it */
    var target: Triple<Boolean, String, String>? = null
    fun save() { saved = Triple(onTop, rpZone, cloudZone) }
    fun forget() { saved = null; target = null }
    /** Back to where focus was before whatever was over Home opened. Closing the side menu on the Cloud tab, focus
     *  fell on the Stream button for a frame, which set the zone to "hero", and the restore followed it there. */
    fun restore() { target = saved ?: Triple(onTop, rpZone, cloudZone); saved = null; restoreTick++ }
}

/** Runs [attempt] after a frame; during a tab switch keeps re-trying (until the old tab has been disposed,
 *  ~0.6 s) whenever the section lost focus, then clears the pending flag. */
internal suspend fun restoreLoop(hf: HomeFocus, hasFocus: () -> Boolean, attempt: suspend () -> Unit) {
    val until = android.os.SystemClock.uptimeMillis() + if (hf.pendingTab) 650 else 0
    // the spot asked for (restore()), else where focus is now (a tab's first show); put back before every attempt,
    // since a stray focus on the way (the top bar, the Stream button) rewrites the zones
    val t = hf.target ?: Triple(hf.onTop, hf.rpZone, hf.cloudZone)
    fun pin() { hf.onTop = t.first; hf.rpZone = t.second; hf.cloudZone = t.third }
    androidx.compose.runtime.withFrameNanos { }
    pin(); attempt()
    while (android.os.SystemClock.uptimeMillis() < until) {
        androidx.compose.runtime.withFrameNanos { }
        if (!hasFocus() && !t.first) { pin(); attempt() }
    }
    hf.target = null
    hf.pendingTab = false
}

/** Requests focus on a lazy-row item: scrolls it into composition first, then waits a frame. */
private suspend fun focusRowItem(state: androidx.tv.foundation.lazy.list.TvLazyListState, index: Int, req: FocusRequester?) {
    if (state.layoutInfo.visibleItemsInfo.none { it.index == index }) runCatching { state.scrollToItem(index) }
    androidx.compose.runtime.withFrameNanos { }
    runCatching { req?.requestFocus() }
}

/** One game in Home's recently played row: on 0+ consoles (with each one's copy) and in 0+ cloud versions (PS5, PS4). */
/** A recently played tile's tag: what it runs on and how it streams. */
internal class RecentTag(val platforms: List<String>, val remote: Boolean, val cloud: Boolean)

internal class RecentGame(
    val key: String, var name: String, var lastPlayed: Long, val clouds: MutableList<PlayableCloudGame>,
    val consoles: MutableList<Pair<Console, Game>>, var imageUrl: String?, var artKey: String?, var cacheKey: String?
) {
    /** The tile's tag, the Cloud library's: its platforms (PS5 first, two at most), Remote Play when it's on one of
     *  your consoles, the cloud when it streams from there. */
    val tag: RecentTag get() = RecentTag(
        (clouds.map { it.platform.uppercase() } + consoles.map { it.second.plat.uppercase() })
            .filter { it.isNotBlank() }.distinct().sortedByDescending { it }.take(2),
        remote = consoles.isNotEmpty(), cloud = clouds.isNotEmpty())

    /** Its title id ("PPSA01547"): a cloud version's (from its product id), else the console copy's. */
    fun titleId(): String? = clouds.firstNotNullOfOrNull { c ->
        com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(c.productId) ?: com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(c.storeProductId)
    } ?: consoles.firstNotNullOfOrNull { com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(it.second.titleId) }

    /** Its PS4 version's title id, if one is in the cloud or on a console. */
    fun ps4Id(): String? = ps4TitleId(clouds) ?: consoles.firstNotNullOfOrNull {
        com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(it.second.titleId)?.takeIf { id -> id.startsWith("CUSA") } }

    /** For a choice popup about it: its name and store concept (a cloud version's, else the console copy's). */
    fun dialogGame(): DialogGame = DialogGame(name,
        clouds.firstNotNullOfOrNull { it.conceptId.toLongOrNull() } ?: consoles.firstNotNullOfOrNull { it.second.conceptId },
        // Home's row and the Cloud tab play it already, from the selected tile
        music = key.startsWith("library:"), titleId = titleId(), ps4Id = ps4Id())
}

/** Each Recently played game's art address once found (this run): moving onto it again shows it at once. */
private val recentArtMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

/** A Recently played game's concept id from what it already carries (no network): a cloud copy's (PS5 cloud only), a
 *  console copy's, or one the catalog lookup already found for its title id. */
internal fun recentConceptNow(e: RecentGame): Long? =
    e.clouds.firstNotNullOfOrNull { it.conceptId.toLongOrNull() } ?: e.consoles.firstNotNullOfOrNull { it.second.conceptId }
        ?: com.metallic.chiaki.cloudpadui.data.ConceptLookup.cached(e.consoles.firstNotNullOfOrNull { it.second.titleId })

/**
 * A Recently played game's wide art, whatever it is: PS4 games often have no concept id (PSN's played list leaves it
 * out, a PS4 has no installed list, and a PS4 cloud copy's is blank), which is why their art never loaded. In order:
 * the concept it carries; its title id through PSN's catalog; its cloud product through the store; the cloud copy's own
 * landscape image; a bundled game's cover. One log line each (HomeArt) says which way it went.
 */
internal suspend fun recentWideArt(ctx: android.content.Context, e: RecentGame): String? {
    recentArtMemo[e.key]?.let { return it }
    // wide pictures first, from any of the game's store pages; the square key art only after those (it used to come
    // before the other pages' wide art, at 720 px)
    fun wide(a: com.metallic.chiaki.cloudpadui.data.GameArt?) = a?.let { it.coverUrl(1280, 720) ?: it.bg(1280, 720) }
    suspend fun artOf(c: Long) = com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(c)
        ?: runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(ctx, c) }.getOrNull()
    var how = "carried"
    val concept = recentConceptNow(e)
        ?: com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(ctx, e.consoles.firstNotNullOfOrNull { it.second.titleId })?.also { how = "title id" }
        ?: e.clouds.firstNotNullOfOrNull { c -> c.storeProductId.ifBlank { c.productId }.takeIf { it.isNotBlank() } }?.let { pid ->
            runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.conceptIdForProduct(ctx, pid) }.getOrNull()
        }?.also { how = "cloud product" }
    // no answer from the store (Home asks for many games at once when it opens): once more after a moment, before
    // settling for a fallback. Ghost of Tsushima's has a wide cover, yet a failed lookup left it on the cloud image
    val conceptArt = concept?.let { c -> artOf(c) ?: run { kotlinx.coroutines.delay(1500); artOf(c) } }
    // the game's other store pages (its cloud copy's, its console copies'): one of them often has the wide art
    val others = (e.clouds.mapNotNull { it.conceptId.toLongOrNull() } + e.consoles.mapNotNull { it.second.conceptId })
        .distinct().filter { it != concept }.take(3)
    // the square key art before the cloud copy's landscape image: for some games (Ghost of Tsushima) that one is a
    // small icon-sized picture, which looked worse scaled up than the key art
    val out = wide(conceptArt)
        ?: others.firstNotNullOfOrNull { wide(artOf(it)) }?.also { how = "other concept" }
        ?: conceptArt?.masterUrl(1280, 1280)?.also { how = "square key art" }
        ?: e.clouds.firstNotNullOfOrNull { it.landscapeImageUrl.takeIf { u -> u.isNotBlank() } }?.also { how = "cloud landscape" }
        ?: e.artKey?.let { com.metallic.chiaki.cloudpadui.data.artUri(it, "cover") }?.also { how = "bundled" }
    // kept for the session only when it's wide art; a fallback is looked up again on the next focus, so a store
    // lookup that failed once doesn't leave the game on the wrong picture until the app restarts
    val wideFound = how == "carried" || how == "title id" || how == "cloud product" || how == "other concept"
    if (out != null && wideFound) recentArtMemo[e.key] = out
    android.util.Log.w("HomeArt", "\"${e.name}\": concept ${concept ?: "none"} ($how) -> ${if (out != null) "art" else "nothing"}" +
        " [clouds ${e.clouds.size}, consoles ${e.consoles.size}]")
    return out
}

private fun recentNameKey(name: String) =
    name.lowercase().replace(trademarks, "").replace(nonAlnum, " ").trim()

private val nonAlnum = Regex("[^a-z0-9]+")

/** Each game name's matching key, worked out once: the regex passes over every console and cloud game made a rebuild of
 *  the row ~190 ms on the TV (it rebuilds as a closed stream's dissolve plays). */
private val recentKeyMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

/** Console and cloud games as one list, a game on both being one entry (by concept id, else by name), newest first;
 *  games installed but never played after the played ones (the row shows the first [RECENT_MAX]). */
private fun buildRecentGames(
    consoles: List<Console>, consoleGames: Map<String, List<Game>>, cloud: List<PlayableCloudGame>, cloudLastPlayed: Map<String, Long>
): List<RecentGame> {
    val byName = LinkedHashMap<String, RecentGame>()
    val byConcept = HashMap<String, RecentGame>()
    fun entry(name: String, concept: String?): RecentGame {
        // "Game (PS4)" and "Game PS5" are the same game: the version suffix doesn't count
        val key = recentKeyMemo.getOrPut(name) { recentNameKey(versionKey(name)) }
        val e = concept?.let(byConcept::get) ?: byName[key] ?: RecentGame(key, name, 0L, mutableListOf(), mutableListOf(), null, null, null).also { byName[key] = it }
        if (concept != null) byConcept[concept] = e
        return e
    }
    for ((consoleId, games) in consoleGames) {
        val console = consoles.firstOrNull { it.id == consoleId } ?: continue
        for (g in games) {
            val e = entry(g.name, g.conceptId?.toString())
            e.consoles += console to g
            e.lastPlayed = maxOf(e.lastPlayed, g.lastPlayedMs)
            if (e.imageUrl == null && e.artKey == null) { e.imageUrl = g.imageUrl; e.artKey = g.artKey }
        }
    }
    for (c in cloud) {
        val e = entry(c.name, c.conceptId.takeIf { it.isNotBlank() })
        // one cloud version per platform (PS5 listed first), the press asks which to play
        if (e.clouds.none { it.platform.equals(c.platform, true) }) {
            e.clouds += c
            e.clouds.sortByDescending { it.platform.uppercase() }
            // both versions in one entry: "Grand Theft Auto V", not the first copy's "(PlayStation 5)", since the press
            // asks which version
            if (e.clouds.size >= 2) e.name = versionlessName(e.name)
        }
        e.lastPlayed = maxOf(e.lastPlayed, cloudLastPlayed[c.productId] ?: 0L)
        if (e.imageUrl == null && e.artKey == null && c.imageUrl.isNotBlank()) {
            e.imageUrl = c.imageUrl
            e.cacheKey = "cloud:${c.conceptId.ifBlank { c.productId }}:square"
        }
    }
    val played = byName.values.filter { it.lastPlayed > 0L }.sortedByDescending { it.lastPlayed }
    val installed = byName.values.filter { it.lastPlayed == 0L && it.consoles.isNotEmpty() }
    return played + installed
}

private const val RECENT_MAX = 20

/** [list] with the game you're in ([latest]) placed by when it was seen running: first, unless something was played since.
 *  Found by title id (either version's), else by name; a game not in the list changes nothing. */
private fun withInGame(list: List<RecentGame>, latest: com.metallic.chiaki.cloudpadui.data.NowPlaying.Latest?): List<RecentGame> {
    if (latest == null) return list
    val id = com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(latest.info.titleId)
    fun has(other: String?) = id != null && com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(other) == id
    val key = recentNameKey(versionKey(latest.info.name))
    val e = list.firstOrNull { g -> g.consoles.any { has(it.second.titleId) } || g.clouds.any { has(it.productId) || has(it.storeProductId) } }
        ?: list.firstOrNull { key.isNotEmpty() && recentNameKey(versionKey(it.name)) == key }
        ?: return list
    if (e.lastPlayed >= latest.sinceMs) return list
    val now = RecentGame(e.key, e.name, latest.sinceMs, e.clouds, e.consoles, e.imageUrl, e.artKey, e.cacheKey)
    val rest = list.filter { it !== e }
    val at = rest.indexOfFirst { it.lastPlayed < now.lastPlayed }.let { if (it < 0) rest.size else it }
    return rest.subList(0, at) + now + rest.subList(at, rest.size)
}

/** The Cloud hero's logo, cropped to its visible pixels: some store logos carry empty margins (Horizon's 18 dp under it,
 *  Returnal's 13), which widened the gap to the tags and pushed the logo in from the tags' left edge. Its own memory key
 *  (the uncropped one must not be used for it), the same file on disk. */
internal fun heroLogoRequest(context: android.content.Context, url: String, conceptId: String) =
    stableImageRequest(context, url, "cloud:$conceptId:logo-trim", 640, 240).newBuilder()
        .diskCacheKey("cloud:$conceptId:logo")
        .transformations(com.metallic.chiaki.cloudpadui.data.TrimTransparent).build()

/** The cloud hero's logo slot: the logo ([url]), the title text ([title]), or neither (art still resolving). */
private data class HeroLogoSlot(val key: String, val url: String?, val title: String?)

/** only astro/cyber/fnaf ship the full bg/char/logo set used by the waiting screen */
private fun launchArt(key: String?): String? =
    if (key == "astro" || key == "cyber" || key == "fnaf") key else null

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TopBar(tab: Tab, onTab: (Tab) -> Unit, onSearch: () -> Unit, onProfile: () -> Unit, avatarUrl: String = "", hf: HomeFocus? = null) {
    Row(Modifier.fillMaxWidth().focusGroup().onFocusChanged { if (it.hasFocus && hf?.pendingTab != true) hf?.onTop = true }, verticalAlignment = Alignment.CenterVertically) {
        // each pill sits in its own 5 dp of room for the selector, so the row itself only adds 1 dp
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(Color(0x8C121314)).padding(1.dp)
        ) {
            // the active tab's pill is the top bar's focus anchor (restore target / fallback)
            Pill("Home", tab == Tab.Home, iconRes = Ic.home,
                    modifier = if (tab == Tab.Home && hf != null) Modifier.focusRequester(hf.top) else Modifier) { onTab(Tab.Home) }
            Pill("Remote Play", tab == Tab.RemotePlay, iconRes = Ic.remotePlay,
                modifier = if (tab == Tab.RemotePlay && hf != null) Modifier.focusRequester(hf.top) else Modifier) { onTab(Tab.RemotePlay) }
            Pill("Cloud", tab == Tab.Cloud, iconRes = Ic.cloud,
                modifier = if (tab == Tab.Cloud && hf != null) Modifier.focusRequester(hf.top) else Modifier) { onTab(Tab.Cloud) }
        }
        Spacer(Modifier.weight(1f))
        // 5 dp out: that much of each button's box is room for the selector, the buttons stay at the screen margin
        // even gaps: search, avatar, then the clock (Debug) a little further out, like the PS5's top right
        // 26 dp between search, the picture and the clock (16 + each button's 5 dp of selector room; was 20). Anchored
        // right, so the clock stays put
        Row(Modifier.offset(x = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // 16 dp more than the row's gap: search's circle to the picture is 42 dp (5 + 16 + 16 + 5), the same as the
            // picture to the clock's text (5 + 16 + 10 + 11). At 8 dp it sat closer than the clock
            Box(Modifier.padding(end = 16.dp)) { RoundIconBtn(Ic.search, onSearch) }
            CirclePill("A", onProfile, imageUrl = avatarUrl)
            // the time at the far right, like the PS5's (Settings > Home > Clock): 10 dp further out than the buttons'
            // own gap, so search and the picture read as one group and the clock as its own
            if (com.metallic.chiaki.cloudpadui.data.HomeLayout.clock) Box(Modifier.padding(start = 10.dp)) { TopBarClock() }
        }
    }
}

/** The time, in the device's 12 or 24-hour format, ticking over on the minute. */
@Composable
private fun TopBarClock() {
    val context = LocalContext.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L - now % 60_000L + 50L)   // just after the next minute starts
        }
    }
    val fmt = com.metallic.chiaki.cloudpadui.data.HomeLayout
    val text = remember(now, fmt.clock24h, fmt.clockAmPm) { fmt.clockText(now) }
    // regular weight (light looked thin and grey next to the icons), the avatar's height
    // Debug "Preview: clock weight": Regular (the default), Medium, Semibold or Bold
    val weight = when (com.metallic.chiaki.cloudpadui.data.DebugFlags.clockWeight) { 1 -> FontWeight.W500; 2 -> FontWeight.W600; 3 -> FontWeight.W700; else -> FontWeight.Normal }
    Text(text, fontSize = 26.sp, fontWeight = weight, color = Palette.Text, maxLines = 1,
        // 5 dp + the row's 16 dp + the avatar's 5 dp padding: 26 dp, the same as between search and the avatar
        modifier = Modifier.padding(start = 11.dp, end = 5.dp))
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RoundIconBtn(iconRes: Int, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.padding(5.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            // no background until selected (just the icon); white with a black icon while selected, like the other buttons
            colors = fadeSurfaceColors(focused,
                containerColor = Color.Transparent, focusedContainerColor = Palette.Text,
                contentColor = Palette.Text, focusedContentColor = Color.Black
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            // 48 dp (was 44): scaled with the tabs (36 -> 40 dp) so the bar stays in proportion
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                // 26 dp (was 20): with no background the icon alone carries the button
                Icon(painterResource(iconRes), null, Modifier.size(26.dp), tint = LocalContentColor.current)
            }
        }
        PsFocusRing(focused, 40.dp, inset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Pill(text: String, selected: Boolean, iconRes: Int? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(5.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused,
                containerColor = if (selected) Palette.Text else Color(0x00000000),
                contentColor = if (selected) Color.Black else Palette.Text2,
                focusedContainerColor = if (selected) Palette.Text else Color(0x26FFFFFF),
                focusedContentColor = if (selected) Color.Black else Palette.Text,
                pressedContainerColor = Palette.Text,
                pressedContentColor = Color.Black
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            // 40 dp at 14 sp: 36 / 13 was the smallest thing in the bar, 44 / 15 (the search button's height) too big
            Row(
                Modifier.height(39.dp).padding(horizontal = 19.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (iconRes != null) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = LocalContentColor.current,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Text(text, style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp))
            }
        }
        PsFocusRing(focused, 39.dp, inset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CirclePill(letter: String, onClick: () -> Unit = {}, imageUrl: String = "") {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.padding(5.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color(0xFF34436A),
                focusedContainerColor = Color(0xFF34436A),
                contentColor = Palette.Text, focusedContentColor = Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            // 44 dp: a full-bleed picture reads bigger than the search button's faint 48 dp circle, so it's a bit smaller
            // (both scaled up with the tabs)
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                // PSN avatar when we have one (same source as the sidebar header), else the initial
                if (imageUrl.isNotBlank()) {
                    AsyncImage(imageUrl, letter, Modifier.fillMaxSize().clip(RoundedCornerShape(50)), contentScale = ContentScale.Crop)
                } else Text(letter, fontWeight = FontWeight.W700)
            }
        }
        PsFocusRing(focused, 40.dp, inset = 5.dp)
        // your status (Appear as) on the picture, as in the side menu's top bar: scaled to the 44 dp picture (12 dp,
        // centred on its edge at the bottom right), ringed dark so it reads over the wave. Outside the round button
        // (it clips)
        if (imageUrl.isNotBlank()) {
            val ctx = LocalContext.current
            LaunchedEffect(Unit) { OnlineStatus.refresh(ctx) }
            // fades out while the picture is selected. Above it (zIndex) for the fade: a selected button is raised, which
            // covered all but a sliver of the status
            val dot = androidx.compose.animation.core.animateFloatAsState(if (focused) 0f else 1f, tween(180), label = "statusDot")
            Box(Modifier.zIndex(1f).align(Alignment.TopStart).offset(x = 35.7.dp, y = 35.7.dp).size(12.dp).graphicsLayer { alpha = dot.value }.clip(RoundedCornerShape(50))
                .background(Color(0xFF121314)).padding(1.5.dp), contentAlignment = Alignment.Center) {
                PresenceIcon(OnlineStatus.current, Modifier.requiredSize(17.dp))
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemotePlaySection(
    hf: HomeFocus,
    consoles: List<Console>,
    gamesByConsole: Map<String, List<Game>>,
    focusedConsole: String,
    onConsoleFocus: (String) -> Unit,
    onConsoleConnect: (String) -> Unit,
    onConsoleWake: (String) -> Unit,
    onConsoleRemove: (String) -> Unit,
    onGamePreview: (Game) -> Unit,
    onAddConsole: () -> Unit
) {
    /** What a console card's menu (Options) offers: waking it from rest mode, and removing it when it's linked here. */
    fun consoleActions(c: Console): List<Pair<String, () -> Unit>> = buildList {
        // only a console linked here: waking needs its pairing key (one that isn't can't be woken from this device)
        if (c.status == "standby" && c.linked) add("Wake from rest mode" to {
            // the colours start once the wake is really sent (the activity starts them for a real console)
            if (c.id == PreviewConsole.ID) { ConsoleWake.start(c.id); PreviewConsole.wake() } else onConsoleWake(c.id)
        })
        if (c.linked) add("Remove console" to {
            if (c.id == PreviewConsole.ID) { PreviewConsole.shown = false; com.metallic.chiaki.cloudpadui.data.DebugFlags.set("previewPs4Console", false) }
            else onConsoleRemove(c.id)
        })
    }
    val consoleReq = remember { mutableMapOf<String, FocusRequester>() }
    val gameReq = remember { mutableMapOf<Int, FocusRequester>() }
    // Lazy rows drop items that scroll away. A focus link (down / up) pointing at a dropped one threw "FocusRequester
    // is not initialized" on a D-pad move and crashed the app (TV, 2026-10-23): link only to items that exist.
    val composedGames = remember { mutableSetOf<Int>() }
    val composedConsoles = remember { mutableSetOf<String>() }
    fun conReq(id: String) = consoleReq.getOrPut(id) { FocusRequester() }
    fun gReq(i: Int) = gameReq.getOrPut(i) { FocusRequester() }
    val gameRowState = rememberTvLazyListState()
    val consoleRowState = rememberTvLazyListState()
    val games = gamesByConsole[focusedConsole].orEmpty()
    var rpHasFocus by remember { mutableStateOf(false) }

    val console = consoles.firstOrNull { it.id == focusedConsole }

    // what you're playing (your PSN status), read while this tab is on screen: the card of the console it's on says
    // "In game" with the game's art and logo. PSN names the platform only, so it goes on a console only when it's your
    // one console of that kind
    val npCtx = LocalContext.current
    LaunchedEffect(Unit) { while (true) { com.metallic.chiaki.cloudpadui.data.NowPlaying.refresh(npCtx); kotlinx.coroutines.delay(30_000) } }
    val nowPlaying = com.metallic.chiaki.cloudpadui.data.NowPlaying.current
    fun playingOn(c: Console): Pair<String, Game?>? {
        val np = nowPlaying ?: return null
        val kind = np.platform.lowercase()
        if (c.kind != kind || consoles.count { it.kind == kind } != 1) return null
        val g = gamesByConsole[c.id]?.firstOrNull { com.metallic.chiaki.cloudpadui.data.NowPlaying.sameTitle(it.titleId, np.titleId) }
        return np.name to g
    }

    // no quick-launch row: the console tiles sat low with the row gone (the section is anchored at the bottom). A little
    // space under them, easing in as the row folds away (same timing), keeps them a bit higher
    // One motion for both (the row's height, the lift and the gap above the row): two animations of different lengths,
    // plus the gap leaving only at the end, made the tiles stop short and then finish the move
    val rowK = animateFloatAsState(if (console != null && games.isNotEmpty()) 1f else 0f,
        tween(380, easing = FastOutSlowInEasing), label = "rpRowK")
    // read through derivedStateOf: rowK.value itself here composed the whole tab again on every frame of the fold
    val rowOpen = console != null && games.isNotEmpty()
    val rowComposed by remember(rowOpen) { derivedStateOf { rowOpen || rowK.value > 0f } }
    Column(Modifier.onFocusChanged { rpHasFocus = it.hasFocus }.layout { m, cs ->
        // the lift: 24 dp under the tiles with no row (it used to be bottom padding), less the gap kept above the row
        val lift = (10.dp.toPx() * (1f - rowK.value)).roundToInt()
        val p = m.measure(cs.copy(minHeight = 0, maxHeight = if (cs.hasBoundedHeight) (cs.maxHeight - lift).coerceAtLeast(0) else cs.maxHeight))
        layout(p.width, p.height + lift) { p.place(0, 0) }
    }, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Spacer(Modifier.height(24.dp))   // keeps the console cards at their original height (was the "Your consoles" label's space)
        PsListScope(consoleRowState) { psMod -> TvLazyRow(
            state = consoleRowState,
            modifier = psMod.onFocusChanged { if (it.hasFocus) { hf.onTop = false; hf.rpZone = "hero" } },
            horizontalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
        ) {
            itemsIndexed(consoles) { i, c ->
                DisposableEffect(c.id) { composedConsoles += c.id; onDispose { composedConsoles -= c.id } }
                val playing = playingOn(c)
                ConsoleCard(
                    c,
                    playingName = playing?.first, playingGame = playing?.second,
                    actions = consoleActions(c),
                    // Down returns to the game you were on in the row below
                    modifier = Modifier.focusRequester(conReq(c.id)).focusProperties {
                        if (games.isNotEmpty()) {
                            val target = hf.rpGame.coerceIn(0, games.size - 1)
                            down = if (target in composedGames) gReq(target) else FocusRequester.Default
                        }
                    }.launchOrigin(),
                    onFocus = { if (c.id != focusedConsole) hf.rpGame = 0; onConsoleFocus(c.id) },
                    // in a game: the connect screen shows it as a quick launch does (its art dimmed, its logo)
                    onClick = {
                        // not in the console's game list (a PS4 has none): the game from PSN's status, its concept as the
                        // card found it, so the connect screen still has its art and logo
                        if (playing != null) QuickLaunchStage.game = playing.second ?: com.metallic.chiaki.cloudpadui.data.NowPlaying.current?.let { np ->
                            Game(name = np.name, plat = np.platform, titleId = np.titleId,
                                conceptId = com.metallic.chiaki.cloudpadui.data.ConceptLookup.cached(np.titleId))
                        }
                        onConsoleConnect(c.id)
                    }
                )
            }
            item { AddConsoleCard(onAddConsole) }
        } }
        // a profile without consoles shows only Add console: no empty "Installed on" row
        // the quick-launch row (label and games) only while this console has games, opening and closing smoothly: the
        // label used to stay with nothing under it, and the console tiles jumped when the row came or went
        val shownConsoleName = remember { mutableStateOf("") }
        if (console != null) shownConsoleName.value = console.name
        // and the games it last had: onto a console without any, the list empties at once, so the closing row had
        // nothing in it and snapped flat instead of folding away
        val shownGames = remember { mutableStateOf(games) }
        if (games.isNotEmpty()) shownGames.value = games
        // the row folds open / shut from its top edge: its height and fade follow rowK, the tiles above move with it
        Box(Modifier.clipToBounds().layout { m, cs ->
            val p = m.measure(cs.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
            val h = (p.height * rowK.value).roundToInt()
            layout(p.width, h) { p.placeWithLayer(0, 0) { alpha = rowK.value } }
        }) {
        if (rowComposed) Column {
            val consoleName = shownConsoleName.value
            SectionLabel("Installed on $consoleName", "Quick launch")
            val leftFadeOn by remember { derivedStateOf { gameRowState.firstVisibleItemIndex > 0 || gameRowState.firstVisibleItemScrollOffset > 0 } }
            val leftFade by animateFloatAsState(if (leftFadeOn) 1f else 0f, tween(220), label = "rpLeftFade")
            val rpRightFade by animateFloatAsState(if (gameRowState.canScrollForward) 1f else 0f, tween(220), label = "rpRightFade")
            PsListScope(gameRowState) { psMod -> TvLazyRow(
                state = gameRowState,
                modifier = psMod.fadingEdges(left = leftFade, right = rpRightFade).onFocusChanged { if (it.hasFocus) { hf.onTop = false; hf.rpZone = "row" } },
                horizontalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)
            ) {
                val rowGames = shownGames.value
                val gameKeys = uniqueKeys(rowGames) { it.titleId?.takeIf(String::isNotBlank) ?: it.name }
                itemsIndexed(rowGames, key = { i, _ -> gameKeys[i] }, contentType = { _, _ -> "tile" }) { i, g ->
                    Staged(if (i == hf.rpGame) 0 else 1 + i, TILE_SLOT, TILE_SLOT) {
                    DisposableEffect(i) { composedGames += i; onDispose { composedGames -= i } }
                    GameTile(
                        g, onClick = { onGamePreview(g) },
                        // Up always goes to the console these games belong to; a quick launch starts from this tile
                        modifier = Modifier.focusRequester(gReq(i)).focusProperties {
                            up = if (focusedConsole in composedConsoles) conReq(focusedConsole) else FocusRequester.Default
                        }.launchOrigin(),
                        onFocus = { hf.rpGame = i }
                    )
                    }
                }
            } }
        }
        }
    }

    // The row can be replaced after launch (cached list -> the console's fresh one). A lazy row keeps its old first
    // item in view by key, so the row slid along and the selector stayed on a game that was now further in. Not
    // moved along the row yet: back to the start, and onto the first tile if the selector is in the row.
    val firstGameKey = games.firstOrNull()?.let { it.titleId?.takeIf(String::isNotBlank) ?: it.name }
    LaunchedEffect(focusedConsole, firstGameKey) {
        if (hf.rpGame != 0 || firstGameKey == null) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        runCatching { gameRowState.scrollToItem(0) }
        if (rpHasFocus && hf.rpZone == "row" && !hf.onTop) runCatching { gReq(0).requestFocus() }
    }

    // Debug "Play: rest mode wake": once the side menu is away, the selector onto the preview PS4, then it wakes
    val latestConsoles = androidx.compose.runtime.rememberUpdatedState(consoles)
    val latestFocused = androidx.compose.runtime.rememberUpdatedState(focusedConsole)
    LaunchedEffect(PreviewConsole.demoTick) {
        if (PreviewConsole.demoTick == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(650)
        val until = android.os.SystemClock.uptimeMillis() + 2_000
        while (android.os.SystemClock.uptimeMillis() < until) {
            val i = latestConsoles.value.indexOfFirst { it.id == PreviewConsole.ID }
            if (i >= 0) { hf.onTop = false; hf.rpZone = "hero"; focusRowItem(consoleRowState, i, conReq(PreviewConsole.ID)) }
            kotlinx.coroutines.delay(80)
            if (rpHasFocus && latestFocused.value == PreviewConsole.ID) break
        }
        kotlinx.coroutines.delay(500)   // the selector settles on it first
        ConsoleWake.start(PreviewConsole.ID)
        PreviewConsole.wake()
    }

    // restore focus where it was (first show, back from sidebar/library/launch, tab switch)
    LaunchedEffect(hf.restoreTick) { restoreLoop(hf, { rpHasFocus }) {
        when {
            hf.onTop -> runCatching { hf.top.requestFocus() }
            hf.rpZone == "row" && games.isNotEmpty() -> {
                val i = hf.rpGame.coerceIn(0, games.size - 1)
                focusRowItem(gameRowState, i, gReq(i))
            }
            else -> {
                val id = focusedConsole.takeIf { id -> consoles.any { it.id == id } } ?: consoles.firstOrNull()?.id
                if (id != null) runCatching { conReq(id).requestFocus() } else runCatching { hf.top.requestFocus() }
            }
        }
    } }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CloudSection(
    hf: HomeFocus,
    initialSel: Int,
    cloudGames: List<PlayableCloudGame>,
    onSelect: (Int) -> Unit,
    onOpenLibrary: () -> Unit,
    onLaunch: (PlayableCloudGame?) -> Unit,
    /** the tiles that stand for a PS5 and a PS4 version, by their (PS5) product id: both */
    versions: Map<String, List<PlayableCloudGame>> = emptyMap(),
    /** every game, each version on its own: the counts, the same as the library's */
    allGames: List<PlayableCloudGame> = cloudGames,
    /** off the row until it's played again (a tile's menu); it stays in the library */
    onRemove: (PlayableCloudGame) -> Unit = {},
    onHeroArt: (GameArt?) -> Unit = {},
    /** the game whose backdrop is on screen now */
    shownConcept: () -> Long? = { null }
) {
    val context = LocalContext.current
    val artImageLoader = context.imageLoader
    // CloudPad's repository is authoritative. The public scrape only enriches those same entries.
    val scraped by produceState(initialValue = CloudScrape.peek().orEmpty()) {
        value = runCatching { CloudScrape.fetch(context) }.getOrDefault(emptyList())
    }
    if (cloudGames.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Cloud library", fontSize = 40.sp, fontWeight = FontWeight.W800)
            // every game was taken off the row
            if (allGames.isNotEmpty()) {
                Text("You removed every game from this list. They're all still in the library.", color = Palette.Text2)
                HeroCta("All games", primary = true, onClick = onOpenLibrary)
            } else
            // signed out: the button opens the QR sign-in (onLaunch(null)); signed in, the list is still loading
            if (!com.metallic.chiaki.cloudpadui.data.Accounts.signedIn) {
                Text("Sign in to PlayStation Network to stream your games from the cloud.", color = Palette.Text2)
                HeroCta("Sign in", primary = true, onClick = { onLaunch(null) })
            } else
                Text("Loading your cloud games…", color = Palette.Text2)
        }
        return
    }

    // idx follows focus instantly (focus ring, Down from Stream); `settled` follows it once focus rests.
    // Everything heavy for a game (hero/backdrop art, logo, description, tags, preloads) keys on `settled`,
    // so scrolling past tiles costs only the ring — it used to decode a full-screen backdrop, a logo and
    // start network fetches for every tile passed over, and recompose the whole home screen each step.
    // idx is only ever read inside lambdas/snapshotFlow (never in composition), so focus moves don't
    // recompose this section.
    val startSel = initialSel.coerceIn(0, (cloudGames.size - 1).coerceAtLeast(0))
    var idx by remember { mutableIntStateOf(startSel) }
    var settled by remember { mutableIntStateOf(startSel) }
    LaunchedEffect(Unit) {
        snapshotFlow { idx }.collectLatest { i ->
            if (i != settled) kotlinx.coroutines.delay(120)
            settled = i
            onSelect(i)
        }
    }
    val cloudRowState = rememberTvLazyListState(initialFirstVisibleItemIndex = (startSel - 1).coerceAtLeast(0))
    val streamReq = remember { FocusRequester() }
    var cloudHasFocus by remember { mutableStateOf(false) }
    val tileReq = remember { mutableMapOf<Int, FocusRequester>() }
    val composedTiles = remember { mutableSetOf<Int>() }   // see composedGames: only link focus to tiles that exist
    fun tReq(i: Int) = tileReq.getOrPut(i) { FocusRequester() }
    // The list was replaced or reordered (the checked owned list a moment after the first catalog, or the last-played
    // order arriving): tiles are keyed by game, so focus stayed on the old game wherever it moved while the backdrop
    // followed the old position. Start again at the first game: selection, backdrop, scroll and (in the row) focus.
    val orderKey = remember(cloudGames) { cloudGames.take(60).map { it.productId }.hashCode() }
    var shownOrder by remember { mutableIntStateOf(orderKey) }
    var removedAt by remember { mutableIntStateOf(-1) }
    val removeScope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(orderKey) {
        if (orderKey == shownOrder) return@LaunchedEffect
        shownOrder = orderKey
        // a game taken off by its menu: stay in its place, on the game that moved into it
        if (removedAt >= 0) {
            val at = removedAt.coerceAtMost((minOf(cloudGames.size, 60) - 1).coerceAtLeast(0)); removedAt = -1
            idx = at; settled = at; onSelect(at)
            focusRowItem(cloudRowState, at, tReq(at))
            return@LaunchedEffect
        }
        idx = 0; settled = 0; onSelect(0)
        runCatching { cloudRowState.scrollToItem(0) }
        if (cloudHasFocus && hf.cloudZone == "row") { withFrameNanos { }; runCatching { tReq(0).requestFocus() } }
    }
    // descriptions travel with the art: fetch them for what is on screen (+4 ahead), two at a time
    LaunchedEffect(cloudRowState, cloudGames) {
        val gate = kotlinx.coroutines.sync.Semaphore(2)
        snapshotFlow {
            val v = cloudRowState.layoutInfo.visibleItemsInfo
            (v.firstOrNull()?.index ?: 0) to (v.lastOrNull()?.index ?: 6)
        }.distinctUntilChanged().collectLatest { (first, last) ->
            kotlinx.coroutines.coroutineScope {
                (first..last + 4).mapNotNull { cloudGames.getOrNull(it)?.conceptId?.toLongOrNull() }
                    .filter { CloudScrape.peekDescription(it) == null }
                    .forEach { cid -> launch { gate.acquire(); try { runCatching { CloudScrape.fetchDescription(context, cid) } } finally { gate.release() } } }
            }
        }
    }
    LaunchedEffect(cloudRowState, cloudGames) {
        snapshotFlow { cloudRowState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collectLatest { lastVisible ->
                val firstAhead = (lastVisible + 1).coerceAtLeast(0)
                cloudGames.drop(firstAhead).take(6).forEach { game ->
                    if (game.imageUrl.isNotBlank()) {
                        val id = game.conceptId.ifBlank { game.productId }
                        artImageLoader.enqueue(stableImageRequest(context, game.imageUrl, "cloud:$id:square"))
                    }
                }
            }
    }
    val cur = cloudGames[settled.coerceIn(0, cloudGames.size - 1)]
    val scrapedIndex = remember(scraped) { ScrapedIndex.of(scraped) }
    val scrapedMeta = scrapedIndex.find(cur.conceptId, cur.productId, cur.name)
    val knownConcept = cur.conceptId.toLongOrNull() ?: scrapedMeta?.conceptId
    // PS Now games come without a concept id: look the product's up (cached after the first time) so they get the
    // store art and logo too
    var productConcept by remember(cur.productId) { mutableStateOf(CloudScrape.cachedConceptForProduct(context, cur.productId)) }
    var resolvingConcept by remember(cur.productId) { mutableStateOf(knownConcept == null && productConcept == null) }
    LaunchedEffect(cur.productId, knownConcept) {
        if (knownConcept == null && productConcept == null) {
            productConcept = runCatching { CloudScrape.conceptIdForProduct(context, cur.productId) }.getOrNull()
        }
        resolvingConcept = false
    }
    val conceptId = knownConcept ?: productConcept
    // Retain the previous decoded frame until the next one is ready. Clearing it
    // here caused a fallback flash between every focused game.
    var art by remember { mutableStateOf<GameArt?>(null) }
    // the game [art] belongs to (its place in the list)
    var artSel by remember { mutableIntStateOf(startSel) }
    LaunchedEffect(conceptId) {
        val sel = settled
        // Scrolling fast flashed: every tile focus rested on for 120 ms started a 650 ms crossfade - several at once
        // when tapping along - and it crossfaded before the new backdrop was decoded, so the old art faded out over
        // nothing and the new one popped in. Now the hero waits for focus to really rest (~300 ms with `settled`)
        // and switches only once its backdrop and logo are in memory; a game passed over is cancelled here first.
        if (art != null) kotlinx.coroutines.delay(180)
        val next = conceptId?.let { runCatching { CloudScrape.fetchArt(context, it) }.getOrNull() } ?: return@LaunchedEffect
        // the logo decoded first (small), so it's in memory when the backdrop switches; it shows with the backdrop
        // (it used to show as soon as it was decoded: the next game's name over the last game's art while that slid)
        // execute() reports a failed load as an error result, not by throwing
        next.logoUrl(520)?.let { logo ->
            artImageLoader.execute(heroLogoRequest(context, logo, "${next.conceptId}"))
        }
        // runCatching above also swallows a cancellation: focus moved on meanwhile -> stop here, never show this game
        kotlinx.coroutines.yield()
        (next.coverUrl(1920, 1080) ?: next.bg(1920, 1080))?.let { bg ->
            artImageLoader.execute(stableImageRequest(context, bg, "cloud:${next.conceptId}:hero-bg", 1920, 1080))
        }
        kotlinx.coroutines.yield()
        art = next; artSel = sel
        onHeroArt(next)
    }
    val cloudCtx = LocalContext.current
    val cloudMusicScope = rememberCoroutineScope()
    // the music keeps playing up on the game's buttons; off the Cloud tab's content, it goes. Checked again 150 ms
    // later: going from a tile up to Stream / the trophies passes through "nothing focused" for a moment (this Column
    // has no focus node of its own), which stopped the song
    Column(Modifier.onFocusChanged { cloudHasFocus = it.hasFocus
        if (!it.hasFocus) cloudMusicScope.launch {
            kotlinx.coroutines.delay(150)
            if (!cloudHasFocus) com.metallic.chiaki.cloudpadui.data.MenuMusic.leave(cloudCtx, "cloud")
        } }, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(Modifier.widthIn(max = 560.dp)) {
            // The game whose backdrop is on screen: the logo / title, tags and description are its, switching on the
            // frame its art starts sliding in (they were ahead: the next game's logo over the last one's art). A game
            // with no art at all (its backdrop never changes) shows at once. The Stream button stays on [cur].
            val heroShown = shownConcept()
            val synced = remember { object { var art: GameArt? = null; var sel = -1 } }
            art?.let { a -> if (a.conceptId == heroShown) { synced.art = a; synced.sel = artSel } }
            val noArt = conceptId == null && !resolvingConcept
            val shownArt = if (noArt) null else synced.art
            val shown = if (noArt || synced.sel < 0) cur else cloudGames.getOrNull(synced.sel) ?: cur
            val textConcept = shownArt?.conceptId ?: conceptId
            val logo = shownArt?.logoUrl(520)
            // What the slot shows: the logo; the title, only once the art confirms no logo exists (no title flash
            // before the image); or nothing yet while the first art resolves (the logo's space kept).
            val logoSlot = when {
                logo != null -> HeroLogoSlot("logo:${shownArt?.conceptId}", logo, null)
                shownArt != null || noArt -> HeroLogoSlot("title:${shown.productId}", null,
                    if (shown.productId in versions) versionlessName(shown.name) else shown.name)
                else -> HeroLogoSlot("", null, null)
            }
            // One crossfade over the whole slot, like the backdrop: scrolling on fades the old logo out (it used to
            // vanish in one frame) and the next one in, and a logo fades in only once its image is decoded - on a first
            // visit the backdrop (the catalog's picture) is already there while the logo still downloads.
            // A fixed 120 dp slot, everything sitting on its bottom edge (on the tags row): the crossfade's box took the
            // tallest of what it was fading between, so mid-fade the logo jumped up or down and the row under it moved.
            Crossfade(targetState = logoSlot, animationSpec = tween(350, easing = FastOutSlowInEasing), label = "heroLogo",
                modifier = Modifier.height(120.dp).widthIn(max = 420.dp)) { slot ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                    when {
                        slot.url != null -> {
                            var decoded by remember(slot.key) { mutableStateOf(false) }
                            val logoAlpha by animateFloatAsState(if (decoded) 1f else 0f, tween(350, easing = FastOutSlowInEasing),
                                label = "heroLogoIn")
                            AsyncImage(model = heroLogoRequest(context, slot.url, slot.key.removePrefix("logo:")),
                                contentDescription = shown.name, contentScale = ContentScale.Fit, onSuccess = { decoded = true },
                                alignment = Alignment.BottomStart,
                                modifier = Modifier.heightIn(max = 120.dp).widthIn(max = 420.dp).graphicsLayer { alpha = logoAlpha })
                        }
                        slot.title != null ->
                            Text(slot.title, fontSize = 40.sp, fontWeight = FontWeight.W800, lineHeight = 42.sp, color = Color.White, maxLines = 2)
                    }
                }
            }
            // more than the 12 dp between the tags and the description, so the logo stands apart
            Spacer(Modifier.height(18.dp))
            // a game on both consoles: the version played last first. Its play time is that version's (PSN's newest
            // entry), so the tag's left half and the trophy count are too
            val shownVersions = playedFirst(versions[shown.productId] ?: listOf(shown))
            Row(Modifier.height(24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // the library tiles' tag, then your play time and trophies (no streaming icons: it's the Cloud tab)
                // no spacedBy: each play tag carries its own 7 dp gap, so the gap closes with the tag as it goes
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnimatedPlatformTag(shownVersions.map { it.platform.uppercase() })
                    AnimatedPlusTag(licenseOf(shownVersions) == com.metallic.chiaki.cloudplay.model.GameLicense.PLUS)
                    HeroPlayTags(shownVersions.first().name, shownVersions.first().platform)
                }
                if (shown.plusLocked) PlusLockedTag()
                val shownMeta = if (shown === cur) scrapedMeta else scrapedIndex.find(shown.conceptId, shown.productId, shown.name)
                val genre = shown.genres.ifEmpty { shownMeta?.genres.orEmpty() }.take(2)
                    .joinToString(" · ") { genreLabel(it) }
                // near white (was the grey Text2): unreadable over some games' art
                if (genre.isNotBlank()) Text(genre, style = MaterialTheme.typography.titleMedium, color = Color(0xFFE8EAED))
            }
            // store description, fetched after focus settles; the PS5's short line; a fixed 2-line slot so nothing jumps
            var desc by remember { mutableStateOf<Pair<Long, String>?>(null) }
            LaunchedEffect(conceptId) {
                if (conceptId == null) return@LaunchedEffect
                CloudScrape.peekDescription(conceptId)?.let { desc = conceptId to it; return@LaunchedEffect }
                kotlinx.coroutines.delay(120)   // skip games you only pass over
                val d = runCatching { CloudScrape.fetchDescription(context, conceptId) }.getOrDefault("")
                desc = conceptId to d
            }
            // Hero art of the neighbours, so the next game's logo and backdrop are already decoded in memory when
            // focus lands on it (they used to appear a beat late: art manifest + full-HD download + decode only
            // started once focus settled). Same request keys/sizes as ScrapedHero and the logo above.
            LaunchedEffect(settled) {
                kotlinx.coroutines.delay(250)
                listOf(settled + 1, settled - 1, settled + 2).forEach { n ->
                    val cid = cloudGames.getOrNull(n)?.conceptId?.toLongOrNull() ?: return@forEach
                    val a = runCatching { CloudScrape.fetchArt(context, cid) }.getOrNull() ?: return@forEach
                    (a.coverUrl(1920, 1080) ?: a.bg(1920, 1080))?.let { bg ->
                        artImageLoader.enqueue(stableImageRequest(context, bg, "cloud:${a.conceptId}:hero-bg", 1920, 1080))
                    }
                    a.logoUrl(520)?.let { logo ->
                        artImageLoader.enqueue(heroLogoRequest(context, logo, "${a.conceptId}"))
                    }
                }
            }
            // warm the neighbours (and the launch layers of this game) once focus settles
            LaunchedEffect(settled) {
                kotlinx.coroutines.delay(700)
                (listOf(settled + 1, settled - 1, settled + 2)).mapNotNull { cloudGames.getOrNull(it)?.conceptId?.toLongOrNull() }
                    .forEach { runCatching { CloudScrape.fetchDescription(context, it) } }
            }
            LaunchedEffect(conceptId) {
                if (conceptId == null) return@LaunchedEffect
                kotlinx.coroutines.delay(700)
                runCatching {
                    preloadLaunchAssets(context, LaunchTarget(
                        title = cur.name, mode = "cloud", kind = "cloud", artKey = null, hue = 0xFF2A6BFF,
                        meta = "", steps = emptyList(), conceptId = conceptId
                    ))
                }
            }
            val shownDesc = (desc?.takeIf { it.first == textConcept }?.second ?: textConcept?.let { CloudScrape.peekDescription(it) }).orEmpty()
            val descA by animateFloatAsState(if (shownDesc.isNotEmpty()) 1f else 0f, tween(260), label = "descA")
            Spacer(Modifier.height(12.dp))
            // a short description (one line, or two) a little larger than the body size; the long texts (games without a
            // short one) at the body size. 20 sp was far too big, 14 sp too small for a single line
            val descBody = MaterialTheme.typography.bodyMedium
            val descMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
            val descDensity = androidx.compose.ui.platform.LocalDensity.current
            val (descStyle, descMaxW, descOneLine) = remember(shownDesc, descBody, descDensity) {
                fun fits(st: androidx.compose.ui.text.TextStyle, w: androidx.compose.ui.unit.Dp, lines: Int) = !descMeasurer.measure(
                    shownDesc, st, maxLines = lines,
                    constraints = androidx.compose.ui.unit.Constraints(maxWidth = with(descDensity) { w.roundToPx() })
                ).hasVisualOverflow
                val short = descBody.copy(fontSize = 16.sp, lineHeight = 23.sp)
                when {
                    fits(short, 480.dp, 1) -> Triple(short, 480.dp, true)
                    fits(short, 400.dp, 2) -> Triple(short, 400.dp, false)
                    else -> Triple(descBody.copy(lineHeight = 22.sp), 400.dp, false)
                }
            }
            // one line's letters sit in the middle of the empty space between the tags and the button you see: 12 dp over this
            // slot and 20 under it, so 4 dp below its middle, less the 3 dp the letters sit low in their line (measured)
            Box(Modifier.widthIn(max = descMaxW).height(46.dp).offset(y = if (descOneLine) 1.dp else 0.dp), contentAlignment = Alignment.CenterStart) {
                // cut text fades out at the end of its last line (instead of "…"); text that fits is left alone
                var descLayout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                Text(
                    // near white (was the grey Text2): unreadable over some games' art
                    shownDesc, style = descStyle, color = Color(0xFFE2E4E8), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Clip,
                    onTextLayout = { descLayout = it },
                    modifier = Modifier
                        .graphicsLayer { alpha = descA; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val l = descLayout ?: return@drawWithContent
                            if (!l.hasVisualOverflow || l.lineCount == 0) return@drawWithContent
                            val last = l.lineCount - 1
                            val top = l.getLineTop(last); val bottom = l.getLineBottom(last)
                            val end = l.getLineRight(last); val fade = 80.dp.toPx()
                            drawRect(
                                Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = end - fade, endX = end),
                                topLeft = androidx.compose.ui.geometry.Offset(0f, top),
                                size = androidx.compose.ui.geometry.Size(size.width, bottom - top),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn
                            )
                        }
                )
            }
            Spacer(Modifier.height(14.dp))
            val premium = com.metallic.chiaki.cloudpadui.data.PremiumAccess.access
            // Stream, and beside it on the right a round trophy button: this game's trophies. Each keeps 5 dp around it
            // for its focus ring, so 2 dp here is a 12 dp gap you see (12 dp read as 22, the button sat far out)
            // a fixed height: the trophy button comes and goes, and at the TV's 1.5 px per dp its 48 dp + 5 dp round it came
            // out a pixel taller than the Stream button, moving everything above
            Row(Modifier.height(60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            HeroCta(
                when {
                    cur.plusLocked -> "PS Plus Required"
                    premium == com.metallic.chiaki.cloudplay.api.PsPlusPremium.Access.UPGRADE -> "Upgrade to Premium"
                    premium == com.metallic.chiaki.cloudplay.api.PsPlusPremium.Access.NONE -> "PS Plus Premium Required"
                    else -> "Stream"
                },
                // the cloud lock in front of anything that needs a subscription first
                iconRes = if (cur.plusLocked || com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked) Ic.cloudLock else null,
                primary = !cur.plusLocked && !com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked, minWidth = 240.dp,
                // Down returns to the tile whose game this is
                // as tall as the trophy button (48 dp and the 5 dp round it)
                modifier = Modifier.heightIn(min = 58.dp).focusRequester(streamReq)
                    .focusProperties { down = if (idx in composedTiles) tReq(idx) else FocusRequester.Default }
                    .onFocusChanged { if (it.isFocused) { hf.onTop = false; hf.cloudZone = "hero" } },
                onClick = { onLaunch(cur) }
            )
            HeroTrophyBtn(playedFirst(versions[cur.productId] ?: listOf(cur)), conceptId,
                modifier = Modifier.focusProperties { down = if (idx in composedTiles) tReq(idx) else FocusRequester.Default }
                    .onFocusChanged { if (it.isFocused) { hf.onTop = false; hf.cloudZone = "hero" } })
            }
        }
        val sub = remember(allGames) { cloudCountText(allGames) }
        SectionLabel("Your games", sub) { ViewAll(onOpenLibrary) }
        // fading edges: the partly cut-off last tile dissolves into the backdrop; the left edge fades in once scrolled
        val leftFadeOn by remember { derivedStateOf { cloudRowState.firstVisibleItemIndex > 0 || cloudRowState.firstVisibleItemScrollOffset > 0 } }
        val leftFade by animateFloatAsState(if (leftFadeOn) 1f else 0f, tween(220), label = "leftFade")
        // nothing left to scroll to (the All games tile is the last item) -> no right fade over it
        val rightFade by animateFloatAsState(if (cloudRowState.canScrollForward) 1f else 0f, tween(220), label = "rightFade")
        PsListScope(cloudRowState) { psMod -> TvLazyRow(state = cloudRowState, modifier = psMod.fadingEdges(left = leftFade, right = rightFade), horizontalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)) {
            val rowGames = cloudGames.take(60)
            val rowKeys = uniqueKeys(rowGames) { it.conceptId.ifBlank { it.productId }.ifBlank { it.name } }
            itemsIndexed(rowGames, key = { i, _ -> rowKeys[i] }, contentType = { _, _ -> "tile" }) { i, game ->
                Staged(if (i == startSel) 0 else 1 + kotlin.math.abs(i - startSel), TILE_SLOT, TILE_SLOT) {
                DisposableEffect(i) { composedTiles += i; onDispose { composedTiles -= i } }
                val tileCtx = LocalContext.current
                FocusTile(
                    // Up from any tile goes to Stream (by geometry it used to land on "View all")
                    modifier = Modifier.focusRequester(tReq(i)).focusProperties { up = streamReq },
                    artKey = null, hue = 0xFF17233A, label = game.name,
                    platform = null,   // the backdrop and details panel already name the platform
                    onFocus = { idx = i; hf.onTop = false; hf.cloudZone = "row"
                        // its menu music (PS5 games in the music index), at half volume
                        com.metallic.chiaki.cloudpadui.data.MenuMusic.focus(tileCtx,
                            com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(game.productId)
                                ?: com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(game.storeProductId), game.name, "cloud",
                            ps4TitleId(versions[game.productId] ?: listOf(game))) },
                    onClick = { onLaunch(game) },
                    actions = listOf("Remove from list" to {
                        // once its menu has faded (it goes with the tile)
                        removeScope.launch { kotlinx.coroutines.delay(200); removedAt = i; onRemove(game) }
                        Unit
                    }),
                    imageUrl = game.imageUrl,
                    cacheKey = "cloud:${game.conceptId.ifBlank { game.productId }}:square",
                    locked = game.plusLocked,
                    iconTitleId = com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(game.productId)
                        ?: com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(game.storeProductId)
                )
                }
            }
            item(key = "all-games", contentType = "all") { AllGamesTile(allGames.size, onOpenLibrary) }
        } }
    }

    // restore focus where it was (first show, back from sidebar/library/launch, tab switch)
    LaunchedEffect(hf.restoreTick) {
        // back from a game launched here: the first tile, where the game just played goes. It stayed on the tile it was
        // launched from when the order hadn't changed, or when this restore ran as the new order was coming in.
        if (hf.cloudToFirst) {
            hf.cloudToFirst = false
            idx = 0; settled = 0; onSelect(0)
            runCatching { cloudRowState.scrollToItem(0) }
        }
        restoreLoop(hf, { cloudHasFocus }) {
        when {
            hf.onTop -> runCatching { hf.top.requestFocus() }
            hf.cloudZone == "row" -> focusRowItem(cloudRowState, idx, tReq(idx))
            else -> runCatching { streamReq.requestFocus() }
        }
    } }
}

/** original static featured + grid, shown while the scrape is still loading */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CloudSectionStatic(onSelect: (Int) -> Unit, onOpenLibrary: () -> Unit, onLaunch: (LaunchTarget) -> Unit) {
    val g = remember { mutableIntStateOf(0) }
    val cur = Catalog.cloud[g.intValue]
    val launchCur = {
        onLaunch(
            LaunchTarget(
                title = cur.name, mode = "cloud", kind = "cloud",
                artKey = launchArt(cur.artKey), hue = cur.bgTop,
                meta = "Cloud streaming",
                steps = listOf("Connecting", "Starting stream")
            )
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(Modifier.widthIn(max = 560.dp)) {
            val logoKey = launchArt(cur.artKey)
            if (logoKey != null) {
                AsyncImage(
                    model = artUri(logoKey, "logo"),
                    contentDescription = cur.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.heightIn(max = 110.dp).widthIn(max = 400.dp)
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        cur.l1.uppercase(), fontSize = 44.sp, fontWeight = FontWeight.W800,
                        letterSpacing = 2.sp, lineHeight = 44.sp, color = Color(cur.rim)
                    )
                    if (cur.l2.isNotBlank()) Text(
                        cur.l2.uppercase(), fontSize = 20.sp, fontWeight = FontWeight.W700,
                        letterSpacing = 6.sp, color = Color.White.copy(alpha = 0.9f)
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ConsoleTag(cur.plat)
                Text(cur.sub, style = MaterialTheme.typography.titleMedium, color = Palette.Text2)
            }
            Spacer(Modifier.height(16.dp))
            HeroCta("Stream", primary = true, onClick = launchCur)
        }
        SectionLabel("Your games", "Streamable from the cloud") { ViewAll(onOpenLibrary) }
        TvLazyRow(modifier = Modifier.fadingEdges(left = 0f), horizontalArrangement = Arrangement.spacedBy(18.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)) {
            itemsIndexed(Catalog.cloud) { i, t ->
                CloudTile(
                    t,
                    onFocus = { g.intValue = i; onSelect(i) },
                    onClick = {
                        onLaunch(
                            LaunchTarget(
                                title = t.name, mode = "cloud", kind = "cloud",
                                artKey = launchArt(t.artKey), hue = t.bgTop,
                                meta = "Cloud streaming",
                                steps = listOf("Connecting", "Starting stream")
                            )
                        )
                    }
                )
            }
            item { AllGamesTile(Catalog.cloud.size, onOpenLibrary) }
        }
    }
}

/** Debug "Preview: PS4 background": frame rate and memory every 30 s, to see whether the page gets slower while it stays open. */
@Composable
private fun BackdropMemoryLog() {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val started = android.os.SystemClock.uptimeMillis()
        var windowStart = 0L
        var frames = 0
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            if (windowStart == 0L) windowStart = now
            frames++
            if (now - windowStart < 30_000_000_000L) continue
            val fps = frames * 1e9f / (now - windowStart)
            windowStart = now
            frames = 0
            val line = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
                "pss=${mi.totalPss / 1024} MB graphics=${(mi.getMemoryStat("summary.graphics")?.toIntOrNull() ?: 0) / 1024} MB " +
                    "native=${(mi.getMemoryStat("summary.native-heap")?.toIntOrNull() ?: 0) / 1024} MB"
            }
            android.util.Log.w("Ps4Backdrop", "${(android.os.SystemClock.uptimeMillis() - started) / 1000} s: %.1f fps $line".format(fps))
        }
    }
}

/** How strong the status wash is behind the New Gen Wave (Home), against Remote Play's (1). */
private const val HOME_WAVE_WASH = 0.05f
/** Debug "Preview: Home background at 20%" */
private const val HOME_WAVE_WASH_DARK = 0.2f

@Composable
internal fun RpBackdrop(ambArgb: Long, consoleIdx: Int, isPs4: Boolean, homeBackground: Int? = null, veilMerged: () -> Boolean = { false }) {
    // the Home tab's own choice (Settings > Home): 0 New Gen Wave, 1 Classic Wave, 2 PS5 Light; null = Remote Play's
    // (the light for a PS5, the ribbon for a PS4)
    val strands = homeBackground == 0
    val noShine = if (homeBackground != null) homeBackground != 2 else isPs4
    if (com.metallic.chiaki.cloudpadui.data.DebugFlags.previewPs4Backdrop) BackdropMemoryLog()
    // slow eased colour crossfade between console states (wash + light + ribbon all follow this)
    val amb by androidx.compose.animation.animateColorAsState(Color(ambArgb), tween(900, easing = FastOutSlowInEasing), label = "amb")
    // the XMB-style status wash under it is drawn by Home, into its cached page layer (one GPU pass less a frame).
    // Behind the New Gen Wave it's at 5% (Debug: 20%): the strands add light, and a bright wash took their contrast
    // PS5 consoles: the PS5 welcome-screen light shine from the top-left. PS4: the XMB ribbon of light.
    // They cross-fade when focus moves between the two kinds. Sparkle particles ride on top for both:
    // moving between consoles turns their flow; controller tilt raises/lowers band + light.
    // read only inside the effects' frame loops (lambda), never here: ~50 Hz sensor updates recomposed the whole backdrop
    val tilt = rememberControllerTilt()
    // one quick, smooth fade (no double easing) so the light clears promptly on the PS4 page
    // light, soft ribbon and strand wave each fade on their own: switching Home <-> Remote Play cross-fades them
    // (the strands used to vanish in one frame while the ribbon popped in and out: it looked like a stutter)
    val shineA by animateFloatAsState(if (noShine) 0f else 1f, tween(420, easing = FastOutSlowInEasing), label = "shine")
    val strandA by animateFloatAsState(if (strands) 1f else 0f, tween(420, easing = FastOutSlowInEasing), label = "strands")
    val sheetA by animateFloatAsState(if (!strands && noShine) 1f else 0f, tween(420, easing = FastOutSlowInEasing), label = "sheet")
    // the Home tab keeps its background still: one flow, one lean, no controller tilt
    val home = homeBackground != null
    val idx = if (home) 0 else consoleIdx
    LightShine(
        tint = androidx.compose.ui.graphics.lerp(amb, Color(0xFFFFF1E0), 0.50f),   // half-way to white: tinted by status, not stark white
        amount = 0.30f * shineA,
        srcX = 0.16f + 0.03f * (idx % 3),
        lift = { if (home) 0f else tilt.value }
    )
    ParticleField(
        flowX = if (idx % 2 == 0) 1f else -1f,
        slant = floatArrayOf(0.18f, -0.14f, 0.24f, -0.2f)[idx % 4],
        lift = { if (home) 0f else tilt.value },
        ribbonColor = amb,
        ribbonAlpha = sheetA,
        strandAlpha = strandA
    )
    // veil: dark at the bottom fading up (mockup .hero .veil); drawn by Home, with its shadow and top fade, when merged
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - ReleaseCard.bgK }.drawBehind { if (!veilMerged()) drawRect(BACKDROP_VEIL) })
}

private val BACKDROP_VEIL = Brush.verticalGradient(0f to Color(0x00121314), 0.42f to Color(0x59121314), 1f to Color(0xF0121314))
private val BOTTOM_SHADOW = Brush.verticalGradient(0f to Color(0x0008090C), 0.45f to Color(0x8C08090C), 1f to Color(0xE608090C))
private val TOP_FADE = Brush.verticalGradient(listOf(Color(0xD9121314), Color(0x00121314)))
private val BOTTOM_SHADOW_H = 340.dp
private val TOP_FADE_H = 120.dp

/**
 * [BACKDROP_VEIL] over the whole height [h], then [BOTTOM_SHADOW] over the bottom [shadowH] px, then [TOP_FADE] over the top
 * [fadeH] px, as one gradient: each is "x -> x (1 - a) + c a" for its own alpha a(y), so all three together are one such
 * blend, with alpha 1 - the product of (1 - a) and colour their combined premultiplied sum. Sampled every ~1/96 of the
 * height plus each gradient's own stops; between samples it is off by well under one 8-bit level.
 */
private fun mergedVeilBrush(h: Float, shadowH: Float, fadeH: Float): Brush {
    if (h <= 0f) return androidx.compose.ui.graphics.SolidColor(Color.Transparent)
    val sTop = h - shadowH
    val ys = sortedSetOf(0f, h, 0.42f * h)
    for (i in 1 until 96) ys += h * i / 96f
    if (fadeH in 0f..h) ys += fadeH
    if (sTop in 0f..h) { ys += sTop; (sTop + 0.45f * shadowH).takeIf { it in 0f..h }?.let { ys += it } }
    fun lin(y: Float, y0: Float, y1: Float, a0: Float, a1: Float) = a0 + (a1 - a0) * ((y - y0) / (y1 - y0)).coerceIn(0f, 1f)
    val veil = Color(0xFF121314); val shadow = Color(0xFF08090C)
    val stops = ys.map { y ->
        val av = if (y <= 0.42f * h) lin(y, 0f, 0.42f * h, 0f, 0x59 / 255f) else lin(y, 0.42f * h, h, 0x59 / 255f, 0xF0 / 255f)
        val sy = y - sTop
        val aS = when { sy <= 0f -> 0f; sy <= 0.45f * shadowH -> lin(sy, 0f, 0.45f * shadowH, 0f, 0x8C / 255f)
            else -> lin(sy, 0.45f * shadowH, shadowH, 0x8C / 255f, 0xE6 / 255f) }
        val at = if (fadeH > 0f && y < fadeH) lin(y, 0f, fadeH, 0xD9 / 255f, 0f) else 0f
        val m = (1f - av) * (1f - aS) * (1f - at)
        fun ch(cv: Float, cs: Float) = ((cv * av) * (1f - aS) + cs * aS) * (1f - at) + cv * at
        val kr = ch(veil.red, shadow.red); val kg = ch(veil.green, shadow.green); val kb = ch(veil.blue, shadow.blue)
        val a = 1f - m
        (y / h) to if (a <= 1e-6f) Color(veil.red, veil.green, veil.blue, 0f)
            else Color((kr / a).coerceIn(0f, 1f), (kg / a).coerceIn(0f, 1f), (kb / a).coerceIn(0f, 1f), a.coerceIn(0f, 1f))
    }
    return Brush.verticalGradient(*stops.toTypedArray(), startY = 0f, endY = h)
}

/** backdrop for a scraped cloud game: real background art + character cutout + veils (mockup layering) */
/** [ScrapedHero] with the PS5's art ripple between games: the picture changes under the same drift and veils */
@Composable
private fun RippleHero(art: GameArt, onShown: () -> Unit = {}, direction: () -> Int) {
    val (pxState, pyState) = rememberHeroDrift()
    val px by pxState
    val py by pyState
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize()) {
        val bg = art.coverUrl(1920, 1080) ?: art.bg(1920, 1080)
        if (bg == null) Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(Color(0xFF17233A), Palette.Page))))
        // the same request (and memory cache key) Home's warm-up decoded, so the picture is there at once
        RippleArt(
            url = bg,
            request = { u -> stableImageRequest(ctx, u, "cloud:${art.conceptId}:hero-bg", 1920, 1080) },
            modifier = Modifier.fillMaxSize(),
            firstAtOnce = true, fadeMs = 650, direction = direction,
            place = { m, w, h -> m.postScale(1.06f, 1.06f, w / 2f, h / 2f); m.postTranslate(pxState.value * -10f, pyState.value * -6f) },
            veil = ::heroVeil, onShown = onShown
        )
    }
}

/** The Cloud picture's veils, dark from the left (for the text) and dark from the bottom over it, as one shader. */
private fun heroVeil(w: Float, h: Float): android.graphics.Shader = android.graphics.ComposeShader(
    androidx.compose.ui.graphics.LinearGradientShader(Offset.Zero, Offset(w, 0f),
        listOf(Color(0xD90A0E18), Color(0x2E0A0E18), Color(0x000A0E18), Color(0x000A0E18)), listOf(0f, 0.44f, 0.7f, 1f)),
    androidx.compose.ui.graphics.LinearGradientShader(Offset.Zero, Offset(0f, h),
        listOf(Color(0x000A0E18), Color(0x000A0E18), Color(0xC20A0E18)), listOf(0f, 0.52f, 1f)),
    android.graphics.PorterDuff.Mode.SRC_OVER)

/**
 * The background behind the tabs: the wave side (content(false)) and, over it, the Cloud side (content(true)), fading in
 * and out over 400 ms. Once Cloud's picture is there ([heroUp]) the wave stays whole underneath and only the picture
 * fades, as one draw: no screen-sized copy of either side, which a cross-fade needs every frame (~6 of them on the TV).
 */
@Composable
private fun BackdropSwitch(cloud: Boolean, k: State<Float>, heroUp: () -> Boolean, modifier: Modifier, content: @Composable (Boolean) -> Unit) {
    val waveLeft by remember { derivedStateOf { k.value < 1f } }
    val heroLeft by remember { derivedStateOf { k.value > 0f } }
    Box(modifier) {
        if (!cloud || waveLeft) key("wave") {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (heroUp()) 1f else 1f - k.value }) { content(false) }
        }
        if (cloud || heroLeft) key("hero") {
            Box(Modifier.fillMaxSize().graphicsLayer {
                alpha = k.value
                compositingStrategy = if (heroUp()) androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
                    else androidx.compose.ui.graphics.CompositingStrategy.Auto
            }) { content(true) }
        }
    }
}

/** Home's page: its colour, the always-on ambient glows ([ambK]) and the status wash ([washK]); [glowK], [deepK]: the
 *  Debug background tints. */
internal fun Modifier.homePage(washAmb: Color, washK: Float, ambK: Float, glowK: Float, deepK: Float): Modifier = this
    .background(Color(0xFF0F1010))
    .drawBehind {
        // always-on ambient (mockup .bg): blue glow top-left + purple glow bottom-right
        if (ambK > 0.001f) drawRect(Brush.radialGradient(
            listOf(Color(0x332674D1).copy(alpha = (0.2f * ambK).coerceAtMost(1f)), Color(0x00000000)),
            center = Offset(size.width * 0.28f, size.height * 0.22f),
            radius = size.maxDimension * 0.55f
        ))
        if (ambK > 0.001f) drawRect(Brush.radialGradient(
            listOf(Color(0x1F463CA0).copy(alpha = (0.12f * ambK).coerceAtMost(1f)), Color(0x00000000)),
            center = Offset(size.width * 0.78f, size.height * 0.80f),
            radius = size.maxDimension * 0.5f
        ))
        if (washK > 0.001f) drawRect(Brush.verticalGradient(
            0f to washAmb.copy(alpha = 0.06f * washK), 0.45f to washAmb.copy(alpha = 0.26f * washK), 1f to washAmb.copy(alpha = 0.12f * washK)
        ))
        // strand glow: the strands' own blue, a wide soft ellipse around the wave (drawn as a circle, squashed)
        if (glowK > 0.001f) withTransform({ scale(1f, 0.42f, Offset(size.width * 0.5f, size.height * 0.36f)) }) {
            drawRect(Brush.radialGradient(
                0f to Color(0xFF3A63F0).copy(alpha = (0.30f * glowK).coerceAtMost(1f)),
                0.45f to Color(0xFF2347C8).copy(alpha = (0.14f * glowK).coerceAtMost(1f)),
                1f to Color.Transparent,
                center = Offset(size.width * 0.5f, size.height * 0.36f), radius = size.width * 0.62f),
                topLeft = Offset(0f, -size.height), size = androidx.compose.ui.geometry.Size(size.width, size.height * 3f))
        }
        // deep strand blue: a darker band where the strands run, fading out above and below
        if (deepK > 0.001f) drawRect(Brush.verticalGradient(
            0f to Color.Transparent,
            0.18f to Color(0xFF0C1C55).copy(alpha = (0.22f * deepK).coerceAtMost(1f)),
            0.36f to Color(0xFF13298A).copy(alpha = (0.42f * deepK).coerceAtMost(1f)),
            0.58f to Color(0xFF0C1C55).copy(alpha = (0.20f * deepK).coerceAtMost(1f)),
            0.85f to Color.Transparent
        ))
    }

/** A game tile's whole slot: 130 dp and the 5 dp round it for the selector. */
private val TILE_SLOT = 140.dp

@Composable
private fun ScrapedHero(art: GameArt) {
    // same drift as before (7 s / 9 s linear back-and-forth)
    val (pxState, pyState) = rememberHeroDrift()
    val px by pxState
    val py by pyState
    Box(Modifier.fillMaxSize()) {
        // Cloud tab uses the GAMEHUB_COVER_ART (the full, finished key art) — NO separate character overlay.
        val bg = art.coverUrl(1920, 1080) ?: art.bg(1920, 1080)
        if (bg != null) {
            AsyncImage(
                model = stableImageRequest(LocalContext.current, bg, "cloud:${art.conceptId}:hero-bg", 1920, 1080),
                contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = 1.06f; scaleY = 1.06f; translationX = px * -10f; translationY = py * -6f
                }
            )
        } else {
            Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(Color(0xFF17233A), Palette.Page))))
        }
        // veils: dark from the left (for text) + dark from the bottom; one cached layer (one pass instead of two)
        Box(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }) {
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xD90A0E18), 0.44f to Color(0x2E0A0E18), 0.7f to Color(0x000A0E18))))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x000A0E18), 0.52f to Color(0x000A0E18), 1f to Color(0xC20A0E18))))
        }
    }
}

@Composable
private fun CloudHero(cur: CloudTitle) {
    // same drift as before (7 s / 9 s linear back-and-forth)
    val (pxState, pyState) = rememberHeroDrift()
    val px by pxState
    val py by pyState
    Box(Modifier.fillMaxSize()) {
        if (cur.artKey != null) {
            AsyncImage(
                model = artUri(cur.artKey, "cover"),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = 1.05f; scaleY = 1.05f; translationX = px * -8f; translationY = py * -5f
                }
            )
        } else {
            Box(Modifier.fillMaxSize().graphicsLayer { translationX = px * -8f; translationY = py * -5f }
                .background(Brush.radialGradient(listOf(Color(cur.bgTop), Color(0xFF101828), Palette.Page))))
            // subject glow (rim) anchored to the right
            Box(Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.52f).fillMaxHeight(0.82f)
                .graphicsLayer { translationX = px * -30f; translationY = py * -14f }
                .background(Brush.radialGradient(listOf(Color(cur.rim).copy(alpha = 0.34f), Color(0x00000000)))))
        }
        // veil: dark from the left + dark from the bottom
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
            0f to Color(0xF0121314), 0.4f to Color(0x80121314), 0.68f to Color(0x00121314))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to Color(0x00121314), 0.42f to Color(0x99121314), 1f to Color(0xFF121314))))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ViewAll(onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // room for the selector that takes no space: the title row and the games under it stay where they were
    Box(Modifier.layout { measurable, constraints ->
        val room = 4.dp.roundToPx()
        val placeable = measurable.measure(constraints)
        layout(placeable.width - 2 * room, placeable.height - 2 * room) { placeable.place(-room, -room) }
    }, contentAlignment = Alignment.Center) {
    Surface(
        onClick = onClick,
        modifier = Modifier.padding(4.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = fadeSurfaceColors(focused,
            containerColor = Color(0x00000000), focusedContainerColor = Color(0x22FFFFFF),
            contentColor = Palette.Text, focusedContentColor = Palette.Text
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("View all", style = MaterialTheme.typography.labelMedium)
            Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp), tint = Palette.Text)
        }
    }
    PsFocusRing(focused, 40.dp, inset = 4.dp)
    }
}

/** The hero's platform tag: changing games (or the version played last turning up) fades the new one in over the old and
 *  glides its width, with the timing of the tags after it. The same platforms: it stays as it is. */
@Composable
private fun AnimatedPlatformTag(platforms: List<String>) {
    AnimatedContent(
        targetState = platforms,
        transitionSpec = {
            // the old one goes only once the new one mostly covers it, so the tag never turns see-through
            (fadeIn(tween(220)) togetherWith fadeOut(tween(120, delayMillis = 140)))
                .using(SizeTransform(clip = false) { _, _ -> tween(240, easing = FastOutSlowInEasing) })
        },
        contentAlignment = Alignment.CenterStart,
        label = "platformTag"
    ) { SplitPlatformTag(it) }
}

/** A game's versions, the one you played last first (as PSN's game list has it, where its play time comes from too); as they
 *  are if you played neither. */
@Composable
internal fun playedFirst(versions: List<PlayableCloudGame>): List<PlayableCloudGame> {
    if (versions.size < 2) return versions
    val ctx = LocalContext.current
    val game = versions.first()
    var last by remember(game.productId) { mutableStateOf(com.metallic.chiaki.cloudpadui.data.GameBackdrops.peekPlatform(game.name)) }
    LaunchedEffect(game.productId) {
        runCatching { com.metallic.chiaki.cloudpadui.data.GameBackdrops.playedPlatform(ctx, game.name) }.getOrNull()?.let { last = it }
    }
    return remember(versions, last) { versions.sortedByDescending { it.platform.equals(last, ignoreCase = true) } }
}

/**
 * The Cloud hero's own tags after the platform tag: your play time (clock, from PSN's game list) and your trophies
 * (cup, earned / total, the same match as the trophy button). Black, the platform tag's height; left out for a game
 * you haven't played or that has no trophy list. Changing games, a tag only one of them has fades out or in, its width
 * (and the 7 dp gap before it) closing or opening so the genre after it glides instead of jumping; a tag both have
 * stays and its number rolls in from above, as on Home.
 */
@Composable
private fun HeroPlayTags(name: String, platform: String) {
    val ctx = LocalContext.current
    val prefs = remember { com.metallic.chiaki.common.Preferences(ctx) }
    // the last game's value stays while the next one is looked up (normally cached: a few ms), so a tag both games
    // have only changes its text; a slow lookup (network) clears it after 200 ms rather than show the wrong game's
    val minutes by produceState<Long?>(null, name) {
        val stale = launch { delay(200); value = null }
        val m = runCatching { com.metallic.chiaki.cloudpadui.data.GameBackdrops.playMinutes(ctx, name) }.getOrNull()?.takeIf { it > 0 }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()   // scrolled on: stop, the next game's lookup owns the tag
        stale.cancel()
        value = m
    }
    val trophies by produceState<com.metallic.chiaki.trophy.model.TrophyTitleSummary?>(null, name, platform) {
        val stale = launch { delay(200); value = null }
        val titles = runCatching { com.metallic.chiaki.trophy.TrophyRepository(prefs).fetchMyTrophyTitles() }.getOrNull()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        stale.cancel()
        value = titles?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { com.metallic.chiaki.trophy.TrophyMatcher.findBestMatch(name, platform, it) } }
    }
    AnimatedTag(Ic.clock, minutes?.let { m -> if (m < 60) "$m min" else "${m / 60} h" })
    AnimatedTag(Ic.trophy, trophies?.takeIf { it.definedTrophies.total > 0 }
        ?.let { t -> "${t.earnedTrophies.total}/${t.definedTrophies.total}" })
}

/** The PS Plus tag's slot after the platform tag, coming and going as the play tags do ([AnimatedTag]). */
@Composable
private fun AnimatedPlusTag(show: Boolean) {
    AnimatedContent(
        targetState = show,
        transitionSpec = {
            (fadeIn(tween(220, delayMillis = 120)) togetherWith fadeOut(tween(140)))
                .using(SizeTransform(clip = false) { _, _ -> tween(240, delayMillis = 100, easing = FastOutSlowInEasing) })
        },
        contentAlignment = Alignment.CenterStart,
        label = "plusTag"
    ) { if (it) Box(Modifier.padding(start = 7.dp)) { PlusTag() } }
}

/** One play tag's slot: [text] null = no tag (no width, no gap). A tag coming or going fades, its width following a
 *  beat later; a tag both games have stays and only its number rolls (Home's [RollingText]). */
@Composable
private fun AnimatedTag(iconRes: Int, text: String?) {
    AnimatedContent(
        targetState = text,
        contentKey = { it != null },
        transitionSpec = {
            (fadeIn(tween(220, delayMillis = 120)) togetherWith fadeOut(tween(140)))
                .using(SizeTransform(clip = false) { _, _ -> tween(240, delayMillis = 100, easing = FastOutSlowInEasing) })
        },
        contentAlignment = Alignment.CenterStart,
        label = "playTag"
    ) { t ->
        if (t != null) Box(Modifier.padding(start = 7.dp)) { PlayTag(iconRes, t) }
    }
}

/** A black tag (icon and short text) the platform tag's height. */
@Composable
private fun PlayTag(iconRes: Int, text: String) {
    // a faint outline: black on dark art, the tag's edges vanished and the 7 dp gaps between the black tags looked wider
    // than the one next to the light platform tag
    Row(Modifier.height(24.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF0B0B0D))
        .border(1.dp, Color(0x2EFFFFFF), RoundedCornerShape(6.dp))
        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(painterResource(iconRes), null, Modifier.size(15.dp), tint = Color.White)
        RollingText(text, LocalTextStyle.current.merge(androidx.compose.ui.text.TextStyle(fontSize = 11.sp)),
            color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HeroTrophyBtn(versions: List<PlayableCloudGame>, conceptId: Long?, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val activity = ctx.findActivity()
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    // this game's trophy lists, looked up when the game is shown (your titles come from the trophy cache): none ->
    // the button fades out and can't be selected; null while looking. Its PS5 and PS4 versions usually have one each;
    // one shared by both is listed once
    val prefs = remember { com.metallic.chiaki.common.Preferences(ctx) }
    val lists by produceState<List<Pair<String, com.metallic.chiaki.trophy.model.TrophyTitleSummary>>?>(null, versions.map { it.productId }.toSet()) {
        value = null
        val titles = runCatching { com.metallic.chiaki.trophy.TrophyRepository(prefs).fetchMyTrophyTitles() }.getOrNull()
        value = titles?.let { all ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { versions.mapNotNull { v ->
                com.metallic.chiaki.trophy.TrophyMatcher.findBestMatch(v.name, v.platform, all)?.let { v.platform.uppercase() to it }
            }.distinctBy { it.second.npCommunicationId } }
        }?.takeIf { it.isNotEmpty() }
    }
    val title = lists?.firstOrNull()?.second
    val shownA by animateFloatAsState(if (title != null) 1f else 0f, tween(300, easing = FastOutSlowInEasing), label = "trophyBtn")
    val open = open@{
        val all = lists ?: return@open
        if (opening || activity == null) return@open
        fun show(t: com.metallic.chiaki.trophy.model.TrophyTitleSummary) {
            opening = true
            scope.launch { TrophyGames.openGame(activity, prefs, t); opening = false }
        }
        if (all.size < 2) { show(all.first().second); return@open }
        // a list per version: which one, the version played last first (the same popup as Stream's)
        val order = versions.map { it.platform.uppercase() }
        val (a, b) = all.sortedBy { order.indexOf(it.first) }
        val name = versionlessName(versions.first().name)
        showCloudPadDialog(activity, title = name, message = "Which version's trophies do you want to see?",
            primary = DialogAction(a.first, Ic.trophy) { show(a.second) },
            secondary = DialogAction(b.first, Ic.trophy) { show(b.second) },
            game = DialogGame(name, conceptId))
        Unit
    }
    if (shownA < 0.001f && title == null) return
    // the Stream button's look as a circle: the light see-through fill and outline, white with a black icon once selected
    Box(Modifier.offset(x = (-5).dp), contentAlignment = Alignment.Center) {
        Surface(
            onClick = open,
            modifier = modifier.padding(5.dp).graphicsLayer { alpha = shownA }.focusProperties { canFocus = title != null }
                .tap(open).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused,
                containerColor = Color(0x14FFFFFF), contentColor = Palette.Text,
                focusedContainerColor = Palette.Text, focusedContentColor = Color.Black),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(1.dp, Color(0x8CFFFFFF)), shape = RoundedCornerShape(50)),
                focusedBorder = Border(BorderStroke(1.dp, Color(0x00FFFFFF)), shape = RoundedCornerShape(50))),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(painterResource(Ic.trophy), "Trophies", Modifier.size(22.dp), tint = LocalContentColor.current)
            }
        }
        PsFocusRing(focused, 27.dp, inset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HeroCta(text: String, primary: Boolean, minWidth: Dp = 0.dp, modifier: Modifier = Modifier, iconRes: Int? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // ring sits 5dp OUTSIDE the button like the mockup (K = 5); offset keeps the button aligned with the text
    Box(Modifier.offset(x = (-5).dp), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(5.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            // white only when selected, everywhere (it used to follow "primary", so the main button stayed white
            // while focus was on another one); unselected = the light transparent pill with its outline
            colors = fadeSurfaceColors(focused,
                containerColor = Color(0x14FFFFFF),
                contentColor = Palette.Text,
                focusedContainerColor = Palette.Text,
                focusedContentColor = Color.Black
            ),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(1.dp, Color(0x8CFFFFFF)), shape = RoundedCornerShape(50)),
                focusedBorder = Border(BorderStroke(1.dp, Color(0x00FFFFFF)), shape = RoundedCornerShape(50))
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.widthIn(min = minWidth).padding(horizontal = 24.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // the content colour (white, black once selected) tints the icon like the text
                    if (iconRes != null) Icon(painterResource(iconRes), null, Modifier.size(20.dp))
                    Text(text, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        PsFocusRing(focused, 27.dp, inset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AllGamesTile(count: Int, onClick: () -> Unit) {
    // same footprint as FocusTile (5dp padding + 130dp) so it lines up with the games, and the same PS ring
    var focused by remember { mutableStateOf(false) }
    Box(Modifier.psListItem(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.padding(5.dp).size(130.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            // white with black text once selected, like the tab's other buttons (it only went a shade lighter)
            colors = fadeSurfaceColors(focused,
                containerColor = Color(0x14FFFFFF), focusedContainerColor = Palette.Text,
                contentColor = Palette.Text, focusedContentColor = Color.Black
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
        ) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("All games", style = MaterialTheme.typography.titleMedium)
                Text("$count games", style = MaterialTheme.typography.bodySmall,
                    color = if (focused) Color.Black.copy(alpha = 0.6f) else Palette.Text2)
            }
        }
        PsFocusRing(focused, 13.dp)
    }
}

@Composable
private fun SectionLabel(title: String, sub: String, trailing: (@Composable () -> Unit)? = null) {
    // mockup .rowhead: title + sub on a shared BASELINE, 12 gap; indented 11dp so it lines up with the
    // tiles' left edge (row contentPadding 6 + tile padding 5)
    Row(Modifier.fillMaxWidth().padding(start = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                title, fontFamily = Inter, fontSize = 20.sp, fontWeight = FontWeight.W600,
                letterSpacing = (-0.2).sp, color = Palette.Text, modifier = Modifier.alignByBaseline()
            )
            Text(
                sub, fontFamily = Inter, fontSize = 14.sp, fontWeight = FontWeight.W400,
                color = Palette.Text2, modifier = Modifier.alignByBaseline()
            )
        }
        trailing?.invoke()
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConsoleCard(c: Console, modifier: Modifier = Modifier, playingName: String? = null, playingGame: Game? = null,
                        /** its menu (Options, or a long press on touch): [ConsoleMenuPopup]. Empty: no menu */
                        actions: List<Pair<String, () -> Unit>> = emptyList(),
                        onFocus: () -> Unit, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    // waking from its menu: the selector on it takes the connect screen's colours (orange, blue, white)
    val phase = wakePhase(c)
    // white = the selector's own look (the tint multiplies), so it fades in from it and back to it
    val wakeTint = androidx.compose.animation.animateColorAsState(
        when (phase) { 0 -> WakeOrange; 1 -> WakeBlue; else -> Color.White }, tween(900, easing = FastOutSlowInEasing), label = "wakeTint")
    // handed to the selector on every frame of the fade. It used to be read in a SideEffect, which doesn't recompose
    // when the colour moves: the selector only got it when something else changed the card, so it jumped between colours
    val wakePhaseNow = androidx.compose.runtime.rememberUpdatedState(phase)
    LaunchedEffect(c.id) {
        androidx.compose.runtime.snapshotFlow {
            val t = wakeTint.value
            if (focused && (wakePhaseNow.value != null || t != Color.White)) t else null
        }.collect { SelectorTint.set(c.id, it) }
    }
    DisposableEffect(c.id) { onDispose { SelectorTint.set(c.id, null) } }
    // where its menu goes ([CardMenu])
    var cardX by remember { mutableStateOf(0f) }
    var cardW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // in a game: its store art (wide cover / background) and logo, by the console game list's concept id
    val artCtx = LocalContext.current
    // the console list's concept, else (a PS4 game, or one not in that list) found from the title id PSN's status gives
    val npTitle = if (playingName != null) com.metallic.chiaki.cloudpadui.data.NowPlaying.current?.titleId else null
    val concept by produceState(playingGame?.conceptId, playingGame?.conceptId, npTitle) {
        if (value == null && npTitle != null) value = com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(artCtx, playingGame?.titleId ?: npTitle)
    }
    val playArt by produceState(concept?.let { com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(it) }, concept) {
        val c = concept
        if (c != null && value == null) value = runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(artCtx, c) }.getOrNull()
    }
    val playBg = if (playingName != null) playArt?.let { it.coverUrl(1280, 720) ?: it.bg(1280, 720) } else null
    val playLogo = if (playingName != null) playArt?.logoUrl(320) else null
    Box(Modifier.psListItem().onGloballyPositioned { cardX = it.positionInWindow().x; cardW = it.size.width },
        contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier
                .padding(6.dp)
                .width(248.dp).height(190.dp)
                .pointerInput(onClick, actions.isNotEmpty()) {
                    detectTapGestures(onTap = { onClick() }, onLongPress = if (actions.isNotEmpty()) { _ -> menuOpen = true } else null)
                }
                .onPreviewKeyEvent { e ->
                    val k = e.nativeKeyEvent.keyCode
                    if (actions.isNotEmpty() && e.type == KeyEventType.KeyDown &&
                        (k == android.view.KeyEvent.KEYCODE_BUTTON_START || k == android.view.KeyEvent.KEYCODE_MENU)) { menuOpen = true; true }
                    else false
                }
                .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Palette.Card, focusedContainerColor = Palette.Card,
                contentColor = Palette.Text, focusedContentColor = Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent))),
            glow = ClickableSurfaceDefaults.glow()
        ) {
            Box(Modifier.fillMaxSize()) {
                // in a game: its art over the whole card, icon included, at 6% (picked on the slider preview), ~3% toward the name on the
                // left (the preview's "art over the whole card"); fades in once loaded
                if (playBg != null) AsyncImage(
                    model = stableImageRequest(artCtx, playBg, "console-playing:${concept}", 640, 360),
                    contentDescription = null, contentScale = ContentScale.Crop,
                    alignment = androidx.compose.ui.BiasAlignment(0.4f, -0.4f),
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { alpha = 0.06f; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            drawRect(Brush.horizontalGradient(0f to Color.Black.copy(alpha = 0.55f), 0.55f to Color.Black),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                        }
                )
                Icon(
                    painter = painterResource(Ic.console(c.kind)),
                    contentDescription = null,
                    tint = if (focused) Palette.Text else Palette.Text.copy(alpha = 0.3f),
                    modifier = Modifier.align(Alignment.TopEnd).padding(14.dp).size(46.dp)
                )
                // the game's logo in the bottom-right corner
                if (playLogo != null) AsyncImage(
                    model = stableImageRequest(artCtx, playLogo, "console-playing-logo-trim:${concept}", 320, 160)
                        .newBuilder().transformations(com.metallic.chiaki.cloudpadui.data.TrimTransparent).build(),
                    contentDescription = playingName, contentScale = ContentScale.Fit, alignment = Alignment.BottomEnd,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 16.dp).size(width = 96.dp, height = 44.dp)
                )
                Box(Modifier.fillMaxSize().padding(16.dp)) {
                    // status, top-left (no colour dot — the backdrop colour already conveys status)
                    // crossfades when it changes (on, rest mode, off...): it snapped before. In a game: "In game", and
                    // the game's name under it when there's no logo to show it
                    Crossfade(targetState = if (playingName != null) "In game" else c.label, animationSpec = tween(300),
                        modifier = Modifier.align(Alignment.TopStart), label = "consoleStatus") { label ->
                        Column {
                            Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                            if (playingName != null && playLogo == null)
                                Text(playingName, style = MaterialTheme.typography.bodySmall, color = Palette.Text, maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
                        }
                    }
                    // type + name anchored bottom-left (no connect button — the whole card is the action)
                    Column(Modifier.align(Alignment.BottomStart)) {
                        Text(c.type, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                        Text(c.name, style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
        PsFocusRing(focused, 22.dp, inset = 6.dp)
        if (actions.isNotEmpty() || menuOpen) CardMenu(menuOpen, cardX, cardW, 6.dp, actions) { menuOpen = false }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AddConsoleCard(onClick: () -> Unit) {
    // same outer size as ConsoleCard (6dp padding + 190dp tall) so the row lines up top AND bottom
    var focused by remember { mutableStateOf(false) }
    Box(Modifier.psListItem(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.padding(6.dp).width(170.dp).height(190.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
            colors = fadeSurfaceColors(focused,
                containerColor = Color(0x00000000), focusedContainerColor = Color(0x14FFFFFF),
                contentColor = Palette.Text2, focusedContentColor = Palette.Text
            ),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(2.dp, Color(0x30FFFFFF)), shape = RoundedCornerShape(16.dp)),
                focusedBorder = Border(BorderStroke(2.dp, Color(0x30FFFFFF)), shape = RoundedCornerShape(16.dp))
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("+  Add console", style = MaterialTheme.typography.bodyMedium)
            }
        }
        PsFocusRing(focused, 22.dp, inset = 6.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GameTile(g: Game, onClick: () -> Unit, modifier: Modifier = Modifier, onFocus: () -> Unit = {}) {
    FocusTile(
        modifier = modifier,
        artKey = g.artKey,
        hue = g.hue,
        label = g.name,
        // every game in this row is on the focused console: its tag says nothing
        platform = null,
        onFocus = onFocus,
        onClick = onClick,
        imageUrl = g.imageUrl,
        // no GameIcons here: the Remote Play tab shows no other art of the game, so its store art says more
        cacheKey = "console:${g.titleId?.takeIf { it.isNotBlank() } ?: g.name}:square"
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CloudTile(t: CloudTitle, onFocus: () -> Unit, onClick: () -> Unit) {
    FocusTile(artKey = t.artKey, hue = t.bgTop, label = t.name, platform = null, onFocus = onFocus, onClick = onClick)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FocusTile(artKey: String?, hue: Long, label: String, platform: String?, onFocus: () -> Unit, onClick: () -> Unit, imageUrl: String? = null, cacheKey: String? = null, modifier: Modifier = Modifier, locked: Boolean = false, tag: String? = null, recentTag: RecentTag? = null,
                      /** the game's title id: its real icon (GameIcons, the PS5 tile's) replaces [imageUrl]'s store art once known */
                      iconTitleId: String? = null,
                      /** its menu (Options, or a long press on touch), as a console card's. Empty: no menu */
                      actions: List<Pair<String, () -> Unit>> = emptyList()) {
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var tileX by remember { mutableStateOf(0f) }
    var tileW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // a known icon at once (no swap); a new one looked up, the store art showing until it arrives
    val icon by produceState(iconTitleId?.let { com.metallic.chiaki.cloudpadui.data.GameIcons.cached(context, it)?.ifEmpty { null } }, iconTitleId) {
        val t = iconTitleId ?: return@produceState
        if (value == null) com.metallic.chiaki.cloudpadui.data.GameIcons.icon(context, t)?.let { value = it }
    }
    @Suppress("NAME_SHADOWING") val imageUrl = icon?.let { if ("/vulcan/" in it && '?' !in it) "$it?w=256&thumb=1" else it } ?: imageUrl
    @Suppress("NAME_SHADOWING") val cacheKey = if (icon != null) "icon:$iconTitleId" else cacheKey
    Box(Modifier.psListItem().then(if (actions.isEmpty()) Modifier else
        Modifier.onGloballyPositioned { tileX = it.positionInWindow().x; tileW = it.size.width }), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(5.dp).size(130.dp)
                .then(if (actions.isEmpty()) Modifier.tap(onClick) else Modifier.menuKeyAndTap(onClick) { menuOpen = true })
                .launchOrigin().onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Palette.Card, focusedContainerColor = Palette.Card
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent))),
            glow = ClickableSurfaceDefaults.glow()
        ) {
            Box(Modifier.fillMaxSize()) {
                if (imageUrl != null) {
                    // real scraped master art (square)
                    val model = remember(imageUrl, cacheKey) { cacheKey?.let { stableImageRequest(context, imageUrl, it) } ?: imageUrl }
                    AsyncImage(model = model,
                        contentDescription = label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else if (artKey != null) {
                    val part = if (artKey == "goose") "cover" else "icon"
                    AsyncImage(
                        model = artUri(artKey, part),
                        contentDescription = label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(hue), Palette.Page))))
                }
                if (locked) {
                    // claimed with PS Plus, subscription lapsed: dim the art + PS Plus lock badge top-right
                    Box(Modifier.fillMaxSize().background(Color(0x8C000000)))
                    Row(
                        Modifier.align(Alignment.TopEnd).padding(7.dp).clip(RoundedCornerShape(7.dp))
                            .background(Color(0xFFFFC72C)).padding(horizontal = 5.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(painterResource(Ic.plus), "PS Plus", Modifier.size(13.dp), tint = Color.Black)
                        Icon(painterResource(com.pylux.stream.R.drawable.ic_lock_white), "Locked", Modifier.size(11.dp), tint = Color.Black)
                    }
                }
                // the Cloud library tile's tag: selected tile only, bottom left over a shadow, platforms and how it streams
                recentTag?.let { r -> TileFocusTag(focused, r.platforms, remotePlay = r.remote, cloud = r.cloud, title = label, compact = true) }
                if (tag != null) Text(tag, Modifier.padding(7.dp).clip(RoundedCornerShape(7.dp)).background(Color(0x99000000))
                    .padding(horizontal = 7.dp, vertical = 4.dp), fontSize = 11.sp, fontWeight = FontWeight.W600, color = Palette.Text)
                if (platform != null) {
                    Box(
                        Modifier.padding(7.dp).clip(RoundedCornerShape(7.dp)).background(Color(0x6B000000))
                            .padding(5.dp)
                    ) {
                        Icon(
                            painter = painterResource(Ic.platform(platform)),
                            contentDescription = platform,
                            tint = Palette.Text,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }
        }
        PsFocusRing(focused, 13.dp)
        if (actions.isNotEmpty() || menuOpen) CardMenu(menuOpen, tileX, tileW, 5.dp, actions) { menuOpen = false }
    }
}

/** A tap, and what opens a card's menu: Options, or a long press on touch. */
private fun Modifier.menuKeyAndTap(onClick: () -> Unit, onMenu: () -> Unit): Modifier = this
    .pointerInput(onClick) { detectTapGestures(onTap = { onClick() }, onLongPress = { onMenu() }) }
    .onPreviewKeyEvent { e ->
        val k = e.nativeKeyEvent.keyCode
        if (e.type == KeyEventType.KeyDown &&
            (k == android.view.KeyEvent.KEYCODE_BUTTON_START || k == android.view.KeyEvent.KEYCODE_MENU)) { onMenu(); true }
        else false
    }

/** A card's menu right of it, or left of it when that runs off the screen. [cardX], [cardW]: the card with its [inset]. */
@Composable
private fun CardMenu(open: Boolean, cardX: Float, cardW: Int, inset: Dp, actions: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) {
    val view = androidx.compose.ui.platform.LocalView.current
    val d = androidx.compose.ui.platform.LocalDensity.current
    // the popup's window pads its card by 8 dp (room for the selector); 12 dp between card and menu
    val pad = with(d) { 8.dp.toPx() }; val edge = with(d) { inset.toPx() }; val gap = with(d) { 12.dp.toPx() }
    val menuW = with(d) { CONSOLE_MENU_WIDTH.toPx() }
    val rightX = cardW - edge + gap - pad
    val fitsRight = cardX + rightX + 2 * pad + menuW <= view.width
    val x = if (fitsRight) rightX else edge - gap - pad - menuW
    ConsoleMenuPopup(open, androidx.compose.ui.unit.IntOffset(x.toInt(), (edge - pad).toInt()), fromRight = !fitsRight,
        actions = actions, onDismiss = onDismiss)
}

/** Alpha-masks a horizontal row so content fades out over [width] at the right edge (and at the left, scaled
 *  by [left] 0..1). Offscreen compositing so the DstIn mask only cuts this layer, not the backdrop. */
internal fun Modifier.fadingEdges(left: Float, right: Float = 1f, width: Dp = 96.dp): Modifier = this
    .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val w = width.toPx().coerceAtMost(size.width / 3f)
        if (right > 0f) drawRect(
            Brush.horizontalGradient(0f to Color.Black, 1f to Color.Black.copy(alpha = 1f - right), startX = size.width - w, endX = size.width),
            topLeft = Offset(size.width - w, 0f), size = Size(w, size.height),
            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn
        )
        if (left > 0f) drawRect(
            Brush.horizontalGradient(0f to Color.Black.copy(alpha = 1f - left), 1f to Color.Black, startX = 0f, endX = w),
            size = Size(w, size.height),
            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn
        )
    }

/** Hero tag for a PS Plus claim whose subscription lapsed. */
@Composable
private fun PlusLockedTag() {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Color(0xFFFFC72C))
            // the other tags' height: taller, it lifted the logo on locked games
            .height(24.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(painterResource(Ic.plus), null, Modifier.size(15.dp), tint = Color.Black)
        Text("PS Plus · Locked", style = MaterialTheme.typography.labelMedium, color = Color.Black)
    }
}

/** Console tag in the Cloud library's style (dark track pill, console glyph + label). Display-only.
 *  [compact]: the small variant that sits in a one-line description (side menu settings rows). */
@Composable
internal fun ConsoleTag(plat: String, compact: Boolean = false) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Color(0x8C121314))
            .padding(horizontal = if (compact) 8.dp else 14.dp, vertical = if (compact) 2.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)
    ) {
        Icon(painterResource(Ic.platform(plat)), null, Modifier.size(if (compact) 12.dp else 16.dp), tint = Palette.Text)
        Text(plat, style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium, color = Palette.Text)
    }
}

@Composable
private fun Chip(text: String) {
    Box(
        Modifier.clip(RoundedCornerShape(3.dp)).background(Color(0x73000000))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.W700)
    }
}

/** Lazy-list keys from [key], made unique (a duplicate key crashes a lazy list) by suffixing repeats. */
internal fun <T> uniqueKeys(items: List<T>, key: (T) -> String): List<String> {
    val seen = HashMap<String, Int>()
    return items.map { item ->
        val k = key(item)
        val n = seen.merge(k, 1, Int::plus)!!
        if (n == 1) k else "$k#$n"
    }
}

/** O(1) lookup of scraped store metadata (was a linear scan of the whole scrape on every recomposition). */
internal class ScrapedIndex private constructor(private val scraped: List<ScrapedCloudGame>) {
    companion object {
        /** the last one made: the catalogue stays the same list, and indexing thousands of games again cost every switch */
        @Volatile private var last: ScrapedIndex? = null
        fun of(scraped: List<ScrapedCloudGame>): ScrapedIndex =
            last?.takeIf { it.scraped === scraped } ?: ScrapedIndex(scraped).also { last = it }
    }
    private val byConcept = scraped.associateBy { it.conceptId.toString() }
    private val byProduct = scraped.associateBy { it.productId.lowercase() }
    private val byName = scraped.associateBy { it.name.lowercase() }
    fun find(conceptId: String, productId: String, name: String): ScrapedCloudGame? =
        conceptId.takeIf { it.isNotBlank() }?.let(byConcept::get)
            ?: productId.takeIf { it.isNotBlank() }?.let { byProduct[it.lowercase()] }
            ?: if (conceptId.isBlank() && productId.isBlank()) byName[name.lowercase()] else null
}

