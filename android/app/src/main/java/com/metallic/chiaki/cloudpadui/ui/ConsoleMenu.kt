package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.metallic.chiaki.cloudpadui.data.Console
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The colour the screen's selector ring takes, instead of its own white ([owner] is who set it: only it clears it).
 * A console waking from rest mode tints it as the connect screen's light goes: orange, then blue, then white.
 */
internal object SelectorTint {
    var color by mutableStateOf<Color?>(null)
    var owner: String? = null
    fun set(by: String, c: Color?) {
        if (c == null) { if (owner == by) { color = null; owner = null } }
        else { owner = by; color = c }
    }
}

/** The connect screen's light (Launch.kt ledState): rest mode, waking, on. */
internal val WakeOrange = Color(0xFFFF8A2A)
internal val WakeBlue = Color(0xFF3D86FF)
internal val WakeWhite = Color(0xFFEEF4FF)

/** Consoles told to wake from their menu: console id -> when (uptime ms). The card plays the colours from it. */
internal object ConsoleWake {
    val startedAt = mutableStateMapOf<String, Long>()
    fun start(id: String) { startedAt[id] = android.os.SystemClock.uptimeMillis() }
}

/**
 * Where a console is in its wake: 0 orange (sent, still in rest mode: held at least 0.9 s, as the connect screen
 * does), 1 blue (waking), 2 white (on: shown 1.2 s, then the selector's own look again). null: nothing going on.
 * Gives up after 90 s, or when the console is back in rest mode a while after the wake (it didn't wake).
 */
@Composable
internal fun wakePhase(c: Console): Int? {
    val started = ConsoleWake.startedAt[c.id]
    var phase by remember(c.id) { mutableStateOf<Int?>(null) }
    LaunchedEffect(started, c.status) {
        if (started == null) { phase = null; return@LaunchedEffect }
        fun since() = android.os.SystemClock.uptimeMillis() - started
        if (phase == null) phase = 0
        if (since() < 900) delay(900 - since())
        when {
            c.status == "ready" -> { phase = 2; delay(1200); ConsoleWake.startedAt.remove(c.id) }
            c.status == "standby" && since() > 6_000 -> ConsoleWake.startedAt.remove(c.id)
            else -> {
                phase = 1
                delay((90_000 - since()).coerceAtLeast(0))
                ConsoleWake.startedAt.remove(c.id)
            }
        }
    }
    return if (started == null) null else phase
}

/**
 * Debug "Preview: extra PS4 console": a PS4 in rest mode after your own consoles, to see how one looks. Its Wake from
 * rest mode plays the waking steps (about 5 s) without any console; connecting does nothing.
 */
internal object PreviewConsole {
    const val ID = "debug-preview-ps4"
    /** Debug "Play: rest mode wake" shows it too (until the app closes), with or without the switch */
    var shown by mutableStateOf(false)
    /** "Play: rest mode wake": the Remote Play tab selects it, then wakes it (counts up per press) */
    var demoTick by androidx.compose.runtime.mutableIntStateOf(0)
    private var status by mutableStateOf("standby")
    private var label by mutableStateOf("Rest mode")
    val console: Console
        get() = Console(id = ID, kind = "ps4", status = status, label = label, type = "PS4", name = "PS4-418",
            go = if (status == "standby") "Wake and connect" else "Connect", amb = 0xFF2A6BFF, linked = true)

    private val scope = kotlinx.coroutines.MainScope()
    private var job: kotlinx.coroutines.Job? = null
    /** in its own scope: switching tabs mid-wake mustn't leave it stuck "Waking" */
    fun wake() { job?.cancel(); job = scope.launch { steps() } }

    private suspend fun steps() {
        status = "connecting"; label = "Waking console"
        delay(3_500)
        label = "Console on · preparing"
        delay(1_500)
        status = "ready"; label = "Ready"
        delay(20_000)
        status = "standby"; label = "Rest mode"   // back to sleep, to try again
    }
}

/** A console card's menu (Options on the card): its actions beside it, in the side menu's popup look. */
@Composable
internal fun ConsoleMenuPopup(open: Boolean, offset: androidx.compose.ui.unit.IntOffset, fromRight: Boolean,
                              actions: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) {
    SidePopup(open, offset, onDismiss, origin = androidx.compose.ui.graphics.TransformOrigin(if (fromRight) 1f else 0f, 0f)) {
        PopupGlide {
            val first = remember { FocusRequester() }
            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
            Column(Modifier.width(CONSOLE_MENU_WIDTH).clip(RoundedCornerShape(16.dp)).background(Palette.Card)) {
                actions.forEachIndexed { i, (title, act) ->
                    Box(if (i == 0) Modifier.focusRequester(first) else Modifier) {
                        GoRow(title) { onDismiss(); act() }
                    }
                    if (i < actions.size - 1) Divider1()
                }
            }
        }
    }
}

internal val CONSOLE_MENU_WIDTH = 230.dp
