package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.IntOffset
import androidx.tv.material3.Text
import com.pylux.stream.R
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/**
 * Debug "Release end card" (the release video): instead of Home coming back after a cloud stream's close dissolve, the
 * New Gen Wave sinks to the lower part of the screen, fans out (no knot in the middle) and turns neon green on the left
 * to blue on the right, a faint diagonal pattern of the controller symbols fades in behind it, and Antonio's controller
 * logo with "ChiakiTV / Release" fades in above it. Any button brings Home back.
 *
 * [k] is how far the wave has gone (0 Home's wave, 1 the card's). It's read by the wave's builders, some off the UI thread
 * (Particles' WAVE_EXEC), so it's a plain volatile; the backdrop's and the lockup's fades are Compose state.
 */
object ReleaseCard {
    /** the card is up: Home's content stays hidden, a button press takes it down */
    var active by mutableStateOf(false)
    /** the wave's move to the card's look, 0..1 */
    @Volatile var k = 0f
    /** the dark symbol backdrop under the wave (and the veils and game art giving way to it), 0..1 */
    var bgK by mutableFloatStateOf(0f)
    /** the logo and text, 0..1 */
    var cardK by mutableFloatStateOf(0f)

    fun dismiss() { active = false }

    // ---- the wave (Particles.kt and CloseDissolve.kt read these; at k = 0 they're Home's own numbers) ----
    /** the share of the screen's height a centred 16:9 frame covers (0.9 on a 16:10 tablet, 1 on a TV): the card is
     *  laid out in that frame, so a recording cropped to 16:9 loses nothing */
    @Volatile var band = 1f
    /** the wave's centre line height (NDC, +up): Home's 0.40, the card's 76% down the 16:9 frame */
    fun centre(): Float = home + (cardCentre() - home) * k
    /** Home's own: a little higher on a phone, whose low screen puts the widgets and games over more of it */
    private val home: Float get() = if (PhoneUi.active) 0.54f else 0.40f
    private fun cardCentre(): Float = 1f - 2f * ((1f - band) / 2f + 0.76f * band)
    /** the top of the card's wave (its highest strand, about), as a share of the screen's height from the top */
    fun waveTopFrac(): Float = (1f - cardCentre()) / 2f - 0.17f
    /** the lanes' spread about the centre, from the bend term's cosine [c]. Home's swings through 0 (every strand
     *  crossing at one point: the knot); the card's keeps a band at least 0.6 of its width, wider (0.17) */
    fun bend(c: Float): Float = if (k <= 0f) 0.10f * c else 0.10f * c * (1f - k) + k * 0.17f * (0.6f + 0.4f * c)
    /** how far the strands fan out across their lanes (Home 1.7) */
    fun spread(): Float = 1.7f + 0.8f * k
    /** how deep the bundle's travelling pinch goes (Home 0.55) */
    fun pinch(): Float = 0.55f - 0.35f * k

    /** the strands' colour at [x] (0 left .. 1 right): neon green, then vivid blue past the middle */
    fun tintAt(x: Float): Int {
        val u = ((x - 0.40f) / 0.20f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        return mixRgb(NEON_GREEN, VIVID_BLUE, u)
    }
    const val NEON_GREEN = 0x1EFF96
    const val VIVID_BLUE = 0x2F66FF

    internal fun mixRgb(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) + ((((b shr s) and 255) - ((a shr s) and 255)) * t)).toInt().coerceIn(0, 255)
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** Called where Home would come back after a close dissolve: with the switch on, the card goes up instead. */
    fun takeOver(): Boolean {
        if (!com.metallic.chiaki.cloudpadui.data.DebugFlags.releaseEndCard) return false
        active = true
        return true
    }
}

private val EASE = CubicBezierEasing(0.33f, 0f, 0.2f, 1f)

/** Runs the card's animations (in Home's backdrop, on Home's frame clock) */
@Composable
private fun ReleaseCardAnimator() {
    val wave = remember { Animatable(0f) }
    val bg = remember { Animatable(0f) }
    val card = remember { Animatable(0f) }
    LaunchedEffect(ReleaseCard.active) {
        if (ReleaseCard.active) {
            kotlinx.coroutines.coroutineScope {
                launch { wave.animateTo(1f, tween(1800, easing = EASE)) { ReleaseCard.k = value } }
                launch { bg.animateTo(1f, tween(1200, easing = EASE)) { ReleaseCard.bgK = value } }
                launch { kotlinx.coroutines.delay(1100); card.animateTo(1f, tween(900, easing = EASE)) { ReleaseCard.cardK = value } }
            }
        } else if (wave.value > 0f || bg.value > 0f || card.value > 0f) {
            kotlinx.coroutines.coroutineScope {
                launch { card.animateTo(0f, tween(300)) { ReleaseCard.cardK = value } }
                launch { wave.animateTo(0f, tween(900, easing = EASE)) { ReleaseCard.k = value } }
                launch { bg.animateTo(0f, tween(700, easing = EASE)) { ReleaseCard.bgK = value } }
            }
        }
    }
}

/**
 * Under the wave, over the game art: the card's dark backdrop with its faint symbol pattern (Antonio's symbols, as the
 * close dissolve draws them, ~110 px at 1080p, packed tight, the grid turned 14 degrees). Drawn once, faded as a layer.
 */
@Composable
internal fun ReleaseCardBackdrop() {
    ReleaseCardAnimator()
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = ReleaseCard.bgK }.drawWithCache {
        ReleaseCard.band = (size.width * 9f / 16f / size.height).coerceAtMost(1f)
        val s = size.width / 1920f
        val sym = 110f * s
        val u = sym / 19f                        // the circle's outer edge is 19 units across
        val step = sym * 1.2f
        val diag = kotlin.math.hypot(size.width, size.height)
        val n = (diag / step).toInt() + 3
        val tri = Path(); val sq = Path(); val cross = Path(); val circles = ArrayList<Offset>()
        for (i in -n / 2..n / 2) for (j in -n / 2..n / 2) {
            val cx = j * step + (if (i and 1 == 1) step / 2f else 0f); val cy = i * step
            when (((j + 2 * i) % 4 + 4) % 4) {
                0 -> {   // triangle: centre line inradius 4.12 (a 32-unit cell's 10.77..23.13), sharp corners
                    val r = 4.12f * u / cos(Math.PI / 3).toFloat(); val oy = cy + 1f * u
                    for (v in 0..2) {
                        val a = -Math.PI / 2 + v * 2 * Math.PI / 3
                        val x = cx + r * cos(a).toFloat(); val y = oy + r * sin(a).toFloat()
                        if (v == 0) tri.moveTo(x, y) else tri.lineTo(x, y)
                    }
                    tri.close()
                }
                1 -> circles += Offset(cx, cy)
                2 -> {   // cross: bars 22.5 long, cut square
                    val h = 22.54f / 2f * u * 0.7071f
                    cross.moveTo(cx - h, cy - h); cross.lineTo(cx + h, cy + h)
                    cross.moveTo(cx + h, cy - h); cross.lineTo(cx - h, cy + h)
                }
                else -> { val hs = 7.12f * u; sq.addRect(androidx.compose.ui.geometry.Rect(cx - hs, cy - hs, cx + hs, cy + hs)) }
            }
        }
        val line = Stroke(width = 3.8f * u, join = StrokeJoin.Miter, miter = 4f)
        val crossLine = Stroke(width = 3.5f * u, cap = StrokeCap.Butt)
        val wash = Brush.horizontalGradient(listOf(Color(0xFF1EFF96), Color(0xFF2F66FF)))
        val ink = Color.White.copy(alpha = 0.045f)
        onDrawBehind {
            drawRect(Color(0xFF06080E))
            drawRect(wash, alpha = 0.05f)
            translate(size.width / 2f, size.height / 2f) {
                rotate(-14f, pivot = Offset.Zero) {
                    drawPath(tri, ink, style = line)
                    drawPath(sq, ink, style = line)
                    drawPath(cross, ink, style = crossLine)
                    for (c in circles) drawCircle(ink, radius = 7.6f * u, center = c, style = line)
                }
            }
        }
    })
}

/** Antonio's controller logo (Group 32.svg, 387 x 269): the outline's 44-wide stroke kept inside its shape, two bars */
private const val LOGO_D = "M383.511 164.986C374.496 100.073 357.366 62.2078 349.252 44.1766C343.843 33.3578 326.713 0 285.241 0C269.013 0 254.588 9.01563 240.163 18.9328C240.163 18.9328 215.821 17.1297 193.282 17.1297C170.743 17.1297 145.499 18.9328 145.499 18.9328C131.074 9.91719 116.649 0 100.421 0C59.8505 0 41.8192 33.3578 36.4099 44.1766C28.2958 62.2078 10.2646 100.975 2.15049 164.986C-0.554195 188.427 -5.06201 242.52 20.1817 259.65C28.2958 265.059 67.063 269.567 70.6693 267.764C80.5864 262.355 90.5036 217.277 104.929 193.836C108.535 188.427 110.338 184.82 115.747 181.214C121.157 177.608 130.172 178.509 145.499 178.509H241.065C256.391 178.509 265.407 177.608 270.816 181.214C276.225 184.82 278.029 187.525 281.635 193.836C296.06 217.277 305.977 262.355 315.894 267.764C319.501 269.567 358.268 265.059 366.382 259.65C390.724 242.52 387.118 188.427 383.511 164.986Z"

@OptIn(ExperimentalTextApi::class)
private fun inter(weight: Int) = Font(R.font.inter, weight = FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))
private val CardHeavy = FontFamily(inter(800))
private val CardRegular = FontFamily(inter(420))

/** Over Home: the logo and "ChiakiTV / Release", centred in the space above the sunk wave. */
@Composable
internal fun ReleaseCardOverlay() {
    val cardK = ReleaseCard.cardK
    if (cardK <= 0f) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val d = LocalDensity.current
        val wPx = with(d) { maxWidth.toPx() }; val hPx = with(d) { maxHeight.toPx() }
        val s = wPx / 1920f
        val logo = remember { PathParser().parsePathString(LOGO_D).toPath() }
        val big = with(d) { (180f * s).toSp() }; val small = with(d) { (92f * s).toSp() }
        val tight = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both))
        // the lockup's centre: half way between the 16:9 frame's top and the wave
        val band = (wPx * 9f / 16f / hPx).coerceAtMost(1f)
        val frameTop = (1f - band) / 2f * hPx
        val cy = (frameTop + ReleaseCard.waveTopFrac() * hPx - 30f * s) / 2f
        val rise = (1f - cardK) * 36f * s
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = cardK; translationY = rise }) {
            Row(
                Modifier.align(Alignment.TopCenter).offset { IntOffset(0, (cy - 162f * s).toInt()) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Canvas(Modifier.size(with(d) { (467f * s).toDp() }, with(d) { (324f * s).toDp() })) {
                    val k = size.width / 387f
                    // the logo: its stroke kept inside the shape (the SVG's mask), and the bars
                    scale(k, k, pivot = Offset.Zero) {
                        clipPath(logo) { drawPath(logo, Color(0xFFF8FAFF), style = Stroke(width = 44f, join = StrokeJoin.Round)) }
                        for (bx in floatArrayOf(143.828f, 214.13f))
                            drawRoundRect(Color(0xFFF8FAFF), topLeft = Offset(bx, 60.2115f), size = Size(27.6983f, 74f), cornerRadius = CornerRadius(2f, 2f))
                    }
                }
                Spacer(Modifier.width(with(d) { (90f * s).toDp() }))
                Column(verticalArrangement = Arrangement.spacedBy(with(d) { (22f * s).toDp() })) {
                    Text("ChiakiTV", color = Color(0xFFFAFBFF), fontSize = big, fontFamily = CardHeavy,
                        letterSpacing = with(d) { (-6f * s).toSp() }, maxLines = 1, style = tight)
                    Text("Release", color = Color(0xFFCDD7EB), fontSize = small, fontFamily = CardRegular,
                        maxLines = 1, style = tight, modifier = Modifier.offset { IntOffset((6f * s).toInt(), 0) })
                }
            }
        }
    }
}
