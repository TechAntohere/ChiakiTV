package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.view.InputDevice
import com.metallic.chiaki.cloudpadui.data.DualSenseControllerStatusMonitor

data class ControllerUi(
    val deviceId: Int,
    val player: Int,
    val name: String,
    val edge: Boolean,
    val pct: Int?,
    val charging: Boolean,
    val low: Boolean,
    val detail: String? = null,
    val psn: String? = null,
    val leds: List<Int>,
    val lb: Long,
    val descriptor: String = "",  // stable per physical controller (InputDevice.getDescriptor)
    val colorName: String? = null, // DualSense body colour from the factory serial ("White", "Grey Camouflage", ...)
    val micMuted: Boolean? = null, // its mute button's state, null = not read
    val wired: Boolean = false,    // on a cable (else Bluetooth)
    val wireless: Boolean = false  // known to be on Bluetooth
)

object ControllerDevices {
    /** Last DualSense status read on Home (shell colour, battery, jack). The stream screen doesn't run that reader
     *  (the stream owns the controller's output), so its sidebar shows the shell colour from here. */
    @Volatile var lastDualSense: com.metallic.chiaki.cloudpadui.data.DualSenseControllerStatusMonitor.State? = null
    /** when [lastDualSense] was read (elapsedRealtime): nothing on Home reads the pads during a stream */
    @Volatile var lastDualSenseAt = 0L

    @Volatile private var lastDebug = ""
    private fun isSony(d: InputDevice) =
        d.vendorId == 0x054c || d.name.contains("DualSense", true) || d.name.contains("Wireless Controller", true)

    /** Debug label only: which address (if any) this pad was matched to. */
    private fun btAddress(d: InputDevice): String? = matchedAddress[d.id]
    private val matchedAddress = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /**
     * Does [mac] belong to [d]? InputDevice.getBluetoothAddress() is a blocked hidden API, but Android's descriptor
     * is sha1(":%04x:%04x:" vendor/product + "uniqueId:" + uniq), and for a Bluetooth HID pad uniq is its MAC
     * (hid-playstation: lowercase "%pMR"). Hash the monitor's address and compare — no permission, no hidden API.
     */
    private fun descriptorMatches(d: InputDevice, mac: String): Boolean {
        fun sha1(s: String) = java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        val prefix = ":%04x:%04x:uniqueId:".format(d.vendorId, d.productId)
        val desc = d.descriptor ?: return false
        return sha1(prefix + mac.lowercase()) == desc || sha1(prefix + mac.uppercase()) == desc
    }

    fun connected(context: Context, dualSense: DualSenseControllerStatusMonitor.State? = null): List<ControllerUi> {
        val colors = longArrayOf(0xFF1F6BFF, 0xFFFF2A4A, 0xFF20D27A, 0xFFFF5FC8, 0xFFFFFFFF)
        // the wired pad the app holds in a stream is player 1, and no input device of Android's meanwhile
        val held = com.metallic.chiaki.dualsense.DualSenseUsb.held
        val wiredId = held?.deviceId ?: com.metallic.chiaki.dualsense.DualSenseUsb.wiredInputDevice(context)?.id
        val first = if (held != null) 1 else 0
        return listOfNotNull(held?.let { heldUi(it, dualSense) }) + InputDevice.getDeviceIds().toList().mapNotNull { deviceId -> InputDevice.getDevice(deviceId) }
            .filter { device -> device.id != held?.deviceId && device.isEnabled && Gamepads.isController(device) }   // TV remotes aren't players
            .distinctBy { it.id }
            // Player 1 is the pad on the main profile (the one that drives the menus, InputGate), then connection
            // order. Numbering by connection order alone labelled the wrong pad "Player 1" when the other one
            // connected first.
            .sortedBy { d -> if (Accounts.accountFor(d.descriptor.orEmpty())?.let { Accounts.isMain(it) } == true) 0 else 1 }
            .let { pads ->
                // The DualSense status monitor reads ONE controller over its Bluetooth link. Only apply its colour /
                // battery / jack to that controller (matched by Bluetooth address); with a single DualSense connected
                // the match is unambiguous. Every other pad uses Android's own per-device battery reading.
                val sonyCount = pads.count { isSony(it) }
                val readings = dualSense?.takeIf { it.connected }?.devices.orEmpty()
                pads.mapIndexed { index, device ->
                    // each DualSense takes the reading whose Bluetooth address hashes to its descriptor;
                    // a lone DualSense with a lone reading is unambiguous
                    val reading = readings.firstOrNull { isSony(device) && descriptorMatches(device, it.address) }
                        ?: readings.singleOrNull()?.takeIf { sonyCount == 1 && isSony(device) }
                    if (reading != null) matchedAddress[device.id] = reading.address else matchedAddress.remove(device.id)
                    Triple(index + first, device, reading)
                }.also { list ->
                    val dbg = list.joinToString { (_, d, rd) -> "${d.id}:${btAddress(d)}->${rd?.address}" } + " | readings=" + readings.map { it.address }
                    if (dbg != lastDebug) { lastDebug = dbg; android.util.Log.d("ControllerDevices", dbg) }
                }
            }
            .map { (index, device, reading) ->
                val capacity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    device.batteryState.capacity.takeIf { !it.isNaN() }?.times(100f)?.toInt()?.coerceIn(0, 100)
                } else null
                val charging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    device.batteryState.status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        device.batteryState.status == BatteryManager.BATTERY_STATUS_FULL
                } else false
                val sony = isSony(device)
                val realBattery = reading?.batteryPercent ?: capacity
                // on the cable it charges: some tablets never say so
                val realCharging = reading?.charging ?: (charging || device.id == wiredId)
                ControllerUi(
                    deviceId = device.id,
                    player = index + 1,
                    // Android reports "Wireless Controller" for every DualSense; name it properly
                    name = when {
                        // (a phone's widgets and menus have no room for all of it)
                        sony && device.name.contains("Edge", true) -> if (com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) "DualSense Edge" else "DualSense Edge Wireless Controller"
                        sony -> if (com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) "DualSense" else "DualSense Wireless Controller"
                        else -> device.name.ifBlank { "Game controller" }
                    },
                    // the id too: a generic driver can leave "Edge" out of the name
                    edge = device.name.contains("Edge", ignoreCase = true) || (device.vendorId == 0x054c && device.productId == 0x0df2),
                    pct = realBattery,
                    charging = realCharging,
                    low = realBattery != null && realBattery <= 20,
                    detail = reading?.let { if (it.headphonesPlugged) "Jack plugged" else "Jack unplugged" },
                    leds = List(5) { if (it == index.coerceAtMost(4)) 1 else 0 },
                    lb = reading?.takeIf { it.shellColorName != null }?.let { 0xFF000000 or (it.shellColor.toLong() and 0xFFFFFF) }
                        ?: colors[index % colors.size],
                    colorName = reading?.shellColorName
                        ?.split(' ')?.joinToString(" ") { w -> w.replaceFirstChar { c -> c.titlecase() } },
                    descriptor = device.descriptor.orEmpty(),
                    micMuted = reading?.micMuted,
                    wired = device.id == wiredId,
                    // Android doesn't say how a pad is connected: a pad that isn't on the cable is on Bluetooth, built-in
                    // ones and dongles aside
                    wireless = sony && device.id != wiredId
                )
            }
    }

    private fun heldUi(h: com.metallic.chiaki.dualsense.DualSenseUsb.Held, dualSense: DualSenseControllerStatusMonitor.State?): ControllerUi {
        val usb = com.metallic.chiaki.dualsense.DualSenseUsb
        val reading = dualSense?.devices?.firstOrNull { it.address.equals(h.address, true) }
        val phone = com.metallic.chiaki.cloudpadui.ui.PhoneUi.active
        return ControllerUi(
            deviceId = h.deviceId, player = 1,
            name = (if (h.edge) "DualSense Edge" else "DualSense") + if (phone) "" else " Wireless Controller",
            edge = h.edge, pct = usb.battery, charging = usb.charging || usb.battery == null,
            low = usb.battery?.let { it <= 20 } == true,
            detail = if (usb.battery == null) null else if (usb.headphonesPlugged) "Jack plugged" else "Jack unplugged",
            leds = listOf(1, 0, 0, 0, 0),
            lb = reading?.takeIf { it.shellColorName != null }?.let { 0xFF000000 or (it.shellColor.toLong() and 0xFFFFFF) } ?: 0xFF1F6BFF,
            colorName = reading?.shellColorName?.split(' ')?.joinToString(" ") { w -> w.replaceFirstChar { c -> c.titlecase() } },
            descriptor = h.descriptor, wired = true, micMuted = usb.muted
        )
    }
}

/**
 * Each DualSense's headphone jack during a stream, as the stream's own jack poller reads it (Bluetooth address, upper
 * case -> plugged; "*" for the lone pad of a single-controller stream, whose engine isn't pinned to an address). The
 * controller card shows its headphone volume only while a headset is in. Cleared when the stream ends; on Home the
 * DualSense status reading (ControllerUi.detail) is used instead.
 */
object ControllerJacks {
    val plugged = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun set(address: String?, isPlugged: Boolean) {
        val key = address?.uppercase() ?: "*"
        main.post { plugged[key] = isPlugged }
    }

    fun clear() = main.post { plugged.clear() }
    fun forget(address: String?) { val key = address?.uppercase() ?: return; main.post { plugged.remove(key) } }

    /** Whether [c]'s jack has a headset in: the stream's reading of it, else Home's status reading. */
    fun isPlugged(c: ControllerUi, address: String?): Boolean =
        address?.uppercase()?.let { plugged[it] } ?: plugged["*"] ?: (c.detail == "Jack plugged")
}
