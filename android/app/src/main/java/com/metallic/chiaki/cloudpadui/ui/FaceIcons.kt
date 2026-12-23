package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser

/**
 * One face of the Friends icon (cp_ic_friends: the front one of its two smiling rounded squares), on its own: the
 * profile / online status / add / remove friend icons. Drawn on a 24 x 24 grid in its own layer, so the cut-out around
 * a badge is really empty (the row behind shows through) and fits the badge's shape.
 */
internal enum class FaceKind { Person, Online, Add, Remove }

private object FacePaths {
    // the plain face, filling the icon (3..21)
    val fullRect = PathParser().parsePathString("M7.12,3 H16.88 A4.12,4.12 0 0 1 21,7.12 V16.88 A4.12,4.12 0 0 1 16.88,21 H7.12 A4.12,4.12 0 0 1 3,16.88 V7.12 A4.12,4.12 0 0 1 7.12,3 Z").toPath()
    val fullEyes = PathParser().parsePathString("M8,8.71 A1.35,1.35 0 1 0 8,11.41 A1.35,1.35 0 1 0 8,8.71 Z M16,8.71 A1.35,1.35 0 1 0 16,11.41 A1.35,1.35 0 1 0 16,8.71 Z").toPath()
    val fullMouth = PathParser().parsePathString("M8.34,16.08 L9.22,16.61 L10.15,17 L11.09,17.25 L12.06,17.33 L13.02,17.25 L13.96,17 L14.89,16.61 L15.78,16.08 L16.15,15.66 L16.26,15.12 L16.08,14.58 L15.66,14.2 L15.12,14.09 L14.58,14.27 L13.91,14.67 L13.27,14.94 L12.66,15.09 L12.06,15.14 L11.46,15.09 L10.85,14.94 L10.21,14.67 L9.54,14.27 L9,14.09 L8.46,14.2 L8.04,14.58 L7.86,15.12 L7.96,15.66 Z").toPath()
    // the face with a badge, moved up-left to leave its corner free (1.5..19)
    val rect = PathParser().parsePathString("M5.5,1.5 H15 A4,4 0 0 1 19,5.5 V15 A4,4 0 0 1 15,19 H5.5 A4,4 0 0 1 1.5,15 V5.5 A4,4 0 0 1 5.5,1.5 Z").toPath()
    val eyes = PathParser().parsePathString("M6.36,7.05 A1.32,1.32 0 1 0 6.36,9.68 A1.32,1.32 0 1 0 6.36,7.05 Z M14.14,7.05 A1.32,1.32 0 1 0 14.14,9.68 A1.32,1.32 0 1 0 14.14,7.05 Z").toPath()
    val mouth = PathParser().parsePathString("M6.69,14.22 L7.55,14.73 L8.45,15.11 L9.37,15.35 L10.31,15.43 L11.25,15.35 L12.16,15.11 L13.06,14.73 L13.92,14.22 L14.29,13.81 L14.39,13.28 L14.22,12.75 L13.81,12.39 L13.28,12.29 L12.75,12.46 L12.1,12.85 L11.49,13.11 L10.89,13.26 L10.31,13.3 L9.72,13.26 L9.13,13.11 L8.51,12.85 L7.86,12.46 L7.33,12.29 L6.81,12.39 L6.4,12.75 L6.22,13.28 L6.33,13.81 Z").toPath()
}

private val ONLINE_GREEN = Color(0xFF0DD474)

/** [kind]: plain face (profile), green dot (online), plus (add friend) or minus with a frown (remove friend). */
@Composable
internal fun FaceIcon(kind: FaceKind, modifier: Modifier = Modifier, tint: Color = Color.White, dotScale: Float = 1f) {
    Canvas(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        val k = size.minDimension / 24f
        scale(k, k, pivot = Offset.Zero) {
            if (kind == FaceKind.Person) {
                drawPath(FacePaths.fullRect, tint)
                drawPath(FacePaths.fullEyes, Color.Black, blendMode = BlendMode.Clear)
                drawPath(FacePaths.fullMouth, Color.Black, blendMode = BlendMode.Clear)
                return@scale
            }
            drawPath(FacePaths.rect, tint)
            drawPath(FacePaths.eyes, Color.Black, blendMode = BlendMode.Clear)
            // remove friend frowns: the smile turned upside down about its own middle
            if (kind == FaceKind.Remove) withTransform({ scale(1f, -1f, Offset(0f, 13.86f)) }) {
                drawPath(FacePaths.mouth, Color.Black, blendMode = BlendMode.Clear)
            } else drawPath(FacePaths.mouth, Color.Black, blendMode = BlendMode.Clear)
            when (kind) {
                FaceKind.Online -> {
                    drawCircle(Color.Black, 5.6f * dotScale, Offset(19.5f, 19.5f), blendMode = BlendMode.Clear)
                    drawCircle(ONLINE_GREEN, 3.9f * dotScale, Offset(19.5f, 19.5f))
                }
                FaceKind.Add, FaceKind.Remove -> {
                    // the sign in the top right corner, its cut-out the sign's own shape, rounded, with a 1.3 gap (a circle
                    // reached the eye)
                    val c = Offset(20.55f, 3.4f); val arm = 2.4f; val cut = (0.95f + 1.3f) * 2f
                    drawLine(Color.Black, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), cut, StrokeCap.Round, blendMode = BlendMode.Clear)
                    if (kind == FaceKind.Add) drawLine(Color.Black, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), cut, StrokeCap.Round,
                        blendMode = BlendMode.Clear)
                    drawLine(tint, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), 1.9f, StrokeCap.Round)
                    if (kind == FaceKind.Add) drawLine(tint, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), 1.9f, StrokeCap.Round)
                }
                else -> {}
            }
        }
    }
}

/** The online statuses you can appear as. */
internal enum class PresenceKind { Online, Busy, Offline }

/** Online: a green dot. Busy: an orange dot with a white bar. Appear offline: a dashed ring. On a 24 x 24 grid. */
@Composable
internal fun PresenceIcon(kind: PresenceKind, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val k = size.minDimension / 24f
        val c = Offset(size.width / 2f, size.height / 2f)
        when (kind) {
            PresenceKind.Online -> drawCircle(ONLINE_GREEN, 6.5f * k, c)
            PresenceKind.Busy -> {
                drawCircle(Color(0xFFFFA526), 7f * k, c)
                drawRect(Color(0xFFFCFCFC), Offset(c.x - 4.2f * k, c.y - 1.25f * k), Size(8.4f * k, 2.5f * k))
            }
            PresenceKind.Offline -> {
                // 8 rounded dashes around a ring
                val r = 6.2f * k
                drawCircle(Color.White.copy(alpha = 0.6f), r, c, style = Stroke(1.6f * k, cap = StrokeCap.Round,
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                        floatArrayOf((2f * Math.PI.toFloat() * r) / 8f * 0.45f, (2f * Math.PI.toFloat() * r) / 8f * 0.55f))))
            }
        }
    }
}
