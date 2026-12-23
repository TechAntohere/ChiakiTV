package com.metallic.chiaki.stream

import kotlin.math.abs

/**
 * Gives each handle its own haptics back (Debug "Haptics: both handles"); found on Astro Bot's steps, 2026-12-22.
 *
 * The console steps through its stereo haptics as if they were one channel. Per 256 frames of 48 kHz it should send 16
 * frames L R L R ..., 3 kHz a side. It takes every 8th frame of the first half instead, and writes both sides one slot
 * further each time instead of two, so the next left sample lands on the right one before it. Of every 32 slots:
 *
 *     0..15   the left handle at 6 kHz, the first half of the 5.33 ms (the second half is never sent)
 *     16      the right handle's 16th sample, the only one not overwritten
 *     17..31  nothing
 *
 * Played as it comes, a left tap is on both handles and a right one is a faint tick on the left: walking, every second
 * step is missing. Here the left's second half is rebuilt ([HapticGapRepair]'s way), and the right is played from what
 * the left handle played lately: games use the same effect on both, and the right's one sample per 5.33 ms shows which,
 * how strong and from where (steps: the same waveform to the last digit, some softer). A right effect the left never
 * had is what arrives of it, on the right: its samples joined up ([joinRight]), since one alone in 16 is a quarter of the
 * strength. Below 94 Hz that is the effect itself; above, its strength and timing at a lower pitch.
 *
 * Only a lane with exactly this pattern is touched; it takes three cycles in a row to start. Holds up to 49 samples (8 ms).
 *
 * Not thread safe: the caller locks.
 */
class HapticHandleSplit
{
    private companion object
    {
        const val CYCLE = 32
        const val RUN = 16
        /** The slot with the right handle's sample. */
        const val OTHER = 16
        const val EMPTY = CYCLE - OTHER - 1
        const val LOCK_CYCLES = 3

        /** Cycles of the left handle kept to find the right one's effect in; long silences aren't stored. */
        const val PAST = 1024
        const val SILENT_KEPT = 8
        /** Samples compared to find an effect: the ones before it, this cycle's and the next one's. */
        const val WINDOW = 7
        /** Below this a sample is no reason to look for an effect (0.3 % of full scale; 8 bit haptics start at 0.8 %). */
        const val FLOOR = 100.0
        /** Largest part of the energy a match may leave unexplained: 5 % of the amplitude. */
        const val MISFIT = 0.0025
        const val MAX_VOICES = 3
        /** Slots (6 kHz) from joined samples into a matched effect: 1.3 ms. */
        const val BLEND = 8
    }

    /** The right's unmatched samples joined by straight lines (Debug "Haptics: fuller right side"); off = lone ticks. */
    @Volatile var joinRight = true

    private val hole = HapticHoleFill()

    /** The lane has shown the pattern in this stream. */
    private var seen = false
    /** The place in the cycle is known. */
    private var locked = false
    /** Sound that isn't the pattern: through as it comes until 15 zeros in a row. */
    private var raw = false
    private var zeros = 0
    /** Before [seen]: the last cycles, to find the pattern. */
    private val history = IntArray(CYCLE * LOCK_CYCLES)
    private var historyPos = 0
    private var historyCount = 0
    /** Slots still to pass on before the first whole cycle. */
    private var skip = 0

    /** Not locked: samples whose place isn't known yet. */
    private val pending = IntArray(128)
    private var pendingCount = 0
    /** Locked: the cycle coming in, and the one before it, waiting for this one's first samples. */
    private var cur = IntArray(CYCLE)
    private var curCount = 0
    private var prev = IntArray(CYCLE)
    private var hasPrev = false

    private val left = IntArray(CYCLE)
    private val right = DoubleArray(CYCLE)

    // what the left handle played: whole cycles, and the 16th sample of each (what the right's would be)
    private val pastWave = ShortArray(PAST * CYCLE)
    private val pastMark = IntArray(PAST)
    /** Cycles stored so far; cycle n is at n % PAST. */
    private var pastEnd = 0L
    private var silentStored = 0
    /** The 16th sample of the left's next cycle. */
    private var nextMark = 0

    /** The right handle plays the left's stored cycle [at] at [gain]. */
    private class Voice(var at: Long, val gain: Double) { var silent = 0 }
    private val voices = ArrayList<Voice>()
    /** The right's samples no voice explained, and the samples as they came; the newest last. */
    private val rest = DoubleArray(WINDOW)
    private val came = DoubleArray(WINDOW)
    /** Where the right's last cycle ended, and that it was joined samples: the next one goes on from there. */
    private var tail = 0.0
    private var tailJoined = false

    private var out = ShortArray(256)
    private var outCount = 0

    /** Right-handle cycles played from the left's, and those with only the sample that came (for the log). */
    @Volatile var rebuiltCycles = 0L
        private set
    @Volatile var bareCycles = 0L
        private set

    /** Bytes waiting for the samples behind them. */
    val heldBytes: Int get() = 2 * (pendingCount + if(locked) curCount + (if(hasPrev) CYCLE else 0) else 0)

    fun reset()
    {
        locked = false
        raw = false
        zeros = 0
        skip = 0
        pendingCount = 0
        curCount = 0
        hasPrev = false
        historyPos = 0
        historyCount = 0
        endRight()
    }

    /** [data] signed-16 LE, L/R interleaved; returns what is ready, often more or less than came in. */
    fun process(data: ByteArray): ByteArray
    {
        outCount = 0
        var i = 0
        while(i + 3 < data.size)
        {
            for(o in i..i + 2 step 2)
                add(((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)).toShort().toInt())
            i += 4
        }
        return takeOut()
    }

    /** The source went quiet: what is still held. */
    fun flush(): ByteArray
    {
        outCount = 0
        if(locked)
        {
            if(hasPrev)
            {
                val had = curCount
                while(curCount <= OTHER) cur[curCount++] = 0
                playPrev()
                curCount = had
            }
            if((0 until curCount).any { cur[it] != 0 })
            {
                while(curCount < CYCLE) cur[curCount++] = 0
                nextCycle()
                cur.fill(0)
                playPrev()
            }
        }
        else for(k in 0 until pendingCount) emit(pending[k])
        reset()
        return takeOut()
    }

    private fun add(v: Int)
    {
        when
        {
            skip > 0 -> { emit(v); if(--skip == 0) lock() }
            !seen -> find(v)
            locked -> addLocked(v)
            raw ->
            {
                emit(v)
                zeros = if(v == 0) zeros + 1 else 0
                // whole frames only
                if(zeros >= EMPTY && outCount % 2 == 0) { raw = false; zeros = 0 }
            }
            else -> { pending[pendingCount++] = v; if(pendingCount % 2 == 0) place() }
        }
    }

    private fun lock()
    {
        locked = true
        curCount = 0
        hasPrev = false
    }

    /** Before [seen]: everything passes until three cycles in a row have the pattern. */
    private fun find(v: Int)
    {
        emit(v)
        history[historyPos] = v
        historyPos = (historyPos + 1) % history.size
        if(historyCount < history.size) historyCount++
        if(outCount % 2 != 0 || historyCount < history.size) return
        fun recent(back: Int) = history[(historyPos - back + history.size) % history.size]
        // a run's edges aren't 0, which pins the place; of three cycles one may have a wave crossing 0 right there
        var zeroEdges = 0
        for(c in 0 until LOCK_CYCLES)
        {
            val end = c * CYCLE
            if(recent(end + 1) == 0 || recent(end + RUN) == 0) zeroEdges++
            if(zeroEdges > 1) return
            for(k in RUN + 1..RUN + EMPTY) if(recent(end + k) != 0) return
            var crossings = 0
            for(k in 2 until RUN) if(recent(end + k) == 0) crossings++
            if(crossings > 2) return
        }
        seen = true
        skip = CYCLE - RUN
    }

    /** Not locked: finds the place in the cycle from where the first sound ends. */
    private fun place()
    {
        var first = 0
        while(first < pendingCount && pending[first] == 0) first++
        if(first == pendingCount)
        {
            // silence: what a cycle can start in front of its first sound stays
            if(pendingCount > RUN) dropPending(pendingCount - RUN, emitted = true)
            return
        }
        var last = first
        for(k in first + 1 until pendingCount)
        {
            if(pending[k] != 0) last = k
            if(last - first > OTHER) return passPending()
        }
        if(pendingCount - 1 - last < EMPTY) return
        // a left sample is in an even slot: ends there = the right handle's sample, slot 16; else the left's run, slot 15
        val start = if(last % 2 == 0) last - OTHER else last - RUN + 1
        if(first < start) return passPending()
        val held = pending.copyOf(pendingCount)
        for(k in 0 until start) emit(0)
        pendingCount = 0
        lock()
        // the cycle began before what is held: its first slots were empty
        for(k in start until 0) addLocked(0)
        for(k in maxOf(start, 0) until held.size) add(held[k])
    }

    private fun dropPending(count: Int, emitted: Boolean)
    {
        if(emitted) for(k in 0 until count) emit(pending[k])
        System.arraycopy(pending, count, pending, 0, pendingCount - count)
        pendingCount -= count
    }

    private fun passPending()
    {
        dropPending(pendingCount, emitted = true)
        raw = true
        zeros = 0
        endRight()
    }

    private fun addLocked(v: Int)
    {
        cur[curCount++] = v
        if(v != 0 && curCount > OTHER + 1) return unlock()
        if(curCount == OTHER + 1)
        {
            // one lone sample where the left's run should be: the right handle's, so the place has moved
            if(cur[OTHER] == 0 && (!hasPrev || silent(prev)))
            {
                var count = 0
                var at = 0
                for(k in 0 until RUN) if(cur[k] != 0) { count++; at = k }
                if(count == 1 && at % 2 == 0 && abs(cur[at]) > 2 * FLOOR)
                {
                    if(hasPrev) playPrev(silentNext = true)
                    return unlock()
                }
            }
            if(hasPrev) playPrev()
        }
        if(curCount == CYCLE) nextCycle()
    }

    private fun nextCycle()
    {
        val t = prev; prev = cur; cur = t
        curCount = 0
        hasPrev = true
    }

    private fun silent(cycle: IntArray): Boolean = (0..OTHER).all { cycle[it] == 0 }

    /** Sound where nothing should be: the place in the cycle has to be found again, starting with this cycle. */
    private fun unlock()
    {
        locked = false
        hasPrev = false
        val count = curCount
        curCount = 0
        for(k in 0 until count) add(cur[k])
    }

    /** [prev] goes out; [cur] has its run and the right handle's sample already. */
    private fun playPrev(silentNext: Boolean = false)
    {
        System.arraycopy(prev, 0, left, 0, RUN)
        if(silentNext) for(k in RUN until CYCLE) left[k] = 0
        else hole.fill(prev, 0, cur, 0, left, RUN)
        nextMark = if(silentNext) 0 else cur[RUN - 1]
        storeLeft()
        playRight(prev[OTHER].toDouble(), if(silentNext) 0.0 else cur[OTHER].toDouble())
        // 6 kHz to 3 kHz: every second sample, both sides at the same moment
        for(k in 0 until CYCLE step 2)
        {
            emit(left[k])
            emit(Math.round(right[k].coerceIn(-32768.0, 32767.0)).toInt())
        }
        hasPrev = false
    }

    private fun storeLeft()
    {
        silentStored = if((0 until CYCLE).all { left[it] == 0 }) silentStored + 1 else 0
        if(silentStored > SILENT_KEPT) return
        val slot = (pastEnd % PAST).toInt()
        for(k in 0 until CYCLE) pastWave[slot * CYCLE + k] = left[k].toShort()
        pastMark[slot] = left[RUN - 1]
        pastEnd++
    }

    /** The left's 16th sample in stored cycle [n]; the next cycle's behind the last one, 0 where there is none. */
    private fun mark(n: Long): Double = when
    {
        n == pastEnd -> nextMark.toDouble()
        n < 0 || n > pastEnd || n <= pastEnd - PAST -> 0.0
        else -> pastMark[(n % PAST).toInt()].toDouble()
    }

    /** One cycle of the right handle into [right], from its sample [now] and the next cycle's [next]. */
    private fun playRight(now: Double, next: Double)
    {
        right.fill(0.0)
        voices.removeAll { it.at >= pastEnd || it.silent >= 3 }
        push(came, now)
        var restNow = now
        var restNext = next
        for(v in voices) { restNow -= v.gain * mark(v.at); restNext -= v.gain * mark(v.at + 1) }
        val tolerance = maxOf(FLOOR, 0.05 * came.maxOf { abs(it) })
        push(rest, restNow)
        if(abs(restNow) > tolerance || (voices.isNotEmpty() && abs(restNext) > tolerance && abs(next) <= FLOOR))
        {
            // another effect on top of the ones playing, or they were the wrong ones (or have been stopped)
            val more = if(voices.size < MAX_VOICES && abs(restNow) > tolerance) match(rest, restNext) else null
            if(more != null) voices += more
            else
            {
                voices.clear()
                if(abs(now) > FLOOR) match(came, next)?.let { voices += it }
            }
            rest.fill(0.0)
            if(voices.isEmpty()) System.arraycopy(came, 0, rest, 0, WINDOW)
        }
        if(voices.isEmpty())
        {
            if(abs(now) > FLOOR) bareCycles++
            if(joinRight) joinSamples(now, next)
            else { right[OTHER] = now; tail = 0.0; tailJoined = false }
            return
        }
        rebuiltCycles++
        for(v in voices)
        {
            val from = (v.at % PAST).toInt() * CYCLE
            var sounds = false
            for(k in 0 until CYCLE)
            {
                val s = pastWave[from + k].toInt()
                if(s != 0) sounds = true
                right[k] += v.gain * s
            }
            v.silent = if(sounds) 0 else v.silent + 1
            v.at++
        }
        // out of joined samples without a step
        if(tailJoined) for(k in 0 until BLEND) right[k] = tail + (right[k] - tail) * k / BLEND
        tail = right[CYCLE - 1]
        tailJoined = false
    }

    /** No match: from where the right was to its sample [now], on towards the [next] one. */
    private fun joinSamples(now: Double, next: Double)
    {
        for(k in 0..OTHER) right[k] = tail + (now - tail) * k / OTHER
        // an effect that only starts with the next sample may have a match, which brings its own start
        val sounding = abs(now) > FLOOR || abs(came[WINDOW - 2]) > FLOOR
        if(sounding) for(k in OTHER + 1 until CYCLE) right[k] = now + (next - now) * (k - OTHER) / CYCLE
        tail = right[CYCLE - 1]
        tailJoined = sounding
    }

    /** Where in what the left played the right's last samples [seen] and its [next] fit, the latest such place first. */
    private fun match(seen: DoubleArray, next: Double): Voice?
    {
        var energy = next * next
        for(k in 1 until WINDOW) energy += seen[k] * seen[k]
        var best = energy * MISFIT
        var found: Voice? = null
        var at = pastEnd - 1
        val oldest = maxOf(0L, pastEnd - PAST + WINDOW)
        while(at >= oldest)
        {
            if(mark(at) != 0.0)
            {
                var cross = next * mark(at + 1)
                var own = mark(at + 1) * mark(at + 1)
                for(k in 1 until WINDOW)
                {
                    val m = mark(at - (WINDOW - 1 - k))
                    cross += seen[k] * m
                    own += m * m
                }
                val gain = cross / own
                val misfit = energy - gain * cross
                // clearly better only: equal effects are the same one, and the latest is the likeliest
                if(gain in 0.03..8.0 && misfit < best * 0.9)
                {
                    best = maxOf(misfit, energy * 1e-5)
                    found = Voice(at, gain)
                }
            }
            at--
        }
        return found
    }

    private fun push(a: DoubleArray, v: Double)
    {
        System.arraycopy(a, 1, a, 0, a.size - 1)
        a[a.size - 1] = v
    }

    private fun endRight()
    {
        voices.clear()
        rest.fill(0.0)
        came.fill(0.0)
        tail = 0.0
        tailJoined = false
    }

    private fun emit(v: Int)
    {
        if(outCount == out.size) out = out.copyOf(out.size * 2)
        out[outCount++] = v.toShort()
    }

    private fun takeOut(): ByteArray
    {
        val bytes = ByteArray(outCount * 2)
        for(k in 0 until outCount)
        {
            val v = out[k].toInt()
            bytes[k * 2] = v.toByte()
            bytes[k * 2 + 1] = (v shr 8).toByte()
        }
        outCount = 0
        return bytes
    }
}
