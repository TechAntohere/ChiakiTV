package com.metallic.chiaki.stream

import kotlin.math.abs

/**
 * Takes the stale samples out of the console's haptics lane, and nothing else (the lane's pattern: [HapticGapRepair]).
 * They aren't stale: they are what is left of the right handle's effects ([HapticHandleSplit]). For comparing only.
 *
 * Behind the 8 real frames of every 16 comes one leftover sample, on the left only. After an effect ends it keeps coming
 * on its own for 0.12-0.2 s, up to half the effect's level: a buzz on the left that drags a short step out. The holes
 * stay as they are and nothing is held back, so this adds no delay.
 *
 * Not thread safe: the caller locks.
 */
class HapticStaleSamples
{
    private companion object
    {
        const val CYCLE = 16
        const val RUN = 8
        const val EMPTY = 7
        const val RUN_MASK = (1 shl RUN) - 1
        const val EMPTY_MASK = ((1 shl EMPTY) - 1) shl RUN
    }

    /** What the last frames held, newest in bit 0: any sound at all. */
    private var sounding = 0
    private var frames = 0
    /** The place in the cycle is known; [place] counts frames since the stale one. */
    private var locked = false
    private var place = 0

    fun reset()
    {
        sounding = 0
        frames = 0
        locked = false
        place = 0
    }

    /** [data] signed-16 LE, L/R interleaved; the same length back, [data] itself when there was nothing to take out. */
    fun process(data: ByteArray): ByteArray
    {
        var out = data
        var i = 0
        while(i + 3 < data.size)
        {
            val left = data[i].toInt() != 0 || data[i + 1].toInt() != 0
            val right = data[i + 2].toInt() != 0 || data[i + 3].toInt() != 0
            if(locked)
            {
                place = (place + 1) % CYCLE
                // sound on the right here, or in the empty frames behind it: not this pattern (any more)
                if((place == 0 && right) || (place in 1..EMPTY && (left || right))) locked = false
            }
            // 7 empty frames, 8 with sound, then one on the left alone
            if(!locked && left && !right && frames >= RUN + EMPTY &&
                Integer.bitCount(sounding and RUN_MASK) >= RUN - 1 && (sounding and EMPTY_MASK) == 0)
            {
                locked = true
                place = 0
            }
            if(locked && place == 0 && left)
            {
                if(out === data) out = data.copyOf()
                out[i] = 0
                out[i + 1] = 0
            }
            sounding = (sounding shl 1) or (if(left || right) 1 else 0)
            if(frames < RUN + EMPTY) frames++
            i += 4
        }
        return out
    }
}

/**
 * Fills the holes the console leaves in its haptics lane (measured on a recording from the tablet, 2026-11-27).
 *
 * Read in the order the samples arrive (L0 R0 L1 R1 ...), the lane is one smooth 6 kHz wave, but of every 32 samples
 * (16 stereo frames, 5.33 ms) only 16 are real: then comes one stale sample (0, a copy of the one before, or a
 * leftover that keeps playing on its own after an effect has ended) and 15 zeros. The wave carries on behind the hole
 * where it would have been, so the hole is missing time, not a pause.
 *
 * The 16 missing samples are rebuilt from the 16 real ones on each side: a 4th order linear predictor is fitted to
 * both, and the hole gets the samples that fit it best. A hole next to silence stays silent.
 *
 * Only a lane with exactly this pattern is touched: it takes three cycles in a row to start (one, once this stream has
 * shown it: taps are short), and a single sample inside the 15 zeros stops it. Everything else goes through as it came. While active, up to 16 frames (5.33 ms) are
 * held until the next real samples arrive; the jitter reserve behind this covers that.
 *
 * Plays the left handle's effects on both; [HapticHandleSplit] took its place (Debug "Haptics: both handles" off = this).
 *
 * Not thread safe: the caller locks.
 */
class HapticGapRepair
{
    private companion object
    {
        const val CYCLE = 32
        const val RUN = 16
        const val GAP = 16
        const val LOCK_CYCLES = 3
    }

    /** The last [LOCK_CYCLES] cycles as they came, to find the pattern. */
    private val history = IntArray(CYCLE * LOCK_CYCLES)
    private var historyPos = 0
    private var historyCount = 0

    private var locked = false
    /** This lane has had the pattern: one cycle is enough to take it up again. A wrong start costs nothing, the next
     *  samples end it and come out as they were. */
    private var seen = false
    /** Locked: the real run before the hole, then the hole and the run after it as they arrive. */
    private val before = IntArray(RUN)
    private val held = IntArray(CYCLE)
    private var heldCount = 0

    private var out = ShortArray(256)
    private var outCount = 0

    private val hole = HapticHoleFill()

    /** Bytes waiting for the samples behind their hole. */
    val heldBytes: Int get() = heldCount * 2

    fun reset()
    {
        locked = false
        heldCount = 0
        historyPos = 0
        historyCount = 0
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
            // whole frames only: the pattern always starts on one
            if(!locked && patternEndsHere())
            {
                locked = true
                seen = true
                heldCount = 0
                for(k in 0 until RUN) before[k] = recent(RUN - k)
            }
            i += 4
        }
        return takeOut()
    }

    /** The source went quiet: what is still held, its hole left silent. */
    fun flush(): ByteArray
    {
        outCount = 0
        for(k in 0 until heldCount) emit(if(k == 0) 0 else held[k])
        // the next frames need not continue this cycle: find the pattern again, with silence in front of it
        reset()
        history.fill(0)
        historyCount = history.size
        return takeOut()
    }

    private fun add(v: Int)
    {
        history[historyPos] = v
        historyPos = (historyPos + 1) % history.size
        if(historyCount < history.size) historyCount++
        if(!locked)
        {
            emit(v)
            return
        }
        held[heldCount++] = v
        if(v != 0 && heldCount in 2..GAP)
        {
            // sound where the zeros should be: not this pattern (any more), let it all through untouched
            for(k in 0 until heldCount) emit(held[k])
            heldCount = 0
            locked = false
            return
        }
        if(heldCount == CYCLE)
        {
            hole.fill(before, 0, held, GAP, held, 0)
            for(k in 0 until CYCLE) emit(held[k])
            System.arraycopy(held, GAP, before, 0, RUN)
            heldCount = 0
        }
    }

    /** The sample [back] places from the end, 1 = the newest. */
    private fun recent(back: Int): Int = history[(historyPos - back + history.size) % history.size]

    /** The newest sample is the last of a real run, and so were those one and two cycles ago (see [seen]). */
    private fun patternEndsHere(): Boolean
    {
        val cycles = if(seen) 1 else LOCK_CYCLES
        if(historyCount < cycles * CYCLE) return false
        // a run's edges aren't 0, which pins the position; of three cycles one may have a wave crossing 0 right there
        var zeroEdges = 0
        for(c in 0 until cycles)
        {
            val end = c * CYCLE
            if(recent(end + 1) == 0 || recent(end + RUN) == 0) zeroEdges++
            if(zeroEdges > (if(cycles == 1) 0 else 1)) return false
            // the 15 zeros in front of the run
            for(k in RUN + 1..RUN + GAP - 1) if(recent(end + k) != 0) return false
            // a wave may cross 0 inside a run, not sit there
            var zeros = 0
            for(k in 2 until RUN) if(recent(end + k) == 0) zeros++
            if(zeros > 2) return false
        }
        return true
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

/**
 * The 16 missing samples between two runs of 16: a 4th order linear predictor is fitted to both runs, and the hole gets
 * the samples that fit it best. Next to silence it stays silent.
 */
internal class HapticHoleFill
{
    private companion object
    {
        const val RUN = 16
        const val GAP = 16
        const val ORDER = 4
        const val SPAN = RUN + GAP + RUN
        const val FULL = 32768.0
    }

    private val wave = DoubleArray(SPAN)
    private val fitM = Array(ORDER) { DoubleArray(ORDER) }
    private val fitV = DoubleArray(ORDER)
    private val gapM = Array(GAP) { DoubleArray(GAP) }
    private val gapV = DoubleArray(GAP)
    private val coef = DoubleArray(ORDER + 1)
    private val row = DoubleArray(GAP)

    /** [out] from [outAt] on: the 16 samples between the run in [before] from [beforeAt] on and the one in [after]. */
    fun fill(before: IntArray, beforeAt: Int, after: IntArray, afterAt: Int, out: IntArray, outAt: Int)
    {
        var peakBefore = 0
        var peakAfter = 0
        for(k in 0 until RUN)
        {
            peakBefore = maxOf(peakBefore, abs(before[beforeAt + k]))
            peakAfter = maxOf(peakAfter, abs(after[afterAt + k]))
        }
        if(peakBefore == 0 || peakAfter == 0)
        {
            // an effect's start or end: nothing to join, and the stale sample goes too
            for(k in 0 until GAP) out[outAt + k] = 0
            return
        }
        for(k in 0 until RUN)
        {
            wave[k] = before[beforeAt + k] / FULL
            wave[RUN + GAP + k] = after[afterAt + k] / FULL
        }
        for(k in 0 until GAP) wave[RUN + k] = 0.0
        val limit = minOf(maxOf(peakBefore, peakAfter) * 1.5, 32767.0)
        val solved = fitPredictor() && solveGap()
        for(k in 0 until GAP)
        {
            val v = if(solved) gapV[k] * 32767.0
                else before[beforeAt + RUN - 1] + (after[afterAt] - before[beforeAt + RUN - 1]) * (k + 1.0) / (GAP + 1.0)
            out[outAt + k] = Math.round(v.coerceIn(-limit, limit)).toInt()
        }
    }

    /** Least squares over both runs, forwards and backwards: x[n] = sum of coef[j] x[n - j]. */
    private fun fitPredictor(): Boolean
    {
        for(r in 0 until ORDER) { fitM[r].fill(0.0); fitV[r] = 0.0 }
        for(start in intArrayOf(0, RUN + GAP)) for(dir in intArrayOf(1, -1))
        {
            val first = if(dir == 1) start else start + RUN - 1
            for(n in ORDER until RUN)
            {
                val target = wave[first + dir * n]
                for(r in 0 until ORDER)
                {
                    val x = wave[first + dir * (n - 1 - r)]
                    fitV[r] += x * target
                    for(c in 0 until ORDER) fitM[r][c] += x * wave[first + dir * (n - 1 - c)]
                }
            }
        }
        var trace = 0.0
        for(r in 0 until ORDER) trace += fitM[r][r]
        for(r in 0 until ORDER) fitM[r][r] += 1e-7 * trace / ORDER + 1e-12
        if(!solve(fitM, fitV, ORDER)) return false
        coef[0] = 1.0
        for(r in 0 until ORDER) coef[r + 1] = -fitV[r]
        return true
    }

    /** The hole's samples with the smallest total prediction error, up to where the next run takes over. */
    private fun solveGap(): Boolean
    {
        for(r in 0 until GAP) { gapM[r].fill(0.0); gapV[r] = 0.0 }
        for(n in RUN until RUN + GAP + ORDER)
        {
            row.fill(0.0)
            var known = 0.0
            for(j in 0..ORDER)
            {
                val at = n - j
                if(at in RUN until RUN + GAP) row[at - RUN] += coef[j] else known += coef[j] * wave[at]
            }
            for(r in 0 until GAP)
            {
                if(row[r] == 0.0) continue
                gapV[r] -= row[r] * known
                for(c in 0 until GAP) gapM[r][c] += row[r] * row[c]
            }
        }
        var trace = 0.0
        for(r in 0 until GAP) trace += gapM[r][r]
        for(r in 0 until GAP) gapM[r][r] += 1e-9 * trace / GAP
        return solve(gapM, gapV, GAP)
    }

    /** Cholesky, in place; the answer lands in [v]. False when the matrix isn't usable. */
    private fun solve(m: Array<DoubleArray>, v: DoubleArray, n: Int): Boolean
    {
        for(r in 0 until n)
        {
            for(c in 0..r)
            {
                var s = m[r][c]
                for(k in 0 until c) s -= m[r][k] * m[c][k]
                if(r == c)
                {
                    if(!(s > 0.0)) return false
                    m[r][r] = Math.sqrt(s)
                }
                else m[r][c] = s / m[c][c]
            }
            for(k in 0 until r) v[r] -= m[r][k] * v[k]
            v[r] /= m[r][r]
        }
        for(r in n - 1 downTo 0)
        {
            for(k in r + 1 until n) v[r] -= m[k][r] * v[k]
            v[r] /= m[r][r]
            if(v[r].isNaN() || v[r].isInfinite()) return false
        }
        return true
    }
}
