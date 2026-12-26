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
import androidx.compose.ui.draw.clip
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
class DialogAction(val label: String, /** before the label, on a phone's game popup */ @androidx.annotation.DrawableRes val icon: Int? = null, val onClick: () -> Unit)

/** The game a choice is about (which version, Remote Play or cloud, which console): its store art fills the dialog. */
class DialogGame(val name: String, val conceptId: Long?,
                 /** opened where the game's tile doesn't play its menu music (the Cloud library): the popup plays it */
                 val music: Boolean = false, val titleId: String? = null,
                 /** its PS4 version's title id: that one's music when [titleId] has none */
                 val ps4Id: String? = null)

/** The console a stream is closing on (a phone's Close stream popup): its name and icon. */
class DialogConsole(val name: String, /** "ps5" / "ps4" */ val kind: String)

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
                   notice: Boolean = false,
                   /** phones: closing a Remote Play stream, the console's own card instead of the message */
                   console: DialogConsole? = null) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    if (console != null && secondary != null && LocalPhone.current != null) { ConsoleDialog(console, primary, secondary, first); return }
    if (game != null) { GameDialog(game, title, message, primary, secondary, first); return }
    // a phone's exit card: the face, the question under it and the buttons, all in the middle
    val centred = face && LocalPhone.current != null
    val onPhone = LocalPhone.current != null
    var primaryIn by remember { mutableStateOf(false) }
    var secondaryIn by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.popupCard(760.dp, phoneMax = if (centred) 310.dp else 430.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // (a phone's are all centred, with larger words)
            if (title != null) Text(title, if (onPhone) Modifier.fillMaxWidth().padding(top = 2.dp) else Modifier, fontSize = byPhone(26.sp, 20.sp), lineHeight = if (onPhone) 26.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
                fontWeight = FontWeight.W600, color = Palette.Text, textAlign = if (onPhone) androidx.compose.ui.text.style.TextAlign.Center else null)
            if (centred) Column(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(46.dp, 32.dp), contentAlignment = Alignment.Center) {
                    MoodLogo(when { secondaryIn -> Mood.Happy; primaryIn -> Mood.Hmm; else -> Mood.Neutral }, Modifier.size(46.dp, 32.dp), Palette.Text)
                }
                Text(message, Modifier.padding(horizontal = 14.dp), fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.W600, color = Palette.Text,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = androidx.tv.material3.LocalTextStyle.current.copy(lineBreak = androidx.compose.ui.text.style.LineBreak.Heading))
            } else if (face) Row(verticalAlignment = Alignment.CenterVertically) {
                // 26 x 18 dp, 4 dp in from the edge, 8 dp before the text (picked from the previews)
                MoodLogo(when { secondaryIn -> Mood.Happy; primaryIn -> Mood.Hmm; else -> Mood.Neutral },
                    Modifier.padding(start = 4.dp).size(26.dp, 18.dp))
                Spacer(Modifier.width(8.dp))
                Text(message, fontSize = byPhone(16.sp, 14.sp), lineHeight = byPhone(23.sp, 20.sp), color = Palette.Text2)
            } else if (notice) Text(message, Modifier.fillMaxWidth(), fontSize = byPhone(26.sp, 20.sp), lineHeight = byPhone(34.sp, 27.sp), fontWeight = FontWeight.W600,
                color = Palette.Text, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            // the message alone is the card's title
            else if (onPhone) Text(message, Modifier.fillMaxWidth().padding(horizontal = 6.dp), fontSize = if (title == null) 17.sp else 15.5.sp, lineHeight = if (title == null) 24.sp else 22.sp,
                fontWeight = if (title == null) FontWeight.W600 else FontWeight.W400, color = if (title == null) Palette.Text else Color(0xFFC4C7CC), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                style = androidx.tv.material3.LocalTextStyle.current.copy(lineBreak = androidx.compose.ui.text.style.LineBreak.Heading))
            else Text(message, fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2)
            if (!centred) Spacer(Modifier.height(byPhone(10.dp, 2.dp)))
            // as wide as one of two buttons
            if (notice) DialogButton(primary.label, primary = true, onClick = primary.onClick,
                modifier = Modifier.align(Alignment.CenterHorizontally).then(if (LocalPhone.current != null) Modifier.fillMaxWidth() else Modifier.width(332.dp)).focusRequester(first))
            else Row(horizontalArrangement = Arrangement.spacedBy(if (onPhone) 2.dp else 16.dp)) {
                DialogButton(primary.label, primary = true, onClick = primary.onClick,
                    modifier = Modifier.weight(1f).focusRequester(first).onFocusChanged { primaryIn = it.hasFocus })
                if (secondary != null)
                    DialogButton(secondary.label, primary = false, onClick = secondary.onClick,
                        modifier = Modifier.weight(1f).onFocusChanged { secondaryIn = it.hasFocus })
                else if (!onPhone) Spacer(Modifier.weight(1f))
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
    val phone = LocalPhone.current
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
    // a phone's: the art over the whole card, darker towards the buttons, the logo in the middle, the question, and the choices as wide buttons under each other
    if (phone != null) {
        val card = popupColour()
        // two choices speak for themselves: no question, the logo right over them in the same card
        val words = secondary == null
        val head = (phone.h - 196.dp).coerceIn(90.dp, 176.dp) + if (words) 0.dp else 39.dp
        val wideCard = if (phone.wide) 400.dp else 330.dp
        // the logo already names the game, and the buttons say where it's played: only the question itself
        val ask = title?.takeIf { it != game.name && it.endsWith("?") } ?: message.substringAfterLast(". ")
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
            Box(Modifier.padding(horizontal = 20.dp).width(wideCard).phoneLift(22.dp, 24.dp).clip(RoundedCornerShape(22.dp)).background(card).phoneEdge(22.dp, 1.2f)) {
                if (wide != null) coil.compose.AsyncImage(
                    com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, wide, "cloud:${game.conceptId}:hero-bg", 1920, 1080),
                    null, Modifier.matchParentSize().graphicsLayer { alpha = artA; scaleX = 1.18f; scaleY = 1.18f; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.56f, .88f) },
                    alignment = androidx.compose.ui.BiasAlignment(.12f, 0f), contentScale = androidx.compose.ui.layout.ContentScale.Crop, onSuccess = { artIn = true })
                Box(Modifier.matchParentSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(
                    0.26f to card.copy(alpha = 0f), 0.5f to card.copy(alpha = 0.6f), 0.72f to card.copy(alpha = 0.85f), 1f to card.copy(alpha = 0.92f))))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().height(head)) {
                    Box(Modifier.align(Alignment.BottomCenter).padding(bottom = if (words) 10.dp else 13.dp).size(230.dp, 62.dp), contentAlignment = Alignment.BottomCenter) {
                        if (logo != null) coil.compose.AsyncImage(
                            com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, logo, "cloud:${game.conceptId}:logo", 640, 240),
                            game.name, Modifier.fillMaxSize().graphicsLayer { alpha = logoA },
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit, alignment = Alignment.BottomCenter, onSuccess = { logoIn = true })
                        else if (art != null) Text(game.name, fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.W600, color = Palette.Text, maxLines = 2,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
                if (words) Text(ask, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 9.dp), fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.W600,
                    color = Palette.Text, textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = androidx.tv.material3.LocalTextStyle.current.copy(shadow = OverArt))
                // each button keeps 5 dp around it for its selector: 16 dp from the card's edges, 10 dp between them
                // (sideways the two next to each other: there's width for it, not height)
                if (phone.wide && secondary != null) Row(Modifier.fillMaxWidth().padding(horizontal = 11.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    DialogButton(primary.label, primary = true, modifier = Modifier.weight(1f).focusRequester(first), icon = primary.icon, tall = true, onClick = primary.onClick)
                    DialogButton(secondary.label, primary = false, modifier = Modifier.weight(1f), icon = secondary.icon, tall = true, onClick = secondary.onClick)
                } else {
                DialogButton(primary.label, primary = true, modifier = Modifier.padding(horizontal = 11.dp).focusRequester(first), icon = primary.icon, tall = true, onClick = primary.onClick)
                if (secondary != null)
                    DialogButton(secondary.label, primary = false, modifier = Modifier.padding(horizontal = 11.dp), icon = secondary.icon, tall = true, onClick = secondary.onClick)
                }
                Spacer(Modifier.height(11.dp))
            }
            }
        }
        return
    }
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

/** A phone's Close stream popup (picked from the previews): the version picker's card, with the console's name at the top
 *  left and its icon at the top right, the running game's art over the whole card with its logo in the middle, and the two
 *  choices as wide buttons. Without a game only the name, the icon and the buttons. */
@Composable
private fun ConsoleDialog(c: DialogConsole, primary: DialogAction, secondary: DialogAction, first: FocusRequester) {
    val phone = LocalPhone.current ?: return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // the game you're in on it, from your PSN status, as on the menu's Close card (it follows one switched mid-stream)
    val titleId = remember { com.metallic.chiaki.cloudpadui.data.NowPlaying.current?.takeIf { it.platform.equals(c.kind, ignoreCase = true) }?.titleId }
    val art by produceState(com.metallic.chiaki.cloudpadui.data.ConceptLookup.cached(titleId)?.let { com.metallic.chiaki.cloudpadui.data.CloudScrape.peekArt(it) }, titleId) {
        if (value == null && titleId != null) value = com.metallic.chiaki.cloudpadui.data.ConceptLookup.forTitle(ctx, titleId)
            ?.let { runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(ctx, it) }.getOrNull() } ?: com.metallic.chiaki.cloudpadui.data.GameArt(0L)
    }
    val cover = art?.let { it.coverUrl(1920, 1080) ?: it.bg(1920, 1080) }
    val logo = art?.logoUrl(520)
    // while the store's art is looked up the card already has its size: it doesn't grow under the finger
    val game = if (art == null) titleId != null else cover != null
    var artIn by remember { mutableStateOf(false) }
    val artA by androidx.compose.animation.core.animateFloatAsState(if (artIn) 1f else 0f, androidx.compose.animation.core.tween(300), label = "consoleArt")
    var logoIn by remember { mutableStateOf(false) }
    val logoA by androidx.compose.animation.core.animateFloatAsState(if (logoIn) 1f else 0f, androidx.compose.animation.core.tween(300), label = "consoleLogo")
    val card = popupColour()
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Box(Modifier.padding(horizontal = 20.dp).width(if (phone.wide) 400.dp else 330.dp).phoneLift(22.dp, 24.dp).clip(RoundedCornerShape(22.dp)).background(card).phoneEdge(22.dp, 1.2f)) {
            if (game) {
                if (cover != null) coil.compose.AsyncImage(
                    com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, cover, "cloud:${art?.conceptId}:hero-bg", 1920, 1080), null,
                    Modifier.matchParentSize().graphicsLayer { alpha = artA; scaleX = 1.1f; scaleY = 1.1f; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.56f, .3f) },
                    alignment = androidx.compose.ui.BiasAlignment(.12f, 0f), contentScale = androidx.compose.ui.layout.ContentScale.Crop, onSuccess = { artIn = true })
                Box(Modifier.matchParentSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(
                    0f to card.copy(alpha = 0.69f), 0.2f to card.copy(alpha = 0.25f), 0.34f to card.copy(alpha = 0f), 0.52f to card.copy(alpha = 0.35f),
                    0.66f to card.copy(alpha = 0.85f), 1f to card.copy(alpha = 0.94f))))
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 18.dp, top = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name, Modifier.weight(1f).padding(end = 12.dp), fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.W600, color = Palette.Text, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, style = androidx.tv.material3.LocalTextStyle.current.copy(shadow = OverArt))
                    Icon(painterResource(Ic.console(c.kind)), null, Modifier.size(35.dp), tint = Palette.Text)
                }
                // lower on a small phone, so the buttons stay on screen
                if (game) Box(Modifier.fillMaxWidth().height((phone.h - 212.dp).coerceIn(76.dp, 138.dp)).padding(bottom = 13.dp), contentAlignment = Alignment.BottomCenter) {
                    if (logo != null) coil.compose.AsyncImage(
                        com.metallic.chiaki.cloudpadui.data.stableImageRequest(ctx, logo, "cloud:${art?.conceptId}:logo", 640, 240),
                        null, Modifier.size(230.dp, 62.dp).graphicsLayer { alpha = logoA },
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit, alignment = Alignment.BottomCenter, onSuccess = { logoIn = true })
                } else Spacer(Modifier.height(11.dp))
                // (a stream is always sideways: next to each other, as in the version picker)
                if (phone.wide) Row(Modifier.fillMaxWidth().padding(horizontal = 11.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    DialogButton(primary.label, primary = true, modifier = Modifier.weight(1f).focusRequester(first), icon = primary.icon, tall = true, onClick = primary.onClick)
                    DialogButton(secondary.label, primary = false, modifier = Modifier.weight(1f), icon = secondary.icon, tall = true, onClick = secondary.onClick)
                } else {
                    DialogButton(primary.label, primary = true, modifier = Modifier.padding(horizontal = 11.dp).focusRequester(first), icon = primary.icon, tall = true, onClick = primary.onClick)
                    DialogButton(secondary.label, primary = false, modifier = Modifier.padding(horizontal = 11.dp), icon = secondary.icon, tall = true, onClick = secondary.onClick)
                }
                Spacer(Modifier.height(11.dp))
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
                           /** a phone's game popup: 52 dp, alone on its row */
                           tall: Boolean = false,
                           onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // a phone being touched has no selection: the main button is the white one
    val phone = LocalPhone.current != null
    val main = phone && PhoneUi.quiet && primary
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
                containerColor = if (main) Color.White else if (selected) Color(0x33FFFFFF) else if (tall) Color(0x24FFFFFF) else Color(0x14FFFFFF),
                contentColor = if (main) Color(0xFF111111) else Palette.Text,
                focusedContainerColor = Palette.Text,
                focusedContentColor = Color.Black
            ),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) Palette.Text else if (tall) Color(0x33FFFFFF) else if (phone) Color(0x24FFFFFF) else Color(0x8CFFFFFF)), shape = shape),
                focusedBorder = Border(BorderStroke(1.dp, Color(0x00FFFFFF)), shape = shape)
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(Modifier.fillMaxWidth().then(if (phone) Modifier.heightIn(min = if (tall) 52.dp else 48.dp).padding(horizontal = 8.dp, vertical = 6.dp) else Modifier.padding(horizontal = 24.dp, vertical = 12.dp)),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) Icon(painterResource(icon), null, Modifier.size(if (tall) 23.dp else 20.dp))
                // (a long one, "PS5 · Unavailable", still has to fit half a card)
                if (phone) Text(text, style = MaterialTheme.typography.titleMedium.copy(fontSize = if (text.length > 14 && !tall) 14.5.sp else if (tall) 15.5.sp else 16.5.sp, lineHeight = 20.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center), maxLines = 2)
                else Text(text, style = MaterialTheme.typography.titleMedium)
            }
        }
        PsFocusRing(focused, corner?.let { it + 5.dp } ?: if (tall) 31.dp else 27.dp, inset = 5.dp)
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
    notice: Boolean = false,
    /** phones: the console a Remote Play stream is closing on */
    console: DialogConsole? = null
): android.app.Dialog {
    val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
    fun wrap(a: DialogAction) = DialogAction(a.label, a.icon) {
        d.setOnCancelListener(null); d.dismiss()
        // a launch from here waits for the popup's fade-out (popup_fade_out, 160 ms) before its transition starts
        LaunchOrigin.popupGoneAt = android.os.SystemClock.uptimeMillis() + 200
        a.onClick()
    }
    val view = ComposeView(activity).apply {
        setContent {
            CloudPadTheme { DesignScale {
                CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                    CloudPadDialog(title, message, wrap(primary), secondary?.let(::wrap), game, face, notice, console)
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
            Modifier.popupCard(860.dp, v = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(title, fontSize = byPhone(26.sp, 20.sp), fontWeight = FontWeight.W600, color = Palette.Text)
            Box(
                Modifier.fillMaxWidth().height(byPhone(420.dp, if (LocalPhone.current?.wide == true) 200.dp else 420.dp))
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
        PhoneUi.bars(this)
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
            Modifier.popupCard(760.dp, v = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(message, fontSize = byPhone(16.sp, 14.sp), lineHeight = byPhone(23.sp, 20.sp), color = Palette.Text2, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (i in 0 until 4) Box(
                    Modifier.size(width = 58.dp, height = 68.dp).background(Palette.Card),
                    contentAlignment = Alignment.Center
                ) { Text(pin.getOrNull(i)?.toString() ?: "", fontSize = 30.sp, fontWeight = FontWeight.W500, color = Palette.Text) }
            }
            for (r in 0 until 3) Row {
                for (c in 1..3) {
                    val d = (r * 3 + c).toString()
                    Key(d, width = byPhone(100.dp, 88.dp), fontSize = 22, modifier = if (r == 0 && c == 1) Modifier.focusRequester(first) else Modifier) {
                        if (pin.length < 4) pin += d
                    }
                }
            }
            Row {
                Key("Clear", width = byPhone(100.dp, 88.dp), fontSize = 16) { pin = "" }
                Key("0", width = byPhone(100.dp, 88.dp), fontSize = 22) { if (pin.length < 4) pin += "0" }
                Key("⌫", width = byPhone(100.dp, 88.dp), fontSize = 20) { pin = pin.dropLast(1) }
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
        PhoneUi.bars(this)
    }
    d.setOnCancelListener { onQuit() }
    d.show()
    return d
}
