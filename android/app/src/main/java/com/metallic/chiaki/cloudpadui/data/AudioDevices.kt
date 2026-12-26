package com.metallic.chiaki.cloudpadui.data

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Audio devices for voice chat: whether Bluetooth headphones are connected (live, from Android's device callbacks) and
 * which microphones can be used.
 *
 * Headphones vs speakers: an A2DP output alone could be a soundbar or a speaker. The device's Bluetooth class decides
 * (headphones, headset, hands-free, wearable); a BLE Audio headset or an HFP (SCO) link counts as headphones by itself.
 *
 * Note: a DualSense's own mic is only an Android microphone over USB. Over Bluetooth it isn't one, so it isn't listed.
 */
object AudioDevices {
    const val AUTO = "auto"
    private const val PREFS = "audio_devices"
    private const val KEY_MIC = "mic_input"

    /** A microphone the user can pick. [key] is stable across reconnects (type + name). */
    data class Input(val key: String, val name: String, val type: Int)

    /** Bluetooth headphones are connected right now. */
    var btHeadphones by mutableStateOf(false)
        private set
    /** Their name, for the menu. */
    var btHeadphonesName by mutableStateOf<String?>(null)
        private set
    /** Microphones available right now. */
    var inputs by mutableStateOf<List<Input>>(emptyList())
        private set
    /** The picked microphone's key, or [AUTO]. */
    var chosen by mutableStateOf(AUTO)
        private set


    /** Called (main thread) when Bluetooth headphones connect or disconnect. */
    val headphoneListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    private var am: AudioManager? = null
    private var appContext: Context? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = refresh()
    }

    /** Starts watching (once per process). */
    fun init(context: Context) {
        if (am != null) return
        val ctx = context.applicationContext
        appContext = ctx
        am = ctx.getSystemService(AudioManager::class.java)
        chosen = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MIC, AUTO) ?: AUTO
        runCatching { am?.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())) }
        refresh()
    }

    fun choose(key: String) {
        chosen = key
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY_MIC, key)?.apply()
    }

    /** A wired DualSense in a stream: its microphone is used unless another one is picked (its own is no Android device then). */
    fun padMicWanted(): Boolean = chosen == AUTO || preferredInput() == null

    /** The picked microphone if it's connected now; null = Android's default (automatic, or the pick is gone). */
    fun preferredInput(): AudioDeviceInfo? {
        val key = chosen
        // Automatic on a phone or tablet: its own microphone (the user's rule). Android's default could be a Bluetooth
        // headset's mic, which puts the headphones in call mode (lower quality) for the whole stream. On a TV: Android's
        // default (a remote or headset mic; a TV has no microphone of its own)
        if (key == AUTO) {
            val ctx = appContext ?: return null
            if (Device.isTv(ctx)) return null
            return am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        }
        return am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { keyOf(it) == key }
    }

    /** The output that goes with a Bluetooth headset mic (its SCO / BLE side), for Android's call routing. */
    fun communicationDeviceFor(input: AudioDeviceInfo): AudioDeviceInfo? {
        val manager = am ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return manager.availableCommunicationDevices.firstOrNull { it.address == input.address && isBluetoothVoice(it.type) }
    }

    fun isBluetoothVoice(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun keyOf(d: AudioDeviceInfo) = "${d.type}:${d.productName}"

    private fun label(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "This device"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset (jack)"
        else -> d.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Microphone"
    }

    /** A Bluetooth device with a microphone is connected (Android lists its hands-free or LE Audio mic as an input):
     *  the main pad then uses 0x39 carriers, to leave the Bluetooth radio room for it. */
    var btMicConnected by mutableStateOf(false)
        private set

    // what counts as connected, to announce new ones (Android tells us, no polling); the first refresh only records
    // what's already there. A device missing for under GONE_MS was a blip: neither its loss nor its return is announced
    private var knownBt: MutableSet<String>? = null
    private var present: Set<String> = emptySet()
    private val pendingGone = HashMap<String, Runnable>()
    private val main = Handler(Looper.getMainLooper())
    private const val GONE_MS = 4000L
    private val headphonesGone = Runnable { if (btOutput?.headphones != true) { btHeadphonesName = null; setHeadphones(false) } }

    private fun setHeadphones(on: Boolean) {
        if (btHeadphones == on) return
        btHeadphones = on
        headphoneListeners.forEach { runCatching { it(on) } }
    }

    /** The Bluetooth audio output connected now (headphones or not), for the side menu's override row. */
    data class BtOutput(val address: String, val name: String, val headphones: Boolean, val overridden: Boolean)
    var btOutput by mutableStateOf<BtOutput?>(null)
        private set

    /** Your say for a device: headphones (true), speaker (false), or automatic (null). Remembered by address. */
    fun setOverride(address: String, headphones: Boolean?) {
        val p = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit() ?: return
        if (headphones == null) p.remove("bt_kind_$address") else p.putBoolean("bt_kind_$address", headphones)
        p.apply()
        refresh(immediate = true)
    }

    private fun override(address: String): Boolean? {
        val p = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return null
        return if (p.contains("bt_kind_$address")) p.getBoolean("bt_kind_$address", false) else null
    }

    private fun refresh(immediate: Boolean = false) {
        val manager = am ?: return
        val outs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
        val bt = outs.filter { it.type in BT_OUTPUTS }
        // one entry per physical device (A2DP and SCO of the same headset share an address); its kind decided once
        val devices = bt.groupBy { it.address.orEmpty().ifBlank { it.productName?.toString().orEmpty() } }
        var picked: BtOutput? = null
        for ((addr, ds) in devices) {
            val name = ds.firstNotNullOfOrNull { it.productName?.toString()?.takeIf(String::isNotBlank) } ?: "Bluetooth audio"
            val ov = override(addr)
            val auto = classify(ds, addr, name)
            val o = BtOutput(addr, name, ov ?: auto, ov != null)
            // headphones win over a speaker if both are connected
            if (picked == null || (o.headphones && !picked.headphones)) picked = o
        }
        btOutput = picked
        // a Bluetooth mic: its hands-free (SCO) or LE Audio input is listed while it's connected
        btMicConnected = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26 /* TYPE_BLE_HEADSET */ } }.getOrDefault(false)
        announce(devices.mapValues { (addr, ds) -> ds.firstNotNullOfOrNull { it.productName?.toString()?.takeIf(String::isNotBlank) } ?: "Bluetooth audio" })
        // Android drops a Bluetooth device for a moment now and then (a profile switch, more so in the background):
        // headphones count as gone only after GONE_MS without them, so a blip doesn't flip the console's route to the
        // pad's speaker and back. Your own override applies at once.
        val hp = picked?.headphones == true
        main.removeCallbacks(headphonesGone)
        if (hp) { btHeadphonesName = picked?.name; setHeadphones(true) }
        else if (immediate || !btHeadphones) { btHeadphonesName = null; setHeadphones(false) }
        else main.postDelayed(headphonesGone, GONE_MS)
        // microphones worth offering: this device, a jack or USB headset, Bluetooth headset mics
        val useful = setOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26 /* TYPE_BLE_HEADSET */)
        inputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }.getOrDefault(emptyList())
            .filter { it.type in useful }
            .map { Input(keyOf(it), label(it), it.type) }
            .distinctBy { it.key }
        android.util.Log.i("AudioDevices", "bt=${picked?.let { "${it.name} ${if (it.headphones) "headphones" else "speaker"}${if (it.overridden) " (yours)" else ""}" } ?: "-"}, " +
            "inputs=${inputs.joinToString { it.name }}")
    }

    /** A card for each Bluetooth audio device that connects or disconnects (not the ones there when the app starts). */
    private fun announce(now: Map<String, String>) {
        present = now.keys
        val before = knownBt
        if (before == null) { knownBt = now.keys.toMutableSet(); lastNames.putAll(now); return }
        val icon = com.pylux.stream.R.drawable.ic_ctl_headphones
        for ((addr, name) in now) {
            lastNames[addr] = name
            val pending = pendingGone.remove(addr)
            if (pending != null) { main.removeCallbacks(pending); continue }   // back within GONE_MS: a blip
            if (before.add(addr)) {
                val kind = btOutput?.takeIf { it.address == addr }?.let { if (it.headphones) "Headphones" else "Speaker" } ?: "Bluetooth audio"
                Notices.info("$name connected", kind + if (btMicConnected) " · microphone" else "", icon, key = "bt:$addr")
            }
        }
        for (addr in before.toList()) if (addr !in now && addr !in pendingGone) {
            val gone = Runnable {
                pendingGone.remove(addr)
                if (addr !in present) {
                    knownBt?.remove(addr)
                    Notices.info("Bluetooth audio disconnected", lastNames.remove(addr) ?: "", icon, key = "bt:$addr")
                }
            }
            pendingGone[addr] = gone
            main.postDelayed(gone, GONE_MS)
        }
    }
    private val lastNames = HashMap<String, String>()

    /**
     * Headphones or not, for one Bluetooth device ([ds]: its outputs), without your say:
     *  1. LE Audio's own type: a headset is headphones; a speaker, a broadcast or a hearing aid isn't.
     *  2. Its Bluetooth class: headphones, wearable headset, hands-free = yes; loudspeaker, car, hi-fi, TV and video = no.
     *  3. Its name, when the class doesn't say (many earbuds report "uncategorised" or "portable audio").
     *  4. Still unknown: headphones if it also has a hands-free (mic) link, else not.
     * (Android's own device-type metadata would say it outright, but only system apps may read it.)
     */
    private fun classify(ds: List<AudioDeviceInfo>, address: String, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= 31) {
            if (ds.any { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }) return true
            if (ds.any { it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER || it.type == 30 /* TYPE_BLE_BROADCAST */ }) return false
        }
        if (ds.any { it.type == AudioDeviceInfo.TYPE_HEARING_AID }) return false
        when (deviceClass(address)) {
            BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> return true
            BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO,
            BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO, BluetoothClass.Device.AUDIO_VIDEO_SET_TOP_BOX,
            BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_VIDEO_MONITOR,
            BluetoothClass.Device.AUDIO_VIDEO_VCR, BluetoothClass.Device.AUDIO_VIDEO_VIDEO_CONFERENCING -> return false
        }
        if (SPEAKER_NAMES.containsMatchIn(name)) return false
        if (HEADPHONE_NAMES.containsMatchIn(name)) return true
        return ds.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    @Suppress("MissingPermission")
    private fun deviceClass(address: String): Int? = if (address.isBlank()) null else
        runCatching { BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)?.bluetoothClass?.deviceClass }.getOrNull()

    private val BT_OUTPUTS = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        26 /* TYPE_BLE_HEADSET */, 27 /* TYPE_BLE_SPEAKER */, 30 /* TYPE_BLE_BROADCAST */, AudioDeviceInfo.TYPE_HEARING_AID)
    private val HEADPHONE_NAMES = Regex("""(?i)(buds|airpods|earbuds|earphone|headphone|headset|beats|\bwh-|\bwf-|\bwi-|quietcomfort|\bqc ?\d|jabra|freebuds|soundcore (life|liberty|space)|nothing ear|pixel buds|momentum|arctis|inzone|pulse (elite|explore|3d)|hyperx|razer|steelseries|sennheiser|\bear ?\(|\bear ?\d)""")
    private val SPEAKER_NAMES = Regex("""(?i)(speaker|soundbar|sound bar|boombox|partybox|soundlink|\bflip ?\d|\bcharge ?\d|xtreme|wonderboom|megaboom|\bboom\b|sonos|\becho\b|\bnest\b|homepod|\btv\b|bravia|\bcar\b|carplay|android auto)""")
}
