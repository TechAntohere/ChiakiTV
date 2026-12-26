package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.data.Notice
import com.metallic.chiaki.cloudpadui.data.Notices
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlinx.coroutines.delay

/**
 * Shows [Notices] one at a time: a card the size of the sidebar's controller card that slides and fades in from the
 * right, holds, then slides back out. Display only (no focus, no input), so it never takes the controller from the
 * game or the menus.
 */
@Composable
fun NoticeHost(modifier: Modifier = Modifier) {
    val current = Notices.queue.firstOrNull()
    var visible by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf<Notice?>(null) }
    LaunchedEffect(current?.id) {
        // Home's host and the stream's share the queue: the other one may take the card off it while this one shows it.
        // Hide it then (it used to stay on screen for good: nothing was left to hide it)
        val n = current ?: run { visible = false; return@LaunchedEffect }
        shown = n
        visible = true
        delay(3500)
        visible = false
        delay(320)                       // let the exit animation finish
        Notices.queue.remove(n)
    }
    AnimatedVisibility(
        visible = visible,
        // under the profile picture: Home's top bar is 26 dp from the top, the avatar 44 dp tall, 36 dp side margin;
        // 26 dp under it (12 sat too close to the top bar)
        // on a phone at the top, as wide as the screen allows
        modifier = modifier.padding(top = LocalPhone.current?.let { if (it.wide) maxOf(16.dp, it.top + 6.dp) else it.pageTop + 2.dp } ?: 96.dp, start = byPhone(0.dp, 20.dp), end = byPhone(36.dp, 20.dp)),
        enter = slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { it / 2 } + fadeIn(tween(260)),
        exit = slideOutHorizontally(tween(280, easing = FastOutSlowInEasing)) { it / 2 } + fadeOut(tween(240))
    ) {
        shown?.let { NoticeCard(it) }
    }
}

/** Same footprint and look as the sidebar's controller card: battery ring with the pad, title, one line of detail. */
@Composable
private fun NoticeCard(n: Notice) {
    val phone = LocalPhone.current != null
    Row(
        (if (phone) Modifier.widthIn(max = 360.dp).fillMaxWidth().height(72.dp).phoneLift(16.dp, 14.dp) else Modifier.width(408.dp).height(92.dp))
            .clip(RoundedCornerShape(16.dp)).background(Palette.Card).then(if (phone) Modifier.phoneEdge(16.dp) else Modifier).padding(if (phone) 12.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // the sidebar controller card's battery ring: green, blue on a cable or while charging, red when low
        val full = (n.pct ?: 0) >= 100
        val ring = when { n.alert -> Palette.Red; n.wired || n.charging && !full -> Palette.Charging; else -> Palette.Green }
        if (n.icon != null) Box(Modifier.size(if (phone) 46.dp else 64.dp).clip(RoundedCornerShape(50))
            .background(if (n.alert) Palette.Red.copy(alpha = 0.25f) else Color(0x1FFFFFFF)), contentAlignment = Alignment.Center) {
            Icon(painterResource(n.icon), null, Modifier.size(if (phone) 22.dp else 30.dp), tint = Color(0xFFECEEF2))
        } else Box(Modifier.size(if (phone) 46.dp else 64.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val sw = 2.4.dp.toPx(); val pad = sw / 2
                val arc = Size(size.width - sw, size.height - sw)
                drawArc(Color(0x1FFFFFFF), -90f, 360f, false, style = Stroke(sw), topLeft = Offset(pad, pad), size = arc)
                drawArc(ring, -90f, 360f * (n.pct ?: 100) / 100f, false, style = Stroke(sw, cap = StrokeCap.Round), topLeft = Offset(pad, pad), size = arc)
            }
            Icon(painterResource(if (n.edge) Ic.dualsenseEdge else Ic.dualsense), null, Modifier.size(if (phone) 25.dp else 34.dp), tint = Color(0xFFECEEF2))
        }
        Column(Modifier.weight(1f)) {
            Text(n.title, style = MaterialTheme.typography.titleMedium, color = Palette.Text, maxLines = 1)
            Text(n.sub, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = 2)
        }
    }
}
