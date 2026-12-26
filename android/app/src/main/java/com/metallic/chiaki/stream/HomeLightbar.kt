// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.metallic.chiaki.dualsense.DualSenseBtHidBridge
import com.metallic.chiaki.dualsense.DualSenseBtReportBuilder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The DualSense outside a stream: lightbar off, player LED on (the user's rule). Home runs no stream engine, so a pad
 * kept the colour Android's driver lights on connect (blue), or a closing stream's game colour. One plain visual
 * report through our own Bluetooth path sets both (Android's LightsManager would fight the stream writer), with the
 * player LEDs exactly as a stream shows them so a stream's first report doesn't redraw them. Sent twice, the second
 * 1.5 s later: on connect the driver lights the pad up after it appears. Skipped while a stream is running.
 * A pad with "Lightbar on Home" switched on in its controller card gets its chosen colour instead of off ([show]), or
 * cycles through the hues (Rainbow, as dualsense-tester's: resent every tick while Home is on screen), at its brightness.
 */
object HomeLightbar {
    private const val TAG = "HomeLightbar"
    private const val RESEND_AFTER_MS = 1500L
    /** A menu change sent this long ago or more lets the pad's Bluetooth proxy go (the next press reuses it till then). */
    private const val IDLE_CLOSE_MS = 3000L
    /** One full turn of the rainbow (dualsense-tester: 2 degrees every 33 ms, about 6 s). */
    private const val RAINBOW_PERIOD_MS = 6000L
    private const val RAINBOW_TICK_MS = 40L
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, TAG).apply { isDaemon = true } }

    /** Latest request per pad: a send that a newer one has replaced by the time it runs is dropped (quick presses
     *  through the colours used to queue up, each waiting out the one before). */
    private val latest = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // executor thread only: each pad's open proxy (two rainbow pads would otherwise reopen one proxy every tick), and
    // the pads cycling the rainbow
    private class Open(val bridge: DualSenseBtHidBridge, var lastUse: Long)
    private val bridges = HashMap<String, Open>()
    private val rainbows = HashMap<String, ScheduledFuture<*>>()

    /** What each pad (upper-case address) was last given on Home, for its drawing in the menu: 0xRRGGBB, with [RAINBOW] while it cycles. */
    private val given = java.util.concurrent.ConcurrentHashMap<String, Int>()
    const val RAINBOW = 1 shl 24
    fun given(address: String): Int = given[address.uppercase()] ?: 0

    /** A stream's engines are running (between their onResume and onPause). A closing stream still counts as active
     *  until its onDestroy, after Home has come back: that used to skip Home's report after every stream. */
    private fun streamOwnsPads(): Boolean = DualSenseFeedbackFanOut.active?.running == true

    /** The pad's Home look: off, its own colour, or the rainbow, at its brightness. [playerIndex]: 1-4, for its LEDs.
     *  [resend]: once more 1.5 s later, for a pad that has just connected (the driver lights it up after it appears);
     *  a change from the menu goes once. */
    fun show(context: Context, address: String, playerIndex: Int, resend: Boolean = true) {
        val prefs = com.metallic.chiaki.common.Preferences(context.applicationContext)
        val pct = prefs.padHomeLightbarBrightness(address)
        when {
            !prefs.padHomeLightbar(address) -> apply(context, address, playerIndex, 0, resend)
            prefs.padHomeLightbarRainbow(address) -> rainbow(context, address, playerIndex, pct)
            else -> apply(context, address, playerIndex, scale(prefs.padHomeLightbarColor(address), pct), resend)
        }
    }

    /** [rgb] (0xRRGGBB) on the pad at its brightness, without saving it: a custom colour while it's being typed. */
    fun preview(context: Context, address: String, playerIndex: Int, rgb: Int) {
        val pct = com.metallic.chiaki.common.Preferences(context.applicationContext).padHomeLightbarBrightness(address)
        apply(context, address, playerIndex, scale(rgb, pct), resend = false)
    }

    /** Lightbar off, player LED on (the native look). */
    fun off(context: Context, address: String, playerIndex: Int) = apply(context, address, playerIndex, 0, resend = true)

    /** Home has left the screen (a stream, another app): rainbows stop and the proxies close. Back on Home, [show]
     *  starts them again. */
    fun stopAll() {
        executor.execute {
            rainbows.values.forEach { it.cancel(false) }
            rainbows.clear()
            bridges.keys.toList().forEach { close(it) }
        }
    }

    /** The colour at [pct] % (10..100): the lightbar has no brightness byte, its LEDs follow the values. */
    private fun scale(rgb: Int, pct: Int): Int {
        if (pct >= 100) return rgb
        fun ch(v: Int) = (v * pct + 50) / 100
        return (ch(rgb shr 16 and 0xFF) shl 16) or (ch(rgb shr 8 and 0xFF) shl 8) or ch(rgb and 0xFF)
    }

    private fun apply(context: Context, address: String, playerIndex: Int, rgb: Int, resend: Boolean) {
        val app = context.applicationContext
        val gen = latest.merge(address, 1, Int::plus)!!
        fun current() = latest[address] == gen && !streamOwnsPads()
        executor.execute {
            stopRainbow(address)
            if (com.metallic.chiaki.dualsense.DualSenseUsb.address.equals(address, true)) {
                // on the cable: straight to it. A stream has its own colours there, this one shows once it is over
                if (latest[address] == gen && com.metallic.chiaki.dualsense.DualSenseUsb.homeLights(address, playerIndex, rgb)) {
                    given[address.uppercase()] = rgb
                    return@execute
                }
            }
            if (!current()) return@execute
            val b = bridgeFor(app, address)
            try {
                if (!send(b, address, playerIndex, rgb, deadlineMs = 3000L)) return@execute
                if (!resend) return@execute
                SystemClock.sleep(RESEND_AFTER_MS)
                if (current()) send(b, address, playerIndex, rgb, deadlineMs = 1000L)
            } finally {
                used(address)
            }
        }
    }

    /** The pad cycles through the hues, a report every [RAINBOW_TICK_MS], until another look, [stopAll] or a stream. */
    private fun rainbow(context: Context, address: String, playerIndex: Int, pct: Int) {
        val app = context.applicationContext
        latest.merge(address, 1, Int::plus)   // a single colour still waiting to go is dropped
        executor.execute {
            stopRainbow(address)
            if (streamOwnsPads()) return@execute
            Log.w(TAG, "lightbar rainbow at $pct %, player $playerIndex LED on …${address.takeLast(5)}")
            val start = SystemClock.uptimeMillis()
            rainbows[address] = executor.scheduleWithFixedDelay({
                if (streamOwnsPads()) { stopRainbow(address); return@scheduleWithFixedDelay }
                val hue = ((SystemClock.uptimeMillis() - start) % RAINBOW_PERIOD_MS) * 360f / RAINBOW_PERIOD_MS
                val rgb = scale(android.graphics.Color.HSVToColor(floatArrayOf(hue, 1f, 1f)) and 0xFFFFFF, pct)
                if (com.metallic.chiaki.dualsense.DualSenseUsb.homeLights(address, playerIndex, rgb)) { given[address.uppercase()] = rgb or RAINBOW; return@scheduleWithFixedDelay }
                runCatching { send(bridgeFor(app, address), address, playerIndex, rgb, deadlineMs = 1000L, quiet = true) }
                bridges[address]?.lastUse = SystemClock.uptimeMillis()
            }, 0L, RAINBOW_TICK_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopRainbow(address: String) {
        rainbows.remove(address)?.let { it.cancel(false); used(address) }
    }

    private fun bridgeFor(app: Context, address: String): DualSenseBtHidBridge =
        bridges.getOrPut(address) {
            Open(DualSenseBtHidBridge(app).apply { pin(address); start() }, SystemClock.uptimeMillis())
        }.bridge

    /** The proxy goes [IDLE_CLOSE_MS] after its last report, unless a rainbow is using it. */
    private fun used(address: String) {
        val open = bridges[address] ?: return
        open.lastUse = SystemClock.uptimeMillis()
        executor.schedule({
            if (address !in rainbows && SystemClock.uptimeMillis() - open.lastUse >= IDLE_CLOSE_MS - 50 && bridges[address] === open)
                close(address)
        }, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS)
    }

    private fun close(address: String) {
        bridges.remove(address)?.bridge?.close()
    }

    /** One report; retried until the HID proxy (connecting asynchronously) takes it or [deadlineMs] passes. */
    private fun send(bridge: DualSenseBtHidBridge, address: String, playerIndex: Int, rgb: Int, deadlineMs: Long,
                     quiet: Boolean = false): Boolean {
        val deadline = SystemClock.uptimeMillis() + deadlineMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (streamOwnsPads()) return false
            val report = DualSenseBtReportBuilder.withContext(DualSenseBtReportBuilder.ReportContext()) {
                DualSenseBtReportBuilder.buildHostVisualReport(rgb shr 16 and 0xFF, rgb shr 8 and 0xFF, rgb and 0xFF,
                    playerLedMask = DualSenseBtStreamFeedback.playerLedMaskFor(playerIndex),
                    playerLedBrightness = DualSenseBtStreamFeedback.PLAYER_LED_BRIGHTNESS)
            }
            val transport = bridge.resolveBestAvailableTransport(
                DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_RAW,
                DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_HEX,
                DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_RAW,
                DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_HEX,
            )
            val result = bridge.sendOutputReport(report, transportMode = transport)
            if (result.success) {
                given[address.uppercase()] = if (quiet) rgb or RAINBOW else rgb
                if (!quiet) Log.w(TAG, "lightbar ${if (rgb == 0) "off" else "#%06X".format(rgb)}, player $playerIndex LED on …${address.takeLast(5)} via ${result.transport}")
                return true
            }
            SystemClock.sleep(100L)
        }
        if (!quiet) Log.w(TAG, "…${address.takeLast(5)} not sent: HID proxy never ready")
        return false
    }
}
