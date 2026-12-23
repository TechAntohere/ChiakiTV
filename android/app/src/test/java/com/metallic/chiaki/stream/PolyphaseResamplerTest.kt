package com.metallic.chiaki.stream

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class PolyphaseResamplerTest
{
    /** Feeds [blocks] consecutive 512-frame blocks of a [hz] sine at 48 kHz; returns all 480-frame outputs (left channel). */
    private fun run(hz: Double, blocks: Int, amplitude: Double = 10000.0): DoubleArray
    {
        val r = PolyphaseResampler()
        val input = ShortArray(PolyphaseResampler.INPUT_FRAMES * 2)
        val output = ShortArray(PolyphaseResampler.OUTPUT_FRAMES * 2)
        val out = DoubleArray(blocks * PolyphaseResampler.OUTPUT_FRAMES)
        var n = 0L
        for(b in 0 until blocks)
        {
            for(i in 0 until PolyphaseResampler.INPUT_FRAMES)
            {
                val v = (amplitude * sin(2 * PI * hz * n / 48000.0)).toInt().toShort()
                input[i * 2] = v; input[i * 2 + 1] = v
                n++
            }
            r.process(input, output)
            for(i in 0 until PolyphaseResampler.OUTPUT_FRAMES)
                out[b * PolyphaseResampler.OUTPUT_FRAMES + i] = output[i * 2].toDouble()
        }
        return out
    }

    private fun rms(x: DoubleArray, from: Int) = sqrt(x.drop(from).sumOf { it * it } / (x.size - from))

    @Test fun passbandGainIsUnity()
    {
        val out = run(1000.0, 20)
        val gainDb = 20 * log10(rms(out, 480) / (10000.0 / sqrt(2.0)))
        assertTrue("1 kHz gain $gainDb dB", abs(gainDb) < 0.2)
    }

    @Test fun blocksJoinWithoutDiscontinuity()
    {
        // a 1 kHz sine at 45 kHz moves at most 2*pi*1000/45000*A per sample; a block-edge glitch would exceed it
        val out = run(1000.0, 20)
        val maxStep = 2 * PI * 1000.0 / 45000.0 * 10000.0 * 1.05
        for(i in 481 until out.size)
            assertTrue("step ${abs(out[i] - out[i - 1])} at $i", abs(out[i] - out[i - 1]) <= maxStep)
    }

    @Test fun aboveOutputNyquistIsRejected()
    {
        // 23.5 kHz can't exist at 45 kHz: linear interpolation folded it back to 21.5 kHz almost unattenuated
        val out = run(23500.0, 20)
        val rejectionDb = 20 * log10(rms(out, 480) / (10000.0 / sqrt(2.0)))
        assertTrue("23.5 kHz leaks at $rejectionDb dB", rejectionDb < -40.0)
    }
}
