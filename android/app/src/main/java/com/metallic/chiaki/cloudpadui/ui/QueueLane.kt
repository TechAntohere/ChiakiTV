package com.metallic.chiaki.cloudpadui.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.flow.first

/**
 * The cloud queue beside "N ahead of you · Please wait": a door, and the next people in line as the Friends icon's front
 * face. When the queue moves, those who get in smile, walk up into the doorway (behind the frame), stand a moment and
 * fade; the line steps up and the next ones fade in at the back. With nobody left ahead, the one left (you) hops; on
 * connecting you walk through yourself, and [QueueWalk.holdUntil] keeps the stream reveal waiting until the door has shut.
 * The approved preview (queue-preview) ported 1:1: same dp layout (200 x 30), timings and easings.
 */
object QueueWalk {
    /** uptime the stream reveal waits for (you going through the door first); 0 = no wait */
    @Volatile var holdUntil = 0L
}

internal const val SQUARE = "M4,8.2 H12.3 A3.5,3.5 0 0 1 15.8,11.7 V20 A3.5,3.5 0 0 1 12.3,23.5 H4 A3.5,3.5 0 0 1 0.5,20 V11.7 A3.5,3.5 0 0 1 4,8.2 Z " +
    "M4.75,13.05 A1.15,1.15 0 1 0 4.75,15.35 A1.15,1.15 0 1 0 4.75,13.05 Z M11.55,13.05 A1.15,1.15 0 1 0 11.55,15.35 A1.15,1.15 0 1 0 11.55,13.05 Z "
internal const val SMILE = "M5.04,19.32 L5.22,19.44 L5.41,19.56 L5.60,19.67 L5.79,19.77 L5.99,19.86 L6.18,19.95 L6.38,20.03 L6.58,20.10 L6.78,20.16 L6.98,20.22 L7.18,20.27 L7.38,20.31 L7.59,20.34 L7.79,20.36 L8.00,20.37 L8.20,20.38 L8.40,20.37 L8.61,20.36 L8.81,20.34 L9.02,20.31 L9.22,20.27 L9.42,20.22 L9.62,20.16 L9.82,20.10 L10.02,20.03 L10.22,19.95 L10.41,19.86 L10.61,19.77 L10.80,19.67 L10.99,19.56 L11.18,19.44 L11.36,19.32 L11.54,19.16 L11.68,18.96 L11.76,18.74 L11.77,18.50 L11.73,18.26 L11.62,18.04 L11.46,17.86 L11.26,17.72 L11.04,17.64 L10.80,17.63 L10.56,17.67 L10.34,17.78 L10.19,17.88 L10.05,17.97 L9.91,18.05 L9.77,18.12 L9.63,18.19 L9.49,18.25 L9.36,18.30 L9.23,18.35 L9.10,18.39 L8.97,18.43 L8.84,18.46 L8.71,18.48 L8.58,18.50 L8.45,18.51 L8.33,18.52 L8.20,18.52 L8.07,18.52 L7.95,18.51 L7.82,18.50 L7.69,18.48 L7.56,18.46 L7.43,18.43 L7.30,18.39 L7.17,18.35 L7.04,18.30 L6.91,18.25 L6.77,18.19 L6.63,18.12 L6.49,18.05 L6.35,17.97 L6.21,17.88 L6.06,17.78 L5.84,17.67 L5.60,17.63 L5.36,17.64 L5.14,17.72 L4.94,17.86 L4.78,18.04 L4.67,18.26 L4.63,18.50 L4.64,18.74 L4.72,18.96 L4.86,19.16 Z"
internal const val FLAT = "M5.6,18.0 H10.8 A1.05,1.05 0 0 1 10.8,20.1 H5.6 A1.05,1.05 0 0 1 5.6,18.0 Z"
internal const val BACKING = "M4,9.2 H12.3 A3,3 0 0 1 15.3,12.2 V20 A3,3 0 0 1 12.3,23 H4 A3,3 0 0 1 1,20 V12.2 A3,3 0 0 1 4,9.2 Z"

internal const val FACE_SCALE = 20f / 15.3f
private const val DOOR_X = 11f
internal const val FLOOR = 27f
internal const val DOOR_IN = 9.3f
internal const val IN_SCALE = .68f
internal const val IN_LIFT = -2f
internal const val SPEED = 29f / 750f           // dp per ms
internal const val MAX_SHOWN = 4
/** the face's outline alone (no eyes): the buddy's face, whose eyes are drawn on their own so they can look around */
internal const val OUTLINE = "M4,8.2 H12.3 A3.5,3.5 0 0 1 15.8,11.7 V20 A3.5,3.5 0 0 1 12.3,23.5 H4 A3.5,3.5 0 0 1 0.5,20 V11.7 A3.5,3.5 0 0 1 4,8.2 Z "

internal fun easeInOut(t: Float) = if (t < .5f) 2 * t * t else 1 - (-2 * t + 2).let { it * it } / 2

internal fun parse(d: String): Path = PathParser().parsePathString(d).toPath().apply { fillType = PathFillType.EvenOdd }

/** the mouth between flat (0) and smiling (1), the icon's exact shapes at the two ends */
internal fun mouth(c: Float): String {
    if (c <= .001f) return FLAT
    if (c >= .999f) return SMILE
    val xl = 5.6f + (5.36f - 5.6f) * c; val xr = 10.8f + (11.04f - 10.8f) * c
    val ye = 19.05f + (18.5f - 19.05f) * c; val ym = 19.05f + (19.45f - 19.05f) * c; val th = (2.1f + (1.95f - 2.1f) * c) / 2
    val cyc = 2 * ym - ye; val xm = (xl + xr) / 2; val n = 14
    val top = ArrayList<Pair<Float, Float>>(); val bot = ArrayList<Pair<Float, Float>>()
    for (i in 0..n) {
        val t = i / n.toFloat()
        val x = (1 - t) * (1 - t) * xl + 2 * (1 - t) * t * xm + t * t * xr
        val y = (1 - t) * (1 - t) * ye + 2 * (1 - t) * t * cyc + t * t * ye
        val dx = 2 * (1 - t) * (xm - xl) + 2 * t * (xr - xm); val dy = 2 * (1 - t) * (cyc - ye) + 2 * t * (ye - cyc)
        val l = kotlin.math.hypot(dx, dy).takeIf { it > 0 } ?: 1f
        top += (x + dy / l * th) to (y - dx / l * th); bot += (x - dy / l * th) to (y + dx / l * th)
    }
    fun p(q: Pair<Float, Float>) = "%.3f,%.3f".format(java.util.Locale.US, q.first, q.second)
    val sb = StringBuilder("M").append(p(top[0]))
    for (i in 1..n) sb.append(" L").append(p(top[i]))
    sb.append(" A%.3f,%.3f 0 0 1 ".format(java.util.Locale.US, th, th)).append(p(bot[n]))
    for (i in n - 1 downTo 0) sb.append(" L").append(p(bot[i]))
    sb.append(" A%.3f,%.3f 0 0 1 ".format(java.util.Locale.US, th, th)).append(p(top[0])).append(" Z")
    return sb.toString()
}

internal class Tw(val from: Float, val to: Float, val t0: Long, val dur: Long, val lin: Boolean = false)

/** [you]: the cloud screen's buddy, last in line; his eyes look around ([lx], [ly]) and squint ([sq]), [jump] lifts him */
internal class Fig(var x: Float, val you: Boolean = false) {
    var s = 1f; var a = 1f; var lift = 0f; var mood = 0f
    var lx = 0f; var ly = 0f; var sq = 0f; var jump = 0f
    var back = false
    var walkFrom = 0L; var walkUntil = 0L; var hopFrom = 0L
    /** when set, the hop stops at this landing and the landing squash eases out from it */
    var hopEnd = 0L
    val tw = HashMap<String, Tw>()
    fun get(k: String) = when (k) { "x" -> x; "s" -> s; "a" -> a; "lift" -> lift; "lx" -> lx; "ly" -> ly; "sq" -> sq; "jump" -> jump; else -> mood }
    fun set(k: String, v: Float) { when (k) { "x" -> x = v; "s" -> s = v; "a" -> a = v; "lift" -> lift = v; "lx" -> lx = v; "ly" -> ly = v; "sq" -> sq = v; "jump" -> jump = v; else -> mood = v } }
}

/** The scene: everything runs off [now] (uptime ms) so it's frame-exact. */
internal class QueueScene {
    val figs = ArrayList<Fig>()
    var n = 0
    var connected = false
    var busyUntil = 0L
    private val jobs = ArrayList<Pair<Long, () -> Unit>>()
    var ang = 0f; var vel = 0f; var target = 0f
    var now = 0L

    fun posX(i: Int) = 40f + i * 26f
    fun shown() = min(n + 1, MAX_SHOWN)
    fun line() = figs.filter { !it.back }.sortedBy { it.x }
    fun at(ms: Long, f: () -> Unit) { jobs += (now + ms) to f }
    fun tween(f: Fig, k: String, to: Float, dur: Long, delay: Long = 0, lin: Boolean = false) { f.tw[k] = Tw(f.get(k), to, now + delay, dur, lin) }
    fun walk(f: Fig, ms: Long) { f.walkFrom = now; f.walkUntil = now + ms }
    fun smile(f: Fig) = tween(f, "mood", 1f, 350)

    /** [keep]: the cloud screen's buddy stays (last, behind at most 3 ahead) and the others are drawn up in front of him */
    fun build(ahead: Int, keep: Fig? = null) {
        figs.clear(); jobs.clear(); connected = false; target = 0f; ang = 0f; vel = 0f
        n = ahead
        if (keep != null) {
            val k = min(n, MAX_SHOWN - 1)
            for (i in 0 until k) figs += Fig(posX(i))
            keep.x = posX(k); keep.tw.clear(); figs += keep
            if (n == 0) { smile(keep); keep.hopFrom = now }
            return
        }
        for (i in 0 until shown()) figs += Fig(posX(i))
        if (n == 0) figs.firstOrNull()?.let { smile(it); it.hopFrom = now }
    }

    /** [drop] got in: those of them in view walk through together, single file */
    fun advance(drop0: Int) {
        val drop = min(drop0, n)
        if (drop <= 0 || connected) return
        val l = line(); val youInView = n + 1 <= MAX_SHOWN
        // the cloud screen's buddy never goes ahead of his turn: only those in front of him walk in
        val me = l.firstOrNull { it.you }
        val goers = if (me != null) l.filter { !it.you }.take(drop) else l.take(min(drop, l.size - if (youInView) 1 else 0))
        goers.forEach { smile(it) }
        at(450) { target = 78f }
        var lastIn = 0L
        for (f in goers) {
            val t0 = 950L; val tt = ((f.x - DOOR_IN) / SPEED).toLong().coerceAtLeast(1)
            at(t0) {
                walk(f, tt); f.tw["x"] = Tw(f.x, DOOR_IN, now, tt, lin = true)
                val d = min(600L, tt); tween(f, "s", IN_SCALE, d, max(0L, tt - 600)); tween(f, "lift", IN_LIFT, d, max(0L, tt - 600))
            }
            at(t0 + max(0L, tt - 350)) { f.back = true }
            at(t0 + tt + 120) { tween(f, "s", .3f, 450); tween(f, "a", 0f, 330, 40) }
            at(t0 + tt + 640) { figs.remove(f) }
            lastIn = max(lastIn, t0 + tt + 640)
        }
        at(lastIn) { target = 0f }
        at(lastIn + 100) {
            n -= drop
            val rest = line().filter { it !== me }; var longest = 0L
            rest.forEachIndexed { i, r ->
                val tt = max(350L, (abs(r.x - posX(i)) / SPEED).toLong())
                longest = max(longest, tt); r.tw["x"] = Tw(r.x, posX(i), now, tt, lin = true); walk(r, tt)
            }
            if (me != null) {
                // he stays last: while more than 3 are ahead the next ones fade in in front of him, else he steps up
                val ahead = min(n, MAX_SHOWN - 1)
                if (abs(me.x - posX(ahead)) > .5f) {
                    val tt = max(350L, (abs(me.x - posX(ahead)) / SPEED).toLong())
                    longest = max(longest, tt); me.tw["x"] = Tw(me.x, posX(ahead), now, tt, lin = true); walk(me, tt)
                }
                for (i in rest.size until ahead) { val nf = Fig(posX(i)); nf.a = 0f; figs.add(0, nf); tween(nf, "a", 1f, 450, longest + 30) }
                if (n == 0) at(longest + 50) { smile(me); me.hopFrom = now }
            } else {
                for (i in rest.size until shown()) { val nf = Fig(posX(i)); nf.a = 0f; figs += nf; tween(nf, "a", 1f, 450, longest + 30) }
                if (n == 0) at(longest + 50) { line().firstOrNull()?.let { smile(it); it.hopFrom = now } }
            }
        }
        busyUntil = now + lastIn + 1600
    }

    /** connecting: you (last in line) walk through; returns how long until the door has shut behind you */
    fun conn(): Long {
        if (connected) return 0
        connected = true
        val l = line(); val you = l.lastOrNull() ?: Fig(posX(0)).also { figs += it }
        l.dropLast(1).forEach { f -> tween(f, "a", 0f, 350); at(400) { figs.remove(f) } }
        smile(you)
        // mid-hop, he finishes it and lands (plus the squash easing out) before anything else starts
        var w = 0L
        if (you.hopFrom != 0L) {
            val e = now - you.hopFrom; val land = ((e + 539) / 540) * 540 - e
            you.hopEnd = now + land; w = land + 160
        }
        val tt = (max(0f, you.x - DOOR_IN) / SPEED).toLong().coerceAtLeast(1)
        at(w + 200) { target = 78f }
        at(w + 650) {
            walk(you, tt); you.tw["x"] = Tw(you.x, DOOR_IN, now, tt, lin = true)
            val d = min(600L, tt); tween(you, "s", IN_SCALE, d, max(0L, tt - 600)); tween(you, "lift", IN_LIFT, d, max(0L, tt - 600))
        }
        at(w + 650 + max(0L, tt - 350)) { you.back = true }
        at(w + 650 + tt + 120) { tween(you, "s", .3f, 450); tween(you, "a", 0f, 330, 40) }
        at(w + 650 + tt + 660) { target = 0f }
        return w + 650 + tt + 1510
    }

    /** nothing moving (no jobs, tweens, walks, hop or door swing): the frame loop can sleep, the lane stays as drawn */
    fun idle(t: Long): Boolean {
        if (jobs.isNotEmpty() || abs(ang - target) > .05f || abs(vel) > .05f) return false
        for (f in figs) if (f.tw.isNotEmpty() || t < f.walkUntil || (f.hopFrom != 0L && (f.hopEnd == 0L || t < f.hopEnd + 160))) return false
        return true
    }

    fun step(t: Long, dt: Float) {
        now = t
        if (jobs.isNotEmpty()) {
            val due = jobs.filter { it.first <= t }
            if (due.isNotEmpty()) { jobs.removeAll(due.toSet()); due.sortedBy { it.first }.forEach { it.second() } }
        }
        // the door: a spring, opening past and settling, shutting against the frame with a small rebound
        val acc = -55f * (ang - target) - 9f * vel
        vel += acc * dt; ang += vel * dt
        if (ang < 0f) { ang = 0f; vel = -vel * .3f }
        if (ang > 88f) { ang = 88f; vel = 0f }
        for (f in figs) {
            val it = f.tw.entries.iterator()
            while (it.hasNext()) {
                val (k, w) = it.next()
                val u = (t - w.t0).toFloat() / w.dur
                if (u < 0f) continue
                if (u >= 1f) { f.set(k, w.to); it.remove() } else f.set(k, w.from + (w.to - w.from) * (if (w.lin) u else easeInOut(u)))
            }
        }
    }
}

@Composable
internal fun QueueLane(ahead: Int, connecting: Boolean, modifier: Modifier = Modifier) {
    val scene = remember { QueueScene() }
    val frame = remember { mutableLongStateOf(0L) }
    val aheadNow by rememberUpdatedState(ahead)
    val backing = remember { parse(BACKING) }
    val framePath = remember { PathParser().parsePathString("M3 27.5V1h16").toPath() }
    val outline = remember { parse(SQUARE.substringBefore(" Z ") + " Z") }
    // the face at 33 steps of the smile, parsed once each (was re-parsed per figure per frame while smiling)
    val faces = remember { HashMap<Int, Path>() }
    val doorPath = remember { Path() }
    val frameStroke = remember { Stroke(2.2f, join = StrokeJoin.Miter) }
    val layerPaint = remember { androidx.compose.ui.graphics.Paint() }
    val layerRect = remember { androidx.compose.ui.geometry.Rect(-50f, -60f, 350f, 140f) }
    // wakes the sleeping frame loop when connecting starts
    val kick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        var last = SystemClock.uptimeMillis()
        scene.now = last
        scene.build(aheadNow)
        var shownAhead = aheadNow
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            val t = SystemClock.uptimeMillis()
            val dt = ((t - last) / 1000f).coerceAtMost(.05f); last = t
            scene.now = t
            // the server's number moved: fewer ahead walk in; more (a re-queue) starts the line over
            if (!scene.connected && aheadNow != shownAhead && t >= scene.busyUntil) {
                if (aheadNow < shownAhead) scene.advance(shownAhead - aheadNow) else scene.build(aheadNow)
                shownAhead = aheadNow
            }
            scene.step(t, dt)
            // nothing moving: draw the settled frame, then sleep until the count changes or connecting starts
            // (the TV is GPU-bound; a still lane shouldn't cost a redraw every frame)
            val idle = scene.idle(t) && aheadNow == shownAhead
            if (idle) { scene.ang = scene.target; scene.vel = 0f }
            frame.longValue = t
            if (idle) {
                val k = kick.intValue
                androidx.compose.runtime.snapshotFlow { aheadNow != shownAhead || kick.intValue != k }.first { it }
                last = SystemClock.uptimeMillis()
            }
        }
    }
    LaunchedEffect(connecting) {
        if (connecting) {
            scene.now = SystemClock.uptimeMillis()   // the loop may have slept: schedule from now, not its last frame
            val ms = scene.conn(); QueueWalk.holdUntil = SystemClock.uptimeMillis() + ms
            kick.intValue++
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { QueueWalk.holdUntil = 0L } }

    Canvas(modifier.size(200.dp, 30.dp)) {
        frame.longValue   // redraw every frame
        val u = 1.dp.toPx()
        scale(u, u, pivot = Offset.Zero) {
            // behind the frame: those in the doorway (never past its far side)
            val figs = scene.figs
            clipRect(1.9f, -60f, 400f, 200f) { for (f in figs) if (f.back) drawFig(f, faces, backing) }
            // the frame: left post and top, then the right post, erased wherever someone going in still overlaps it
            // (he walks past it in front, so it never crosses his face)
            drawPath(framePath, Color.White, style = frameStroke)
            drawIntoCanvas { c -> c.saveLayer(layerRect, layerPaint) }
            drawLine(Color.White, Offset(19f, -.1f), Offset(19f, 27.5f), strokeWidth = 2.2f)
            for (f in figs) if (f.back) drawSilhouette(f, outline)
            drawIntoCanvas { c -> c.restore() }
            for (f in figs) if (!f.back) drawFig(f, faces, backing)
            // the door, inside the opening, over whoever is at it (walking up or inside: never above it, then under it)
            clipRect(4.1f, 2.1f, 17.9f, 27.5f) { drawDoor(scene.ang, doorPath) }
        }
    }
}

internal fun DrawScope.drawDoor(angDeg: Float, p: Path, alpha: Float = 1f) {
    val x0 = 4.1f; val w = 13.8f; val y0 = 2.1f; val y1 = 27.5f; val d = 26f; val cx = 11f; val cy = (y0 + y1) / 2
    val a = angDeg * PI.toFloat() / 180f; val z = w * sin(a); val k = d / (d + z)
    val xf = cx + (x0 + w * cos(a) - cx) * k
    val yt = cy + (y0 - cy) * k; val yb = cy + (y1 - cy) * k
    p.reset(); p.moveTo(x0, y0); p.lineTo(xf, yt); p.lineTo(xf, yb); p.lineTo(x0, y1); p.close()
    val shade = (226 - 120 * sin(a)) / 255f
    drawPath(p, Color(shade, (shade + 3 / 255f).coerceAtMost(1f), (shade + 8 / 255f).coerceAtMost(1f)), alpha = alpha)
    if (angDeg <= 80f) {
        val uu = (w - 2.4f) / w; val zk = w * uu * sin(a); val kk = d / (d + zk)
        drawCircle(Color(0xFF4A505C), radius = 1.2f * kk, center = Offset(cx + (x0 + w * uu * cos(a) - cx) * kk, cy + (14.6f - cy) * kk), alpha = alpha)
    }
}

/** [f]'s outline cut out of what's drawn under it in the layer (the right post) */
internal fun DrawScope.drawSilhouette(f: Fig, outline: Path) {
    if (f.a <= .001f) return
    withTransform({ figTransform(f) }) { drawPath(outline, Color.Black, alpha = f.a, blendMode = androidx.compose.ui.graphics.BlendMode.DstOut) }
}

internal fun androidx.compose.ui.graphics.drawscope.DrawTransform.figTransform(f: Fig) {
    val t = SystemClock.uptimeMillis()
    var by = 0f; var sx = 1f; var sy = 1f; var rot = 0f
    if (t < f.walkUntil) by = -1.4f * f.s * abs(sin((t - f.walkFrom) / 340f * PI.toFloat())) * min(1f, (f.walkUntil - t) / 170f)
    if (f.hopFrom != 0L && (f.hopEnd == 0L || t < f.hopEnd)) {
        val e = (t - f.hopFrom).toFloat(); val h = abs(sin(e / 540f * PI.toFloat()))
        by = -8.5f * h; sy = .96f + .07f * h; sx = 1.03f - .05f * h; rot = 3f * sin(e / 1080f * PI.toFloat() * 2) * h
    } else if (f.hopEnd != 0L && t - f.hopEnd < 160) {
        // landed: the squash eases back out
        val k = (t - f.hopEnd) / 160f; val e = 1 - (1 - k) * (1 - k)
        sy = .96f + .04f * e; sx = 1.03f - .03f * e
    }
    translate(f.x, FLOOR - .5f + by + f.lift - f.jump)
    rotate(rot, pivot = Offset.Zero)
    scale(f.s * sx * FACE_SCALE, f.s * sy * FACE_SCALE, pivot = Offset.Zero)
    translate(-8.15f, -23.5f)
}

internal fun DrawScope.drawFig(f: Fig, faces: HashMap<Int, Path>, backing: Path, rim: Path? = null) {
    if (f.a <= .001f) return
    // 32 steps between flat and smiling: the 350 ms morph spans ~21 frames, so no step is visible
    val q = kotlin.math.round(f.mood.coerceIn(0f, 1f) * 32f).toInt()
    if (f.you) {
        // the buddy: the face without its eye holes, a dark rim so anyone passing behind stays apart from him, and the
        // eyes drawn on their own (in the holes' dark) so they can look around and squint
        val face = faces.getOrPut(1000 + q) { parse(OUTLINE + mouth(q / 32f)) }
        val dark = Color(0xFF0C1220)
        withTransform({ figTransform(f) }) {
            if (rim != null) drawPath(rim, dark, alpha = f.a, style = Stroke(1.2f))
            drawPath(backing, dark, alpha = f.a)
            drawPath(face, Color.White, alpha = f.a)
            val ry = max(.25f, 1.15f * (1f - f.sq))
            for (ex in floatArrayOf(4.75f, 11.55f))
                drawOval(dark, topLeft = Offset(ex + f.lx - 1.15f, 14.2f + f.ly - ry), size = androidx.compose.ui.geometry.Size(2.3f, 2f * ry), alpha = f.a)
        }
        return
    }
    val face = faces.getOrPut(q) { parse(SQUARE + mouth(q / 32f)) }
    withTransform({ figTransform(f) }) {
        drawPath(backing, Color(0xFF0C1220), alpha = f.a)
        drawPath(face, Color.White, alpha = f.a)
    }
}
