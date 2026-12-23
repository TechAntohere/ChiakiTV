package com.metallic.chiaki.cloudpadui.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.data.AddableConsole
import com.metallic.chiaki.cloudpadui.data.ConsoleLinker
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

private enum class Step { PICK, METHOD, IP, PIN, STATUS }

/**
 * "Add a console" popup (same rectangle style as the account popup). Consoles on the PSN account link with one press
 * (holepunch registration, no PIN); consoles on this network pair with the PS5/PS4 8-digit PIN; anything else can be
 * reached by typing its IP address.
 */
@Composable
fun AddConsolePopup(found: List<AddableConsole>, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val linker = remember { ConsoleLinker(ctx.applicationContext) }
    DisposableEffect(Unit) { onDispose { linker.dispose() } }

    var step by remember { mutableStateOf(Step.PICK) }
    // fresh PSN list: a console signed in to PSN since Home started shows with its PSN option
    LaunchedEffect(Unit) { com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.refreshPsn?.invoke() }
    var target by remember { mutableStateOf<AddableConsole?>(null) }
    var ip by remember { mutableStateOf("") }
    var ipPs5 by remember { mutableStateOf(true) }
    var pin by remember { mutableStateOf("") }

    BackHandler {
        when (step) {
            Step.PICK -> onClose()
            Step.METHOD, Step.IP -> step = Step.PICK
            Step.PIN -> {
                pin = ""
                val t = target
                step = when { t?.host != null && t.psnDuid != null -> Step.METHOD; t?.host != null && found.any { it == t } -> Step.PICK; else -> Step.IP }
            }
            Step.STATUS -> { linker.reset(); step = Step.PICK }
        }
    }

    fun linkPsn(c: AddableConsole) { target = c; linker.startPsn(c.name, c.psnDuid ?: return, c.isPS5); step = Step.STATUS }
    fun linkPin(c: AddableConsole) { target = c; pin = ""; step = Step.PIN }
    // found both on the network and on PSN: the user picks how to link it; otherwise the one way there is
    fun link(c: AddableConsole) {
        target = c
        when {
            c.psnDuid != null && c.host != null -> step = Step.METHOD
            c.psnDuid != null -> linkPsn(c)
            else -> linkPin(c)
        }
    }
    var lastPsn by remember { mutableStateOf(false) }   // "Try again" repeats the way that was chosen

    Box(Modifier.fillMaxSize().background(Color(0x99000000)).tap { }, contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(980.dp).background(Palette.Bg).padding(horizontal = 48.dp, vertical = 52.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // linking needs the PSN account id: say so up front instead of failing after the PIN
            if (com.metallic.chiaki.cloudpadui.data.Accounts.accounts.isEmpty()) {
                val ok = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { ok.requestFocus() } }
                Title("Sign in first", "Consoles are linked to your PlayStation account. Open the side menu with the " +
                    "PS button and choose your profile → Add account to sign in with a QR code.")
                Spacer(Modifier.height(40.dp))
                DialogButton("OK", primary = true, modifier = Modifier.width(240.dp).focusRequester(ok)) { onClose() }
                return@Column
            }
            // each step fades in over the last one
            val lastStep = remember { arrayOfNulls<Step>(1) }
            MenuPage(step, back = (lastStep[0]?.ordinal ?: 0) > step.ordinal, animate = lastStep[0] != null) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    when (step) {
                        Step.PICK -> {
                            Title("Add a console", if (found.isEmpty()) "Looking for consoles on your network and PSN account…"
                                else "Pick a console, or enter its IP address")
                            Spacer(Modifier.height(44.dp))
                            val first = remember { FocusRequester() }
                            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                            Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                                found.take(3).forEachIndexed { i, c ->
                                    ConsoleChoice(
                                        title = c.name,
                                        sub = when {
                                            c.host != null && c.psnDuid != null -> "On this network · PSN"
                                            c.psnDuid != null -> "On your PSN account"
                                            else -> "On this network"
                                        },
                                        icon = Ic.console(if (c.isPS5) "ps5" else "ps4"),
                                        modifier = if (i == 0) Modifier.focusRequester(first) else Modifier
                                    ) { link(c) }
                                }
                                ConsoleChoice("Enter IP address", "Manual setup", null, if (found.isEmpty()) Modifier.focusRequester(first) else Modifier) {
                                    ip = ""; step = Step.IP
                                }
                            }
                        }
                        Step.METHOD -> {
                            val c = target
                            Title("How do you want to link ${c?.name ?: "it"}?", "Found on your network and on your PSN account")
                            Spacer(Modifier.height(44.dp))
                            val first = remember { FocusRequester() }
                            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                            Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                                ConsoleChoice("Through PSN", "No PIN. The console must be signed in to PSN with Remote Play on",
                                    Ic.console(if (c?.isPS5 != false) "ps5" else "ps4"), Modifier.focusRequester(first), width = 320, subLines = 3) {
                                    if (c != null) { lastPsn = true; linkPsn(c) }
                                }
                                ConsoleChoice("With a PIN", if (c?.isPS5 != false) "PS5: Settings › System › Remote Play › Link Device"
                                    else "PS4: Settings › Remote Play Connection Settings › Add Device", null, width = 320, subLines = 3) {
                                    if (c != null) { lastPsn = false; linkPin(c) }
                                }
                            }
                        }
                        Step.IP -> {
                            Title("Enter the IP address", "Find it on the console: Settings › Network › Connection Status")
                            Spacer(Modifier.height(36.dp))
                            EntryField(ip.ifEmpty { "192.168.0.…" }, placeholder = ip.isEmpty(), width = 420)
                            Spacer(Modifier.height(18.dp))
                            Row(Modifier.width(300.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                // the console tags' glyphs, and the chosen one stays marked when focus moves to the number pad
                                DialogButton("PS5", primary = ipPs5, modifier = Modifier.weight(1f), icon = Ic.platform("PS5"), selected = ipPs5) { ipPs5 = true }
                                DialogButton("PS4", primary = !ipPs5, modifier = Modifier.weight(1f), icon = Ic.platform("PS4"), selected = !ipPs5) { ipPs5 = false }
                            }
                            Spacer(Modifier.height(18.dp))
                            NumberPad(extra = ".", onDigit = { if (ip.length < 15) ip += it }, onBack = { ip = ip.dropLast(1) }) {
                                if (ip.count { it == '.' } == 3 && ip.last().isDigit()) {
                                    target = AddableConsole(if (ipPs5) "PS5" else "PS4", ipPs5, ip, null); pin = ""; step = Step.PIN
                                }
                            }
                        }
                        Step.PIN -> {
                            val c = target
                            Title("Enter the PIN",
                                if (c?.isPS5 != false) "On the PS5: Settings › System › Remote Play › Link Device"
                                else "On the PS4: Settings › Remote Play Connection Settings › Add Device")
                            Spacer(Modifier.height(36.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                repeat(8) { i ->
                                    Box(
                                        Modifier.width(54.dp).height(66.dp).clip(RoundedCornerShape(10.dp))
                                            .background(if (i == pin.length) Color(0xFF34353B) else Palette.Card),
                                        contentAlignment = Alignment.Center
                                    ) { Text(pin.getOrNull(i)?.toString() ?: "", style = MaterialTheme.typography.headlineMedium, color = Palette.Text) }
                                }
                            }
                            Spacer(Modifier.height(28.dp))
                            NumberPad(extra = null, onDigit = {
                                if (pin.length < 8) pin += it
                                if (pin.length == 8 && c?.host != null) { linker.startLan(c.name, c.host, c.isPS5, pin); step = Step.STATUS }
                            }, onBack = { pin = pin.dropLast(1) }) {
                                if (pin.length == 8 && c?.host != null) { linker.startLan(c.name, c.host, c.isPS5, pin); step = Step.STATUS }
                            }
                        }
                        Step.STATUS -> {
                            val s = linker.state
                            val first = remember { FocusRequester() }
                            LaunchedEffect(s) { runCatching { first.requestFocus() } }
                            when (s) {
                                is ConsoleLinker.State.Done -> {
                                    Title("${s.nickname} is ready", "You'll find it on the Remote Play tab")
                                    Spacer(Modifier.height(40.dp))
                                    DialogButton("Done", primary = true, modifier = Modifier.width(240.dp).focusRequester(first)) { onClose() }
                                }
                                is ConsoleLinker.State.Failed -> {
                                    Title("Couldn't link the console", s.message)
                                    Spacer(Modifier.height(40.dp))
                                    Row(Modifier.width(480.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                        DialogButton("Try again", primary = true, modifier = Modifier.weight(1f).focusRequester(first)) {
                                            val c = target
                                            linker.reset()
                                            when {
                                                c == null -> step = Step.PICK
                                                c.host != null && c.psnDuid != null -> if (lastPsn) linkPsn(c) else linkPin(c)
                                                else -> link(c)
                                            }
                                        }
                                        DialogButton("Back", primary = false, modifier = Modifier.weight(1f)) { linker.reset(); step = Step.PICK }
                                    }
                                }
                                is ConsoleLinker.State.Working -> {
                                    Title(s.message, "Keep the console on and connected")
                                    Spacer(Modifier.height(40.dp))
                                    DialogButton("Cancel", primary = false, modifier = Modifier.width(240.dp).focusRequester(first)) { linker.reset(); step = Step.PICK }
                                }
                                ConsoleLinker.State.Idle -> Title("Linking…", "")
                            }
                        }
                    }
                }
            }
            SideEffect { lastStep[0] = step }
        }
    }
}

@Composable
private fun Title(title: String, sub: String) {
    Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.W600, color = Palette.Text,
        textAlign = TextAlign.Center)
    if (sub.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(sub, style = MaterialTheme.typography.bodyLarge, color = Palette.Text2, textAlign = TextAlign.Center)
    }
}

@Composable
private fun EntryField(text: String, placeholder: Boolean, width: Int) {
    Box(
        Modifier.width(width.dp).height(60.dp).clip(RoundedCornerShape(10.dp)).background(Palette.Card),
        contentAlignment = Alignment.Center
    ) { Text(text, style = MaterialTheme.typography.headlineSmall, color = if (placeholder) Palette.Muted else Palette.Text) }
}

/** 3 x 4 number pad in the keyboard's style; [extra] is the bottom-left key ("." for IPs), else backspace. */
@Composable
internal fun NumberPad(extra: String?, onDigit: (String) -> Unit, onBack: () -> Unit, onOk: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        listOf("123", "456", "789").forEachIndexed { r, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEachIndexed { c, d ->
                    Key(d.toString(), width = 100.dp, fontSize = 22, modifier = if (r == 0 && c == 0) Modifier.focusRequester(first) else Modifier) { onDigit(d.toString()) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (extra != null) Key(extra, width = 100.dp, fontSize = 22) { onDigit(extra) }
            else Key("⌫", width = 100.dp, fontSize = 20) { onBack() }
            Key("0", width = 100.dp, fontSize = 22) { onDigit("0") }
            if (extra != null) Key("⌫", width = 100.dp, fontSize = 20) { onBack() }
            else Key("OK", width = 100.dp, fontSize = 17, primary = true) { onOk() }
        }
        if (extra != null) DialogButton("Next", primary = true, modifier = Modifier.width(318.dp)) { onOk() }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConsoleChoice(title: String, sub: String, icon: Int?, modifier: Modifier = Modifier, width: Int = 200, subLines: Int = 1, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(6.dp).width(width.dp).height(170.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
            colors = ClickableSurfaceDefaults.colors(containerColor = Palette.Card, focusedContainerColor = Palette.Card),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
                if (icon != null) Icon(painterResource(icon), null, Modifier.size(34.dp), tint = Palette.Text)
                else Text("+", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.W300, color = Palette.Text)
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = Palette.Text, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = Palette.Text2, maxLines = subLines)
                }
            }
        }
        PsFocusRing(focused, 22.dp, inset = 6.dp)
    }
}
