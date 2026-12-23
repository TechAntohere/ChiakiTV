package com.metallic.chiaki.cloudpadui.ui

import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.LocalContentColor
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/**
 * Home's side menu in its own window, while a live blur is on (Debug "Live blur (system)" or "See-through blur"):
 * drawn on Home, a copy of Home's window would contain the menu itself. With Android's blur the window is only the
 * panel (Android blurs what's behind it, live; the rest is dimmed); with the CPU blur it's full screen and Home's
 * window is copied and blurred live behind the panel. [content] is the same Sidebar Home draws otherwise.
 */
@Composable
internal fun HomeSideWindow(open: Boolean, onClosed: () -> Unit, content: @Composable AnimatedVisibilityScope.() -> Unit) {
    val activity = LocalContext.current.findActivity() ?: return
    val state = remember { MutableTransitionState(false) }
    state.targetState = open
    val latest by rememberUpdatedState(content)
    val latestClosed by rememberUpdatedState(onClosed)
    val ref = remember { arrayOfNulls<android.app.Dialog>(1) }
    LaunchedEffect(open) {
        if (!open || ref[0] != null) return@LaunchedEffect
        val panelOnly = SystemBlur.active
        val screenW = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
        d.setContentView(ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale(referenceWidthPx = if (panelOnly) screenW.toFloat() else null) {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                        // the CPU blur: Home's window (the menu isn't in it) copied and blurred live while this is open
                        if (!panelOnly) DisposableEffect(Unit) { LiveBlur.acquire(activity); onDispose { LiveBlur.release() } }
                        Box(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
                            // the PS button closes it, as on Home
                            if (e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
                                if (e.type == KeyEventType.KeyUp) latestClosed()
                                true
                            } else false
                        }) {
                            AnimatedVisibility(state, enter = EnterTransition.None, exit = ExitTransition.None) { latest(this) }
                        }
                        LaunchedEffect(state.currentState, state.targetState, state.isIdle) {
                            if (state.isIdle && !state.currentState && !state.targetState) d.dismiss()
                        }
                    }
                } }
            }
        })
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setWindowAnimations(0)   // the menu animates itself (scrim fade, panel slide)
            if (panelOnly) {
                setLayout((screenW * 440f / 1280f).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                setGravity(android.view.Gravity.END or android.view.Gravity.TOP)
                addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0.33f)
                SystemBlur.apply(this)
            } else {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setDimAmount(0f)
            }
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowInsetsControllerCompat(this, decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        d.setCancelable(true)
        d.setOnDismissListener { ref[0] = null; latestClosed() }
        ref[0] = d
        d.show()
    }
    DisposableEffect(Unit) { onDispose { ref[0]?.dismiss() } }
}
