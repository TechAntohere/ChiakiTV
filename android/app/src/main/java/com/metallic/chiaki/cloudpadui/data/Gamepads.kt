package com.metallic.chiaki.cloudpadui.data

import android.view.InputDevice

/** Which input devices count as a player's game controller. */
object Gamepads {
    /**
     * A physical game controller: it has analog sticks (SOURCE_JOYSTICK). TV remotes don't — Android TV registers
     * them as "virtual-remote" / "virtual-search" devices that claim SOURCE_GAMEPAD for their D-pad and OK keys — so
     * a remote never becomes player 1, never takes a stream slot and is never offered "Who's playing?". It still
     * navigates the UI like any other non-controller input.
     */
    fun isController(device: InputDevice?): Boolean =
        device != null && !device.isVirtual &&
            (device.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
}
