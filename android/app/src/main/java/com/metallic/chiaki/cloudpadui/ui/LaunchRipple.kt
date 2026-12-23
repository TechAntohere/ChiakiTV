package com.metallic.chiaki.cloudpadui.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.pow
import kotlinx.coroutines.launch

/**
 * Where a game launch starts: the PS5 reveals the launch screen out of the game's tile. The tile focused last
 * (Home's Cloud row, the library) leaves its centre here; Home's last frame and that point (0..1 of the screen) are
 * handed to the stream screen, which plays [ps5LaunchRipple] from them.
 */
object LaunchOrigin {
    /** window-pixel centre of the game tile focused last */
    @Volatile var focusCenter: Offset? = null
    /** Home's frame and the tile's centre (0..1); [ripple] false = the scene fades in over the frame instead (the
     *  PS5's CrossFade: a plain Remote Play connect, or Android 12 and older where the ripple's shader can't run) */
    class From(val home: Bitmap, val center: Offset, val ripple: Boolean = true)
    /** a popup's button started this: its window is still fading out (160 ms) until this uptime, and a launch that
     *  started under it looked early */
    @Volatile var popupGoneAt = 0L
    @Volatile private var pending: From? = null
    fun put(from: From?) { pending = from }
    /** once: a reconnect / restart doesn't play it again */
    fun take(): From? = pending.also { pending = null }
}

/** A game tile: its centre becomes the launch's start point while it is focused (and as its row scrolls). */
fun Modifier.launchOrigin(): Modifier = composed {
    val s = remember { object { var center: Offset? = null; var focused = false } }
    onGloballyPositioned { s.center = it.boundsInWindow().center; if (s.focused) LaunchOrigin.focusCenter = s.center }
        .onFocusChanged { s.focused = it.isFocused; if (it.isFocused) s.center?.let { c -> LaunchOrigin.focusCenter = c } }
}

/**
 * The PS5's game launch transition, from its ShellUI (NPXS40087): BG layer transition "LaunchingGame" at degree
 * Strong, the ripple_p pixel shader. The GPU code (gfx1013) was translated instruction by instruction into
 * [PS5_RIPPLE_AGSL]: a soft, noise-edged reveal of the new screen spreading out from the tile, the new screen drawn
 * in from that point as it does. Its constant buffer: the centre, r(t) and r(t)^2.2, then the degree's row
 * (Strong: 2 waves, 0.05 / 0.1 / 0.1); 300 + 3 x 366.67 ms. The aspect is this screen's (the PS5's is 16:9).
 * The system vignette block in the middle of the shader (a global flag, off) is left out.
 */
object Ps5LaunchRipple {
    /** the PS5's is 1400; half as long again, as Home was gone too soon (most of it goes in the first quarter) */
    const val DURATION_MS = 2100
    private const val FREQ = 2f
    private const val AMP0 = 0.05f
    private const val AMP1 = 0.1f
    private const val AMP2 = 0.1f
    /** a RuntimeShader needs Android 13; a TV (GPU-bound Mi TV) keeps the plain fade */
    val supported get() = Build.VERSION.SDK_INT >= 33

    /** r(t) = 1 - 0.2u^2 - 0.65u^6 - 0.15u^8, u = 1 - t: shoots out, then settles */
    fun radius(t: Float): Float {
        val u = 1f - t.coerceIn(0f, 1f)
        val u2 = u * u; val u4 = u2 * u2
        return 1f - 0.2f * u2 - 0.65f * u4 * u2 - 0.15f * u4 * u4
    }

    @RequiresApi(33)
    internal class Fx(private val home: Bitmap) {
        private val shader = RuntimeShader(PS5_RIPPLE_AGSL)
        private val homeShader = BitmapShader(home, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val m = Matrix()
        fun effect(w: Float, h: Float, center: Offset, t: Float): androidx.compose.ui.graphics.RenderEffect {
            m.setScale(w / home.width, h / home.height)
            homeShader.setLocalMatrix(m)
            val r = radius(t)
            shader.setFloatUniform("size", w, h)
            shader.setFloatUniform("center", center.x, center.y)
            shader.setFloatUniform("radius", r)
            shader.setFloatUniform("radius22", r.toDouble().pow(2.2).toFloat())
            shader.setFloatUniform("freq", FREQ)
            shader.setFloatUniform("aspect", w / h)
            shader.setFloatUniform("amp0", AMP0)
            shader.setFloatUniform("amp1", AMP1)
            shader.setFloatUniform("amp2", AMP2)
            shader.setFloatUniform("opacity", 1f)
            shader.setInputShader("oldImage", homeShader)
            return RenderEffect.createRuntimeShaderEffect(shader, "newImage").asComposeRenderEffect()
        }
    }

    /**
     * The TV's launch ripple: the scene draws as it is and Home's frame is laid over it through the same ripple_p, its
     * output with the new image left out (old x (1 - reveal): the old frame ripples away out of the tile and the scene
     * shows through). Only the scene's own warp at the edge is left out. At 1280 x 720, drawn stretched over the screen.
     *
     * In two steps. Nearly all of ripple_p is six octaves of noise per pixel (24 sines; ~27 ms a frame on the Mi TV's
     * GPU, ~36 fps), and all that comes out of them is one smooth number: how far the old picture is pushed. That number
     * is worked out at 320 x 180 ([PS5_RIPPLE_NOISE_AGSL]), and the rest of ripple_p runs at the full 1280 x 720 with it
     * ([PS5_RIPPLE_OVER_AGSL]): the picture lands within a quarter of a pixel of where the whole shader puts it.
     */
    @RequiresApi(33)
    internal class OverFx(private val home: Bitmap) {
        private val noise = RuntimeShader(PS5_RIPPLE_NOISE_AGSL)
        private val over = RuntimeShader(PS5_RIPPLE_OVER_AGSL)
        private val homeShader = BitmapShader(home, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val m = Matrix()
        private val paint = android.graphics.Paint()
        private val noiseNode = android.graphics.RenderNode("cp-ripple-noise").apply { setUseCompositingLayer(true, null) }
        private val node = android.graphics.RenderNode("cp-ripple")

        /** the old picture is gone from the whole screen (well before the end: the curve shoots out, then settles) */
        fun done(w: Float, h: Float, center: Offset, t: Float): Boolean {
            val aspect = w / h
            val x = maxOf(center.x, 1f - center.x); val y = maxOf(center.y, 1f - center.y) / aspect
            val e = ((1.4142135f * kotlin.math.sqrt(x * x + y * y) - radius(t) * (1f + FREQ)) / FREQ + 1f).coerceIn(0f, 1f)
            return 1.05f * (1f - e * e * (3f - 2f * e)) >= 1f
        }

        fun draw(c: android.graphics.Canvas, w: Float, h: Float, center: Offset, t: Float) {
            val lw = minOf(1280f, w); val lh = kotlin.math.round(h * lw / w)
            val nw = kotlin.math.round(lw / 4f); val nh = kotlin.math.round(lh / 4f)
            val r = radius(t)
            fun RuntimeShader.common(sw: Float, sh: Float) {
                setFloatUniform("size", sw, sh)
                setFloatUniform("center", center.x, center.y)
                setFloatUniform("radius", r)
                setFloatUniform("radius22", r.toDouble().pow(2.2).toFloat())
                setFloatUniform("freq", FREQ)
                setFloatUniform("aspect", w / h)
                setFloatUniform("amp0", AMP0)
                setFloatUniform("amp1", AMP1)
                setFloatUniform("amp2", AMP2)
            }
            noise.common(nw, nh)
            paint.shader = noise
            noiseNode.setPosition(0, 0, nw.toInt(), nh.toInt())
            noiseNode.beginRecording().drawRect(0f, 0f, nw, nh, paint)
            noiseNode.endRecording()
            node.setPosition(0, 0, lw.toInt(), lh.toInt())
            val rc = node.beginRecording()
            rc.scale(lw / nw, lh / nh); rc.drawRenderNode(noiseNode)
            node.endRecording()
            m.setScale(lw / home.width, lh / home.height)
            homeShader.setLocalMatrix(m)
            over.common(lw, lh)
            over.setInputShader("oldImage", homeShader)
            node.setRenderEffect(RenderEffect.createRuntimeShaderEffect(over, "noise"))
            val save = c.save()
            c.scale(w / lw, h / lh)
            c.drawRenderNode(node)
            c.restoreToCount(save)
        }
        /** frees the layers (after the transition) */
        fun release() { node.discardDisplayList(); noiseNode.discardDisplayList() }
    }
}

/**
 * TV: a transition's shader run at a lower resolution (at most [maxWidth] px wide) into a layer of its own, then that
 * layer drawn stretched over the full size. The Mi TV's GPU pays per pixel the shader covers: 1280 x 720 is 44 % of
 * 1080p. Pictures no sharper than that (Home's art, the launch's Home frame) lose nothing.
 */
internal class LowResPass(private val maxWidth: Float, additive: Boolean = false) {
    /** [additive]: the layer is added onto what's under it, for content drawn with ADD (the sums are the same as drawing
     *  it straight onto the screen; only the resolution differs) */
    private val node = android.graphics.RenderNode("cp-lowres").apply {
        setUseCompositingLayer(true, if (!additive) null else android.graphics.Paint().apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
        })
    }
    private var recorded = false
    fun draw(c: android.graphics.Canvas, w: Float, h: Float, body: (android.graphics.Canvas, Float, Float) -> Unit) {
        val k = (maxWidth / w).coerceAtMost(1f)
        if (!c.isHardwareAccelerated || k >= 1f) { body(c, w, h); return }
        val lw = kotlin.math.round(w * k).toInt().coerceAtLeast(1)
        val lh = kotlin.math.round(h * k).toInt().coerceAtLeast(1)
        node.setPosition(0, 0, lw, lh)
        val rc = node.beginRecording(lw, lh)
        try { body(rc, lw.toFloat(), lh.toFloat()) } finally { node.endRecording() }
        recorded = true
        val save = c.save()
        c.scale(w / lw, h / lh)
        c.drawRenderNode(node)
        c.restoreToCount(save)
    }
    /** frees the layer (after the transition) */
    fun release() { if (recorded) { recorded = false; node.discardDisplayList() } }
}

/** Plays the launch transition over this layer's content (the launch screen) from [from]'s frame; [progress] 0..1. */
@Composable
fun Modifier.ps5LaunchRipple(from: LaunchOrigin.From?, progress: () -> Float): Modifier {
    if (from == null || !Ps5LaunchRipple.supported) return this
    // a TV: Home's frame rippled away over the scene at 1280 x 720 (see [Ps5LaunchRipple.OverFx]), not the scene
    // copied offscreen and run through the shader at full size (~60 ms a frame on the Mi TV's GPU, ~16 fps)
    val tv = com.metallic.chiaki.cloudpadui.data.Device.isTv(androidx.compose.ui.platform.LocalContext.current)
    if (tv) {
        @Suppress("NewApi") val over = remember(from) {
            runCatching { Ps5LaunchRipple.OverFx(from.home) }
                .onFailure { android.util.Log.w("LaunchRipple", "TV shader: ${it.message}") }.getOrNull()
        }
        if (over != null) {
            @Suppress("NewApi") androidx.compose.runtime.DisposableEffect(from) { onDispose { over.release() } }
            @Suppress("NewApi") return drawWithContent {
                drawContent()
                val t = progress()
                val w = size.width; val h = size.height
                if (t >= 1f || w <= 0f || h <= 0f || over.done(w, h, from.center, t)) { over.release(); return@drawWithContent }
                drawIntoCanvas { c -> runCatching { over.draw(c.nativeCanvas, w, h, from.center, t) } }
            }
        }
    }
    // a shader the device's compiler refuses: no transition (the scene just shows), never a crash
    @Suppress("NewApi") val fx = remember(from) {
        runCatching { Ps5LaunchRipple.Fx(from.home) }
            .onFailure { android.util.Log.w("LaunchRipple", "shader: ${it.message}") }.getOrNull()
    } ?: return this
    return graphicsLayer {
        val t = progress()
        @Suppress("NewApi")
        renderEffect = if (t >= 1f || size.width <= 0f || size.height <= 0f) null
            else runCatching { fx.effect(size.width, size.height, from.center, t) }.getOrNull()
    }
}

/**
 * The PS5 Home's game-art change (BG transition "CustomImage", the same ripple_p): the next game's art spreads out of
 * the focused tile over the last one. Home leaves the degree out, which is Normal: 4 waves, 0.025 / 0.05 / 0.05,
 * 300 + 2 x 166.67 = 633 ms. Both pictures are drawn through the shader as fill-cropped bitmaps.
 */
object Ps5ArtRipple {
    const val DURATION_MS = 633
    /** after a transition, how long before the next may start (tapping along a row) */
    const val COOLDOWN_MS = 250L
    private const val FREQ = 4f
    private const val AMP0 = 0.025f
    private const val AMP1 = 0.05f
    private const val AMP2 = 0.05f

    /** everywhere, the TV too (Android 14 runs the shader; it used to keep its crossfades). Android 12 and older
     *  slide with [CanvasSlide] */
    @Suppress("UNUSED_PARAMETER") fun supported(ctx: android.content.Context) = true

    /** The slide without a shader (Android 12 and older): the same soft wipe as [SlideFx]'s mask, drawn as a gradient
     *  over 9 points (the mask is a smoothstep of a ramp four screens wide, so it is all but straight across one).
     *  The shift (0.26 % of the width) and the red warp (0.5 %) are left out: too small to see. */
    internal class CanvasSlide {
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val mOld = Matrix(); private val mNew = Matrix()
        private val pos = FloatArray(9) { it / 8f }; private val cols = IntArray(9)
        fun draw(c: android.graphics.Canvas, w: Float, h: Float, old: Bitmap, new: Bitmap, dir: Int, t: Float) {
            val u = 1f - t.coerceIn(0f, 1f); val e = 1f - u * u
            val d = if (dir < 0) -1f else 1f
            crop(mOld, old, w, h); paint.shader = null; c.drawBitmap(old, mOld, paint)
            for (i in 0..8) {
                val k = (1f + (0.5f * d + 0.5f - e * 5f - d * pos[i]) / 4f).coerceIn(0f, 1f)
                val a = if (e > 0f) 1f - k * k * (3f - 2f * k) else 0f
                cols[i] = android.graphics.Color.argb((a * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            }
            crop(mNew, new, w, h)
            val img = BitmapShader(new, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(mNew) }
            val mask = android.graphics.LinearGradient(0f, 0f, w, 0f, cols, pos, Shader.TileMode.CLAMP)
            paint.shader = android.graphics.ComposeShader(img, mask, android.graphics.PorterDuff.Mode.DST_IN)
            c.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        }
    }

    /** compiled once for the app: again for every tab switch, it cost the TV part of the switch's first frame */
    @get:RequiresApi(33) internal val sharedFx by lazy { @Suppress("NewApi") Fx() }
    @get:RequiresApi(33) internal val sharedSlideFx by lazy { @Suppress("NewApi") SlideFx() }

    /** fill-crop of [b] into w x h (ContentScale.Crop, centred) */
    internal fun crop(m: Matrix, b: Bitmap, w: Float, h: Float) {
        val s = maxOf(w / b.width, h / b.height)
        m.setScale(s, s)
        m.postTranslate((w - b.width * s) / 2f, (h - b.height * s) / 2f)
    }

    @RequiresApi(33)
    internal class Fx {
        private val shader = RuntimeShader(PS5_RIPPLE_AGSL)
        private val paint = android.graphics.Paint()
        private val mOld = Matrix(); private val mNew = Matrix()
        private var oldB: Bitmap? = null; private var newB: Bitmap? = null
        private var oldS: BitmapShader? = null; private var newS: BitmapShader? = null

        fun draw(c: android.graphics.Canvas, w: Float, h: Float, old: Bitmap, new: Bitmap, center: Offset, t: Float) {
            if (old !== oldB) { oldB = old; oldS = BitmapShader(old, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            if (new !== newB) { newB = new; newS = BitmapShader(new, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            crop(mOld, old, w, h); oldS!!.setLocalMatrix(mOld)
            crop(mNew, new, w, h); newS!!.setLocalMatrix(mNew)
            val r = Ps5LaunchRipple.radius(t)
            shader.setFloatUniform("size", w, h)
            shader.setFloatUniform("center", center.x, center.y)
            shader.setFloatUniform("radius", r)
            shader.setFloatUniform("radius22", r.toDouble().pow(2.2).toFloat())
            shader.setFloatUniform("freq", FREQ)
            shader.setFloatUniform("aspect", w / h)
            shader.setFloatUniform("amp0", AMP0)
            shader.setFloatUniform("amp1", AMP1)
            shader.setFloatUniform("amp2", AMP2)
            shader.setFloatUniform("opacity", 1f)
            shader.setInputShader("oldImage", oldS!!)
            shader.setInputShader("newImage", newS!!)
            paint.shader = shader
            c.drawRect(0f, 0f, w, h, paint)
        }
    }

    /** Scrolling along a row: BG transition SlideInLeft / SlideInRight (slide_in_p), at Normal: edge 4 screens wide,
     *  shift 0.0026, red warp 0.005, e = 1 - (1 - t)^2, 633 ms. [dir] +1 = in from the right (moving right), -1 = from the left */
    @RequiresApi(33)
    internal class SlideFx {
        private val shader = RuntimeShader(PS5_SLIDE_AGSL)
        private val paint = android.graphics.Paint()
        private val mOld = Matrix(); private val mNew = Matrix()
        private var oldB: Bitmap? = null; private var newB: Bitmap? = null
        private var oldS: BitmapShader? = null; private var newS: BitmapShader? = null

        fun draw(c: android.graphics.Canvas, w: Float, h: Float, old: Bitmap, new: Bitmap, dir: Int, t: Float) {
            if (old !== oldB) { oldB = old; oldS = BitmapShader(old, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            if (new !== newB) { newB = new; newS = BitmapShader(new, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            crop(mOld, old, w, h); oldS!!.setLocalMatrix(mOld)
            crop(mNew, new, w, h); newS!!.setLocalMatrix(mNew)
            val u = 1f - t.coerceIn(0f, 1f)
            shader.setFloatUniform("size", w, h)
            shader.setFloatUniform("e", 1f - u * u)
            shader.setFloatUniform("edge", 4f)
            shader.setFloatUniform("shift", 0.0026f)
            shader.setFloatUniform("warp", 0.005f)
            shader.setFloatUniform("dir", if (dir < 0) -1f else 1f)
            shader.setInputShader("oldImage", oldS!!)
            shader.setInputShader("newImage", newS!!)
            paint.shader = shader
            c.drawRect(0f, 0f, w, h, paint)
        }
    }
}

/** slide_in_p, from the PS5's GPU code: a soft wipe four screens wide sweeping in from one side, both pictures shifted
 *  a hair along it and warped by their own red channel. The per-image vignette blocks (basemat) are left out. */
private val PS5_SLIDE_AGSL = """
uniform shader oldImage;
uniform shader newImage;
uniform float2 size;
uniform float e;
uniform float edge;
uniform float shift;
uniform float warp;
uniform float dir;
half4 main(float2 fc) {
    float x = fc.x / size.x;
    float y = fc.y / size.y;
    float w = 0.0;
    if (e > 0.0) {
        float k = clamp(1.0 + (0.5 * dir + 0.5 - e * (1.0 + edge) - dir * x) / edge, 0.0, 1.0);
        w = 1.0 - k * k * (3.0 - 2.0 * k);
    }
    float x0 = x + dir * shift * w;
    float x1 = x + dir * shift * (w - 1.0);
    float r0 = float(oldImage.eval(clamp(float2(x0, y), 0.0, 1.0) * size).r);
    float r1 = float(newImage.eval(clamp(float2(x1, y), 0.0, 1.0) * size).r);
    x0 += warp * e * dir * r0;
    x1 -= (1.0 - e) * dir * warp * r1;
    half4 o = oldImage.eval(clamp(float2(x0, y), 0.0, 1.0) * size);
    half4 n = newImage.eval(clamp(float2(x1, y), 0.0, 1.0) * size);
    return mix(o, n, half(w));
}
"""

/**
 * A game's art behind Home (fill-cropped), changing from game to game with [Ps5ArtRipple] out of the focused tile.
 * [url] null fades it out; from nothing it fades in ([fadeMs]), or is there at once with [firstAtOnce]. Only where
 * [Ps5ArtRipple.supported]: callers keep their crossfades elsewhere.
 */
@Composable
fun RippleArt(
    url: String?,
    request: (String) -> coil.request.ImageRequest,
    modifier: Modifier = Modifier,
    fadeMs: Int = 520,
    firstAtOnce: Boolean = false,
    alpha: () -> Float = { 1f },
    /** which way the row moved to this picture: +1 right, -1 left (the PS5's slides); 0 = the ripple from the tile */
    direction: () -> Int = { 0 },
    /** moves the picture (a slow drift, a slight zoom): added to its matrix, given the size it's drawn at */
    place: ((Matrix, Float, Float) -> Unit)? = null,
    /** shading over the picture, not moved with it, made for a width and height. Drawn in the same pass as the picture */
    veil: ((Float, Float) -> Shader)? = null,
    /** [url]'s picture starts showing now (its transition's first frame; also when there's none to show or it failed):
     *  what's drawn over the art (a logo, a title) switches with it, not ahead of it */
    onShown: () -> Unit = {}
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val shown by androidx.compose.runtime.rememberUpdatedState(onShown)
    var cur by remember { mutableStateOf<Bitmap?>(null) }
    var prev by remember { mutableStateOf<Bitmap?>(null) }
    val t = remember { androidx.compose.animation.core.Animatable(1f) }
    val vis = remember { androidx.compose.animation.core.Animatable(0f) }
    // where the ripple starts, in this layer's pixels (null: the middle), and the layer's place in the window
    // + the transition playing (it always finishes: a tap mid-way used to cut it off) and when the last one ended
    val s = remember { object { var center: Offset? = null; var origin = Offset.Zero
        var job: kotlinx.coroutines.Job? = null; var lastEnd = 0L } }
    val animScope = androidx.compose.runtime.rememberCoroutineScope()
    @Suppress("NewApi") val fx = remember {
        if (!Ps5LaunchRipple.supported) null
        else runCatching { Ps5ArtRipple.sharedFx }.onFailure { android.util.Log.w("LaunchRipple", "art shader: ${it.message}") }.getOrNull()
    }
    @Suppress("NewApi") val slideFx = remember {
        if (!Ps5LaunchRipple.supported) null
        else runCatching { Ps5ArtRipple.sharedSlideFx }.onFailure { android.util.Log.w("LaunchRipple", "slide shader: ${it.message}") }.getOrNull()
    }
    val canvasSlide = remember { Ps5ArtRipple.CanvasSlide() }
    // a TV: the shaders at 1280 x 720, stretched (Home's art is 1280 x 720 anyway)
    val lowRes = remember { if (com.metallic.chiaki.cloudpadui.data.Device.isTv(ctx)) LowResPass(1280f) else null }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { lowRes?.release() } }
    var dir by remember { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(url) {
        if (url == null) { shown(); vis.animateTo(0f, androidx.compose.animation.core.tween(fadeMs, easing = androidx.compose.animation.core.FastOutSlowInEasing)); return@LaunchedEffect }
        val bmp = runCatching {
            (coil.Coil.imageLoader(ctx).execute(request(url)) as? coil.request.SuccessResult)?.drawable?.let { d ->
                (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    ?: Bitmap.createBitmap(maxOf(1, d.intrinsicWidth), maxOf(1, d.intrinsicHeight), Bitmap.Config.ARGB_8888).also { b ->
                        d.setBounds(0, 0, b.width, b.height); d.draw(android.graphics.Canvas(b))
                    }
            }
        }.getOrNull() ?: run { shown(); return@LaunchedEffect }
        // repeated taps along the row: the transition playing finishes, then a short rest; a game tapped past meanwhile
        // (this effect restarted) never shows, only the one you stop on
        s.job?.join()
        val rest = s.lastEnd + Ps5ArtRipple.COOLDOWN_MS - android.os.SystemClock.uptimeMillis()
        if (rest > 0) kotlinx.coroutines.delay(rest)
        val old = cur
        if (old != null && old !== bmp && vis.value > 0.98f) {
            // a slide the way the row moved, else the ripple from the tile focused now (a crossfade without its shader)
            dir = direction()
            s.center = LaunchOrigin.focusCenter?.let { c -> Offset(c.x - s.origin.x, c.y - s.origin.y) }
            prev = old; cur = bmp
            t.snapTo(0f)
            shown()
            s.job = animScope.launch {
                try { t.animateTo(1f, androidx.compose.animation.core.tween(Ps5ArtRipple.DURATION_MS, easing = androidx.compose.animation.core.LinearEasing)) }
                finally { prev = null; s.lastEnd = android.os.SystemClock.uptimeMillis(); lowRes?.release() }
            }
        } else {
            prev = null; cur = bmp; t.snapTo(1f)
            shown()
            if (old == null && firstAtOnce) vis.snapTo(1f)
            else vis.animateTo(1f, androidx.compose.animation.core.tween(fadeMs, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        }
    }
    val drawPaint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG) }
    val m = remember { Matrix() }
    val pm = remember { Matrix() }
    val veilPaint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG) }
    val veiled = remember { object { var w = 0f; var h = 0f; var veil: Shader? = null; var of: Bitmap? = null; var img: BitmapShader? = null } }
    androidx.compose.foundation.layout.Spacer(
        modifier
            .onGloballyPositioned { s.origin = it.boundsInWindow().topLeft }
            .graphicsLayer {
                this.alpha = vis.value * alpha()
                // one draw (the picture, or a shader drawing both): its alpha is applied to that draw, the same result
                // without an offscreen copy of the whole screen every frame (the art sits at Game art strength, < 1).
                // The two-draw paths (slide / crossfade without a shader) keep the offscreen layer
                val twoDraws = prev != null && t.value < 1f && (if (dir != 0) slideFx == null else fx == null)
                compositingStrategy = if (twoDraws) androidx.compose.ui.graphics.CompositingStrategy.Auto
                    else androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
            }
            .drawBehind {
                val c = cur ?: return@drawBehind
                val w = size.width; val h = size.height
                if (w <= 0f || h <= 0f) return@drawBehind
                val p = prev; val tt = t.value
                if (veil != null && (veiled.veil == null || veiled.w != w || veiled.h != h)) { veiled.veil = veil(w, h); veiled.w = w; veiled.h = h }
                drawIntoCanvas { canvas ->
                    val nc = canvas.nativeCanvas
                    val moving = p != null && tt < 1f
                    // two pictures changing: both moved as one, the veil over them
                    val saved = if (moving && place != null) { pm.reset(); place(pm, w, h); nc.save().also { nc.concat(pm) } } else -1
                    val d = dir
                    // the shader paths through the TV's low-res pass (or straight onto the canvas)
                    fun shaded(body: (android.graphics.Canvas, Float, Float) -> Unit) =
                        if (lowRes != null) lowRes.draw(nc, w, h, body) else body(nc, w, h)
                    val rippled = p != null && tt < 1f && runCatching {
                        if (d != 0 && slideFx != null) shaded { cc, ww, hh -> @Suppress("NewApi") slideFx.draw(cc, ww, hh, p, c, d, tt) }
                        else if (d != 0) canvasSlide.draw(nc, w, h, p, c, d, tt)
                        else if (fx == null) {
                            // no ripple shader: a crossfade, eased as the PS5's (1 - (1 - t)^2)
                            Ps5ArtRipple.crop(m, p, w, h); drawPaint.alpha = 255; nc.drawBitmap(p, m, drawPaint)
                            val u = 1f - tt
                            Ps5ArtRipple.crop(m, c, w, h); drawPaint.alpha = ((1f - u * u) * 255f).toInt(); nc.drawBitmap(c, m, drawPaint)
                            drawPaint.alpha = 255
                        } else {
                            // the shader takes the centre as 0..1 of the layer
                            val uv = s.center?.let { Offset((it.x / w).coerceIn(0f, 1f), (it.y / h).coerceIn(0f, 1f)) } ?: Offset(0.5f, 0.5f)
                            shaded { cc, ww, hh -> @Suppress("NewApi") fx!!.draw(cc, ww, hh, p, c, uv, tt) }
                        }
                    }.isSuccess
                    val v = veiled.veil
                    if (!rippled) {
                        Ps5ArtRipple.crop(m, c, w, h)
                        if (!moving) place?.invoke(m, w, h)
                        if (v != null && !moving) {
                            // the picture and its veil as one opaque draw (a layer and a second pass over the screen less)
                            if (veiled.of !== c) { veiled.of = c; veiled.img = BitmapShader(c, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
                            val img = veiled.img!!
                            img.setLocalMatrix(m)
                            veilPaint.shader = android.graphics.ComposeShader(img, v, android.graphics.PorterDuff.Mode.SRC_OVER)
                            nc.drawRect(0f, 0f, w, h, veilPaint)
                        } else nc.drawBitmap(c, m, drawPaint)
                    }
                    if (saved >= 0) nc.restoreToCount(saved)
                    if (v != null && moving) { veilPaint.shader = v; nc.drawRect(0f, 0f, w, h, veilPaint) }
                }
            }
    )
}

/** ripple_p, translated from the PS5's GPU code (see [Ps5LaunchRipple]); register names kept. */
internal val PS5_RIPPLE_AGSL = """
uniform shader newImage;
uniform shader oldImage;
uniform float2 size;
uniform float2 center;
uniform float radius;
uniform float radius22;
uniform float freq;
uniform float aspect;
uniform float amp0;
uniform float amp1;
uniform float amp2;
uniform float opacity;
float clamp01(float x) { return clamp(x, 0.0, 1.0); }
float med3(float a, float b, float c) { return max(min(a, b), min(max(a, b), c)); }
float2 uvClamp(float x, float y) { return clamp(float2(x, y), float2(0.0), float2(1.0)) * size; }
half4 main(float2 fragCoord) {
    float uvx = fragCoord.x / size.x;
    float uvy = fragCoord.y / size.y;
    float s40 = center.x;
    float s41 = center.y;
    float s32 = radius;
    float s33 = radius22;
    float s34 = freq;
    float s35 = aspect;
    float s42 = amp0;
    float s43 = amp1;
    float vcc_lo = amp2;
    float s0, s44, s45, v0, v1, v10, v11, v12, v13, v14, v15, v16;
    float v17, v18, v19, v2, v20, v21, v22, v23, v24, v25, v26, v27;
    float v28, v29, v3, v30, v31, v32, v33, v34, v35, v4, v5, v6;
    float v7, v8, v9, vcc_hi;
    vcc_hi = 200.0;
    s44 = 6.0;
    s45 = 0.4000000059604645;
    v4 = 0.5-s40;
    v2 = 0.5-s41;
    v3 = 1.0-s42;
    v5 = v4*v4;
    v0 = 1.0/(s35);
    v8 = uvy;
    v9 = uvx;
    v6 = s42*(-s32)+1.0;
    v5 = v2*v2+v5;
    v4 = 1.0/(v3);
    v2 = v8-s41;
    v3 = v9-s40;
    v11 = s41-v8;
    v5 = sqrt(v5);
    v1 = s40-v9;
    v12 = v0*v2;
    v13 = v3*v3;
    v7 = 1.0-s32;
    v14 = 0.699999988079071+v5;
    v5 = 1.0+s34;
    v15 = s42*v4;
    v13 = v12*v12+v13;
    v4 = 1.0/(s34);
    v12 = (1.0/(v14))*2.0;
    v14 = v6*v2+s41;
    v10 = v15*v7+1.0;
    v13 = sqrt(v13);
    v7 = s41*v0;
    v11 = v12*v11;
    v12 = v12*v1;
    v15 = s32*vcc_lo+1.0;
    v16 = 1.4142135381698608*v13;
    v14 = v0*v14+(-v7);
    v13 = v0*v11;
    v11 = v3*v6;
    v6 = v12*v12;
    v16 = (-s32)*v5+v16;
    v15 = 1.7999999523162842*v15;
    v0 = v3*v10+s40;
    v5 = v11*v11;
    v6 = v13*v13+v6;
    v16 = clamp01(v4*v16+1.0);
    v1 = v2*v10+s41;
    v4 = 1.0-s33;
    v5 = v14*v14+v5;
    v17 = sqrt(v6);
    v20 = (-2.0)*v16+3.0;
    v6 = float(newImage.eval(uvClamp(v0, v1)).b);
    v10 = (-v16)*v16;
    v18 = 1.0/sqrt(v5);
    v19 = vcc_hi*v17+9.999999747378752e-05;
    v16 = sqrt(v5);
    v5 = s33*s43;
    v10 = v10*v20+1.0;
    v20 = s32*vcc_lo;
    v19 = 1.0/(v19);
    v14 = v18*v14;
    v11 = v18*v11;
    v15 = v20*(-v16)+v15;
    v17 = v17+v19;
    v15 = 1.0/(v15);
    v17 = (-0.5)*s32+v17;
    v15 = v16*v15;
    v22 = floor(v17);
    v19 = fract(v17);
    v18 = 3.0*v17;
    v16 = 9.0*v17;
    v17 = 12.989800453186035*v22;
    v24 = 12.989800453186035*v22+12.989800453186035;
    v23 = 78.23300170898438*v22+78.23300170898438;
    v21 = s44*v19+-15.0;
    v20 = v19*v19;
    v25 = v22*78.23300170898438+v17;
    v17 = v22*12.989800453186035+v23;
    v23 = v24+v23;
    v24 = v22*78.23300170898438+v24;
    v22 = 0.15915494*v25;
    v25 = v21*v19+10.0;
    v26 = v20*v19;
    v21 = 0.15915494*v23;
    v23 = 0.15915494*v24;
    v24 = 0.15915494*v17;
    v33 = 30.0*v20;
    v17 = v26*v25;
    v25 = sin((v22)*6.283185307179586);
    v21 = sin((v21)*6.283185307179586);
    v23 = sin((v23)*6.283185307179586);
    v24 = sin((v24)*6.283185307179586);
    v22 = fract(v16);
    v20 = 43758.546875*v25;
    v25 = 43758.546875*v21;
    v26 = 43758.546875*v23;
    v27 = 43758.546875*v24;
    v23 = (-2.0)+v19;
    v34 = fract(v20);
    v20 = fract(v25);
    v24 = fract(v26);
    v28 = fract(v27);
    v25 = v19*v33;
    v26 = floor(v18);
    v29 = v34+v20;
    v19 = v24-v34;
    v18 = fract(v18);
    v20 = v28-v34;
    v27 = 12.989800453186035*v26;
    v30 = v29-v24;
    v32 = 12.989800453186035*v26+12.989800453186035;
    v29 = 78.23300170898438*v26+78.23300170898438;
    v33 = v23*v25+v33;
    v25 = v19+v20;
    v30 = v30-v28;
    v23 = v26*78.23300170898438+v32;
    v31 = v32+v29;
    v32 = v26*78.23300170898438+v27;
    v28 = v26*12.989800453186035+v29;
    v19 = v30*v17+v19;
    v27 = s44*v18+-15.0;
    v20 = v30*v17+v20;
    v24 = v18*v18;
    v26 = 0.15915494*v28;
    v19 = v33*v19;
    v28 = v27*v18+10.0;
    v27 = 0.15915494*v31;
    v20 = v33*v20;
    v25 = v30*v17+v25;
    v30 = 0.15915494*v32;
    v29 = v19*v19;
    v27 = sin((v27)*6.283185307179586);
    v32 = 0.15915494*v23;
    v26 = sin((v26)*6.283185307179586);
    v21 = v24*v18;
    v29 = v20*v20+v29;
    v35 = 30.0*v24;
    v34 = v25*v17+v34;
    v25 = sin((v32)*6.283185307179586);
    v21 = v21*v28;
    v28 = sin((v30)*6.283185307179586);
    v30 = 43758.546875*v27;
    v24 = 1.0+v29;
    v25 = 43758.546875*v25;
    v27 = 43758.546875*v26;
    v29 = 43758.546875*v28;
    v30 = fract(v30);
    v23 = v18*v35;
    v26 = fract(v25);
    v18 = (-2.0)+v18;
    v28 = 1.0/(v24);
    v24 = fract(v29);
    v29 = fract(v27);
    v6 = med3(0.800000011920929,v6,s45);
    v35 = v18*v23+v35;
    v23 = v22*v22;
    v27 = v24+v30;
    v32 = v29-v24;
    v17 = (v28*v34)*0.5;
    v34 = v26-v24;
    v30 = v27-v26;
    v27 = floor(v16);
    v26 = v34+v32;
    v29 = v30-v29;
    v33 = 12.989800453186035*v27;
    v30 = 12.989800453186035*v27+12.989800453186035;
    v31 = 78.23300170898438*v27+78.23300170898438;
    v34 = v29*v21+v34;
    v28 = v27*78.23300170898438+v33;
    v32 = v29*v21+v32;
    v25 = v27*78.23300170898438+v30;
    v27 = v27*12.989800453186035+v31;
    v16 = v35*v34+v19;
    v19 = v30+v31;
    v30 = s44*v22+-15.0;
    v18 = v35*v32+v20;
    v25 = 0.15915494*v25;
    v20 = 0.15915494*v27;
    v27 = 0.15915494*v28;
    v31 = v21*v29+v26;
    v26 = v30*v22+10.0;
    v29 = v16*v16;
    v25 = sin((v25)*6.283185307179586);
    v21 = v21*v31+v24;
    v24 = 0.15915494*v19;
    v29 = v18*v18+v29;
    v19 = v23*v22;
    v24 = sin((v24)*6.283185307179586);
    v28 = 1.0+v29;
    v19 = v19*v26;
    v26 = sin((v27)*6.283185307179586);
    v24 = 43758.546875*v24;
    v27 = 1.0/(v28);
    v28 = sin((v20)*6.283185307179586);
    v20 = 43758.546875*v26;
    v26 = 43758.546875*v25;
    v24 = fract(v24);
    v27 = v27*v21;
    v25 = 43758.546875*v28;
    v20 = fract(v20);
    v26 = fract(v26);
    v21 = 30.0*v23;
    v23 = (-2.0)+v22;
    v17 = v27*0.4749999940395355+v17;
    v28 = v20+v24;
    v24 = fract(v25);
    v27 = v22*v21;
    v22 = v26-v20;
    v25 = 1.7999999523162842*v15;
    v15 = v24-v20;
    v21 = v23*v27+v21;
    v23 = v28-v26;
    v7 = v25*v14+v7;
    v11 = v11*v25+s40;
    v14 = v22+v15;
    v23 = v23-v24;
    v22 = v23*v19+v22;
    v15 = v23*v19+v15;
    v14 = v23*v19+v14;
    v16 = v22*v21+v16;
    v18 = v15*v21+v18;
    v20 = v14*v19+v20;
    v14 = v16*v16;
    v14 = v18*v18+v14;
    v15 = 1.0+v14;
    v15 = 1.0/(v15);
    v14 = v15*v20;
    v14 = v14*0.45124998688697815+v17;
    v12 = v12*v14;
    v16 = v13*v14;
    v19 = fract(v12);
    v20 = 3.0*v12;
    v23 = floor(v12);
    v13 = floor(v16);
    v21 = fract(v16);
    v18 = s44*v19+-15.0;
    v14 = fract(v20);
    v15 = 3.0*v20;
    v26 = 12.989800453186035*v23;
    v22 = 78.23300170898438*v13+78.23300170898438;
    v24 = v18*v19+10.0;
    v28 = (-2.0)+v14;
    v27 = s44*v14+-15.0;
    v25 = v14*v14;
    v12 = v19*v19;
    v16 = 2.0*v16+v16;
    v30 = (-2.0)+v19;
    v27 = v27*v14+10.0;
    v35 = 30.0*v25;
    v25 = v25*v14;
    v31 = v12*v19;
    v17 = 30.0*v12;
    v12 = v23*12.989800453186035+v22;
    v23 = 12.989800453186035*v23+12.989800453186035;
    v29 = v14*v35;
    v18 = v19*v17;
    v19 = v31*v24;
    v24 = fract(v15);
    v22 = v23+v22;
    v35 = v28*v29+v35;
    v18 = v18*v30+v17;
    v17 = v25*v27;
    v28 = v24*v24;
    v27 = v13*78.23300170898438+v26;
    v25 = (-2.0)+v24;
    v29 = s44*v24+-15.0;
    v26 = 30.0*v28;
    v28 = v28*v24;
    v30 = v29*v24+10.0;
    v29 = v24*v26;
    v24 = 0.15915494*v27;
    v27 = 0.15915494*v12;
    v12 = v28*v30;
    v28 = v13*78.23300170898438+v23;
    v23 = s44*v21+-15.0;
    v13 = v29*v25+v26;
    v25 = 0.15915494*v22;
    v26 = sin((v27)*6.283185307179586);
    v27 = 0.15915494*v28;
    v28 = sin((v24)*6.283185307179586);
    v22 = floor(v16);
    v23 = v23*v21+10.0;
    v24 = 43758.546875*v26;
    v26 = sin((v27)*6.283185307179586);
    v27 = 43758.546875*v28;
    v28 = sin((v25)*6.283185307179586);
    v25 = v21*v21;
    v29 = 43758.546875*v26;
    v26 = fract(v27);
    v28 = 43758.546875*v28;
    v32 = v25*v21;
    v27 = fract(v24);
    v31 = fract(v29);
    v29 = (-2.0)+v21;
    v33 = fract(v28);
    v28 = 78.23300170898438*v22+78.23300170898438;
    v23 = v32*v23;
    v32 = floor(v20);
    v24 = v27-v26;
    v33 = v26+v33;
    v14 = 30.0*v25;
    v25 = v31-v26;
    v20 = 12.989800453186035*v32+12.989800453186035;
    v34 = v33-v31;
    v33 = 12.989800453186035*v32;
    v31 = v32*12.989800453186035+v28;
    v28 = v20+v28;
    v26 = v25*v19+v26;
    v21 = v21*v14;
    v30 = v22*78.23300170898438+v33;
    v31 = 0.15915494*v31;
    v28 = 0.15915494*v28;
    v14 = v29*v21+v14;
    v29 = v34-v27;
    v27 = v22*78.23300170898438+v20;
    v20 = fract(v16);
    v22 = v19*v29+v24;
    v24 = v23*v29+v25;
    v25 = 0.15915494*v30;
    v29 = sin((v31)*6.283185307179586);
    v21 = v14*v22;
    v18 = v18*v24;
    v25 = sin((v25)*6.283185307179586);
    v19 = v23*v22+v26;
    v26 = sin((v28)*6.283185307179586);
    v23 = 0.15915494*v27;
    v27 = 43758.546875*v29;
    v25 = 43758.546875*v25;
    v14 = v18*v18;
    v26 = 43758.546875*v26;
    v24 = sin((v23)*6.283185307179586);
    v23 = fract(v27);
    v33 = fract(v25);
    v14 = v21*v21+v14;
    v28 = fract(v26);
    v24 = 43758.546875*v24;
    v26 = s44*v20+-15.0;
    v32 = v23-v33;
    v31 = 1.0+v14;
    v28 = v33+v28;
    v25 = fract(v24);
    v24 = v20*v20;
    v26 = v26*v20+10.0;
    v28 = v28-v25;
    v27 = v24*v20;
    v25 = v25-v33;
    v34 = 30.0*v24;
    v28 = v28-v23;
    v23 = 3.0*v16;
    v27 = v27*v26;
    v26 = floor(v15);
    v30 = v20*v34;
    v32 = v28*v17+v32;
    v33 = v25*v17+v33;
    v25 = v28*v27+v25;
    v29 = 12.989800453186035*v26;
    v17 = fract(v23);
    v15 = 1.0/(v31);
    v33 = v32*v27+v33;
    v14 = v35*v25+v18;
    v15 = (v15*v19)*0.5;
    v19 = (-2.0)+v20;
    v20 = floor(v23);
    v34 = v19*v30+v34;
    v22 = 78.23300170898438*v20+78.23300170898438;
    v24 = v20*78.23300170898438+v29;
    v19 = v14*v14;
    v16 = v34*v32+v21;
    v21 = 12.989800453186035*v26+12.989800453186035;
    v24 = 0.15915494*v24;
    v18 = v26*12.989800453186035+v22;
    v19 = v16*v16+v19;
    v20 = v20*78.23300170898438+v21;
    v21 = v21+v22;
    v23 = sin((v24)*6.283185307179586);
    v18 = 0.15915494*v18;
    v22 = 1.0+v19;
    v20 = 0.15915494*v20;
    v21 = 0.15915494*v21;
    v23 = 43758.546875*v23;
    v18 = sin((v18)*6.283185307179586);
    v26 = 1.0/(v22);
    v24 = sin((v20)*6.283185307179586);
    v25 = sin((v21)*6.283185307179586);
    v20 = fract(v23);
    v18 = 43758.546875*v18;
    v21 = s44*v17+-15.0;
    v22 = 43758.546875*v24;
    v25 = 43758.546875*v25;
    v23 = v26*v33;
    v19 = fract(v18);
    v21 = v21*v17+10.0;
    v24 = fract(v22);
    v25 = fract(v25);
    v18 = (-2.0)+v17;
    v22 = v19-v20;
    v15 = v23*0.4749999940395355+v15;
    v23 = v24-v20;
    v26 = v20+v25;
    v25 = v17*v17;
    v20 = v23*v12+v20;
    v27 = v26-v24;
    v26 = v25*v17;
    v24 = 30.0*v25;
    v19 = v27-v19;
    v21 = v26*v21;
    v17 = v17*v24;
    v22 = v19*v12+v22;
    v23 = v19*v21+v23;
    v24 = v18*v17+v24;
    v20 = v22*v21+v20;
    v14 = v23*v13+v14;
    v16 = v22*v24+v16;
    v12 = v14*v14;
    v12 = v16*v16+v12;
    v12 = 1.0+v12;
    v12 = 1.0/(v12);
    v12 = v12*v20;
    v15 = (0.45124998688697815*v12+v15)*0.5;
    v3 = (-v3)*v15;
    v2 = (-v2)*v15;
    v3 = v3*v10;
    v13 = v2*v10;
    v12 = s43*v3;
    v2 = s43*v13;
    v7 = v13*v5+v7;
    v11 = v3*v5+v11;
    v5 = v12*v4;
    v2 = v2*v4;
    v7 = s35*v7;
    v4 = v5*v6+v0;
    v5 = v2*v6+v1;
    half4 o = oldImage.eval(uvClamp(v11, v7)); v19 = float(o.r); v20 = float(o.g); v21 = float(o.b); v22 = float(o.a);
    half4 n = newImage.eval(uvClamp(v4, v5)); v4 = float(n.r); v5 = float(n.g); v6 = float(n.b); v7 = float(n.a);
    v6 = v6-v21;
    s0 = 1.0499999523162842;
    v9 = clamp01(s0*v10);
    v4 = v4-v19;
    v3 = v22;
    v8 = (-2.0)*v9+3.0;
    v9 = v9*v9;
    v5 = v5-v20;
    v10 = v7-v3;
    v7 = v9*v8;
    v2 = v7*v6+v21;
    v0 = v7*v4+v19;
    v1 = v7*v5+v20;
    v3 = v10*v7+v3;
    vcc_lo = opacity;
    v2 = vcc_lo*v2;
    v0 = vcc_lo*v0;
    v1 = vcc_lo*v1;
    v3 = vcc_lo*v3;
    return half4(half(v0), half(v1), half(v2), half(v3));
}
"""

/** [PS5_RIPPLE_AGSL] up to its noise (x 1.4, to fill 0..1), see [Ps5LaunchRipple.OverFx]. */
internal val PS5_RIPPLE_NOISE_AGSL: String = run {
    val end = "v15 = (0.45124998688697815*v12+v15)*0.5;"
    // not the lines expected (the shader changed): an empty program, which OverFx fails on, and the TV plays the
    // full-size ripple instead
    PS5_RIPPLE_AGSL.takeIf { it.split(end).size == 2 && it.split("v6 = float(newImage.eval(uvClamp(v0, v1)).b);").size == 2 }
        ?.substringBefore(end)?.plus(end + "\n    return half4(half3(half(clamp01(v15 * 1.4))), 1.0);\n}\n").orEmpty()
        .replace("uniform shader newImage;\n", "").replace("uniform shader oldImage;\n", "")
        .replace("v6 = float(newImage.eval(uvClamp(v0, v1)).b);", "v6 = 0.5;")   // only the new picture's push uses it
}

/** The rest of ripple_p with the new image left out (see [Ps5LaunchRipple.OverFx]), in plain terms: the old picture drawn
 *  in toward the tile and pushed by the noise, x (1 - reveal), premultiplied, to draw over the scene. */
internal const val PS5_RIPPLE_OVER_AGSL = """
uniform shader noise;
uniform shader oldImage;
uniform float2 size;
uniform float2 center;
uniform float radius;
uniform float radius22;
uniform float freq;
uniform float aspect;
uniform float amp0;
uniform float amp1;
uniform float amp2;
half4 main(float2 fragCoord) {
    float2 d = fragCoord / size - center;
    float e = clamp((1.4142135381698608 * length(float2(d.x, d.y / aspect)) - radius * (1.0 + freq)) / freq + 1.0, 0.0, 1.0);
    float m = 1.0 - e * e * (3.0 - 2.0 * e);
    float k = clamp(1.05 * m, 0.0, 1.0);
    k = k * k * (3.0 - 2.0 * k);
    if (k >= 1.0) return half4(0.0);
    float2 n = float2(d.x, d.y / aspect) * (1.0 - amp0 * radius);
    float pull = 1.7999999523162842 / (1.7999999523162842 * (radius * amp2 + 1.0) - radius * amp2 * length(n));
    float push = float(noise.eval(fragCoord).r) / 1.4 * m * radius22 * amp1;
    float2 uv = float2(n.x * pull + center.x - d.x * push, aspect * (n.y * pull + center.y / aspect - d.y * push));
    return oldImage.eval(clamp(uv, float2(0.0), float2(1.0)) * size) * half(1.0 - k);
}
"""
