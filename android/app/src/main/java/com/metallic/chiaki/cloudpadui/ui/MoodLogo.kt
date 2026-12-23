package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/** The little controller face's expressions. */
internal enum class Mood { Neutral, Hmm, Happy }

// the logo's outline (387 x 269), drawn as a 44-wide stroke kept inside itself, as in the source SVG
private const val BODY = "M383.511 164.986C374.496 100.073 357.366 62.2078 349.252 44.1766C343.843 33.3578 326.713 0 285.241 0" +
    "C269.013 0 254.588 9.01563 240.163 18.9328C240.163 18.9328 215.821 17.1297 193.282 17.1297C170.743 17.1297 145.499 18.9328 145.499 18.9328" +
    "C131.074 9.91719 116.649 0 100.421 0C59.8505 0 41.8192 33.3578 36.4099 44.1766C28.2958 62.2078 10.2646 100.975 2.15049 164.986" +
    "C-0.554195 188.427 -5.06201 242.52 20.1817 259.65C28.2958 265.059 67.063 269.567 70.6693 267.764C80.5864 262.355 90.5036 217.277 104.929 193.836" +
    "C108.535 188.427 110.338 184.82 115.747 181.214C121.157 177.608 130.172 178.509 145.499 178.509H241.065C256.391 178.509 265.407 177.608 270.816 181.214" +
    "C276.225 184.82 278.029 187.525 281.635 193.836C296.06 217.277 305.977 262.355 315.894 267.764C319.501 269.567 358.268 265.059 366.382 259.65" +
    "C390.724 242.52 387.118 188.427 383.511 164.986Z"

// the eyes as quads (outer top, inner top, inner bottom, outer bottom), in the logo's units
private val L_OPEN = listOf(Offset(143.8f, 60.2f), Offset(171.5f, 60.2f), Offset(171.5f, 134.2f), Offset(143.8f, 134.2f))
private val R_OPEN = listOf(Offset(241.8f, 60.2f), Offset(214.1f, 60.2f), Offset(214.1f, 134.2f), Offset(241.8f, 134.2f))
// hmmm: the left a little squinted (~80%), the right to about half; both flat
private val L_HMM = listOf(Offset(143.8f, 68f), Offset(171.5f, 68f), Offset(171.5f, 127f), Offset(143.8f, 127f))
private val R_HMM = listOf(Offset(241.8f, 79f), Offset(214.1f, 79f), Offset(214.1f, 116f), Offset(241.8f, 116f))
// happy: the eyes squash shut into this line while ^ ^ (thin, sharp, a little wider apart) take their place
private const val SHUT_Y = 124f

/**
 * The small controller face (the logo with two rectangle eyes), in [color] (the message text's grey by default).
 * [mood] eases between the faces: [Mood.Hmm] squints, [Mood.Happy] swaps the eyes for ^ ^. Keep it 387:269.
 */
@Composable
internal fun MoodLogo(mood: Mood, modifier: Modifier, color: Color = Palette.Text2) {
    val hm by animateFloatAsState(if (mood == Mood.Hmm) 1f else 0f, tween(380, easing = FastOutSlowInEasing), label = "logoHmm")
    val hap by animateFloatAsState(if (mood == Mood.Happy) 1f else 0f, tween(300, easing = FastOutSlowInEasing), label = "logoHappy")
    val body = remember { PathParser().parsePathString(BODY).toPath() }
    Canvas(modifier) {
        scale(size.width / 387f, size.height / 269f, pivot = Offset.Zero) {
            clipPath(body) { drawPath(body, color, style = Stroke(44f)) }
            val open = 1f - hap
            if (open > 0.05f) for ((a, b) in listOf(L_OPEN to L_HMM, R_OPEN to R_HMM)) {
                val eye = Path()
                a.forEachIndexed { i, o ->
                    val q = lerp(o, b[i], hm)
                    val y = SHUT_Y + (q.y - SHUT_Y) * open
                    if (i == 0) eye.moveTo(q.x, y) else eye.lineTo(q.x, y)
                }
                eye.close()
                drawPath(eye, color)
            }
            if (hap > 0f) for (x in floatArrayOf(128f, 210f)) {
                val chevron = Path().apply { moveTo(x, 118f); lineTo(x + 24f, 88f); lineTo(x + 48f, 118f) }
                drawPath(chevron, color.copy(alpha = color.alpha * hap),
                    style = Stroke(15f, cap = StrokeCap.Butt, join = StrokeJoin.Miter, miter = 10f))
            }
        }
    }
}
