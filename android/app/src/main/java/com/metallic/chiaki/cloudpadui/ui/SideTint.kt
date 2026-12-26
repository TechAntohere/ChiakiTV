package com.metallic.chiaki.cloudpadui.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The stream menu on a phone, slightly in the colour of the game being played: one plain colour from its art, mixed into the
 * panel and into its cards (Debug "Stream menu: game colour" and "... on the cards"). A game without a clear colour, or
 * without art, leaves the menu as it is.
 */
internal object SideTint {
    private const val PANEL = .11f
    private const val CARDS = .13f
    private var color by mutableStateOf<Color?>(null)
    private var k by mutableFloatStateOf(0f)
    private val known = HashMap<String, Color?>()

    fun panel(base: Color): Color = color?.takeIf { DebugFlags.streamMenuTint }?.let { lerp(base, it, PANEL * k * soft(it)) } ?: base
    fun card(base: Color): Color = color?.takeIf { DebugFlags.streamCardTint }?.let { lerp(base, it, CARDS * k * soft(it)) } ?: base

    /** Less of a bright colour: the same share of yellow colours the menu far more than blue does. */
    private fun soft(c: Color): Float = 1f - .45f * (.299f * c.red + .587f * c.green + .114f * c.blue)

    /** The menu of the game with this [art] is up (null: no game, no colour). */
    @Composable
    fun Follow(art: String?) {
        val ctx = LocalContext.current
        LaunchedEffect(art) {
            if (art == null) { color = null; return@LaunchedEffect }
            val had = art in known
            if (!had) { val c = runCatching { load(ctx, art) }; if (c.isSuccess) known[art] = c.getOrNull() }
            color = known[art]
            if (had) k = 1f else animate(0f, 1f, animationSpec = tween(320)) { v, _ -> k = v }
        }
        DisposableEffect(Unit) { onDispose { color = null } }
    }

    private suspend fun load(ctx: Context, art: String): Color? {
        val r = ctx.imageLoader.execute(ImageRequest.Builder(ctx).data(art).size(W, H).allowHardware(false).memoryCacheKey("side-tint:$art").build())
        val d = (r as? SuccessResult)?.drawable ?: error("no picture")
        return withContext(Dispatchers.Default) {
            val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, W, H); d.draw(Canvas(b))
            val px = IntArray(W * H); b.getPixels(px, 0, W, 0, 0, W, H)
            colorOf(px)
        }
    }

    /** The colour the picture has most of, by hue: vivid pixels count for more, greys and near black hardly. */
    private fun colorOf(px: IntArray): Color? {
        val weight = FloatArray(HUES); val hsv = FloatArray(3)
        for (p in px) { android.graphics.Color.colorToHSV(p, hsv); weight[(hsv[0] / 360f * HUES).toInt() % HUES] += hsv[1] * hsv[2] }
        // with its neighbours, so a colour that falls between two of them isn't split in half
        val best = (0 until HUES).maxByOrNull { weight[it] + .5f * (weight[(it + 1) % HUES] + weight[(it + HUES - 1) % HUES]) } ?: return null
        if (weight.sum() / px.size < .06f) return null
        var x = 0.0; var y = 0.0; var s = 0f; var w = 0f
        for (p in px) {
            android.graphics.Color.colorToHSV(p, hsv)
            val off = Math.floorMod((hsv[0] / 360f * HUES).toInt() % HUES - best, HUES)
            if (off != 0 && off != 1 && off != HUES - 1) continue
            val g = hsv[1] * hsv[2]; val a = Math.toRadians(hsv[0].toDouble())
            x += Math.cos(a) * g; y += Math.sin(a) * g; s += hsv[1] * g; w += g
        }
        if (w <= 0f) return null
        val hue = ((Math.toDegrees(Math.atan2(y, x)) + 360) % 360).toFloat()
        // the same strength for every game: only the hue, and how vivid it is, come from the art
        return Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, (s / w).coerceIn(.35f, .85f), .92f)))
    }

    private const val W = 48
    private const val H = 27
    private const val HUES = 18
}
