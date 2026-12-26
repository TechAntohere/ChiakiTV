package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** One pop-up card: controller connected / disconnected, headphone jack, low battery. */
data class Notice(
    val id: Long,
    val title: String,
    val sub: String,
    val color: Long,       // the controller's light-bar / shell colour (the ring)
    val pct: Int?,         // battery, for the ring
    val edge: Boolean,
    val alert: Boolean,    // red ring (low battery)
    val charging: Boolean = false,
    /** App message (not a controller): this icon in a plain circle instead of the pad with its battery ring */
    val icon: Int? = null,
    /** The device a connected / disconnected card is about: a newer state for it replaces one still waiting */
    val key: String? = null,
    /** The controller is on a cable: a blue ring, full or not */
    val wired: Boolean = false
)

/** Queue of [Notice]s shown one after another by NoticeHost (home and stream). Main thread only. */
object Notices {
    val queue = mutableStateListOf<Notice>()
    private var nextId = 1L
    private val main = Handler(Looper.getMainLooper())

    fun post(title: String, sub: String, color: Long = 0xFF1F6BFF, pct: Int? = null, edge: Boolean = false, alert: Boolean = false,
             charging: Boolean = false, key: String? = null, wired: Boolean = false) {
        main.post { enqueue(Notice(nextId++, title, sub, color, pct, edge, alert, charging, key = key, wired = wired)) }
    }

    /** An app message (report ready, nothing to share with, ...): its own icon, no controller ring. */
    fun info(title: String, sub: String, icon: Int, alert: Boolean = false, key: String? = null) {
        main.post { enqueue(Notice(nextId++, title, sub, 0xFF1F6BFF, null, false, alert, icon = icon, key = key)) }
    }

    /** "... connected" / "... disconnected": a state, where only the newest one matters. */
    private fun isConnectionState(title: String) = title.endsWith(" connected") || title.endsWith(" disconnected")

    private fun enqueue(n: Notice) {
        // the same message twice in a row (e.g. a flapping jack) shows once
        val last = queue.lastOrNull()
        if (last != null && last.title == n.title && last.sub == n.sub) return
        if (isConnectionState(n.title)) {
            // in the background nobody sees them: they only piled up and played one after another on return
            if (!inForeground()) return
            // a device's earlier state still waiting (not the card on screen): the newest replaces it. By device: the
            // connected and disconnected cards' texts differ ("Headphones" vs the name, the battery only on connect)
            if (n.key != null) {
                val i = queue.indexOfFirst { it.key == n.key && isConnectionState(it.title) }
                if (i >= 1) queue.removeAt(i)
            }
        }
        if (queue.size >= 6) queue.removeAt(1)   // keep the backlog short; the card on screen stays
        queue.add(n)
    }

    /** The app is on screen (an activity in front, or visible as in picture-in-picture); a foreground service alone
     *  (the stream kept running behind another app) doesn't count. */
    private fun inForeground(): Boolean = runCatching {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }.getOrDefault(true)

    fun postFor(c: ControllerUi, title: String, sub: String, alert: Boolean = false, key: String? = null) =
        post(title, sub, c.lb, c.pct, c.edge, alert || c.low && !c.wired, c.charging, key, c.wired)
}

/**
 * Watches the connected game controllers (every 1.5 s, off the main thread) and posts [Notices]: connected,
 * disconnected, battery low (<= 20 %, once until it charges again) and, on Home, the headphone jack read by the
 * DualSense status monitor. During a stream the jack comes from the stream's own jack poller instead
 * (DualSenseBtStreamFeedback.jackNoticeListener), since the status monitor doesn't run there.
 */
object ControllerEventWatcher {
    private var executor: ScheduledExecutorService? = null
    private val known = HashMap<Int, ControllerUi>()
    private val lowNotified = HashSet<String>()
    @Volatile private var seeded = false
    /** Back from a stream, Home's last DualSense reading is from before it: its first new one is where jack and mute
     *  changes are counted from. Compared with the old one, a mute during the stream was announced while it closed. */
    @Volatile private var startedAt = 0L
    private var knownFresh = false
    @Volatile private var jackFromDetail = true
    /** The screen whose start() is in force. Back from a stream, Home starts before the stream screen stops: that
     *  stop() used to shut the watcher down, and Home then saw no controller events at all until it was reopened. */
    private var owner: Any? = null

    @Synchronized
    fun start(context: Context, jackFromStatusMonitor: Boolean) {
        jackFromDetail = jackFromStatusMonitor
        owner = context
        startedAt = android.os.SystemClock.elapsedRealtime()
        // a new screen reads the controllers afresh: Home switches the lightbars off, nothing is announced as new
        seeded = false
        if (executor != null) return
        val app = context.applicationContext
        executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ControllerEvents").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ runCatching { poll(app) } }, 0, 1500, TimeUnit.MILLISECONDS)
        }
    }

    /** Stops the watcher, unless a later screen's start() has taken it over meanwhile. */
    @Synchronized
    fun stop(context: Context) {
        if (owner !== context) return
        owner = null
        executor?.shutdownNow()
        executor = null
    }

    /** On Home (jack read by the status monitor = Home's watcher): a DualSense's lightbar goes off when it connects,
     *  and for those already connected when Home opens or comes back from a stream (the stream sends black on exit
     *  too; this covers an exit that didn't get it out). */
    private fun lightbarOff(context: Context, c: ControllerUi) {
        if (!jackFromDetail) return
        val usb = com.metallic.chiaki.dualsense.DualSenseUsb
        // the wired pad the app holds: no input device of Android's
        usb.addressOf(c.deviceId)?.let { com.metallic.chiaki.stream.HomeLightbar.show(context, it, c.player.coerceIn(1, 4), resend = false); return }
        if (usb.holds && c.wired) return
        val device = android.view.InputDevice.getDevice(c.deviceId) ?: return
        if (!com.metallic.chiaki.stream.DualSenseAddresses.isDualSense(device)) return
        if (c.wired) { WiredLightbar.off(device); return }
        val address = com.metallic.chiaki.stream.DualSenseAddresses.of(context, device) ?: return
        com.metallic.chiaki.stream.HomeLightbar.show(context, address, c.player.coerceIn(1, 4))   // off, or its "Lightbar on Home" colour
    }

    private fun poll(context: Context) {
        val fresh = ControllerDevices.lastDualSenseAt >= startedAt   // before the reading itself is taken
        val wasFresh = knownFresh && fresh
        knownFresh = fresh
        val now = ControllerDevices.connected(context, ControllerDevices.lastDualSense).associateBy { it.deviceId }
        if (!seeded) {   // what's already connected when a screen opens isn't news
            known.clear(); known.putAll(now)
            now.values.filter { it.low && !it.charging }.forEach { lowNotified += it.descriptor }
            now.values.forEach { lightbarOff(context, it) }
            seeded = true
            return
        }
        for ((id, c) in now) {
            val before = known[id]
            // the wired pad the app holds is read by the app itself, all the time
            val held = c.wired && before?.wired == true && com.metallic.chiaki.dualsense.DualSenseUsb.holds
            if (before == null) {
                lightbarOff(context, c)
                // the wired pad back from a stream: Android's new device, not a new controller
                if (!(c.wired && com.metallic.chiaki.dualsense.DualSenseUsb.justGivenBack)) Notices.postFor(c, "Controller connected", listOfNotNull(c.colorName, "Player ${c.player}", c.pct?.let { "$it%" }).joinToString(" · "),
                    key = "pad:$id")
            } else if (jackFromDetail && (wasFresh || held) && before.detail != null && c.detail != null && before.detail != c.detail) {
                val plugged = c.detail.contains("plugged", true) && !c.detail.contains("unplugged", true)
                // the headphones icon, not the controller ring: the card is about the jack (the player is in the text)
                Notices.info(if (plugged) "Headphones connected" else "Headphones disconnected", "${c.name} · Player ${c.player}",
                    com.pylux.stream.R.drawable.ic_ctl_headphones, key = "jack:$id")
            }
            // Debug "Controller: mute button", on Home (a stream has its own notice, which also switches the mic)
            if (DebugFlags.micButton && jackFromDetail && (wasFresh || held) && before?.micMuted != null && c.micMuted != null && before.micMuted != c.micMuted) {
                Notices.info(if (c.micMuted) "Microphone muted" else "Microphone unmuted", "${c.name} · Player ${c.player}",
                    if (c.micMuted) com.pylux.stream.R.drawable.ic_microphone_off else com.pylux.stream.R.drawable.ic_microphone)
                // player 1's is the stream's: the Microphone switch goes along, and the next stream starts that way
                if (c.player == 1) android.os.Handler(android.os.Looper.getMainLooper()).post {
                    MicPermission.followButton(com.metallic.chiaki.common.Preferences(context), !c.micMuted)
                }
            }
            val pct = c.pct
            if (pct != null && pct <= 20 && !c.charging) {
                if (lowNotified.add(c.descriptor))
                    Notices.postFor(c, "Controller battery low", "$pct% · ${c.name} · Player ${c.player}", alert = true)
            } else if (c.charging || (pct != null && pct > 25)) {
                lowNotified.remove(c.descriptor)
            }
        }
        // (a wired pad handed back to Android, or taken over again, is gone for a moment: it isn't unplugged)
        for ((id, c) in known) if (id !in now && !(c.wired && com.metallic.chiaki.dualsense.DualSenseUsb.justGivenBack))
            Notices.postFor(c, "Controller disconnected", listOfNotNull(c.colorName, "Player ${c.player}").joinToString(" · "), key = "pad:$id")
        known.clear(); known.putAll(now)
    }
}

/** A wired DualSense outside a stream is Android's: its driver lights the bar blue. Off, through Android's own lights. */
private object WiredLightbar {
    private var session: android.hardware.lights.LightsManager.LightsSession? = null
    private var of = -1

    fun off(device: android.view.InputDevice) {
        if (android.os.Build.VERSION.SDK_INT < 31 || of == device.id) return
        runCatching {
            val bar = device.lightsManager.lights.filter { it.hasRgbControl() }
            if (bar.isEmpty()) return
            session?.let { runCatching { it.close() } }
            // the light stays as asked only while its session is open
            session = device.lightsManager.openSession().also { s ->
                val black = android.hardware.lights.LightState.Builder().setColor(android.graphics.Color.BLACK).build()
                s.requestLights(android.hardware.lights.LightsRequest.Builder().apply { bar.forEach { addLight(it, black) } }.build())
            }
            of = device.id
        }
    }
}
