package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.padding
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.flow.first
import androidx.tv.material3.ClickableSurfaceColors
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.contentColorFor
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.floor

/* PS App focus selector (PSMFocusHighlightView): a thin WHITE/SILVER ring (the mockup base is gold at only
   24% alpha, which reads white) with a bright white arc travelling clockwise, a 135-degree sheen that
   sweeps across the item, and a 300 ms focus flash. NOT gold, no bloom, no zoom. */
private val Base = Color(0x47FFFFFF)   // faint plain white (~28%)
private val FlashBrush = SolidColor(Color.White)
private val BaseBrush = SolidColor(Base)

private fun frac(x: Float) = x - floor(x)

/** faint white ring everywhere, bright white comet peaking at t=0.5 */
private fun ringColor(t: Float): Color {
    val d = abs(frac(t) - 0.5f)
    return when {
        d < 0.07f -> Color.White
        d < 0.2f -> lerp(Color.White, Base, (d - 0.07f) / 0.13f)
        else -> Base
    }
}

/** One cached sweep gradient for the comet; it travels by rotating the shader's local matrix each frame
 *  (no per-frame colour arrays or brushes). */
private class Comet {
    private val n = 72
    private val shader = android.graphics.SweepGradient(
        0f, 0f,
        IntArray(n) { ringColor(it / (n - 1f) + 0.375f).toArgb() },
        FloatArray(n) { it / (n - 1f) }
    )
    private val m = android.graphics.Matrix()
    val brush: Brush = ShaderBrush(shader)
    /** the same shader for an Android canvas (the comet's own RenderNode, see GlideHost) */
    val paint = android.graphics.Paint().apply { shader = this@Comet.shader }
    fun place(cx: Float, cy: Float, phase: Float) {
        m.setRotate(phase * 360f); m.postTranslate(cx, cy); shader.setLocalMatrix(m)
    }
}

// sheen = the mockup's `.hl .sheen` verbatim: linear-gradient(135deg, Min 0%, Min 20%, Low 40%, Mid 50%,
// High 60%, Mid 70%, Low 80%, Min 100%) with Min=transparent, Low=rgba(31,38,52,.0001), Mid=rgba(60,59,62,.2),
// High=rgba(155,127,94,.2443) — a soft grey->bronze wash, not a white streak.
private val SheenStops = arrayOf(
    0.0f to Color(0x00000000), 0.2f to Color(0x00000000),
    0.4f to Color(0x001F2634), 0.5f to Color(0x333C3B3E), 0.6f to Color(0x3E9B7F5E),
    0.7f to Color(0x333C3B3E), 0.8f to Color(0x001F2634), 1.0f to Color(0x00000000)
)

/** The selector's short fade, out on the item it leaves and in on the one it reaches: the mockup's --t1 (150 ms, linear).
 *  Ring and button colours share it, so a button turns white in step with its ring. */
private const val SELECTOR_FADE_MS = 150

/**
 * The PS5's focus fade (firmware UI2.FocusRenderWidget: DefaultFadeInTime 0, DefaultFadeOutTime 0.2 s,
 * DefaultKeyRepeatFadeOutRate 3): the item reached lights up at once, the one left fades out over 0.2 s, 3x faster
 * while keys repeat. A held D-pad is told apart by focus pace (items gaining focus < 250 ms apart), so it works in
 * pop-up windows too, where the app never sees the keys. Debug "Preview: PS5 selector fade"; off = the old 150 ms
 * fade both ways.
 */
internal object FocusPace {
    private var last = 0L
    private var prev = 0L
    fun gained() {
        val now = System.nanoTime()
        if (now - last < 16_000_000L) return   // the same focus change seen twice (ring + colours)
        prev = last; last = now
    }
    /** focus has been moving fast (a held key): the last two items gained it < 250 ms apart, the last just now */
    val repeating: Boolean get() { val now = System.nanoTime(); return last - prev < 250_000_000L && now - last < 300_000_000L }
}

private val ps5Fade get() = com.metallic.chiaki.cloudpadui.data.DebugFlags.ps5SelectorFade

/** How long the selector takes to reach [focused]: the PS5's fade, or the old 150 ms both ways. */
private fun fadeMs(focused: Boolean): Int = when {
    !ps5Fade -> SELECTOR_FADE_MS
    focused -> 0
    FocusPace.repeating -> 67
    else -> 200
}

@Composable
internal fun selectorAlpha(focused: Boolean): State<Float> {
    if (focused) LaunchedEffect(Unit) { FocusPace.gained() }
    return animateFloatAsState(if (focused) 1f else 0f, tween(fadeMs(focused), easing = LinearEasing), label = "selector")
}

/** tv Surfaces switch colour instantly on focus. These fade to it, on a change of [focused] or of the colours themselves
 *  (a tab becoming the selected one). Same defaults as ClickableSurfaceDefaults.colors. */
@Composable
internal fun fadeSurfaceColors(
    focused: Boolean,
    containerColor: Color,
    focusedContainerColor: Color,
    contentColor: Color = contentColorFor(containerColor),
    focusedContentColor: Color = contentColorFor(focusedContainerColor),
    pressedContainerColor: Color? = null,
    pressedContentColor: Color? = null
): ClickableSurfaceColors {
    @Suppress("NAME_SHADOWING") val focused = focused && !PhoneUi.quiet
    if (focused) LaunchedEffect(Unit) { FocusPace.gained() }
    val spec = tween<Color>(fadeMs(focused), easing = LinearEasing)
    val container by animateColorAsState(if (focused) focusedContainerColor else containerColor, spec, label = "selectorContainer")
    val content by animateColorAsState(if (focused) focusedContentColor else contentColor, spec, label = "selectorContent")
    return ClickableSurfaceDefaults.colors(
        containerColor = container, contentColor = content,
        focusedContainerColor = container, focusedContentColor = content,
        pressedContainerColor = pressedContainerColor ?: container, pressedContentColor = pressedContentColor ?: content
    )
}

/** Whether the enclosing side menu row has the selector: its Surface sits inside a frame that tracks focus for it. */
internal val LocalFrameFocused = compositionLocalOf { false }

/** [corner] = the ring's (outer) corner radius; [inset] = how far the item sits inside this box (its padding),
 *  so the sheen covers only the item like the mockup's `.fill` (inset 5px), not the gap up to the ring. */
@Composable
fun BoxScope.PsFocusRing(focused: Boolean, corner: Dp, inset: Dp = 5.dp, outset: Dp = 0.dp) {
    // [outset]: the ring this far outside the box (a row that fills its box: on its edge the ring read as drawn inward).
    // The ring, its sheen and what the gliding selector is told all use the grown box; the sheen still covers the item only
    // no wrapper box: the touch watcher has to stay a sibling of the item (it shares touches with its siblings only; in
    // a box of its own it took every tap on the side menu). Each layer grows by [outset] itself
    PsFocusRingIn(focused, corner + outset, inset + outset, outset)
}

/** This box grown by [d] on every side (drawn and reported outside its parent's bounds; not clipped by the parent). */
private fun Modifier.outsetBy(d: Dp): Modifier = layout { measurable, constraints ->
    val o = d.roundToPx()
    val p = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(constraints.maxWidth + 2 * o, constraints.maxHeight + 2 * o))
    layout(constraints.maxWidth, constraints.maxHeight) { p.place(-o, -o) }
}

@Composable
private fun BoxScope.PsFocusRingIn(focused: Boolean, corner: Dp, inset: Dp, outset: Dp = 0.dp) {
    val alpha = selectorAlpha(focused && !PhoneUi.quiet)
    // only while focused or fading out, so an idle tile has no frame clock. Derived: the fade itself is read while
    // drawing and recomposes nothing.
    val live by remember(alpha) { derivedStateOf { alpha.value > 0f } }
    // Debug "gliding selector": this item only reports where it is; the screen's one ring glides to it. Its shine stays
    // here (it belongs to the item, clipped to its shape).
    val glide = LocalGlide.current
    if (glide != null) GlideReport(glide, focused, corner, outset)
    if (focused || live) SelectorRing(focused, alpha, corner, inset, drawRing = glide == null, outset = outset)
}

/**
 * A full-screen popup (the tips) over a window: that window's endless animations (the selector's comet, shine and glide
 * clock, the hero's drift) wait while it's covered. Both windows drew every frame and each took ~14 ms: at 120 Hz on
 * the Tab S9 nearly every frame of the popup missed (the tips' "lag"). [covered] = the covered window's root view.
 */
/** A named mark in a system trace (app tracing on): which of the app's frame loops ran this frame. Nothing otherwise. */
internal fun traceTick(name: String) {
    if (android.os.Build.VERSION.SDK_INT >= 29 && android.os.Trace.isEnabled()) { android.os.Trace.beginSection(name); android.os.Trace.endSection() }
}

internal object WindowCover {
    private val state = androidx.compose.runtime.mutableStateOf<android.view.View?>(null)
    var covered: android.view.View?
        get() = state.value
        set(v) { state.value = v }
}

/** Returns at once unless [root]'s window is covered; then when it's uncovered. */
internal suspend fun awaitUncovered(root: android.view.View) {
    if (WindowCover.covered === root) androidx.compose.runtime.snapshotFlow { WindowCover.covered }.first { it !== root }
}

@Composable
private fun BoxScope.SelectorRing(focused: Boolean, alpha: State<Float>, corner: Dp, inset: Dp, drawRing: Boolean = true, outset: Dp = 0.dp) {
    // comet: shared frame clock (absolute time) so it stays synced and never restarts between elements.
    // Read only inside draw -> re-draw each frame without recomposing.
    val clock = remember { mutableLongStateOf(0L) }
    val root = androidx.compose.ui.platform.LocalView.current.rootView
    if (drawRing) LaunchedEffect(Unit) { while (true) { awaitUncovered(root); withInfiniteAnimationFrameMillis { traceTick("cp:ring"); clock.longValue = it } } }
    // sheen: the mockup's WAAPI keyframes exactly — translate t0 -> t1 LINEARLY over the first 47% of a
    // 10.5 s cycle, then hold (both ends are fully transparent over the item). Restarts on every focus.
    // sheen: the mockup's WAAPI keyframes exactly - translate t0 -> t1 LINEARLY over the first 47% of a 10.5 s cycle,
    // then hold (both ends are fully transparent over the item). Restarts on every focus. (A firmware-timed version, a
    // 2.5 s sweep every 5 s on a shared clock, was too fast: back to this)
    val sheen = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            awaitUncovered(root)
            sheen.snapTo(0f)
            sheen.animateTo(1f, tween(4935, easing = LinearEasing))
            delay(5565)
        }
    }
    val flash = remember { Animatable(0f) }
    LaunchedEffect(focused) { if (focused) { flash.snapTo(1f); flash.animateTo(0f, tween(320)) } }
    val comet = remember { Comet() }

    // sheen layer = the item only, clipped to its rounded shape. zIndex: a focused tv Surface raises its z.
    // The band is a RenderNode of our own (Android 10+), moved and faded straight on the node: redrawn, or moved as a
    // Compose layer (an offset counts as a position change there), the whole window was re-recorded, so the TV redrew
    // all 1920 x 1080 on every frame of a sweep. This way only the item's clip is (clipped to its bounds as well, so only
    // the item counts as changed)
    val fade = alpha
    val view = androidx.compose.ui.platform.LocalView.current
    val sheenNode = remember { if (android.os.Build.VERSION.SDK_INT >= 29) android.graphics.RenderNode("cp-sheen").apply { setHasOverlappingRendering(false) } else null }
    // R and K of the recording (px)
    val sheenRk = remember { FloatArray(2) }
    fun sheenAt(v: Float, a: Float): Boolean {
        val node = sheenNode ?: return false
        val r = sheenRk[0]; val k = sheenRk[1]
        val tr = -(4 * r + k) + 3 * r * v
        val c1 = node.setTranslationX(tr); val c2 = node.setTranslationY(tr); val c3 = node.setAlpha(a)
        return c1 || c2 || c3
    }
    if (sheenNode != null) LaunchedEffect(sheenNode) {
        androidx.compose.runtime.snapshotFlow { sheen.value to fade.value }.collect { (v, a) ->
            if (sheenNode.hasDisplayList() && sheenAt(v, a)) view.parent?.onDescendantInvalidated(view, view)
        }
    }
    Spacer(
        Modifier.matchParentSize().outsetBy(outset).zIndex(100f).padding(inset).clipToBounds()
            .clip(RoundedCornerShape((corner - inset).coerceAtLeast(0.dp)))
            .drawWithCache {
                // mockup: K = 5 (ring outset), R = max(itemW, itemH) + 2K, sheen box = 5R x 5R,
                // translate -(4R+K) -> -(R+K). Gradient (0,0)->(5R,5R) == CSS 135deg on a square.
                val k = 5.dp.toPx()
                val r = maxOf(size.width, size.height) + 2 * k
                val box = 5 * r
                val band = Brush.linearGradient(*SheenStops, start = Offset.Zero, end = Offset(box, box))   // once per size
                val rect = Size(box, box)
                onDrawBehind {
                    val nc = drawContext.canvas.nativeCanvas
                    if (sheenNode != null && nc.isHardwareAccelerated) {
                        if (sheenRk[0] != r || sheenRk[1] != k || !sheenNode.hasDisplayList()) {
                            sheenRk[0] = r; sheenRk[1] = k
                            val side = kotlin.math.ceil(box).toInt()
                            sheenNode.setPosition(0, 0, side, side)
                            val rc = sheenNode.beginRecording(side, side)
                            rc.drawRect(0f, 0f, box, box, android.graphics.Paint().apply {
                                shader = android.graphics.LinearGradient(0f, 0f, box, box,
                                    IntArray(SheenStops.size) { SheenStops[it].second.toArgb() },
                                    FloatArray(SheenStops.size) { SheenStops[it].first },
                                    android.graphics.Shader.TileMode.CLAMP)
                            })
                            sheenNode.endRecording()
                        }
                        // (now, not read as state: the collector above moves it from here on)
                        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { sheenAt(sheen.value, fade.value) }
                        nc.drawRenderNode(sheenNode)
                    } else {
                        // older Android, or drawn into a bitmap: redrawn every frame of the sweep (as before)
                        val tr = -(4 * r + k) + 3 * r * sheen.value
                        translate(tr, tr) { drawRect(band, size = rect, alpha = fade.value) }
                    }
                }
            }
    )
    // ring + travelling comet + focus-landing flash
    if (drawRing) Canvas(Modifier.matchParentSize().outsetBy(outset).zIndex(100f)) {
        val w = size.width; val h = size.height
        val c = corner.toPx()
        fun ring(sw: Float, brush: Brush, alpha: Float = 1f) = drawRoundRect(
            brush = brush, topLeft = Offset(sw / 2, sw / 2), size = Size(w - sw, h - sw),
            cornerRadius = CornerRadius(c, c), style = Stroke(sw), alpha = alpha
        )
        comet.place(w / 2, h / 2, (clock.longValue % 7500L) / 7500f)   // one lap per 7.5 s
        val a = alpha.value
        // a waking console's colour (SelectorTint): the ring itself takes it, comet and all (multiplied in)
        val tint = SelectorTint.color
        if (tint != null) drawContext.canvas.saveLayer(androidx.compose.ui.geometry.Rect(0f, 0f, w, h), androidx.compose.ui.graphics.Paint())
        ring(2.dp.toPx(), comet.brush, alpha = a)
        val f = flash.value
        if (f > 0f) ring(2.6.dp.toPx(), FlashBrush, alpha = f * 0.7f * a)
        if (tint != null) { drawRect(tint, blendMode = androidx.compose.ui.graphics.BlendMode.Modulate); drawContext.canvas.restore() }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Gliding selector (Debug "Preview: gliding selector"): the PS5's model. One ring per screen; each item reports where it
// is, and the ring warps to the focused one (position, size and corner radius) in 250 ms, redirecting mid-way when the
// D-pad is pressed again. When the focused item itself moves (a row scrolls, a page slides) the ring moves with it exactly.

/** The most recent gliding selector on screen (Home's), so code outside its content (a tab switch) can reach it. */
internal object ActiveGlide {
    var current: GlideSelector? = null
    /** A side popup's own selector while it's open: every other host hides its ring meanwhile (the menu's stayed on the
     *  row the popup opened from, two selectors at once) */
    var popup by androidx.compose.runtime.mutableStateOf<GlideSelector?>(null)
}

/** The screen's selector, set by [GlideHost]; null = every item draws its own ring (the old way). */
internal val LocalGlide = androidx.compose.runtime.staticCompositionLocalOf<GlideSelector?> { null }

/**
 * The PS5's focus renderer (Sce.PlayStation.PUI FocusRenderWidget; formulas from the decompiled per-frame update,
 * constants read from the module): a 250 ms warp on Sony's curve that starts 46-90% of the way (more for longer
 * jumps), from the rectangle drawn right now; a 0.3 s Moving phase that stretches the ring up to 25% along the travel
 * and mutes its bright comet; separate 300 ms show / hide (hiding grows the line by up to 1.2x). Moving's easing isn't
 * recovered: linear here.
 */
internal class GlideSelector {
    /** its host left the screen (a popup handed back to after a screen over it closes must still be there) */
    var disposed = false
    private companion object {
        const val WARP_S = 0.25f                 // WarpAnimationDuration
        const val SHOW_S = 0.30f                 // InMotionDuration / OutMotionDuration
        const val INITIAL_WARP = 0.06666668f     // InitialWarpProgress: the first frame already moves
        const val FADE_PX_1080 = 80f             // DefaultAreaWarpFadePixel, at the PS5's 1920 x 1080
        const val HIDE_SCALE = 1.2f              // LineScaleRatioOnHiding (the cap)
        const val MOVING_S = 0.30f               // MovingDuration
        const val PRESS_S = 0.90f                // press: 0.3 s in, held to 0.6 s, 0.3 s out
        // StartWarp (firmware FUN_00283b50, constants read from the module): the warp's first-frame progress grows
        // with the distance (PS5 1080p px): clamp(0.5 + 0.4 * (d - 100) / 900, 0, 0.9); momentum = min(1, d / 1920)
        const val INIT_BASE = 0.5f; const val INIT_MUL = 0.4f; const val INIT_D0 = 100f; const val INIT_DSPAN = 900f
        const val INIT_MAX = 0.9f; const val MOMENTUM_PX = 1920f
        // the morph (FUN_002840d0): stretch 1 / (1 - k) along the travel, k = min(0.2, 0.75 * Moving * momentum) in
        // the shader's own normalised space. Applied literally to screen pixels it read far stronger than the PS5 shows:
        // half of it here (at most ~10% longer)
        const val STRETCH_GAIN = 0.375f; const val STRETCH_MAX = 0.1f
    }
    private var owner: Any? = null
    // x, y, width, height, corner radius (px, root coordinates): target, warp start, current (drawn)
    private val t = FloatArray(5)
    private val w0 = FloatArray(5)
    val s = FloatArray(5)
    // the item's visible part (left, top, right, bottom), clipped by its scroll container (firmware SyncTarget clips the
    // focus rect to the viewport): target, warp start, current. The ring stops at it and fades out across a cut side
    private val tv = FloatArray(4)
    private val wv0 = FloatArray(4)
    val sv = FloatArray(4)
    private fun setVisible(arr: FloatArray, l: Float, tp: Float, r: Float, b: Float) { arr[0] = l; arr[1] = tp; arr[2] = r; arr[3] = b }
    private var placed = false
    /** how long nothing has held the ring (s) */
    private var unowned = 0f
    private var warp = 1f                 // 0..1 warp time
    private var initial = INITIAL_WARP    // this warp's first-frame progress (by distance)
    /** line opacity (multiplied by [showing] when drawn); the firmware leaves it at full while moving */
    var line = 1f; private set
    /** the firmware's Moving: 1 when a warp starts, to 0 over 0.3 s. Its curve object isn't recovered: eased out,
     *  (1 - t)^2 (a linear fall kept the comet off for 225 ms, then popped it back in the last 75 ms) */
    private var moving = 0f
    private var movingT = 1f
    private var momentum = 0f
    /** travel direction (unit vector, root px) for the morph */
    var dirX = 1f; private set
    var dirY = 0f; private set
    /** the morph: how much longer the ring is along [dirX], [dirY] (1 = none, up to 1.25) */
    var stretch = 1f; private set
    /** 0..1: the outline's bright part (comet, flash). (1 - 4 * Moving) * (1 - pressing): muted while it moves */
    var highlight = 1f; private set
    var showing = 0f; private set
    /** 1 normally; grows to 1.2 while hiding */
    var scale = 1f; private set
    var flash = 0f; private set
    private var flashT = 1f
    /** a press: the ring tightens to 97.5% in 70 ms and comes back in 140 ms (the spec's press response) */
    var pressScale = 1f; private set
    private var pressT = 1f
    var originX = 0f; var originY = 0f
    /** root px per PS5 pixel (the host's width / 1920) */
    var pxScale = 1f

    /** [key] took the focus at this rectangle: warp there from where the ring is drawn now (or appear there). */
    fun focus(key: Any, x: Float, y: Float, w: Float, h: Float, r: Float,
              vl: Float = x, vt: Float = y, vr: Float = x + w, vb: Float = y + h) {
        // the item the ring is already on reporting focus again (a tap, then the real focus arriving; focus re-landing
        // on it): no new warp. Restarting it from mid-flight played the sway a second time
        if (owner === key && placed && showing >= 0.05f &&
            kotlin.math.abs(t[0] - x) < 1f && kotlin.math.abs(t[1] - y) < 1f && kotlin.math.abs(t[2] - w) < 1f && kotlin.math.abs(t[3] - h) < 1f) {
            setVisible(tv, vl, vt, vr, vb); following = true; wake++; return
        }
        owner = key
        t[0] = x; t[1] = y; t[2] = w; t[3] = h; t[4] = r
        setVisible(tv, vl, vt, vr, vb)
        if (!placed || showing < 0.05f) {
            t.copyInto(s); t.copyInto(w0); tv.copyInto(sv); tv.copyInto(wv0); warp = 1f; moving = 0f; movingT = 1f; line = 1f; placed = true
        } else {
            // StartWarp: WarpProgress starts at InitialWarpProgress (1/15), not 0
            s.copyInto(w0); sv.copyInto(wv0); warp = INITIAL_WARP
            // StartWarp: distance between the drawn rectangle's centre and the target's, in PS5 1080p px
            val dx = (t[0] + t[2] / 2f) - (s[0] + s[2] / 2f); val dy = (t[1] + t[3] / 2f) - (s[1] + s[3] / 2f)
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            val d1080 = dist / pxScale
            initial = (INIT_BASE + INIT_MUL * (d1080 - INIT_D0) / INIT_DSPAN).coerceIn(0f, INIT_MAX)
            momentum = (d1080 / MOMENTUM_PX).coerceAtMost(1f)
            if (dist > 0.5f) { dirX = dx / dist; dirY = dy / dist }
            moving = 1f; movingT = 0f
            // the very first frame already shows the ring that far along (it drew one frame at the old item before: a
            // long jump read as travelling all the way from there)
            val p = warpCurve(warp)
            for (i in 0..4) s[i] = w0[i] + (t[i] - w0[i]) * p
            for (i in 0..3) sv[i] = wv0[i] + (tv[i] - wv0[i]) * p
            stretch = 1f / (1f - (STRETCH_GAIN * momentum).coerceAtMost(STRETCH_MAX))
        }
        following = true
        // no flash on a move (the firmware has none: the highlight is muted and comes back as it settles); presses
        // and taps still flash
        wake++
    }

    /** Every item's rectangle on this screen (root px), so a touch tap can find the item it landed on. */
    private val items = HashMap<Any, FloatArray>()

    /** An item was laid out here. If it's the one the ring is on and it moved by itself (a row scrolled, a page
     *  slid), the ring and its warp go along with it. */
    fun moved(key: Any, x: Float, y: Float, w: Float, h: Float, r: Float,
              vl: Float = x, vt: Float = y, vr: Float = x + w, vb: Float = y + h) {
        items.getOrPut(key) { FloatArray(5) }.let { it[0] = x; it[1] = y; it[2] = w; it[3] = h; it[4] = r }
        if (key !== owner || !following) return
        val dx = x - t[0]; val dy = y - t[1]; val dw = w - t[2]; val dh = h - t[3]; val dr = r - t[4]
        t[0] = x; t[1] = y; t[2] = w; t[3] = h; t[4] = r
        w0[0] += dx; w0[1] += dy; w0[2] += dw; w0[3] += dh; w0[4] += dr
        s[0] += dx; s[1] += dy; s[2] += dw; s[3] += dh; s[4] += dr
        // the visible part follows the scrolling item directly (it gets cut as the item slides under the list's edge)
        val d0 = vl - tv[0]; val d1 = vt - tv[1]; val d2 = vr - tv[2]; val d3 = vb - tv[3]
        setVisible(tv, vl, vt, vr, vb)
        wv0[0] += d0; wv0[1] += d1; wv0[2] += d2; wv0[3] += d3
        sv[0] += d0; sv[1] += d1; sv[2] += d2; sv[3] += d3
    }

    fun blur(key: Any) { if (owner === key) owner = null }

    /** Whether the ring moves along with its item ([moved]). Off from a tab switch until the next focus: the old tab's
     *  content slides away and the ring went with it across the screen; the PS5 goes straight to the new target */
    private var following = true

    /** The screen's content is switching (a tab): the ring stays where it is and warps from there to the next focus. */
    fun detach() { following = false }

    fun remove(key: Any) { items.remove(key); blur(key) }

    /** A game launch is about to take Home's still: the ring settles on its item at once (no glide left, no stretch, no
     *  squeeze) in the press's held state (the plain outline, as the PS5 holds it 0.3 - 0.6 s after the press, when its
     *  launch starts). The still caught it mid-glide between two tiles after a tap, or half way through the press. */
    fun settleForLaunch() {
        if (owner == null) return
        warp = 1f; t.copyInto(s); t.copyInto(w0); tv.copyInto(sv); tv.copyInto(wv0)
        moving = 0f; movingT = 1f; stretch = 1f
        showing = 1f; scale = 1f; unowned = 0f
        pressT = 0.4f                     // 0.36 s in: Pressing held at 1, the squeeze long over
        pressScale = 1f; highlight = 0f; flashT = 1f; flash = 0f
        wake++
    }

    /** OK / Enter / ✕ on the focused item: the flash replays and the ring squeezes once. */
    fun press() { if (owner != null && showing > 0.5f) { pressT = 0f; flashT = 0f; wake++ } }

    /** Touch: the finger went down on item [key] (the item itself saw it, so it's the one on top): the ring goes there
     *  and plays the press. */
    fun tapped(key: Any, x: Float, y: Float, w: Float, h: Float, r: Float, vl: Float, vt: Float, vr: Float, vb: Float) {
        focus(key, x, y, w, h, r, vl, vt, vr, vb)
        pressT = 0f; flashT = 0f
    }

    /** the cut sides' fade length (root px): ~48 PS5 px. The firmware's runtime value isn't recovered */
    val edgeFadePx get() = 48f * pxScale

    /** false over a stream: items don't watch touches there */
    var touch = true

    /** Bumped by focus, press and tap: wakes the frame loop, which sleeps while nothing is shown. */
    var wake by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /** nothing on screen and nothing animating: the frame loop can stop (no work at all, e.g. over a stream) */
    val idle get() = owner == null && unowned >= 0.06f && showing <= 0f && pressT >= 1f && flashT >= 1f && moving <= 0f

    /** Advances [dt] seconds: show / hide, the warp, the line's travel fade and the arrival flash. */
    fun step(dtIn: Float) {
        val dt = dtIn.coerceIn(0f, 1f / 30f)
        // focus moving A -> B: A lets go a frame before B takes it. Hiding at once dipped Showing for that frame, and the
        // ring's hide-growth / appear-shrink turned the dip into a second pulse right after the sway. Only hide once
        // nothing has held the ring for 60 ms
        unowned = if (owner == null) unowned + dt else 0f
        val visible = owner != null || unowned < 0.06f
        showing = if (visible) (showing + dt / SHOW_S).coerceAtMost(1f) else (showing - dt / SHOW_S).coerceAtLeast(0f)
        // hiding: the line grows as it fades, by 80 px (1080p) over its smaller side, at most 1.2x (firmware:
        // s = min(1.2, 1 + 80 / min(w, h)), drawn at s + (1 - s) * Showing)
        val minSide = kotlin.math.min(s[2], s[3]).coerceAtLeast(1f)
        val hideMax = (1f + FADE_PX_1080 * pxScale / minSide).coerceAtMost(HIDE_SCALE)
        // both ways (firmware SyncTransform: s + (1 - s) * Showing): appearing, it shrinks onto the item from up to 1.2x
        scale = hideMax + (1f - hideMax) * showing
        // the warp: Sony's curve from this warp's distance-based first-frame progress
        // WarpProgress: 1/15 -> 1 in 0.25 s
        warp = (warp + dt * (1f - INITIAL_WARP) / WARP_S).coerceAtMost(1f)
        val p = warpCurve(warp)
        for (i in 0..4) s[i] = w0[i] + (t[i] - w0[i]) * p
        for (i in 0..3) sv[i] = wv0[i] + (tv[i] - wv0[i]) * p
        // Moving: 1 at the warp's start, gone after 0.3 s. It stretches the ring along the travel (the morph) and
        // mutes its bright part: (1 - 4 * Moving), so only the plain outline travels and the comet comes back as it settles
        movingT = (movingT + dt / MOVING_S).coerceAtMost(1f)
        moving = (1f - movingT) * (1f - movingT)
        stretch = 1f / (1f - (STRETCH_GAIN * moving * momentum).coerceAtMost(STRETCH_MAX))
        line = 1f
        flashT = 1f; flash = 0f
        // press (firmware StartPressEffect): no squeeze, no flash. Pressing goes to 1 over 0.3 s, holds, and at 0.6 s goes
        // back to 0 over 0.3 s (PressingDuration); it only dims the bright highlight: (1 - 4 * Moving) * (1 - Pressing)
        pressT = (pressT + dt / PRESS_S).coerceAtMost(1f)
        val ps = pressT * PRESS_S
        val pressing = when {
            pressT >= 1f -> 0f
            ps < 0.3f -> smooth(ps / 0.3f)
            ps < 0.6f -> 1f
            else -> 1f - smooth((ps - 0.6f) / 0.3f)
        }
        // and the click back (it was missed, best on the controller widget opening): the ring tightens to 97.5% in 70 ms,
        // ease in, and springs back out over 140 ms, ease out
        val ck = ps / 0.21f
        val squeeze = when {
            pressT >= 1f || ck >= 1f -> 0f
            ck < 1f / 3f -> { val u = ck * 3f; u * u }
            else -> { val u = (ck - 1f / 3f) * 1.5f; (1f - u) * (1f - u) }
        }
        pressScale = 1f - 0.025f * squeeze
        highlight = (1f - 4f * moving).coerceIn(0f, 1f) * (1f - pressing)
    }

    private fun smooth(u: Float) = u * u * (3f - 2f * u)

    /** Sony's WarpAnimationCurve (firmware native function 0x282400): 1 - (1 - t/2)^10 * (1 - initial), with this
     *  warp's [initial] (0.46 for a short hop up to 0.9 for a long jump); the animation system snaps to the end at 250 ms. */
    private fun warpCurve(u: Float): Float {
        if (u <= 0f) return 0f
        if (u >= 1f) return 1f
        var k = 1f - 0.5f * u
        k *= k; val k4 = k * k; val k8 = k4 * k4      // (1 - u/2)^10 = ^8 * ^2
        return 1f - k8 * k * (1f - initial)
    }
}

/** The comet's angle at frame time [nanos]: one lap per 7.5 s */
private fun cometDegrees(nanos: Long): Float = ((nanos / 1_000_000L) % 7500L) / 7500f * 360f

/** A screen with one gliding selector over its content (only while the Debug switch is on). */
@Composable
internal fun GlideHost(modifier: Modifier = Modifier, touch: Boolean = true,
                       /** a host smaller than the screen (a side popup): its motion is scaled to the screen, not to itself */
                       screenScaled: Boolean = false,
                       /** Home's own hosts: the ring hides while a wave-only trophy screen is over Home (it showed through) */
                       homeHud: Boolean = false, content: @Composable BoxScope.() -> Unit) {
    if (!com.metallic.chiaki.cloudpadui.data.DebugFlags.glideSelector) {
        androidx.compose.foundation.layout.Box(modifier, content = content)
        return
    }
    val g = remember { GlideSelector() }
    // a popup's host over the menu's: closing it hands the selector back to the one underneath
    androidx.compose.runtime.DisposableEffect(g) {
        val under = ActiveGlide.current
        ActiveGlide.current = g
        // a full screen opened from an open popup (Compare trophies from a friend's card): the popup's "only I draw"
        // hid this screen's ring the whole time. It takes the selector over and hands it back when it closes
        val popupUnder = if (!screenScaled) ActiveGlide.popup else null
        if (screenScaled || popupUnder != null) ActiveGlide.popup = g
        onDispose {
            g.disposed = true
            if (ActiveGlide.current === g) ActiveGlide.current = under
            if (ActiveGlide.popup === g) ActiveGlide.popup = popupUnder?.takeIf { !it.disposed }
        }
    }
    val screenW = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics.widthPixels
    val comet = remember { Comet() }
    val clock = remember { mutableLongStateOf(0L) }
    // bumped by the frame loop only on frames where something the ring's drawing uses changed (position, size, morph,
    // highlight, flash, fades). The ring is redrawn on those frames only: anything redrawn in a Compose window re-records
    // the whole window, so the TV redrew all 1920 x 1080 every frame the comet went round. The comet itself turns by its
    // layer's rotation (below), which only re-composites the ring's small layer
    val drawKey = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val seen = remember { FloatArray(22) }
    val composeView = androidx.compose.ui.platform.LocalView.current
    val root = composeView.rootView
    // the comet's colours on a RenderNode of our own (Android 10+), turned straight on the node each frame. Compose
    // counts a layer's rotation as a position change and re-records the whole window for it (all 1920 x 1080 redrawn
    // every frame); a node of our own inside an unchanged recording only has its own area redrawn
    val cometNode = remember { if (android.os.Build.VERSION.SDK_INT >= 29) android.graphics.RenderNode("cp-comet") else null }
    // set by the ring's drawing: whether the comet is on screen (no frames asked for a comet that isn't drawn)
    val cometShown = remember { booleanArrayOf(false) }
    LaunchedEffect(g) {
        var last = 0L
        while (true) {
            if (WindowCover.covered === root) { awaitUncovered(root); last = 0L }   // under a full-screen popup: no frames
            // nothing shown and nothing animating: no frames at all (this host sits under every window, the stream's
            // overlays too) until a focus, press or tap wakes it
            if (g.idle) {
                val seenWake = g.wake
                last = 0L
                androidx.compose.runtime.snapshotFlow { g.wake }.first { it != seenWake }
            }
            androidx.compose.runtime.withFrameNanos { now ->
                traceTick("cp:glide")
                if (last != 0L) g.step((now - last) / 1e9f)
                last = now
                clock.longValue = now
                var changed = false
                fun see(i: Int, v: Float) { if (seen[i] != v) { seen[i] = v; changed = true } }
                for (i in 0 until 5) see(i, g.s[i])
                for (i in 0 until 4) see(5 + i, g.sv[i])
                see(9, g.scale); see(10, g.pressScale); see(11, g.stretch); see(12, g.dirX); see(13, g.dirY)
                see(14, g.highlight); see(15, g.showing); see(16, g.line); see(17, g.flash)
                see(18, g.originX); see(19, g.originY); see(20, g.pxScale)
                see(21, if (BlurBackdrop.seeThrough) 1f else 0f)
                if (changed) drawKey.intValue++
                // the comet goes round: its node's rotation, and a frame for it (what a View's own rotation does - no
                // re-recording of anything)
                if (cometNode != null && cometShown[0] && cometNode.hasDisplayList()) {
                    if (cometNode.setRotationZ(cometDegrees(now))) composeView.parent?.onDescendantInvalidated(composeView, composeView)
                }
            }
        }
    }
    androidx.compose.foundation.layout.Box(modifier
        .onGloballyPositionedCompat { x, y -> g.originX = x; g.originY = y }
        .onGloballyPositioned { g.pxScale = ((if (screenScaled) screenW else it.size.width) / 1920f).coerceAtLeast(0.1f) }
        // a press anywhere on this screen: the selector's click animation (seen first, nothing consumed)
        .onPreviewKeyEvent { e ->
            val n = e.nativeKeyEvent
            if (n.action == android.view.KeyEvent.ACTION_DOWN && n.repeatCount == 0 && n.keyCode in PRESS_KEYS) g.press()
            false
        }
        ) {
        // touch: each item watches its own taps (GlideReport), so only what's on top - the side menu over Home, a
        // pop-up over its screen - can take the ring
        g.touch = touch
        androidx.compose.runtime.CompositionLocalProvider(LocalGlide provides g) { content() }
        // the ring draws into its own small layer around it, not a screen-sized canvas: every comet / glide frame then
        // redraws only that area (the TV's GPU redraws just the damaged part). A screen-sized canvas made each of those
        // frames repaint the whole screen - the side menu over a stream ran GPU-bound at 1920x1080 per frame for a 2 px line
        val box = remember { IntArray(4) }
        val host = remember { FloatArray(2) }
        // the ring's centre in its layer (the morph's pivot and the comet's centre), and the side of a square that covers
        // the layer turned any way
        val ctr = remember { FloatArray(3) }
        // how strongly the ring shows (0: not at all). Hidden with Home's content while a closing stream dissolves
        // (CloseDissolve), fading back in with it; a popup's selector up: only it draws
        fun ringAlpha(): Float {
            val popup = ActiveGlide.popup
            if (popup != null && popup !== g) return 0f
            if (PhoneUi.quiet) return 0f   // a finger is being used on a phone: no selector
            // the dissolve's fade is Home's own: it runs on Home's frame clock, so a stream started while Home was still
            // fading back in froze it at 0 behind the stream, and the stream menu's ring (which read it too) never showed
            // until something brought Home's screen up again
            return g.showing * g.line * (if (homeHud) CloseDissolve.contentAlpha else 1f) *
                (if (homeHud && BlurBackdrop.seeThrough && HomeHud.hidden > 0) 0f else 1f)
        }
        // [draw] in the ring's own box (w x h, corner c), the morph applied: stretched along the travel direction, about
        // the ring's centre. Hiding grows the line about its centre; a press squeezes it
        fun androidx.compose.ui.graphics.drawscope.DrawScope.inRing(draw: androidx.compose.ui.graphics.drawscope.DrawScope.(Float, Float, Float) -> Unit) {
            val s = g.s
            val k = g.scale * g.pressScale
            val w = s[2] * k; val h = s[3] * k
            val x = s[0] - g.originX - (w - s[2]) / 2f; val y = s[1] - g.originY - (h - s[3]) / 2f
            val c = s[4] * k
            translate(x - box[0], y - box[1]) {
                val pivot = Offset(w / 2f, h / 2f)
                val deg = Math.toDegrees(kotlin.math.atan2(g.dirY, g.dirX).toDouble()).toFloat()
                val st = g.stretch
                withTransform({
                    if (st > 1.001f) { rotate(deg, pivot); scale(st, 1f, pivot); rotate(-deg, pivot) }
                }) { draw(w, h, c) }
            }
        }
        fun androidx.compose.ui.graphics.drawscope.DrawScope.ring(w: Float, h: Float, c: Float, sw: Float, brush: Brush, alpha: Float,
            blend: androidx.compose.ui.graphics.BlendMode = androidx.compose.ui.graphics.drawscope.DrawScope.DefaultBlendMode) = drawRoundRect(
            brush = brush, topLeft = Offset(sw / 2, sw / 2), size = Size((w - sw).coerceAtLeast(0f), (h - sw).coerceAtLeast(0f)),
            cornerRadius = CornerRadius(c, c), style = Stroke(sw), alpha = alpha, blendMode = blend
        )
        androidx.compose.foundation.layout.Box(Modifier.matchParentSize().zIndex(1000f).layout { m, cs ->
            drawKey.intValue   // placed again on every frame the ring moved or changed
            val hw = cs.maxWidth; val hh = cs.maxHeight
            host[0] = hw.toFloat(); host[1] = hh.toFloat()
            val s = g.s
            val k = g.scale * g.pressScale
            val w = s[2] * k; val h = s[3] * k
            val x = s[0] - g.originX - (w - s[2]) / 2f; val y = s[1] - g.originY - (h - s[3]) / 2f
            // the morph stretches it along the travel direction; plus the flash ring's stroke and some slack
            val grow = (g.stretch.coerceAtLeast(1f) - 1f) * kotlin.math.hypot(w, h) / 2f + 12.dp.toPx()
            val l = kotlin.math.floor(x - grow).toInt(); val t = kotlin.math.floor(y - grow).toInt()
            val bw = (kotlin.math.ceil(x + w + grow).toInt() - l).coerceAtLeast(1)
            val bh = (kotlin.math.ceil(y + h + grow).toInt() - t).coerceAtLeast(1)
            box[0] = l; box[1] = t; box[2] = bw; box[3] = bh
            ctr[0] = x + w / 2f - l; ctr[1] = y + h / 2f - t
            ctr[2] = kotlin.math.ceil(kotlin.math.hypot(bw.toFloat(), bh.toFloat()))
            val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(bw, bh))
            // clipped to its box (everything it draws is inside it): only this box counts as changed
            layout(hw, hh) { p.placeWithLayer(l, t) { clip = true } }
        }.drawWithContent {
            drawKey.intValue
            val a = ringAlpha()
            if (a <= 0f || g.highlight <= 0f) cometShown[0] = false
            if (a <= 0f) return@drawWithContent
            // an item partly scrolled out (its visible part cut by its list): the ring stops at the list's edge and
            // fades out across the cut side, as the firmware's focus-area edge fade does, instead of drawing over the
            // row's fade or past the list
            val s = g.s
            val v = g.sv
            val cutL = v[0] > s[0] + 1f; val cutT = v[1] > s[1] + 1f
            val cutR = v[2] < s[0] + s[2] - 1f; val cutB = v[3] < s[1] + s[3] - 1f
            val cut = cutL || cutT || cutR || cutB
            // (only the ring's layer: the masks below cover just as much of it)
            if (cut) drawContext.canvas.saveLayer(androidx.compose.ui.geometry.Rect(0f, 0f, box[2].toFloat(), box[3].toFloat()),
                androidx.compose.ui.graphics.Paint())
            // while it moves (and while pressed) the comet gives way to the plain faint outline
            // a waking console's colour (SelectorTint): the ring itself takes it, outline, comet and flash (multiplied in);
            // only the screen's own selector, not a popup's
            val tint = if (g !== ActiveGlide.popup) SelectorTint.color else null
            if (tint != null) drawContext.canvas.saveLayer(androidx.compose.ui.geometry.Rect(0f, 0f, box[2].toFloat(), box[3].toFloat()),
                androidx.compose.ui.graphics.Paint())
            val hl = g.highlight
            if (hl < 1f) inRing { w, h, c -> ring(w, h, c, 2.dp.toPx(), BaseBrush, a * (1f - hl)) }
            if (hl > 0f) drawContent()   // the comet (its layer below)
            val f = g.flash
            if (f > 0f) inRing { w, h, c -> ring(w, h, c, 2.6.dp.toPx(), FlashBrush, f * 0.7f * a) }
            if (tint != null) {
                drawRect(tint, size = Size(box[2].toFloat(), box[3].toFloat()), blendMode = androidx.compose.ui.graphics.BlendMode.Modulate)
                drawContext.canvas.restore()
            }
            if (cut) {
                // drawn in the host's coordinates, as before (size = the host's)
                translate(-box[0].toFloat(), -box[1].toFloat()) {
                    @Suppress("NAME_SHADOWING") val size = Size(host[0], host[1])
                    // fade each cut side out to the visible edge (alpha masks, multiplied in); uncut sides are left alone
                    val fade = g.edgeFadePx
                    val vl = v[0] - g.originX; val vt = v[1] - g.originY; val vr = v[2] - g.originX; val vb = v[3] - g.originY
                    fun mask(a0: Float, a1: Float, cutA: Boolean, cutB: Boolean, total: Float): Array<Pair<Float, Color>> {
                        val stops = ArrayList<Pair<Float, Color>>(4)
                        var lastF = 0f
                        fun add(px: Float, col: Color) { val f = (px / total).coerceIn(lastF, 1f); lastF = f; stops += f to col }
                        if (cutA) { add(a0, Color.Transparent); add(a0 + fade, Color.Black) } else add(0f, Color.Black)
                        if (cutB) { add(a1 - fade, Color.Black); add(a1, Color.Transparent) } else add(total, Color.Black)
                        return stops.toTypedArray()
                    }
                    if (cutL || cutR) drawRect(Brush.horizontalGradient(*mask(vl, vr, cutL, cutR, size.width), startX = 0f, endX = size.width),
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                    if (cutT || cutB) drawRect(Brush.verticalGradient(*mask(vt, vb, cutT, cutB, size.height), startY = 0f, endY = size.height),
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                }
                drawContext.canvas.restore()
            }
        }) {
            // the comet: its colours (a sweep gradient about the ring's centre) in a square that turns by its layer's
            // rotation, one lap per 7.5 s, kept only on the ring's line (the line's own alpha) - the same pixels as the
            // sweep turned and stroked, without redrawing anything as it goes round
            val clearPath = remember { androidx.compose.ui.graphics.Path() }
            androidx.compose.foundation.layout.Box(Modifier.matchParentSize()
                .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen; clip = true }
                .drawWithContent {
                    drawKey.intValue
                    val a = ringAlpha() * g.highlight
                    cometShown[0] = false
                    if (a <= 0f) return@drawWithContent
                    drawContent()
                    // the line's two edges (a 2 dp stroke of the ring's rounded rectangle): everything outside the outer
                    // one and inside the inner one cleared, the edges anti-aliased as the stroke's are. (A mask drawn as
                    // the stroke itself only touches the pixels under it: the rest of the square stayed)
                    inRing { w, h, c ->
                        val sw = 2.dp.toPx()
                        val big = 4f * maxOf(box[2], box[3]) + w + h
                        clearPath.reset()
                        clearPath.fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
                        clearPath.addRect(androidx.compose.ui.geometry.Rect(-big, -big, w + big, h + big))
                        clearPath.addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, w, h, CornerRadius(c + sw / 2f, c + sw / 2f)))
                        if (w > 2 * sw && h > 2 * sw) {
                            val ri = (c - sw / 2f).coerceAtLeast(0f)
                            clearPath.addRoundRect(androidx.compose.ui.geometry.RoundRect(sw, sw, w - sw, h - sw, CornerRadius(ri, ri)))
                        }
                        drawPath(clearPath, Color.Black, blendMode = androidx.compose.ui.graphics.BlendMode.Clear)
                    }
                    // and the line's alpha, over all of it
                    if (a < 1f) drawRect(Color.Black, alpha = a, blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                }) {
                Spacer(Modifier.matchParentSize().drawBehind {
                    drawKey.intValue
                    val side = ctr[2].toInt().coerceAtLeast(1)
                    // the square's top-left: its centre exactly on the ring's (not rounded to a pixel)
                    val ox = ctr[0] - side / 2f; val oy = ctr[1] - side / 2f
                    val nc = drawContext.canvas.nativeCanvas
                    if (cometNode != null && nc.isHardwareAccelerated) {
                        if (cometNode.width != side || cometNode.height != side || !cometNode.hasDisplayList()) {
                            cometNode.setPosition(0, 0, side, side)
                            cometNode.setPivotX(side / 2f); cometNode.setPivotY(side / 2f)
                            val rc = cometNode.beginRecording(side, side)
                            comet.place(side / 2f, side / 2f, 0f)
                            rc.drawRect(0f, 0f, side.toFloat(), side.toFloat(), comet.paint)
                            cometNode.endRecording()
                        }
                        cometNode.setTranslationX(ox); cometNode.setTranslationY(oy)
                        // (now, not read as state: the frame loop turns it from here on)
                        cometNode.setRotationZ(cometDegrees(androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { clock.longValue }))
                        nc.drawRenderNode(cometNode)
                        cometShown[0] = true
                    } else {
                        // older Android, or drawn into a bitmap: the sweep turned here, redrawn every frame (as before)
                        val deg = cometDegrees(clock.longValue)
                        withTransform({ translate(ox, oy); rotate(deg, Offset(side / 2f, side / 2f)) }) {
                            comet.place(side / 2f, side / 2f, 0f)
                            drawRect(comet.brush, size = Size(side.toFloat(), side.toFloat()))
                        }
                    }
                })
            }
        }
    }
}

/** Sees a finger go down on its item, then lets the touch carry on to the item underneath (sharing with siblings):
 *  the item's own click is untouched. Being a node in the item, it only fires for items actually on top. */
private class TapWatchElement(val onPress: () -> Unit) : androidx.compose.ui.node.ModifierNodeElement<TapWatchNode>() {
    override fun create() = TapWatchNode(onPress)
    override fun update(node: TapWatchNode) { node.onPress = onPress }
    override fun equals(other: Any?) = other is TapWatchElement && other.onPress === onPress
    override fun hashCode() = System.identityHashCode(onPress)
}

private class TapWatchNode(var onPress: () -> Unit) : Modifier.Node(), androidx.compose.ui.node.PointerInputModifierNode {
    override fun onPointerEvent(
        pointerEvent: androidx.compose.ui.input.pointer.PointerEvent,
        pass: androidx.compose.ui.input.pointer.PointerEventPass,
        bounds: androidx.compose.ui.unit.IntSize
    ) {
        if (pass == androidx.compose.ui.input.pointer.PointerEventPass.Initial &&
            pointerEvent.changes.any { it.pressed && !it.previousPressed }) onPress()
    }
    override fun onCancelPointerInput() {}
    override fun sharePointerInputWithSiblings() = true
}

private val PRESS_KEYS = setOf(
    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
    android.view.KeyEvent.KEYCODE_NUMPAD_ENTER, android.view.KeyEvent.KEYCODE_BUTTON_A
)

private inline fun Modifier.onGloballyPositionedCompat(crossinline at: (Float, Float) -> Unit): Modifier =
    this.then(Modifier.onGloballyPositioned { val p = it.positionInRoot(); at(p.x, p.y) })

/** An item's side: report its rectangle when it gains focus (or once it's laid out) and whenever it moves while focused. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun BoxScope.GlideReport(g: GlideSelector, focused: Boolean, corner: Dp, outset: Dp = 0.dp) {
    val key = remember { Any() }
    val coords = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    val pending = remember { booleanArrayOf(false) }
    val isFocused by androidx.compose.runtime.rememberUpdatedState(focused)
    val cornerPx = with(androidx.compose.ui.platform.LocalDensity.current) { corner.toPx() }
    val radius by androidx.compose.runtime.rememberUpdatedState(cornerPx)
    val outsetPx = with(androidx.compose.ui.platform.LocalDensity.current) { outset.toPx() }
    // the full rectangle and the visible part (clipped by the scroll containers above it)
    fun send(c: androidx.compose.ui.layout.LayoutCoordinates, asFocus: Boolean) {
        if (!c.isAttached) return
        val p = c.positionInRoot()
        val w = c.size.width.toFloat(); val h = c.size.height.toFloat()
        // the visible part: Android trims it to the item's own box, which cut an outward ring (outset) down to its bottom
        // edge. Grown back by the outset, within the ring's own rectangle (still trimmed where a list cuts the item)
        val v0 = c.boundsInRoot()
        val v = if (outsetPx <= 0f) v0 else androidx.compose.ui.geometry.Rect(
            maxOf(v0.left - outsetPx, p.x), maxOf(v0.top - outsetPx, p.y),
            minOf(v0.right + outsetPx, p.x + w), minOf(v0.bottom + outsetPx, p.y + h))
        if (asFocus) g.focus(key, p.x, p.y, w, h, radius, v.left, v.top, v.right, v.bottom)
        else g.moved(key, p.x, p.y, w, h, radius, v.left, v.top, v.right, v.bottom)
    }
    // a tap also moves the real focus here, so the D-pad carries on from what was touched (before, focus stayed on the
    // old item and the next press jumped back from there). This spacer is a focus point only while a tap hands focus
    // over: it takes focus, then passes it up to its item (Exit). If the item can't take focus in touch mode, the
    // spacer keeps it until the next D-pad move, which then starts from here anyway
    val tapFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val armed = remember { booleanArrayOf(false) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // a finger down on this item: the ring comes here with the press. The watcher passes the touch on to the item
    // under it (its own click still works), and only items on top receive it at all
    val onTap = remember(g, key, focusManager) {
        {
            val c = coords[0]
            if (g.touch && c != null && c.isAttached) {
                val p = c.positionInRoot(); val v0 = c.boundsInRoot()
                val cw = c.size.width.toFloat(); val ch = c.size.height.toFloat()
                // grown by the outset, as in send() (trimmed to the item's box, an outward ring lost its top and sides)
                val v = if (outsetPx <= 0f) v0 else androidx.compose.ui.geometry.Rect(
                    maxOf(v0.left - outsetPx, p.x), maxOf(v0.top - outsetPx, p.y),
                    minOf(v0.right + outsetPx, p.x + cw), minOf(v0.bottom + outsetPx, p.y + ch))
                g.tapped(key, p.x, p.y, cw, ch, radius, v.left, v.top, v.right, v.bottom)
                if (!isFocused) {
                    armed[0] = true
                    val took = runCatching { tapFocus.requestFocus(); true }.getOrDefault(false)
                    if (took) runCatching { focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Exit) }
                }
            }
        }
    }
    Spacer(Modifier.matchParentSize()
        .onFocusChanged { if (!it.isFocused) armed[0] = false }
        .focusProperties { canFocus = armed[0] }
        .focusRequester(tapFocus)
        .focusTarget()
        // touches on the item's own area; what the ring is told (below) grows by the outset
        .then(TapWatchElement(onTap)).outsetBy(outset).onGloballyPositioned { c ->
        coords[0] = c
        // the ring's own item (focused or tapped) moves the ring; the others are ignored
        if (pending[0]) { pending[0] = false; send(c, true) } else send(c, false)
    })
    LaunchedEffect(focused) {
        if (focused) {
            val c = coords[0]
            if (c != null && c.isAttached) send(c, true) else pending[0] = true
        } else { pending[0] = false; g.blur(key) }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { g.remove(key) } }
}
