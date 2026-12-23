package com.metallic.chiaki.cloudpadui.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The cloud waiting screen's lane while a server is allocated, beside the status words. The buddy (the queue's figure,
 * his eyes free to look around) throws the cloud a paper plane with Recently Played's gamepad on it; the cloud thinks for
 * as long as the server takes, throws back a key near the end and clears like mist where the queue's door stands, the
 * door drawing itself in behind it. He walks over, the key fades at the door, the door opens when the stream starts and
 * he walks in when its first frame is there ([QueueWalk.holdUntil] holds the reveal till then). A queue: the same door
 * forms, the people ahead (3 at most) walk in from the right past him, and from there it's the queue screen as it is
 * ([QueueScene], him last in line). A failure: the cloud is sad and sends the plane back crumpled.
 * The approved preview (Buddy Cloud Connect) ported: the queue lane's 200 x 30 dp, its timings and easings.
 */

/** the plain words for the server's status (its steps read as jargon): the queue keeps the queue screen's own label */
internal fun cloudStatusWords(status: String?): String {
    val s = status.orEmpty()
    STEP.find(s)?.let { m ->
        val n = m.groupValues[1].toIntOrNull() ?: 0
        return when { n >= 7 -> "Almost there…"; n >= 4 -> "Preparing your game…"; else -> "Finding a server…" }
    }
    return when {
        s.startsWith("Starting stream", ignoreCase = true) -> "Starting…"
        s.contains("Allocating", ignoreCase = true) -> "Almost there…"
        // short: the row has ~215 dp beside the lane ("Closing your last session…" wrapped onto two lines)
        s.contains("old session", ignoreCase = true) -> "Closing last session…"
        s.contains("Migrating", ignoreCase = true) -> "Moving your data…"
        s.contains("library", ignoreCase = true) -> "Adding to library…"
        s.contains("Requesting", ignoreCase = true) -> "Finding a server…"
        else -> "Getting ready…"
    }
}

private val STEP = Regex("""Step (\d+) of""")
private val QUEUE = Regex("""Queue position: (\d+)""")

// the app's icons: the cloud (ic_set_cloud's outline, filled), a paper dart (nose left) and Recently Played's gamepad
private const val CLOUD_D = "M7 18a4 4 0 0 1-.4-8A5 5 0 0 1 16 9.2 3.6 3.6 0 0 1 17.5 18z"
private const val DART_D = "M-13,0 L11,-10 L6,0 L11,10 Z"
private const val PAD_D = "M27.652 21.14c-2.271-1.405-4.487-3.244-7.081-3.244-4.201 0-8.02 3.524-8.273 7.814h-.005S10.12 38.61 9.88 42.363c-.237 3.742 3.358 3.742 4.479 3.742 1.463 0 3.82-.631 5.02-2.067 2.175-2.640 3.550-4.991 4.910-7.516h15.423c1.359 2.525 2.732 4.877 4.908 7.516 1.202 1.436 3.559 2.067 5.022 2.067 1.117 0 4.713 0 4.476-3.742-.237-3.753-2.410-16.653-2.410-16.653h-.004c-.253-4.290-4.072-7.814-8.273-7.814-2.596 0-4.813 1.839-7.081 3.245h-8.700z"
private const val KEY_D = "M2.1,0 H8.6 M6.6,0 v1.8 M8.4,0 v1.8"
private const val CRUMPLE_D = "M-2,-1 L0,.6 L1.6,-1.5 M-1,1.6 L.5,.5 L2,1.6"

/** the cloud at its icon's 24-grid times this: a little smaller than the buddy, resting on the floor */
private const val CS = 1.55f
private const val CLOUD_X = 11f
private const val CLOUD_Y = 26.5f - 6.8f * CS
private const val PLANE_S = .7f
private const val PAD_S = .18f
private const val FRAME_A = 42.5f   // left post + lintel
private const val FRAME_B = 27.6f   // right post
private val DARK = Color(0xFF0C1220)

private enum class CFace { SMILE, HAPPY, THINK, SAD }

private class Thing(val x: Float, val y: Float, val rot: Float = 0f, val s: Float = 1f, val a: Float = 1f)

/** The failure's animation: 0 none, [Long.MAX_VALUE] playing, else when it finished (uptime). A failed launch's screen
 *  closes only after it (StreamActivity), with time left to read the message. */
object CloudLaneFail {
    @Volatile var doneAt = 0L
}

private object Failed : RuntimeException() { private fun readResolve(): Any = Failed }

private fun sine(t: Float) = -(cos(PI.toFloat() * t) - 1f) / 2f
private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun cl(v: Float) = v.coerceIn(0f, 1f)
private fun qb(a: Offset, c: Offset, b: Offset, s: Float) =
    Offset((1 - s) * (1 - s) * a.x + 2 * (1 - s) * s * c.x + s * s * b.x, (1 - s) * (1 - s) * a.y + 2 * (1 - s) * s * c.y + s * s * b.y)
private fun now() = SystemClock.uptimeMillis()

private class CloudScene(val status: () -> String?, val ready: () -> Boolean, val failed: () -> Boolean, val shown: () -> Boolean) {
    val q = QueueScene()
    val you = Fig(q.posX(3), you = true).apply { a = 0f }
    // the cloud
    var cx = CLOUD_X; var cy = CLOUD_Y; var ck = 1f; var csx = 1f; var csy = 1f; var ca = 1f
    var faceA = 1f; var face = CFace.SMILE; var bobA = 1f; var mist = 0f
    // the door forming where the queue's stands
    var frameP = 0f; var panelA = 0f
    // things in flight
    var plane: Thing? = null; var key: Thing? = null; var ball: Thing? = null; var keyHeld = false
    var trail: Triple<Offset, Offset, Offset>? = null; var trailTo = 0f; var trailOp = 0f
    /** he's started through the door: the reveal's hold is his own from here */
    var walkedIn = false
    private var glance: Job? = null

    fun bob(t: Long) = .5f * sin((t % 94_248L) / 1500f) * bobA
    /** The lane's width (dp) once it has failed: up to the right edge of whoever stands furthest right (where they're
     *  walking to), so the failure message gets the rest of the row. The cloud, the plane coming back and the door all
     *  stay left of him. */
    fun fitWidth(): Float {
        var r = you.x
        for (f in q.figs + you) if (!f.back) r = max(r, (f.tw["x"]?.to ?: f.x) + 8.15f * FACE_SCALE * f.s)
        return (r + 4f).coerceIn(60f, 200f)
    }
    /** the key in his hand: just ahead of him, bobbing a little as he goes */
    fun heldKey(t: Long, a: Float = 1f) = Thing(you.x - 15f, 8f - you.jump + you.lift + sin((t % 37_699L) / 600f) * .6f, 30f, 1f, a)

    // ---- the server
    private fun step(): Int {
        val s = status() ?: return 0
        STEP.find(s)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
        return if (s.startsWith("Starting stream", ignoreCase = true) || s.contains("Allocating streaming slot - Attempt")) 10 else 0
    }
    fun queue(): Int? = status()?.let { QUEUE.find(it)?.groupValues?.get(1)?.toIntOrNull() }
    private fun starting() = ready() || status()?.startsWith("Starting stream", ignoreCase = true) == true
    private fun keyReady() = starting() || (step() >= 6 && queue() == null)
    private fun hurry() = if (ready()) 1.5f else if (starting()) 1.25f else 1f

    // ---- helpers: every wait follows the frame clock; a failure ends the story wherever it is
    private suspend fun anim(dur: Long, fn: (Float) -> Unit) {
        val t0 = now(); val d = dur / hurry()
        animating++
        try { while (true) { withFrameMillis { }; val u = min(1f, (now() - t0) / d); fn(u); if (u >= 1f) break } } finally { animating-- }
    }
    private var animating = 0

    /** nothing on screen can move: the cloud's gone, nothing in flight, the queue's figures and door at rest */
    fun idle(t: Long) = ca <= 0f && animating == 0 && plane == null && key == null && ball == null && !keyHeld && q.idle(t)
    private suspend fun until(cond: () -> Boolean) {
        snapshotFlow { failed() || cond() }.first { it }
        if (failed()) throw Failed
    }
    private fun look(lx: Float, ly: Float, ms: Long = 320) { q.now = now(); q.tween(you, "lx", lx, ms); q.tween(you, "ly", ly, ms) }
    private fun lookNow(lx: Float, ly: Float) { you.tw.remove("lx"); you.tw.remove("ly"); you.lx = lx; you.ly = ly }
    private fun walkTo(f: Fig, x: Float): Long {
        val t = max(250L, (abs(x - f.x) / SPEED).toLong())
        q.walk(f, t); f.tw["x"] = Tw(f.x, x, q.now, t, lin = true); return t
    }
    /** while waiting: he looks at [lx], [ly], and every few seconds at you for a moment */
    private fun glances(scope: CoroutineScope, lx: Float, ly: Float) {
        glance?.cancel()
        glance = scope.launch { while (true) { delay(4200); look(0f, 0f, 380); delay(1300); look(lx, ly, 420) } }
    }
    private fun stopGlance() { glance?.cancel(); glance = null }

    /** The story; a failure is answered at its next wait (errors come early: usually the plane has landed by then and
     *  the cloud is thinking). From the moment it fails, [CloudLaneFail.doneAt] holds the screen open until the sad cloud
     *  has played (it closed at a fixed 4.5 s, cutting it off). */
    suspend fun run() = kotlinx.coroutines.coroutineScope {
        launch { snapshotFlow { failed() }.first { it }; if (CloudLaneFail.doneAt == 0L) CloudLaneFail.doneAt = Long.MAX_VALUE }
        try { story(this) } catch (e: Failed) { stopGlance(); fail(); CloudLaneFail.doneAt = now() }
    }

    private suspend fun story(scope: CoroutineScope) {
        // nothing starts until the status row has faded in (the cloud floats in with it)
        until { shown() }
        q.now = now()
        you.a = 0f; you.mood = 1f; q.figs += you
        q.tween(you, "a", 1f, 450); look(-.55f, -.3f, 600)
        delay(800)
        // the plane: no wind-up, it just leaves his hand
        val pa = Offset(you.x - 13f, 15f); val pb = Offset(CLOUD_X + 9.5f * CS + 3f, CLOUD_Y - 2f); val pc = Offset((pa.x + pb.x) / 2f, -15f)
        trail = Triple(pa, pc, pb); trailTo = 0f; trailOp = .28f
        val x0 = you.x; q.now = now(); q.tween(you, "x", x0 - 1.6f, 90); q.at(90) { q.tween(you, "x", x0, 260) }
        var lastRot = 0f
        anim(1800) { u ->
            val s = sine(u); val p = qb(pa, pc, pb, s)
            val dx = 2 * (1 - s) * (pc.x - pa.x) + 2 * s * (pb.x - pc.x); val dy = 2 * (1 - s) * (pc.y - pa.y) + 2 * s * (pb.y - pc.y)
            lastRot = atan2(-dy, -dx) * 180f / PI.toFloat()
            plane = Thing(p.x, p.y, lastRot, PLANE_S * lerp(.7f, 1f, sine(cl(u / .15f))), cl(u / .08f)); trailTo = s
            lookNow(lerp(-.55f, -.75f, u), lerp(-.3f, -.5f, u))
        }
        // the cloud catches it
        anim(550) { u ->
            val s = sine(cl(u / .6f))
            plane = Thing(lerp(pb.x, CLOUD_X + 2f, s), lerp(pb.y, CLOUD_Y, s), lerp(lastRot, 0f, s), PLANE_S * (1 - s), 1 - s)
            trailOp = .28f * (1 - u)
            val k = sin(u * PI.toFloat()); csx = 1 + .07f * k; csy = 1 - .06f * k; if (u > .25f) face = CFace.HAPPY
        }
        plane = null; trail = null; csx = 1f; csy = 1f
        delay(300)
        // it thinks for as long as the server takes
        face = CFace.THINK
        look(-.7f, -.45f); glances(scope, -.7f, -.45f)
        until { queue() != null || keyReady() }
        val n = queue()
        if (n != null) queued(scope, n) else connect(scope)
    }

    /** the cloud clears like mist (softens, swells a little, lifts, fades) and the door draws itself in behind it */
    private suspend fun toDoor() {
        q.target = 0f; frameP = 0f; panelA = 0f
        anim(320) { u -> faceA = 1 - sine(u) }
        faceA = 0f
        val y0 = cy
        anim(1150) { u ->
            val e = sine(u)
            ck = lerp(1f, 1.2f, e); cy = y0 - 2.5f * e; ca = 1 - sine(cl(u / .85f)); mist = 2.2f * e
            frameP = sine(cl((u - .08f) / .72f)); panelA = sine(cl((u - .2f) / .6f))
        }
        ca = 0f; mist = 0f; ck = 1f; cy = CLOUD_Y; faceA = 1f; frameP = 1f; panelA = 1f
    }

    /** the cloud throws back the key and becomes the door; he walks over; it opens as the stream starts; he goes in */
    private suspend fun connect(scope: CoroutineScope) {
        stopGlance(); face = CFace.HAPPY
        if (!starting()) {
            val k0 = Offset(cx + 6f * CS, cy); val k2 = Offset(you.x - 15f, 8f); val k1 = Offset((k0.x + k2.x) / 2f, -18f)
            anim(1400) { u ->
                if (u < .2f) { val k = sin(u / .2f * PI.toFloat()); csy = 1 - .08f * k; csx = 1 + .07f * k }
                if (u >= .15f) { val s = sine(cl((u - .15f) / .65f)); val p = qb(k0, k1, k2, s); key = Thing(p.x, p.y, 30f - 360f * (1 - s), 1f, cl((u - .15f) / .08f)) }
                if (u >= .55f) { val h = cl((u - .55f) / .35f); you.jump = 5f * sin(h * PI.toFloat()) }
                lookNow(lerp(-.7f, -.3f, sine(u)), lerp(-.45f, -.6f, sine(u)))
            }
            // caught: from here it's drawn in his hand; the throw's last spot (up on the right) mustn't linger to be drawn later
            you.jump = 0f; keyHeld = true; key = null; csx = 1f; csy = 1f
        }
        face = CFace.SMILE
        delay(250)
        // he sets off while the cloud becomes the door
        look(-.5f, 0f); q.now = now()
        val t = walkTo(you, q.posX(0)); val tw0 = now()
        toDoor()
        delay(max(0L, t - (now() - tw0)) + 80)
        // at the door, the key's done its job
        if (keyHeld) {
            // it fades in his hand (where it's drawn while held), not where he caught it; set before the fade's first
            // frame, so no frame draws a key from anywhere else
            key = heldKey(now()); keyHeld = false
            anim(380) { u -> key = heldKey(now(), 1 - sine(u)) }
            key = null
        }
        glances(scope, -.5f, 0f)
        until { starting() }
        stopGlance(); look(-.5f, 0f); q.tween(you, "mood", 1f, 350)
        q.target = 78f; val opened = now()
        until { ready() }
        delay(max(0L, 450L - (now() - opened)))
        walkIn()
    }

    /** through the door, as you go through the queue's; the stream opens as it shuts behind him */
    private fun walkIn() {
        stopGlance(); q.now = now(); q.tween(you, "mood", 1f, 350); look(-.5f, 0f)
        val t = (max(0f, you.x - DOOR_IN) / SPEED).toLong().coerceAtLeast(1)
        // the reveal waits as the queue screen's does (QueueScene.conn): till the door has shut behind him and settled
        walkedIn = true; QueueWalk.holdUntil = now() + t + 1510
        q.walk(you, t); you.tw["x"] = Tw(you.x, DOOR_IN, q.now, t, lin = true)
        val d = min(600L, t)
        q.tween(you, "s", IN_SCALE, d, max(0L, t - 600)); q.tween(you, "lift", IN_LIFT, d, max(0L, t - 600))
        q.at(max(0L, t - 350)) { you.back = true }
        q.at(t + 120) { q.tween(you, "s", .3f, 450); q.tween(you, "a", 0f, 330, 40) }
        q.at(t + 660) { q.target = 0f }
    }

    /** a queue: the door forms, the people ahead walk in from the right past him, then it's the queue screen as it is */
    private suspend fun queued(scope: CoroutineScope, n0: Int) {
        stopGlance(); q.now = now(); q.tween(you, "mood", 0f, 350); look(-.5f, 0f); face = CFace.SMILE
        delay(400)
        toDoor()
        delay(300)
        val n = queue() ?: n0
        val k = min(n, MAX_SHOWN - 1)
        val spawn = 214f; val gap = 700L; val t0 = now(); var end = 0L
        look(.55f, 0f, 500)
        for (i in 0 until k) {
            end = max(end, i * gap + ((spawn - q.posX(i)) / SPEED).toLong())
            q.at(i * gap) { val f = Fig(spawn); f.a = 0f; q.figs.add(0, f); q.tween(f, "a", 1f, 420); walkTo(f, q.posX(i)) }
        }
        if (k > 0) {
            // his eyes follow the first one past him; once the last is by, he steps up behind them
            delay(((spawn - you.x) / SPEED).toLong()); look(-.55f, 0f, 600)
            val lastBy = (k - 1) * gap + ((spawn - you.x + 24f) / SPEED).toLong()
            delay(max(0L, lastBy - (now() - t0)))
        }
        q.now = now()
        if (abs(you.x - q.posX(k)) > .5f) end = max(end, (now() - t0) + walkTo(you, q.posX(k)))
        delay(max(0L, end - (now() - t0)) + 150)
        look(0f, 0f, 500)
        // the queue screen as it is: the line moves when the number drops; a bigger number draws the line up again
        q.n = n
        if (n == 0) { q.now = now(); q.smile(you); you.hopFrom = q.now }
        var shown = n
        while (true) {
            until { ready() || queue().let { it != null && it != shown } }
            if (ready()) break
            val m = queue() ?: continue
            while (now() < q.busyUntil && !ready()) delay(50)
            if (ready()) break
            q.now = now()
            if (m < shown) q.advance(shown - m) else q.build(m, keep = you)
            shown = m
        }
        q.now = now(); walkedIn = true
        QueueWalk.holdUntil = now() + q.conn()
    }

    /** it couldn't connect: the cloud is sad and sends the plane back crumpled; he takes it to heart */
    private suspend fun fail() {
        keyHeld = false; key = null; plane = null; trail = null
        if (ca > .5f) {
            face = CFace.SAD; look(-.7f, -.45f)
            anim(600) { u -> cx = CLOUD_X + sin(u * PI.toFloat() * 6f) * 1.6f * (1 - u) }
            cx = CLOUD_X
            val b0 = Offset(cx + 6f * CS, cy + 2f); val b2 = Offset(you.x - 16f, 24f); val b1 = Offset((b0.x + b2.x) / 2f, -10f)
            anim(1400) { u -> val s = sine(u); val p = qb(b0, b1, b2, s); ball = Thing(p.x, p.y, -s * 300f); lookNow(lerp(-.7f, -.5f, s), lerp(-.45f, .5f, s)) }
            anim(380) { u -> ball = Thing(you.x - 16f + 4f * sine(u), 24f - 3f * sin(u * PI.toFloat()), -300f - 60f * u) }
        }
        q.now = now(); q.tween(you, "mood", 0f, 400); q.tween(you, "sq", .4f, 400)
    }
}

@Composable
internal fun CloudConnectLane(status: String?, connecting: Boolean, failed: Boolean, shown: Boolean = true, modifier: Modifier = Modifier) {
    val statusNow by rememberUpdatedState(status)
    val readyNow by rememberUpdatedState(connecting)
    val failedNow by rememberUpdatedState(failed)
    val shownNow by rememberUpdatedState(shown)
    val sc = remember { CloudScene({ statusNow }, { readyNow }, { failedNow }, { shownNow }) }
    val frame = remember { mutableLongStateOf(0L) }
    val backing = remember { parse(BACKING) }
    val outline = remember { parse(OUTLINE) }
    val faces = remember { HashMap<Int, Path>() }
    val framePath = remember { PathParser().parsePathString("M3 27.5V1h16").toPath() }
    val frameMeasure = remember { PathMeasure().apply { setPath(framePath, false) } }
    val frameSeg = remember { Path() }
    val frameStroke = remember { Stroke(2.2f, join = StrokeJoin.Miter) }
    val layerPaint = remember { androidx.compose.ui.graphics.Paint() }
    val layerRect = remember { androidx.compose.ui.geometry.Rect(-50f, -60f, 350f, 140f) }
    val doorPath = remember { Path() }
    val cloud = remember { PathParser().parsePathString(CLOUD_D).toPath() }
    val dart = remember { PathParser().parsePathString(DART_D).toPath() }
    val pad = remember { parse(PAD_D) }
    val keyPath = remember { PathParser().parsePathString(KEY_D).toPath() }
    val crumple = remember { PathParser().parsePathString(CRUMPLE_D).toPath() }
    val trailPath = remember { Path() }
    val trailStroke = remember { Stroke(.8f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(1.4f, 3f))) }
    val faceStroke = remember { Stroke(1.2f, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    val happyStroke = remember { Stroke(1.1f, cap = StrokeCap.Round, join = StrokeJoin.Round) }
    val smile = remember { Path().apply { moveTo(11.1f, 14.6f); quadraticBezierTo(12.1f, 15.6f, 13.1f, 14.6f) } }
    val sad = remember { Path().apply { moveTo(11.2f, 15.5f); quadraticBezierTo(12.1f, 14.7f, 13f, 15.5f) } }
    val happy = remember { Path().apply { moveTo(8.9f, 12.8f); lineTo(9.9f, 11.7f); lineTo(10.9f, 12.8f); moveTo(13.3f, 12.8f); lineTo(14.3f, 11.7f); lineTo(15.3f, 12.8f) } }

    // the frame clock: figures, the door's spring, the cloud's float. A still lane (a long queue wait) isn't redrawn:
    // the settled frame is drawn once and the TV's GPU gets a rest until something moves again
    LaunchedEffect(Unit) {
        var last = now(); var wasIdle = false
        while (true) {
            withFrameMillis { }
            val t = now(); val dt = ((t - last) / 1000f).coerceAtMost(.05f); last = t
            sc.q.step(t, dt)
            val idle = sc.idle(t)
            if (idle) { sc.q.ang = sc.q.target; sc.q.vel = 0f }
            if (!idle || !wasIdle) frame.longValue = t
            wasIdle = idle
        }
    }
    // the story
    LaunchedEffect(Unit) { CloudLaneFail.doneAt = 0L; sc.run() }
    // the first frame is there: the reveal waits for him (8 s at most, should he still be on his way)
    LaunchedEffect(connecting) { if (connecting && !sc.walkedIn) QueueWalk.holdUntil = now() + 8_000 }
    DisposableEffect(Unit) { onDispose { QueueWalk.holdUntil = 0L } }

    // failed: the lane narrows to what it uses, sliding to the bar's right end and giving the message more room
    val fitW = remember(failed) { if (failed) sc.fitWidth() else 200f }
    val laneW by androidx.compose.animation.core.animateFloatAsState(fitW,
        androidx.compose.animation.core.tween(500, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "laneW")
    Canvas(modifier.size(laneW.dp, 30.dp)) {
        frame.longValue   // redraw every frame
        val t = now()
        val u = 1.dp.toPx()
        scale(u, u, pivot = Offset.Zero) {
            val figs = sc.q.figs
            // behind the frame: whoever is in the doorway
            clipRect(1.9f, -60f, 400f, 200f) { for (f in figs) if (f.back) drawFig(f, faces, backing, outline) }
            // the door frame, drawing itself in: left post up, across, then the right post down (erased under whoever goes in)
            if (sc.frameP > 0f) {
                val d = sc.frameP * (FRAME_A + FRAME_B)
                frameSeg.reset(); frameMeasure.getSegment(0f, min(d, FRAME_A), frameSeg, true)
                drawPath(frameSeg, Color.White, style = frameStroke)
                val post = (d - FRAME_A).coerceIn(0f, FRAME_B)
                if (post > 0f) {
                    drawIntoCanvas { c -> c.saveLayer(layerRect, layerPaint) }
                    drawLine(Color.White, Offset(19f, -.1f), Offset(19f, -.1f + post), strokeWidth = 2.2f)
                    for (f in figs) if (f.back) drawSilhouette(f, outline)
                    drawIntoCanvas { c -> c.restore() }
                }
            }
            // the line, him last (anyone passing goes behind him)
            for (f in figs) if (!f.back && !f.you) drawFig(f, faces, backing)
            if (!sc.you.back) drawFig(sc.you, faces, backing, outline)
            // the door, inside the opening, over whoever is at it
            if (sc.panelA > 0f) clipRect(4.1f, 2.1f, 17.9f, 27.5f) { drawDoor(sc.q.ang, doorPath, sc.panelA) }
            drawCloud(sc, t, cloud, smile, sad, happy, faceStroke, happyStroke)
            sc.trail?.let { (a, c, b) ->
                trailPath.reset()
                for (i in 0..30) { val p = qb(a, c, b, sc.trailTo * i / 30f); if (i == 0) trailPath.moveTo(p.x, p.y) else trailPath.lineTo(p.x, p.y) }
                drawPath(trailPath, Color.White, alpha = sc.trailOp, style = trailStroke)
            }
            sc.plane?.let { p ->
                withTransform({ translate(p.x, p.y); rotate(p.rot, pivot = Offset.Zero); scale(p.s, p.s, pivot = Offset.Zero) }) {
                    drawPath(dart, Color.White, alpha = p.a)
                    drawPath(dart, Color.White, alpha = p.a, style = Stroke(1.4f, join = StrokeJoin.Round))
                    withTransform({ translate(1.5f - 32.1f * PAD_S, -32f * PAD_S); scale(PAD_S, PAD_S, pivot = Offset.Zero) }) { drawPath(pad, DARK, alpha = p.a) }
                }
            }
            val key = if (sc.keyHeld) sc.heldKey(t) else sc.key
            if (key != null) withTransform({ translate(key.x, key.y); rotate(key.rot, pivot = Offset.Zero); scale(-key.s, key.s, pivot = Offset.Zero) }) {
                drawCircle(Color.White, 2.1f, Offset.Zero, alpha = key.a, style = Stroke(1.4f))
                drawPath(keyPath, Color.White, alpha = key.a, style = Stroke(1.4f, cap = StrokeCap.Round))
            }
            sc.ball?.let { b ->
                withTransform({ translate(b.x, b.y); rotate(b.rot, pivot = Offset.Zero) }) {
                    drawCircle(Color(0xFFE2E5EA), 3f, Offset.Zero, alpha = b.a)
                    drawPath(crumple, Color(0xFF4A505C), alpha = b.a, style = Stroke(.55f))
                }
            }
        }
    }
}

/** the cloud icon's shape, filled, with a face like the buddies'; clearing, it softens at the edges as it fades */
private fun DrawScope.drawCloud(sc: CloudScene, t: Long, cloud: Path, smile: Path, sad: Path, happy: Path, faceStroke: Stroke, happyStroke: Stroke) {
    if (sc.ca <= .001f) return
    withTransform({
        translate(sc.cx, sc.cy + sc.bob(t))
        scale(CS * sc.ck * sc.csx, CS * sc.ck * sc.csy, pivot = Offset.Zero)
        translate(-12f, -11.2f)
    }) {
        if (sc.mist > 0f) {
            drawPath(cloud, Color.White, alpha = sc.ca * .12f, style = Stroke(sc.mist * 4f, join = StrokeJoin.Round))
            drawPath(cloud, Color.White, alpha = sc.ca * .3f, style = Stroke(sc.mist * 2f, join = StrokeJoin.Round))
        }
        drawPath(cloud, Color.White, alpha = sc.ca)
        val fa = sc.ca * sc.faceA
        if (fa <= .001f) return@withTransform
        if (sc.face != CFace.HAPPY) {
            val blink = if (t % 5200L > 5070L) .15f else 1f
            val ox = if (sc.face == CFace.THINK) -.35f else 0f; val oy = if (sc.face == CFace.THINK) -.45f else 0f
            for (ex in floatArrayOf(9.9f, 14.3f))
                drawOval(DARK, topLeft = Offset(ex - .95f + ox, 12.3f - 1.2f * blink + oy), size = Size(1.9f, 2.4f * blink), alpha = fa)
        } else drawPath(happy, DARK, alpha = fa, style = happyStroke)
        when (sc.face) {
            CFace.SMILE, CFace.HAPPY -> drawPath(smile, DARK, alpha = fa, style = faceStroke)
            CFace.SAD -> drawPath(sad, DARK, alpha = fa, style = faceStroke)
            CFace.THINK -> for (i in 0..2) {
                val pulse = .3f + .7f * max(0f, sin((t % 26_389L) / 420f - i * .9f))
                drawCircle(DARK, .5f, Offset(10.6f + 1.5f * i, 15.1f), alpha = fa * pulse)
            }
        }
    }
}
