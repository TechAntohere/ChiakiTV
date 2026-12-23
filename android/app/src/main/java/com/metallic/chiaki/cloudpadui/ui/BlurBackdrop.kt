package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/**
 * Debug "See-through menus": the Trophies screens and the Cloud library draw a still, blurred picture of Home behind
 * them instead of the black page, and their cards let it through. One picture when the screen opens (PixelCopy at a
 * quarter of the size), blurred once on the CPU at about 320 px wide, then drawn scaled up: on the Mi TV that is the same
 * one full-screen pass the black page cost, nothing live (a live blur would be a few passes a frame, too heavy there).
 */
object BlurBackdrop {
    var image by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Debug "See-through, wave only": Home's background behind, its UI hidden ([HomeHud]) */
    val waveOnly: Boolean get() = DebugFlags.seeThroughWaveOnly

    /** Wave only, under a trophy screen: one picture of Home's background (its UI faded out), so Home can stop drawing.
     *  Live, Home kept drawing the wave and recording its hidden UI every frame on the same UI thread as the trophy
     *  list, and scrolling lagged (Tab S9: 22 % janky frames, 1500 slow UI-thread frames). */
    var waveImage by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Takes [waveImage] from [activity]'s window (half size, no blur), then [then] on the main thread. */
    fun captureWave(activity: Activity, then: () -> Unit) {
        val w = activity.window ?: return
        val v = w.decorView
        if (v.width <= 0 || v.height <= 0) return
        val bmp = runCatching { Bitmap.createBitmap((v.width / 2).coerceAtLeast(16), (v.height / 2).coerceAtLeast(9), Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        runCatching {
            android.view.PixelCopy.request(w, bmp, { r ->
                if (r == android.view.PixelCopy.SUCCESS) { waveImage = bmp.asImageBitmap(); then() }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
    }

    fun clearWave() { waveImage = null }
    /** a see-through look is on: clear (wave only) or blurred ([LiveBlur]) */
    val seeThrough: Boolean get() = waveOnly || LiveBlur.on || SystemBlur.active
    val active: Boolean get() = seeThrough

    /** Card fill: see-through (62 %) while a see-through look is active, solid otherwise. */
    val card: Color get() = if (active) Palette.Card.copy(alpha = 0.62f) else Palette.Card

    /** Takes the picture of [activity]'s window (Home) now; ready a frame or two later. */
    fun capture(activity: Activity) {
        if (!DebugFlags.seeThroughMenus || waveOnly) { image = null; return }
        val w = activity.window ?: return
        val v = w.decorView
        if (v.width <= 0 || v.height <= 0) return
        val small = runCatching { Bitmap.createBitmap((v.width / 4).coerceAtLeast(16), (v.height / 4).coerceAtLeast(9), Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        runCatching {
            android.view.PixelCopy.request(w, small, { r ->
                if (r != android.view.PixelCopy.SUCCESS) return@request
                Thread {
                    val blurred = blur(small)
                    v.post { image = blurred.asImageBitmap() }
                }.start()
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        }
    }

    /** Down to ~320 px wide, then three box-blur passes each way (close to a gaussian). */
    private fun blur(src: Bitmap): Bitmap {
        val tw = 320; val th = (src.height * tw / src.width.toFloat()).toInt().coerceAtLeast(1)
        val b = Bitmap.createScaledBitmap(src, tw, th, true)
        val px = IntArray(tw * th); b.getPixels(px, 0, tw, 0, 0, tw, th)
        val tmp = IntArray(px.size)
        repeat(3) { boxH(px, tmp, tw, th, 6); boxV(tmp, px, tw, th, 6) }
        val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, tw, 0, 0, tw, th)
        if (b !== src) b.recycle()
        return out
    }

    private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val d = 2 * r + 1
        for (y in 0 until h) {
            var rs = 0; var gs = 0; var bs = 0
            val row = y * w
            for (i in -r..r) { val c = src[row + i.coerceIn(0, w - 1)]; rs += c shr 16 and 255; gs += c shr 8 and 255; bs += c and 255 }
            for (x in 0 until w) {
                dst[row + x] = (255 shl 24) or ((rs / d) shl 16) or ((gs / d) shl 8) or (bs / d)
                val a = src[row + (x - r).coerceIn(0, w - 1)]; val b = src[row + (x + r + 1).coerceIn(0, w - 1)]
                rs += (b shr 16 and 255) - (a shr 16 and 255); gs += (b shr 8 and 255) - (a shr 8 and 255); bs += (b and 255) - (a and 255)
            }
        }
    }

    private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val d = 2 * r + 1
        for (x in 0 until w) {
            var rs = 0; var gs = 0; var bs = 0
            for (i in -r..r) { val c = src[i.coerceIn(0, h - 1) * w + x]; rs += c shr 16 and 255; gs += c shr 8 and 255; bs += c and 255 }
            for (y in 0 until h) {
                dst[y * w + x] = (255 shl 24) or ((rs / d) shl 16) or ((gs / d) shl 8) or (bs / d)
                val a = src[(y - r).coerceIn(0, h - 1) * w + x]; val b = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                rs += (b shr 16 and 255) - (a shr 16 and 255); gs += (b shr 8 and 255) - (a shr 8 and 255); bs += (b and 255) - (a and 255)
            }
        }
    }
}

/** The screen's background: the blurred Home picture under a 50 % dark wash when the switch is on, the black page otherwise. */
@Composable
internal fun BackdropFill(modifier: Modifier = Modifier) {
    // wave only: nothing painted but the wash, Home's live background (UI hidden) shows through
    if (BlurBackdrop.seeThrough) {
        // blurred: the stream's live blur / Home's still one; clear: the still wave (Home stops drawing), or Home live
        // (system blur: nothing painted, the window behind is blurred by Android itself)
        val still = if (SystemBlur.active) null else (if (LiveBlur.on) LiveBlur.image else null) ?: BlurBackdrop.waveImage
        Box(modifier.fillMaxSize()) {
            // the still wave once it's taken (Home stops drawing then); until then Home's live background shows through
            if (still != null) Image(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Low)
            Box(Modifier.fillMaxSize().background(Color(0x80080A10)))
            EdgeShades()
        }
        return
    }
    val img = if (DebugFlags.seeThroughMenus) BlurBackdrop.image else null
    Box(modifier.fillMaxSize().background(Palette.Page)) {
        if (img != null) {
            val a by animateFloatAsState(1f, tween(220), label = "backdrop")
            Image(img, null, Modifier.fillMaxSize().alpha(a), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Low)
            Box(Modifier.fillMaxSize().background(Color(0x80080A10)))
            EdgeShades()
        }
    }
}

/** Home's UI (top bar, rows, the shades behind them) faded out while a wave-only see-through screen is over it. */
object HomeHud {
    var hidden by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    fun hide() { hidden++ }
    fun show() { hidden = (hidden - 1).coerceAtLeast(0) }
}

/** The see-through screens' top and bottom shadows: the header and the list's end stay readable over the wave. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.EdgeShades() {
    Box(Modifier.align(androidx.compose.ui.Alignment.TopCenter).fillMaxWidth().height(150.dp)
        .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xB3060709), Color.Transparent))))
    Box(Modifier.align(androidx.compose.ui.Alignment.BottomCenter).fillMaxWidth().height(170.dp)
        .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3060709)))))
}

/**
 * Debug "See-through blur", made to run on the Mi TV: never a GPU blur pass. A tiny copy (about 1/10 of the screen,
 * <= 240 px wide) is blurred on the CPU off the UI thread and drawn stretched (the stretch smooths it further).
 * Over a stream it's live: the video copied ~15 times a second while a see-through menu is up ([acquire]). On Home it's
 * one still, taken as the menu opens ([captureOnce]): a live copy of Home's window would copy the menu itself, and
 * keeping Home drawing under a trophy list is what made it lag.
 */
object LiveBlur {
    val level: Int get() = DebugFlags.seeThroughBlur
    val on: Boolean get() = level > 0 && !SystemBlur.active
    var image by mutableStateOf<ImageBitmap?>(null)
        private set

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val worker by lazy { android.os.HandlerThread("LiveBlur").apply { start() }.let { android.os.Handler(it.looper) } }
    private var users = 0
    private var surface: android.view.SurfaceView? = null
    private var window: android.view.Window? = null
    private var copying = false
    private var small: Bitmap? = null

    private fun copySize(w: Int, h: Int): Pair<Int, Int> {
        val div = when (level) { 1 -> 4; 2 -> 5; else -> 6 }
        val cap = when (level) { 1 -> 480; 2 -> 400; else -> 320 }
        val tw = (w / div).coerceIn(32, cap)
        return tw to (h * tw / w.toFloat()).toInt().coerceAtLeast(18)
    }

    /** A stream's video, blurred live while held (the stream's side menu, a trophy screen over the stream). */
    fun acquire(view: android.view.SurfaceView) {
        if (!on) return
        users++; surface = view
        if (users == 1) main.post(tick)
    }

    /** Home under a trophy screen (a separate window): Home's own window, blurred live while held. */
    fun acquire(activity: Activity) {
        if (!on) return
        users++; window = activity.window; surface = null
        if (users == 1) main.post(tick)
    }

    fun release() {
        if (users == 0) return
        users--
        if (users == 0) { main.removeCallbacks(tick); surface = null; window = null; image = null }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (users == 0) return
            val v = surface; val win = window
            val dv = win?.decorView
            val sw = v?.width ?: dv?.width ?: 0; val sh = v?.height ?: dv?.height ?: 0
            if (!copying && sw > 0 && sh > 0 && (v == null || v.holder.surface.isValid)) {
                val (w, h) = copySize(sw, sh)
                val b = small?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { small = it }
                copying = true
                val done = android.view.PixelCopy.OnPixelCopyFinishedListener { r ->
                    if (r == android.view.PixelCopy.SUCCESS) { val out = blurred(b); main.post { if (users > 0) image = out.asImageBitmap(); copying = false } }
                    else copying = false
                }
                runCatching {
                    if (v != null) android.view.PixelCopy.request(v, b, done, worker)
                    else if (win != null) android.view.PixelCopy.request(win, b, done, worker)
                    else copying = false
                }.onFailure { copying = false }
            }
            main.postDelayed(this, 66)
        }
    }

    /** Home: one blurred still of [activity]'s window, now (call before the menu itself shows). */
    fun captureOnce(activity: Activity, then: () -> Unit = {}) {
        if (!on) return
        val w = activity.window ?: return
        val v = w.decorView
        if (v.width <= 0 || v.height <= 0) return
        val (cw, ch) = copySize(v.width, v.height)
        val b = runCatching { Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        runCatching {
            android.view.PixelCopy.request(w, b, { r ->
                if (r == android.view.PixelCopy.SUCCESS) worker.post { val out = blurred(b); main.post { image = out.asImageBitmap(); then() } }
            }, main)
        }
    }

    fun clear() { if (users == 0) image = null }

    /** Three box passes each way (close to a gaussian), the radius by strength. */
    private fun blurred(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(px.size)
        val r = when (level) { 1 -> 4; 2 -> 7; else -> 11 }
        repeat(3) { box(px, tmp, w, h, r, true); box(tmp, px, w, h, r, false) }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun box(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val d = 2 * r + 1
        val lines = if (horizontal) h else w; val len = if (horizontal) w else h
        for (l in 0 until lines) {
            fun at(i: Int) = if (horizontal) l * w + i.coerceIn(0, len - 1) else i.coerceIn(0, len - 1) * w + l
            var rs = 0; var gs = 0; var bs = 0
            for (i in -r..r) { val c = src[at(i)]; rs += c shr 16 and 255; gs += c shr 8 and 255; bs += c and 255 }
            for (i in 0 until len) {
                dst[if (horizontal) l * w + i else i * w + l] = (255 shl 24) or ((rs / d) shl 16) or ((gs / d) shl 8) or (bs / d)
                val a = src[at(i - r)]; val b = src[at(i + r + 1)]
                rs += (b shr 16 and 255) - (a shr 16 and 255); gs += (b shr 8 and 255) - (a shr 8 and 255); bs += (b and 255) - (a and 255)
            }
        }
    }
}

/**
 * Debug "Live blur (system)": Android 12's cross-window blur (SurfaceFlinger), full quality and live, also over a
 * stream's video. Only where the device has it on ([init]); elsewhere the CPU [LiveBlur] is used.
 */
object SystemBlur {
    private var supported: Boolean? = null

    fun init(ctx: android.content.Context) {
        if (supported != null) return
        supported = android.os.Build.VERSION.SDK_INT >= 31 && runCatching {
            ctx.getSystemService(android.view.WindowManager::class.java).isCrossWindowBlurEnabled
        }.getOrDefault(false)
        android.util.Log.i("SystemBlur", "cross-window blur supported: $supported")
    }

    val active: Boolean get() = DebugFlags.systemBlur && supported == true
    /** the strength picked in "See-through blur" (Medium when that's Off) */
    val radiusPx: Int get() = when (DebugFlags.seeThroughBlur) { 1 -> 40; 3 -> 140; else -> 80 }

    fun apply(window: android.view.Window?) {
        if (!active || android.os.Build.VERSION.SDK_INT < 31) return
        window?.setBackgroundBlurRadius(radiusPx)
    }
}
