// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.app.Application
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metallic.chiaki.cloudplay.CloudConnectInfoBuilder
import com.metallic.chiaki.cloudplay.api.CloudStreamingBackend
import com.metallic.chiaki.common.LogManager
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.*
import com.metallic.chiaki.session.StreamInput
import com.metallic.chiaki.session.StreamSession
import com.metallic.chiaki.session.StreamStateConnected
import io.reactivex.Observable
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import com.pylux.stream.R
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

data class OverlayData(
	val metrics: SessionMetrics,
	val jitter: Double,
	val smoothedPing: Double,
	val header: String,
	val fpsHistory: List<Float>,
	val adaptiveFramePacingEnabled: Boolean
)

/** State of an in-stream settings-driven session restart (Quick Settings panel's Apply button).
 *  Only covers the pre-reconnect phase, which looks different per session type: for Cloud Play
 *  it's the server-side Gaikai re-allocation (can take a while, reports progress via InProgress's
 *  message); for Remote Play there's no allocation step, but it's still held InProgress for the
 *  brief window where tearing down the old session synchronously fires a QuitEvent that would
 *  otherwise be indistinguishable from a real disconnect (see both
 *  [StreamViewModel.restartRemotePlaySession] and [StreamSession.restartWithNewConnectInfo]'s
 *  doc comments). Once a new [ConnectInfo] is actually handed to
 *  [StreamSession.restartWithNewConnectInfo], this goes back to [Idle] and the ordinary
 *  [com.metallic.chiaki.session.StreamState] machinery (Connecting/Connected/error) takes over,
 *  reusing the same dialogs StreamActivity already shows for any other connection failure. */
sealed class SessionRestartState
{
	object Idle: SessionRestartState()
	data class InProgress(val message: String): SessionRestartState()
	data class Failed(val message: String): SessionRestartState()
}

/** Cloud launch as one screen: the server allocation the stream screen runs behind its launch scene
 *  ([StreamViewModel.allocatePendingCloud]). */
sealed class PendingCloudState
{
	data class Allocating(val status: String?): PendingCloudState()
	/** the server details are in the session: it may be started */
	object Ready: PendingCloudState()
	data class Failed(val message: String): PendingCloudState()
	/** a PS5 game while PS5 cloud streaming is down (Ps5Cloud): nothing was requested */
	object Ps5Unavailable: PendingCloudState()
}

class StreamViewModel(
	val application: Application,
	initialConnectInfo: ConnectInfo
) : ViewModel() {

	val preferences = Preferences(application)
	val logManager = LogManager(application)
	val input = StreamInput(application, preferences, isRemotePlay = initialConnectInfo.cloudSessionId.isNullOrBlank())
	val session = StreamSession(initialConnectInfo, logManager, preferences.logVerbose, input)
	/** The session's current connection: a cloud launch's server details replace its pending placeholder
	 *  ([allocatePendingCloud]) and a settings restart swaps in a new server, so it is read from the session. */
	val connectInfo: ConnectInfo get() = session.connectInfo

	private var _onScreenControlsEnabled = MutableLiveData(preferences.onScreenControlsEnabled)
	val onScreenControlsEnabled: LiveData<Boolean> get() = _onScreenControlsEnabled

	private var _touchpadOnlyEnabled = MutableLiveData(preferences.touchpadOnlyEnabled)
	val touchpadOnlyEnabled: LiveData<Boolean> get() = _touchpadOnlyEnabled

	private var _showPerformanceOverlay = MutableLiveData(preferences.showPerformanceOverlay)
	val showPerformanceOverlay: LiveData<Boolean> get() = _showPerformanceOverlay

	private var _overlayData = MutableLiveData<OverlayData>()
	val overlayData: LiveData<OverlayData> get() = _overlayData

	private var _sessionRestartState = MutableLiveData<SessionRestartState>(SessionRestartState.Idle)
	val sessionRestartState: LiveData<SessionRestartState> get() = _sessionRestartState

	private var metricsDisposable: Disposable? = null

	private val rttSamples = ArrayDeque<Double>()
	private val fpsHistory = ArrayDeque<Float>()

	private val maxRttSamples = 30
	private val maxFpsHistory = 60

	// The console/server only reports RTT when it feels like sending a new CONNECTIONQUALITY
	// message — not necessarily every poll tick — so the raw per-second value can hold stale then
	// jump, reading as "all over the place" next to other apps' more tightly-smoothed ping. A
	// short rolling average (much shorter than maxRttSamples' 30s jitter window, which needs to
	// span a longer period to mean anything as a stability stat) smooths that out while staying
	// responsive to real changes.
	private val pingDisplayWindow = 3

	// built per poll: a cloud launch learns its server only after the screen opened
	private val header: String get() = buildString {
		val isCloud = !connectInfo.cloudSessionId.isNullOrBlank()

		if (isCloud) {
			val serviceLabel = if (connectInfo.serviceType == "pscloud") {
				"Cloud Play"
			} else {
				"PS Now"
			}

			val server = connectInfo.host.ifBlank { "Cloud" }
			append("$serviceLabel • $server")
		} else {
			val consoleLabel = if (connectInfo.ps5) "PS5" else "PS4"
			append("Remote Play • $consoleLabel")
		}
	}

	private fun startMetricsPolling() {
		stopMetricsPolling()

		rttSamples.clear()
		fpsHistory.clear()

		metricsDisposable = Observable.interval(1, TimeUnit.SECONDS)
			.observeOn(AndroidSchedulers.mainThread())
			.subscribe {
				session.session?.getMetrics()?.let { metrics ->
					rttSamples.addLast(metrics.ping)

					if (rttSamples.size > maxRttSamples) {
						rttSamples.removeFirst()
					}

					val jitter = computeJitter()
					val smoothedPing = rttSamples.takeLast(pingDisplayWindow).average()

					fpsHistory.addLast(metrics.fps)

					if (fpsHistory.size > maxFpsHistory) {
						fpsHistory.removeFirst()
					}

					_overlayData.postValue(
						OverlayData(
							metrics = metrics,
							jitter = jitter,
							smoothedPing = smoothedPing,
							header = header,
							fpsHistory = fpsHistory.toList(),
							// session.connectInfo (not preferences directly) so this only flips once
							// a restart has actually swapped in the new session — not the instant a
							// pending Quick Settings change is applied. See
							// StreamSession.restartWithNewConnectInfo, which reassigns connectInfo
							// right before the new session is actually created.
							adaptiveFramePacingEnabled = session.connectInfo.adaptiveFramePacingEnabled
						)
					)
				}
			}
	}

	private fun computeJitter(): Double {
		if (rttSamples.size < 2) return 0.0

		val mean = rttSamples.average()
		val variance = rttSamples
			.map { (it - mean) * (it - mean) }
			.average()

		return sqrt(variance)
	}

	private fun stopMetricsPolling() {
		metricsDisposable?.dispose()
		metricsDisposable = null
	}

	init {
		session.state.observeForever { state ->
			if (state is StreamStateConnected) {
				startMetricsPolling()
			}
		}
	}

	private val _pendingCloud = MutableLiveData<PendingCloudState?>(null)
	val pendingCloud: LiveData<PendingCloudState?> get() = _pendingCloud
	private val pendingCloudCancelled = java.util.concurrent.atomic.AtomicBoolean(false)

	/** Cloud launch as one screen: allocates [game]'s server the same way Home's launch scene did ([CloudLauncher]: PS
	 *  Plus claim, Sony's steps / queue as status text, a one-sentence failure), then puts the server details into the
	 *  session before anything starts it. Once per view model, so a recreated screen picks up the same allocation;
	 *  closing the screen cancels it. */
	fun allocatePendingCloud(game: com.metallic.chiaki.cloudplay.model.CloudGame) {
		if (_pendingCloud.value != null) return
		if (!com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(game.platform)) {
			_pendingCloud.value = PendingCloudState.Allocating(null)
			viewModelScope.launch {
				kotlinx.coroutines.delay(com.metallic.chiaki.cloudpadui.data.Ps5Cloud.UNAVAILABLE_AFTER_MS)
				_pendingCloud.value = PendingCloudState.Ps5Unavailable
			}
			return
		}
		_pendingCloud.value = PendingCloudState.Allocating("Requesting a cloud server…")
		viewModelScope.launch {
			val result = com.metallic.chiaki.cloudpadui.data.CloudLauncher.allocate(application, game,
				onProgress = { status -> _pendingCloud.postValue(PendingCloudState.Allocating(status)) },
				isCancelled = { pendingCloudCancelled.get() })
			if (pendingCloudCancelled.get()) return@launch
			// postValue like the progress above, not value: a progress update still queued would otherwise land after
			// Ready / Failed and replace it (a recreated screen would then never see the result)
			result.onSuccess { info ->
				_pendingCloud.postValue(if (session.completePendingConnectInfo(info)) PendingCloudState.Ready
					else PendingCloudState.Failed("Error: no server details"))
			}.onFailure { e ->
				_pendingCloud.postValue(PendingCloudState.Failed(
					(e as? com.metallic.chiaki.cloudpadui.data.CloudLauncher.Failure)?.userMessage
						?: "Error"))
			}
		}
	}

	override fun onCleared() {
		super.onCleared()
		pendingCloudCancelled.set(true)
		stopMetricsPolling()
		// release() rather than shutdown(): it calls shutdown() itself and ALSO
		// quits the DualSense BT and haptics dispatch threads, which shutdown()
		// deliberately leaves alive so a paused session can resume.
		// close() is a separate upstream concern (the background drain surface),
		// so it still has to be called.
		session.release()
		session.close()
	}

	fun setOnScreenControlsEnabled(enabled: Boolean) {
		preferences.onScreenControlsEnabled = enabled
		_onScreenControlsEnabled.value = enabled
	}

	fun setTouchpadOnlyEnabled(enabled: Boolean) {
		preferences.touchpadOnlyEnabled = enabled
		_touchpadOnlyEnabled.value = enabled
	}

	fun setShowPerformanceOverlay(show: Boolean) {
		preferences.showPerformanceOverlay = show
		_showPerformanceOverlay.value = show
	}

	/** Remote Play only. The console-identifying fields (host, registKey, PSN account/DUID) never
	 *  change mid-session — only the video profile does, built fresh from whatever Resolution/
	 *  FPS/Bitrate/Codec are currently in [preferences] (the Quick Settings rows already write
	 *  straight through on every change, same as every other row in that panel). Unlike Cloud
	 *  Play there's no separate allocation step to await here — but for a PSN connection (as
	 *  opposed to a direct-IP LAN one), StreamSession.resume() still has to redo the full
	 *  holepunch handshake from scratch to get a fresh NAT-punched session before it can even
	 *  start reconnecting, since the video profile is only ever sent once, in the same initial
	 *  handshake that creates the native Session. So this can take as long as the original
	 *  connection did — StreamSession.state's usual Connecting phase (already surfaced by both
	 *  StreamActivity's spinner and the Quick Settings panel's status text) is the only progress
	 *  signal for that, same as any other PSN reconnect.
	 *
	 *  Also stands sessionRestartState up around the call — not for progress reporting like
	 *  Cloud Play uses it for (there's no allocation step here to report on), but because
	 *  StreamSession.restartWithNewConnectInfo's teardown of the *old* session synchronously
	 *  fires a QuitEvent on it, and sessionRestartState being InProgress is exactly what
	 *  StreamActivity's suppressQuitDialogForRestart checks to recognize that as an expected
	 *  side effect of this restart rather than a real disconnect. See both of those doc comments
	 *  for the full story (a real, on-device crash without this). */
	/** [beforeResume]: on the main thread once the old session is gone, before the new one starts */
	fun restartRemotePlaySession(beforeResume: (ConnectInfo) -> Unit = {}) {
		_sessionRestartState.value = SessionRestartState.InProgress(application.getString(R.string.quick_settings_session_restarting))
		val newConnectInfo = session.connectInfo.copy(
			videoProfile = preferences.videoProfile,
			adaptiveFramePacingEnabled = preferences.adaptiveFramePacingEnabled && !preferences.remotePlayLowLatency,
			lowLatency = preferences.remotePlayLowLatency
		)
		session.restartWithNewConnectInfo(newConnectInfo, onResuming = {
			_sessionRestartState.value = SessionRestartState.Idle
			beforeResume(newConnectInfo)
		})
	}

	/** Cloud Play only (PS Now Catalog / PS Cloud Library). Resolution/bitrate/datacenter are
	 *  baked server-side into the allocated session's launch spec, so picking up a change means
	 *  re-running the Gaikai allocation flow for a brand new session — there's no "modify in
	 *  place" API. Deliberately allocates the new session *before* touching the current one:
	 *  the old stream keeps running untouched until a replacement is actually ready, so a failed
	 *  allocation (bad network, game no longer streamable, etc.) just reports an error rather
	 *  than leaving the user disconnected. */
	fun restartCloudSession() {
		val serviceType = connectInfo.serviceType
		val gameIdentifier = connectInfo.cloudGameIdentifier
		if(serviceType == null || gameIdentifier == null) {
			_sessionRestartState.value = SessionRestartState.Failed(application.getString(R.string.stream_restart_error_missing_cloud_session_info))
			return
		}
		_sessionRestartState.value = SessionRestartState.InProgress(application.getString(R.string.stream_restart_preparing))
		viewModelScope.launch {
			val backend = CloudStreamingBackend(application, preferences)
			val result = backend.startCompleteCloudSession(
				serviceType = serviceType,
				gameIdentifier = gameIdentifier,
				gameName = connectInfo.cloudGameName ?: "",
				npssoToken = preferences.getNpssoToken(),
				ownedEntitlementId = connectInfo.cloudOwnedEntitlementId ?: "",
				ownedPlatform = connectInfo.cloudGamePlatform ?: "",
				onProgress = { message -> _sessionRestartState.postValue(SessionRestartState.InProgress(message)) }
			)
			result.onSuccess { cloudStreamSession ->
				val newConnectInfo = CloudConnectInfoBuilder.build(
					cloudStreamSession, preferences, gameIdentifier, connectInfo.cloudGameProductId
				)
				_sessionRestartState.value = SessionRestartState.Idle
				session.restartWithNewConnectInfo(newConnectInfo)
			}
			result.onFailure { error ->
				_sessionRestartState.value = SessionRestartState.Failed(error.message ?: application.getString(R.string.stream_restart_error_apply_settings_failed))
			}
		}
	}

	/** Called once the Quick Settings panel has shown the user a [SessionRestartState.Failed]
	 *  message, so it doesn't linger and get re-shown (e.g. to a freshly-attached observer). */
	fun acknowledgeSessionRestartFailure() {
		if(_sessionRestartState.value is SessionRestartState.Failed)
			_sessionRestartState.value = SessionRestartState.Idle
	}
}
