package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.foundation.lazy.list.TvLazyColumn
import androidx.tv.foundation.lazy.list.items
import androidx.tv.material3.*
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.data.Notices
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import com.metallic.chiaki.trophy.TrophyRepository
import com.metallic.chiaki.trophy.TrophyService
import com.metallic.chiaki.trophy.model.TrophyTitleSummary
import com.metallic.chiaki.trophy.model.TrophyType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A full-screen pop-up over Home: Home stops drawing under it. It kept rendering its particles, strand wave and selector
 * every frame behind the opaque pop-up, so the tablet drew both screens each frame and the trophy lists lagged
 * (gfxinfo: slow draw commands, GPU stalls). Hidden once the pop-up has faded in (220 ms), shown again as soon as it
 * starts closing. Only over Home: over a stream the video stays.
 */
internal object CoverHome {
    private var count = 0
    /** the wave-only screens open now, the top one last */
    private val open = ArrayList<android.app.Dialog>()
    fun attach(activity: Activity, d: android.app.Dialog) {
        SystemBlur.apply(d.window)
        // over a stream: the see-through blur follows the video live while this is open
        if (activity is com.metallic.chiaki.stream.StreamActivity && LiveBlur.on) {
            LiveBlur.acquire(activity.blurSource())
            d.setOnDismissListener { LiveBlur.release() }
        }
        if (activity !is com.metallic.chiaki.cloudpadui.CloudPadHomeActivity) return
        if (BlurBackdrop.seeThrough) {
            // Home stays drawn (its live background is the backdrop), only its UI fades out until this closes; a screen
            // already open (Trophies under a game's list) fades out too, so the two don't overlap, and back when this closes
            HomeHud.hide()
            // blurred: Home's window copied and blurred live behind it (Home keeps drawing its background, its UI not drawn)
            if (LiveBlur.on) LiveBlur.acquire(activity)
            open.lastOrNull()?.window?.decorView?.animate()?.alpha(0f)?.setDuration(180)?.start()
            open += d
            val content = activity.findViewById<android.view.View>(android.R.id.content)
            // once Home's UI has faded out (200 ms): the wave alone as a still picture, then Home stops drawing
            val grab = Runnable {
                if (d.isShowing && !LiveBlur.on && !SystemBlur.active && BlurBackdrop.waveImage == null)
                    BlurBackdrop.captureWave(activity) { if (d.isShowing) hideHome(activity, content) }
            }
            content?.postDelayed(grab, 240)
            d.setOnDismissListener {
                content?.removeCallbacks(grab)
                HomeHud.show()
                if (LiveBlur.on) LiveBlur.release()
                open.remove(d)
                // the screen underneath back at once (fading in, Home showed through it for a moment); this one's own
                // closing fade plays over it
                open.lastOrNull()?.window?.decorView?.let { it.animate().cancel(); it.alpha = 1f }
                if (open.isEmpty()) { showHome(activity, content); BlurBackdrop.clearWave(); LiveBlur.clear() }
            }
            return
        }
        val content = activity.findViewById<android.view.View>(android.R.id.content) ?: return
        var counted = false
        val hide = Runnable {
            if (d.isShowing) { counted = true; count++; hideHome(activity, content) }
        }
        content.postDelayed(hide, 300)
        d.setOnDismissListener {
            content.removeCallbacks(hide)
            if (counted) {
                count = (count - 1).coerceAtLeast(0)
                if (count == 0) showHome(activity, content)
            }
        }
    }

    /**
     * Home under an opaque pop-up: its content stops drawing, and on a TV its whole window is hidden too. A second
     * window on screen (even one left empty) makes the TV's compositor draw every frame with the GPU instead of its
     * display hardware (trace: GPU composition the whole time a trophy screen was open, frames stalling 0.1-1.2 s).
     * The pop-up covers it all, so nothing changes on screen.
     */
    private fun hideHome(activity: Activity, content: android.view.View?) {
        content?.visibility = android.view.View.INVISIBLE
        if (com.metallic.chiaki.cloudpadui.data.Device.isTv(activity)) activity.window?.decorView?.visibility = android.view.View.INVISIBLE
    }

    private fun showHome(activity: Activity, content: android.view.View?) {
        activity.window?.decorView?.visibility = android.view.View.VISIBLE
        content?.visibility = android.view.View.VISIBLE
        // the pop-up's layers (its open / close fades) aren't needed any more
        GpuTrim.later(activity, "pop-up closed")
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Every game with trophies, like the PS5's Trophies screen: the account's level, total and earned per tier on top, then
 * a row per game (most recently updated first) with its platform, progress and gold / silver / bronze earned. A row
 * opens that game's list, the same screen the stream menu's trophy card opens.
 */
object TrophyGames {
    fun show(activity: Activity, prefs: Preferences) {
        val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
        d.setContentView(ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) { TrophyGamesScreen(activity, prefs) }
                } }
            }
        })
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setDimAmount(0f)
            setWindowAnimations(com.pylux.stream.R.style.PopupFade)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowInsetsControllerCompat(this, decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            PhoneUi.bars(this)
        }
        d.setCancelable(true)
        BlurBackdrop.capture(activity)
        CoverHome.attach(activity, d)
        d.show()
    }

    /** Opens [title]'s trophy list at once (its header from the summary) and loads the trophies into it. False when
     *  they couldn't be loaded (the screen then says so). */
    suspend fun openGame(activity: Activity, prefs: Preferences, title: TrophyTitleSummary,
                         /** a friend to compare with on this game: their account, name, and progress from the compare list */
                         compare: TrophyCompareTarget? = null): Boolean {
        val t = StreamTrophies(com.metallic.chiaki.trophy.TrophyMatcher.displayTitle(title.trophyTitleName), title.trophyTitleIconUrl.ifBlank { null })
        if (compare != null) { t.compareName = compare.name; t.theirPercent = compare.percent; t.theirEarnedTotal = compare.earnedTotal }
        TrophyList.show(activity, t, title)
        val detail = withContext(Dispatchers.IO) {
            runCatching {
                PsnTrophyTokenManager(prefs).getValidToken()?.let { token ->
                    // which of them they have, alongside your list
                    if (compare != null) kotlinx.coroutines.coroutineScope {
                        launch { TrophyService.fetchEarnedFor(token, compare.accountId, title)?.let { t.theirEarned = it } }
                        TrophyService.fetchTrophyTitleDetail(token, title)
                    } else TrophyService.fetchTrophyTitleDetail(token, title)
                }
            }.getOrNull()
        }
        if (detail == null) { t.unavailable = true; return false }
        t.detail = detail
        return true
    }
}

private val tiers = listOf(TrophyType.PLATINUM, TrophyType.GOLD, TrophyType.SILVER, TrophyType.BRONZE)

/** Who a game's trophy list is compared with: their account, name, and that game's progress (from the compare list). */
data class TrophyCompareTarget(val accountId: String, val name: String, val percent: Int, val earnedTotal: Int)

@Composable
private fun TrophyGamesScreen(activity: Activity, prefs: Preferences) {
    var titles by remember { mutableStateOf<List<TrophyTitleSummary>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val summary = HomeWidgetData.trophies
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        val r = runCatching { TrophyRepository(prefs).fetchMyTrophyTitles() }.getOrNull()
        if (r == null) failed = true else titles = r
    }
    LaunchedEffect(titles) { if (!titles.isNullOrEmpty()) runCatching { first.requestFocus() } }

    Box(Modifier.fillMaxSize()) {
        RoomBackdrop()
        // no bottom padding: the list runs under the bottom fade to the screen's edge (see TrophyListScreen)
        Column(Modifier.fillMaxSize().riseIn().then(trophyPad())) {
            if (LocalPhone.current != null) PhoneTrophyHeader(summary)
            // header: "Trophies", then the level, the total and each tier
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Trophies", fontSize = 30.sp, fontWeight = FontWeight.W400, color = Palette.Text, modifier = Modifier.weight(1f))
                if (summary != null) {
                    LevelBadge(38.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("${summary.level}", fontSize = 28.sp, color = Palette.Text)
                    Spacer(Modifier.width(28.dp))
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Total", fontSize = 13.sp, color = Palette.Text2)
                        Text("${summary.earnedTrophies.total}", fontSize = 17.sp, color = Palette.Text)
                    }
                    tiers.forEach { type ->
                        Spacer(Modifier.width(24.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TierCup(type, 32.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("${summary.earnedTrophies.of(type)}", fontSize = 17.sp, color = Palette.Text)
                        }
                    }
                }
            }
            Spacer(Modifier.height(byPhone(22.dp, 14.dp)))
            val list = titles
            when {
                failed -> Text("Couldn't load your trophies", fontSize = 16.sp, color = Palette.Text2)
                list == null -> Text("Loading…", fontSize = 16.sp, color = Palette.Text2)
                list.isEmpty() -> Text("No trophies yet", fontSize = 16.sp, color = Palette.Text2)
                // PS5 list scrolling (only near the edges), like the trophy list
                else -> { val listState = androidx.tv.foundation.lazy.list.rememberTvLazyListState()
                Box(Modifier.fillMaxSize()) {
                PsListScope(listState, horizontal = false) { psMod -> TvLazyColumn(
                    psMod.fillMaxSize().listEdgeFade(listState),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    items(list, key = { it.npCommunicationId }, contentType = { "game" }) { g ->
                        // the game's screen opens at once and loads its trophies itself
                        TrophyGameRow(g, modifier = if (g === list.first()) Modifier.focusRequester(first) else Modifier) {
                            scope.launch { TrophyGames.openGame(activity, prefs, g) }
                        }
                    }
                } }
                } }
            }
        }
    }
}

/**
 * The game's platforms as the game tiles show them: the two-tone tag for the consoles (PS5, PS4, PS3: newest first, two
 * at most), anything else as short text in a small dark pill beside it. Sony writes PC games as "PSPC": shown as "PC".
 */
@Composable
internal fun PlatformTag(platforms: String) {
    val list = platforms.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
    if (list.isEmpty()) return
    val consoles = list.filter { it == "PS5" || it == "PS4" || it == "PS3" }.sortedDescending()
    val others = list - consoles.toSet()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (consoles.isNotEmpty()) SplitPlatformTag(consoles.take(2))
        others.forEach { p ->
            Box(Modifier.height(24.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF0B0B0D)).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center) {
                Text(when (p) { "PSPC" -> "PC"; "PSVITA" -> "PS Vita"; else -> p }, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White, maxLines = 1)
            }
        }
    }
}

/** A trophy screen's margins. */
@Composable
internal fun trophyPad(): Modifier {
    val p = LocalPhone.current ?: return Modifier.padding(start = 56.dp, end = 56.dp, top = 36.dp)
    return if (p.wide) Modifier.padding(start = 50.dp + maxOf(0.dp, p.left - 42.dp), end = 50.dp + maxOf(0.dp, p.right - 42.dp), top = p.pageTop - 5.dp)
        else Modifier.padding(start = 16.dp, end = 16.dp, top = p.pageTop)
}

/** On a phone: back and "Trophies", the level, then the total and each tier in a line. */
@Composable
private fun PhoneTrophyHeader(s: com.metallic.chiaki.trophy.model.TrophyAccountSummary?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        PhoneBack()
        Text("Trophies", Modifier.weight(1f), style = phoneText(20f, 26f, 500))
        if (s != null) { LevelBadge(28.dp); Text("${s.level}", Modifier.offset(x = (-6).dp), style = phoneText(19f, 25f, 500)) }
    }
    if (s != null) Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("${s.earnedTrophies.total} total", style = phoneText(14f, 19f, 400, Palette.Text2))
        tiers.forEach { type -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            TierCup(type, 22.dp); Text("${s.earnedTrophies.of(type)}", style = phoneText(14f, 19f, 500)) } }
    }
}

/** The level's badge: a blue hexagon with the trophy in it. */
@Composable
internal fun LevelBadge(size: Dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = this.size.width; val h = this.size.height
            val p = Path().apply {
                moveTo(w * 0.5f, 0f); lineTo(w * 0.94f, h * 0.25f); lineTo(w * 0.94f, h * 0.75f)
                lineTo(w * 0.5f, h); lineTo(w * 0.06f, h * 0.75f); lineTo(w * 0.06f, h * 0.25f); close()
            }
            drawPath(p, Brush.verticalGradient(listOf(Color(0xFF9DBCEB), Color(0xFF3D63AE))))
        }
        Icon(painterResource(Ic.trophy), null, Modifier.size(size * 0.48f), tint = Color.White)
    }
}

@Composable
private fun TrophyGameRow(g: TrophyTitleSummary, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    // the game's icon decoded at the tile's size, not the full image
    val icon = remember(g.trophyTitleIconUrl) { coil.request.ImageRequest.Builder(context).data(g.trophyTitleIconUrl).size(192).crossfade(false).build() }
    Box(Modifier.psListItem(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth().padding(4.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
            // see-through (20 % of the card colour) like the per-game list's over its art: the room shows in the cards too
            colors = ClickableSurfaceDefaults.colors(containerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f),
                focusedContainerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
        ) {
            if (LocalPhone.current != null) Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(58.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    AsyncImage(icon, g.trophyTitleName, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(com.metallic.chiaki.trophy.TrophyMatcher.displayTitle(g.trophyTitleName), style = phoneText(14.5f, 20f, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PlatformTag(g.trophyTitlePlatform)
                        tiers.forEach { type -> if (type != TrophyType.PLATINUM || g.earnedTrophies.platinum > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            TierCup(type, 15.dp); if (type != TrophyType.PLATINUM) Text("${g.earnedTrophies.of(type)}", style = phoneText(12f, 16f, 400, Palette.Text2)) } }
                    }
                }
                Column(Modifier.width(48.dp), horizontalAlignment = Alignment.End) {
                    Text("${g.progressPercent}%", style = phoneText(16f, 21f, 500))
                    Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                        Box(Modifier.fillMaxWidth((g.progressPercent / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(Palette.Text))
                    }
                }
            } else
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                // PS4 icons are wide, PS5 ones square: both fit a square tile
                Box(Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    AsyncImage(icon, g.trophyTitleName, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(com.metallic.chiaki.trophy.TrophyMatcher.displayTitle(g.trophyTitleName), fontSize = 19.sp, color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    PlatformTag(g.trophyTitlePlatform)
                }
                // platinum earned: its cup before the percentage, as on the PS5
                Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
                    if (g.earnedTrophies.platinum > 0) TierCup(TrophyType.PLATINUM, 40.dp)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.width(84.dp), horizontalAlignment = Alignment.End) {
                    Text("${g.progressPercent}%", fontSize = 26.sp, color = Palette.Text)
                    Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                        Box(Modifier.fillMaxWidth((g.progressPercent / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(Palette.Text))
                    }
                }
                listOf(TrophyType.GOLD, TrophyType.SILVER, TrophyType.BRONZE).forEach { type ->
                    Spacer(Modifier.width(22.dp))
                    Row(Modifier.width(62.dp), verticalAlignment = Alignment.CenterVertically) {
                        TierCup(type, 28.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("${g.earnedTrophies.of(type)}", fontSize = 18.sp, color = Palette.Text)
                    }
                }
            }
        }
        PsFocusRing(focused, 18.dp, inset = 4.dp)
    }
}
