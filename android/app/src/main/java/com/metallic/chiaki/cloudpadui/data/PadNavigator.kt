package com.metallic.chiaki.cloudpadui.data

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Turns joystick motion (D-pad hat + left stick) into D-pad key presses for the app UI, PER CONTROLLER.
 *
 * Replaces Android's ViewRootImpl.SyntheticJoystickHandler for the home UI: that one keeps a single state for every
 * joystick, so a second connected DualSense — which streams tiny stick-noise events constantly — kept re-arming
 * player 1's held direction and one press moved the selector 2-3 times.
 *
 * Hat = one press per press. Stick = press past 0.5, release below 0.3 (hysteresis, so resting noise never
 * triggers). Holding repeats after 400 ms, then every 120 ms.
 */
class PadNavigator(private val send: (KeyEvent) -> Unit) {
    private class Axis(var key: Int = 0, var downTime: Long = 0L, var repeats: Int = 0)
    private class Pad { val x = Axis(); val y = Axis() }

    private val pads = HashMap<Int, Pad>()
    private val handler = Handler(Looper.getMainLooper())

    /** Returns true when the event was a joystick move (consumed here). */
    fun onMotion(e: MotionEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK || e.action != MotionEvent.ACTION_MOVE) return false
        val pad = pads.getOrPut(e.deviceId) { Pad() }
        update(e.deviceId, pad.x, direction(e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_X), pad.x.key,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT))
        update(e.deviceId, pad.y, direction(e.getAxisValue(MotionEvent.AXIS_HAT_Y), e.getAxisValue(MotionEvent.AXIS_Y), pad.y.key,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN))
        return true
    }

    private fun direction(hat: Float, stick: Float, current: Int, neg: Int, pos: Int): Int {
        if (abs(hat) >= 0.5f) return if (hat < 0) neg else pos
        // hysteresis: engage past 0.5, stay engaged until back under 0.3
        val engaged = if (current != 0) abs(stick) >= 0.3f && (if (stick < 0) neg else pos) == current else abs(stick) >= 0.5f
        return if (!engaged) 0 else if (stick < 0) neg else pos
    }

    private fun update(deviceId: Int, a: Axis, key: Int) {
        if (key == a.key) return
        val now = SystemClock.uptimeMillis()
        if (a.key != 0) emit(deviceId, a.key, KeyEvent.ACTION_UP, a.downTime, now, 0)
        handler.removeCallbacksAndMessages(a)
        a.key = key; a.repeats = 0
        if (key == 0) return
        a.downTime = now
        emit(deviceId, key, KeyEvent.ACTION_DOWN, now, now, 0)
        scheduleRepeat(deviceId, a, key, 400L)
    }

    private fun scheduleRepeat(deviceId: Int, a: Axis, key: Int, delay: Long) {
        handler.postAtTime({
            if (a.key == key) {
                a.repeats++
                emit(deviceId, key, KeyEvent.ACTION_DOWN, a.downTime, SystemClock.uptimeMillis(), a.repeats)
                scheduleRepeat(deviceId, a, key, 120L)
            }
        }, a, SystemClock.uptimeMillis() + delay)
    }

    private fun emit(deviceId: Int, key: Int, action: Int, downTime: Long, time: Long, repeat: Int) =
        send(KeyEvent(downTime, time, action, key, repeat, 0, deviceId, 0, 0, InputDevice.SOURCE_DPAD))

    /** Drop held directions (e.g. activity paused) so nothing keeps repeating. */
    fun reset() {
        handler.removeCallbacksAndMessages(null)
        pads.clear()
    }
}
