package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.stream.DualSenseAddresses
import com.metallic.chiaki.stream.DualSenseBtStreamFeedback
import com.metallic.chiaki.stream.DualSenseFeedbackFanOut
import com.metallic.chiaki.stream.HomeLightbar
import com.pylux.stream.R
import kotlinx.coroutines.delay

/** The lights on controller [address] right now: 0xRRGGBB as it looks (0 = off), how bright (0..1), and its five player lights. */
private class PadLights(val rgb: Int, val bright: Float, val leds: Int) {
    companion object {
        fun of(address: String?, player: Int): PadLights {
            val stream = DualSenseFeedbackFanOut.active?.takeIf { it.running }?.lightsOf(address)
            val sent = stream ?: address?.let { HomeLightbar.given(it) } ?: 0
            val leds = if (stream != null) stream ushr 24 and 0x1F else DualSenseBtStreamFeedback.playerLedMaskFor(player)
            val r = sent shr 16 and 0xFF; val g = sent shr 8 and 0xFF; val b = sent and 0xFF
            val top = maxOf(r, g, b)
            if (top == 0) return PadLights(0, 0f, leds)
            // the bar has no brightness of its own: a dim colour is a small one. Drawn as the colour, less of it
            val full = (r * 255 / top shl 16) or (g * 255 / top shl 8) or (b * 255 / top)
            val look = if (stream == null && sent and HomeLightbar.RAINBOW == 0) homeLightbarLook(full) else full
            return PadLights(look, .35f + .65f * top / 255f, leds)
        }
    }
}

/** A DualSense from the front in its own colour, its light bar and player lights as they are on the pad this moment. */
@Composable
internal fun PadFront(p: ControllerUi, modifier: Modifier) {
    val ctx = LocalContext.current
    val address = remember(p.deviceId) { DualSenseAddresses.ofId(ctx, p.deviceId) }
    val player = p.player.coerceIn(1, 4)
    var lights by remember { mutableStateOf(PadLights.of(address, player), neverEqualPolicy()) }
    LaunchedEffect(address, player) {
        while (true) {
            val now = PadLights.of(address, player)
            if (now.rgb != lights.rgb || now.bright != lights.bright || now.leds != lights.leds) lights = now
            delay(40)
        }
    }
    // going off it fades out in its colour
    val lit = remember { intArrayOf(0) }
    if (lights.bright > 0f) lit[0] = lights.rgb
    val glow = animateColorAsState(Color(0xFF000000.toInt() or lit[0]).copy(alpha = lights.bright), tween(90), label = "padLight")
    val front = painterResource(padFrontOf(p.colorName))
    val light = painterResource(R.drawable.pad_front_light)
    val halo = painterResource(R.drawable.pad_front_glow)
    val core = painterResource(R.drawable.pad_front_core)
    val ledMid = ImageBitmap.imageResource(R.drawable.pad_led_mid)
    val ledIn = ImageBitmap.imageResource(R.drawable.pad_led_in)
    val ledOut = ImageBitmap.imageResource(R.drawable.pad_led_out)
    Canvas(modifier) {
        with(front) { draw(size) }
        val c = glow.value
        if (c.alpha > 0f) {
            val tint = ColorFilter.tint(c.copy(alpha = 1f))
            with(halo) { draw(size, .3f * c.alpha, tint) }
            with(light) { draw(size, c.alpha, tint) }
            with(core) { draw(size, .4f * c.alpha) }   // paler along its middle
        }
        // the player lights that are on; the others can't be seen on the pad either. They sit in the strip under the
        // touchpad, the outer two at its corners (the drawing is 1250 wide, their pictures show 400..850 by 180..256 of it)
        val k = size.width / 625f
        for (i in 0 until 5) if (lights.leds shr i and 1 == 1) {
            val led = when (i) { 2 -> ledMid; 1, 3 -> ledIn; else -> ledOut }
            withTransform({ translate(200f * k, 90f * k); scale(if (i < 2) -k else k, k, Offset.Zero); if (i < 2) translate(-led.width.toFloat(), 0f) }) {
                drawImage(led, blendMode = BlendMode.Screen)   // light adds up the same whichever comes first
            }
        }
    }
}
