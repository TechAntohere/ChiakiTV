package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/**
 * The tip in the first [TIMES] streams of each kind (Remote Play, PS5 cloud, PS Now): how the stream menu opens. Over the
 * running game, which keeps the controller: only ✕ is taken, to close it (StreamActivity). Up until it's closed or the
 * menu is opened.
 */
internal object StreamMenuTip {
    const val TIMES = 3

    /** How this player opens the menu. */
    enum class How(val title: String, val sub: String) {
        PS("Press PS to open the stream menu", "Close the stream, picture quality, controllers and more"),
        PS_TWICE("Press PS twice to open the stream menu", "One press goes to the console"),
        REMOTE("Press Back on the remote to open the stream menu", "Close the stream, picture quality, controllers and more"),
        ON_SCREEN("Tap the PS button to open the stream menu", "Close the stream, picture quality, controllers and more"),
        TOUCH("Swipe in from the side to open the stream menu", "Close the stream, picture quality, controllers and more"),
    }

    var shown by mutableStateOf(false)
        private set
    var how by mutableStateOf(How.PS)
        private set
    /** Where to change what the PS button does; null where there's nothing to change (cloud, no controller). */
    var hint by mutableStateOf<String?>(null)
        private set
    private var since = 0L

    fun show(how: How, hint: String?) { this.how = how; this.hint = hint; since = android.os.SystemClock.uptimeMillis(); shown = true }
    fun hide() { shown = false }

    /** On screen long enough to have been noticed: a ✕ meant for the game as it appears doesn't close it. */
    val closable get() = shown && android.os.SystemClock.uptimeMillis() - since > 800L
}

@Composable
internal fun StreamMenuTipCard(modifier: Modifier = Modifier, onClose: () -> Unit) {
    AnimatedVisibility(
        visible = StreamMenuTip.shown,
        modifier = modifier.padding(horizontal = byPhone(0.dp, 20.dp)).padding(bottom = byPhone(40.dp, 22.dp)),
        enter = slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it / 2 } + fadeIn(tween(260)),
        exit = slideOutVertically(tween(280, easing = FastOutSlowInEasing)) { it / 2 } + fadeOut(tween(240))
    ) {
        val how = StreamMenuTip.how
        val touch = how == StreamMenuTip.How.TOUCH || how == StreamMenuTip.How.ON_SCREEN
        Row(
            Modifier.clip(RoundedCornerShape(16.dp)).background(Palette.Card).tap(onClose).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (how == StreamMenuTip.How.PS || how == StreamMenuTip.How.PS_TWICE)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(if (how == StreamMenuTip.How.PS_TWICE) 2 else 1) {
                        TipChip { Text("PS", fontSize = 13.sp, fontWeight = FontWeight.W700, color = Palette.Text) }
                    }
                }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(how.title, fontSize = byPhone(16.sp, 14.5.sp), fontWeight = FontWeight.W500, color = Palette.Text, maxLines = 1)
                Text(how.sub, fontSize = byPhone(13.sp, 12.sp), color = Palette.Text2, maxLines = 1)
                StreamMenuTip.hint?.let { Text(it, fontSize = byPhone(13.sp, 12.sp), color = Palette.Text2, maxLines = 1) }
            }
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (how) {
                    StreamMenuTip.How.PS, StreamMenuTip.How.PS_TWICE ->
                        TipChip { Icon(painterResource(Ic.psCross), null, Modifier.size(16.dp), tint = Palette.Text) }
                    StreamMenuTip.How.REMOTE -> TipChip { Text("OK", fontSize = 13.sp, fontWeight = FontWeight.W700, color = Palette.Text) }
                    StreamMenuTip.How.TOUCH, StreamMenuTip.How.ON_SCREEN -> Unit
                }
                Text(if (touch) "Tap to close" else "Got it", fontSize = 14.sp, color = Palette.Text2, maxLines = 1)
            }
        }
    }
}

/** A button's chip, as in the controller tips. */
@Composable
private fun TipChip(content: @Composable () -> Unit) {
    Box(Modifier.height(30.dp).widthIn(min = 30.dp).clip(RoundedCornerShape(50)).background(Color(0x1FFFFFFF)).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center) { content() }
}
