package com.metallic.chiaki.stream

import androidx.compose.foundation.layout.fillMaxSize
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.metallic.chiaki.cloudpadui.data.ControllerDevices
import com.metallic.chiaki.cloudpadui.data.Settings
import com.metallic.chiaki.cloudpadui.ui.DesignScale
import com.metallic.chiaki.cloudpadui.ui.Sidebar
import com.metallic.chiaki.cloudpadui.ui.StreamMenu
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.common.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/**
 * The home screen's sidebar, shown over a running stream (Back / PS button), with the stream-only items from
 * [StreamMenu] at the top. It lives in its own full-screen window (like the legacy quick panel's Dialog) so the
 * controller drives the menu while it is open instead of the game.
 */
@OptIn(androidx.compose.animation.ExperimentalAnimationApi::class)
class StreamSidebarHost(
	private val activity: StreamActivity,
	private val preferences: Preferences,
	private val menu: () -> StreamMenu,
	private val onPictureChanged: () -> Unit,
	/** The menu shows (true) / has gone (false): PS5 cloud is told its screen is covered */
	private val onShownChanged: (Boolean) -> Unit = {}
) {
	private var dialog: ComponentDialog? = null
	private var visibility: MutableTransitionState<Boolean>? = null
	/** A TV: the menu drawn inside the stream's own window (see [open]); its view, navigator and clean-up */
	private var inWindow: ComposeView? = null
	private var inWindowNavigator: com.metallic.chiaki.cloudpadui.data.PadNavigator? = null
	private var inWindowGone: (() -> Unit)? = null

	val isShowing: Boolean get() = dialog?.isShowing == true || inWindow != null
	/** open inside the stream's window (not a window of its own) */
	val isInWindow: Boolean get() = inWindow != null

	fun toggle() = if(isShowing) close() else open()

	/** Animated close (the sidebar slides out, then the window goes). */
	fun close()
	{
		if(inWindow != null && inWindow === kept) keptTransition.value.targetState = androidx.compose.animation.EnterExitState.PostExit
		else visibility?.targetState = false
	}

	/** No animation: before the activity finishes or enters picture-in-picture. */
	fun dismissNow() { dialog?.dismiss(); removeInWindow() }

	/**
	 * A TV: the in-window menu is built once and kept, hidden between opens. Built from scratch on every open, its first
	 * frame took 106-127 ms (every row composed and measured anew) and the first scroll composed rows again. While hidden
	 * it goes back to its first page at the top (Sidebar's `shown`), so each open looks as before.
	 */
	private var kept: ComposeView? = null
	private val keptMenu = androidx.compose.runtime.mutableStateOf<StreamMenu?>(null)
	private val keptShown = androidx.compose.runtime.mutableStateOf(false)
	private val keptOpens = androidx.compose.runtime.mutableIntStateOf(0)
	/** this open's slide in / out (a new one per open: in from PreEnter, out to PostExit, as AnimatedVisibility plays them) */
	private val keptTransition = androidx.compose.runtime.mutableStateOf(
		MutableTransitionState(androidx.compose.animation.EnterExitState.PostExit))

	private fun removeInWindow()
	{
		val v = inWindow ?: return
		inWindow = null
		if(v === kept)
		{
			// kept for the next open: hidden (still laid out, not drawn), back to the first page while it's away
			v.visibility = android.view.View.INVISIBLE
			keptShown.value = false
			keptTransition.value = MutableTransitionState(androidx.compose.animation.EnterExitState.PostExit)
			com.metallic.chiaki.cloudpadui.ui.SideCover.left = Float.POSITIVE_INFINITY
		}
		else (v.parent as? ViewGroup)?.removeView(v)
		inWindowGone?.invoke()
		inWindowGone = null
		inWindowNavigator = null
		visibility = null
		activity.menuViewRemoved()
	}

	/** Keys while the in-window menu is open (StreamActivity hands them over first): as the menu's own window took them
	 *  (normalised, ✕ falling back to OK), the PS button's release closing it. Null: not open in the window. */
	fun dispatchKey(event: KeyEvent): Boolean?
	{
		if(inWindow == null) return null
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE)
		{
			if(event.action == KeyEvent.ACTION_UP) close()
			return true
		}
		val sent = com.metallic.chiaki.cloudpadui.data.PadInput.normalize(event)
		val claimed = com.metallic.chiaki.cloudpadui.data.ConfirmKey.dispatch(sent) { activity.dispatchKeyToViews(it) }
		com.metallic.chiaki.cloudpadui.data.PadInput.logKey("stream menu", event, sent, claimed)
		return claimed
	}

	/** Sticks / D-pad hats while the in-window menu is open: per controller, as in the menu's own window. */
	fun dispatchMotion(ev: android.view.MotionEvent): Boolean?
	{
		if(inWindow == null) return null
		if(!com.metallic.chiaki.cloudpadui.data.InputGate.allows(ev.device, press = false)) return true
		if(com.metallic.chiaki.cloudpadui.data.DebugFlags.perControllerNavigation && inWindowNavigator?.onMotion(ev) == true) return true
		return activity.dispatchMotionToViews(ev)
	}

	fun open()
	{
		if(isShowing) return
		// they know how it opens now
		activity.closeMenuTip()
		Settings.bind(preferences)
		Settings.bindPopups(activity)
		// remap page edits apply to the running session straight away
		com.metallic.chiaki.cloudpadui.ui.RemapHooks.onMappingChanged = { activity.reloadInputMapping() }
		// the controller card's volume sliders: apply to the running controllers too, not only the preference
		Settings.item("aud", 0).onChanged = { v -> activity.setDualSenseSpeakerVolume(v) }
		Settings.item("aud", 1).onChanged = { v -> activity.setDualSenseHeadphoneVolume(v) }
		// each controller card's own volume sliders: that pad only, live
		com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onSpeaker = { address, v -> activity.setPadSpeakerVolume(address, v) }
		com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onHeadphone = { address, v -> activity.setPadHeadphoneVolume(address, v) }
		com.metallic.chiaki.cloudpadui.data.CloudA11yHooks.onChanged = { activity.sendCloudAccessibility() }

		val streamMenu = menu()   // once per open: its rows hold state the composition must not recreate
		// A TV: drawn in the stream's own window, not a window of its own. The TV's display hardware has one plane for app
		// UI beside the video; a second window made its compositor draw every frame on the GPU (trace: GPU composition
		// for as long as a second window was up, frames stalling). Keys and sticks come here through StreamActivity.
		// Panel-only (system blur behind the panel) needs its own window, so it keeps the dialog.
		com.metallic.chiaki.cloudpadui.ui.SystemBlur.init(activity)
		if(!com.metallic.chiaki.cloudpadui.ui.SystemBlur.active && com.metallic.chiaki.cloudpadui.data.Device.isTv(activity))
		{
			openKept(streamMenu)
			return
		}
		val state = MutableTransitionState(false).apply { targetState = true }
		visibility = state
		// Controller sticks / D-pad hats arrive here as motion, not keys. Left to this window, Android's own joystick-to-
		// D-pad converter turned them into presses with ONE state for every controller: with two DualSenses the idle
		// pad's stick noise re-armed the held press and one press moved the selector 2-3 rows. Per controller instead,
		// exactly as Home does (CloudPadHomeActivity + PadNavigator).
		var navigator: com.metallic.chiaki.cloudpadui.data.PadNavigator? = null
		// how the menu goes once its slide-out has played: the dialog dismissed, or (in the window) its view removed
		var finish: () -> Unit = {}
		val d = object : ComponentDialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
		{
			// its own window: keys come here, not through StreamActivity
			override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean
			{
				val sent = com.metallic.chiaki.cloudpadui.data.PadInput.normalize(event)
				com.metallic.chiaki.cloudpadui.ui.PhoneUi.leaveTouchMode(window, sent)
				// ✕ the menu didn't take goes on as OK (ConfirmKey: the Mi TV has no system fallback for it)
				val claimed = com.metallic.chiaki.cloudpadui.data.ConfirmKey.dispatch(sent) { super.dispatchKeyEvent(it) }
				com.metallic.chiaki.cloudpadui.data.PadInput.logKey("stream menu", event, sent, claimed)
				return claimed
			}

			override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean
			{
				if(!com.metallic.chiaki.cloudpadui.data.InputGate.allows(ev.device, press = false)) return true
				if(com.metallic.chiaki.cloudpadui.data.DebugFlags.perControllerNavigation && navigator?.onMotion(ev) == true) return true
				return super.dispatchGenericMotionEvent(ev)
			}
		}
		navigator = com.metallic.chiaki.cloudpadui.data.PadNavigator { key -> d.dispatchKeyEvent(key) }
		com.metallic.chiaki.cloudpadui.ui.SystemBlur.init(activity)
		// Debug "Live blur (system)": the menu's window is only the panel, so only it is blurred
		val panelOnly = com.metallic.chiaki.cloudpadui.ui.SystemBlur.active && !com.metallic.chiaki.cloudpadui.ui.PhoneUi.active
		val screenW = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
		val view = ComposeView(activity).apply {
			setContent {
				CloudPadTheme { DesignScale(selectorTouch = false, referenceWidthPx = if(panelOnly) screenW.toFloat() else null) {
					val controllers by produceState(initialValue = ControllerDevices.connected(activity, ControllerDevices.lastDualSense)) {
						while(true)
						{
							value = withContext(Dispatchers.IO) {
								runCatching { ControllerDevices.connected(activity, ControllerDevices.lastDualSense) }.getOrDefault(value)
							}
							delay(1500)
						}
					}
					// Home sits inside a themed Surface that makes white the default text colour; this window has no such
					// Surface, so text without an explicit colour came out black.
					AnimatedVisibility(state, enter = EnterTransition.None, exit = ExitTransition.None) {
						androidx.compose.runtime.CompositionLocalProvider(
							androidx.tv.material3.LocalContentColor provides com.metallic.chiaki.cloudpadui.ui.theme.Palette.Text
						) {
						// the gliding selector, as on Home: one ring drawn above the menu. Without it each row drew its own
						// ring inside its rounded card, which clipped the outward ring away (the selector looked missing)
						com.metallic.chiaki.cloudpadui.ui.GlideHost(androidx.compose.ui.Modifier.fillMaxSize(), touch = false) {
						Sidebar(
							controllers = controllers,
							psnAvatarUrl = preferences.psnAvatarUrl,
							onClose = { state.targetState = false },
							stream = streamMenu
						)
						}
						}
					}
					LaunchedEffect(state.currentState, state.targetState, state.isIdle) {
						if(state.isIdle && !state.currentState && !state.targetState) finish()
					}
				} }
			}
		}
		finish = { d.dismiss() }
		d.setContentView(view)
		d.window?.apply {
			if(panelOnly)
			{
				// the panel (440 of the design's 1280) on the right; Android blurs what's behind it and dims the rest
				setLayout((screenW * 440f / 1280f).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
				setGravity(android.view.Gravity.END or android.view.Gravity.TOP)
				addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
			}
			else setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
			setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
			setDimAmount(if(panelOnly) 0.33f else 0f)
			if(panelOnly) com.metallic.chiaki.cloudpadui.ui.SystemBlur.apply(this)
			WindowCompat.setDecorFitsSystemWindows(this, false)
			WindowInsetsControllerCompat(this, decorView).apply {
				hide(WindowInsetsCompat.Type.systemBars())
				systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
			}
		}
		// PS button closes it again (on the stream it opens it)
		d.setOnKeyListener { _, keyCode, event ->
			if(keyCode == KeyEvent.KEYCODE_BUTTON_MODE)
			{
				if(event.action == KeyEvent.ACTION_UP) close()
				true
			}
			else false
		}
		val blurring = com.metallic.chiaki.cloudpadui.ui.LiveBlur.on
		if(blurring) com.metallic.chiaki.cloudpadui.ui.LiveBlur.acquire(activity.blurSource())
		d.setOnDismissListener {
			if(blurring) com.metallic.chiaki.cloudpadui.ui.LiveBlur.release()
			navigator?.reset()   // nothing held keeps repeating into a closed menu
			com.metallic.chiaki.cloudpadui.ui.RemapHooks.onMappingChanged = null
			com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onSpeaker = null
			com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onHeadphone = null
			com.metallic.chiaki.cloudpadui.data.CloudA11yHooks.onChanged = null
			if(dialog === d) { dialog = null; visibility = null }
			onShownChanged(false)
		}
		dialog = d
		d.show()
		onShownChanged(true)
	}

	/** A TV: the kept in-window menu shown (built the first time), sliding in as before */
	private fun openKept(streamMenu: StreamMenu)
	{
		val blurringHere = com.metallic.chiaki.cloudpadui.ui.LiveBlur.on
		if(blurringHere) com.metallic.chiaki.cloudpadui.ui.LiveBlur.acquire(activity.blurSource())
		keptMenu.value = streamMenu
		val view = kept ?: keptView().also { kept = it }
		inWindowNavigator = com.metallic.chiaki.cloudpadui.data.PadNavigator { key -> dispatchKey(key) ?: false }
		inWindowGone = {
			if(blurringHere) com.metallic.chiaki.cloudpadui.ui.LiveBlur.release()
			inWindowNavigator?.reset()
			com.metallic.chiaki.cloudpadui.ui.RemapHooks.onMappingChanged = null
			com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onSpeaker = null
			com.metallic.chiaki.cloudpadui.ui.PadVolumeHooks.onHeadphone = null
			com.metallic.chiaki.cloudpadui.data.CloudA11yHooks.onChanged = null
			onShownChanged(false)
		}
		inWindow = view
		keptTransition.value = MutableTransitionState(androidx.compose.animation.EnterExitState.PreEnter).apply {
			targetState = androidx.compose.animation.EnterExitState.Visible
		}
		keptShown.value = true
		keptOpens.intValue++
		view.visibility = android.view.View.VISIBLE
		activity.addMenuView(view)   // attached the first time; the touchpad and the UI threads go to the menu every time
		view.post { view.requestFocus() }
		onShownChanged(true)
	}

	private fun keptView() = ComposeView(activity).apply {
		// kept for the activity's life (hidden between opens), gone with its window
		setViewCompositionStrategy(androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnDetachedFromWindow)
		setContent {
			CloudPadTheme { DesignScale(selectorTouch = false) {
				val shown by keptShown
				// the controllers, read every 1.5 s while the menu shows (not while it's hidden)
				val controllers by produceState(initialValue = ControllerDevices.connected(activity, ControllerDevices.lastDualSense)) {
					while(true)
					{
						if(!keptShown.value) androidx.compose.runtime.snapshotFlow { keptShown.value }.first { it }
						value = withContext(Dispatchers.IO) {
							runCatching { ControllerDevices.connected(activity, ControllerDevices.lastDualSense) }.getOrDefault(value)
						}
						delay(1500)
					}
				}
				val ts = keptTransition.value
				val transition = androidx.compose.animation.core.updateTransition(ts, label = "streamMenu")
				val scope = androidx.compose.runtime.remember(transition) {
					object : androidx.compose.animation.AnimatedVisibilityScope {
						override val transition = transition
					}
				}
				// Home sits inside a themed Surface that makes white the default text colour; this window has no such
				// Surface, so text without an explicit colour came out black.
				androidx.compose.runtime.CompositionLocalProvider(
					androidx.tv.material3.LocalContentColor provides com.metallic.chiaki.cloudpadui.ui.theme.Palette.Text
				) {
					// the gliding selector, as on Home: one ring drawn above the menu. Without it each row drew its own
					// ring inside its rounded card, which clipped the outward ring away (the selector looked missing)
					com.metallic.chiaki.cloudpadui.ui.GlideHost(androidx.compose.ui.Modifier.fillMaxSize(), touch = false) {
						val m = keptMenu.value
						if(m != null) with(scope) {
							Sidebar(
								controllers = controllers,
								psnAvatarUrl = preferences.psnAvatarUrl,
								onClose = { close() },
								stream = m,
								shown = shown,
								opens = keptOpens.intValue
							)
						}
					}
				}
				// slid out: hidden until the next open
				LaunchedEffect(ts) {
					androidx.compose.runtime.snapshotFlow {
						ts.isIdle && ts.currentState == androidx.compose.animation.EnterExitState.PostExit
					}.first { it }
					if(inWindow === kept) removeInWindow()
				}
			} }
		}
	}
}
