// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GL_QCOM_frame_extrapolation and frame timestamps (cpp/frame-extrapolate-jni.c). All need a current GL context. */
internal object FrameExtrapolation
{
	init { System.loadLibrary("chiaki-jni") }

	/** Whether this context's driver has it */
	@JvmStatic external fun load(): Boolean

	/** 0, or the GL error */
	@JvmStatic external fun extrapolate(older: Int, newer: Int, output: Int, scale: Float): Int

	/** Keeps track of when this surface's frames reach the screen. False: the device doesn't tell */
	@JvmStatic external fun trackScreenTimes(): Boolean
	/** The number of the frame about to be handed over, -1 = unknown */
	@JvmStatic external fun nextFrame(): Long
	/** When it came on screen; -1 = never or unknown, -2 = not yet */
	@JvmStatic external fun shownAt(frame: Long): Long
}

/**
 * Whether this device's graphics driver can generate frames. The driver itself is asked, not a list of chips: in the public
 * GPU database (opengles.gpuinfo.org, 2026-12) it is on Adreno 660, 720 to 750 and 810 to 850, so roughly Snapdragon 888
 * and newer, but it comes with the driver, not only the chip.
 */
object FrameGenSupport
{
	/** null until [check] has run */
	@Volatile var supported: Boolean? = null
		private set
	/** The graphics chip's name as the driver gives it, "" until checked */
	@Volatile var gpu = ""
		private set

	/** Makes a small GL context of its own for a moment: not on the main thread. */
	@Synchronized fun check(): Boolean
	{
		supported?.let { return it }
		val found = runCatching { probe() }.onFailure { Log.w(TAG, "support check failed: $it") }.getOrDefault(false)
		supported = found
		Log.i(TAG, "frame extrapolation ${if(found) "available" else "not available"} on $gpu")
		return found
	}

	private fun probe(): Boolean
	{
		val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
		val version = IntArray(2)
		if(!EGL14.eglInitialize(display, version, 0, version, 1)) return false
		val configs = arrayOfNulls<EGLConfig>(1)
		val count = IntArray(1)
		val attributes = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
			EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE)
		if(!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] < 1) return false
		val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
			intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
		if(context == null || context == EGL14.EGL_NO_CONTEXT) return false
		val surface = EGL14.eglCreatePbufferSurface(display, configs[0],
			intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
		try
		{
			if(!EGL14.eglMakeCurrent(display, surface, surface, context)) return false
			gpu = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
			return FrameExtrapolation.load()
		}
		finally
		{
			// never eglTerminate: the display is the whole process's
			EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
			if(surface != null && surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
			EGL14.eglDestroyContext(display, context)
		}
	}

	private const val TAG = "FrameGen"
	private const val EGL_OPENGL_ES3_BIT = 0x40
}

/** Frame generation as the overlay shows it, over the last second. */
class FrameGenStats(val gameFps: Int, val shownFps: Int, val checkMs: Float)

/** The stream menu's frame generation options. All live. */
class FrameGenOptions(
	/** At most one predicted picture between two of the game's; else as many as the screen has room for */
	val doubleOnly: Boolean,
	/** How far ahead a picture is predicted, 1 = all the way */
	val reach: Float,
	/** Repeated frames are looked for. False: every frame is taken as new, which saves the comparison's few ms, but a
	 *  game under 60 fps then jumps back and forth */
	val findRepeats: Boolean,
	/** Everything is shown this much further ahead, the game's own pictures too, against the feeling of delay */
	val lookAheadNs: Long = 0L
)

/**
 * Frame generation's pictures and plan. It keeps the game's last two pictures; between two of them the driver predicts what
 * comes next, so nothing waits for a frame that hasn't arrived (an in-between frame would show every picture one step late).
 *
 * The pace is the game's, not the stream's: a 30 fps game arrives as 60 frames, every second one a repeat. Predicting past a
 * picture and then showing its repeat would jump back, so repeats are found by comparing small samples of the two pictures
 * (the idea and starting thresholds are DELOS / Zefiro's, GPL-3.0; the code here is our own).
 *
 * Pictures have a due refresh on an even clock at the game's pace ([due]). One that comes in late is moved ahead by as much
 * as it is late, so the motion on screen stays even although the pictures don't arrive evenly.
 *
 * GL thread only, with an ES 3 context current.
 */
internal class FrameGenerator
{
	enum class Frame { SHOW, HOLD }

	private var older = 0
	var newest = 0
		private set
	private var spare = 0
	private var output = 0
	private var width = 0
	private var height = 0
	private var framebuffer = 0
	private var diffFramebuffer = 0
	private var diffTexture = 0
	private var diffProgram = 0
	private val diffPixels = ByteBuffer.allocateDirect(CELLS * 4).order(ByteOrder.nativeOrder())

	/** Pictures in a row without a gap; two are needed to predict */
	private var inARow = 0
	private var newestAt = 0L
	private val intervals = LongArray(5)
	private var intervalCount = 0
	/** Screen refreshes one game picture lasts */
	var refreshes = 1
		private set
	/** The newest picture's details changed, but it isn't on screen yet */
	var held = false
		private set
	private var usable = false
	/** How much of the way this picture's motion is predicted: less while it slows down */
	private var ease = 1f
	/** When the newest picture belongs on screen by the game's even pace */
	private var due = 0L
	/** Game steps between the older picture and the newest: 2 when the game left one out */
	private var spans = 1
	private var lateRun = 0
	private var leastLate = 0
	private var earlyRun = 0
	/** The refresh the last picture was drawn for */
	private var lastSlot = 0L
	private var lastWasRepeat = false
	private var lastPictureCells = 0
	private var lastPictureMotion = 0
	/** Predicted pictures shown since the newest one */
	private var steps = 0
	/** The driver refused: pictures are only passed through from then on */
	var failed = false
		private set

	// for the log
	var pictures = 0; private set
	var repeats = 0; private set
	var generated = 0; private set
	private var compareNs = 0L
	private var compares = 0
	/** Pictures that went by without a predicted one although one was possible */
	private var missed = 0
	/** Of the predicted: drawn after their best moment (2x), and shortened because the motion was slowing down */
	private var caughtUp = 0
	private var eased = 0
	private var cuts = 0
	/** Frames well before the game's next picture is due: taken as new after all, or as a repeat by the stricter rule */
	private var earlyPictures = 0
	private var earlyRepeats = 0
	/** Pictures moved ahead because they were late, and times the clock was set anew (an uneven game) */
	private var evened = 0
	private var resets = 0
	/** Average time one comparison took since the last [report], in ms */
	val checkMs: Float get() = if(compares > 0) compareNs / 1e6f / compares else 0f
	/** Pictures since the start, for the overlay (the log's counters restart) */
	var totalPictures = 0L; private set

	/** The picture the next decoded frame has to be drawn into, bound as the render target. */
	fun bindTarget(w: Int, h: Int)
	{
		if(w != width || h != height || spare == 0) allocate(w, h)
		GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
		GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, spare, 0)
		GLES20.glViewport(0, 0, w, h)
	}

	/**
	 * A decoded frame has been drawn into [bindTarget]'s picture; the refresh at [slot] is the next it can be on. SHOW:
	 * [current] goes on screen. HOLD: it repeats the game's last picture while predicted ones are still due, so it only
	 * takes that picture's place.
	 */
	fun onFrame(nowNs: Long, slot: Long, periodNs: Long, options: FrameGenOptions): Frame
	{
		if(inARow == 0)
		{
			takePicture(nowNs)
			inARow = 1
			return Frame.SHOW
		}
		if(!options.findRepeats)
		{
			lastWasRepeat = false
			lastPictureCells = 0
			lastPictureMotion = 0
			plan(nowNs, slot, periodNs, true)
			return Frame.SHOW
		}
		val started = System.nanoTime()
		val (cells, motion) = compare()
		compareNs += System.nanoTime() - started
		compares++

		val still = cells <= STILL_CELLS
		// the game's pace is known and its next picture isn't due for a while: this is most likely the last one again
		val early = intervalCount >= intervals.size && refreshes > 2 && nowNs - newestAt < gameInterval() * EARLY_PERCENT / 100
		// right after a picture that moved, a much smaller change is the encoder sharpening the same picture: in fewer
		// places, or (after a fast move) nearly everywhere but only slightly
		val sharpened = !still && !lastWasRepeat && lastPictureCells >= MOVING_CELLS &&
			(cells * 100 < lastPictureCells * SHARPENED_PERCENT || motion * 100 < lastPictureMotion * SHARPENED_MOTION_PERCENT)
		val earlyRepeat = !still && !sharpened && early && !lastWasRepeat && lastPictureCells >= MOVING_CELLS &&
			motion * 100 < lastPictureMotion * EARLY_MOTION_PERCENT
		if(still || sharpened || earlyRepeat)
		{
			repeats++
			if(earlyRepeat) earlyRepeats++
			lastWasRepeat = true
			val previous = newest; newest = spare; spare = previous
			// the picture's time isn't over: a predicted one is on screen or due, showing this now would jump back. Else (a
			// still scene, or the game is late) the details that changed show now
			held = usable && nowNs - newestAt < (refreshes - 0.5) * periodNs
			if(held) return Frame.HOLD
			usable = false   // the picture's time is over: as it is, until the next one
			return Frame.SHOW
		}

		val previousMotion = lastPictureMotion
		if(early) earlyPictures++
		lastWasRepeat = false
		lastPictureCells = cells
		lastPictureMotion = motion
		// not across a cut to another scene
		val cut = motion / CELLS > CUT_MOTION
		if(cut) cuts++
		plan(nowNs, slot, periodNs, !cut)
		// the motion is stopping: only half as far, or it would overshoot and snap back. (Leaving the predicted picture out
		// kept this one on screen twice as long, a hitch of its own)
		if(previousMotion > 0 && motion * 2 < previousMotion) ease = STOPPING_EASE
		return Frame.SHOW
	}

	/** Takes the new picture and works out how many screen refreshes it lasts. */
	private fun plan(nowNs: Long, slot: Long, periodNs: Long, predictable: Boolean)
	{
		val interval = nowNs - newestAt
		takePicture(nowNs)
		if(interval > GAP_NS)
		{
			inARow = 1
			intervalCount = 0
			usable = false
			due = slot
			return
		}
		inARow++
		intervals[intervalCount++ % intervals.size] = interval
		refreshes = if(periodNs > 0) Math.round(gameInterval() / periodNs.toFloat()).coerceAtLeast(1) else 1
		usable = !failed && predictable && refreshes in 2..MAX_REFRESHES
		schedule(slot, periodNs)
	}

	/** The newest picture's place on the even clock: one game step after the last one's. */
	private fun schedule(slot: Long, periodNs: Long)
	{
		spans = 1
		if(!usable || inARow < 3 || periodNs <= 0) { setClock(slot); return }
		due += refreshes * periodNs
		var late = Math.round((slot - due) / periodNs.toDouble()).toInt()
		if(late >= refreshes && late < refreshes * 3)
		{
			// the game (or the stream) left pictures out: the motion between these two covers more than one step
			spans += late / refreshes
			due += (late / refreshes) * refreshes * periodNs
			late %= refreshes
		}
		when
		{
			late == 0 -> { lateRun = 0; earlyRun = 0 }
			// one refresh early: the clock was too slow. More than that is one picture out of step, unless it goes on
			late < 0 ->
			{
				lateRun = 0
				if(late == -1 || ++earlyRun >= 2) { due = slot; earlyRun = 0 }
				if(late < -1) resets++
			}
			late > refreshes / 2 -> { setClock(slot); resets++ }
			else ->
			{
				earlyRun = 0
				evened++
				leastLate = if(lateRun == 0) late else minOf(leastLate, late)
				// late for good, not now and then: that's the pace
				if(++lateRun >= LATE_FOR_GOOD) { due += leastLate * periodNs; lateRun = 0 }
			}
		}
	}

	private fun setClock(slot: Long)
	{
		due = slot
		lateRun = 0
		earlyRun = 0
	}

	/** Whether the refresh at [slot] has a picture already. */
	fun drewFor(slot: Long, periodNs: Long) = slot < lastSlot + periodNs / 2

	/** The newest picture for the refresh at [slot], moved ahead when it's late or the options ask for it. */
	fun current(slot: Long, periodNs: Long, options: FrameGenOptions): Int
	{
		lastSlot = slot
		held = false
		return pictureAt(slot, periodNs, options)
	}

	private fun pictureAt(slot: Long, periodNs: Long, options: FrameGenOptions): Int
	{
		if(!usable || periodNs <= 0) return newest
		val ahead = refreshesPast(slot, periodNs).coerceAtLeast(0) * periodNs + options.lookAheadNs
		val scale = minOf(ahead / (refreshes * periodNs).toFloat(), MAX_SCALE) / spans * options.reach * ease
		if(scale < MIN_SCALE) return newest
		val error = FrameExtrapolation.extrapolate(older, newest, output, scale)
		if(error != 0)
		{
			Log.e(TAG, "the driver refused a frame: GL error 0x${Integer.toHexString(error)}; frame generation is off for this stream")
			failed = true
			usable = false
			return newest
		}
		generated++
		return output
	}

	private fun refreshesPast(slot: Long, periodNs: Long) = Math.round((slot - due) / periodNs.toDouble()).toInt()

	/** The predicted picture for the refresh at [slot], 0 = none due (what's on screen stays). */
	fun step(slot: Long, periodNs: Long, options: FrameGenOptions): Int
	{
		if(drewFor(slot, periodNs)) return 0
		val index = refreshesPast(slot, periodNs)
		if(!usable || index > refreshes)
		{
			// no predicting (any more): the changed details that were held back show now
			if(!held) return 0
			usable = false
			return current(slot, periodNs, options)
		}
		if(index < 1) return 0
		if(options.doubleOnly)
		{
			// one per picture, halfway; when that refresh was missed, the next one still beats none
			val middle = (refreshes + 1) / 2
			if(index < middle || index >= refreshes || steps > 0) return 0
			if(index > middle) caughtUp++
		}
		if(ease < 1f && steps == 0) eased++
		steps++
		return current(slot, periodNs, options)
	}

	/** One line for the log, counted since the last one. */
	fun report(periodNs: Long): String
	{
		val line = "pictures $pictures, repeats $repeats, generated $generated, one picture every $refreshes refreshes of " +
			"${"%.2f".format(java.util.Locale.ROOT, periodNs / 1e6)} ms, compare ${"%.2f".format(java.util.Locale.ROOT, checkMs)} ms, ${width}x$height, " +
			"evened $evened, clock reset $resets, missed $missed, caught up $caughtUp, eased $eased, cuts $cuts, early: $earlyPictures new, $earlyRepeats repeats"
		evened = 0; resets = 0; missed = 0; caughtUp = 0; eased = 0; cuts = 0; earlyPictures = 0; earlyRepeats = 0
		pictures = 0; repeats = 0; generated = 0; compareNs = 0; compares = 0
		return line
	}

	fun release()
	{
		deleteTextures()
		if(framebuffer != 0) GLES20.glDeleteFramebuffers(2, intArrayOf(framebuffer, diffFramebuffer), 0)
		if(diffTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(diffTexture), 0)
		if(diffProgram != 0) GLES20.glDeleteProgram(diffProgram)
		framebuffer = 0; diffFramebuffer = 0; diffTexture = 0; diffProgram = 0
	}

	private fun takePicture(nowNs: Long)
	{
		if(usable && steps == 0) missed++
		ease = 1f
		val free = older
		older = newest
		newest = spare
		spare = free
		newestAt = nowNs
		steps = 0
		held = false
		pictures++
		totalPictures++
	}

	/** The middle one of the last few intervals: one late picture doesn't change the plan. */
	private fun gameInterval(): Long
	{
		val n = minOf(intervalCount, intervals.size)
		return intervals.copyOf(n).also { it.sort() }[n / 2]
	}

	/** The new frame against the newest picture: how many cells changed, and the summed average difference. */
	private fun compare(): Pair<Int, Int>
	{
		GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, diffFramebuffer)
		GLES20.glViewport(0, 0, CELLS_X, CELLS_Y)
		GLES20.glUseProgram(diffProgram)
		GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
		GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, newest)
		GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
		GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spare)
		GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
		diffPixels.clear()
		GLES20.glReadPixels(0, 0, CELLS_X, CELLS_Y, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, diffPixels)
		var cells = 0
		var motion = 0
		for(i in 0 until CELLS)
		{
			if((diffPixels.get(i * 4).toInt() and 0xff) > CHANGED_LEVEL) cells++
			motion += diffPixels.get(i * 4 + 1).toInt() and 0xff
		}
		return cells to motion
	}

	private fun allocate(w: Int, h: Int)
	{
		deleteTextures()
		width = w; height = h
		older = texture(w, h); newest = texture(w, h); spare = texture(w, h); output = texture(w, h)
		inARow = 0; intervalCount = 0; usable = false; due = 0L; lastSlot = 0L; lastWasRepeat = false; lastPictureCells = 0; lastPictureMotion = 0
		if(framebuffer == 0)
		{
			val ids = IntArray(2)
			GLES20.glGenFramebuffers(2, ids, 0)
			framebuffer = ids[0]; diffFramebuffer = ids[1]
			diffTexture = texture(CELLS_X, CELLS_Y)
			GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, diffFramebuffer)
			GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, diffTexture, 0)
			diffProgram = CasVideoSurfaceView.buildProgram(DIFF_VERTEX_SHADER, DIFF_FRAGMENT_SHADER)
			GLES20.glUseProgram(diffProgram)
			GLES20.glUniform1i(GLES20.glGetUniformLocation(diffProgram, "uNew"), 0)
			GLES20.glUniform1i(GLES20.glGetUniformLocation(diffProgram, "uOld"), 1)
		}
	}

	/** RGBA8 with its size fixed: the extension takes only certain sized formats */
	private fun texture(w: Int, h: Int): Int
	{
		val id = IntArray(1)
		GLES20.glGenTextures(1, id, 0)
		GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
		GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
		GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
		GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
		return id[0]
	}

	private fun deleteTextures()
	{
		if(spare != 0) GLES20.glDeleteTextures(4, intArrayOf(older, newest, spare, output), 0)
		older = 0; newest = 0; spare = 0; output = 0
	}

	companion object
	{
		private const val TAG = "FrameGen"
		private const val CELLS_X = 64
		private const val CELLS_Y = 36
		private const val CELLS = CELLS_X * CELLS_Y
		/** A cell has changed when one of its samples moved by more than 3 of 255 (stored x 8) */
		private const val CHANGED_LEVEL = 24
		private const val STILL_CELLS = CELLS / 200
		private const val MOVING_CELLS = 60
		private const val SHARPENED_PERCENT = 35
		private const val SHARPENED_MOTION_PERCENT = 25
		/** A frame before this much of the game's interval is early, and is new only if it moved this much of the last one */
		private const val EARLY_PERCENT = 70
		private const val EARLY_MOTION_PERCENT = 60
		private const val STOPPING_EASE = 0.5f
		/** Average difference of a whole picture (stored x 4) above which it is another scene: 45 of 255 */
		private const val CUT_MOTION = 180
		/** 4 = a 30 fps game on a 120 Hz screen; slower than that is too far apart to predict */
		private const val MAX_REFRESHES = 4
		private const val GAP_NS = 100_000_000L
		/** Late pictures in a row before the clock follows them */
		private const val LATE_FOR_GOOD = 12
		/** The furthest a picture is predicted, in game steps: past the next one's place only by a little */
		private const val MAX_SCALE = 1.25f
		private const val MIN_SCALE = 0.02f

		private const val DIFF_VERTEX_SHADER = """#version 300 es
			void main()
			{
				vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
				gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
			}
		"""

		// each cell: 16 samples; r = the largest difference x 8, g = the average one x 4
		private const val DIFF_FRAGMENT_SHADER = """#version 300 es
			precision highp float;
			uniform sampler2D uNew;
			uniform sampler2D uOld;
			out vec4 color;
			void main()
			{
				vec2 cell = floor(gl_FragCoord.xy);
				float largest = 0.0, sum = 0.0;
				for(int y = 0; y < 4; y++)
					for(int x = 0; x < 4; x++)
					{
						vec2 uv = (cell + (vec2(float(x), float(y)) + 0.5) / 4.0) / vec2(64.0, 36.0);
						vec3 d = abs(textureLod(uNew, uv, 0.0).rgb - textureLod(uOld, uv, 0.0).rgb);
						float m = max(d.r, max(d.g, d.b));
						largest = max(largest, m);
						sum += m;
					}
				color = vec4(min(largest * 8.0, 1.0), min(sum / 16.0 * 4.0, 1.0), 0.0, 1.0);
			}
		"""
	}
}
