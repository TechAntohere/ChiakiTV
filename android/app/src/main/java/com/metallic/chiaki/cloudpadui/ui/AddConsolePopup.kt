package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.heightIn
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
    var typed by remember { mutableStateOf(false) }     // the address was entered by hand: saved with the console
    var lastPsn by remember { mutableStateOf(false) }   // "Try again" repeats the way that was chosen

    val phone = LocalPhone.current != null
    val wide = LocalPhone.current?.wide == true   // a phone held sideways: the text beside the keys
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).tap { }, contentAlignment = Alignment.Center) {
        Column(
            Modifier.popupCard(980.dp, 48.dp, 52.dp, phoneMax = if (wide && (step == Step.PIN || step == Step.IP)) 540.dp else 430.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // linking needs the PSN account id: say so up front instead of failing after the PIN
            if (!com.metallic.chiaki.cloudpadui.data.Accounts.signedIn) {
                val ok = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { ok.requestFocus() } }
                Title("Sign in first", if (phone) "Consoles are linked to your PlayStation account. Tap your picture, then your name and Add account."
                    else "Consoles are linked to your PlayStation account. Open the side menu with the " +
                    "PS button and choose your profile → Add account to sign in with a QR code.")
                Spacer(Modifier.height(byPhone(40.dp, 18.dp)))
                DialogButton("OK", primary = true, modifier = byPhone(Modifier.width(240.dp), Modifier.fillMaxWidth()).focusRequester(ok)) { onClose() }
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
                            Spacer(Modifier.height(byPhone(44.dp, 16.dp)))
                            val first = remember { FocusRequester() }
                            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                            // the consoles found, then the one to enter by hand
                            val rows = (0..found.size).chunked(if (phone) found.size + 1 else 4)
                            // a phone: one under the other. Else four to a row, scrolling from the third row on
                            Column(if (!phone && rows.size > 2) Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()) else Modifier,
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                for (row in rows) Choices {
                                    for (i in row) {
                                        val at = if (i == 0) Modifier.focusRequester(first) else Modifier
                                        val c = found.getOrNull(i)
                                        if (c == null) ConsoleChoice("Enter IP address", "Manual setup", null, at) { ip = ""; step = Step.IP }
                                        else ConsoleChoice(
                                            title = c.name,
                                            sub = when {
                                                c.host != null && c.psnDuid != null -> "On this network · PSN"
                                                c.psnDuid != null -> "On your PSN account"
                                                else -> "On this network"
                                            },
                                            icon = Ic.console(if (c.isPS5) "ps5" else "ps4"), modifier = at
                                        ) { typed = false; link(c) }
                                    }
                                }
                            }
                        }
                        Step.METHOD -> {
                            val c = target
                            Title("How do you want to link ${c?.name ?: "it"}?", "Found on your network and on your PSN account")
                            Spacer(Modifier.height(byPhone(44.dp, 16.dp)))
                            val first = remember { FocusRequester() }
                            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
                            Choices {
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
                            BesideKeys(wide, {
                            Title("Enter the IP address", "Find it on the console: Settings › Network › Connection Status")
                            Spacer(Modifier.height(byPhone(36.dp, 16.dp)))
                            EntryField(ip.ifEmpty { "192.168.0.…" }, placeholder = ip.isEmpty(), width = 420)
                            Spacer(Modifier.height(byPhone(18.dp, 12.dp)))
                            Row(byPhone(Modifier.width(300.dp), Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                // the console tags' glyphs, and the chosen one stays marked when focus moves to the number pad
                                DialogButton("PS5", primary = ipPs5, modifier = Modifier.weight(1f), icon = Ic.platform("PS5"), selected = ipPs5) { ipPs5 = true }
                                DialogButton("PS4", primary = !ipPs5, modifier = Modifier.weight(1f), icon = Ic.platform("PS4"), selected = !ipPs5) { ipPs5 = false }
                            }
                            if (!wide) Spacer(Modifier.height(byPhone(18.dp, 12.dp)))
                            }) {
                            NumberPad(extra = ".", onDigit = { if (ip.length < 15) ip += it }, onBack = { ip = ip.dropLast(1) }) {
                                if (ip.count { it == '.' } == 3 && ip.last().isDigit()) {
                                    target = AddableConsole(if (ipPs5) "PS5" else "PS4", ipPs5, ip, null); typed = true; pin = ""; step = Step.PIN
                                }
                            }
                            }
                        }
                        Step.PIN -> {
                            val c = target
                            BesideKeys(wide, {
                            Title("Enter the PIN",
                                if (c?.isPS5 != false) "On the PS5: Settings › System › Remote Play › Link Device"
                                else "On the PS4: Settings › Remote Play Connection Settings › Add Device")
                            Spacer(Modifier.height(byPhone(36.dp, 16.dp)))
                            Row(horizontalArrangement = Arrangement.spacedBy(byPhone(10.dp, 6.dp))) {
                                repeat(8) { i ->
                                    Box(
                                        (if (phone) Modifier.weight(1f).height(42.dp) else Modifier.width(54.dp).height(66.dp)).clip(RoundedCornerShape(byPhone(10.dp, 8.dp)))
                                            .background(if (i == pin.length) Color(0xFF34353B) else Palette.Card),
                                        contentAlignment = Alignment.Center
                                    ) { Text(pin.getOrNull(i)?.toString() ?: "", style = if (phone) phoneText(20f, 26f, 500) else MaterialTheme.typography.headlineMedium, color = Palette.Text) }
                                }
                            }
                            if (!wide) Spacer(Modifier.height(byPhone(28.dp, 14.dp)))
                            }) {
                            NumberPad(extra = null, onDigit = {
                                if (pin.length < 8) pin += it
                                if (pin.length == 8 && c?.host != null) { linker.startLan(c.name, c.host, c.isPS5, pin, typed); step = Step.STATUS }
                            }, onBack = { pin = pin.dropLast(1) }) {
                                if (pin.length == 8 && c?.host != null) { linker.startLan(c.name, c.host, c.isPS5, pin, typed); step = Step.STATUS }
                            }
                            }
                        }
                        Step.STATUS -> {
                            val s = linker.state
                            val first = remember { FocusRequester() }
                            LaunchedEffect(s) { runCatching { first.requestFocus() } }
                            when (s) {
                                is ConsoleLinker.State.Done -> {
                                    Title("${s.nickname} is ready", "You'll find it on the Remote Play tab")
                                    Spacer(Modifier.height(byPhone(40.dp, 18.dp)))
                                    DialogButton("Done", primary = true, modifier = byPhone(Modifier.width(240.dp), Modifier.fillMaxWidth()).focusRequester(first)) { onClose() }
                                }
                                is ConsoleLinker.State.Failed -> {
                                    Title("Couldn't link the console", s.message)
                                    Spacer(Modifier.height(byPhone(40.dp, 18.dp)))
                                    Row(byPhone(Modifier.width(480.dp), Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(byPhone(16.dp, 0.dp))) {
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
                                    Spacer(Modifier.height(byPhone(40.dp, 18.dp)))
                                    DialogButton("Cancel", primary = false, modifier = byPhone(Modifier.width(240.dp), Modifier.fillMaxWidth()).focusRequester(first)) { linker.reset(); step = Step.PICK }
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

/** The ways to go on: side by side, or one under the other on a phone. */
@Composable
private fun Choices(content: @Composable () -> Unit) {
    if (LocalPhone.current == null) Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) { content() }
    else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

/** [text] over [keys]; on a phone held sideways ([wide]) next to them. */
@Composable
private fun BesideKeys(wide: Boolean, text: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit, keys: @Composable () -> Unit) {
    if (wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, content = text); keys()
    } else { Column(horizontalAlignment = Alignment.CenterHorizontally, content = text); keys() }
}

@Composable
private fun Title(title: String, sub: String) {
    if (LocalPhone.current != null) {
        Text(title, style = phoneText(20f, 27f, 500).copy(textAlign = TextAlign.Center))
        if (sub.isNotBlank()) Text(sub, Modifier.padding(top = 5.dp), style = phoneText(14f, 20f, 400, Color(0xFFC4C7CC)).copy(textAlign = TextAlign.Center))
        return
    }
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
        byPhone(Modifier.width(width.dp).height(60.dp), Modifier.fillMaxWidth().height(48.dp)).clip(RoundedCornerShape(10.dp)).background(Palette.Card),
        contentAlignment = Alignment.Center
    ) { Text(text, style = if (LocalPhone.current != null) phoneText(18f, 24f, 500) else MaterialTheme.typography.headlineSmall, color = if (placeholder) Palette.Muted else Palette.Text) }
}

/** 3 x 4 number pad in the keyboard's style; [extra] is the bottom-left key ("." for IPs), else backspace. */
@Composable
internal fun NumberPad(extra: String?, onDigit: (String) -> Unit, onBack: () -> Unit, onOk: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    val keyW = byPhone(100.dp, if (LocalPhone.current?.wide == true) 62.dp else 90.dp)
    val gap = byPhone(6.dp, 2.dp)
    Column(verticalArrangement = Arrangement.spacedBy(gap), horizontalAlignment = Alignment.CenterHorizontally) {
        listOf("123", "456", "789").forEachIndexed { r, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                row.forEachIndexed { c, d ->
                    Key(d.toString(), width = keyW, fontSize = 22, modifier = if (r == 0 && c == 0) Modifier.focusRequester(first) else Modifier) { onDigit(d.toString()) }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            if (extra != null) Key(extra, width = keyW, fontSize = 22) { onDigit(extra) }
            else Key("⌫", width = keyW, fontSize = 20) { onBack() }
            Key("0", width = keyW, fontSize = 22) { onDigit("0") }
            if (extra != null) Key("⌫", width = keyW, fontSize = 20) { onBack() }
            else Key("OK", width = keyW, fontSize = 17, primary = true) { onOk() }
        }
        if (extra != null) DialogButton("Next", primary = true, modifier = Modifier.width(byPhone(318.dp, keyW * 3 + 22.dp))) { onOk() }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConsoleChoice(title: String, sub: String, icon: Int?, modifier: Modifier = Modifier, width: Int = 200, subLines: Int = 1, onClick: () -> Unit) {
    if (LocalPhone.current != null) {
        PhoneTap(onClick, modifier.fillMaxWidth(), corner = 14.dp, label = title, align = Alignment.CenterStart) { down ->
            Box(Modifier.matchParentSize().clip(RoundedCornerShape(14.dp)).background(if (down) Color(0xFF2B2C32) else Palette.Card).phoneEdge(14.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(painterResource(icon ?: com.pylux.stream.R.drawable.ic_add), null, Modifier.size(28.dp), tint = Color.White)
                Column(Modifier.weight(1f)) {
                    Text(title, style = phoneText(15f, 20f, 500), maxLines = 1)
                    Text(sub, style = phoneText(12.5f, 17f, 400, Palette.Text2), maxLines = subLines + 1)
                }
                Icon(painterResource(Ic.chevronRight), null, Modifier.size(13.dp), tint = Palette.Text2)
            }
        }
        return
    }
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
