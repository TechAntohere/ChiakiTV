package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metallic.chiaki.stream.ControllerTests
import com.metallic.chiaki.stream.DualSenseBtStreamFeedback
import com.metallic.chiaki.stream.DualSenseStreamAudioRouter
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Party voice on the controller speaker: the members' voices play from player 1's DualSense instead of this device
 * (for a tablet or TV box with its own mic). In a stream they're mixed with the game's controller-speaker sound; on
 * Home a pad engine is opened for it, the way the volume click does.
 *
 * Each remote voice track gets a sink (WebRTC hands it the decoded audio before the track's volume is applied) and its
 * volume set to 0, so it stops playing here. Off, or with headphones anywhere (Bluetooth or wired on this device, or in
 * the controller's jack), the tracks play here again at full volume and nothing goes to the pad.
 */
object VoiceOnPad {
    private const val TAG = "VoiceOnPad"
    private const val PREFS = "party_voice"
    private const val KEY = "voice_on_pad"
    private const val RATE = 48000
    /** no voice audio for this long: the pad is let go (its carrier stops, a Home engine closes) */
    private const val IDLE_MS = 3000L
    /** each member's buffer: past this (another member's audio stalled), its oldest audio goes */
    private const val MAX_BUFFER_FRAMES = RATE / 5

    var enabled by mutableStateOf(false)
        private set

    private var app: Context? = null

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        enabled = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun set(context: Context, on: Boolean) {
        init(context)
        enabled = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        Log.i(TAG, "voice on the controller speaker ${if (on) "on" else "off"}")
        applyRoute()
    }

    /** Headphones in use: Bluetooth or wired on this device, or plugged into a controller. The option is hidden then. */
    fun headphones(): Boolean {
        if (AudioDevices.btHeadphones || DualSenseBtStreamFeedback.anyJackPlugged) return true
        val am = app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        }.getOrDefault(false)
    }

    /** A DualSense is connected to send the voice to. */
    fun padConnected(): Boolean = com.metallic.chiaki.dualsense.DualSenseUsb.holds || app?.let { runCatching { com.metallic.chiaki.stream.DualSenseAddresses.connected(it).isNotEmpty() }.getOrDefault(false) } ?: false

    private fun active(): Boolean = enabled && !headphones() && padConnected()

    // ---------------- the voice tracks ----------------

    /** One member's voice: its sink and the audio it has handed over, waiting to be mixed with the others'. */
    private class Source(val track: AudioTrack) : AudioTrackSink {
        val buf = ShortArray(MAX_BUFFER_FRAMES * 2)
        var start = 0; var count = 0
        var lastMs = 0L
        var resamplePos = 0.0
        override fun onData(data: ByteBuffer, bits: Int, rate: Int, channels: Int, frames: Int, captureMs: Long) {
            if (bits != 16 || channels <= 0 || frames <= 0 || rate <= 0) return
            onPcm(this, data, rate, channels, frames)
        }
    }

    private val lock = Any()
    private val sources = ArrayList<Source>()
    @Volatile private var routedToPad = false
    @Volatile private var lastPcmMs = 0L
    @Volatile private var holding = false
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "VoiceOnPad").apply { isDaemon = true } }

    /** A member's voice track arrived (direct or over the bridge). */
    fun attach(track: AudioTrack?) {
        track ?: return
        val s = Source(track)
        synchronized(lock) {
            if (sources.any { it.track === track }) return
            runCatching { track.addSink(s) }.onFailure { Log.w(TAG, "sink not added: ${it.javaClass.simpleName}"); return }
            sources.add(s)
        }
        setVolume(s, if (routedToPad) 0.0 else 1.0)
        ensureWatchdog()
    }

    /** The party is gone: every track with it (their connections close them). */
    fun detachAll() {
        synchronized(lock) { sources.clear() }
        release()
    }

    private fun setVolume(s: Source, v: Double) {
        if (runCatching { s.track.setVolume(v) }.isFailure) synchronized(lock) { sources.remove(s) }
    }

    /** On / off / headphones changed: where the voices play now. */
    fun applyRoute() {
        val pad = active()
        if (pad == routedToPad) return
        routedToPad = pad
        Log.i(TAG, if (pad) "voices go to the controller speaker" else "voices play on this device")
        synchronized(lock) { sources.toList() }.forEach { setVolume(it, if (pad) 0.0 else 1.0) }
        if (!pad) release()
    }

    private fun onPcm(s: Source, data: ByteBuffer, rate: Int, channels: Int, frames: Int) {
        if (!routedToPad) return
        val now = SystemClock.uptimeMillis()
        val mixed: ShortArray?
        val mixedFrames: Int
        synchronized(lock) {
            s.lastMs = now
            val bb = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val base = bb.position()
            // to 48 kHz stereo (Opus decodes at 48000: the step is then exactly 1)
            val step = rate.toDouble() / RATE
            var pos = s.resamplePos
            while (pos < frames) {
                val i = pos.toInt()
                val l = bb.getShort(base + (i * channels) * 2)
                val r = if (channels > 1) bb.getShort(base + (i * channels + 1) * 2) else l
                if (s.count == MAX_BUFFER_FRAMES) { s.start = (s.start + 1) % MAX_BUFFER_FRAMES; s.count-- }
                val w = (s.start + s.count) % MAX_BUFFER_FRAMES
                s.buf[w * 2] = l; s.buf[w * 2 + 1] = r
                s.count++
                pos += step
            }
            s.resamplePos = pos - frames
            // mix what every member still talking has: one member waits for the others' audio of the same moment
            val live = sources.filter { now - it.lastMs < 200 }
            mixedFrames = live.minOfOrNull { it.count } ?: 0
            if (mixedFrames == 0) return
            val out = IntArray(mixedFrames * 2)
            for (src in live) {
                for (f in 0 until mixedFrames) {
                    val r = (src.start + f) % MAX_BUFFER_FRAMES
                    out[f * 2] = out[f * 2] + src.buf[r * 2]; out[f * 2 + 1] = out[f * 2 + 1] + src.buf[r * 2 + 1]
                }
                src.start = (src.start + mixedFrames) % MAX_BUFFER_FRAMES; src.count -= mixedFrames
            }
            mixed = ShortArray(out.size) { out[it].coerceIn(-32768, 32767).toShort() }
        }
        lastPcmMs = now
        if (!holding) hold()
        DualSenseStreamAudioRouter.onVoicePcm(mixed!!, mixedFrames)
    }

    /** Home: an engine for player 1's pad stays open while voices play (a stream's own engine is used as it is). */
    private fun hold() {
        holding = true
        val ctx = app ?: return
        worker.execute { runCatching { ControllerTests.holdForVoice(ctx, true) }.onFailure { Log.w(TAG, "no pad engine: ${it.javaClass.simpleName}") } }
        Log.i(TAG, "voice audio reaches the controller")
    }

    private fun release() {
        DualSenseStreamAudioRouter.stopVoice()
        if (!holding) return
        holding = false
        val ctx = app ?: return
        worker.execute { runCatching { ControllerTests.holdForVoice(ctx, false) } }
    }

    @Volatile private var watchdog: Thread? = null
    /** Lets the pad go once the voices stop coming, and follows headphones coming and going. */
    private fun ensureWatchdog() {
        if (watchdog?.isAlive == true) return
        watchdog = Thread {
            while (true) {
                SystemClock.sleep(1000)
                runCatching {
                    applyRoute()
                    if (holding && SystemClock.uptimeMillis() - lastPcmMs > IDLE_MS) release()
                }
                if (synchronized(lock) { sources.isEmpty() } && !holding) break
            }
        }.apply { isDaemon = true; name = "VoiceOnPadWatch"; start() }
    }
}
