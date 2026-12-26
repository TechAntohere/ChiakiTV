// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.touchcontrols

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.ControllerState
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The phone's on-screen DualSense: one view that draws every control and follows every finger, so a thumb can slide from
 * one face button to the next and all of them can be held at once. Sized from the screen's height ([u]), so it's the same
 * pad on every phone. The touchpad's touches are [TouchpadView]'s, laid over [touchpad]: the whole middle, nothing drawn.
 *
 * L2 / R2 fill the screen's top corners as triangles with L1 / R1 as a bar along their long side, so an index finger over
 * the top edge rests on the trigger and slides down to the bumper.
 *
 * The sticks come to the thumb: a finger anywhere on their side picks them up right there, and pulling past the ring takes
 * the ring along, so turning back answers at once. A second tap on one is L3 / R3, held as long as the finger stays.
 */
class PhonePadView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs)
{
	enum class Key(val mask: UInt, val label: String = "")
	{
		CROSS(ControllerState.BUTTON_CROSS), CIRCLE(ControllerState.BUTTON_MOON),
		SQUARE(ControllerState.BUTTON_BOX), TRIANGLE(ControllerState.BUTTON_PYRAMID),
		L1(ControllerState.BUTTON_L1, "L1"), R1(ControllerState.BUTTON_R1, "R1"),
		L2(0U, "L2"), R2(0U, "R2"),
		L3(ControllerState.BUTTON_L3, "L3"), R3(ControllerState.BUTTON_R3, "R3"),
		CREATE(ControllerState.BUTTON_SHARE), OPTIONS(ControllerState.BUTTON_OPTIONS),
		PS(0U, "PS");

		val face get() = ordinal <= TRIANGLE.ordinal
		val shoulder get() = this == L1 || this == L2 || this == R1 || this == R2
	}

	/** What is held right now; sticks are -1..1. */
	class State(val buttons: UInt, val l2: Boolean, val r2: Boolean, val lx: Float, val ly: Float, val rx: Float, val ry: Float)

	var onState: ((State) -> Unit)? = null
	/** the PS button isn't sent with the rest: it opens the stream menu, or goes to the console, by the setting */
	var onPs: ((Boolean) -> Unit)? = null
	/** where the touchpad goes, once laid out */
	var onTouchpadPlaced: ((RectF) -> Unit)? = null

	/** one design unit in px: the screen is 360 high (or 700 wide, on a squarer one) */
	private var u = 1f

	private class Spot(val key: Key, val x: Float, val y: Float, val w: Float, val h: Float)
	{
		/** how far outside the button (x, y) is; 0 inside */
		fun outside(px: Float, py: Float): Float =
			if(w == h) max(0f, hypot(px - x, py - y) - w / 2)
			else hypot(max(0f, kotlin.math.abs(px - x) - w / 2), max(0f, kotlin.math.abs(py - y) - h / 2))
	}

	/** The shoulder buttons round one of the screen's top corners, everything in px. [right]: mirrored. */
	private class Corner(val right: Boolean, val u: Float, val width: Float)
	{
		val trigger = Path(); val bumper = Path()
		// the trigger's long side runs from the top edge at TRIGGER_W to the side edge at TRIGGER_H: along it, and away from
		// the corner
		private val alongX: Float; private val alongY: Float; private val awayX: Float; private val awayY: Float
		/** the bumper's middle, and how far its two round ends' centres are from it */
		private val midX: Float; private val midY: Float; private val half = (BUMPER_L - BUMPER_T) / 2 * u

		private fun side(x: Float) = if(right) width - x else x

		init
		{
			val n = hypot(1f / TRIGGER_W, 1f / TRIGGER_H)
			awayX = 1f / TRIGGER_W / n; awayY = 1f / TRIGGER_H / n
			alongX = awayY; alongY = -awayX
			val off = 6f + BUMPER_T / 2
			midX = (TRIGGER_W / 2 + alongX * BUMPER_UP + awayX * off) * u
			midY = (TRIGGER_H / 2 + alongY * BUMPER_UP + awayY * off) * u
			val m = 7f
			val points = floatArrayOf(m, m, 26f, TRIGGER_W * (1 - m / TRIGGER_H), m, 13f, m, TRIGGER_H * (1 - m / TRIGGER_W), 13f)
			for(i in points.indices) points[i] *= u
			if(right) for(i in points.indices step 3) points[i] = width - points[i]
			trigger.rounded(points)
			val r = BUMPER_T / 2 * u
			bumper.addRoundRect(RectF(-half - r, -r, half + r, r), r, r, Path.Direction.CW)
			val dx = if(right) -alongX else alongX
			bumper.transform(android.graphics.Matrix().apply {
				setRotate(Math.toDegrees(atan2(alongY, dx).toDouble()).toFloat()); postTranslate(side(midX), midY) })
		}

		/** the labels' places */
		val triggerX = side(TRIGGER_W / 3 * u); val triggerY = (TRIGGER_H / 3 + 5f) * u
		val bumperX = side(midX); val bumperY = midY

		/** how far outside it (x, y) is, 0 inside; counted double: the D-pad and the buttons start right below. The trigger
		 *  reaches to the screen's very edge. */
		fun outsideTrigger(px: Float, py: Float): Float
		{
			val x = side(px)
			return 2f * max(0f, (x - TRIGGER_W / 2 * u) * awayX + (py - TRIGGER_H / 2 * u) * awayY)
		}
		fun outsideBumper(px: Float, py: Float): Float
		{
			val x = side(px) - midX; val y = py - midY
			val t = (x * alongX + y * alongY).coerceIn(-half, half)
			return 2f * max(0f, hypot(x - alongX * t, y - alongY * t) - BUMPER_T / 2 * u)
		}
	}

	private class Stick
	{
		/** where it rests while no finger is on it */
		var x = 0f; var y = 0f
		/** the middle of the ring now: where the finger came down, then pulled along by it */
		var baseX = 0f; var baseY = 0f
		var fingerX = 0f; var fingerY = 0f
		var held = false
		var dx = 0f; var dy = 0f
		/** pressed in (L3 / R3): the second of two quick taps */
		var click = false
		var downAt = 0L; var downX = 0f; var downY = 0f
		var tapAt = 0L; var tapX = 0f; var tapY = 0f
		/** as drawn: they glide to where they are */
		var ringX = 0f; var ringY = 0f; var knobX = 0f; var knobY = 0f
	}

	private sealed class Hold
	{
		class Press(var key: Key) : Hold()
		class Pad(var directions: UInt) : Hold()
		class Push(val stick: Stick) : Hold()
	}

	private var spots = listOf<Spot>()
	private var leftCorner: Corner? = null
	private var rightCorner: Corner? = null
	private val leftStick = Stick()
	private val rightStick = Stick()
	private var padX = 0f
	private var padY = 0f
	/** the D-pad's size: 1 is 124 [u] across */
	private var padSize = 1f
	private val touchpad = RectF()
	private val holds = mutableMapOf<Int, Hold>()

	private val preferences = Preferences(context)
	private val vibrator = (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator

	// ---- layout ----

	override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int)
	{
		super.onSizeChanged(w, h, oldw, oldh)
		place()
	}

	private var placedLayout = -1
	/** The layout picked in the settings may have changed. */
	fun refreshLayout() { if(placedLayout != preferences.phonePadLayout) { dropAll(); place(); send() } }

	private fun place()
	{
		val w = width; val h = height
		if(w == 0 || h == 0) return
		u = min(h / 360f, w / 700f)
		val W = w / u; val H = h / u; val mid = W / 2
		placedLayout = preferences.phonePadLayout
		// "Sticks first": the left stick under the thumb with a smaller D-pad above it, the buttons down where the right
		// thumb rests and the right stick beside them. Otherwise as on the controller: D-pad and buttons above the sticks
		val sticksFirst = placedLayout == 1
		padSize = if(sticksFirst) 0.8f else 1f
		padX = (if(sticksFirst) 88f else 98f) * u; padY = (if(sticksFirst) H - 204f else H - 182f) * u
		val faceX = W - (if(sticksFirst) 104f else 98f); val faceY = H - (if(sticksFirst) 116f else 182f)
		leftStick.x = (if(sticksFirst) 118f else 180f) * u; leftStick.y = (H - (if(sticksFirst) 88f else 84f)) * u
		rightStick.x = (W - (if(sticksFirst) 238f else 180f)) * u; rightStick.y = (H - (if(sticksFirst) 78f else 84f)) * u
		for(s in arrayOf(leftStick, rightStick)) { s.ringX = s.x; s.ringY = s.y; s.knobX = s.x; s.knobY = s.y; s.baseX = s.x; s.baseY = s.y }
		val l3x = if(sticksFirst) 204f else 266f; val l3y = H - (if(sticksFirst) 74f else 50f)
		val r3x = W - (if(sticksFirst) 238f else 266f); val r3y = H - (if(sticksFirst) 170f else 50f)
		fun spot(key: Key, x: Float, y: Float, sw: Float, sh: Float = sw) = Spot(key, x * u, y * u, sw * u, sh * u)
		spots = listOf(
			spot(Key.TRIANGLE, faceX, faceY - 45f, 52f), spot(Key.CROSS, faceX, faceY + 45f, 52f),
			spot(Key.SQUARE, faceX - 45f, faceY, 52f), spot(Key.CIRCLE, faceX + 45f, faceY, 52f),
			spot(Key.L3, l3x, l3y, 38f), spot(Key.R3, r3x, r3y, 38f),
			spot(Key.CREATE, mid - 58f, H - 46f, 34f), spot(Key.OPTIONS, mid + 58f, H - 46f, 34f),
			spot(Key.PS, mid, H - 46f, 38f)
		)
		leftCorner = Corner(false, u, w.toFloat()); rightCorner = Corner(true, u, w.toFloat())
		// the whole middle between the sticks' sides, down to the row with PS
		touchpad.set(290f * u, 0f, (W - (if(sticksFirst) 296f else 290f)) * u, (H - 72f) * u)
		text.textSize = 14f * u
		line.strokeWidth = 1.3f * u
		halo.strokeWidth = 3f * u
		glyph.strokeWidth = 2.4f * u
		buildCross()
		onTouchpadPlaced?.invoke(RectF(touchpad))
		// a thumb on the D-pad, the buttons or the sticks is close to the screen's edge: no Back gesture from there
		val top = (padY - 66f * u).toInt()
		systemGestureExclusionRects = listOf(Rect(0, top, (170f * u).toInt(), h), Rect(w - (170f * u).toInt(), top, w, h))
	}

	// ---- touch ----

	private fun keyAt(x: Float, y: Float): Key?
	{
		var key: Key? = null; var least = 9f * u
		fun near(k: Key, away: Float) { if(away < least) { key = k; least = away } }
		for(s in spots) near(s.key, s.outside(x, y))
		leftCorner?.let { near(Key.L2, it.outsideTrigger(x, y)); near(Key.L1, it.outsideBumper(x, y)) }
		rightCorner?.let { near(Key.R2, it.outsideTrigger(x, y)); near(Key.R1, it.outsideBumper(x, y)) }
		return key
	}

	private fun holdAt(x: Float, y: Float): Hold?
	{
		keyAt(x, y)?.let { return Hold.Press(it) }
		val pad = hypot(x - padX, y - padY) / (76f * padSize * u)
		val left = hypot(x - leftStick.x, y - leftStick.y) / (90f * u)
		val right = hypot(x - rightStick.x, y - rightStick.y) / (90f * u)
		if(pad <= 1f && pad <= min(left, right)) return Hold.Pad(directionsAt(x, y, 0U))
		val stick = when
		{
			min(left, right) <= 1f -> if(left <= right) leftStick else rightStick
			// anywhere else on a stick's side of the screen, below the top row
			y < 72f * u -> return null
			x < width * 0.44f -> leftStick
			x > width * 0.56f -> rightStick
			else -> return null
		}
		// one finger per stick
		if(stick.held) return null
		val now = android.os.SystemClock.uptimeMillis()
		stick.click = now - stick.tapAt < 260L && hypot(x - stick.tapX, y - stick.tapY) < 44f * u
		stick.held = true
		stick.baseX = x; stick.baseY = y; stick.fingerX = x; stick.fingerY = y; stick.dx = 0f; stick.dy = 0f
		stick.downAt = now; stick.downX = x; stick.downY = y
		return Hold.Push(stick)
	}

	private fun push(stick: Stick, x: Float, y: Float)
	{
		stick.fingerX = x; stick.fingerY = y
		val far = hypot(x - stick.baseX, y - stick.baseY)
		// past the ring: it comes along behind the finger
		if(far > LEASH * u)
		{
			stick.baseX = x - (x - stick.baseX) / far * LEASH * u
			stick.baseY = y - (y - stick.baseY) / far * LEASH * u
		}
		val dx = (x - stick.baseX) / u; val dy = (y - stick.baseY) / u
		val d = hypot(dx, dy)
		// a resting thumb's tremble isn't a push; from there on it grows evenly to full at [TRAVEL]
		val k = if(d <= REST) 0f else min(1f, (d - REST) / (TRAVEL - REST)) / d
		stick.dx = dx * k; stick.dy = dy * k
	}

	private fun directionsAt(x: Float, y: Float, now: UInt): UInt
	{
		val dx = x - padX; val dy = y - padY
		// the middle keeps the direction held, so rolling across it doesn't let go
		if(hypot(dx, dy) < 13f * padSize * u) return now
		return when(Math.floorMod(Math.round(atan2(dy, dx) / (PI / 4)).toInt(), 8))
		{
			0 -> ControllerState.BUTTON_DPAD_RIGHT
			1 -> ControllerState.BUTTON_DPAD_RIGHT or ControllerState.BUTTON_DPAD_DOWN
			2 -> ControllerState.BUTTON_DPAD_DOWN
			3 -> ControllerState.BUTTON_DPAD_DOWN or ControllerState.BUTTON_DPAD_LEFT
			4 -> ControllerState.BUTTON_DPAD_LEFT
			5 -> ControllerState.BUTTON_DPAD_LEFT or ControllerState.BUTTON_DPAD_UP
			6 -> ControllerState.BUTTON_DPAD_UP
			else -> ControllerState.BUTTON_DPAD_UP or ControllerState.BUTTON_DPAD_RIGHT
		}
	}

	private fun move(hold: Hold, x: Float, y: Float)
	{
		when(hold)
		{
			// a thumb rolls from one face button to the next without lifting, a finger from the trigger to its bumper and back
			is Hold.Press -> if(hold.key.face || hold.key.shoulder)
				keyAt(x, y)?.takeIf { it != hold.key && (if(hold.key.face) it.face else it.shoulder) }?.let { hold.key = it; tick() }
			is Hold.Pad -> directionsAt(x, y, hold.directions).let { if(it != hold.directions) { hold.directions = it; tick() } }
			is Hold.Push -> push(hold.stick, x, y)
		}
	}

	private fun let(hold: Hold?)
	{
		if(hold is Hold.Push) hold.stick.let {
			val now = android.os.SystemClock.uptimeMillis()
			// a quick touch that stayed in place is a tap: the next one right after it presses the stick in
			val tap = !it.click && now - it.downAt < 200L && hypot(it.fingerX - it.downX, it.fingerY - it.downY) < 12f * u
			it.tapAt = if(tap) now else 0L; it.tapX = it.downX; it.tapY = it.downY
			it.held = false; it.click = false; it.dx = 0f; it.dy = 0f
		}
		if(hold is Hold.Press && hold.key == Key.PS && !pressed(Key.PS)) onPs?.invoke(false)
	}

	override fun onTouchEvent(event: MotionEvent): Boolean
	{
		when(event.actionMasked)
		{
			MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
			{
				val i = event.actionIndex
				if(event.actionMasked == MotionEvent.ACTION_DOWN) dropAll()
				holdAt(event.getX(i), event.getY(i))?.let {
					val ps = it is Hold.Press && it.key == Key.PS && !pressed(Key.PS)
					holds[event.getPointerId(i)] = it
					if(it !is Hold.Push || it.stick.click) tick()
					if(ps) onPs?.invoke(true)
				}
			}
			MotionEvent.ACTION_MOVE ->
				for(i in 0 until event.pointerCount) holds[event.getPointerId(i)]?.let { move(it, event.getX(i), event.getY(i)) }
			MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> let(holds.remove(event.getPointerId(event.actionIndex)))
			MotionEvent.ACTION_CANCEL -> dropAll()
		}
		send()
		return true
	}

	private fun dropAll()
	{
		val old = holds.values.toList()
		holds.clear()
		old.forEach { let(it) }
	}

	/** Lets go of everything (the controls are being hidden). */
	fun releaseAll() { dropAll(); send() }

	private fun pressed(key: Key) = holds.values.any { it is Hold.Press && it.key == key }

	private fun directions(): UInt = holds.values.fold(0U) { all, it -> if(it is Hold.Pad) all or it.directions else all }

	private fun send()
	{
		var buttons = directions()
		holds.values.forEach { if(it is Hold.Press) buttons = buttons or it.key.mask }
		if(leftStick.click) buttons = buttons or Key.L3.mask
		if(rightStick.click) buttons = buttons or Key.R3.mask
		onState?.invoke(State(buttons, pressed(Key.L2), pressed(Key.R2), leftStick.dx, leftStick.dy, rightStick.dx, rightStick.dy))
		invalidate()
	}

	private fun tick()
	{
		if(preferences.buttonHapticEnabled && vibrator?.hasVibrator() == true)
			vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
	}

	// ---- drawing: smoked glass with a fine light edge, solid white while pressed ----

	private fun paint(colour: Long, stroke: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		color = colour.toInt(); style = if(stroke) Paint.Style.STROKE else Paint.Style.FILL }
	private val fill = paint(0x52101318)
	private val down = paint(0xE6FFFFFF)
	private val line = paint(0x66FFFFFF, stroke = true)
	/** a soft dark rim, so the edge is seen on a white picture too */
	private val halo = paint(0x2E000000, stroke = true)
	private val base = paint(0x3D101318)
	private val knob = paint(0x4DFFFFFF)
	private val knobDown = paint(0xB3FFFFFF)
	private val glow = paint(0xFFFFFFFF)
	private val glyph = paint(0xEBFFFFFF, stroke = true).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
	private val text = paint(0xEBFFFFFF).apply {
		textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
	private val cross = Path()
	private val arrow = Path()
	private val shape = Path()

	/** the D-pad: one soft cross around (0, 0), its up arrow, and the light of a pressed arm, fading towards the middle */
	private fun buildCross()
	{
		val w = 21f; val r = 62f; val tip = 15f; val inner = 11f
		val points = floatArrayOf(-w, -r, tip, w, -r, tip, w, -w, inner, r, -w, tip, r, w, tip, w, w, inner,
			w, r, tip, -w, r, tip, -w, w, inner, -r, w, tip, -r, -w, tip, -w, -w, inner)
		for(i in points.indices) points[i] *= u
		cross.rounded(points)
		arrow.rewind()
		arrow.moveTo(-6.5f * u, -40.5f * u); arrow.lineTo(0f, -47f * u); arrow.lineTo(6.5f * u, -40.5f * u)
		glow.shader = android.graphics.LinearGradient(0f, -r * u, 0f, 2f * u, 0xE6FFFFFF.toInt(), 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP)
	}

	private fun ink(k: Float) { val c = mix(0xEBFFFFFF.toInt(), 0xFF101318.toInt(), k); glyph.color = c; text.color = c }
	private fun mix(a: Int, b: Int, k: Float) = androidx.core.graphics.ColorUtils.blendARGB(a, b, k)

	/** how lit each button, then each arm of the D-pad, is: a press lights it quickly, letting go fades it out (only the
	 *  drawing: what's sent changes at once) */
	private val lit = FloatArray(Key.values().size + 4)
	private val body = Paint(Paint.ANTI_ALIAS_FLAG)
	private var drawnAt = 0L
	private var frameMs = 0f
	private var moving = false
	private fun light(i: Int, on: Boolean): Float
	{
		val step = frameMs / if(on) 45f else 170f
		lit[i] = if(on) min(1f, lit[i] + step) else max(0f, lit[i] - step)
		if(lit[i] != if(on) 1f else 0f) moving = true
		return lit[i]
	}

	private fun label(canvas: Canvas, s: String, x: Float, y: Float, size: Float)
	{
		text.textSize = size * u
		canvas.drawText(s, x, y - (text.descent() + text.ascent()) / 2, text)
	}

	override fun onDraw(canvas: Canvas)
	{
		super.onDraw(canvas)
		if(spots.isEmpty()) return
		val now = android.os.SystemClock.uptimeMillis()
		frameMs = (now - drawnAt).coerceIn(4L, 20L).toFloat(); drawnAt = now; moving = false

		val held = directions()
		canvas.save()
		canvas.translate(padX, padY)
		canvas.scale(padSize, padSize)
		canvas.drawPath(cross, halo)
		canvas.drawPath(cross, fill)
		canvas.save()
		canvas.clipPath(cross)
		for((i, d) in ARMS.withIndex())
		{
			val k = light(Key.values().size + i, held and d != 0U)
			if(k > 0f) { glow.alpha = (255 * k).toInt(); canvas.drawRect(-21f * u, -62f * u, 21f * u, 2f * u, glow) }
			canvas.rotate(90f)
		}
		canvas.restore()
		canvas.drawPath(cross, line)
		for(i in ARMS.indices)
		{
			ink(lit[Key.values().size + i])
			canvas.drawPath(arrow, glyph)
			canvas.rotate(90f)
		}
		canvas.restore()

		for(stick in arrayOf(leftStick, rightStick))
		{
			val on = stick.held
			val atX = if(on) stick.baseX else stick.x; val atY = if(on) stick.baseY else stick.y
			// it's under the thumb almost at once, and glides home when let go
			val glide = 1f - kotlin.math.exp(-frameMs / if(on) 18f else 60f)
			stick.ringX += (atX - stick.ringX) * glide; stick.ringY += (atY - stick.ringY) * glide
			val toX = if(on) stick.fingerX else stick.ringX; val toY = if(on) stick.fingerY else stick.ringY
			val quick = if(on) 1f else glide
			stick.knobX += (toX - stick.knobX) * quick; stick.knobY += (toY - stick.knobY) * quick
			if(hypot(atX - stick.ringX, atY - stick.ringY) + hypot(toX - stick.knobX, toY - stick.knobY) > 0.5f) moving = true
			canvas.drawCircle(stick.ringX, stick.ringY, 54f * u, halo)
			canvas.drawCircle(stick.ringX, stick.ringY, 54f * u, base)
			canvas.drawCircle(stick.ringX, stick.ringY, 54f * u, line)
			val size = (if(stick.click) 23f else 27f) * u
			canvas.drawCircle(stick.knobX, stick.knobY, size, halo)
			canvas.drawCircle(stick.knobX, stick.knobY, size, if(on) knobDown else knob)
			canvas.drawCircle(stick.knobX, stick.knobY, size, line)
		}

		leftCorner?.let {
			drawShoulder(canvas, Key.L2, it.trigger, it.triggerX, it.triggerY, 18f)
			drawShoulder(canvas, Key.L1, it.bumper, it.bumperX, it.bumperY, 15f)
		}
		rightCorner?.let {
			drawShoulder(canvas, Key.R2, it.trigger, it.triggerX, it.triggerY, 18f)
			drawShoulder(canvas, Key.R1, it.bumper, it.bumperX, it.bumperY, 15f)
		}

		for(s in spots)
		{
			val k = light(s.key.ordinal, pressed(s.key) || (s.key == Key.L3 && leftStick.click) || (s.key == Key.R3 && rightStick.click))
			body.color = mix(fill.color, down.color, k)
			line.alpha = (0x66 * (1f - k)).toInt()
			val radius = s.w / 2 * (1f - 0.05f * k)
			canvas.drawCircle(s.x, s.y, radius, halo)
			canvas.drawCircle(s.x, s.y, radius, body)
			canvas.drawCircle(s.x, s.y, radius, line)
			ink(k)
			drawFace(canvas, s)
		}
		line.alpha = 0x66
		if(moving) postInvalidateOnAnimation()
	}

	private fun drawShoulder(canvas: Canvas, key: Key, path: Path, x: Float, y: Float, size: Float)
	{
		val k = light(key.ordinal, pressed(key))
		// big ones: lit less than the small buttons, so they don't flash over the picture
		body.color = mix(fill.color, 0x8CFFFFFF.toInt(), k)
		line.alpha = (0x66 * (1f - 0.5f * k)).toInt()
		canvas.drawPath(path, halo)
		canvas.drawPath(path, body)
		canvas.drawPath(path, line)
		ink(k)
		label(canvas, key.label, x, y, size)
	}

	private fun drawFace(canvas: Canvas, s: Spot)
	{
		val x = s.x; val y = s.y
		when(s.key)
		{
			Key.CROSS -> { val a = 8f * u
				canvas.drawLine(x - a, y - a, x + a, y + a, glyph); canvas.drawLine(x + a, y - a, x - a, y + a, glyph) }
			Key.CIRCLE -> canvas.drawCircle(x, y, 9.5f * u, glyph)
			Key.SQUARE -> { val a = 8.2f * u; canvas.drawRect(x - a, y - a, x + a, y + a, glyph) }
			Key.TRIANGLE -> {
				// its middle is a third of the way up, so it sits a little higher than its box
				shape.rewind()
				shape.moveTo(x, y - 11f * u); shape.lineTo(x + 10f * u, y + 6.5f * u); shape.lineTo(x - 10f * u, y + 6.5f * u); shape.close()
				canvas.drawPath(shape, glyph) }
			Key.OPTIONS -> { val a = 6.5f * u
				for(i in -1..1) canvas.drawLine(x - a, y + i * 5f * u, x + a, y + i * 5f * u, glyph) }
			Key.CREATE -> {
				canvas.drawLine(x, y - 6f * u, x, y + 1f * u, glyph)
				canvas.drawLine(x - 8f * u, y - 3f * u, x - 5f * u, y + 3f * u, glyph)
				canvas.drawLine(x + 8f * u, y - 3f * u, x + 5f * u, y + 3f * u, glyph) }
			Key.L3, Key.R3 -> label(canvas, s.key.label, x, y, 12f)
			Key.PS -> label(canvas, s.key.label, x, y, 13f)
			else -> label(canvas, s.key.label, x, y, 15f)
		}
	}

	private companion object
	{
		/** how far a finger moves (in [u]) for a full push of the stick */
		const val TRAVEL = 44f
		/** the first bit of it does nothing */
		const val REST = 2.5f
		/** how far (in [u]) the finger gets from the ring's middle before it pulls the ring along */
		const val LEASH = 62f
		/** the triggers: how far along the top edge and down the side they reach */
		const val TRIGGER_W = 160f
		const val TRIGGER_H = 97f
		/** the bumpers: length, thickness, and how far up along the trigger's long side their middle is */
		const val BUMPER_L = 140f
		const val BUMPER_T = 33f
		const val BUMPER_UP = 27f
		/** in the order the arm is turned: up, then clockwise */
		val ARMS = arrayOf(ControllerState.BUTTON_DPAD_UP, ControllerState.BUTTON_DPAD_RIGHT, ControllerState.BUTTON_DPAD_DOWN, ControllerState.BUTTON_DPAD_LEFT)
	}
}

/** A closed shape through points of (x, y, how round that corner is). */
private fun Path.rounded(p: FloatArray)
{
	rewind()
	val n = p.size / 3
	for(i in 0 until n)
	{
		val x = p[i * 3]; val y = p[i * 3 + 1]; val r = p[i * 3 + 2]
		val a = (i + n - 1) % n * 3; val b = (i + 1) % n * 3
		val da = hypot(p[a] - x, p[a + 1] - y); val db = hypot(p[b] - x, p[b + 1] - y)
		val ax = x + (p[a] - x) / da * r; val ay = y + (p[a + 1] - y) / da * r
		if(i == 0) moveTo(ax, ay) else lineTo(ax, ay)
		quadTo(x, y, x + (p[b] - x) / db * r, y + (p[b + 1] - y) / db * r)
	}
	close()
}
