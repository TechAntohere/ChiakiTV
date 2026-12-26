package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.gestures.detectTapGestures
import com.metallic.chiaki.common.removeLinked
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.composed
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.list.TvLazyColumn
import androidx.tv.foundation.lazy.list.items
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import androidx.tv.foundation.lazy.list.itemsIndexed
import androidx.tv.material3.*
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.data.SCat
import com.metallic.chiaki.cloudpadui.data.SItem
import com.metallic.chiaki.cloudpadui.data.Settings
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.Accounts
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

private val lbColors = listOf(0xFF1F6BFF, 0xFFFF2A4A, 0xFF20D27A, 0xFFFF5FC8, 0xFFFFFFFF)

/** The same animated PS selector used by the home tiles and library. */
@Composable
private fun SidebarFocusFrame(
    corner: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    /** the focused row's fill, also drawn 1 dp over the dividers above and below it */
    fill: Color = Color(0xFF26272C),
    content: @Composable (Modifier) -> Unit
) {
    var rowFocused by remember { mutableStateOf(false) }
    // a side popup (Input, Appear as, Lightbar on Home) has the focus in its own window: the row that opened it still
    // holds the menu's focus, and kept its ring on behind the popup
    // Told by the popup's own selector being up (another host's), not by this window losing focus: the TV's stream menu
    // gets its keys handed over from the stream's window and often never has the window focus at all, so at a stream's
    // start every row below the top bar had its fill and sway but no ring (until Trophies opened and closed gave the
    // window focus). Without the gliding selector (no popup host to tell by), the window focus as before
    val glide = LocalGlide.current
    val popup = ActiveGlide.popup
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    // (a phone touched, not driven by a controller: nothing selected)
    val focused = rowFocused && !PhoneUi.quiet && (if (glide != null) popup == null || popup === glide else windowFocused)
    // focused: on top of its card's dividers, which showed as a dark line across the selected row
    Box(Modifier.fillMaxWidth().zIndex(if (focused) 1f else 0f).drawBehind {
        if (focused) {
            val e = 1.dp.toPx()
            drawRect(fill, topLeft = androidx.compose.ui.geometry.Offset(0f, -e), size = androidx.compose.ui.geometry.Size(size.width, size.height + 2 * e))
        }
    }) {
        CompositionLocalProvider(LocalFrameFocused provides focused) {
            content(modifier.onFocusChanged { rowFocused = it.isFocused })
        }
        // outward, 5 dp clear of the row like the tiles' ring (on the row's edge it read as drawn inward)
        PsFocusRing(focused, corner, inset = 0.dp, outset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class, androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
fun androidx.compose.animation.AnimatedVisibilityScope.Sidebar(
    controllers: List<ControllerUi>, psnAvatarUrl: String, onClose: () -> Unit,
    onAddAccount: () -> Unit = {}, onAssign: (ControllerUi) -> Unit = {},
    /** Set while streaming: adds the stream-only items at the top of the root page. */
    stream: StreamMenu? = null,
    /** A menu kept between opens (the TV's stream menu): false while it's hidden, [opens] counted up on every open. Hidden,
     *  it goes back to its first page at the top, so every open starts where a fresh menu did */
    shown: Boolean = true,
    opens: Int = 0
) {
    var openCat by remember { mutableStateOf<SCat?>(null) }
    // "Registered consoles" opens its own sidebar page (was the legacy settings screen)
    var consolesOpen by remember { mutableStateOf(false) }
    var remapOpen by remember { mutableStateOf(false) }
    // a phone: a controller's settings are a page of their own (unfolded in the list they were a lot to scroll through)
    var padOpen by remember { mutableStateOf<String?>(null) }
    val pad = padOpen?.let { id -> controllers.firstOrNull { it.menuId() == id } }
    LaunchedEffect(padOpen, pad == null) { if (padOpen != null && pad == null) padOpen = null }   // it disconnected
    LaunchedEffect(Unit) {
        Settings.item("acc", 2).action = { consolesOpen = true }
        Settings.item("ctl", 0).action = { remapOpen = true }   // was the legacy ControllerRemapActivity
    }
    var toast by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    LaunchedEffect(shown) {
        if (shown) return@LaunchedEffect
        openCat = null; consolesOpen = false; remapOpen = false; padOpen = null; toast = null
    }

    // a page of the menu has been open: going back, the selection lands on the settings rows, not at the top
    var visited by remember { mutableStateOf(false) }
    if (openCat != null || consolesOpen || remapOpen || pad != null) SideEffect { visited = true }
    LaunchedEffect(openCat, consolesOpen, remapOpen, pad?.menuId(), opens) { runCatching { first.requestFocus() } }
    // focus that leaves the panel anyway (a focused row removed under it, e.g. a collapsing card) used to land on
    // the screen behind: pull it back to the page's first item
    var panelHasFocus by remember { mutableStateOf(false) }
    // Debug "See-through, wave only": on Home (not during a stream) the panel and its cards let the live background through
    // (over a stream too: the game shows through the panel, or its live blur)
    val seeThrough = BlurBackdrop.seeThrough
    val frost = if (LiveBlur.on) LiveBlur.image else null
    var panelPos by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val rootView = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(seeThrough) { SideSeeThrough.on = seeThrough; onDispose { SideSeeThrough.on = false } }
    // the panel hides what's under it unless it's see-through (the Debug see-through modes, a system blur)
    val phone = LocalPhone.current
    // its 12 dp margin too, so it leaves the screen entirely
    val phoneSlide = if (phone != null) with(androidx.compose.ui.platform.LocalDensity.current) { (maxOf(12.dp, phone.right + 6.dp) + 2.dp).roundToPx() } else 0
    // over a stream on a phone: a touch of the game's own colour
    SideTint.Follow(if (stream == null || phone == null) null else if (stream.consoleKind != null) remoteGameArt(stream.consoleKind, stream.artUrl) else stream.artUrl)
    val panelBg = if (phone != null) SideTint.panel(Color(0xFF141518)) else Palette.Bg
    val panelOpaque = !seeThrough && !SystemBlur.active && phone == null
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { SideCover.left = Float.POSITIVE_INFINITY } }
    // the panel itself: a focus group, so asking it for focus puts it on whatever item of the page is laid out (the
    // page's first item can be scrolled away and unloaded, and then asking it did nothing - focus stayed behind)
    val panel = remember { FocusRequester() }
    LaunchedEffect(panelHasFocus) {
        if (panelHasFocus) return@LaunchedEffect
        kotlinx.coroutines.delay(150)   // pages swap their content for a frame or two
        if (panelHasFocus) return@LaunchedEffect
        android.util.Log.i("SidebarFocus", "focus left the side menu: pulling it back")
        // keep at it for a second, not once: the first try can land while a page or the list is still settling
        repeat(60) {
            if (panelHasFocus) return@LaunchedEffect
            // the page's first item; once that hasn't worked (unloaded, or it threw), the panel picks an item itself
            if (it > 0 || runCatching { first.requestFocus() }.isFailure) runCatching { panel.requestFocus() }
            androidx.compose.runtime.withFrameNanos { }
        }
        if (!panelHasFocus) android.util.Log.w("SidebarFocus", "couldn't put focus back in the side menu")
    }
    LaunchedEffect(toast) { if (toast != null) { kotlinx.coroutines.delay(1400); toast = null } }

    // open AND close are animated by the caller's AnimatedVisibility: the scrim fades, the panel slides
    // in from / back out to the right (it used to only slide in; closing just faded)
    Box(
        Modifier
            .fillMaxSize()
            .tap(onClose)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyUp && (e.key == Key.Back || e.key == Key.Escape)) {
                    if (remapOpen) remapOpen = false else if (consolesOpen) consolesOpen = false else if (pad != null) padOpen = null else if (openCat != null) openCat = null else onClose()
                    true
                } else false
            }
    ) {
        // the slider dot's raise, played once off to the side the first time the menu opens, so the first real one
        // doesn't stutter (its glow's GPU program and the animation code are ready by then)
        if (!sliderWarmedUp) SliderWarmup()
        Box(
            Modifier.fillMaxSize()
                .animateEnterExit(
                    enter = androidx.compose.animation.fadeIn(tween(240)),
                    exit = androidx.compose.animation.fadeOut(tween(240))
                )
                // (a panel-only window over a stream: the window's own dim is the scrim)
                // only left of an opaque panel: the panel covers the rest (a full-screen pass less of dimming under it)
                .drawBehind {
                    val c = if (stream != null && SystemBlur.active && phone == null) Color.Transparent else if (phone != null) Color(0x8C000000) else if (seeThrough) Color(0x55000000) else Color(0x85000000)
                    if (c.alpha > 0f) drawRect(c, size = androidx.compose.ui.geometry.Size(SideCover.right(size.width), size.height))
                }
        )
        Column(
            // on a phone a rounded window: in the middle held upright, at the right sideways (Home's and the stream's alike)
            (when {
                phone == null -> Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(440.dp)
                stream != null || phone.wide -> Modifier.align(Alignment.CenterEnd).padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = maxOf(12.dp, phone.right + 6.dp)).fillMaxHeight().width(if (com.metallic.chiaki.cloudpadui.data.DebugFlags.narrowMenus) 294.dp else 304.dp)
                else -> Modifier.align(Alignment.Center).padding(start = 20.dp, end = 20.dp, top = maxOf(76.dp, phone.top + 34.dp), bottom = maxOf(76.dp, phone.bottom + 34.dp)).fillMaxHeight().widthIn(max = 460.dp).fillMaxWidth()
            })
                .animateEnterExit(
                    enter = if (phone != null && stream == null && !phone.wide) androidx.compose.animation.fadeIn(tween(220)) + androidx.compose.animation.scaleIn(tween(260, easing = PhoneEase), 0.95f)
                        else androidx.compose.animation.slideInHorizontally(tween(if (phone != null) 340 else 280, easing = FastOutSlowInEasing)) { it + phoneSlide },
                    exit = if (phone != null && stream == null && !phone.wide) androidx.compose.animation.fadeOut(tween(180)) + androidx.compose.animation.scaleOut(tween(200, easing = PhoneEase), 0.96f)
                        else androidx.compose.animation.slideOutHorizontally(tween(240, easing = FastOutSlowInEasing)) { it + phoneSlide }
                )
                .then(if (phone != null) Modifier.phoneLift(28.dp, 24.dp).clip(RoundedCornerShape(28.dp)) else Modifier)
                // a trap, not just a group: a direction with nothing further that way stays in the panel
                // blurred: the screen's blurred picture under the panel, lined up with the screen (it stays put while the
                // panel slides), then the panel's tint
                .onGloballyPositioned { panelPos = it.positionInWindow(); SideCover.left = if (panelOpaque) panelPos.x else Float.POSITIVE_INFINITY }
                // only inside the panel (unclipped, the screen-sized picture covered the whole screen)
                .clipToBounds()
                .drawBehind {
                    frost?.let { img ->
                        drawImage(img, srcOffset = androidx.compose.ui.unit.IntOffset.Zero, srcSize = androidx.compose.ui.unit.IntSize(img.width, img.height),
                            dstOffset = androidx.compose.ui.unit.IntOffset(-panelPos.x.toInt(), -panelPos.y.toInt()),
                            dstSize = androidx.compose.ui.unit.IntSize(rootView.width, rootView.height),
                            filterQuality = androidx.compose.ui.graphics.FilterQuality.Low)
                    }
                }
                .background(if (frost != null || SystemBlur.active) Palette.Bg.copy(alpha = 0.45f) else if (seeThrough) Palette.Bg.copy(alpha = 0.55f) else panelBg).then(if (phone != null) Modifier.phoneEdge(28.dp, 1.4f) else Modifier).tap { }.onFocusChanged { panelHasFocus = it.hasFocus }.focusRequester(panel).focusTrap()
        ) {
            SideMenuText(phone?.wide == true) { Box(Modifier.weight(1f)) {
                val cat = openCat
                val page: Any = if (remapOpen) "remap" else if (consolesOpen) "consoles" else if (pad != null) "pad" else cat?.id ?: "root"
                val depth = if (remapOpen || consolesOpen) 2 else if (cat != null || pad != null) 1 else 0
                val lastDepth = remember { intArrayOf(-1) }
                MenuPage(page, back = depth < lastDepth[0], animate = lastDepth[0] != -1, modifier = Modifier.fillMaxSize()) {
                    // the remap / consoles pages first: opened from the root page (the controller card's Remap buttons) no
                    // category is open, and checking that first kept the root page up - the press did nothing
                    if (remapOpen) RemapPage(first, controllers, onBack = { remapOpen = false }, onToast = { toast = it })
                    else if (consolesOpen) ConsolesPage(first, onBack = { consolesOpen = false }, onToast = { toast = it },
                        onAddConsole = { onClose(); com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestAddConsole = true })
                    else if (pad != null) PadPage(pad, first, onBack = { padOpen = null }, onToast = { toast = it })
                    else if (cat == null) RootPage(first, controllers, psnAvatarUrl, onCat = { openCat = it }, onPad = if (phone != null) ({ padOpen = it.menuId() }) else null, onToast = { toast = it }, onAddAccount = onAddAccount, onAssign = onAssign, stream = stream, shown = shown, startAtTop = !visited)
                    else SubPage(cat, first, onBack = { openCat = null }, onToast = { toast = it })
                }
                SideEffect { lastDepth[0] = depth }
                // the Friends buddy, over the stream menu's first page
                // (not on a phone: the narrow bar has no room for its hops)
                if (stream != null && phone == null) FriendsBuddy(stream, active = page == "root" && shown, modifier = Modifier.matchParentSize())

                // the list dissolves into the panel's bottom edge: a taller, eased fade over rows that now scroll to the edge
                // (32 dp over a 20 dp clipped strip left the rows looking cut off)
                Box(
                    // (a phone's: right to the edge, solid just above it. It stopped 1 dp short and the rows showed through there)
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(if (phone != null) 56.dp else 96.dp)
                        .background(Brush.verticalGradient(
                            0f to panelBg.copy(alpha = 0f), 0.35f to panelBg.copy(alpha = 0.25f),
                            0.65f to panelBg.copy(alpha = 0.7f), 0.85f to panelBg.copy(alpha = 0.93f), (if (phone != null) 0.94f else 1f) to panelBg
                        ))
                )

                // slides up and fades in, back down and out (it popped in and out before); the last text stays while leaving
                val shownToast = remember { arrayOfNulls<String>(1) }
                toast?.let { shownToast[0] = it }
                androidx.compose.animation.AnimatedVisibility(
                    visible = toast != null,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                    enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(240, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it / 2 } + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)),
                    exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(220, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it / 2 } + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180))
                ) {
                    Box(Modifier.clip(RoundedCornerShape(50)).background(Color.White).padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(shownToast[0] ?: "", color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.W500)
                    }
                }
            } }
        }
    }
}

/** The menu's text a little smaller in a phone's narrow sideways menu (Home's and the stream's). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SideMenuText(narrow: Boolean, content: @Composable () -> Unit) {
    val t = MaterialTheme.typography
    val small = remember(t, narrow) { if (!narrow) t else t.copy(titleMedium = t.titleMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
        bodyMedium = t.bodyMedium.copy(fontSize = 12.5.sp), bodySmall = t.bodySmall.copy(fontSize = 10.5.sp, lineHeight = 14.sp)) }
    val base = androidx.tv.material3.LocalTextStyle.current
    MaterialTheme(colorScheme = MaterialTheme.colorScheme, shapes = MaterialTheme.shapes, typography = small) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.tv.material3.LocalTextStyle provides base, content = content)
    }
}

/** The stream menu's top: the main account's picture and name (not selectable: the D-pad starts on Close), the clock
 *  on the right. As tall as Home's account card, so the menu starts where it did when that card was there. */
/**
 * Where the side menu's opaque panel starts (window px; +inf = none / see-through). Home stops drawing under it: the
 * menu sits on Home's own window, and every scroll frame redrew the whole of Home (wave, particles, rows) under a panel
 * that hides a third of it. The TV is GPU-bound, so that hidden third was a third of each frame for nothing.
 */
object SideCover {
    var left by androidx.compose.runtime.mutableFloatStateOf(Float.POSITIVE_INFINITY)
    /** Home's right edge to draw up to: 1 px into the panel, so no seam shows at its edge. */
    fun right(width: Float): Float = if (left.isInfinite()) width else (left + 1f).coerceAtMost(width)
}

@Composable
private fun StreamHeader(psnAvatarUrl: String) {
    val main = Accounts.accounts.firstOrNull { Accounts.isMain(it) }
    val name = main?.onlineId ?: Settings.item("acc", 0).value
    val avatar = main?.avatarUrl?.ifBlank { null } ?: psnAvatarUrl
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Avatar(avatar, name, 52.dp)
        Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (com.metallic.chiaki.cloudpadui.data.HomeLayout.clock) MenuClock()
    }
}

/** The side menu's clock: the time, as Home's top bar shows it, refreshed on the minute. */
@Composable
private fun MenuClock() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000L - now % 60_000L + 50L)
        }
    }
    val fmt = com.metallic.chiaki.cloudpadui.data.HomeLayout
    val time = remember(now, fmt.clock24h, fmt.clockAmPm) { fmt.clockText(now) }
    val phone = LocalPhone.current != null
    // exactly Home's top bar clock: the time only (a date under it broke the bar's line), 24 sp, the same weight
    // (Debug "Preview: clock weight"), centred on the buttons' line by the row
    val weight = when (com.metallic.chiaki.cloudpadui.data.DebugFlags.clockWeight) {
        1 -> FontWeight.W500; 2 -> FontWeight.W600; 3 -> FontWeight.W700; else -> FontWeight.Normal
    }
    // centred on the buttons' midline: Android's font padding (extra space above the text) sat the digits low next to them
    // 12 dp in from the bar's right end (4 sat it too close to the panel's edge)
    Text(time, fontSize = byPhone(24.sp, 22.sp), fontWeight = if (phone) FontWeight.W500 else weight, color = Palette.Text, maxLines = 1,
        modifier = if (phone) Modifier.padding(start = 8.dp) else Modifier.padding(end = 12.dp),
        style = androidx.compose.ui.text.TextStyle(
            platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.Both)))
}

/* ---------------- root page ---------------- */

@Composable
private fun RootPage(first: FocusRequester, controllers: List<ControllerUi>, psnAvatarUrl: String, onCat: (SCat) -> Unit, onPad: ((ControllerUi) -> Unit)?, onToast: (String) -> Unit,
                     onAddAccount: () -> Unit, onAssign: (ControllerUi) -> Unit, stream: StreamMenu? = null, shown: Boolean = true,
                     startAtTop: Boolean = false) {
    // a kept menu, hidden: back to the top for the next open
    val onPhone = LocalPhone.current != null
    val listState = androidx.tv.foundation.lazy.list.rememberTvLazyListState()
    LaunchedEffect(shown) { if (!shown) runCatching { listState.scrollToItem(0) } }
    TvLazyColumn(
        state = listState,
        // a phone held sideways is low: a selected row goes to its middle, so the first card leaves the top bar in view
        pivotOffsets = if (onPhone) androidx.tv.foundation.PivotOffsets(0.5f, 0.5f) else androidx.tv.foundation.PivotOffsets(),
        // the rows scroll right to the panel's bottom edge (under the fade) instead of being clipped by a hard edge
        // 20 dp above it; the bottom padding lets the last row rise clear of the fade
        // 28 dp above the top bar (it hugged the panel's top edge at 20)
        // the side margin inside the list (not around it): a list clips at its edges, and the selector ring sits 5 dp
        // outside a row
        contentPadding = byPhone(PaddingValues(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 72.dp), PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 34.dp)),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // the time (Settings > Home > Clock), top right. The account card (accounts, which controller plays as whom) is a
        // Home side menu thing: mid-stream, players just swap controllers in their hands
        // only while streaming: on Home the top bar already shows it
        // the top bar (picture, Friends, clock) on Home and in the stream menu alike
        item {
            Header(controllers, psnAvatarUrl, onAddAccount, onAssign, inStream = stream != null, onToast = onToast,
                first = if (stream == null && controllers.isEmpty() && startAtTop) Modifier.focusRequester(first) else Modifier)
        }
        // order: the cards first (this stream's Close + Trophies / control center, then the controllers - their
        // battery is visible as soon as the menu opens), then the plain rows (stream picture, settings): the old
        // card / rows / card / rows zig-zag read as unorganised. The top block is titled "Game" (cloud: Close + Trophies)
        // or "Console" (Remote Play: Close + control center)
        if (stream != null) {
            item { SectionTitle(if (stream.consoleKind != null) "Console" else "Game") }
            item { CloseStreamCard(stream, Modifier.focusRequester(first)) }
            // 12 dp between the stream's cards (the list's 10 plus this 2; picked from 10-18): at 10 the selector ring,
            // 5 dp outside a card, nearly touched the next one
            val cardGap = Modifier.padding(top = 2.dp)
            stream.trophies?.takeIf { !it.unavailable }?.let { t -> item { Box(cardGap) { TrophiesCard(t) } } }
            // a full 100 dp card like Close / Trophies / Saved data: as a settings row it was about half their height
            stream.controlCenter?.let { cc -> item { Box(cardGap) { GameActionCard(cc) } } }
            // the game's own screens (PS Now PS4: Saved data): full cards, the Close / Trophies cards' 100 dp
            stream.gameActions.forEach { a -> item { Box(cardGap) { GameActionCard(a) } } }
        }
        // on a phone the stream's picture comes before the controllers
        val picture: androidx.tv.foundation.lazy.list.TvLazyListScope.() -> Unit = {
            if (stream != null && stream.picture.isNotEmpty()) {
                item { SectionTitle("Stream") }
                item {
                    Column(Modifier.sideCardLook()) {
                        PictureQuality(stream.picture, onToast)
                        stream.audio3d?.let { Divider1(); SettingRow(it, onToast) }
                        stream.overlay?.let { Divider1(); SettingRow(it, onToast) }
                        stream.touchControls.forEach { Divider1(); SettingRow(it, onToast) }
                    }
                }
            }
        }
        if (onPhone) picture()
        item { SectionTitle("Controllers") }
        if (controllers.isEmpty()) item {
            Text("No game controllers connected", color = Palette.Text2, modifier = Modifier.padding(14.dp))
        }
        itemsIndexed(controllers) { i, p ->
            ControllerCard(p, defaultOpen = i == 0 && stream == null,
                modifier = if (i == 0 && stream == null) Modifier.focusRequester(first) else Modifier, onToast = onToast, onOpen = onPad?.let { open -> { open(p) } })
        }
        if (!onPhone) picture()
        item { SectionTitle("Settings") }
        item {
            Column(Modifier.sideRowsLook()) {
                // "Controller audio" (speaker / headphone volume, mic) lives in each expanded controller card; "While
                // streaming" (overlay) is in the stream sidebar itself
                // "pic" held only adaptive frame pacing (+ reset): always off now, the vsync / frame-timeline pacer is better
                // Diagnostics + Debug are listed again (last) while the two-pad controller audio is being tested
                // "cat" (the PS4 / PS3 Game Catalog) lives inside Cloud ("lib"): one Cloud entry
                val cats = Settings.cats.filter { it.id !in setOf("aud", "ovl", "pic", "cat") &&
                    (it.id != "dbx" || com.metallic.chiaki.cloudpadui.data.DebugFlags.debugMenuVisible) }
                cats.forEachIndexed { i, c ->
                    // no stream card and no controller card (a TV remote only): something else has to take the menu's
                    // focus, or the remote kept driving the screen behind it. On opening that's the profile button (the
                    // first row scrolled the menu down, the profile out of view); back from a page, the first row
                    CatRow(c, onClick = { onCat(c) },
                        modifier = if (i == 0 && stream == null && controllers.isEmpty() && !startAtTop) Modifier.focusRequester(first) else Modifier)
                    if (i < cats.size - 1) Divider1()
                }
            }
        }
    }
}

/** Account header: the main (signed-in) account; the menu lists every saved account, "Add account" (QR sign-in popup)
 *  and which account each connected controller belongs to (opens the "Who's playing?" popup). */
@OptIn(ExperimentalTvMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun Header(
    controllers: List<ControllerUi>, psnAvatarUrl: String,
    onAddAccount: () -> Unit, onAssign: (ControllerUi) -> Unit,
    inStream: Boolean = false, onToast: (String) -> Unit = {},
    /** the profile button's: the menu's opening focus, when it starts there */
    first: Modifier = Modifier
) {
    var menuOpen by remember { mutableStateOf(false) }
    var friendsOpen by remember { mutableStateOf(SidebarRequest.friends) }
    // opened from Home's Online Friends widget: Friends open at once, and the list scrolled up to them (the focus
    // starts on the controller card below, which kept the list scrolled down past the opened Friends)
    val headerView = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    var showFriends by remember { mutableStateOf(SidebarRequest.friends) }
    LaunchedEffect(SidebarRequest.friends) {
        if (SidebarRequest.friends) { friendsOpen = true; menuOpen = false; SidebarRequest.friends = false; showFriends = true }
    }
    LaunchedEffect(showFriends) {
        if (!showFriends) return@LaunchedEffect
        // after the Friends rows have unfolded (and the focus has settled), twice in case the first landed mid-animation
        repeat(2) { kotlinx.coroutines.delay(if (it == 0) 350 else 300); runCatching { headerView.bringIntoView() } }
        showFriends = false
    }
    val headerContext = androidx.compose.ui.platform.LocalContext.current
    // your status as PSN has it, for the picture's dot and Appear as
    LaunchedEffect(Unit) { OnlineStatus.refresh(headerContext) }
    // who's online, fresh from PSN when the menu opens and when Friends opens (the Home list could be minutes old)
    LaunchedEffect(friendsOpen) { HomeWidgetData.refreshFriends(com.metallic.chiaki.common.Preferences(headerContext)) }
    // and the party invitations: one PSN didn't push (or that came while the connection was down) is there when you look
    LaunchedEffect(friendsOpen) { com.metallic.chiaki.cloudpadui.data.PartyVoice.refreshInvites(headerContext, announce = false) }
    val chev by animateFloatAsState(if (menuOpen) 180f else 0f, tween(220), label = "acctchev")
    val main = Accounts.accounts.firstOrNull { Accounts.isMain(it) }
    val mainName = main?.onlineId ?: Settings.item("acc", 0).value
    val mainAvatar = main?.avatarUrl?.ifBlank { null } ?: psnAvatarUrl

    // online friends for the badge and the Friends menu (Home's widget loads them; the stream menu reuses that list)
    val online = HomeWidgetData.friends?.filter { it.isOnline }.orEmpty()
    Column(Modifier.bringIntoViewRequester(headerView).padding(bottom = byPhone(4.dp, 0.dp))) {
        // the top bar, the same on Home and in the stream menu: the picture (widens to the name, opens the accounts) and
        // Friends (widens to its name, opens voice chat and who's online; a green badge counts who's online while it's
        // closed), the clock on the right
        // a long name (PSN's go up to 16 letters) leaves no room for the Friends label between it and the clock: it ran
        // into the clock. Friends then stays a round button while it's open (measured, not a letter count: "WWWW" is wider)
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val density = androidx.compose.ui.platform.LocalDensity.current
            val base = androidx.tv.material3.LocalTextStyle.current
            val clockOn = com.metallic.chiaki.cloudpadui.data.HomeLayout.clock
            val phone = LocalPhone.current != null
            // held upright the phone's status bar has the time already: the two buttons start the line instead
            val upright = LocalPhone.current?.wide == false
            val friendsFits = !phone && remember(mainName, maxWidth, clockOn, density) {
                fun w(t: String, size: Int, weight: FontWeight) = with(density) {
                    measurer.measure(t, base.copy(fontSize = size.sp, fontWeight = weight), maxLines = 1).size.width.toDp()
                }
                val name = 50.dp + 5.dp + minOf(w(mainName, 15, FontWeight.W500), 150.dp) + 6.dp + 14.dp + 14.dp
                val friends = 50.dp + 5.dp + w("Friends", 15, FontWeight.W500) + 16.dp
                val clock = if (clockOn) w("00:00", 24, FontWeight.W600) + 12.dp + 10.dp else 0.dp
                8.dp + name + 10.dp + friends + 10.dp + clock + 6.dp <= maxWidth
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = byPhone(4.dp, 2.dp), bottom = byPhone(12.dp, 2.dp)),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val clock = com.metallic.chiaki.cloudpadui.data.HomeLayout.clock
                if (phone && !upright) { if (clock) MenuClock(); Spacer(Modifier.weight(1f)) }
                // the picture always shows the name (a lone round picture left the bar looking empty); pressing it opens the accounts
                TopChip(expanded = !phone || (upright && !inStream), label = mainName, badge = null, modifier = first,
                    onClick = { menuOpen = !menuOpen; if (menuOpen) friendsOpen = false },
                    // always showing the name, it read as a label: the chevron says it opens (and flips while open)
                    trailing = {
                        Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp).graphicsLayer { rotationZ = 90f + chev },
                            tint = Palette.Text2)
                    }) {
                    // 38 dp inside the 48 dp button, the name beside it: filling it, the selector ring sat on the photo
                    Box(Modifier.size(topChipHeight()), contentAlignment = Alignment.Center) {
                        Avatar(mainAvatar, mainName, byPhone(40.dp, if (upright) 38.dp else 36.dp))
                        // your status (Appear as) on the picture's bottom right, ringed in the chip's colour; kept inside
                        // the round button (it clips)
                        // 8 dp, centred on the picture's edge (it covered too much of the photo, sitting inside it at 10 dp)
                        Box(Modifier.align(Alignment.TopStart).offset(x = byPhone(32.9.dp, if (upright) 28.4.dp else 26.8.dp), y = byPhone(32.9.dp, if (upright) 28.4.dp else 26.8.dp)).size(11.dp).clip(RoundedCornerShape(50))
                            .background(Palette.Card).padding(1.5.dp), contentAlignment = Alignment.Center) {
                            // the icons keep a margin on their 24-grid: drawn at 15 dp so the status fills the 8 dp dot
                            PresenceIcon(OnlineStatus.current, Modifier.requiredSize(15.dp))
                        }
                    }
                }
                TopChip(expanded = friendsOpen && friendsFits, label = "Friends", badge = online.size.takeIf { it > 0 && !friendsOpen },
                    onClick = { friendsOpen = !friendsOpen; if (friendsOpen) menuOpen = false }) {
                    // drawn (not the vector): in the stream menu its back face jumps out as the buddy (FriendsBuddy)
                    FriendsIcon(Modifier.size(byPhone(21.dp, if (upright) 19.dp else 18.dp)), Palette.Text)
                }
                if (!phone || upright) Spacer(Modifier.weight(1f))
                // where the clock starts: the Friends buddy's hops along the bar stop short of it
                if (clock && !phone) {
                    DisposableEffect(Unit) { onDispose { BuddyStage.clockLeft = null } }
                    Box(Modifier.onGloballyPositioned { BuddyStage.clockLeft = it.boundsInRoot().left }) { MenuClock() }
                }
            }
        }
        AnimatedVisibility(friendsOpen) {
            Column(Modifier.foldingRows(friendsOpen)) {
                // the party you're in first, then who's online, then the audio input (it was on top)
                // the party you're in: voice status, mute, leave
                val party = com.metallic.chiaki.cloudpadui.data.PartyVoice
                if (party.inParty) {
                    SectionTitle("Party")
                    Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                        val n = party.members.size.coerceAtLeast(1)
                        // the voice status is information, not a button: no chevron, not focusable
                        StatusRow(when (party.status) {
                            com.metallic.chiaki.cloudpadui.data.PartyVoice.Status.Connected -> "Voice chat on  ·  $n ${if (n == 1) "member" else "members"}"
                            else -> "Connecting voice chat..."
                        }, Ic.ctlHeadphones)
                        Divider1()
                        // the mic as a switch, its icon crossed out while muted
                        val myLevel = party.levels[com.metallic.chiaki.cloudpadui.data.Accounts.mainId] ?: 0f
                        SwitchRow("Microphone", if (party.muted) com.pylux.stream.R.drawable.ic_microphone_off else com.pylux.stream.R.drawable.ic_microphone,
                            on = !party.muted, extra = { if (!party.muted) TalkBars(myLevel) }) {
                            party.toggleMute(); onToast(if (party.muted) "Microphone muted" else "Microphone on")
                        }
                        // friends' voices from the controller speaker (not offered with headphones: they hear it there)
                        val vop = com.metallic.chiaki.cloudpadui.data.VoiceOnPad
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        if (vop.padConnected() && !vop.headphones()) {
                            Divider1()
                            SwitchRow("Voice on controller speaker", Ic.ctlSpeaker, on = vop.enabled) {
                                vop.set(ctx, !vop.enabled)
                                onToast(if (vop.enabled) "Voice chat plays on the controller" else "Voice chat plays on this device")
                            }
                        }
                        // who's in it, as the PS App lists them (you are the row above)
                        party.members.filter { !it.me }.forEach { m ->
                            Divider1()
                            val friend = HomeWidgetData.friends?.firstOrNull { it.accountId == m.accountId }
                            PartyMemberRow(m.onlineId, friend?.avatarUrl.orEmpty(), party.levels[m.accountId] ?: 0f, m.micOn)
                        }
                        Divider1()
                        GoRow("Leave party") { party.leave(onToast) }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                // invitations PSN pushed (or that were waiting when the app opened): selecting one joins that party
                if (!party.inParty && party.invites.isNotEmpty()) {
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    SectionTitle("Party invitations")
                    Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                        party.invites.forEachIndexed { i, inv ->
                            GoRow("Join ${inv.fromName}'s party", Ic.friends) { onToast("Joining ${inv.fromName}'s party..."); party.joinInvite(ctx, inv, onToast) }
                            Divider1()
                            GoRow("Dismiss") { party.dismissInvite(inv); onToast("Invitation dismissed") }
                            if (i < party.invites.size - 1) Divider1()
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                SectionTitle("Online")
                if (online.isEmpty()) Text("No friends online", style = MaterialTheme.typography.bodySmall, color = Palette.Text2,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                else Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                    online.forEachIndexed { i, f ->
                        FriendRow(f, onToast, mainName, mainAvatar)
                        if (i < online.size - 1) Divider1()
                    }
                }
                Spacer(Modifier.height(10.dp))
                // the mic (Remote Play): on / off, the same switch as Settings, under its own heading (it sat right
                // against the top bar)
                val mic = remember { Settings.cats.flatMap { it.items }.firstOrNull { it.title == "Microphone" } }
                if (mic != null) {
                    SectionTitle("Audio input")
                    Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                        ToggleRow(mic, com.pylux.stream.R.drawable.ic_microphone)
                        // switched on: Android's permission, if it was never given (nothing asked for it, so the switch did nothing)
                        val micOn = mic.v == 1
                        val micAsked = remember { booleanArrayOf(micOn) }
                        LaunchedEffect(micOn) {
                            // in a stream the stream asks (and turns it on); here it is for the next one
                            if (micOn && !micAsked[0] && !inStream && !com.metallic.chiaki.cloudpadui.data.MicPermission.ask(headerContext))
                                onToast("Allow the microphone in Android's settings to use it")
                            micAsked[0] = micOn
                        }
                        Divider1()
                        MicInputRow(onToast)
                        // the Bluetooth audio device connected now, as detected (headphones switch the console's audio to
                        // headphones); selecting it switches how it's treated, remembered for that device
                        com.metallic.chiaki.cloudpadui.data.AudioDevices.btOutput?.let { bt ->
                            Divider1()
                            // the icon follows what it's treated as (it stayed the headphones after switching to speaker)
                            GoRow("${bt.name}  ·  ${if (bt.headphones) "Headphones" else "Speaker"}${if (bt.overridden) "" else " (detected)"}",
                                if (bt.headphones) Ic.ctlHeadphones else Ic.ctlSpeaker) {
                                com.metallic.chiaki.cloudpadui.data.AudioDevices.setOverride(bt.address, !bt.headphones)
                                onToast("${bt.name}: treated as ${if (!bt.headphones) "headphones" else "a speaker"}")
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(menuOpen) {
            // same structure as the Settings section: heading, then a rounded card of rows with dividers
            Column(Modifier.foldingRows(menuOpen)) {
                // how friends see you (the PS App's Online status): opens its choices beside it, like Input
                SectionTitle("Online status")
                Column(Modifier.padding(top = 10.dp).sideRowsLook()) { AppearAsRow(onToast) }
                Spacer(Modifier.height(10.dp))
                SectionTitle("Accounts")
                Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                    Accounts.accounts.forEach { a ->
                        // profiles: tapping another saved account switches to it (own consoles, cloud games, PS Plus)
                        AccountRow(a.onlineId, a.avatarUrl, if (Accounts.isMain(a)) "Current profile" else "Tap to switch, hold to remove",
                            onHold = if (Accounts.isMain(a)) null else ({ (headerContext as? android.app.Activity)?.let { act -> confirmAccountRemoval(act, a) } })) {
                            if (!Accounts.isMain(a)) (headerContext as? android.app.Activity)?.let { act -> confirmProfileSwitch(act, a) }
                        }
                        Divider1()
                    }
                    AccountRow("Add account", "", if (PhoneUi.active) "Sign in with PS App" else "Sign in with a QR code", plus = true, onClick = onAddAccount)
                }
                // which controller plays as whom: a Home thing (mid-stream, players swap controllers in their hands)
                if (controllers.isNotEmpty() && !inStream) {
                    Spacer(Modifier.height(10.dp))
                    SectionTitle("Assign controllers")
                    Column(Modifier.padding(top = 10.dp).sideRowsLook()) {
                        controllers.forEachIndexed { i, p ->
                            val who = Accounts.accountFor(p.descriptor)?.onlineId ?: "Unassigned"
                            AssignRow(p, who) { onAssign(p) }
                            if (i < controllers.size - 1) Divider1()
                        }
                    }
                }
            }
        }
    }
}

/** The picture and Friends buttons: on a phone held upright a little bigger, the narrow sideways menu's stay small. */
@Composable
private fun topChipHeight() = byPhone(50.dp, if (LocalPhone.current?.wide == false) 44.dp else 42.dp)

/** A round top bar button (48 dp, the menu's header): [leading] sits in the circle; while [expanded] it widens to show [label]. [badge]: a
 *  green count on its bottom right, hidden while it's open. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TopChip(expanded: Boolean, label: String, badge: Int?, onClick: () -> Unit,
                    modifier: Modifier = Modifier,
                    trailing: (@Composable () -> Unit)? = null, leading: @Composable () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val h = topChipHeight()
    val upright = LocalPhone.current?.wide == false
    val shownBadge = remember { intArrayOf(0) }
    if (badge != null) shownBadge[0] = badge
    Box {
        Surface(
            onClick = onClick,
            modifier = modifier.height(h).then(if (LocalPhone.current != null) Modifier.sideCardLook(h / 2) else Modifier).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)),
                contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(h).clip(RoundedCornerShape(50)), contentAlignment = Alignment.Center) { leading() }
                androidx.compose.animation.AnimatedVisibility(
                    visible = expanded,
                    enter = androidx.compose.animation.expandHorizontally(tween(280)) + androidx.compose.animation.fadeIn(tween(220)),
                    exit = androidx.compose.animation.shrinkHorizontally(tween(240)) + androidx.compose.animation.fadeOut(tween(160))
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, fontSize = byPhone(15.sp, if (upright) 13.5.sp else 13.sp), fontWeight = FontWeight.W500, color = Palette.Text, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 5.dp, end = if (trailing != null) 6.dp else 16.dp).widthIn(max = byPhone(150.dp, if (LocalPhone.current?.wide == false) 160.dp else 112.dp)))
                        if (trailing != null) Box(Modifier.padding(end = 14.dp)) { trailing() }
                    }
                }
            }
        }
        // 15 dp (was 19) on the button's corner, and gone while it's selected: the selector's ring ran right over it
        androidx.compose.animation.AnimatedVisibility(
            visible = badge != null && !expanded && !focused,
            modifier = Modifier.align(Alignment.TopStart).offset(x = byPhone(33.dp, if (upright) 29.3.dp else 28.dp), y = byPhone(33.dp, if (upright) 29.3.dp else 28.dp)),
            enter = androidx.compose.animation.fadeIn(tween(180)) + androidx.compose.animation.scaleIn(tween(220), initialScale = 0.6f),
            exit = androidx.compose.animation.fadeOut(tween(140))
        ) {
            Box(Modifier.size(15.dp).clip(RoundedCornerShape(50)).background(Palette.Bg).padding(1.5.dp)
                .clip(RoundedCornerShape(50)).background(Palette.Green), contentAlignment = Alignment.Center) {
                // the theme's letter spacing goes after the digit and pushed it 1 px left on the TV
                Text("${shownBadge[0]}", fontSize = 8.sp, letterSpacing = 0.sp, fontWeight = FontWeight.W700, color = Color(0xFF08200F))
            }
        }
        PsFocusRing(focused, h / 2, inset = 0.dp, outset = 5.dp)
    }
}

/** Which microphone voice chat uses: selecting it lists the ones connected now beside it, the current one checked.
 *  Bluetooth headphones' mic puts them in call mode while it's on (lower music quality, as on a phone call). */
@Composable
private fun MicInputRow(onToast: (String) -> Unit) {
    val ad = com.metallic.chiaki.cloudpadui.data.AudioDevices
    var open by remember { mutableStateOf(false) }
    var rowW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 10.dp.roundToPx() }
    // Automatic says what it uses: this device's mic on a phone or tablet, Android's default on a TV
    val autoLabel = if (com.metallic.chiaki.cloudpadui.data.Device.isTv(androidx.compose.ui.platform.LocalContext.current)) "Automatic" else "Automatic (this device)"
    val current = ad.inputs.firstOrNull { it.key == ad.chosen }?.name ?: autoLabel
    Box(Modifier.onSizeChanged { rowW = it.width }) {
        GoRow("Input  ·  $current", Ic.ctlHeadphones) { open = !open }
        SidePopup(open,
            // the side menu is on the screen's right edge: open to its left, over Home (to the right it ran off the screen)
            offset = popupOffset(200.dp, gap),
            onDismissRequest = { open = false },
        ) {
            PopupGlide {
                val first = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                val options = listOf(ad.AUTO to autoLabel) + ad.inputs.map { it.key to it.name }
                Column(Modifier.popupReveal().width(200.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Card)) {
                    options.forEachIndexed { i, (key, name) ->
                        Box(if (i == 0) Modifier.focusRequester(first) else Modifier) {
                            GoRow(name, checked = key == ad.chosen, picker = true) {
                                ad.choose(key); open = false
                                onToast(if (key == ad.AUTO) "Microphone: automatic" else "Microphone: $name")
                            }
                        }
                        if (i < options.size - 1) Divider1()
                    }
                }
            }
        }
    }
}

/** Room around a side popup's card for the selector: its ring sits 5 dp outside a row, and the popup's window ends
 *  where its content does (the ring was cut off above the first row and below the last). */
private val PopupPad = 8.dp

/** A side popup's rows under their own gliding selector, as the menu's: drawn above the card, so the card's rounded clip
 *  doesn't cut it (each row drawing its own ring inside the card lost its top and bottom). */
@Composable
internal fun PopupGlide(content: @Composable () -> Unit) {
    GlideHost(Modifier.padding(PopupPad), touch = false, screenScaled = true) { content() }
}

/** Where a side popup [width] wide goes: [gap] to the left of the side menu's edge (not of its row, which sits 16 dp in),
 *  top aligned with its row (its padding allowed for). */
@Composable
private fun popupOffset(width: androidx.compose.ui.unit.Dp, gap: Int): androidx.compose.ui.unit.IntOffset {
    val d = androidx.compose.ui.platform.LocalDensity.current
    val pad = with(d) { PopupPad.roundToPx() }
    val menuInset = with(d) { 16.dp.roundToPx() }
    // a phone has no room beside its menu: over the row, at the menu's right, just under the row's top
    LocalPhone.current?.let { p ->
        val rowW = if (p.wide) 352.dp else minOf(p.w - 40.dp, 460.dp) - 28.dp
        return androidx.compose.ui.unit.IntOffset(with(d) { (rowW - width - PopupPad).roundToPx() }, with(d) { 40.dp.roundToPx() })
    }
    return androidx.compose.ui.unit.IntOffset(-(with(d) { width.roundToPx() } + gap + menuInset + pad), -pad)
}

/** A side popup (Input, Appear as, a friend's actions) opening like the app's other popups: fading in over 220 ms
 *  while growing from 96% over 260 ms, decelerating; from its top right, the side next to the row that opened it (they open to the menu's left).
 *  (A Compose Popup has no animation of its own: it just appeared.) */
private fun Modifier.popupReveal(): Modifier = this   // the reveal is SidePopup's now (it plays both ways)

/** A side popup beside its row, left of the side menu: fades and scales in as before, and now back out when it closes
 *  (it used to vanish at once). It stays up until its exit has played. */
@Composable
internal fun SidePopup(open: Boolean, offset: androidx.compose.ui.unit.IntOffset, onDismissRequest: () -> Unit,
                      /** the corner it grows from: its top right by default (it opens left of the side menu) */
                      origin: androidx.compose.ui.graphics.TransformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f),
                      content: @Composable () -> Unit) {
    val state = remember { androidx.compose.animation.core.MutableTransitionState(false) }
    state.targetState = open
    if (!state.currentState && !state.targetState) return
    // the app's own scale (1280 wide): a popup's window goes back to the screen's, a third bigger on the TV
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.ui.window.Popup(
        alignment = Alignment.TopStart, offset = offset, onDismissRequest = onDismissRequest,
        properties = androidx.compose.ui.window.PopupProperties(focusable = open)
    ) {
        androidx.compose.animation.AnimatedVisibility(
            visibleState = state,
            enter = androidx.compose.animation.fadeIn(tween(220, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) +
                androidx.compose.animation.scaleIn(tween(260, easing = androidx.compose.animation.core.LinearOutSlowInEasing), 0.96f, origin),
            exit = androidx.compose.animation.fadeOut(tween(160, easing = androidx.compose.animation.core.FastOutLinearInEasing)) +
                androidx.compose.animation.scaleOut(tween(180, easing = androidx.compose.animation.core.FastOutLinearInEasing), 0.96f, origin)
        ) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density) { content() }
        }
    }
}

/** What you appear as to friends, on PSN (OnlineStatusApi: the PS App's userSettings calls). Read when the side menu
 *  opens (at most once a minute); changed from Appear as. */
internal object OnlineStatus {
    var current by mutableStateOf(PresenceKind.Online)
    private var readAt = 0L
    private val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Another profile: its own status is read when the menu opens. */
    fun reset() { current = PresenceKind.Online; readAt = 0L }

    /** PSN's status into [current] (skipped if read under a minute ago or a change is on its way). */
    fun refresh(ctx: android.content.Context) {
        val epoch = Accounts.epoch
        val now = android.os.SystemClock.elapsedRealtime()
        if (readAt != 0L && now - readAt < 60_000L) return
        readAt = now
        val app = ctx.applicationContext
        io.launch {
            val k = com.metallic.chiaki.cloudpadui.data.OnlineStatusApi.current(app) ?: run { if (epoch == Accounts.epoch) readAt = 0L; return@launch }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { if (epoch == Accounts.epoch) current = k }
        }
    }

    /** Shows [k] at once and sends it; back to what it was if PSN refuses. [done] gets the result on the main thread. */
    fun set(ctx: android.content.Context, k: PresenceKind, done: (Boolean) -> Unit) {
        val before = current
        current = k
        readAt = android.os.SystemClock.elapsedRealtime()
        val app = ctx.applicationContext
        val epoch = Accounts.epoch
        io.launch {
            val ok = com.metallic.chiaki.cloudpadui.data.OnlineStatusApi.set(app, k)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (epoch != Accounts.epoch) return@withContext
                if (!ok) current = before
                done(ok)
            }
        }
    }
}

private fun presenceLabel(k: PresenceKind) = when (k) {
    PresenceKind.Online -> "Online"; PresenceKind.Busy -> "Busy"; PresenceKind.Offline -> "Appear offline"
}

/** "Appear as": selecting it lists Online, Busy and Appear offline beside it, the current one checked (as Input). */
@Composable
private fun AppearAsRow(onToast: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var rowW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 10.dp.roundToPx() }
    val cur = OnlineStatus.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Box(Modifier.onSizeChanged { rowW = it.width }) {
        GoRow("Appear as  ·  ${presenceLabel(cur)}", leading = {
            // 30 dp with a smaller dot (the dot read too big next to a small face)
            if (cur == PresenceKind.Online) FaceIcon(FaceKind.Online, Modifier.fillMaxSize(), dotScale = 0.8f)
            else PresenceIcon(cur, Modifier.fillMaxSize())
        }, tall = true, leadingSize = 30.dp) { open = !open }
        SidePopup(open,
            // the side menu is on the screen's right edge: open to its left, over Home (to the right it ran off the screen)
            offset = popupOffset(190.dp, gap),
            onDismissRequest = { open = false },
        ) {
            PopupGlide {
                val first = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                val options = PresenceKind.values().toList()
                Column(Modifier.popupReveal().width(190.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Card)) {
                    options.forEachIndexed { i, k ->
                        Box(if (i == 0) Modifier.focusRequester(first) else Modifier) {
                            GoRow(presenceLabel(k), checked = k == cur, picker = true,
                                leading = { PresenceIcon(k, Modifier.fillMaxSize()) }) {
                                open = false
                                if (k != cur) OnlineStatus.set(ctx, k) { ok ->
                                    onToast(if (ok) "You now appear " + when (k) { PresenceKind.Online -> "online"; PresenceKind.Busy -> "busy"; PresenceKind.Offline -> "offline" }
                                        else "Couldn't change your online status. Try again")
                                }
                            }
                        }
                        if (i < options.size - 1) Divider1()
                    }
                }
            }
        }
    }
}

/** An online friend: selecting it opens what you can do beside it (FriendActions): join their game on your PS5, invite
 *  them to yours, their profile. Join and invite run in the app's own scope, so closing the menu doesn't stop them. */
@Composable
private fun FriendRow(f: com.metallic.chiaki.friends.Friend, onToast: (String) -> Unit, myName: String, myAvatar: String) {
    var open by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf(false) }
    var rowW by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val gap = with(androidx.compose.ui.platform.LocalDensity.current) { 10.dp.roundToPx() }
    val profileGap = with(androidx.compose.ui.platform.LocalDensity.current) { 28.dp.roundToPx() }
    // what the popup shows, held while it closes (closing resets [profile] at once, which swapped the card mid-fade)
    var shownProfile by remember { mutableStateOf(false) }
    var rowY by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val profileTop = with(androidx.compose.ui.platform.LocalDensity.current) { 28.dp.roundToPx() }
    if (open) shownProfile = profile
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Box(Modifier.onSizeChanged { rowW = it.width }.onGloballyPositioned { rowY = it.positionInWindow().y.toInt() }) {
        // playing: the console's icon, then the game (no "Playing" word)
        AccountRow(f.onlineId, f.avatarUrl, if (f.currentGame.isNotBlank()) f.currentGame else "Online",
            subIcon = if (f.currentGame.isNotBlank()) Ic.platform(f.currentPlatform.uppercase().ifBlank { "PS5" }) else null) { open = !open; profile = false }
        SidePopup(open,
            // the side menu is on the screen's right edge: open to its left, over Home (to the right it ran off the screen)
            // the profile further out (it sat right against the menu) and from the menu's top area
            // the profile from near the screen's top (it's tall: from its row it ran off the bottom), the actions beside the row
            offset = if (shownProfile) popupOffset(340.dp, profileGap).let { androidx.compose.ui.unit.IntOffset(it.x, profileTop - rowY) }
                else popupOffset(220.dp, gap),
            onDismissRequest = { open = false; profile = false },
        ) {
            // its own window: the screen's gliding selector can't place itself in it, so the actions get their own
            // in a popup host too, so the menu's selector hides while it's open (it has no selectable rows of its own yet)
            if (shownProfile) PopupGlide { FriendProfileCard(f, myName, myAvatar) }
            else PopupGlide {
                val first = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                val party = com.metallic.chiaki.cloudpadui.data.PartyVoice
                val actions = buildList {
                    if (f.currentGame.isNotBlank()) add("Join game")
                    add("Invite to my game"); add("View profile")
                    if (party.inParty) add("Invite to party") else { add("Start party"); add("Join party") }
                }
                Column(Modifier.popupReveal().width(220.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Card)) {
                    actions.forEachIndexed { i, a ->
                        Box(if (i == 0) Modifier.focusRequester(first) else Modifier) {
                            GoRow(a) {
                                when (a) {
                                    "Join game" -> { open = false; onToast("Joining ${f.onlineId}..."); FriendActionRunner.run({ com.metallic.chiaki.cloudpadui.data.FriendActions.joinGame(ctx, f) }, onToast) }
                                    "Invite to my game" -> { open = false; FriendActionRunner.run({ com.metallic.chiaki.cloudpadui.data.FriendActions.inviteToGame(ctx, f) }, onToast) }
                                    "View profile" -> profile = true
                                    "Start party" -> { open = false; onToast("Starting a party with ${f.onlineId}..."); party.start(ctx, f.accountId, onToast) }
                                    "Join party" -> { open = false; onToast("Joining ${f.onlineId}'s party..."); party.joinFriend(ctx, f.accountId, onToast) }
                                    "Invite to party" -> { open = false; party.invite(f.accountId, onToast) }
                                }
                            }
                        }
                        if (i < actions.size - 1) Divider1()
                    }
                }
            }
        }
    }
}

/** Runs a friend action in the app's own scope (it outlives the side menu) and hands its line back on the main thread. */
private object FriendActionRunner {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    fun run(work: suspend () -> String, done: (String) -> Unit) { scope.launch { done(runCatching { work() }.getOrElse { "Something went wrong. Try again" }) } }
}

/** A friend's profile beside their row: picture, name, what they're doing, and their trophy level and counts (PSN). */
@Composable
private fun FriendProfileCard(f: com.metallic.chiaki.friends.Friend, myName: String, myAvatar: String) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var trophies by remember { mutableStateOf<com.metallic.chiaki.trophy.model.TrophyAccountSummary?>(null) }
    var recent by remember { mutableStateOf<List<com.metallic.chiaki.trophy.model.TrophyTitleSummary>>(emptyList()) }
    var mineById by remember { mutableStateOf<Map<String, com.metallic.chiaki.trophy.model.TrophyTitleSummary>>(emptyMap()) }
    var theirAll by remember { mutableStateOf<List<com.metallic.chiaki.trophy.model.TrophyTitleSummary>>(emptyList()) }
    var shared by remember { mutableStateOf<List<com.metallic.chiaki.trophy.SharedGameComparison>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    // their summary, their games (newest first: the 4 latest show here, all of them match against yours for Compare) and
    // your own list (cached), side by side
    LaunchedEffect(f.accountId) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val prefs = com.metallic.chiaki.common.Preferences(ctx)
            val token = runCatching { com.metallic.chiaki.trophy.PsnTrophyTokenManager(prefs).getValidToken() }.getOrNull()
            if (token != null) kotlinx.coroutines.coroutineScope {
                val sum = async { runCatching { com.metallic.chiaki.trophy.TrophyService.fetchTrophySummary(token, f.accountId) }.getOrNull() }
                val theirs = async { runCatching { com.metallic.chiaki.trophy.TrophyService.fetchAllTrophyTitles(token, f.accountId) }.getOrNull() }
                val mine = async { runCatching { com.metallic.chiaki.trophy.TrophyRepository(prefs).fetchMyTrophyTitles() }.getOrNull() }
                trophies = sum.await()
                val t = theirs.await().orEmpty(); val m = mine.await().orEmpty()
                recent = t.take(4); theirAll = t
                mineById = m.associateBy { it.npCommunicationId }
                if (t.isNotEmpty() && m.isNotEmpty()) shared = com.metallic.chiaki.trophy.matchSharedGames(m, t)
            }
        }
        loaded = true
    }
    // focusable so the popup holds focus (back closes it)
    Column(Modifier.popupReveal().width(340.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Card).focusable().padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // who: picture, name, online or busy (what they play has its own strip below)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Avatar(f.avatarUrl, f.onlineId, 64.dp)
            Column(Modifier.weight(1f)) {
                Text(f.onlineId, fontSize = 18.sp, fontWeight = FontWeight.W600, color = Palette.Text, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PresenceIcon(if (f.isBusy) PresenceKind.Busy else PresenceKind.Online, Modifier.size(14.dp))
                    Text(if (f.isBusy) "Busy" else "Online", style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                }
            }
        }
        // what they're playing now: the game's icon, name and platform
        // (more room above it: it sat right under the name and picture)
        if (f.currentGame.isNotBlank()) Row(
            Modifier.padding(top = 6.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x0FFFFFFF)).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(9.dp)).background(Color(0xFF26282C))) {
                // Their presence often has no icon. Then the game's from their trophy list (names compared without a
                // platform suffix, or one starting with the other: "Grand Theft Auto V (PlayStation®5)"), and failing that
                // the store's square art for the title id they're playing. Only an exact name match was tried before, so
                // most games showed an empty square
                fun norm(n: String) = versionKey(n).filter { it.isLetterOrDigit() }
                val want = norm(f.currentGame)
                val fromTrophies = theirAll.firstOrNull { t ->
                    val have = norm(t.trophyTitleName)
                    have == want || (want.length >= 4 && have.length >= 4 && (have.startsWith(want) || want.startsWith(have)))
                }?.trophyTitleIconUrl.orEmpty()
                var storeIcon by remember(f.currentTitleId) { mutableStateOf("") }
                LaunchedEffect(f.currentTitleId, f.currentGameIconUrl, fromTrophies) {
                    if (f.currentGameIconUrl.isNotBlank() || fromTrophies.isNotBlank() || f.currentTitleId.isBlank()) return@LaunchedEffect
                    val cid = runCatching { com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(ctx, f.currentTitleId) }.getOrNull()
                        ?: return@LaunchedEffect
                    storeIcon = runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(ctx, cid) }.getOrNull()
                        ?.masterUrl(176, 176).orEmpty()
                }
                val icon = f.currentGameIconUrl.ifBlank { fromTrophies.ifBlank { storeIcon } }
                if (icon.isNotBlank()) AsyncImage(icon, f.currentGame, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            Column(Modifier.weight(1f)) {
                Text("Now playing", fontSize = 11.sp, color = Palette.Text2)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(f.currentGame, fontSize = 14.sp, fontWeight = FontWeight.W500, color = Palette.Text, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    // the console's icon (was a "PS5" text tag)
                    if (f.currentPlatform.isNotBlank()) Icon(painterResource(Ic.platform(f.currentPlatform.uppercase())), f.currentPlatform,
                        Modifier.padding(start = 6.dp).height(14.dp), tint = Palette.Text)
                }
            }
        }
        Divider1()
        val t = trophies
        if (t == null) Text(if (loaded) "Trophies are private or couldn't be read" else "Loading trophies...",
            style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
        else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Trophy level ${t.level}", style = MaterialTheme.typography.bodyMedium, color = Palette.Text, modifier = Modifier.weight(1f))
                Text("${t.progressPercent}%", style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
            }
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                val e = t.earnedTrophies
                listOf(com.pylux.stream.R.drawable.trophy_platinum to e.platinum, com.pylux.stream.R.drawable.trophy_gold to e.gold,
                    com.pylux.stream.R.drawable.trophy_silver to e.silver, com.pylux.stream.R.drawable.trophy_bronze to e.bronze).forEach { (icon, n) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        androidx.compose.foundation.Image(painterResource(icon), null, Modifier.size(22.dp))
                        Text("$n", style = MaterialTheme.typography.bodySmall, color = Palette.Text)
                    }
                }
            }
        }
        // their 4 latest games, their progress against yours
        if (recent.isNotEmpty()) {
            Divider1()
            Text("Recently played", fontSize = 12.sp, color = Palette.Text2)
            // their 4 latest: square icons, their trophy count on a shadow in the corner (as Recently played's)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                recent.forEach { g -> FriendGameTile(g, Modifier.weight(1f)) }
                repeat(4 - recent.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        // every game you both have, full screen
        // A button that looks like one (the dialogs' outlined button, a rounded rectangle here, white with its selector when
        // selected), and selected once it's there: the card itself held the focus, so it never was and showed no selector
        shared?.let { games ->
            val compareReq = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                repeat(10) {
                    androidx.compose.runtime.withFrameNanos { }
                    if (runCatching { compareReq.requestFocus() }.isSuccess) return@LaunchedEffect
                }
            }
            DialogButton("Compare trophies  ·  ${games.size} ${if (games.size == 1) "game" else "games"}", primary = false,
                modifier = Modifier.fillMaxWidth(), icon = Ic.trophy, corner = 10.dp, focusRequester = compareReq) {
                val act = ctx.findActivity() ?: return@DialogButton
                TrophyCompare.show(act, com.metallic.chiaki.common.Preferences(ctx), TrophyCompare.Data(
                    f.accountId, f.onlineId, f.avatarUrl, HomeWidgetData.trophies, trophies, myAvatar, myName, games))
            }
        }
    }
}

/** One of their recent games: its square icon, their trophies earned / total on a shadow in the bottom right. */
@Composable
private fun FriendGameTile(g: com.metallic.chiaki.trophy.model.TrophyTitleSummary, modifier: Modifier) {
    Box(modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(Color(0xFF26282C))) {
        AsyncImage(g.trophyTitleIconUrl, g.trophyTitleName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.radialGradient(
            listOf(Color(0xCC000000), Color.Transparent), center = androidx.compose.ui.geometry.Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY), radius = 150f)))
        Row(Modifier.align(Alignment.BottomEnd).padding(5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Icon(painterResource(Ic.trophy), null, Modifier.size(10.dp), tint = Palette.Text)
            Text("${g.earnedTrophies.total}/${g.definedTrophies.total}", fontSize = 10.sp, fontWeight = FontWeight.W600, color = Palette.Text)
        }
    }
}

@Composable
private fun TileBar(label: String, percent: Int?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontSize = 11.sp, color = Palette.Text2, modifier = Modifier.width(30.dp))
        Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x1FFFFFFF))) {
            if (percent != null) Box(Modifier.fillMaxWidth((percent / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(Palette.Text))
        }
        Text(percent?.let { "$it%" } ?: "–", fontSize = 11.sp, color = if (percent != null) Palette.Text else Palette.Text2,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(32.dp))
    }
}

@Composable
private fun Avatar(url: String, name: String, size: androidx.compose.ui.unit.Dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(50)).background(Color(0xFF34436A)), contentAlignment = Alignment.Center) {
        if (url.isNotBlank()) AsyncImage(url, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(name.take(1).uppercase(), fontWeight = FontWeight.W700, fontSize = (size.value * 0.4f).sp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AccountRow(name: String, avatar: String, sub: String, plus: Boolean = false,
                       /** an icon before [sub]: the console a friend is playing on (in place of the word "Playing") */
                       subIcon: Int? = null, onHold: (() -> Unit)? = null, onClick: () -> Unit) {
    SidebarFocusFrame(16.dp) { focusModifier ->
        Surface(
            onClick = onClick,
            modifier = focusModifier.fillMaxWidth().then(if (onHold != null) Modifier.tapOrHold(onClick, onHold) else Modifier.tap(onClick)),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (plus) Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).background(Color(0x14FFFFFF)), contentAlignment = Alignment.Center) {
                    Text("+", fontSize = 22.sp, color = Palette.Text)
                } else Avatar(avatar, name, 40.dp)
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (subIcon != null) Icon(painterResource(subIcon), null, Modifier.height(13.dp), tint = Palette.Text2)
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                if (plus) Icon(painterResource(Ic.chevronRight), null, Modifier.size(15.dp), tint = Palette.Text2)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AssignRow(controller: ControllerUi, user: String, onClick: () -> Unit) {
    SidebarFocusFrame(16.dp) { focusModifier ->
        Surface(
            onClick = onClick,
            modifier = focusModifier.fillMaxWidth().tap(onClick),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                // the controller itself in its shell's colour (was a dot), in the avatar slot so names line up with the
                // account rows above. Shell known (read from the pad: [ControllerUi.colorName]): its colour, a black shell
                // as dark grey (black on the card was invisible); unknown: neutral (lb is then just a player colour)
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    val shell = Color(controller.lb)
                    Icon(painterResource(if (controller.edge) Ic.dualsenseEdge else Ic.dualsense), null, Modifier.size(32.dp),
                        tint = when {
                            controller.colorName == null -> Palette.Text2
                            shell.luminance() < 0.06f -> Color(0xFF5A5C63)
                            else -> shell
                        })
                }
                Column(Modifier.weight(1f)) {
                    Text(controller.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Text(listOfNotNull("Player ${controller.player}", controller.colorName).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
                }
                Text(user, style = MaterialTheme.typography.bodyMedium, color = if (user == "Unassigned") Palette.Muted else Palette.Text2, maxLines = 1)
                Icon(painterResource(Ic.chevronRight), null, Modifier.size(15.dp), tint = Palette.Text2)
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.padding(top = 8.dp, start = 4.dp, bottom = 2.dp))
}

@Composable
// the card's tint under the line: see-through, the bare gap let the blur through as a bright line between rows
internal fun Divider1() = Box(Modifier.fillMaxWidth().height(1.dp).background(sideCard()).background(Color(0x0FFFFFFF)))

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CatRow(c: SCat, onClick: () -> Unit, modifier: Modifier = Modifier) {
    // 16dp = the settings card's clip radius: an 8dp ring got its corners shaved off on the first/last row
    SidebarFocusFrame(16.dp, fill = Palette.Card) { focusModifier ->
        Surface(
            onClick = onClick,
            modifier = focusModifier.then(modifier).fillMaxWidth().tap(onClick),
            // rectangle: the card's own clip rounds the outer corners; per-row rounding notched the edges
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card), contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(painterResource(Ic.setIcon(c.icon)), null, Modifier.size(22.dp), tint = Palette.Text)
                Column(Modifier.weight(1f)) {
                    // Cloud: its resolution and server as the small line under it
                    Text(if (c.id == "lib") "Cloud" else c.title, style = MaterialTheme.typography.titleMedium)
                    // (the PS4 ones, as the page's first section)
                    val s = ((if (c.id == "lib") Settings.cats.firstOrNull { it.id == "cat" } else null) ?: c).summary()
                    val tags = if (c.id == "lib") emptyList() else c.tags
                    if (s.isNotBlank() || tags.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        tags.forEach { ConsoleTag(it, compact = true) }
                        if (s.isNotBlank()) Text(s, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
                    }
                }
                Icon(painterResource(Ic.chevronRight), null, Modifier.size(15.dp), tint = Palette.Text2)
            }
        }
    }
}

/* ---------------- controller card (expandable) ---------------- */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ControllerCard(p: ControllerUi, defaultOpen: Boolean, modifier: Modifier = Modifier, onToast: (String) -> Unit,
                           /** a phone: opens its page instead of unfolding */ onOpen: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(defaultOpen && onOpen == null) }
    // after a press opens / collapses the card the selector stays on its header (collapsing took the rows the
    // selector could move into away mid-animation, and focus dropped out of the menu)
    val header = remember { FocusRequester() }
    var toggles by remember { mutableIntStateOf(0) }
    LaunchedEffect(toggles) { if (toggles > 0) runCatching { header.requestFocus() } }
    fun press() { if (onOpen != null) onOpen() else { open = !open; toggles++ } }
    val full = (p.pct ?: 0) >= 100
    val ring = batteryColour(p)
    val chev by animateFloatAsState(if (open) 90f else 0f, tween(250), label = "chev")

    Column(Modifier.fillMaxWidth().sideCardLook()) {
        SidebarFocusFrame(16.dp, modifier) { focusModifier ->
            Surface(
                onClick = { press() },
                modifier = focusModifier.focusRequester(header).fillMaxWidth().tap { press() },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
                border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    BatteryRing(p, ring)
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                        val battery = p.pct?.let { "$it%" } ?: "Battery unknown"
                        val status = when { p.wired -> if (p.charging && (p.pct ?: 100) < 80) "Charging · $battery" else battery; p.charging && full -> "Charged"; p.charging -> "Charging · $battery"; p.low -> "Low · $battery"; else -> battery }
                        Text(listOfNotNull(p.colorName, "Player ${p.player}").joinToString(" · ") + (p.psn?.let { " · $it" } ?: "") + " · $status" + (p.detail?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 2)
                    }
                    Icon(painterResource(Ic.chevronRight), null, Modifier.size(16.dp).rotate(chev), tint = Palette.Text2)
                }
            }
        }
        AnimatedVisibility(open) {
            // rows edge to edge like the Settings cards: the focus outline is drawn on a row's own edges, and the old
            // 4 dp side padding + 6 dp under the last row left it short of the card on the sides and at the bottom
            Column(Modifier.foldingRows(open)) { PadRows(p, onToast) }
        }
    }
}
/** Which controller a page of the menu is about: it stays the same one while the list is read again. */
private fun ControllerUi.menuId() = descriptor.ifBlank { "device $deviceId" }

/** A controller's settings, as rows of a card. */
@Composable
private fun PadRows(p: ControllerUi, onToast: (String) -> Unit) {
    ToggleRow(Settings.vibration, Ic.ctlVibration)
    Divider1()
    ToggleRow(Settings.triggerEffects, Ic.ctlTrigger)
    HomeLightbarRows(p)
    Divider1()
    // this controller's own volumes (they were one shared pair for every pad)
    PadVolumeRows(p)
    Divider1()
    GoRow("Remap buttons", Ic.ctlRemap) {
        RemapHooks.openFor = p.descriptor
        Settings.item("ctl", 0).action?.invoke() ?: onToast("Opens \"Remap buttons\"")
    }
}

/** A phone's page for one controller: what its card unfolds elsewhere. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PadPage(p: ControllerUi, first: FocusRequester, onBack: () -> Unit, onToast: (String) -> Unit) {
    TvLazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 72.dp), modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // a DualSense: its drawing on top, in its own colour
        if (p.name.startsWith("DualSense")) item {
            Box(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    PadFront(p, Modifier.width(188.dp).aspectRatio(625f / 440f))
                    Text(p.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1)
                    Text(listOfNotNull(p.colorName, "Player ${p.player}", p.pct?.let { "$it%" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
                }
                Box(Modifier.align(Alignment.TopStart)) { BackBtn(first, onBack) }
            }
        } else item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                BackBtn(first, onBack)
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(listOfNotNull(p.colorName, "Player ${p.player}", p.pct?.let { "$it%" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
                }
            }
        }
        item { Column(Modifier.sideRowsLook()) { PadRows(p, onToast) } }
    }
}

/** A "Lightbar on Home" choice: what goes to the pad ([pad], 0xRRGGBB) and the dot showing how it looks ([dot]). The
 *  lightbar's green LED is far brighter than its red: a red with any green in it came out orange, so the pad values
 *  keep green low in the warm colours (red is pure red). */
private class LightbarChoice(val name: String, val pad: Int, val dot: Int = pad)

/** The Rainbow choice's [LightbarChoice.pad] / dot: not a colour, the pad cycles through the hues. */
private const val LIGHTBAR_RAINBOW = -2

/** "Lightbar on Home"'s choices: Off (the native look), then the colours. */
private val HOME_LIGHTBAR = listOf(
    LightbarChoice("Off", 0),
    LightbarChoice("Blue", 0x0010FF, 0x2050FF),
    LightbarChoice("Light blue", 0x0090FF, 0x3AA8FF),
    LightbarChoice("Cyan", 0x00FFA0, 0x22E0E0),
    LightbarChoice("Green", 0x00FF00, 0x20E040),
    LightbarChoice("Yellow", 0xFF8000, 0xFFD21E),
    LightbarChoice("Orange", 0xFF2800, 0xFF7A1A),
    LightbarChoice("Red", 0xFF0000, 0xFF2020),
    LightbarChoice("Pink", 0xFF0030, 0xFF4F8F),
    LightbarChoice("Magenta", 0xFF00B0, 0xF030D0),
    LightbarChoice("Purple", 0x5000FF, 0x8A3CF0),
    LightbarChoice("White", 0xFFFFFF),
    LightbarChoice("Rainbow", LIGHTBAR_RAINBOW, LIGHTBAR_RAINBOW),
)

/** How a Home colour looks on the pad: a choice's dot instead of the values sent for it (see [LightbarChoice]). [rgb]: full bright. */
internal fun homeLightbarLook(rgb: Int): Int {
    fun near(a: Int, b: Int) = (0..16 step 8).all { kotlin.math.abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= 6 }
    return HOME_LIGHTBAR.firstOrNull { it.pad > 0 && near(it.pad, rgb) }?.dot ?: rgb
}

/**
 * "Lightbar on Home": this DualSense's lightbar outside a stream. Selecting it lists Off, the colours and Custom beside
 * it, the current one checked (as Appear as); Custom opens the on-screen keyboard on the screen's left for a hex colour,
 * previewed on the pad as it's typed. Off by default (the native look: dark, player LED on). Saved per pad (its
 * Bluetooth address) and sent once on picking; Home sends it again as the pad connects and after a stream.
 * A stream's colours are untouched.
 */
@Composable
private fun HomeLightbarRows(p: ControllerUi) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { com.metallic.chiaki.common.Preferences(ctx) }
    val address = remember(p.deviceId, p.wired) {
        com.metallic.chiaki.dualsense.DualSenseUsb.addressOf(p.deviceId) ?: android.view.InputDevice.getDevice(p.deviceId)
            ?.takeIf { com.metallic.chiaki.stream.DualSenseAddresses.isDualSense(it) }
            ?.let { com.metallic.chiaki.stream.DualSenseAddresses.of(ctx, it) }
    } ?: return
    val player = p.player.coerceIn(1, 4)
    val customIndex = HOME_LIGHTBAR.size
    // the saved colour; a colour that isn't one of the list's is Custom
    var on by remember(address) { mutableStateOf(prefs.padHomeLightbar(address)) }
    var rgb by remember(address) { mutableIntStateOf(prefs.padHomeLightbarColor(address)) }
    var rainbow by remember(address) { mutableStateOf(prefs.padHomeLightbarRainbow(address)) }
    val pick = when {
        !on -> 0
        rainbow -> HOME_LIGHTBAR.indexOfFirst { it.pad == LIGHTBAR_RAINBOW }
        else -> HOME_LIGHTBAR.indexOfFirst { it.pad == rgb }.takeIf { it > 0 } ?: customIndex
    }
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    fun save(newOn: Boolean, newRgb: Int) {
        on = newOn; prefs.setPadHomeLightbar(address, newOn)
        if (newOn) {
            rainbow = newRgb == LIGHTBAR_RAINBOW; prefs.setPadHomeLightbarRainbow(address, rainbow)
            if (!rainbow) { rgb = newRgb; prefs.setPadHomeLightbarColor(address, newRgb) }
        }
        com.metallic.chiaki.stream.HomeLightbar.show(ctx, address, player, resend = false)
    }
    // brightness: the colour (or rainbow) scaled, 10 to 100 %, sent a moment after the slider stops
    var dims by remember { mutableIntStateOf(0) }
    val brightness = remember(address) {
        SItem("Lightbar brightness", "range", min = 10, max = 100, step = 10, unit = "%",
            initial = prefs.padHomeLightbarBrightness(address)).apply {
            onChanged = { v -> prefs.setPadHomeLightbarBrightness(address, v); dims++ }
        }
    }
    LaunchedEffect(dims) {
        if (dims == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(150)
        com.metallic.chiaki.stream.HomeLightbar.show(ctx, address, player, resend = false)
    }
    val d = androidx.compose.ui.platform.LocalDensity.current
    val gap = with(d) { 10.dp.roundToPx() }
    // the list is tall: from a row low in the menu it would run off the bottom, so it moves up to end above the edge
    var rowY by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val windowH = androidx.compose.ui.platform.LocalView.current.height
    // 13 choices are taller than the screen: the list scrolls inside the screen's height, 24 dp clear of each edge
    val edge = with(d) { 24.dp.roundToPx() }
    val listH = minOf(with(d) { ((HOME_LIGHTBAR.size + 1) * 53 + 2 * PopupPad.value.toInt()).dp.roundToPx() }, windowH - 2 * edge)
    val listMax = with(d) { (windowH - 2 * edge).toDp() } - PopupPad * 2
    val base = popupOffset(190.dp, gap)
    val hex = "#%06X".format(rgb)
    val label = if (pick == customIndex) hex else HOME_LIGHTBAR[pick].name
    Divider1()
    Box(Modifier.onGloballyPositioned { rowY = it.positionInWindow().y.toInt() }) {
        // opens only (a press arriving twice, or as it closed, flipped it straight back shut); picking or Back closes it
        GoRow("${byPhone("Lightbar on Home", "Lightbar")}  ·  $label", Ic.ctlLightbar) { open = true }
        SidePopup(open,
            offset = androidx.compose.ui.unit.IntOffset(base.x, maxOf(edge - rowY, minOf(base.y, windowH - edge - listH - rowY))),
            onDismissRequest = { open = false },
        ) {
            PopupGlide {
                val first = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                Column(Modifier.popupReveal().width(190.dp).heightIn(max = listMax).clip(RoundedCornerShape(16.dp)).background(Palette.Card)
                    .then(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()))) {
                    HOME_LIGHTBAR.forEachIndexed { i, c ->
                        Box(if (i == pick) Modifier.focusRequester(first) else Modifier) {
                            GoRow(c.name, checked = i == pick, picker = true, leading = { ColourDot(c.dot) }) {
                                open = false
                                if (i != pick) save(i != 0, c.pad)
                            }
                        }
                        Divider1()
                    }
                    Box(if (pick == customIndex) Modifier.focusRequester(first) else Modifier) {
                        GoRow(if (pick == customIndex) hex else "Custom", checked = pick == customIndex, picker = true,
                            leading = { ColourDot(if (pick == customIndex) rgb else -1) }) { open = false; editing = true }
                    }
                }
            }
        }
    }
    // the brightness only while the lightbar is lit
    if (on) {
        Divider1()
        SliderRow(brightness, Ic.ctlBrightness, "Brightness")
    }
    if (editing) HexColourEntry(
        initial = if (pick == customIndex) hex.drop(1) else "",
        onPreview = { c -> com.metallic.chiaki.stream.HomeLightbar.preview(ctx, address, player, c) },
        onDone = { c -> editing = false; save(true, c) },
        onCancel = { editing = false; com.metallic.chiaki.stream.HomeLightbar.show(ctx, address, player, resend = false) },
    )
}

/** A choice's dot: its colour, a ring for Off (0), a rainbow ring for a Custom not set yet (-1), a rainbow for Rainbow. */
@Composable
private fun ColourDot(rgb: Int) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (rgb) {
            0 -> Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).border(1.5.dp, Palette.Text2, RoundedCornerShape(50)))
            -1 -> Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).border(2.dp, RainbowBrush, RoundedCornerShape(50)))
            LIGHTBAR_RAINBOW -> Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).background(RainbowBrush))
            else -> Box(Modifier.size(12.dp).clip(RoundedCornerShape(50)).background(Color(0xFF000000.toInt() or rgb)))
        }
    }
}

private val RainbowBrush = androidx.compose.ui.graphics.Brush.sweepGradient(
    listOf(Color(0xFFFF1E1E), Color(0xFFFFD000), Color(0xFF00E650), Color(0xFF00B4FF), Color(0xFF8A2BE2), Color(0xFFFF1E1E)))

/** A hex colour ("F0A" or "FF00AA") as 0xRRGGBB, or null. */
private fun parseHex(s: String): Int? = when (s.length) {
    3 -> s.map { "$it$it" }.joinToString("").toIntOrNull(16)
    6 -> s.toIntOrNull(16)
    else -> null
}

/**
 * Custom lightbar colour: the on-screen keyboard on the screen's left, under a field showing "#" and the digits typed
 * (only 0-9 / A-F are taken, six at most; three is the short form) with the colour beside it. A valid colour goes to the
 * pad as it's typed ([onPreview]); Done saves it, Back leaves (the caller puts the saved look back).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HexColourEntry(initial: String, onPreview: (Int) -> Unit, onDone: (Int) -> Unit, onCancel: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    var cursor by remember { androidx.compose.runtime.mutableIntStateOf(initial.length) }
    var invalid by remember { mutableStateOf(false) }
    val colour = parseHex(value)
    LaunchedEffect(colour) {
        if (colour == null) return@LaunchedEffect
        kotlinx.coroutines.delay(250)   // typing on: only where it stops goes to the pad
        onPreview(colour)
    }
    val density = androidx.compose.ui.platform.LocalDensity.current   // the app's own scale (see SidePopup)
    val margin = with(density) { 40.dp.roundToPx() }
    androidx.compose.ui.window.Popup(
        popupPositionProvider = object : androidx.compose.ui.window.PopupPositionProvider {
            override fun calculatePosition(anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize,
                layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize) =
                androidx.compose.ui.unit.IntOffset(margin, ((windowSize.height - popupContentSize.height) / 2).coerceAtLeast(0))
        },
        onDismissRequest = onCancel,
        properties = androidx.compose.ui.window.PopupProperties(focusable = true)
    ) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density) {
        PopupGlide {
            Column(Modifier.width(KEYBOARD_WIDTH).background(Palette.Card)) {   // square, like the search keyboard
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Lightbar colour", style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                        val shown = hexFieldText(value, cursor)
                        Text(shown, style = MaterialTheme.typography.headlineSmall)
                        Text(if (invalid && colour == null) "Type 6 digits (0-9, A-F), or 3 for the short form" else "0-9 and A-F, like FF00AA",
                            style = MaterialTheme.typography.bodySmall, color = if (invalid && colour == null) Palette.Red else Palette.Text2)
                    }
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(50)).then(
                        if (colour != null) Modifier.background(Color(0xFF000000.toInt() or colour))
                        else Modifier.border(1.5.dp, Palette.Text2, RoundedCornerShape(50))))
                }
                OnScreenKeyboard(value,
                    onChange = { v -> value = v.uppercase().filter { it in "0123456789ABCDEF" }.take(6); invalid = false },
                    onDone = { val c = parseHex(value); if (c != null) onDone(c) else invalid = true },
                    onCursor = { cursor = it })
            }
        }
        }
    }
}

/** "#" and the typed digits with a thin cursor at [cursor], a grey RRGGBB hint while empty. */
@Composable
private fun hexFieldText(value: String, cursor: Int): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        append("#")
        if (value.isEmpty()) {
            append("|")
            pushStyle(androidx.compose.ui.text.SpanStyle(color = Palette.Text2)); append("RRGGBB"); pop()
        } else {
            val c = cursor.coerceIn(0, value.length)
            append(value.substring(0, c)); append("|"); append(value.substring(c))
        }
    }

/** Ring colour of a pad's battery: blue on a cable (full or not, whatever the pad says of charging) or while charging, red
 *  when low, green otherwise. */
internal fun batteryColour(p: ControllerUi): Color =
    when { p.wired || p.charging && (p.pct ?: 0) < 100 -> Palette.Charging; p.low -> Palette.Red; else -> Palette.Green }

/** A pad's battery in a word. */
internal fun batteryShort(p: ControllerUi): String = p.pct?.let { "$it%" } ?: "?"

/** Pads (device ids: a reconnect is a new one) whose ring has filled up once already. */
private val ringsFilled = mutableSetOf<Int>()

/** The controller card's battery ring (the Home tab's controllers widget draws the same one). */
@Composable
internal fun BatteryRing(p: ControllerUi, ring: Color) {
    // a new level glides there (and its colour fades); a pad's first ring in this connection fills up from empty
    val target = (p.pct ?: 100) / 100f
    val level = remember(p.deviceId) { androidx.compose.animation.core.Animatable(if (p.deviceId in ringsFilled) target else 0f) }
    LaunchedEffect(p.deviceId, target) {
        val first = p.deviceId !in ringsFilled
        ringsFilled.add(p.deviceId)
        level.animateTo(target, tween(if (first) 1100 else 600, easing = FastOutSlowInEasing))
    }
    val colour by androidx.compose.animation.animateColorAsState(ring, tween(600), label = "batteryColour")
    // how it's connected, on the ring's lower right: the badge has a gap cut around it, whatever is behind the ring
    val link = if (p.wired) com.pylux.stream.R.drawable.ic_conn_usb else if (p.wireless) com.pylux.stream.R.drawable.ic_conn_bluetooth else null
    Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().then(if (link == null) Modifier else
            Modifier.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen })) {
            val sw = 2.4.dp.toPx(); val pad = sw / 2
            val arcSize = Size(size.width - sw, size.height - sw)
            drawArc(Color(0x1FFFFFFF), -90f, 360f, false, style = Stroke(sw), topLeft = Offset(pad, pad), size = arcSize)
            if (level.value > 0f)
                drawArc(colour, -90f, 360f * level.value, false, style = Stroke(sw, cap = StrokeCap.Round), topLeft = Offset(pad, pad), size = arcSize)
            if (link != null) {
                val at = Offset(size.width - 11.dp.toPx(), size.height - 11.dp.toPx())
                drawCircle(Color.Black, 13.5.dp.toPx(), at, blendMode = androidx.compose.ui.graphics.BlendMode.Clear)
                drawCircle(Color(0xFF33363F), 11.dp.toPx(), at)
            }
        }
        Icon(painterResource(if (p.edge) Ic.dualsenseEdge else Ic.dualsense), null, Modifier.size(34.dp), tint = Color(0xFFECEEF2))
        if (link != null) Box(Modifier.align(Alignment.BottomEnd).size(22.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(link), if (p.wired) "USB" else "Bluetooth", Modifier.size(13.dp), tint = Color(0xFFECEEF2))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Swatch(color: Color, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.tap(onClick),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = ClickableSurfaceDefaults.colors(containerColor = color, focusedContainerColor = color),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(if (selected) 2.dp else 0.dp, Color.White), shape = RoundedCornerShape(50)),
            focusedBorder = Border(BorderStroke(2.dp, Color.White), shape = RoundedCornerShape(50))
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) { Box(Modifier.size(20.dp)) }
}

/* ---------------- sub page ---------------- */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SubPage(cat: SCat, first: FocusRequester, onBack: () -> Unit, onToast: (String) -> Unit) {
    val keys = cat.items.filter { it.kind == "keys" }
    // the touch-screen features show on a phone only; two of them belong to the older on-screen controls it doesn't use
    val hiddenControls = setOf("Touchpad only", "Customise on-screen controls") +
        if (PhoneUi.active) emptySet() else setOf("Phone gyro", "On-screen controls", "Controls layout", "Touch haptics")
    // cloud: Sony sends 720p / 1080p as H.264 SDR whatever is asked (tested 2026-10-17: HEVC + HDR requested at 1080p
    // -> H.264 SDR), and 1440p / 4K as HEVC anyway: "Prefer HEVC" is gone, "HDR" only shows at 1440p / 4K
    val libRes = Settings.item("lib", 0).v
    val rows = cat.items.filter { it.kind != "keys" && !(cat.id == "ctl" && it.title in hiddenControls) &&
        !(cat.id == "lib" && it.title == "Prefer HEVC") &&
        !(cat.id == "home" && PhoneUi.active && it.title == "Recently Played") }   // a phone has no such widget
        .let { all -> if (cat.id == "rp") all.sortedByDescending { it.title == "Mode" } else all }   // Mode on top
    // HDR stays in the list and drops down / folds away as 1440p / 4K is picked or left (it popped in and out)
    val hdrShown = libRes > 1
    TvLazyColumn(
        // the rows scroll right to the panel's bottom edge (under the fade) instead of being clipped by a hard edge
        // 20 dp above it; the bottom padding lets the last row rise clear of the fade
        // the side margin inside the list (not around it): a list clips at its edges, and the selector ring sits 5 dp
        // outside a row
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 72.dp),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                BackBtn(first, onBack)
                Text(if (cat.id == "lib") "Cloud" else cat.title, style = MaterialTheme.typography.titleLarge)
            }
        }
        // the Game Catalog (PS4, PS3) folded in under Cloud, first: it's the streaming that works now
        if (cat.id == "lib") Settings.cats.firstOrNull { it.id == "cat" }?.let { catalog ->
            item { SectionTitle("PS4 · PS3  ·  Game Catalog") }
            catalog.note?.let { n -> item { Text(n, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) } }
            item {
                Column(Modifier.sideRowsLook()) {
                    catalog.items.forEachIndexed { i, row -> if (i > 0) Divider1(); SettingRow(row, onToast) }
                }
            }
        }
        if (cat.id == "lib") item { SectionTitle("PS5  ·  Game Library") }
        cat.note?.let { item { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) } }
        item {
            Column(Modifier.sideRowsLook()) {
                rows.forEachIndexed { i, it ->
                    if (cat.id == "lib" && it.title == "HDR") {
                        AnimatedVisibility(
                            hdrShown,
                            enter = androidx.compose.animation.expandVertically(tween(220), expandFrom = Alignment.Top) + androidx.compose.animation.fadeIn(tween(220)),
                            exit = androidx.compose.animation.shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + androidx.compose.animation.fadeOut(tween(160))
                        ) {
                            Column(Modifier.foldingRows(hdrShown)) { if (i > 0) Divider1(); SettingRow(it, onToast) }
                        }
                    } else { if (i > 0) Divider1(); SettingRow(it, onToast) }
                }
            }
        }
        if (keys.isNotEmpty()) {
            item { SectionTitle("Controller shortcuts") }
            item {
                Column(Modifier.sideRowsLook()) {
                    keys.forEachIndexed { i, it -> KeysRow(it); if (i < keys.size - 1) Divider1() }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BackBtn(first: FocusRequester, onBack: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // the selector like every other item (it had only its background brightening): 5 dp around it, as the library's back
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onBack,
            modifier = Modifier.padding(5.dp).focusRequester(first).tap(onBack).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused, containerColor = Color(0x1AFFFFFF), focusedContainerColor = Color(0x33FFFFFF)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Icon(painterResource(Ic.chevronLeft), null, Modifier.size(16.dp), tint = Palette.Text) } }
        PsFocusRing(focused, 40.dp, inset = 5.dp)
    }
}

/* ---------------- setting rows ---------------- */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SettingRow(it: SItem, onToast: (String) -> Unit, child: Boolean = false) {
    val locked = it.locked
    if (locked != null) RowShell(it, keyAdjust = {}, onClick = {}, clickable = false, child = child) {
        Text(locked, style = MaterialTheme.typography.bodyMedium, color = Palette.Text2)
    } else when (it.kind) {
        "tg" -> RowShell(it, keyAdjust = { d -> it.cycle(d) }, onClick = { it.cycle(1) }, child = child) { Toggle(it.v == 1) }
        "choice" -> if (LocalPhone.current != null) ChoiceList(it, child) else RowShell(it, keyAdjust = { d -> it.cycle(d) }, onClick = { it.cycle(1) }, child = child) { ChoiceValue(it.valueText) }
        "range" -> RowShell(it, keyAdjust = { d -> it.cycle(d) }, onClick = { it.cycle(1) }, child = child, slider = true) { RangeValue(it) }
        "info" -> RowShell(it, keyAdjust = {}, onClick = { it.action?.invoke() }, clickable = it.action != null) { if (it.value.isNotBlank()) Text(it.value, style = MaterialTheme.typography.bodySmall, color = Palette.Text2) }
        else -> RowShell(it, keyAdjust = {}, onClick = { it.action?.invoke() ?: onToast("Opens \"${it.title}\"") }, child = child) {
            if (it.value.isNotBlank()) Text(it.value, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
            Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp), tint = Palette.Text2)
        }
    }
}

/** A phone's option row: the value it's on, and pressing it opens the options underneath (left and right through them is a
 *  controller's way, stepping through with a finger meant a tap for each). Picking one sets it and closes the list. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun ChoiceList(it: SItem, child: Boolean) {
    // (by its name: the stream menu makes its rows anew while it's open)
    var open by remember(it.title) { mutableStateOf(false) }
    val chev by animateFloatAsState(if (open) 270f else 90f, tween(220), label = "choicechev")
    val row = remember { FocusRequester() }
    Box(Modifier.focusRequester(row).focusGroup()) {
        RowShell(it, keyAdjust = { d -> it.cycle(d) }, onClick = { open = !open }, child = child) {
            Text(it.valueText, style = MaterialTheme.typography.bodyMedium, color = Palette.Text2, maxLines = 1)
            Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp).rotate(chev), tint = Palette.Text2)
        }
    }
    AnimatedVisibility(
        open,
        enter = androidx.compose.animation.expandVertically(tween(220), expandFrom = Alignment.Top) + androidx.compose.animation.fadeIn(tween(220)),
        exit = androidx.compose.animation.shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + androidx.compose.animation.fadeOut(tween(160))
    ) {
        // a darker box of their own inside the card, a line between each two
        val box = RoundedCornerShape(12.dp)
        Column(Modifier.foldingRows(open).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            .background(Color(0x47000000), box).border(1.dp, Color(0x14FFFFFF), box)) {
            it.options.forEachIndexed { i, name ->
                val on = i == it.v
                if (i > 0) Box(Modifier.padding(horizontal = 14.dp).fillMaxWidth().height(1.dp).background(Color(0x17FFFFFF)))
                PhoneTap({
                    // with a controller the selector goes back to the row first: its option is about to fold away
                    if (!PhoneUi.touching) runCatching { row.requestFocus() }
                    it.pick(i); open = false
                }, Modifier.fillMaxWidth().height(50.dp), corner = 12.dp, enabled = open, label = if (on) "$name, selected" else name) {
                    Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.W400,
                            color = if (on) Palette.Text else Palette.Text2, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        if (on) Icon(painterResource(Ic.checkCircle), null, Modifier.size(17.dp), tint = Palette.Text)
                    }
                }
            }
        }
    }
}

/** One row that previews the stream's picture ("1440p · HDR"); pressing it opens the rows underneath (resolution,
 *  HDR, Apply and restart) and closes them again. */
@Composable
private fun PictureQuality(rows: List<SItem>, onToast: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val chev by animateFloatAsState(if (open) 270f else 90f, tween(220), label = "picchev")
    val header = remember { SItem("Picture quality", "go") }
    val resolution = rows.firstOrNull { it.title == "Resolution" }
    // HDR takes H.265: no HDR row while H.264 is picked
    val codec = rows.firstOrNull { it.title == "Codec" }
    val h264 = codec != null && codec.locked == null && codec.v == 0
    val hdr = rows.firstOrNull { it.title.equals("HDR", ignoreCase = true) }?.takeIf { !h264 }
    // low latency picks the picture itself: its rows are locked, and upscaling and frame generation don't run
    val low = rows.firstOrNull { it.title == "Mode" }?.v == 1
    // only where FSR can run: its row isn't offered otherwise
    val upscaling = rows.firstOrNull { it.title == "Upscaling (FSR)" }
    val summary = if (low) "Low latency" else listOfNotNull(resolution?.valueText?.takeIf { it.isNotBlank() }, if (hdr?.v == 1) "HDR" else "SDR",
        upscaling?.let { if (it.v == 1) "FSR on" else "FSR off" })
        .joinToString("  ·  ")
    RowShell(header, keyAdjust = {}, onClick = { open = !open }) {
        Text(summary, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
        Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp).rotate(chev), tint = Palette.Text2)
    }
    // explicit drop-down: outside a Column scope AnimatedVisibility defaults to expandIn (width too), which grew in
    // from the left
    AnimatedVisibility(
        open,
        enter = androidx.compose.animation.expandVertically(tween(220), expandFrom = Alignment.Top) + androidx.compose.animation.fadeIn(tween(220)),
        exit = androidx.compose.animation.shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + androidx.compose.animation.fadeOut(tween(160))
    ) {
        Column(Modifier.foldingRows(open)) {
            // sharpness only does anything while FSR is on
            val ambient = rows.firstOrNull { it.title == "Ambient light" }
            // frame generation's own options only while it's on
            val frameGen = rows.firstOrNull { it.title == "Frame generation" }
            rows.filter { !(low && (it.title == "Upscaling (FSR)" || it.title == "FSR sharpness" || it.title.startsWith("Frame gen"))) && !(h264 && it.title == "HDR") }
                .filter { (it.title != "FSR sharpness" || upscaling?.v == 1) && (!it.title.startsWith("Frame gen ") || (frameGen?.v ?: 0) != 0) && (it.title != "Ambient brightness" || ambient?.v == 1) }
                .forEach { row -> Divider1(); SettingRow(row, onToast, child = true) }
        }
    }
}

/**
 * The rows of a section that unfolds with AnimatedVisibility. While it is folding away ([shown] false) nothing in it
 * takes focus: a D-pad press during the animation landed on a row about to vanish, focus then fell out of the menu, and
 * the menu's rescue put the selector on its first item (Close stream). The press now just doesn't move into it.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun Modifier.foldingRows(shown: Boolean): Modifier =
    focusProperties { enter = { if (shown) FocusRequester.Default else FocusRequester.Cancel } }.focusGroup()

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
/** [child]: a row unfolded under another (Picture quality's), its title in regular weight */
private fun RowShell(it: SItem, keyAdjust: (Int) -> Unit, onClick: () -> Unit, clickable: Boolean = true, child: Boolean = false, slider: Boolean = false, trailing: @Composable RowScope.() -> Unit) {
    val content: @Composable RowScope.() -> Unit = {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // the title may wrap, but never squeezes the tag pill (it used to collapse into a thin bar)
                Text(it.title, style = if (child) MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal) else MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f, fill = false))
                it.tag?.let { t -> Spacer(Modifier.width(8.dp)); Tag(t) }
            }
            it.sub?.takeIf { _ -> it.locked == null }?.let { s -> Text(s, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 4) }
        }
        trailing()
    }
    if (clickable) {
        // a slider's dot is raised from its first move until the selector leaves the row (PS5: no edit mode needed)
        var raised by remember { mutableStateOf(false) }
        var sliding by remember { mutableStateOf(false) }
        // PS selector like the root page (16dp = the card's clip radius, so first/last rows aren't cut)
        SidebarFocusFrame(16.dp) { focusModifier ->
        Surface(
            onClick = { raised = true; onClick() },
            modifier = focusModifier.fillMaxWidth().tap { raised = true; onClick() }
                .then(if (slider) Modifier.slide(it, RANGE_TRACK, { it.min..it.max }) { on -> raised = on; sliding = on } else Modifier).onFocusChanged { if (!it.isFocused) raised = false }.onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && (e.key == Key.DirectionLeft || e.key == Key.DirectionRight)) {
                    raised = true; keyAdjust(if (e.key == Key.DirectionRight) 1 else -1); true
                } else false
            },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            androidx.compose.runtime.CompositionLocalProvider(LocalSliderRaised provides raised, LocalSliderSliding provides sliding) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp).heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = content)
            }
        }
        }
    } else {
        Row(Modifier.fillMaxWidth().background(sideCard()).alpha(if (it.locked != null) 0.45f else 1f).padding(horizontal = 14.dp, vertical = 12.dp).heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun ChoiceValue(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(Ic.chevronLeft), null, Modifier.size(12.dp), tint = Palette.Text2)
        Text(text, style = MaterialTheme.typography.bodyMedium)
        Icon(painterResource(Ic.chevronRight), null, Modifier.size(12.dp), tint = Palette.Text2)
    }
}

@Composable
private fun RangeValue(it: SItem) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(it.valueText, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
        Box(Modifier.height(28.dp).tapTrack(it) { it.min..it.max }, contentAlignment = Alignment.Center) {
            SliderTrack(((it.v - it.min).toFloat() / (it.max - it.min)).coerceIn(0f, 1f), RANGE_TRACK)
        }
    }
}

private val RANGE_TRACK = 120.dp

/** The slider raise has played once in this process ([SliderWarmup]). */
private var sliderWarmedUp by mutableStateOf(false)

/** An invisible slider whose dot rises and slides once, then goes: warms up the first real one. */
@Composable
private fun SliderWarmup() {
    var raised by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }   // drawn lowered first, so the rise really animates
        raised = true
        kotlinx.coroutines.delay(450)
        raised = false
        kotlinx.coroutines.delay(300)
        sliderWarmedUp = true
    }
    // drawn for real (not alpha 0, which may skip drawing), but 1% opaque and tucked in a corner
    Box(Modifier.size(48.dp).alpha(0.01f)) { SliderTrack(if (raised) 0.8f else 0.2f, 40.dp, raisedHere = raised) }
}

/** Set by a slider row: its dot is raised (moved since the row took focus). */
private val LocalSliderRaised = androidx.compose.runtime.compositionLocalOf { false }

/** Set by a slider row: a finger is moving it, so the knob stays right under it. */
private val LocalSliderSliding = androidx.compose.runtime.compositionLocalOf { false }

/**
 * Every slider's look, PS5 Sound menu style: a hairline track, its white fill, and a small round knob. Raised (from the
 * row's first move until it loses focus) the knob grows 1.5x with a soft ring twice its size around it: the firmware's
 * UI3.SliderBase, handle 16 -> 24 px and highlight 32 -> 48 px while adjusting. The knob slides to a new value.
 */
@Composable
internal fun SliderTrack(frac: Float, width: Dp, raisedHere: Boolean = LocalSliderRaised.current, sliding: Boolean = LocalSliderSliding.current) {
    val f by animateFloatAsState(frac, if (sliding) androidx.compose.animation.core.snap() else tween(150, easing = FastOutSlowInEasing), label = "sliderValue")
    val r by animateFloatAsState(if (raisedHere) 1f else 0f, tween(180, easing = FastOutSlowInEasing), label = "sliderRaise")
    Canvas(Modifier.width(width).height(14.dp)) {
        val cy = size.height / 2f
        val bar = 2.dp.toPx()
        val knob = 5.dp.toPx() * (1f + 0.5f * r)          // 10 dp dot -> 15 dp
        // the knob's path stays inside the track (centre 5 dp in from each end), raised or not
        val travel = 5.dp.toPx()
        val cx = travel + (size.width - 2 * travel) * f.coerceIn(0f, 1f)
        drawLine(Color(0x33FFFFFF), Offset(0f, cy), Offset(size.width, cy), bar, StrokeCap.Round)
        if (f > 0f) drawLine(Color.White, Offset(0f, cy), Offset(cx, cy), bar, StrokeCap.Round)
        if (r > 0f) drawCircle(
            Brush.radialGradient(0f to Color.White.copy(alpha = 0.22f * r), 0.6f to Color.White.copy(alpha = 0.1f * r), 1f to Color.Transparent,
                center = Offset(cx, cy), radius = knob * 2f),
            radius = knob * 2f, center = Offset(cx, cy))
        drawCircle(Color.White, radius = knob, center = Offset(cx, cy))
    }
}

@Composable
private fun Toggle(on: Boolean) {
    // PS5-style: a short, translucent white track (no accent colour) and an off-white knob that almost fills it;
    // off = fainter track, dimmer knob on the left
    val t by animateFloatAsState(if (on) 1f else 0f, tween(200), label = "tg")
    val track = Color.White.copy(alpha = 0.16f + 0.28f * t)
    val knob = androidx.compose.ui.graphics.lerp(Color(0xFF9C9EA3), Color(0xFFDEDFDC), t)
    Box(Modifier.width(42.dp).height(20.dp).clip(RoundedCornerShape(50)).background(track)) {
        Box(Modifier.offset(x = (1 + 22 * t).dp, y = 1.dp).size(18.dp).clip(RoundedCornerShape(50)).background(knob))
    }
}

@Composable
private fun Tag(t: String) {
    val (bg, fg) = when (t) {
        "planned" -> Color(0x59267DD1) to Color(0xFFCFE3FF)
        "no ui yet" -> Color(0x4DD63D00) to Color(0xFFFFD0BD)
        else -> Color(0x1AFFFFFF) to Palette.Text2
    }
    Box(Modifier.clip(RoundedCornerShape(3.dp)).background(bg).padding(horizontal = 5.dp, vertical = 2.dp)) {
        Text(t.uppercase(), fontSize = 10.sp, fontWeight = FontWeight.W700, color = fg, maxLines = 1, softWrap = false)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun KeysRow(it: SItem) {
    Row(Modifier.fillMaxWidth().background(sideCard()).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(26.dp).clip(RoundedCornerShape(50)).background(Color(0x1AFFFFFF)), contentAlignment = Alignment.Center) {
            Text(glyphChar(it.glyph), fontSize = 11.sp, color = Color.White)
        }
        Column(Modifier.weight(1f)) {
            Text(it.title, style = MaterialTheme.typography.titleMedium)
            it.sub?.let { s -> Text(s, style = MaterialTheme.typography.bodySmall, color = Palette.Text2) }
        }
    }
}

private fun glyphChar(g: String?): String = when (g) {
    "cross" -> "✕"; "circle" -> "○"; "square" -> "□"; "triangle" -> "△"; "options" -> "≡"; "create" -> "❘❘❘"; else -> "○"
}

/* reusable rows for the expanded controller settings */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SliderRow(item: SItem, icon: Int? = null, /** a shorter name, for a phone's narrower menu */ short: String = item.title) {
    val title = byPhone(item.title, short)
    val track = byPhone(140.dp, 80.dp)
    val v = item.v
    var raised by remember { mutableStateOf(false) }
    var sliding by remember { mutableStateOf(false) }
    SidebarFocusFrame(16.dp) { focusModifier ->
    Surface(
        onClick = { raised = true; item.cycle(1) },
        modifier = focusModifier.fillMaxWidth().tap { raised = true; item.cycle(1) }
            .slide(item, track, { 0..100 }) { on -> raised = on; sliding = on }.onFocusChanged { if (!it.isFocused) raised = false }.onPreviewKeyEvent { e ->
            if (e.type == KeyEventType.KeyDown && (e.key == Key.DirectionLeft || e.key == Key.DirectionRight)) {
                raised = true; item.cycle(if (e.key == Key.DirectionRight) 1 else -1); true
            } else false
        },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
        colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RowIcon(icon)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            // the value too, as the Settings sliders show it (RangeValue): the track alone gave no number
            Text(item.valueText, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.padding(end = 10.dp))
            Box(Modifier.height(28.dp).tapTrack(item) { 0..100 }, contentAlignment = Alignment.Center) {
                SliderTrack((v / 100f).coerceIn(0f, 1f), track, raised, sliding)
            }
        }
    }
    }
}

/** A row with a switch for state that isn't a Settings item (the party's mic, its voice output) */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SwitchRow(title: String, icon: Int? = null, on: Boolean, extra: (@Composable () -> Unit)? = null, onToggle: () -> Unit) {
    SidebarFocusFrame(16.dp) { focusModifier ->
    Surface(
        onClick = onToggle,
        modifier = focusModifier.fillMaxWidth().tap(onToggle),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
        colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RowIcon(icon)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (extra != null) Box(Modifier.padding(end = 12.dp)) { extra() }
            Toggle(on)
        }
    }
    }
}

/** Talking: three small bars that follow the voice's loudness ([level] 0..1), flat while quiet. */
@Composable
private fun TalkBars(level: Float) {
    val talking = level > TALK_THRESHOLD
    Row(Modifier.height(14.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(0.65f, 1f, 0.8f).forEach { k ->
            val h by androidx.compose.animation.core.animateFloatAsState(
                if (talking) (0.25f + level * k * 1.4f).coerceIn(0.25f, 1f) else 0.2f,
                androidx.compose.animation.core.tween(110), label = "talkBar")
            val a by androidx.compose.animation.core.animateFloatAsState(if (talking) 1f else 0.35f,
                androidx.compose.animation.core.tween(160), label = "talkBarAlpha")
            Box(Modifier.width(3.dp).fillMaxHeight(h).clip(RoundedCornerShape(50)).background(Palette.Text.copy(alpha = a)))
        }
    }
}

private const val TALK_THRESHOLD = 0.04f

/** A member in your party: their picture outlined while they talk, the talking bars, or a crossed-out mic if they muted
 *  themselves. Information only (not selectable). */
@Composable
private fun PartyMemberRow(name: String, avatar: String, level: Float, micOn: Boolean) {
    val talking = micOn && level > TALK_THRESHOLD
    val ring by androidx.compose.animation.core.animateFloatAsState(if (talking) 1f else 0f,
        androidx.compose.animation.core.tween(if (talking) 90 else 260), label = "talkRing")
    Row(Modifier.fillMaxWidth().background(sideCard()).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(40.dp).border(2.dp, Palette.Text.copy(alpha = ring), RoundedCornerShape(50)).padding(3.dp)) {
            Avatar(avatar, name, 34.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(if (!micOn) "Muted" else if (talking) "Talking" else "In the party",
                style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1)
        }
        if (!micOn) Icon(painterResource(com.pylux.stream.R.drawable.ic_microphone_off), "Muted", Modifier.size(18.dp), tint = Palette.Text2)
        else TalkBars(level)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ToggleRow(item: SItem, icon: Int? = null) {
    val title = item.title
    val on = item.v == 1
    SidebarFocusFrame(16.dp) { focusModifier ->
    Surface(
        onClick = { item.cycle(1) },
        modifier = focusModifier.fillMaxWidth().tap { item.cycle(1) },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
        colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            RowIcon(icon)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Toggle(on)
        }
    }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun GoRow(title: String, icon: Int? = null, leading: (@Composable () -> Unit)? = null, leadingSize: androidx.compose.ui.unit.Dp = 26.dp,
                  /** as tall as an account row (64 dp, the icon in the 40 dp picture slot), for a row among them */
                  tall: Boolean = false,
                  /** the picked option of a picker: a check circle where the chevron goes */
                  checked: Boolean = false,
                  /** a picker's option: the picked one has the white check circle, the others nothing (a chevron on
                   *  every option read as "opens something" and didn't show which one is in use) */
                  picker: Boolean = false, onClick: () -> Unit) {
    SidebarFocusFrame(16.dp) { focusModifier ->
    Surface(
        onClick = onClick,
        modifier = focusModifier.fillMaxWidth().tap(onClick),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
        colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)), contentColor = Palette.Text, focusedContentColor = Palette.Text),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (tall) 64.dp else 52.dp)
            .padding(horizontal = if (tall) 14.dp else 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tall && leading != null)
                Box(Modifier.padding(end = 14.dp).size(40.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(leadingSize)) { leading() } }
            else if (leading != null) Box(Modifier.padding(end = 12.dp).size(20.dp)) { leading() } else RowIcon(icon)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (picker) {
                if (checked) Icon(painterResource(Ic.checkCircle), "Selected", Modifier.size(18.dp), tint = Palette.Text)
                else Spacer(Modifier.size(18.dp))
            }
            else if (checked) Icon(painterResource(Ic.checkCircle), "Selected", Modifier.size(18.dp), tint = Palette.Text)
            else Icon(painterResource(Ic.chevronRight), null, Modifier.size(14.dp), tint = Palette.Text2)
        }
    }
    }
}

/** A status line among the rows (the party's voice state): a row's look, no chevron, not focusable */
@Composable
private fun StatusRow(title: String, icon: Int? = null) {
    Row(Modifier.fillMaxWidth().background(sideCard()).heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RowIcon(icon)
        Text(title, style = MaterialTheme.typography.bodyMedium, color = Palette.Text, modifier = Modifier.weight(1f))
    }
}

/** A row's optional leading icon (the controller card's rows): 20 dp line icon, 12 dp before the label, white like it. */
@Composable
private fun RowIcon(@androidx.annotation.DrawableRes icon: Int?) {
    if (icon == null) return
    Icon(painterResource(icon), null, Modifier.padding(end = 12.dp).size(20.dp), tint = Palette.Text)
}

/* ---------------- stream-only ---------------- */

/** What the sidebar adds while a stream is running (see [Sidebar]'s `stream`). */
class StreamMenu(
    /** the game (cloud) or console (Remote Play) being streamed */
    val title: String,
    /** 16:9 key art for the Close card, or null for the plain card. Remote Play: the game it was launched with, if any */
    val artUrl: String?,
    val onCloseStream: () -> Unit,
    /** Remote Play ("ps5" / "ps4"): the console's icon on the Close card, over a faint picture of the game */
    val consoleKind: String? = null,
    /** "Open control center" (the console's PS menu; the PS button opens this sidebar): right under the Close card */
    val controlCenter: SItem? = null,
    /** "Picture quality" (collapsed to one row): resolution, HDR when offered, and "Apply and restart stream" */
    val picture: List<SItem>,
    /** PS5 Remote Play: the 3D Audio toggle, its own row under Picture quality (switches at once, no restart) */
    val audio3d: SItem? = null,
    /** Performance overlay (Off / Minimal / Detailed): its own row next to Picture quality */
    val overlay: SItem? = null,
    /** a phone: the on-screen controller, on or off */
    val touchControls: List<SItem> = emptyList(),
    /** cloud games: the game's trophies, a card right under the Close card */
    val trophies: StreamTrophies? = null,
    /** cloud games: the game's own screens the server won't open from the PS button (PS Now PS4: saved data), one
     *  card under the control center */
    val gameActions: List<SItem> = emptyList(),
    /** cloud streams: the game's platform ("PS4" / "PS5"...), for the Friends buddy's line */
    val cloudPlatform: String? = null
)

/** A stream-menu action as a card the size of the Close / Trophies cards (100 dp): title, one-line description, and
 *  on the right its icon laid out like the Close card's console icon (56 dp, dim until selected), else a chevron. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GameActionCard(a: SItem) {
    val run = { a.action?.invoke(); Unit }
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().sideCardLook()) {
        SidebarFocusFrame(16.dp) { focusModifier ->
            Surface(
                onClick = run,
                modifier = focusModifier.fillMaxWidth().tap(run).onFocusChanged { focused = it.isFocused },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
                border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
            ) {
                Row(Modifier.fillMaxWidth().height(byPhone(100.dp, 82.dp)).padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.title, style = MaterialTheme.typography.titleMedium)
                        a.sub?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                    val icon = a.icon
                    if (icon != null)
                        // same place, size and dimming as the Close card's console icon
                        Icon(painterResource(icon), null, Modifier.padding(start = 12.dp, end = byPhone(28.dp, 14.dp)).size(56.dp),
                            tint = if (focused) Palette.Text else Palette.Text.copy(alpha = 0.3f))
                    else
                        Icon(painterResource(Ic.chevronRight), null, Modifier.padding(start = 12.dp, end = 18.dp).size(16.dp), tint = Palette.Text2)
                }
            }
        }
    }
}

/** The streamed game's trophies (cloud): progress ring, earned of total, and the count per tier; opens the list.
 *  No game name or icon: the Close card right above already shows them. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TrophiesCard(t: StreamTrophies) {
    val d = t.detail
    Column(Modifier.fillMaxWidth().sideCardLook()) {
        SidebarFocusFrame(16.dp) { focusModifier ->
            Surface(
                onClick = { if (d != null) t.onOpen() },
                modifier = focusModifier.fillMaxWidth().tap { if (d != null) t.onOpen() },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
                border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
            ) {
                // the PS5 game hub's trophy card: earned count per tier on top, "Trophies", earned / total with the
                // percentage on the right, and a thin progress line along the bottom - 100 dp like the other cards
                if (LocalPhone.current != null) PhoneTrophies(d?.summary)
                else Column(
                    Modifier.fillMaxWidth().height(byPhone(100.dp, 82.dp)).padding(horizontal = byPhone(16.dp, 18.dp), vertical = byPhone(12.dp, 9.dp)),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    val s = d?.summary
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf(com.metallic.chiaki.trophy.model.TrophyType.PLATINUM, com.metallic.chiaki.trophy.model.TrophyType.GOLD,
                            com.metallic.chiaki.trophy.model.TrophyType.SILVER, com.metallic.chiaki.trophy.model.TrophyType.BRONZE).forEach { type ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TierCup(type, byPhone(20.dp, 16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (s == null) "–" else "${s.earnedTrophies.of(type)}",
                                    style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                            }
                        }
                    }
                    Column {
                        Text("Trophies", style = if (LocalPhone.current != null) MaterialTheme.typography.titleMedium.copy(lineHeight = 19.sp) else MaterialTheme.typography.titleMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (s == null) "Loading…" else "${s.earnedTrophies.total}/${s.definedTrophies.total}",
                                style = MaterialTheme.typography.bodySmall, color = Palette.Text2, modifier = Modifier.weight(1f))
                            if (s != null) Text("${s.progressPercent}%", style = MaterialTheme.typography.bodySmall, color = Palette.Text)
                        }
                        Spacer(Modifier.height(byPhone(6.dp, 4.dp)))
                        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)).background(Color(0x2EFFFFFF))) {
                            if (s != null && s.progressPercent > 0)
                                Box(Modifier.fillMaxWidth(s.progressPercent.coerceIn(0, 100) / 100f).fillMaxHeight()
                                    .clip(RoundedCornerShape(50)).background(Color.White))
                        }
                    }
                }
            }
        }
    }
}

/** The trophies card on a phone, as tall as the others: the title with how many and the percentage, then the four cups evenly
 *  across the card. */
@Composable
private fun PhoneTrophies(s: com.metallic.chiaki.trophy.model.TrophyTitleSummary?) {
    Column(Modifier.fillMaxWidth().height(82.dp).padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Trophies", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(if (s == null) "Loading…" else "${s.earnedTrophies.total} of ${s.definedTrophies.total}",
                style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
            if (s != null) Text("${s.progressPercent}%", style = MaterialTheme.typography.bodySmall, color = Palette.Text, modifier = Modifier.padding(start = 10.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            listOf(com.metallic.chiaki.trophy.model.TrophyType.PLATINUM, com.metallic.chiaki.trophy.model.TrophyType.GOLD,
                com.metallic.chiaki.trophy.model.TrophyType.SILVER, com.metallic.chiaki.trophy.model.TrophyType.BRONZE).forEach { type ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TierCup(type, 20.dp)
                    Text(if (s == null) "–" else "${s.earnedTrophies.of(type)}", style = MaterialTheme.typography.bodySmall, color = Palette.Text2,
                        modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

/** The Close card's game art fades out toward its left edge: a mask for its own layer, not a shade laid over it. */
private val closeArtMask =
    // eased (smoothstep over 16..78 % of the art), not linear: a straight ramp leaves a visible line where it
    // starts; a longer, softer ramp than before, starting a little further left
    Brush.horizontalGradient(
        0.160f to Color.Black.copy(alpha = 0.000f),
        0.237f to Color.Black.copy(alpha = 0.043f),
        0.315f to Color.Black.copy(alpha = 0.156f),
        0.392f to Color.Black.copy(alpha = 0.316f),
        0.470f to Color.Black.copy(alpha = 0.500f),
        0.547f to Color.Black.copy(alpha = 0.684f),
        0.625f to Color.Black.copy(alpha = 0.844f),
        0.703f to Color.Black.copy(alpha = 0.957f),
        0.780f to Color.Black.copy(alpha = 1.000f)
    )

/** Remote Play: the wide art of the game you're in on a console of this [kind], from your PSN status (NowPlaying), as on
 *  the console's own tile; without one (nothing running, status hidden) [launched], the game the stream began with. */
@Composable
private fun remoteGameArt(kind: String, launched: String?): String? {
    val context = androidx.compose.ui.platform.LocalContext.current
    val titleId = com.metallic.chiaki.cloudpadui.data.NowPlaying.current?.takeIf { it.platform.equals(kind, ignoreCase = true) }?.titleId
    fun wide(a: com.metallic.chiaki.cloudpadui.data.GameArt?) = a?.let { it.coverUrl(960, 540) ?: it.bg(960, 540) }
    var art by remember(titleId) {
        mutableStateOf(titleId?.let { com.metallic.chiaki.cloudpadui.data.ConceptLookup.cached(it) }
            ?.let { wide(com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(it)) })
    }
    LaunchedEffect(titleId) {
        if (titleId == null || art != null) return@LaunchedEffect
        val concept = com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(context, titleId) ?: return@LaunchedEffect
        art = wide(runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(context, concept) }.getOrNull())
    }
    return if (titleId != null) art else launched
}

/** First item while streaming: same footprint as a controller card. "Close stream" on the left; the game's key art
 *  on the right, 16:9, anchored to the right edge, fading into the card on its left edge. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CloseStreamCard(m: StreamMenu, modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // the console icon dims while the card isn't selected, as on Home's Remote Play tiles
    var focused by remember { mutableStateOf(false) }
    // its top edge is where the buddy lands (its selector ring's, while it's selected)
    DisposableEffect(Unit) { onDispose { BuddyStage.card = null; BuddyStage.cardFocused = false } }
    SideEffect { BuddyStage.cardFocused = focused }
    Column(Modifier.fillMaxWidth().onGloballyPositioned { BuddyStage.card = it.boundsInRoot() }
        .sideCardLook()) {
        SidebarFocusFrame(16.dp, modifier) { focusModifier ->
            Surface(
                onClick = m.onCloseStream,
                modifier = focusModifier.fillMaxWidth().tap(m.onCloseStream)
                    .onFocusChanged { focused = it.isFocused },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
                border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
            ) {
                // every card in the menu shares one height, 100 dp (the controller card's header: 64 dp ring + 18 dp
                // padding): 92 felt thin, 116 oversized next to the others
                Box(Modifier.fillMaxWidth().height(byPhone(100.dp, 82.dp))) {
                    if (m.consoleKind != null) {
                        // Remote Play: the same art as a cloud game's, but faint and behind the console's icon
                        val art = remoteGameArt(m.consoleKind, m.artUrl)
                        val strength = com.metallic.chiaki.cloudpadui.data.DebugFlags.remoteCardArt / 100f
                        if (art != null && strength > 0f) {
                            var loaded by remember(art) { mutableStateOf(false) }
                            val shown by androidx.compose.animation.core.animateFloatAsState(if (loaded) 1f else 0f,
                                androidx.compose.animation.core.tween(300), label = "remoteCardArt")
                            AsyncImage(
                                remember(art) { com.metallic.chiaki.cloudpadui.data.stableImageRequest(context, art, "stream-menu:$art", 640, 360) },
                                null, contentScale = ContentScale.Crop,
                                alignment = androidx.compose.ui.BiasAlignment(horizontalBias = 0f, verticalBias = -0.6f),
                                onSuccess = { loaded = true },
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(byPhone(330.dp, 230.dp))
                                    .graphicsLayer {
                                        alpha = strength * shown
                                        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                                    }
                                    .drawWithContent { drawContent(); drawRect(closeArtMask, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn) }
                            )
                        }
                        Icon(painterResource(Ic.console(m.consoleKind)), null,
                            // 48 dp: 56 outweighed the "Close stream" text next to it, 40 read as too small
                            Modifier.align(Alignment.CenterEnd).padding(end = byPhone(28.dp, 18.dp)).size(48.dp),
                            tint = if (focused) Palette.Text else Palette.Text.copy(alpha = 0.3f))
                    } else if (m.artUrl != null) {
                        val model = remember(m.artUrl) {
                            com.metallic.chiaki.cloudpadui.data.stableImageRequest(context, m.artUrl, "stream-menu:${m.artUrl}", 640, 360)
                        }
                        // 16:9 art scaled up past the card's height (cropped, never stretched) so it reaches toward the
                        // card's centre; the card itself keeps the controller card's size
                        // the crop keeps the upper part of the art, not its middle: key art puts the characters' heads
                        // high, and a centred crop cut them off
                        AsyncImage(
                            model, null, contentScale = ContentScale.Crop,
                            alignment = androidx.compose.ui.BiasAlignment(horizontalBias = 0f, verticalBias = -0.6f),
                            // the art itself fades out toward its left edge (a mask, not a shade laid over it, so no
                            // hard edge shows through); it covers most of the card, the text keeps a soft shadow
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(byPhone(330.dp, 230.dp))
                                .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                                .drawWithContent {
                                    drawContent()
                                    drawRect(closeArtMask, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                                }
                        )
                    }
                    Column(Modifier.align(Alignment.CenterStart).padding(horizontal = 18.dp).widthIn(max = byPhone(260.dp, 200.dp))) {
                        val readable = androidx.compose.ui.graphics.Shadow(Color(0xCC000000), blurRadius = 10f)
                        Text("Close stream", style = MaterialTheme.typography.titleMedium.copy(shadow = readable))
                        Text(m.title, style = MaterialTheme.typography.bodySmall.copy(shadow = readable), color = Palette.Text2, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/* ---------------- registered consoles ---------------- */

/** Consoles registered for Remote Play on this device, each removable (press Remove twice), plus Add a console. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConsolesPage(first: FocusRequester, onBack: () -> Unit, onToast: (String) -> Unit, onAddConsole: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val db = remember { com.metallic.chiaki.common.getDatabase(context) }
    var reload by remember { mutableIntStateOf(0) }
    val hosts by produceState(initialValue = emptyList<com.metallic.chiaki.common.RegisteredHost>(), reload) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { db.registeredHostDao().getAll().blockingFirst() }.getOrDefault(emptyList())
        }
    }
    var armed by remember { mutableStateOf<String?>(null) }   // MAC of the console whose Remove was pressed once
    val scope = rememberCoroutineScope()
    TvLazyColumn(
        // the rows scroll right to the panel's bottom edge (under the fade) instead of being clipped by a hard edge
        // 20 dp above it; the bottom padding lets the last row rise clear of the fade
        // the side margin inside the list (not around it): a list clips at its edges, and the selector ring sits 5 dp
        // outside a row
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 72.dp),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                BackBtn(first, onBack)
                Text("Registered consoles", style = MaterialTheme.typography.titleLarge)
            }
        }
        if (hosts.isEmpty()) item {
            Text("No consoles registered on this device yet", color = Palette.Text2, modifier = Modifier.padding(14.dp))
        }
        items(hosts) { h ->
            val mac = h.serverMac.toString()
            val isArmed = armed == mac
            val press: () -> Unit = {
                if (armed != mac) armed = mac
                else scope.launch {
                    val gone = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { db.removeLinked(h.serverMac).blockingAwait() }.isSuccess
                    }
                    armed = null; reload++
                    onToast(if (gone) "${h.serverNickname ?: "Console"} removed" else "Couldn't remove it. Try again")
                }
            }
            SidebarFocusFrame(16.dp) { focusModifier ->
                Surface(
                    onClick = press,
                    modifier = focusModifier.fillMaxWidth().tap(press).onFocusChanged { if (!it.isFocused && isArmed) armed = null },
                    shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
                    colors = ClickableSurfaceDefaults.colors(containerColor = sideCard(), focusedContainerColor = SideTint.card(Palette.Card),
                        contentColor = Palette.Text, focusedContentColor = Palette.Text),
                    scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(h.serverNickname ?: "PlayStation", style = MaterialTheme.typography.titleMedium)
                            Text((if (h.target.isPS5) "PS5" else "PS4") + " · " + mac, style = MaterialTheme.typography.bodySmall, color = Palette.Text2)
                        }
                        Text(if (isArmed) "Press again to remove" else "Remove",
                            style = MaterialTheme.typography.bodySmall, color = if (isArmed) Palette.Red else Palette.Text2)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(6.dp)) }
        item {
            Column(Modifier.sideRowsLook()) { GoRow("Add a console", onClick = onAddConsole) }
        }
    }
}

/* ---------------- remap buttons ---------------- */

/** Set by the stream screen while its sidebar is open: re-reads the saved mapping into the live session. */
object RemapHooks {
    @Volatile var onMappingChanged: (() -> Unit)? = null
    /** Opened from a controller's card: the page starts on that controller. */
    @Volatile var openFor: String? = null
}

/** Set by the stream side menu so a controller card's volume sliders apply live to that pad (by Bluetooth address);
 *  on Home they are only stored. */
object PadVolumeHooks {
    @Volatile var onSpeaker: ((String?, Int) -> Unit)? = null
    @Volatile var onHeadphone: ((String?, Int) -> Unit)? = null
}

/** Speaker and headphone volume for one controller, stored per controller (Bluetooth address). */
@Composable
private fun PadVolumeRows(p: ControllerUi) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { com.metallic.chiaki.common.Preferences(ctx) }
    val address = remember(p.deviceId) {
        com.metallic.chiaki.stream.DualSenseAddresses.ofId(ctx, p.deviceId)
    }
    // 0 is "speaker off": silent, and for Player 1 the console sends its audio as to headphones (plain stereo)
    val speaker = remember(address) {
        SItem("Speaker volume", "range", min = 0, max = 100, unit = "%", initial = prefs.padSpeakerVolume(address)).apply {
            onChanged = { v -> prefs.setPadSpeakerVolume(address, v); PadVolumeHooks.onSpeaker?.invoke(address, v)
                com.metallic.chiaki.stream.ControllerTests.volumeClick(ctx, address, v, headphone = false) }
        }
    }
    val headphone = remember(address) {
        SItem("Headphone volume", "range", min = 0, max = 100, unit = "%", initial = prefs.padHeadphoneVolume(address)).apply {
            onChanged = { v -> prefs.setPadHeadphoneVolume(address, v); PadVolumeHooks.onHeadphone?.invoke(address, v)
                com.metallic.chiaki.stream.ControllerTests.volumeClick(ctx, address, v, headphone = true) }
        }
    }
    SliderRow(speaker, Ic.ctlSpeaker, "Speaker")
    // the headphone volume only while a headset is in this pad
    if (com.metallic.chiaki.cloudpadui.data.ControllerJacks.isPlugged(p, address)) {
        Divider1()
        SliderRow(headphone, Ic.ctlHeadphones, "Headphones")
    }
}

/**
 * Button remapping: every controller action with the input it is mapped to. ✕ on a row, then press the button to
 * use for it (Back cancels). Restore defaults needs a second press. Saved straight away (a running stream reloads it).
 * Per controller: a chooser on top, All controllers being what a controller without its own buttons uses. With an Edge
 * connected its paddles and Fn buttons come first: each copies a button, which keeps working.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemapPage(first: FocusRequester, controllers: List<ControllerUi>, onBack: () -> Unit, onToast: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { com.metallic.chiaki.common.Preferences(context) }
    val pads = controllers.filter { it.descriptor.isNotBlank() }
    // null = All controllers; a controller starts on what it uses now, and gets its own buttons with the first change
    var scope by remember {
        mutableStateOf(RemapHooks.openFor?.takeIf { d -> pads.any { it.descriptor == d } }.also { RemapHooks.openFor = null })
    }
    val mapping = remember { mutableStateMapOf<com.metallic.chiaki.session.ControllerAction, com.metallic.chiaki.session.PhysicalInput>() }
    val extras = remember { mutableStateMapOf<Int, com.metallic.chiaki.session.ControllerAction>() }
    fun load() {
        mapping.clear(); mapping.putAll(com.metallic.chiaki.session.PhysicalInput.DEFAULT_MAPPING); mapping.putAll(prefs.loadControllerMapping(scope))
        extras.clear(); extras.putAll(prefs.loadControllerExtras(scope))
    }
    remember { load() }
    var capturing by remember { mutableStateOf<com.metallic.chiaki.session.ControllerAction?>(null) }
    var capturingExtra by remember { mutableStateOf<Int?>(null) }
    var capturedKey by remember { mutableIntStateOf(-1) }
    var resetArmed by remember { mutableStateOf(false) }
    var saves by remember { mutableIntStateOf(0) }   // the chooser's "Own buttons" tags read the saved state
    fun save() {
        prefs.saveControllerMapping(mapping.toMap(), scope)
        prefs.saveControllerExtras(extras.toMap(), scope)
        saves++
        RemapHooks.onMappingChanged?.invoke()
    }
    LaunchedEffect(capturing, capturingExtra) {
        if (capturing != null || capturingExtra != null) {
            kotlinx.coroutines.delay(6000)
            capturing = null; capturingExtra = null
            onToast("Remap cancelled")
        }
    }
    val groups = remember { com.metallic.chiaki.session.ControllerAction.values().groupBy { it.groupRes } }
    val chosen = pads.firstOrNull { it.descriptor == scope }
    // detected: on the controller being edited, or on any connected one for All controllers
    val showExtras = chosen?.edge ?: pads.any { it.edge }
    TvLazyColumn(
        // the rows scroll right to the panel's bottom edge (under the fade) instead of being clipped by a hard edge
        // 20 dp above it; the bottom padding lets the last row rise clear of the fade
        // the side margin inside the list (not around it): a list clips at its edges, and the selector ring sits 5 dp
        // outside a row
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 72.dp),
        modifier = Modifier.fillMaxSize().onPreviewKeyEvent { e ->
            val target = capturing
            val extra = capturingExtra
            if (target == null && extra == null) return@onPreviewKeyEvent false
            val code = e.nativeKeyEvent.keyCode
            if (e.type == KeyEventType.KeyUp) {
                // swallow the release of the captured button too (no Back fallback for ○)
                if (code == capturedKey) { capturedKey = -1; return@onPreviewKeyEvent true }
                return@onPreviewKeyEvent false
            }
            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            if (code == android.view.KeyEvent.KEYCODE_BACK || code == android.view.KeyEvent.KEYCODE_ESCAPE) {
                capturing = null; capturingExtra = null; return@onPreviewKeyEvent true
            }
            if (android.view.KeyEvent.isGamepadButton(code) || code in android.view.KeyEvent.KEYCODE_DPAD_UP..android.view.KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (target != null) {
                    mapping[target] = com.metallic.chiaki.session.PhysicalInput.Button(code)
                    capturing = null
                } else if (extra != null) {
                    // the paddle itself clears it
                    if (code == extra) { extras.remove(extra); capturingExtra = null }
                    else {
                        val action = com.metallic.chiaki.session.PhysicalInput.actionForKey(code) ?: return@onPreviewKeyEvent true
                        extras[extra] = action
                        capturingExtra = null
                    }
                }
                capturedKey = code
                save()
                true
            } else false
        },
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                BackBtn(first, onBack)
                Text("Remap buttons", style = MaterialTheme.typography.titleLarge)
            }
        }
        if (pads.isNotEmpty()) {
            item { SectionTitle("Controller") }
            item {
                Column(Modifier.sideCardLook()) {
                    fun pick(descriptor: String?) {
                        scope = descriptor
                        capturing = null; capturingExtra = null; resetArmed = false
                        load()
                    }
                    RemapRow("All controllers", if (scope == null) "Editing" else "", scope == null) { pick(null) }
                    pads.forEach { pad ->
                        Divider1()
                        val value = if (scope == pad.descriptor) "Editing"
                            else if (saves >= 0 && prefs.hasOwnControllerMapping(pad.descriptor)) "Own buttons" else "Same as All"
                        RemapRow(listOfNotNull("Player ${pad.player}", pad.colorName).joinToString(" · "), value, scope == pad.descriptor,
                            icon = if (pad.edge) Ic.dualsenseEdge else Ic.dualsense) { pick(pad.descriptor) }
                    }
                }
            }
        }
        if (showExtras) {
            item { SectionTitle("Edge paddles") }
            item {
                Column(Modifier.sideCardLook()) {
                    val rows = listOf(
                        android.view.KeyEvent.KEYCODE_BUTTON_15 to "Left paddle",
                        android.view.KeyEvent.KEYCODE_BUTTON_16 to "Right paddle",
                        android.view.KeyEvent.KEYCODE_BUTTON_13 to "Left Fn",
                        android.view.KeyEvent.KEYCODE_BUTTON_14 to "Right Fn"
                    )
                    rows.forEachIndexed { i, (key, title) ->
                        val isCapturing = capturingExtra == key
                        RemapRow(title,
                            if (isCapturing) "Press what it copies…" else extras[key]?.let { context.getString(it.displayNameRes) } ?: "Not set",
                            isCapturing) { capturing = null; capturingExtra = key }
                        if (i < rows.size - 1) Divider1()
                    }
                }
            }
        }
        groups.forEach { (groupRes, actions) ->
            item { SectionTitle(context.getString(groupRes)) }
            item {
                Column(Modifier.sideCardLook()) {
                    actions.forEachIndexed { i, action ->
                        val isCapturing = capturing == action
                        RemapRow(context.getString(action.displayNameRes),
                            if (isCapturing) "Press a button…" else mapping[action]?.displayName() ?: "—",
                            isCapturing) { capturingExtra = null; capturing = action }
                        if (i < actions.size - 1) Divider1()
                    }
                }
            }
        }
        item { Spacer(Modifier.height(6.dp)) }
        item {
            Column(Modifier.sideRowsLook()) {
                val label = if (scope == null) "Restore defaults" else "Use All controllers' buttons"
                GoRow(if (resetArmed) "Press again: $label" else label) {
                    if (!resetArmed) resetArmed = true
                    else {
                        prefs.clearControllerMapping(scope)
                        load()
                        saves++
                        RemapHooks.onMappingChanged?.invoke()
                        resetArmed = false
                        onToast(if (scope == null) "Default buttons restored" else "Uses All controllers' buttons again")
                    }
                }
            }
        }
    }
}

/** One row of the remap page. 16dp = the card's clip radius (as RowShell), else the first / last rows' selector is cut. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemapRow(title: String, value: String, highlight: Boolean, icon: Int? = null, onClick: () -> Unit) {
    SidebarFocusFrame(16.dp) { focusModifier ->
        Surface(
            onClick = onClick,
            modifier = focusModifier.fillMaxWidth().tap(onClick),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = fadeSurfaceColors(LocalFrameFocused.current, containerColor = sideCard(), focusedContainerColor = SideTint.card(Color(0xFF26272C)),
                contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (icon != null) Icon(painterResource(icon), null, Modifier.size(22.dp), tint = Palette.Text)
                Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(value, style = MaterialTheme.typography.bodySmall, color = if (highlight) Palette.Plus else Palette.Text2)
            }
        }
    }
}

/** "Remove <name>?": a saved account that isn't the current one leaves the list, with its saved sign-in. */
private fun confirmAccountRemoval(activity: android.app.Activity, account: com.metallic.chiaki.cloudpadui.data.PsnAccount) {
    showCloudPadDialog(activity,
        message = "This device forgets its sign-in. You can add it again with Add account.",
        title = "Remove ${account.onlineId}?",
        primary = DialogAction("Remove") {
            Accounts.remove(activity, account)
            android.widget.Toast.makeText(activity, "${account.onlineId} removed", android.widget.Toast.LENGTH_SHORT).show()
        },
        secondary = DialogAction("Cancel") {})
}

/** A tap or a hold, by finger or by button. The button's hold acts as it is let go: let go over the question it opens, it
 *  would have answered it. (Its own key handling: with a click and a long click, the TV's Surface never clicked.) */
@Composable
private fun Modifier.tapOrHold(onTap: () -> Unit, onHold: () -> Unit): Modifier {
    val tap by androidx.compose.runtime.rememberUpdatedState(onTap)
    val hold by androidx.compose.runtime.rememberUpdatedState(onHold)
    val since = remember { longArrayOf(0L) }
    return onFocusChanged { if (!it.isFocused) since[0] = 0L }
        .onPreviewKeyEvent { e ->
            val key = e.nativeKeyEvent
            if (key.keyCode !in CONFIRM_KEYS) return@onPreviewKeyEvent false
            if (key.action == android.view.KeyEvent.ACTION_DOWN) { if (key.repeatCount == 0) since[0] = key.eventTime }
            else if (key.action == android.view.KeyEvent.ACTION_UP && since[0] != 0L) {
                val held = key.eventTime - since[0]
                since[0] = 0L
                if (held >= 500) hold() else tap()
            }
            true
        }
        .pointerInput(Unit) { detectTapGestures(onTap = { tap() }, onLongPress = { hold() }) }
}

/** "Switch to <name>?" -> Accounts.switchTo -> Home reopens fresh on the new profile's data. */
private fun confirmProfileSwitch(activity: android.app.Activity, account: com.metallic.chiaki.cloudpadui.data.PsnAccount) {
    showCloudPadDialog(activity,
        message = "Chiaki TV reopens with ${account.onlineId}'s consoles, cloud games and PS Plus.",
        title = "Switch to ${account.onlineId}?",
        primary = DialogAction("Switch") {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                val error = Accounts.switchTo(activity, com.metallic.chiaki.common.Preferences(activity), account)
                if (error != null) {
                    android.widget.Toast.makeText(activity, error, android.widget.Toast.LENGTH_LONG).show()
                    return@launch
                }
                activity.startActivity(android.content.Intent(activity, com.metallic.chiaki.cloudpadui.CloudPadHomeActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                activity.finish()
                @Suppress("DEPRECATION") activity.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
        },
        secondary = DialogAction("Cancel") {})
}

/** Set by the Home side menu while Debug "See-through, wave only" is on; read by its rows' fill ([sideCard]). */
internal object SideSeeThrough { var on by mutableStateOf(false) }

/** A side-menu card's fill: see-through (62 %) under Debug "See-through, wave only" on Home, solid otherwise (pop-ups stay solid). */
internal fun sideCard(): Color = if (SideSeeThrough.on) Palette.Card.copy(alpha = 0.62f) else SideTint.card(Palette.Card)

/** A side menu card. On a phone, where nothing is selected and so nothing lifts a card off the panel: a soft shadow under it,
 *  light falling on its upper half and a fine edge, brighter at the top. Elsewhere the plain card. */
@Composable
internal fun Modifier.sideCardLook(corner: androidx.compose.ui.unit.Dp = 16.dp): Modifier {
    val shape = RoundedCornerShape(corner)
    val card = sideCard()
    if (LocalPhone.current == null) return clip(shape).background(card)
    // (a see-through card would show its own shadow through itself)
    return (if (SideSeeThrough.on) this else shadow(3.dp, shape, ambientColor = Color.Black, spotColor = Color.Black))
        .clip(shape).background(card).drawWithContent {
            drawContent()
            drawRect(Brush.verticalGradient(0f to Color(0x07FFFFFF), 0.6f to Color(0x00FFFFFF)))
            val w = 1.dp.toPx()
            drawRoundRect(Brush.verticalGradient(0f to Color(0x17FFFFFF), 1f to Color(0x0AFFFFFF)),
                topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2), size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner.toPx() - w / 2), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
        }
}

/** A card made of rows that paint their own background: on a phone with the cards' shading ([sideCardLook]). */
@Composable
internal fun Modifier.sideRowsLook(): Modifier = if (LocalPhone.current != null) sideCardLook() else clip(RoundedCornerShape(16.dp))

/** A request for the side menu to open with a section already open (set just before opening it). */
internal object SidebarRequest { var friends by androidx.compose.runtime.mutableStateOf(false) }
