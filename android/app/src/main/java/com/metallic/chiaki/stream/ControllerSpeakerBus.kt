// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.os.SystemClock
import com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio

/**
 * Thread-safe singleton bus for live Android system-audio Opus frames.
 *
 * The MediaProjection capture service pushes locally encoded 10 ms Opus frames
 * here. The BT speaker thread pops one stereo pair per 0x39 report so live audio
 * stays real-time instead of draining stale backlog in bursts.
 */
object ControllerSpeakerBus {

    data class DebugSnapshot(
        val enabled: Boolean,
        val depth: Int,
        val framesIn: Long,
        val framesOut: Long,
        val overflowDrops: Long,
        val emptyPops: Long,
        val concealedPops: Long,
        val flushes: Long,
        val lastPushAgeMs: Long,
        val lastPopAgeMs: Long,
    )

    /** Set true via the Settings toggle to enable live audio streaming. */
    @Volatile var enabled: Boolean = false

    /** Small real-time FIFO. Overflow drops oldest audio to avoid stale speaker output. */
    private const val MAX_QUEUE = 4
    private const val MAX_CONCEALED_POPS = 2
    private const val CONCEALMENT_WINDOW_NS = 55_000_000L

    /** Expected Opus frame size — DualSense spec: 200 bytes per frame. */
    private val EXPECTED_OPUS_BYTES = DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME

    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>()
    private var silenceFrame: ByteArray? = null
    private var lastRealFrame: ByteArray? = null
    private var consecutiveConcealedPops = 0
    private var framesIn = 0L
    private var framesOut = 0L
    private var overflowDrops = 0L
    private var emptyPops = 0L
    private var concealedPops = 0L
    private var flushes = 0L
    private var lastPushNs = 0L
    private var lastPopNs = 0L

    /** Per-engine queues (one engine per DualSense): every registered consumer gets EVERY frame (one shared mix). */
    private val consumers = LinkedHashMap<Any, ConsumerQueue>()

    /**
     * One engine's jitter buffer. Stream audio arrives in network bursts while each engine pops exactly one frame per
     * 10.667 ms, so a bare 4-frame queue kept running dry (every empty pop = a silence frame = a tiny dropout) and
     * overflowing on bursts: audible stutter on the headphone jack. Now it holds up to [CONSUMER_MAX_QUEUE] frames,
     * pre-fills [CONSUMER_PREFILL] (~32 ms) before playing, and after an underrun re-buffers to that depth before
     * resuming, so a hiccup is one clean gap instead of a string of tiny ones.
     */
    private class ConsumerQueue {
        val frames = ArrayDeque<ByteArray>()
        var primed = false
        var lastFrameNs = 0L
        /** Adaptive depth: starts at [CONSUMER_PREFILL]; each underrun that happens while audio is still flowing
         *  (late frames, i.e. network jitter — not the end of a sound) adds a frame, up to [CONSUMER_PREFILL_MAX];
         *  a quiet stretch with no such underrun gives one back. Wi-Fi (the TV) settles deeper than ethernet. */
        var prefill = CONSUMER_PREFILL
        var lastJitterUnderrunNs = 0L
        /** consecutive empty pops while playing: one is covered with silence, [REPRIME_AFTER_MISSES] = a real gap */
        var missStreak = 0
        // diagnostics (two-pad audio lag): logged every 2 s per engine
        var pops = 0; var underruns = 0; var reprimes = 0; var drops = 0; var maxDepth = 0; var lastLogNs = 0L
        /** frames in, and the longest wait between two of them while a sound plays (network / decode jitter) */
        var ins = 0; var maxGapNs = 0L
        /** the longest within-sound gap of the last [JITTER_WINDOW_NS]: sizes the next sound's start buffer */
        var jitterNs = 0L; var jitterAtNs = 0L
        fun clear() { frames.clear(); primed = false; missStreak = 0 }
    }

    /** Every 2 s per engine: queue depth (each frame = 10.67 ms of delay), pre-fill, drops and underruns. */
    private fun logConsumerLocked(consumer: Any, c: ConsumerQueue, nowNs: Long) {
        if (nowNs - c.lastLogNs < 2_000_000_000L) return
        if (c.lastLogNs != 0L && (c.pops > 0 || c.drops > 0)) {
            val slot = (consumer as? PadAudioConsumer)?.padSlot
            // warning level: release builds strip Log.i, and this is what tells a speaker dropout's cause (misses =
            // the queue ran dry, drops = it overfilled)
            android.util.Log.w("DSAudioQueue", "pad=$slot in=${c.ins} maxGap=${c.maxGapNs / 1_000_000}ms " +
                "depth=${c.frames.size} max=${c.maxDepth} (~${c.maxDepth * 32 / 3} ms) prefill=${c.prefill} pops=${c.pops} " +
                "misses=${c.underruns} reprimes=${c.reprimes} drops=${c.drops} engines=${consumers.size}")
        }
        c.lastLogNs = nowNs; c.pops = 0; c.underruns = 0; c.reprimes = 0; c.drops = 0; c.maxDepth = 0; c.ins = 0; c.maxGapNs = 0L
    }

    /**
     * [consumer] has had audio of its own recently. An engine keeps its 0x36 audio clock running (with silence
     * frames between sparse sounds) only while that's true, so a player whose channel is quiet doesn't stream
     * silence for nothing.
     */
    fun hasRecentAudio(consumer: Any, windowNs: Long = 2_000_000_000L): Boolean = synchronized(lock) {
        val last = consumers[consumer]?.lastFrameNs ?: 0L
        last != 0L && SystemClock.elapsedRealtimeNanos() - last <= windowNs
    }
    // 2026-10-23 latency pass (TV, two pads): a sound used to wait for 3-7 queued frames (32-75 ms, the adaptive depth
    // crept up on Wi-Fi) before playing, and every late frame paused the pad for a full re-buffer. Now a sound starts
    // after 2 frames, one late frame costs one frame of silence, and the depth can't creep past 4.
    // 2026-10-30 (TV, one pad, DSAudioQueue): the console's speaker frames still arrived up to 38-48 ms apart on Wi-Fi,
    // so a 2-frame (21 ms) start ran dry now and then - a 10.7 ms dropout each time. 4 to start (~43 ms), up to 6.
    private const val CONSUMER_MAX_QUEUE = 12
    private const val CONSUMER_PREFILL = 4
    private const val CONSUMER_PREFILL_MAX = 6
    private const val REPRIME_AFTER_MISSES = 3
    private const val FRAME_NS = 10_666_667L
    private const val JITTER_WINDOW_NS = 15_000_000_000L
    // Multiplayer (2+ DualSenses in the stream): the TV log showed the console's frames arriving up to 25-38 ms apart
    // (Wi-Fi and the two pads' Bluetooth share one radio), which a 2-4 frame buffer turned into 10 ms clicks every
    // couple of seconds. Deeper and steadier instead: 53 ms to start, up to 85 ms, re-buffer only after a real gap.
    // 7 (75 ms): the pad link test (2026-10-23) showed the console's frames still arriving up to 46-48 ms apart now and
    // then, which a 5-frame (53 ms) start left as a single 10 ms click
    private const val MULTI_PREFILL = 7
    private const val MULTI_PREFILL_MAX = 10
    private const val MULTI_REPRIME_AFTER_MISSES = 4

    private fun multiPadLocked(): Boolean = consumers.size >= 2
    private const val JITTER_GAP_NS = 80_000_000L          // last frame this recent = audio still flowing
    private const val PREFILL_RELAX_NS = 15_000_000_000L   // no jitter underrun for this long: one frame shallower

    fun registerConsumer(consumer: Any) = synchronized(lock) { consumers.getOrPut(consumer) { ConsumerQueue() }; Unit }
    fun unregisterConsumer(consumer: Any) = synchronized(lock) { consumers.remove(consumer); Unit }

    /** Pop for one engine; [consumer] = null (or unregistered) uses the classic single queue. */
    fun popFrame(consumer: Any?): ByteArray? {
        if (consumer == null) return popFrame()
        if (!enabled) return null
        // first read registers the engine, so the combined haptics+speaker path works before the speaker thread starts
        return synchronized(lock) {
            val c = consumers.getOrPut(consumer) { ConsumerQueue() }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val multi = multiPadLocked()
            val basePrefill = if (multi) MULTI_PREFILL else CONSUMER_PREFILL
            val maxPrefill = if (multi) MULTI_PREFILL_MAX else CONSUMER_PREFILL_MAX
            val reprimeAfter = if (multi) MULTI_REPRIME_AFTER_MISSES else REPRIME_AFTER_MISSES
            // a second pad joined (or left): move to that mode's depth range
            c.prefill = c.prefill.coerceIn(basePrefill, maxPrefill)
            if (multi) {
                // multiplayer: every pad uses the deepest pad's depth, so all players hear their pad at the same delay
                val shared = consumers.values.maxOf { it.prefill }.coerceIn(basePrefill, maxPrefill)
                consumers.values.forEach { it.prefill = shared }
            }
            if (!c.primed) {
                // Start depth: the adaptive prefill, or enough to ride out the worst gap seen lately (gap / 10.7 ms + 1),
                // within this mode's range. Scattered single misses never reached the 4-in-a-row re-prime, so the
                // buffer never grew for them: 69-82 ms gaps against a 75 ms start were clicks (2026-10-23).
                fun need(q: ConsumerQueue) =
                    if (nowNs - q.jitterAtNs > JITTER_WINDOW_NS) 0 else (q.jitterNs / FRAME_NS).toInt() + 1
                val wanted = (if (multi) consumers.values.maxOf { need(it) } else need(c)).coerceIn(basePrefill, maxPrefill)
                if (c.frames.size < maxOf(c.prefill, wanted)) return@synchronized null
                c.primed = true
            }
            val frame = c.frames.removeFirstOrNull()
            c.pops++
            logConsumerLocked(consumer, c, nowNs)
            if (frame == null) {
                c.underruns++
                c.missStreak++
                // one or two late frames: the caller plays silence for this slot and the next real frame follows
                // straight away. Only a real gap re-buffers (and, if audio was still flowing, deepens the buffer).
                if (c.missStreak >= reprimeAfter) {
                    c.primed = false
                    c.missStreak = 0
                    c.reprimes++
                    if (c.lastFrameNs != 0L && nowNs - c.lastFrameNs < JITTER_GAP_NS) {
                        if (c.prefill < maxPrefill) c.prefill++
                        c.lastJitterUnderrunNs = nowNs
                    }
                }
            } else if (c.missStreak > 0) {
                c.missStreak = 0
            } else if (multi) {
                // shared depth gets shallower only once no pad has had a jitter gap for a while
                val lastJitter = consumers.values.maxOf { it.lastJitterUnderrunNs }
                if (c.prefill > basePrefill && nowNs - lastJitter > PREFILL_RELAX_NS)
                    consumers.values.forEach { it.prefill--; it.lastJitterUnderrunNs = nowNs }
            } else if (c.prefill > basePrefill && nowNs - c.lastJitterUnderrunNs > PREFILL_RELAX_NS) {
                c.prefill--
                c.lastJitterUnderrunNs = nowNs
            }
            frame
        }
    }

    /** Frame for every controller (the headphone-jack main mix) rather than one player's speaker channel. */
    const val ALL_PADS = -1

    /** An engine bound to one player's controller: it only receives that player's speaker frames. */
    interface PadAudioConsumer {
        /** stream controller slot of this engine's pad (0 = player 1) */
        val padSlot: Int
    }

    /** [pad]: the player whose pad-speaker channel this frame belongs to, or [ALL_PADS] for the shared main mix. */
    fun onSpeakerFrame(data: ByteArray, pad: Int = ALL_PADS) {
        if (!enabled) return
        if (data.size != EXPECTED_OPUS_BYTES) return
        synchronized(lock) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            for ((consumer, c) in consumers) {
                // a player's speaker channel only reaches that player's controller (one without a slot = player 1)
                if (pad != ALL_PADS && ((consumer as? PadAudioConsumer)?.padSlot ?: 0) != pad) continue
                while (c.frames.size >= CONSUMER_MAX_QUEUE) { c.frames.removeFirst(); c.drops++ }
                c.frames.addLast(data.copyOf())
                if (c.frames.size > c.maxDepth) c.maxDepth = c.frames.size
                c.ins++
                val gap = nowNs - c.lastFrameNs
                if (c.lastFrameNs != 0L && gap < 500_000_000L && gap > c.maxGapNs) c.maxGapNs = gap
                // within a sound (frames under 300 ms apart): remember the worst recent gap
                if (c.lastFrameNs != 0L && gap < 300_000_000L &&
                    (gap >= c.jitterNs || nowNs - c.jitterAtNs > JITTER_WINDOW_NS)) { c.jitterNs = gap; c.jitterAtNs = nowNs }
                c.lastFrameNs = nowNs
            }
            // the classic shared queue (single-engine mode) is player 1's
            if (pad != ALL_PADS && pad != 0) return
            framesIn++
            lastPushNs = nowNs
            // per-controller engines each read their own queue above: nothing reads this one, it only overflowed
            if (consumers.isNotEmpty()) return@synchronized
            while (queue.size >= MAX_QUEUE) {
                queue.removeFirst()
                overflowDrops++
            }
            queue.addLast(data.copyOf())
        }
    }

    fun popFrame(): ByteArray? {
        if (!enabled) {
            synchronized(lock) { emptyPops++ }
            return null
        }
        return synchronized(lock) {
            if (queue.isEmpty()) {
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val recentRealFrame = lastPopNs > 0L && nowNs - lastPopNs <= CONCEALMENT_WINDOW_NS
                val concealed = lastRealFrame
                if (concealed != null && recentRealFrame && consecutiveConcealedPops < MAX_CONCEALED_POPS) {
                    consecutiveConcealedPops++
                    concealedPops++
                    framesOut++
                    lastPopNs = nowNs
                    concealed.copyOf()
                } else {
                    emptyPops++
                    null
                }
            } else {
                val frame = queue.removeFirst()
                lastRealFrame = frame.copyOf()
                consecutiveConcealedPops = 0
                framesOut++
                lastPopNs = SystemClock.elapsedRealtimeNanos()
                frame
            }
        }
    }

    fun setSilenceFrame(data: ByteArray) {
        if (data.size != EXPECTED_OPUS_BYTES) return
        synchronized(lock) {
            silenceFrame = data.copyOf()
        }
    }

    fun getSilenceFrame(): ByteArray? = synchronized(lock) { silenceFrame }

    /** The silence frame, encoded here once if no audio route has published one: with Bluetooth headphones the pad's
     *  audio router doesn't run, but its haptics-only 0x39 carriers still need two Opus frames. A full hard-CBR packet,
     *  as the router makes it (a short one zero-padded up confuses the firmware's decoder). */
    fun silenceFrameOrEncode(): ByteArray? {
        synchronized(lock) { silenceFrame?.let { return it } }
        val out = ByteArray(EXPECTED_OPUS_BYTES)
        val bytes = runCatching {
            com.metallic.chiaki.lib.OpusEncoder(com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio.SAMPLE_RATE,
                com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio.CHANNELS).use { enc ->
                enc.encode(ShortArray(com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio.SAMPLES_PER_FRAME_INTERLEAVED),
                    com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio.SAMPLES_PER_CHANNEL_PER_FRAME, out, out.size)
            }
        }.getOrDefault(-1)
        if (bytes == EXPECTED_OPUS_BYTES) setSilenceFrame(out)
        return synchronized(lock) { silenceFrame }
    }

    fun depth(): Int = synchronized(lock) { queue.size }

    /** Remove any buffered frames without processing them. */
    fun flush() = synchronized(lock) {
        queue.clear()
        consumers.values.forEach { it.clear() }
        consecutiveConcealedPops = 0
        flushes++
    }

    fun debugSnapshot(): DebugSnapshot = synchronized(lock) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        DebugSnapshot(
            enabled = enabled,
            depth = queue.size,
            framesIn = framesIn,
            framesOut = framesOut,
            overflowDrops = overflowDrops,
            emptyPops = emptyPops,
            concealedPops = concealedPops,
            flushes = flushes,
            lastPushAgeMs = ageMs(nowNs, lastPushNs),
            lastPopAgeMs = ageMs(nowNs, lastPopNs),
        )
    }

    private fun ageMs(nowNs: Long, eventNs: Long): Long =
        if(eventNs <= 0L || nowNs < eventNs) -1L else (nowNs - eventNs) / 1_000_000L
}
