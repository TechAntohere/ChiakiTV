package com.metallic.chiaki.stream

import android.content.Context
import android.os.SystemClock
import com.metallic.chiaki.lib.TriggerEffectsEvent
import com.metallic.chiaki.dualsense.DualSenseBtReportBuilder
import com.metallic.chiaki.dualsense.DualSenseUsb
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

/**
 * TEMPORARY controller output tests (Sidebar -> Settings -> Debug). Each connected DualSense gets its own output engine
 * pinned to its Bluetooth address — the same DualSenseBtStreamFeedback a stream uses — so tests exercise the real
 * paths and honour the current debug switches. "All controllers" runs every pad at the same time on its own thread.
 */
object ControllerTests {
    enum class Test(val title: String) {
        TONE("Speaker / headphone tone"),
        HAPTICS("HD haptics pulse (1.5 s)"),
        RUMBLE("Classic rumble"),
        TRIGGERS("Adaptive triggers: 5 effects (hold L2/R2, 6 s)"),
        LIGHTBAR("Lightbar colours"),
        PLAYER_LEDS("Player lights 1-4"),
        JACK("Battery + headphone jack"),
        SPEAKER_HAPTICS("Speaker + HD haptics (3 s)"),
        SPEAKER_TRIGGERS("Speaker + adaptive triggers (3 s)"),
        HAPTICS_LIGHTS("HD haptics + lights (3 s)"),
        EVERYTHING("Everything at once (5 s)"),
    }

    private lateinit var app: Context
    private val runner = Executors.newSingleThreadExecutor()
    private val engines = LinkedHashMap<String, DualSenseBtStreamFeedback>()
    @Volatile private var lastUse = 0L

    /** Test tones play at 10 % (and a quiet tone): the real speaker volume setting is put back after each test. */
    private const val TEST_TONE_VOLUME = 10

    fun init(context: Context) {
        app = context.applicationContext
        DualSenseBtStreamFeedback.warmTestTones(3000, 2800, 4800)
    }

    private val clickRunner = Executors.newSingleThreadExecutor { r -> Thread(r, "PadVolumeClick").apply { isDaemon = true } }
    private val pendingClick = java.util.concurrent.atomic.AtomicReference<Triple<String, Int, Boolean>?>(null)

    /**
     * A controller card's volume slider moved: [address]'s pad plays the click at the new level ([headphone] = the
     * headphone slider). In a stream the stream's own engine for that pad plays it; on Home a pad engine is opened like
     * for the tests (closed again after 30 s idle). Only the newest step plays, so a fast drag never queues up clicks.
     */
    fun volumeClick(context: Context, address: String?, volumePercent: Int, headphone: Boolean) {
        if (address == null) return
        if (com.metallic.chiaki.dualsense.DualSenseUsb.volumeClick(address, volumePercent, headphone)) return
        if (!this::app.isInitialized) app = context.applicationContext
        if (pendingClick.getAndSet(Triple(address, volumePercent, headphone)) != null) return   // a task is already due
        clickRunner.execute {
            val (addr, v, hp) = pendingClick.getAndSet(null) ?: return@execute
            val e = runCatching { engine(addr) }.getOrNull() ?: return@execute
            val readyDeadline = SystemClock.uptimeMillis() + 1500L
            while (!on(e) { e.isControllerOutputAvailable() } && SystemClock.uptimeMillis() < readyDeadline)
                SystemClock.sleep(25L)
            // the newest value, if the slider moved again while the pad was waking up
            val newer = pendingClick.get()?.takeIf { it.first == addr && pendingClick.compareAndSet(it, null) }
            val (_, v2, hp2) = newer ?: Triple(addr, v, hp)
            runCatching { on(e) { e.feedVolumeClick(v2, hp2) } }
            if (DualSenseFeedbackFanOut.active?.testEngine(addr) == null) scheduleIdleStop()
        }
    }

    private val triggerRunner = Executors.newSingleThreadExecutor { r -> Thread(r, "PadTriggerTry").apply { isDaemon = true } }
    private val pendingTriggers = java.util.concurrent.atomic.AtomicReference<TriggerEffectsEvent?>(null)
    /** The tips' trigger page is open: the pad engines stay up (no idle stop) so the effect holds. */
    @Volatile private var triggerHold = false

    /**
     * The tips' "Try the triggers" page: raw adaptive-trigger modes (0x00 off, 0x01 resistance, 0x02 trigger, 0x06
     * automatic trigger) with their params, on every connected DualSense, live. Only the newest setting is sent, so a
     * slider held down never queues up reports.
     */
    fun setTriggers(context: Context, leftType: Int, left: ByteArray, rightType: Int, right: ByteArray) {
        if (!this::app.isInitialized) app = context.applicationContext
        triggerHold = true
        val ev = TriggerEffectsEvent(0, leftType, left.copyOf(10), rightType, right.copyOf(10))
        DualSenseUsb.tryTriggers(ev)
        if (pendingTriggers.getAndSet(ev) != null) return   // a task is already due: it sends this one
        triggerRunner.execute {
            triggerHold = true   // again here: a clear queued before this one may have just reset it
            for (addr in DualSenseAddresses.connected(app)) {
                val e = runCatching { engine(addr) }.getOrNull() ?: continue
                val readyDeadline = SystemClock.uptimeMillis() + 1500L
                while (!on(e) { e.isControllerOutputAvailable() } && SystemClock.uptimeMillis() < readyDeadline)
                    SystemClock.sleep(25L)
            }
            val latest = pendingTriggers.getAndSet(null) ?: return@execute
            for (addr in DualSenseAddresses.connected(app)) {
                val e = runCatching { engine(addr) }.getOrNull() ?: continue
                runCatching { on(e) { e.handleTriggerEffects(latest) } }
            }
        }
    }

    /** The trigger page closed: the effects come off (only pads an engine is open for) and the engines may stop again. */
    fun clearTriggers() {
        DualSenseUsb.tryTriggers(null)
        if (!this::app.isInitialized) return
        pendingTriggers.set(null)
        triggerRunner.execute {
            triggerHold = false
            for (addr in DualSenseAddresses.connected(app)) {
                val e = synchronized(engines) { DualSenseFeedbackFanOut.active?.testEngine(addr) ?: engines[addr] } ?: continue
                runCatching { on(e) { e.clearTriggerEffects(true) } }
            }
            scheduleIdleStop()
        }
    }

    /** Connected DualSense addresses ("All" = index 0 in the UI, then each pad). */
    fun targets(): List<String> = listOfNotNull(DualSenseUsb.address) + DualSenseAddresses.connected(app)

    /** A DualSense is there to try things on, on the cable or on Bluetooth. Not on the main thread. */
    fun hasPad(context: Context): Boolean =
        DualSenseUsb.holds || runCatching { DualSenseAddresses.connected(context).isNotEmpty() }.getOrDefault(false)

    private fun engine(address: String): DualSenseBtStreamFeedback = synchronized(engines) {
        DualSenseFeedbackFanOut.active?.testEngine(address)?.let { return@synchronized it }
        engines.getOrPut(address) {
            // no stream drives this pad: it doesn't own the lights, so non-lighting tests leave them as they are
            DualSenseBtStreamFeedback(app, DualSenseBtReportBuilder.ReportContext().apply { ownsVisuals = false }, address).also { e ->
                DualSenseBtReportBuilder.withContext(e.reportContext) {
                    e.onResume()
                }
            }
        }
    }

    private fun <T> on(e: DualSenseBtStreamFeedback, block: () -> T): T = DualSenseBtReportBuilder.withContext(e.reportContext, block)

    /** Runs [test] on [address] (null = every connected DualSense, concurrently); [onResult] gets the text to show. */
    fun run(test: Test, address: String?, onResult: (String) -> Unit) {
        onResult("Running…")
        runner.execute {
            val targets = if (address == null) targets() else listOf(address)
            if (targets.isEmpty()) { onResult("No DualSense connected"); return@execute }
            lastUse = SystemClock.uptimeMillis()
            val results = arrayOfNulls<String>(targets.size)
            val threads = targets.mapIndexed { i, addr ->
                Thread {
                    results[i] = "…" + addr.takeLast(5) + ": " + runCatching { if (addr == DualSenseUsb.address) runWired(test) else runOne(test, engine(addr), i) }
                        .getOrElse { "error ${it.javaClass.simpleName}" }
                }.apply { start() }
            }
            threads.forEach { it.join() }
            onResult(results.joinToString("  |  "))
            scheduleIdleStop()
        }
    }

    private fun runOne(test: Test, e: DualSenseBtStreamFeedback, index: Int): String {
        val readyDeadline = SystemClock.uptimeMillis() + 2500L
        while (!on(e) { e.isControllerOutputAvailable() } && SystemClock.uptimeMillis() < readyDeadline)
            SystemClock.sleep(25L)
        if (!on(e) { e.isControllerOutputAvailable() }) return "controller output unavailable"
        val before = on(e) { e.getBtHapticsDebugSnapshot() }
        // feedPreviewTone sets the global speaker volume (shared with streams); restore it after the test
        val userSpeakerVolume = DualSenseBtReportBuilder.speakerVolumePercent
        val saved = on(e) { e.captureTestOutputState() }
        val lightingTest = test == Test.LIGHTBAR || test == Test.PLAYER_LEDS || test == Test.HAPTICS_LIGHTS || test == Test.EVERYTHING
        val ctx = e.reportContext
        val ownedVisuals = ctx?.ownsVisuals ?: true
        if (lightingTest) ctx?.ownsVisuals = true
        try { when (test) {
            Test.TONE -> { on(e) { e.feedPreviewTone(TEST_TONE_VOLUME, 3000) }; SystemClock.sleep(3300) }
            Test.HAPTICS -> hapticPulse(e, 1500)
            Test.RUMBLE -> {
                repeat(3) {
                    on(e) { e.handleClassicRumble(200, 200) }; SystemClock.sleep(400)
                    on(e) { e.handleClassicRumble(0, 0) }; SystemClock.sleep(250)
                }
            }
            Test.TRIGGERS -> {
                cycleTriggers(e, 6000)
                on(e) { e.clearTriggerEffects(true) }
            }
            Test.LIGHTBAR -> {
                for ((r, g, b) in listOf(Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255), Triple(255, 255, 255))) {
                    on(e) { e.updatePersistentLightbar(r, g, b, true) }; SystemClock.sleep(700)
                }
                on(e) { e.updatePersistentLightbar(0, 0, 64, true) }
            }
            Test.PLAYER_LEDS -> {
                for (p in 1..4) { on(e) { e.updatePlayerIndex(p) }; SystemClock.sleep(700) }
                on(e) { e.updatePlayerIndex(index + 1) }
            }
            Test.JACK -> {
                var jack: Boolean? = null
                e.controllerJackStateCallback = { jack = it }
                SystemClock.sleep(2500)
                e.controllerJackStateCallback = null
                return "battery ${e.controllerBatteryPercent?.let { "$it%" } ?: "?"} · jack " +
                    when (jack) { true -> "plugged"; false -> "unplugged"; null -> "no change seen" }
            }
            Test.SPEAKER_HAPTICS -> {
                // haptics first: the tone then rides in the haptics carrier instead of competing with it
                val tone = Thread { SystemClock.sleep(150); on(e) { e.feedPreviewTone(TEST_TONE_VOLUME, 2800) } }.apply { start() }
                hapticPulse(e, 3000)
                tone.join()
            }
            Test.SPEAKER_TRIGGERS -> {
                on(e) { e.feedPreviewTone(TEST_TONE_VOLUME, 3000) }
                cycleTriggers(e, 3000)
            }
            Test.HAPTICS_LIGHTS -> {
                val lights = Thread {
                    for (i in 0 until 5) {
                        on(e) { e.updatePersistentLightbar(if (i % 2 == 0) 0 else 180, 50, if (i % 2 == 0) 220 else 0, true) }
                        SystemClock.sleep(600)
                    }
                }.apply { start() }
                hapticPulse(e, 3000)
                lights.join()
            }
            Test.EVERYTHING -> {
                val tone = Thread { SystemClock.sleep(150); on(e) { e.feedPreviewTone(TEST_TONE_VOLUME, 4800) } }.apply { start() }
                val triggers = Thread { cycleTriggers(e, 5000) }.apply { start() }
                val lights = Thread {
                    for (i in 0 until 7) {
                        on(e) { e.updatePersistentLightbar(if (i % 2 == 0) 255 else 0, 0, if (i % 2 == 0) 0 else 255, true) }
                        on(e) { e.updatePlayerIndex(i % 4 + 1) }
                        SystemClock.sleep(700)
                    }
                }.apply { start() }
                hapticPulse(e, 5000)
                lights.join()
                tone.join()
                triggers.join()
                on(e) { e.updatePlayerIndex(index + 1) }
            }
        } } finally {
            DualSenseBtReportBuilder.speakerVolumePercent = userSpeakerVolume
            if (lightingTest && !ownedVisuals) {
                SystemClock.sleep(300)   // let the last colour / player lights go out before giving the lights back
                ctx?.ownsVisuals = false // the restore below is then a no-op on the pad: it keeps the test's final look
            }
            val restoreVisuals = test == Test.LIGHTBAR || test == Test.PLAYER_LEDS ||
                test == Test.HAPTICS_LIGHTS || test == Test.EVERYTHING
            val restoreTriggers = test == Test.TRIGGERS || test == Test.SPEAKER_TRIGGERS || test == Test.EVERYTHING
            if (restoreVisuals || restoreTriggers)
                on(e) { e.restoreTestOutputState(saved, restoreVisuals, restoreTriggers) }
        }
        val after = on(e) { e.getBtHapticsDebugSnapshot() }
        val sent = after.hapticsSendSuccesses - before.hapticsSendSuccesses
        val fails = after.hapticsSendFailures - before.hapticsSendFailures
        val slow = after.hapticsSlowSendOver12MsCount - before.hapticsSlowSendOver12MsCount
        val drops = after.packetOverwriteCount - before.packetOverwriteCount
        return if (sent == 0L && fails == 0L) "done" else
            "sent $sent · fails $fails · slow>12ms $slow · drops $drops · max ${after.hapticsMaxSendDurationUs / 1000.0} ms"
    }

    /**
     * Adaptive-trigger effects, cycled so each one can be felt (press L2 / R2): raw continuous resistance (0x01),
     * section / click (0x02), raw vibration (0x06), official weapon (0x25) and official vibration (0x26), both triggers.
     */
    private val TRIGGER_EFFECTS: List<Pair<Int, ByteArray>> = listOf(
        0x01 to byteArrayOf(0x20, 0xFF.toByte()),                                   // start, force
        0x02 to byteArrayOf(0x40, 0xA0.toByte(), 0xFF.toByte()),                    // start, end, force
        0x06 to byteArrayOf(30, 0xFF.toByte(), 0x00),                               // frequency Hz, amplitude, start
        0x25 to byteArrayOf(0x44, 0x00, 0x07),                                      // zones 2+6 (start/end), strength 8
        0x26 to byteArrayOf(0xF8.toByte(), 0x03, 0xFF.toByte(), 0xFF.toByte(),      // zones 3..9, amplitude 7 each,
            0xFF.toByte(), 0x3F, 0x00, 0x00, 40),                                  // 40 Hz
    ).map { (type, params) -> type to params.copyOf(10) }

    private fun cycleTriggers(e: DualSenseBtStreamFeedback, totalMs: Long) {
        val step = totalMs / TRIGGER_EFFECTS.size
        for ((type, data) in TRIGGER_EFFECTS) {
            on(e) { e.handleTriggerEffects(TriggerEffectsEvent(0, type, data, type, data)) }
            SystemClock.sleep(step)
        }
    }

    /** The same tests on the pad on the cable (DualSenseUsb): no Bluetooth engine there. */
    private fun runWired(test: Test): String {
        fun triggers(ms: Long) {
            for ((type, data) in TRIGGER_EFFECTS) {
                DualSenseUsb.tryTriggers(TriggerEffectsEvent(0, type, data, type, data))
                SystemClock.sleep(ms / TRIGGER_EFFECTS.size)
            }
            DualSenseUsb.tryTriggers(null)
        }
        fun pulse(ms: Long) = pulse(ms) { DualSenseUsb.haptics(it) }
        fun colours(times: Int) = repeat(times) { i -> DualSenseUsb.tryLights(if (i % 2 == 0) 0xFF0000 else 0x0000FF, i % 4 + 1); SystemClock.sleep(600) }
        fun together(vararg parts: () -> Unit) = parts.map { p -> Thread { p() }.apply { start() } }.forEach { it.join() }
        try {
            when (test) {
                Test.TONE -> wiredTone(3000)
                Test.HAPTICS -> pulse(1500)
                Test.RUMBLE -> repeat(3) {
                    DualSenseUsb.tryRumble(200, 200); SystemClock.sleep(400)
                    DualSenseUsb.tryRumble(0, 0); SystemClock.sleep(250)
                }
                Test.TRIGGERS -> triggers(6000)
                Test.LIGHTBAR -> for (c in intArrayOf(0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF)) { DualSenseUsb.tryLights(c, null); SystemClock.sleep(700) }
                Test.PLAYER_LEDS -> for (p in 1..4) { DualSenseUsb.tryLights(null, p); SystemClock.sleep(700) }
                Test.JACK -> return "battery ${DualSenseUsb.battery?.let { "$it%" } ?: "?"} · jack " + if (DualSenseUsb.headphonesPlugged) "plugged" else "unplugged"
                Test.SPEAKER_HAPTICS -> together({ wiredTone(3000) }, { pulse(3000) })
                Test.SPEAKER_TRIGGERS -> together({ wiredTone(3000) }, { triggers(3000) })
                Test.HAPTICS_LIGHTS -> together({ pulse(3000) }, { colours(5) })
                Test.EVERYTHING -> together({ wiredTone(5000) }, { pulse(5000) }, { triggers(5000) }, { colours(8) })
            }
        } finally {
            DualSenseUsb.tryTriggers(null)
            DualSenseUsb.tryLights(null, null)
            DualSenseUsb.tryRumble(0, 0)
        }
        return if (DualSenseUsb.holds) "done (USB)" else "unplugged"
    }

    /** A quiet 440 Hz tone on the wired pad's speaker or headphones, 10 ms at a time. */
    private fun wiredTone(durationMs: Long) {
        val pcm = ShortArray(960)
        val start = SystemClock.uptimeMillis()
        var n = 0
        for (tick in 0 until durationMs / 10) {
            for (f in 0 until 480) { val v = (sin(2 * PI * 440.0 * n++ / 48000.0) * 3000).toInt().toShort(); pcm[f * 2] = v; pcm[f * 2 + 1] = v }
            if (!DualSenseUsb.voice(pcm, 480)) return
            val wait = start + (tick + 1) * 10 - SystemClock.uptimeMillis()
            if (wait > 0) SystemClock.sleep(wait)
        }
    }

    /** 150 Hz sine on both actuators, PS5 haptics format: 16-bit stereo at 3 kHz, 30 frames every 10 ms. */
    private fun hapticPulse(e: DualSenseBtStreamFeedback, durationMs: Long) = pulse(durationMs) { b -> on(e) { e.handleHapticsFrame(b, 0L) } }

    private fun pulse(durationMs: Long, play: (ByteArray) -> Unit) {
        val frames = 32
        val buf = ByteArray(frames * 4)
        var phase = 0.0
        val step = 2 * PI * 150.0 / 3000.0
        val start = SystemClock.elapsedRealtimeNanos()
        var tick = 0L
        while (SystemClock.elapsedRealtimeNanos() - start < durationMs * 1_000_000L) {
            for (f in 0 until frames) {
                val v = (sin(phase) * 22000).toInt(); phase += step
                for (ch in 0 until 2) {
                    buf[f * 4 + ch * 2] = (v and 0xFF).toByte(); buf[f * 4 + ch * 2 + 1] = (v shr 8).toByte()
                }
            }
            play(buf.copyOf())
            tick++
            val next = start + tick * 10_666_667L
            val wait = (next - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
            if (wait > 0) SystemClock.sleep(wait)
        }
    }

    /** Engines stop 30 s after the last test so nothing keeps the Bluetooth link busy. */
    /** Party voice plays on player 1's pad (VoiceOnPad): on Home its engine stays open until [on] = false. In a stream
     *  the stream's own engine for that pad is used and nothing is opened. */
    @Volatile private var voiceHold = false
    fun holdForVoice(context: Context, on: Boolean) {
        if (!this::app.isInitialized) app = context.applicationContext
        voiceHold = on
        if (!on) { scheduleIdleStop(); return }
        if (DualSenseFeedbackFanOut.active != null) return
        if (DualSenseUsb.holds) return   // it plays there without an engine
        val addr = targets().firstOrNull() ?: return
        engine(addr)
    }

    private fun scheduleIdleStop() {
        val stamp = SystemClock.uptimeMillis()
        lastUse = stamp
        Thread {
            SystemClock.sleep(30_000)
            if (lastUse == stamp && !triggerHold && !voiceHold) stopAll()
        }.apply { isDaemon = true; start() }
    }

    fun stopAll() = synchronized(engines) {
        engines.values.forEach { e -> runCatching { on(e) { e.onPause() } } }
        engines.clear()
    }
}
