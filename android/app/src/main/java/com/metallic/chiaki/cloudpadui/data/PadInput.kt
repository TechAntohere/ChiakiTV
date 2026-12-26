package com.metallic.chiaki.cloudpadui.data

import android.hardware.Sensor
import android.os.Build
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * What the controllers really send, and the DualSense Edge's buttons.
 *
 * Log (tag PadInput, warning level: release keeps it): each controller once, its first presses (button code, the kernel's
 * raw code, whether anything claimed it) and a count of stick events at two points, which shows whether input arrives at
 * all and whether a view swallows it before the stream sees it.
 *
 * Edge (054c:0df2): Android 14+ ships two key maps, one for the kernel's Sony driver and one for the generic driver, which
 * numbers the buttons differently. KeyMap tries the Sony one, and any failure to load it (it needs a kernel config check to
 * pass) falls to the other, whichever driver is really running: buttons shifted. Before Android 14 there's neither and
 * Generic.kl applies. Here the raw code decides, as Moonlight does for Sony pads, and only when the result differs from what
 * Android sent; a plain DualSense never comes through here.
 * The Fn buttons and paddles aren't in either map: a new kernel reports them as BTN_TRIGGER_HAPPY1-4, handed on here as
 * BUTTON_13-16 so Remap can bind them (they do nothing until then). An older kernel doesn't report them at all.
 */
object PadInput {
    private const val TAG = "PadInput"
    private const val SONY = 0x054c
    private const val EDGE = 0x0df2
    private const val KEY_LOG_LIMIT = 200
    private const val MOTION_LOG_EVERY = 5000

    /** AOSP Vendor_054c_Product_0df2.kl: raw codes from the kernel's Sony driver (hid-playstation). */
    private val SONY_DRIVER = mapOf(
        0x130 to KeyEvent.KEYCODE_BUTTON_A, 0x131 to KeyEvent.KEYCODE_BUTTON_B,
        0x133 to KeyEvent.KEYCODE_BUTTON_Y, 0x134 to KeyEvent.KEYCODE_BUTTON_X,
        0x136 to KeyEvent.KEYCODE_BUTTON_L1, 0x137 to KeyEvent.KEYCODE_BUTTON_R1,
        0x138 to KeyEvent.KEYCODE_BUTTON_L2, 0x139 to KeyEvent.KEYCODE_BUTTON_R2,
        0x13a to KeyEvent.KEYCODE_BUTTON_SELECT, 0x13b to KeyEvent.KEYCODE_BUTTON_START,
        0x13c to KeyEvent.KEYCODE_BUTTON_MODE,
        0x13d to KeyEvent.KEYCODE_BUTTON_THUMBL, 0x13e to KeyEvent.KEYCODE_BUTTON_THUMBR,
    )

    /** AOSP Vendor_054c_Product_0df2_fallback.kl: raw codes from the generic HID driver. */
    private val GENERIC_DRIVER = mapOf(
        304 to KeyEvent.KEYCODE_BUTTON_X, 305 to KeyEvent.KEYCODE_BUTTON_A,
        306 to KeyEvent.KEYCODE_BUTTON_B, 307 to KeyEvent.KEYCODE_BUTTON_Y,
        308 to KeyEvent.KEYCODE_BUTTON_L1, 309 to KeyEvent.KEYCODE_BUTTON_R1,
        310 to KeyEvent.KEYCODE_BUTTON_L2, 311 to KeyEvent.KEYCODE_BUTTON_R2,
        312 to KeyEvent.KEYCODE_BUTTON_SELECT, 313 to KeyEvent.KEYCODE_BUTTON_START,
        314 to KeyEvent.KEYCODE_BUTTON_THUMBL, 315 to KeyEvent.KEYCODE_BUTTON_THUMBR,
        316 to KeyEvent.KEYCODE_BUTTON_MODE, 317 to KeyEvent.KEYCODE_BUTTON_1,
    )

    /** BTN_TRIGGER_HAPPY1-4: left Fn, right Fn, left paddle, right paddle (hid-playstation). Same on any driver. */
    private val EXTRA_BUTTONS = mapOf(
        0x2c0 to KeyEvent.KEYCODE_BUTTON_13, 0x2c1 to KeyEvent.KEYCODE_BUTTON_14,
        0x2c2 to KeyEvent.KEYCODE_BUTTON_15, 0x2c3 to KeyEvent.KEYCODE_BUTTON_16,
    )

    private val seen = ConcurrentHashMap.newKeySet<Int>()
    private val motionCounts = ConcurrentHashMap<String, Long>()
    private val crossedAxes = ConcurrentHashMap.newKeySet<Int>()
    private val sonyDriver = ConcurrentHashMap<Int, Boolean>()
    @Volatile private var keysLogged = 0

    private fun isEdge(device: InputDevice?) = device != null && device.vendorId == SONY && device.productId == EDGE

    /** Motion sensors as an input device of their own only come from the Sony driver. Before Android 12 they can't be asked for. */
    private fun usesSonyDriver(device: InputDevice): Boolean = sonyDriver.getOrPut(device.id) {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { device.sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null }.getOrDefault(false)
    }

    /** The event with the Edge's right button code; the same object for everything else. */
    fun normalize(event: KeyEvent): KeyEvent {
        // a controller or remote is being used: the phone layout shows its selector again
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_BACK &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN)
            com.metallic.chiaki.cloudpadui.ui.PhoneUi.usedController()
        val device = event.device
        if (!isEdge(device) || device == null || event.scanCode == 0) return event
        val sony = usesSonyDriver(device)
        val code = EXTRA_BUTTONS[event.scanCode] ?: (if (sony) SONY_DRIVER else GENERIC_DRIVER)[event.scanCode] ?: return event
        // Sony driver read through the generic map: the triggers and the right stick are crossed the same way
        if (sony && code != event.keyCode && GENERIC_DRIVER[event.scanCode] == event.keyCode && crossedAxes.add(device.id))
            Log.w(TAG, "${device.name}: Sony driver with the generic key map, uncrossing the triggers and right stick")
        if (code == event.keyCode) return event
        return KeyEvent(
            event.downTime, event.eventTime, event.action, code, event.repeatCount, event.metaState,
            event.deviceId, event.scanCode, event.flags, event.source
        )
    }

    private enum class AxisLayout { NORMAL, GENERIC_SONY, GENERIC_HID }
    private val axisLayouts = ConcurrentHashMap<Int, AxisLayout>()

    /** Only Generic.kl gives a pad AXIS_RX. The Sony driver's right stick is ABS_RX / RY, the generic driver's triggers are. */
    private fun axisLayout(event: MotionEvent): AxisLayout = axisLayouts.getOrPut(event.deviceId) {
        val device = event.device
        when {
            !isEdge(device) || device == null || device.getMotionRange(MotionEvent.AXIS_RX) == null -> AxisLayout.NORMAL
            usesSonyDriver(device) -> AxisLayout.GENERIC_SONY
            else -> AxisLayout.GENERIC_HID
        }
    }

    /**
     * The value of [axis] (the app's meaning: Z / RZ right stick, L / R trigger) where an Edge's key map put it elsewhere;
     * null when it's where it belongs. A trigger on a stick axis rests at -1 and has to become 0..1, and the other way round.
     */
    fun edgeAxis(event: MotionEvent, axis: Int): Float? {
        fun trigger(from: Int) = (event.getAxisValue(from) + 1f) / 2f
        if (event.deviceId in crossedAxes) return when (axis) {
            MotionEvent.AXIS_LTRIGGER -> trigger(MotionEvent.AXIS_Z)
            MotionEvent.AXIS_RTRIGGER -> trigger(MotionEvent.AXIS_RZ)
            MotionEvent.AXIS_Z -> event.getAxisValue(MotionEvent.AXIS_LTRIGGER) * 2f - 1f
            MotionEvent.AXIS_RZ -> event.getAxisValue(MotionEvent.AXIS_RTRIGGER) * 2f - 1f
            else -> null
        }
        return when (axisLayout(event)) {
            AxisLayout.NORMAL -> null
            AxisLayout.GENERIC_SONY -> when (axis) {
                MotionEvent.AXIS_LTRIGGER -> trigger(MotionEvent.AXIS_Z)
                MotionEvent.AXIS_RTRIGGER -> trigger(MotionEvent.AXIS_RZ)
                MotionEvent.AXIS_Z -> event.getAxisValue(MotionEvent.AXIS_RX)
                MotionEvent.AXIS_RZ -> event.getAxisValue(MotionEvent.AXIS_RY)
                else -> null
            }
            AxisLayout.GENERIC_HID -> when (axis) {
                MotionEvent.AXIS_LTRIGGER -> trigger(MotionEvent.AXIS_RX)
                MotionEvent.AXIS_RTRIGGER -> trigger(MotionEvent.AXIS_RY)
                else -> null
            }
        }
    }

    private fun describe(device: InputDevice?) {
        if (device == null || !seen.add(device.id)) return
        val axes = device.motionRanges.map { MotionEvent.axisToString(it.axis).removePrefix("AXIS_") }.distinct()
        Log.w(TAG, "controller ${device.id} '${device.name}' %04x:%04x sources=0x%x controller=${Gamepads.isController(device)} "
            .format(device.vendorId, device.productId, device.sources) +
            "sonyDriver=${usesSonyDriver(device)} axes=$axes")
    }

    /** First presses: [raw] as Android delivered it, [sent] what the app used, [claimed] whether anything took it. */
    fun logKey(place: String, raw: KeyEvent, sent: KeyEvent, claimed: Boolean) {
        if (raw.action != KeyEvent.ACTION_DOWN || raw.repeatCount != 0 || raw.scanCode == 0 || keysLogged >= KEY_LOG_LIMIT) return
        describe(raw.device)
        keysLogged++
        val code = if (sent.keyCode == raw.keyCode) KeyEvent.keyCodeToString(raw.keyCode)
            else "${KeyEvent.keyCodeToString(raw.keyCode)} -> ${KeyEvent.keyCodeToString(sent.keyCode)}"
        Log.w(TAG, "$place: device ${raw.deviceId} $code raw=0x%x claimed=$claimed".format(raw.scanCode))
    }

    /** Counted per place: "window" is before any view can take it, "stream" is what reached the stream's own handler. */
    fun logMotion(place: String, event: MotionEvent) {
        if (event.source and InputDevice.SOURCE_CLASS_JOYSTICK != InputDevice.SOURCE_CLASS_JOYSTICK) return
        describe(event.device)
        val count = (motionCounts[place] ?: 0L) + 1
        motionCounts[place] = count
        if (count == 1L || count % MOTION_LOG_EVERY == 0L)
            Log.w(TAG, "$place: $count stick events, latest from device ${event.deviceId}")
    }
}
