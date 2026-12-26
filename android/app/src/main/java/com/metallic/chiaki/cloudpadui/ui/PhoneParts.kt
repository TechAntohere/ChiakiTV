package com.metallic.chiaki.cloudpadui.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.composed
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.data.Game
import com.metallic.chiaki.cloudpadui.data.CloudScrape
import com.metallic.chiaki.cloudpadui.data.GameIcons
import com.metallic.chiaki.cloudpadui.data.artUri
import com.metallic.chiaki.cloudpadui.data.stableImageRequest
import com.metallic.chiaki.cloudpadui.ui.theme.Inter
import com.metallic.chiaki.cloudpadui.ui.theme.NotoSans
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlinx.coroutines.launch

/** The phone layout's motion curve (the preview's ease). */
internal val PhoneEase = CubicBezierEasing(.4f, 0f, .2f, 1f)

/** The page behind everything, and what the shades end in. */
internal val PhoneInk = Color(0xFF08090C)

/** Text over art. */
internal val OverArt = Shadow(Color(0x99000000), Offset(0f, 2f), 14f)

internal fun phoneText(size: Float, line: Float = size * 1.35f, weight: Int = 400, color: Color = Palette.Text, shadow: Shadow? = null) =
    TextStyle(fontFamily = NotoSans, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(weight), color = color, shadow = shadow)

/** The cards' edge: a faint outline, brighter along the top. */
internal fun Modifier.phoneEdge(corner: Dp, strength: Float = 1f): Modifier = border(1.dp,
    Brush.verticalGradient(0f to Color.White.copy(alpha = .115f * strength), .22f to Color.White.copy(alpha = .055f * strength), 1f to Color.White.copy(alpha = .045f * strength)),
    RoundedCornerShape(corner))

/** A console's icon in a card's top right corner: the drawing itself at the corner. Its file has empty space around it, a
 *  different amount for each console, which left the PS5 7 dp further in than the words at the other side. */
internal fun Modifier.consoleInCorner(kind: String, size: Dp): Modifier {
    val (right, top) = when (kind) { "ps4" -> 56.6f to 20.6f; "ps3" -> 55.4f to 9.4f; else -> 51.6f to 7.2f }   // of 64
    return offset(size * ((64f - right) / 64f), size * ((7.2f - top) / 64f)).size(size)
}

/** The shadow under solid cards and tiles (not under see-through ones: it would show inside them). */
internal fun Modifier.phoneLift(corner: Dp, height: Dp = 9.dp): Modifier =
    shadow(height, RoundedCornerShape(corner), clip = false, ambientColor = Color.Black, spotColor = Color.Black)

/**
 * Anything you can press in the phone layout: it gives a little under the finger, and with a controller it takes the
 * app's selector. A long press (or Options) opens its menu when it has one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhoneTap(
    onClick: () -> Unit, modifier: Modifier = Modifier, corner: Dp = 9.dp, pressTo: Float = .97f, enabled: Boolean = true,
    onLong: (() -> Unit)? = null, onFocus: (() -> Unit)? = null, label: String? = null,
    align: Alignment = Alignment.TopStart, /** the app's selector around it */ ring: Boolean = true, content: @Composable BoxScope.(pressed: Boolean) -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val k = animateFloatAsState(if (pressed) pressTo else 1f, tween(160, easing = PhoneEase), label = "press")
    var focused by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val long = onLong?.let { open -> { haptic.performHapticFeedback(HapticFeedbackType.LongPress); open() } }
    Box(modifier
        .graphicsLayer { scaleX = k.value; scaleY = k.value }
        .then(if (onLong == null) Modifier else Modifier.onPreviewKeyEvent { e ->
            val c = e.nativeKeyEvent.keyCode
            if (e.type == KeyEventType.KeyDown && (c == android.view.KeyEvent.KEYCODE_BUTTON_START || c == android.view.KeyEvent.KEYCODE_MENU)) { onLong(); true }
            else false
        })
        .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus?.invoke() }
        .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
        .combinedClickable(src, null, enabled = enabled, onLongClick = long, onClick = onClick),
        contentAlignment = align
    ) {
        content(pressed)
        if (ring) PsFocusRing(focused, corner, inset = 0.dp, outset = 4.dp)
    }
}

/** In a sideways-scrolling row: the item a controller selects comes to rest clear of both ends. The row alone scrolls it only
 *  just in, up against the edge, where the row fades and the selector is cut off. [before] / [after]: the room it keeps. */
internal fun Modifier.clearInRow(state: androidx.compose.foundation.ScrollState, before: Dp = 20.dp, after: Dp = 20.dp): Modifier = composed {
    val scope = rememberCoroutineScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val at = remember { FloatArray(2) }   // where it starts in the row (without its padding), and its width
    val job = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    onPlaced { c -> at[0] = c.positionInParent().x; at[1] = c.size.width.toFloat() }.onFocusChanged { f ->
        job[0]?.cancel()
        if (f.hasFocus && !PhoneUi.touching) job[0] = scope.launch {
            withFrameNanos { }; withFrameNanos { }   // after the row's own scroll has begun: this one takes over
            // (the row's own padding at its start is [before])
            val least = at[0] + at[1] + with(density) { (before + after).toPx() } - state.viewportSize
            val now = state.value.toFloat()
            val to = when { now > at[0] -> at[0]; now < least -> least; else -> now }.coerceIn(0f, state.maxValue.toFloat())
            if (kotlin.math.abs(to - now) > .5f || state.isScrollInProgress) state.animateScrollTo(to.toInt(), tween(300, easing = PhoneEase))
        }
    }
}

/** Keeps the selected game's row in the middle of what can be seen of [grid]: [top] and [bottom] are the parts of it under a fade
 *  or the bar. [lead]: how many full-width items come before the games. One loop aims at the newest row, closing the same share
 *  of the distance every frame, so holding a direction scrolls at the presses' own pace instead of stopping and starting. */
internal class RowFollow(private val grid: androidx.compose.foundation.lazy.grid.LazyGridState, private val lead: Int, private val top: Float, private val bottom: Float) {
    private var aim = 0
    private var job: kotlinx.coroutines.Job? = null

    /** To game [i]'s row; -1 = to the page's top. */
    fun to(i: Int, scope: kotlinx.coroutines.CoroutineScope) {
        aim = i
        if (job?.isActive == true) return
        job = scope.launch {
            // (above the grid's own scroll to a focused item, which goes only just far enough and would cut in at every press)
            grid.scroll(androidx.compose.foundation.MutatePriority.UserInput) {
                var last = withFrameNanos { it }
                var stuck = 0
                while (stuck < 3) {
                    val now = withFrameNanos { it }
                    val dt = ((now - last) / 1e6f).coerceIn(1f, 34f); last = now
                    val d = distance()
                    if (kotlin.math.abs(d) < .5f) break
                    val part = d * (1f - kotlin.math.exp(-dt / 55f))
                    val step = if (kotlin.math.abs(part) >= 1f) part else if (d > 0f) minOf(1f, d) else maxOf(-1f, d)
                    // (the first and last rows can't reach the middle: the grid is at its end)
                    if (scrollBy(step) == 0f) stuck++ else stuck = 0
                }
            }
        }
    }

    /** From the aimed row's middle to the middle of what's seen; a row not laid out yet is worked out from one that is. */
    private fun distance(): Float {
        val info = grid.layoutInfo
        val seen = info.visibleItemsInfo
        if (seen.isEmpty()) return 0f
        val start = info.viewportStartOffset.toFloat()
        if (aim < 0) return seen.first().let { if (it.index == 0) it.offset.y - (start + info.beforeContentPadding) else -info.viewportSize.height * 1.5f }
        val games = seen.filter { it.index >= lead }
        val near = games.firstOrNull { it.index == aim + lead } ?: games.firstOrNull()
            ?: return seen.last().let { it.offset.y + it.size.height - start }   // only the page's top shows: the games are under it
        val columns = info.slotsPerLine
        val rows = aim / columns - (near.index - lead) / columns
        val middle = near.offset.y + near.size.height / 2f + rows * (near.size.height + info.mainAxisItemSpacing)
        return middle - (start + top + info.viewportEndOffset - bottom) / 2f
    }

    private val androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo.slotsPerLine: Int
        get() = (visibleItemsInfo.filter { it.index >= lead }.maxOfOrNull { it.column } ?: 0) + 1
}

@Composable
internal fun rememberRowFollow(grid: androidx.compose.foundation.lazy.grid.LazyGridState, lead: Int = 0, top: Dp, bottom: Dp): RowFollow {
    val d = androidx.compose.ui.platform.LocalDensity.current
    return remember(grid, lead, top, bottom, d) { with(d) { RowFollow(grid, lead, top.toPx(), bottom.toPx()) } }
}

/** The same for a lazy row, by its content padding: called as its item [i] takes the selector. */
internal suspend fun androidx.compose.foundation.lazy.LazyListState.clearItem(i: Int) {
    withFrameNanos { }; withFrameNanos { }
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == i } ?: return
    val over = item.offset + item.size - (info.viewportEndOffset - info.afterContentPadding)
    val by = when { item.offset < 0 -> item.offset; over > 0 -> over; else -> 0 }
    if (by != 0) animateScrollBy(by.toFloat(), tween(300, easing = PhoneEase))
}

/** A round glass button (add console, back, trophies). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneRound(icon: Int, label: String, modifier: Modifier = Modifier, size: Dp = 40.dp, iconSize: Dp = 18.dp,
                        fill: Color = Color(0x21FFFFFF), onFocus: (() -> Unit)? = null, onClick: () -> Unit) {
    // the finger's area is a little bigger than the circle
    var focused by remember { mutableStateOf(false) }
    val sel by selectedWhite(focused)
    PhoneTap(onClick, modifier.onFocusChanged { focused = it.hasFocus }.size(size), corner = size / 2, pressTo = .94f, onFocus = onFocus, label = label, align = Alignment.Center) { down ->
        Box(Modifier.fillMaxSize().clip(CircleShape).background(lerp(if (down) Color(0x3DFFFFFF) else fill, Color.White, sel)).border(1.dp, Color(0x24FFFFFF), CircleShape))
        Icon(painterResource(icon), null, Modifier.size(iconSize), tint = lerp(Color.White, Color(0xFF111111), sel))
    }
}

/** 0..1: a button with the controller's selector on it turns white, as on the TV (never from a finger). */
@Composable
private fun selectedWhite(focused: Boolean) = animateFloatAsState(if (focused && !PhoneUi.touching) 1f else 0f, tween(160, easing = PhoneEase), label = "selected")

/** [solid]: the white button; otherwise see-through with the round buttons' faint outline. A press fills it white. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneButton(text: String, modifier: Modifier = Modifier, solid: Boolean = false, icon: Int? = null, height: Dp = 44.dp,
                         onFocus: (() -> Unit)? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val sel by selectedWhite(focused)
    PhoneTap(onClick, modifier.onFocusChanged { focused = it.hasFocus }.height(height), corner = height / 2, pressTo = .96f, onFocus = onFocus, align = Alignment.Center) { down ->
        val white = solid || down
        val ink = if (white) Color(0xFF111111) else lerp(Color.White, Color(0xFF111111), sel)
        Box(Modifier.matchParentSize().clip(CircleShape).background(if (white) Color.White else lerp(Color(0x24FFFFFF), Color.White, sel))
            .then(if (white) Modifier else Modifier.border(1.dp, Color(0x24FFFFFF), CircleShape)))
        Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(painterResource(icon), null, Modifier.size(18.dp), tint = ink)
            Text(text, style = phoneText(15f, 20f, 500, ink), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Back, at a page's top left (the phone's own back gesture does the same). */
@Composable
internal fun PhoneBack(modifier: Modifier = Modifier) {
    val back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    PhoneRound(Ic.chevronLeft, "Back", modifier, iconSize = 15.dp) { back?.onBackPressed() }
}

/** "Recently played  Consoles and cloud", with "View all" at the right when [onAll] is given. Sideways 4 dp higher than its place:
 *  halfway between the games and what's over them. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneSection(title: String, sub: String, modifier: Modifier = Modifier, onAll: (() -> Unit)? = null) {
    val up = if (LocalPhone.current?.wide == true) 4.dp else 0.dp
    Row(modifier.offset(y = -up).fillMaxWidth().height(22.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.alignByBaseline(), maxLines = 1, style = TextStyle(fontFamily = com.metallic.chiaki.cloudpadui.ui.theme.InterTitle, fontSize = 16.sp, lineHeight = 22.sp,
            fontWeight = FontWeight(530), letterSpacing = (-.15).sp, color = Color.White, shadow = OverArt))
        Text(sub, Modifier.alignByBaseline().padding(start = 8.dp).weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontFamily = Inter, fontSize = 12.5.sp, letterSpacing = .2.sp, color = Color(0xFFC3C6CC), shadow = OverArt))
        if (onAll != null) PhoneTap(onAll, Modifier.wrapContentHeight(unbounded = true), corner = 12.dp, pressTo = .96f, label = "View all games") {
            Row(Modifier.padding(start = 12.dp, top = 11.dp, bottom = 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("View all", style = phoneText(13f, 18f, 500, shadow = OverArt), maxLines = 1)
                Icon(painterResource(Ic.chevronRight), null, Modifier.size(12.dp), tint = Color.White)
            }
        }
    }
}

/** A black tag, the platform tag's height: an icon and a short text. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhonePlayTag(icon: Int, text: String, height: Dp = 20.dp) {
    val shape = RoundedCornerShape(5.dp)
    val k = height / 20.dp
    Row(Modifier.height(height).clip(shape).background(Color(0xFF0B0B0D)).border(1.dp, Color(0x2EFFFFFF), shape).padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(painterResource(icon), null, Modifier.size(12.dp * k), tint = Color.White)
        // the font leaves more room over its digits than under them: raised so their middle is the icon's
        Text(text, Modifier.offset(y = (-.75).dp * k), style = phoneText(11f * k, 14f * k, 700), maxLines = 1)
    }
}

/** What a game tile shows. */
@Immutable
internal data class PhoneTile(
    val name: String, val platforms: List<String>, val remote: Boolean, val cloud: Boolean,
    val imageUrl: String?, val cacheKey: String?, val artKey: String?, val iconId: String?,
    val locked: Boolean = false, val plus: Boolean = false,
    /** the Cloud library and Remote Play show the store's master art (Home and the Cloud tab: the
     *  console's icons): how to look it up when all the list
     *  had was an icon (owned games outside the streaming list) */
    val store: StoreRef? = null
)

/** Where the store has a game: its concept, a product of it, or a title id. */
@Immutable
internal data class StoreRef(val concept: Long?, val product: String?, val titleId: String?)

/** Sony's own console icons ("…/appkgo/…/icon0.png"), told from the store's pictures by their address. */
private fun isConsoleIcon(url: String?) = url.isNullOrBlank() || "/appkgo/" in url || "/icon0" in url

/** This tile with the store's master art of [games]. */
internal fun PhoneTile.masterArt(games: List<com.metallic.chiaki.cloudplay.model.CloudGame>): PhoneTile {
    val g = games.firstOrNull { !isConsoleIcon(it.imageUrl) } ?: games.firstOrNull() ?: return this
    val key = g.conceptId.ifBlank { g.productId }
    return copy(iconId = null, artKey = null, imageUrl = g.imageUrl.ifBlank { imageUrl }, cacheKey = "cloud:$key:square",
        store = StoreRef(g.conceptId.toLongOrNull(), g.storeProductId.ifBlank { g.productId }, GameIcons.titleIdOf(g.productId)))
}

private suspend fun masterOf(ctx: android.content.Context, s: StoreRef): String? = runCatching {
    val id = s.concept
        ?: s.product?.let { p -> CloudScrape.cachedConceptForProduct(ctx, p) ?: CloudScrape.conceptIdForProduct(ctx, p) }
        ?: com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(ctx, s.titleId) ?: return@runCatching null
    (CloudScrape.peekArt(id) ?: CloudScrape.fetchArt(ctx, id)).masterUrl(512, 512)
}.getOrNull()

internal fun RecentGame.phoneTile(remote: Boolean = tag.remote): PhoneTile = PhoneTile(name, tag.platforms, remote, clouds.isNotEmpty(),
    imageUrl, cacheKey, artKey, titleId(), locked = clouds.isNotEmpty() && consoles.isEmpty() && clouds.first().plusLocked)

/** a console's own list: only its platform (everything there is Remote Play) */
internal fun Game.phoneTile(): PhoneTile = PhoneTile(name, listOf(plat.uppercase()).filter { it.isNotBlank() }, remote = false, cloud = false,
    imageUrl, "console:${titleId?.takeIf(String::isNotBlank) ?: name}:square", artKey, null, store = titleId?.let { StoreRef(null, null, it) })

/** The tile's picture, sized for a phone's sharper screen: the game's real icon. Nothing until it's looked up (the store art
 *  came first and then changed into the icon); the store art when there's no icon, or no answer in 2.5 s. */
@Composable
private fun rememberTileModel(t: PhoneTile): Any? {
    val ctx = LocalContext.current
    // "" = it has none, null = not known yet
    if (t.store != null) {
        val look = isConsoleIcon(t.imageUrl)
        val master by produceState<String?>(if (look) null else "", t.store, look) {
            if (!look) { value = ""; return@produceState }
            val late = this.launch { kotlinx.coroutines.delay(2500); if (value == null) value = "" }
            val found = masterOf(ctx, t.store)
            late.cancel()
            value = found.orEmpty()
        }
        return remember(t, master) {
            val m = master
            when {
                m == null -> null
                m.isNotEmpty() -> stableImageRequest(ctx, m, "master:${m.hashCode()}:p", 512, 512)
                !t.imageUrl.isNullOrBlank() -> (t.cacheKey ?: t.imageUrl).let { key ->
                    stableImageRequest(ctx, t.imageUrl, key, 512, 512).newBuilder().memoryCacheKey("$key:p").build() }
                t.artKey != null -> artUri(t.artKey, if (t.artKey == "goose") "cover" else "icon")
                else -> null
            }
        }
    }
    val icon by produceState(if (t.iconId == null) "" else GameIcons.cached(ctx, t.iconId), t.iconId) {
        val id = t.iconId
        value = if (id == null) "" else GameIcons.cached(ctx, id)
        if (id == null || value != null) return@produceState
        val late = this.launch { kotlinx.coroutines.delay(2500); if (value == null) value = "" }
        val found = GameIcons.icon(ctx, id)
        late.cancel()
        value = found.orEmpty()
    }
    return remember(t, icon) {
        val i = icon
        when {
            i == null -> null
            i.isNotEmpty() -> stableImageRequest(ctx, if ("/vulcan/" in i && '?' !in i) "$i?w=512&thumb=1" else i, "icon:${t.iconId}:p", 512, 512)
            t.imageUrl != null -> (t.cacheKey ?: t.imageUrl).let { key ->
                stableImageRequest(ctx, t.imageUrl, key, 512, 512).newBuilder().memoryCacheKey("$key:p").build() }
            t.artKey != null -> artUri(t.artKey, if (t.artKey == "goose") "cover" else "icon")
            else -> null
        }
    }
}

/** Just the picture, rounded, with its edge and shadow. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneArtSquare(t: PhoneTile, modifier: Modifier = Modifier, corner: Dp = 9.dp, dim: () -> Float = { 0f }, over: @Composable BoxScope.() -> Unit = {}) {
    val shape = RoundedCornerShape(corner)
    Box(modifier.phoneLift(corner).clip(shape).background(Palette.Card)) {
        rememberTileModel(t)?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Box(Modifier.fillMaxSize().drawBehind { val d = dim(); if (d > 0f) drawRect(Color.Black, alpha = d) })
        if (t.locked) {
            Box(Modifier.fillMaxSize().background(Color(0x8C000000)))
            Row(Modifier.align(Alignment.TopEnd).padding(7.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xFFFFC72C)).padding(horizontal = 5.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(painterResource(Ic.plus), "PS Plus", Modifier.size(12.dp), tint = Color.Black)
                Icon(painterResource(com.pylux.stream.R.drawable.ic_lock_white), "Locked", Modifier.size(10.dp), tint = Color.Black)
            }
        }
        over()
        Box(Modifier.fillMaxSize().phoneEdge(corner, 1.3f))
    }
}

/** A tile's platform tag, then how it plays. */
@Composable
internal fun PhoneTileTags(t: PhoneTile) {
    Row(Modifier.height(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (t.platforms.isNotEmpty()) SplitPlatformTag(t.platforms, scale = 20f / 24f)
        if (t.plus) PlusTag(20f / 24f)
        StreamIcons(t.remote, t.cloud, size = 18.dp)
    }
}

/** One of the buttons on something frosted over (a console in rest mode: Wake, Stream). */
@Immutable
internal class PhoneVersion(val name: String, val icon: Int?, /** false: it can't be streamed right now (the tap says so) */ val available: Boolean,
                            /** in the circle instead of the play mark */ val mark: Int? = null, val play: () -> Unit)

/** A round play button (a lock when it can't be played). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhonePlayMark(size: Dp, locked: Boolean, modifier: Modifier = Modifier, icon: Int? = null) {
    Box(modifier.size(size).clip(CircleShape).background(Color(0x47FFFFFF)).border(1.dp, Color(0x24FFFFFF), CircleShape), contentAlignment = Alignment.Center) {
        if (locked || icon != null) Icon(painterResource(if (locked) Ic.cloudLock else icon!!), null, Modifier.size(size * .45f), tint = Color.White)
        else Box(Modifier.size(size * .41f).drawWithCache {
            // its weight in the middle of the circle, not its box: a touch to the right
            val w = this.size.width; val h = this.size.height; val x = w * .22f
            val p = androidx.compose.ui.graphics.Path().apply { moveTo(x, h * .06f); lineTo(x + w * .78f, h * .5f); lineTo(x, h * .94f); close() }
            val join = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx(), join = androidx.compose.ui.graphics.StrokeJoin.Round)
            onDrawBehind { drawPath(p, Color.White); drawPath(p, Color.White, style = join) }
        })
    }
}

/** A tile tapped once: its picture frosts over and a play button comes up; the next tap plays it ([locked]: a lock, the tap
 *  says why). It keeps a stray tap from starting a game: one that asks how to play first doesn't need it. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BoxScope.PhoneFrost(t: PhoneTile, on: Boolean, locked: Boolean, /** sideways: a smaller tile */ small: Boolean = false) {
    val k = animateFloatAsState(if (on) 1f else 0f, tween(if (on) 260 else 180, easing = PhoneEase), label = "frost")
    val shown by remember { derivedStateOf { k.value > 0f } }
    if (!shown && !on) return
    val blurs = Build.VERSION.SDK_INT >= 31
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = k.value }) {
        if (blurs) rememberTileModel(t)?.let {
            AsyncImage(it, null, Modifier.fillMaxSize().graphicsLayer { scaleX = 1.08f; scaleY = 1.08f }.blur(16.dp), contentScale = ContentScale.Crop) }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(if (blurs) listOf(Color(0x24FFFFFF), Color(0x5208090C)) else listOf(Color(0x8008090C), Color(0xB308090C)))))
    }
    PhonePlayMark(if (small) 46.dp else 58.dp, locked, Modifier.align(Alignment.Center).graphicsLayer { alpha = k.value; val s = .8f + .2f * k.value; scaleX = s; scaleY = s })
}

/** The buttons on something frosted over, side by side: each takes its share of it (a controller stays on the tile itself:
 *  its press asks which). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneChoices(title: String, on: Boolean, choices: List<PhoneVersion>, onLong: (() -> Unit)?, small: Boolean = false, k: () -> Float) {
    val comeUp = Modifier.graphicsLayer { alpha = k(); val s = .8f + .2f * k(); scaleX = s; scaleY = s }
    Row(Modifier.fillMaxSize().padding(horizontal = if (small) 3.dp else 6.dp)) {
        choices.forEach { v ->
            PhoneTap(v.play, Modifier.weight(1f).fillMaxHeight().focusProperties { canFocus = false }, enabled = on, onLong = onLong,
                label = "$title, ${v.name}", align = Alignment.Center) {
                Column(comeUp, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(if (small) 6.dp else 8.dp)) {
                    PhonePlayMark(if (small) 36.dp else 50.dp, locked = false, Modifier.graphicsLayer { alpha = if (v.available) 1f else .4f }, icon = v.mark)
                    Row(Modifier.graphicsLayer { alpha = if (v.available) 1f else .55f }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (small) 3.dp else 5.dp)) {
                        // (a longer name fills the small tile's half by itself)
                        if (v.icon != null && (!small || v.name.length < 4)) Icon(painterResource(v.icon), null, Modifier.size(if (small) 13.dp else 17.dp), tint = Color.White)
                        Text(v.name, style = phoneText(if (small) 10.5f else 13f, if (small) 14f else 17f, 700, Color.White, OverArt), maxLines = 1)
                    }
                }
            }
        }
    }
}

/** Held upright: the picture, its name and tags under it. [armed]: tapped once, the next tap plays it. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneGridTile(t: PhoneTile, modifier: Modifier = Modifier, armed: Boolean = false, locked: Boolean = t.locked, onLong: (() -> Unit)? = null, onFocus: (() -> Unit)? = null,
                           menu: @Composable BoxScope.() -> Unit = {}, onClick: () -> Unit) {
    Column(modifier) {
        PhoneTap(onClick, Modifier.fillMaxWidth().aspectRatio(1f), corner = 9.dp, onLong = onLong, onFocus = onFocus, label = if (armed) "Play ${t.name}" else t.name) {
            PhoneArtSquare(t, Modifier.fillMaxSize()) { PhoneFrost(t, armed, locked) }
            menu()
        }
        Text(t.name, Modifier.padding(start = 1.dp, top = 8.dp), style = phoneText(12.5f, 16f, 500, shadow = OverArt), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(Modifier.padding(start = 1.dp, top = 5.dp)) { PhoneTileTags(t) }
    }
}

/** Held sideways: one row of these, only the picture (the page has the front one's logo); the others are a little darker than the one at the [front].
 *  [armed]: tapped and its art is up, so it's frosted over and the next tap plays it. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneRowTile(t: PhoneTile, front: Boolean, modifier: Modifier = Modifier, size: Dp = 104.dp, armed: Boolean = false, locked: Boolean = t.locked,
                          onLong: (() -> Unit)? = null, onFocus: (() -> Unit)? = null, menu: @Composable BoxScope.() -> Unit = {}, onClick: () -> Unit) {
    val k = animateFloatAsState(if (front) 1f else 0f, tween(260, easing = PhoneEase), label = "front")
    PhoneTap(onClick, modifier.size(size), corner = 9.dp, onLong = onLong, onFocus = onFocus, label = if (armed) "Play ${t.name}" else t.name) {
        PhoneArtSquare(t, Modifier.fillMaxSize(), dim = { .14f * (1f - k.value) }) { PhoneFrost(t, armed, locked, small = true) }
        menu()
    }
}

/** Fades a scrolling thing out at its top and bottom edge (heights in dp), only while it's scrolled there. */
internal fun Modifier.phoneFade(top: Dp = 0.dp, topFrom: Dp = 0.dp, bottom: Dp = 0.dp, start: Dp = 0.dp, end: Dp = 0.dp, on: () -> Boolean = { true }): Modifier =
    graphicsLayer { compositingStrategy = if (on()) CompositingStrategy.Offscreen else CompositingStrategy.Auto }.drawWithContent {
        drawContent()
        if (!on()) return@drawWithContent
        val h = size.height; val w = size.width
        if (top > 0.dp) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), topFrom.toPx(), top.toPx()), blendMode = BlendMode.DstIn)
        if (bottom > 0.dp) drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), h - bottom.toPx(), h), blendMode = BlendMode.DstIn)
        if (start > 0.dp) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, start.toPx()), blendMode = BlendMode.DstIn)
        if (end > 0.dp) drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), w - end.toPx(), w), blendMode = BlendMode.DstIn)
    }

/** Your picture with your status on it: opens the side menu. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneAvatar(url: String, modifier: Modifier = Modifier, size: Dp = 36.dp, onClick: () -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(url) { if (url.isNotBlank()) OnlineStatus.refresh(ctx) }
    PhoneTap(onClick, modifier.size(size), corner = size / 2, pressTo = .94f, label = "Side menu") {
        Box(Modifier.fillMaxSize().phoneLift(size / 2, 6.dp).clip(CircleShape).background(Color(0xFF34436A)).border(1.dp, Color(0x1FFFFFFF), CircleShape), contentAlignment = Alignment.Center) {
            if (url.isNotBlank()) AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(painterResource(Ic.setIcon("acc")), null, Modifier.size(size * .5f), tint = Color.White)
        }
        if (url.isNotBlank()) Box(Modifier.align(Alignment.BottomEnd).offset(1.dp, 1.dp).size(12.dp).clip(CircleShape).background(Palette.Bg).padding(1.5.dp),
            contentAlignment = Alignment.Center) { PresenceIcon(OnlineStatus.current, Modifier.requiredSize(16.5.dp)) }
    }
}

internal val PhoneBarThick = 62.dp

/**
 * The bar: Home, Remote Play and Cloud, and search in its own bubble. At the bottom upright; sideways it stays at the same
 * end of the phone, which is then the right side, or the left turned the other way.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun BoxScope.PhoneBar(selected: Int, wide: Boolean, modifier: Modifier = Modifier, /** for each of the bar's four, search the last */ slot: (Int) -> Modifier = { Modifier }, onTab: (Int) -> Unit, onSearch: () -> Unit) {
    val at = LocalPhone.current ?: return
    val glass = Modifier.background(Color(0xE6191A1E))
    // the same bar both ways
    val thick = PhoneBarThick; val round = thick / 2; val thumb = round - 4.dp
    val tabs = listOf(Triple(Ic.home, "Home", 0), Triple(Ic.remotePlay, "Remote Play", 1), Triple(Ic.cloud, "Cloud", 2))
    @Composable fun pill(modifier: Modifier) {
        BoxWithConstraints(modifier.phoneLift(round, 14.dp).clip(RoundedCornerShape(round)).then(glass).phoneEdge(round, 1.4f).padding(4.dp)) {
            val step = (if (wide) maxHeight else maxWidth) / 3
            // (Home at the end it has upright)
            val slotNow = if (wide && !at.barLeft) 2 - selected else selected
            val pos by animateDpAsState(step * slotNow, tween(340, easing = PhoneEase), label = "thumb")
            Box((if (wide) Modifier.offset(y = pos).fillMaxWidth().height(step) else Modifier.offset(x = pos).fillMaxHeight().width(step))
                .phoneLift(thumb, 3.dp).clip(RoundedCornerShape(thumb)).background(Color.White))
            for ((icon, name, i) in tabs) {
                val slot = if (wide && !at.barLeft) 2 - i else i
                val ink by androidx.compose.animation.animateColorAsState(if (i == selected) Color(0xFF0B0C0D) else Palette.Text2, tween(250), label = "ink")
                PhoneTap({ onTab(i) }, slot(i).then(if (wide) Modifier.offset(y = step * slot).fillMaxWidth().height(step) else Modifier.offset(x = step * slot).fillMaxHeight().width(step)),
                    corner = thumb, pressTo = .94f, label = name, align = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Icon(painterResource(icon), null, Modifier.size(24.dp), tint = ink)
                        Text(name, style = phoneText(11.5f, 14f, 500, ink).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                            maxLines = if (wide) 2 else 1)
                    }
                }
            }
        }
    }
    @Composable fun bubble() = PhoneTap(onSearch, slot(3).size(thick), corner = round, pressTo = .94f, label = "Search", align = Alignment.Center) {
        Box(Modifier.fillMaxSize().phoneLift(round, 14.dp).clip(CircleShape).then(glass).phoneEdge(round, 1.4f))
        Icon(painterResource(Ic.search), null, Modifier.size(25.dp), tint = Color.White)
    }
    if (wide) Column(modifier.align(if (at.barLeft) Alignment.CenterStart else Alignment.CenterEnd).fillMaxHeight()
        .padding(top = maxOf(20.dp, at.top + 4.dp), bottom = at.barUp, start = if (at.barLeft) at.barSide else 0.dp, end = if (at.barLeft) 0.dp else at.barSide).width(thick), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (!at.barLeft) bubble(); pill(Modifier.weight(1f).fillMaxWidth()); if (at.barLeft) bubble()
    } else Row(modifier.align(Alignment.BottomCenter).padding(start = 20.dp, end = 20.dp, bottom = at.barUp).widthIn(max = 460.dp).height(thick), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        pill(Modifier.weight(1f).fillMaxHeight()); bubble()
    }
}

/** Tabs in one track with a white thumb that slides (All / Owned / PS Plus). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneSegments(items: List<Pair<String, Int?>>, selected: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    BoxWithConstraints(modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(Color(0x1AFFFFFF)).padding(3.dp)) {
        val step = maxWidth / items.size
        val x by animateDpAsState(step * selected, tween(280, easing = PhoneEase), label = "seg")
        Box(Modifier.offset(x = x).width(step).fillMaxHeight().clip(RoundedCornerShape(17.dp)).background(Color.White))
        items.forEachIndexed { i, (name, icon) ->
            val ink by androidx.compose.animation.animateColorAsState(if (i == selected) Color(0xFF0C0D0E) else Color(0xFFD0D3D8), tween(220), label = "segInk")
            PhoneTap({ onSelect(i) }, Modifier.offset(x = step * i).width(step).fillMaxHeight(), corner = 17.dp, label = name, align = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (icon != null) Icon(painterResource(icon), null, Modifier.size(15.dp), tint = ink)
                    Text(name, style = phoneText(13.5f, 18f, 500, ink), maxLines = 1)
                }
            }
        }
    }
}

/* ---------- the light behind Remote Play ---------- */

/** The TV's own light (LightShine), softer, over a deep blue page: one opaque pass with a little noise, so it never bands. */
private const val PHONE_LIGHT = """
uniform float2 iRes;
uniform float iTime;
half4 main(float2 p) {
    float2 d = p - float2(0.16 * iRes.x, -0.05 * iRes.y);
    float r = length(d) / iRes.y;
    float a = atan(d.y, d.x);
    float fan = smoothstep(0.20, 0.75, a) * (1.0 - smoothstep(1.85, 2.45, a));
    float s = pow(0.5 + 0.5 * sin(a * 6.0 + iTime * 0.10), 2.0) * 0.50;
    s += pow(0.5 + 0.5 * sin(a * 11.0 - iTime * 0.07 + 1.7), 3.0) * 0.35;
    s += pow(0.5 + 0.5 * sin(a * 17.0 + iTime * 0.05 + 0.6), 4.0) * 0.15;
    s = clamp(s * 1.3, 0.0, 1.0);
    float sep = smoothstep(0.03, 0.30, r) * (1.0 - smoothstep(0.45, 0.95, r));
    float rays = mix(1.0, 0.74 + 0.26 * s, sep);
    float cone = fan * rays * exp(-r * 2.3) * 0.90;
    float haze = exp(-r * 1.4) * 0.12;
    float y = p.y / iRes.y;
    float down = 1.0 - smoothstep(0.25, 0.86, y);
    float2 e = d / iRes.y;
    e.x *= 0.6;
    float base = exp(-dot(e, e) * 6.0) * 0.85;
    float breathe = 0.90 + 0.10 * sin(iTime * 0.35);
    float v = clamp(((cone + haze) * down + base) * 0.17 * breathe, 0.0, 1.0);
    float3 c = float3(0.040, 0.043, 0.047) + float3(0.004, 0.034, 0.150) * (1.0 - smoothstep(0.05, 0.95, y)) + float3(0.20, 0.43, 1.0) * v;
    c += (fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
    return half4(half3(c), 1.0);
}
"""

@Composable
internal fun PhoneLight(modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT >= 33) PhoneLightLive(modifier) else PhoneLightStill(modifier)
}

@RequiresApi(33)
@Composable
private fun PhoneLightLive(modifier: Modifier) {
    val shader = remember { RuntimeShader(PHONE_LIGHT) }
    val brush = remember { ShaderBrush(shader) }
    val t = remember { mutableFloatStateOf(9f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) androidx.compose.runtime.withFrameNanos { now ->
            if (last == 0L) last = now
            // it drifts slowly: every 32 ms is plenty
            if (now - last >= 32_000_000L) { t.floatValue += ((now - last) / 1e9f).coerceAtMost(.1f); last = now }
        }
    }
    Spacer(modifier.fillMaxSize().drawBehind {
        shader.setFloatUniform("iRes", size.width, size.height)
        shader.setFloatUniform("iTime", t.floatValue)
        drawRect(brush)
    })
}

/** Android 12 and older have no such shaders: the same light worked out once into a small picture. */
@Composable
private fun PhoneLightStill(modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val w = 180; val h = (w * maxHeight.value / maxWidth.value.coerceAtLeast(1f)).toInt().coerceIn(60, 480)
        val pic by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, h) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { stillLight(w, h) }.asImageBitmap()
        }
        pic?.let { androidx.compose.foundation.Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.High) }
    }
}

private fun stillLight(w: Int, h: Int): android.graphics.Bitmap {
    fun smooth(a: Float, b: Float, x: Float): Float { val k = ((x - a) / (b - a)).coerceIn(0f, 1f); return k * k * (3f - 2f * k) }
    val px = IntArray(w * h); val rnd = java.util.Random(7)
    for (y in 0 until h) for (x in 0 until w) {
        val dx = (x - .16f * w) / h; val dy = (y + .05f * h) / h
        val r = kotlin.math.hypot(dx, dy); val a = kotlin.math.atan2(dy, dx); val v0 = y.toFloat() / h
        val fan = smooth(.20f, .75f, a) * (1f - smooth(1.85f, 2.45f, a))
        val rays = 1f - .12f * smooth(.03f, .30f, r) * (1f - smooth(.45f, .95f, r))
        val e = .36f * dx * dx + dy * dy
        val v = ((fan * rays * kotlin.math.exp(-r * 2.3f) * .9f + kotlin.math.exp(-r * 1.4f) * .12f) * (1f - smooth(.25f, .86f, v0)) + kotlin.math.exp(-e * 6f) * .85f) * .17f
        val deep = 1f - smooth(.05f, .95f, v0); val n = (rnd.nextFloat() - .5f) / 200f
        fun c(b: Float, d: Float, l: Float) = ((b + d * deep + l * v + n) * 255f + .5f).toInt().coerceIn(0, 255)
        px[y * w + x] = (255 shl 24) or (c(.040f, .004f, .20f) shl 16) or (c(.043f, .034f, .43f) shl 8) or c(.047f, .150f, 1f)
    }
    return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
}
