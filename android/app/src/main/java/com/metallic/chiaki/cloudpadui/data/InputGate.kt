package com.metallic.chiaki.cloudpadui.data

import android.view.InputDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue

/**
 * Which controller may drive the app UI. Only player 1 navigates Home / sidebar / library / popups, so a second
 * controller can't make the selector jump around. While "Who's playing?" is open for a newly connected controller,
 * that controller is exclusive instead. Touch and non-gamepad input always pass.
 */
object InputGate {
    @Volatile var playerOneDeviceId: Int? = null
    @Volatile var exclusiveDeviceId: Int? = null
    /** Uptime of the last button another controller pressed while "Who's playing?" waited on its own controller:
     *  the popup flashes its "pick with the … controller" hint instead of looking frozen. */
    var blockedPressAt by mutableLongStateOf(0L)

    fun noteBlockedPress() { if (exclusiveDeviceId != null) blockedPressAt = android.os.SystemClock.uptimeMillis() }

    /** Player 1 idle this long: another pad may drive the menus (player-1-only must never leave the app dead). */
    private const val IDLE_HANDOVER_MS = 8_000L
    @Volatile private var ownerActiveAt = 0L
    @Volatile private var lastBlockLog = 0L

    /** [press]: a key event (D-pad / stick moves arrive here again as keys from PadNavigator). Raw motion - stick
     *  drift included - neither counts as player 1 being active nor gets logged. */
    fun allows(device: InputDevice?, press: Boolean = true): Boolean {
        // the pad on the cable, held by the app: player 1's, and no input device of Android's (nothing else comes without one)
        val wired = com.metallic.chiaki.dualsense.DualSenseUsb.held?.deviceId
        if (device == null) {
            if (wired == null) return true
            val asked = exclusiveDeviceId
            if (asked != null && asked != wired && InputDevice.getDevice(asked) != null) return false
            if (press) ownerActiveAt = android.os.SystemClock.uptimeMillis()
            return true
        }
        if (!Gamepads.isController(device)) return true   // remotes / keyboards always pass
        // "Who's playing?" exclusivity always applies; player-1-only is a debug switch
        val exclusive = exclusiveDeviceId
        val owner = exclusive ?: (if (DebugFlags.playerOneOnlyMenus) playerOneDeviceId else null) ?: return true
        // the owner may have disconnected: don't lock everyone out
        if (owner != wired && InputDevice.getDevice(owner) == null) return true
        val now = android.os.SystemClock.uptimeMillis()
        if (device.id == owner) { if (press) ownerActiveAt = now; return true }
        // player-1-only: after another pad took the main profile, the old one was silently dead (and with player 1
        // idle, so was everyone). Player 1 hasn't pressed anything for a while: the other pad isn't locked out.
        // (Player 1's stick drift used to count as activity, so the handover never came.)
        if (exclusive == null && now - ownerActiveAt > IDLE_HANDOVER_MS) return true
        if (press && now - lastBlockLog > 2_000) {
            lastBlockLog = now
            android.util.Log.i("InputGate", "blocked device ${device.id} (${device.name}); owner=$owner exclusive=$exclusive")
        }
        return false
    }
}
