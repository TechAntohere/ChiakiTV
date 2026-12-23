package com.metallic.chiaki.cloudpadui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/** In-stream multiplayer UI state, driven by StreamActivity from the session's join / passcode events. */
object MultiplayerUi {
    /** slot waiting for the joining account's 4-digit PS5 login passcode (null = no prompt) */
    var passcodeSlot by mutableStateOf<Int?>(null)
    var passcodeName by mutableStateOf("")
    var banner by mutableStateOf<String?>(null)
        private set
    var bannerStamp by mutableLongStateOf(0L)
        private set

    fun showBanner(text: String) { banner = text; bannerStamp = System.nanoTime() }
    fun hideBanner() { banner = null }

    /** Human text for a join outcome (only 0 = seated and 3 = passcode are pinned by the firmware). */
    fun joinResultText(name: String, player: Int, status: Int): String = when (status) {
        0 -> "$name joined as Player $player"
        0x61 -> "$name can't join — this account isn't signed in on the PS5"
        3 -> "$name: the passcode was wrong"
        1 -> "$name couldn't join — make sure the account is signed in on the PS5"
        else -> "$name couldn't join (console code $status)"
    }
}

/**
 * Layer over the stream: the "enter passcode" popup (same rectangle style as Home's popups) and a short banner for
 * join results. Laid out at the app's 1280dp design width like Home.
 */
@Composable
fun MultiplayerOverlay(
    onPasscode: (slot: Int, pin: String) -> Unit,
    onCancel: (slot: Int) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val px = constraints.maxWidth.toFloat()
        val scaled = if (px > 0f) px / 1280f else LocalDensity.current.density
        CompositionLocalProvider(LocalDensity provides Density(scaled, fontScale = 1f)) {
            Box(Modifier.fillMaxSize()) {
                // join banner, top centre, auto-hides
                val banner = MultiplayerUi.banner
                LaunchedEffect(MultiplayerUi.bannerStamp) {
                    if (banner != null) { kotlinx.coroutines.delay(4000); MultiplayerUi.hideBanner() }
                }
                AnimatedVisibility(
                    visible = banner != null,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 28.dp),
                    enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { -it / 2 },
                    exit = fadeOut(tween(200)) + slideOutVertically(tween(220)) { -it / 2 }
                ) {
                    Box(Modifier.clip(RoundedCornerShape(50)).background(Color(0xF2202126)).padding(horizontal = 24.dp, vertical = 12.dp)) {
                        Text(banner ?: "", fontSize = 16.sp, fontWeight = FontWeight.W500, color = Palette.Text)
                    }
                }

                MultiplayerUi.passcodeSlot?.let { slot -> PasscodePopup(slot, MultiplayerUi.passcodeName, onPasscode, onCancel) }
            }
        }
    }
}

@Composable
private fun PasscodePopup(slot: Int, name: String, onPasscode: (Int, String) -> Unit, onCancel: (Int) -> Unit) {
    var pin by remember(slot) { mutableStateOf("") }
    fun submit() { if (pin.length == 4) onPasscode(slot, pin) }
    BackHandler { onCancel(slot) }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).tap { }, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(760.dp).background(Palette.Bg).padding(horizontal = 48.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Enter passcode", fontSize = 30.sp, fontWeight = FontWeight.W600, color = Palette.Text)
            Spacer(Modifier.height(14.dp))
            Text(
                "$name is joining as Player ${slot + 1}. Enter the 4-digit login passcode this account uses on the PS5.",
                fontSize = 16.sp, color = Palette.Text2, textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(32.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                repeat(4) { i ->
                    Box(
                        Modifier.width(64.dp).height(76.dp).clip(RoundedCornerShape(10.dp))
                            .background(if (i == pin.length) Color(0xFF34353B) else Palette.Card),
                        contentAlignment = Alignment.Center
                    ) { Text(if (i < pin.length) "•" else "", fontSize = 34.sp, color = Palette.Text) }
                }
            }
            Spacer(Modifier.height(28.dp))
            NumberPad(extra = null, onDigit = {
                if (pin.length < 4) pin += it
                if (pin.length == 4) submit()
            }, onBack = { pin = pin.dropLast(1) }) { submit() }
            Spacer(Modifier.height(14.dp))
            Key("Cancel", width = 312.dp, fontSize = 16) { onCancel(slot) }
        }
    }
}
