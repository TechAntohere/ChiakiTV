package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.tv.foundation.lazy.list.TvLazyListState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * The hero's drift (same as the former rememberInfiniteTransition: tween 7000 / 9000 ms, linear, reverse, -1..1).
 * Values are read inside graphicsLayer only.
 */
@Composable
fun rememberHeroDrift(): Pair<State<Float>, State<Float>> {
    val px = remember { mutableFloatStateOf(-1f) }
    val py = remember { mutableFloatStateOf(-1f) }
    val root = androidx.compose.ui.platform.LocalView.current.rootView
    LaunchedEffect(Unit) {
        var t = 0f
        var last = 0L
        while (true) {
            // under a full-screen popup (the tips): still, no frames (picks up where it was)
            if (WindowCover.covered === root) { awaitUncovered(root); last = 0L }
            withFrameNanos { now ->
                traceTick("cp:heroDrift")
                if (last != 0L) t += (now - last) / 1_000_000f
                last = now
                px.floatValue = triangle(t, 7000f)
                py.floatValue = triangle(t, 9000f)
            }
        }
    }
    return px to py
}

/** -1 → 1 over [periodMs], then back (a reversed linear repeat). */
private fun triangle(tMs: Float, periodMs: Float): Float {
    val p = (tMs % (2f * periodMs)) / periodMs
    return if (p < 1f) -1f + 2f * p else 1f - 2f * (p - 1f)
}

/** Home's page colour with its two ambient glows (also drawn inside cached backdrop layers so blending stays identical). */
fun Modifier.pageBackground(): Modifier = this.drawBehind {
    drawRect(Color(0xFF0F1010))
    drawRect(Brush.radialGradient(
        listOf(Color(0x332674D1), Color(0x00000000)),
        center = Offset(size.width * 0.28f, size.height * 0.22f),
        radius = size.maxDimension * 0.55f
    ))
    drawRect(Brush.radialGradient(
        listOf(Color(0x1F463CA0), Color(0x00000000)),
        center = Offset(size.width * 0.78f, size.height * 0.80f),
        radius = size.maxDimension * 0.5f
    ))
}
