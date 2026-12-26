package com.metallic.chiaki.cloudpadui.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudplay.PsnAuthConstants
import com.metallic.chiaki.cloudpadui.data.Accounts
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.PsnAccount
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.common.Preferences
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

/** [controller] set = "who's playing?" for that controller (new connection or the sidebar's Assign);
 *  null = manage accounts. [startAdd] opens straight on the QR sign-in. */
data class AccountPopupRequest(val controller: ControllerUi? = null, val startAdd: Boolean = false)

/**
 * Rectangle popup with circular profile pictures: pick which saved PSN account a controller belongs to, or add a
 * new account by scanning Sony's sign-in QR code with a phone.
 */
@Composable
fun AccountPopup(req: AccountPopupRequest, prefs: Preferences, controllers: List<ControllerUi> = emptyList(), onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(req.startAdd) }
    var status by remember { mutableStateOf("") }   // only used for progress / errors — Sony's page explains the QR
    var busy by remember { mutableStateOf(false) }
    var newestId by remember { mutableStateOf<String?>(null) }
    var popupHasFocus by remember { mutableStateOf(false) }
    // a profile already on another connected pad: "Switch controllers?" before it moves over
    var switchTo by remember { mutableStateOf<Pair<PsnAccount, ControllerUi>?>(null) }
    var focusedAccount by remember { mutableStateOf<String?>(null) }

    /** The asked controller as it is now: the request is a snapshot from when the popup opened, often before the pad's
     *  DualSense reading (colour) had arrived, so the popup never named its colour. Same physical pad = same descriptor. */
    val asked = req.controller?.let { r -> controllers.firstOrNull { it.descriptor == r.descriptor } ?: r }

    /** Pads a takeover left without a profile: not asked "Who's playing?" again until they reconnect. */
    fun letGo(displaced: Set<String>) {
        whoIsPlayingAsked += displaced
        displaced.forEach { d -> controllers.firstOrNull { it.descriptor == d }?.let { whoIsPlayingAskedOn[d] = it.deviceId } }
    }

    /** "the White controller", or "player 2's controller" when the colour doesn't tell the pads apart */
    fun padName(p: ControllerUi): String =
        p.colorName?.takeIf { col -> controllers.count { it.colorName == col } == 1 }?.let { "the $it controller" }
            ?: "player ${p.player}'s controller"
    /** the connected pad (other than the one being asked) that already plays on [a] */
    fun otherPadOn(a: PsnAccount): ControllerUi? = controllers.firstOrNull {
        it.descriptor != req.controller?.descriptor && Accounts.accountFor(it.descriptor)?.accountId == a.accountId
    }

    val addAccount: (String) -> Unit = { npsso ->
        busy = true; status = "Signed in — adding the account…"
        scope.launch {
            val first = !prefs.hasNpssoToken()
            val acc = Accounts.addFromNpsso(ctx, prefs, npsso)
            // first sign-in on a fresh install: Home only loads the cloud library, avatar and Premium
            // status in onCreate, so restart it (as an account change does) instead of staying signed-out
            if (acc != null && first) {
                var c = ctx
                while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
                // a new Home, not recreate(): that keeps the view model, still on the console database
                // of whoever was signed in before
                (c as? android.app.Activity)?.let { act ->
                    act.startActivity(android.content.Intent(act, com.metallic.chiaki.cloudpadui.CloudPadHomeActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    act.finish()
                }
            }
            if (acc != null) { newestId = acc.accountId; adding = false; busy = false; status = "" }
            else { busy = false; status = "Couldn't add that account. Try again." }
        }
    }

    BackHandler {
        when {
            switchTo != null -> switchTo = null
            adding && !req.startAdd -> adding = false
            else -> onClose()
        }
    }
    // "Who's playing?" for a specific controller: that controller gets exclusive control while it's open
    androidx.compose.runtime.DisposableEffect(req.controller?.deviceId) {
        com.metallic.chiaki.cloudpadui.data.InputGate.exclusiveDeviceId = req.controller?.deviceId
        onDispose { com.metallic.chiaki.cloudpadui.data.InputGate.exclusiveDeviceId = null }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0x99000000)).tap { }
            // "Who's playing?" for a newly connected controller: only THAT controller drives the popup; buttons from
            // any other gamepad are swallowed (incl. ○/Back, so another player can't dismiss it). Touch still works.
            .onPreviewKeyEvent { e ->
                val c = req.controller ?: return@onPreviewKeyEvent false
                val dev = e.nativeKeyEvent.device ?: return@onPreviewKeyEvent false
                com.metallic.chiaki.cloudpadui.data.Gamepads.isController(dev) && dev.id != c.deviceId
            },
        contentAlignment = Alignment.Center
    ) {
        // plain rectangle (no corner radius) in the side menu's grey
        Column(
            // sign-in: wide and short (more of a rectangle) so Sony's page can be scaled up; picker: compact
            Modifier.onFocusChanged { popupHasFocus = it.hasFocus }
                .popupCard(if (adding) 1120.dp else 860.dp, 40.dp, if (adding) 32.dp else 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val switching = switchTo
            val askedPad = req.controller
            val page = if (switching != null && askedPad != null) "switch" else if (!adding) "pick" else "add"
            val lastPage = remember { arrayOfNulls<String>(1) }
            MenuPage(page, back = page == "pick", animate = lastPage[0] != null) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (switching != null && askedPad != null) {
                        val (acc, from) = switching
                        Text("Switch controllers?", fontSize = byPhone(30.sp, 20.sp), fontWeight = FontWeight.W600, color = Palette.Text)
                        Spacer(Modifier.height(byPhone(14.dp, 6.dp)))
                        Text("${acc.onlineId} is playing on ${padName(from)}. Switch ${acc.onlineId} to this controller?",
                            fontSize = byPhone(16.sp, 14.sp), color = Palette.Text2, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(byPhone(40.dp, 20.dp)))
                        val yes = remember { FocusRequester() }
                        LaunchedEffect(Unit) { runCatching { yes.requestFocus() } }
                        Row(byPhone(Modifier.width(520.dp), Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(byPhone(16.dp, 0.dp))) {
                            DialogButton("Switch", primary = true, modifier = Modifier.weight(1f).focusRequester(yes)) {
                                // the pad it was on is let go, and not asked "Who's playing?" for that (it may be on the table)
                                letGo(Accounts.assign(ctx, prefs, askedPad.descriptor, acc, takeOver = true))
                                onClose()
                            }
                            DialogButton("Cancel", primary = false, modifier = Modifier.weight(1f)) { switchTo = null }
                        }
                        Spacer(Modifier.height(byPhone(16.dp, 4.dp)))
                    } else if (!adding) {
                        val c = asked
                        Text(if (c != null) "Who's playing?" else "Accounts", fontSize = byPhone(30.sp, 20.sp), fontWeight = FontWeight.W600, color = Palette.Text)
                        Spacer(Modifier.height(byPhone(14.dp, 6.dp)))
                        Text(
                            if (c != null) listOfNotNull(c.name, c.colorName).joinToString(" · ")
                            else "Accounts saved on this device",
                            fontSize = byPhone(16.sp, 14.sp), color = Palette.Text2
                        )
                        if (c != null) {
                            // only the asked controller drives this popup (InputGate): another pad's presses used to vanish
                            // without a trace, so it looked frozen. They flash this hint instead.
                            val openedAt = remember { com.metallic.chiaki.cloudpadui.data.InputGate.blockedPressAt }
                            var nudge by remember { mutableStateOf(false) }
                            LaunchedEffect(com.metallic.chiaki.cloudpadui.data.InputGate.blockedPressAt) {
                                if (com.metallic.chiaki.cloudpadui.data.InputGate.blockedPressAt == openedAt) return@LaunchedEffect
                                nudge = true; kotlinx.coroutines.delay(2500); nudge = false
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(
                                if (nudge) "Choose with " + (c.colorName?.let { "the $it controller" } ?: "the controller that just connected")
                                else "Choose who plays with this controller.",
                                fontSize = byPhone(15.sp, 13.sp), fontWeight = if (nudge) FontWeight.W600 else FontWeight.Normal,
                                color = if (nudge) Palette.Text else Palette.Text2, textAlign = TextAlign.Center
                            )
                        } else if (controllers.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text("To choose who plays on each controller: side menu → your profile → Assign controllers",
                                fontSize = byPhone(15.sp, 13.sp), color = Palette.Text2, textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(byPhone(48.dp, 22.dp)))

                        val first = remember { FocusRequester() }
                        val current = c?.let { Accounts.accountFor(it.descriptor) }
                        // focus the newly added account, else the controller's current account, else the main one
                        val focusId = newestId ?: current?.accountId ?: Accounts.accounts.firstOrNull()?.accountId
                        // opened from the side menu, the menu's focused row goes away in the same frame and focus could land
                        // on Home behind the popup (selector in the background): keep asking until it is in here (~0.6 s)
                        LaunchedEffect(focusId, adding) {
                            val until = android.os.SystemClock.uptimeMillis() + 600
                            runCatching { first.requestFocus() }
                            while (android.os.SystemClock.uptimeMillis() < until) {
                                androidx.compose.runtime.withFrameNanos { }
                                if (!popupHasFocus) runCatching { first.requestFocus() }
                            }
                        }
                        AccountsRow {
                            Accounts.accounts.forEach { a ->
                                // only what's true: which other connected pad already plays on this profile ("Signed in" /
                                // "Current profile" read as if that player were on this controller)
                                val other = otherPadOn(a)
                                AccountCircle(
                                    a, status = other?.let { "On ${padName(it)}" }.orEmpty(),
                                    modifier = (if (a.accountId == focusId) Modifier.focusRequester(first) else Modifier)
                                        .onFocusChanged { if (it.hasFocus) focusedAccount = a.accountId }
                                ) {
                                    when {
                                        // the plain account list (no controller asked, e.g. right after a sign-in): "done"
                                        c == null -> onClose()
                                        // taken by another connected pad: ask before moving it over
                                        other != null -> switchTo = a to other
                                        else -> {
                                            // a profile is on one controller at a time: a disconnected pad it was on is let go
                                            letGo(Accounts.assign(ctx, prefs, c.descriptor, a, takeOver = true))
                                            onClose()
                                        }
                                    }
                                }
                            }
                            AddCircle((if (Accounts.accounts.isEmpty()) Modifier.focusRequester(first) else Modifier)
                                .onFocusChanged { if (it.hasFocus) focusedAccount = null }) { adding = true }
                        }
                        Spacer(Modifier.height(byPhone(16.dp, 4.dp)))
                    } else {
                        if (LocalPhone.current != null) {
                            PhoneSignIn(prefs, busy, status, onNpsso = addAccount)
                            return@Column
                        }
                        Text("Add an account", fontSize = 30.sp, fontWeight = FontWeight.W600, color = Palette.Text)
                        if (status.isNotBlank()) {
                            Spacer(Modifier.height(byPhone(14.dp, 6.dp)))
                            Text(status, fontSize = 16.sp, color = Palette.Text2, textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(12.dp))
                        // same grey as the popup: Sony's page is transparent (as in the TV app), so it sits on the card itself
                        Box(Modifier.width(1040.dp).height(400.dp).background(Palette.Bg)) {
                            if (!busy) SonySignInWebView(prefs, Modifier.fillMaxSize(), onNpsso = addAccount)
                            else Text("Adding the account…", Modifier.align(Alignment.Center), color = Palette.Text2)
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
            SideEffect { lastPage[0] = page }
        }
        // button prompts, bottom right (as on the trophy list)
        if (!PhoneUi.quiet) Row(
            Modifier.align(Alignment.BottomEnd).padding(end = byPhone(40.dp, 20.dp), bottom = byPhone(28.dp, 20.dp))
                .clip(RoundedCornerShape(10.dp)).background(Color.Black).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            val claimed = req.controller != null && switchTo == null &&
                Accounts.accounts.firstOrNull { it.accountId == focusedAccount }?.let { otherPadOn(it) } != null
            if (!adding || switchTo != null) PadPrompt(Ic.psCross, if (claimed) "Switch controllers" else "Select")
            PadPrompt(Ic.psCircle, when {
                switchTo != null -> "Back"
                adding && !req.startAdd -> "Back"
                req.controller != null -> "Skip"
                else -> "Close"
            })
        }
    }
}

/** The profiles side by side; on a phone as many as fit, then the next line. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AccountsRow(content: @Composable () -> Unit) {
    if (LocalPhone.current == null) Row(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.Top) { content() }
    else androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

/** A PS5-style prompt: the face-button glyph on a white disc, then its label. */
@Composable
private fun PadPrompt(glyph: Int, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(24.dp).clip(RoundedCornerShape(50)).background(Color.White), contentAlignment = Alignment.Center) {
            androidx.tv.material3.Icon(androidx.compose.ui.res.painterResource(glyph), null, Modifier.size(13.dp), tint = Color(0xFF111214))
        }
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 15.sp, color = Palette.Text)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AccountCircle(a: PsnAccount, status: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            Surface(
                onClick = onClick,
                modifier = modifier.padding(6.dp).size(byPhone(112.dp, 76.dp)).tap(onClick).onFocusChanged { focused = it.isFocused },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
                colors = ClickableSurfaceDefaults.colors(containerColor = Color(0xFF34436A), focusedContainerColor = Color(0xFF34436A)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
            ) {
                if (a.avatarUrl.isNotBlank()) AsyncImage(a.avatarUrl, a.onlineId, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(a.onlineId.take(1).uppercase(), fontSize = byPhone(40.sp, 28.sp), fontWeight = FontWeight.W700, color = Palette.Text)
                }
            }
            PsFocusRing(focused, byPhone(62.dp, 44.dp), inset = 6.dp)
        }
        Spacer(Modifier.height(byPhone(14.dp, 6.dp)))
        Text(a.onlineId, fontSize = byPhone(16.sp, 13.sp), fontWeight = FontWeight.W500, color = Palette.Text, maxLines = 1,
            modifier = if (LocalPhone.current != null) Modifier.widthIn(max = 96.dp) else Modifier, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        // keeps the row height even when empty
        Text(status.ifEmpty { " " }, fontSize = 13.sp, color = Palette.Text2, maxLines = 1)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AddCircle(modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val a by animateFloatAsState(if (focused) 1f else 0.7f, tween(160), label = "addA")
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            Surface(
                onClick = onClick,
                modifier = modifier.padding(6.dp).size(byPhone(112.dp, 76.dp)).tap(onClick).onFocusChanged { focused = it.isFocused },
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
                colors = fadeSurfaceColors(focused, containerColor = Color(0x14FFFFFF), focusedContainerColor = Color(0x26FFFFFF)),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
            ) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = a }, contentAlignment = Alignment.Center) {
                    Text("+", fontSize = byPhone(46.sp, 32.sp), fontWeight = FontWeight.W300, color = Palette.Text)
                }
            }
            PsFocusRing(focused, byPhone(62.dp, 44.dp), inset = 6.dp)
        }
        Spacer(Modifier.height(8.dp))
        Text("Add account", fontSize = byPhone(16.sp, 13.sp), fontWeight = FontWeight.W500, color = Palette.Text)
        Text(if (LocalPhone.current != null) "With PS App" else "Sign in with QR", fontSize = 12.sp, color = Palette.Text2)
    }
}

/**
 * Sony's own sign-in page in TV mode (flags from PS Remote Play TV 9.5.0, see CLOUDPAD_QR_SIGNIN_AND_QUICK_LAUNCH.md):
 * the page draws the QR and polls while the user signs in on their phone. When it finishes, the ca.account.sony.com
 * `npsso` cookie is set and the page redirects to our redirect_uri — we read the cookie and hand it over.
 * Cookies are cleared first so it can't silently reuse a previous session (that would re-add the same account).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SonySignInWebView(prefs: Preferences, modifier: Modifier,
                               /** the phone layout: gets the page itself (its code is read, [PhoneSignIn]), laid out as on a TV ([PAGE_SCALE]) */
                               onPhone: ((WebView) -> Unit)? = null, onNpsso: (String) -> Unit) {
    val delivered = remember { AtomicBoolean(false) }
    // Sony's own loading spinner is laid out for a full-height page and shows cut off at the top of this box, so the
    // page stays hidden until it has loaded (and our CSS is in), with a centred "Loading…" of ours meanwhile
    var shown by remember { mutableStateOf(false) }
    Box(modifier) {
    if (!shown) Text("Loading…", Modifier.align(Alignment.Center), fontSize = 18.sp, color = Palette.Text2)
    AndroidView(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (shown) 1f else 0f }, factory = { ctx ->
        WebView(ctx).apply {
            setBackgroundColor(0)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Scale the whole page ~1.35x and let it lay out at the smaller CSS width, so the text and QR reflow
            // to fit (CSS zoom kept the original layout width and clipped the logo / text / QR)
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = false
            if (onPhone == null) setInitialScale((resources.displayMetrics.density * 160).toInt()) else { setInitialScale(PAGE_SCALE * 100); onPhone(this) }
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(true)
            cookies.setAcceptThirdPartyCookies(this, true)
            fun check() {
                val c = cookies.getCookie("https://ca.account.sony.com") ?: return
                val npsso = Regex("(?:^|;\\s*)npsso=([^;]+)").find(c)?.groupValues?.get(1) ?: return
                if (npsso.isNotBlank() && delivered.compareAndSet(false, true)) post { onNpsso(npsso) }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.toString().startsWith(PsnAuthConstants.REDIRECT_URI)) { check(); return true }
                    return false
                }
                override fun onPageFinished(view: WebView, url: String) {
                    // bigger QR + text, and no page background (the card's grey shows through)
                    view.evaluateJavascript(
                        "(function(){var s=document.getElementById('cp-style')||document.createElement('style');s.id='cp-style';" +
                        // transparent page; hide Sony's "Sign In" header box (our card already has a title)
                        "s.textContent='html,body,#root{background:transparent !important}[class*=\"header-box\"]{display:none !important}';" +
                        "(document.head||document.documentElement).appendChild(s)})()", null
                    )
                    check()
                    // Sony's app fetches the QR after the document loads: give it a moment so its spinner never shows
                    if (!url.startsWith(PsnAuthConstants.REDIRECT_URI)) view.postDelayed({ shown = true }, 700)
                }
            }
            cookies.removeAllCookies { loadUrl(signInUrl(prefs)) }
        }
    })
    }
}

private fun signInUrl(prefs: Preferences): String {
    fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    val duid = prefs.psnDuid.ifEmpty { com.metallic.chiaki.cloudplay.DuidUtil.generateDuid().also { prefs.psnDuid = it } }
    val params = listOf(
        "service_entity" to "urn:service-entity:psn",
        "response_type" to "code",
        "client_id" to PsnAuthConstants.CLIENT_ID,
        "redirect_uri" to PsnAuthConstants.REDIRECT_URI,
        "scope" to PsnAuthConstants.SCOPES,
        "request_locale" to "en_US",
        // PS Remote Play TV (o/C0200h): elements_visibility=showPSSignIn is what selects Sony's QR sign-in flow
        // (without it the page falls back to the e-mail form); plus its privacy + offline-access params
        "elements_visibility" to "showPSSignIn",
        "PlatformPrivacyWs1" to "minimal",
        "access_type" to "offline",
        "duid" to duid,
        "state" to java.util.UUID.randomUUID().toString(),
        // TV layout: Sony draws the "sign in with your phone" QR and handles the polling
        "ui" to "dsb",
        "support_scheme" to "aostvint",
        "hidePageElements" to "troubleSigningInLink",
        "showPSSignIn" to "true",
        "disableQRCodeFocus" to "true",
        "dontHandleGamepadEvent" to "true",
        "smcid" to "atv:ps-rp:signin"
    )
    return PsnAuthConstants.AUTHORIZE_ENDPOINT_V3 + "?" + params.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
}
