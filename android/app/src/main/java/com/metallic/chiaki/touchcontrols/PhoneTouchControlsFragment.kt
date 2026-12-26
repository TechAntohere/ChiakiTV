// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.touchcontrols

import android.content.Context
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.Observer
import com.metallic.chiaki.cloudpadui.data.Gamepads
import io.reactivex.rxkotlin.Observables.combineLatest

/** The phone's on-screen controller ([PhonePadView]): on by default, and out of the way while a real one is connected. */
class PhoneTouchControlsFragment : TouchControlsFragment()
{
	var onPs: ((Boolean) -> Unit)? = null
	/** hidden for now, whatever the setting says (picture in picture) */
	var suspended = false
		set(value) { field = value; update() }
	/** on, or fading in; it takes no touches while it fades out */
	private var showing = false
	private var leaving = false

	/** The stream is closing: the controller fades out first. How long that takes (0: it isn't on screen). */
	fun fadeAway(): Long { leaving = true; val was = showing; update(); return if(was) FADE_OUT_MS else 0L }

	private var pad: PhonePadView? = null

	private val devices = object : InputManager.InputDeviceListener
	{
		override fun onInputDeviceAdded(deviceId: Int) = update()
		override fun onInputDeviceRemoved(deviceId: Int) = update()
		override fun onInputDeviceChanged(deviceId: Int) = update()
	}

	private val wired: () -> Unit = { update() }

	private fun inputManager() = requireContext().getSystemService(Context.INPUT_SERVICE) as InputManager

	override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View
	{
		val context = requireContext()
		val touchpad = TouchpadView(context).apply { evenSwipes = true }
		val pad = PhonePadView(context).also { this.pad = it }
		pad.onTouchpadPlaced = { r ->
			// after this layout pass: a size set during it would be ignored
			touchpad.post {
				touchpad.layoutParams = FrameLayout.LayoutParams(r.width().toInt(), r.height().toInt()).apply {
					leftMargin = r.left.toInt(); topMargin = r.top.toInt() }
			}
		}
		pad.onPs = { onPs?.invoke(it) }
		pad.onState = { s ->
			fun axis(f: Float) = (Short.MAX_VALUE * f).toInt().toShort()
			ownControllerState = ownControllerState.copy().apply {
				buttons = s.buttons
				l2State = if(s.l2) 255U else 0U
				r2State = if(s.r2) 255U else 0U
				leftX = axis(s.lx); leftY = axis(s.ly)
				rightX = axis(s.rx); rightY = axis(s.ry)
			}
		}
		controllerStateProxy.onNext(combineLatest(ownControllerStateSubject, touchpad.controllerState) { a, b -> a or b })
		return object : FrameLayout(context)
		{
			override fun onInterceptTouchEvent(event: android.view.MotionEvent) = !showing
		}.apply {
			layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
			visibility = View.GONE; alpha = 0f
			addView(pad, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
			addView(touchpad, FrameLayout.LayoutParams(0, 0))
		}
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?)
	{
		super.onViewCreated(view, savedInstanceState)
		showing = false
		onScreenControlsEnabled?.observe(viewLifecycleOwner, Observer { update() })
		inputManager().registerInputDeviceListener(devices, Handler(Looper.getMainLooper()))
		com.metallic.chiaki.dualsense.DualSenseUsb.listeners += wired
		update()
	}

	override fun onDestroyView()
	{
		inputManager().unregisterInputDeviceListener(devices)
		com.metallic.chiaki.dualsense.DualSenseUsb.listeners -= wired
		pad = null
		super.onDestroyView()
	}

	private fun update()
	{
		val root = view ?: return
		pad?.refreshLayout()
		val show = onScreenControlsEnabled?.value == true && !suspended && !leaving && !com.metallic.chiaki.dualsense.DualSenseUsb.holds &&
			InputDevice.getDeviceIds().none { Gamepads.isController(InputDevice.getDevice(it)) }
		if(show == showing) return
		showing = show
		if(!show) pad?.releaseAll()
		root.animate().cancel()
		if(suspended) { root.visibility = View.GONE; root.alpha = 0f; return }   // the small window: at once
		root.visibility = View.VISIBLE
		root.animate().alpha(if(show) 1f else 0f).setDuration(if(show) 320L else FADE_OUT_MS)
			.setInterpolator(android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)).withLayer()
			.withEndAction { if(!showing) root.visibility = View.GONE }
	}

	private companion object { const val FADE_OUT_MS = 200L }
}
