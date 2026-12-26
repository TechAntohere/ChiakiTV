package com.metallic.chiaki.cloudpadui.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.metallic.chiaki.cloudpadui.data.Gamepads
import com.metallic.chiaki.cloudpadui.data.InputGate
import com.metallic.chiaki.dualsense.DualSenseUsb
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

/** How far the phone (or the controller) is turned from how it's being held, -1..1 each way: a layer in front of the
 *  picture moves by it. */
internal class PhoneTilt {
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)
}

/** Adds up turns (rad/s) into [tilt]; one source at a time. */
private class Turn(val tilt: PhoneTilt) {
    private var last = 0L; private var ax = 0f; private var ay = 0f
    /** A controller's: its readings come unevenly, and fewer than the screen has frames. They only say where to go ([follow]
     *  glides there); the phone's own come for every frame and move it themselves. */
    @Volatile var glides = false
    @Volatile private var aimX = 0f
    @Volatile private var aimY = 0f
    private val wake = Channel<Unit>(Channel.CONFLATED)
    fun restart() { last = 0L }
    fun add(toX: Float, toY: Float, atNs: Long) {
        val dt = if (last == 0L) 0f else ((atNs - last) / 1e9f).coerceIn(0f, .05f)
        last = atNs
        val keep = exp(-dt / HOLD_S)
        ax = ((ax + toX * dt) * keep).coerceIn(-MOST, MOST)
        ay = ((ay + toY * dt) * keep).coerceIn(-MOST, MOST)
        if (glides) {
            aimX = tanh(ax / FULL); aimY = tanh(ay / FULL)
            if (abs(aimX - tilt.x) > .004f || abs(aimY - tilt.y) > .004f) wake.trySend(Unit)
            return
        }
        val ease = 1f - exp(-dt / EASE_S)
        tilt.x += (tanh(ax / FULL) - tilt.x) * ease
        tilt.y += (tanh(ay / FULL) - tilt.y) * ease
    }

    /** Glides to the controller's turn, a step for each frame: a spring that never swings past, so it sets off and stops
     *  softly. Asks for no frames while there's nothing to do. */
    suspend fun follow() {
        while (true) {
            wake.receive()
            var vx = 0f; var vy = 0f; var before = 0L; var moving = true
            while (moving && glides) withFrameNanos { now ->
                val dt = if (before == 0L) 1f / 120f else ((now - before) / 1e9f).coerceIn(0f, .05f)
                before = now
                val e = exp(-SPRING * dt)
                val dx = tilt.x - aimX; val dy = tilt.y - aimY
                val tx = (vx + SPRING * dx) * dt; val ty = (vy + SPRING * dy) * dt
                vx = (vx - SPRING * tx) * e; vy = (vy - SPRING * ty) * e
                tilt.x = aimX + (dx + tx) * e; tilt.y = aimY + (dy + ty) * e
                moving = abs(dx) > .001f || abs(dy) > .001f || abs(vx) > .01f || abs(vy) > .01f
            }
        }
    }
}

/**
 * Follows the gyroscope while [on] and the screen is in front: the controller's while one that has it is connected
 * (player 1's first; the one on the cable reads its own), else the phone's. The turn wears off over [HOLD_S], so however
 * it ends up being held becomes the middle again. Without a gyroscope: always 0.
 */
@Composable
internal fun rememberPhoneTilt(on: Boolean): PhoneTilt {
    val ctx = LocalContext.current
    val view = LocalView.current
    val owner = LocalLifecycleOwner.current
    val tilt = remember { PhoneTilt() }
    val scope = rememberCoroutineScope()
    // (a character on its way out stays where it was turned to until it's gone)
    LaunchedEffect(on) { if (!on) { delay(700); tilt.x = 0f; tilt.y = 0f } }
    DisposableEffect(on, owner) {
        if (!on) return@DisposableEffect onDispose { }
        val phone = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val inputs = ctx.getSystemService(Context.INPUT_SERVICE) as? InputManager
        val turn = Turn(tilt)
        val following = scope.launch { turn.follow() }
        val ofPhone = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                // the sensor's axes stay with the phone, the picture turns with the screen
                val gx = e.values[0]; val gy = e.values[1]
                val (rx, ry) = when (view.display?.rotation) {
                    Surface.ROTATION_90 -> -gy to gx
                    Surface.ROTATION_180 -> -gx to -gy
                    Surface.ROTATION_270 -> gy to -gx
                    else -> gx to gy
                }
                // the layer is nearer than the picture: turning the right side away shows it further right, the top nearer lower
                turn.add(ry, rx, e.timestamp)
            }
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        // a controller is pointed with: turned or rolled to the right it goes right, its front raised it goes up
        fun ofPad(x: Float, y: Float, z: Float, at: Long) = turn.add(-(y + z), -x, at)
        val ofController = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) = ofPad(e.values[0], e.values[1], e.values[2], e.timestamp)
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        val ofWired: (Float, Float, Float, Long) -> Unit = { x, y, z, at -> ofPad(x, y, z, at) }
        var bound: Pair<SensorManager, SensorEventListener>? = null
        var reading = false
        fun unbind() {
            bound?.let { (sm, l) -> sm.unregisterListener(l) }; bound = null
            if (DualSenseUsb.sway === ofWired) DualSenseUsb.sway = null
        }
        fun bind() {
            unbind()
            turn.restart()
            if (!reading) return
            if (DualSenseUsb.held != null) { turn.glides = true; DualSenseUsb.sway = ofWired; return }
            if (Build.VERSION.SDK_INT >= 31) {
                val pads = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter { Gamepads.isController(it) }
                    .sortedByDescending { it.id == InputGate.playerOneDeviceId }
                for (d in pads) {
                    val sm = d.sensorManager
                    val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: continue
                    turn.glides = true
                    if (sm.registerListener(ofController, gyro, 8_000)) { bound = sm to ofController; return }
                }
            }
            turn.glides = false
            val gyro = phone?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            // every 8 ms: a step for each frame of a 120 Hz screen
            phone.registerListener(ofPhone, gyro, 8_000)
            bound = phone to ofPhone
        }
        // the one on the cable leaves Android's list as the app takes it over, and comes back into it afterwards
        val main = Handler(Looper.getMainLooper())
        val devices = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = bind()
            override fun onInputDeviceRemoved(id: Int) = bind()
            override fun onInputDeviceChanged(id: Int) {}
        }
        inputs?.registerInputDeviceListener(devices, main)
        val watch = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { reading = true; bind() } else if (event == Lifecycle.Event.ON_PAUSE) { reading = false; unbind() }
        }
        // (added while resumed, it's told so at once)
        owner.lifecycle.addObserver(watch)
        onDispose { owner.lifecycle.removeObserver(watch); inputs?.unregisterInputDeviceListener(devices); reading = false; unbind(); following.cancel() }
    }
    return tilt
}

/** seconds for a turn to wear off, the turn that moves the layer most of its way (rad), the most that's remembered, and the easing */
private const val HOLD_S = 2.2f
private const val FULL = .24f
private const val MOST = .6f
private const val EASE_S = .05f
/** how firmly the layer follows a controller (1/s): about 0.15 s behind it; lower = softer */
private const val SPRING = 14f
