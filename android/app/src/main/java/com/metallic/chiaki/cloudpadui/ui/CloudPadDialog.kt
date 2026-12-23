package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.*
import androidx.compose.ui.res.painterResource
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/** One button of a [CloudPadDialog]. */
class DialogAction(val label: String, val onClick: () -> Unit)

/** The game a choice is about (which version, Remote Play or cloud, which console): its store art fills the dialog. */
class DialogGame(val name: String, val conceptId: Long?,
                 /** opened where the game's tile doesn't play its menu music (the Cloud library): the popup plays it */
                 val music: Boolean = false, val titleId: String? = null,
                 /** its PS4 version's title id: that one's music when [titleId] has none */
                 val ps4Id: String? = null)

/** The menu music of a popup about a game ([DialogGame.music]): starts with it, fades out once it's gone. */
private object PickerMusic {
    private const val FROM = "picker"
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var open = 0
    fun opened(ctx: android.content.Context, g: DialogGame) {
        open++
        com.metallic.chiaki.cloudpadui.data.MenuMusic.focus(ctx, g.titleId, g.name, FROM, g.ps4Id)
    }
    /** Remote Play or Stream hands over to the next popup (which console / version): the song plays on through both */
    fun closed(ctx: android.content.Context) {
        open--
        main.postDelayed({ if (open == 0) com.metallic.chiaki.cloudpadui.data.MenuMusic.leave(ctx, FROM) }, 300)
    }
}

/**
 * CloudPad's message box (replaces the legacy AlertDialogs over the stream): the account popup's square panel, the
 * message, then up to two choices side by side in the cloud tab's Stream-button style. Back / ○ = [onCancel].
 * About a [game]: a 16:9 panel instead (800 x 450), the game's finished 16:9 art across it, darkened down to the text,
 * and its logo where its name was.
 */
@Composable
fun CloudPadDialog(title: String?, message: String, primary: DialogAction, secondary: DialogAction?, game: DialogGame? = null,
                   /** the little controller face before the message: hmmm while [primary] has focus, happy on [secondary] */
                   face: Boolean = false,
                   /** only something to know, with one button: larger text, both centred */
                   notice: Boolean = false) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    if (game != null) { GameDialog(game, title, message, primary, secondary, first); return }
    var primaryIn by remember { mutableStateOf(false) }
    var secondaryIn by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(760.dp).background(Palette.Bg).padding(horizontal = 40.dp, vertical = 36.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (title != null) Text(title, fontSize = 26.sp, fontWeight = FontWeight.W600, color = Palette.Text)
            if (face) Row(verticalAlignment = Alignment.CenterVertically) {
                // 26 x 18 dp, 4 dp in from the edge, 8 dp before the text (picked from the previews)
                MoodLogo(when { secondaryIn -> Mood.Happy; primaryIn -> Mood.Hmm; else -> Mood.Neutral },
                    Modifier.padding(start = 4.dp).size(26.dp, 18.dp))
                Spacer(Modifier.width(8.dp))
                Text(message, fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2)
            } else if (notice) Text(message, Modifier.fillMaxWidth(), fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.W600,
                color = Palette.Text, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            else Text(message, fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2)
            Spacer(Modifier.height(10.dp))
            // as wide as one of two buttons
            if (notice) DialogButton(primary.label, primary = true, onClick = primary.onClick,
                modifier = Modifier.align(Alignment.CenterHorizontally).width(332.dp).focusRequester(first))
            else Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DialogButton(primary.label, primary = true, onClick = primary.onClick,
                    modifier = Modifier.weight(1f).focusRequester(first).onFocusChanged { primaryIn = it.hasFocus })
                if (secondary != null)
                    DialogButton(secondary.label, primary = false, onClick = secondary.onClick,
                        modifier = Modifier.weight(1f).onFocusChanged { secondaryIn = it.hasFocus })
                else Spacer(Modifier.weight(1f))
            }
        }
    }
}

/**
 * [CloudPadDialog] about a game. 16:9, 800 x 450 dp. The art: the store's GAMEHUB_COVER_ART (the finished wide key
 * art, not the background layer), the background as a fallback; it fades in once decoded, the panel's dark colour
 * until then. Its logo (up to 380 x 82 dp) where the name was; the name only once the art says there's no logo (no
 * name flashing before it). A [title] other than the game's name (Which console?) is a line under the logo. The text
 * and buttons sit at the bottom: 14 dp between lines, 31 dp above the buttons.
 */
@Composable
private fun GameDialog(game: DialogGame, title: String?, message: String, primary: DialogAction, secondary: DialogAction?,
                       first: FocusRequester) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // null while looking; then the art (or a GameArt with nothing, when there's none)
    val art by produceState<com.metallic.chiaki.cloudpadui.data.GameArt?>(null, game.conceptId) {
        value = game.conceptId?.let { runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(ctx, it) }.getOrNull() }
            ?: com.metallic.chiaki.cloudpadui.data.GameArt(game.conceptId ?: 0L)
    }
    // the Cloud hero's own request (same size and key): a game just looked at opens with its art already in memory
    val wide = art?.let { it.coverUrl(1920, 1080) ?: it.bg(1920, 1080) }
    val logo = art?.logoUrl(520)
    var artIn by remember { mutableStateOf(false) }
    val artA by androidx.compose.animation.core.animateFloatAsState(if (artIn) 1f else 0f,
        androidx.compose.animation.core.tween(380), label = "dialogArt")
    var logoIn by remember { mutableStateOf(false) }
    val logoA by androidx.compose.animation.core.animateFloatAsState(if (logoIn) 1f else 0f,
        androidx.compose.animation.core.tween(300), label = "dialogLogo")
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Box(Modifier.size(800.dp, 450.dp).background(Palette.Bg)) {
            if (wide != null) coil.compose.AsyncImage(
                com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, wide, "cloud:${game.conceptId}:hero-bg", 1920, 1080),
                null, Modifier.fillMaxSize().graphicsLayer { alpha = artA },
                contentScale = androidx.compose.ui.layout.ContentScale.Crop, onSuccess = { artIn = true })
            // light at the top, where the art shows, near black under the text
            Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(
                0f to Color(0x26080A0C), 0.28f to Color(0x59080A0C), 0.62f to Color(0xDB080A0C), 1f to Color(0xF5080A0C))))
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 40.dp, end = 40.dp, bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.height(82.dp).widthIn(max = 380.dp), contentAlignment = Alignment.BottomStart) {
                    when {
                        logo != null -> coil.compose.AsyncImage(
                            com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, logo, "cloud:${game.conceptId}:logo", 640, 240),
                            game.name, Modifier.heightIn(max = 82.dp).widthIn(max = 380.dp).graphicsLayer { alpha = logoA },
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit, alignment = Alignment.BottomStart,
                            onSuccess = { logoIn = true })
                        art != null -> Text(game.name, fontSize = 30.sp, fontWeight = FontWeight.W600, color = Palette.Text,
                            maxLines = 2, lineHeight = 34.sp)
                    }
                }
                if (title != null && title != game.name) Text(title, fontSize = 22.sp, fontWeight = FontWeight.W600, color = Palette.Text)
                Text(message, fontSize = 16.sp, lineHeight = 23.sp, color = Color(0xFFC4C7CC))
                // 30 dp from the message to the buttons' edge (14 + 11 + the 5 dp each button keeps for its selector):
                // the plain dialog's 38 read too far apart on the art (picked from a preview of sizes)
                Row(Modifier.padding(top = 11.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    DialogButton(primary.label, primary = true, modifier = Modifier.weight(1f).focusRequester(first), onClick = primary.onClick)
                    if (secondary != null)
                        DialogButton(secondary.label, primary = false, modifier = Modifier.weight(1f), onClick = secondary.onClick)
                    else Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** Same look as the cloud tab's Stream button (HeroCta): white pill for the main choice, outlined glass for the other. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun DialogButton(text: String, primary: Boolean, modifier: Modifier,
                           /** a glyph before the label (the console tags' Ic.platform icons) */
                           @androidx.annotation.DrawableRes icon: Int? = null,
                           /** a choice that is the current one (PS5 / PS4): stays marked while focus is elsewhere */
                           selected: Boolean = false,
                           /** a rounded rectangle with these corners instead of a pill (its selector follows) */
                           corner: androidx.compose.ui.unit.Dp? = null,
                           /** for focusing it from outside (the Surface inside takes the focus) */
                           focusRequester: FocusRequester? = null,
                           onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = corner?.let { RoundedCornerShape(it) } ?: RoundedCornerShape(50)
    Box(modifier, contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth().padding(5.dp).tap(onClick)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(shape),
            // white only when selected, everywhere (it used to follow "primary", so the main button stayed white
            // while focus was on another one); unselected = the light transparent pill with its outline
            colors = fadeSurfaceColors(focused,
                containerColor = if (selected) Color(0x33FFFFFF) else Color(0x14FFFFFF),
                contentColor = Palette.Text,
                focusedContainerColor = Palette.Text,
                focusedContentColor = Color.Black
            ),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) Palette.Text else Color(0x8CFFFFFF)), shape = shape),
                focusedBorder = Border(BorderStroke(1.dp, Color(0x00FFFFFF)), shape = shape)
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) Icon(painterResource(icon), null, Modifier.size(20.dp))
                Text(text, style = MaterialTheme.typography.titleMedium)
            }
        }
        PsFocusRing(focused, corner?.let { it + 5.dp } ?: 27.dp, inset = 5.dp)
    }
}

/**
 * Shows a [CloudPadDialog] in its own full-screen window over [activity] (so the controller drives it, not the game).
 * Each action dismisses the dialog first. Back / ○ dismisses and runs [onCancel].
 */
fun showCloudPadDialog(
    activity: Activity,
    message: String,
    primary: DialogAction,
    secondary: DialogAction? = null,
    title: String? = null,
    onCancel: () -> Unit = {},
    /** a choice about a game: the 16:9 panel with its art and logo */
    game: DialogGame? = null,
    /** the little controller face before the message (the exit prompt) */
    face: Boolean = false,
    /** only something to know, with one button: larger text, both centred */
    notice: Boolean = false
): android.app.Dialog {
    val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
    fun wrap(a: DialogAction) = DialogAction(a.label) {
        d.setOnCancelListener(null); d.dismiss()
        // a launch from here waits for the popup's fade-out (popup_fade_out, 160 ms) before its transition starts
        LaunchOrigin.popupGoneAt = android.os.SystemClock.uptimeMillis() + 200
        a.onClick()
    }
    val view = ComposeView(activity).apply {
        setContent {
            CloudPadTheme { DesignScale {
                CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                    CloudPadDialog(title, message, wrap(primary), secondary?.let(::wrap), game, face, notice)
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
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
    d.setCancelable(true)
    d.setOnCancelListener { onCancel() }
    if (game?.music == true) {
        val app = activity.applicationContext
        PickerMusic.opened(app, game)
        d.setOnDismissListener { PickerMusic.closed(app) }
    }
    d.show()
    return d
}

/**
 * About > License agreement (was the legacy LicenseAgreementActivity): the dialog panel with the AGPL text and the
 * disclaimer in a box that scrolls with the D-pad (up / down while it's focused; down at the end moves on to Close)
 * or by touch.
 */
@Composable
fun CloudPadTextDialog(title: String, text: String, closeLabel: String, onClose: () -> Unit) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    val scope = rememberCoroutineScope()
    val textBox = remember { FocusRequester() }
    var boxFocused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { runCatching { textBox.requestFocus() } }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(860.dp).background(Palette.Bg).padding(horizontal = 40.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(title, fontSize = 26.sp, fontWeight = FontWeight.W600, color = Palette.Text)
            Box(
                Modifier.fillMaxWidth().height(420.dp)
                    .background(if (boxFocused) Color(0x14FFFFFF) else Color(0x0AFFFFFF), RoundedCornerShape(12.dp))
                    .focusRequester(textBox)
                    .onFocusChanged { boxFocused = it.isFocused }
                    .onPreviewKeyEvent { e ->
                        if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val step = 260f
                        when (e.key) {
                            androidx.compose.ui.input.key.Key.DirectionDown ->
                                if (scroll.value < scroll.maxValue) { scope.launch { scroll.animateScrollBy(step) }; true } else false
                            androidx.compose.ui.input.key.Key.DirectionUp ->
                                if (scroll.value > 0) { scope.launch { scroll.animateScrollBy(-step) }; true } else false
                            else -> false
                        }
                    }
                    .focusable()
                    .verticalScroll(scroll)
                    .padding(20.dp)
            ) {
                Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = Palette.Text2)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DialogButton(closeLabel, primary = true, modifier = Modifier.weight(1f), onClick = onClose)
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Shows the license text ([com.pylux.stream.R.raw.agpl_license] + disclaimer) in a [CloudPadTextDialog]. */
fun showLicenseDialog(activity: Activity): android.app.Dialog {
    val text = runCatching {
        val license = activity.resources.openRawResource(com.pylux.stream.R.raw.agpl_license).bufferedReader().use { it.readText() }
        val disclaimer = activity.resources.openRawResource(com.pylux.stream.R.raw.disclaimer).bufferedReader().use { it.readText() }
        // the controller tips' DualSense drawings (MIT: its notice has to ship with the app)
        val padArt = activity.resources.openRawResource(com.pylux.stream.R.raw.gamepad_asset_pack_license).bufferedReader().use { it.readText() }
        // the menu music's ATRAC9 decoder (MIT, the same)
        val atrac9 = activity.resources.openRawResource(com.pylux.stream.R.raw.libatrac9_license).bufferedReader().use { it.readText() }
        license + "\n\n" + disclaimer + "\n\n" + padArt + "\n\n" + atrac9
    }.getOrDefault("")
    val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
    val view = ComposeView(activity).apply {
        setContent {
            CloudPadTheme { DesignScale {
                CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                    CloudPadTextDialog("License agreement", text, "Close") { d.dismiss() }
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
        WindowInsetsControllerCompat(this, decorView).hide(WindowInsetsCompat.Type.systemBars())
    }
    d.setCancelable(true)
    d.show()
    return d
}

/** CloudPad PIN prompt (Remote Play login PIN): the dialog panel with four digit boxes and a number pad. */
@Composable
fun CloudPadPinDialog(message: String, onSubmit: (String) -> Unit, onQuit: () -> Unit, connectLabel: String, quitLabel: String) {
    var pin by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(760.dp).background(Palette.Bg).padding(horizontal = 40.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(message, fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (i in 0 until 4) Box(
                    Modifier.size(width = 58.dp, height = 68.dp).background(Palette.Card),
                    contentAlignment = Alignment.Center
                ) { Text(pin.getOrNull(i)?.toString() ?: "", fontSize = 30.sp, fontWeight = FontWeight.W500, color = Palette.Text) }
            }
            for (r in 0 until 3) Row {
                for (c in 1..3) {
                    val d = (r * 3 + c).toString()
                    Key(d, width = 100.dp, fontSize = 22, modifier = if (r == 0 && c == 1) Modifier.focusRequester(first) else Modifier) {
                        if (pin.length < 4) pin += d
                    }
                }
            }
            Row {
                Key("Clear", width = 100.dp, fontSize = 16) { pin = "" }
                Key("0", width = 100.dp, fontSize = 22) { if (pin.length < 4) pin += "0" }
                Key("⌫", width = 100.dp, fontSize = 20) { pin = pin.dropLast(1) }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DialogButton(connectLabel, primary = true, modifier = Modifier.weight(1f)) { if (pin.length == 4) onSubmit(pin) }
                DialogButton(quitLabel, primary = false, modifier = Modifier.weight(1f), onClick = onQuit)
            }
        }
    }
}

/** Shows [CloudPadPinDialog] in its own window over [activity]; Back / ○ = [onQuit]. */
fun showCloudPadPinDialog(activity: Activity, message: String, connectLabel: String, quitLabel: String,
                          onSubmit: (String) -> Unit, onQuit: () -> Unit): android.app.Dialog {
    val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
    val view = ComposeView(activity).apply {
        setContent {
            CloudPadTheme { DesignScale {
                CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                    CloudPadPinDialog(message,
                        onSubmit = { pin -> d.setOnCancelListener(null); d.dismiss(); onSubmit(pin) },
                        onQuit = { d.setOnCancelListener(null); d.dismiss(); onQuit() },
                        connectLabel = connectLabel, quitLabel = quitLabel)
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
        WindowInsetsControllerCompat(this, decorView).hide(WindowInsetsCompat.Type.systemBars())
    }
    d.setOnCancelListener { onQuit() }
    d.show()
    return d
}
