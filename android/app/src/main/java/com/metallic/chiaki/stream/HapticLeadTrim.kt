package com.metallic.chiaki.stream

/**
 * Shortens haptics that wait too long (a Wi-Fi burst after a stall): the pauses first ([cutPauses]), then the quietest
 * stretch ([cutQuietest]). The queue ends just as short as when its oldest part was dropped, so nothing plays later.
 * The oldest part was often the hit of a footstep: 4 of 54 of Astro Bot's lost their start in 18 s (2026-12-22).
 */
object HapticLeadTrim
{
    /** Below this both of Sony's 8-bit conversion and ours give (nearly) nothing: x * 127 / 32768 truncated is 0. */
    private const val QUIET = 259
    /** Only a run this long is a pause: the holes inside the console's effects are 8 to 11 frames and must stay. */
    private const val PAUSE_FRAMES = 32
    /** What stays of a pause, so two effects never touch. */
    private const val KEEP_FRAMES = 16
    private const val FRAME_BYTES = 4
    /** The two sides of a cut run into each other over this long (4 ms), so it isn't felt as a click. */
    private const val BLEND_FRAMES = 12

    /** Takes up to [excess] frames out of the pauses in [buf]'s first [frames] frames, oldest first; the frames left. */
    fun cutPauses(buf: ByteArray, frames: Int, excess: Int): Int
    {
        var need = excess
        var read = 0
        var write = 0
        while(read < frames)
        {
            var end = read
            while(end < frames && quiet(buf, end)) end++
            val run = end - read
            val cut = if(run >= PAUSE_FRAMES) minOf(need, run - KEEP_FRAMES) else 0
            need -= cut
            // the pause (less what was cut), then the sounding frame that ended it
            val from = read + cut
            val keep = (if(end < frames) end + 1 else end) - from
            if(from != write) System.arraycopy(buf, from * FRAME_BYTES, buf, write * FRAME_BYTES, keep * FRAME_BYTES)
            write += keep
            read = from + keep
        }
        return write
    }

    /** Takes [cut] frames out of [buf]'s first [frames] where the least is felt: a fading tail, not a hit; the frames left. */
    fun cutQuietest(buf: ByteArray, frames: Int, cut: Int): Int
    {
        if(cut <= 0) return frames
        if(cut >= frames) return 0
        var sum = 0L
        for(f in 0 until cut) sum += level(buf, f)
        var best = sum
        var at = 0
        for(f in cut until frames)
        {
            sum += level(buf, f) - level(buf, f - cut)
            if(sum < best) { best = sum; at = f - cut + 1 }
        }
        // [at, at + cut) goes: what came before it fades into what follows it
        val blend = minOf(BLEND_FRAMES, at)
        for(k in 0 until blend) for(ch in 0..1)
        {
            val o = (at - blend + k) * FRAME_BYTES + ch * 2
            val a = sample(buf, o)
            val b = sample(buf, o + cut * FRAME_BYTES)
            val v = a + (b - a) * (k + 1) / (blend + 1)
            buf[o] = v.toByte()
            buf[o + 1] = (v shr 8).toByte()
        }
        System.arraycopy(buf, (at + cut) * FRAME_BYTES, buf, at * FRAME_BYTES, (frames - at - cut) * FRAME_BYTES)
        return frames - cut
    }

    private fun sample(buf: ByteArray, o: Int): Int = (buf[o].toInt() and 0xFF) or (buf[o + 1].toInt() shl 8)

    private fun level(buf: ByteArray, frame: Int): Int =
        kotlin.math.abs(sample(buf, frame * FRAME_BYTES)) + kotlin.math.abs(sample(buf, frame * FRAME_BYTES + 2))

    private fun quiet(buf: ByteArray, frame: Int): Boolean
    {
        for(o in frame * FRAME_BYTES..frame * FRAME_BYTES + 2 step 2)
        {
            val v = sample(buf, o)
            if(v >= QUIET || v <= -QUIET) return false
        }
        return true
    }
}
