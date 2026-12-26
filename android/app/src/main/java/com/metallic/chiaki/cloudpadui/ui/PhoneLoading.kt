package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The app opening on a phone, until Home is in ([AppOpen.contentReady]): the blue light, dark green at the bottom, and the logo in
 *  the middle. It fades away over the game's art coming up. */
@Composable
internal fun PhoneLoading(wide: Boolean) {
    val k = animateFloatAsState(if (AppOpen.contentReady) 0f else 1f, tween(360, easing = PhoneEase), label = "loading")
    val on by remember { derivedStateOf { k.value > 0f } }
    if (!on) return
    var up by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { up = true }
    val logo = animateFloatAsState(if (up) 1f else 0f, tween(260, easing = PhoneEase), label = "logo")
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = k.value }, contentAlignment = Alignment.Center) {
        PhoneLight()
        Spacer(Modifier.fillMaxSize().drawBehind {
            // an oval glow from under the bottom edge
            val rx = size.width * if (wide) .9f else 1.2f; val ry = size.height * if (wide) .74f else .52f
            val c = Offset(size.width / 2, size.height * if (wide) 1.12f else 1.08f)
            scale(1f, ry / rx, c) {
                drawRect(Brush.radialGradient(0f to Color(0xEE164B25), .42f to Color(0x990F381C), 1f to Color(0x000C2C16), center = c, radius = rx),
                    topLeft = Offset(0f, c.y - rx), size = Size(size.width, rx))
            }
        })
        PadLogo(115.dp, Modifier.graphicsLayer { alpha = logo.value })
    }
}

/** Chiaki TV's logo: the controller's outline with the two bars, white. */
@Composable
internal fun PadLogo(width: Dp, modifier: Modifier = Modifier) {
    val pad = remember { PathParser().parsePathString(PAD).toPath() }
    Spacer(modifier.size(width, width * (269f / 387f)).drawWithCache {
        val s = size.width / 387f
        onDrawBehind {
            scale(s, s, Offset.Zero) {
                // the outline lies inside the shape: a line twice as wide, clipped to it (taking the outside off with a
                // blend mode only touched the shape itself: on the phone the outer half of the line stayed, cut to a square)
                clipPath(pad) { drawPath(pad, Color.White, style = Stroke(44f)) }
                for (x in floatArrayOf(143.828f, 214.13f)) drawRoundRect(Color.White, Offset(x, 60.2115f), Size(27.6983f, 74f), CornerRadius(2f))
            }
        }
    })
}

private const val PAD = "M383.511 164.986C374.496 100.073 357.366 62.2078 349.252 44.1766C343.843 33.3578 326.713 0 285.241 0C269.013 0 254.588 9.01563 240.163 18.9328C240.163 18.9328 215.821 17.1297 193.282 17.1297C170.743 17.1297 145.499 18.9328 145.499 18.9328C131.074 9.91719 116.649 0 100.421 0C59.8505 0 41.8192 33.3578 36.4099 44.1766C28.2958 62.2078 10.2646 100.975 2.15049 164.986C-0.554195 188.427 -5.06201 242.52 20.1817 259.65C28.2958 265.059 67.063 269.567 70.6693 267.764C80.5864 262.355 90.5036 217.277 104.929 193.836C108.535 188.427 110.338 184.82 115.747 181.214C121.157 177.608 130.172 178.509 145.499 178.509H241.065C256.391 178.509 265.407 177.608 270.816 181.214C276.225 184.82 278.029 187.525 281.635 193.836C296.06 217.277 305.977 262.355 315.894 267.764C319.501 269.567 358.268 265.059 366.382 259.65C390.724 242.52 387.118 188.427 383.511 164.986Z"
