package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/** The new UI is laid out on a canvas this many dp wide, scaled to the screen's width (tablet and TV alike). */
const val DESIGN_WIDTH_DP = 1280f
/** The connecting screen on a phone: fewer dp across, so its words, logo and bar are a quarter bigger (17 sp was tiny there; at 1070 still a little small, at 860 huge) */
private const val PHONE_SCENE_DP = 1000f

/** Which way the screen is turned. Followed on its own: from one sideways to the other the window keeps its size. */
@Composable
private fun displayRotation(): Int {
    val view = androidx.compose.ui.platform.LocalView.current
    val seen = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(view.display?.rotation ?: 0) }
    androidx.compose.runtime.DisposableEffect(view) {
        val dm = view.context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val on = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) { view.display?.let { if (it.displayId == id) seen.intValue = it.rotation } }
        }
        dm?.registerDisplayListener(on, android.os.Handler(android.os.Looper.getMainLooper()))
        onDispose { dm?.unregisterDisplayListener(on) }
    }
    val last = seen.intValue
    return view.display?.rotation ?: last
}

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
    /** on a phone: false keeps the sideways canvas (the stream's waiting scene), [PHONE_SCENE_DP] wide */
    phone: Boolean = true,
    /** false for a layer lying over the running game: any touch listener across it, even one that only watches, keeps every
     *  touch from the on-screen controller under it */
    watchesTouch: Boolean = true,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (phone && PhoneUi.active && constraints.maxWidth > 0 && constraints.maxHeight > 0) {
            val d = PhoneUi.density(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            val real = LocalDensity.current; val dir = LocalLayoutDirection.current
            val turned = displayRotation()
            val size = PhoneSize((constraints.maxWidth / d).dp, (constraints.maxHeight / d).dp,
                top = (bars.getTop(real) / d).dp, bottom = (bars.getBottom(real) / d).dp,
                left = (bars.getLeft(real, dir) / d).dp, right = (bars.getRight(real, dir) / d).dp,
                barLeft = constraints.maxWidth > constraints.maxHeight && turned == android.view.Surface.ROTATION_270)
            CompositionLocalProvider(LocalDensity provides Density(d, fontScale = 1f), LocalPhone provides size) {
                GlideHost(if (watchesTouch) Modifier.fillMaxSize().watchTouch() else Modifier.fillMaxSize(), touch = false) { content() }
            }
            return@BoxWithConstraints
        }
        val widthPx = referenceWidthPx ?: constraints.maxWidth.toFloat()
        val scaledDensity = if (widthPx > 0f) widthPx / (if (!phone && PhoneUi.active) PHONE_SCENE_DP else DESIGN_WIDTH_DP) else LocalDensity.current.density
        // every window (Home, pop-ups, dialogs, the stream's menu) gets a gliding selector host; screens with their own
        // (Home's main area, the library) use theirs. Idle, it does no work at all.
        CompositionLocalProvider(LocalDensity provides Density(scaledDensity, fontScale = 1f)) {
            GlideHost(Modifier.fillMaxSize(), touch = selectorTouch) { content() }
        }
    }
}
