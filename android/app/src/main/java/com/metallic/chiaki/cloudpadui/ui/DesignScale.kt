package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/** The new UI is laid out on a canvas this many dp wide, scaled to the screen's width (tablet and TV alike). */
const val DESIGN_WIDTH_DP = 1280f

/**
 * Every Compose surface showing new-UI content must render inside this, or it comes out at a different size. The
 * stream screen's launch scene didn't: on the TV it re-appeared visibly bigger than Home's copy at the hand-off.
 */
@Composable
fun DesignScale(
    /** false for windows over a stream: a touch listener there would take the touches meant for the on-screen controls */
    selectorTouch: Boolean = true,
    /** a window narrower than the screen (the side menu's panel-only window): scale as the full screen does */
    referenceWidthPx: Float? = null,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = referenceWidthPx ?: constraints.maxWidth.toFloat()
        val scaledDensity = if (widthPx > 0f) widthPx / DESIGN_WIDTH_DP else LocalDensity.current.density
        // every window (Home, pop-ups, dialogs, the stream's menu) gets a gliding selector host; screens with their own
        // (Home's main area, the library) use theirs. Idle, it does no work at all.
        CompositionLocalProvider(LocalDensity provides Density(scaledDensity, fontScale = 1f)) {
            GlideHost(Modifier.fillMaxSize(), touch = selectorTouch) { content() }
        }
    }
}
