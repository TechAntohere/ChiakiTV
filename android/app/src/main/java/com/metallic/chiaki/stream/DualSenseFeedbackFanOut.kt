package com.metallic.chiaki.stream

import android.content.Context
import android.view.InputDevice
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import com.metallic.chiaki.lib.TriggerEffectsEvent
import com.metallic.chiaki.dualsense.DualSenseBtReportBuilder

/**
 * Same surface as [DualSenseBtStreamFeedback], used by [ControllerFeedbackManager].
 *
 * Debug switch "per-controller output engines" OFF: exactly one engine, as before (it mirrors its single report
 * stream to every DualSense when "mirror" is on).
 * ON: one engine per connected DualSense, each pinned to its Bluetooth address with its own report context (route,
 * player LEDs, lightbar, sequence counters, jack detection). Stream events — HD haptics, speaker audio (via
 * per-engine speaker queues), triggers, rumble, intensities — go to every engine, so all pads play the same mix while
 * each keeps its own controller state. Player index per engine follows the stream's controller slots.
 */
class DualSenseFeedbackFanOut(context: Context) {
    private val app = context.applicationContext
    private val multi = DebugFlags.perControllerEngines
    private val addresses: List<String> = if (multi) DualSenseAddresses.connected(app) else emptyList()

    val primary: DualSenseBtStreamFeedback =
        if (multi && addresses.isNotEmpty()) DualSenseBtStreamFeedback(app, DualSenseBtReportBuilder.ReportContext(), addresses[0])
        else DualSenseBtStreamFeedback(app)
    private val enginesByAddress = java.util.concurrent.ConcurrentHashMap<String, DualSenseBtStreamFeedback>().apply {
        if (multi) {
            primary.pinnedAddress?.let { put(it.uppercase(), primary) }
            addresses.drop(1).forEach { put(it.uppercase(), DualSenseBtStreamFeedback(app, DualSenseBtReportBuilder.ReportContext(), it)) }
        }
    }

    /** address -> controller slot (0 = player 1); the console's player-index event belongs to slot 0. */
    private val slotByAddress = java.util.concurrent.ConcurrentHashMap<String, Int>()

    init {
        active = this; refreshSlotZero()
        // 2+ pads: the controller audio path (and so 0x39 two-frame carriers) from the start, see primeForMultiPad
        if (multi && addresses.size >= 2) DualSenseStreamAudioRouter.primeForMultiPad(true)
    }

    /** Player 1's engine: it alone gets what the console sends without a pad number (HD haptics, pad speaker, route). */
    private fun slotZero(): DualSenseBtStreamFeedback = engineForSlot(0) ?: primary
    private var lastSlotLog = ""
    private fun refreshSlotZero() {
        val zero = slotZero()
        refreshPadSlots(zero)
        // Diagnostics: every change of which speaker channel each pad plays (a change mid-sound splits that sound)
        val map = engines().joinToString { "${it.pinnedAddress?.takeLast(5)}=${it.padSlot}${if (it === zero) "*" else ""}" }
        if (map != lastSlotLog) { lastSlotLog = map; android.util.Log.i("PadSlots", "speaker channel per pad: $map") }
    }

    private fun refreshPadSlots(zero: DualSenseBtStreamFeedback) {
        // the pad on the cable is player 1: no Bluetooth pad is then
        val wired = com.metallic.chiaki.dualsense.DualSenseUsb.holds
        engines().forEach { e ->
            e.isSlotZero = e === zero && !wired
            // which player's pad-speaker channel this pad plays: the stream's assignment, else connection order
            val address = e.pinnedAddress?.uppercase()
            e.padSlot = when {
                e === zero && !wired -> 0
                address == null -> 0
                else -> slotByAddress.entries.firstOrNull { it.key.equals(address, true) }?.value
                    ?: addresses.indexOfFirst { it.equals(address, true) }.takeIf { it >= 0 }?.let { if (wired) it + 1 else it } ?: 0
            }
        }
    }

    /** A wired pad became player 1's, or isn't any more. */
    fun wiredChanged() = refreshSlotZero()

    private fun engines(): List<DualSenseBtStreamFeedback> = (listOf(primary) + enginesByAddress.values).distinct()
    /** DualSense engines in this stream (steady two-frame mode keys off this, not off momentary audio activity) */
    val engineCount: Int get() = if (multi) engines().size else 1
    /** The lights on the pad at [address] in this stream ([DualSenseBtStreamFeedback.lightsNow]); null = no engine of its own. */
    fun lightsOf(address: String?): Int? = com.metallic.chiaki.dualsense.DualSenseUsb.lightsOf(address) ?: (engineFor(address) ?: primary.takeIf { it.pinnedAddress == null || !multi })?.lightsNow

    private fun engineFor(address: String?): DualSenseBtStreamFeedback? =
        if (address == null) null else enginesByAddress[address.uppercase()]

    private fun ensureEngine(address: String): DualSenseBtStreamFeedback {
        // a stream that started with no controller has one engine bound to none: the first pad takes that one over
        // instead of getting a second engine beside it (both drove the pad: two report streams, static)
        if (primary.pinnedAddress == null && enginesByAddress.isEmpty()) {
            primary.pinTo(address)
            enginesByAddress[address.uppercase()] = primary
            android.util.Log.i("PadSlots", "first controller of the stream took over its engine: ${address.takeLast(5)}")
            refreshSlotZero()
            return primary
        }
        return enginesByAddress.computeIfAbsent(address.uppercase()) {
            DualSenseBtStreamFeedback(app, DualSenseBtReportBuilder.ReportContext(), address).also { e ->
                e.isSlotZero = false
                e.controllerJackStateCallback = jackCallback
                DualSenseBtReportBuilder.withContext(e.reportContext) {
                    e.onResume()
                    // the stream's current strengths, as every other pad has them
                    lastHapticIntensity?.let(e::updateHapticIntensity)
                    lastTriggerIntensity?.let(e::updateTriggerIntensity)
                }
            }
        }.also {
            refreshSlotZero()
            if (engines().size >= 2) DualSenseStreamAudioRouter.primeForMultiPad(true)
        }
    }

    private fun engineForSlot(slot: Int): DualSenseBtStreamFeedback? {
        // player 1's is the wired pad: nothing of it goes to a Bluetooth one
        if (slot == 0 && com.metallic.chiaki.dualsense.DualSenseUsb.holds) return null
        if (!multi) return primary
        val assigned = slotByAddress.entries.firstOrNull { it.value == slot }?.key
        if (assigned != null) return engineFor(assigned)
        return addresses.getOrNull(slot)?.let(::engineFor) ?: if (slot == 0) primary else null
    }

    private fun <T> on(e: DualSenseBtStreamFeedback, block: (DualSenseBtStreamFeedback) -> T): T =
        DualSenseBtReportBuilder.withContext(e.reportContext) { block(e) }
    private fun each(block: (DualSenseBtStreamFeedback) -> Unit) = engines().forEach { e -> on(e, block) }
    /** run on every engine, return the primary's result */
    private fun <T> eachPrimaryResult(block: (DualSenseBtStreamFeedback) -> T): T {
        val r = on(primary, block)
        engines().drop(1).forEach { e -> on(e, block) }
        return r
    }

    // ---- same API the manager used on the single engine ----
    // every engine holds it; only player 1's engine fires it (the stream's audio route follows player 1's jack)
    @Volatile private var jackCallback: ((Boolean) -> Unit)? = null
    var controllerJackStateCallback: ((Boolean) -> Unit)?
        get() = jackCallback
        set(value) { jackCallback = value; engines().forEach { it.controllerJackStateCallback = value } }
    val controllerBatteryPercent: Int? get() = primary.controllerBatteryPercent

    fun feedPreviewTone(volumePercent: Int) = on(primary) { it.feedPreviewTone(volumePercent) }
    /** True between onResume and onPause: only then are the stream's writers alive for tests to borrow. */
    @Volatile var running = false
        private set

    fun onResume() {
        running = true
        each { it.onResume() }
        if (multi) {
            // Establish the expected lights before the host's first pad-status row:
            // address order is the same deterministic order used for initial slot fallback.
            addresses.forEachIndexed { slot, address ->
                engineFor(address)?.let { e -> on(e) { it.updatePlayerIndex(slot + 1) } }
            }
        }
    }
    fun onPause() { running = false; each { it.onPause() } }
    fun updateHeadphoneVolume(volumePercent: Int) = each { it.updateHeadphoneVolume(volumePercent) }
    fun updateSpeakerVolume(volumePercent: Int) = each { it.updateSpeakerVolume(volumePercent) }
    /** One controller's volumes (by Bluetooth address); null address = every pad. */
    fun updateSpeakerVolume(address: String?, volumePercent: Int) {
        if (address == null) updateSpeakerVolume(volumePercent) else engineFor(address)?.let { e -> on(e) { it.updateSpeakerVolume(volumePercent) } }
    }
    fun updateHeadphoneVolume(address: String?, volumePercent: Int) {
        if (address == null) updateHeadphoneVolume(volumePercent) else engineFor(address)?.let { e -> on(e) { it.updateHeadphoneVolume(volumePercent) } }
    }
    /** Speaker volume of the pad playing player [slot]'s speaker channel (null = no such pad). */
    fun speakerVolumeForSlot(slot: Int): Int? = engines().firstOrNull { it.padSlot == slot }?.reportContext?.speakerVolumePercent
    /** The shared headphone mix is encoded once for every pad: at the loudest pad's volume; each pad's own volume byte
     *  then lowers it on the quieter pads. */
    fun loudestHeadphoneVolume(): Int? = engines().mapNotNull { it.reportContext?.headphoneVolumePercent }.maxOrNull()
    fun isNativeHapticsActive(pad: Int = 0): Boolean {
        val e = (if (pad == 0) slotZero() else engineForSlot(pad)) ?: return false
        return on(e) { it.isNativeHapticsActive() }
    }
    /** The [pad]'s HD haptics carry signal right now (its engine; player 1's for pad 0). */
    fun hasLiveHapticsSignal(pad: Int): Boolean {
        val e = (if (pad == 0) slotZero() else engineForSlot(pad)) ?: return false
        return e.hasLiveHapticsSignal()
    }
    fun noteRumble(pad: Int, ignored: Boolean) {
        val e = (if (pad == 0) slotZero() else engineForSlot(pad)) ?: return
        if (ignored) e.rumbleIgnoredCount++ else e.rumbleKeptCount++
    }
    fun handleClassicRumble(pad: Int, left: Int, right: Int): Boolean =
        engineForSlot(pad)?.let { on(it) { it.handleClassicRumble(left, right) } } ?: false
    fun stopAllClassicRumble() = each { it.handleClassicRumble(0, 0) }
    fun clearTriggerEffects(sendReport: Boolean = true): Boolean = eachPrimaryResult { it.clearTriggerEffects(sendReport) }
    fun handleTriggerEffects(event: TriggerEffectsEvent): Boolean =
        engineForSlot(event.pad)?.let { on(it) { it.handleTriggerEffects(event) } } ?: false
    fun prearmCombinedHapticsRoute(): Boolean = on(slotZero()) { it.prearmCombinedHapticsRoute() }
    fun requestStreamRestart(clearBufferedHaptics: Boolean = true) = each { it.requestStreamRestart(clearBufferedHaptics) }
    fun expireStaleTriggerEffectsOnHostStatusChange(): Boolean = eachPrimaryResult { it.expireStaleTriggerEffectsOnHostStatusChange() }
    // The intensities the stream has set, for a pad that connects later: a new engine starts at STRONG, so a pad paired
    // mid-stream felt heavier than the others (its haptics and triggers at full strength)
    @Volatile private var lastHapticIntensity: Int? = null
    @Volatile private var lastTriggerIntensity: Int? = null
    fun updateHapticIntensity(intensity: Int) { lastHapticIntensity = intensity; each { it.updateHapticIntensity(intensity) } }
    fun updateTriggerIntensity(intensity: Int) { lastTriggerIntensity = intensity; each { it.updateTriggerIntensity(intensity) } }
    // HD haptics arrive on one audio lane per player (type 2 + pad). Each goes to that player's controller only:
    // merged, player 2's haptics played on player 1's pad.
    fun handleHapticsFrame(pad: Int, data: ByteArray, nativeElapsedRealtimeNs: Long): Boolean {
        val e = (if (pad == 0) slotZero() else engineForSlot(pad)) ?: return false
        return on(e) { it.handleHapticsFrame(data, nativeElapsedRealtimeNs) }
    }
    /** Pads the console has given a real (non-black) light-bar colour this stream. */
    private val consoleColoured: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The console reports BLACK for a pad it has just seated and sends the real colour later, sometimes tens of
     * seconds apart (multiplayer spec 6.4). Until a pad has had a real colour, a black waits out [BLACK_GRACE_MS] in
     * case the real colour follows. The lightbar is off until then anyway: no stand-in player colour is shown (it was a
     * light blue on the waiting screen, 2026-10-30).
     */
    fun updatePersistentLightbar(pad: Int, red: Int, green: Int, blue: Int, sendReport: Boolean = true) {
        val black = red == 0 && green == 0 && blue == 0
        if (black && pad !in consoleColoured) {
            // Grace period (option A): a just-seated pad's black is usually followed by its real colour; if nothing else
            // arrives within BLACK_GRACE_MS, the black is the game's choice (Spider-Man 2 sends exactly one black at
            // join and nothing after) and is honoured: the light bar goes off. The player LEDs are not affected.
            val token = Any()
            pendingBlack[pad] = token
            blackGraceHandler.postDelayed({
                if (pendingBlack[pad] === token && pad !in consoleColoured) {
                    pendingBlack.remove(pad)
                    consoleColoured.add(pad)
                    showLightbar(pad, 0, 0, 0, true)
                }
            }, BLACK_GRACE_MS)
            return
        }
        pendingBlack.remove(pad)
        if (!black) consoleColoured.add(pad)
        showLightbar(pad, red, green, blue, sendReport)
    }

    private fun showLightbar(pad: Int, red: Int, green: Int, blue: Int, sendReport: Boolean) {
        // kept for a wired pad taken over later, too
        if (pad == 0 && com.metallic.chiaki.dualsense.DualSenseUsb.lightbar(red, green, blue)) return
        engineForSlot(pad)?.let { on(it) { it.updatePersistentLightbar(red, green, blue, sendReport) } }
    }

    /** Pads whose first (black) colour is waiting out [BLACK_GRACE_MS]; a newer colour replaces / cancels it. */
    private val pendingBlack = java.util.concurrent.ConcurrentHashMap<Int, Any>()
    private val blackGraceHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val BLACK_GRACE_MS = 12_000L

    fun syncTesterVisualState(playerLedMask: Int, playerLedBrightness: Int, red: Int, green: Int, blue: Int) =
        on(primary) { it.syncTesterVisualState(playerLedMask, playerLedBrightness, red, green, blue) }
    fun isControllerOutputAvailable(): Boolean = primary.isControllerOutputAvailable()
    fun getBtHapticsDebugSnapshot(): DualSenseBtStreamFeedback.BtHapticsDebugSnapshot = on(primary) { it.getBtHapticsDebugSnapshot() }

    fun updatePlayerIndex(pad: Int, playerIndex: Int) {
        val e = engineForSlot(pad) ?: return
        on(e) { it.updatePlayerIndex(playerIndex) }
    }

    /** Stream assigned [device] to [slot]: give that controller's engine the matching player LEDs. */
    fun assignPlayerSlot(device: InputDevice, slot: Int) {
        if (!multi) return
        val address = DualSenseAddresses.of(app, device) ?: return
        slotByAddress[address] = slot
        val e = ensureEngine(address)
        refreshSlotZero()
        on(e) { it.updatePlayerIndex(slot + 1) }
    }

    /** Reuse the stream's sole writer for debug tests; never create a competing writer for the same pad. */
    fun testEngine(address: String): DualSenseBtStreamFeedback? =
        // a paused stream (activity backgrounded but not destroyed yet) has stopped writers and a closed bridge:
        // borrowing those made every test silently do nothing
        if (!running) null
        else if (!multi) primary.takeIf { primary.pinnedAddress == null || primary.pinnedAddress.equals(address, true) }
        else ensureEngine(address)

    fun release() {
        if (active === this) DualSenseStreamAudioRouter.primeForMultiPad(false)
        if (active === this) active = null
    }

    companion object {
        @Volatile var active: DualSenseFeedbackFanOut? = null
            private set
        private val ADDRESS = Regex("bluetoothAddress=([0-9A-Fa-f:]{17})")

        fun addressOf(device: InputDevice): String? = ADDRESS.find(device.toString())?.groupValues?.get(1)?.uppercase()

        /** Connected DualSense controllers' Bluetooth addresses, in input-device order. */
        fun connectedDualSenseAddresses(): List<String> = InputDevice.getDeviceIds().toList()
            .mapNotNull { InputDevice.getDevice(it) }
            .filter { d ->
                ((d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) &&
                    (d.vendorId == 0x054c || d.name.contains("DualSense", true) || d.name.contains("Wireless Controller", true))
            }
            .sortedBy { it.id }
            .mapNotNull { addressOf(it) }
            .distinct()
    }
}
