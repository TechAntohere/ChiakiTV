package com.metallic.chiaki.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.exp

/**
 * Ambient light for screens that aren't 16:9: the bars around the picture glow with the colours at the picture's edge
 * next to them (top bar from the top edge, left bar from the left edge...), like YouTube's ambient mode but quicker.
 *
 * It never touches the video: about 15 times a second it copies the video surface into a 32 x 18 bitmap (PixelCopy,
 * off the main thread), so it adds no latency and works on the GL path and the direct (HDR) path alike. Colours follow
 * a big change (a cut, an explosion) in about 0.1 s and ease small ones over about 0.4 s, so the bars don't flicker.
 * With no bars (exactly 16:9, zoom) it draws nothing and only checks the layout now and then.
 */
class AmbientGlowView(context: Context) : View(context) {
    /** The view the picture is laid out in (the aspect-ratio frame): everything outside it is a bar. */
    var videoArea: ViewGroup? = null
    var glowEnabled = false
        set(value) { field = value; restart() }
    /** 0..1: how bright the bars get at the picture's edge. */
    var strength = 0.5f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    // a touch more colour than the averaged edge (which comes out greyish), not so much it looks harsh
    private val SATURATION = 1.15f
    private val sw = 32
    private val sh = 18
    // top and bottom: one colour per column, left and right: one per row
    private val count = sw * 2 + sh * 2
    private val target = FloatArray(count * 3)
    private val current = FloatArray(count * 3)
    private var hasTarget = false
    private val pixels = IntArray(sw * sh)
    private val bitmap = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
    private val thread = HandlerThread("AmbientGlow").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    @Volatile private var copying = false
    private var lastFrameNs = 0L
    private val paint = Paint()
    private val shade = Paint()
    private val rowColors = IntArray(sw)
    private val colColors = IntArray(sh)

    private val sampleTask = object : Runnable {
        override fun run() {
            if (!running) return
            val bars = bars()
            val surface = videoSurface()
            if (bars == null || surface == null || !surface.holder.surface.isValid) {
                if (visibility != INVISIBLE) visibility = INVISIBLE
                main.postDelayed(this, 500)
                return
            }
            if (visibility != VISIBLE) visibility = VISIBLE
            if (!copying) {
                copying = true
                val ok = runCatching {
                    PixelCopy.request(surface, bitmap, { result ->
                        if (result == PixelCopy.SUCCESS) readEdges()
                        copying = false
                    }, worker)
                }.isSuccess
                if (!ok) copying = false
            }
            main.postDelayed(this, 66)
        }
    }

    private fun videoSurface(): SurfaceView? {
        val area = videoArea ?: return null
        for (i in 0 until area.childCount) {
            val child = area.getChildAt(i)
            if (child is SurfaceView && child.visibility == VISIBLE && child.width > 0) return child
        }
        return null
    }

    /** The picture's rectangle in this view, or null when there are no bars worth lighting. */
    private fun bars(): IntArray? {
        val area = videoArea ?: return null
        if (width == 0 || height == 0 || area.width == 0) return null
        val l = area.left; val t = area.top; val r = area.right; val b = area.bottom
        val minBar = (4 * resources.displayMetrics.density).toInt()
        val any = t >= minBar || height - b >= minBar || l >= minBar || width - r >= minBar
        return if (any) intArrayOf(l, t, r, b) else null
    }

    /** Worker thread: the edge rows and columns of the copy, two pixels deep. */
    private fun readEdges() {
        bitmap.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        var k = 0
        fun put(a: Int, b: Int) {
            val r = (Color.red(a) + Color.red(b)) / 2f
            val g = (Color.green(a) + Color.green(b)) / 2f
            val bl = (Color.blue(a) + Color.blue(b)) / 2f
            // a little more colour than the edge has: an averaged edge comes out greyish, and the glow should read as light
            val l = 0.299f * r + 0.587f * g + 0.114f * bl
            target[k++] = (l + (r - l) * SATURATION).coerceIn(0f, 255f)
            target[k++] = (l + (g - l) * SATURATION).coerceIn(0f, 255f)
            target[k++] = (l + (bl - l) * SATURATION).coerceIn(0f, 255f)
        }
        for (x in 0 until sw) put(pixels[x], pixels[sw + x])                                   // top
        for (x in 0 until sw) put(pixels[(sh - 1) * sw + x], pixels[(sh - 2) * sw + x])        // bottom
        for (y in 0 until sh) put(pixels[y * sw], pixels[y * sw + 1])                          // left
        for (y in 0 until sh) put(pixels[y * sw + sw - 1], pixels[y * sw + sw - 2])            // right
        main.post {
            if (!hasTarget) { System.arraycopy(target, 0, current, 0, current.size); hasTarget = true }
            postInvalidateOnAnimation()
        }
    }

    private fun restart() {
        main.removeCallbacks(sampleTask)
        running = glowEnabled && windowVisibility == VISIBLE && isAttachedToWindow
        if (running) main.post(sampleTask) else { visibility = INVISIBLE; hasTarget = false }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        restart()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restart()
    }

    override fun onDetachedFromWindow() {
        running = false
        main.removeCallbacks(sampleTask)
        thread.quitSafely()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (!hasTarget || !running) return
        val r = bars() ?: return
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 0.1f)
        lastFrameNs = now
        var moving = false
        for (i in 0 until count) {
            val o = i * 3
            val d = maxOf(abs(target[o] - current[o]), abs(target[o + 1] - current[o + 1]), abs(target[o + 2] - current[o + 2])) / 255f
            // a big jump catches up fast, a small drift eases in
            val tau = 0.4f - (minOf(d, 0.3f) / 0.3f) * 0.33f
            val a = 1f - exp(-dt / tau)
            for (c in 0..2) current[o + c] += (target[o + c] - current[o + c]) * a
            if (d > 0.004f) moving = true
        }
        val (l, t, rr, b) = r.toList()
        val w = width.toFloat(); val h = height.toFloat()
        // one side's colours ([start], [len] of them) softened into each other (weights 1..5..1 over 9 samples), so a
        // sharp change along the picture's edge becomes a wide, smooth blend in the glow instead of a visible step
        fun colour(start: Int, len: Int, i: Int): Int {
            var r0 = 0f; var g0 = 0f; var b0 = 0f; var wsum = 0f
            for (d in -4..4) {
                val j = (i + d).coerceIn(0, len - 1)
                val wt = (5 - abs(d)).toFloat()
                val o = (start + j) * 3
                r0 += current[o] * wt; g0 += current[o + 1] * wt; b0 += current[o + 2] * wt; wsum += wt
            }
            return Color.rgb((r0 / wsum).toInt(), (g0 / wsum).toInt(), (b0 / wsum).toInt())
        }
        // the bars' shade: soft diffuse light. At the picture's edge the glow is at its level (not a full-strength rim,
        // not a dark band) and falls off along a smooth curve to the screen's edge: brightness = strength * (0.3 + 0.6 *
        // (1 - x)^2), x = 0 at the picture, 1 at the screen edge. Five stops trace the curve
        val stops = floatArrayOf(0f, 0.15f, 0.35f, 0.6f, 1f)
        val shades = IntArray(stops.size) { i ->
            val x = stops[i]
            val b = strength * (0.3f + 0.6f * (1f - x) * (1f - x))
            Color.argb(((1f - b) * 255).toInt().coerceIn(0, 255), 0, 0, 0)
        }
        // from the picture's edge (x0, y0) out to the screen's (x1, y1)
        @Suppress("UNUSED_PARAMETER")
        fun shadeShader(x0: Float, y0: Float, x1: Float, y1: Float, depth: Float) =
            LinearGradient(x0, y0, x1, y1, shades, stops, Shader.TileMode.CLAMP)
        if (t > 0) {
            for (x in 0 until sw) rowColors[x] = colour(0, sw, x)
            paint.shader = LinearGradient(l.toFloat(), 0f, rr.toFloat(), 0f, rowColors, null, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, t.toFloat(), paint)
            shade.shader = shadeShader(0f, t.toFloat(), 0f, 0f, t.toFloat())
            canvas.drawRect(0f, 0f, w, t.toFloat(), shade)
        }
        if (b < height) {
            for (x in 0 until sw) rowColors[x] = colour(sw, sw, x)
            paint.shader = LinearGradient(l.toFloat(), 0f, rr.toFloat(), 0f, rowColors, null, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, b.toFloat(), w, h, paint)
            shade.shader = shadeShader(0f, b.toFloat(), 0f, h, h - b)
            canvas.drawRect(0f, b.toFloat(), w, h, shade)
        }
        if (l > 0) {
            for (y in 0 until sh) colColors[y] = colour(sw * 2, sh, y)
            paint.shader = LinearGradient(0f, t.toFloat(), 0f, b.toFloat(), colColors, null, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, t.toFloat(), l.toFloat(), b.toFloat(), paint)
            shade.shader = shadeShader(l.toFloat(), 0f, 0f, 0f, l.toFloat())
            canvas.drawRect(0f, t.toFloat(), l.toFloat(), b.toFloat(), shade)
        }
        if (rr < width) {
            for (y in 0 until sh) colColors[y] = colour(sw * 2 + sh, sh, y)
            paint.shader = LinearGradient(0f, t.toFloat(), 0f, b.toFloat(), colColors, null, Shader.TileMode.CLAMP)
            canvas.drawRect(rr.toFloat(), t.toFloat(), w, b.toFloat(), paint)
            shade.shader = shadeShader(rr.toFloat(), 0f, w, 0f, w - rr)
            canvas.drawRect(rr.toFloat(), t.toFloat(), w, b.toFloat(), shade)
        }
        if (moving) postInvalidateOnAnimation() else lastFrameNs = 0L
    }
}
