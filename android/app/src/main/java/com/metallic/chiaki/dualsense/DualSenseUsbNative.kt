// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.dualsense

/** The timed USB transfers of a DualSense on a cable (cpp/dualsense-usb-jni.c): Java has none. Used by [DualSenseUsb]. */
internal object DualSenseUsbNative
{
	init { System.loadLibrary("chiaki-jni") }

	const val SPEAKER = 0
	const val VOICE = 1
	const val HAPTICS = 2

	@JvmStatic external fun start(fd: Int, hidEp: Int, outEp: Int, micEp: Int, micSize: Int, hapticsMs: Int): Long
	@JvmStatic external fun stop(h: Long)
	@JvmStatic external fun free(h: Long)
	@JvmStatic external fun play(h: Long, ring: Int, pcm: ShortArray, frames: Int)
	@JvmStatic external fun read(h: Long, out: ByteArray, ms: Int): Int
	@JvmStatic external fun readMic(h: Long, reader: Int, out: ShortArray, ms: Int): Int
	@JvmStatic external fun letGo(fd: Int, iface: Int)
	@JvmStatic external fun giveBack(fd: Int, iface: Int): Int
}
