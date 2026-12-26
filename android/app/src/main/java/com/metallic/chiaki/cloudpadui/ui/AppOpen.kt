package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.dp

/**
 * Debug "Preview: app opening animation": every time the app is opened (from the launcher, or back from another app),
 * Home's content fades in while sliding up from 48 dp below into place (fade 0.5 s, slide 0.75 s, eased out). Only the
 * content: the background is there at once. Coming back from a stream doesn't replay it (the app never left the
 * foreground).
 */
internal object AppOpen {
    /** Home's game list is there: the reveal starts (or after [READY_WAIT_MS] at most, e.g. no games at all).
     *  On a phone PhoneHome says when: everything on show is in. */
    var contentReady by mutableStateOf(false)

    /** Bumped each time the app comes to the foreground: the reveal plays again. */
    var generation by mutableIntStateOf(0)
        private set

    private var started = 0
    private var registered = false

    /** Counts the app's started activities: 0 -> 1 is the app being opened (a stream is one of ours, so it isn't). */
    fun register(app: android.app.Application) {
        if (registered) return
        registered = true
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: android.app.Activity) { if (started++ == 0) generation++ }
            override fun onActivityStopped(a: android.app.Activity) { if (started > 0) started-- }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
    }
}

private const val OPEN_MS = 750
/** the longest the reveal waits for the game list */
private const val READY_WAIT_MS = 1200L
/** the longest the reveal waits for the list's first frames to be over with */
private const val SETTLE_MS = 600L
/** the fade is done by this part of the slide */
private const val FADE_PART = 0.67f

internal fun Modifier.appOpenReveal(): Modifier = composed {
    val gen = AppOpen.generation
    val enabled = com.metallic.chiaki.cloudpadui.data.DebugFlags.appOpenReveal && gen > 0
    // a new opening: start hidden in this same frame (keyed, so the old run's state is gone)
    val p = remember(gen) { Animatable(if (enabled) 0f else 1f) }
    // read only while drawing (below): reading p.value here recomposed Home's whole screen every frame of the reveal
    var finished by remember(gen) { mutableStateOf(!enabled) }
    LaunchedEffect(gen) {
        if (!enabled) return@LaunchedEffect
        // everything slides in together: hold (content hidden, background showing) until the game list is in
        kotlinx.coroutines.withTimeoutOrNull(if (PhoneUi.active) 3600L else READY_WAIT_MS) {
            while (!AppOpen.contentReady) kotlinx.coroutines.delay(16)
        }
        // the list just landed: its first frames lay out and decode the tiles. Start once those are drawn
        // (three frames in a row on time), or the first part of the slide is lost to them; not longer than SETTLE_MS
        kotlinx.coroutines.withTimeoutOrNull(SETTLE_MS) {
            var last = androidx.compose.runtime.withFrameNanos { it }
            var calm = 0
            while (calm < 3) {
                val now = androidx.compose.runtime.withFrameNanos { it }
                calm = if (now - last < 25_000_000L) calm + 1 else 0
                last = now
            }
        }
        p.animateTo(1f, tween(OPEN_MS, easing = androidx.compose.animation.core.LinearOutSlowInEasing))
        finished = true
    }
    if (finished) return@composed Modifier
    val rise = 48.dp
    Modifier.graphicsLayer {
        val v = p.value
        translationY = (1f - v) * rise.toPx()
        alpha = (v / FADE_PART).coerceIn(0f, 1f)
        // the alpha applied to each draw, not through an offscreen copy of the whole content every frame
        compositingStrategy = CompositingStrategy.ModulateAlpha
    }
}
