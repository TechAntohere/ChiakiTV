package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/*
 * The Friends buddy: in the stream menu the Friends icon's back square jumps out, hops along the top bar, drops onto
 * the Close card, says something about the stream, and hops back into the icon. Ported from the buddy animation editor
 * (buddy-animation-editor.html): the same steps, faces, lines and rules.
 */

/** Where the buddy's stops are (root px: the Friends icon, the Close card), and the icon's state while he's out. */
internal object BuddyStage {
    var icon by mutableStateOf<Rect?>(null)
    var card by mutableStateOf<Rect?>(null)
    /** the top bar clock's left edge (root px), or null when it's off: his hops along the bar stop short of it */
    var clockLeft by mutableStateOf<Float?>(null)
    /** the Close card has the selector: he stands on its ring (5 dp outside the card), not the card */
    var cardFocused by mutableStateOf(false)
    /** he's out: the icon's back square is gone and the front one centres */
    var out by mutableStateOf(false)
    /** he's crouching in the icon (sx, sy): its back square squashes */
    var iconSquash by mutableStateOf<Offset?>(null)
}

/** What the buddy knows about the user's consoles: the installed games' keys (concept ids and [versionKey]s), from Home. */
internal object BuddyContext {
    @Volatile var installedKeys: Set<String> = emptySet()
}

// ---- the Friends icon (two faces), drawn so the back one can leave it

/** The Friends icon (cp_ic_friends: two overlapping faces), drawn: the back face hides while the buddy is out and
 *  squashes while he crouches in it; the front one slides to the middle meanwhile. Reports where it is to the buddy. */
@Composable
internal fun FriendsIcon(modifier: Modifier, tint: Color) {
    val frontK by animateFloatAsState(if (BuddyStage.out) 1f else 0f, tween(350, easing = FastOutSlowInEasing), label = "friendsFront")
    DisposableEffect(Unit) { onDispose { BuddyStage.icon = null } }
    Canvas(modifier.onGloballyPositioned { BuddyStage.icon = it.boundsInRoot() }
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        val u = size.width / 24f
        scale(u, u, pivot = Offset.Zero) {
            if (!BuddyStage.out) {
                val sq = BuddyStage.iconSquash
                withTransform({ if (sq != null) scale(sq.x, sq.y, pivot = Offset(15.85f, 15.8f)) }) { iconFace(Offset(8.2f, 0.5f), tint) }
            }
            translate(3.85f * frontK, -3.85f * frontK) { iconFace(Offset(0.5f, 8.2f), tint) }
        }
    }
}

/** One face of the icon (24-unit grid): a rounded square with its eyes and smile cut out. */
private fun DrawScope.iconFace(o: Offset, c: Color) {
    drawRoundRect(c, o, Size(15.3f, 15.3f), CornerRadius(3.5f))
    for (ex in floatArrayOf(4.25f, 11.05f)) drawCircle(Color.Black, 1.15f, o + Offset(ex, 6f), blendMode = BlendMode.Clear)
    val smile = Path().apply { moveTo(o.x + 4.4f, o.y + 10.25f); quadraticBezierTo(o.x + 7.7f, o.y + 12.7f, o.x + 11f, o.y + 10.25f) }
    drawPath(smile, Color.Black, style = Stroke(1.85f, cap = StrokeCap.Round), blendMode = BlendMode.Clear)
}

// ---- the script

private enum class BLv { Icon, Row, Card }
private enum class BFace { Smile, Smirk, Question, Sing }
private class BSpot(val lv: BLv, val dx: Float)
private class BLine(val text: String, val ms: Int, val face: BFace, val look: Float? = null, val lookX: Float? = null)

private sealed interface BStep
/** a jump to [to]: [apex] dp above the higher end; [crouch] the squat before (0 = a rebound), [land] the squash after */
private class BHop(val to: BSpot, val apex: Float, val air: Int, val crouch: Int, val land: Int, val sq: Float = 1f) : BStep
/** momentum after a landing (after a hop with land 0): an in-between hop [apex] dp high, a skip, a skid to a stop */
private class BSlide(val to: BSpot, val apex: Float, val air: Int, val lean: Float) : BStep
/** standing still: [look] 1 down / -1 up, [lookX] -1 left / 1 right; [talk] plays the stream's lines here */
private class BWait(val ms: Int, val look: Float = 0f, val lookX: Float = 0f, val talk: Boolean = false, val shiver: Boolean = false) : BStep

// dx: dp to the right of the icon; Row = the top bar's floor (the Friends chip's bottom), Card = the Close card's top
private val STEPS: List<BStep> = listOf(
    BWait(600),                                                   // in the icon
    BHop(BSpot(BLv.Row, 41f), 30f, 580, 120, 150),                  // out of the icon
    BWait(230),
    BHop(BSpot(BLv.Row, 69f), 18f, 420, 120, 150),                  // a second hop along the row
    BWait(780, look = .7f),                                       // peeks over the edge
    BHop(BSpot(BLv.Card, 63f), 14f, 500, 120, 0, 1.25f),            // the bigger hop, nearly straight down, no stop on landing
    BSlide(BSpot(BLv.Card, 24f), 6f, 1000, 9f),                     // momentum: an in-between hop, a skip, a skid
    BWait(250),
    BWait(3600, look = 1f, lookX = -.6f, talk = true),            // talks, looking down at the title
    BWait(300),
    BHop(BSpot(BLv.Card, 46f), 16f, 410, 120, 150),                 // a step back right
    BWait(200),
    BHop(BSpot(BLv.Card, 68f), 18f, 430, 120, 150),                 // another before going up
    BWait(200),
    BWait(480, look = -1f),                                       // looks up at the row
    BWait(320, look = .6f),                                       // and back down
    BHop(BSpot(BLv.Row, 50f), 20f, 590, 420, 140, 1.3f),            // holds the squeeze, then the big jump up
    BWait(200),
    BWait(450, look = -.5f, lookX = -1f),                         // a glance at the icon
    BWait(450),                                                   // then back at you a moment
    BHop(BSpot(BLv.Icon, 0f), 9f, 520, 180, 0),                     // and into the icon
)

/** Horror games: he won't go down there. Out along the bar, a peek over the edge, and he talks from right there,
 *  shivering; then home. */
private val STEPS_HORROR: List<BStep> = listOf(
    BWait(600),
    BHop(BSpot(BLv.Row, 41f), 30f, 580, 120, 150),                  // out of the icon
    BWait(230),
    BHop(BSpot(BLv.Row, 69f), 18f, 420, 120, 150),                  // along the row
    BWait(900, look = .8f),                                         // peeks over the edge
    BWait(200, shiver = true),
    BWait(2800, look = -.3f, lookX = -.6f, talk = true, shiver = true), // "What was that noise?", shivering
    BWait(300, shiver = true),
    BWait(450, look = -.5f, lookX = -1f),                           // a glance at the icon
    BWait(300),
    BHop(BSpot(BLv.Icon, 0f), 9f, 480, 160, 0),                     // and home, quickly
)

private val LINES_PS4 = listOf(BLine("PS4 always had some classics", 3600, BFace.Smirk))
private val LINES_ASTRO = listOf(BLine("I AM ASTRO BOT", 3200, BFace.Sing, 0f, 0f))
private val LINES_INSTALLED = listOf(
    BLine("Why stream a game you already have installed?", 3200, BFace.Question, 0f, .3f),
    BLine("PS Plus is expensive you know?", 2900, BFace.Question, 0f, .3f))
/** Anything else (Remote Play, any game): one of these at random, never the same twice in a row. Looking at you. */
private val LINES_RANDOM = listOf(
    BLine("You having fun?", 2600, BFace.Smirk, 0f, .3f),
    BLine("Nice pick.", 2200, BFace.Smirk, 0f, .3f),
    BLine("Just checking in.", 2400, BFace.Smile, 0f, .3f),
    BLine("Don't forget to blink.", 2600, BFace.Question, 0f, .3f),
    BLine("Snack break soon?", 2400, BFace.Question, 0f, .3f),
    BLine("I'll be up here if you need me.", 2800, BFace.Smile, 0f, .3f),
    BLine("Looking good today.", 2400, BFace.Smirk, 0f, .3f),
    BLine("One more round?", 2400, BFace.Smirk, 0f, .3f),
    BLine("Hi!", 1800, BFace.Smile, 0f, .3f),
)
/** Horror games (the catalog's genre tag), said from up on the bar (STEPS_HORROR) */
private val LINES_HORROR = listOf(BLine("What was that noise?", 2800, BFace.Question))
private val ASTRO = Regex("""\bastro('?s)?\s*(play\s*room|bot)\b""", RegexOption.IGNORE_CASE)
/** the last line said from each pool (this run of the app), so none comes twice in a row */
private val lastPick = HashMap<List<BLine>, Int>()

private fun pick(pool: List<BLine>): List<BLine> {
    if (pool.size == 1) return pool
    val last = lastPick[pool] ?: -1
    var i = kotlin.random.Random.nextInt(pool.size)
    if (i == last) i = (i + 1 + kotlin.random.Random.nextInt(pool.size - 1)) % pool.size
    lastPick[pool] = i
    return listOf(pool[i])
}

/** He comes out by chance, so he stays a surprise: about a third of menu opens, never two in a row, 2 minutes apart at least. */
private object BuddyChance {
    private const val PERCENT = 35
    private const val GAP_MS = 120_000L
    private var lastShown = 0L
    private var shownLast = false

    fun roll(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val show = !shownLast && (lastShown == 0L || now - lastShown >= GAP_MS) &&
            kotlin.random.Random.nextInt(100) < PERCENT
        shownLast = show
        if (show) lastShown = now
        return show
    }
}

/** Whether the cloud catalog (the Library's genre tags) has [title] as a horror game. */
private suspend fun isHorror(ctx: android.content.Context, title: String): Boolean = runCatching {
    val key = versionKey(title)
    kotlinx.coroutines.withTimeoutOrNull(1500) { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetch(ctx) }
        ?.firstOrNull { versionKey(it.name) == key }?.genres
        ?.any { com.metallic.chiaki.cloudpadui.data.canonicalGenre(it) == "horror" } == true
}.getOrDefault(false)

/** What he says and how he moves, first match wins: an Astro game by its name; a cloud stream of a game installed on a
 *  console; a horror game (said from up on the bar, shivering); a PS4 game on the cloud; otherwise (Remote Play,
 *  anything else) a random line. A match has a 35 % chance of a random line (and the usual walk) instead, so it isn't
 *  the same every time. */
private suspend fun scriptFor(ctx: android.content.Context, m: StreamMenu): Pair<List<BLine>, List<BStep>> {
    val cloud = m.consoleKind == null
    val base = when {
        ASTRO.containsMatchIn(m.title) -> LINES_ASTRO
        cloud && versionKey(m.title) in BuddyContext.installedKeys -> LINES_INSTALLED
        cloud && isHorror(ctx, m.title) -> LINES_HORROR
        cloud && m.cloudPlatform?.contains("PS4", ignoreCase = true) == true -> LINES_PS4
        else -> null
    }
    val lines = if (base == null || kotlin.random.Random.nextInt(100) < 35) pick(LINES_RANDOM) else base
    return lines to (if (lines === LINES_HORROR) STEPS_HORROR else STEPS)
}

// ---- the timeline

private class BSeg(
    val kind: Int, val t0: Float, val dur: Float, val from: BSpot, val to: BSpot,
    val hop: BHop? = null, val slide: BSlide? = null, val prevHop: BHop? = null, val prevFrom: BSpot? = null,
    val look: Float = 0f, val lookX: Float = 0f, val talk: Boolean = false, val text: String? = null, val face: BFace = BFace.Smile,
    val shiver: Boolean = false,
)

private fun buildSegs(lines: List<BLine>, steps: List<BStep>): List<BSeg> {
    var pos = BSpot(BLv.Icon, 0f)
    var t = 0f
    val out = mutableListOf<BSeg>()
    for (s in steps) when (s) {
        is BHop -> { val d = (s.crouch + s.air + s.land).toFloat(); out += BSeg(0, t, d, pos, s.to, hop = s); t += d; pos = s.to }
        is BSlide -> {
            val pv = out.lastOrNull()
            out += BSeg(1, t, s.air.toFloat(), pos, s.to, slide = s, prevHop = pv?.hop, prevFrom = pv?.from); t += s.air; pos = s.to
        }
        is BWait -> if (s.talk) {
            // the lines in order, the bubble fading out between them (the face stays through the gap)
            lines.forEachIndexed { j, l ->
                if (j > 0) {
                    val pl = lines[j - 1]
                    out += BSeg(2, t, 350f, pos, pos, look = pl.look ?: s.look, lookX = pl.lookX ?: s.lookX, face = pl.face, shiver = s.shiver); t += 350f
                }
                out += BSeg(2, t, l.ms.toFloat(), pos, pos, look = l.look ?: s.look, lookX = l.lookX ?: s.lookX, talk = true, text = l.text,
                    face = l.face, shiver = s.shiver)
                t += l.ms
            }
        } else { out += BSeg(2, t, s.ms.toFloat(), pos, pos, look = s.look, lookX = s.lookX, shiver = s.shiver); t += s.ms }
    }
    return out
}

/** The stops in the overlay's px: [h] the icon's back face's feet, [floor] the top bar's, [cardTop] the Close card's. */
/** [rowK]: the bar's stops squeezed toward the icon (< 1 when a long name leaves little room before the clock) */
private class BAnchors(val h: Offset, val floor: Float, val cardTop: Float, val dp: Float, val rowK: Float = 1f) {
    fun at(s: BSpot) = Offset(h.x + s.dx * dp * (if (s.lv == BLv.Row) rowK else 1f),
        when (s.lv) { BLv.Icon -> h.y; BLv.Row -> floor; BLv.Card -> cardTop })
}

private class BPose(
    val x: Float, val y: Float, val sx: Float, val sy: Float, val gr: Float, val look: Float, val lookX: Float,
    val talk: Boolean, val show: Boolean, val iconSq: Offset?, val skew: Float, val text: String?, val face: BFace,
)

private const val GROW = 1.6f
private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun io(t: Float) = if (t < .5f) 2 * t * t else 1 - (-2 * t + 2).let { it * it } / 2
private fun cl(v: Float, a: Float = 0f, b: Float = 1f) = min(b, max(a, v))

/** A ballistic arc a -> b whose top is [apex] px above the higher end. */
private fun arc(a: Offset, b: Offset, apex: Float, s: Float): Offset {
    val top = min(a.y, b.y) - apex
    val hh = max(1f, a.y - top)
    val dd = b.y - a.y
    val bb = -2 * hh - 2 * sqrt(max(0f, hh * hh + hh * dd))
    val aa = dd - bb
    return Offset(lerp(a.x, b.x, s), a.y + bb * s + aa * s * s)
}

/** Momentum after a landing: a Hermite curve from the landing speed to rest (it only slows down), a touchdown squash,
 *  an in-between hop and a smaller skip, a lean that fades with the speed. Returns x, y, sx, sy, skew. */
private fun slideAt(g: BSeg, an: BAnchors, s: Float): FloatArray {
    val sl = g.slide!!
    val a = an.at(g.from); val b = an.at(g.to); val dist = b.x - a.x
    val ph = g.prevHop
    val inh = if (ph != null && ph.land == 0 && g.prevFrom != null) {
        val vx = (a.x - an.at(g.prevFrom).x) / ph.air
        if (sign(vx) == sign(dist)) abs(vx * sl.air) else 0f
    } else 0f
    var m0 = sign(dist) * max(inh, 1.6f * abs(dist))
    m0 = sign(m0) * min(abs(m0), 3 * abs(dist))
    val s2 = s * s; val s3 = s2 * s
    val x = (2 * s3 - 3 * s2 + 1) * a.x + (s3 - 2 * s2 + s) * m0 + (-2 * s3 + 3 * s2) * b.x
    val v = (6 * s2 - 6 * s) * a.x + (3 * s2 - 4 * s + 1) * m0 + (-6 * s2 + 6 * s) * b.x
    val vk = if (m0 != 0f) cl(v / m0) else 0f
    var y = lerp(a.y, b.y, s); var sx = 1f; var sy = 1f
    val sqIn = ph?.sq ?: 1f
    if (s < .12f) { val q = sin(s / .12f * PI.toFloat()) * sqIn; sx = 1 + .18f * q; sy = 1 - .24f * q }
    val bounce = sl.apex * an.dp
    if (bounce > 0) for ((s0, s1, k) in listOf(Triple(.12f, .44f, 1f), Triple(.44f, .62f, .4f))) if (s >= s0 && s < s1) {
        val q = (s - s0) / (s1 - s0); y -= bounce * k * 4 * q * (1 - q)
        val v2 = abs(1 - 2 * q); sy = 1 + .08f * v2 * k; sx = 1 - .05f * v2 * k
    }
    for ((s1, k) in listOf(.44f to .9f, .62f to .5f)) { val d = abs(s - s1); if (d < .05f) { val q = (1 - d / .05f) * k; sx = 1 + .14f * q; sy = 1 - .2f * q } }
    return floatArrayOf(x, y, sx, sy, sl.lean * vk * sign((a.x - b.x).takeIf { it != 0f } ?: 1f))
}

private fun poseAt(t: Float, segs: List<BSeg>, an: BAnchors): BPose {
    val g = segs.firstOrNull { t < it.t0 + it.dur } ?: segs.last()
    val u = t - g.t0
    var x: Float; var y: Float; var sx = 1f; var sy = 1f; var gr = GROW; var show = true; var iconSq: Offset? = null; var skew = 0f
    when (g.kind) {
        1 -> {
            val r = slideAt(g, an, cl(u / g.dur)); x = r[0]; y = r[1]; sx = r[2]; sy = r[3]; skew = r[4]; show = g.to.lv != BLv.Icon
        }
        2 -> {
            val p = an.at(g.from); x = p.x; y = p.y; show = g.from.lv != BLv.Icon; gr = if (show) GROW else 1f
            // standing: he breathes; talking: a little bob with the words; singing: he bounces to the beat
            val br = sin(t / 420f) * .025f
            val bob = if (g.talk) abs(sin(u / 150f)) * .06f else 0f
            sy = 1 + br - bob; sx = 1 - br * .6f + bob * .6f
            if (g.talk && g.face == BFace.Sing) { val h = abs(sin(u / 210f)); y -= 3 * an.dp / .8f * h; sy = 1 + .06f * h; sx = 1 - .04f * h }
            // scared: a quick little shiver (side to side, his height trembling)
            if (g.shiver) { x += sin(u / 14f) * .8f * an.dp; sy *= 1 - .03f * abs(sin(u / 23f)); sx *= 1 + .02f * abs(sin(u / 23f)) }
        }
        else -> {
            val h = g.hop!!
            val a = an.at(g.from); val b = an.at(g.to)
            val fromIcon = g.from.lv == BLv.Icon; val toIcon = g.to.lv == BLv.Icon
            val s = cl((u - h.crouch) / h.air)
            if (u < h.crouch) {
                // the squat: squeezes in over at most 150 ms, then holds (a long crouch = winding up), with a tiny tremble
                x = a.x; y = a.y
                val q = io(cl(u / min(h.crouch.toFloat(), 150f))); val hold = if (u > 150) sin(u / 22f) * .012f else 0f
                sx = 1 + .14f * q * h.sq + hold; sy = 1 - .24f * q * h.sq - hold
                if (fromIcon) { show = false; iconSq = Offset(sx, sy) }
            } else if (u < h.crouch + h.air) {
                val p = arc(a, b, h.apex * an.dp, s); x = p.x; y = p.y
                val v = abs(1 - 2 * s); sy = 1 + .1f * v * h.sq; sx = 1 - .06f * v * h.sq
            } else {
                x = b.x; y = b.y
                val q = sin((u - h.crouch - h.air) / max(1, h.land) * PI.toFloat()); sx = 1 + .18f * q * h.sq; sy = 1 - .24f * q * h.sq
                if (toIcon) { show = false; iconSq = Offset(sx, sy) }
            }
            gr = when { fromIcon && !toIcon -> lerp(1f, GROW, io(s)); toIcon && !fromIcon -> lerp(GROW, 1f, io(s)); fromIcon && toIcon -> 1f; else -> GROW }
        }
    }
    return BPose(x, y, sx, sy, gr, g.look, g.lookX, g.talk, show, iconSq, skew, g.text, g.face)
}

/** The scramble home when the list scrolls under him: one quick, startled hop from where he was (relative to the
 *  icon, so it follows the scroll) into the icon, shrinking; null once he's in. */
private fun scramblePose(u: Float, from: Offset, an: BAnchors): BPose? {
    val dur = 420f
    if (u >= dur) return null
    val s = u / dur
    val a = an.h + from
    val p = arc(a, an.h, 16 * an.dp, s)
    val v = abs(1 - 2 * s)
    return BPose(p.x, p.y, 1 - .06f * v, 1 + .12f * v, lerp(GROW, 1f, io(s)), -.6f, 0f, false, s < .97f, null, 0f, null, BFace.Smile)
}

// ---- the overlay

private val INK = Color(0xFF17181B)
private val BUBBLE = Color(0xFFF2F3F5)

/** Eased face values, carried frame to frame. */
private class BFaceState { var lift = 0f; var look = 0f; var lookX = 0f; var bub = 0f; var smirk = 0f; var q = 0f; var sing = 0f }

/**
 * The buddy, over the stream menu's first page ([active]); plays once each time the menu opens. Lays nothing out of
 * its own and takes no input: a drawing over the menu.
 */
@Composable
internal fun FriendsBuddy(m: StreamMenu, active: Boolean, modifier: Modifier) {
    val density = LocalDensity.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val dp = with(density) { 1.dp.toPx() }
    val s0 = 15.3f / 24f * 21f * dp          // his size in the icon (21 dp), grown by GROW once out
    var origin by remember { mutableStateOf(Offset.Zero) }
    var boxW by remember { mutableStateOf(0f) }
    var pose by remember { mutableStateOf<BPose?>(null) }
    var runT by remember { mutableStateOf(0f) }
    var text by remember { mutableStateOf("") }
    val fs = remember { BFaceState() }
    var bubSize by remember { mutableStateOf(IntSize.Zero) }

    DisposableEffect(Unit) { onDispose { BuddyStage.out = false; BuddyStage.iconSquash = null } }
    LaunchedEffect(active) {
        pose = null; BuddyStage.out = false; BuddyStage.iconSquash = null
        if (!active || !BuddyChance.roll()) return@LaunchedEffect
        val (lines, steps) = scriptFor(ctx, m)
        val segs = buildSegs(lines, steps)
        // a long account name pushes Friends right: his hops along the bar are squeezed to stop short of the clock
        val maxRowDx = steps.filterIsInstance<BHop>().filter { it.to.lv == BLv.Row }.maxOf { it.to.dx }
        val total = segs.last().let { it.t0 + it.dur }
        // until the icon and the Close card have been laid out
        while (BuddyStage.icon == null || BuddyStage.card == null) withFrameMillis { }
        val start = withFrameMillis { it }
        var last = start
        // the list scrolled under him: he scrambles straight back into the icon (the bubble gone at once)
        val startCardTop = BuddyStage.card?.top ?: 0f
        var scrambleAt = -1f
        var scrambleFrom = Offset.Zero
        // the card's selection flickers off for a frame or two while focus settles: he only steps down off the ring
        // once it has really gone for 350 ms
        var focusedAt = if (BuddyStage.cardFocused) start else -10_000L
        while (true) {
            val now = withFrameMillis { it }
            val t = (now - start).toFloat()
            if (t >= total) break
            val icon = BuddyStage.icon; val card = BuddyStage.card
            if (icon == null || card == null) { if (scrambleAt >= 0 || pose?.show == true) break; last = now; continue }
            // the eased look / bubble / face / ring lift, per 16 ms as in the editor
            val k = cl((now - last) / 16.7f, .25f, 4f).toDouble(); last = now
            fun ease(cur: Float, to: Float, f: Float) = cur + (to - cur) * (1 - Math.pow(1.0 - f, k).toFloat())
            if (BuddyStage.cardFocused) focusedAt = now
            // on the selector's ring while the Close card is selected (its outer edge: 5 dp out), eased up and down
            fs.lift = ease(fs.lift, if (now - focusedAt < 350) 5 * dp else 0f, .25f)
            val hx = icon.left + icon.width * 15.85f / 24f - origin.x
            val limit = (BuddyStage.clockLeft?.minus(origin.x) ?: (boxW - 16 * dp)) - 8 * dp - s0 * GROW / 2
            val rowK = cl((limit - hx) / (maxRowDx * dp), .2f, 1f)
            val an = BAnchors(Offset(hx, icon.top + icon.height * 15.8f / 24f - origin.y),
                icon.center.y + 25 * dp - origin.y, card.top - origin.y + .5f - fs.lift, dp, rowK)
            val planned = poseAt(t, segs, an)
            val scrolled = abs(card.top - startCardTop) > 24 * dp
            if (scrambleAt < 0 && scrolled) {
                if (!planned.show) break                       // still in the icon: he just stays there
                scrambleAt = t; scrambleFrom = Offset(planned.x - an.h.x, planned.y - an.h.y); fs.bub = 0f
            }
            val p = if (scrambleAt < 0) planned else scramblePose(t - scrambleAt, scrambleFrom, an) ?: break
            fs.look = ease(fs.look, p.look, .14f); fs.lookX = ease(fs.lookX, p.lookX, .14f); fs.bub = ease(fs.bub, if (p.talk) 1f else 0f, .2f)
            fs.smirk = ease(fs.smirk, if (p.face == BFace.Smirk) 1f else 0f, .2f)
            fs.q = ease(fs.q, if (p.face == BFace.Question) 1f else 0f, .2f)
            fs.sing = ease(fs.sing, if (p.face == BFace.Sing) 1f else 0f, .2f)
            if (p.text != null && p.text != text) text = p.text
            if (BuddyStage.out != p.show) BuddyStage.out = p.show
            BuddyStage.iconSquash = p.iconSq
            runT = t
            pose = p
        }
        pose = null; BuddyStage.out = false; BuddyStage.iconSquash = null
    }

    Box(modifier.onGloballyPositioned { origin = it.boundsInRoot().topLeft; boxW = it.size.width.toFloat() }) {
        Canvas(Modifier.matchParentSize()) {
            val p = pose ?: return@Canvas
            if (!p.show) return@Canvas
            withTransform({
                translate(p.x, p.y)
                scale(p.sx * p.gr, p.sy * p.gr, pivot = Offset.Zero)
                if (p.skew != 0f) transform(Matrix().apply { values[Matrix.SkewX] = tan(p.skew * PI.toFloat() / 180f) })
                val u = s0 / 15.3f
                scale(u, u, pivot = Offset.Zero)
                translate(-15.85f, -15.8f)
            }) { buddyFace(fs, runT) }
            // the bubble's tail, on him
            if (fs.bub > .02f && bubSize.height > 0) {
                val bt = p.y - s0 * GROW - bubSize.height - 9 * dp
                val tip = Path().apply {
                    moveTo(p.x - 5 * dp, bt + bubSize.height - .5f); lineTo(p.x + 5 * dp, bt + bubSize.height - .5f); lineTo(p.x, bt + bubSize.height + 5 * dp); close()
                }
                drawPath(tip, BUBBLE.copy(alpha = cl(fs.bub)))
            }
        }
        // the speech bubble above him: small, rectangular, pops in from its tail
        Box(Modifier
            .offset {
                val p = pose
                if (p == null) IntOffset(-10000, 0) else {
                    val bl = cl(p.x - bubSize.width * .35f, 8 * dp, max(8 * dp, boxW - bubSize.width - 8 * dp))
                    IntOffset(bl.roundToInt(), (p.y - s0 * GROW - bubSize.height - 9 * dp).roundToInt())
                }
            }
            .onSizeChanged { bubSize = it }
            .graphicsLayer {
                val p = pose
                val b = cl(fs.bub)
                alpha = if (p?.show == true) b else 0f
                val c = 1.9f; val pop = 1 + (c + 1) * (b - 1).let { it * it * it } + c * (b - 1).let { it * it }
                val sc = if (b < .02f) 0f else min(pop, 1.08f)
                scaleX = sc; scaleY = sc
                if (p != null && bubSize.width > 0) {
                    val bl = cl(p.x - bubSize.width * .35f, 8 * dp, max(8 * dp, boxW - bubSize.width - 8 * dp))
                    transformOrigin = TransformOrigin(cl((p.x - bl) / bubSize.width), 1f)
                }
            }
            .widthIn(max = 250.dp).clip(RoundedCornerShape(4.dp)).background(BUBBLE).padding(horizontal = 9.dp, vertical = 5.dp)) {
            Text(text, color = Color(0xFF101114), fontSize = 13.sp, lineHeight = 16.sp)
        }
        // the question face's ?, bobbing beside him
        Text("?", color = BUBBLE, fontSize = 16.sp, fontWeight = FontWeight.W700, modifier = Modifier
            .offset {
                val p = pose ?: return@offset IntOffset(-10000, 0)
                IntOffset((p.x + s0 * GROW / 2 + 4 * dp).roundToInt(), (p.y - s0 * GROW * .95f + sin(runT / 300f) * 2 * dp).roundToInt())
            }
            .graphicsLayer { alpha = if (pose?.show == true) cl(fs.q) else 0f })
        // singing: notes floating up
        for (j in 0 until 3) Text(if (j == 1) "♫" else "♪", color = BUBBLE, fontSize = 14.sp, modifier = Modifier
            .offset {
                val p = pose ?: return@offset IntOffset(-10000, 0)
                val ph = ((runT / 1000f + j * .47f) % 1.4f) / 1.4f
                IntOffset((p.x + s0 * GROW / 2 + 2.5f * dp + ph * 12.5f * dp + sin(ph * 6 + j) * 3.75f * dp).roundToInt(),
                    (p.y - s0 * GROW * .6f - ph * 32.5f * dp).roundToInt())
            }
            .graphicsLayer {
                val ph = ((runT / 1000f + j * .47f) % 1.4f) / 1.4f
                alpha = if (pose?.show == true) cl(fs.sing) * sin(ph * PI.toFloat()) else 0f
            })
    }
}

/** His face, in the icon's units (his square at 8.2, 0.5, 15.3 across): smile / smirk / question / sing. */
private fun DrawScope.buddyFace(fs: BFaceState, t: Float) {
    drawRoundRect(Palette.Text, Offset(8.2f, .5f), Size(15.3f, 15.3f), CornerRadius(3.5f))
    val blink = if (t % 3100f > 2950f) .15f else 1f
    val ho = cl(fs.sing)
    val k = if (fs.sing > .5f) 1f else blink
    // only the eyes look; the mouth stays
    val ox = 1.2f * fs.lookX
    val oy = if (fs.look > 0) 1.15f * fs.look else 1.3f * fs.look
    if (ho < 1f) {
        val eye = INK.copy(alpha = 1 - ho)
        val rl = lerp(1.15f, .95f, fs.q)
        drawOval(eye, Offset(12.45f + ox - rl, 6.5f + oy - rl * k), Size(2 * rl, 2 * rl * k))
        val ry = 6.5f + oy - 1.3f * fs.q
        drawOval(eye, Offset(19.25f + ox - 1.15f, ry - 1.15f * k), Size(2.3f, 2.3f * k))
    }
    if (ho > 0f) for (cx in floatArrayOf(12.45f, 19.25f)) {
        val chev = Path().apply { moveTo(cx - 1.4f + ox, 7.6f + oy); lineTo(cx + ox, 5.75f + oy); lineTo(cx + 1.4f + ox, 7.6f + oy) }
        drawPath(chev, INK.copy(alpha = ho), style = Stroke(1.1f, cap = StrokeCap.Butt, join = StrokeJoin.Miter, miter = 10f))
    }
    // the mouth: the smile, eased toward the smirk (up on the right) or the question's flat little line
    val smile = floatArrayOf(12.6f, 10.75f, 15.9f, 13.2f, 19.2f, 10.75f)
    val smirk = floatArrayOf(14.4f, 11.7f, 16.9f, 12.5f, 18.7f, 10.8f)
    val quest = floatArrayOf(14.3f, 11.9f, 16.3f, 11.5f, 18.3f, 11f)
    val mm = FloatArray(6) { i -> lerp(lerp(smile[i], smirk[i], fs.smirk), quest[i], fs.q) }
    val mouth = Path().apply { moveTo(mm[0], mm[1]); quadraticBezierTo(mm[2], mm[3], mm[4], mm[5]) }
    drawPath(mouth, INK, style = Stroke(1.9f, cap = StrokeCap.Round))
}
