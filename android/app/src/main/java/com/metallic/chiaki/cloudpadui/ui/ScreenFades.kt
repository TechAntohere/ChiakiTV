package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/** The window dialogs' res/anim/popup_fade_* use the same two times. */
private const val SCREEN_FADE_IN_MS = 220
private const val SCREEN_FADE_OUT_MS = 160
/** The mockup's side menu pages: 260 ms, cubic-bezier(.2,0,0,1), 28 px sideways. */
private const val PAGE_MS = 260
private const val PAGE_SLIDE_DP = 28
private val PageEasing = CubicBezierEasing(.2f, 0f, 0f, 1f)

/**
 * A screen or popup over another one: fades in while [visible], and stays on screen to fade out after it. The fade waits
 * for the screen's first frames: one opened for the first time takes a while to compose and draw, and a fade timed from
 * before that was over by the time anything could be seen.
 */
@Composable
internal fun FadeLayer(visible: Boolean, onFullyIn: (Boolean) -> Unit = {}, scaleIn: Boolean = false, content: @Composable () -> Unit) {
    val alpha = remember { Animatable(0f) }
    var fadingOut by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible) {
            fadingOut = true   // from here until it has faded out again
            withFrameNanos { }
            withFrameNanos { }
            alpha.animateTo(1f, tween(SCREEN_FADE_IN_MS))
            onFullyIn(true)
        } else {
            onFullyIn(false)
            alpha.animateTo(0f, tween(SCREEN_FADE_OUT_MS))
            fadingOut = false
        }
    }
    // [scaleIn]: a pop-up page also grows from 96% as it fades in (Add console)
    if (visible || fadingOut) Box(Modifier.fillMaxSize().graphicsLayer {
        this.alpha = alpha.value
        if (scaleIn) { val s = 0.96f + 0.04f * alpha.value; scaleX = s; scaleY = s }
    }) { content() }
}

/** A full screen's content rising 24 dp into place as it opens (trophy screens: their window only faded). */
internal fun Modifier.riseIn(): Modifier = composed {
    val p = remember { Animatable(0f) }
    LaunchedEffect(Unit) { withFrameNanos { }; p.animateTo(1f, tween(360, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))) }
    graphicsLayer { translationY = (1f - p.value) * 24.dp.toPx(); alpha = 0.4f + 0.6f * p.value }
}

/**
 * One page of a menu that swaps pages: a new [page] fades in while sliding a little, from the right going deeper and from
 * the left coming [back], as the mockup does. The old page goes at once, so two pages never hold focus together.
 * [animate] false = the first page, which arrives with its menu.
 */
@Composable
internal fun MenuPage(page: Any, back: Boolean, animate: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    key(page) {
        val progress = remember { Animatable(if (animate) 0f else 1f) }
        val fromDp = remember { if (back) -PAGE_SLIDE_DP else PAGE_SLIDE_DP }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            withFrameNanos { }
            progress.animateTo(1f, tween(PAGE_MS, easing = PageEasing))
        }
        Box(modifier.graphicsLayer {
            alpha = progress.value
            translationX = fromDp.dp.toPx() * (1f - progress.value)
        }) { content() }
    }
}
