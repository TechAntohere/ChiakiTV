package com.metallic.chiaki.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.metallic.chiaki.dualsense.DualSenseUsb
import kotlin.math.abs

/**
 * Debug "Controller mic: hear yourself": what the wired DualSense's microphone picks up, played live. Through headphones in
 * the controller's jack when there are some, else through this device. It's the same sound the stream and the party get.
 */
internal object WiredMicTest {
    private const val RATE = 48_000
    private const val BLOCK = 480   // 10 ms
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var run: Any? = null

    /** [say]: how it's going, for the row; [ended]: it stopped by itself. Both on the main thread. */
    fun start(say: (String) -> Unit, ended: () -> Unit) {
        val me = Any(); run = me
        Thread({ play(me, say); main.post { if (run === me) { run = null; ended() } } }, "WiredMicTest").start()
    }

    fun stop() { run = null }

    private fun play(me: Any, say: (String) -> Unit) {
        fun tell(s: String) { main.post { if (run === me) say(s) } }
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT), BLOCK * 4 * 4))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build().also { it.play() }
        }.onFailure { Log.w("WiredMicTest", "no player", it) }.getOrNull()
        val mono = ShortArray(BLOCK); val stereo = ShortArray(BLOCK * 2)
        var heard = SystemClock.elapsedRealtime(); var told = 0L; var peak = 0; var top = 0; var blocks = 0L
        try {
            while (run === me) {
                val got = DualSenseUsb.readMic(DualSenseUsb.MIC_TEST, mono, 20)
                val now = SystemClock.elapsedRealtime()
                if (got <= 0) {
                    // (the pad changes hands between Home and a stream: a moment without it is fine)
                    if (now - heard > 3000) { tell(if (DualSenseUsb.holds) "The controller sends no microphone sound" else "Plug a DualSense in with a USB cable first"); break }
                    if (got < 0) SystemClock.sleep(20)
                    continue
                }
                heard = now; blocks++
                for (i in 0 until got) { val s = mono[i]; stereo[i * 2] = s; stereo[i * 2 + 1] = s; peak = maxOf(peak, abs(s.toInt())) }
                val jack = DualSenseUsb.headphonesPlugged
                if (jack) DualSenseUsb.voice(stereo, got)
                else track?.write(stereo, 0, got * 2, AudioTrack.WRITE_NON_BLOCKING)
                if (now - told >= 300) {
                    top = maxOf(top, peak)
                    tell(if (DualSenseUsb.muted) "Muted: press the controller's mute button"
                        else "Playing through ${if (jack) "the controller's headphones" else "this device"} · level ${peak * 100 / 32768}%")
                    told = now; peak = 0
                }
            }
        } finally {
            runCatching { track?.release() }
            Log.w("WiredMicTest", "ended: $blocks blocks of 10 ms, loudest ${maxOf(top, peak) * 100 / 32768}%")
        }
    }
}
