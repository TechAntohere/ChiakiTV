// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import androidx.appcompat.app.AlertDialog
import com.metallic.chiaki.common.ext.alertDialogBuilder
import com.metallic.chiaki.common.ext.isTv
import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.PictureInPictureParams
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.core.content.ContextCompat
import android.graphics.Matrix
import android.graphics.BitmapFactory
import android.hardware.input.InputManager
import android.os.*
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.*
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupWindow
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.*
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxSize
import com.metallic.chiaki.lib.sessionType
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.metallic.chiaki.cloudpadui.ui.LaunchOverlay
import com.metallic.chiaki.cloudpadui.ui.LaunchTarget
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme

import com.pylux.stream.R
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.applyFocusHighlight
import com.metallic.chiaki.common.ext.viewModelFactory
import com.pylux.stream.databinding.ActivityStreamBinding
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.session.StreamStateConnected
import com.metallic.chiaki.session.StreamStateConnecting
import com.metallic.chiaki.session.StreamStateCreateError
import com.metallic.chiaki.session.StreamStateIdle
import com.metallic.chiaki.session.StreamStateLoginPinRequest
import com.metallic.chiaki.session.StreamStateMultiplayerPasscodeRequest
import com.metallic.chiaki.session.StreamStateQuit
import com.metallic.chiaki.session.StreamState
import com.metallic.chiaki.session.StreamInput
import com.metallic.chiaki.trophy.TrophyRepository
import com.metallic.chiaki.trophy.TrophyUnlockWatcher
import com.metallic.chiaki.touchcontrols.DefaultTouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchpadOnlyFragment
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.rxkotlin.addTo

private sealed class DialogContents
private object StreamQuitDialog: DialogContents()
private object CreateErrorDialog: DialogContents()
private object PinRequestDialog: DialogContents()
private object MultiplayerPasscodeDialog: DialogContents()
private object SessionRestartFailedDialog: DialogContents()

class StreamActivity : AppCompatActivity(), View.OnSystemUiVisibilityChangeListener
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		/** Cover art URL for the Quick Settings panel's "Current game" header — only ever set
		 *  by cloud-streaming launch paths (CloudPlayFragment); absent for Remote Play, where
		 *  that header is hidden entirely. */
		const val EXTRA_GAME_IMAGE_URL = "game_image_url"
		/** nice of the main / RenderThread while the in-window menu is open (see boostMenuThreads) */
		private const val MENU_UI_PRIORITY = -14
		const val EXTRA_CLOUDPAD_WAIT_OVERLAY = "cloudpad_wait_overlay"
		const val EXTRA_CLOUDPAD_CONSOLE_NAME = "cloudpad_console_name"
		const val EXTRA_CLOUDPAD_CONSOLE_KIND = "cloudpad_console_kind"
		const val EXTRA_CLOUDPAD_CONSOLE_STANDBY = "cloudpad_console_standby"
		/** "con" (console connect, default) | "cloud": the waiting scene to continue from Home's launch. */
		const val EXTRA_CLOUDPAD_LAUNCH_MODE = "cloudpad_launch_mode"
		const val EXTRA_CLOUDPAD_META = "cloudpad_meta"
		const val EXTRA_CLOUDPAD_CONCEPT_ID = "cloudpad_concept_id"
		const val EXTRA_CLOUDPAD_IMAGE_URL = "cloudpad_image_url"
		const val EXTRA_CLOUDPAD_HANDOFF_IMAGE = "cloudpad_handoff_image"
		/** Cloud launch as one screen: the game (CloudGame) whose server this screen allocates itself; EXTRA_CONNECT_INFO
		 *  is then CloudConnectInfoBuilder.pending(), completed before the session starts */
		const val EXTRA_CLOUDPAD_CLOUD_GAME = "cloudpad_cloud_game"
		/** Stable image key of the cover Home was showing (LaunchTarget.imageKey): the launch scene starts on that frame */
		const val EXTRA_CLOUDPAD_IMAGE_KEY = "cloudpad_image_key"
		/** After a woken console first answers on the session port it still needs a moment before it accepts one. */
		private const val WAKE_SETTLE_MS = 8_000L
		private const val HIDE_UI_TIMEOUT_MS = 4000L
		/** How long the DualSense headphone volume HUD stays up after the last key press. */
		private const val HIDE_HEADPHONE_VOLUME_TIMEOUT_MS = 1500L
		/** Percentage points per volume-key press, matching Senshi. */
		private const val HEADPHONE_VOLUME_STEP = 5
		/** How long to wait before the silent retry for CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_IN_USE
		 *  (see [autoRetriedFirstConnect]) — confirmed on-device that retrying immediately after that
		 *  quit reason reliably fails again with the same reason, since it's the console itself, not
		 *  just this app, that needs the time to actually release the just-closed previous session. */
		private const val RP_IN_USE_RETRY_DELAY_MS = 3000L
		private const val CLOUD_AUDIO_3D_PACING_MS = 2000L
		/** Silent "already in use" retries before the Reconnect dialog: 4 x 3 s. After a restart the console took ~9 s
		 *  to let go (2026-10-27); the old first-connect-only retry left the dialog to be pressed six times. */
		private const val RP_IN_USE_MAX_RETRIES = 4

		/** Closing a stream: how long its last frame may take to arrive before Home comes back without the dissolve. */
		private const val CLOSE_FRAME_TIMEOUT_MS = 1000L
		/** Re-advertise the controller audio route after the title has had time to start.
		 * Some games only create their pad-speaker mix after launch and miss the
		 * PORTSTATES sent during the stream handshake. */
		/*
		 * Sony's ProsperoAudioState worker polls the title's AudioOut handles once a
		 * second.  A pad-speaker handle can appear well after Takion reaches Connected;
		 * when it does, the first-party client publishes the newly-observed PORTSTATES
		 * record.  Android cannot observe the blade's handles, so replay the current
		 * route over the same startup window instead of betting on one 12-second sample.
		 */
		private const val PADSPK_ROUTE_RETRY_INTERVAL_MS = 1_000L
		/** Startup route polls: 10 at 1 s, then every 5 s, 90 s in all (was 90 polls at 1 s) */
		private const val PADSPK_ROUTE_FAST_POLLS = 10
		private const val PADSPK_ROUTE_SLOW_INTERVAL_MS = 5_000L
		private const val PADSPK_ROUTE_RETRY_COUNT = PADSPK_ROUTE_FAST_POLLS + 16
		/** FULL is normally static, but titles can bring up their AudioOut graph long after
		 * Takion connects. Re-publish it sparsely so a late title sees capability followed
		 * by the live route, without sending the 73-byte snapshot every poll. */
		private const val PADSPK_CAPABILITY_RETRY_EVERY = 5
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var controllerFeedbackManager: ControllerFeedbackManager

	/**
	 * True while the DualSense's 3.5mm jack is plugged and stream audio is being
	 * routed to it. Only then do the hardware volume keys get retargeted from
	 * phone volume to the controller's headphone output -- with the jack out,
	 * that control does nothing, so the keys are left alone.
	 */
	@Volatile private var dualSenseJackAudioActive = false
	/** Guards against the HUD seek bar's own listener re-entering the setter. */
	private var updatingHeadphoneVolumeSeekBar = false
	private val hideHeadphoneVolumeRunnable = Runnable { hideHeadphoneVolumeOverlay() }

	/** True if a DualSense is reachable over BT right now — used by QuickSettingsPanel
	 *  to decide whether to show its DualSense section at all. */
	val isDualSenseConnected: Boolean
		get() = this::controllerFeedbackManager.isInitialized && controllerFeedbackManager.isBluetoothControllerActive

	/** Controller battery 0..100, or null if not yet known. */
	val dualSenseBatteryPercent: Int?
		get() = if(this::controllerFeedbackManager.isInitialized) controllerFeedbackManager.controllerBatteryPercent else null

	/** Whether the controller's headphone jack is currently plugged. */
	val isDualSenseJackPlugged: Boolean get() = dualSenseJackAudioActive
	private lateinit var binding: ActivityStreamBinding
	private val micSwitchListener: (Boolean) -> Unit = { on -> runOnUiThread { if(!isFinishing) switchMicrophone(on) } }
	private var cloudPadWaitOverlay: ComposeView? = null
	/** Back on the connect screen: its scene fades out and closes, as from its own Cancel */
	private val cloudPadCancelConnect = mutableStateOf(false)
	/** The home sidebar over the stream (Back / PS); the legacy quick panel is its "More stream options". */
	private lateinit var streamSidebar: StreamSidebarHost
	/** 16:9 key art for the sidebar's Close card (cloud: the game's cover, fetched in the background). */
	@Volatile private var streamMenuArtUrl: String? = null
	/** Cloud games: the streamed game's trophies for the stream menu (loaded in the background, refreshed <= 1/min) */
	private var streamTrophies: com.metallic.chiaki.cloudpadui.ui.StreamTrophies? = null
	private var streamTrophiesLoadedMs = 0L
	private var cloudPadHandoffSnapshot: ImageView? = null
	/** Startup timing (tag StreamStartup): where the UI thread goes between tapping Stream and the first frame. */
	private var startupT0 = 0L
	private var startupFirstFrameLogged = false
	private fun startupMark(what: String)
	{
		if(startupT0 != 0L)
			Log.i("StreamStartup", "${android.os.SystemClock.uptimeMillis() - startupT0} ms  $what")
	}

	/** Main mix currently mirrored to the DualSense headphone jacks (see anyJackListener in onCreate). */
	@Volatile private var controllerJackMirror = false
	/** False while a just-woken console is still booting; the session starts when it opens (see onCreate). */
	private var wakeGateOpen = true
	private val cloudPadConnectionReady = mutableStateOf(false)
	/** Remote Play: the blades open once there's a picture behind them. A console says "connected" well before its first
	 *  one (1.8 s with HDR): they were almost open by then, onto black. After 5 s they open anyway. */
	private var firstPictureWait: kotlinx.coroutines.Job? = null
	private fun revealWithFirstPicture()
	{
		if(cloudPadConnectionReady.value || firstPictureWait?.isActive == true) return
		if(viewModel.connectInfo.sessionType != com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
		{
			cloudPadConnectionReady.value = true
			return
		}
		firstPictureWait = lifecycleScope.launch {
			val t0 = SystemClock.uptimeMillis()
			var seen = false
			while(!seen && SystemClock.uptimeMillis() - t0 < 5000)
			{
				seen = (viewModel.session.session?.videoFrames() ?: 0L) > 0L
				if(!seen) kotlinx.coroutines.delay(16)
			}
			Log.i("StreamStartup", "first picture ${if(seen) "${SystemClock.uptimeMillis() - t0} ms after connecting" else "not there after 5 s"}")
			cloudPadConnectionReady.value = true
		}
	}
	/** False while a woken console hasn't answered yet: the overlay holds its blue "Waking…" light bar. */
	private val cloudPadConsoleAwake = mutableStateOf(true)
	/** Remote Play progress for the overlay: 0 = finding / waking the console, 1 = session negotiating (Connecting). */
	private val cloudPadConsolePhase = androidx.compose.runtime.mutableIntStateOf(0)
	/** Cloud launch as one screen: the game whose server this screen allocates behind its launch scene (Home opened it
	 *  straight away); the session is gated like a waking console's until the server is ready. Null for other launches. */
	private var pendingCloudGame: com.metallic.chiaki.cloudplay.model.CloudGame? = null
	/** the allocation's status line (Sony's steps, queue position, a failure) for the launch scene */
	private val pendingCloudStatus = mutableStateOf<String?>(null)
	/** the launch failed (the status then holds its message): the scene's cloud is sad and sends the plane back */
	private val pendingCloudFailed = mutableStateOf(false)
	/** the server is allocated and the stream starting: the scene's Cancel fades out and Back no longer cancels */
	private val pendingCloudAllocated = mutableStateOf(false)
	/** Still allocating: no session to send input to, and the launch scene's Cancel is live. */
	private val cloudLaunchAllocating: Boolean
		get() = pendingCloudGame != null && !pendingCloudAllocated.value
	private var defaultTouchControlsFragment: DefaultTouchControlsFragment? = null
	/** a phone's on-screen controller */
	private var phoneControls: com.metallic.chiaki.touchcontrols.PhoneTouchControlsFragment? = null
	private lateinit var trophyUnlockPopupPresenter: TrophyUnlockPopupPresenter

	/** Only created for cloud sessions (Catalog/Library), which are the only ones with a known
	 *  game name/platform to match trophies against — null for Remote Play. */
	private var trophyUnlockWatcher: TrophyUnlockWatcher? = null
	/** Cloud streams (PS5 cloud, PS Now) end after 20 minutes without input, warned at 10 and 19 (clock icon). */
	private val cloudIdleTimeout = CloudIdleTimeout(
		onWarn = { minutes ->
			com.metallic.chiaki.cloudpadui.data.Notices.info(
				if(minutes == 1) "Cloud stream ends in 1 minute" else "Cloud stream ends in $minutes minutes",
				"Press any button to keep playing",
				R.drawable.ic_playtime, alert = minutes == 1)
		},
		onEnd = {
			com.metallic.chiaki.cloudpadui.data.Notices.info("Cloud stream ended", "No input for 20 minutes", R.drawable.ic_playtime)
			showCloseStreamOptions()   // a cloud stream: closes straight away, no dialog
		})

	/** Result callback for the most recent [micPermissionLauncher] request, invoked with the
	 *  grant result then cleared. Must be registered before STARTED, hence a class field. */
	private var pendingMicPermissionCallback: ((Boolean) -> Unit)? = null
	private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
		pendingMicPermissionCallback?.invoke(granted)
		pendingMicPermissionCallback = null
	}

	/**
	 * BLUETOOTH_CONNECT is a runtime permission from Android 12 (API 31). Every
	 * DualSense HID call needs it, and without it the BT bridge fails silently --
	 * the console still streams haptics frames to us, we just can't write
	 * anything back to the controller, which presents as "haptics don't work"
	 * with nothing in the log.
	 *
	 * Asked for once per session, on connect, and only when a DualSense-class
	 * device is actually present, so users without one are never prompted.
	 */
	private val bluetoothPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
		Log.i("StreamActivity", "BLUETOOTH_CONNECT granted=$granted")
		if(granted && this::controllerFeedbackManager.isInitialized)
		{
			// Re-arm: the bridge gave up earlier when the permission was denied.
			controllerFeedbackManager.handleSessionConnected(viewModel.session.connectInfo.ps5)
		}
	}
	private var bluetoothPermissionRequested = false

	private val uiVisibilityHandler = Handler()

	/** Tracks whether the activity is in the stopped state (between onStop and onStart).
	 *  Used to detect PiP dismissal: onStop fires while pip=true (so cleanup is skipped),
	 *  then onPictureInPictureModeChanged(false) fires — at that point we check this
	 *  flag to know we need to shut down the session. */
	private var activityStopped = false

	/** True for the duration of [startOverlayMoveMode] — pauses the performance overlay's live
	 *  stat updates (see the overlayData observer) while it's being dragged, so its content isn't
	 *  also changing while it's being repositioned. Secondary to [startOverlayMoveMode]'s own fix
	 *  (hosting the overlay in a separate window for the drag) for the disappearing-mid-drag bug,
	 *  but still worth keeping — you're repositioning it, not reading it, for that brief window. */
	private var overlayMoveModeActive = false

	/** The Done button while [overlayMoveModeActive] — see [moveModeConfirmButton]'s doc comment
	 *  for why controller input needs routing here instead of Android's ordinary focus search.
	 *  Null outside of overlay move mode. */
	private var overlayMoveDoneButton: View? = null

	/** Saved control state before entering PiP, so we can restore when exiting PiP */
	private var savedOnScreenControlsEnabled = false
	private var savedTouchpadOnlyEnabled = false

	/** [SystemClock.elapsedRealtime] when this session entered [StreamStateConnected]; 0 if not connected. */
	private var connectedAtElapsedRealtime: Long = 0L

	/** Wall-clock counterpart of [connectedAtElapsedRealtime], used as the "last played" timestamp
	 *  recorded against the game once the segment is flushed (elapsedRealtime is boot-relative and
	 *  not meaningful to persist/display). 0 if not connected. */
	private var connectedAtWallClockMs: Long = 0L

	/** True once this session has reached [StreamStateConnected] at least once. Unlike
	 *  [connectedAtElapsedRealtime] (which flushStreamTimeSegment resets back to 0 on every
	 *  disconnect, including the very one this flag needs to be checked against), this is never
	 *  reset — it exists purely to gate [autoRetriedFirstConnect] below to the console's very
	 *  first connection attempt for this Activity's lifetime. */
	private var everConnected = false

	/** Confirmed on-device: right after a console finishes waking (either from rest mode or a
	 *  cold power-on), its control connection can come up and respond to heartbeats successfully
	 *  while its actual AV/Takion streaming listener still refuses connections for a bit longer —
	 *  even well past the point our own host-list "Ready" state (see MainViewModel.confirmConsoleOn)
	 *  already waited out. The first real connection attempt against a console in this state
	 *  reliably fails with CHIAKI_QUIT_REASON_STREAM_CONNECTION_UNKNOWN ("Unknown Error in Stream
	 *  Connection"); a second attempt moments later, once that listener has caught up, reliably
	 *  succeeds. This silently retries once instead of surfacing that first failure to the user as
	 *  a "Session has quit" dialog — set true the moment that retry fires, so a second genuine
	 *  failure (the console really isn't reachable) still shows the normal dialog rather than
	 *  retrying forever. Only applies before the first successful connect ([everConnected]); a
	 *  later mid-stream disconnect always shows the dialog immediately, since auto-reconnecting
	 *  there could silently mask a real problem instead of just working around this one quirk.
	 *
	 *  Also gates the same single-silent-retry treatment for CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_IN_USE
	 *  ("Remote Play on Console is already in use") — confirmed on-device by re-tapping a tile
	 *  within a second or two of a previous session ending: the console hasn't finished releasing
	 *  that previous Remote Play session yet, so a fresh one gets rejected outright even though the
	 *  console is genuinely available. See [RP_IN_USE_RETRY_DELAY_MS] for why that retry is delayed
	 *  rather than immediate, unlike the Unknown-Error-Stream-Connection case above. */
	private var autoRetriedFirstConnect = false
	/** Silent "already in use" retries used since the last successful connection (see [RP_IN_USE_MAX_RETRIES]). */
	private var inUseRetries = 0

	private val reconnectRetryHandler = Handler(Looper.getMainLooper())
	private val audioRouteRetryHandler = Handler(Looper.getMainLooper())
	/** Invalidates delayed route sends whenever the native Session is replaced or disconnected. */
	private var audioRouteRetryGeneration = 0

	/** Physical Android gamepad id -> Takion controller slot. Slot zero keeps the
	 * existing StreamInput (including touch UI and motion); extra pads get an
	 * independent state accumulator and feedback sender. */
	private val multiplayerDeviceSlots = mutableMapOf<Int, Int>()
	private val multiplayerInputs = mutableMapOf<Int, StreamInput>()
	/** slot -> who is playing in it (account online id), for the passcode popup and banners */
	private val multiplayerSlotNames = mutableMapOf<Int, String>()
	/** deviceId -> uptime until which a failed join isn't retried */
	private val multiplayerJoinCooldown = mutableMapOf<Int, Long>()
	private val sidebarPlayerTwoHandler = Handler(Looper.getMainLooper())
	private var sidebarPlayerTwoState = ControllerState()
	var isSidebarPlayerTwoEnabled = false
		private set
	private lateinit var inputManager: InputManager
	private fun isDualSense(deviceId: Int) =
		InputDevice.getDevice(deviceId)?.let { it.vendorId == 0x054c && (it.productId == 0x0ce6 || it.productId == 0x0df2) } == true
	/** A wired DualSense was taken over, or came out of the stream: the console's audio route goes with it. */
	private val wiredPadListener: () -> Unit = { if(!isFinishing && !isDestroyed) sendAudioRoute() }
	private val multiplayerDeviceListener = object: InputManager.InputDeviceListener
	{
		override fun onInputDeviceAdded(deviceId: Int)
		{
			if(!isDualSense(deviceId)) return
			sendAudioRoute()
			// motion follows the pad that came back (it froze on the gone one)
			viewModel.input.controllerDeviceChanged(deviceId, added = true)
		}
		override fun onInputDeviceChanged(deviceId: Int) {}
		override fun onInputDeviceRemoved(deviceId: Int)
		{
			viewModel.input.controllerDeviceChanged(deviceId, added = false)
			// gone already, so it can't be asked what it was: re-send whenever none is left
			if(!dualSenseConnected()) sendAudioRoute()
			val slot = multiplayerDeviceSlots.remove(deviceId) ?: return
			multiplayerSlotNames.remove(slot)
			if(slot == 0)
			{
				viewModel.session.session?.setControllerState(ControllerState())
				Log.i("StreamActivity", "Multiplayer: controller slot 0 device removed")
			}
			else
			{
				multiplayerInputs.remove(slot)?.controllerStateChangedCallback = null
				viewModel.session.session?.setControllerConnected(slot, false)
				Log.i("StreamActivity", "Multiplayer: controller slot $slot disconnected")
			}
		}
	}

	/** Currently-applied window size / display mode. Only changes when the Quick Settings
	 *  panel's Save button is pressed — the panel's own toggle group is staged separately. */
	private var currentDisplayMode: TransformMode = TransformMode.FIT

	/** Video straight to a plain SurfaceView (TV, and HDR streams) instead of the GL / CAS path. */
	private var directVideo = false
	/** The plain SurfaceView the video goes to when [directVideo] (else binding.surfaceView) */
	private var directSurface: android.view.SurfaceView? = null
	private var captureTexture: TextureView? = null
	/** The view the video is in now, for Debug "See-through blur" (LiveBlur copies it) */
	fun blurSource(): android.view.SurfaceView = directSurface ?: binding.surfaceView

	/** The stream menu drawn in this window (StreamSidebarHost, a TV): on top of everything, the touchpad let go meanwhile
	 *  (the menu's own window took the focus, which let it go) */
	fun addMenuView(view: View)
	{
		releaseTouchpadCapture()
		// the kept menu (StreamSidebarHost) is added once and shown / hidden after that
		if(view.parent == null)
			binding.mainStreamLayout.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		boostMenuThreads(true)
	}

	/** The in-window stream menu has gone: the touchpad back to the game (a window of its own gave it back on refocus) */
	fun menuViewRemoved() { boostMenuThreads(false); if(hasWindowFocus()) requestTouchpadCapture() }

	/** (tid, priority before) of the UI threads raised while the in-window menu is open */
	private var menuBoosted: List<Pair<Int, Int>>? = null

	/**
	 * While the in-window stream menu is open (TV): this window's UI threads, main and RenderThread, go from nice -10 to
	 * -14. Trace with the menu over a stream: they spent about half of each frame runnable but waiting for a CPU, which
	 * the decoder's interrupt, the session threads (-8 / -4), the system audio mixer and the Bluetooth stack held. Still
	 * below the controller writer, haptics, pad speaker and decoder threads (-16), which keep their timing. Back to what
	 * they were when the menu goes. Main thread only (both are this process's).
	 */
	private fun boostMenuThreads(on: Boolean)
	{
		if(!on)
		{
			menuBoosted?.forEach { (tid, before) -> runCatching { android.os.Process.setThreadPriority(tid, before) } }
			menuBoosted = null
			return
		}
		if(menuBoosted != null) return
		val tids = listOfNotNull(android.os.Process.myTid(), renderThreadTid())
		menuBoosted = tids.mapNotNull { tid ->
			runCatching {
				val before = android.os.Process.getThreadPriority(tid)
				if(before > MENU_UI_PRIORITY) android.os.Process.setThreadPriority(tid, MENU_UI_PRIORITY)
				tid to before
			}.onFailure { Log.w("StreamActivity", "menu thread priority: $tid not raised", it) }.getOrNull()
		}
		Log.i("StreamActivity", "menu UI threads raised to $MENU_UI_PRIORITY: $menuBoosted")
	}

	private var renderTid = 0
	/** This process's RenderThread (found by name once) */
	private fun renderThreadTid(): Int?
	{
		if(renderTid == 0)
			renderTid = java.io.File("/proc/self/task").listFiles()?.firstOrNull { t ->
				runCatching { java.io.File(t, "comm").readText().trim() == "RenderThread" }.getOrDefault(false)
			}?.name?.toIntOrNull() ?: -1
		return renderTid.takeIf { it > 0 }
	}

	/** The views' own key / motion handling (the in-window stream menu's), past this activity's game input */
	fun dispatchKeyToViews(event: KeyEvent): Boolean = super.dispatchKeyEvent(event)
	fun dispatchMotionToViews(ev: MotionEvent): Boolean = super.dispatchGenericMotionEvent(ev)
	private var ambientGlow: AmbientGlowView? = null

	override fun onCreate(savedInstanceState: Bundle?)
	{
		startupT0 = android.os.SystemClock.uptimeMillis()
		// the party-invitation poll waits while a stream is on screen (counted out in onDestroy)
		com.metallic.chiaki.cloudpadui.data.PsnPush.streamsOpen.incrementAndGet()
		val prefs = Preferences(this)
		if (prefs.getThemeColour() != "pink") setTheme(prefs.getStreamThemeStyleRes())
		super.onCreate(savedInstanceState)
		com.metallic.chiaki.cloudpadui.data.AudioDevices.init(this)
		com.metallic.chiaki.cloudpadui.data.VoiceOnPad.init(this)
		com.metallic.chiaki.cloudpadui.data.AudioDevices.headphoneListeners.add(btHeadphonesListener)
		com.metallic.chiaki.cloudpadui.data.DebugFlags.init(this)
		com.metallic.chiaki.cloudpadui.ui.PhoneUi.init(this)
		com.metallic.chiaki.cloudpadui.ui.PhoneUi.homeFront = false

		// CloudPad Home draws its waiting scene edge-to-edge.  The same scene is
		// recreated here while the native stream connects; using AppCompat's
		// default inset content area for that second composition changes its
		// measured width/height and makes every art layer visibly resize at the
		// Activity hand-off.  Keep both windows on the identical coordinate space.
		if(intent.getBooleanExtra(EXTRA_CLOUDPAD_WAIT_OVERLAY, false))
			WindowCompat.setDecorFitsSystemWindows(window, false)

		val connectInfo = intent.getParcelableExtra<ConnectInfo>(EXTRA_CONNECT_INFO)
		if(connectInfo == null)
		{
			finish()
			return
		}
		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]
		// Cloud launch as one screen: Home opened this screen straight away with the game. The server is allocated here,
		// behind the launch scene (startPendingCloudLaunch); until then the session is held like a waking console's
		pendingCloudGame = intent.getParcelableExtra<com.metallic.chiaki.cloudplay.model.CloudGame>(EXTRA_CLOUDPAD_CLOUD_GAME)
			?.takeIf { connectInfo.cloudSessionId == com.metallic.chiaki.cloudplay.CloudConnectInfoBuilder.PENDING_SESSION_ID }
		if(pendingCloudGame != null)
			wakeGateOpen = false
		inputManager = getSystemService(INPUT_SERVICE) as InputManager
		inputManager.registerInputDeviceListener(multiplayerDeviceListener, null)
		// HDR on a phone / tablet: video goes straight to a SurfaceView (see directVideo), paced against the panel, so ask
		// for the exact stream rate (60 Hz) instead of letting a 120 Hz panel show it on alternate refreshes.
		// A cloud launch still allocating does it once the server is ready: the TV re-syncs HDMI (a short black
		// screen) when the mode changes, which must not blank the launch scene right as Play is pressed
		// a phone / tablet: not before the connecting scene is over (see sceneKeepsRate)
		sceneKeepsRate = !isTv() && intent.getBooleanExtra(EXTRA_CLOUDPAD_WAIT_OVERLAY, false) && !intent.hasExtra(EXTRA_CLOUDPAD_HANDOFF_IMAGE)
		if(pendingCloudGame == null)
			matchStreamDisplayRate(connectInfo)
		// a cloud launch still allocating: no mode change yet, but this window keeps the mode Home holds (60.000 Hz on a
		// TV). With no preference the TV fell back to its default mode behind the launch scene, then switched again
		else runCatching {
			@Suppress("DEPRECATION")
			val d = if(Build.VERSION.SDK_INT >= 30) display ?: windowManager.defaultDisplay else windowManager.defaultDisplay
			window.attributes = window.attributes.also { it.preferredDisplayModeId = d.mode.modeId }
		}

		// Console was in rest mode: don't start the session while it is still waking (it answers discovery and even
		// TCP before it accepts a session; an early request ends in a session quit). Wait until its Remote Play port
		// answers, plus a settle delay. The connection overlay shows "Waking" meanwhile.
		if(intent.getBooleanExtra(EXTRA_CLOUDPAD_CONSOLE_STANDBY, false) && connectInfo.host.isNotBlank() && viewModel.session.session == null)
		{
			wakeGateOpen = false
			cloudPadConsoleAwake.value = false
			com.metallic.chiaki.discovery.ConsoleReachabilityChecker().probeUntilReachable(connectInfo.host) { reachable ->
				// the console answers: the overlay's light bar goes from waking (blue) to on (white)
				runOnUiThread { cloudPadConsoleAwake.value = true }
				Handler(Looper.getMainLooper()).postDelayed({
					wakeGateOpen = true
					if(!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
						viewModel.session.resume()
				}, if(reachable) WAKE_SETTLE_MS else 0L)
			}
		}

		startupMark("view model + session object")
		com.metallic.chiaki.cloudpadui.data.MicPermission.onSwitch = micSwitchListener
		viewModel.input.observe(this)
		com.metallic.chiaki.dualsense.DualSenseUsb.input = viewModel.input
		com.metallic.chiaki.dualsense.DualSenseUsb.listeners += wiredPadListener
		startupMark("input observers")

		// --- DualSense wireless feedback -------------------------------
		controllerFeedbackManager = ControllerFeedbackManager(this)
		startupMark("controller feedback manager")
		// The BT HID path owns rumble when a DualSense is present; only fall
		// back to Android's vibrator API when it isn't.
		controllerFeedbackManager.allowFallbackRumble = false
		viewModel.session.rumbleCallback = {
			controllerFeedbackManager.handleRumble(it)
		}
		viewModel.session.hapticsFrameCallback = { data, nativeElapsedRealtimeNs, pad ->
			controllerFeedbackManager.handleHapticsFrame(data, nativeElapsedRealtimeNs, pad)
		}
		viewModel.session.triggerEffectsCallback = {
			controllerFeedbackManager.handleTriggerEffects(it)
		}
		viewModel.session.ledColorCallback = {
			controllerFeedbackManager.handleLightbarColor(it)
		}
		viewModel.session.playerIndexCallback = {
			controllerFeedbackManager.handlePlayerIndex(it)
		}
		viewModel.session.hapticIntensityCallback = {
			controllerFeedbackManager.handleHapticIntensity(it)
		}
		viewModel.session.triggerIntensityCallback = {
			controllerFeedbackManager.handleTriggerIntensity(it)
		}
		// Fired from the BT jack poller thread, so hop to the main thread before
		// touching the HUD or the panel.
		// Headphones in any DualSense: the stream's main mix goes to the controllers' jacks (every plugged pad plays the
		// same mix) and the tablet is muted; all jacks out: back to the tablet.
		DualSenseBtStreamFeedback.anyJackListener = { any ->
			controllerJackMirror = any
			viewModel.session.session?.setControllerAudioMirror(any)
			DualSenseStreamAudioRouter.setMainMixMirror(any)
		}
		controllerFeedbackManager.controllerJackStateCallback = { plugged ->
			// Mirror Sony's ProsperoAudioState poller: advertise the controller's
			// live speaker/headphone destination whenever the jack state changes
			// (a switched-off speaker keeps it on headphones when the jack comes out). On the main thread: Player 1's
			// pad is read from the multiplayer slots, which the main thread changes
			runOnUiThread {
				sendAudioRoute(plugged)
				dualSenseJackAudioActive = plugged
				if(!plugged)
					hideHeadphoneVolumeOverlay()
			}
		}

		binding = ActivityStreamBinding.inflate(layoutInflater)
		setContentView(binding.root)
		applyLowLatencyWindow()
		binding.surfaceView.onFirstVideoFrame = { releaseCloudPadHandoffSnapshot() }
		startupMark("layout inflated")
		installCloudPadConnectionOverlay()
		if(cloudPadWaitOverlay == null) sceneRateDone()
		installMultiplayerOverlay()
		installNoticeOverlay()
		startupMark("overlays installed")
		window.decorView.setOnSystemUiVisibilityChangeListener(this)

		// Captured touchpad input arrives through this listener rather than an
		// Activity override -- onCapturedPointerEvent is a View method.
		if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
		{
			binding.root.setOnCapturedPointerListener { _, event ->
				viewModel.input.onCapturedTouchpadEvent(event)
			}
		}

		startupMark("before trophy watcher")
		trophyUnlockPopupPresenter = TrophyUnlockPopupPresenter(
			container = binding.trophyUnlockPopup,
			iconView = binding.trophyUnlockPopupIcon,
			textView = binding.trophyUnlockPopupText,
			detailView = binding.trophyUnlockPopupDetail,
			badgeView = binding.trophyUnlockPopupBadge
		)

		val cloudGameName = connectInfo.cloudGameName
		val cloudGamePlatform = connectInfo.cloudGamePlatform
		// a cloud launch still allocating loads them once the server is ready (startPendingCloudLaunch)
		if (!cloudGameName.isNullOrBlank() && !cloudGamePlatform.isNullOrBlank() && pendingCloudGame == null)
		{
			// Unlock pop-ups on PS5 cloud streams only (PS4 cloud and Remote Play draw the console's own pop-up into the
			// video). Nothing in the stream says a trophy was earned, so it's found the way the PS5 itself finds trophies
			// earned elsewhere: a cheap "anything changed?" check every 10 s (one tiny request), the game's list read only
			// when it has. Started once the stream connects
			if(isPs5Cloud() && cloudGamePlatform.equals("ps5", ignoreCase = true))
				trophyUnlockWatcher = TrophyUnlockWatcher(TrophyRepository(viewModel.preferences), cloudGameName, cloudGamePlatform) { unlocked ->
					runOnUiThread { trophyUnlockPopupPresenter.enqueue(unlocked) }
				}
			// the menu's trophies card is loaded ahead (fetched on first open, it popped in a second late); after
			// the stream's own start-up traffic
			lifecycleScope.launch { kotlinx.coroutines.delay(3_000); streamTrophiesForMenu() }
		}

		// (the legacy Quick Settings panel was here; the stream sidebar menu replaced it, and its last live piece -
		// the Close stream choice - is showCloseStreamOptions below)
		startupMark("trophy watcher")

		streamSidebar = StreamSidebarHost(
			activity = this,
			preferences = viewModel.preferences,
			menu = { buildStreamMenu() },
			onPictureChanged = {
				val p = viewModel.preferences
				binding.surfaceView.setSharpening(p.casSharpeningEnabled, p.casSharpeningLevel)
				binding.surfaceView.setFsr(fsrActive(), p.fsrUpscalingEnabled, p.fsrSharpening)
			},
			onShownChanged = { shown ->
				setCloudSystemState(overlaid = shown, background = false)
				// switched in the menu's own Settings pages: shown or hidden as it closes
				if(!shown && com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) viewModel.setOnScreenControlsEnabled(viewModel.preferences.onScreenControlsEnabled)
			}
		)
		loadStreamMenuArt()

		// Back opens the same in-stream side panel on phones, tablets and Android TV.
		// Disconnect remains an explicit action inside that panel; TV previously bypassed
		// the panel entirely and therefore had none of the stream-only controls.
		onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				// a cloud launch: Back (the tablet's back gesture) cancels while the server is being allocated and does
				// nothing once it is starting - there is no stream for the sidebar yet
				if(pendingCloudGame != null && !everConnected)
				{
					if(cloudLaunchAllocating)
					{
						Log.i("StreamActivity", "handleOnBackPressed: cancelling the cloud launch")
						closeCloudLaunch()
					}
					return
				}
				// a Remote Play console still connecting: Back (the tablet's gesture, which never reaches the scene as a key)
				// cancels, as the scene's Cancel does. It opened the stream's side menu over the connect screen
				if(cloudPadWaitOverlay != null && !everConnected && pendingCloudGame == null)
				{
					Log.i("StreamActivity", "handleOnBackPressed: cancelling the connection")
					cloudPadCancelConnect.value = true
					return
				}
				Log.i("StreamActivity", "handleOnBackPressed: opening in-stream sidebar")
				streamSidebar.toggle()
			}
		})

		//viewModel.session.attachToTextureView(textureView)
		val videoProfile = connectInfo.videoProfile
		if(prefs.fsrEnabled && prefs.casSharpeningEnabled)
			prefs.casSharpeningEnabled = false
		binding.surfaceView.setVideoSize(videoProfile.width, videoProfile.height)
		binding.surfaceView.setSharpening(prefs.casSharpeningEnabled, prefs.casSharpeningLevel)
		binding.surfaceView.setFsr(fsrActive(), prefs.fsrUpscalingEnabled, prefs.fsrSharpening)
		if(frameGenActive(connectInfo)) binding.surfaceView.setFrameGeneration(frameGenOptions(), frameGenDisplayRate(connectInfo))
		// behind the picture, drawing only in the bars around it; phones and tablets only (a TV's screen is 16:9)
		if(!isTv())
			ambientGlow = AmbientGlowView(this).also { glow ->
				glow.videoArea = binding.aspectRatioLayout
				glow.strength = prefs.ambientGlowLevel / 100f
				binding.mainStreamLayout.addView(glow, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
				glow.glowEnabled = prefs.ambientGlow
			}
		startupMark("quick settings panel + video surface setup")
		// HDR streams go straight to a plain SurfaceView too: the GL path renders into an SDR EGL surface, which
		// squashed the decoder's BT.2020 / PQ frames into dull, washed-out SDR on the tablet
		directVideo = needsDirectVideo(connectInfo)
		if(directVideo)
		{
			val useCaptureTexture = Build.DEVICE == "twilight" && isTv() &&
				connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY &&
				videoProfile.codec == com.metallic.chiaki.lib.Codec.CODEC_H265 && videoProfile.height <= 1080
			if(useCaptureTexture)
			{
				val texture = TextureView(this)
				captureTexture = texture
				(binding.surfaceView.parent as ViewGroup).let { parent ->
					parent.addView(texture, parent.indexOfChild(binding.surfaceView),
						ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
				}
				binding.surfaceView.visibility = View.GONE
				binding.surfaceView.onPause()
				viewModel.session.attachToTextureView(texture)
				Log.i("StreamActivity", "Using TextureView for Xiaomi HEVC Remote Play")
			}
			else
			{
				// Android TV: video straight to a plain SurfaceView (a hardware overlay), like Netflix / YouTube do. The
				// Mi TV's Amlogic HEVC decoder took frames but output none into the GL SurfaceTexture the tablet path
				// renders through (CAS / FSR): audio only. The GL renderer stays the tablet path.
				attachDirectSurface(connectInfo)
			}
		}
		else
			viewModel.session.attachToCasSurfaceView(binding.surfaceView)
		viewModel.session.state.observe(this, Observer { this.stateChanged(it) })
		adjustStreamViewAspect()

		// Cloud Play's re-allocation phase of an "Apply" restart (see suppressQuitDialogForRestart)
		// has no StreamState of its own — the old session can keep reporting StreamStateConnected
		// right up until the server kills it — so the loading spinner needs its own trigger here
		// rather than relying solely on stateChanged's StreamStateConnecting case. A Failed
		// outcome gets its own dialog here too: by the time re-allocation fails, the old cloud
		// session has near-certainly already been killed server-side as a side effect of locking
		// the new one (see suppressQuitDialogForRestart's doc comment), so the ordinary Quit
		// dialog that would normally tell the user their stream ended never fires — it was
		// suppressed while this was still InProgress, and no further StreamState change follows
		// to un-suppress it. This is the user's only way back to a live stream in that case.
		viewModel.sessionRestartState.observe(this, Observer { state ->
			// a restart (a stream setting applied): the launch screen covers it, as on the first connection
			if(state is SessionRestartState.InProgress) installCloudPadConnectionOverlay(reconnecting = true)
			updateProgressBarVisibility()
			if(state is SessionRestartState.Failed && dialogContents != SessionRestartFailedDialog)
			{
				dialog?.dismiss()
				dialogContents = SessionRestartFailedDialog
				dialog = com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(this,
					message = getString(R.string.alert_message_session_restart_failed, state.message),
					primary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_reconnect)) {
						dialog = null
						dialogContents = null
						viewModel.acknowledgeSessionRestartFailure()
						viewModel.restartCloudSession()
					},
					secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_quit_session)) {
						dialog = null
						viewModel.acknowledgeSessionRestartFailure()
						finish()
					},
					onCancel = {
						dialog = null
						viewModel.acknowledgeSessionRestartFailure()
						finish()
					})
			}
		})

		viewModel.showPerformanceOverlay.observe(this, Observer { show ->
			binding.performanceOverlay.isVisible = show
		})

		viewModel.overlayData.observe(this, Observer { data ->
			if (binding.performanceOverlay.isVisible && !overlayMoveModeActive) {
				binding.performanceOverlay.updateOverlay(data, binding.surfaceView.frameGenStats)
			}
		})

		applyPerformanceOverlayCustomization()
		startPendingCloudLaunch()

		// On TV, the Quick Settings panel is simply never shown — the back-press handler's
		// isTv() branch below never calls quickSettingsPanel.toggle()/open().
		startupMark("onCreate done")
	}

	/**
	 * Cloud launch as one screen: the server is allocated behind the launch scene (its status line shows Sony's steps
	 * and the queue), the way Home's scene did it before handing over to this screen. Once it is ready the session
	 * starts as a woken console's does, and the scene's Cancel fades out. A failure stays on the scene for a moment,
	 * then the screen closes back to Home. Observed through the view model, so a recreated screen continues it.
	 */
	private fun startPendingCloudLaunch()
	{
		val game = pendingCloudGame ?: return
		viewModel.pendingCloud.observe(this, Observer { state ->
			when(state)
			{
				is PendingCloudState.Allocating -> pendingCloudStatus.value = state.status
				is PendingCloudState.Ready ->
				{
					if(pendingCloudAllocated.value) return@Observer
					pendingCloudAllocated.value = true
					pendingCloudStatus.value = "Starting stream…"
					val info = viewModel.connectInfo
					Log.i("StreamActivity", "Cloud launch: server allocated (${info.serviceType}, ${info.cloudGamePlatform}), starting the session")
					matchStreamDisplayRate(info)
					if(!info.cloudGameName.isNullOrBlank() && !info.cloudGamePlatform.isNullOrBlank())
					{
						lifecycleScope.launch { kotlinx.coroutines.delay(3_000); streamTrophiesForMenu() }
						// PS5 cloud: trophy pop-ups (the cheap check; see onCreate), started once the stream connects
						if(isPs5Cloud() && info.cloudGamePlatform.equals("ps5", ignoreCase = true) && trophyUnlockWatcher == null)
							trophyUnlockWatcher = TrophyUnlockWatcher(TrophyRepository(viewModel.preferences), info.cloudGameName, info.cloudGamePlatform) { unlocked ->
								runOnUiThread { trophyUnlockPopupPresenter.enqueue(unlocked) }
							}
					}
					wakeGateOpen = true
					if(!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
						viewModel.session.resume()
				}
				is PendingCloudState.Failed ->
				{
					Log.w("StreamActivity", "Cloud launch failed: ${state.message}")
					pendingCloudStatus.value = state.message
					pendingCloudFailed.value = true
					// closes once the scene's failure animation has played (+1.5 s to read the message), never before
					// 4.5 s, never after 12 s
					val failedAt = android.os.SystemClock.uptimeMillis()
					val close = object : Runnable
					{
						override fun run()
						{
							if(isFinishing) return
							val now = android.os.SystemClock.uptimeMillis()
							val animDone = com.metallic.chiaki.cloudpadui.ui.CloudLaneFail.doneAt
							val at = if(animDone == Long.MAX_VALUE) failedAt + 12_000L else maxOf(failedAt + 4_500L, animDone + 1_500L)
							if(now >= minOf(at, failedAt + 12_000L)) closeCloudLaunch() else binding.root.postDelayed(this, 100L)
						}
					}
					binding.root.postDelayed(close, 4_500L)
				}
				// over the waiting screen, its art still behind; any way out of the popup goes back to Home
				is PendingCloudState.Ps5Unavailable -> if(!isFinishing)
				{
					dialog?.dismiss()
					dialog = com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(this,
						message = "PS5 Streaming currently unavailable", notice = true,
						primary = com.metallic.chiaki.cloudpadui.ui.DialogAction("OK") { dialog = null; closeCloudLaunch() },
						onCancel = { dialog = null; closeCloudLaunch() })
				}
				null -> {}
			}
		})
		viewModel.allocatePendingCloud(game)
	}

	/** Back to Home from a cloud launch that never streamed (cancelled, failed): the screen fades out onto Home, as the
	 *  launch scene used to when Home owned it. Closing cancels the allocation (StreamViewModel.onCleared). */
	private fun closeCloudLaunch()
	{
		if(isFinishing) return
		// a TV: Home fades the scene out instead (finish() takes the window animation away; see there)
		if(isTv()) { finishWithSceneFade(); return }
		hideVideoSurfaceForFade()
		finish()
		@Suppress("DEPRECATION") overridePendingTransition(0, android.R.anim.fade_out)
	}

	/** A Remote Play connect cancelled on the waiting screen: the window fades out onto Home (the system's close
	 *  animation moved the window, its edge showing); a TV: no fade (finish() takes the animation away) */
	private fun closeWaitingScreen()
	{
		if(isFinishing) return
		if(isTv()) { finishWithSceneFade(); return }
		hideVideoSurfaceForFade()
		finish()
		@Suppress("DEPRECATION") overridePendingTransition(0, android.R.anim.fade_out)
	}

	/** A TV: the waiting screen's last frame is handed to Home ([com.metallic.chiaki.cloudpadui.ui.SceneFade]), which
	 *  fades it out over itself, and the window closes with no animation. No frame within 300 ms: it just closes. */
	private fun finishWithSceneFade()
	{
		var done = false
		fun leave() { if(done) return; done = true; finish() }
		try
		{
			val v = window.decorView
			val bmp = android.graphics.Bitmap.createBitmap(v.width.coerceAtLeast(1), v.height.coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
			android.view.PixelCopy.request(window, bmp, { result ->
				if(!done && result == android.view.PixelCopy.SUCCESS) com.metallic.chiaki.cloudpadui.ui.SceneFade.current = bmp
				leave()
			}, android.os.Handler(android.os.Looper.getMainLooper()))
			v.postDelayed({ leave() }, 300)
		}
		catch(e: Exception)
		{
			Log.w("StreamActivity", "scene grab failed: ${e.message}")
			leave()
		}
	}

	/** Before the window fade-out: the video SurfaceView is its own layer, 16:9 under the scene. The fade dims each layer
	 *  on its own, so on a 16:10 tablet the middle (scene + black surface + Home) went darker than the strips above and
	 *  below it (scene + Home): a hard line near the top. No video has played yet, so the surface just goes; the window
	 *  then fades as one layer. */
	private fun hideVideoSurfaceForFade()
	{
		binding.surfaceView.visibility = View.INVISIBLE
		directSurface?.visibility = View.INVISIBLE
	}

	/** On a TV the screen closes with no window animation, whichever way it closes: while a window animates, Android
	 *  ignores the display-mode request, and the Mi TV dropped to 59.94 Hz for the ~0.6 s close animation, then went
	 *  back to Home's 60.000 Hz (two re-syncs at every stream close). */
	override fun finish()
	{
		super.finish()
		if(isTv()) @Suppress("DEPRECATION") overridePendingTransition(0, 0)
	}

	/** Applies the persisted mode/opacity/position to the performance overlay — called once at
	 *  connect time, and again by QuickSettingsPanel's Configure Overlay dialog on Cancel to
	 *  discard whatever was previewed live during that session. Mode and opacity themselves are
	 *  applied live and immediately by QuickSettingsPanel as the user adjusts them; this is only
	 *  the "load from Preferences" half. */
	fun applyPerformanceOverlayCustomization()
	{
		val overlay = binding.performanceOverlay
		val mode = if(viewModel.preferences.performanceOverlayMode == "minimal")
			PerformanceOverlayView.OverlayMode.MINIMAL
		else
			PerformanceOverlayView.OverlayMode.FULL
		overlay.setMode(mode)
		overlay.setOpacityPercent(viewModel.preferences.performanceOverlayOpacityPercent)
		overlay.post {
			val streamRoot = binding.mainStreamLayout
			overlay.translationX = streamRoot.width * viewModel.preferences.performanceOverlayOffsetXPermille / 1000f
			overlay.translationY = streamRoot.height * viewModel.preferences.performanceOverlayOffsetYPermille / 1000f
		}
	}

	/** Same drag-to-reposition technique as TouchControlsFragment.startMoveMode, with two
	 *  differences. First: this doesn't persist on its own "Done" tap — the overlay isn't
	 *  touch-control chrome the user is done customising the moment they let go of it, it's one
	 *  setting inside QuickSettingsPanel's Configure Overlay dialog, which still has its own
	 *  Cancel/Save to get back to. [onDone] just hands control back to that dialog; committing the
	 *  new position to Preferences (or not) is entirely that dialog's Save/Cancel's call.
	 *
	 *  Second: the overlay is temporarily detached from [ActivityStreamBinding.mainStreamLayout]
	 *  and rehosted as the content of a borderless [PopupWindow] for the duration of the drag,
	 *  repositioned via [PopupWindow.update] rather than translationX/Y. QuickSettingsPanel's own
	 *  doc comment explains why: animating a plain View that shares a window with the video
	 *  GLSurfaceView doesn't composite reliably (confirmed there even with a forced hardware
	 *  layer) since the SurfaceView's content is composited as a separate hole-punched layer, not
	 *  in normal Z-order with sibling Views — exactly matching what was seen here (overlay content
	 *  partially disappearing while being dragged, snapping back once motion stopped). A popup is
	 *  its own window, composited above the activity's deterministically by the OS, same as why
	 *  QuickSettingsPanel itself moved into a Dialog. The overlay is reattached to mainStreamLayout
	 *  at its final position once Done is tapped — it's a static (non-animating) view the rest of
	 *  the time, which composites over the video fine. */
	fun startOverlayMoveMode(onDone: () -> Unit)
	{
		val overlay = binding.performanceOverlay
		val streamRoot = binding.mainStreamLayout

		val streamRootLoc = IntArray(2)
		streamRoot.getLocationOnScreen(streamRootLoc)
		val overlayLoc = IntArray(2)
		overlay.getLocationOnScreen(overlayLoc)
		// overlay.left/top is its natural (untranslated) layout position within streamRoot — the
		// baseline that translationX/Y (both here and everywhere else this overlay's position is
		// read/written — see applyPerformanceOverlayCustomization and Configure Overlay's Save) is
		// relative to. Captured now, before detaching, since left/top are meaningless once removed.
		val overlayLocalLeft = overlay.left
		val overlayLocalTop = overlay.top

		streamRoot.removeView(overlay)
		overlay.translationX = 0f
		overlay.translationY = 0f
		overlayMoveModeActive = true

		val popup = PopupWindow(overlay, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
			isClippingEnabled = false
			isTouchable = true
			isFocusable = false
			isOutsideTouchable = false
			elevation = 0f
		}
		var popupX = overlayLoc[0]
		var popupY = overlayLoc[1]
		popup.showAtLocation(streamRoot, Gravity.NO_GRAVITY, popupX, popupY)

		var downRawX = 0f
		var downRawY = 0f
		var startPopupX = popupX
		var startPopupY = popupY

		overlay.setOnTouchListener { _, event ->
			when(event.actionMasked)
			{
				MotionEvent.ACTION_DOWN ->
				{
					downRawX = event.rawX
					downRawY = event.rawY
					startPopupX = popupX
					startPopupY = popupY
					true
				}
				MotionEvent.ACTION_MOVE ->
				{
					popupX = startPopupX + (event.rawX - downRawX).toInt()
					popupY = startPopupY + (event.rawY - downRawY).toInt()
					popup.update(popupX, popupY, -1, -1)
					true
				}
				else -> true
			}
		}

		val accent = TypedValue().let {
			theme.resolveAttribute(R.attr.pyluxAccent, it, true)
			it.data
		}
		val doneButton = MaterialButton(this).apply {
			text = getString(R.string.overlay_move_done)
			setTextColor(android.graphics.Color.WHITE)
			backgroundTintList = ColorStateList.valueOf(accent)
			// Move mode starts from a touch tap ("Move Overlay"), so Android is still in touch
			// mode and a HAT-axis D-pad never leaves it — isFocusableInTouchMode is required or
			// requestFocus() below silently fails (same requirement noted for the touch-controls
			// customization popup's own destinations).
			isFocusable = true
			isFocusableInTouchMode = true
			applyFocusHighlight(accent, useForeground = true)
		}
		streamRoot.addView(doneButton, FrameLayout.LayoutParams(
			ViewGroup.LayoutParams.WRAP_CONTENT,
			ViewGroup.LayoutParams.WRAP_CONTENT,
			Gravity.CENTER
		))
		overlayMoveDoneButton = doneButton
		// dispatchKeyEvent/onGenericMotionEvent route controller input straight to StreamInput
		// while overlayMoveModeActive is false, so without an explicit focus grant here a D-pad
		// press would never reach Done at all — see the overlayMoveModeActive check added to both.
		doneButton.post { doneButton.requestFocus() }
		doneButton.setOnClickListener {
			overlay.setOnTouchListener(null)
			popup.dismiss()
			// NOT reusing overlay.layoutParams here — PopupWindow's internal decor view mutates
			// it in place while hosting the content view (observed on-device: it comes back
			// stretched to match_parent width instead of the original wrap_content), so it's
			// rebuilt fresh matching activity_stream.xml's declared params for this view exactly.
			streamRoot.addView(overlay, FrameLayout.LayoutParams(
				ViewGroup.LayoutParams.WRAP_CONTENT,
				ViewGroup.LayoutParams.WRAP_CONTENT
			).apply {
				gravity = Gravity.TOP or Gravity.START
				val margin = (8 * resources.displayMetrics.density).toInt()
				setMargins(margin, margin, margin, margin)
			})
			overlay.translationX = (popupX - streamRootLoc[0] - overlayLocalLeft).toFloat()
			overlay.translationY = (popupY - streamRootLoc[1] - overlayLocalTop).toFloat()
			overlayMoveModeActive = false
			overlayMoveDoneButton = null
			streamRoot.removeView(doneButton)
			onDone()
		}
	}

	private val controlsDisposable = CompositeDisposable()

	/**
	 * The on-screen touch controls and touchpad-only overlay, added once the stream screen has drawn (they used to be
	 * <fragment> tags inflated with the layout: ~0.5 s of UI thread that froze the launch scene). On recreation the
	 * FragmentManager restores them itself, so they're only added when missing. Wiring happens in onAttachFragment.
	 */
	private fun addTouchControlFragments()
	{
		if(isFinishing || isDestroyed || supportFragmentManager.isStateSaved)
			return
		val fm = supportFragmentManager
		val tx = fm.beginTransaction()
		if(fm.findFragmentById(com.pylux.stream.R.id.controlsFragment) == null)
			tx.add(com.pylux.stream.R.id.controlsFragment,
				if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) com.metallic.chiaki.touchcontrols.PhoneTouchControlsFragment() else DefaultTouchControlsFragment())
		if(fm.findFragmentById(com.pylux.stream.R.id.touchpadOnlyFragment) == null)
			tx.add(com.pylux.stream.R.id.touchpadOnlyFragment, TouchpadOnlyFragment())
		if(!tx.isEmpty)
			tx.commitNow()
		startupMark("touch controls added")
	}

	override fun onAttachFragment(fragment: Fragment)
	{
		super.onAttachFragment(fragment)
		if(fragment is TouchControlsFragment)
		{
			if(fragment is DefaultTouchControlsFragment) defaultTouchControlsFragment = fragment
			if(fragment is com.metallic.chiaki.touchcontrols.PhoneTouchControlsFragment)
			{
				phoneControls = fragment
				fragment.onPs = ::onScreenPsButton
			}
			if (isTv()) {
				// Force controls hidden on TV by giving the fragment a LiveData that always emits false
				fragment.onScreenControlsEnabled = androidx.lifecycle.MutableLiveData(false)
				return
			}
			fragment.controllerState
				.subscribe { viewModel.input.touchControllerState = it }
				.addTo(controlsDisposable)
			fragment.onScreenControlsEnabled = viewModel.onScreenControlsEnabled
			if(fragment is TouchpadOnlyFragment)
				fragment.touchpadOnlyEnabled = viewModel.touchpadOnlyEnabled
		}
	}

	override fun onResume() {
		super.onResume()
		activityStopped = false
		com.metallic.chiaki.cloudpadui.ui.PhoneUi.homeFront = false
		if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) heldListener.enable()
		acquireLowLatencyWifi()
		// controllers connecting / low battery during the stream (the jack comes from the stream's own poller)
		com.metallic.chiaki.cloudpadui.data.ControllerEventWatcher.start(this, jackFromStatusMonitor = false)
		Log.i("StreamActivity", "onResume: pip=$isInPictureInPictureMode session=${viewModel.session.session != null}")
		hideSystemUI()

		// Paired with viewModel.session.resume() — the GL render thread should be alive
		// exactly when the decoder is (see CasVideoSurfaceView's own doc comment).
		if(!directVideo)
			binding.surfaceView.onResume()
		if(wakeGateOpen)
			viewModel.session.resume()
		exitBackgroundStreamingIfNeeded()
		controllerFeedbackManager.onResume()
		startupMark("onResume done")
		if(!startupFirstFrameLogged)
		{
			startupFirstFrameLogged = true
			android.view.Choreographer.getInstance().postFrameCallback {
				startupMark("first frame")
				// never while the launch scene animates: then they're added once it has revealed the stream
				if(cloudPadWaitOverlay == null)
					binding.root.post { addTouchControlFragments() }
			}
		}
	}

	override fun onPause()
	{
		super.onPause()
		if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) heldListener.disable()
		releaseLowLatencyWifi()
		com.metallic.chiaki.cloudpadui.data.ControllerEventWatcher.stop(this)
		Log.i("StreamActivity", "onPause: pip=$isInPictureInPictureMode finishing=$isFinishing")
		// played until now: written before Home comes back (its reload runs before this screen's teardown records the
		// session), so the card says "just now", not how long ago the stream started
		if(connectedAtElapsedRealtime != 0L)
			viewModel.connectInfo.cloudGameProductId?.let { viewModel.preferences.markPlayed(it, System.currentTimeMillis()) }
		if (!isInPictureInPictureMode)
		{
			viewModel.session.skipNativeSurfaceCleanup = false
			binding.surfaceView.onPause()
			// Upstream's background-streaming branch is kept: only actually pause
			// the session when finishing, otherwise hand off to background
			// streaming. The DualSense side pauses either way -- its BT/haptics
			// threads should stop when the activity leaves the foreground
			// regardless of which branch the session takes.
			if (isFinishing)
				viewModel.session.pause()
			else
				enterBackgroundStreaming()
			controllerFeedbackManager.onPause()
		}
	}

	override fun onStop()
	{
		super.onStop()
		activityStopped = true
		Log.i("StreamActivity", "onStop: pip=$isInPictureInPictureMode finishing=$isFinishing")
		if (!isInPictureInPictureMode)
		{
			viewModel.session.skipNativeSurfaceCleanup = false
			binding.surfaceView.onPause()
			if (isFinishing)
				viewModel.session.pause()
			else
				enterBackgroundStreaming()
		}
	}

	/** Called from onPause/onStop when the activity is merely being backgrounded (home button,
	 *  app switch) rather than actually finishing — keeps the stream alive instead of tearing it
	 *  down (see [com.metallic.chiaki.session.StreamSession.enterBackground]) and starts a
	 *  foreground service so Android doesn't reclaim the process while nothing is visible. Safe
	 *  to call repeatedly (from both onPause and onStop) — both StreamSession.enterBackground and
	 *  the service start are no-ops once already active. */
	private fun enterBackgroundStreaming()
	{
		if (viewModel.session.session == null)
			return
		setCloudSystemState(overlaid = false, background = true)

		// Deliberately never prompts for POST_NOTIFICATIONS here — a runtime permission dialog
		// can't actually show while the activity is pausing/stopping anyway, so Android just
		// defers it and pops it up right as the user returns, interrupting the "resume my game"
		// moment this feature exists for. The stream keeps running in the background either way;
		// without that permission the ongoing notification just silently doesn't appear (unless
		// the user separately grants it via system settings).
		viewModel.session.enterBackground()
		StreamBackgroundService.start(this) {
			// Disconnect tapped from the notification.
			viewModel.session.shutdown()
			if (!isFinishing && !isDestroyed)
				finish()
		}
	}

	/** Called from onResume — undoes [enterBackgroundStreaming] if it was active. No-op
	 *  otherwise (e.g. first launch, or returning from PiP rather than a real background). */
	private fun exitBackgroundStreamingIfNeeded()
	{
		if (viewModel.session.isBackgrounded)
			viewModel.session.exitBackground()
		StreamBackgroundService.stop(this)
		setCloudSystemState(overlaid = ::streamSidebar.isInitialized && streamSidebar.isShowing, background = false)
	}

	override fun onDestroy()
	{
		super.onDestroy()
		com.metallic.chiaki.cloudpadui.data.PsnPush.streamsOpen.updateAndGet { (it - 1).coerceAtLeast(0) }
		if(com.metallic.chiaki.cloudpadui.data.MicPermission.onSwitch === micSwitchListener)
			com.metallic.chiaki.cloudpadui.data.MicPermission.onSwitch = null
		com.metallic.chiaki.cloudpadui.data.AudioDevices.headphoneListeners.remove(btHeadphonesListener)
		cloudIdleTimeout.stop()
		releaseLowLatencyWifi()
		if(Build.VERSION.SDK_INT >= 33) setGameState(android.app.GameState.MODE_NONE)
		Log.i("StreamActivity", "onDestroy: finishing=$isFinishing")
		// one still open here would leak its window (WindowLeaked in the logs)
		dialog?.dismiss()
		dialog = null
		flushStreamTimeSegment()
		controlsDisposable.dispose()
		uiVisibilityHandler.removeCallbacksAndMessages(null)
		reconnectRetryHandler.removeCallbacksAndMessages(null)
		cloudAudio3dHandler.removeCallbacksAndMessages(null)
		audioRouteRetryHandler.removeCallbacksAndMessages(null)
		sidebarPlayerTwoHandler.removeCallbacksAndMessages(null)
		audioRouteRetryGeneration++
		if(this::inputManager.isInitialized)
			inputManager.unregisterInputDeviceListener(multiplayerDeviceListener)
		multiplayerInputs.forEach { (slot, input) ->
			input.controllerStateChangedCallback = null
			viewModel.session.session?.setControllerConnected(slot, false)
		}
		multiplayerInputs.clear()
		multiplayerDeviceSlots.clear()
		multiplayerSlotNames.clear()
		// Drop callbacks before releasing, so a frame already queued on the
		// haptics thread can't call back into a torn-down manager.
		viewModel.session.hapticsFrameCallback = null
		viewModel.session.rumbleCallback = null
		viewModel.session.triggerEffectsCallback = null
		viewModel.session.ledColorCallback = null
		viewModel.session.playerIndexCallback = null
		viewModel.session.hapticIntensityCallback = null
		viewModel.session.triggerIntensityCallback = null
		if(com.metallic.chiaki.dualsense.DualSenseUsb.input === viewModel.input) com.metallic.chiaki.dualsense.DualSenseUsb.input = null
		com.metallic.chiaki.dualsense.DualSenseUsb.listeners -= wiredPadListener
		DualSenseBtStreamFeedback.anyJackListener = null
		if(DualSenseBtStreamFeedback.micMuteListener === padMuteListener) DualSenseBtStreamFeedback.micMuteListener = null
		if(DualSenseBtStreamFeedback.jackNoticeListener === padJackListener) DualSenseBtStreamFeedback.jackNoticeListener = null
		DualSenseStreamAudioRouter.setMainMixMirror(false)
		// the stream's jack readings: Home reads the controllers' own status again
		com.metallic.chiaki.cloudpadui.data.ControllerJacks.clear()
		controllerFeedbackManager.release()
	}

	override fun onConfigurationChanged(newConfig: Configuration)
	{
		super.onConfigurationChanged(newConfig)
		Log.i("StreamActivity", "onConfigurationChanged: pip=$isInPictureInPictureMode")
	}

	// --- Picture-in-Picture support ---

	override fun onUserLeaveHint()
	{
		super.onUserLeaveHint()
		Log.i("StreamActivity", "onUserLeaveHint")
		enterPipModeIfEnabled()
	}

	private fun enterPipModeIfEnabled()
	{
		if (isTv()) return

		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
		{
			Log.i("StreamActivity", "PiP: not supported (API ${Build.VERSION.SDK_INT})")
			return
		}

		if (!Preferences(this).pipEnabled)
		{
			Log.i("StreamActivity", "PiP: disabled in preferences")
			return
		}

		try {
			viewModel.session.skipNativeSurfaceCleanup = true
			val result = enterPictureInPictureMode(
				PictureInPictureParams.Builder()
					.setAspectRatio(Rational(16, 9))
					.build()
			)
			Log.i("StreamActivity", "PiP: enterPictureInPictureMode returned $result")
			if (!result) {
				viewModel.session.skipNativeSurfaceCleanup = false
			}
		} catch (e: Exception) {
			Log.w("StreamActivity", "PiP: failed to enter - ${e.message}")
			viewModel.session.skipNativeSurfaceCleanup = false
		}
	}

	@Suppress("DEPRECATION")
	override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean)
	{
		super.onPictureInPictureModeChanged(isInPictureInPictureMode)
		Log.i("StreamActivity", "onPipChanged(1-param): pip=$isInPictureInPictureMode finishing=$isFinishing")
		handlePipChanged(isInPictureInPictureMode)
	}

	override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration)
	{
		super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
		Log.i("StreamActivity", "onPipChanged(2-param): pip=$isInPictureInPictureMode finishing=$isFinishing")
	}

	private fun handlePipChanged(isInPictureInPictureMode: Boolean)
	{
		if (isInPictureInPictureMode)
		{
			savedOnScreenControlsEnabled = viewModel.onScreenControlsEnabled.value ?: false
			savedTouchpadOnlyEnabled = viewModel.touchpadOnlyEnabled.value ?: false

			streamSidebar.dismissNow()
			com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.hide()
			// a phone's controls are only hidden: turned off here they stayed off if the small window was closed
			phoneControls?.suspended = true
			if(phoneControls == null) viewModel.setOnScreenControlsEnabled(false)
			viewModel.setTouchpadOnlyEnabled(false)
			binding.progressBar.isGone = true
		}
		else
		{
			viewModel.session.skipNativeSurfaceCleanup = false
			phoneControls?.suspended = false

			if (activityStopped)
			{
				Log.i("StreamActivity", "handlePipChanged: PiP dismissed while stopped, shutting down session")
				binding.surfaceView.onPause()
				viewModel.session.pause()
			}
			else if (!isFinishing)
			{
				viewModel.setOnScreenControlsEnabled(savedOnScreenControlsEnabled)
				viewModel.setTouchpadOnlyEnabled(savedTouchpadOnlyEnabled)
				hideSystemUI()
			}
		}
	}

	// --- end PiP ---

	private fun reconnect()
	{
		// the launch screen covers the reconnect again (the old ProgressBar spinner showed once the first one was gone)
		installCloudPadConnectionOverlay(reconnecting = true)
		viewModel.session.shutdown()
		viewModel.session.resume()
	}

	private val hideSystemUIRunnable = Runnable { hideSystemUI() }

	/**
	 * Ask for BLUETOOTH_CONNECT if a DualSense-class controller is attached and
	 * we don't already hold it. Below API 31 the permission is install-time, so
	 * there is nothing to do.
	 */
	private fun ensureBluetoothConnectPermission()
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
			return
		if(bluetoothPermissionRequested)
			return
		if(ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
			return
		// Don't prompt people who aren't using a DualSense at all.
		val hasDualSense = InputDevice.getDeviceIds()
			.map { InputDevice.getDevice(it) }
			.filterNotNull()
			.any { it.vendorId == 0x054c || it.name.contains("DualSense", ignoreCase = true) }
		if(!hasDualSense)
			return
		bluetoothPermissionRequested = true
		Log.i("StreamActivity", "Requesting BLUETOOTH_CONNECT for DualSense feedback")
		bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
	}

	// --- DualSense headphone volume -------------------------------------------

	private fun adjustDualSenseHeadphoneVolume(raise: Boolean)
	{
		val current = viewModel.preferences.controllerHeadphoneVolumePercent
		val next = (current + if(raise) HEADPHONE_VOLUME_STEP else -HEADPHONE_VOLUME_STEP).coerceIn(0, 100)
		if(next == current)
		{
			// Already at an end stop: still re-show the HUD so the key press
			// doesn't feel dead.
			com.metallic.chiaki.cloudpadui.ui.VolumeHud.show(current)
			return
		}
		setDualSenseHeadphoneVolume(next)
		com.metallic.chiaki.cloudpadui.ui.VolumeHud.show(next)
	}

	/** Single place that writes headphone volume, so the pref, the live BT report
	 *  builder and the Quick Settings slider can never disagree. */
	fun setDualSenseHeadphoneVolume(volumePercent: Int)
	{
		val next = volumePercent.coerceIn(0, 100)
		viewModel.preferences.controllerHeadphoneVolumePercent = next
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.updateHeadphoneVolume(next)
	}

	/** One controller's volumes from its card in the side menu ([address] = its Bluetooth address). */
	fun setPadSpeakerVolume(address: String?, volumePercent: Int)
	{
		val next = volumePercent.coerceIn(0, 100)
		val wasOn = viewModel.preferences.padSpeakerEnabled(address)
		viewModel.preferences.setPadSpeakerVolume(address, next)
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.updateSpeakerVolume(address, next)
		// 0 is "speaker off": crossing it changes the route the console is told (headphones for Player 1's pad)
		if(wasOn != (next > 0)) sendAudioRoute()
	}

	/** Player 1's DualSense (its Bluetooth address): the pad in controller slot 0, else the first connected one. */
	private fun playerOneAddress(): String?
	{
		com.metallic.chiaki.dualsense.DualSenseUsb.address?.let { return it }
		val slotZero = multiplayerDeviceSlots.entries.firstOrNull { it.value == 0 }?.key?.let { InputDevice.getDevice(it) }
		return slotZero?.let { DualSenseAddresses.of(this, it) } ?: DualSenseAddresses.connected(this).firstOrNull()
	}

	/** The route the console is told: headphones while a jack is plugged, while Bluetooth headphones are connected (the
	 *  game's audio goes to them, nothing to the pad's speaker), or while Player 1's speaker is switched off (its audio is
	 *  plain stereo, so "headphones" is the honest state); otherwise the speaker. One route per session. */
	private fun audioRouteHeadphones(jackPlugged: Boolean = dualSenseJackAudioActive): Boolean =
		jackPlugged || com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones ||
			!viewModel.preferences.padSpeakerEnabled(playerOneAddress()) || !dualSenseConnected()

	/** Bluetooth headphones connecting or disconnecting mid-stream: the console gets the new route at once. */
	private val btHeadphonesListener: (Boolean) -> Unit = { on ->
		Log.i("StreamActivity", "Bluetooth headphones ${if(on) "connected" else "disconnected"}: re-sending the audio route")
		sendAudioRoute()
	}

	/**
	 * What the console is told at stream start: FULL (the capability snapshot that arms the game's pad-speaker mix)
	 * whatever the route, as Sony's client publishes it before its first route; PORTSTATES now, then again every 1 s for
	 * 10 s and every 5 s until 90 s, FULL with it every 5 s while the route is the speaker. A route change mid-stream
	 * only re-sends PORTSTATES ([sendAudioRoute]).
	 */
	private fun startAudioRouteSequence(session: com.metallic.chiaki.lib.Session, initial: Boolean = true)
	{
		audioRouteRetryHandler.removeCallbacksAndMessages(null)
		val routeGeneration = ++audioRouteRetryGeneration
		val headphonesRoute = audioRouteHeadphones()
		DualSenseStreamAudioRouter.setPlayerOneBtHeadphones(com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones)
		val fullBits = com.metallic.chiaki.cloudpadui.data.DebugFlags.audioFullBits
		if(fullBits != null && (initial || !headphonesRoute))
		{
			val capabilityResult = session.sendAudioCapabilityState(fullBits)
			Log.i("StreamActivity", "${if(initial) "Initial" else "Route change"} controller audio capability sent: result=$capabilityResult")
		}
		val immediateResult = session.sendAudioOutputState(headphonesRoute)
		Log.i("StreamActivity", "${if(initial) "Initial" else "Route change"} controller audio route sent: headphones=$headphonesRoute (jack=$dualSenseJackAudioActive btHeadphones=${com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones}) result=$immediateResult")
		var retriesSent = 0
		val routeRetry = object : Runnable {
			override fun run()
			{
				if(isFinishing || isDestroyed ||
					audioRouteRetryGeneration != routeGeneration ||
					viewModel.session.state.value != StreamStateConnected ||
					viewModel.session.session !== session)
					return

				retriesSent++
				val retryHeadphones = audioRouteHeadphones()
				// FULL arms the pad-speaker mix (titles that start their controller audio late need it again). Repeating
				// it while headphones are the route re-armed the pad speaker every 5 s, ahead of the headphones state. So
				// only for the speaker route: the 5th and 10th of the first ten 1 s polls, then every 5 s poll
				val fiveSecondMark = retriesSent > PADSPK_ROUTE_FAST_POLLS || retriesSent % PADSPK_CAPABILITY_RETRY_EVERY == 0
				if(fullBits != null && !retryHeadphones && fiveSecondMark)
				{
					val capabilityRetry = session.sendAudioCapabilityState(fullBits)
					Log.i("StreamActivity", "Controller audio capability refresh: poll=$retriesSent result=$capabilityRetry")
				}
				val retryResult = session.sendAudioOutputState(retryHeadphones)
				Log.i("StreamActivity", "Controller audio route poll $retriesSent/$PADSPK_ROUTE_RETRY_COUNT: headphones=$retryHeadphones (jack=$dualSenseJackAudioActive btHeadphones=${com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones}) result=$retryResult")
				if(retriesSent < PADSPK_ROUTE_RETRY_COUNT)
					audioRouteRetryHandler.postDelayed(this,
						if(retriesSent < PADSPK_ROUTE_FAST_POLLS) PADSPK_ROUTE_RETRY_INTERVAL_MS else PADSPK_ROUTE_SLOW_INTERVAL_MS)
			}
		}
		audioRouteRetryHandler.postDelayed(routeRetry, PADSPK_ROUTE_RETRY_INTERVAL_MS)
	}

	/** No DualSense: no pad speaker to play to. The headphones route then (as with the speaker switched off), so the
	 *  console doesn't send pad-speaker audio into nothing; one connecting switches it back, like a jack unplugged. */
	private fun dualSenseConnected(): Boolean = com.metallic.chiaki.dualsense.DualSenseUsb.holds || InputDevice.getDeviceIds().any { id ->
		InputDevice.getDevice(id)?.let { d -> d.vendorId == 0x054c && (d.productId == 0x0ce6 || d.productId == 0x0df2) } == true
	}

	private fun sendAudioRoute(jackPlugged: Boolean = dualSenseJackAudioActive)
	{
		DualSenseStreamAudioRouter.setPlayerOneBtHeadphones(com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones)
		val headphones = audioRouteHeadphones(jackPlugged)
		val result = viewModel.session.session?.sendAudioOutputState(headphones) ?: return
		Log.i("StreamActivity", "Controller audio route: ${if(headphones) "headphones" else "speaker"} (jack=$jackPlugged btHeadphones=${com.metallic.chiaki.cloudpadui.data.AudioDevices.btHeadphones} dualSense=${dualSenseConnected()}) result=$result")
	}

	fun setPadHeadphoneVolume(address: String?, volumePercent: Int)
	{
		val next = volumePercent.coerceIn(0, 100)
		viewModel.preferences.setPadHeadphoneVolume(address, next)
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.updateHeadphoneVolume(address, next)
	}

	/** Updates the built-in speaker volume immediately for live pad-speaker audio. */
	fun setDualSenseSpeakerVolume(volumePercent: Int)
	{
		val next = volumePercent.coerceIn(0, 100)
		val wasOn = viewModel.preferences.padSpeakerEnabled(playerOneAddress())
		viewModel.preferences.controllerSpeakerVolumePercent = next
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.updateSpeakerVolume(next)
		// a pad without a volume of its own uses this one: 0 is "speaker off" for it too
		if(wasOn != viewModel.preferences.padSpeakerEnabled(playerOneAddress())) sendAudioRoute()
	}

	/** Short audible preview through the controller so a new volume can be judged. */
	fun playDualSenseVolumePreview(volumePercent: Int)
	{
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.playVolumePreview(volumePercent)
	}

	private fun showHeadphoneVolumeOverlay(volumePercent: Int)
	{
		val clamped = volumePercent.coerceIn(0, 100)
		updatingHeadphoneVolumeSeekBar = true
		binding.headphoneVolumeSeekBar.progress = clamped
		updatingHeadphoneVolumeSeekBar = false
		binding.headphoneVolumeTextView.text = getString(R.string.quick_settings_headphone_volume_short, clamped)
		binding.headphoneVolumeOverlay.isVisible = true
		binding.headphoneVolumeOverlay.animate()
			.alpha(1.0f)
			.setListener(null)
		uiVisibilityHandler.removeCallbacks(hideHeadphoneVolumeRunnable)
		uiVisibilityHandler.postDelayed(hideHeadphoneVolumeRunnable, HIDE_HEADPHONE_VOLUME_TIMEOUT_MS)
	}

	private fun hideHeadphoneVolumeOverlay()
	{
		uiVisibilityHandler.removeCallbacks(hideHeadphoneVolumeRunnable)
		binding.headphoneVolumeOverlay.animate()
			.alpha(0.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.headphoneVolumeOverlay.isGone = true
				}
			})
	}

	override fun onSystemUiVisibilityChange(visibility: Int)
	{
		// If the system bars become visible (e.g. an edge swipe in immersive mode),
		// re-hide them again after a short delay.
		if(visibility and View.SYSTEM_UI_FLAG_FULLSCREEN == 0)
		{
			uiVisibilityHandler.removeCallbacks(hideSystemUIRunnable)
			uiVisibilityHandler.postDelayed(hideSystemUIRunnable, HIDE_UI_TIMEOUT_MS)
		}
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		// Pointer capture must be re-acquired on every focus gain; Android drops
		// it whenever the window loses focus (Quick Settings, notifications, PiP).
		if(hasFocus)
		{
			hideSystemUI()
			requestTouchpadCapture()
		}
		else
			releaseTouchpadCapture()
	}

	private fun hideSystemUI()
	{
		window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE
				or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
				or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
				or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
				or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
				or View.SYSTEM_UI_FLAG_FULLSCREEN)
	}

	private var dialogContents: DialogContents? = null
	private var dialog: android.app.Dialog? = null
		set(value)
		{
			field = value
			if(value == null)
				dialogContents = null
		}

	private fun flushStreamTimeSegment()
	{
		trophyUnlockWatcher?.stop()
		trophyUnlockPopupPresenter.cancel()

		if (connectedAtElapsedRealtime == 0L) return
		val delta = SystemClock.elapsedRealtime() - connectedAtElapsedRealtime
		if (delta > 0L)
		{
			viewModel.preferences.addTotalStreamTimeMs(delta)
			viewModel.connectInfo.cloudGameProductId?.let { productId ->
				viewModel.preferences.recordPlaySession(productId, delta, connectedAtWallClockMs)
			}
			// the widget counts this session (one more, this long) until PSN reports it
			viewModel.connectInfo.cloudGameName?.takeIf { it.isNotBlank() }?.let {
				com.metallic.chiaki.cloudpadui.data.PlayBaseline.sessionEnded(applicationContext, it, delta)
			}
		}
		connectedAtElapsedRealtime = 0L
		connectedAtWallClockMs = 0L
	}

	/** True while an "Apply" restart (see QuickSettingsPanel) is between tearing down the old
	 *  session and handing a new ConnectInfo to StreamSession — covers two different but equally
	 *  self-inflicted causes of a stray Quit/CreateError on the *old* session that the user
	 *  should never see a dialog for:
	 *   - Cloud Play: StreamViewModel.restartCloudSession's Gaikai re-allocation goes through an
	 *     account-level session lock that forces the *old* cloud session closed server-side as a
	 *     side effect (confirmed on-device: arrives as a Quit with reason "Remote has
	 *     disconnected .../Shutdown requested by server", then a string of "Unknown Error" quits
	 *     from stray reconnect attempts against the now-dead old session) — well before the new
	 *     session is actually ready.
	 *   - Remote Play: StreamSession.restartWithNewConnectInfo's own shutdown() of the old
	 *     session synchronously fires a QuitEvent(reason=Stopped) on it (confirmed on-device).
	 *  Without this check, stateChanged's ordinary Quit/CreateError handling below would show the
	 *  ordinary ended-session dialog — or, for a non-error reason like Stopped, silently call
	 *  finish() and tear down the whole Activity — for what is, from the user's perspective, just
	 *  a moment of the restart they already asked for. The real outcome (success or failure)
	 *  still shows normally once the restart hands off to the new session and this goes back to
	 *  false. */
	private val suppressQuitDialogForRestart: Boolean get() =
		viewModel.sessionRestartState.value is SessionRestartState.InProgress

	/** Controller connected / headphones / low battery cards over the stream. Display only: never focusable, so the
	 *  controller stays with the game. */
	private fun installNoticeOverlay()
	{
		com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.hide()   // left up by a stream that ended with it on screen
		val overlay = ComposeView(this).apply {
			isFocusable = false
			isFocusableInTouchMode = false
			setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
			setContent {
				CloudPadTheme { com.metallic.chiaki.cloudpadui.ui.DesignScale(selectorTouch = false, watchesTouch = false) {
					androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
						com.metallic.chiaki.cloudpadui.ui.NoticeHost(androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopEnd))
						com.metallic.chiaki.cloudpadui.ui.StreamMenuTipCard(
							androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.BottomCenter)) { closeMenuTip() }
					}
				} }
			}
		}
		binding.mainStreamLayout.addView(overlay, FrameLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.MATCH_PARENT
		))
		// Debug "Controller: mute button": it switches the mic we send to the console (Remote Play only)
		padMuteListener = if(viewModel.connectInfo.sessionType != com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY) null
		else { muted, pressed ->
			runOnUiThread {
				if(!isDestroyed && viewModel.session.padMicMuted != muted)
				{
					viewModel.session.setPadMicMuted(muted)
					if(muted)
					{
						// the session is muted already; the side menu's switch slides off with it
						viewModel.session.setMicrophoneEnabled(false)
						com.metallic.chiaki.cloudpadui.data.MicPermission.followButton(viewModel.preferences, false)
						// (while connecting it's how the controller already was, and nobody can hear you yet: no notice over that screen)
						if(!connectScreenUp) com.metallic.chiaki.cloudpadui.data.Notices.info("Microphone muted",
							"Press the mute button to unmute", R.drawable.ic_microphone_off)
					}
					// (back from a drop, unmuted by itself: the microphone stays off until it's pressed or switched on)
					else if(pressed) unmuteFromPad()
				}
			}
		}
		DualSenseBtStreamFeedback.micMuteListener = padMuteListener
		// the first jack reading of each pad at stream start is its current state, not a change: record it silently
		val jackKnown = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
		padJackListener = listener@{ slot, plugged ->
			val before = jackKnown.put(slot, plugged)
			if(before == null || before == plugged) return@listener
			// the headphones icon, not the controller ring: the card is about the jack (the player is in the text)
			com.metallic.chiaki.cloudpadui.data.Notices.info(
				if(plugged) "Headphones connected" else "Headphones disconnected",
				"Player ${slot + 1} · ${if(plugged) "game audio goes to the controller" else "back to the TV"}",
				R.drawable.ic_ctl_headphones
			)
		}
		DualSenseBtStreamFeedback.jackNoticeListener = padJackListener
	}

	/** This screen's own, cleared as it goes (unless the next stream's are in already): they kept it in memory. */
	private var padMuteListener: ((Boolean, Boolean) -> Unit)? = null
	private var padJackListener: ((Int, Boolean) -> Unit)? = null

	/** This stream has shown the tip: a reconnect doesn't bring it up again. */
	private var menuTipOffered = false

	/** The first streams of each kind (StreamMenuTip.TIMES): how the stream menu opens, once the game is on screen. */
	private fun offerMenuTip()
	{
		val type = viewModel.connectInfo.sessionType
		if(menuTipOffered ||
			viewModel.preferences.streamMenuTipShown(type.name) >= com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.TIMES) return
		binding.root.postDelayed({
			if(menuTipOffered || isFinishing || isDestroyed || isInPictureInPictureMode || streamSidebar.isShowing ||
				viewModel.session.state.value != StreamStateConnected) return@postDelayed
			val pad = com.metallic.chiaki.dualsense.DualSenseUsb.holds || InputDevice.getDeviceIds().any { com.metallic.chiaki.cloudpadui.data.Gamepads.isController(InputDevice.getDevice(it)) }
			// "PS button while streaming" is for Remote Play; on cloud the PS button always opens the menu
			val remotePlay = type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY
			menuTipOffered = true
			viewModel.preferences.countStreamMenuTip(type.name)
			com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.show(when {
				pad && remotePlay && viewModel.preferences.psButtonConsoleMode -> com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.How.PS_TWICE
				pad -> com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.How.PS
				com.metallic.chiaki.cloudpadui.data.Device.isTv(this) -> com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.How.REMOTE
				com.metallic.chiaki.cloudpadui.ui.PhoneUi.active && viewModel.preferences.onScreenControlsEnabled && !(remotePlay && viewModel.preferences.psButtonConsoleMode) ->
					com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.How.ON_SCREEN
				else -> com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.How.TOUCH
			}, hint = if(pad && remotePlay) "Change it in Settings, Controls, PS button while streaming" else null)
		}, 1500)
	}

	/** Closed, or the menu opened while it was up. */
	fun closeMenuTip()
	{
		if(!com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.shown) return
		com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.hide()
	}

	/** the press that closed the tip (key, controller), kept from the game until it's let go */
	private var menuTipKey = KeyEvent.KEYCODE_UNKNOWN
	private var menuTipDevice = -1

	/** ✕ (the remote's OK) closes the tip instead of going to the game; every other button still plays. */
	private fun menuTipTakes(event: KeyEvent): Boolean
	{
		if(event.keyCode != KeyEvent.KEYCODE_BUTTON_A && event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER &&
			event.keyCode != KeyEvent.KEYCODE_ENTER) return false
		if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
		{
			menuTipKey = KeyEvent.KEYCODE_UNKNOWN
			if(!com.metallic.chiaki.cloudpadui.ui.StreamMenuTip.closable) return false
			menuTipKey = event.keyCode
			menuTipDevice = event.deviceId
			closeMenuTip()
			return true
		}
		if(event.keyCode != menuTipKey || event.deviceId != menuTipDevice) return false
		if(event.action == KeyEvent.ACTION_UP) menuTipKey = KeyEvent.KEYCODE_UNKNOWN
		return true
	}

	/** New-style multiplayer layer: passcode popup + join banners (see cloudpadui MultiplayerOverlay). */
	private fun installMultiplayerOverlay()
	{
		val prefs = com.metallic.chiaki.common.Preferences(this)
		if(com.metallic.chiaki.cloudpadui.data.Accounts.accounts.isEmpty())
			com.metallic.chiaki.cloudpadui.data.Accounts.load(this, prefs)
		val overlay = ComposeView(this).apply {
			setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
			setContent {
				CloudPadTheme {
					// the headphone volume pop-up (PS + D-pad, volume keys on the jack)
					com.metallic.chiaki.cloudpadui.ui.VolumeHudOverlay()
					com.metallic.chiaki.cloudpadui.ui.MultiplayerOverlay(
						onPasscode = { slot, pin ->
							com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot = null
							val result = viewModel.session.setMultiplayerPasscode(slot, pin)
							if(!result.isSuccess)
								Log.e("StreamActivity", "Invalid multiplayer passcode response: $result")
						},
						onCancel = { slot ->
							com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot = null
							viewModel.session.session?.setControllerConnected(slot, false)
							releaseMultiplayerSlot(slot, cooldown = true)
							}
					)
				}
			}
		}
		binding.mainStreamLayout.addView(overlay, FrameLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.MATCH_PARENT
		))
		viewModel.session.multiplayerJoin.observe(this, Observer { ev ->
			ev ?: return@Observer
			val name = multiplayerSlotNames[ev.controllerId] ?: "Player ${ev.controllerId + 1}"
			com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.showBanner(
				com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.joinResultText(name, ev.controllerId + 1, ev.status))
			if(com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot == ev.controllerId)
				com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot = null
			if(ev.status != 0)
				releaseMultiplayerSlot(ev.controllerId, cooldown = true)
		})
	}

	/** Frees a slot after a failed / cancelled join; the controller can't retry for a while (no join spam). */
	/** The sidebar's Remap page saved a new mapping: use it in this session right away. */
	fun reloadInputMapping()
	{
		viewModel.input.reloadMapping()
		multiplayerInputs.values.forEach { it.reloadMapping() }
	}

	// PS5 cloud: what covers the stream, as Sony's cloud client reports it (psaction:systemservicestatus; the order and
	// rules are chiaki-ng's, confirmed on hardware - ps-re-knowledgebase PS5_CLOUD_SYSTEM_UI_AND_MESSAGING.md). Our menu
	// over the stream = system UI overlaid; the app in the background (controllers no longer reach the stream) = in
	// background execution, which the cloud PS5 treats like a PS press: its home menu replaces the game.
	private var cloudOverlaid = false
	private var cloudBackground = false

	private fun isPs5Cloud() = viewModel.connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD

	private fun setCloudSystemState(overlaid: Boolean, background: Boolean)
	{
		if(!isPs5Cloud() || (overlaid == cloudOverlaid && background == cloudBackground)) return
		val session = viewModel.session.session ?: return
		fun overlaidLink(v: Boolean) = session.sendRawDeepLink("psaction:systemservicestatus?isSystemUiOverlaid=${if(v) 1 else 0}")
		fun backgroundLink(v: Boolean) = session.sendRawDeepLink("psaction:systemservicestatus?isInBackgroundExecution=${if(v) 1 else 0}")
		// both links on every change: going under a menu or away sets the new state first, coming back clears
		// background first
		if(background) { overlaidLink(overlaid); backgroundLink(true) }
		else if(overlaid) { overlaidLink(true); backgroundLink(false) }
		else { backgroundLink(false); overlaidLink(false) }
		cloudOverlaid = overlaid
		cloudBackground = background
	}

	/** Settings > Accessibility changed while a PS5 cloud stream runs: the cloud console's menus follow at once. */
	fun sendCloudAccessibility()
	{
		if(!isPs5Cloud()) return
		viewModel.session.session?.sendRawDeepLink(viewModel.preferences.cloudAccessibilityDeepLink())
	}

	/**
	 * The stream menu's "Close stream", and the cloud idle timeout's end. Remote Play asks whether to put the console to
	 * sleep first or just disconnect (Sony's protocol has no power-off, only rest mode, see
	 * [com.metallic.chiaki.session.StreamSession.requestConsoleSleep]); back / ○ keeps streaming. A cloud stream just
	 * closes: there's no console of the user's to put to sleep. (Was the legacy Quick Settings panel's.)
	 */
	fun showCloseStreamOptions()
	{
		if(viewModel.connectInfo.sessionType != com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
		{
			// every stream closes the same way: its last frame dissolves into Home
			closeWithDissolve()
			return
		}
		com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(this,
			message = getString(R.string.alert_message_console_power_options),
			primary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_disconnect_session)) { closeWithDissolve() },
			secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_console_sleep)) {
				viewModel.session.requestConsoleSleep()
				closeWithDissolve()
			},
			console = com.metallic.chiaki.cloudpadui.ui.DialogConsole(
				name = intent.getStringExtra(EXTRA_CLOUDPAD_CONSOLE_NAME) ?: "PlayStation",
				kind = if(viewModel.connectInfo.ps5) "ps5" else "ps4"))
	}

	/** [closeWithDissolve] has started: it closes the screen, nothing else should. */
	private var closingWithDissolve = false

	/** Closing any stream: grab the last video frame (full size, up to 1920 wide), hand it to Home, which dissolves it
	 *  into itself, and finish without an exit animation. A failed grab is tried once more; no picture within
	 *  [CLOSE_FRAME_TIMEOUT_MS] lets Home fade in from black (it was 400 ms and no fade: a busy GPU missed it and Home was
	 *  just there). */
	private fun closeWithDissolve()
	{
		if(closingWithDissolve || isFinishing) return
		// not on screen (background, picture in picture): nobody sees it, and it would play the next time Home opens
		if(activityStopped || isInPictureInPictureMode) { finish(); return }
		closingWithDissolve = true
		if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active)
		{
			if(homeWillBeUpright()) { fadeToUprightHome(); return }
			// the on-screen controller fades out before the picture breaks up
			val wait = phoneControls?.fadeAway() ?: 0L
			if(wait > 0L) { window.decorView.postDelayed({ if(activityStopped || isFinishing) finish() else dissolveIntoHome() }, wait); return }
		}
		dissolveIntoHome()
	}

	/** How the phone is held, from its sensor: this screen is always sideways, so it can't tell by itself. */
	private var heldUpright = false
	private val heldListener by lazy {
		object : android.view.OrientationEventListener(this)
		{
			override fun onOrientationChanged(degrees: Int)
			{
				if(degrees == ORIENTATION_UNKNOWN) return
				if(degrees <= 30 || degrees >= 330) heldUpright = true
				else if(degrees in 60..120 || degrees in 240..300) heldUpright = false
			}
		}
	}

	/** Home turns with the phone, or stays as the phone is locked. */
	private fun homeWillBeUpright(): Boolean
	{
		val locked = android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) == 0
		if(!locked) return heldUpright
		val rotation = android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.USER_ROTATION, 0)
		return rotation == android.view.Surface.ROTATION_0 || rotation == android.view.Surface.ROTATION_180
	}

	/** A phone going back to an upright Home: the picture fades to black here, the phone turns while everything is black, and
	 *  Home rises out of it (it used to cut to black, turn, and fade while its lists were still reloading). */
	private fun fadeToUprightHome()
	{
		val black = View(this).apply { setBackgroundColor(android.graphics.Color.BLACK); alpha = 0f; elevation = 1000f }
		(window.decorView as android.view.ViewGroup).addView(black, android.view.ViewGroup.LayoutParams(
			android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
		black.animate().alpha(1f).setDuration(260).setInterpolator(android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)).withEndAction {
			if(isFinishing) return@withEndAction
			if(!activityStopped) com.metallic.chiaki.cloudpadui.ui.CloseDissolve.postUpright()
			finish()
			@Suppress("DEPRECATION") overridePendingTransition(0, 0)
		}
	}

	private fun dissolveIntoHome()
	{
		val view: android.view.SurfaceView = directSurface ?: binding.surfaceView
		var done = false
		var posted = false
		fun leave()
		{
			if(done) return
			done = true
			if(!posted)
				com.metallic.chiaki.cloudpadui.ui.SceneFade.current = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
					.apply { eraseColor(android.graphics.Color.BLACK) }
			finish()
			@Suppress("DEPRECATION") overridePendingTransition(0, 0)
		}
		fun dissolve(frame: android.graphics.Bitmap)
		{
			posted = true
			com.metallic.chiaki.cloudpadui.ui.CloseDissolve.post(frame)
		}
		try
		{
			captureTexture?.let { texture ->
				val bitmap = texture.bitmap
				if(bitmap != null && hasDissolveImage(bitmap))
					dissolve(bitmap)
				else
					bitmap?.recycle()
				leave()
				return
			}
			val w = view.width.coerceAtLeast(1); val h = view.height.coerceAtLeast(1)
			// full size (up to 1920 wide): reduced to 640 it showed pixelated while the frame pulls in before breaking.
			// Home reads its pixels off the UI thread, so the bigger frame costs nothing there
			val scale = (1920f / w).coerceAtMost(1f)
			val bmp = android.graphics.Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1),
				android.graphics.Bitmap.Config.ARGB_8888)
			val handler = android.os.Handler(android.os.Looper.getMainLooper())
			val startedMs = android.os.SystemClock.uptimeMillis()
			fun grab(retry: Boolean)
			{
				android.view.PixelCopy.request(view, bmp, { result ->
					val tookMs = android.os.SystemClock.uptimeMillis() - startedMs
					if(done)
					{
						Log.w("CloseDissolve", "Video frame came too late: $tookMs ms (PixelCopy result=$result)")
						bmp.recycle()
						return@request
					}
					if(result == PixelCopy.SUCCESS && hasDissolveImage(bmp))
					{
						dissolve(bmp)
						leave()
						return@request
					}
					Log.w("CloseDissolve", "No usable video frame after $tookMs ms (PixelCopy result=$result, retry=$retry)")
					if(retry)
						handler.postDelayed({
							if(!done) try { grab(retry = false) }
							catch(e: Exception) { Log.w("CloseDissolve", "second frame grab failed: ${e.message}"); leave() }
						}, 60)
					else
					{
						bmp.recycle()
						leave()
					}
				}, handler)
			}
			grab(retry = true)
			window.decorView.postDelayed({ leave() }, CLOSE_FRAME_TIMEOUT_MS)
		}
		catch(e: Exception)
		{
			android.util.Log.w("CloseDissolve", "frame grab failed: ${e.message}")
			leave()
		}
	}

	/** Some TV decoders return a black bitmap with PixelCopy.SUCCESS. Sample the
	 *  frame before handing it to Home so the close animation never dissolves that placeholder. */
	private fun hasDissolveImage(bitmap: android.graphics.Bitmap): Boolean
	{
		for(row in 0 until 9)
		{
			val y = (2 * row + 1) * bitmap.height / 18
			for(column in 0 until 16)
			{
				val x = (2 * column + 1) * bitmap.width / 32
				val pixel = bitmap.getPixel(x, y)
				if(android.graphics.Color.alpha(pixel) != 0 &&
					(pixel and 0x00fcfcfc) != 0)
					return true
			}
		}
		return false
	}

	private var audio3dNoticeShown = false

	/**
	 * PS5 3D Audio is rendered for headphones but still plays on speakers, so it isn't blocked: one notice per stream
	 * says so when nothing that could be headphones is connected. [delayMs] lets the controller-jack poll report first.
	 */
	private fun noteAudio3dWithoutHeadphones(delayMs: Long)
	{
		if(audio3dNoticeShown) return
		window.decorView.postDelayed({
			if(audio3dNoticeShown || isFinishing || isDestroyed) return@postDelayed
			val audio3dOn = when(viewModel.connectInfo.sessionType)
			{
				com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY -> viewModel.connectInfo.ps5 &&
					viewModel.preferences.streamAudioMode == com.metallic.chiaki.common.Preferences.STREAM_AUDIO_3D
				com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD -> viewModel.preferences.cloudAudio3d
				else -> false
			}
			if(!audio3dOn || headphonesLikelyConnected())
				return@postDelayed
			audio3dNoticeShown = true
			com.metallic.chiaki.cloudpadui.data.Notices.info("3D Audio works best on headphones",
				"Plug headphones into the controller or this device", R.drawable.ic_ctl_headphones)
		}, delayMs)
	}

	/** Headphones in a controller's jack, or wired / USB / Bluetooth / hearing-aid audio on this device. Bluetooth audio
	 *  may be a speaker or soundbar, but it gets the benefit of the doubt (no notice). */
	private fun headphonesLikelyConnected(): Boolean
	{
		if(com.metallic.chiaki.cloudpadui.data.ControllerJacks.plugged.values.any { it }) return true
		val audio = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return true
		val types = mutableSetOf(
			android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
			android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
			android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
		if(Build.VERSION.SDK_INT >= 28) types += android.media.AudioDeviceInfo.TYPE_HEARING_AID
		if(Build.VERSION.SDK_INT >= 31) types += android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
		return audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
	}

	/** Upscaling only helps a stream below the screen, and a TV's direct video path can't apply it. */
	private fun fsrActive(): Boolean =
		viewModel.preferences.fsrEnabled && !isTv() && viewModel.connectInfo.videoProfile.height <= 1080

	/** Frame generation (Debug puts it in the stream menu, the menu turns it on). It runs in the same path as upscaling, so
	 *  not on a TV or an HDR stream. */
	private fun frameGenActive(info: ConnectInfo): Boolean = com.metallic.chiaki.cloudpadui.data.DebugFlags.let { it.frameGenOffered && it.frameGenMode != 0 } &&
		!isTv() && !info.lowLatency && info.videoProfile.codec != com.metallic.chiaki.lib.Codec.CODEC_H265_HDR

	private fun frameGenOptions() = com.metallic.chiaki.cloudpadui.data.DebugFlags.let {
		FrameGenOptions(doubleOnly = it.frameGenMode == 1, reach = it.FRAME_GEN_REACH[it.frameGenReachIndex.coerceIn(0, it.FRAME_GEN_REACH.size - 1)],
			findRepeats = it.frameGenPace == 0,
			lookAheadNs = it.FRAME_GEN_AHEAD[it.frameGenAheadIndex.coerceIn(0, it.FRAME_GEN_AHEAD.size - 1)] * 1_000_000L)
	}

	private fun frameGenDisplayRate(info: ConnectInfo) = 2f * (info.videoProfile.maxFPS.takeIf { it > 0 } ?: 60)

	/** The stream menu's Audio row on a PS5 Remote Play or PS5 cloud stream: 3D Audio on / off at once, no restart. */
	fun setStreamAudio3d(enabled: Boolean)
	{
		when(viewModel.connectInfo.sessionType)
		{
			com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY -> if(viewModel.connectInfo.ps5) viewModel.session.session?.setAudio3d(enabled)
			com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD -> sendCloudAudio3d(enabled)
			else -> {}
		}
	}

	private val cloudAudio3dHandler = Handler(Looper.getMainLooper())
	private var cloudAudio3dSentAt = 0L

	/** At most one change per [CLOUD_AUDIO_3D_PACING_MS], as libchiaki-core paces them: the last choice wins. */
	private fun sendCloudAudio3d(enabled: Boolean)
	{
		cloudAudio3dHandler.removeCallbacksAndMessages(null)
		val wait = cloudAudio3dSentAt + CLOUD_AUDIO_3D_PACING_MS - android.os.SystemClock.uptimeMillis()
		if(wait > 0)
		{
			cloudAudio3dHandler.postDelayed({ sendCloudAudio3d(enabled) }, wait)
			return
		}
		cloudAudio3dSentAt = android.os.SystemClock.uptimeMillis()
		Log.i("StreamActivity", "Cloud 3D Audio $enabled: ${viewModel.session.session?.setAudio3d(enabled)}")
	}

	private fun buildStreamMenu(): com.metallic.chiaki.cloudpadui.ui.StreamMenu
	{
		val prefs = viewModel.preferences
		val type = viewModel.connectInfo.sessionType
		// Resolution of THIS kind of stream (same preference rows as Home's settings); applied by restarting it
		val resolution = when(type)
		{
			com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY -> com.metallic.chiaki.cloudpadui.data.Settings.item("rp", 0)
			com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD -> com.metallic.chiaki.cloudpadui.data.Settings.item("lib", 0)
			com.metallic.chiaki.lib.StreamSessionType.CATALOG_PSNOW -> com.metallic.chiaki.cloudpadui.data.Settings.item("cat", 0)
		}
		val restart = com.metallic.chiaki.cloudpadui.data.SItem("Apply and restart stream", "go").apply {
			action = {
				streamSidebar.dismissNow()
				when(type)
				{
					com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY -> viewModel.restartRemotePlaySession { prepareVideoForRestart(it) }
					else -> viewModel.restartCloudSession()
				}
			}
		}
		// FSR switches at once. Not offered where it can't run: a TV or HDR stream's direct video path, or above 1080p
		val upscaling = com.metallic.chiaki.cloudpadui.data.SItem("Upscaling (FSR)", "tg", initial = if(prefs.fsrEnabled) 1 else 0,
			sub = "Sharper picture at 1080p and lower").apply {
			onChanged = { v ->
				prefs.imageProcessing = if(v == 1) "fsr" else "off"
				prefs.fsrUpscalingEnabled = v == 1
				binding.surfaceView.setFsr(fsrActive(), prefs.fsrUpscalingEnabled, prefs.fsrSharpening)
			}
		}.takeIf { !directVideo && viewModel.connectInfo.videoProfile.height <= 1080 }
		val sharpness = com.metallic.chiaki.cloudpadui.data.SItem("FSR sharpness", "range", min = com.metallic.chiaki.common.Preferences.FSR_SHARPENING_MIN,
			max = com.metallic.chiaki.common.Preferences.FSR_SHARPENING_MAX, unit = "%", initial = prefs.fsrSharpening).apply {
			onChanged = { v ->
				prefs.fsrSharpening = v
				binding.surfaceView.setFsr(fsrActive(), prefs.fsrUpscalingEnabled, v)
			}
		}.takeIf { upscaling != null }
		// Debug "Frame generation": its rows, all live. It can't run in an HDR stream (direct video path): the row says so
		val flags = com.metallic.chiaki.cloudpadui.data.DebugFlags
		fun frameGenChoice(title: String, options: List<String>, initial: Int, key: String, sub: String) =
			com.metallic.chiaki.cloudpadui.data.SItem(title, "choice", options, initial = initial.coerceIn(0, options.size - 1), sub = sub).apply {
				onChanged = { v ->
					flags.setInt(key, v)
					val info = viewModel.connectInfo
					val on = frameGenActive(info)
					if(key == "frameGenMode") matchStreamDisplayRate(info)
					binding.surfaceView.setFrameGeneration(if(on) frameGenOptions() else null, frameGenDisplayRate(info))
				}
			}
		val frameGen = when
		{
			isTv() || !binding.surfaceView.frameGenAvailable -> emptyList()
			directVideo && viewModel.session.connectInfo.videoProfile.codec != com.metallic.chiaki.lib.Codec.CODEC_H265_HDR ->
				listOf(com.metallic.chiaki.cloudpadui.data.SItem("Frame generation", "info", value = "Next stream",
					sub = "Close this stream and start it again to use it"))
			directVideo -> listOf(com.metallic.chiaki.cloudpadui.data.SItem("Frame generation", "info", value = "Not with HDR",
				sub = "Turn HDR off, then Apply and restart stream, to use it"))
			else -> listOf(
				frameGenChoice("Frame generation", listOf("Off", "2x", "Max"), flags.frameGenMode, "frameGenMode",
					"Test: adds frames between the game's. 2x: 30 fps shows as 60, 60 as 120. Max: fills the screen's 120"),
				frameGenChoice("Frame gen prediction", listOf("Full", "75%", "50%"), flags.frameGenReachIndex, "frameGenReach",
					"Lower: less wobble on fast motion, but less smooth"),
				frameGenChoice("Frame gen look ahead", listOf("Off", "8 ms", "16 ms"), flags.frameGenAheadIndex, "frameGenAhead",
					"Shows the motion slightly further ahead, so it feels quicker. More warping"),
				frameGenChoice("Frame gen game speed", listOf("Auto", "60 fps"), flags.frameGenPace, "frameGenPace",
					"Auto finds the game's own frame rate, a few ms slower. 60 fps skips that: only for games that really run at 60")
			)
		}
		// ambient light in the bars: switches at once
		val ambient = com.metallic.chiaki.cloudpadui.data.SItem("Ambient light", "tg", initial = if(prefs.ambientGlow) 1 else 0,
			sub = "The bars around the picture glow with its colours").apply {
			onChanged = { v -> prefs.ambientGlow = v == 1; ambientGlow?.glowEnabled = v == 1 }
		}.takeIf { ambientGlow != null }
		val ambientLevel = com.metallic.chiaki.cloudpadui.data.SItem("Ambient brightness", "range", min = 10, max = 100, unit = "%",
			initial = prefs.ambientGlowLevel).apply {
			onChanged = { v -> prefs.ambientGlowLevel = v; ambientGlow?.strength = v / 100f }
		}.takeIf { ambientGlow != null }
		// one row: Off / Minimal / Detailed (was a stats switch plus a separate overlay-type row)
		val overlayRow = com.metallic.chiaki.cloudpadui.data.SItem("Performance overlay", "choice", listOf("Off", "Minimal", "Detailed"),
			initial = if(!prefs.showPerformanceOverlay) 0 else if(prefs.performanceOverlayMode == "full") 2 else 1).apply {
			onChanged = { v ->
				if(v != 0)
				{
					prefs.performanceOverlayMode = if(v == 2) "full" else "minimal"
					applyPerformanceOverlayCustomization()
				}
				viewModel.setShowPerformanceOverlay(v != 0)
			}
		}
		// the PS button opens this menu, so the console's own control center gets a row of its own
		val controlCenter = com.metallic.chiaki.cloudpadui.data.SItem("Open control center", "go",
			sub = "The console's own PS menu").apply {
			icon = R.drawable.ic_menu_control_center
			action = {
				streamSidebar.dismissNow()
				// after the menu has closed, so the press reaches the console and not the menu
				binding.root.postDelayed({ viewModel.input.pressPsButton() }, 250)
			}
		}
		// PS Now PS4 titles have no system menu on the server, so Application Saved Data Management (upload / download
		// / delete saves) gets a row here (ps-re-knowledgebase PS_NOW_SAVED_DATA_DEEP_LINK.md)
		val platform = viewModel.connectInfo.cloudGamePlatform.orEmpty()
		val psNow = type == com.metallic.chiaki.lib.StreamSessionType.CATALOG_PSNOW
		val isPs3 = platform.contains("PS3", ignoreCase = true)
		val isPs4 = platform.contains("PS4", ignoreCase = true)
		val gameActions = listOfNotNull(
			com.metallic.chiaki.cloudpadui.data.SItem("Saved data", "go",
				sub = if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) "Upload, download or delete" else "Upload, download or delete this game's saves").apply {
				icon = R.drawable.ic_menu_saved_data
				action = {
					streamSidebar.dismissNow()
					binding.root.postDelayed({ viewModel.session.session?.openSavedData() }, 250)
				}
			}.takeIf { psNow && (isPs4 || !isPs3) }
		)
		// the game on the console, for the Close card's faint art (at most one read every 25 s; the card follows it)
		if(type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
			com.metallic.chiaki.cloudpadui.data.NowPlaying.refresh(this)
		return com.metallic.chiaki.cloudpadui.ui.StreamMenu(
			gameActions = gameActions,
			touchControls = if(!com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) emptyList() else listOf(com.metallic.chiaki.cloudpadui.data.SItem("On-screen controls", "tg",
				initial = if(prefs.onScreenControlsEnabled) 1 else 0, sub = "Hidden while a controller is connected").apply {
				onChanged = { v ->
					viewModel.setOnScreenControlsEnabled(v == 1)
					com.metallic.chiaki.cloudpadui.data.Settings.item("ctl", 3).v = v
				}
			},
			com.metallic.chiaki.cloudpadui.data.Settings.item("ctl", 8),
			com.metallic.chiaki.cloudpadui.data.SItem("Phone gyro", "tg",
				initial = if(prefs.motionEnabled) 1 else 0, sub = "While no controller is connected").apply {
				onChanged = { v ->
					prefs.motionEnabled = v == 1
					viewModel.input.setMotionEnabled(v == 1)
					com.metallic.chiaki.cloudpadui.data.Settings.item("ctl", 2).v = v
				}
			}),
			cloudPlatform = platform.takeIf { type != com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY },
			trophies = streamTrophiesForMenu(),
			// the PS4 catalog's "(PlayStation Plus) Ghost of Tsushima DIRECTOR'S CUT" is too long for the card: just the game
			title = (intent.getStringExtra(EXTRA_CLOUDPAD_CONSOLE_NAME) ?: "PlayStation")
				.let { if (it.contains("Ghost of Tsushima", ignoreCase = true)) "Ghost of Tsushima" else it },
			artUrl = streamMenuArtUrl,
			// Remote Play: the console's icon on the Close card, over a faint picture of the game you're in
			consoleKind = if(type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
				(if(viewModel.connectInfo.ps5) "ps5" else "ps4") else null,
			// Remote Play only: a cloud stream has no console control center to open. Hidden too when the PS button
			// itself goes to the console (setting "Console"): a tap already opens it there
			controlCenter = controlCenter.takeIf { type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY && !prefs.psButtonConsoleMode },
			onCloseStream = { streamSidebar.dismissNow(); showCloseStreamOptions() },
			// PS5 cloud: codec and HDR are part of the server request, so they apply with the restart too
			picture = if(type == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD)
				// HDR (lib 4) only at 1440p / 4K; "Prefer HEVC" (lib 3) removed (see the Settings sidebar)
				listOfNotNull(resolution, com.metallic.chiaki.cloudpadui.data.Settings.item("lib", 2),
					com.metallic.chiaki.cloudpadui.data.Settings.item("lib", 4)
						.takeIf { com.metallic.chiaki.cloudpadui.data.Settings.item("lib", 0).v >= 2 },
					upscaling, sharpness, *frameGen.toTypedArray(), ambient, ambientLevel, restart)
			// Remote Play: mode (rp 6), bitrate (2), codec (3) and HDR (4: it takes H.265 and an HDR screen) apply
			// with the restart too
			else if(type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
				listOfNotNull(com.metallic.chiaki.cloudpadui.data.Settings.item("rp", 6), resolution, com.metallic.chiaki.cloudpadui.data.Settings.item("rp", 2), com.metallic.chiaki.cloudpadui.data.Settings.item("rp", 3), com.metallic.chiaki.cloudpadui.data.Settings.item("rp", 4), upscaling, sharpness, *frameGen.toTypedArray(), ambient, ambientLevel, restart)
			else listOfNotNull(resolution, com.metallic.chiaki.cloudpadui.data.Settings.item("cat", 2), upscaling, sharpness, *frameGen.toTypedArray(), ambient, ambientLevel, restart),
			// PS5 Remote Play and PS5 cloud: 3D Audio on its own row, not under Picture quality - it switches at once, no restart
			audio3d = com.metallic.chiaki.cloudpadui.data.SItem("3D Audio", "tg",
				initial = if(type == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD) (if(prefs.cloudAudio3d) 1 else 0)
					else if(prefs.streamAudioMode == com.metallic.chiaki.common.Preferences.STREAM_AUDIO_3D) 1 else 0,
				// no "for headphones" note: 3D Audio works on stereo TVs too (the one-per-stream notice still says it)
				sub = null).apply {
				onChanged = { v ->
					if(type == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD)
						prefs.cloudAudio3d = v == 1
					else
						prefs.streamAudioMode = if(v == 1) com.metallic.chiaki.common.Preferences.STREAM_AUDIO_3D
							else com.metallic.chiaki.common.Preferences.STREAM_AUDIO_STEREO
					setStreamAudio3d(v == 1)
					if(v == 1) noteAudio3dWithoutHeadphones(0L)
				}
			}.takeIf { type == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD || (type == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY && viewModel.connectInfo.ps5) },
			overlay = overlayRow
		)
	}

	/** The trophies card's state for this cloud game (null for Remote Play / no game name): the same TrophyRepository match
	 *  the unlock watcher uses, fetched when the menu opens and at most once a minute. */
	private fun streamTrophiesForMenu(): com.metallic.chiaki.cloudpadui.ui.StreamTrophies?
	{
		val name = viewModel.connectInfo.cloudGameName?.takeIf { it.isNotBlank() } ?: return null
		val platform = viewModel.connectInfo.cloudGamePlatform?.takeIf { it.isNotBlank() } ?: return null
		val t = streamTrophies ?: com.metallic.chiaki.cloudpadui.ui.StreamTrophies(name, streamMenuArtUrl).also { streamTrophies = it }
		streamMenuArtUrl?.let { t.artUrl = it }   // the art may resolve after the early prefetch made this
		t.onOpen = {
			streamSidebar.dismissNow()
			com.metallic.chiaki.cloudpadui.ui.TrophyList.show(this, t)
		}
		val now = android.os.SystemClock.uptimeMillis()
		if(now - streamTrophiesLoadedMs >= 60_000L || (t.detail == null && !t.unavailable))
		{
			streamTrophiesLoadedMs = now
			lifecycleScope.launch {
				when(val r = TrophyRepository(viewModel.preferences).fetchTrophiesForGame(name, platform))
				{
					is com.metallic.chiaki.trophy.TrophyResult.Success -> { t.detail = r.detail; t.unavailable = false }
					else -> if(t.detail == null) t.unavailable = true   // no trophy list matched, or the request failed
				}
			}
		}
		return t
	}

	private fun loadStreamMenuArt()
	{
		streamMenuArtUrl = intent.getStringExtra(EXTRA_GAME_IMAGE_URL)?.takeIf { it.isNotBlank() }
			?: intent.getStringExtra(EXTRA_CLOUDPAD_IMAGE_URL)?.takeIf { it.isNotBlank() }
		// The menu card's art is decoded now, with the exact request the card makes (same key and size), so opening
		// the menu finds it in memory: loaded on first open, it popped in after the menu had slid in.
		streamMenuArtUrl?.let { coil.Coil.imageLoader(this).enqueue(streamMenuArtRequest(it)) }
		val conceptId = intent.getLongExtra(EXTRA_CLOUDPAD_CONCEPT_ID, -1L).takeIf { it > 0L } ?: return
		lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
			val art = runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(this@StreamActivity, conceptId) }.getOrNull()
			(art?.coverUrl(960, 540) ?: art?.bg(960, 540))?.let { url ->
				// switched to only once decoded: a menu opened meanwhile keeps the first picture instead of a blank card
				runCatching { coil.Coil.imageLoader(this@StreamActivity).execute(streamMenuArtRequest(url)) }
				streamMenuArtUrl = url
			}
		}
	}

	private fun streamMenuArtRequest(url: String) =
		com.metallic.chiaki.cloudpadui.data.stableImageRequest(this, url, "stream-menu:$url", 640, 360)

	private fun releaseMultiplayerSlot(slot: Int, cooldown: Boolean)
	{
		if(slot == 0) return
		val deviceIds = multiplayerDeviceSlots.filterValues { it == slot }.keys
		deviceIds.forEach { id ->
			multiplayerDeviceSlots.remove(id)
			if(cooldown) multiplayerJoinCooldown[id] = android.os.SystemClock.uptimeMillis() + 20_000L
		}
		multiplayerInputs.remove(slot)?.controllerStateChangedCallback = null
		multiplayerSlotNames.remove(slot)
	}

	/** The connection screen is over the stream (or Home's picture that hands over to it). */
	private val connectScreenUp get() = cloudPadWaitOverlay != null || cloudPadHandoffSnapshot != null

	/** The launch screen. [reconnecting]: again for a reconnect / restart after the first one went away (the console is
	 *  already on, no Home hand-off); nothing if one is still up. */
	private fun installCloudPadConnectionOverlay(reconnecting: Boolean = false)
	{
		if(!intent.getBooleanExtra(EXTRA_CLOUDPAD_WAIT_OVERLAY, false)) return
		if(reconnecting)
		{
			if(cloudPadWaitOverlay != null || cloudPadHandoffSnapshot != null) return
			cloudPadConnectionReady.value = false
			cloudPadConsolePhase.intValue = 0
			cloudPadConsoleAwake.value = true
		}
		val title = intent.getStringExtra(EXTRA_CLOUDPAD_CONSOLE_NAME) ?: "PlayStation 5"
		val kind = intent.getStringExtra(EXTRA_CLOUDPAD_CONSOLE_KIND) ?: "ps5"
		val standby = !reconnecting && intent.getBooleanExtra(EXTRA_CLOUDPAD_CONSOLE_STANDBY, false)
		// cloud: Home already played the game's waiting scene while the server was allocated; continue it here
		val cloud = intent.getStringExtra(EXTRA_CLOUDPAD_LAUNCH_MODE) == "cloud"
		// For cloud launches, Home already owns and rendered the complete waiting
		// scene. If its pixel-perfect handoff is available, keep that exact frame
		// until MediaCodec produces real video and do not mount another LaunchOverlay
		// in this Activity at all. Mounting a second copy was the source of the logo,
		// artwork and text resizing reported at the connection boundary.
		if(cloud && !reconnecting)
		{
			intent.getStringExtra(EXTRA_CLOUDPAD_HANDOFF_IMAGE)?.let { path ->
				BitmapFactory.decodeFile(path)?.let { bitmap ->
					val snapshot = ImageView(this).apply {
						setImageBitmap(bitmap)
						scaleType = ImageView.ScaleType.FIT_XY
						importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
					}
					cloudPadHandoffSnapshot = snapshot
					binding.mainStreamLayout.addView(snapshot, FrameLayout.LayoutParams(
						ViewGroup.LayoutParams.MATCH_PARENT,
						ViewGroup.LayoutParams.MATCH_PARENT
					))
					java.io.File(path).delete()
					binding.progressBar.visibility = View.GONE
					return
				}
			}
		}
		// a cloud launch allocating its own server (one screen): the whole scene plays here, from Home's cover, with the
		// allocation's status line; a reconnect continues a finished scene
		val freshCloudLaunch = cloud && !reconnecting && pendingCloudGame != null
		val target = if(cloud) LaunchTarget(
			title = title,
			mode = "cloud",
			kind = "cloud",
			artKey = null,
			hue = 0xFF2A6BFF,
			meta = intent.getStringExtra(EXTRA_CLOUDPAD_META) ?: "Cloud",
			steps = listOf("Connecting", "Starting stream"),
			conceptId = intent.getLongExtra(EXTRA_CLOUDPAD_CONCEPT_ID, -1L).takeIf { it > 0L },
			productId = pendingCloudGame?.productId,
			imageUrl = intent.getStringExtra(EXTRA_CLOUDPAD_IMAGE_URL),
			imageKey = if(freshCloudLaunch) intent.getStringExtra(EXTRA_CLOUDPAD_IMAGE_KEY) else null
		) else com.metallic.chiaki.cloudpadui.ui.QuickLaunchStage.take().let { ql -> LaunchTarget(
			// quick launch: the game's name and logo up top, the console in the meta line; else the console's name,
			// "Remote Play" in the meta line
			title = ql?.name ?: title,
			mode = "con",
			kind = kind,
			artKey = null,
			hue = 0xFF2A6BFF,
			meta = (if(kind == "ps5") "PS5" else "PS4") + " · " + (if(ql != null) title else "Remote Play"),
			conceptId = ql?.conceptId ?: com.metallic.chiaki.cloudpadui.data.ConceptLookup.cached(ql?.titleId),
			imageUrl = ql?.imageUrl,
			steps = listOf(
				if(standby) "Waking $title" else "Finding $title",
				"Negotiating Remote Play",
				"Starting stream"
			),
			standby = standby
		) }
		// Home's last frame and the game tile: the scene appears with the PS5's launch transition (taken once: a
		// reconnect doesn't play it again). A cloud launch, or a Remote Play quick launch (its game's art behind the scene)
		val launchFrom = if(freshCloudLaunch || (!cloud && !reconnecting)) com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.take() else null
		val overlay = ComposeView(this).apply {
			setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
			setContent {
				// same 1280-dp design canvas as Home: without it the scene re-appeared bigger at the hand-off (TV)
				CloudPadTheme { com.metallic.chiaki.cloudpadui.ui.DesignScale(selectorTouch = false, phone = false) {
					LaunchOverlay(
						target = target,
						resumeAtEnd = cloud && !freshCloudLaunch,
						// cancelled: the window fades out with the scene on it, straight onto Home (see windowFadesOut)
						onClose = { if(freshCloudLaunch) closeCloudLaunch() else closeWaitingScreen() },
						// a TV: Home fades its last frame out (finishWithSceneFade)
						windowFadesOut = true,
						onReady = {
							cloudPadWaitOverlay?.let { binding.mainStreamLayout.removeView(it) }
							cloudPadWaitOverlay = null
							sceneRateDone()
							// the game is visible: the console's latest lightbar colour (held while waiting) goes on
							if(this@StreamActivity::controllerFeedbackManager.isInitialized)
								controllerFeedbackManager.holdLightbar(false)
							binding.root.post { addTouchControlFragments() }
							releaseImageMemoryForStream()
							offerMenuTip()
						},
						connectionReady = cloudPadConnectionReady.value,
						consoleAwake = cloudPadConsoleAwake.value,
						consolePhase = cloudPadConsolePhase.intValue,
						statusText = if(freshCloudLaunch) pendingCloudStatus.value else null,
						cancellable = !freshCloudLaunch || !pendingCloudAllocated.value,
						cancelRequested = cloudPadCancelConnect.value,
						// no Home frame to hand off from (launched from the library): this window fades in over the library
						// with the background already there (CloudPadHomeActivity.startCloudLaunch), then the scene plays
						startVisible = freshCloudLaunch && target.imageKey == null,
						cloudFailed = if(freshCloudLaunch) pendingCloudFailed.value else null,
						launchFrom = launchFrom
					)
				} }
			}
		}
		cloudPadWaitOverlay = overlay
		// lightbar off on the waiting screen: the console's colours wait until the scene goes (onReady above)
		if(this::controllerFeedbackManager.isInitialized)
			controllerFeedbackManager.holdLightbar(true)
		binding.mainStreamLayout.addView(overlay, FrameLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.MATCH_PARENT
		))
		binding.progressBar.visibility = View.GONE
	}

	/**
	 * Input-to-photon latency on TV:
	 *  - Game mode: ask the display for minimal post-processing (HDMI ALLM or "content type: game"); a TV's picture
	 *    processing is typically 50-150 ms of the total.
	 *  - Unbuffered input: Android delivers stick / trigger / D-pad (hat) motion once per frame; ask for every report
	 *    as it arrives (up to ~16 ms sooner). Buttons are key events and were never batched.
	 */
	private fun applyLowLatencyWindow()
	{
		if(Build.VERSION.SDK_INT >= 30)
		{
			window.setPreferMinimalPostProcessing(true)
			val supported = runCatching { display?.isMinimalPostProcessingSupported }.getOrNull()
			Log.i("LowLatency", "TV game mode (minimal post-processing) requested; display supports it: $supported")
			window.decorView.requestUnbufferedDispatch(
				InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_DPAD)
			Log.i("LowLatency", "unbuffered gamepad / joystick input requested")
		}
	}

	/** Keeps Wi-Fi out of power save while streaming: power save batches packets, adding delay spikes to video, input
	 *  and the controller audio. Low-latency mode on Android 10+, high-performance before. */
	private var lowLatencyWifiLock: android.net.wifi.WifiManager.WifiLock? = null

	@Suppress("DEPRECATION")
	private fun acquireLowLatencyWifi()
	{
		if(lowLatencyWifiLock?.isHeld == true)
			return
		val wifi = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return
		val mode = if(Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
			else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
		lowLatencyWifiLock = runCatching { wifi.createWifiLock(mode, "ChiakiTV:stream").apply { setReferenceCounted(false); acquire() } }
			.onFailure { Log.w("LowLatency", "Wi-Fi low-latency lock failed: $it") }.getOrNull()
		if(lowLatencyWifiLock != null)
			Log.i("LowLatency", "Wi-Fi ${if(Build.VERSION.SDK_INT >= 29) "low-latency" else "high-performance"} lock held")
	}

	private fun releaseLowLatencyWifi()
	{
		lowLatencyWifiLock?.let { if(it.isHeld) runCatching { it.release() } }
		lowLatencyWifiLock = null
	}

	/**
	 * The live stream is showing: on a TV, drop the decoded art Coil keeps in RAM (waiting-scene layers at 1920x1080,
	 * preloaded tiles). The Mi TV stick ran its 648 MB swap 92 % full mid-stream (2026-10-23) and swapping stalls every
	 * process, Bluetooth and audio included. Images still on Home's screen stay held by Home, so nothing pops in on the
	 * way back; everything else re-decodes from the disk cache when it is needed again.
	 */
	private fun releaseImageMemoryForStream()
	{
		if(!viewModel.preferences.isTvDevice())
			return
		val cache = coil.Coil.imageLoader(this).memoryCache ?: return
		val before = cache.size
		cache.clear()
		Log.i("MemoryRelief", "stream showing: image memory cache ${before / 1024 / 1024} MB -> ${cache.size / 1024 / 1024} MB")
		// and the renderer's leftover layer buffers from Home and the launch scene
		com.metallic.chiaki.cloudpadui.ui.GpuTrim.later(this, "stream showing")
	}

	private fun releaseCloudPadHandoffSnapshot()
	{
		val snapshot = cloudPadHandoffSnapshot ?: return
		cloudPadHandoffSnapshot = null
		// The surface now contains a decoded frame, so fade directly from the exact
		// Home pixels to video. There is no intermediate launch layout to jump.
		snapshot.animate().alpha(0f).setDuration(220L).setListener(object : AnimatorListenerAdapter() {
			override fun onAnimationEnd(animation: Animator) {
				(snapshot.parent as? ViewGroup)?.removeView(snapshot)
				snapshot.setImageDrawable(null)
				binding.root.post { addTouchControlFragments() }
			}
		}).start()
	}

	private fun updateProgressBarVisibility(state: StreamState = viewModel.session.state.value ?: StreamStateIdle)
	{
		binding.progressBar.visibility =
			if(cloudPadWaitOverlay == null && cloudPadHandoffSnapshot == null &&
				(state == StreamStateConnecting || viewModel.sessionRestartState.value is SessionRestartState.InProgress))
				View.VISIBLE
			else
				View.GONE
	}

	/** Which streams skip the GL path: a TV's, HDR ones, and low latency mode (the GL pass costs a refresh). */
	private fun needsDirectVideo(info: ConnectInfo): Boolean =
		isTv() || info.lowLatency || info.videoProfile.codec == com.metallic.chiaki.lib.Codec.CODEC_H265_HDR

	/** Puts the video in a plain SurfaceView where the GL view was. */
	private fun attachDirectSurface(info: ConnectInfo)
	{
		val direct = android.view.SurfaceView(this)
		directSurface = direct
		(binding.surfaceView.parent as ViewGroup).let { parent ->
			parent.addView(direct, parent.indexOfChild(binding.surfaceView),
				ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		}
		binding.surfaceView.visibility = View.GONE
		// The decoder targets the direct SurfaceView. Suspend the hidden
		// GLSurfaceView so it does not retain an EGL context and FSR/CAS buffers.
		binding.surfaceView.onPause()
		if(!isTv())
		{
			directVideoRate = directRateFor(info)
			direct.holder.addCallback(object : android.view.SurfaceHolder.Callback {
				override fun surfaceCreated(holder: android.view.SurfaceHolder) { voteDirectRate() }
				override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
				override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {}
			})
		}
		viewModel.session.attachToSurfaceView(direct)
	}

	/** Phone / tablet HDR: tell the system the video is a fixed 60 fps source, so a variable-refresh panel runs at 60 Hz
	 *  for it (no separate 60 Hz display mode on many of them) instead of 120 Hz alternate refreshes. Low latency mode has
	 *  no wish (0): a fast panel shows each frame sooner. */
	private fun directRateFor(info: ConnectInfo): Float =
		if(info.lowLatency) 0f else info.videoProfile.maxFPS.takeIf { it > 0 }?.toFloat() ?: 60f

	/** A phone / tablet while the connecting scene is up: the screen stays at Home's rate (120 Hz). An HDR stream asked for
	 *  60 Hz as the screen opened, right as the scene's symbols flew in: they ran at half the rate of everything before them. */
	private var sceneKeepsRate = false
	private fun sceneRateDone()
	{
		if(!sceneKeepsRate) return
		sceneKeepsRate = false
		if(isFinishing || isDestroyed) return
		matchStreamDisplayRate(viewModel.connectInfo)
		voteDirectRate()
	}

	private var directVideoRate = 0f
	private fun voteDirectRate()
	{
		if(Build.VERSION.SDK_INT < 30 || sceneKeepsRate) return
		val surface = directSurface?.holder?.surface?.takeIf { it.isValid } ?: return
		runCatching { surface.setFrameRate(directVideoRate, android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
	}

	/** A Remote Play restart with new settings, between the two sessions, on a phone or tablet: the screen's rate for the
	 *  new stream, and the plain SurfaceView if it needs one now (HDR through the GL view came out washed out). A stream
	 *  that no longer needs it stays there until it's closed: only FSR and frame generation miss the GL view. */
	private fun prepareVideoForRestart(info: ConnectInfo)
	{
		if(isTv() || isFinishing || isDestroyed) return
		matchStreamDisplayRate(info)
		if(!directVideo && needsDirectVideo(info))
		{
			directVideo = true
			binding.surfaceView.onSurfaceReady = null
			viewModel.session.forgetSurface()
			attachDirectSurface(info)
		}
		else if(directVideo)
		{
			directVideoRate = directRateFor(info)
			voteDirectRate()
		}
	}

	/** [matchDisplayRefreshRate] for a stream's video (60 fps; exact 60 Hz for tablet HDR). */
	private fun matchStreamDisplayRate(info: ConnectInfo)
	{
		if(sceneKeepsRate) { keepFastestDisplayRate(); return }
		// frame generation shows twice the stream's frames: a mode at least that fast, else as usual
		if(frameGenActive(info) && requestFrameGenDisplayMode(frameGenDisplayRate(info))) return
		matchDisplayRefreshRate(info.videoProfile.maxFPS,
			preferExact = !isTv() && info.videoProfile.codec == com.metallic.chiaki.lib.Codec.CODEC_H265_HDR,
			fastest = !isTv() && info.lowLatency)
	}

	/** The screen's highest rate at this resolution, as Home asks for it. */
	private fun keepFastestDisplayRate()
	{
		runCatching {
			@Suppress("DEPRECATION")
			val display = (if(Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
			val current = display.mode
			val best = display.supportedModes
				.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
				.maxByOrNull { it.refreshRate } ?: return
			window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
		}
	}

	/** The slowest mode at this resolution with at least [rate] refreshes a second. False: the screen has none. */
	private fun requestFrameGenDisplayMode(rate: Float): Boolean = runCatching {
		@Suppress("DEPRECATION")
		val display = (if(Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return false
		val current = display.mode
		val best = display.supportedModes
			.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight && it.refreshRate > rate - 1f }
			.minByOrNull { it.refreshRate } ?: return false
		window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
		Log.i("FrameGen", "display mode ${best.modeId}, ${best.refreshRate} Hz")
		true
	}.getOrDefault(false)

	/** Moonlight's refresh-rate matching: the Mi TV defaults to 59.94 Hz, so a 60 fps stream has one frame too many
	 *  every ~17 s (a visible skip) and the frame-timeline pacer keeps drifting against vsync. Ask for the mode at the
	 *  current resolution whose refresh rate is an exact multiple of the stream's (60.000 over 59.94). Window-scoped:
	 *  the display goes back to its own mode when the stream activity closes. The TV re-syncs HDMI once (a short black
	 *  screen) during the connecting screen if the mode actually changes. */
	private fun matchDisplayRefreshRate(streamFps: Int, preferExact: Boolean = false, fastest: Boolean = false)
	{
		runCatching {
			@Suppress("DEPRECATION")
			val display = if(Build.VERSION.SDK_INT >= 30) display ?: return else windowManager.defaultDisplay
			val current = display.mode
			val fps = if(streamFps > 0) streamFps.toFloat() else 60f
			fun error(m: android.view.Display.Mode): Float {
				val k = Math.round(m.refreshRate / fps).coerceAtLeast(1)
				return Math.abs(m.refreshRate - fps * k) / k
			}
			fun exact(m: android.view.Display.Mode) = Math.abs(m.refreshRate - fps) < 0.01f
			// low latency mode: the fastest multiple (120 Hz), each frame waits half as long for its refresh
			if(fastest)
			{
				display.supportedModes
					.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight && error(it) < 0.01f }
					.maxByOrNull { it.refreshRate }
					?.let { m -> window.attributes = window.attributes.also { it.preferredDisplayModeId = m.modeId } }
				return
			}
			// already right (Home holds 60.000 Hz on a TV): this window still asks for it. Returning without a preference
			// left the stream window with none, so once Home went behind it the TV fell back to its 59.94 Hz default on the
			// connect screen, and this switched it back when the stream started: two mode changes, two black blinks
			if(if(preferExact) exact(current) else error(current) < 0.01f)
			{
				window.attributes = window.attributes.also { it.preferredDisplayModeId = current.modeId }
				return
			}
			val best = display.supportedModes
				.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
				.filter { if(preferExact) exact(it) else error(it) < 0.01f }
				.minByOrNull { Math.abs(it.refreshRate - fps) }
				?: return
			window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
			Log.w("StreamDisplayMode", "stream ${fps}fps: display ${current.refreshRate}Hz (mode ${current.modeId}) -> ${best.refreshRate}Hz (mode ${best.modeId})")
		}.onFailure { Log.w("StreamDisplayMode", "refresh-rate match failed: $it") }
	}

	/** Tell Android a game is being played (Moonlight's UiHelper.setGameModeStatus): uninterruptible while connected,
	 *  interruptible while connecting, none when the stream ends. Android 13+; some OEM builds throw, so swallow it. */
	private fun setGameState(mode: Int)
	{
		if(Build.VERSION.SDK_INT < 33) return
		runCatching {
			getSystemService(android.app.GameManager::class.java)?.setGameState(android.app.GameState(false, mode))
		}
	}

	/** Unmuted with the controller's button: the mic comes on even if the side menu had it off (its light says so), and the
	 *  side menu's switch follows. Android's permission first, if it was never given. */
	private fun unmuteFromPad()
	{
		lifecycleScope.launch {
			if(!com.metallic.chiaki.cloudpadui.data.MicPermission.ask(this@StreamActivity))
			{
				com.metallic.chiaki.cloudpadui.data.Notices.info("Microphone off", "Android doesn't allow it for this app",
					R.drawable.ic_microphone_off)
				return@launch
			}
			// muted again while Android was asking
			if(viewModel.session.padMicMuted) return@launch
			com.metallic.chiaki.cloudpadui.data.MicPermission.followButton(viewModel.preferences, true)
			viewModel.session.setMicrophoneEnabled(true)
			if(!connectScreenUp) com.metallic.chiaki.cloudpadui.data.Notices.info("Microphone on", "The console can hear you", R.drawable.ic_microphone)
		}
	}

	/** The side menu's Microphone switch, applied to this stream (Remote Play; asks for Android's permission first). */
	private fun switchMicrophone(on: Boolean)
	{
		// muted with the controller's button: its orange light is what counts, so the switch slides back
		if(on && viewModel.session.padMicMuted)
		{
			binding.root.postDelayed({
				if(viewModel.session.padMicMuted) com.metallic.chiaki.cloudpadui.data.MicPermission.followButton(viewModel.preferences, false)
			}, 350)
			com.metallic.chiaki.cloudpadui.data.Notices.info("Muted on the controller", "Press its mute button to unmute", R.drawable.ic_microphone_off)
			return
		}
		lifecycleScope.launch {
			if(on && !com.metallic.chiaki.cloudpadui.data.MicPermission.ask(this@StreamActivity))
			{
				Log.i("StreamActivity", "microphone: permission not given")
				return@launch
			}
			viewModel.session.setMicrophoneEnabled(on)
		}
	}

	private fun stateChanged(state: StreamState)
	{
		if(Build.VERSION.SDK_INT >= 33) setGameState(when(state) {
			is StreamStateConnected -> android.app.GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE
			is StreamStateConnecting -> android.app.GameState.MODE_GAMEPLAY_INTERRUPTIBLE
			else -> android.app.GameState.MODE_NONE
		})
		Log.i("StreamActivity", "stateChanged: $state pip=$isInPictureInPictureMode")
		updateProgressBarVisibility(state)
		if(state == StreamStateConnecting) cloudPadConsolePhase.intValue = 1
		if(state != StreamStateConnected)
		{
			firstPictureWait?.cancel()
			audioRouteRetryHandler.removeCallbacksAndMessages(null)
			audioRouteRetryGeneration++
		}

		when(state)
		{
			StreamStateConnected ->
			{
				revealWithFirstPicture()
				inUseRetries = 0
				everConnected = true
				// no 3D Audio notice at stream start: only when it's turned on (stream menu)
				if(viewModel.connectInfo.sessionType != com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
					cloudIdleTimeout.start()
				// a jack may have been detected before the native session existed
				viewModel.session.session?.setControllerAudioMirror(controllerJackMirror)
				if (connectedAtElapsedRealtime == 0L)
				{
					connectedAtElapsedRealtime = SystemClock.elapsedRealtime()
					connectedAtWallClockMs = System.currentTimeMillis()
					// last played from now: Home's reload on return comes before this screen's teardown writes the session
					viewModel.connectInfo.cloudGameProductId?.let { viewModel.preferences.markPlayed(it, connectedAtWallClockMs) }
					// the Recently Played widget's starting point for this game: PSN's numbers before this session
					viewModel.connectInfo.cloudGameName?.takeIf { it.isNotBlank() }?.let {
						com.metallic.chiaki.cloudpadui.data.PlayBaseline.sessionStarted(applicationContext, it)
					}
				}
				trophyUnlockWatcher?.start(lifecycleScope)
				// the Microphone switch is on but Android's permission was never given (nothing asked for it, so the mic stayed
				// off): asked now, then on
				if(viewModel.connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY &&
					viewModel.preferences.micEnabled && !com.metallic.chiaki.cloudpadui.data.MicPermission.granted(this))
					switchMicrophone(true)
				// Hands the BT bridge the PS5 flag so it knows whether to arm
				// the DualSense output-report path for this session. Like the
				// video profile below, re-applied on every connect so a Quick
				// Settings restart re-arms the path.
				controllerFeedbackManager.handleSessionConnected(viewModel.session.connectInfo.ps5)
				// Advertise immediately, then repeat after the title has had time to
				// create its pad-speaker mix. The generation and identity checks keep a
				// delayed callback from writing into a restarted/replaced native Session.
				audioRouteRetryHandler.removeCallbacksAndMessages(null)
				audioRouteRetryGeneration++
				val connectedSession = viewModel.session.session
				connectedSession?.let { session ->
					if(isSidebarPlayerTwoEnabled)
					{
						session.setControllerConnected(1, true)
						session.setControllerState(1, sidebarPlayerTwoState)
					}
					// a server is new on every connect, so the choice goes out each time, before the layout as in libchiaki-core
					if(viewModel.connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.LIBRARY_PSCLOUD && viewModel.preferences.cloudAudio3d)
						sendCloudAudio3d(true)
					startAudioRouteSequence(session, initial = true)
				}
				ensureBluetoothConnectPermission()

				// Re-applied on every connect, not just the first — a Quick Settings "Apply"
				// restart (see QuickSettingsPanel) can hand StreamSession a new videoProfile, and
				// this is the only place that profile drives the surface/sharpening shader's
				// notion of decode resolution. Idempotent when nothing changed.
				val videoProfile = viewModel.session.connectInfo.videoProfile
				binding.surfaceView.setVideoSize(videoProfile.width, videoProfile.height)
				adjustStreamViewAspect()
			}

			StreamStateConnecting ->
			{
			}

			StreamStateIdle ->
			{
				flushStreamTimeSegment()
			}

			is StreamStateQuit ->
			{
				flushStreamTimeSegment()
				// "Close stream" was pressed and its last frame is still being grabbed: the console ending the session
				// (going to rest mode) used to close the screen first, with no animation. The grab closes it
				if(closingWithDissolve)
					Log.i("StreamActivity", "Stream ended while closing with the dissolve: ${state.reason}")
				else if(!everConnected && !autoRetriedFirstConnect && !suppressQuitDialogForRestart &&
					state.reason.toString() == "Unknown Error in Stream Connection")
				{
					Log.i("StreamActivity", "First connection attempt failed with the known post-wake Takion-not-ready quirk — silently retrying once")
					autoRetriedFirstConnect = true
					reconnect()
				}
				// first connect and restarts alike: the console still holds the session it just closed. Retry quietly behind
				// the launch screen; the Reconnect dialog only once it still hasn't let go after RP_IN_USE_MAX_RETRIES
				else if(!suppressQuitDialogForRestart && inUseRetries < RP_IN_USE_MAX_RETRIES &&
					state.reason.toString() == "Remote Play on Console is already in use")
				{
					inUseRetries++
					Log.i("StreamActivity", "Console hasn't finished releasing the previous session yet — silent retry " +
						"$inUseRetries/$RP_IN_USE_MAX_RETRIES in ${RP_IN_USE_RETRY_DELAY_MS}ms")
					installCloudPadConnectionOverlay(reconnecting = true)
					reconnectRetryHandler.postDelayed({ reconnect() }, RP_IN_USE_RETRY_DELAY_MS)
				}
				else if(dialogContents != StreamQuitDialog && !suppressQuitDialogForRestart)
				{
					// already closing (Back while connecting): a dialog now only leaks its window, the log keeps the reason
					if(state.reason.isError && isFinishing)
						Log.w("StreamActivity", "Stream ended while closing: ${state.reason} ${state.reasonString.orEmpty()}")
					else if(state.reason.isError)
					{
						dialog?.dismiss()
						val reasonStr = state.reasonString
						dialogContents = StreamQuitDialog
						dialog = com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(this,
							message = getString(R.string.alert_message_session_quit, state.reason.toString())
								+ (if(reasonStr != null) "\n$reasonStr" else ""),
							primary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_reconnect)) { dialog = null; reconnect() },
							secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_quit_session)) { dialog = null; finish() },
							onCancel = { dialog = null; finish() })
					}
					// the console ended the stream: closes like "Close stream" does, unless no picture was up
					else if(everConnected && cloudPadWaitOverlay == null)
						closeWithDissolve()
					else
						finish()
				}
			}

			is StreamStateCreateError ->
			{
				flushStreamTimeSegment()
				if(isFinishing)
					Log.w("StreamActivity", "Stream failed to start while closing: ${state.error.errorCode}")
				else if(dialogContents != CreateErrorDialog && !suppressQuitDialogForRestart)
				{
					dialog?.dismiss()
					dialogContents = CreateErrorDialog
					dialog = com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(this,
						message = getString(R.string.alert_message_session_create_error, state.error.errorCode.toString()),
						primary = com.metallic.chiaki.cloudpadui.ui.DialogAction(getString(R.string.action_quit_session)) { dialog = null; finish() },
						onCancel = { dialog = null; finish() })
				}
			}

			is StreamStateLoginPinRequest ->
			{
				flushStreamTimeSegment()
				if(dialogContents != PinRequestDialog)
				{
					dialog?.dismiss()

					dialogContents = PinRequestDialog
					dialog = com.metallic.chiaki.cloudpadui.ui.showCloudPadPinDialog(this,
						message = getString(if(state.pinIncorrect) R.string.alert_message_login_pin_request_incorrect else R.string.alert_message_login_pin_request),
						connectLabel = getString(R.string.action_login_pin_connect),
						quitLabel = getString(R.string.action_quit_session),
						onSubmit = { pin -> dialog = null; viewModel.session.setLoginPin(pin) },
						onQuit = { dialog = null; finish() })
				}
			}

			is StreamStateMultiplayerPasscodeRequest ->
			{
				flushStreamTimeSegment()
				// new-style passcode popup (MultiplayerOverlay) instead of the legacy AlertDialog
				run {
					val slot = state.controllerId
					com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeName = multiplayerSlotNames[slot] ?: "Player ${slot + 1}"
					com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot = slot
				}
				if(false)
				{
					dialog?.dismiss()
					val view = layoutInflater.inflate(R.layout.dialog_login_pin, null)
					val pinEditText = view.findViewById<EditText>(R.id.pinEditText)
					pinEditText.filters = arrayOf(android.text.InputFilter.LengthFilter(4))
					val slot = state.controllerId
					val dialog = alertDialogBuilder()
						.setTitle(getString(R.string.multiplayer_passcode_title, slot + 1))
						.setMessage(R.string.multiplayer_passcode_message)
						.setView(view)
						.setPositiveButton(R.string.multiplayer_passcode_submit) { _, _ ->
							dialog = null
							val pin = pinEditText.text.toString()
							val result = viewModel.session.setMultiplayerPasscode(slot, pin)
							if(!result.isSuccess)
								Log.e("StreamActivity", "Invalid multiplayer passcode response: $result")
						}
						.setNegativeButton(android.R.string.cancel) { _, _ ->
							dialog = null
							viewModel.session.session?.setControllerConnected(slot, false)
						}
						.setOnCancelListener {
							dialog = null
							viewModel.session.session?.setControllerConnected(slot, false)
						}
						.create()
					dialogContents = MultiplayerPasscodeDialog
					dialog.show()
				}
			}
		}
	}

	private fun adjustTextureViewAspect(textureView: TextureView)
	{
		val trans = TextureViewTransform(viewModel.session.connectInfo.videoProfile, textureView)
		val resolution = trans.resolutionFor(currentDisplayMode)
		Matrix().also {
			textureView.getTransform(it)
			it.setScale(resolution.width / trans.viewWidth, resolution.height / trans.viewHeight)
			it.postTranslate((trans.viewWidth - resolution.width) * 0.5f, (trans.viewHeight - resolution.height) * 0.5f)
			textureView.setTransform(it)
		}
	}

	// "Console" PS-button mode: a tap goes to the console as a short press (once it's clear no second tap follows), a
	// hold is passed through as held (PS5: home), and a double tap opens the stream menu instead.
	private val psHandler = Handler(Looper.getMainLooper())
	private var psHeldToConsole = false
	private var psTapPending = false
	/** a double tap is opening the stream menu: done on the second press's release */
	private var psDoubleTapOpen = false
	private val psSendTap = Runnable { psTapPending = false; viewModel.input.pressPsButton() }
	private val psStartHold = Runnable { psHeldToConsole = true; viewModel.input.setPsButton(true) }

	/** The on-screen controller's PS button does what a real one does: the stream menu, or the console by the setting. */
	private fun onScreenPsButton(pressed: Boolean)
	{
		if(viewModel.preferences.psButtonConsoleMode &&
			viewModel.connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
			handlePsButtonConsoleMode(KeyEvent(if(pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_MODE))
		else if(!pressed) streamSidebar.toggle()
	}

	private fun handlePsButtonConsoleMode(event: KeyEvent)
	{
		// how long a released tap waits for a second one before going to the console: 300 ms, then 180 ms, were still
		// felt as lag on every single press; a quick double tap lands its second press within ~150 ms of the release
		val doubleTapMs = 150L
		val holdMs = 300L
		when(event.action)
		{
			KeyEvent.ACTION_DOWN -> {
				if(event.repeatCount > 0) return
				if(psTapPending)
				{
					// second tap: the stream menu, and the first tap never reaches the console. Opened on this press's
					// release, not here: opened on the press, its release went to the menu, which closes on a PS release
					psTapPending = false
					psHandler.removeCallbacks(psSendTap)
					psDoubleTapOpen = true
					return
				}
				psHandler.postDelayed(psStartHold, holdMs)
			}
			KeyEvent.ACTION_UP -> {
				psHandler.removeCallbacks(psStartHold)
				if(psDoubleTapOpen)
				{
					psDoubleTapOpen = false
					streamSidebar.toggle()
				}
				else if(psHeldToConsole)
				{
					psHeldToConsole = false
					viewModel.input.setPsButton(false)
				}
				else if(!streamSidebar.isShowing)
				{
					psTapPending = true
					psHandler.postDelayed(psSendTap, doubleTapMs)
				}
			}
		}
	}

	private fun adjustSurfaceViewAspect()
	{
		val videoProfile = viewModel.session.connectInfo.videoProfile
		binding.aspectRatioLayout.aspectRatio = videoProfile.width.toFloat() / videoProfile.height.toFloat()
		binding.aspectRatioLayout.mode = currentDisplayMode
	}

	private fun adjustStreamViewAspect() = adjustSurfaceViewAspect()

	override fun dispatchKeyEvent(event: KeyEvent): Boolean
	{
		// the stream menu open in this window (a TV): its keys, never the game's
		if(::streamSidebar.isInitialized) streamSidebar.dispatchKey(event)?.let { return it }
		val sent = com.metallic.chiaki.cloudpadui.data.PadInput.normalize(event)
		val claimed = dispatchStreamKeyEvent(sent)
		com.metallic.chiaki.cloudpadui.data.PadInput.logKey("stream", event, sent, claimed)
		return claimed
	}

	override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean
	{
		com.metallic.chiaki.cloudpadui.data.PadInput.logMotion("stream window", ev)
		if(::streamSidebar.isInitialized) streamSidebar.dispatchMotion(ev)?.let { return it }
		// PS + D-pad up/down (the DualSense's D-pad is a hat axis): that controller's headphone volume
		if(psHeldDevice != -1 && ev.deviceId == psHeldDevice && ev.isFromSource(InputDevice.SOURCE_JOYSTICK))
		{
			val hat = ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
			val dir = if(hat < -0.5f) 1 else if(hat > 0.5f) -1 else 0
			if(dir != 0 && dir != psChordHat) psChordVolume(ev.device, dir > 0)
			psChordHat = dir
			return true
		}
		return super.dispatchGenericMotionEvent(ev)
	}

	/** The controller whose PS button is held (-1 = none), for the PS + D-pad headphone volume chord. */
	private var psHeldDevice = -1
	/** The chord was used during this PS press: its release doesn't open the stream menu. */
	private var psChordUsed = false
	private var psChordHat = 0

	/** PS + D-pad up/down: [device]'s headphone-jack volume one step up or down, with the volume pop-up. */
	private fun psChordVolume(device: InputDevice?, raise: Boolean)
	{
		psChordUsed = true
		val address = device?.let { DualSenseAddresses.of(this, it) } ?: playerOneAddress()
		val current = viewModel.preferences.padHeadphoneVolume(address)
		val next = (current + if(raise) HEADPHONE_VOLUME_STEP else -HEADPHONE_VOLUME_STEP).coerceIn(0, 100)
		if(next != current) setPadHeadphoneVolume(address, next)
		com.metallic.chiaki.cloudpadui.ui.VolumeHud.show(next)
	}

	private fun dispatchStreamKeyEvent(event: KeyEvent): Boolean
	{
		// a real press only: a resting DualSense sent "key 0" (KEYCODE_UNKNOWN) every ~50 ms, which kept resetting the
		// idle timer - it never ran out, not even the 1-minute Debug test
		if(event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_UNKNOWN)
			cloudIdleTimeout.noteInput()
		// A cloud launch before its stream is up: the PS button must not open the stream menu over the launch scene.
		// While the server is still being allocated there is no session at all, so keys belong to the scene, not the
		// game: unclaimed, Circle falls back to Back there and cancels (game input claimed it, so it couldn't)
		if(pendingCloudGame != null && !everConnected)
		{
			if(event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) return true
			if(cloudLaunchAllocating) return super.dispatchKeyEvent(event)
		}
		// A Remote Play console still connecting (its connect screen up, nothing streamed yet): Circle cancels, as the
		// scene's Cancel and the tablet's back gesture do. It was taken as game input, so only touch could cancel. The PS
		// button waits for the stream, as on cloud (it opened the stream menu over the connect screen)
		if(cloudPadWaitOverlay != null && !everConnected && pendingCloudGame == null)
		{
			if(event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) return true
			if(event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK)
			{
				if(event.action == KeyEvent.ACTION_UP && !event.isCanceled)
				{
					Log.i("StreamActivity", "Circle: cancelling the connection")
					cloudPadCancelConnect.value = true
				}
				return true
			}
		}
		// The PS/Home button is the consistent sidebar gesture used by the new Home
		// UI. Claim it here too, but only on key-up so a long press cannot rapidly
		// open and close the panel or leak a PS press into the streamed game.
		if(event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE)
		{
			if(event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
			{
				// no PS + D-pad volume chord any more: holding PS that long (~10 s) switches the DualSense off. psHeldDevice
				// stays -1, so the chord paths below never fire
				psChordUsed = false; psChordHat = 0
			}
			else if(event.action == KeyEvent.ACTION_UP)
			{
				psHeldDevice = -1
				// PS + D-pad changed the volume: letting go of PS doesn't open the menu
				if(psChordUsed) { psChordUsed = false; return true }
			}
			// "PS button while streaming: Console" is for Remote Play; on cloud the PS button always opens the menu
			if(viewModel.preferences.psButtonConsoleMode &&
				viewModel.connectInfo.sessionType == com.metallic.chiaki.lib.StreamSessionType.REMOTE_PLAY)
				handlePsButtonConsoleMode(event)
			else if(event.action == KeyEvent.ACTION_UP)
				streamSidebar.toggle()
			return true
		}
		// PS + D-pad up/down as key events (pads that send the D-pad as keys): the headphone volume chord, kept from the game
		if(psHeldDevice != -1 && event.deviceId == psHeldDevice &&
			(event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN))
		{
			if(event.action == KeyEvent.ACTION_DOWN) psChordVolume(event.device, event.keyCode == KeyEvent.KEYCODE_DPAD_UP)
			return true
		}
		// DualSense handling runs FIRST: the volume-key intercept only claims
		// VOLUME_UP/DOWN while the controller jack is active, and
		// noteInputDevice has to see every event before any of the early
		// returns below can swallow it.
		//
		// While the controller's jack is in use, the hardware volume keys drive
		// the DualSense headphone output rather than phone volume. Consumed in
		// both ACTION_DOWN and ACTION_UP so the system volume UI never appears.
		when(event.keyCode)
		{
			KeyEvent.KEYCODE_VOLUME_UP,
			KeyEvent.KEYCODE_VOLUME_DOWN -> {
				if(dualSenseJackAudioActive)
				{
					if(event.action == KeyEvent.ACTION_DOWN)
						adjustDualSenseHeadphoneVolume(event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
					return true
				}
			}
		}
		controllerFeedbackManager.noteInputDevice(event.device)

		// The multiplayer passcode popup (Compose overlay) takes the D-pad / buttons while it is open.
		if(com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.passcodeSlot != null)
			return super.dispatchKeyEvent(event)

		moveModeConfirmButton()?.let { button ->
			if(handleMoveModeKeyEvent(event, button)) return true
			return super.dispatchKeyEvent(event)
		}
		if(menuTipTakes(event)) return true
		return streamInputForDevice(event.device)?.dispatchKeyEvent(event) == true || super.dispatchKeyEvent(event)
	}

	override fun onGenericMotionEvent(event: MotionEvent): Boolean
	{
		com.metallic.chiaki.cloudpadui.data.PadInput.logMotion("stream handler", event)
		if(isDeliberateMotion(event)) cloudIdleTimeout.noteInput()
		// Before any early return below, so the feedback manager always sees the device.
		controllerFeedbackManager.noteInputDevice(event.device)

		// Cheap re-scan: picks up a controller that connected mid-session, since
		// the IMU can only be attached once the device exists.
		if(!viewModel.input.isControllerMotionActive)
			viewModel.input.refreshControllerMotion()
		// The DualSense touchpad is a separate input device and arrives here as a
		// generic motion event, not a screen touch.
		if(viewModel.input.onTouchpadMotionEvent(event))
			return true

		// Repositioning in both move modes is done entirely via touch drag, never a HAT-axis
		// joystick — so a HAT motion reaching here has nothing valid to do. Swallowed outright
		// (not forwarded to super) for the same reason handleMoveModeKeyEvent swallows D-pad
		// UP/DOWN/LEFT/RIGHT: letting it through would run Android's ordinary focus search, which
		// finds the on-screen control buttons/joysticks underneath as real focusable Views
		// (confirmed on-device) instead of leaving focus on the sole Save/Done button.
		if(moveModeConfirmButton() != null)
			return true
		return streamInputForDevice(event.device)?.onGenericMotionEvent(event) == true || super.onGenericMotionEvent(event)
	}

	private fun streamInputForDevice(device: InputDevice?): StreamInput?
	{
		if(device == null)
			return viewModel.input
		// a TV remote isn't a player: its keys go to player 1's input but it never takes a slot
		if(!com.metallic.chiaki.cloudpadui.data.Gamepads.isController(device))
			return viewModel.input

		val existingSlot = multiplayerDeviceSlots[device.id]
		if(existingSlot != null)
			return if(existingSlot == 0) viewModel.input else multiplayerInputs[existingSlot]

		val cooldownUntil = multiplayerJoinCooldown[device.id]
		if(cooldownUntil != null && android.os.SystemClock.uptimeMillis() < cooldownUntil)
			return null

		val usedSlots = multiplayerDeviceSlots.values.toMutableSet().apply {
			if(isSidebarPlayerTwoEnabled) add(1)
			if(com.metallic.chiaki.dualsense.DualSenseUsb.holds) add(0)   // the wired pad is player 1
		}
		// Who owns this controller (new UI "Who's playing?"). The main account plays in slot 0; any other saved
		// account joins the next free slot with ITS OWN account id (0x0068). A controller with another account
		// only takes slot 0 when no other connected controller belongs to the main account.
		val accounts = com.metallic.chiaki.cloudpadui.data.Accounts
		val owner = accounts.accountFor(device.descriptor.orEmpty())
		val ownerIsGuest = owner != null && !accounts.isMain(owner)
		val mainHasAnotherPad = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.any { d ->
			d.id != device.id && com.metallic.chiaki.cloudpadui.data.Gamepads.isController(d) &&
				accounts.accountFor(d.descriptor.orEmpty()).let { it == null || accounts.isMain(it) }
		}
		// Slot 0 belongs to the app's player-1 controller (main account, else the first one), never to whichever pad
		// happened to send the first event (stick drift on the second pad used to grab slot 0 and control player 1).
		val playerOne = playerOneDeviceId()
		val slot = when
		{
			playerOne != null && device.id == playerOne && 0 !in usedSlots -> 0
			playerOne != null -> (1 until 4).firstOrNull { it !in usedSlots } ?: return null
			ownerIsGuest && (mainHasAnotherPad || 0 in usedSlots) -> (1 until 4).firstOrNull { it !in usedSlots } ?: return null
			else -> (0 until 4).firstOrNull { it !in usedSlots } ?: return null
		}
		multiplayerDeviceSlots[device.id] = slot
		multiplayerSlotNames[slot] = owner?.onlineId ?: "Player ${slot + 1}"
		controllerFeedbackManager.assignPlayerSlot(device, slot)
		if(slot > 0)
		{
			val accountBytes = owner?.takeIf { ownerIsGuest }?.accountIdB64
				?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }.getOrNull() }
				?.takeIf { it.size == 8 }
			viewModel.session.session?.setMultiplayerAccount(slot, accountBytes)
		}
		if(slot == 0)
		{
			Log.i("StreamActivity", "Multiplayer: ${device.name} (${device.id}) assigned controller slot 0")
			return viewModel.input
		}

		val connectResult = viewModel.session.session?.setControllerConnected(slot, true)
		if(connectResult != null && !connectResult.isSuccess)
		{
			multiplayerDeviceSlots.remove(device.id)
			multiplayerSlotNames.remove(slot)
			Log.e("StreamActivity", "Multiplayer: could not start join for ${device.name} in slot $slot: $connectResult")
			return null
		}
		val input = StreamInput(this, viewModel.input.preferences, viewModel.input.isRemotePlay)
		input.controllerStateChangedCallback = { state ->
			viewModel.session.session?.setControllerState(slot, state)
		}
		multiplayerInputs[slot] = input
		Log.i("StreamActivity", "Multiplayer: ${device.name} (${device.id}) joined controller slot $slot")
		// Cloud announces the numeric Takion slot immediately; authenticated seat binding, when
		// available, is handled separately from CONTROLLERCONNECTION.
		if(!viewModel.input.isRemotePlay)
			com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.showBanner(
				com.metallic.chiaki.cloudpadui.ui.MultiplayerUi.joinResultText(multiplayerSlotNames[slot] ?: "Player ${slot + 1}", slot + 1, 0))
		return input
	}

	/** The controller that plays as player 1: Home's choice (InputGate), else the main account's pad, else the lowest id. */
	private fun playerOneDeviceId(): Int?
	{
		val pads = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }
			.filter { com.metallic.chiaki.cloudpadui.data.Gamepads.isController(it) }
		com.metallic.chiaki.cloudpadui.data.InputGate.playerOneDeviceId?.takeIf { id -> pads.any { it.id == id } }?.let { return it }
		val accounts = com.metallic.chiaki.cloudpadui.data.Accounts
		return (pads.firstOrNull { d -> accounts.accountFor(d.descriptor.orEmpty())?.let { accounts.isMain(it) } == true }
			?: pads.minByOrNull { it.id })?.id
	}

	/** Reserves Takion controller slot 1 for the in-stream test controls. */
	fun setSidebarPlayerTwoEnabled(enabled: Boolean): Boolean
	{
		if(enabled && multiplayerDeviceSlots.values.any { it == 1 })
		{
			Log.w("StreamActivity", "Player 2 sidebar controls cannot reserve slot 1 while a physical controller owns it")
			return false
		}
		if(isSidebarPlayerTwoEnabled == enabled)
			return true
		isSidebarPlayerTwoEnabled = enabled
		sidebarPlayerTwoHandler.removeCallbacksAndMessages(null)
		sidebarPlayerTwoState = ControllerState()
		viewModel.session.session?.let { session ->
			if(enabled)
			{
				val result = session.setControllerConnected(1, true)
				if(!result.isSuccess)
				{
					isSidebarPlayerTwoEnabled = false
					Log.e("StreamActivity", "Player 2 join could not be started: $result")
					return false
				}
				session.setControllerState(1, sidebarPlayerTwoState)
			}
			else
			{
				session.setControllerState(1, sidebarPlayerTwoState)
				session.setControllerConnected(1, false)
			}
		}
		Log.i("StreamActivity", "Player 2 sidebar controls ${if(enabled) "enabled" else "disabled"}")
		return true
	}

	/** Emits a short press and release on controller slot 1. */
	fun pulseSidebarPlayerTwoButton(buttonMask: UInt)
	{
		if(!isSidebarPlayerTwoEnabled)
			return
		sidebarPlayerTwoHandler.removeCallbacksAndMessages(null)
		sidebarPlayerTwoState = ControllerState(buttons = buttonMask)
		viewModel.session.session?.setControllerState(1, sidebarPlayerTwoState)
		sidebarPlayerTwoHandler.postDelayed({
			if(isSidebarPlayerTwoEnabled)
			{
				sidebarPlayerTwoState = ControllerState()
				viewModel.session.session?.setControllerState(1, sidebarPlayerTwoState)
			}
		}, 120L)
	}

	/** The sole focusable target while either the on-screen-controls "move a control" mode or the
	 *  Performance Overlay's "Move Overlay" mode is active — see [startOverlayMoveMode] and
	 *  [DefaultTouchControlsFragment.startMoveMode]. Null outside of both. */
	private fun moveModeConfirmButton(): View? =
		overlayMoveDoneButton ?: defaultTouchControlsFragment?.moveModeConfirmButton

	/** D-pad handling for whichever move mode is active (see [moveModeConfirmButton]) — swallows
	 *  directional navigation outright rather than letting Android's focus search run, since the
	 *  on-screen control buttons/joysticks underneath are still real focusable Views the rest of
	 *  the time and would otherwise steal focus away from [button] (confirmed on-device: without
	 *  this, pressing a direction after Save/Done first gets focus moves it onto those instead —
	 *  move mode should only ever let you reach the one confirm button). BUTTON_A is this app's
	 *  controller confirm key (not DPAD_CENTER — matches
	 *  [QuickSettingsPanel.handleTouchControlsCustomizationKeyEvent]'s same translation), performing
	 *  [button]'s click directly rather than relying on default View key handling. Also
	 *  re-establishes focus on [button] if something else already stole it before this runs. */
	private fun handleMoveModeKeyEvent(event: KeyEvent, button: View): Boolean
	{
		if(currentFocus !== button)
			button.requestFocus()
		return when(event.keyCode)
		{
			KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
			KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
			KeyEvent.KEYCODE_BUTTON_A ->
			{
				if(event.action == KeyEvent.ACTION_UP) button.performClick()
				true
			}
			else -> false
		}
	}

	/**
	 * Some devices deliver the controller's touchpad through the touch pipeline
	 * (SOURCE_MOUSE) rather than as a generic motion event, so it is checked in
	 * both places. onTouchpadMotionEvent ignores anything that isn't a
	 * controller touchpad, so real screen touches fall through untouched.
	 */
	/** A stick or trigger actually pushed (past 25 %) or the D-pad, for the idle timer: a resting pad's sticks jitter by
	 *  a hair and sent motion events all the time. */
	private fun isDeliberateMotion(event: MotionEvent): Boolean
	{
		val axes = intArrayOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
			MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS,
			MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y)
		return axes.any { kotlin.math.abs(event.getAxisValue(it)) > 0.25f }
	}

	override fun dispatchTouchEvent(event: MotionEvent): Boolean
	{
		if(event.actionMasked == MotionEvent.ACTION_DOWN) cloudIdleTimeout.noteInput()
		// the stream menu open in this window: touches are the menu's
		if(::streamSidebar.isInitialized && streamSidebar.isInWindow) return super.dispatchTouchEvent(event)
		if(viewModel.input.onTouchpadMotionEvent(event))
			return true
		return super.dispatchTouchEvent(event)
	}

	/**
	 * Touchpad events once the pointer is captured.
	 *
	 * Without capture, Android treats the DualSense touchpad as a system mouse:
	 * it drives the on-screen cursor and the app never sees the events at all
	 * (confirmed on-device -- only SOURCE_JOYSTICK events from the gamepad
	 * device arrived, never anything from the separate touchpad device). Capture
	 * redirects them here instead, which also removes the stray cursor.
	 */
	/**
	 * Grabs the pointer so the controller touchpad reaches the app rather than
	 * moving a cursor. Requires API 26, a focused window and a focusable view.
	 */
	private fun requestTouchpadCapture()
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
			return
		if(!hasWindowFocus())
			return
		val root = binding.root
		root.isFocusable = true
		root.isFocusableInTouchMode = true
		root.post {
			if(hasWindowFocus() && !root.hasPointerCapture())
			{
				root.requestFocus()
				root.requestPointerCapture()
			}
		}
	}

	private fun releaseTouchpadCapture()
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
			return
		if(binding.root.hasPointerCapture())
			binding.root.releasePointerCapture()
	}

}

enum class TransformMode
{
	FIT,
	STRETCH,
	ZOOM
}

class TextureViewTransform(private val videoProfile: ConnectVideoProfile, private val textureView: TextureView)
{
	private val contentWidth : Float get() = videoProfile.width.toFloat()
	private val contentHeight : Float get() = videoProfile.height.toFloat()
	val viewWidth : Float get() = textureView.width.toFloat()
	val viewHeight : Float get() = textureView.height.toFloat()
	private val contentAspect : Float get() =  contentHeight / contentWidth

	fun resolutionFor(mode: TransformMode): Resolution
		= when(mode)
		{
			TransformMode.STRETCH -> strechedResolution
			TransformMode.ZOOM -> zoomedResolution
			TransformMode.FIT -> normalResolution
		}

	private val strechedResolution get() = Resolution(viewWidth, viewHeight)

	private val zoomedResolution get() =
		if(viewHeight > viewWidth * contentAspect)
		{
			val zoomFactor = viewHeight / contentHeight
			Resolution(contentWidth * zoomFactor, viewHeight)
		}
		else
		{
			val zoomFactor = viewWidth / contentWidth
			Resolution(viewWidth, contentHeight * zoomFactor)
		}

	private val normalResolution get() =
		if(viewHeight > viewWidth * contentAspect)
			Resolution(viewWidth, viewWidth * contentAspect)
		else
			Resolution(viewHeight / contentAspect, viewHeight)
}


data class Resolution(val width: Float, val height: Float)
