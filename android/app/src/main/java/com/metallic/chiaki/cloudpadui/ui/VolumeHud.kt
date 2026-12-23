package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/**
 * The controller headphone volume pop-up while streaming (PS + D-pad up/down, or the device's volume keys while a
 * controller's jack is in use): a notification card like the others (NoticeHost: same size, place and slide), the
 * headphones on the left and the side menu's slider on the right, its dot raised as it's being changed. Gone 1.5 s
 * after the last change.
 */
object VolumeHud {
    var level by mutableIntStateOf(0)
        private set
    /** Bumped on every show, so a repeat at the same level still restarts the timer. */
    var shownAt by mutableLongStateOf(0L)
        private set

    fun show(percent: Int) {
        level = percent.coerceIn(0, 100)
        shownAt = System.nanoTime()
    }
}

private const val HUD_MS = 1500L

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun VolumeHudOverlay() {
    val shownAt = VolumeHud.shownAt
    var visible by remember { mutableStateOf(false) }
    // the last show of an earlier stream screen isn't news: it replayed on every new stream's waiting screen
    val seenAtStart = remember { VolumeHud.shownAt }
    LaunchedEffect(shownAt) {
        if (shownAt == 0L || shownAt == seenAtStart) return@LaunchedEffect
        visible = true
        kotlinx.coroutines.delay(HUD_MS)
        visible = false
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        AnimatedVisibility(
            visible,
            // where notifications show: under the avatar, 36 dp from the right edge
            modifier = Modifier.padding(top = 96.dp, end = 36.dp),
            enter = slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { it / 2 } + fadeIn(tween(260)),
            exit = slideOutHorizontally(tween(280, easing = FastOutSlowInEasing)) { it / 2 } + fadeOut(tween(240))
        ) {
            Row(
                Modifier.width(408.dp).height(92.dp).clip(RoundedCornerShape(16.dp)).background(Palette.Card).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Box(Modifier.size(64.dp).clip(RoundedCornerShape(50)).background(Color(0x1FFFFFFF)), contentAlignment = Alignment.Center) {
                    Icon(painterResource(com.pylux.stream.R.drawable.ic_ctl_headphones), "Headphone volume",
                        Modifier.size(30.dp), tint = Color(0xFFECEEF2))
                }
                // the side menu's slider (its dot raised: it's being changed)
                SliderTrack(VolumeHud.level / 100f, 280.dp, raisedHere = true)
            }
        }
    }
}
