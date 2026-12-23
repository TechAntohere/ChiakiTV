package com.metallic.chiaki.cloudpadui.ui

/*
 * The particle motion/sparkle model in ParticleField is ported from linkev/PlayStation-3-XMB
 * (ps3xmbwave/particles.js), used under the MIT License:
 *
 * MIT License
 *
 * Copyright (c) 2025 Mart
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val FLOW = 0.18f            // XMB flowSpeed
private const val DRIFT = 3f              // horizontal drift vs XMB (XMB barely drifts; user wants visible motion)
private const val OPACITY = 0.75f         // XMB particle opacity
private const val SIZE_K = 1.4f           // XMB point size (px) -> dp, a touch larger for TV viewing distance
private const val SPRITE = 32             // sparkle sprite resolution

private fun fract(x: Float) = x - floor(x)

/** XMB sparkle: white, alpha = (1 - d)^2 with d = r^2 (radial). Rendered once. */
private fun sparkleSprite(): ImageBitmap {
    val bmp = android.graphics.Bitmap.createBitmap(SPRITE, SPRITE, android.graphics.Bitmap.Config.ARGB_8888)
    for (y in 0 until SPRITE) for (x in 0 until SPRITE) {
        val cx = (x + 0.5f) / SPRITE * 2f - 1f
        val cy = (y + 0.5f) / SPRITE * 2f - 1f
        val d = cx * cx + cy * cy
        val a = if (d > 1f) 0f else (1f - d) * (1f - d)
        bmp.setPixel(x, y, android.graphics.Color.argb((a * 255f).toInt(), 255, 255, 255))
    }
    return bmp.asImageBitmap()
}

/**
 * PS3 XMB-style sparkle particles floating in a wave band. [flowX] (-1..1) is the horizontal drift
 * direction, [slant] tilts the band, [lift] (-1..1) raises/lowers it ("altitude"). All three are eased so
 * changes glide. Positions live in FloatArrays, the Canvas only re-draws (no recomposition), one cached
 * sprite drawn additively per particle.
 */
private const val RIB_SEG = 64            // ribbon samples across the screen
private const val RIB_LINES = 22          // light fibres making up the ribbon sheet
private const val RIB_CENTRE = 0.40f       // ribbon height (NDC, +up)
private const val RIB_SLANT = 0.063f       // ribbon lean across the screen, the first console's

@Composable
fun ParticleField(
    flowX: Float, slant: Float, lift: () -> Float = { 0f },
    modifier: Modifier = Modifier, count: Int = 420,
    ribbonColor: Color = Color.Unspecified,
    ribbonAlpha: Float = 1f,
    /** The wave as glowing strands (Home, New Gen Wave), faded on its own so it can cross-fade with the sheet. */
    strandAlpha: Float = 0f,
    /** Sparkle brightness (1 = Home's); the library's room has them a little stronger. */
    sparkleGain: Float = 1f
) {
    // ribbon drawing resources, reused every frame (no per-frame allocation)
    val ribbon = remember { RibbonBatch() }
    val strandWave = remember { StrandWave() }
    // the old drawing, for Debug "Preview: PS4 ribbon, old drawing"
    val oldRibPts = remember { FloatArray(RIB_SEG * 4) }
    val oldRibBody = remember { android.graphics.Path() }
    val oldRibLine = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
        }
    }
    val oldRibFill = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    val sx = remember { FloatArray(count) }
    val sy = remember { FloatArray(count) }
    val sz = remember { FloatArray(count) }
    val xph = remember { FloatArray(count) }          // integrated horizontal phase (so turning never jumps)
    remember {
        val r = java.util.Random(7)
        for (i in 0 until count) {
            sx[i] = r.nextFloat(); sy[i] = r.nextFloat()
            sz[i] = r.nextFloat().pow(8) + 0.1f       // XMB: mostly small, a few big
            xph[i] = sy[i] * 50f
        }
        true
    }
    val sprite = remember { sparkleSprite() }
    // One batched draw for all particles (was one transformed drawImage each: 420 draw commands per frame,
    // which the TV's RenderThread/GPU could not issue in a frame). Same quads, same sprite, same per-particle
    // alpha (vertex colour modulates the texture) and the same additive blend, so it looks identical.
    val pipe = remember(count) { WavePipe(count, sprite.asAndroidBitmap()) }
    val target = rememberUpdatedState(flowX to slant)
    // lift is read here, inside the frame loop (not in composition): tilt updates ~50x/s and must not recompose
    val liftNow = rememberUpdatedState(lift)
    // how much the particles ride the New Gen Wave (its strands' fade): along its path, at its pace, a bit brighter
    val followNow = rememberUpdatedState(strandAlpha)
    // [0]=flowX, [1]=slant, [2]=lift (all eased), [3]=XMB time, [4]=ribbon phase (integrated with direction),
    // [5]=strand time (seconds, integrated with direction)
    val st = remember { floatArrayOf(flowX, slant, 0f, 0f, 0f, 0f) }
    // off screen (Cloud tab, Remote Play): the dissolve stops aiming for the wave
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { WaveState.on = 0f } }
    val tick = remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        var last = 0L
        while (true) withFrameNanos { now ->
            traceTick("cp:particles")
            val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.05f)
            last = now
            val (fx, sl) = target.value
            val lt = liftNow.value()
            val k = 1f - exp(-dt * 1.4f)                 // ~0.7 s glide
            st[0] += (fx - st[0]) * k
            st[1] += (sl - st[1]) * k
            st[2] += (lt - st[2]) * (1f - exp(-dt * 2.5f))
            st[3] += dt * FLOW
            val dir = st[0]
            st[4] += dir * dt * 0.35f                   // ribbon flows with the particles; reversing glides
            st[5] += dir * dt
            // where the wave is, for the cloud close dissolve's sparkles to land on its strands
            WaveState.rp = st[4]; WaveState.dir = if (dir >= 0f) 1f else -1f; WaveState.on = followNow.value
                // behind the New Gen Wave the particles drift at the strands' glitter pace (faster than the XMB's)
            val drift = 1f + 1.6f * followNow.value
            for (i in 0 until count) {
                // XMB speed is (sx-0.5)/15 per time unit; keep its per-particle spread but one shared direction
                val v = (0.35f + 0.65f * abs(sx[i] - 0.5f) * 2f) / 15f
                xph[i] += dir * v * DRIFT * dt * FLOW * drift
            }
            tick.longValue = now
        }
    }

    Canvas(modifier.fillMaxSize()) {
        tick.longValue                                    // draw-only invalidation
        val w = size.width; val h = size.height
        val t = st[3]
        val ratio = (w / h).coerceIn(1f, 2f) * 0.375f      // XMB band amplitude ratio
        val centre = 0.40f + st[2] * 0.35f                 // band centre (NDC, +up): ~30% from top, +- tilt
        val slantK = st[1] * 0.35f
        val px = 1.dp.toPx()
        val half = SPRITE / 2f
        // closing a cloud stream: the dissolve's particles build the wave, so it shows only where they've flowed (a
        // layer masked strip by strip, only while that runs)
        val reveal = CloseDissolve.waveReveal

        // ---- status-coloured ribbon of light (XMB wave): a twisting sheet of fibres; where it turns
        // edge-on the fibres converge and add up into a bright fold ----
        // the strand wave (its glitter joins the sparkles, Settings > Home > Strand glitter) is built in [pipe], below
        fun ribbonDraw() {
        if (ribbonColor != Color.Unspecified && ribbonAlpha > 0.01f) {
            val rp = st[4]
            fun ribY(xN: Float, s: Float): Float {
                // locked in its default place: controller tilt and the console's slant only move the particles
                val yN = ReleaseCard.centre() + RIB_SLANT * xN +
                    0.085f * sin(xN * 2.1f + rp * 1.9f) +
                    0.035f * sin(xN * 4.3f - rp * 1.2f + 1.1f) +
                    (s * 2f - 1f) * ReleaseCard.bend(kotlin.math.cos(xN * 1.5f + rp * 0.8f + 0.4f)) +
                    0.010f * sin(xN * 8.5f + rp * 2.6f + s * 5f)
                return (1f - (yN + 1f) * 0.5f) * h
            }
            // Triangles only (as SparkleBatch), never an animated Path / AA lines: each frame's new shape got its own entry in
            // the GPU cache, which filled over minutes: the page got slower the longer it stayed open.
            if (com.metallic.chiaki.cloudpadui.data.DebugFlags.ribbonOldDrawing) drawIntoCanvas { cv ->
                val nc = cv.nativeCanvas
                oldRibBody.rewind()
                for (i in 0..RIB_SEG) {
                    val xN = i.toFloat() / RIB_SEG * 2f - 1f
                    val x = (xN + 1f) * 0.5f * w
                    if (i == 0) oldRibBody.moveTo(x, ribY(xN, 0f)) else oldRibBody.lineTo(x, ribY(xN, 0f))
                }
                for (i in RIB_SEG downTo 0) {
                    val xN = i.toFloat() / RIB_SEG * 2f - 1f
                    oldRibBody.lineTo((xN + 1f) * 0.5f * w, ribY(xN, 1f))
                }
                oldRibBody.close()
                oldRibFill.color = ribbonColor.copy(alpha = 0.13f * ribbonAlpha).toArgb()
                nc.drawPath(oldRibBody, oldRibFill)
                oldRibLine.strokeWidth = 1.1f * px
                val oldFibre = lerp(ribbonColor, Color.White, 0.55f)
                for (k in 0 until RIB_LINES) {
                    val s = k / (RIB_LINES - 1f)
                    var j = 0
                    var prevX = 0f; var prevY = ribY(-1f, s)
                    for (i in 1..RIB_SEG) {
                        val xN = i.toFloat() / RIB_SEG * 2f - 1f
                        val x = (xN + 1f) * 0.5f * w; val y = ribY(xN, s)
                        oldRibPts[j++] = prevX; oldRibPts[j++] = prevY; oldRibPts[j++] = x; oldRibPts[j++] = y
                        prevX = x; prevY = y
                    }
                    val a = 0.045f + 0.04f * (1f - abs(s * 2f - 1f))
                    oldRibLine.color = oldFibre.copy(alpha = a * ribbonAlpha).toArgb()
                    nc.drawLines(oldRibPts, oldRibLine)
                }
            } else {
            ribbon.begin()
            // translucent body between the outer fibres
            val bodyColor = ribbonColor.copy(alpha = 0.13f * ribbonAlpha).toArgb()
            for (i in 0..RIB_SEG) {
                val xN = i.toFloat() / RIB_SEG * 2f - 1f
                val x = (xN + 1f) * 0.5f * w
                ribbon.bodyColumn(x, ribY(xN, 0f), ribY(xN, 1f), bodyColor)
            }
            // light fibres
            val halfWidth = 0.55f * px
            val fibre = lerp(ribbonColor, Color.White, 0.55f)
            val step = w / RIB_SEG
            for (k in 0 until RIB_LINES) {
                val s = k / (RIB_LINES - 1f)
                val a = 0.045f + 0.04f * (1f - abs(s * 2f - 1f))
                val color = fibre.copy(alpha = a * ribbonAlpha).toArgb()
                var prevY = ribY(-1f, s)
                for (i in 0..RIB_SEG) {
                    val xN = i.toFloat() / RIB_SEG * 2f - 1f
                    val y = ribY(xN, s)
                    val nextY = if (i < RIB_SEG) ribY((i + 1f) / RIB_SEG * 2f - 1f, s) else y
                    ribbon.fibrePoint((xN + 1f) * 0.5f * w, y, nextY - prevY, if (i in 1 until RIB_SEG) 2f * step else step, halfWidth, color)
                    prevY = y
                }
            }
            drawIntoCanvas { cv -> ribbon.draw(cv.nativeCanvas) }
            }
        }
        }
        // Settings > Home > Floating particles: off fades them out behind the New Gen Wave only (with the strands),
        // so Remote Play's background keeps its own
        val sparkleK = (if (com.metallic.chiaki.cloudpadui.data.HomeLayout.particles) 1f else 1f - strandAlpha) * sparkleGain
        // the frame built during the last one (built right here the first time), then the next one handed over
        val strandsOn = ribbonColor != Color.Unspecified && strandAlpha > 0.01f
        fun load(b: WavePipe.Buf) {
            b.w = w; b.h = h; b.px = px; b.rp = st[4]; b.st5 = st[5]; b.t = t
            b.amb = if (strandsOn) ribbonColor.toArgb() else 0; b.strandAlpha = strandAlpha; b.strandsOn = strandsOn
            b.glitterOn = com.metallic.chiaki.cloudpadui.data.HomeLayout.glitter
            b.sparkleK = sparkleK; b.ratio = ratio; b.centre = centre; b.slantK = slantK
            System.arraycopy(xph, 0, b.xph, 0, count)
        }
        fun build(b: WavePipe.Buf) {
            b.sparks.begin()
            if (b.strandsOn) strandWave.compute(b.strands, b.w, b.h, b.px, b.rp, b.st5, b.amb, b.strandAlpha, b.sparks, b.glitterOn)
            else { b.strands.vn = 0; b.strands.minY = Float.MAX_VALUE; b.strands.maxY = -Float.MAX_VALUE }
            if (b.sparkleK > 0.01f) fillSparkles(b.sparks, count, sx, sy, sz, b.xph, b.t, b.ratio, b.centre, b.slantK,
                b.strandAlpha, b.rp, b.sparkleK, b.px, b.w, b.h)
        }
        val waiting = pipe.pending
        if (waiting != null) {
            pipe.pending = null
            val ok = runCatching { waiting.get() }.isSuccess
            if (ok) pipe.front = 1 - pipe.front else { load(pipe.bufs[pipe.front]); build(pipe.bufs[pipe.front]) }
        } else if (!pipe.primed) { load(pipe.bufs[pipe.front]); build(pipe.bufs[pipe.front]); pipe.primed = true }
        val shown = pipe.bufs[pipe.front]
        // the mask's layer only as tall as what it holds (the strands and sparkles' band; nothing is drawn outside it, so
        // the same picture): full screen it was a second full-screen pass and copy for the TV's GPU every frame. The
        // ribbon sheet, when it's up, still gets the whole screen
        if (reveal != null) {
            val lo = kotlin.math.min(shown.strands.minY, shown.sparks.minY) - 2f
            val hi = kotlin.math.max(shown.strands.maxY, shown.sparks.maxY) + 2f
            val full = (ribbonColor != Color.Unspecified && ribbonAlpha > 0.01f) || hi <= lo
            drawContext.canvas.saveLayer(
                if (full) androidx.compose.ui.geometry.Rect(0f, 0f, w, h)
                else androidx.compose.ui.geometry.Rect(0f, lo.coerceIn(0f, h), w, hi.coerceIn(0f, h).coerceAtLeast(lo.coerceIn(0f, h) + 1f)),
                androidx.compose.ui.graphics.Paint())
        }
        // (the strands were drawn first, the ribbon over them, the sparkles last: the same order)
        drawIntoCanvas { cv -> shown.strands.draw(cv.nativeCanvas) }
        ribbonDraw()
        drawIntoCanvas { cv -> shown.sparks.draw(cv.nativeCanvas) }
        val next = pipe.bufs[1 - pipe.front]
        load(next)
        pipe.pending = WAVE_EXEC.submit { build(next) }
        if (reveal != null) {
            val stops = Array(reveal.size) { q -> (q + 0.5f) / reveal.size to Color.Black.copy(alpha = reveal[q].coerceIn(0f, 1f)) }
            drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(*stops), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
            drawContext.canvas.restore()
        }
    }
}

/** The floating sparkles of one frame into [batch] (the loop that ran in ParticleField's draw, unchanged). */
private fun fillSparkles(batch: SparkleBatch, count: Int, sx: FloatArray, sy: FloatArray, sz: FloatArray, xp: FloatArray,
                         t: Float, ratio: Float, centre: Float, slantK: Float, strandAlpha: Float, rp4: Float,
                         sparkleK: Float, px: Float, w: Float, h: Float) {
        if (sparkleK > 0.01f) for (i in 0 until count) {
        val a0 = sx[i]; val b0 = sy[i]
        val xN = fract(xp[i]) * 2f - 1f
        val osc = sin(t * (b0 + 1.5f) / 4f + a0 * 100f) / ((6f - a0 * 4f * b0) / ratio)
        // on the New Gen Wave: gathered around the wave's own centre line (the strands' path, same phase), spread a
        // little wider than the bundle, instead of the XMB band
        val follow = strandAlpha
        val yN = if (follow < 0.01f) osc + slantK * xN + centre else {
            val rp = rp4
            val waveC = ReleaseCard.centre() + RIB_SLANT * xN + 0.085f * sin(xN * 2.1f + rp * 1.9f) + 0.035f * sin(xN * 4.3f - rp * 1.2f + 1.1f)
            val xmb = osc + slantK * xN + centre
            xmb + (waveC + osc * 0.8f - xmb) * follow
        }
        val m = osc * 0.5f + 0.5f
        val opVar = (sin(t * (a0 + 0.5f) * 12f + b0 * 10f) * (1f - m) +
            sin(t * (b0 + 1.5f) * 6f + a0 * 4f) * m) * a0 + b0
        val alpha = (opVar * opVar * (1f - fract(a0 + t * 0.00285f)) * OPACITY * sparkleK * (1f + 0.35f * strandAlpha)).coerceIn(0f, 1f)
        if (alpha < 0.01f) continue
        val dia = (sz[i] * 1.5f + 2.6f) * SIZE_K * px
        val x = (xN + 1f) * 0.5f * w
        val y = (1f - (yN + 1f) * 0.5f) * h
        batch.add(x, y, dia * 0.5f, alpha)
    }
}

/**
 * Up/down tilt in -1..1 (about +-35 degrees). Reads the game controller's own motion sensor when one is
 * exposed (DualSense via hid-playstation, Android 12+); otherwise the device accelerometer, so the effect
 * can be tested by tilting the tablet. The first reading is the neutral pose.
 */
@Composable
fun rememberControllerTilt(): State<Float> {
    val ctx = LocalContext.current
    val tilt = remember { mutableFloatStateOf(0f) }
    DisposableEffect(Unit) {
        var bound: Pair<SensorManager, SensorEventListener>? = null
        var base: FloatArray? = null
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
                val n = sqrt(x * x + y * y + z * z); if (n < 1e-3f) return
                val g = floatArrayOf(x / n, y / n, z / n)
                val b = base ?: g.copyOf().also { base = it }
                // held flat (gravity on z, e.g. a controller) pitch shows on y; held upright (tablet) on z
                val axis = if (abs(b[2]) >= abs(b[0]) && abs(b[2]) >= abs(b[1])) 1 else 2
                val raw = ((g[axis] - b[axis]) / 0.57f).coerceIn(-1f, 1f)
                tilt.floatValue += (raw - tilt.floatValue) * 0.15f
            }
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        fun bind() {
            bound?.let { (sm, l) -> sm.unregisterListener(l) }
            bound = null; base = null
            if (Build.VERSION.SDK_INT >= 31) {
                for (id in InputDevice.getDeviceIds()) {
                    val d = InputDevice.getDevice(id) ?: continue
                    if (!com.metallic.chiaki.cloudpadui.data.Gamepads.isController(d)) continue
                    val sm = d.sensorManager
                    val s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: continue
                    sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_GAME)
                    bound = sm to listener
                    return
                }
            }
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_GAME)
            bound = sm to listener
        }
        bind()
        val im = ctx.getSystemService(Context.INPUT_SERVICE) as? InputManager
        val devs = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = bind()
            override fun onInputDeviceRemoved(id: Int) = bind()
            override fun onInputDeviceChanged(id: Int) {}
        }
        im?.registerInputDeviceListener(devs, Handler(Looper.getMainLooper()))
        onDispose {
            im?.unregisterInputDeviceListener(devs)
            bound?.let { (sm, l) -> sm.unregisterListener(l) }
        }
    }
    return tilt
}

/** The ribbon as plain triangles: the translucent body (a strip between its two edges) and the fibres, each a strip four
 *  points wide: solid across the line's width, fading to nothing over one pixel each side, as anti-aliasing does. Fibres
 *  add (ADD -> bright folds). */
private class RibbonBatch {
    private val bodyVerts = FloatArray((RIB_SEG + 1) * 4)
    private val bodyColors = IntArray((RIB_SEG + 1) * 2)
    private val bodyIndices = ShortArray(RIB_SEG * 6).also { ix ->
        for (i in 0 until RIB_SEG) {
            val v = i * 2; val o = i * 6
            ix[o] = v.toShort(); ix[o + 1] = (v + 1).toShort(); ix[o + 2] = (v + 2).toShort()
            ix[o + 3] = (v + 1).toShort(); ix[o + 4] = (v + 3).toShort(); ix[o + 5] = (v + 2).toShort()
        }
    }
    private val fibreVerts = FloatArray(RIB_LINES * (RIB_SEG + 1) * 4 * 2)
    private val fibreColors = IntArray(RIB_LINES * (RIB_SEG + 1) * 4)
    private val fibreIndices = ShortArray(RIB_LINES * RIB_SEG * 18).also { ix ->
        var o = 0
        for (k in 0 until RIB_LINES) for (i in 0 until RIB_SEG) for (band in 0..2) {
            val a = k * (RIB_SEG + 1) * 4 + i * 4 + band
            val b = a + 1; val c = a + 4; val d = a + 5
            ix[o++] = a.toShort(); ix[o++] = b.toShort(); ix[o++] = c.toShort()
            ix[o++] = b.toShort(); ix[o++] = d.toShort(); ix[o++] = c.toShort()
        }
    }
    // vertex colours are used as they are; white so nothing modulates them on any Android version
    private val bodyPaint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE }
    private val fibrePaint = android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }
    private var bodyN = 0
    private var fibreN = 0

    fun begin() { bodyN = 0; fibreN = 0 }

    fun bodyColumn(x: Float, top: Float, bottom: Float, color: Int) {
        val v = bodyN * 2
        bodyVerts[v] = x; bodyVerts[v + 1] = top
        bodyVerts[v + 2] = x; bodyVerts[v + 3] = bottom
        bodyColors[bodyN] = color; bodyColors[bodyN + 1] = color
        bodyN += 2
    }

    /** One cross-section at [x],[y]; [dy] over [dx] is the fibre's direction here, so it keeps its width on steep folds. */
    fun fibrePoint(x: Float, y: Float, dy: Float, dx: Float, halfWidth: Float, color: Int) {
        val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
        val ux = -dy / len; val uy = dx / len
        val inner = (halfWidth - 0.5f).coerceAtLeast(0f); val outer = halfWidth + 0.5f
        val v = fibreN * 2
        fibreVerts[v] = x - ux * outer; fibreVerts[v + 1] = y - uy * outer
        fibreVerts[v + 2] = x - ux * inner; fibreVerts[v + 3] = y - uy * inner
        fibreVerts[v + 4] = x + ux * inner; fibreVerts[v + 5] = y + uy * inner
        fibreVerts[v + 6] = x + ux * outer; fibreVerts[v + 7] = y + uy * outer
        val edge = color and 0x00FFFFFF
        fibreColors[fibreN] = edge; fibreColors[fibreN + 1] = color
        fibreColors[fibreN + 2] = color; fibreColors[fibreN + 3] = edge
        fibreN += 4
    }

    fun draw(canvas: android.graphics.Canvas) {
        canvas.drawVertices(android.graphics.Canvas.VertexMode.TRIANGLES, bodyN * 2, bodyVerts, 0, null, 0, bodyColors, 0,
            bodyIndices, 0, bodyIndices.size, bodyPaint)
        canvas.drawVertices(android.graphics.Canvas.VertexMode.TRIANGLES, fibreN * 2, fibreVerts, 0, null, 0, fibreColors, 0,
            fibreIndices, 0, fibreIndices.size, fibrePaint)
    }
}

/** Textured quads for the sparkles, drawn with one Canvas.drawVertices call. Vertex colours (white at the
 *  particle's alpha) modulate the sprite, exactly like drawImage(alpha = a); the paint adds (PLUS). */
private class SparkleBatch(capacity: Int, sprite: android.graphics.Bitmap) {
    private val verts = FloatArray(capacity * 8)
    private val texs = FloatArray(capacity * 8)
    private val colors = IntArray(capacity * 4)
    private val indices = ShortArray(capacity * 6).also { ix ->
        for (q in 0 until capacity) {
            val v = (q * 4).toShort(); val o = q * 6
            ix[o] = v; ix[o + 1] = (v + 1).toShort(); ix[o + 2] = (v + 2).toShort()
            ix[o + 3] = v; ix[o + 4] = (v + 2).toShort(); ix[o + 5] = (v + 3).toShort()
        }
    }
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
        shader = android.graphics.BitmapShader(sprite, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }
    private val tw = sprite.width.toFloat()
    private val th = sprite.height.toFloat()
    private var n = 0
    /** how far up and down this batch draws (pixels) */
    var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE

    fun begin() { n = 0; minY = Float.MAX_VALUE; maxY = -Float.MAX_VALUE }

    /** Sprite centred at [x],[y] with half-size [r] (pixels) at [alpha]. */
    fun add(x: Float, y: Float, r: Float, alpha: Float) {
        if (y - r < minY) minY = y - r
        if (y + r > maxY) maxY = y + r
        val v = n * 8
        verts[v] = x - r; verts[v + 1] = y - r
        verts[v + 2] = x + r; verts[v + 3] = y - r
        verts[v + 4] = x + r; verts[v + 5] = y + r
        verts[v + 6] = x - r; verts[v + 7] = y + r
        texs[v] = 0f; texs[v + 1] = 0f
        texs[v + 2] = tw; texs[v + 3] = 0f
        texs[v + 4] = tw; texs[v + 5] = th
        texs[v + 6] = 0f; texs[v + 7] = th
        val c = ((alpha * 255f + 0.5f).toInt().coerceIn(0, 255) shl 24) or 0x00FFFFFF
        val ci = n * 4
        colors[ci] = c; colors[ci + 1] = c; colors[ci + 2] = c; colors[ci + 3] = c
        n++
    }

    fun draw(canvas: android.graphics.Canvas) {
        if (n == 0) return
        canvas.drawVertices(
            android.graphics.Canvas.VertexMode.TRIANGLES, n * 8, verts, 0, texs, 0, colors, 0,
            indices, 0, n * 6, paint
        )
    }
}

private const val STR_N = 26              // strands in the wave
// 64 (was 96): ~30 px apart at 1080p, while the strands' tightest bends span ~700 px, so the curves look the same; a
// third less shape data rebuilt and handed to the GPU every frame (the TV's slow frames were 'slow issue draw commands')
private const val STR_SEG = 64            // samples across the screen per strand
private const val GLITTER_N = 140         // glitter riding the strands
/** a light pulse's front, rising over this much of the screen width (~3.5 strand points) so it glides between them */
private const val PULSE_RISE = 3.5f / STR_SEG

/**
 * The Home wave as glowing strands (fibre-optic look, the "Strand Wave" preview): the same path as the ribbon (its
 * twist, its folds, its lean), filled with separate fibres instead of a sheet. Each fibre wanders across its
 * neighbours, the bundle pinches and swells as it travels, light pulses run along the fibres and glitter rides them;
 * it runs edge to edge like the ribbon. The glow is a wide feathered line under each fibre (no blur: too costly
 * on the TV). Drawn as triangles in one call per frame like the ribbon (an animated Path filled the GPU cache).
 */
/** One frame of the strands: 3 layers per strand (glow, body, white hairline), each STR_SEG + 1 cross-sections of 4
 *  vertices; drawn in one call. */
private class StrandBuf {
    val verts = FloatArray(STR_N * 3 * (STR_SEG + 1) * 8)
    val colors = IntArray(STR_N * 3 * (STR_SEG + 1) * 4)
    var vn = 0        // vertices written
    var ln = 0        // lines written
    /** how far up and down it draws (pixels) */
    var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    fun draw(canvas: android.graphics.Canvas) {
        if (vn == 0) return
        canvas.drawVertices(android.graphics.Canvas.VertexMode.TRIANGLES, vn * 2, verts, 0, null, 0, colors, 0,
            STRAND_INDICES, 0, ln * STR_SEG * 18, STRAND_PAINT)
    }
}

private val STRAND_INDICES: ShortArray by lazy {
    val lines = STR_N * 3
    ShortArray(lines * STR_SEG * 18).also { ix ->
        var o = 0
        for (k in 0 until lines) for (i in 0 until STR_SEG) for (band in 0..2) {
            val a = k * (STR_SEG + 1) * 4 + i * 4 + band
            val b = a + 1; val c = a + 4; val d = a + 5
            ix[o++] = a.toShort(); ix[o++] = b.toShort(); ix[o++] = c.toShort()
            ix[o++] = b.toShort(); ix[o++] = d.toShort(); ix[o++] = c.toShort()
        }
    }
}
/** drawn with on the UI thread only */
private val STRAND_PAINT: android.graphics.Paint by lazy {
    android.graphics.Paint().apply {
        color = android.graphics.Color.WHITE
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }
}

/** Builds the wave's next frame (strands, their glitter and the floating sparkles) off the UI thread, one at a time */
private val WAVE_EXEC: java.util.concurrent.ExecutorService by lazy {
    java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cp-wave").apply { isDaemon = true } }
}

/**
 * The wave's shape built a frame ahead on [WAVE_EXEC]: each frame draws the one built during the last frame and starts
 * the next, so the UI thread only hands the vertices to the GPU (building them took it ~8-10 ms a frame on the Mi TV,
 * ~70% of a core while Home just sat there, which starved everything else on it). The same drawing, 16 ms later.
 */
private class WavePipe(private val count: Int, private val sprite: android.graphics.Bitmap) {
    inner class Buf {
        val strands = StrandBuf()
        val sparks = SparkleBatch(count + GLITTER_N, sprite)
        val xph = FloatArray(count)
        // this frame's inputs, set on the UI thread before it's handed over
        var w = 0f; var h = 0f; var px = 0f; var rp = 0f; var st5 = 0f; var t = 0f
        var amb = 0; var strandAlpha = 0f; var strandsOn = false; var glitterOn = false
        var sparkleK = 0f; var ratio = 0f; var centre = 0f; var slantK = 0f
    }
    val bufs = arrayOf(Buf(), Buf())
    var front = 0
    var pending: java.util.concurrent.Future<*>? = null
    var primed = false
}

private class StrandWave {
    // fibre kinds: thick pale white, royal blue, electric blue, thin faint (colour, width range dp, strength)
    private val kindCol = intArrayOf(0xE4EAFF, 0x2850F5, 0x5091FF, 0x82AFFF)
    /** the kinds' colours as drawn: the blues, or on their way to [WaveTint.target] */
    private val liveCol = kindCol.copyOf()
    private val kindW = floatArrayOf(1.6f, 2.4f, 1.4f, 2.2f, 1.0f, 1.8f, 0.5f, 0.9f)
    private val kindA = floatArrayOf(0.85f, 0.9f, 0.85f, 0.55f)
    private val kindP = floatArrayOf(0.22f, 0.28f, 0.28f, 0.22f)

    private val lane = FloatArray(STR_N); private val kind = IntArray(STR_N); private val wid = FloatArray(STR_N)
    private val amp = FloatArray(STR_N); private val f1 = FloatArray(STR_N); private val f2 = FloatArray(STR_N)
    private val sp = FloatArray(STR_N); private val ph = FloatArray(STR_N); private val ph2 = FloatArray(STR_N)
    private val pAt = FloatArray(STR_N); private val pLen = FloatArray(STR_N); private val pV = FloatArray(STR_N)
    private val gS = IntArray(GLITTER_N); private val gX = FloatArray(GLITTER_N); private val gV = FloatArray(GLITTER_N)
    private val gSize = FloatArray(GLITTER_N); private val gTw = FloatArray(GLITTER_N); private val gJit = FloatArray(GLITTER_N)

    /** where [compute] writes this frame's shape */
    private var out = StrandBuf()
    private val ys = FloatArray(STR_SEG + 1)
    private val xs = FloatArray(STR_SEG + 1)
    // per frame, per point across the screen: the parts of the path ([ribY], [laneAt]) the same for every strand
    private val baseY = FloatArray(STR_SEG + 1)
    private val bendK = FloatArray(STR_SEG + 1)
    private val pinchK = FloatArray(STR_SEG + 1)
    /** the release end card's colour at each point across the screen */
    private val cardCol = IntArray(STR_SEG + 1)

    init {
        val r = java.util.Random(11)
        for (j in 0 until STR_N) {
            var p = r.nextFloat(); var k = 0
            while (k < 3 && p > kindP[k]) { p -= kindP[k]; k++ }
            kind[j] = k
            lane[j] = (j + 0.5f) / STR_N + (r.nextFloat() - 0.5f) * 0.6f / STR_N
            wid[j] = kindW[k * 2] + r.nextFloat() * (kindW[k * 2 + 1] - kindW[k * 2])
            amp[j] = 0.25f + r.nextFloat() * 0.75f
            f1[j] = 1.1f + r.nextFloat() * 1.8f; f2[j] = 2.6f + r.nextFloat() * 2.4f
            sp[j] = 0.35f + r.nextFloat() * 0.5f
            ph[j] = r.nextFloat() * 6.2832f; ph2[j] = r.nextFloat() * 6.2832f
            pAt[j] = r.nextFloat() * 3f; pLen[j] = 0.18f + r.nextFloat() * 0.22f; pV[j] = 0.22f + r.nextFloat() * 0.16f
        }
        for (i in 0 until GLITTER_N) {
            gS[i] = r.nextInt(STR_N); gX[i] = r.nextFloat() * 2.6f; gV[i] = 0.05f + r.nextFloat() * 0.08f
            // one size range: the bigger glitter (2-3.4, every 6th or so) read as blobs on the strands. The tier roll
            // is still drawn so the rest of the random layout stays where it was
            r.nextFloat(); gSize[i] = 0.9f + r.nextFloat() * 1.2f
            gTw[i] = r.nextFloat() * 6.2832f; gJit[i] = (r.nextFloat() - 0.5f) * 10f
        }
    }

    /** The ribbon's path (ParticleField's ribY) at [xN] for lane [s], in pixels. */
    private fun ribY(xN: Float, s: Float, rp: Float, h: Float): Float {
        val yN = ReleaseCard.centre() + RIB_SLANT * xN +
            0.085f * sin(xN * 2.1f + rp * 1.9f) +
            0.035f * sin(xN * 4.3f - rp * 1.2f + 1.1f) +
            (s * 2f - 1f) * ReleaseCard.bend(kotlin.math.cos(xN * 1.5f + rp * 0.8f + 0.4f)) +
            0.010f * sin(xN * 8.5f + rp * 2.6f + s * 5f)
        return (1f - (yN + 1f) * 0.5f) * h
    }

    /** Strand [j]'s lane at [xN]: wandering across its neighbours, the bundle pinching and swelling as it flows. */
    private fun laneAt(j: Int, xN: Float, t: Float): Float {
        val pinch = 1f - ReleaseCard.pinch() * (0.5f + 0.5f * sin(1.7f * xN - 0.55f * t + 0.9f))
        val wob = 0.9f * 0.16f * amp[j] * (sin(f1[j] * xN - sp[j] * t + ph[j]) + 0.45f * sin(f2[j] * xN - sp[j] * 1.6f * t + ph2[j]))
        return 0.5f + ((lane[j] - 0.5f) + wob) * ReleaseCard.spread() * pinch
    }

    /** The strands run edge to edge like the ribbon (the preview faded them at the sides; not wanted). */
    @Suppress("UNUSED_PARAMETER")
    private fun edgeFade(fx: Float): Float = 1f

    private fun argb(a: Float, rgb: Int): Int = ((a * 255f + 0.5f).toInt().coerceIn(0, 255) shl 24) or (rgb and 0xFFFFFF)

    /** one easing step from [a] toward [b]: at least one level per channel, so it always arrives (a plain mix truncates
     *  and stalls up to ~14 levels short) */
    private fun approachRgb(a: Int, b: Int, k: Float): Int {
        fun ch(s: Int): Int {
            val x = (a shr s) and 255; val y = (b shr s) and 255; val d = y - x
            if (d == 0) return x
            val step = (d * k).toInt().let { if (it == 0) (if (d > 0) 1 else -1) else it }
            return (x + step).coerceIn(0, 255)
        }
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun mixRgb(a: Int, b: Int, k: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) + ((((b shr s) and 255) - ((a shr s) and 255)) * k)).toInt().coerceIn(0, 255)
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** One layer of strand [j]: cross-sections solid to [inner] px from its centre, fading out by [outer]. */
    private inline fun layer(inner: Float, outer: Float, colorAt: (Int) -> Int) {
        val o = out; val verts = o.verts; val colors = o.colors; var vn = o.vn
        var lo = o.minY; var hi = o.maxY
        for (i in 0..STR_SEG) {
            val x = xs[i]; val y = ys[i]
            val i0 = if (i > 0) i - 1 else i; val i1 = if (i < STR_SEG) i + 1 else i
            val dx = xs[i1] - xs[i0]; val dy = ys[i1] - ys[i0]
            val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
            val ux = -dy / len; val uy = dx / len
            val v = vn * 2
            verts[v] = x - ux * outer; verts[v + 1] = y - uy * outer
            verts[v + 2] = x - ux * inner; verts[v + 3] = y - uy * inner
            verts[v + 4] = x + ux * inner; verts[v + 5] = y + uy * inner
            verts[v + 6] = x + ux * outer; verts[v + 7] = y + uy * outer
            val reach = abs(uy) * outer
            if (y - reach < lo) lo = y - reach
            if (y + reach > hi) hi = y + reach
            val c = colorAt(i); val edge = c and 0x00FFFFFF
            colors[vn] = edge; colors[vn + 1] = c; colors[vn + 2] = c; colors[vn + 3] = edge
            vn += 4
        }
        o.vn = vn; o.ln++; o.minY = lo; o.maxY = hi
    }

    /**
     * Draws the strands for ribbon phase [rp] and strand time [t] (seconds, signed with the flow direction), tinted
     * by the status colour [amb] (ARGB), at [alpha]. Glitter goes into [glitter] (the sparkle batch, drawn after).
     */
    fun compute(buf: StrandBuf, w: Float, h: Float, px: Float, rp: Float, t: Float, amb: Int, alpha: Float, glitter: SparkleBatch, glitterOn: Boolean = true) {
        out = buf; buf.vn = 0; buf.ln = 0; buf.minY = Float.MAX_VALUE; buf.maxY = -Float.MAX_VALUE
        val tint = mixRgb(amb and 0xFFFFFF, 0xFFFFFF, 0.25f)
        // Debug "Preview: wave tinted by game art": the three blue kinds glide toward the art's colours (the white kind
        // and the hairlines stay white), and back to the blues when it's gone
        val target = WaveTint.target
        for (k in 1..3) {
            val to = target?.getOrNull(k - 1) ?: kindCol[k]
            if (liveCol[k] != to) liveCol[k] = approachRgb(liveCol[k], to, 0.07f)
        }
        // the release end card's wave (Home's own numbers while it's down): read once a frame
        val rk = ReleaseCard.k; val centre = ReleaseCard.centre(); val pinchD = ReleaseCard.pinch(); val spreadK = ReleaseCard.spread()
        // ribY / laneAt, with what doesn't depend on the strand worked out once per frame instead of once per strand (the
        // same values: 3 sines a point instead of 7, on the UI thread every frame)
        for (i in 0..STR_SEG) {
            val xN = i.toFloat() / STR_SEG * 2f - 1f
            xs[i] = (xN + 1f) * 0.5f * w
            baseY[i] = centre + RIB_SLANT * xN +
                0.085f * sin(xN * 2.1f + rp * 1.9f) +
                0.035f * sin(xN * 4.3f - rp * 1.2f + 1.1f)
            bendK[i] = ReleaseCard.bend(kotlin.math.cos(xN * 1.5f + rp * 0.8f + 0.4f))
            pinchK[i] = 1f - pinchD * (0.5f + 0.5f * sin(1.7f * xN - 0.55f * t + 0.9f))
            // the release end card: each point's colour across the screen (neon green to blue)
            if (rk > 0f) cardCol[i] = ReleaseCard.tintAt(i.toFloat() / STR_SEG)
        }
        for (j in 0 until STR_N) {
            val am = 0.9f * 0.16f * amp[j]; val lj = lane[j] - 0.5f
            val a1 = f1[j]; val b1 = -sp[j] * t + ph[j]; val a2 = f2[j]; val b2 = -sp[j] * 1.6f * t + ph2[j]
            for (i in 0..STR_SEG) {
                val xN = i.toFloat() / STR_SEG * 2f - 1f
                val wob = am * (sin(a1 * xN + b1) + 0.45f * sin(a2 * xN + b2))
                val s = 0.5f + (lj + wob) * spreadK * pinchK[i]
                val yN = baseY[i] + (s * 2f - 1f) * bendK[i] + 0.010f * sin(xN * 8.5f + rp * 2.6f + s * 5f)
                ys[i] = (1f - (yN + 1f) * 0.5f) * h
            }
            val k = kind[j]
            val col = mixRgb(liveCol[k], tint, 0.35f)
            val a = kindA[k] * 0.85f * alpha
            val ww = wid[j] * px
            // a light pulse travelling along the fibre with the flow (screen widths, wraps every 3)
            val head = (((pAt[j] + t * pV[j]) % 3f) + 3f) % 3f - 0.35f
            val plen = pLen[j]
            // its front rises over ~3.5 of the strand's 64 points instead of at once: a hard front can only sit on a
            // point, so it jumped from point to point (~40 px every ~50 ms: it looked like 20 fps). Soft, it glides
            fun pulse(i: Int): Float {
                val d = head - i.toFloat() / STR_SEG
                return when {
                    d < -PULSE_RISE || d > plen -> 0f
                    d < 0f -> { val u = (d + PULSE_RISE) / PULSE_RISE; 0.7f * u * u * (3f - 2f * u) }
                    else -> 0.7f * (1f - d / plen)
                }
            }
            // glow: wide and feathered from the centre (the preview's glow at 0.5)
            // on the release end card each point takes the card's colour there (85%), the white hairlines some of it
            fun colAt(i: Int): Int = if (rk > 0f) mixRgb(col, cardCol[i], 0.85f * rk) else col
            layer(0f, ww * 4.5f) { i -> argb(0.16f * a * edgeFade(i.toFloat() / STR_SEG), colAt(i)) }
            // body: the fibre, brighter where a pulse passes
            layer(ww * 0.5f, ww + 0.5f * px) { i ->
                val e = edgeFade(i.toFloat() / STR_SEG); val p = pulse(i) * alpha
                val aa = (0.8f * a + p) * e
                argb(aa.coerceAtMost(1f), mixRgb(colAt(i), 0xFFFFFF, if (aa > 0f) (p * e / aa).coerceIn(0f, 1f) else 0f))
            }
            // white hairline down the middle of the thick fibres
            if (wid[j] > 1.3f) layer((ww * 0.15f - 0.5f * px).coerceAtLeast(0f), ww * 0.15f + 0.5f * px) { i ->
                argb(0.45f * a * edgeFade(i.toFloat() / STR_SEG), if (rk > 0f) mixRgb(0xFAFCFF, cardCol[i], 0.5f * rk) else 0xFAFCFF)
            }
        }
        // glitter riding the strands, twinkling
        if (glitterOn) for (i in 0 until GLITTER_N) {
            val j = gS[i]
            val xN = (((gX[i] + t * gV[i]) % 2.6f) + 2.6f) % 2.6f - 1.3f
            if (xN < -1f || xN > 1f) continue
            val fx = (xN + 1f) * 0.5f
            val tw = 0.4f + 0.6f * abs(sin(t * 2.1f + gTw[i]))
            val ga = tw * 0.85f * alpha * edgeFade(fx)
            if (ga < 0.02f) continue
            glitter.add(fx * w, ribY(xN, laneAt(j, xN, t), rp, h) + gJit[i] * px, gSize[i] * 1.6f * px, ga)
        }
    }
}

/**
 * Debug "Preview: wave tinted by game art": the New Gen Wave's three blue strand kinds (deep, mid, light) as the
 * focused game's colours, RGB; null = the blues. Set by Home, read by the strands each frame (they glide to it).
 */
object WaveTint {
    @Volatile var target: IntArray? = null

    /**
     * Three strand colours from a small copy of the art: its most vibrant hue (by saturation x brightness, in 12 hue
     * bins) as the deep and mid strands, the next distinct hue (if it has a fair share) as the light ones. Each at the
     * blues' own saturation / brightness steps, softened for greyish art, so the wave keeps its look.
     */
    fun paletteOf(bmp: android.graphics.Bitmap): IntArray? {
        val w = bmp.width; val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val score = FloatArray(12); val sumS = FloatArray(12); val sumH = FloatArray(24)
        val hsv = FloatArray(3)
        for (c in px) {
            android.graphics.Color.colorToHSV(c, hsv)
            val s = hsv[1]; val v = hsv[2]
            if (v < 0.12f) continue
            val wgt = s * v
            val b = ((hsv[0] / 30f).toInt()).coerceIn(0, 11)
            score[b] += wgt; sumS[b] += s * wgt
            // the bin's mean hue, as a vector (hues wrap)
            val a = Math.toRadians(hsv[0].toDouble())
            sumH[b * 2] += (kotlin.math.cos(a) * wgt).toFloat(); sumH[b * 2 + 1] += (kotlin.math.sin(a) * wgt).toFloat()
        }
        val top = score.indices.maxByOrNull { score[it] } ?: return null
        if (score[top] <= 0.01f * px.size) return null   // no colour to speak of (black / white / grey art)
        // the next hue at least two bins away, if it has 35% of the top's weight
        val second = score.indices.filter { d -> val dd = kotlin.math.abs(d - top); minOf(dd, 12 - dd) >= 2 }
            .maxByOrNull { score[it] }?.takeIf { score[it] >= 0.35f * score[top] }
        fun hueOf(b: Int): Float {
            val deg = Math.toDegrees(kotlin.math.atan2(sumH[b * 2 + 1], sumH[b * 2]).toDouble()).toFloat()
            return (deg + 360f) % 360f
        }
        fun satOf(b: Int) = (sumS[b] / score[b]).coerceIn(0f, 1f)
        fun shade(b: Int, s: Float, v: Float): Int {
            // greyish art: a softer colour, never the blues' full saturation
            val k = (satOf(b) / 0.6f).coerceIn(0.3f, 1f)
            return android.graphics.Color.HSVToColor(floatArrayOf(hueOf(b), s * k, v)) and 0xFFFFFF
        }
        return intArrayOf(shade(top, 0.84f, 0.96f), shade(top, 0.69f, 1f), shade(second ?: top, 0.49f, 1f))
    }
}
