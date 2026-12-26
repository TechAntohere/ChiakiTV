package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.*
import com.metallic.chiaki.cloudpadui.data.ConnectionTest
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.pylux.stream.R
import kotlinx.coroutines.launch

/** One connection test on screen: the network is known at once, the cloud result after the test. */
internal class ConnectionTestUi(context: Context) {
    private val app = context.applicationContext
    var network by mutableStateOf(ConnectionTest.network(app))
    var result by mutableStateOf<ConnectionTest.Result?>(null)
    var running by mutableStateOf(false)
    private var generation = 0

    /** (Re)starts the test in [scope]; a test already running is superseded. */
    fun start(scope: kotlinx.coroutines.CoroutineScope) {
        val gen = ++generation
        network = ConnectionTest.network(app)
        result = null
        running = true
        scope.launch {
            val r = ConnectionTest.run(app, isCancelled = { gen != generation })
            if (gen != generation) return@launch
            network = r.network
            result = r
            running = false
        }
    }

    fun cancel() { generation++; running = false }
}

// PlayStation's Wi-Fi glyph (QMaster iconid_animation_wifi_connecting.png) redrawn from its pixels on a 24 grid: a
// square, and three rings centred inside its top-right corner, each cut by the lines x = 5.455 and y = 18.364
private const val WIFI_SQUARE = "M2 16.545h5.636v5.455H2z"
private val WIFI_RINGS = listOf(
    "M5.455 11.321A5.673 5.673 0 0 1 12.498 18.364H10.096A3.436 3.436 0 0 0 5.455 13.723z",
    "M5.455 6.764A10.127 10.127 0 0 1 17.055 18.364H15.061A8.164 8.164 0 0 0 5.455 8.758z",
    "M5.455 2.196A14.655 14.655 0 0 1 21.623 18.364H19.608A12.655 12.655 0 0 0 5.455 4.211z",
)
// Ethernet in the same solid style: an RJ45 plug (body with its four contacts, latch, cable)
private const val ETHERNET = "M5 3h14a1 1 0 0 1 1 1v9a1 1 0 0 1 -1 1h-3v2h-8v-2H5a1 1 0 0 1 -1 -1V4a1 1 0 0 1 1 -1z" +
    "M7.5 6v3h1.4V6z M10.1 6v3h1.4V6z M12.6 6v3h1.4V6z M15.1 6v3h1.4V6z M10.6 16h2.8v5.5h-2.8z"

/** The Wi-Fi glyph with [lit] rings lit (signal strength 0..3), the others dim; the square is always lit. */
private fun wifiGlyph(lit: Int): ImageVector = ImageVector.Builder(
    defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f
).apply {
    addPath(addPathNodes(WIFI_SQUARE), fill = SolidColor(Color.White))
    WIFI_RINGS.forEachIndexed { i, d ->
        addPath(addPathNodes(d), fill = SolidColor(Color.White), fillAlpha = if (lit >= i + 1) 1f else 0.25f)
    }
}.build()

private val ethernetGlyph: ImageVector by lazy {
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
        addPath(addPathNodes(ETHERNET), fill = SolidColor(Color.White), pathFillType = PathFillType.EvenOdd)
    }.build()
}

/**
 * The test itself: the connection on the left, the cloud on the right, dots between them that travel while it runs and
 * all stay lit when it's done; then one line - the verdict, the best server with its latency, the link speed.
 */
@Composable
internal fun ConnectionTestBody(ui: ConnectionTestUi, intro: Boolean) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // kept in the layout when hidden: the icons and result stay where they are when the test finishes
        Text("Checking how fast you reach the PlayStation cloud. It takes a few seconds and doesn't start a game.",
            fontSize = byPhone(16.sp, 14.sp), lineHeight = byPhone(23.sp, 20.sp), color = Palette.Text2, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = if (intro) 1f else 0f })
        Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            val net = ui.network
            val glyph = remember(net.link, net.signal) {
                if (net.link == ConnectionTest.Link.ETHERNET) ethernetGlyph else wifiGlyph(net.signal)
            }
            Icon(glyph, null, Modifier.size(byPhone(56.dp, 44.dp)), tint = Color.Unspecified)
            Spacer(Modifier.width(byPhone(34.dp, 16.dp)))
            TestDots(running = ui.running)
            Spacer(Modifier.width(byPhone(34.dp, 16.dp)))
            Icon(painterResource(R.drawable.ic_set_cloud), null, Modifier.size(byPhone(62.dp, 48.dp)), tint = Palette.Text)
        }
        // "Testing..." and the result crossfade (the result snapped in before)
        androidx.compose.animation.Crossfade(targetState = ui.result to ui.running,
            animationSpec = androidx.compose.animation.core.tween(300), label = "connTest") { (r, running) ->
        Column(Modifier.fillMaxWidth().heightIn(min = 62.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (r == null) Text(if (running) "Testing…" else "", fontSize = 16.sp, color = Palette.Text2)
            else {
                Text(r.title, fontSize = byPhone(22.sp, 18.sp), fontWeight = FontWeight.W600, color = Palette.Text, textAlign = TextAlign.Center)
                if (r.detail.isNotEmpty()) Text(r.detail, fontSize = byPhone(16.sp, 14.sp), color = Palette.Text2, textAlign = TextAlign.Center)
            }
        }
        }
    }
}

/** Seven dots: a light travels along them from the connection to the cloud while testing; all lit when done. */
@Composable
private fun TestDots(running: Boolean) {
    val t = if (running) rememberInfiniteTransition(label = "dots")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "dotsT") else null
    Row(horizontalArrangement = Arrangement.spacedBy(byPhone(16.dp, 10.dp))) {
        repeat(7) { i ->
            Box(Modifier.size(8.dp).graphicsLayer {
                alpha = if (t == null) 1f else {
                    // each dot peaks 0.12 s after the one before it (as the preview's CSS)
                    val p = ((t.value - i * 0.0857f) % 1f + 1f) % 1f
                    val glow = when {
                        p < 0.3f -> p / 0.3f
                        p < 0.6f -> (0.6f - p) / 0.3f
                        else -> 0f
                    }
                    0.18f + 0.82f * glow
                }
            }.clip(RoundedCornerShape(50)).background(Color.White))
        }
    }
}

/** Settings › Cloud › Test connection: the test on its own card (the getting-started tips end with the same test). */
object ConnectionTestDialog {
    fun show(activity: Activity, onClosed: () -> Unit = {}) {
        val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
        val ui = ConnectionTestUi(activity)
        val view = ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                        val scope = rememberCoroutineScope()
                        LaunchedEffect(Unit) { ui.start(scope) }
                        val first = remember { FocusRequester() }
                        LaunchedEffect(ui.running) { runCatching { first.requestFocus() } }
                        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                            Column(Modifier.popupCard(760.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text("Connection test", fontSize = byPhone(26.sp, 20.sp), fontWeight = FontWeight.W600, color = Palette.Text)
                                ConnectionTestBody(ui, intro = ui.result == null)
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    if (ui.running) {
                                        DialogButton("Cancel", primary = false, modifier = Modifier.weight(1f).focusRequester(first)) {
                                            ui.cancel(); d.dismiss()
                                        }
                                    } else {
                                        DialogButton("Done", primary = true, modifier = Modifier.weight(1f).focusRequester(first)) { d.dismiss() }
                                        DialogButton("Test again", primary = false, modifier = Modifier.weight(1f)) { ui.start(scope) }
                                    }
                                }
                            }
                        }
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
        d.setOnDismissListener { ui.cancel(); onClosed() }
        d.show()
    }
}
