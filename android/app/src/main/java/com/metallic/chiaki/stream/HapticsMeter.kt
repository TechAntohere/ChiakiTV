package com.metallic.chiaki.stream

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * What the HD haptics carry, for one pad's engine: the console's 3 kHz stereo signed-16 lane as it arrives, and the
 * signed-8 bytes we send the controller. Debug only: it decides why an effect feels heavier than on a PS5.
 *
 * - [summary] (once per DSHapticsDiag line, 5 s): level, how much detail the 16 -> 8 bit step erases, where the energy
 *   sits (below ~100 Hz or above), and how many samples are exact multiples of 256. A lane made of the console's own
 *   8-bit bytes widened x256 shows ~100% there; Sony's x127 truncation then maps every sample one step too low
 *   (+-1 to 0), which erases the finest texture and leaves the big low hits.
 * - [requestRecording]: the next [RECORD_SECONDS] of both, written raw to the app's external files dir
 *   (Android/data/<package>/files/haptics): src_*.s16 (LE, L/R interleaved, 3000 Hz) and out_*.s8 (L/R, 3000 Hz).
 */
class HapticsMeter(private val context: Context, private val label: String)
{
    companion object
    {
        private const val TAG = "DSHapticsMeter"
        const val RECORD_SECONDS = 20
        private const val SAMPLE_RATE = 3000.0
        /** One-pole low-pass at 100 Hz: the share of energy below it is the "bass" of the effect. */
        private val LOW_ALPHA = 1.0 - exp(-2.0 * Math.PI * 100.0 / SAMPLE_RATE)
    }

    // source (signed-16), per channel sample
    private var srcSamples = 0L
    private var srcNonZero = 0L
    private var srcMultiple256 = 0L
    private var srcUnderSony = 0L     // non-zero, but |x| < 259: Sony's trunc(x * 127 / 32768) makes it 0
    private var srcUnderRound = 0L    // non-zero, but |x| < 128: rounded x / 256 makes it 0
    private var srcPeak = 0
    private var srcSumSq = 0.0
    private var srcSum = 0.0
    private var lowState = 0.0
    private var lowSumSq = 0.0
    private var monoSumSq = 0.0
    // output (signed-8), per channel sample
    private var outSamples = 0L
    private var outNonZero = 0L
    private var outPeak = 0
    private var outPacketsWithSignal = 0L
    private var outPackets = 0L

    private var recordUntilMs = 0L
    private var recordStamp = ""
    private var recSrc: ByteArrayOutputStream? = null
    private var recOut: ByteArrayOutputStream? = null

    /** Starts a recording (unless one is running). */
    @Synchronized fun requestRecording()
    {
        if(recSrc != null) return
        recordStamp = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).format(java.util.Date())
        recSrc = ByteArrayOutputStream(RECORD_SECONDS * 3000 * 4 + 4096)
        recOut = ByteArrayOutputStream(RECORD_SECONDS * 3000 * 2 + 4096)
        recordUntilMs = SystemClock.elapsedRealtime() + RECORD_SECONDS * 1000L
        Log.w(TAG, "$label: recording haptics for $RECORD_SECONDS s")
    }

    @Synchronized fun addSource(data: ByteArray, length: Int = data.size)
    {
        recSrc?.write(data, 0, length)
        var i = 0
        while(i + 3 < length)
        {
            val l = (data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)
            val r = (data[i + 2].toInt() and 0xFF) or (data[i + 3].toInt() shl 8)
            sample(l); sample(r)
            val mono = (l + r) * 0.5
            lowState += LOW_ALPHA * (mono - lowState)
            lowSumSq += lowState * lowState
            monoSumSq += mono * mono
            i += 4
        }
        finishRecordingIfDue()
    }

    private fun sample(x: Int)
    {
        srcSamples++
        if(x == 0) return
        srcNonZero++
        val a = abs(x)
        if(x and 0xFF == 0) srcMultiple256++
        if(a < 259) srcUnderSony++
        if(a < 128) srcUnderRound++
        if(a > srcPeak) srcPeak = a
        srcSumSq += x.toDouble() * x
        srcSum += x
    }

    @Synchronized fun addOutput(packet: ByteArray, length: Int)
    {
        recOut?.write(packet, 0, length)
        outPackets++
        var any = false
        for(i in 0 until length)
        {
            val v = packet[i].toInt()
            outSamples++
            if(v != 0) { outNonZero++; any = true; if(abs(v) > outPeak) outPeak = abs(v) }
        }
        if(any) outPacketsWithSignal++
        finishRecordingIfDue()
    }

    private fun finishRecordingIfDue()
    {
        val src = recSrc ?: return
        if(SystemClock.elapsedRealtime() < recordUntilMs) return
        val out = recOut
        recSrc = null; recOut = null
        val stamp = recordStamp
        // written off the haptics threads
        Thread({
            runCatching {
                val dir = File(context.getExternalFilesDir(null), "haptics").apply { mkdirs() }
                val a = File(dir, "src_${stamp}_$label.s16").apply { writeBytes(src.toByteArray()) }
                val b = File(dir, "out_${stamp}_$label.s8").apply { writeBytes(out?.toByteArray() ?: ByteArray(0)) }
                Log.w(TAG, "$label: saved ${a.absolutePath} (${a.length()} B) and ${b.name} (${b.length()} B)")
            }.onFailure { Log.w(TAG, "$label: saving the recording failed: ${it.javaClass.simpleName}") }
        }, "HapticsRecordSave").start()
    }

    /** One line for DSHapticsDiag, then the counters start over. Empty while nothing played. */
    @Synchronized fun summary(): String
    {
        // a recording whose 20 s ran out while nothing arrived is saved here (it was only checked on new data)
        finishRecordingIfDue()
        if(srcNonZero == 0L && outNonZero == 0L) { reset(); return "" }
        fun pct(n: Long, of: Long) = if(of == 0L) "-" else "${(n * 100 / of)}%"
        val rms = if(srcNonZero == 0L) 0 else sqrt(srcSumSq / srcNonZero).toInt()
        val dc = if(srcNonZero == 0L) 0 else (srcSum / srcNonZero).toInt()
        val s = " meter: src nz=$srcNonZero/$srcSamples peak=$srcPeak rms=$rms dc=$dc x256=${pct(srcMultiple256, srcNonZero)}" +
            " lostSony=${pct(srcUnderSony, srcNonZero)} lostRound=${pct(srcUnderRound, srcNonZero)}" +
            " low<100Hz=${pct((lowSumSq * 1000).toLong(), (monoSumSq * 1000).toLong())}" +
            " | out nz=$outNonZero/$outSamples peak=$outPeak live=$outPacketsWithSignal/$outPackets"
        reset()
        return s
    }

    private fun reset()
    {
        srcSamples = 0; srcNonZero = 0; srcMultiple256 = 0; srcUnderSony = 0; srcUnderRound = 0; srcPeak = 0
        srcSumSq = 0.0; srcSum = 0.0; lowSumSq = 0.0; monoSumSq = 0.0
        outSamples = 0; outNonZero = 0; outPeak = 0; outPacketsWithSignal = 0; outPackets = 0
    }
}
