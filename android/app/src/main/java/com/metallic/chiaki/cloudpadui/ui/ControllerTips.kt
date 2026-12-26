package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asAndroidBitmap
import android.app.Activity
import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.*
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/**
 * First-run controller tips: a few pages of "this button does that" in CloudPad's dialog style, shown once on Home
 * and again from Settings -> About -> Tips. ✕ / Next pages through, ○ or Skip closes. The last page tests the cloud
 * connection (ConnectionTestBody), as Settings › Cloud › Test connection does.
 */
object ControllerTips {
    private const val PREFS = "cloudpad_ui"
    private const val KEY_SEEN = "controller_tips_seen"

    /** The tips on screen now, and the screen they're over. */
    private var showing: android.app.Dialog? = null
    private var showingOn: Activity? = null

    /** Getting started isn't over: the tips are up, or were never finished or skipped. Nothing else may ask meanwhile. */
    fun pending(activity: Activity): Boolean =
        showing != null || !activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SEEN, false)

    /** [activity] is going away with the tips still up (Home restarting): they close without counting as seen, so the
     *  next Home shows them again. */
    fun abandon(activity: Activity) {
        if (showingOn !== activity) return
        val d = showing ?: return
        showing = null; showingOn = null
        d.setOnDismissListener(null)
        if (WindowCover.covered === activity.window.decorView) WindowCover.covered = null
        if (TriggerInput.used) com.metallic.chiaki.stream.ControllerTests.clearTriggers()
        runCatching { d.dismiss() }
    }

    /** Shows the tips the first time only. Returns whether they were shown; [onClosed] runs when they close.
     *  [includeBluetooth]: a last page explaining the Bluetooth ("Nearby devices") permission asked for next. */
    fun showOnce(activity: Activity, includeBluetooth: Boolean = false, onClosed: () -> Unit = {}): Boolean {
        val p = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_SEEN, false)) return false
        show(activity, includeBluetooth, onClosed)
        return true
    }

    fun show(activity: Activity, includeBluetooth: Boolean = false, onClosed: () -> Unit = {}) {
        TriggerInput.reset()
        // Home's endless animations wait under the tips (WindowCover): two windows drawing every frame lagged
        val under = activity.window.decorView
        WindowCover.covered = under
        val d = object : com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity) {
            // the trigger page shows how far L2 / R2 are pressed: the triggers' axes arrive here, not in Compose
            override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
                TriggerInput.onMotion(ev)
                return super.dispatchGenericMotionEvent(ev)
            }
            // the trigger page: L1 / R1 step through L2 / Both / R2
            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                val bumper = TriggerInput.onBumper
                val code = com.metallic.chiaki.cloudpadui.data.PadInput.normalize(event).keyCode
                if (bumper != null && (code == android.view.KeyEvent.KEYCODE_BUTTON_L1 || code == android.view.KeyEvent.KEYCODE_BUTTON_R1)) {
                    val down = event.action == android.view.KeyEvent.ACTION_DOWN
                    if (code == android.view.KeyEvent.KEYCODE_BUTTON_L1) TriggerInput.l1 = down else TriggerInput.r1 = down
                    if (down && event.repeatCount == 0)
                        bumper(if (code == android.view.KeyEvent.KEYCODE_BUTTON_L1) -1 else 1)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        val view = ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                        if (LocalPhone.current != null) PhoneTips(PHONE_PAGES + (if (includeBluetooth) listOf(BLUETOOTH_PAGE) else emptyList()), onDone = { d.dismiss() })
                        else TipsPanel(if (includeBluetooth) PAGES + BLUETOOTH_PAGE else PAGES, onDone = { d.dismiss() })
                    }
                } }
            }
        }
        d.setContentView(view)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setDimAmount(0f)
            setWindowAnimations(com.pylux.stream.R.style.PopupFade)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowInsetsControllerCompat(this, decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            PhoneUi.bars(this)
        }
        d.setCancelable(true)
        d.setOnDismissListener {
            showing = null; showingOn = null
            // seen once finished or skipped, not as they open: leaving half way lost them for good
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SEEN, true).apply()
            if (WindowCover.covered === under) WindowCover.covered = null
            // the trigger page's effect comes off the pads with the tips
            if (TriggerInput.used) com.metallic.chiaki.stream.ControllerTests.clearTriggers()
            onClosed()
        }
        showing = d; showingOn = activity
        d.show()
    }
}

/** A button on the pad: a PlayStation face-button glyph, or a short label (L1, R1, PS). */
private sealed class Key {
    class Glyph(val res: Int) : Key()
    class Label(val text: String) : Key()
}

private class Tip(val keys: List<Key>, val text: String)
private class Page(val title: String, val intro: String?, val tips: List<Tip>)

/** "Try the triggers": no tips, its own page (TriggerPage). Declared before PAGES, which holds it (top-level vals
 *  initialise in file order). */
private val TRIGGER_PAGE = Page("Try the triggers", "Pick an effect and press the trigger to feel it.", emptyList())

private val PAGES = listOf(
    Page("Welcome to Chiaki TV", "Everything works with your controller. Here's what the buttons do.", listOf(
        Tip(listOf(Key.Glyph(Ic.psCross)), "Select"),
        Tip(listOf(Key.Glyph(Ic.psCircle)), "Back"),
        Tip(listOf(Key.Label("PS")), "Side menu: profiles, controllers and settings"),
        Tip(listOf(Key.Label("Help")), "Something not working? Settings › About › Report a problem saves the logs to send to the developer"),
    )),
    Page("Home", "Your consoles, trophies, friends, controllers, last game and wishlist at a glance.", listOf(
        Tip(listOf(Key.Label("L1"), Key.Label("R1")), "Switch between Home, Remote Play and Cloud"),
        Tip(listOf(Key.Label("Hold"), Key.Glyph(Ic.psCross)), "Move a widget: hold ✕ on it, move it left or right, then press ✕"),
        Tip(listOf(Key.Glyph(Ic.psCross)), "Trophies shows every game's trophies, Recently Played that game's, Wishlist opens the store"),
        Tip(listOf(Key.Label("Settings")), "Settings › Home: the background, the widgets' order and the tab the app opens on"),
    )),
    Page("Cloud library", null, listOf(
        Tip(listOf(Key.Glyph(Ic.psTriangle)), "Search your cloud games"),
        Tip(listOf(Key.Label("L1"), Key.Label("R1")), "All, your games or PS Plus"),
    )),
    Page("While streaming", null, listOf(
        Tip(listOf(Key.Label("PS")), "Open the stream menu: close the stream, trophies, controllers and picture quality"),
        Tip(listOf(Key.Label("PS")), "Press it again to go back to your game"),
        Tip(listOf(Key.Label("PS")), "Remote Play with \"PS button while streaming\" set to Console: press or hold goes to the " +
            "console, double-press opens the stream menu"),
        Tip(listOf(Key.Glyph(Ic.clock)), "Cloud streams end after 20 minutes without input. You're warned at 10 and 19 minutes; " +
            "any button keeps playing"),
    )),
    Page("Stream menu", null, listOf(
        Tip(listOf(Key.Glyph(Ic.cloud)), "PS Now PS4 games: upload, download or delete the game's saved data"),
        Tip(listOf(Key.Label("3D")), "PS5 Remote Play: switch between Stereo and 3D Audio while you play. Best on headphones"),
        Tip(listOf(Key.Glyph(Ic.trophy)), "Cloud games: the trophies of the game you're playing"),
    )),
    Page("Controllers and co-op", null, listOf(
        Tip(listOf(Key.Label("Volume")), "Every controller has its own speaker and headphone volume, on its card in the stream menu"),
        Tip(listOf(Key.Glyph(Ic.ctlRemap)), "Vibration, trigger effects and button remapping are on the same card"),
        Tip(listOf(Key.Glyph(Ic.gamepad)), "Co-op: connect a second controller and press a button on it during the stream to " +
            "join as Player 2. Works on Remote Play and cloud"),
        Tip(listOf(Key.Glyph(Ic.friends)), "Remote Play: assign the controller to your friend's account in the side menu " +
            "(Assign controllers) to play as them; the account has to be on the PS5. On cloud they join without a PSN account for now"),
    )),
    Page("Wireless DualSense Features", "Over Bluetooth, straight to the controller:", listOf(
        Tip(listOf(Key.Glyph(Ic.ctlSpeaker)), "Game sound from the controller's speaker"),
        Tip(listOf(Key.Glyph(Ic.ctlHeadphones)), "Headphones in the controller's jack, with their own volume"),
        Tip(listOf(Key.Glyph(Ic.ctlVibration)), "HD haptics, as on the console"),
        Tip(listOf(Key.Glyph(Ic.ctlTrigger)), "Adaptive trigger effects in L2 and R2"),
        Tip(listOf(Key.Glyph(Ic.ctlLightbar)), "Lightbar colour and player lights; battery in the side menu"),
    )),
    TRIGGER_PAGE,
    Page("Typing", null, listOf(
        Tip(listOf(Key.Glyph(Ic.psSquare)), "Delete"),
        Tip(listOf(Key.Glyph(Ic.psTriangle)), "Space"),
        Tip(listOf(Key.Label("L1"), Key.Label("R1")), "Move the cursor"),
        Tip(listOf(Key.Label("L2")), "Shift"),
        Tip(listOf(Key.Label("R3")), "Accents"),
        Tip(listOf(Key.Label("R2")), "Done"),
    )),
)

/** Getting started, Android 12+: the permission the DualSense features need, explained before Android asks for it. */
private val BLUETOOTH_PAGE = Page("Your DualSense",
    "Chiaki TV talks to your DualSense directly over Bluetooth. Android asks next to allow \"Nearby devices\" — " +
        "allow it to get these:", listOf(
        Tip(listOf(Key.Glyph(Ic.ctlSpeaker)), "Game sound from the controller's speaker and headphone jack"),
        Tip(listOf(Key.Glyph(Ic.ctlVibration)), "HD rumble and adaptive triggers"),
        Tip(listOf(Key.Glyph(Ic.ctlLightbar)), "Lightbar colour, player lights and battery"),
    ))

/** On a phone: how the screens work by touch, then the pages about streaming and the controller. */
private val PHONE_PAGES = listOf(
    Page("Welcome to Chiaki TV", "Everything works by touch, and with your controller once it's connected.", listOf(
        Tip(listOf(Key.Label("Tap")), "Your picture, top right: profiles, friends, controllers and settings"),
        Tip(listOf(Key.Label("Tap")), "A game on Home to play it. On Cloud, a game to bring it up, then Stream"),
        Tip(listOf(Key.Label("Hold")), "A cloud game to remove it from the list, a console to wake or remove it"),
        Tip(listOf(Key.Label("Turn")), "Hold the phone sideways for one row of games over the full art"),
    )),
    Page("With a controller", null, listOf(
        Tip(listOf(Key.Glyph(Ic.psCross)), "Select"),
        Tip(listOf(Key.Glyph(Ic.psCircle)), "Back"),
        Tip(listOf(Key.Label("L1"), Key.Label("R1")), "Switch between Home, Remote Play and Cloud"),
        Tip(listOf(Key.Glyph(Ic.psTriangle)), "Search your cloud games"),
        Tip(listOf(Key.Label("PS")), "Side menu here, stream menu while you play"),
    )),
) + PAGES.filter { it.title == "While streaming" || it.title == "Controllers and co-op" || it.title == "Wireless DualSense Features" || it === TRIGGER_PAGE }

/** The tips on a phone: one page at a time in a card, the controller over the ones about its buttons. */
@Composable
private fun PhoneTips(pages: List<Page>, onDone: () -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    val onTest = index == pages.size
    val context = androidx.compose.ui.platform.LocalContext.current
    val test = remember { ConnectionTestUi(context) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(onTest) { if (onTest && test.result == null && !test.running) test.start(scope) }
    val next = remember { FocusRequester() }
    LaunchedEffect(index, test.running, PhoneUi.touching) { if (!PhoneUi.touching) runCatching { next.requestFocus() } }
    val page = pages.getOrNull(index)
    val withPad = page != null && page.tips.any { buttonsOf(it).isNotEmpty() }
    // the tip pointed at, in turn
    var active by remember { mutableIntStateOf(0) }
    LaunchedEffect(index) { active = 0; val n = page?.tips?.size ?: 0; while (n > 1 && withPad) { kotlinx.coroutines.delay(2500); active = (active + 1) % n } }
    androidx.activity.compose.BackHandler(index > 0) { index-- }
    val wide = LocalPhone.current?.wide == true
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(Modifier.popupCard(430.dp, phoneMax = if (wide) 760.dp else 430.dp, scroll = false)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(page?.title ?: "Test your connection", Modifier.weight(1f), style = phoneText(20f, 27f, 500))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { repeat(pages.size + 1) { i ->
                    Box(Modifier.size(6.dp).clip(RoundedCornerShape(50)).background(if (i == index) Palette.Text else Color(0x40FFFFFF))) } }
            }
            val pad: @Composable () -> Unit = {
                val points = page?.tips?.getOrNull(active)?.let(::buttonsOf).orEmpty().mapNotNull { FRONT_POINTS[it] }
                androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.tips_front_white), "DualSense", contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    modifier = Modifier.width(210.dp).aspectRatio(1250f / 881f).drawWithContent {
                        drawContent()
                        points.forEach { p -> val at = Offset(p.x * size.width, p.y * size.height)
                            drawCircle(Color(0x33FFFFFF), 13.dp.toPx(), at); drawCircle(Color.White, 10.dp.toPx(), at, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx())) }
                    })
            }
            val body: @Composable (Modifier) -> Unit = { m ->
                if (page == null) Box(m.padding(top = 10.dp)) { ConnectionTestBody(test, intro = test.result == null) }
                else if (page === TRIGGER_PAGE) PhoneTriggerPage(wide, m.padding(top = 8.dp))
                else Column(m.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(if (wide) 2.dp else 6.dp)) {
                    page.intro?.let { Text(it, Modifier.padding(bottom = 4.dp), style = phoneText(14f, 20f, 400, Palette.Text2)) }
                    val keysW = page.tips.maxOf { t -> t.keys.sumOf { keyWidth(it).toDouble() } + 6.0 * (t.keys.size - 1) }.dp + 12.dp
                    page.tips.forEachIndexed { i, tip ->
                        Row(Modifier.fillMaxWidth().padding(vertical = if (wide) 3.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.width(keysW), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) { tip.keys.forEach { KeyChip(it, withPad && i == active) } }
                            Text(tip.text, style = phoneText(14f, 19f))
                        }
                    }
                }
            }
            // only the page scrolls, when it's taller than the screen has room for: the buttons are always there
            val pageScroll = remember(index) { androidx.compose.foundation.ScrollState(0) }
            Column(Modifier.weight(1f, fill = false).verticalScroll(pageScroll)) {
            if (withPad && wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) { body(Modifier.weight(1f)); pad() }
            else { if (withPad) Box(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), contentAlignment = Alignment.Center) { pad() }; body(Modifier.fillMaxWidth()) }
            }
            Row(Modifier.padding(top = if (wide) 12.dp else 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PhoneButton(when { !onTest || test.running -> "Skip"; else -> "Test again" }, Modifier.weight(1f)) {
                    if (!onTest) onDone() else if (test.running) { test.cancel(); onDone() } else test.start(scope) }
                PhoneButton(when { !onTest -> "Next"; test.running -> "Testing…"; else -> "Got it" }, Modifier.weight(1f).focusRequester(next), solid = true) {
                    if (!onTest) index++ else if (!test.running) onDone() }
            }
        }
    }
}

/** "Try the triggers" on a phone: the controller from above, its triggers and bars following yours, and the effect's choices
 *  (beside it held sideways, under it upright). */
@Composable
private fun PhoneTriggerPage(wide: Boolean, modifier: Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val t = remember { TriggerTry() }
    DisposableEffect(Unit) {
        TriggerInput.used = true
        TriggerInput.onBumper = { d -> t.side = SIDE_ORDER[(SIDE_ORDER.indexOf(t.side) + d).coerceIn(0, 2)] }
        // leaving the page takes the effect off
        onDispose { TriggerInput.onBumper = null; com.metallic.chiaki.stream.ControllerTests.clearTriggers() }
    }
    LaunchedEffect(Unit) {
        launch {
            while (true) {
                t.hasPad = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.metallic.chiaki.stream.ControllerTests.hasPad(context)
                }
                kotlinx.coroutines.delay(1000)
            }
        }
        snapshotFlow { listOf(t.side, t.mode, t.vals.toMap(), t.hasPad) }.collect { t.send(context) }
    }
    val look: @Composable (Modifier) -> Unit = { m ->
        Column(m, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TopTriggers(Modifier, 230.dp)
            PressBar("L2", { TriggerInput.l2 }, t.side != 1)
            PressBar("R2", { TriggerInput.r2 }, t.side != 0)
            Text(if (t.hasPad) TRIGGER_PAGE.intro.orEmpty() else "Connect a DualSense over Bluetooth to feel the effects.",
                style = phoneText(12.5f, 17f, 400, Palette.Text2), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
    val choices: @Composable (Modifier) -> Unit = { m ->
        Column(m) {
            Row { SIDE_ORDER.forEach { i -> TryChip(listOf("L2", "R2", "Both")[i], t.side == i, true, Modifier.weight(1f)) { t.side = i } } }
            // four across don't fit held upright
            TRY_MODES.indices.chunked(if (wide) 4 else 2).forEach { row ->
                Row { row.forEach { i -> TryChip(TRY_MODES[i].label, t.mode == i, true, Modifier.weight(1f)) { t.pickMode(i) } } }
            }
            // always three rows' room: the card keeps its height whatever the mode
            val ps = TRY_MODES[t.mode].params
            for (k in 0 until 3) { val p = ps.getOrNull(k); if (p != null) TrySlider(p, t, true) else Spacer(Modifier.height(44.dp)) }
        }
    }
    if (wide) Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) { choices(Modifier.weight(1f)); look(Modifier.width(250.dp)) }
    else Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) { look(Modifier.fillMaxWidth()); choices(Modifier.fillMaxWidth()) }
}

/** The card's tips column (the controller has the rest of the card, on the right). */
private val TIPS_W = 520.dp
/** The controller drawing's width in the card (its height follows the art: 1467 x 816). */
private val PAD_W = 400.dp

/** The tips' buttons and the controller's parts on its drawing (the Gamepad Asset Pack's DualSense layout, MIT, by
 *  AL2009man: triggers and sticks included), as fractions of the art's 1467 x 816. */
private val PAD_POINTS = mapOf(
    "cross" to Offset(1203f, 520f), "circle" to Offset(1316f, 428f), "triangle" to Offset(1209f, 337f),
    "square" to Offset(1095f, 430f), "ps" to Offset(737f, 578f), "l1" to Offset(262f, 150f), "r1" to Offset(1208f, 150f),
    "l2" to Offset(265f, 52f), "r2" to Offset(1203f, 52f), "r3" to Offset(973f, 633f),
    // the wireless features page: the speaker grille, the headphone jack, the grips (haptics), the lightbar's strips
    "speaker" to Offset(736f, 508f), "jack" to Offset(737f, 652f), "grip_l" to Offset(140f, 640f), "grip_r" to Offset(1327f, 640f),
    "light_l" to Offset(432f, 330f), "light_r" to Offset(1038f, 330f),
).mapValues { (_, p) -> Offset(p.x / 1467f, p.y / 816f) }

/** The same parts on the front render (DualSense-front-traced, 1250 x 881): for pages with no bumper or trigger on them. */
private val FRONT_POINTS = mapOf(
    "cross" to Offset(1022f, 288f), "circle" to Offset(1113f, 200f), "triangle" to Offset(1017f, 113f),
    "square" to Offset(927f, 200f), "ps" to Offset(625f, 358f), "r3" to Offset(836f, 345f),
    // the bumpers show along its top edge
    "l1" to Offset(243f, 16f), "r1" to Offset(1008f, 16f),
    "speaker" to Offset(624f, 290f), "jack" to Offset(625f, 539f), "grip_l" to Offset(105f, 640f), "grip_r" to Offset(1145f, 640f),
    "light_l" to Offset(377f, 120f), "light_r" to Offset(873f, 120f),
).mapValues { (_, p) -> Offset(p.x / 1250f, p.y / 881f) }

/** The top view only while the tip pointed at is on a trigger (they don't show from the front, the bumpers do); the
 *  front render otherwise. It changes with the tip, so a page mixing both fades between them. */
private val TOP_KEYS = setOf("l2", "r2")

/** How a line reaches each button: from above (bumpers, triggers), round the controller's right side (face buttons),
 *  or in from its left (the PS button sits low in the middle: from the left, under the sticks' level). */
private fun routeOf(button: String) = when (button) {
    "l1", "r1", "l2", "r2", "light_l", "light_r", "speaker" -> "top"
    // the grips: both from under the controller, one line rising into each (they went round opposite sides)
    // Cross and Square too: from the right, Square's line ran through Circle, and from above either crosses R1 / Options
    "ps", "jack", "grip_l", "grip_r", "cross", "square", "r3" -> "bottom"
    else -> "right"
}

/** How far right of a part's centre its line comes up (fraction of the art's width): Square's runs just right of the
 *  right stick's ring, which its centre line grazed. */
private val ENTRY_DX = mapOf("square" to 16f / 1467f)

/** A tip's keys as buttons on the controller (labels like "Help" or "Settings" aren't one: no line for them). */
private fun buttonsOf(tip: Tip): List<String> = tip.keys.flatMap { k ->
    when (k) {
        is Key.Glyph -> when (k.res) {
            Ic.psCross -> listOf("cross"); Ic.psCircle -> listOf("circle"); Ic.psTriangle -> listOf("triangle")
            Ic.psSquare -> listOf("square")
            // the controller card's feature icons point at the parts that do them
            Ic.ctlSpeaker -> listOf("speaker"); Ic.ctlHeadphones -> listOf("jack")
            Ic.ctlVibration -> listOf("grip_l", "grip_r"); Ic.ctlTrigger -> listOf("l2", "r2")
            Ic.ctlLightbar -> listOf("light_l", "light_r")
            else -> emptyList()
        }
        is Key.Label -> when (k.text) {
            "PS" -> listOf("ps"); "L1" -> listOf("l1"); "R1" -> listOf("r1"); "L2" -> listOf("l2"); "R2" -> listOf("r2")
            "R3" -> listOf("r3")
            "Lights" -> listOf("light_l", "light_r")
            else -> emptyList()
        }
    }
}.distinct()

/** The connected DualSense's colour as one of the drawing's six (others: white for now; camo comes later). */
private fun padArt(): Int = padArtOf(padColor())

/** The DualSense from the front with its light bar dark ([PadFront] lights it), in the shell colour [name] (as the controller gives it; unknown ones: white). */
internal fun padFrontOf(name: String?): Int = when (shellOf(name)) {
    "black" -> com.pylux.stream.R.drawable.pad_front_black
    "red" -> com.pylux.stream.R.drawable.pad_front_red
    "pink" -> com.pylux.stream.R.drawable.pad_front_pink
    "purple" -> com.pylux.stream.R.drawable.pad_front_purple
    "blue" -> com.pylux.stream.R.drawable.pad_front_blue
    else -> com.pylux.stream.R.drawable.pad_front_white
}

/** The DualSense from above, in the shell colour [name]. */
private fun padArtOf(name: String?): Int = when (shellOf(name)) {
    "black" -> com.pylux.stream.R.drawable.tips_ds_black
    "red" -> com.pylux.stream.R.drawable.tips_ds_red
    "pink" -> com.pylux.stream.R.drawable.tips_ds_pink
    "purple" -> com.pylux.stream.R.drawable.tips_ds_purple
    "blue" -> com.pylux.stream.R.drawable.tips_ds_blue
    else -> com.pylux.stream.R.drawable.tips_ds_white
}

private fun padColor(): String {
    return shellOf(com.metallic.chiaki.cloudpadui.data.ControllerDevices.lastDualSense?.shellColorName)
}

private fun shellOf(name: String?): String {
    val c = name?.lowercase().orEmpty()
    return listOf("black", "red", "pink", "purple", "blue").firstOrNull { it in c } ?: "white"
}

/** The top view split for Both (pack layers): the body with the triggers cut out, and L2 / R2 on their own. */
private class TopArt(val base: Int, val l1: Int, val r1: Int, val lip: Int)
private fun topLayers(): TopArt = when (padColor()) {
    "black" -> TopArt(com.pylux.stream.R.drawable.tips_top_black_base, com.pylux.stream.R.drawable.tips_top_black_l1, com.pylux.stream.R.drawable.tips_top_black_r1, com.pylux.stream.R.drawable.tips_top_black_lip)
    "red" -> TopArt(com.pylux.stream.R.drawable.tips_top_red_base, com.pylux.stream.R.drawable.tips_top_red_l1, com.pylux.stream.R.drawable.tips_top_red_r1, com.pylux.stream.R.drawable.tips_top_red_lip)
    "pink" -> TopArt(com.pylux.stream.R.drawable.tips_top_pink_base, com.pylux.stream.R.drawable.tips_top_pink_l1, com.pylux.stream.R.drawable.tips_top_pink_r1, com.pylux.stream.R.drawable.tips_top_pink_lip)
    "purple" -> TopArt(com.pylux.stream.R.drawable.tips_top_purple_base, com.pylux.stream.R.drawable.tips_top_purple_l1, com.pylux.stream.R.drawable.tips_top_purple_r1, com.pylux.stream.R.drawable.tips_top_purple_lip)
    "blue" -> TopArt(com.pylux.stream.R.drawable.tips_top_blue_base, com.pylux.stream.R.drawable.tips_top_blue_l1, com.pylux.stream.R.drawable.tips_top_blue_r1, com.pylux.stream.R.drawable.tips_top_blue_lip)
    else -> TopArt(com.pylux.stream.R.drawable.tips_top_white_base, com.pylux.stream.R.drawable.tips_top_white_l1, com.pylux.stream.R.drawable.tips_top_white_r1, com.pylux.stream.R.drawable.tips_top_white_lip)
}

@Composable
private fun TipsPanel(pages: List<Page>, onDone: () -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    // the last page is the cloud connection test, after the tips
    val pageCount = pages.size + 1
    val testIndex = pages.size
    val onTest = index == testIndex
    val context = androidx.compose.ui.platform.LocalContext.current
    val test = remember { ConnectionTestUi(context) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(onTest) { if (onTest && test.result == null && !test.running) test.start(scope) }
    val next = remember { FocusRequester() }
    LaunchedEffect(index, test.running) { runCatching { next.requestFocus() } }
    // the tip being pointed at: each page's tips in turn, ~2.5 s each
    var active by remember { mutableIntStateOf(0) }
    LaunchedEffect(index) {
        active = 0
        val n = pages.getOrNull(index)?.tips?.size ?: return@LaunchedEffect
        while (n > 1) { kotlinx.coroutines.delay(2500); active = (active + 1) % n }
    }
    // where the current page's rows and the controller are, in the card (for the lines)
    // kept per page ("page:tip"): cleared on a page change, after the rows had already reported, nothing was left to
    // draw a line from
    val rows = remember { mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>() }
    var padRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var frontRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var cardOrigin by remember { mutableStateOf(Offset.Zero) }
    val tip = pages.getOrNull(index)?.tips?.getOrNull(active)
    val targets = tip?.let(::buttonsOf).orEmpty()
    // the line and glow fade in for each tip
    val lineIn = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(index, active) { lineIn.snapTo(0f); lineIn.animateTo(1f, androidx.compose.animation.core.tween(260)) }
    val art = remember { padArt() }
    // a page with nothing on the controller (and the connection test): the card narrows to the tips, same height; its
    // edge sweeps over the controller, which stays where it is
    val padPage = !onTest && pages.getOrNull(index)?.tips?.any { buttonsOf(it).isNotEmpty() } == true
    // the trigger page: the card stays wide, the side close-up instead of the front drawing
    val onTrigger = pages.getOrNull(index) === TRIGGER_PAGE
    val tryT = remember { TriggerTry() }
    // L1 / R1 on the trigger page: L2 / Both / R2 in the chips' order
    DisposableEffect(onTrigger) {
        TriggerInput.onBumper = if (onTrigger) ({ d: Int -> tryT.side = SIDE_ORDER[(SIDE_ORDER.indexOf(tryT.side) + d).coerceIn(0, 2)] }) else null
        onDispose { TriggerInput.onBumper = null }
    }
    val frontView = padPage && targets.none { it in TOP_KEYS }
    val frontK by androidx.compose.animation.core.animateFloatAsState(if (frontView) 1f else 0f,
        androidx.compose.animation.core.tween(320), label = "tipsFront")
    LaunchedEffect(onTrigger) {
        if (!onTrigger) return@LaunchedEffect
        TriggerInput.used = true
        // whether a DualSense is there to feel it (the note shows otherwise); polled, pads come and go
        launch {
            while (true) {
                // off the main thread: it hashes every paired Bluetooth address (a hitch each second while scrolling)
                tryT.hasPad = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.metallic.chiaki.stream.ControllerTests.hasPad(context)
                }
                kotlinx.coroutines.delay(1000)
            }
        }
        // every change goes to the pads live (and again when a pad shows up)
        snapshotFlow { listOf(tryT.side, tryT.mode, tryT.vals.toMap(), tryT.hasPad) }.collect { tryT.send(context) }
    }
    // leaving the page takes the effect off
    DisposableEffect(onTrigger) { onDispose { if (onTrigger) com.metallic.chiaki.stream.ControllerTests.clearTriggers() } }
    val sideK by androidx.compose.animation.core.animateFloatAsState(if (onTrigger) 1f else 0f,
        androidx.compose.animation.core.tween(320), label = "tipsSide")
    val cardW by androidx.compose.animation.core.animateDpAsState(if (padPage || onTrigger) 1120.dp else 600.dp,
        androidx.compose.animation.core.tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "tipsCardW")
    val padK by androidx.compose.animation.core.animateFloatAsState(if (padPage) 1f else 0f,
        androidx.compose.animation.core.tween(320), label = "tipsPad")
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Box(Modifier.width(cardW).background(Palette.Bg).clipToBounds().onGloballyPositioned { cardOrigin = it.boundsInRoot().topLeft }) {
            Column(
                Modifier.padding(horizontal = 40.dp, vertical = 36.dp).width(TIPS_W),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Every page in the same card size: all pages are laid out on top of each other and only the current one
                // is drawn, so the card takes the tallest page's height and never resizes as you page through
                Box {
                    // the old page goes at once and the new one fades in (they share a card, so nothing moves)
                    val pageIn = remember(index) { androidx.compose.animation.core.Animatable(if (index == 0) 1f else 0f) }
                    LaunchedEffect(pageIn) { pageIn.animateTo(1f, androidx.compose.animation.core.tween(220)) }
                    fun Modifier.shownAt(i: Int) = graphicsLayer { alpha = if (i == index) pageIn.value else 0f }
                        .then(if (i == index) Modifier else Modifier.clearAndSetSemantics {})
                    pages.forEachIndexed { i, p ->
                        if (p === TRIGGER_PAGE) TriggerPage(tryT, interactive = i == index, Modifier.shownAt(i))
                        else TipsPage(p, if (i == index) active else -1, Modifier.shownAt(i),
                            onRow = if (i == index) { r, rect -> rows["$i:$r"] = rect.translate(-cardOrigin) } else null)
                    }
                    // never drawn: makes the card at least as tall as the test page needs
                    Column(Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        PageHeader("Test your connection")
                        ConnectionTestBody(test, intro = true)
                    }
                    // the test page fills the card (sized by the longest tip) and centres the test in the room under its
                    // title: laid out from the top, it sat high with an empty band below
                    Column(Modifier.matchParentSize().shownAt(testIndex), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        PageHeader("Test your connection")
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            ConnectionTestBody(test, intro = test.result == null)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    when {
                        !onTest -> {
                            DialogButton("Next", primary = true, modifier = Modifier.weight(1f).focusRequester(next)) { index++ }
                            DialogButton("Skip", primary = false, modifier = Modifier.weight(1f), onClick = onDone)
                        }
                        test.running -> {
                            DialogButton("Testing…", primary = true, modifier = Modifier.weight(1f).focusRequester(next)) {}
                            DialogButton("Skip", primary = false, modifier = Modifier.weight(1f)) { test.cancel(); onDone() }
                        }
                        else -> {
                            DialogButton("Got it", primary = true, modifier = Modifier.weight(1f).focusRequester(next), onClick = onDone)
                            DialogButton("Test again", primary = false, modifier = Modifier.weight(1f)) { test.start(scope) }
                        }
                    }
                }
            }
            // the page dots: the card's top-right corner, level with the title
            Row(Modifier.align(Alignment.TopEnd).padding(top = 50.dp, end = 40.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(pageCount) { i ->
                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(50))
                        .background(if (i == index) Palette.Text else Color(0x40FFFFFF)))
                }
            }
            // the controller, in your DualSense's colour: low in the right column, room above it for the lines
            androidx.compose.foundation.Image(painterResource(art), "DualSense", contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 1120.dp - 48.dp - PAD_W, bottom = 44.dp)
                    .requiredWidth(PAD_W).aspectRatio(1467f / 816f).graphicsLayer { alpha = padK * (1f - frontK) }
                    .onGloballyPositioned { padRect = it.boundsInRoot().translate(-cardOrigin) })
            // the front render, where no bumper or trigger is pointed at (white only for now)
            androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.tips_front_white), "DualSense",
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 1120.dp - 48.dp - PAD_W, bottom = 44.dp)
                    .requiredWidth(PAD_W).aspectRatio(1250f / 881f).graphicsLayer { alpha = padK * frontK }
                    .onGloballyPositioned { frontRect = it.boundsInRoot().translate(-cardOrigin) })
            // the trigger page's right column: the side close-up, its trigger following yours, and both triggers' travel
            if (sideK > 0f) Box(Modifier.matchParentSize().padding(start = 40.dp + TIPS_W + 40.dp).graphicsLayer { alpha = sideK }) {
                // Both: the top view (both triggers in it) instead of one side
                val bothK by androidx.compose.animation.core.animateFloatAsState(if (tryT.side == 2) 1f else 0f,
                    androidx.compose.animation.core.tween(260), label = "tipsBoth")
                TriggerArt(tryT, Modifier.padding(top = ART_TOP).graphicsLayer { alpha = 1f - bothK })
                TopTriggers(Modifier.align(Alignment.TopCenter).padding(top = 110.dp, end = 48.dp).graphicsLayer { alpha = bothK })
                // both triggers' travel, under the drawing, level with the buttons
                Column(Modifier.align(Alignment.BottomStart).padding(start = 24.dp, end = 48.dp, bottom = 44.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PressBar("L2", { TriggerInput.l2 }, tryT.side != 1)
                    PressBar("R2", { TriggerInput.r2 }, tryT.side != 0)
                }
            }
            // the line from the tip being pointed at to its buttons, and a white glow and ring on each
            val row = rows["$index:$active"]
            val pad = if (frontView) frontRect else padRect
            val points = if (frontView) FRONT_POINTS else PAD_POINTS
            if (padPage && row != null && pad != null && targets.isNotEmpty()) Box(Modifier.matchParentSize().drawBehind {
                val a = lineIn.value * padK
                val ring = 13.dp.toPx(); val w = 2.dp.toPx()
                val white = Color.White.copy(alpha = 0.92f * a)
                val start = Offset(row.right + 6.dp.toPx(), row.center.y)
                fun seg(a0: Offset, a1: Offset) = drawLine(white, a0, a1, strokeWidth = w, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                val jx = pad.left - 18.dp.toPx()          // the gap between the tips and the controller
                val cy = pad.top - 16.dp.toPx()           // a channel just above the controller
                val by = pad.bottom + 14.dp.toPx()        // and one just under it
                val rx = size.width - 22.dp.toPx()        // and one down its right side
                val parts = targets.mapNotNull { b -> points[b]?.let { f -> b to Offset(pad.left + f.x * pad.width, pad.top + f.y * pad.height) } }
                // one line per tip, branching: out of the row into the gap, along the channel, and off it to each part (two
                // parts drew two whole lines side by side, or round opposite sides of the controller)
                seg(start, Offset(jx, start.y))
                parts.groupBy { routeOf(it.first) }.forEach { (route, list) ->
                    val ps = list.map { it.second }
                    when (route) {
                        "top" -> {
                            seg(Offset(jx, start.y), Offset(jx, cy)); seg(Offset(jx, cy), Offset(ps.maxOf { it.x }, cy))
                            ps.forEach { seg(Offset(it.x, cy), Offset(it.x, it.y - ring)) }
                        }
                        "bottom" -> {
                            // each rises at its own x (Square's a little right of its centre), into the ring's edge
                            val xs = list.map { (b, p) -> p.x + (ENTRY_DX[b] ?: 0f) * pad.width }
                            seg(Offset(jx, start.y), Offset(jx, by)); seg(Offset(jx, by), Offset(xs.max(), by))
                            list.forEachIndexed { i, (_, p) ->
                                val dx = (xs[i] - p.x).coerceIn(-ring, ring)
                                seg(Offset(xs[i], by), Offset(xs[i], p.y + kotlin.math.sqrt(ring * ring - dx * dx)))
                            }
                        }
                        "right" -> {
                            seg(Offset(jx, start.y), Offset(jx, cy)); seg(Offset(jx, cy), Offset(rx, cy))
                            seg(Offset(rx, cy), Offset(rx, ps.maxOf { it.y }))
                            ps.forEach { seg(Offset(rx, it.y), Offset(it.x + ring, it.y)) }
                        }
                        else -> {
                            seg(Offset(jx, minOf(start.y, ps.minOf { it.y })), Offset(jx, maxOf(start.y, ps.maxOf { it.y })))
                            ps.forEach { seg(Offset(jx, it.y), Offset(it.x - ring, it.y)) }
                        }
                    }
                }
                parts.forEach { (_, p) ->
                    drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.5f * a), Color.Transparent), center = p, radius = ring * 2.1f),
                        radius = ring * 2.1f, center = p)
                    drawCircle(white, radius = ring, center = p, style = androidx.compose.ui.graphics.drawscope.Stroke(width = w))
                }
                drawCircle(white, radius = 3.5.dp.toPx(), center = start)
            })
        }
    }
}

/** A page's title (the page dots are the card's, top right). */
@Composable
private fun PageHeader(title: String) {
    Text(title, fontSize = 26.sp, fontWeight = FontWeight.W600, color = Palette.Text)
}

/** One page's content: the title, the intro, the tips. [active] = the tip the controller points at (white chip and a
 *  soft white row); [onRow] = where each tip's row is (for the line). */
@Composable
private fun TipsPage(page: Page, active: Int, modifier: Modifier = Modifier,
                     onRow: ((Int, androidx.compose.ui.geometry.Rect) -> Unit)? = null) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        PageHeader(page.title)
        page.intro?.let { Text(it, fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2) }
        Spacer(Modifier.height(4.dp))
        // the keys' column only as wide as this page's widest set of keys (+14 dp): at a fixed 112 dp a single chip left
        // its text far off to the right
        val keysW = page.tips.maxOf { t -> t.keys.sumOf { keyWidth(it).toDouble() } + 6.0 * (t.keys.size - 1) }.dp + 14.dp
        page.tips.forEachIndexed { i, tip ->
            val on = i == active
            val bg by androidx.compose.animation.animateColorAsState(if (on) Color(0x1AFFFFFF) else Color.Transparent,
                androidx.compose.animation.core.tween(220), label = "tipRow")
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(bg).padding(horizontal = 8.dp, vertical = 4.dp)
                .then(if (onRow != null) Modifier.onGloballyPositioned { onRow(i, it.boundsInRoot()) } else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.width(keysW), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    tip.keys.forEach { KeyChip(it, on) }
                }
                Text(tip.text, fontSize = 16.sp, color = Palette.Text)
            }
        }
    }
}

/** A bumper or trigger as the PS5 draws it in its prompts: a small block, its outer top corner rounded (left on L1 / L2,
 *  right on R1 / R2), the triggers taller with a rounder top. Null for any other key. */
private fun bumperShape(text: String): androidx.compose.ui.graphics.Shape? = when (text) {
    "L1" -> RoundedCornerShape(topStart = 10.dp, topEnd = 4.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    "R1" -> RoundedCornerShape(topStart = 4.dp, topEnd = 10.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    "L2" -> RoundedCornerShape(topStart = 14.dp, topEnd = 8.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    "R2" -> RoundedCornerShape(topStart = 8.dp, topEnd = 14.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    else -> null
}

/** A key chip's width (dp), for sizing a page's keys column: the round glyphs and bumpers have their own, labels about
 *  their text's width plus the chip's padding. */
private fun keyWidth(key: Key): Float = when (key) {
    is Key.Glyph -> 30f
    is Key.Label -> when {
        bumperShape(key.text) == null -> maxOf(30f, key.text.length * 7.6f + 16f)
        key.text.endsWith("2") -> 30f   // the triggers a little narrower than the bumpers
        else -> 34f
    }
}

@Composable
private fun KeyChip(key: Key, on: Boolean = false) {
    val bg by androidx.compose.animation.animateColorAsState(if (on) Color.White else Color(0x1FFFFFFF),
        androidx.compose.animation.core.tween(220), label = "keyChip")
    val ink = if (on) Color.Black else Palette.Text
    val bumper = (key as? Key.Label)?.let { bumperShape(it.text) }
    if (bumper != null) {
        val trigger = (key as Key.Label).text.endsWith("2")
        Box(Modifier.width(if (trigger) 30.dp else 34.dp).height(if (trigger) 28.dp else 24.dp).clip(bumper).background(bg), contentAlignment = Alignment.Center) {
            Text(key.text, fontSize = 12.sp, fontWeight = FontWeight.W700, color = ink, modifier = Modifier.padding(top = if (trigger) 2.dp else 0.dp))
        }
        return
    }
    Box(
        Modifier.height(30.dp).widthIn(min = 30.dp).clip(RoundedCornerShape(50)).background(bg)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        when (key) {
            is Key.Glyph -> Icon(painterResource(key.res), null, Modifier.size(16.dp), tint = ink)
            is Key.Label -> Text(key.text, fontSize = 13.sp, fontWeight = FontWeight.W700, color = ink)
        }
    }
}

/* ---- "Try the triggers" ---- */

/** How far L2 / R2 are pressed (0..1), from the tips dialog's motion events; [used] = the trigger page was opened. */
private object TriggerInput {
    var l2 by mutableFloatStateOf(0f)
    var r2 by mutableFloatStateOf(0f)
    /** L1 / R1 held: the drawings press the bumper in. */
    var l1 by androidx.compose.runtime.mutableStateOf(false)
    var r1 by androidx.compose.runtime.mutableStateOf(false)
    @Volatile var used = false
    /** Set while the trigger page is up: L1 (-1) / R1 (+1). */
    var onBumper: ((Int) -> Unit)? = null
    fun reset() { l2 = 0f; r2 = 0f; l1 = false; r1 = false; used = false; onBumper = null }
    fun onMotion(ev: android.view.MotionEvent) {
        if (!ev.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK)) return
        // an Edge's or a generic driver's remap first (PadInput), else the trigger axis or its brake / gas twin
        fun read(axis: Int, twin: Int) = (com.metallic.chiaki.cloudpadui.data.PadInput.edgeAxis(ev, axis)
            ?: maxOf(ev.getAxisValue(axis), ev.getAxisValue(twin))).coerceIn(0f, 1f)
        // only real changes: every stick wobble arrives here too, and each write redraws what reads it
        val l = read(android.view.MotionEvent.AXIS_LTRIGGER, android.view.MotionEvent.AXIS_BRAKE)
        val r = read(android.view.MotionEvent.AXIS_RTRIGGER, android.view.MotionEvent.AXIS_GAS)
        if (kotlin.math.abs(l - l2) > 0.004f || (l == 0f && l2 != 0f)) l2 = l
        if (kotlin.math.abs(r - r2) > 0.004f || (r == 0f && r2 != 0f)) r2 = r
    }
}

/** A raw adaptive-trigger mode as dualsense-tester (daidr) offers it: its byte, its sliders, their defaults. */
private class TryMode(val label: String, val type: Int, val params: List<String>, val defaults: Map<String, Int>)

private val TRY_MODES = listOf(
    TryMode("Off", 0x00, emptyList(), emptyMap()),
    TryMode("Resistance", 0x01, listOf("start", "force"), mapOf("start" to 40, "force" to 230)),
    TryMode("Trigger", 0x02, listOf("start", "end", "force"), mapOf("start" to 15, "end" to 100, "force" to 255)),
    TryMode("Automatic", 0x06, listOf("start", "force", "frequency"), mapOf("start" to 20, "force" to 255, "frequency" to 10)),
)

private fun paramLabel(p: String) = when (p) { "start" -> "Start"; "end" -> "End"; "force" -> "Strength"; else -> "Frequency" }
private fun paramMax(p: String) = if (p == "frequency") 15 else 255

/** The side chips' order (L1 / R1 step through it): L2, Both, R2. */
private val SIDE_ORDER = listOf(0, 2, 1)

/** The trigger page's choices: which trigger (0 L2, 1 R2, 2 both), the mode, the sliders' values. */
private class TriggerTry {
    var side by mutableIntStateOf(2)
    var mode by mutableIntStateOf(1)
    val vals = mutableStateMapOf<String, Int>().apply { putAll(mapOf("start" to 40, "end" to 100, "force" to 230, "frequency" to 10)) }
    var hasPad by mutableStateOf(true)

    /** A new mode starts from its defaults, as in dualsense-tester. */
    fun pickMode(m: Int) { mode = m; TRY_MODES[m].defaults.forEach { (k, v) -> vals[k] = v } }

    /** The mode's parameter bytes, in daidr's order: resistance [start, force], trigger [start, end, force],
     *  automatic trigger [frequency, force, start]. */
    private fun data(): ByteArray {
        fun b(k: String) = (vals[k] ?: 0).toByte()
        return when (TRY_MODES[mode].type) {
            0x01 -> byteArrayOf(b("start"), b("force"))
            0x02 -> byteArrayOf(b("start"), b("end"), b("force"))
            0x06 -> byteArrayOf(b("frequency"), b("force"), b("start"))
            else -> ByteArray(0)
        }
    }

    fun send(context: Context) {
        val type = TRY_MODES[mode].type
        val d = data()
        val l = side != 1; val r = side != 0
        com.metallic.chiaki.stream.ControllerTests.setTriggers(context,
            if (l) type else 0, if (l) d else ByteArray(0), if (r) type else 0, if (r) d else ByteArray(0))
    }
}

/** The side close-up (export.py): the side drawing tilted 45 deg to the left and zoomed on the triggers, in a 520 x 460
 *  dp frame under the page dots (soft edges all round); L2 on a layer of its own at [L2_X], [L2_Y] that turns
 *  about its hinge, far back in the grip (outside the layer: a press drops the trigger in and its tip stays out). */
private val ART_TOP = 80.dp          // under the page dots
private val ART_FW = 520.dp
private val ART_FH = 460.dp
private val L2_X = 149.5.dp
private val L2_Y = 188.dp
private val L2_W = 187.dp
private val L2_H = 209.dp
private const val L2_PIVOT_FX = 1.0455f
private const val L2_PIVOT_FY = -0.3014f
private const val L2_FULL_DEG = 9f

/** The trigger page's left column: the title, L2 / R2 / Both, the modes, the mode's sliders, and a note with no pad. */
@Composable
private fun TriggerPage(t: TriggerTry, interactive: Boolean, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        PageHeader(TRIGGER_PAGE.title)
        // one switch, its white piece sliding to the side picked (the Cloud library's platform selector)
        SegThumbTrack(
            Modifier.clip(RoundedCornerShape(SIDE_CORNER + 3.dp)).background(Color(0x14FFFFFF)).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(SIDE_GAP),
            corner = SIDE_CORNER
        ) {
            SIDE_ORDER.forEach { i -> SideSeg(listOf("L2", "R2", "Both")[i], t.side == i, interactive) { t.side = i } }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TRY_MODES.forEachIndexed { i, m ->
                TryChip(m.label, t.mode == i, interactive, Modifier.weight(1f)) { t.pickMode(i) }
            }
        }
        // always three rows (blank where the mode has fewer sliders): the page keeps its height whatever the mode
        val ps = TRY_MODES[t.mode].params
        for (k in 0 until 3) {
            val p = ps.getOrNull(k)
            if (p != null) TrySlider(p, t, interactive) else Spacer(Modifier.height(66.dp))
        }
        Box(Modifier.height(22.dp)) {
            Text(if (t.hasPad) TRIGGER_PAGE.intro.orEmpty() else "Connect a DualSense over Bluetooth to feel the effects.",
                fontSize = 14.sp, color = Palette.Text2)
        }
    }
}

/** The L2 / Both / R2 switch: its corners (the platform selector's), the room between its options, and each option's
 *  width, three across the tips column inside the track's 3 dp padding. */
private val SIDE_CORNER = 7.dp
private val SIDE_GAP = 4.dp
private val SIDE_W = (TIPS_W - 6.dp - SIDE_GAP * 2) / 3

/** One side in the L2 / Both / R2 switch: see-through, the track's sliding white piece behind the picked one. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SideSeg(text: String, selected: Boolean, interactive: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(Modifier.width(SIDE_W).segThumbItem(text, selected, inset = 3.dp), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            // the page under another (drawn at alpha 0) takes neither focus nor taps
            modifier = Modifier.fillMaxWidth().padding(3.dp).then(if (interactive) Modifier.tap(onClick) else Modifier)
                .focusProperties { canFocus = interactive }
                .onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(SIDE_CORNER)),
            colors = fadeSurfaceColors(focused,
                containerColor = Color.Transparent,
                contentColor = if (selected) Color.Black else Palette.Text2,
                focusedContainerColor = if (selected) Color.Transparent else Color(0x26FFFFFF),
                focusedContentColor = if (selected) Color.Black else Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                Text(text, style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
            }
        }
        PsFocusRing(focused, SIDE_CORNER + 3.dp, inset = 3.dp)
    }
}

/** A choice on the trigger page: a small rounded box, white when it's the current one. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TryChip(text: String, selected: Boolean, interactive: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Box(modifier, contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            // the page under another (drawn at alpha 0) takes neither focus nor taps
            modifier = Modifier.fillMaxWidth().padding(byPhone(5.dp, 4.dp)).then(if (interactive) Modifier.tap(onClick) else Modifier)
                .focusProperties { canFocus = interactive }
                .onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(shape),
            colors = fadeSurfaceColors(focused,
                containerColor = if (selected) Palette.Text else Color(0x14FFFFFF),
                contentColor = if (selected) Color.Black else Palette.Text,
                focusedContainerColor = if (selected) Palette.Text else Color(0x14FFFFFF),
                focusedContentColor = if (selected) Color.Black else Palette.Text),
            border = ClickableSurfaceDefaults.border(
                border = Border(androidx.compose.foundation.BorderStroke(1.dp, if (selected) Color.Transparent else Color(0x4DFFFFFF)), shape = shape),
                focusedBorder = Border(androidx.compose.foundation.BorderStroke(1.dp, Color.Transparent), shape = shape)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.fillMaxWidth().padding(horizontal = byPhone(8.dp, 4.dp), vertical = byPhone(12.dp, 7.dp)), contentAlignment = Alignment.Center) {
                Text(text, style = if (LocalPhone.current != null) phoneText(13f, 17f, 500, Color.Unspecified) else MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
            }
        }
        PsFocusRing(focused, 15.dp, inset = byPhone(5.dp, 4.dp))
    }
}

/** A mode's slider: ← / → on the D-pad, or drag / tap the track. Positions and strength as %, frequency as is (0..15). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TrySlider(param: String, t: TriggerTry, interactive: Boolean) {
    val max = paramMax(param)
    val step = if (param == "frequency") 1 else 5
    val v = t.vals[param] ?: 0
    var focused by remember { mutableStateOf(false) }
    var raised by remember { mutableStateOf(false) }
    val setTo: (Int) -> Unit = { n -> raised = true; t.vals[param] = n.coerceIn(0, max) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = {},
            modifier = Modifier.fillMaxWidth().padding(byPhone(5.dp, 4.dp))
                .focusProperties { canFocus = interactive }
                .onFocusChanged { focused = it.isFocused; if (!it.isFocused) raised = false }
                .onPreviewKeyEvent { e ->
                    val left = e.key == androidx.compose.ui.input.key.Key.DirectionLeft
                    if (e.type == KeyEventType.KeyDown && (left || e.key == androidx.compose.ui.input.key.Key.DirectionRight)) {
                        setTo((t.vals[param] ?: 0) + if (left) -step else step); true
                    } else false
                },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
            colors = fadeSurfaceColors(focused, containerColor = Color(0x14FFFFFF), focusedContainerColor = Color(0x14FFFFFF),
                contentColor = Palette.Text, focusedContentColor = Palette.Text),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().height(byPhone(56.dp, 36.dp)).padding(horizontal = byPhone(18.dp, 12.dp)), verticalAlignment = Alignment.CenterVertically) {
                Text(paramLabel(param), style = if (LocalPhone.current != null) phoneText(13f, 17f, 500, Color.Unspecified) else MaterialTheme.typography.titleMedium, modifier = Modifier.width(byPhone(110.dp, 76.dp)))
                BoxWithConstraints(Modifier.weight(1f).height(byPhone(56.dp, 36.dp))
                    .pointerInput(param, interactive) { if (!interactive) return@pointerInput; detectTapGestures { o -> setTo(kotlin.math.round(o.x / size.width * max).toInt()) } }
                    .pointerInput(param, interactive) { if (!interactive) return@pointerInput; detectHorizontalDragGestures { change, _ -> setTo(kotlin.math.round(change.position.x / size.width * max).toInt()) } },
                    contentAlignment = Alignment.CenterStart) {
                    SliderTrack(v / max.toFloat(), maxWidth, raised)
                }
                Text(if (param == "frequency") "$v" else "${(v * 100 + 127) / 255}%", fontSize = 14.sp, color = Palette.Text2,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(52.dp))
            }
        }
        PsFocusRing(focused, 17.dp, inset = byPhone(5.dp, 4.dp))
    }
}

/** The side close-up: L2 (R2: the same drawing mirrored) turning about its hinge as far as the real one is pressed. */
@Composable
private fun TriggerArt(t: TriggerTry, modifier: Modifier = Modifier) {
    // the last single side: on Both it fades out as it was (it flipped back to L2 at once: R2 flashed going R2 -> Both)
    var shown by remember { androidx.compose.runtime.mutableIntStateOf(if (t.side == 1) 1 else 0) }
    if (t.side != 2) shown = t.side
    val r2 = shown == 1
    val bump by androidx.compose.animation.core.animateFloatAsState(
        if (if (r2) TriggerInput.r1 else TriggerInput.l1) 1f else 0f, androidx.compose.animation.core.tween(70), label = "tipsBump")
    Box(modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(ART_FW, ART_FH)
        .graphicsLayer { scaleX = if (r2) -1f else 1f }) {
        androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.tips_side_l2), null,
            contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
            modifier = Modifier.offset(x = L2_X, y = L2_Y).requiredSize(L2_W, L2_H).graphicsLayer {
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(L2_PIVOT_FX, L2_PIVOT_FY)
                rotationZ = -L2_FULL_DEG * (if (r2) TriggerInput.r2 else TriggerInput.l2)
            })
        // L1 (R1 mirrored): pressed = a straight move into the shell, under the body layer
        androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.tips_side_l1), null,
            contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
            modifier = Modifier.offset(x = 218.5.dp, y = 56.5.dp).requiredSize(106.dp, 142.dp).graphicsLayer {
                translationX = 5.09.dp.toPx() * bump; translationY = 2.40.dp.toPx() * bump
            })
        androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.tips_side_body), "DualSense, side",
            contentScale = androidx.compose.ui.layout.ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
    }
}

/** Both: the top view (the art at 1100 x 612 px). Back to front: the triggers (whole, each turning about its hinge as far
 *  as it's pressed: [TiltedTrigger]), the body (filled in under the bumpers), the bumpers (12 px down while held), and the shell's lip
 *  just below them on top, so a pressed bumper sinks in. Crops: (x, y, w, h) in art px. */
@Composable
private fun TopTriggers(modifier: Modifier, width: Dp = 440.dp) {
    val art = remember { topLayers() }
    val b1 by androidx.compose.animation.core.animateFloatAsState(if (TriggerInput.l1) 1f else 0f, androidx.compose.animation.core.tween(70), label = "tipsL1")
    val b2 by androidx.compose.animation.core.animateFloatAsState(if (TriggerInput.r1) 1f else 0f, androidx.compose.animation.core.tween(70), label = "tipsR1")
    BoxWithConstraints(modifier.requiredWidth(width).aspectRatio(1100f / 612f)) {
        val k = maxWidth / 1100f
        @Composable
        fun layer(res: Int, x: Int, y: Int, w: Int, h: Int, desc: String? = null, dy: () -> Float = { 0f }) =
            androidx.compose.foundation.Image(painterResource(res), desc, contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
                modifier = Modifier.offset(x = k * x.toFloat(), y = k * y.toFloat()).requiredSize(k * w.toFloat(), k * h.toFloat())
                    .graphicsLayer { translationY = (k * 1f).toPx() * dy() })
        TiltedTrigger(com.pylux.stream.R.drawable.tips_top_l2, k * 126f, k * 154f, k * 117f, TILT_ANCHOR) { TriggerInput.l2 }
        TiltedTrigger(com.pylux.stream.R.drawable.tips_top_r2, k * 820f, k * 154f, k * 113f, 1f - TILT_ANCHOR) { TriggerInput.r2 }
        layer(art.base, 0, 0, 1100, 612, "DualSense, top")
        layer(art.l1, 111, 60, 170, 100) { 12f * b1 }
        layer(art.r1, 819, 61, 171, 99) { 12f * b2 }
        layer(art.lip, 114, 97, 873, 74)
    }
}

/** The top view's triggers pressed: turned about the hinge (that far under the drawing's bottom edge, in the drawing's
 *  own px) by up to [TILT_DEG], seen from [TILT_EYE] px away, so the tip swings back into the body and narrows; fully
 *  pressed only a sliver shows above the bumper. The narrowing is centred on the inner side ([TILT_ANCHOR] of the width
 *  from the outer edge), so the outer end tucks away most. A little darker as it turns from the light. */
private const val TILT_DEG = 42f
private const val TILT_HINGE_BELOW = 16f
private const val TILT_EYE = 360f
private const val TILT_ANCHOR = 0.85f
private const val TILT_SHADE = 0.26f

/** One trigger of the top view at [x] (its drawing [w] x [h]), drawn through the hinge projection; [press] is read
 *  while drawing, so a press only redraws it. [anchor] = where the narrowing is centred, as a fraction of the width. */
@Composable
private fun TiltedTrigger(res: Int, x: Dp, w: Dp, h: Dp, anchor: Float, press: () -> Float) {
    val bmp = androidx.compose.ui.graphics.ImageBitmap.imageResource(res).asAndroidBitmap()
    val matrix = remember { android.graphics.Matrix() }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG) }
    val src = remember(bmp) { floatArrayOf(0f, 0f, bmp.width.toFloat(), 0f, bmp.width.toFloat(), bmp.height.toFloat(), 0f, bmp.height.toFloat()) }
    val dst = remember { FloatArray(8) }
    Box(Modifier.offset(x = x).requiredSize(w, h).drawBehind {
        val p = press().coerceIn(0f, 1f)
        // in the drawing's px (its bitmap's), then scaled to the box
        val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat(); val scale = size.width / bw
        val t = Math.toRadians((TILT_DEG * p).toDouble())
        val sinT = kotlin.math.sin(t).toFloat(); val cosT = kotlin.math.cos(t).toFloat()
        val py = bh + TILT_HINGE_BELOW; val cx = bw * anchor
        for (i in 0 until 4) {
            val sx = src[2 * i]; val sy = src[2 * i + 1]
            val r = py - sy
            val e = TILT_EYE / (TILT_EYE + r * sinT)
            dst[2 * i] = (cx + (sx - cx) * e) * scale
            dst[2 * i + 1] = (py - r * cosT * e) * scale
        }
        matrix.setPolyToPoly(src, 0, dst, 0, 4)
        val c = (255 * (1f - TILT_SHADE * p)).toInt().coerceIn(0, 255)
        paint.colorFilter = if (p > 0f) android.graphics.LightingColorFilter(android.graphics.Color.rgb(c, c, c), 0) else null
        drawContext.canvas.nativeCanvas.drawBitmap(bmp, matrix, paint)
    })
}

/** One trigger's travel: its chip, a bar, the percent. [value] is read here, so a press redraws only this row (read
 *  in the panel, every trigger move recomposed the whole card: the lag). [on] = the effect is on it (else dimmed). */
@Composable
private fun PressBar(label: String, value: () -> Float, on: Boolean) {
    val v = value()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        KeyChip(Key.Label(label), on = v > 0.02f)
        Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(50)).background(Color(0x26FFFFFF))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(v.coerceIn(0f, 1f)).background(if (on) Color.White else Color(0x80FFFFFF)))
        }
        Text("${(v * 100).toInt()}%", fontSize = 14.sp, color = if (on) Palette.Text else Palette.Text2,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(48.dp))
    }
}
