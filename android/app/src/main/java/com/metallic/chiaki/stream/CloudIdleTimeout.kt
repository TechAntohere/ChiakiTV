package com.metallic.chiaki.stream

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Ends a cloud stream after [END_MS] without any controller, keyboard or touch input, with a warning at
 * [WARN_FIRST_MS] and [WARN_LAST_MS]. A local timer only: it reads the time of the last input every
 * [CHECK_MS], nothing is polled from the network. Input after a warning starts the count again.
 * Debug "Cloud idle timeout: 1 minute (test)" shortens it all to 1 minute (warnings at 30 and 50 s).
 */
class CloudIdleTimeout(
	/** a warning: this many minutes are left (rounded up, so the test's warnings both say 1) */
	private val onWarn: (minutesLeft: Int) -> Unit,
	private val onEnd: () -> Unit,
)
{
	companion object
	{
		const val END_MS = 20 * 60_000L
		const val WARN_FIRST_MS = 10 * 60_000L
		const val WARN_LAST_MS = 19 * 60_000L
		/** once a minute: each step lands up to a minute late, which is fine for a 20 minute limit */
		private const val CHECK_MS = 60_000L
	}

	private val handler = Handler(Looper.getMainLooper())
	@Volatile private var lastInputMs = SystemClock.elapsedRealtime()
	/** 0 nothing said yet, 1 first warning shown, 2 last warning shown */
	private var stage = 0
	private var running = false
	// the limits for this stream: the real ones, or the Debug test's (read when the stream starts)
	private var endMs = END_MS
	private var warnFirstMs = WARN_FIRST_MS
	private var warnLastMs = WARN_LAST_MS
	private var checkMs = CHECK_MS

	/** Every input event: one clock read, cheap enough for stick motion. */
	fun noteInput()
	{
		lastInputMs = SystemClock.elapsedRealtime()
	}

	fun start()
	{
		if(running) return
		val test = com.metallic.chiaki.cloudpadui.data.DebugFlags.idleTimeoutTest
		endMs = if(test) 60_000L else END_MS
		warnFirstMs = if(test) 30_000L else WARN_FIRST_MS
		warnLastMs = if(test) 50_000L else WARN_LAST_MS
		checkMs = if(test) 10_000L else CHECK_MS
		running = true
		noteInput()
		stage = 0
		handler.postDelayed(tick, checkMs)
	}

	fun stop()
	{
		running = false
		handler.removeCallbacks(tick)
	}

	private val tick = object : Runnable
	{
		override fun run()
		{
			if(!running) return
			val idle = SystemClock.elapsedRealtime() - lastInputMs
			when
			{
				idle >= endMs -> { running = false; onEnd(); return }
				idle >= warnLastMs && stage < 2 -> { stage = 2; onWarn(((endMs - idle + 59_999L) / 60_000L).toInt()) }
				idle >= warnFirstMs && stage < 1 -> { stage = 1; onWarn(((endMs - idle + 59_999L) / 60_000L).toInt()) }
				idle < warnFirstMs -> stage = 0
			}
			handler.postDelayed(this, checkMs)
		}
	}
}
