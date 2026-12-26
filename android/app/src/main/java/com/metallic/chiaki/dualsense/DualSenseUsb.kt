// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.dualsense

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import com.metallic.chiaki.cloudpadui.data.ControllerJacks
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.TriggerEffectsEvent
import com.metallic.chiaki.stream.DualSenseBtStreamFeedback
import com.metallic.chiaki.stream.HapticHandleSplit
import com.metallic.chiaki.stream.SonyHapticFilter
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

/**
 * A DualSense on a cable, whole: adaptive triggers, lights, mute button, speaker, headphone jack, microphone, HD haptics.
 *
 * Android only gives apps the buttons of a wired pad, so while the app is on screen (Home or a stream) it takes the pad
 * over ([take]) and drives it itself; Android gets it back when the app leaves the screen. While it is held it is no Android input device: its buttons
 * and sticks are handed to the focused window as the key and stick events Android would have sent, with the device id it
 * had, so mappings, menus and the stream keep working as they are. Player 1's pad only.
 */
object DualSenseUsb
{
	private const val TAG = "DualSenseUsb"
	private const val SONY = 0x054c
	private const val DUALSENSE = 0x0ce6
	private const val EDGE = 0x0df2
	private const val PERMISSION = "com.metallic.chiaki.DUALSENSE_USB"

	/** Home: how the pad in hand is turning (rad/s: nose up, to the left, rolled to the left), on the reader's thread. */
	@Volatile var sway: ((x: Float, y: Float, z: Float, atNs: Long) -> Unit)? = null
	/** Where touchpad and motion go: player 1's input of the stream. Called on the main thread. */
	interface Input
	{
		fun usbMotion(gx: Float, gy: Float, gz: Float, ax: Float, ay: Float, az: Float, timestampNs: Long)
		/** [x] and [y] of the two fingers in the pad's 1920 x 1080, -1 = not touching. */
		fun usbTouch(x: IntArray, y: IntArray, click: Boolean)
		fun usbPadGone()
	}
	@Volatile var input: Input? = null

	/** What Android knew the pad as, before it was taken over. */
	class Held(val deviceId: Int, val descriptor: String, val name: String, val edge: Boolean)
	{
		@Volatile var address: String? = null
	}
	/** From just before the pad leaves Android until it is given back. */
	@Volatile var held: Held? = null
		private set
	@Volatile private var pad: DualSenseUsbPad? = null
	val holds: Boolean get() = held != null
	/** The last button, stick or D-pad press: Android doesn't see them, so it would switch the screen off meanwhile. */
	@Volatile var pressedAt = 0L
		internal set
	/** When the last pad went back to Android: it shows up there as a new device, which isn't news. */
	@Volatile private var givenBackAt = 0L
	val justGivenBack: Boolean get() = givenBackAt != 0L && SystemClock.elapsedRealtime() - givenBackAt < 5_000L

	/** Player 1's headphone jack, as the Bluetooth engines report it to the stream. */
	@Volatile var jackListener: ((Boolean) -> Unit)? = null

	/** Taken over, given back or unplugged. On the main thread. */
	val listeners = CopyOnWriteArraySet<() -> Unit>()
	internal val main = Handler(Looper.getMainLooper())
	private fun changed() { main.post { listeners.forEach { it() } } }

	/** What the stream wants on the pad: kept here, so a pad taken over later (or again) starts with it. */
	internal val wanted = DualSenseUsbState()
	/** Its look outside a stream: triggers loose, the player light on, and Home's lightbar colour (HomeLightbar). */
	private val home = DualSenseUsbState()
	/** The stream on screen, null on Home: only then do the game's effects reach the pad. */
	@Volatile private var stream: Any? = null
	/** What the pad gets right now. Under [wanted]'s lock. */
	internal val now: DualSenseUsbState get() = if(stream != null) wanted else home
	/** Tried out by hand (the tips' trigger page, the Debug tests): over whatever else is on the pad. Under [wanted]'s lock. */
	internal var tryRight: ByteArray? = null
		private set
	internal var tryLeft: ByteArray? = null
		private set
	internal var tryRgb: Int? = null
		private set
	internal var tryMask: Int? = null
		private set
	/** Its mute button's state: the orange light, and the microphone off in the pad itself. */
	@Volatile var muted = false
		internal set

	private fun manager(context: Context) = context.getSystemService(Context.USB_SERVICE) as? UsbManager

	private fun find(context: Context): UsbDevice? = runCatching {
		manager(context)?.deviceList?.values?.firstOrNull { it.vendorId == SONY && (it.productId == DUALSENSE || it.productId == EDGE) }
	}.getOrNull()

	/** The Android input device of the pad on the cable; null when there is none, or it can't be told from the others. */
	fun wiredInputDevice(context: Context): InputDevice?
	{
		val usb = find(context) ?: return null
		val pads = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
			.filter { it.vendorId == SONY && it.productId == usb.productId && com.metallic.chiaki.stream.DualSenseAddresses.isDualSense(it) }
		// one left that isn't called what the wired one was: another pad, on Bluetooth
		if(pads.size <= 1) return pads.firstOrNull()?.takeIf { d -> wiredName.let { it == null || it == d.name } }
		wiredName?.let { name -> pads.singleOrNull { it.name == name }?.let { return it } }
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
		// a wired one always charges
		return pads.filter { d ->
			val s = runCatching { d.batteryState.status }.getOrDefault(BatteryManager.BATTERY_STATUS_UNKNOWN)
			s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
		}.singleOrNull()
	}

	/** What Android calls the pad on the cable (not the same as on Bluetooth), once it has been taken over. */
	@Volatile private var wiredName: String? = null

	fun descriptorOf(deviceId: Int): String? = held?.takeIf { it.deviceId == deviceId }?.descriptor
	/** The held pad's Bluetooth address when it is [deviceId] (its volumes are kept by address). */
	fun addressOf(deviceId: Int): String? = held?.takeIf { it.deviceId == deviceId }?.address
	val address: String? get() = held?.address

	// ---- permission ----

	private var askedFor: String? = null

	/** Home: Android's own question, once each time a pad is plugged in. Without it the pad stays a normal gamepad. */
	@SuppressLint("MutableImplicitPendingIntent")
	fun askPermission(context: Context)
	{
		val usb = find(context) ?: return
		val manager = manager(context) ?: return
		if(holds || manager.hasPermission(usb) || askedFor == usb.deviceName) return
		askedFor = usb.deviceName
		Log.w(TAG, "wired DualSense: asking for access")
		runCatching {
			manager.requestPermission(usb, PendingIntent.getBroadcast(context, 0,
				Intent(PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE))
		}.onFailure { Log.w(TAG, "could not ask for access", it) }
	}

	// ---- taking over and giving back ----

	/** The screens that want the pad: Home while it is on screen, the stream's own feedback manager. */
	private val owners = HashSet<Any>()
	private val life = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "DualSenseUsbLife").apply { isDaemon = true } }
	/** Between Home and a stream nobody wants the pad for a moment: it isn't given back for that. */
	private const val HANDOVER_MS = 1500L
	const val HOME = "home"

	/** [owner] is coming on screen: the pad isn't given back meanwhile. Any thread. */
	fun claim(owner: Any) { synchronized(owners) { owners += owner } }

	/** A new stream: nothing of the last one's effects. */
	fun newStream() = synchronized(wanted) { wanted.reset() }

	/** The stream [owner] is on screen: the pad is its. Not on the main thread. */
	fun holdForStream(context: Context, owner: Any)
	{
		claim(owner)
		synchronized(wanted) { stream = owner }
		take(context, quiet = false)
		pad?.let { it.announce(); it.wake() }
	}

	/** [owner] left the screen. The pad goes back to Android unless another screen of the app has it. Any thread. */
	fun release(owner: Any)
	{
		synchronized(owners) { owners -= owner }
		synchronized(wanted) {
			if(stream === owner) { stream = null; pad?.let { it.rumble(0, 0); it.wake() } }
		}
		life.schedule({ giveUpIfFree() }, HANDOVER_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
	}

	/** Android wouldn't let go of this one: not tried again until it is plugged in anew, or Home comes back. */
	@Volatile private var refused: String? = null
	private var waits = 0

	/** Home came on screen: a pad held already is told about at once, one that couldn't be had gets another try. */
	fun homeShown() { claim(HOME); refused = null; waits = 0; if(pad != null) changed() }

	/** Home, once a second: takes the pad as soon as it can be had. [keyboard]: the TV's on-screen keyboard is up, which
	 *  only a controller of Android's own can type on. Not on the main thread. */
	fun homeTick(context: Context, keyboard: Boolean)
	{
		if(keyboard) { giveUp(); return }
		if(pad != null) return
		val usb = find(context) ?: run { refused = null; waits = 0; return }
		if(usb.deviceName == refused || manager(context)?.hasPermission(usb) != true) return
		// which controller is player 1 is Home's to say, and it takes a moment as the app opens
		val playerOne = com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId?.let { InputDevice.getDevice(it) }
		val pads = InputDevice.getDeviceIds().count { com.metallic.chiaki.cloudpadui.data.Gamepads.isController(InputDevice.getDevice(it)) }
		if(playerOne == null && pads > 1 && ++waits <= 3) return
		take(context, quiet = true)
	}

	/** The input device of the pad on the cable; it can take a moment (just plugged in, or just given back). */
	private fun awaitDevice(app: Context, manager: UsbManager, usb: UsbDevice): InputDevice?
	{
		fun wait(): InputDevice?
		{
			val until = SystemClock.uptimeMillis() + 1500L
			while(true)
			{
				wiredInputDevice(app)?.let { return it }
				if(find(app)?.deviceName != usb.deviceName || SystemClock.uptimeMillis() > until) return null
				SystemClock.sleep(50)
			}
		}
		wait()?.let { return it }
		val any = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.any { it.vendorId == SONY && it.productId == usb.productId }
		if(any) return null
		// the app was stopped while it held the pad: Android never got it back
		Log.w(TAG, "wired DualSense without an input device: handing it back to Android first")
		runCatching { DualSenseUsbPad.handBack(manager, usb) }
		return wait()
	}

	@Synchronized
	private fun giveUpIfFree() { if(synchronized(owners) { owners.isEmpty() }) giveUp() }

	@Synchronized
	private fun take(context: Context, quiet: Boolean)
	{
		if(pad != null) { changed(); return }
		// its screen went away again meanwhile
		if(synchronized(owners) { owners.isEmpty() }) return
		val app = context.applicationContext
		val usb = find(app) ?: return
		val manager = manager(app) ?: return
		if(!manager.hasPermission(usb)) { Log.w(TAG, "wired DualSense without access: a normal gamepad"); return }
		val device = awaitDevice(app, manager, usb) ?: run { if(!quiet) Log.w(TAG, "wired DualSense: its input device isn't clear"); return }
		val playerOne = com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId
		if(playerOne != null && playerOne != device.id && InputDevice.getDevice(playerOne) != null)
		{
			if(!quiet) Log.w(TAG, "wired DualSense isn't player 1's: a normal gamepad")
			return
		}
		held = Held(device.id, device.descriptor.orEmpty(), device.name.orEmpty(), usb.productId == EDGE)
		val opened = runCatching { DualSenseUsbPad.open(app, manager, usb, held!!) }
			.onFailure { Log.w(TAG, "taking the pad over failed", it) }.getOrNull()
		if(opened == null) { refused = usb.deviceName; held = null; changed(); return }
		pad = opened
		wiredName = held?.name
		opened.begin()
		changed()
	}

	@Synchronized
	private fun giveUp()
	{
		val p = pad ?: return
		pad = null
		p.close(unplugged = false)
		givenBackAt = SystemClock.elapsedRealtime()
		held = null
		main.post { input?.usbPadGone() }
		changed()
	}

	/** Its reader found it gone (the cable came out). */
	internal fun lost(p: DualSenseUsbPad)
	{
		Thread({
			synchronized(this) {
				if(pad !== p) return@Thread
				pad = null
				p.close(unplugged = true)
				held = null
				Log.w(TAG, "unplugged")
			}
			main.post { input?.usbPadGone() }
			changed()
		}, "DualSenseUsbLost").start()
	}

	// ---- what the stream sends (player 1's); each returns whether the wired pad took it ----

	fun rumble(left: Int, right: Int): Boolean { val p = pad ?: return false; if(stream != null) p.rumble(left, right); return true }

	fun triggers(event: TriggerEffectsEvent?): Boolean
	{
		synchronized(wanted) {
			wanted.rightTrigger = pack(event?.rightType, event?.rightData)
			wanted.leftTrigger = pack(event?.leftType, event?.leftData)
		}
		return push()
	}

	private fun pack(type: Int?, data: ByteArray?): ByteArray
	{
		val b = ByteArray(11)
		b[0] = (type ?: DualSenseUsbState.TRIGGER_OFF).toByte()
		if(data != null) System.arraycopy(data, 0, b, 1, minOf(10, data.size))
		return b
	}

	fun player(index: Int): Boolean
	{
		synchronized(wanted) { wanted.playerMask = DualSenseBtStreamFeedback.playerLedMaskFor(index) }
		return push()
	}

	fun lightbar(red: Int, green: Int, blue: Int): Boolean
	{
		synchronized(wanted) { wanted.rgb = (red and 0xFF shl 16) or (green and 0xFF shl 8) or (blue and 0xFF) }
		return push()
	}

	// ---- Home's look, and trying things out; each returns whether there is a wired pad for it ----

	/** Home's lightbar colour (0 = off) and player lights, when the pad at [address] is the wired one. */
	fun homeLights(address: String?, player: Int, rgb: Int): Boolean
	{
		if(pad == null || !mine(address)) return false
		synchronized(wanted) { home.rgb = rgb and 0xFFFFFF; home.playerMask = DualSenseBtStreamFeedback.playerLedMaskFor(player) }
		return push()
	}

	/** Trigger effects tried out by hand; null takes them off again. */
	fun tryTriggers(event: TriggerEffectsEvent?): Boolean
	{
		synchronized(wanted) {
			// 0 is "off" on the page: the pad's own word for it lets the trigger go all the way back
			tryRight = event?.let { pack(it.rightType.takeIf { t -> t != 0 }, it.rightData) }
			tryLeft = event?.let { pack(it.leftType.takeIf { t -> t != 0 }, it.leftData) }
		}
		return push()
	}

	/** Debug tests: lights over the pad's own; null = its own again. */
	fun tryLights(rgb: Int?, player: Int?): Boolean
	{
		synchronized(wanted) { tryRgb = rgb; tryMask = player?.let { DualSenseBtStreamFeedback.playerLedMaskFor(it) } }
		return push()
	}

	fun tryRumble(left: Int, right: Int): Boolean { val p = pad ?: return false; p.rumble(left, right); return true }

	fun hapticIntensity(value: Int) { synchronized(wanted) { wanted.hapticIntensity = value }; push() }
	fun triggerIntensity(value: Int) { synchronized(wanted) { wanted.triggerIntensity = value }; push() }

	private fun push(): Boolean { val p = pad ?: return false; p.wake(); return true }

	/** The console's 3 kHz stereo haptics lane. */
	fun haptics(data: ByteArray): Boolean { val p = pad ?: return false; p.haptics(data); return true }

	/** One controller's volume by address (null = every pad). */
	fun speakerVolume(address: String?, percent: Int) { if(mine(address)) pad?.let { it.speakerVolume = percent.coerceIn(0, 100); it.wake() } }
	fun headphoneVolume(address: String?, percent: Int) { if(mine(address)) pad?.let { it.headphoneVolume = percent.coerceIn(0, 100); it.wake() } }
	private fun mine(address: String?) = address == null || address.equals(held?.address, true)

	/** The volume slider's click; false = not this pad's. */
	fun volumeClick(address: String?, percent: Int, headphone: Boolean): Boolean
	{
		val p = pad ?: return false
		if(!mine(address)) return false
		if(headphone) headphoneVolume(null, percent) else speakerVolume(null, percent)
		p.click()
		return true
	}

	/** The console's controller-speaker sound for player 1, signed 16-bit LE at 48 kHz. */
	fun speaker(data: ByteArray, channels: Int): Boolean { val p = pad ?: return false; if(!p.jack) p.sound(data, channels); return true }
	/** The stream's main mix: only through the pad's own jack. */
	fun mainMix(data: ByteArray, channels: Int) { pad?.takeIf { it.jack }?.sound(data, channels) }
	fun voice(pcm: ShortArray, frames: Int): Boolean { val p = pad ?: return false; p.voice(pcm, frames); return true }

	val headphonesPlugged: Boolean get() = pad?.jack == true
	val battery: Int? get() = pad?.battery
	val charging: Boolean get() = pad?.charging == true
	/** The lights as they are on the pad ([DualSenseBtStreamFeedback.lightsNow]'s form); null = no wired pad. */
	fun lightsOf(address: String?): Int? = if(pad == null || (address != null && !mine(address))) null
		else synchronized(wanted) { (wanted.playerMask and 0x1F shl 24) or wanted.rgb }

	// ---- microphone ----

	const val MIC_STREAM = 0
	const val MIC_PARTY = 1
	/** Debug "Controller mic: hear yourself" */
	const val MIC_TEST = 2

	/** The pad's microphone is the one to use: it is here, and no other one is picked in Audio input. */
	fun micInUse(): Boolean = pad?.hasMic == true && com.metallic.chiaki.cloudpadui.data.AudioDevices.padMicWanted()

	/** Mono 48 kHz until [out] is full: samples read, 0 = nothing in [ms], -1 = no such microphone. */
	fun readMic(reader: Int, out: ShortArray, ms: Int): Int = pad?.readMic(reader, out, ms) ?: -1
}

/** What the pad should show and feel like. */
internal class DualSenseUsbState
{
	companion object { const val TRIGGER_OFF = 5 }
	private fun off() = ByteArray(11).also { it[0] = TRIGGER_OFF.toByte() }
	var rgb = 0
	var playerMask = DualSenseBtStreamFeedback.playerLedMaskFor(1)
	var rightTrigger = off()
	var leftTrigger = off()
	var hapticIntensity = 1
	var triggerIntensity = 1

	fun reset()
	{
		rgb = 0; playerMask = DualSenseBtStreamFeedback.playerLedMaskFor(1)
		rightTrigger = off(); leftTrigger = off()
		hapticIntensity = 1; triggerIntensity = 1
	}

	// the console's strengths: 0 off, 1 strong, 2 medium, 3 weak; the pad takes how much to leave out
	val reduce: Int get() = (when(triggerIntensity) { 0 -> 0xF; 3 -> 0x9; 2 -> 0x6; else -> 0 } shl 4) or
		when(hapticIntensity) { 0 -> 0xF; 3 -> 0x3; 2 -> 0x2; else -> 0 }
	val hapticGain: Double get() = when(hapticIntensity) { 0 -> 0.0; 3 -> 0.33; 2 -> 0.5; else -> 1.0 }
}

/** The pad while the app holds it. */
internal class DualSenseUsbPad private constructor(
	private val app: Context,
	private val connection: UsbDeviceConnection,
	private val claimed: List<Int>,
	private val hidOut: android.hardware.usb.UsbEndpoint,
	private val handle: Long,
	private val info: DualSenseUsb.Held,
	private val calibration: Calibration,
	val hasMic: Boolean,
)
{
	companion object
	{
		private const val TAG = "DualSenseUsb"
		private const val RUMBLE_MIN_ON_MS = 30L
		private const val HAPTICS_QUIET_MS = 12L

		/** Takes every interface of the pad from Android; null when Android keeps its buttons. */
		fun open(app: Context, manager: UsbManager, usb: UsbDevice, held: DualSenseUsb.Held): DualSenseUsbPad?
		{
			val all = (0 until usb.interfaceCount).map { usb.getInterface(it) }
			val hid = all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: return null
			fun UsbInterface.end(dir: Int) = (0 until endpointCount).map { getEndpoint(it) }.firstOrNull { it.direction == dir }
			val hidIn = hid.end(UsbConstants.USB_DIR_IN) ?: return null
			val hidOut = hid.end(UsbConstants.USB_DIR_OUT) ?: return null
			fun iso(dir: Int) = all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.end(dir)?.type == UsbConstants.USB_ENDPOINT_XFER_ISOC }
			val sound = iso(UsbConstants.USB_DIR_OUT)
			val mic = iso(UsbConstants.USB_DIR_IN)
			val connection = manager.openDevice(usb) ?: return null
			val claimed = ArrayList<Int>()
			fun claim(i: UsbInterface): Boolean
			{
				if(i.id in claimed) return true
				return connection.claimInterface(i, true).also { if(it) claimed += i.id }
			}
			fun back()
			{
				claimed.forEach { DualSenseUsbNative.letGo(connection.fileDescriptor, it) }
				giveBack(connection.fileDescriptor, claimed)
				connection.close()
			}
			try
			{
				if(!claim(hid)) { Log.w(TAG, "Android keeps the pad"); back(); return null }
				// the sound interfaces: control, then each one switched on
				all.filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.alternateSetting == 0 }.forEach { claim(it) }
				val soundOn = sound != null && claim(sound) && connection.setInterface(sound)
				val micOn = mic != null && claim(mic) && connection.setInterface(mic)
				val calibration = Calibration(feature(connection, hid.id, 0x05, 41))
				held.address = feature(connection, hid.id, 0x09, 20)?.takeIf { it.size >= 7 }
					?.let { r -> (6 downTo 1).joinToString(":") { "%02X".format(r[it].toInt() and 0xFF) } }
				val micEnd = mic?.end(UsbConstants.USB_DIR_IN)
				val handle = DualSenseUsbNative.start(connection.fileDescriptor, hidIn.address,
					if(soundOn) sound!!.end(UsbConstants.USB_DIR_OUT)!!.address else 0,
					if(micOn) micEnd!!.address else 0, if(micOn) micEnd!!.maxPacketSize else 0, DebugFlags.hapticsReserveMs)
				if(handle == 0L) { back(); return null }
				Log.w(TAG, "taken over: ${held.name} sound=$soundOn mic=$micOn calibrated=${calibration.read}")
				return DualSenseUsbPad(app, connection, claimed, hidOut, handle, held, calibration, micOn)
			}
			catch(e: Exception) { back(); throw e }
		}

		/** Android's drivers back on a pad nobody holds any more. */
		fun handBack(manager: UsbManager, usb: UsbDevice)
		{
			val c = manager.openDevice(usb) ?: return
			try { giveBack(c.fileDescriptor, (0 until usb.interfaceCount).map { usb.getInterface(it).id }.distinct()) } finally { c.close() }
		}

		private fun feature(c: UsbDeviceConnection, iface: Int, id: Int, size: Int): ByteArray?
		{
			val b = ByteArray(size)
			val n = c.controlTransfer(0xa1, 1, 0x0300 or id, iface, b, size, 500)
			return b.takeIf { n == size && it[0].toInt() == id }
		}

		/** Android's drivers back on everything: the sound driver takes its interfaces together, so one call may cover them. */
		private fun giveBack(fd: Int, claimed: List<Int>)
		{
			for(i in claimed.sorted())
			{
				val e = DualSenseUsbNative.giveBack(fd, i)
				if(e != 0) Log.i(TAG, "interface $i already back, or not taken (errno $e)")
			}
		}

		/** The volume slider's click, 48 kHz stereo; read once. */
		private var clickPcm: ShortArray? = null
	}

	/** Gyro and accelerometer in rad/s and g, by the pad's own factory calibration (as Linux's hid-playstation). */
	class Calibration(r: ByteArray?)
	{
		val read = r != null
		private val gyro = FloatArray(3) { 1080f / 17_600f * DEG }
		private val accelBias = FloatArray(3)
		private val accel = FloatArray(3) { 1f / 8192f }
		init
		{
			if(r != null)
			{
				fun s(at: Int) = ((r[at].toInt() and 0xFF) or (r[at + 1].toInt() shl 8)).toShort().toInt()
				val speed = s(19) + s(21)
				for(i in 0..2)
				{
					val bias = s(1 + i * 2)
					val range = abs(s(7 + i * 4) - bias) + abs(s(9 + i * 4) - bias)
					if(range > 0 && speed > 0) gyro[i] = speed.toFloat() / range * DEG
					val plus = s(23 + i * 4)
					val span = plus - s(25 + i * 4)
					if(span > 0) { accelBias[i] = plus - span / 2f; accel[i] = 2f / span }
				}
			}
		}
		fun gyro(i: Int, raw: Int) = raw * gyro[i]
		fun accel(i: Int, raw: Int) = (raw - accelBias[i]) * accel[i]
		private companion object { const val DEG = (Math.PI / 180.0).toFloat() }
	}

	private val wanted get() = DualSenseUsb.wanted   // the lock for everything the pad should show
	@Volatile private var open = true
	@Volatile var jack = false
		private set
	@Volatile var battery: Int? = null
		private set
	@Volatile var charging = false
		private set
	@Volatile var speakerVolume = 100
	@Volatile var headphoneVolume = 100

	private val reader = Thread({ readLoop() }, "DualSenseUsbIn")
	private val writer = Thread({ writeLoop() }, "DualSenseUsbOut")

	fun begin()
	{
		val prefs = Preferences(app)
		speakerVolume = prefs.padSpeakerVolume(info.address)
		headphoneVolume = prefs.padHeadphoneVolume(info.address)
		writer.start()
		reader.start()
	}

	fun close(unplugged: Boolean)
	{
		// sound calls are inside use(): none is left in the native part once this has the lock
		synchronized(gate) { open = false }
		synchronized(out) { out.notifyAll() }
		runCatching { writer.join(600) }
		if(!unplugged) connection.bulkTransfer(hidOut, restReport(), 48, 300)
		DualSenseUsbNative.stop(handle)
		if(Thread.currentThread() !== reader) runCatching { reader.join(1000) }
		// a microphone reader woken by stop() leaves within its own wait
		val until = SystemClock.uptimeMillis() + 500
		while(synchronized(gate) { inside > 0 } && SystemClock.uptimeMillis() < until) SystemClock.sleep(2)
		if(synchronized(gate) { inside == 0 } && !reader.isAlive) DualSenseUsbNative.free(handle)
		if(!unplugged)
		{
			claimed.forEach { DualSenseUsbNative.letGo(connection.fileDescriptor, it) }
			giveBack(connection.fileDescriptor, claimed)
		}
		connection.close()
		if(jack) { jack = false; jackChanged(false, notice = false) }
		// on Bluetooth next, its own readings count again
		ControllerJacks.forget(info.address)
		DualSenseUsb.main.post { releaseEverything() }
	}

	private val gate = Any()
	private var inside = 0

	/** Runs [block] with the native part guaranteed to stay; [gone] once the pad is closing. */
	private inline fun <T> use(gone: T, block: () -> T): T
	{
		synchronized(gate) { if(!open) return gone; inside++ }
		try { return block() } finally { synchronized(gate) { inside-- } }
	}

	// ---------------- out: lights, triggers, rumble, volumes ----------------

	private val out = Object()
	private var dirty = true
	private var motorLeft = 0
	private var motorRight = 0
	/** The stop has come, but its start has to be felt first. */
	private var stopping = false
	private var startedAt = 0L

	fun wake() = synchronized(out) { dirty = true; out.notifyAll() }

	fun rumble(left: Int, right: Int) = synchronized(out) {
		if(left == 0 && right == 0) { if(motorLeft != 0 || motorRight != 0) stopping = true }
		else
		{
			if(motorLeft == 0 && motorRight == 0) startedAt = 0L
			motorLeft = left; motorRight = right
			stopping = false
			dirty = true
		}
		out.notifyAll()
	}

	private fun writeLoop()
	{
		var first = true
		var motorsWereOn = false
		var failures = 0
		while(open)
		{
			var left = 0; var right = 0
			synchronized(out) {
				while(open && !dirty)
				{
					if(stopping)
					{
						val wait = startedAt + RUMBLE_MIN_ON_MS - SystemClock.uptimeMillis()
						if(wait <= 0) { motorLeft = 0; motorRight = 0; stopping = false; dirty = true }
						else out.wait(wait)
					}
					else out.wait()
				}
				dirty = false
				left = motorLeft; right = motorRight
				if((left != 0 || right != 0) && startedAt == 0L) startedAt = SystemClock.uptimeMillis()
			}
			if(!open) break
			val on = left != 0 || right != 0
			// the report that stops the motors still speaks to them; the one after hands them back to the haptics
			val sent = send(report(left, right, motors = on || motorsWereOn, setup = first))
			if(!on && motorsWereOn) send(report(0, 0, motors = false, setup = false))
			motorsWereOn = on
			if(sent) { first = false; failures = 0 }
			else if(++failures <= 3) { Log.w(TAG, "a report didn't reach the pad ($failures)"); SystemClock.sleep(20); wake() }
		}
	}

	private fun send(r: ByteArray): Boolean = connection.bulkTransfer(hidOut, r, r.size, 500) == r.size

	private fun volumeByte(percent: Int, from: Int): Byte = (if(percent <= 0) 0 else from + percent.coerceAtMost(100) * (127 - from) / 100).toByte()

	private fun report(left: Int, right: Int, motors: Boolean, setup: Boolean): ByteArray
	{
		val r = ByteArray(48)
		r[0] = 0x02
		// both triggers, headphone and speaker volume, audio path; the two low bits give the actuators to the motors
		r[1] = (0x04 or 0x08 or 0x10 or 0x20 or 0x80 or (if(motors) 0x03 else 0)).toByte()
		// mute light, microphone off, lightbar, player lights, how strong the effects are
		r[2] = (0x01 or 0x02 or 0x04 or 0x10 or 0x40).toByte()
		r[3] = right.toByte()
		r[4] = left.toByte()
		if(jack) r[5] = volumeByte(headphoneVolume, 64) else { r[6] = volumeByte(speakerVolume, 50); r[8] = 0x30 }
		synchronized(wanted) {
			val usb = DualSenseUsb
			val now = usb.now
			if(usb.muted) { r[9] = 1; r[10] = 0x10 }
			System.arraycopy(usb.tryRight ?: now.rightTrigger, 0, r, 11, 11)
			System.arraycopy(usb.tryLeft ?: now.leftTrigger, 0, r, 22, 11)
			// a trigger being tried is felt whole, whatever strength the console set
			r[37] = (if(usb.tryRight != null) now.reduce and 0x0F else now.reduce).toByte()
			r[44] = (usb.tryMask ?: now.playerMask).toByte()
			val rgb = usb.tryRgb ?: now.rgb
			r[45] = (rgb shr 16).toByte(); r[46] = (rgb shr 8).toByte(); r[47] = rgb.toByte()
		}
		r[39] = (if(setup) 0x03 else 0x01).toByte()
		if(setup) r[42] = 2
		r[43] = DualSenseBtStreamFeedback.PLAYER_LED_BRIGHTNESS.toByte()
		return r
	}

	/** Outside a stream: triggers loose, lightbar off, player light on, mute light off. */
	private fun restReport(): ByteArray
	{
		val r = report(0, 0, motors = true, setup = false)
		r[9] = 0; r[10] = 0
		for(at in intArrayOf(11, 22)) { r.fill(0, at, at + 11); r[at] = DualSenseUsbState.TRIGGER_OFF.toByte() }
		r[37] = 0
		r.fill(0, 45, 48)
		return r
	}

	// ---------------- out: sound and haptics ----------------

	private val split = HapticHandleSplit()
	private val filter = SonyHapticFilter()
	private val lane = Any()
	private var lastLaneAt = 0L

	fun haptics(data: ByteArray) = synchronized(lane) {
		val now = SystemClock.uptimeMillis()
		if(now - lastLaneAt > HAPTICS_QUIET_MS) { flushLaneLocked(); filter.startNewBlock() }
		lastLaneAt = now
		split.joinRight = DebugFlags.hapticsJoinRight
		playLane(split.process(data))
	}

	/** What the split still held when the console went quiet. */
	private fun flushLane()
	{
		if(split.heldBytes == 0) return
		synchronized(lane) { if(SystemClock.uptimeMillis() - lastLaneAt > HAPTICS_QUIET_MS) flushLaneLocked() }
	}
	private fun flushLaneLocked() { if(split.heldBytes > 0) playLane(split.flush()) }

	private fun playLane(bytes: ByteArray)
	{
		if(bytes.isEmpty()) return
		val pcm = filter.process48k(bytes, synchronized(wanted) { DualSenseUsb.now.hapticGain } * DebugFlags.hapticsStrength)
		use(Unit) { DualSenseUsbNative.play(handle, DualSenseUsbNative.HAPTICS, pcm, pcm.size / 2) }
	}

	/** To the speaker or the headphones, whichever is on. The speaker plays the right channel: both get the two together. */
	private fun play(ring: Int, pcm: ShortArray, frames: Int)
	{
		val gain = (if(jack) headphoneVolume else speakerVolume) / 100f
		val mono = !jack
		for(f in 0 until frames)
		{
			var l = pcm[f * 2] * gain
			var r = pcm[f * 2 + 1] * gain
			if(mono) { l = (l + r) / 2; r = l }
			pcm[f * 2] = l.toInt().toShort(); pcm[f * 2 + 1] = r.toInt().toShort()
		}
		use(Unit) { DualSenseUsbNative.play(handle, ring, pcm, frames) }
	}

	fun sound(data: ByteArray, channels: Int)
	{
		if(channels <= 0) return
		val frames = data.size / (channels * 2)
		if(frames == 0) return
		fun s(at: Int) = ((data[at].toInt() and 0xFF) or (data[at + 1].toInt() shl 8)).toShort()
		val pcm = ShortArray(frames * 2)
		for(f in 0 until frames)
		{
			val at = f * channels * 2
			pcm[f * 2] = s(at)
			pcm[f * 2 + 1] = if(channels > 1) s(at + 2) else pcm[f * 2]
		}
		play(DualSenseUsbNative.SPEAKER, pcm, frames)
	}

	fun voice(pcm: ShortArray, frames: Int) = play(DualSenseUsbNative.VOICE, pcm.copyOf(frames * 2), frames)

	fun click()
	{
		val clip = clickPcm ?: runCatching {
			val wav = app.assets.open("sounds/volume_click.wav").use { it.readBytes() }
			// 16-bit mono 48 kHz: the samples follow the "data" chunk's header
			var at = 12
			fun u32(i: Int) = (wav[i].toInt() and 0xFF) or (wav[i + 1].toInt() and 0xFF shl 8) or (wav[i + 2].toInt() and 0xFF shl 16) or (wav[i + 3].toInt() shl 24)
			while(String(wav, at, 4, Charsets.US_ASCII) != "data") at += 8 + u32(at + 4)
			val n = minOf(u32(at + 4), wav.size - at - 8) / 2
			ShortArray(n * 2) { i -> val o = at + 8 + i / 2 * 2; ((wav[o].toInt() and 0xFF) or (wav[o + 1].toInt() shl 8)).toShort() }
		}.onFailure { Log.w(TAG, "volume click unavailable", it) }.getOrNull()?.also { clickPcm = it } ?: return
		// the ring holds 120 ms: the click's start is what is heard
		val frames = minOf(clip.size / 2, 48 * 110)
		play(DualSenseUsbNative.SPEAKER, clip.copyOf(frames * 2), frames)
	}

	fun readMic(reader: Int, pcm: ShortArray, ms: Int): Int = if(!hasMic) -1 else use(-1) { DualSenseUsbNative.readMic(handle, reader, pcm, ms) }

	// ---------------- in ----------------

	private class Report(val r: ByteArray, val at: Long)
	private val waiting = ArrayDeque<Report>()
	private var posted = false
	@Volatile private var jackSeen = false
	private var muteDown = false
	private var powerState = -1

	/** Buttons and sticks of the last report handed on: on Home only a change matters (no touchpad, no motion). */
	private val last = ByteArray(9)
	private fun same(r: ByteArray): Boolean
	{
		var same = true
		for(i in last.indices) { val at = if(i < 6) i + 1 else i + 2; if(last[i] != r[at]) { last[i] = r[at]; same = false } }
		return same
	}

	private fun readLoop()
	{
		android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
		val buf = ByteArray(64)
		while(open)
		{
			val n = DualSenseUsbNative.read(handle, buf, 8)
			if(n < 0) break
			flushLane()
			if(n == 0) continue
			status(buf)
			if(DualSenseUsb.input == null) DualSenseUsb.sway?.let { sway ->
				fun s(at: Int) = ((buf[at].toInt() and 0xFF) or (buf[at + 1].toInt() shl 8)).toShort().toInt()
				sway(calibration.gyro(0, s(16)), calibration.gyro(1, s(18)), calibration.gyro(2, s(20)), SystemClock.elapsedRealtimeNanos())
			}
			if(same(buf) && DualSenseUsb.input == null) continue
			synchronized(waiting) {
				// the screen was busy: old motion is worth nothing, the buttons in between still count (a second's worth)
				if(waiting.size >= 250) waiting.removeFirst()
				waiting.addLast(Report(buf.clone(), SystemClock.uptimeMillis()))
				if(!posted) { posted = true; DualSenseUsb.main.post(drain) }
			}
		}
		if(open) DualSenseUsb.lost(this)
	}

	/** Battery, jack and mute button: on the reader's own thread. */
	private fun status(r: ByteArray)
	{
		val power = r[53].toInt() and 0xFF
		val state = power shr 4
		battery = if(state == 2) 100 else ((power and 0xF) * 10 + 5).coerceAtMost(100)
		charging = state == 1 || state == 2
		if(state != powerState) { powerState = state; Log.w(TAG, "battery $battery%, state $state (0 not charging, 1 charging, 2 full)") }
		val plugged = r[54].toInt() and 0x01 != 0
		if(plugged != jack || !jackSeen)
		{
			jackSeen = true
			jack = plugged
			wake()
			jackChanged(plugged, notice = true)
		}
		val mute = r[10].toInt() and 0x04 != 0
		if(mute && !muteDown)
		{
			val muted = !DualSenseUsb.muted
			DualSenseUsb.muted = muted
			wake()
			Log.w(TAG, "mute button: muted=$muted")
			DualSenseBtStreamFeedback.micMuteListener?.invoke(muted, true)
		}
		muteDown = mute
	}

	/** A stream starting with the pad held since Home: its jack and mute button as they are. */
	fun announce()
	{
		if(jackSeen) jackChanged(jack, notice = true)
		// (known since Home, so not a change: the stream's main mix goes there all the same)
		if(jack) DualSenseBtStreamFeedback.anyJackListener?.invoke(true)
		if(DualSenseUsb.muted) DualSenseBtStreamFeedback.micMuteListener?.invoke(true, false)
	}

	private fun jackChanged(plugged: Boolean, notice: Boolean)
	{
		ControllerJacks.set(info.address, plugged)
		DualSenseBtStreamFeedback.setUsbJack(plugged)
		if(notice) DualSenseBtStreamFeedback.jackNoticeListener?.invoke(0, plugged)
		DualSenseUsb.jackListener?.invoke(plugged)
	}

	private val drain = object : Runnable
	{
		override fun run()
		{
			while(true)
			{
				val next = synchronized(waiting) { waiting.removeFirstOrNull().also { if(it == null) posted = false } } ?: return
				if(open) deliver(next)
			}
		}
	}

	private val downAt = LongArray(64)
	private var pressed = 0
	private var axes: ByteArray? = null
	private var sensorAt = 0L
	private var sensorNs = 0L
	private val touchX = IntArray(2)
	private val touchY = IntArray(2)

	private fun deliver(p: Report)
	{
		val r = p.r
		// buttons: Square Cross Circle Triangle, L1 R1 L2 R2 Create Options L3 R3, PS, and the Edge's Fn and paddles
		val now = (r[8].toInt() and 0xF0 shr 4) or (r[9].toInt() and 0xFF shl 4) or (r[10].toInt() and 0x01 shl 12) or
			(if(info.edge) r[10].toInt() and 0xF0 shl 9 else 0)
		val changed = now xor pressed
		pressed = now
		if(changed != 0) for(b in BUTTONS.indices) if(changed and (1 shl b) != 0) key(b, now and (1 shl b) != 0, p.at)

		// sticks, triggers and the D-pad
		val a = byteArrayOf(r[1], r[2], r[3], r[4], r[5], r[6], (r[8].toInt() and 0x0F).toByte())
		if(axes?.contentEquals(a) != true) { axes = a; sticks(a, p.at) }

		val input = DualSenseUsb.input ?: return
		for(f in 0..1)
		{
			val at = 33 + f * 4
			if(r[at].toInt() and 0x80 != 0) { touchX[f] = -1; touchY[f] = -1 }
			else
			{
				touchX[f] = (r[at + 1].toInt() and 0xFF) or (r[at + 2].toInt() and 0x0F shl 8)
				touchY[f] = (r[at + 2].toInt() and 0xF0 shr 4) or (r[at + 3].toInt() and 0xFF shl 4)
			}
		}
		input.usbTouch(touchX, touchY, r[10].toInt() and 0x02 != 0)

		fun s(at: Int) = ((r[at].toInt() and 0xFF) or (r[at + 1].toInt() shl 8)).toShort().toInt()
		// the pad's own clock, a third of a microsecond a step
		val clock = (r[28].toLong() and 0xFF) or (r[29].toLong() and 0xFF shl 8) or (r[30].toLong() and 0xFF shl 16) or (r[31].toLong() and 0xFF shl 24)
		if(sensorNs == 0L) sensorNs = System.nanoTime() else sensorNs += ((clock - sensorAt) and 0xFFFFFFFFL) * 1000L / 3L
		sensorAt = clock
		input.usbMotion(calibration.gyro(0, s(16)), calibration.gyro(1, s(18)), calibration.gyro(2, s(20)),
			calibration.accel(0, s(22)), calibration.accel(1, s(24)), calibration.accel(2, s(26)), sensorNs)
	}

	private fun window(): View?
	{
		val roots = WindowInspector.getGlobalWindowViews()
		return (roots.lastOrNull { it.hasWindowFocus() } ?: target?.takeIf { it.isAttachedToWindow }).also { target = it }
	}
	private var target: View? = null

	/** Sticks and D-pad as key presses, where a window leaves them alone (pop-ups): Android does that for its own pads. */
	private val navigator = com.metallic.chiaki.cloudpadui.data.PadNavigator { key ->
		window()?.let { view ->
			if(key.action == KeyEvent.ACTION_DOWN && view.isInTouchMode) (view.findFocus() ?: view).requestFocusFromTouch()
			view.dispatchKeyEvent(key)
		}
	}
	private var navigating = false

	private fun key(button: Int, down: Boolean, at: Long)
	{
		if(down) { downAt[button] = at; DualSenseUsb.pressedAt = SystemClock.elapsedRealtime() }
		val (code, scan) = BUTTONS[button]
		val view = window() ?: return
		// touched before: a real press would have brought the selector back
		if(down && view.isInTouchMode) (view.findFocus() ?: view).requestFocusFromTouch()
		fun event(c: Int) = KeyEvent(downAt[button], at, if(down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, c, 0, 0,
			info.deviceId, scan, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)
		if(view.dispatchKeyEvent(event(code))) return
		// nobody took it: what Android makes of them then
		val fallback = when(code) { KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_DPAD_CENTER; KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BACK; else -> return }
		view.dispatchKeyEvent(event(fallback))
	}

	private fun sticks(a: ByteArray, at: Long)
	{
		fun stick(b: Byte) = ((b.toInt() and 0xFF) * 2f / 255f - 1f)
		fun trigger(b: Byte) = (b.toInt() and 0xFF) / 255f
		val hat = a[6].toInt()
		val c = MotionEvent.PointerCoords()
		c.setAxisValue(MotionEvent.AXIS_X, stick(a[0])); c.setAxisValue(MotionEvent.AXIS_Y, stick(a[1]))
		c.setAxisValue(MotionEvent.AXIS_Z, stick(a[2])); c.setAxisValue(MotionEvent.AXIS_RZ, stick(a[3]))
		c.setAxisValue(MotionEvent.AXIS_LTRIGGER, trigger(a[4])); c.setAxisValue(MotionEvent.AXIS_RTRIGGER, trigger(a[5]))
		// 0 up, then clockwise in eighths; 8 = not pressed
		c.setAxisValue(MotionEvent.AXIS_HAT_X, if(hat in 1..3) 1f else if(hat in 5..7) -1f else 0f)
		c.setAxisValue(MotionEvent.AXIS_HAT_Y, if(hat == 7 || hat == 0 || hat == 1) -1f else if(hat in 3..5) 1f else 0f)
		val p = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_UNKNOWN }
		val e = MotionEvent.obtain(at, at, MotionEvent.ACTION_MOVE, 1, arrayOf(p), arrayOf(c), 0, 0, 1f, 1f, info.deviceId, 0, InputDevice.SOURCE_JOYSTICK, 0)
		if(hat != 8 || (0..3).any { abs(stick(a[it])) > 0.5f }) DualSenseUsb.pressedAt = SystemClock.elapsedRealtime()
		if(window()?.dispatchGenericMotionEvent(e) == false) { navigating = true; navigator.onMotion(e) }
		else if(navigating) { navigating = false; navigator.reset() }
		e.recycle()
	}

	/** Going away with something held: nothing may stay pressed. */
	private fun releaseEverything()
	{
		val at = SystemClock.uptimeMillis()
		for(b in BUTTONS.indices) if(pressed and (1 shl b) != 0) key(b, false, at)
		pressed = 0
		val rest = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0, 0, 8)
		if(axes != null) sticks(rest, at)
		axes = null
	}

	/** Key code and the Sony driver's scan code, in [deliver]'s bit order. */
	private val BUTTONS = arrayOf(
		KeyEvent.KEYCODE_BUTTON_X to 0x134, KeyEvent.KEYCODE_BUTTON_A to 0x130, KeyEvent.KEYCODE_BUTTON_B to 0x131, KeyEvent.KEYCODE_BUTTON_Y to 0x133,
		KeyEvent.KEYCODE_BUTTON_L1 to 0x136, KeyEvent.KEYCODE_BUTTON_R1 to 0x137, KeyEvent.KEYCODE_BUTTON_L2 to 0x138, KeyEvent.KEYCODE_BUTTON_R2 to 0x139,
		KeyEvent.KEYCODE_BUTTON_SELECT to 0x13a, KeyEvent.KEYCODE_BUTTON_START to 0x13b, KeyEvent.KEYCODE_BUTTON_THUMBL to 0x13d, KeyEvent.KEYCODE_BUTTON_THUMBR to 0x13e,
		KeyEvent.KEYCODE_BUTTON_MODE to 0x13c,
		KeyEvent.KEYCODE_BUTTON_13 to 0x2c0, KeyEvent.KEYCODE_BUTTON_14 to 0x2c1, KeyEvent.KEYCODE_BUTTON_15 to 0x2c2, KeyEvent.KEYCODE_BUTTON_16 to 0x2c3,
	)
}
