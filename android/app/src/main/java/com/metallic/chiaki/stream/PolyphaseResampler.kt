package com.metallic.chiaki.stream

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Stateful 15/16 polyphase FIR resampler for the controller-audio path: 512 interleaved-stereo source frames in,
 * 480 out per 10.667 ms (48 kHz -> 45 kHz, the DualSense speaker clock), the conversion Sony's own audio stack does.
 *
 * Replaces linear interpolation, which aliased (no low-pass before decimating) and was stateless: it clamped at the
 * last sample of every 512-frame block instead of reading into the next one, a small discontinuity 94 times a second.
 * Here the last [TAPS_PER_PHASE] - 1 input frames carry over, so consecutive blocks join seamlessly.
 *
 * Design: upsample by L = 15, Blackman windowed-sinc low-pass (48 taps per phase) centred at ~19.1 kHz, decimate by M = 16.
 * Because 512 x 15 == 480 x 16, every block starts on phase 0, so only the history needs carrying over.
 * Not thread-safe: one instance per audio producer.
 */
class PolyphaseResampler
{
    companion object
    {
        private const val L = 15
        private const val M = 16
        private const val TAPS_PER_PHASE = 48
        const val INPUT_FRAMES = 512
        const val OUTPUT_FRAMES = 480
        private const val HISTORY = TAPS_PER_PHASE - 1

        /** coefficients[phase][tap]: prototype h[phase + tap * L], gain L so the passband stays at unity. */
        private val coefficients: Array<FloatArray> = run {
            val n = L * TAPS_PER_PHASE
            // cycles per sample at the upsampled rate: centred at 0.85 x the 22.5 kHz output Nyquist (~19.1 kHz); with
            // 720 Blackman taps the ~5.5 kHz transition leaves it flat to ~16 kHz and fully rejecting above ~22 kHz
            val cutoff = 0.85 / (2.0 * M)
            val centre = (n - 1) / 2.0
            val h = DoubleArray(n) { i ->
                val t = i - centre
                val sinc = if(t == 0.0) 2.0 * cutoff else sin(2.0 * PI * cutoff * t) / (PI * t)
                // Blackman window: ~74 dB stopband, plenty for 16-bit audio into a 200-byte Opus frame
                val w = 0.42 - 0.5 * cos(2.0 * PI * i / (n - 1)) + 0.08 * cos(4.0 * PI * i / (n - 1))
                L * sinc * w
            }
            Array(L) { phase -> FloatArray(TAPS_PER_PHASE) { tap -> h[phase + tap * L].toFloat() } }
        }
    }

    // per channel: HISTORY carried-over frames followed by the current block
    private val left = FloatArray(HISTORY + INPUT_FRAMES)
    private val right = FloatArray(HISTORY + INPUT_FRAMES)

    fun reset()
    {
        left.fill(0f)
        right.fill(0f)
    }

    /** [input]: INPUT_FRAMES interleaved stereo frames; [output]: OUTPUT_FRAMES interleaved stereo frames. */
    fun process(input: ShortArray, output: ShortArray)
    {
        // slide the tail of the previous block into the history, then append this block
        System.arraycopy(left, INPUT_FRAMES, left, 0, HISTORY)
        System.arraycopy(right, INPUT_FRAMES, right, 0, HISTORY)
        for(i in 0 until INPUT_FRAMES)
        {
            left[HISTORY + i] = input[i * 2].toFloat()
            right[HISTORY + i] = input[i * 2 + 1].toFloat()
        }
        for(m in 0 until OUTPUT_FRAMES)
        {
            val u = m * M
            val base = HISTORY + u / L  // newest input frame this output depends on
            val c = coefficients[u % L]
            var accL = 0f
            var accR = 0f
            for(k in 0 until TAPS_PER_PHASE)
            {
                accL += c[k] * left[base - k]
                accR += c[k] * right[base - k]
            }
            output[m * 2] = clip(accL)
            output[m * 2 + 1] = clip(accR)
        }
    }

    private fun clip(v: Float): Short = v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
}
