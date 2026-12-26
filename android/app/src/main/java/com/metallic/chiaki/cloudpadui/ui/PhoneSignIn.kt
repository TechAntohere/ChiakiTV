package com.metallic.chiaki.cloudpadui.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.webkit.WebView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.metallic.chiaki.common.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Signing in on a phone. Sony's page shows a QR code for a second device, and the phone is that device: the code's own
 * link is read off the page and opened in PS App. The page keeps waiting underneath and finishes by itself once the
 * sign-in is confirmed there, exactly as when the code is scanned.
 *
 * The page is laid out as wide as on a TV ([PAGE_W] x [PAGE_H]) and scaled down: on a narrow, upright page Sony answers
 * "Something went wrong" instead of the code, and the button here kept saying "Getting your sign-in link…" for good.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PhoneSignIn(prefs: Preferences, busy: Boolean, status: String, onNpsso: (String) -> Unit) {
    val ctx = LocalContext.current
    var web by remember { mutableStateOf<WebView?>(null) }
    var link by remember { mutableStateOf<Uri?>(null) }
    var opened by remember { mutableStateOf(false) }
    var showCode by remember { mutableStateOf(false) }
    var slow by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    // the code changes when it runs out: read again while this is open
    LaunchedEffect(web, busy) {
        val v = web ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        val since = android.os.SystemClock.uptimeMillis()
        // a new page (tried again, or the account couldn't be added): the link of the one before is no use any more
        slow = false; link = null; opened = false
        while (true) {
            delay(if (link == null) 700L else 3000L)
            readCode(v)?.let { link = it }
            slow = link == null && android.os.SystemClock.uptimeMillis() - since > 15_000L
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Sign in", style = phoneText(20f, 27f, 500))
        Text(when {
            busy -> "Adding the account…"
            status.isNotBlank() -> status
            opened -> "Confirm the sign-in in PS App, then come back here."
            else -> "Continue in PS App with the account you use there. There's no password to type."
        }, Modifier.padding(top = 6.dp, bottom = 16.dp), style = phoneText(14f, 20f, 400, Color(0xFFC4C7CC)).copy(textAlign = TextAlign.Center))
        if (!busy) {
            val ready = link
            PhoneButton(when { ready == null && slow -> "Try again"; ready == null -> "Getting your sign-in link…"; opened -> "Open PS App again"; else -> "Continue in PS App" },
                Modifier.fillMaxWidth(), solid = ready != null || slow) {
                if (ready != null) { opened = true; openSignIn(ctx, ready) } else if (slow) { slow = false; attempt++ }
            }
            // the page itself, covered: once its link is read the code shown is our own drawing of it (Sony's is tiny at this
            // size). Without one, asking for the code shows the page, so an error on it can be read
            BoxWithConstraints(Modifier.padding(top = 12.dp).fillMaxWidth()) {
                val density = LocalDensity.current.density
                val fit = maxWidth / (PAGE_W * PAGE_SCALE / density).dp
                val pageSeen = showCode && ready == null
                Box(Modifier.fillMaxWidth().height(if (pageSeen) maxWidth * PAGE_H / PAGE_W else if (showCode) 236.dp else 44.dp).clipToBounds(), contentAlignment = Alignment.Center) {
                    key(attempt) {
                        SonySignInWebView(prefs, Modifier.requiredSize((PAGE_W * PAGE_SCALE / density).dp, (PAGE_H * PAGE_SCALE / density).dp)
                            .graphicsLayer { scaleX = fit; scaleY = fit }, onPhone = { web = it }, onNpsso = onNpsso)
                    }
                    if (!pageSeen) Box(Modifier.fillMaxSize().background(popupColour()), contentAlignment = Alignment.Center) {
                        if (!showCode) PhoneButton("Show the QR code", Modifier.fillMaxWidth()) { showCode = true }
                        else ready?.let { uri ->
                            val code = remember(uri) { drawCode(uri.toString()) }
                            if (code != null) Image(code.asImageBitmap(), "QR code", Modifier.size(236.dp), filterQuality = FilterQuality.None)
                        }
                    }
                }
            }
            if (slow) Text("Sony's page didn't give a sign-in link. Check your connection and try again.", Modifier.padding(top = 10.dp),
                style = phoneText(12.5f, 17f, 400, Color(0xFF8A8F99)).copy(textAlign = TextAlign.Center))
        }
    }
}

/** The page's size in its own units (what it gets on a TV), and the pixels it is drawn with per unit. */
private const val PAGE_W = 650
private const val PAGE_H = 250
internal const val PAGE_SCALE = 2

/** Sony draws the code as an SVG with one dot per module: "<modules per side>:<the modules as hex, row by row>". */
private const val READ_DOTS = "(function(){var s=[].slice.call(document.querySelectorAll('svg')).filter(function(e){return e.viewBox&&e.viewBox.baseVal&&e.viewBox.baseVal.width>0&&" +
    "e.querySelectorAll('circle').length>200}).pop();if(!s)return '';var c=s.querySelectorAll('circle'),d=2*c[0].getAttribute('r'),n=Math.round(s.viewBox.baseVal.width/d),b=[],i,h='';" +
    "for(i=0;i<c.length;i++)b[Math.floor(c[i].getAttribute('cy')/d)*n+Math.floor(c[i].getAttribute('cx')/d)]=1;" +
    "for(i=0;i<n*n;i+=4)h+=((b[i]?8:0)+(b[i+1]?4:0)+(b[i+2]?2:0)+(b[i+3]?1:0)).toString(16);return n+':'+h})()"

/** The code's text from its dots, exact at any size; null when the page has none (or draws it another way). */
private suspend fun readDots(v: WebView): String? {
    val raw = withTimeoutOrNull(2000) {
        suspendCancellableCoroutine<String?> { c -> v.evaluateJavascript(READ_DOTS) { if (c.isActive) c.resume(it) } }
    }?.trim('"').orEmpty()
    val n = raw.substringBefore(':', "").toIntOrNull() ?: return null
    val hex = raw.substringAfter(':')
    if (n !in 21..177 || hex.length * 4 < n * n) return null
    return withContext(Dispatchers.Default) {
        val m = BitMatrix(n)
        for (i in 0 until n * n) if (Character.digit(hex[i / 4], 16) shr (3 - i % 4) and 1 == 1) m.set(i % n, i / n)
        runCatching { com.google.zxing.qrcode.decoder.Decoder().decode(m).text }.getOrNull()
    }
}

/** [text] as a QR code, one pixel per module with its white edge. */
private fun drawCode(text: String): Bitmap? = runCatching {
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
}.getOrNull()

/** The link in the QR code on [v]'s page right now; null when there's none yet, or it isn't PlayStation's own. */
private suspend fun readCode(v: WebView): Uri? {
    if (v.width <= 0 || v.height <= 0) return null
    val dots = readDots(v)
    val text = dots ?: readPicture(v) ?: return null
    val uri = Uri.parse(text)
    val ok = uri.scheme == "https" && isSony(uri.host.orEmpty())
    // the host only: the link itself signs in
    android.util.Log.i("PhoneSignIn", "sign-in code read (${if (dots != null) "dots" else "picture"}): ${uri.scheme}://${uri.host} ${if (ok) "" else "(not opened)"}")
    return uri.takeIf { ok }
}

/** The same from a picture of the page, should Sony draw the code some other way. */
private suspend fun readPicture(v: WebView): String? {
    val k = (900f / v.width).coerceAtMost(1f)
    val w = (v.width * k).toInt(); val h = (v.height * k).toInt()
    // the page is see-through: drawn on white
    val bmp = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
        Canvas(b).apply { drawColor(android.graphics.Color.WHITE); scale(k, k); translate(-v.scrollX.toFloat(), -v.scrollY.toFloat()); v.draw(this) }
    } }.getOrNull() ?: return null
    return withContext(Dispatchers.Default) {
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val src = RGBLuminanceSource(w, h, px)
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)
        listOf(src, src.invert()).firstNotNullOfOrNull { s -> runCatching { MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(s)), hints).text }.getOrNull() }
    }
}

private fun isSony(host: String): Boolean = host.lowercase().let { h ->
    listOf("playstation.com", "sonyentertainmentnetwork.com", "sony.com", "playstation.net", "playstation.app.link").any { h == it || h.endsWith(".$it") } }

/** PS App when it's installed, else whatever opens Sony's link (the browser: the same sign-in there). */
private fun openSignIn(ctx: Context, uri: Uri) {
    val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    if (runCatching { ctx.startActivity(Intent(view).setPackage("com.scee.psxandroid")) }.isSuccess) return
    if (runCatching { ctx.startActivity(view) }.isFailure)
        com.metallic.chiaki.cloudpadui.data.Notices.info("Couldn't open the sign-in", "Install PS App, or scan the QR code with another phone", Ic.friends)
}
