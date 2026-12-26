package com.metallic.chiaki.stream

/**
 * Sony's own client haptic chain for the console's 3 kHz stereo signed-16 lane, as the PS5 CloudClientApp does it
 * (system_ex/app/NPXS40106/eboot.bin, HAPTICS_CONVERSION_ANDROID.md section 13):
 *
 * - `upSampleHapticData` 0x1c3f0: every 3 kHz frame goes into frame 0 of 16 of a 48 kHz buffer (the other 15 zero);
 * - 0x283d0: three biquads in a row over that buffer (coefficients from 0x282c0, stage 1 x16 for the zero-stuffing),
 *   each stage loading signed-16 as s / 32768, filtering in float, storing trunc(clamp(y, -1, 1) * 32767);
 * - the controller worker (libSceAudioSystem 0x1f440) then takes frame 0 of every 16 again.
 *
 * So per lane frame: the three stages run over the frame and 15 zeros, and the output at the frame's own position is
 * what reaches the controller (still signed-16 here; our x127 truncation to 8 bits follows, as Sony's does). The
 * filter is flat to 1 kHz and removes 1.2 kHz and up: what the zero-stuffing images would otherwise put there.
 *
 * Sony also starts the filter from zero every 16 lane frames: 0x1c3f0 works on one 16-frame block and sets the biquads
 * up on its own stack each time (0x1c49c -> 0x282c0 -> 0x288d0; the local client NPXS40074 does the same, 0x78818).
 * [process] does the same. Left running across blocks it came out ~15% stronger than Sony's on the console's lane.
 * With the gap repair in front it runs on instead: each restart cuts a small notch into the whole waveform again, and
 * those notches put back part of the low thump the repair had taken out (Astro Bot's metal step, 2026-12-22).
 */
class SonyHapticFilter
{
    private companion object
    {
        const val G = 16.0f
        // b0, b1, b2, a1, a2 with y = b0 x + b1 x1 + b2 x2 + a1 y1 + a2 y2 (the a's as Sony stores them)
        val STAGES = arrayOf(
            floatArrayOf(G * 0.0005926694720983505f, G * -0.0009475505212321877f, G * 0.0005926694720983505f,
                1.9145312309265137f, -0.9179667830467224f),
            floatArrayOf(0.9892000555992126f, -1.9124835729599f, 0.9892000555992126f,
                1.939806580543518f, -0.9510771036148071f),
            floatArrayOf(0.9983921647071838f, -1.9564001560211182f, 0.9983921647071838f,
                1.9679341316223145f, -0.9852502942085266f),
        )
        const val UPSAMPLE = 16
        const val BLOCK_FRAMES = 16
        const val LOAD = 1.0f / 32768.0f
    }

    /** [channel][stage]: x1, x2, y1, y2 */
    private val state = Array(2) { Array(STAGES.size) { FloatArray(4) } }
    /** Frames into the current 16-frame block. */
    private var blockPos = 0
    /** Start from zero at the next frame, whatever [process] is told. */
    private var fresh = true

    /** The source went quiet: the next frame starts a new block. */
    fun startNewBlock() { blockPos = 0; fresh = true }

    /** [data] signed-16 LE, L/R interleaved; returns the filtered frames, same length. [restart] every 16 frames as Sony. */
    fun process(data: ByteArray, restart: Boolean = true): ByteArray
    {
        val out = ByteArray(data.size)
        var i = 0
        while(i + 3 < data.size)
        {
            if(fresh || (restart && blockPos == 0)) for(channel in state) for(stage in channel) stage.fill(0.0f)
            fresh = false
            blockPos = (blockPos + 1) % BLOCK_FRAMES
            for(c in 0..1)
            {
                val o = i + c * 2
                val s = ((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)).toShort().toInt()
                val v = frame(c, s)
                out[o] = (v and 0xFF).toByte(); out[o + 1] = ((v shr 8) and 0xFF).toByte()
            }
            i += 4
        }
        return out
    }

    /** [process] with all 16 steps of each frame, for a pad that takes 48 kHz (on a cable): stereo samples, times [gain]. */
    fun process48k(data: ByteArray, gain: Double): ShortArray
    {
        val frames = data.size / 4
        val out = ShortArray(frames * UPSAMPLE * 2)
        if(fresh) for(channel in state) for(stage in channel) stage.fill(0.0f)
        fresh = false
        for(f in 0 until frames) for(c in 0..1)
        {
            val o = f * 4 + c * 2
            val s = ((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)).toShort().toInt()
            for(k in 0 until UPSAMPLE)
            {
                var v = if(k == 0) s else 0
                for(st in STAGES.indices) v = stage(c, st, v)
                out[(f * UPSAMPLE + k) * 2 + c] = (v * gain).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    /** One lane sample through the zero-stuffed 48 kHz chain; the value at its own (first) position. */
    private fun frame(c: Int, sample: Int): Int
    {
        var picked = 0
        for(k in 0 until UPSAMPLE)
        {
            var v = if(k == 0) sample else 0
            for(st in STAGES.indices) v = stage(c, st, v)
            if(k == 0) picked = v
        }
        return picked
    }

    private fun stage(c: Int, st: Int, sample: Int): Int
    {
        val q = STAGES[st]; val s = state[c][st]
        val x = sample * LOAD
        val y = q[0] * x + q[1] * s[0] + q[2] * s[1] + q[3] * s[2] + q[4] * s[3]
        s[1] = s[0]; s[0] = x; s[3] = s[2]; s[2] = y
        return (y.coerceIn(-1.0f, 1.0f) * 32767.0f).toInt()
    }
}
