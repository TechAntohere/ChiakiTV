package com.metallic.chiaki.cloudpadui.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.min
import kotlinx.coroutines.flow.first
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Debug "Preview: cloud close dissolve" (tuned in the Stream Dissolve Lab): closing a cloud stream, its last frame turns
 * into Home's own sparkles (the background's soft sprite, added), each in the frame's colour, on an even grid so they
 * still make up the picture. They hold a moment, then move off from left to right: drawn onto the New Gen Wave's path,
 * flowing along it and cooling to the strands' blue as they fade into it. Home's content stays hidden meanwhile and
 * slides in once they've faded. Anywhere else they drift right and fade. All sparkles in batched vertex draws.
 */
object CloseDissolve {
    /** The frame dissolving now (a stream's last, set as it closes); the overlay plays it, then clears it. State read
     *  while composing, so Home's very first frame back already draws it (picked up a frame later, Home itself showed
     *  for a moment as Close stream was pressed: a flash, a hitch before the animation) */
    var current by mutableStateOf<Bitmap?>(null)

    /** Suspends while a close dissolve plays, and 300 ms after: Home's reloads after a stream (widgets, recently played,
     *  installed games) wait for it, so their results don't rebuild Home mid-animation (stutters as it started) */
    suspend fun awaitIdle() {
        // (a phone held upright: the fade from black instead)
        fun idle() = current == null && (!PhoneUi.active || SceneFade.current == null)
        if (idle()) return   // nothing playing (e.g. the app just reopened): at once
        androidx.compose.runtime.snapshotFlow { idle() }.first { it }
        kotlinx.coroutines.delay(300)
    }

    /** Bumped on each [post]: Home goes back to its own tab. */
    var tick by mutableLongStateOf(0L)
        private set

    /** Called on the main thread, before the stream screen finishes: Home's content and its wave are hidden and the
     *  frame handed over before Home draws again. */
    /** Set when a menu opens over a dissolve still playing: its last sparkles fade out (180 ms) and it ends. */
    var quit by mutableStateOf(false)

    fun post(frame: Bitmap) {
        quit = false
        uiHidden = true
        waveReveal = FloatArray(WAVE_BINS)
        current = frame
        tick = System.nanoTime()
    }

    /** A stream closed on a phone whose Home will be upright, the picture already faded to black: Home comes up out of it
     *  ([SceneFadeOverlay]), on its own tab. Called before the stream screen finishes. */
    fun postUpright() {
        uiHidden = true; waveReveal = null
        SceneFade.rise = true
        SceneFade.current = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
        tick = System.nanoTime()
    }

    /** Home's content is hidden while the dissolve plays (only the wave behind it); it slides in once the sparkles fade */
    var uiHidden by mutableStateOf(false)

    /** How visible Home's content is right now (0 while hidden, 1 shown): the gliding selector, which draws on its own
     *  layer above the content, follows it (it stayed on screen over the dissolve) */
    var contentAlpha by androidx.compose.runtime.mutableFloatStateOf(1f)

    /** While the dissolve builds the wave: how far each of [WAVE_BINS] strips across the screen is shown (0..1).
     *  ParticleField masks the strands and sparkles with it; null = the wave as normal. */
    @Volatile var waveReveal: FloatArray? = null
}

/** On Home's content: hidden while [CloseDissolve.uiHidden], then in like the app opening (fade + 48 dp rise). */
internal fun Modifier.dissolveReveal(): Modifier = composed {
    // (and while the release end card is up, until a button takes it down)
    val hidden = CloseDissolve.uiHidden || ReleaseCard.active
    val p = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(hidden) {
        if (hidden) { p.snapTo(0f); CloseDissolve.contentAlpha = 0f }
        else if (p.value < 1f) {
            p.animateTo(1f, androidx.compose.animation.core.tween(500, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) {
                CloseDissolve.contentAlpha = (value / 0.67f).coerceIn(0f, 1f)
            }
            CloseDissolve.contentAlpha = 1f
        } else CloseDissolve.contentAlpha = 1f   // a new Home starts shown: the one before may have left this at 0 (below)
    }
    // Home restarted mid-dissolve (allowing Bluetooth as the first stream closed): its fade never finished, this stayed
    // at 0 and the next Home had no selector until the app was reopened
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { if (!CloseDissolve.uiHidden && !ReleaseCard.active) CloseDissolve.contentAlpha = 1f }
    }
    Modifier.graphicsLayer {
        val v = p.value
        alpha = (v / 0.67f).coerceIn(0f, 1f)
        translationY = (1f - v) * 48f * density
        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha
    }
}

/** Where Home's New Gen Wave is right now (ParticleField writes it every frame): the dissolve lands on its strands. */
internal object WaveState {
    /** the ribbon phase (ParticleField st[4]) */
    @Volatile var rp = 0f
    /** flow direction, 1 or -1 */
    @Volatile var dir = 1f
    /** how far the strand wave is shown (0 = not on screen: Cloud tab, Remote Play) */
    @Volatile var on = 0f
}

// the Lab's settings: the frame pulls in 2.5% over 0.4 s, breaks into 11000 particles (flash, an even expansion that
// overshoots 40% and settles), holds 1.3 s big enough to show the picture, then a left-to-right release over 1.9 s:
// sparkles of 3 dp, wave pull 5, flow 320 dp/s, life 4.5 s, fully cooled to the strands' blue, 2x brightness
private const val FORM_S = 0.4f       // the pull-in before the break
private const val HOLD_S = 1.3f
private const val FRONT_S = 1.9f
private const val COUNT = 26000       // ~5.5 dp apart: 11000 (8 dp) and 20000 (6 dp) still read as a coarse dot screen
private const val SIZE_DP = 3f
private const val PULL = 5f
private const val FLOW_DP = 320f
private const val LIFE_S = 4.5f
private const val COOL = 1f
private const val GLOW = 2f
/** extra sparkles off screen on the left (share of COUNT), flowing in behind the picture's own so the left doesn't empty out */
private const val FEED = 0.3f
/** how long a sparkle takes, once moving, to reach the wave's full pull and flow */
private const val RAMP_S = 0.6f
/** the break-up: an even expansion back from the 2.5% pull-in, 40% past it, settling */
private const val BURST_OVERSHOOT = 0.4f
/** particle size while holding, relative to their spacing (big enough that they still show the picture) */
private const val COVER = 1.5f
/** their alpha while holding (overlapping, added) */
private const val HOLD_A = 0.62f
private const val MAX = 34000
private const val CHUNK = 4096        // quads per draw call (16-bit indices)
/** quads per frame at most: a symbol is two (glow + core), three while it turns into a sparkle */
private const val QMAX = 40000
/** Record the held picture once and replay it through the hold (off: its recording frame hitched the animation) */
private const val HOLD_CACHE = false

/** The picture breaks into the controller symbols (triangle, circle, cross, square) on an 11 dp grid, coloured by the
 *  picture; each shrinks into a sparkle as it sets off. false = the dense dots (COUNT). */
private const val SYMBOLS = true
private const val SYM_SPACE_DP = 11f
/** the wave is built by the particles: strips across the screen, each lit by how many have flowed along it there */
internal const val WAVE_BINS = 64
/** particle-seconds on the wave to light a strip fully, as a share of all particles */
private const val BUILD_K = 0.012f
/** sprite atlas cells (32 px): 0 the sparkle, 1..4 the symbols' glowing strokes, 5..8 their bright cores */
private const val CELL = 32

/** The strands' blue, 0x5091FF */
private const val BLUE_R = 80f
private const val BLUE_G = 145f
private const val BLUE_B = 255f

// ---- tables (same values, a fraction of the per-particle work on TV hardware) ----
private const val SIN_N = 1024
private val SIN_T = FloatArray(SIN_N + 1) { kotlin.math.sin(it * 2.0 * Math.PI / SIN_N).toFloat() }
/** sin(x) from the table, linearly interpolated */
private fun fsin(x: Float): Float {
    var u = x / 6.2831855f; u -= kotlin.math.floor(u)
    val f = u * SIN_N; val i = f.toInt()
    return SIN_T[i] + (SIN_T[i + 1] - SIN_T[i]) * (f - i)
}
private const val FADE_N = 256
/** (1 - m)^1.4 for m in 0..1 */
private val FADE_T = FloatArray(FADE_N + 1) { (1f - it / FADE_N.toFloat()).pow(1.4f) }
private fun fade(m: Float): Float {
    val f = m.coerceIn(0f, 1f) * FADE_N; val i = f.toInt().coerceAtMost(FADE_N - 1)
    return FADE_T[i] + (FADE_T[i + 1] - FADE_T[i]) * (f - i)
}
/** The wave's path sampled once per frame across the screen: the lane-independent part and the lane spread. */
private const val WAVE_N = 128
private class WaveTable {
    val base = FloatArray(WAVE_N + 1); val spread = FloatArray(WAVE_N + 1); var rp = Float.NaN
    /** the release end card's move ([ReleaseCard.k]) this table was made for */
    private var card = Float.NaN
    fun update(rp: Float) {
        val ck = ReleaseCard.k
        if (rp == this.rp && ck == card) return
        this.rp = rp; card = ck
        val c0 = ReleaseCard.centre()
        for (i in 0..WAVE_N) {
            val xN = i.toFloat() / WAVE_N * 2f - 1f
            base[i] = c0 + 0.063f * xN + 0.085f * fsin(xN * 2.1f + rp * 1.9f) + 0.035f * fsin(xN * 4.3f - rp * 1.2f + 1.1f)
            spread[i] = ReleaseCard.bend(fsin(xN * 1.5f + rp * 0.8f + 0.4f + 1.5707964f))   // the cos term
        }
    }
    /** waveY for [xN] (any value, clamped to the table) and lane [s], in pixels of height [h] */
    fun y(xN: Float, s: Float, rp: Float, h: Float): Float {
        val f = ((xN + 1f) * 0.5f).coerceIn(0f, 1f) * WAVE_N; val i = f.toInt().coerceAtMost(WAVE_N - 1); val k = f - i
        val b = base[i] + (base[i + 1] - base[i]) * k
        val sp = spread[i] + (spread[i + 1] - spread[i]) * k
        val yN = b + (s * 2f - 1f) * sp + 0.010f * fsin(xN * 8.5f + rp * 2.6f + s * 5f)
        return (1f - (yN + 1f) * 0.5f) * h
    }
}

/** The ribbon's path (ParticleField's ribY) at [xN] for lane [s], in pixels. */
private fun waveY(xN: Float, s: Float, rp: Float, h: Float): Float {
    val yN = ReleaseCard.centre() + 0.063f * xN +
        0.085f * sin(xN * 2.1f + rp * 1.9f) +
        0.035f * sin(xN * 4.3f - rp * 1.2f + 1.1f) +
        (s * 2f - 1f) * ReleaseCard.bend(kotlin.math.cos(xN * 1.5f + rp * 0.8f + 0.4f)) +
        0.010f * sin(xN * 8.5f + rp * 2.6f + s * 5f)
    return (1f - (yN + 1f) * 0.5f) * h
}

/** The Lab's line: eases in, then keeps its pace to the bottom. */
private fun lineEase(u: Float): Float = if (u < 0.18f) u * u / 0.36f else 0.09f + (u - 0.18f) / 0.82f * 0.91f

/** The sprites, white (tinted per quad): cell 0 Home's sparkle (alpha = (1 - r^2)^2), cells 1..4 the controller
 *  symbols' strokes with their glow (outlined as ic_ps_*: triangle, circle, cross, square, in the middle 20 px), cells
 *  5..8 the same strokes' thin bright cores. */
internal fun dissolveAtlas(): Bitmap {
    val n = CELL
    val bmp = Bitmap.createBitmap(n * 9, n, Bitmap.Config.ARGB_8888)
    for (y in 0 until n) for (x in 0 until n) {
        val cx = (x + 0.5f) / n * 2f - 1f
        val cy = (y + 0.5f) / n * 2f - 1f
        val d = cx * cx + cy * cy
        val a = if (d > 1f) 0f else (1f - d) * (1f - d)
        bmp.setPixel(x, y, android.graphics.Color.argb((a * 255f).toInt(), 255, 255, 255))
    }
    val cv = android.graphics.Canvas(bmp)
    // Antonio's symbols (measured from his artwork, ~60 px each): no rounding anywhere. Centre lines, stroked at 3.8
    // (a fifth of the width) with sharp mitred corners and flat ends; the cross's bars 3.5 thick, cut square
    fun symPath(s: Int) = android.graphics.Path().apply {
        when (s) {
            0 -> { moveTo(16f, 10.77f); lineTo(23.13f, 23.13f); lineTo(8.87f, 23.13f); close() }   // equilateral
            1 -> addCircle(16f, 16f, 7.6f, android.graphics.Path.Direction.CW)
            2 -> { moveTo(8.03f, 8.03f); lineTo(23.97f, 23.97f); moveTo(23.97f, 8.03f); lineTo(8.03f, 23.97f) }
            else -> addRect(8.88f, 8.88f, 23.12f, 23.12f, android.graphics.Path.Direction.CW)
        }
    }
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; color = android.graphics.Color.WHITE
        strokeCap = android.graphics.Paint.Cap.BUTT; strokeJoin = android.graphics.Paint.Join.MITER; strokeMiter = 4f
    }
    for (s in 0 until 4) {
        val width = if (s == 2) 3.5f else 3.8f
        cv.save(); cv.translate(((1 + s) * n).toFloat(), 0f)
        paint.strokeWidth = width; paint.setShadowLayer(4f, 0f, 0f, android.graphics.Color.argb(200, 255, 255, 255))
        cv.drawPath(symPath(s), paint)
        cv.restore()
        cv.save(); cv.translate(((5 + s) * n).toFloat(), 0f)
        paint.strokeWidth = width * 0.42f; paint.clearShadowLayer()
        cv.drawPath(symPath(s), paint)
        cv.restore()
    }
    return bmp
}

private class Sparks {
    val x = FloatArray(MAX); val y = FloatArray(MAX); val vx = FloatArray(MAX); val vy = FloatArray(MAX)
    val age = FloatArray(MAX); val life = FloatArray(MAX)
    val r = FloatArray(MAX); val g = FloatArray(MAX); val b = FloatArray(MAX)
    val lane = FloatArray(MAX); val ph = FloatArray(MAX)
    /** -1 a sparkle, 0..3 a symbol (triangle, circle, cross, square) */
    val sh = ByteArray(MAX)
    var n = 0
    fun remove(i: Int) {
        val j = --n
        x[i] = x[j]; y[i] = y[j]; vx[i] = vx[j]; vy[i] = vy[j]; age[i] = age[j]; life[i] = life[j]
        r[i] = r[j]; g[i] = g[j]; b[i] = b[j]; lane[i] = lane[j]; ph[i] = ph[j]; sh[i] = sh[j]
    }
}

/** Coloured, added sprite quads, written straight into per-draw-call arrays that start at index 0 (offsets into one big
 *  array crashed Android's drawVertices). Filled off the UI thread by the dissolve: drawing then only hands each chunk
 *  over (drawVertices copies them as it records, so they can be refilled straight after). */
internal class SparkBatch(sprite: Bitmap) {
    var n = 0
    private val chunks = (QMAX + CHUNK - 1) / CHUNK
    // made as they're first needed
    private val cVerts = arrayOfNulls<FloatArray>(chunks)
    private val cColors = arrayOfNulls<IntArray>(chunks)
    private val cTexs = arrayOfNulls<FloatArray>(chunks)
    private val cellH = sprite.height.toFloat()
    private val idx = ShortArray(CHUNK * 6).also { ix ->
        for (q in 0 until CHUNK) {
            val v = q * 4; val o = q * 6
            ix[o] = v.toShort(); ix[o + 1] = (v + 1).toShort(); ix[o + 2] = (v + 2).toShort()
            ix[o + 3] = v.toShort(); ix[o + 4] = (v + 2).toShort(); ix[o + 5] = (v + 3).toShort()
        }
    }
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
        shader = android.graphics.BitmapShader(sprite, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }

    fun add(x: Float, y: Float, half: Float, argb: Int, cell: Int = 0) {
        if (n >= QMAX) return
        val ch = n / CHUNK; val q = n - ch * CHUNK
        val verts = cVerts[ch] ?: FloatArray(CHUNK * 8).also { cVerts[ch] = it }
        val colors = cColors[ch] ?: IntArray(CHUNK * 4).also { cColors[ch] = it }
        val texs = cTexs[ch] ?: FloatArray(CHUNK * 8).also { cTexs[ch] = it }
        val v = q * 8
        verts[v] = x - half; verts[v + 1] = y - half; verts[v + 2] = x + half; verts[v + 3] = y - half
        verts[v + 4] = x + half; verts[v + 5] = y + half; verts[v + 6] = x - half; verts[v + 7] = y + half
        // half a pixel in from the cell's edges so its neighbours don't bleed in
        val u0 = cell * CELL + 0.5f; val u1 = u0 + CELL - 1f
        texs[v] = u0; texs[v + 1] = 0.5f; texs[v + 2] = u1; texs[v + 3] = 0.5f
        texs[v + 4] = u1; texs[v + 5] = cellH - 0.5f; texs[v + 6] = u0; texs[v + 7] = cellH - 0.5f
        val c = q * 4
        colors[c] = argb; colors[c + 1] = argb; colors[c + 2] = argb; colors[c + 3] = argb
        n++
    }

    fun draw(canvas: android.graphics.Canvas) {
        var from = 0; var ch = 0
        while (from < n) {
            val cnt = min(CHUNK, n - from)
            canvas.drawVertices(android.graphics.Canvas.VertexMode.TRIANGLES, cnt * 8, cVerts[ch]!!, 0, cTexs[ch]!!, 0, cColors[ch]!!, 0,
                idx, 0, cnt * 6, paint)
            from += cnt; ch++
        }
    }
}

/** Runs the dissolve's next frame (moving every particle and filling the batch) while the UI thread is free; one at a
 *  time, in order */
private val DISSOLVE_EXEC: java.util.concurrent.ExecutorService by lazy {
    java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cp-dissolve").apply { isDaemon = true } }
}

/** The step handed to [DISSOLVE_EXEC] and what it left for the frame that draws it */
private class DissolveStep {
    var pending: java.util.concurrent.Future<*>? = null
    var primed = false
    /** the time the batch shows, and its step */
    var outT = 0f; var outDt = 0f
    var useCache = false
    var cached: android.graphics.Picture? = null
    /** particles alive after it */
    @Volatile var alive = 1
}

/** The dissolve's buffers (~5 MB) and sprites, made once, ahead and off the UI thread: allocating them as a stream
 *  closed stalled the first frames while the side menu was still animating. */
private object DissolveBuffers {
    val sparks by lazy { Sparks() }
    val batch by lazy { SparkBatch(dissolveAtlas()) }
    val wave by lazy { WaveTable() }
    fun warm() { sparks; batch; wave }
}

@Composable
internal fun CloseDissolveOverlay() {
    val trimContext = androidx.compose.ui.platform.LocalContext.current
    // a TV: the sparkles and symbols (~15000 added glows over the whole screen a frame, the Mi TV's GPU the limit) drawn
    // at 1280 x 720 and added onto the screen, a bit over half the pixels; the frame and the wave still at full size
    val lowRes = remember { if (com.metallic.chiaki.cloudpadui.data.Device.isTv(trimContext)) LowResPass(1280f, additive = true) else null }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { lowRes?.release() } }
    LaunchedEffect(Unit) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { DissolveBuffers.warm() } }
    val f = CloseDissolve.current ?: return
    // a phone: only sideways, where Home has its wave. Coming back from a stream Home may still be turning (it was upright
    // before): black until it has, or, when it stays upright, until it fades into Home
    val phone = LocalPhone.current
    val played = remember(f) { booleanArrayOf(false) }
    if (phone != null && !phone.wide) {
        LaunchedEffect(f) {
            if (!played[0]) {
                kotlinx.coroutines.delay(450)
                SceneFade.rise = true
                SceneFade.current = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
            } else CloseDissolve.uiHidden = false
            CloseDissolve.waveReveal = null
            CloseDissolve.current = null
        }
        if (!played[0]) Canvas(Modifier.fillMaxSize()) { drawRect(androidx.compose.ui.graphics.Color.Black) }
        return
    }
    played[0] = true
    // the frame's pixels read off the UI thread (the buffers ready by then); meanwhile the frame shows still, and the
    // animation starts once they're in
    var pixels by remember(f) { mutableStateOf<IntArray?>(null) }
    // the colour copy's size: a 640-wide copy is plenty for symbols 11 dp apart (the full 1920 frame was an 8 MB copy,
    // whose garbage collection hitched the animation about a second in); the full frame still draws the pull-in
    val pxDim = remember(f) { intArrayOf(f.width, f.height) }
    LaunchedEffect(f) {
        pixels = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            DissolveBuffers.warm()
            val small = if (f.width > 640) android.graphics.Bitmap.createScaledBitmap(f, 640, (f.height * 640f / f.width).toInt().coerceAtLeast(1), true) else f
            pxDim[0] = small.width; pxDim[1] = small.height
            IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
                .also { if (small !== f) small.recycle() }
        }
    }
    val px = pixels
    val ready = px != null
    val img = remember(f) { f.asImageBitmap() }
    // [age] holds each sparkle's release time here (when it starts moving)
    val p = remember(f) { DissolveBuffers.sparks.also { it.n = 0 } }
    val batch = DissolveBuffers.batch
    // the wave being built: particle-seconds on it per strip this frame, how built each strip is, what ParticleField shows
    val binN = remember(f) { FloatArray(WAVE_BINS) }
    val built = remember(f) { FloatArray(WAVE_BINS) }
    val reveal = remember(f) { CloseDissolve.waveReveal ?: FloatArray(WAVE_BINS) }
    val wave = DissolveBuffers.wave
    val step = remember(f) { DissolveStep() }
    androidx.compose.runtime.DisposableEffect(f) { onDispose { step.pending?.let { runCatching { it.get() } }; step.pending = null } }
    // the held picture, recorded once after the break-up settles (a Picture the GPU replays: painting it into a
    // full-screen bitmap on the CPU was a hitch of its own); the hold shows it instead of working through every particle
    val held = remember(f) { arrayOfNulls<android.graphics.Picture>(1) }
    // where the particles go, decided as they start to move (-1 not yet, 1 the wave, 0 drift away): closing a stream
    // always returns to Home's own tab, which by then is back on screen with its New Gen Wave
    val dest = remember(f) { intArrayOf(-1) }
    var t by remember(f) { mutableStateOf(0f) }
    // [0] built, [1] last t, [2] how many at first, [3] alive now, [4] grid spacing (px)
    val st = remember(f) { floatArrayOf(0f, 0f, 1f, 0f, 10f) }
    val rnd = remember(f) { java.util.Random(5) }
    LaunchedEffect(f, ready) {
        if (!ready) return@LaunchedEffect
        val start = withFrameNanos { it }
        var quitAt = -1f
        try {
            while (true) {
                val now = withFrameNanos { it }
                t = (now - start) / 1e9f
                // the content comes back 0.8 s after the last sparkles set off (waiting for nearly all to fade was slow)
                if (CloseDissolve.uiHidden && st[0] == 1f && (t > FORM_S + HOLD_S + FRONT_S + 0.8f || st[3] < st[2] * 0.04f)) {
                    // Debug "Release end card": the card comes up here instead (Home's content stays hidden under it)
                    ReleaseCard.takeOver()
                    CloseDissolve.uiHidden = false
                }
                if ((st[0] == 1f && step.alive == 0) || t > 15f) break
                if (CloseDissolve.quit) { if (quitAt < 0f) quitAt = t else if (t - quitAt > 0.2f) break }
            }
        } finally {
            // also when it's stopped part-way (the app closed mid-dissolve): left set, the frame played again the next
            // time Home opened
            CloseDissolve.uiHidden = false; CloseDissolve.waveReveal = null
            held[0] = null
            CloseDissolve.current = null
            // the dissolve's full-screen buffers (and the stream's) aren't needed any more
            GpuTrim.later(trimContext, "stream closed")
        }
    }
    val quitA by androidx.compose.animation.core.animateFloatAsState(if (CloseDissolve.quit) 0f else 1f,
        androidx.compose.animation.core.tween(180), label = "dissolveQuit")
    Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = quitA }) {
        val w = size.width; val h = size.height
        // the frame at its own shape (16:9), centred: filling a 16:10 tablet screen stretched it. Bars as the stream had
        val fa = f.width.toFloat() / f.height
        val fitW = if (w / h > fa) h * fa else w
        val fitH = if (w / h > fa) h else w / fa
        // a phone is much wider than the picture: broken up between its bars, the picture left both sides of the screen
        // empty. It grows over them as it pulls in (its top and bottom go off the screen) and breaks up edge to edge
        val fill = phone != null && w / h > fa * 1.02f
        val fw = if (fill) w else fitW
        val fh = if (fill) h else fitH
        /** the share of the picture's height still on the screen then */
        val shownH = if (fill) h * fa / w else 1f
        val fx = (w - fw) / 2f; val fy = (h - fh) / 2f
        val cx = w / 2f; val cy = h / 2f
        val dens = density
        // the pixel copy isn't in yet (a frame or two): the frame as it is, still
        if (px == null) {
            drawImage(img, srcOffset = IntOffset.Zero, srcSize = IntSize(f.width, f.height),
                dstOffset = IntOffset(((w - fitW) / 2f).toInt(), ((h - fitH) / 2f).toInt()), dstSize = IntSize(fitW.toInt(), fitH.toInt()),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.High)
            return@Canvas
        }
        if (dest[0] < 0 && t >= FORM_S) {
            dest[0] = if (WaveState.on > 0.5f) 1 else 0
            if (dest[0] == 0) CloseDissolve.waveReveal = null
        }
        val toWave = dest[0] == 1
        // one frame of the particles at time [t]: run on DISSOLVE_EXEC while the UI thread draws the one before it.
        // Nothing here touches the draw scope (its size and dp scale are copied in above).
        fun runStep(t: Float, toWave: Boolean, rp: Float, flowDir: Float) {
        // the whole frame at once, on a grid so the symbols make up the picture
        if (st[0] == 0f) {
            val cols = if (SYMBOLS) kotlin.math.max(4, kotlin.math.round(fw / (SYM_SPACE_DP * dens)).toInt())
                else kotlin.math.max(4, kotlin.math.round(sqrt(COUNT * fw / fh)).toInt())
            val rows = if (SYMBOLS) kotlin.math.max(4, kotlin.math.round(cols * fh / fw).toInt()) else kotlin.math.max(4, COUNT / cols)
            // symbols sit on a near-even grid so the pattern reads; dots get more scatter so they don't look like a screen
            val jitA = if (SYMBOLS) 0f else 0.6f
            val cw = fw / cols; val ch = fh / rows
            st[4] = kotlin.math.max(cw, ch)
            // the colour copy's coordinates (it's smaller than the frame)
            val pw = pxDim[0]; val ph = pxDim[1]
            val sx = pw / fw; val sy = ph * shownH / fh; val oy = ph * (1f - shownH) / 2f
            val expand = 0.15f * (1f + BURST_OVERSHOOT)
            // symbols: no scatter, so the pattern stays a clean grid through the break-up (the expansion itself is even)
            val jit = if (SYMBOLS) 0f else 10f * dens
            for (r in 0 until rows) for (c in 0 until cols) {
                if (p.n >= MAX) break
                val lx = (c + 0.5f + (rnd.nextFloat() - 0.5f) * jitA) * cw
                val ly = (r + 0.5f + (rnd.nextFloat() - 0.5f) * jitA) * ch
                val col = px[min(ph - 1, (oy + ly * sy).toInt().coerceAtLeast(0)) * pw + min(pw - 1, (lx * sx).toInt().coerceAtLeast(0))]
                // where the pulled-in frame had it; the break-up then expands every one evenly from the centre (speed in
                // proportion to its distance: the same speed for all left a hole in the middle), with a little scatter
                val gx = cx + (fx + lx - cx) * 0.975f; val gy = cy + (fy + ly - cy) * 0.975f
                val k = p.n++
                p.x[k] = gx; p.y[k] = gy
                p.vx[k] = (gx - cx) * expand + (rnd.nextFloat() - 0.5f) * jit
                p.vy[k] = (gy - cy) * expand + (rnd.nextFloat() - 0.5f) * jit
                // released after the hold, the start sweeping from left to right (a little spread, not a ruler edge)
                p.age[k] = FORM_S + HOLD_S + FRONT_S * (gx / w) + rnd.nextFloat() * 0.15f
                p.life[k] = LIFE_S * (0.75f + rnd.nextFloat() * 0.5f)
                p.r[k] = ((col shr 16) and 255).toFloat(); p.g[k] = ((col shr 8) and 255).toFloat(); p.b[k] = (col and 255).toFloat()
                p.lane[k] = rnd.nextFloat(); p.ph[k] = rnd.nextFloat() * 6.2832f
                // (c + 2r) mod 4 never puts the same symbol next to itself, across or down
                p.sh[k] = if (SYMBOLS) ((c + 2 * r) % 4).toByte() else -1
            }
            // more off screen to the left, coloured from the frame's left edge: the same front extended off screen, so
            // they set off first and a stream is already flowing past the left edge when the on-screen ones there release
            val extra = ((if (SYMBOLS) cols * rows else COUNT) * FEED).toInt()
            for (q in 0 until extra) {
                if (p.n >= MAX) break
                val gx = -rnd.nextFloat() * w * 0.5f; val gy = fy + rnd.nextFloat() * fh
                val col = px[min(ph - 1, (oy + (gy - fy) * sy).toInt().coerceAtLeast(0)) * pw + min(pw - 1, (rnd.nextFloat() * fw * 0.12f * sx).toInt())]
                val k = p.n++
                p.x[k] = gx; p.y[k] = gy; p.vx[k] = 0f; p.vy[k] = 0f
                p.age[k] = (FORM_S + HOLD_S + FRONT_S * (gx / w) + rnd.nextFloat() * 0.15f).coerceAtLeast(FORM_S)
                p.life[k] = LIFE_S * (0.85f + rnd.nextFloat() * 0.5f)
                p.r[k] = ((col shr 16) and 255).toFloat(); p.g[k] = ((col shr 8) and 255).toFloat(); p.b[k] = (col and 255).toFloat()
                p.lane[k] = rnd.nextFloat(); p.ph[k] = rnd.nextFloat() * 6.2832f
                p.sh[k] = if (SYMBOLS) (q % 4).toByte() else -1
            }
            st[0] = 1f; st[2] = p.n.coerceAtLeast(1).toFloat()
        }
        val dt = (t - st[1]).coerceIn(0f, 1f / 30f); st[1] = t
        val pop = FORM_S
        val vis = if (t >= pop) min(1f, (t - pop) / 0.05f) else 0f
        val flash = if (t >= pop) kotlin.math.exp(-(t - pop) / 0.14f) else 0f   // a quick bright flash as it breaks
        wave.update(rp)
        val flow = FLOW_DP * dens * flowDir
        val sparkHalf = SIZE_DP * dens * 0.65f
        val holdHalf = st[4] * COVER / 2f
        // a symbol's sprite while holding: its glyph fills ~90% of its grid spot (the sprite is ~1.7x the glyph)
        val symHalf = st[4] * 1.5f / 2f
        val settle = kotlin.math.exp(-6f * dt)
        val cacheAt = pop + 0.55f                 // the break-up has settled (its speed is under 4% of the start)
        val releaseAt = FORM_S + HOLD_S
        // the hold from a cached image: exact (the held particles are still), one draw instead of every one of them.
        // Particles already moving (the off-screen stream sets off early) are still drawn one by one on top
        // (off: recording the held picture was one very heavy frame about a second in, a visible hitch in the stream
        // already moving on the left; every frame now draws the symbols the same way)
        if (HOLD_CACHE && held[0] == null && t >= cacheAt && t < releaseAt) {
            // stop the last of the settling (so they match the image) and draw every held particle once into it
            for (q in 0 until p.n) { p.vx[q] = 0f; p.vy[q] = 0f }
            batch.n = 0
            val symA = min(1f, 0.95f * (1f + flash * 0.5f))
            for (q in 0 until p.n) {
                if (p.x[q] < 0f) continue
                val sq = p.sh[q].toInt()
                if (sq >= 0) { addSymbol(batch, p.x[q], p.y[q], symHalf, p.r[q], p.g[q], p.b[q], symA, sq); continue }
                val argb = ((min(1f, HOLD_A) * 255f).toInt() shl 24) or
                    (p.r[q].toInt() shl 16) or (p.g[q].toInt() shl 8) or p.b[q].toInt()
                batch.add(p.x[q], p.y[q], holdHalf, argb)
            }
            val pic = android.graphics.Picture()
            batch.draw(pic.beginRecording(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1)))
            pic.endRecording()
            held[0] = pic
        }
        val cached = held[0]
        val useCache = cached != null && t < releaseAt
        // the release has started: every particle drawn one by one again (exact), the image dropped
        if (cached != null && !useCache) held[0] = null
        batch.n = 0
        var i = 0
        while (i < p.n) {
            val age = t - p.age[i]
            if (useCache && age <= 0f) { i++; continue }   // still, and in the cached image
            var m = 0f
            var ee = 0f
            if (age > 0f) {
                m = age / p.life[i]
                if (m >= 1f) { p.remove(i); continue }
                val e0 = min(1f, age / RAMP_S)
                ee = e0 * e0 * (3f - 2f * e0)
                if (toWave) {
                    // moving: along the wave and onto its path, the pull building up as they go; half the flow at once
                    val xN = p.x[i] / w * 2f - 1f
                    val ty = wave.y(xN, p.lane[i], rp, h)
                    // on the wave and moving with it: this strip of the wave is being built
                    if (ee > 0.4f && kotlin.math.abs(ty - p.y[i]) < 40f * dens) {
                        val bq = (p.x[i] / w * WAVE_BINS).toInt()
                        if (bq in 0 until WAVE_BINS) binN[bq] += 1f
                    }
                    val k = PULL * PULL * 4f * ee
                    p.vy[i] += ((ty - p.y[i]) * k - p.vy[i] * 2f * sqrt(k + 0.01f)) * dt
                    p.vx[i] += (flow * kotlin.math.max(0.5f, ee) - p.vx[i]) * 4f * dt
                } else {
                    // anywhere else: drift right and up, fading where they are
                    p.vy[i] += (-24f * dens - p.vy[i]) * 0.8f * dt
                    p.vx[i] += (flow * 0.25f - p.vx[i]) * 1.2f * dt
                }
                p.x[i] += (p.vx[i] + fsin(p.ph[i] + age * 2.4f) * 10f * dens * min(1f, age)) * dt
                p.y[i] += p.vy[i] * dt
            } else if (t >= pop) {
                // the break-up's expansion, settling into the hold
                p.x[i] += p.vx[i] * dt; p.y[i] += p.vy[i] * dt
                p.vx[i] *= settle; p.vy[i] *= settle
            }
            // the picture's colours (whitened by the flash) while holding; cooling to the strands' blue once moving
            val c = if (toWave) min(1f, m * 1.6f) * COOL else 0f
            var r = p.r[i] + (BLUE_R - p.r[i]) * c
            var g = p.g[i] + (BLUE_G - p.g[i]) * c
            var b = p.b[i] + (BLUE_B - p.b[i]) * c
            val wf = flash * 0.55f
            r += (255f - r) * wf; g += (255f - g) * wf; b += (255f - b) * wf
            // big enough to show the picture while holding, Home's sparkle size once moving
            val moveA = fade(m) * 0.9f * GLOW
            val sq = p.sh[i].toInt()
            if (sq >= 0) {
                // a symbol: holding bright (they don't overlap like the dots), shrinking into a sparkle as it sets off,
                // the sparkle taking its place
                if (p.x[i] < w + 30f) {
                    val symA = min(1f, vis * (0.95f * (1f + flash * 0.5f) + (moveA - 0.95f) * ee))
                    val ssHalf = symHalf + (sparkHalf * (1f - 0.35f * m) * 1.6f - symHalf) * ee
                    if (ee < 1f && symA > 0.01f) addSymbol(batch, p.x[i], p.y[i], ssHalf, r, g, b, symA * (1f - ee), sq)
                    val da = min(1f, vis * moveA) * ee
                    if (ee > 0f && da > 0.01f) batch.add(p.x[i], p.y[i], ssHalf / 1.6f, argbOf(da, r, g, b))
                }
                i++; continue
            }
            val a = min(1f, vis * (HOLD_A * (1f + flash * 0.8f) + (moveA - HOLD_A) * ee))
            val half = holdHalf + (sparkHalf * (1f - 0.35f * m) - holdHalf) * ee
            if (p.x[i] < w + 20f && a > 0.01f) {
                val argb = ((a * 255f).toInt().coerceIn(0, 255) shl 24) or
                    (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
                batch.add(p.x[i], p.y[i], half, argb)
            }
            i++
        }
        st[3] = p.n.toFloat()
        step.outT = t; step.outDt = dt; step.useCache = useCache; step.cached = if (useCache) cached else null
        step.alive = p.n
        }
        // the frame the worker built during the last one (built right here the first time)
        val waiting = step.pending
        if (waiting != null) { step.pending = null; runCatching { waiting.get() } }
        else if (!step.primed) { runStep(t, toWave, WaveState.rp, WaveState.dir); step.primed = true }
        if (toWave && CloseDissolve.waveReveal == null && t < FORM_S + HOLD_S + FRONT_S) CloseDissolve.waveReveal = reveal
        val pop = FORM_S
        // the beat before the impact: the frame pulls in 2.5%, accelerating, then breaks
        if (step.outT < pop) {
            val u = step.outT / pop
            val sc = 1f - 0.025f * u * u * u
            // growing over the bars is done a little before the break, eased at both ends
            val g = (u / 0.9f).coerceIn(0f, 1f)
            val zoom = if (fill) 1f + (w / fitW - 1f) * g * g * (3f - 2f * g) else 1f
            val dw = fitW * zoom * sc; val dh = fitH * zoom * sc
            drawImage(img, srcOffset = IntOffset.Zero, srcSize = IntSize(f.width, f.height),
                dstOffset = IntOffset((cx - dw / 2f).toInt(), (cy - dh / 2f).toInt()), dstSize = IntSize(dw.toInt(), dh.toInt()),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.High)
        }
        step.cached?.let { pic -> if (step.useCache) drawIntoCanvas { cv -> cv.nativeCanvas.drawPicture(pic) } }
        if (batch.n > 0) drawIntoCanvas { cv ->
            if (lowRes == null) batch.draw(cv.nativeCanvas)
            else lowRes.draw(cv.nativeCanvas, w, h) { c, lw, lh -> c.scale(lw / w, lh / h); batch.draw(c) }
        }
        // the wave, built strip by strip by the particles flowing along it (with a time floor so no strip stays dark
        // after the front has passed it); once all of it is up, the normal wave again
        val dt = step.outDt
        if (toWave && CloseDissolve.waveReveal != null) {
            val bk = kotlin.math.max(1f, st[2] * BUILD_K)
            var all = true
            for (q in 0 until WAVE_BINS) {
                built[q] = min(1f, built[q] + binN[q] * dt / bk); binN[q] = 0f
                val since = step.outT - (FORM_S + HOLD_S + FRONT_S * (q + 0.5f) / WAVE_BINS)
                val u = ((since - 0.8f) / 1.6f).coerceIn(0f, 1f)
                val bb = built[q]
                reveal[q] = kotlin.math.max(bb * bb * (3f - 2f * bb), u * u * (3f - 2f * u))
                if (reveal[q] < 0.999f) all = false
            }
            if (all) CloseDissolve.waveReveal = null
        }
        // the next one handed over, once this one is recorded (drawVertices copied the batch's arrays)
        val tNow = t; val rpNow = WaveState.rp; val dirNow = WaveState.dir
        step.pending = DISSOLVE_EXEC.submit { runStep(tNow, toWave, rpNow, dirNow) }
    }
}

internal fun argbOf(a: Float, r: Float, g: Float, b: Float): Int =
    ((a * 255f).toInt().coerceIn(0, 255) shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or
        (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)

/** A symbol: its glowing stroke in the particle's colour, and its thin core in that colour 60% of the way to white. */
private fun addSymbol(batch: SparkBatch, x: Float, y: Float, half: Float, r: Float, g: Float, b: Float, a: Float, shape: Int) {
    batch.add(x, y, half, argbOf(a, r, g, b), 1 + shape)
    batch.add(x, y, half, argbOf(a, (r + 382.5f) / 2.5f, (g + 382.5f) / 2.5f, (b + 382.5f) / 2.5f), 5 + shape)
}

/**
 * A TV closing the waiting screen (cancelled, or a cloud launch that failed): the window closes with no animation (a
 * window animation drops the Mi TV to 59.94 Hz), so the scene's last frame is handed to Home, which fades it out over
 * itself as the window's fade did elsewhere (350 ms, once Home is drawing).
 */
object SceneFade {
    var current by mutableStateOf<Bitmap?>(null)
    /** a phone held upright after a stream: black until Home has turned and draws on time, then its content rises out of it */
    @Volatile var rise = false
}

@Composable
internal fun SceneFadeOverlay() {
    val phone by androidx.compose.runtime.rememberUpdatedState(LocalPhone.current)
    val f = SceneFade.current ?: return
    val a = remember(f) { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(f) {
        if (SceneFade.rise) {
            try {
                kotlinx.coroutines.withTimeoutOrNull(700) { androidx.compose.runtime.snapshotFlow { phone?.wide == false }.first { it } }
                kotlinx.coroutines.withTimeoutOrNull(500) {
                    var last = withFrameNanos { it }; var calm = 0
                    while (calm < 4) { val now = withFrameNanos { it }; calm = if (now - last < 25_000_000L) calm + 1 else 0; last = now }
                }
                CloseDissolve.uiHidden = false
                a.animateTo(0f, androidx.compose.animation.core.tween(520, easing = androidx.compose.animation.core.LinearOutSlowInEasing))
            } finally {
                SceneFade.rise = false; CloseDissolve.uiHidden = false
                if (SceneFade.current === f) SceneFade.current = null
            }
            return@LaunchedEffect
        }
        // Home has just been brought back: its first frames are late (~0.1 s on the Mi TV), and the fade lost most of itself
        // to them. The frame holds, as it was on the screen, until two come on time (250 ms at most)
        kotlinx.coroutines.withTimeoutOrNull(250) {
            var last = androidx.compose.runtime.withFrameNanos { it }
            var calm = 0
            while (calm < 2) {
                val now = androidx.compose.runtime.withFrameNanos { it }
                calm = if (now - last < 25_000_000L) calm + 1 else 0
                last = now
            }
        }
        a.animateTo(0f, androidx.compose.animation.core.tween(350))
        if (SceneFade.current === f) SceneFade.current = null
    }
    val img = remember(f) { f.asImageBitmap() }
    Canvas(Modifier.fillMaxSize()) {
        drawImage(img, dstSize = IntSize(size.width.toInt(), size.height.toInt()), alpha = a.value,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.Low)
    }
}
