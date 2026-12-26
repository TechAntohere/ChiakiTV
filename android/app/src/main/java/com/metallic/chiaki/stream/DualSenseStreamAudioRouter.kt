// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.util.Log
import com.metallic.chiaki.lib.OpusEncoder
import com.metallic.chiaki.dualsense.DualSenseBtReportBuilder
import com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio

/**
 * Routes decoded stream audio into the DualSense BT audio path.
 *
 * Two kinds of source, each encoded on its own lane (an Opus encoder keeps state, so lanes never share one):
 *  - the console's pad-speaker channels, one per player (Takion audio types 6..9 = pads 0..3). A lane's frames go
 *    only to that player's controller.
 *  - the stream's main mix while a headphone jack is plugged in ([setMainMixMirror]; the tablet is muted natively).
 *    Its frames go to every controller, and each plays them only through its own plugged jack.
 *
 * This is intentionally separate from [ControllerSystemAudioService]: MediaProjection mirrors Android system audio,
 * while this router carries the stream's own audio.
 */
object DualSenseStreamAudioRouter {
    private const val SAMPLE_RATE = DualSenseBtSpeakerAudio.SAMPLE_RATE
    private const val SOURCE_SAMPLES_PER_CHANNEL = 512
    private const val SOURCE_INTERLEAVED = SOURCE_SAMPLES_PER_CHANNEL * 2
    private const val OUTPUT_SAMPLES_PER_CHANNEL = DualSenseBtSpeakerAudio.SAMPLES_PER_CHANNEL_PER_FRAME
    private const val OUTPUT_INTERLEAVED = DualSenseBtSpeakerAudio.SAMPLES_PER_FRAME_INTERLEAVED
    /** Lane id of the shared main mix (pad lanes are 0..3). */
    private const val MAIN = ControllerSpeakerBus.ALL_PADS
    private const val PADS = 4

    @Volatile
    private var enabled = false
    @Volatile
    private var padSpeakerSourceActive = false
    /** 2+ DualSenses in the stream: the controller audio path is on from the start (see [primeForMultiPad]). */
    @Volatile
    private var multiPadPrimed = false
    @Volatile
    private var mainMixMirror = false
    /** Bluetooth headphones on this device: player 1's pad-speaker channel is ignored, as with a jack */
    @Volatile
    private var playerOneBtHeadphones = false

    private val lock = Any()

    /** One source's accumulate -> resample -> volume -> Opus chain. */
    private class Lane(val pad: Int) {
        val accumulator = ShortArray(SOURCE_INTERLEAVED)
        var accumulatedFrames = 0
        val pcmFrame = ShortArray(OUTPUT_INTERLEAVED)
        val opusOut = ByteArray(DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
        val resampler = PolyphaseResampler()
        var encoder: OpusEncoder? = null

        fun ensureEncoder(): OpusEncoder {
            val existing = encoder
            if(existing != null && existing.isValid)
                return existing
            return OpusEncoder(SAMPLE_RATE, 2).also { encoder = it }
        }

        fun reset() {
            accumulatedFrames = 0
            encoder?.reset()
            resampler.reset()
        }
    }

    private val mainLane = Lane(MAIN)
    private val padLanes = Array(PADS) { Lane(it) }

    fun setEnabled(value: Boolean) {
        synchronized(lock) {
            if(enabled == value)
                return
            enabled = value
            mainLane.accumulatedFrames = 0
            padLanes.forEach { it.accumulatedFrames = 0 }
            ControllerSpeakerBus.flush()
            if(value) {
                ControllerSpeakerBus.enabled = true
                writeSilenceFrameLocked()
            } else {
                mainLane.reset()
                padLanes.forEach { it.reset() }
                if(!ControllerSystemAudioService.isRunning)
                    ControllerSpeakerBus.enabled = false
            }
        }
    }

    fun isEnabled(): Boolean = enabled

    /**
     * Two or more DualSenses: switch the controller audio path on at stream start instead of on the console's first
     * pad-speaker frame. Until then the pads could only stream one-frame 0x36 keepalives - 188 reports/s for two pads,
     * past what the TV's Bluetooth service manages (~130-160/s), so player 1 stuttered right after joining (2026-10-23
     * log: carriers=469 x39=0, late up to 10). On, every pad streams 0x39 carrying silence from the first second.
     */
    fun primeForMultiPad(on: Boolean) {
        synchronized(lock) {
            if(multiPadPrimed == on)
                return
            multiPadPrimed = on
            Log.i("DualSenseStreamAudio", "multi-pad controller audio path ${if(on) "primed" else "released"}")
        }
        setEnabled(on || mainMixMirror || padSpeakerSourceActive || voiceActive)
    }

    /**
     * Headphone jack: while any DualSense has headphones plugged in, the stream's main mix (muted on the tablet by
     * the native side) is encoded here for the controllers; every pad with a plugged jack plays the same mix.
     */
    fun setMainMixMirror(on: Boolean) {
        synchronized(lock) {
            if(mainMixMirror == on)
                return
            mainMixMirror = on
        }
        setEnabled(on || padSpeakerSourceActive || multiPadPrimed || voiceActive)
    }

    /**
     * Bluetooth headphones connected or gone (the console is told "headphones" for player 1, as with a jack). Like a
     * jack, player 1's pad-speaker channel is then ignored: the console keeps sending it (silence too), and every frame
     * kept the pad's audio carrier going (~94 reports/s on the same Bluetooth radio as the headphones). Without it the
     * carrier stops 2 s later, unless haptics need it.
     */
    fun setPlayerOneBtHeadphones(on: Boolean) {
        synchronized(lock) {
            if(playerOneBtHeadphones == on)
                return
            playerOneBtHeadphones = on
            padLanes[0].accumulatedFrames = 0
        }
        Log.i("DualSenseStreamAudio", "player 1 pad-speaker channel ${if(on) "ignored (Bluetooth headphones)" else "played again"}")
        // the audio path goes off with it (another player's channel switches it back on with its next frame)
        if(on) stopPadSpeakerSource()
    }

    /** The console's controller-speaker channel for player [pad] (0..3): goes to that player's controller only. */
    fun onPadSpeakerPcmFrame(data: ByteArray, channels: Int, sampleRate: Int, pad: Int = 0) {
        // the main mix owns the controller audio while a jack is plugged in; Bluetooth headphones take player 1's
        if(mainMixMirror || pad !in 0 until PADS || (pad == 0 && playerOneBtHeadphones))
            return
        if(pad == 0 && com.metallic.chiaki.dualsense.DualSenseUsb.speaker(data, channels))
            return
        if(!padSpeakerSourceActive) {
            synchronized(lock) {
                if(!padSpeakerSourceActive) {
                    padSpeakerSourceActive = true
                    Log.i("DualSenseStreamAudio", "Real pad-speaker lane active: ${channels}ch @ ${sampleRate}Hz (pad $pad)")
                }
            }
            setEnabled(true)
        }
        noteBurstLocked(pad)
        feed(padLanes[pad], data, channels, sampleRate)
    }

    // Diagnostics (one sound heard starting on one pad and ending on the other): log when a player's channel starts a
    // sound, and how long ago the other channels last had a frame. A start right after another channel's last frame =
    // the console handed one sound from one player's channel to the other's.
    private val lastPadFrameMs = LongArray(PADS)
    private val burstStartMs = LongArray(PADS)
    private fun noteBurstLocked(pad: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPadFrameMs[pad] > 150L) {
            val others = (0 until PADS).filter { it != pad && lastPadFrameMs[it] != 0L }.joinToString { p ->
                "pad$p last ${now - lastPadFrameMs[p]} ms ago (burst ${lastPadFrameMs[p] - burstStartMs[p]} ms)"
            }
            Log.i("SPKBURST", "pad $pad starts a sound" + if (others.isNotEmpty()) "; $others" else "")
            burstStartMs[pad] = now
        }
        lastPadFrameMs[pad] = now
    }

    fun stopPadSpeakerSource() {
        synchronized(lock) {
            padSpeakerSourceActive = false
        }
        setEnabled(mainMixMirror || multiPadPrimed || voiceActive)
    }

    // ---- party voice (VoiceOnPad) on player 1's controller speaker ----
    @Volatile
    private var voiceActive = false
    /** voice waiting to be mixed into player 1's next game sound frame (stereo 48 kHz), while the game has one going */
    private val voiceFifo = ShortArray(SAMPLE_RATE / 5 * 2)
    private var voiceStart = 0
    private var voiceCount = 0

    /** Mixed party voice, 48 kHz stereo: with the console's sound for player 1 when it plays, on its own otherwise. */
    fun onVoicePcm(pcm: ShortArray, frames: Int) {
        if(mainMixMirror || playerOneBtHeadphones)
            return
        if(com.metallic.chiaki.dualsense.DualSenseUsb.voice(pcm, frames))
            return
        if(!voiceActive) {
            voiceActive = true
            Log.i("DualSenseStreamAudio", "party voice on player 1's controller speaker")
        }
        if(!enabled)
            setEnabled(true)
        val gameOnPadZero = padSpeakerSourceActive && android.os.SystemClock.uptimeMillis() - lastPadFrameMs[0] < 120L
        if(!gameOnPadZero) {
            synchronized(lock) { voiceCount = 0 }
            val bytes = ByteArray(frames * 4)
            for(i in 0 until frames * 2) {
                bytes[i * 2] = pcm[i].toInt().toByte()
                bytes[i * 2 + 1] = (pcm[i].toInt() shr 8).toByte()
            }
            feed(padLanes[0], bytes, 2, SAMPLE_RATE)
            return
        }
        synchronized(lock) {
            val cap = voiceFifo.size / 2
            for(f in 0 until frames) {
                if(voiceCount == cap) { voiceStart = (voiceStart + 1) % cap; voiceCount-- }
                val w = (voiceStart + voiceCount) % cap
                voiceFifo[w * 2] = pcm[f * 2]; voiceFifo[w * 2 + 1] = pcm[f * 2 + 1]
                voiceCount++
            }
        }
    }

    /** The voice stopped (or went back to the device). */
    fun stopVoice() {
        if(!voiceActive)
            return
        voiceActive = false
        synchronized(lock) { voiceCount = 0 }
        setEnabled(mainMixMirror || multiPadPrimed || padSpeakerSourceActive)
    }

    /** Player 1's game frame about to be encoded: the waiting voice is added in (lock held). */
    private fun mixVoiceLocked(lane: Lane) {
        if(lane.pad != 0 || voiceCount == 0)
            return
        val cap = voiceFifo.size / 2
        val n = minOf(voiceCount, SOURCE_SAMPLES_PER_CHANNEL)
        for(f in 0 until n) {
            val r = (voiceStart + f) % cap
            lane.accumulator[f * 2] = (lane.accumulator[f * 2] + voiceFifo[r * 2]).coerceIn(-32768, 32767).toShort()
            lane.accumulator[f * 2 + 1] = (lane.accumulator[f * 2 + 1] + voiceFifo[r * 2 + 1]).coerceIn(-32768, 32767).toShort()
        }
        voiceStart = (voiceStart + n) % cap
        voiceCount -= n
    }

    /** The stream's main mix (headphone-jack mirror). */
    fun onPcmFrame(data: ByteArray, channels: Int, sampleRate: Int) {
        com.metallic.chiaki.dualsense.DualSenseUsb.mainMix(data, channels)
        feed(mainLane, data, channels, sampleRate)
    }

    private fun feed(lane: Lane, data: ByteArray, channels: Int, sampleRate: Int) {
        if(!enabled || data.isEmpty() || sampleRate != SAMPLE_RATE || channels <= 0)
            return

        synchronized(lock) {
            if(!enabled)
                return
            val bytesPerSourceFrame = channels * 2
            var offset = 0
            while(offset + bytesPerSourceFrame <= data.size) {
                val left = readS16Le(data, offset)
                val right = if(channels > 1) readS16Le(data, offset + 2) else left
                val dst = lane.accumulatedFrames * 2
                lane.accumulator[dst] = left
                lane.accumulator[dst + 1] = right
                lane.accumulatedFrames++
                offset += bytesPerSourceFrame

                if(lane.accumulatedFrames >= SOURCE_SAMPLES_PER_CHANNEL) {
                    encodeLocked(lane)
                    lane.accumulatedFrames = 0
                }
            }
        }
    }

    private fun writeSilenceFrameLocked() {
        val enc = mainLane.ensureEncoder()
        val out = ByteArray(DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
        val bytes = enc.encode(ShortArray(OUTPUT_INTERLEAVED), OUTPUT_SAMPLES_PER_CHANNEL, out, out.size)
        // Must be a full hard-CBR packet; zero-padding a short one back up to
        // 200 bytes yields a frame the firmware decoder mishandles, defeating
        // the point of having a real silence frame. See TechAntohere/Senshi#1.
        if(bytes == DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
            ControllerSpeakerBus.setSilenceFrame(out.copyOf(bytes))
        enc.reset()  // the silence frame must not leave state in the main lane's encoder
    }

    private fun encodeLocked(lane: Lane) {
        mixVoiceLocked(lane)
        val pcmFrame = lane.pcmFrame
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.polyphaseResampler)
            lane.resampler.process(lane.accumulator, pcmFrame)
        else
            downsample512to480Stereo(lane.accumulator, pcmFrame)

        // the jack's main mix uses the headphone volume, a pad-speaker channel the speaker volume
        // (this runs outside any pad engine's report context, so not headphoneMode)
        // per controller: a player's speaker channel at that player's pad volume; the shared jack mix at the loudest
        // pad's headphone volume (the others lower it with their own volume byte)
        val fanOut = DualSenseFeedbackFanOut.active
        val volume = (if(lane.pad == MAIN)
            fanOut?.loudestHeadphoneVolume() ?: DualSenseBtReportBuilder.headphoneVolumePercent
        else
            fanOut?.speakerVolumeForSlot(lane.pad) ?: DualSenseBtReportBuilder.speakerVolumePercent).coerceIn(0, 100)
        if(volume < 100) {
            val gain = volume / 100f
            for(i in pcmFrame.indices)
                pcmFrame[i] = (pcmFrame[i] * gain).toInt().toShort()
        }

        // Controller jack mode wants true stereo: Opus Ch0 -> L, Ch1 -> R.
        val enc = lane.ensureEncoder()
        val bytes = enc.encode(pcmFrame, OUTPUT_SAMPLES_PER_CHANNEL, lane.opusOut, lane.opusOut.size)
        val opus = if(bytes > 0)
            lane.opusOut.copyOf(bytes).copyOf(DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
        else
            ByteArray(DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
        ControllerSpeakerBus.onSpeakerFrame(opus, lane.pad)
    }

    private fun downsample512to480Stereo(input: ShortArray, output: ShortArray) {
        val outFrames = output.size / 2
        val inFrames = input.size / 2
        for(outIdx in 0 until outFrames) {
            val srcPos = outIdx.toDouble() * inFrames / outFrames
            val lo = srcPos.toInt().coerceAtMost(inFrames - 1)
            val hi = (lo + 1).coerceAtMost(inFrames - 1)
            val frac = (srcPos - lo).toFloat()
            output[outIdx * 2] =
                (input[lo * 2] + frac * (input[hi * 2] - input[lo * 2])).toInt().toShort()
            output[outIdx * 2 + 1] =
                (input[lo * 2 + 1] + frac * (input[hi * 2 + 1] - input[lo * 2 + 1])).toInt().toShort()
        }
    }

    private fun readS16Le(data: ByteArray, offset: Int): Short {
        val lo = data[offset].toInt() and 0xFF
        val hi = data[offset + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }
}
