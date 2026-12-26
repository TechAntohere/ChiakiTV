package com.metallic.chiaki.session

import android.content.Context
import android.hardware.*
import android.hardware.display.DisplayManager
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.view.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.OnLifecycleEvent
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.lib.ControllerTouch
import com.metallic.chiaki.lib.maxAbs
import kotlin.math.pow

/** Sony. Used to recognise a DualSense's separate touchpad input device. */
private const val PLAYSTATION_VENDOR_ID = 0x054c

/** Motion-only state sends at most this often (8 ms, ~125 Hz); see StreamInput.sendMotionThrottled. */
private const val MOTION_SEND_INTERVAL_NS = 8_000_000L

class StreamInput(
	val context: Context,
	val preferences: Preferences,
	val isRemotePlay: Boolean = false
) : com.metallic.chiaki.dualsense.DualSenseUsb.Input {
	var controllerStateChangedCallback: ((ControllerState) -> Unit)? = null

	val controllerState: ControllerState get()
	{
		/*
		 * Merged 2026-08-31 from ds/feat-dsbt 5e3e0e98.
		 *
		 * Local already extracted mergeControllerStates(), which covers the
		 * ROTATION_90 flip, the motion l2/r2 override and touch merging that the
		 * upstream version did inline -- so we keep the helper and feed it the
		 * two new inputs instead of taking upstream's older inline form (which
		 * would have dropped touchControllerState and cachedRotation).
		 *
		 * 1. A connected pad's own IMU beats the tablet's: the player is holding
		 *    the pad, not the tablet, so tablet motion is noise.
		 * 2. The rotation flip compensates for the TABLET being held in
		 *    landscape and must NOT apply to controller-sourced motion -- doing
		 *    so is what makes controller gyro feel like the axes are swapped.
		 *    Passing ROTATION_0 disables it.
		 * 3. The pad's physical touchpad is a second touch source, merged with
		 *    the on-screen one so both reach the touches array.
		 */
		val usingControllerImu = usbMotion || controllerMotionInput.isActive
		val motionSource = if(usingControllerImu) controllerImuState else sensorControllerState
		val rotation = if(usingControllerImu) Surface.ROTATION_0 else cachedRotation
		val combinedTouch = touchControllerState or physicalTouchpadControllerState
		return mergeControllerStates(motionSource, keyControllerState, motionControllerState, combinedTouch, rotation)
	}

	private val sensorControllerState = ControllerState()
	private val keyControllerState = ControllerState()
	private val motionControllerState = ControllerState()

	/**
	 * Touches read from the DualSense's own touchpad.
	 *
	 * Android exposes the physical touchpad as a *separate* input device from the
	 * gamepad (its own /dev/input node with SOURCE_TOUCHPAD), which is why it
	 * never reached the stream: nothing routed those MotionEvents. Kept apart
	 * from [touchControllerState] so the on-screen touchpad overlay and the
	 * hardware one can be active at the same time without fighting over touch ids.
	 */
	private var physicalTouchpadControllerState = ControllerState()

	/** Android pointerId -> chiaki touch id, for touches currently down on the pad. */
	private val touchpadPointers = mutableMapOf<Int, UByte>()

	/** Diagnostic counter for non-touchscreen motion events, see onTouchpadMotionEvent. */
	private var touchpadDiagCount = 0L
	/** Diagnostic counter for captured-pointer events. */
	private var capturedDiagCount = 0L

	/**
	 * Motion from the controller's own IMU. When a DualSense is connected this
	 * supersedes the tablet's sensors entirely -- streaming the tablet's motion
	 * while holding a controller is meaningless, and the controller's values are
	 * calibrated per-unit by the kernel driver.
	 */
	private val controllerImuState = ControllerState()

	/**
	 * Fuses controller gyro+accel into the orientation quaternion.
	 *
	 * Writing gyro/accel alone is not sufficient: the feedback packet also
	 * carries orientX/Y/Z/W, and leaving those at a constant identity makes the
	 * host treat the pad as never rotating -- motion looks dead despite correct
	 * gyro values arriving. The tracker also remaps both vectors into the
	 * console's axis convention, which is not the identity mapping.
	 */
	private val controllerOrientationTracker = DualSenseOrientationTracker()
	private val controllerMotionInput = ControllerMotionInput { gx, gy, gz, ax, ay, az, timestampNs ->
		// every sample feeds the orientation (smooth aiming); the state is sent at most every 8 ms
		controllerOrientationTracker.update(gx, gy, gz, ax, ay, az, timestampNs)
		controllerOrientationTracker.applyTo(controllerImuState)
		sendMotionThrottled()
	}

	// Gyro and accel each arrive at up to 250 Hz (~172 Hz each on the TV stick) on the main thread, and each sample
	// sent the whole controller state: ~340 rebuilds + JNI calls + network wake-ups a second competing with button
	// presses on a 4-core A55. Motion-only changes now go out at most every 8 ms (~125 Hz, above the video's 60 fps);
	// buttons and sticks still send at once and carry the latest motion, and a flush sends the last sample.
	private val motionSendHandler = Handler(Looper.getMainLooper())
	private var lastMotionSendNs = 0L
	private var motionFlushPosted = false
	private val motionFlush = Runnable {
		motionFlushPosted = false
		lastMotionSendNs = System.nanoTime()
		controllerStateUpdated()
	}

	private fun sendMotionThrottled()
	{
		val now = System.nanoTime()
		val since = now - lastMotionSendNs
		if(since >= MOTION_SEND_INTERVAL_NS)
		{
			if(motionFlushPosted) { motionSendHandler.removeCallbacks(motionFlush); motionFlushPosted = false }
			lastMotionSendNs = now
			controllerStateUpdated()
		}
		else if(!motionFlushPosted)
		{
			motionFlushPosted = true
			motionSendHandler.postDelayed(motionFlush, ((MOTION_SEND_INTERVAL_NS - since) / 1_000_000L).coerceAtLeast(1L))
		}
	}

	/** The console's motion settings (pad info), applied to the controller IMU's orientation like Sony's clients. */
	fun setMotionSettings(tiltCorrection: Boolean, angularVelocityDeadband: Boolean) =
		controllerOrientationTracker.setMotionSettings(tiltCorrection, angularVelocityDeadband)

	/** True when controller-sourced motion is live. */
	val isControllerMotionActive: Boolean get() = usbMotion || controllerMotionInput.isActive

	/**
	 * Re-scan for a controller IMU, e.g. after a controller connects mid-session.
	 * If one is found, the tablet's sensors are released so only a single motion
	 * source is ever feeding the stream.
	 */
	/**
	 * A controller connected or disconnected mid-stream. Motion stayed bound to the pad that was there first: after a
	 * reconnect it still read the gone device's sensors (motion froze after a second), and a refresh skipped it as
	 * "already attached". Now the gone pad's sensors are dropped, and a pad that comes back (a new device id, or
	 * Android reusing the old one) is attached again with a fresh orientation.
	 */
	fun controllerDeviceChanged(deviceId: Int, added: Boolean)
	{
		val gone = controllerMotionInput.isAttachedTo(deviceId)
		if(gone)
			controllerMotionInput.detach()
		if(usbMotion)
			return
		if(added || gone)
			refreshControllerMotion()
		// no other pad: back to this device's own gyro (it stayed off until the stream was opened again)
		if(gone && !controllerMotionInput.isActive &&
			lifecycleOwnerRef?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
			startDeviceMotion()
	}

	/** This device's own motion sensors, for while no controller brings its own: only with "Phone gyro" on. */
	private fun startDeviceMotion()
	{
		if(!deviceMotion) return
		val samplingPeriodUs = 4000
		val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
		sensorManager.unregisterListener(sensorEventListener)
		listOfNotNull(
			sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
			sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
			sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
		).forEach {
			sensorManager.registerListener(sensorEventListener, it, samplingPeriodUs)
		}
		registerDisplayListener()
		android.util.Log.i("StreamInput", "Motion: this device's own gyro")
	}

	// ---- a DualSense on a cable the app holds itself (DualSenseUsb): its motion and touchpad come here directly ----

	/** The wired pad's motion is the stream's. */
	private var usbMotion = false
	private val usbTouches = arrayOfNulls<UByte>(2)
	private var usbTouchpadClick = false

	override fun usbMotion(gx: Float, gy: Float, gz: Float, ax: Float, ay: Float, az: Float, timestampNs: Long)
	{
		if(!usbMotion)
		{
			usbMotion = true
			controllerMotionInput.detach()
			(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(sensorEventListener)
			controllerOrientationTracker.reset()
			Log.i("StreamInput", "Motion: the wired controller's")
		}
		controllerOrientationTracker.update(gx, gy, gz, ax, ay, az, timestampNs)
		controllerOrientationTracker.applyTo(controllerImuState)
		sendMotionThrottled()
	}

	override fun usbTouch(x: IntArray, y: IntArray, click: Boolean)
	{
		var changed = false
		for(f in 0..1)
		{
			val id = usbTouches[f]
			if(x[f] < 0)
			{
				if(id == null) continue
				physicalTouchpadControllerState.stopTouch(id)
				usbTouches[f] = null
				changed = true
				continue
			}
			val tx = x[f].coerceAtMost(ControllerState.TOUCHPAD_WIDTH.toInt() - 1).toUShort()
			val ty = (y[f] * ControllerState.TOUCHPAD_HEIGHT.toInt() / 1080).coerceAtMost(ControllerState.TOUCHPAD_HEIGHT.toInt() - 1).toUShort()
			if(id == null)
			{
				usbTouches[f] = physicalTouchpadControllerState.startTouch(tx, ty)
				changed = true
			}
			else if(physicalTouchpadControllerState.setTouchPos(id, tx, ty)) changed = true
		}
		if(click != usbTouchpadClick)
		{
			usbTouchpadClick = click
			keyControllerState.buttons =
				if(click) keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
				else keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
			changed = true
		}
		if(changed) controllerStateUpdated()
	}

	override fun usbPadGone()
	{
		usbTouch(intArrayOf(-1, -1), intArrayOf(-1, -1), click = false)
		if(!usbMotion) return
		usbMotion = false
		// unplugged in the stream: another pad's motion, else this device's own
		if(lifecycleOwnerRef?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
		{
			refreshControllerMotion()
			if(!controllerMotionInput.isActive) startDeviceMotion()
		}
		controllerStateUpdated()   // its last turn doesn't stay with the console
	}

	fun refreshControllerMotion()
	{
		if(usbMotion) return
		val wasActive = controllerMotionInput.isActive
		controllerMotionInput.refresh()
		if(!wasActive && controllerMotionInput.isActive)
		{
			val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
			sensorManager.unregisterListener(sensorEventListener)
			controllerOrientationTracker.reset()
		}
	}

	/** A short PS-button press to the console (its control center): the stream's own PS button opens the stream
	 *  menu, so the menu offers this instead. */
	/** PS button held / released on the console (the "Console" PS-button mode's long press). */
	fun setPsButton(down: Boolean)
	{
		keyControllerState.buttons =
			if(down) keyControllerState.buttons or ControllerState.BUTTON_PS
			else keyControllerState.buttons and ControllerState.BUTTON_PS.inv()
		controllerStateUpdated()
	}

	fun pressPsButton()
	{
		keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_PS
		controllerStateUpdated()
		handler.postDelayed({
			keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_PS.inv()
			controllerStateUpdated()
		}, 150)
	}

	var touchControllerState = ControllerState()
		set(value)
		{
			field = value
			controllerStateUpdated()
		}

	private val swapCrossMoon = preferences.swapCrossMoon
	private val handler = Handler(Looper.getMainLooper())

	// ---- Mapping lookup structures ----

	private class MappingTables(
		val single: Map<Int, List<ControllerAction>>,
		val axes: List<Triple<ControllerAction, Int, Boolean>>,
		val combos: List<ComboEntry>,
		val comboModifiers: Set<Int>
	)

	// each physical controller's buttons, built once. Input from a controller other than the last one swaps the lookup
	// tables below; the same one costs one number compare per event
	private val tablesByController = HashMap<String, MappingTables>()
	private var tablesDeviceId = Int.MIN_VALUE

	private var singleKeyToActions: Map<Int, List<ControllerAction>> = emptyMap()
	private var singleAxisMappings: List<Triple<ControllerAction, Int, Boolean>> = emptyList()

	data class ComboEntry(val modifierKeyCode: Int, val trigger: PhysicalInput, val action: ControllerAction)

	private var comboEntries: List<ComboEntry> = emptyList()
	private var comboModifierKeyCodes: Set<Int> = emptySet()

	// ---- Combo runtime state ----

	private val heldModifiers = mutableMapOf<Int, Boolean>()
	private val activeComboActions = mutableMapOf<ControllerAction, Int>()
	private val triggeredComboAxes = mutableSetOf<Pair<Int, Boolean>>()
	// Last-known values for axes used as combo triggers — used to ignore axes that were
	// already above threshold when the modifier key was pressed (e.g. L2 drift at rest).
	private val lastAxisValues = mutableMapOf<Int, Float>()

	init { reloadMapping() }

	/**
	 * Rebuilds the mapping lookup tables from the currently-saved controller mapping.
	 * Called once at construction, and again from the in-stream Quick Settings panel's
	 * Save button after a remap edit, so a live session picks up the new mapping without
	 * needing to reconnect.
	 */
	fun reloadMapping()
	{
		tablesByController.clear()
		tablesDeviceId = Int.MIN_VALUE
		useTables(tablesFor(null))

		// Defensive: drop any in-flight held-key/combo runtime state referencing the old
		// mapping, to avoid a "stuck button" if a physical key held during remapping no
		// longer maps to anything.
		stopTouchpadHold()
		heldModifiers.clear()
		activeComboActions.clear()
		triggeredComboAxes.clear()
		lastAxisValues.clear()
		keyControllerState.buttons = 0U
		keyControllerState.l2State = 0U
		keyControllerState.r2State = 0U
		controllerStateUpdated()
	}

	private fun tablesFor(descriptor: String?): MappingTables = tablesByController.getOrPut(descriptor.orEmpty()) {
		val mapping = PhysicalInput.resolveMapping(preferences.loadControllerMapping(descriptor))
		val single = mapping.entries
			.filter { it.value is PhysicalInput.Button }
			.groupBy(
				keySelector = { (it.value as PhysicalInput.Button).keyCode },
				valueTransform = { it.key }
			)
			.toMutableMap()
		// what the Edge's paddles and Fn buttons do: on top of the mapping, the button they copy keeps working
		for((key, action) in preferences.loadControllerExtras(descriptor))
			single[key] = single[key].orEmpty() + action
		val combos = mapping.entries
			.filter { it.value is PhysicalInput.Combo }
			.map { (action, input) ->
				val combo = input as PhysicalInput.Combo
				ComboEntry(combo.modifierKeyCode, combo.trigger, action)
			}
		MappingTables(
			single,
			mapping.entries
				.filter { it.value is PhysicalInput.AxisDirection }
				.map { val ax = it.value as PhysicalInput.AxisDirection; Triple(it.key, ax.axis, ax.positive) },
			combos,
			combos.map { it.modifierKeyCode }.toSet()
		)
	}

	private fun useTables(tables: MappingTables)
	{
		singleKeyToActions = tables.single
		singleAxisMappings = tables.axes
		comboEntries = tables.combos
		comboModifierKeyCodes = tables.comboModifiers
	}

	/** The buttons of the controller this event came from. */
	private fun selectMapping(deviceId: Int)
	{
		if(deviceId == tablesDeviceId) return
		tablesDeviceId = deviceId
		useTables(tablesFor(InputDevice.getDevice(deviceId)?.descriptor ?: com.metallic.chiaki.dualsense.DualSenseUsb.descriptorOf(deviceId)))
	}

	// ---- Sensor / lifecycle ----

	/** Backs the rotation the [controllerState] getter flips motion axes for. Only read/written
	 *  while motion sensors are actually registered (see [registerDisplayListener]/
	 *  [unregisterDisplayListener], hooked into the exact same on/off points as the sensor
	 *  listener below) — accel/gyro/orient all stay at their inert defaults whenever motion isn't
	 *  active, so a stale rotation value has nothing to flip and can't cause any observable
	 *  difference; it only needs to be correct exactly when motion data is live. Replaces a
	 *  `context.getSystemService(WINDOW_SERVICE)` + `.defaultDisplay.rotation` query the getter
	 *  used to make on every single read (up to ~250Hz per active sensor) with a plain field read,
	 *  refreshed instead only on an actual rotation change via [DisplayManager.DisplayListener]. */
	@Volatile private var cachedRotation: Int = Surface.ROTATION_0
	private var displayListenerRegistered = false

	private val displayListener = object: DisplayManager.DisplayListener {
		override fun onDisplayAdded(displayId: Int) {}
		override fun onDisplayRemoved(displayId: Int) {}
		override fun onDisplayChanged(displayId: Int) { refreshCachedRotation() }
	}

	private fun refreshCachedRotation()
	{
		val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
		@Suppress("DEPRECATION")
		cachedRotation = windowManager.defaultDisplay.rotation
	}

	private fun registerDisplayListener()
	{
		if(displayListenerRegistered) return
		displayListenerRegistered = true
		refreshCachedRotation()
		val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
		displayManager.registerDisplayListener(displayListener, handler)
	}

	private fun unregisterDisplayListener()
	{
		if(!displayListenerRegistered) return
		displayListenerRegistered = false
		val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
		displayManager.unregisterDisplayListener(displayListener)
	}

	private val sensorEventListener = object: SensorEventListener {
		override fun onSensorChanged(event: SensorEvent)
		{
			// The controller's own IMU supersedes the tablet's. Bail out before
			// doing any work: the values would be discarded downstream anyway,
			// but each call rebuilds the entire ControllerState through four
			// chained `or`s (allocating a state and zipping the touch array each
			// time) and pushes a packet. Left running, the tablet's three
			// sensors and the controller's two interleave at ~300 rebuilds/sec
			// from two unsynchronised clocks, which shows up as jittery motion.
			if(usbMotion || controllerMotionInput.isActive)
				return
			when(event.sensor.type)
			{
				Sensor.TYPE_ACCELEROMETER -> {
					sensorControllerState.accelX = event.values[1] / SensorManager.GRAVITY_EARTH
					sensorControllerState.accelY = event.values[2] / SensorManager.GRAVITY_EARTH
					sensorControllerState.accelZ = event.values[0] / SensorManager.GRAVITY_EARTH
				}
				Sensor.TYPE_GYROSCOPE -> {
					sensorControllerState.gyroX = event.values[1]
					sensorControllerState.gyroY = event.values[2]
					sensorControllerState.gyroZ = event.values[0]
				}
				Sensor.TYPE_ROTATION_VECTOR -> {
					val q = floatArrayOf(0f, 0f, 0f, 0f)
					SensorManager.getQuaternionFromVector(q, event.values)
					sensorControllerState.orientX = q[2]
					sensorControllerState.orientY = q[3]
					sensorControllerState.orientZ = q[1]
					sensorControllerState.orientW = q[0]
				}
				else -> return
			}
			// three sensors at up to 250 Hz: like the pad's own, at most every 8 ms
			sendMotionThrottled()
		}

		override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
	}

	private val motionLifecycleObserver = object: LifecycleObserver {
		@OnLifecycleEvent(Lifecycle.Event.ON_RESUME)
		fun onResume()
		{
			// Try the controller's own IMU first; only fall back to the tablet's
			// sensors if there isn't one, so the two never run concurrently.
			if(usbMotion) return
			controllerMotionInput.refresh()
			if(controllerMotionInput.isActive)
				return

			startDeviceMotion()
		}

		@OnLifecycleEvent(Lifecycle.Event.ON_PAUSE)
		fun onPause()
		{
			unregisterDisplayListener()
			val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
			sensorManager.unregisterListener(sensorEventListener)
			controllerMotionInput.detach()
		}
	}

	private var lifecycleOwnerRef: LifecycleOwner? = null
	/** "Phone gyro": this device's own sensors may stand in for a controller's. A controller's own motion never depends on
	 *  it (a wired one's did, and it is off and not shown on TVs and tablets). */
	private var deviceMotion = false

	fun observe(lifecycleOwner: LifecycleOwner)
	{
		lifecycleOwnerRef = lifecycleOwner
		deviceMotion = preferences.motionEnabled
		lifecycleOwner.lifecycle.addObserver(motionLifecycleObserver)
	}

	/** "Phone gyro" switched in the stream menu: at once, without reconnecting. */
	fun setMotionEnabled(enabled: Boolean)
	{
		if(deviceMotion == enabled) return
		deviceMotion = enabled
		if(!enabled) stopDeviceMotion()
		else if(!usbMotion && !controllerMotionInput.isActive &&
			lifecycleOwnerRef?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true)
			startDeviceMotion()
	}

	private fun stopDeviceMotion()
	{
		unregisterDisplayListener()
		val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
		sensorManager.unregisterListener(sensorEventListener)
		ControllerState().let { still ->
			sensorControllerState.gyroX = still.gyroX; sensorControllerState.gyroY = still.gyroY; sensorControllerState.gyroZ = still.gyroZ
			sensorControllerState.accelX = still.accelX; sensorControllerState.accelY = still.accelY; sensorControllerState.accelZ = still.accelZ
			sensorControllerState.orientX = still.orientX; sensorControllerState.orientY = still.orientY
			sensorControllerState.orientZ = still.orientZ; sensorControllerState.orientW = still.orientW
		}
		motionControllerState.accelX = 0f; motionControllerState.accelY = 0f; motionControllerState.accelZ = 0f
		motionControllerState.gyroX = 0f; motionControllerState.gyroY = 0f; motionControllerState.gyroZ = 0f
		motionControllerState.orientX = 0f; motionControllerState.orientY = 0f; motionControllerState.orientZ = 0f; motionControllerState.orientW = 0f
		controllerStateUpdated()
	}

	private fun controllerStateUpdated()
	{
		controllerStateChangedCallback?.let { it(controllerState) }
	}

	// ---- Touchpad gestures ----

	/** Touch id for the sustained touch registered by [startTouchpadHold], if currently held. */
	private var touchpadHoldTouchId: UByte? = null

	/** Simulates pressing and holding the touchpad button (as opposed to [quickTouchpadTap]'s
	 *  momentary click) — the touch position and BUTTON_TOUCHPAD stay set until [stopTouchpadHold]
	 *  is called, mirroring how [PhysicalInput.Combo]-driven actions are held for as long as the
	 *  mapped combo/button stays pressed. */
	private fun startTouchpadHold()
	{
		touchControllerState = ControllerState()
		val touchId = touchControllerState.startTouch(960U.toUShort(), 471U.toUShort()) ?: return
		touchpadHoldTouchId = touchId
		keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
		controllerStateUpdated()
	}

	private fun stopTouchpadHold()
	{
		touchpadHoldTouchId?.let { touchControllerState.stopTouch(it) }
		touchpadHoldTouchId = null
		touchControllerState = ControllerState()
		keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
		controllerStateUpdated()
	}

	private fun quickTouchpadTap(x: UShort, y: UShort)
	{
		touchControllerState = ControllerState()
		val touchId = touchControllerState.startTouch(x, y) ?: return
		// Set BUTTON_TOUCHPAD alongside the touch position to simulate a physical click
		keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
		controllerStateUpdated()

		handler.postDelayed({
			touchControllerState.stopTouch(touchId)
			touchControllerState = ControllerState()
			keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
			controllerStateUpdated()
		}, 80)
	}

	private fun quickTouchpadSwipe(direction: Int)
	{
		keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
		controllerStateUpdated()

		val startX = 960U.toUShort()
		val startY = 471U.toUShort()

		val endX: UShort
		val endY: UShort

		when(direction)
		{
			KeyEvent.KEYCODE_DPAD_UP -> { endX = startX; endY = 120U.toUShort() }
			KeyEvent.KEYCODE_DPAD_DOWN -> { endX = startX; endY = 820U.toUShort() }
			KeyEvent.KEYCODE_DPAD_LEFT -> { endX = 250U.toUShort(); endY = startY }
			KeyEvent.KEYCODE_DPAD_RIGHT -> { endX = 1670U.toUShort(); endY = startY }
			else -> return
		}

		touchControllerState = ControllerState()
		val touchId = touchControllerState.startTouch(startX, startY) ?: return
		controllerStateUpdated()

		handler.postDelayed({
			touchControllerState.setTouchPos(touchId, endX, endY)
			controllerStateUpdated()
		}, 60)

		handler.postDelayed({
			touchControllerState.stopTouch(touchId)
			touchControllerState = ControllerState()
			controllerStateUpdated()
		}, 140)
	}

	// ---- Action → button mask ----

	private fun actionToButtonMask(action: ControllerAction): UInt? = when(action)
	{
		ControllerAction.CROSS -> if(swapCrossMoon) ControllerState.BUTTON_MOON else ControllerState.BUTTON_CROSS
		ControllerAction.CIRCLE -> if(swapCrossMoon) ControllerState.BUTTON_CROSS else ControllerState.BUTTON_MOON
		ControllerAction.SQUARE -> if(swapCrossMoon) ControllerState.BUTTON_PYRAMID else ControllerState.BUTTON_BOX
		ControllerAction.TRIANGLE -> if(swapCrossMoon) ControllerState.BUTTON_BOX else ControllerState.BUTTON_PYRAMID
		ControllerAction.L1 -> ControllerState.BUTTON_L1
		ControllerAction.R1 -> ControllerState.BUTTON_R1
		ControllerAction.L3 -> ControllerState.BUTTON_L3
		ControllerAction.R3 -> ControllerState.BUTTON_R3
		ControllerAction.START -> ControllerState.BUTTON_OPTIONS
		ControllerAction.SELECT -> if(!isRemotePlay) ControllerState.BUTTON_SHARE else null
		// Unlike SELECT above, BUTTON_PS isn't session-type-specific — the on-screen touch
		// controls' PS button (TouchControlsFragment.psButtonView) already sends it
		// unconditionally in both Remote Play and Cloud sessions. This physical-controller combo
		// path used to only send it for Remote Play, leaving the PS Home combo silently dead in
		// PS3/PS4/PS5 Cloud sessions even though the wire protocol accepts it fine.
		ControllerAction.HOME -> ControllerState.BUTTON_PS
		ControllerAction.DPAD_UP -> ControllerState.BUTTON_DPAD_UP
		ControllerAction.DPAD_DOWN -> ControllerState.BUTTON_DPAD_DOWN
		ControllerAction.DPAD_LEFT -> ControllerState.BUTTON_DPAD_LEFT
		ControllerAction.DPAD_RIGHT -> ControllerState.BUTTON_DPAD_RIGHT
		ControllerAction.TOUCHPAD_CLICK -> ControllerState.BUTTON_TOUCHPAD
		else -> null
	}

	// ---- Action press / release ----

	private fun pressAction(action: ControllerAction)
	{
		when(action)
		{
			ControllerAction.L2 -> { keyControllerState.l2State = UByte.MAX_VALUE; controllerStateUpdated() }
			ControllerAction.R2 -> { keyControllerState.r2State = UByte.MAX_VALUE; controllerStateUpdated() }
			ControllerAction.TOUCHPAD_CLICK -> quickTouchpadTap(960U.toUShort(), 471U.toUShort())
			ControllerAction.TOUCHPAD_HOLD -> startTouchpadHold()
			ControllerAction.TOUCHPAD_LEFT_CLICK -> quickTouchpadTap(480U.toUShort(), 471U.toUShort())
			ControllerAction.TOUCHPAD_RIGHT_CLICK -> quickTouchpadTap(1440U.toUShort(), 471U.toUShort())
			ControllerAction.TOUCHPAD_SWIPE_UP -> quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_UP)
			ControllerAction.TOUCHPAD_SWIPE_DOWN -> quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_DOWN)
			ControllerAction.TOUCHPAD_SWIPE_LEFT -> quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_LEFT)
			ControllerAction.TOUCHPAD_SWIPE_RIGHT -> quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_RIGHT)
			else -> {
				val mask = actionToButtonMask(action) ?: return
				keyControllerState.buttons = keyControllerState.buttons or mask
				controllerStateUpdated()
			}
		}
	}

	private fun releaseAction(action: ControllerAction)
	{
		when(action)
		{
			ControllerAction.L2 -> { keyControllerState.l2State = 0U; controllerStateUpdated() }
			ControllerAction.R2 -> { keyControllerState.r2State = 0U; controllerStateUpdated() }
			ControllerAction.TOUCHPAD_HOLD -> stopTouchpadHold()
			// Tap/swipe actions are fire-and-forget; quickTouchpadTap/Swipe handle their own cleanup
			ControllerAction.TOUCHPAD_CLICK, ControllerAction.TOUCHPAD_LEFT_CLICK,
			ControllerAction.TOUCHPAD_RIGHT_CLICK, ControllerAction.TOUCHPAD_SWIPE_UP,
			ControllerAction.TOUCHPAD_SWIPE_DOWN, ControllerAction.TOUCHPAD_SWIPE_LEFT,
			ControllerAction.TOUCHPAD_SWIPE_RIGHT -> {}
			else -> {
				val mask = actionToButtonMask(action) ?: return
				keyControllerState.buttons = keyControllerState.buttons and mask.inv()
				controllerStateUpdated()
			}
		}
	}

	private fun fireQuickPress(action: ControllerAction)
	{
		pressAction(action)
		when(action)
		{
			ControllerAction.TOUCHPAD_CLICK, ControllerAction.TOUCHPAD_LEFT_CLICK,
			ControllerAction.TOUCHPAD_RIGHT_CLICK, ControllerAction.TOUCHPAD_SWIPE_UP,
			ControllerAction.TOUCHPAD_SWIPE_DOWN, ControllerAction.TOUCHPAD_SWIPE_LEFT,
			ControllerAction.TOUCHPAD_SWIPE_RIGHT -> {}
			else -> handler.postDelayed({ releaseAction(action) }, 80)
		}
	}

	// ---- Combo modifier lifecycle ----

	// Actions that fire as a momentary pulse rather than being held for the key duration.
	// TOUCHPAD_CLICK is included so it never overlaps with BUTTON_SHARE when both are on
	// the same physical key — the brief BUTTON_TOUCHPAD pulse fires then clears independently.
	private fun isQuickPressAction(action: ControllerAction) =
		action == ControllerAction.TOUCHPAD_CLICK
		|| action == ControllerAction.TOUCHPAD_LEFT_CLICK
		|| action == ControllerAction.TOUCHPAD_RIGHT_CLICK
		|| action == ControllerAction.TOUCHPAD_SWIPE_UP
		|| action == ControllerAction.TOUCHPAD_SWIPE_DOWN
		|| action == ControllerAction.TOUCHPAD_SWIPE_LEFT
		|| action == ControllerAction.TOUCHPAD_SWIPE_RIGHT

	private fun onComboModifierDown(keyCode: Int)
	{
		if(keyCode !in heldModifiers)
		{
			heldModifiers[keyCode] = false
			triggeredComboAxes.clear()
			// Pre-mark any combo-trigger axes that are already above threshold (e.g. L2 drift)
			// so they don't fire a combo on the very first motion event after the modifier press.
			for(combo in comboEntries)
			{
				if(combo.modifierKeyCode != keyCode) continue
				if(combo.trigger !is PhysicalInput.AxisDirection) continue
				val current = lastAxisValues[combo.trigger.axis] ?: 0f
				val dir = if(combo.trigger.positive) maxOf(0f, current) else maxOf(0f, -current)
				if(dir > 0.5f) triggeredComboAxes.add(combo.trigger.axis to combo.trigger.positive)
			}

			val actions = singleKeyToActions[keyCode]
			val hasHeldActions = actions?.any { !isQuickPressAction(it) } == true

			actions?.forEach { action ->
				if(!isQuickPressAction(action))
				{
					// Held actions (e.g. SELECT→BUTTON_SHARE) always press immediately on key-down
					pressAction(action)
				}
				else if(!hasHeldActions)
				{
					// No held actions present: fire quick-press actions immediately (same
					// behaviour as the non-modifier single-action path, e.g. TOUCHPAD_CLICK)
					fireQuickPress(action)
				}
				// If there ARE held actions, quick-press actions are deferred to key-up
				// to avoid BUTTON_TOUCHPAD overlapping BUTTON_SHARE in the same state frame
			}
		}
	}

	private fun onComboModifierUp(keyCode: Int)
	{
		val comboTriggered = heldModifiers.remove(keyCode) ?: false
		triggeredComboAxes.clear()

		val toRelease = activeComboActions.entries.filter { it.value == keyCode }.map { it.key }.toList()
		for(action in toRelease)
		{
			activeComboActions.remove(action)
			releaseAction(action)
		}

		val actions = singleKeyToActions[keyCode]
		val hasHeldActions = actions?.any { !isQuickPressAction(it) } == true

		// Two passes: release held actions first, then fire quick presses.
		// This guarantees BUTTON_SHARE (SELECT) is cleared before BUTTON_TOUCHPAD
		// is set, so they never appear together in a controller state frame.
		// Quick-press actions are only deferred here when held actions are also present;
		// if there are no held actions they already fired on key-down.
		actions?.forEach { action ->
			if(!isQuickPressAction(action)) releaseAction(action)
		}
		if(!comboTriggered && hasHeldActions)
		{
			// Defer quick-press actions one event-loop tick (matching the single-action path's
			// handler.post deferral) so the cleared BUTTON_SHARE state is fully processed
			// by the server before BUTTON_TOUCHPAD appears.
			val quickPressActions = singleKeyToActions[keyCode]?.filter { isQuickPressAction(it) } ?: emptyList()
			if(quickPressActions.isNotEmpty())
			{
				handler.post {
					quickPressActions.forEach { fireQuickPress(it) }
				}
			}
		}
	}

	// ---- dispatchKeyEvent ----

	// ---- Physical DualSense touchpad ----

	/**
	 * Whether a MotionEvent came from a controller's own touchpad rather than the
	 * screen. Some vendors surface it as SOURCE_TOUCHPAD, others fold it into
	 * SOURCE_MOUSE, so the mouse case is additionally checked against the device.
	 */
	private fun isControllerTouchpadMotionEvent(event: MotionEvent): Boolean
	{
		val source = event.source
		if((source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD)
			return true
		if((source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE)
			return isLikelyControllerTouchpadDevice(event.device)
		return false
	}

	private fun isLikelyControllerTouchpadDevice(device: InputDevice?): Boolean
	{
		if(device == null)
			return false
		val sources = device.sources
		if((sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD)
			return true
		if(device.vendorId == PLAYSTATION_VENDOR_ID && device.name.contains("touchpad", ignoreCase = true))
			return true
		if(device.vendorId == PLAYSTATION_VENDOR_ID &&
			(sources and (InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)) != 0)
			return true
		return false
	}

	/** Maps a raw axis value onto the PS5 touchpad grid, using the device's own
	 *  reported range where available. */
	private fun touchpadCoordinate(value: Float, range: InputDevice.MotionRange?, maxExclusive: UShort): UShort
	{
		val maxIndex = maxExclusive.toInt() - 1
		val normalized = when
		{
			range != null && range.range > 0.0f -> ((value - range.min) / range.range).coerceIn(0.0f, 1.0f)
			value.isFinite() && value in 0.0f..1.0f -> value
			else -> 0.0f
		}
		return (normalized * maxIndex.toFloat()).toInt().coerceIn(0, maxIndex).toUShort()
	}

	private fun touchpadAxis(event: MotionEvent, pointerIndex: Int, axis: Int, maxExclusive: UShort): UShort
	{
		val source = if((event.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD)
			InputDevice.SOURCE_TOUCHPAD
		else
			event.source
		val range = event.device?.getMotionRange(axis, source) ?: event.device?.getMotionRange(axis)
		val value = if(axis == MotionEvent.AXIS_X) event.getX(pointerIndex) else event.getY(pointerIndex)
		return touchpadCoordinate(value, range, maxExclusive)
	}

	private fun clearTouchpadTouches()
	{
		val activeTouchIds = touchpadPointers.values.toList()
		touchpadPointers.clear()
		activeTouchIds.forEach { physicalTouchpadControllerState.stopTouch(it) }
	}

	private fun syncTouchpadPointers(event: MotionEvent, ignorePointerId: Int? = null)
	{
		val activePointerIds = LinkedHashSet<Int>(event.pointerCount)
		for(pointerIndex in 0 until event.pointerCount)
		{
			val pointerId = event.getPointerId(pointerIndex)
			if(pointerId == ignorePointerId)
				continue
			activePointerIds += pointerId
			val x = touchpadAxis(event, pointerIndex, MotionEvent.AXIS_X, ControllerState.TOUCHPAD_WIDTH)
			val y = touchpadAxis(event, pointerIndex, MotionEvent.AXIS_Y, ControllerState.TOUCHPAD_HEIGHT)
			val touchId = touchpadPointers[pointerId]
				?: physicalTouchpadControllerState.startTouch(x, y)?.also { touchpadPointers[pointerId] = it }
				?: continue
			physicalTouchpadControllerState.setTouchPos(touchId, x, y)
		}

		// Drop touches whose pointer vanished without an explicit UP.
		val stalePointerIds = touchpadPointers.keys.filter { it !in activePointerIds }
		stalePointerIds.forEach { pointerId ->
			touchpadPointers.remove(pointerId)?.let { physicalTouchpadControllerState.stopTouch(it) }
		}
	}

	/**
	 * Feeds the controller's physical touchpad into the stream. Returns true when
	 * the event was consumed, so the caller doesn't also treat it as a screen touch.
	 */
	/** Virtual cursor position for relative (mouse-style) captured touchpad input. */
	private var capturedX = ControllerState.TOUCHPAD_WIDTH.toInt() / 2
	private var capturedY = ControllerState.TOUCHPAD_HEIGHT.toInt() / 2
	private var capturedTouchId: UByte? = null

	/**
	 * Touchpad input arriving via pointer capture.
	 *
	 * Under capture Android may report either absolute touchpad coordinates
	 * (SOURCE_TOUCHPAD) or relative deltas (SOURCE_MOUSE_RELATIVE), depending on
	 * device and vendor. Absolute is preferred when available; otherwise deltas
	 * are integrated into a virtual position so the PS5 still sees a coherent
	 * touch path.
	 */
	fun onCapturedTouchpadEvent(event: MotionEvent): Boolean
	{
		capturedDiagCount++
		if(capturedDiagCount <= 20L || capturedDiagCount % 200L == 0L)
			Log.i("TouchpadDiag", "CAPTURED #$capturedDiagCount src=0x${Integer.toHexString(event.source)}" +
				" action=${event.actionMasked} btn=${event.buttonState} dev='${event.device?.name}'" +
				" x=${event.x} y=${event.y} rel=(${event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)}," +
				"${event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)})")

		// Absolute path: treat exactly like an uncaptured touchpad event.
		if((event.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD)
			return onTouchpadMotionEvent(event)

		// Relative path: integrate deltas into a virtual position.
		val dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
		val dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
		val maxX = ControllerState.TOUCHPAD_WIDTH.toInt() - 1
		val maxY = ControllerState.TOUCHPAD_HEIGHT.toInt() - 1
		capturedX = (capturedX + dx.toInt()).coerceIn(0, maxX)
		capturedY = (capturedY + dy.toInt()).coerceIn(0, maxY)

		val pressed = (event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0
		when(event.actionMasked)
		{
			MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> {
				if(pressed)
					keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
			}
			MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE -> {
				keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
				capturedTouchId?.let { physicalTouchpadControllerState.stopTouch(it) }
				capturedTouchId = null
			}
		}

		// A relative device gives no notion of "finger down", so a touch is held
		// for as long as movement continues; it is released on ACTION_UP above.
		if(event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_HOVER_MOVE)
		{
			val id = capturedTouchId
				?: physicalTouchpadControllerState.startTouch(capturedX.toUShort(), capturedY.toUShort())
					?.also { capturedTouchId = it }
			if(id != null)
				physicalTouchpadControllerState.setTouchPos(id, capturedX.toUShort(), capturedY.toUShort())
		}

		controllerStateUpdated()
		return true
	}

	fun onTouchpadMotionEvent(event: MotionEvent): Boolean
	{
		// Diagnostic: log any event from a non-touchscreen source so we can see
		// what the controller touchpad actually arrives as -- or whether the
		// system consumes it as a cursor before we ever see it.
		if((event.source and InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN)
		{
			touchpadDiagCount++
			if(touchpadDiagCount <= 20L || touchpadDiagCount % 100L == 0L)
				Log.i("TouchpadDiag", "#$touchpadDiagCount src=0x${Integer.toHexString(event.source)}" +
					" action=${event.actionMasked} dev='${event.device?.name}' vid=0x${Integer.toHexString(event.device?.vendorId ?: 0)}" +
					" accepted=${isControllerTouchpadMotionEvent(event)}")
		}
		if(!isControllerTouchpadMotionEvent(event))
			return false

		val isMouseSource = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
		when(event.actionMasked)
		{
			MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
				// A touchpad reported as a mouse presses its button on DOWN.
				if(isMouseSource && event.actionMasked == MotionEvent.ACTION_DOWN)
					keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
				syncTouchpadPointers(event)
			}
			MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> syncTouchpadPointers(event)
			MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
				val pointerId = event.getPointerId(event.actionIndex)
				if(isMouseSource && event.actionMasked == MotionEvent.ACTION_UP)
					keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
				// The lifted pointer is still in the event, so exclude it explicitly.
				syncTouchpadPointers(event, ignorePointerId = pointerId)
				touchpadPointers.remove(pointerId)?.let { physicalTouchpadControllerState.stopTouch(it) }
			}
			MotionEvent.ACTION_CANCEL -> {
				clearTouchpadTouches()
				keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
			}
			MotionEvent.ACTION_BUTTON_PRESS -> {
				if(event.actionButton == MotionEvent.BUTTON_PRIMARY)
					keyControllerState.buttons = keyControllerState.buttons or ControllerState.BUTTON_TOUCHPAD
				syncTouchpadPointers(event)
			}
			MotionEvent.ACTION_BUTTON_RELEASE -> {
				if(event.actionButton == MotionEvent.BUTTON_PRIMARY)
					keyControllerState.buttons = keyControllerState.buttons and ControllerState.BUTTON_TOUCHPAD.inv()
				syncTouchpadPointers(event)
			}
			else -> return false
		}

		controllerStateUpdated()
		return true
	}

	fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		if(event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
		selectMapping(event.deviceId)
		if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0)
			return event.keyCode in comboModifierKeyCodes || event.keyCode in singleKeyToActions
		val isDown = event.action == KeyEvent.ACTION_DOWN

		// --- PHYSICAL PS BUTTON ---
		// A real DualSense reports its PS button as BUTTON_MODE (scancode 0x13c
		// in Vendor_054c_Product_0ce6.kl); some pads report BUTTON_C instead.
		// DEFAULT_MAPPING only binds HOME to a SELECT+START combo, so on a pad
		// that actually has the button, pressing it did nothing at all. Handled
		// ahead of the combo layer because it is never a modifier, and left
		// un-remappable so it always works even with a custom mapping.
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE || event.keyCode == KeyEvent.KEYCODE_BUTTON_C)
		{
			keyControllerState.buttons =
				if(isDown) keyControllerState.buttons or ControllerState.BUTTON_PS
				else keyControllerState.buttons and ControllerState.BUTTON_PS.inv()
			controllerStateUpdated()
			return true
		}

		// --- COMBO MODIFIER ---
		if(event.keyCode in comboModifierKeyCodes)
		{
			if(isDown) onComboModifierDown(event.keyCode) else onComboModifierUp(event.keyCode)
			return true
		}

		// --- COMBO TRIGGER (button) ---
		if(isDown && heldModifiers.isNotEmpty())
		{
			for(combo in comboEntries)
			{
				if(combo.trigger !is PhysicalInput.Button) continue
				if(combo.trigger.keyCode != event.keyCode) continue
				if(combo.modifierKeyCode !in heldModifiers) continue

				heldModifiers[combo.modifierKeyCode] = true
				pressAction(combo.action)
				when(combo.action)
				{
					ControllerAction.TOUCHPAD_SWIPE_UP, ControllerAction.TOUCHPAD_SWIPE_DOWN,
					ControllerAction.TOUCHPAD_SWIPE_LEFT, ControllerAction.TOUCHPAD_SWIPE_RIGHT -> {}
					else -> activeComboActions[combo.action] = combo.modifierKeyCode
				}
				return true
			}
		}

		if(!isDown)
		{
			val activeCombo = activeComboActions.entries.firstOrNull { (action, _) ->
				comboEntries.any {
					it.action == action &&
					it.trigger is PhysicalInput.Button &&
					it.trigger.keyCode == event.keyCode
				}
			}
			if(activeCombo != null)
			{
				activeComboActions.remove(activeCombo.key)
				releaseAction(activeCombo.key)
				return true
			}
		}

		// --- SINGLE-INPUT ACTION(S) — one physical button may fire multiple actions ---
		val actions = singleKeyToActions[event.keyCode] ?: return false

		// If any held action (e.g. SELECT→BUTTON_SHARE) shares this key with TOUCHPAD_CLICK,
		// defer the touchpad quick press until after the held action releases so the two
		// button bits never appear in the same state update sent to the console.
		val hasHeldAction = actions.any { !isQuickPressAction(it) }

		for(action in actions)
		{
			when(action)
			{
				ControllerAction.L2 -> { keyControllerState.l2State = if(isDown) UByte.MAX_VALUE else 0U }
				ControllerAction.R2 -> { keyControllerState.r2State = if(isDown) UByte.MAX_VALUE else 0U }
				ControllerAction.TOUCHPAD_CLICK -> when {
					// Standalone: fire on key-down as normal
					!hasHeldAction && isDown -> fireQuickPress(action)
					// Paired with held action: defer to key-up so BUTTON_TOUCHPAD never
					// overlaps BUTTON_SHARE (or similar) in the same controller state frame
					hasHeldAction && !isDown -> handler.post { fireQuickPress(action) }
				}
				ControllerAction.TOUCHPAD_HOLD -> if(isDown) startTouchpadHold() else stopTouchpadHold()
				ControllerAction.TOUCHPAD_LEFT_CLICK -> { if(isDown) quickTouchpadTap(480U.toUShort(), 471U.toUShort()) }
				ControllerAction.TOUCHPAD_RIGHT_CLICK -> { if(isDown) quickTouchpadTap(1440U.toUShort(), 471U.toUShort()) }
				ControllerAction.TOUCHPAD_SWIPE_UP -> { if(isDown) quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_UP) }
				ControllerAction.TOUCHPAD_SWIPE_DOWN -> { if(isDown) quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_DOWN) }
				ControllerAction.TOUCHPAD_SWIPE_LEFT -> { if(isDown) quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_LEFT) }
				ControllerAction.TOUCHPAD_SWIPE_RIGHT -> { if(isDown) quickTouchpadSwipe(KeyEvent.KEYCODE_DPAD_RIGHT) }
				else -> {
					val buttonMask = actionToButtonMask(action) ?: continue
					keyControllerState.buttons = if(isDown) keyControllerState.buttons or buttonMask
					                              else keyControllerState.buttons and buttonMask.inv()
				}
			}
		}
		controllerStateUpdated()
		return true
	}

	// ---- onGenericMotionEvent ----

	private var lastDpadChangeMs = 0L

	fun onGenericMotionEvent(event: MotionEvent): Boolean
	{
		if(event.source and InputDevice.SOURCE_CLASS_JOYSTICK != InputDevice.SOURCE_CLASS_JOYSTICK)
			return false
		selectMapping(event.deviceId)

		fun Float.signedAxis() = (this * Short.MAX_VALUE).toInt().toShort()
		fun Float.unsignedAxis() = (this * UByte.MAX_VALUE.toFloat()).toUInt().toUByte()
		fun Float.coerceSigned() = coerceIn(-1f, 1f)
		// Front-loads L2/R2 response so a partial squeeze reaches a meaningful analog value
		// sooner instead of tracking raw travel linearly (which felt like it needed a near-full
		// press before anything registered), while still reaching maximum at a full press.
		fun Float.triggerResponseCurve() = if(this <= 0f) 0f else pow(0.4f)

		// L2/R2 travel is reported on different axis codes depending on the controller's
		// driver: Xbox-style pads use AXIS_LTRIGGER/AXIS_RTRIGGER, while DualShock/DualSense
		// pads commonly report the same physical trigger via AXIS_BRAKE/AXIS_GAS instead.
		// Checking both and taking whichever is populated means the default mapping gets
		// a genuine analog reading regardless of which axis the connected pad actually uses.
		// a DualSense Edge through the wrong key map has its triggers and right stick elsewhere: see PadInput
		fun MotionEvent.resolvedAxisValue(axis: Int): Float = com.metallic.chiaki.cloudpadui.data.PadInput.edgeAxis(this, axis) ?: when(axis)
		{
			MotionEvent.AXIS_LTRIGGER -> maxOf(getAxisValue(axis), getAxisValue(MotionEvent.AXIS_BRAKE))
			MotionEvent.AXIS_RTRIGGER -> maxOf(getAxisValue(axis), getAxisValue(MotionEvent.AXIS_GAS))
			else -> getAxisValue(axis)
		}

		// Update last-known axis values for combo edge detection
		for(combo in comboEntries)
		{
			if(combo.trigger is PhysicalInput.AxisDirection)
				lastAxisValues[combo.trigger.axis] = event.resolvedAxisValue(combo.trigger.axis)
		}

		// Combo axis triggers (modifier held + axis movement)
		if(heldModifiers.isNotEmpty())
		{
			for(combo in comboEntries)
			{
				if(combo.trigger !is PhysicalInput.AxisDirection) continue
				if(combo.modifierKeyCode !in heldModifiers) continue
				val rawValue = event.resolvedAxisValue(combo.trigger.axis)
				val dirValue = if(combo.trigger.positive) maxOf(0f, rawValue) else maxOf(0f, -rawValue)
				val triggerKey = combo.trigger.axis to combo.trigger.positive
				if(dirValue > 0.5f)
				{
					if(triggerKey !in triggeredComboAxes)
					{
						// First time this axis crosses the threshold — fire the combo once
						heldModifiers[combo.modifierKeyCode] = true
						triggeredComboAxes.add(triggerKey)
						// Quick-press actions (swipes) clean themselves up via their own delayed
						// handler and must never be tracked here, matching the button-trigger path.
						if(!isQuickPressAction(combo.action)) activeComboActions[combo.action] = combo.modifierKeyCode
						pressAction(combo.action)
						return true
					}
					// Already triggered — let normal axis processing continue (axis is
					// excluded from it via triggeredComboAxes, so no double-processing)
				}
				else if(triggerKey in triggeredComboAxes)
				{
					// Axis has returned to neutral while the modifier is still held — release any
					// held (non-quick-press) combo action bound to it, e.g. TOUCHPAD_HOLD, so it
					// doesn't stay stuck on until the modifier itself is released.
					triggeredComboAxes.remove(triggerKey)
					if(activeComboActions.remove(combo.action) != null) releaseAction(combo.action)
				}
			}
		}

		// Normal axis processing (skip axes claimed by an active combo)
		var leftX = 0f; var leftY = 0f; var rightX = 0f; var rightY = 0f
		var l2 = 0f; var r2 = 0f; var dpadX = 0f; var dpadY = 0f

		for((action, axis, positive) in singleAxisMappings)
		{
			if((axis to positive) in triggeredComboAxes) continue
			val rawValue = event.resolvedAxisValue(axis)
			val dirValue = if(positive) maxOf(0f, rawValue) else maxOf(0f, -rawValue)
			when(action)
			{
				ControllerAction.LEFT_STICK_RIGHT -> leftX += dirValue
				ControllerAction.LEFT_STICK_LEFT -> leftX -= dirValue
				ControllerAction.LEFT_STICK_DOWN -> leftY += dirValue
				ControllerAction.LEFT_STICK_UP -> leftY -= dirValue
				ControllerAction.RIGHT_STICK_RIGHT -> rightX += dirValue
				ControllerAction.RIGHT_STICK_LEFT -> rightX -= dirValue
				ControllerAction.RIGHT_STICK_DOWN -> rightY += dirValue
				ControllerAction.RIGHT_STICK_UP -> rightY -= dirValue
				ControllerAction.L2 -> l2 += dirValue
				ControllerAction.R2 -> r2 += dirValue
				ControllerAction.DPAD_RIGHT -> dpadX += dirValue
				ControllerAction.DPAD_LEFT -> dpadX -= dirValue
				ControllerAction.DPAD_DOWN -> dpadY += dirValue
				ControllerAction.DPAD_UP -> dpadY -= dirValue
				else -> {}
			}
		}

		var dpadButtons = 0U
		if(dpadX > 0.5f) dpadButtons = dpadButtons or ControllerState.BUTTON_DPAD_RIGHT
		if(dpadX < -0.5f) dpadButtons = dpadButtons or ControllerState.BUTTON_DPAD_LEFT
		if(dpadY > 0.5f) dpadButtons = dpadButtons or ControllerState.BUTTON_DPAD_DOWN
		if(dpadY < -0.5f) dpadButtons = dpadButtons or ControllerState.BUTTON_DPAD_UP

		val dpadMask = ControllerState.BUTTON_DPAD_RIGHT or ControllerState.BUTTON_DPAD_LEFT or
				ControllerState.BUTTON_DPAD_DOWN or ControllerState.BUTTON_DPAD_UP
		// every D-pad change with the time since the last one and how old the pad's report was: a "double press" shows
		// up as press - release - press here if it came from the pad's reports, as one press if it didn't
		val dpadBefore = motionControllerState.buttons and dpadMask
		if(dpadBefore != dpadButtons)
		{
			val now = android.os.SystemClock.uptimeMillis()
			android.util.Log.i("StreamDpad", "dpad 0x%x -> 0x%x  +%d ms since last change, report %d ms old (device %d)".format(
				dpadBefore.toInt(), dpadButtons.toInt(), if(lastDpadChangeMs == 0L) 0L else now - lastDpadChangeMs,
				now - event.eventTime, event.deviceId))
			lastDpadChangeMs = now
		}
		motionControllerState.buttons = (motionControllerState.buttons and dpadMask.inv()) or dpadButtons
		motionControllerState.leftX = leftX.coerceSigned().signedAxis()
		motionControllerState.leftY = leftY.coerceSigned().signedAxis()
		motionControllerState.rightX = rightX.coerceSigned().signedAxis()
		motionControllerState.rightY = rightY.coerceSigned().signedAxis()
		motionControllerState.l2State = l2.coerceIn(0f, 1f).triggerResponseCurve().unsignedAxis()
		motionControllerState.r2State = r2.coerceIn(0f, 1f).triggerResponseCurve().unsignedAxis()

		controllerStateUpdated()
		return true
	}
}

/** Merges sensor/key/motion/touch [ControllerState]s into a single fresh one, reproducing
 *  exactly what chaining three [ControllerState.or] calls used to compute (see git history for
 *  the previous `sensorControllerState or keyControllerState or motionControllerState`, then
 *  `... or touchControllerState`), but as one allocation instead of three. [StreamInput]'s
 *  `controllerState` getter reads this up to ~250Hz per active motion sensor (see the sensor
 *  registration in `StreamInput.motionLifecycleObserver`) plus every touch/button event, so the
 *  old chain's per-call `ControllerState` + touch-array churn was real, avoidable GC pressure on
 *  the input-latency path. A standalone top-level function (rather than inline in the getter) so
 *  it's directly unit-testable without needing an Android [android.content.Context].
 *
 *  Derived field-by-field from [ControllerState.or]'s own semantics:
 *  - buttons/l2State/r2State/leftX/Y/rightX/Y: [ControllerState.or] merges these the same way
 *    (bitwise-or, max, max-by-magnitude) across ALL FOUR sources, including [touch] — which is
 *    not just touchpad taps: StreamActivity's on-screen controls fragment assigns its entire
 *    ControllerState (face buttons, D-pad, L1/R1, sticks, L2/R2) wholesale into
 *    `StreamInput.touchControllerState`, so it's a full input source in its own right, not merely
 *    a touch-position carrier. l2State/r2State also get the same explicit "motion wins outright
 *    if it has any analog value at all, even over a harder-pressed digital/key mapping" override
 *    the old code applied mid-chain (before folding in touch), preserved in the same position
 *    below.
 *  - gyro/accel/orient: [ControllerState.or] always keeps its LEFT operand's values for these
 *    (see its source), and the old chain always put [sensor] first — the only one of the four
 *    that ever sets them — so they always end up being [sensor]'s raw values untouched by the
 *    other three, same as read directly here.
 *  - touches: only [touch] ever has an active (id >= 0) touch — sensor/key/motion keep the
 *    default all-inert (id -1) pair for their entire lifetime — so the old chain's touches merge
 *    always bottomed out at [touch]'s touches regardless of the other three, same as read
 *    directly here.
 *
 *  [rotation] flips accel/gyro/orient X/Z the same way the old code did for [Surface.ROTATION_90]
 *  — see [StreamInput.cachedRotation]'s doc for why a caller-supplied value rather than querying
 *  the display directly here. */
internal fun mergeControllerStates(
	sensor: ControllerState,
	key: ControllerState,
	motion: ControllerState,
	touch: ControllerState,
	rotation: Int
): ControllerState
{
	var gyroX = sensor.gyroX
	var gyroY = sensor.gyroY
	var gyroZ = sensor.gyroZ
	var accelX = sensor.accelX
	var accelY = sensor.accelY
	var accelZ = sensor.accelZ
	var orientX = sensor.orientX
	val orientY = sensor.orientY
	var orientZ = sensor.orientZ
	val orientW = sensor.orientW

	if(rotation == Surface.ROTATION_90)
	{
		accelX *= -1.0f; accelZ *= -1.0f
		gyroX *= -1.0f; gyroZ *= -1.0f
		orientX *= -1.0f; orientZ *= -1.0f
	}

	var l2State = maxOf(maxOf(sensor.l2State, key.l2State), motion.l2State)
	var r2State = maxOf(maxOf(sensor.r2State, key.r2State), motion.r2State)
	if(motion.l2State > 0U) l2State = motion.l2State
	if(motion.r2State > 0U) r2State = motion.r2State
	l2State = maxOf(l2State, touch.l2State)
	r2State = maxOf(r2State, touch.r2State)

	val srcTouches = touch.touches
	val touches = arrayOf(
		if(srcTouches[0].id >= 0) srcTouches[0] else ControllerTouch(),
		if(srcTouches[1].id >= 0) srcTouches[1] else ControllerTouch()
	)

	return ControllerState(
		buttons = sensor.buttons or key.buttons or motion.buttons or touch.buttons,
		l2State = l2State,
		r2State = r2State,
		leftX = maxAbs(maxAbs(maxAbs(sensor.leftX, key.leftX), motion.leftX), touch.leftX),
		leftY = maxAbs(maxAbs(maxAbs(sensor.leftY, key.leftY), motion.leftY), touch.leftY),
		rightX = maxAbs(maxAbs(maxAbs(sensor.rightX, key.rightX), motion.rightX), touch.rightX),
		rightY = maxAbs(maxAbs(maxAbs(sensor.rightY, key.rightY), motion.rightY), touch.rightY),
		touches = touches,
		gyroX = gyroX, gyroY = gyroY, gyroZ = gyroZ,
		accelX = accelX, accelY = accelY, accelZ = accelZ,
		orientX = orientX, orientY = orientY, orientZ = orientZ, orientW = orientW
	)
}
