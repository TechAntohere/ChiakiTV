package com.metallic.chiaki.cloudpadui.data

import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A PS5 menu music file (snd0.at9: RIFF/WAVE, ATRAC9) to PCM, through LibAtrac9 (native, MIT). Its fmt chunk carries the
 * 4 configuration bytes at 0x2C; its fact chunk the sample count and the encoder delay, cut off the front.
 */
object Atrac9 {
    class Pcm(val samples: ShortArray, val channels: Int, val rate: Int)

    init { System.loadLibrary("chiaki-jni") }

    @JvmStatic private external fun decodeNative(config: ByteArray, data: ByteArray): ShortArray?

    fun decodeFile(f: File): Pcm? = runCatching { decode(f.readBytes()) }.getOrElse { Log.w("Atrac9", "decode: ${it.message}"); null }

    fun decode(b: ByteArray): Pcm? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        if (b.size < 12 || bb.getInt(0) != 0x46464952 || bb.getInt(8) != 0x45564157) return null   // "RIFF" .. "WAVE"
        var o = 12
        var channels = 0; var rate = 0; var config: ByteArray? = null
        var samples = -1; var delay = 0
        var data: ByteArray? = null
        while (o + 8 <= b.size) {
            val id = bb.getInt(o); val size = bb.getInt(o + 4)
            val body = o + 8
            if (size < 0 || body + size > b.size) break
            when (id) {
                0x20746D66 -> {                                   // "fmt "
                    channels = bb.getShort(body + 2).toInt(); rate = bb.getInt(body + 4)
                    if (size >= 0x30) config = b.copyOfRange(body + 0x2C, body + 0x30)
                }
                0x74636166 -> {                                   // "fact": samples, overlap, encoder delay
                    samples = bb.getInt(body)
                    if (size >= 12) delay = bb.getInt(body + 8)
                }
                0x61746164 -> data = b.copyOfRange(body, body + size)   // "data"
            }
            o = body + size + (size and 1)
        }
        val cfg = config ?: return null
        val pcm = decodeNative(cfg, data ?: return null) ?: return null
        if (channels !in 1..2 || rate <= 0) return null
        // the real samples: past the encoder's delay, up to the count it wrote
        val start = (delay * channels).coerceIn(0, pcm.size)
        val end = if (samples > 0) minOf(pcm.size, start + samples * channels) else pcm.size
        return Pcm(pcm.copyOfRange(start, end), channels, rate)
    }
}
