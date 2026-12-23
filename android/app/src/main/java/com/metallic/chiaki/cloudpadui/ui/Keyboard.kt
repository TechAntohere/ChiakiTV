package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

private enum class KbLayout { ABC, SYMBOLS, ACCENTS }

/** Square letter keys; 11 per row plus the grid's padding gives the keyboard (and the search bar above it) its width. */
private val KEY_SIZE = 50.dp
val KEYBOARD_WIDTH = 50.dp * 11 + 16.dp

private val LayoutRows = mapOf(
    KbLayout.ABC to listOf("1234567890@", "qwertyuiop#", "asdfghjkl\"/", "zxcvbnm-_?!"),
    KbLayout.SYMBOLS to listOf("1234567890@", "!#$%&*()+=;", "~^[]{}<>|\\'", ".,:`\"/-_?!€"),
    KbLayout.ACCENTS to listOf("àáâäãåæçèéê", "ëìíîïñòóôöõ", "øœùúûüýÿßðþ", "ăâîșțąćęłńź")
)

/**
 * Floating on-screen keyboard in the PS5 style: a rounded panel (not docked), the typed text with its cursor on top,
 * an 11-column key grid with three layouts (ABC / @#: / à) and two function rows. D-pad + ✕ to type; controller
 * shortcuts: L2 shift, R3 accents, △ space, □ backspace, L1/R1 move the cursor, R2 / OPTIONS done, L3+R3 hide,
 * ○ / Back close (the caller's BackHandler).
 */
@Composable
fun OnScreenKeyboard(value: String, onChange: (String) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier,
                     onCursor: (Int) -> Unit = {}) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    var shift by remember { mutableStateOf(false) }
    var layout by remember { mutableStateOf(KbLayout.ABC) }
    var cursor by remember { mutableStateOf(value.length) }
    val c = cursor.coerceIn(0, value.length)
    LaunchedEffect(c) { onCursor(c) }
    // shift stays on (caps lock) until pressed again: it went off after one letter
    fun type(s: String) { onChange(value.substring(0, c) + s + value.substring(c)); cursor = c + s.length }
    fun back() { if (c > 0) { onChange(value.substring(0, c - 1) + value.substring(c)); cursor = c - 1 } }
    fun move(d: Int) { cursor = (c + d).coerceIn(0, value.length) }
    var l3 by remember { mutableStateOf(false) }
    var r3 by remember { mutableStateOf(false) }

    Column(
        modifier
            .width(KEYBOARD_WIDTH)
            .background(Color(0xFF2A2C31))
            .onPreviewKeyEvent { e ->
                val code = e.nativeKeyEvent.keyCode
                if (e.type == KeyEventType.KeyUp) {
                    if (code == android.view.KeyEvent.KEYCODE_BUTTON_THUMBL) l3 = false
                    if (code == android.view.KeyEvent.KEYCODE_BUTTON_THUMBR) { if (!l3) layout = if (layout == KbLayout.ACCENTS) KbLayout.ABC else KbLayout.ACCENTS; r3 = false }
                    return@onPreviewKeyEvent false
                }
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (code) {
                    android.view.KeyEvent.KEYCODE_BUTTON_X -> { back(); true }                       // □
                    android.view.KeyEvent.KEYCODE_BUTTON_Y -> { type(" "); true }                    // △
                    android.view.KeyEvent.KEYCODE_BUTTON_L2 -> { shift = !shift; true }
                    android.view.KeyEvent.KEYCODE_BUTTON_L1 -> { move(-1); true }
                    android.view.KeyEvent.KEYCODE_BUTTON_R1 -> { move(1); true }
                    android.view.KeyEvent.KEYCODE_BUTTON_R2, android.view.KeyEvent.KEYCODE_BUTTON_START -> { onDone(); true }
                    android.view.KeyEvent.KEYCODE_BUTTON_THUMBL -> { l3 = true; if (r3) onDone(); true }
                    android.view.KeyEvent.KEYCODE_BUTTON_THUMBR -> { r3 = true; if (l3) onDone(); true }
                    else -> false
                }
            }
    ) {
        // the search bar above shows the text and the cursor (onCursor)
        Column(Modifier.fillMaxWidth().background(Color(0xFF1E2024)).padding(8.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
            LayoutRows.getValue(layout).forEachIndexed { r, row ->
                Row {
                    row.forEachIndexed { i, ch ->
                        // the key shows what it types (all capitals typed lower case): the text's first letter a capital
                        // by itself, then lower case unless shift (L2) is on
                        val upper = shift || (c == 0 && layout == KbLayout.ABC)
                        val label = if (upper) ch.uppercaseChar().toString() else ch.toString()
                        FlatKey(label, Modifier.size(KEY_SIZE).then(if (r == 1 && i == 0) Modifier.focusRequester(first) else Modifier)) { type(label) }
                    }
                }
            }
        }
        // function rows
        Row(Modifier.fillMaxWidth().background(Color(0xFF34363C))) {
            FuncKey("⇧", "L2", Modifier.weight(1f), selected = shift) { shift = !shift }
            FuncKey("ABC", null, Modifier.weight(1f), selected = layout == KbLayout.ABC) { layout = KbLayout.ABC }
            FuncKey("@#:", null, Modifier.weight(1f), selected = layout == KbLayout.SYMBOLS) { layout = KbLayout.SYMBOLS }
            FuncKey("à", "R3", Modifier.weight(1f), selected = layout == KbLayout.ACCENTS) { layout = KbLayout.ACCENTS }
            FuncKey("␣", null, Modifier.weight(1.5f), hint = Ic.psTriangle) { type(" ") }
            FuncKey("⌫", null, Modifier.weight(1f), hint = Ic.psSquare) { back() }
        }
        Row(Modifier.fillMaxWidth().background(Color(0xFF2E3035))) {
            FuncKey("◀", "L1", Modifier.weight(1f)) { move(-1) }
            FuncKey("▶", "R1", Modifier.weight(1f)) { move(1) }
            FuncKey("•••", null, Modifier.weight(1f)) { onChange(""); cursor = 0 }
            FuncKey("Hide", "L3+R3", Modifier.weight(1f)) { onDone() }
            FuncKey("Done", "R2", Modifier.weight(1.5f), primary = true) { onDone() }
        }
    }
}

/** A key of the letter grid: no plate of its own, just the glyph; the PS ring marks focus. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FlatKey(label: String, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.fillMaxSize().padding(2.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(4.dp)),
            colors = fadeSurfaceColors(focused,
                containerColor = Color.Transparent, focusedContainerColor = Color(0x1FFFFFFF),
                contentColor = Palette.Text, focusedContentColor = Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(label, fontSize = 19.sp, fontWeight = if (focused) FontWeight.W600 else FontWeight.W400)   // PS5 FocusedKeytopFont: one step heavier, instantly
            }
        }
        PsFocusRing(focused, 6.dp, inset = 2.dp)
    }
}

/** A function-row cell (shift, layouts, space, backspace, cursor, done) with its controller shortcut in the corner. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FuncKey(label: String, shortcut: String?, modifier: Modifier, selected: Boolean = false, primary: Boolean = false,
                    hint: Int? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(modifier.height(44.dp), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.fillMaxSize().padding(1.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(0.dp)),
            colors = fadeSurfaceColors(focused,
                containerColor = if (primary) Color(0x14FFFFFF) else Color.Transparent,
                focusedContainerColor = Color(0x26FFFFFF),
                contentColor = Palette.Text, focusedContentColor = Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.fillMaxSize()) {
                // the PS5 swaps the key to its FocusedKeytopFont on focus, instantly: one weight step heavier (Medium -> Bold)
                Text(label, fontSize = if (label.length > 3) 15.sp else 17.sp, fontWeight = if (focused) FontWeight.W800 else FontWeight.W600, modifier = Modifier.align(Alignment.Center))
                if (selected) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).width(36.dp).height(2.dp).background(Palette.Text2))
                if (shortcut != null) Text(shortcut, fontSize = 9.sp, color = Palette.Text2, modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 5.dp))
                if (hint != null) Icon(painterResource(hint), null, Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 5.dp).size(9.dp), tint = Palette.Text2)
            }
        }
        PsFocusRing(focused, 4.dp, inset = 1.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun Key(
    label: String,
    modifier: Modifier = Modifier,
    width: Dp = 56.dp,
    fontSize: Int = 19,
    primary: Boolean = false,
    hint: Int? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(3.dp).width(width).height(48.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
            colors = fadeSurfaceColors(focused,
                containerColor = if (primary) Palette.Text else Palette.Card,
                focusedContainerColor = if (primary) Palette.Text else Color(0xFF34353B),
                contentColor = if (primary) Color.Black else Palette.Text,
                focusedContentColor = if (primary) Color.Black else Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                if (hint != null) {
                    Icon(painterResource(hint), null, Modifier.size(13.dp), tint = Palette.Text2)
                    Spacer(Modifier.width(7.dp))
                }
                Text(label, fontSize = fontSize.sp, fontWeight = FontWeight.W500)
            }
        }
        PsFocusRing(focused, 13.dp, inset = 3.dp)
    }
}
