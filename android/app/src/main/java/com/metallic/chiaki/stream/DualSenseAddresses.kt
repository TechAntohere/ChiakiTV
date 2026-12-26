package com.metallic.chiaki.stream

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.view.InputDevice
import java.security.MessageDigest

/**
 * Bluetooth address of a connected controller, without hidden APIs.
 *
 * InputDevice.getBluetoothAddress() is blocked for apps and InputDevice.toString() omits the address. But Android's
 * InputDevice descriptor is sha1(":%04x:%04x:" vendor/product + "uniqueId:" + uniq) and for a Bluetooth HID pad uniq is
 * its MAC (hid-playstation, lowercase). So: hash each paired device's address and compare with the descriptor.
 * Verified against real DualSense descriptors (2026-10-10).
 */
object DualSenseAddresses {
    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @SuppressLint("MissingPermission")
    private fun pairedAddresses(context: Context): List<String> = runCatching {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        adapter?.bondedDevices?.mapNotNull { it.address } ?: emptyList()
    }.getOrDefault(emptyList())

    fun isDualSense(d: InputDevice): Boolean =
        ((d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) &&
            (d.vendorId == 0x054c || d.name.contains("DualSense", true) || d.name.contains("Wireless Controller", true))

    /** By device id, the wired pad the app holds included (Android has no input device for it then). */
    fun ofId(context: Context, deviceId: Int): String? =
        com.metallic.chiaki.dualsense.DualSenseUsb.addressOf(deviceId) ?: InputDevice.getDevice(deviceId)?.let { of(context, it) }

    /** Address of [device] (upper case), or null when no paired device hashes to its descriptor. */
    fun of(context: Context, device: InputDevice): String? {
        val desc = device.descriptor ?: return null
        val prefix = ":%04x:%04x:uniqueId:".format(device.vendorId, device.productId)
        return pairedAddresses(context).firstOrNull { mac ->
            sha1(prefix + mac.lowercase()) == desc || sha1(prefix + mac.uppercase()) == desc
        }?.uppercase()
    }

    /**
     * Connected DualSense controllers' addresses: player 1 first (the same rule as the stream's slot 0 - Home's
     * player 1, else the pad on the main profile, else the lowest device id), then input-device order. The output
     * engines take each pad's speaker channel from this order until the stream assigns real slots on a pad's first
     * input; in plain device order the mapping flipped at that moment, and the sound playing right then started on one
     * pad and finished on the other (2026-10-23).
     */
    fun connected(context: Context): List<String> {
        val paired = pairedAddresses(context)
        val pads = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
            .filter { isDualSense(it) }
            .sortedBy { it.id }
        val accounts = com.metallic.chiaki.cloudpadui.data.Accounts
        val playerOne = com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId?.takeIf { id -> pads.any { it.id == id } }
            ?: pads.firstOrNull { d -> accounts.accountFor(d.descriptor.orEmpty())?.let { accounts.isMain(it) } == true }?.id
        return pads.sortedBy { if (it.id == playerOne) 0 else 1 }
            .mapNotNull { d ->
                val desc = d.descriptor ?: return@mapNotNull null
                val prefix = ":%04x:%04x:uniqueId:".format(d.vendorId, d.productId)
                paired.firstOrNull { mac -> sha1(prefix + mac.lowercase()) == desc || sha1(prefix + mac.uppercase()) == desc }?.uppercase()
            }
            .distinct()
    }
}
