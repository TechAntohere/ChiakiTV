// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.util.Log
import androidx.annotation.StringRes
import androidx.preference.PreferenceManager
import com.metallic.chiaki.cloudplay.model.GamePlaytimeStats
import com.metallic.chiaki.cloudplay.repository.CloudGameRepository
import com.pylux.stream.R
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset
import com.metallic.chiaki.touchcontrols.TouchControl
import com.metallic.chiaki.touchcontrols.TouchControlStyle
import io.reactivex.Observable
import io.reactivex.subjects.BehaviorSubject
import kotlin.math.max
import kotlin.math.min

class Preferences(context: Context)
{
	private val tokenManager: SecureTokenManager = SecureTokenManager(context)
	
	enum class Resolution(val value: String, @StringRes val title: Int, val preset: VideoResolutionPreset)
	{
		RES_360P("360p", R.string.preferences_resolution_title_360p, VideoResolutionPreset.RES_360P),
		RES_540P("540p", R.string.preferences_resolution_title_540p, VideoResolutionPreset.RES_540P),
		RES_720P("720p", R.string.preferences_resolution_title_720p, VideoResolutionPreset.RES_720P),
		RES_1080P("1080p", R.string.preferences_resolution_title_1080p, VideoResolutionPreset.RES_1080P),
		RES_1440P("1440p", R.string.preferences_resolution_title_1440p, VideoResolutionPreset.RES_1440P),
		RES_2160P("2160p", R.string.preferences_resolution_title_2160p, VideoResolutionPreset.RES_2160P),
	}

	enum class FPS(val value: String, @StringRes val title: Int, val preset: VideoFPSPreset)
	{
		FPS_30("30", R.string.preferences_fps_title_30, VideoFPSPreset.FPS_30),
		FPS_60("60", R.string.preferences_fps_title_60, VideoFPSPreset.FPS_60)
	}

	enum class Codec(val value: String, @StringRes val title: Int, val codec: com.metallic.chiaki.lib.Codec)
	{
		CODEC_H264("h264", R.string.preferences_codec_title_h264, com.metallic.chiaki.lib.Codec.CODEC_H264),
		CODEC_H265("h265", R.string.preferences_codec_title_h265, com.metallic.chiaki.lib.Codec.CODEC_H265)
	}

	companion object {
		/** Remote Play low latency mode's bitrate */
		const val LOW_LATENCY_KBPS = 8000
		const val STREAM_AUDIO_STEREO = 0
		const val STREAM_AUDIO_3D = 1
		val resolutionDefault = Resolution.RES_720P
		val resolutionAll = Resolution.values()
		val fpsDefault = FPS.FPS_60
		val fpsAll = FPS.values()

		/** The HEVC decoder Android picks here is Amlogic's (Mi TV and many Android TV boxes): choppy with a Remote Play
		 *  stream (60 pictures a second handed over, far fewer seen; 2026-12-23), smooth with H.264. */
		val amlogicHevc: Boolean by lazy {
			runCatching {
				android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
					!info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", true) }
				}?.name.orEmpty().let { it.startsWith("c2.amlogic", true) || it.startsWith("omx.amlogic", true) }
			}.getOrDefault(false)
		}
		/** H.265, except where [amlogicHevc]: H.264 there (and so no HDR, until H.265 is picked). */
		val codecDefault: Codec get() = if(amlogicHevc) Codec.CODEC_H264 else Codec.CODEC_H265
		val codecAll = Codec.values()

		const val CLOUD_BITRATE_MIN_KBPS = 2000
		const val CLOUD_BITRATE_MAX_KBPS = 200000
		const val CLOUD_BITRATE_DEFAULT_KBPS = 20000

		const val CAS_SHARPENING_LEVEL_MIN = 1
		const val CAS_SHARPENING_LEVEL_MAX = 10
		const val CAS_SHARPENING_LEVEL_DEFAULT = 1
		const val FSR_SHARPENING_MIN = 0
		const val FSR_SHARPENING_MAX = 100
		const val FSR_SHARPENING_DEFAULT = 50

		const val PERFORMANCE_OVERLAY_OPACITY_DEFAULT = 50

		private const val CLOUD_STORE_LOCALE_KEY = "cloud_store_locale"
		private const val CLOUD_ACCOUNT_LOCALE_KEY = "cloud_account_locale"
		private const val CLOUD_STORE_LOCALE_USER_SELECTED_KEY = "cloud_store_locale_user_selected"
		private const val LEGACY_CLOUD_LANGUAGE_PSCLOUD_KEY = "cloud_language_pscloud"

		private const val CLOUD_GAME_LANGUAGE_KEY = "cloud_game_language"
		private const val LEGACY_CLOUD_STREAM_LANGUAGE_KEY = "cloud_stream_language"

		private const val CLOUD_RESOLVED_STORE_COUNTRY_KEY = "cloud_resolved_store_country"
		private const val PSN_LEGAL_COUNTRY_KEY = "psn_legal_country"
		private const val CLOUD_RESOLVED_STORE_LANG_KEY = "cloud_resolved_store_lang"
		private const val LEGACY_CLOUD_FALLBACK_REGION_KEY = "cloud_fallback_region"
		private const val TOUCH_CONTROL_SIZE_PREFIX = "touch_control_size_"
		private const val TOUCH_CONTROL_OPACITY_PREFIX = "touch_control_opacity_"
		private const val TOUCH_CONTROL_OFFSET_X_PREFIX = "touch_control_offset_x_"
		private const val TOUCH_CONTROL_OFFSET_Y_PREFIX = "touch_control_offset_y_"
		private const val TOUCH_CONTROL_ALWAYS_SHOW_PREFIX = "touch_control_always_show_"

		private const val CLOUD_CATALOG_NATIVE_MODE_KEY = "cloud_catalog_native_mode"
	}

	private val appContext = context.applicationContext

	fun isTvDevice(): Boolean = com.metallic.chiaki.cloudpadui.data.Device.isTv(appContext)

	/** Tallest picture the display can show (its largest mode). The Mi TV panel is 1080; a 4K TV reports 2160. */
	fun displayMaxHeight(): Int = runCatching {
		val dm = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
		val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
		display.supportedModes.maxOf { minOf(it.physicalWidth, it.physicalHeight) }
	}.getOrDefault(1080)

	/** Cloud resolution limit: on TVs, what the display can show (was a fixed 1080 cap, which ruled out 4K TVs). */
	/** The cloud resolution to request: exactly the one picked. TVs used to be capped at the display's height, so on a
	 *  1080p TV 1440p / 4K silently streamed 1080p (and, as the cloud only sends HDR at 1440p+, never HDR). A higher
	 *  stream is simply scaled down; the user decides. */
	fun cloudResolutionCap(requested: Int): Int = requested

	/** Offer only HEVC to the PS5 cloud allocator (it picks H.264 when both are offered at 1080p). */
	var cloudHevcOnly: Boolean
		get() = sharedPreferences.getBoolean("cloud_hevc_only", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_hevc_only", value).apply() }

	/** Request HDR from the PS5 cloud (HDR10 over HEVC; implies HEVC only). */
	var cloudHdr: Boolean
		get() = sharedPreferences.getBoolean("cloud_hdr", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_hdr", value).apply() }
	/** In a stream, the PS button goes to the console (one press / long press) and a double press opens the stream
	 *  menu; false (default) = one press opens the stream menu, which has "Open control center". */
	var psButtonConsoleMode: Boolean
		get() = sharedPreferences.getBoolean("ps_button_console_mode", false)
		set(value) { sharedPreferences.edit().putBoolean("ps_button_console_mode", value).apply() }

	/** How many streams of a kind ([type]: Remote Play, PS5 cloud, PS Now) have shown the tip on opening the stream menu
	 *  (StreamMenuTip). */
	fun streamMenuTipShown(type: String): Int = sharedPreferences.getInt("stream_menu_tip_shown_$type", 0)
	fun countStreamMenuTip(type: String) =
		sharedPreferences.edit().putInt("stream_menu_tip_shown_$type", streamMenuTipShown(type) + 1).apply()

	private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
	private val sharedPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
		when(key)
		{
			resolutionKey -> bitrateAutoSubject.onNext(bitrateAuto)
		}
	}.also { sharedPreferences.registerOnSharedPreferenceChangeListener(it) }

	private val resources = context.resources

	/** PSN's device id for a registered console, by its MAC: a name can change, this can't (libchiaki-core's AccountLink). */
	fun psnDuid(mac: Long): String? = sharedPreferences.getString("psn_duid_$mac", null)
	fun setPsnDuid(mac: Long, duid: String)
	{
		if(psnDuid(mac) != duid) sharedPreferences.edit().putString("psn_duid_$mac", duid).apply()
	}

	/** About > Device type: [com.metallic.chiaki.cloudpadui.data.Device].TYPE_*. */
	var deviceType
		get() = sharedPreferences.getInt("device_type", 0).coerceIn(0, 2)
		set(value) { sharedPreferences.edit().putInt("device_type", value).apply() }


	// Lets non-UI classes that only hold a Preferences instance (no Context of their own, e.g.
	// PSGaikaiStreaming) resolve user-facing string resources for progress/error messages.
	fun getString(@StringRes resId: Int, vararg formatArgs: Any): String = resources.getString(resId, *formatArgs)

	val discoveryEnabledKey get() = resources.getString(R.string.preferences_discovery_enabled_key)
	var discoveryEnabled
		get() = sharedPreferences.getBoolean(discoveryEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(discoveryEnabledKey, value).apply() }

	val onScreenControlsEnabledKey get() = resources.getString(R.string.preferences_on_screen_controls_enabled_key)
	var onScreenControlsEnabled
		// off by default: Chiaki TV is played with a controller (Settings > Controls turns them on for touch)
		// a phone has its own, on by default: its controls hide by themselves while a controller is connected
		get() = if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) sharedPreferences.getBoolean("phone_on_screen_controls", true)
			else sharedPreferences.getBoolean(onScreenControlsEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(if(com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) "phone_on_screen_controls" else onScreenControlsEnabledKey, value).apply() }

	fun touchControlStyle(control: TouchControl) = TouchControlStyle(
		sharedPreferences.getInt(
			TOUCH_CONTROL_SIZE_PREFIX + control.name,
			TouchControlStyle.DEFAULT_SIZE_PERCENT
		).coerceIn(TouchControlStyle.MIN_SIZE_PERCENT, TouchControlStyle.MAX_SIZE_PERCENT),
		sharedPreferences.getInt(
			TOUCH_CONTROL_OPACITY_PREFIX + control.name,
			TouchControlStyle.DEFAULT_OPACITY_PERCENT
		).coerceIn(TouchControlStyle.MIN_OPACITY_PERCENT, TouchControlStyle.MAX_OPACITY_PERCENT),
		sharedPreferences.getInt(TOUCH_CONTROL_OFFSET_X_PREFIX + control.name, 0),
		sharedPreferences.getInt(TOUCH_CONTROL_OFFSET_Y_PREFIX + control.name, 0),
		sharedPreferences.getBoolean(
			TOUCH_CONTROL_ALWAYS_SHOW_PREFIX + control.name,
			control.defaultAlwaysShow
		)
	)

	fun setTouchControlStyle(control: TouchControl, style: TouchControlStyle)
	{
		sharedPreferences.edit()
			.putInt(TOUCH_CONTROL_SIZE_PREFIX + control.name, style.sizePercent.coerceIn(TouchControlStyle.MIN_SIZE_PERCENT, TouchControlStyle.MAX_SIZE_PERCENT))
			.putInt(TOUCH_CONTROL_OPACITY_PREFIX + control.name, style.opacityPercent.coerceIn(TouchControlStyle.MIN_OPACITY_PERCENT, TouchControlStyle.MAX_OPACITY_PERCENT))
			.putInt(TOUCH_CONTROL_OFFSET_X_PREFIX + control.name, style.offsetXPermille)
			.putInt(TOUCH_CONTROL_OFFSET_Y_PREFIX + control.name, style.offsetYPermille)
			.putBoolean(TOUCH_CONTROL_ALWAYS_SHOW_PREFIX + control.name, style.alwaysShow)
			.apply()
	}

	fun restoreTouchControlStyles()
	{
		sharedPreferences.edit().apply {
			TouchControl.values().forEach { control ->
				remove(TOUCH_CONTROL_SIZE_PREFIX + control.name)
				remove(TOUCH_CONTROL_OPACITY_PREFIX + control.name)
				remove(TOUCH_CONTROL_OFFSET_X_PREFIX + control.name)
				remove(TOUCH_CONTROL_OFFSET_Y_PREFIX + control.name)
				remove(TOUCH_CONTROL_ALWAYS_SHOW_PREFIX + control.name)
			}
		}.apply()
	}

	/** The phone's on-screen controller: 0 as on the DualSense, 1 the sticks under the thumbs. */
	var phonePadLayout
		get() = sharedPreferences.getInt("phone_pad_layout", 0)
		set(value) { sharedPreferences.edit().putInt("phone_pad_layout", value).apply() }

	val touchpadOnlyEnabledKey get() = resources.getString(R.string.preferences_touchpad_only_enabled_key)
	var touchpadOnlyEnabled
		get() = sharedPreferences.getBoolean(touchpadOnlyEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(touchpadOnlyEnabledKey, value).apply() }

	val micEnabledKey get() = resources.getString(R.string.preferences_microphone_enabled_key)
	var micEnabled
		get() = sharedPreferences.getBoolean(micEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(micEnabledKey, value).apply() }

	val motionEnabledKey get() = resources.getString(R.string.preferences_motion_enabled_key)
	var motionEnabled
		// a phone's own gyro stands in for the controller's while none is connected, so it's on there
		get() = sharedPreferences.getBoolean(motionEnabledKey, com.metallic.chiaki.cloudpadui.ui.PhoneUi.active)
		set(value) { sharedPreferences.edit().putBoolean(motionEnabledKey, value).apply() }

	/** Controller rumble + DualSense HD haptics during a stream (sidebar controller card). */
	var controllerVibrationEnabled
		get() = sharedPreferences.getBoolean("controller_vibration_enabled", true)
		set(value) { sharedPreferences.edit().putBoolean("controller_vibration_enabled", value).apply() }

	/** DualSense adaptive-trigger effects during a stream (sidebar controller card). */
	var controllerTriggerEffectsEnabled
		get() = sharedPreferences.getBoolean("controller_trigger_effects_enabled", true)
		set(value) { sharedPreferences.edit().putBoolean("controller_trigger_effects_enabled", value).apply() }

	val buttonHapticEnabledKey get() = resources.getString(R.string.preferences_button_haptic_enabled_key)
	var buttonHapticEnabled
		get() = sharedPreferences.getBoolean(buttonHapticEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(buttonHapticEnabledKey, value).apply() }

	val logVerboseKey get() = resources.getString(R.string.preferences_log_verbose_key)
	var logVerbose
		get() = sharedPreferences.getBoolean(logVerboseKey, false)
		set(value) { sharedPreferences.edit().putBoolean(logVerboseKey, value).apply() }

	val showPerformanceOverlayKey get() = resources.getString(R.string.preferences_show_performance_overlay_key)
	var showPerformanceOverlay
		get() = sharedPreferences.getBoolean(showPerformanceOverlayKey, false)
		set(value) { sharedPreferences.edit().putBoolean(showPerformanceOverlayKey, value).apply() }

	val performanceOverlayModeKey get() = resources.getString(R.string.preferences_performance_overlay_mode_key)
	/** "full" (every metric) or "minimal" (FPS/Bitrate/Resolution/Video Loss/Drops/Ping only) —
	 *  see PerformanceOverlayView.OverlayMode. Defaults to "minimal" — the lighter view is what a
	 *  user turning the overlay on for the first time should land on; "full" only sticks once
	 *  they've explicitly picked it from the dropdown. */
	var performanceOverlayMode: String
		get() = sharedPreferences.getString(performanceOverlayModeKey, "minimal") ?: "minimal"
		set(value) { sharedPreferences.edit().putString(performanceOverlayModeKey, value).apply() }

	val performanceOverlayOpacityKey get() = resources.getString(R.string.preferences_performance_overlay_opacity_key)
	/** 0 (fully transparent) – 100 (fully opaque), applied to both the overlay's background fill
	 *  and its theme-accent border — not to the metric text, which stays fully legible. */
	var performanceOverlayOpacityPercent: Int
		get() = sharedPreferences.getInt(performanceOverlayOpacityKey, PERFORMANCE_OVERLAY_OPACITY_DEFAULT).coerceIn(0, 100)
		set(value) { sharedPreferences.edit().putInt(performanceOverlayOpacityKey, value.coerceIn(0, 100)).apply() }

	val performanceOverlayOffsetXKey get() = resources.getString(R.string.preferences_performance_overlay_offset_x_key)
	val performanceOverlayOffsetYKey get() = resources.getString(R.string.preferences_performance_overlay_offset_y_key)
	/** Per-mille of the stream view's width/height, same convention as TouchControlCustomization's
	 *  offsetXPermille/offsetYPermille — survives orientation/resolution changes since it's
	 *  relative, not absolute pixels. (0, 0) is the overlay's default top-start position. */
	var performanceOverlayOffsetXPermille: Int
		get() = sharedPreferences.getInt(performanceOverlayOffsetXKey, 0)
		set(value) { sharedPreferences.edit().putInt(performanceOverlayOffsetXKey, value).apply() }
	var performanceOverlayOffsetYPermille: Int
		get() = sharedPreferences.getInt(performanceOverlayOffsetYKey, 0)
		set(value) { sharedPreferences.edit().putInt(performanceOverlayOffsetYKey, value).apply() }

	fun resetPerformanceOverlayCustomization()
	{
		performanceOverlayOpacityPercent = PERFORMANCE_OVERLAY_OPACITY_DEFAULT
		performanceOverlayOffsetXPermille = 0
		performanceOverlayOffsetYPermille = 0
	}

	val pipEnabledKey get() = resources.getString(R.string.preferences_pip_enabled_key)
	var pipEnabled
		get() = sharedPreferences.getBoolean(pipEnabledKey, true)
		set(value) { sharedPreferences.edit().putBoolean(pipEnabledKey, value).apply() }

	// Applies to every session type (Remote Play, PS Cloud, Game Catalog) - see
	// AndroidChiakiVideoDecoder's adaptive_frame_pacing_enabled in video-decoder.c.
	val adaptiveFramePacingEnabledKey get() = resources.getString(R.string.preferences_adaptive_frame_pacing_key)
	/** PS5 cloud accessibility (the cloud console's own menus), as libchiaki-core's Accessibility: screen reader with
	 *  speed 0..8 and volume 0..24, text size -1 (small) .. 2 (very large), bold text, higher contrast. Sent in the
	 *  launch request and live as a psaction:accessibility deep link when changed during a stream. */
	var cloudScreenReader
		get() = sharedPreferences.getBoolean("cloud_a11y_tts", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_a11y_tts", value).apply() }
	var cloudScreenReaderSpeed
		get() = sharedPreferences.getInt("cloud_a11y_tts_speed", 3).coerceIn(0, 8)
		set(value) { sharedPreferences.edit().putInt("cloud_a11y_tts_speed", value).apply() }
	var cloudScreenReaderVolume
		get() = sharedPreferences.getInt("cloud_a11y_tts_volume", 12).coerceIn(0, 24)
		set(value) { sharedPreferences.edit().putInt("cloud_a11y_tts_volume", value).apply() }
	var cloudTextSize
		get() = sharedPreferences.getInt("cloud_a11y_text_size", 0).coerceIn(-1, 2)
		set(value) { sharedPreferences.edit().putInt("cloud_a11y_text_size", value).apply() }
	var cloudBoldText
		get() = sharedPreferences.getBoolean("cloud_a11y_bold", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_a11y_bold", value).apply() }
	var cloudHigherContrast
		get() = sharedPreferences.getBoolean("cloud_a11y_contrast", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_a11y_contrast", value).apply() }

	/** The live update for a running PS5 cloud stream (text size is only on / off there, as on the PS5). */
	fun cloudAccessibilityDeepLink(): String =
		"psaction:accessibility?tts=${if(cloudScreenReader) 1 else 0}&ttsspeed=$cloudScreenReaderSpeed" +
			"&ttsvolume=$cloudScreenReaderVolume&textsize=${if(cloudTextSize > 0) 1 else 0}" +
			"&boldtext=${if(cloudBoldText) 1 else 0}&contrast=${if(cloudHigherContrast) 1 else 0}"

	/** Stream audio asked of the console: [STREAM_AUDIO_STEREO], or [STREAM_AUDIO_3D] (the PS5 renders Tempest 3D Audio
	 *  into stereo for headphones). No surround: a PS5 only ever fills front L/R of a surround stream. */
	/** PS5 cloud: ask the server for 3D Audio (the stream menu's row). Its own choice, separate from Remote Play's. */
	var cloudAudio3d
		get() = sharedPreferences.getBoolean("cloud_audio_3d", false)
		set(value) { sharedPreferences.edit().putBoolean("cloud_audio_3d", value).apply() }

	var streamAudioMode
		get() = sharedPreferences.getInt("stream_audio_mode", STREAM_AUDIO_STEREO).coerceIn(STREAM_AUDIO_STEREO, STREAM_AUDIO_3D)
		set(value) { sharedPreferences.edit().putInt("stream_audio_mode", value).apply() }

	/** Always off: on, the native decoder skipped the vsync / frame-timeline pacer for the older adaptive path (more
	 *  buffering, worse pacing). Kept as a property for the launch paths that still pass it. */
	var adaptiveFramePacingEnabled
		get() = false
		set(value) { sharedPreferences.edit().putBoolean(adaptiveFramePacingEnabledKey, value).apply() }

	val casSharpeningEnabledKey get() = resources.getString(R.string.preferences_cas_sharpening_enabled_key)
	var casSharpeningEnabled
		get() = sharedPreferences.getBoolean(casSharpeningEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(casSharpeningEnabledKey, value).apply() }

	val casSharpeningLevelKey get() = resources.getString(R.string.preferences_cas_sharpening_level_key)
	var casSharpeningLevel
		get() = sharedPreferences.getInt(casSharpeningLevelKey, CAS_SHARPENING_LEVEL_DEFAULT).coerceIn(CAS_SHARPENING_LEVEL_MIN, CAS_SHARPENING_LEVEL_MAX)
		set(value) { sharedPreferences.edit().putInt(casSharpeningLevelKey, value.coerceIn(CAS_SHARPENING_LEVEL_MIN, CAS_SHARPENING_LEVEL_MAX)).apply() }

	val fsrEnabledKey get() = resources.getString(R.string.preferences_fsr_enabled_key)
	var fsrEnabled
		get() = sharedPreferences.getBoolean(fsrEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(fsrEnabledKey, value).apply() }

	val fsrUpscalingEnabledKey get() = resources.getString(R.string.preferences_fsr_upscaling_enabled_key)
	var fsrUpscalingEnabled
		get() = sharedPreferences.getBoolean(fsrUpscalingEnabledKey, false)
		set(value) { sharedPreferences.edit().putBoolean(fsrUpscalingEnabledKey, value).apply() }

	/** Phones and tablets: the bars around a picture that isn't the screen's shape glow with its edge colours. */
	var ambientGlow
		get() = sharedPreferences.getBoolean("ambient_glow", true)
		set(value) { sharedPreferences.edit().putBoolean("ambient_glow", value).apply() }

	/** The tab the app opens on: 0 Home, 1 Remote Play, 2 Cloud. Carries over the old Debug "Preview: Home, open on". */
	var homeStartTab: Int
		get() = sharedPreferences.getInt("home_start_tab",
			appContext.getSharedPreferences("cloudpad_debug_flags", android.content.Context.MODE_PRIVATE).getInt("homeStartTab", 0))
		set(value) { sharedPreferences.edit().putInt("home_start_tab", value).apply() }

	/** Home tab background: 0 New Gen Wave (strands), 1 Classic Wave, 2 PS5 Light. */
	var homeBackground: Int
		get() = sharedPreferences.getInt("home_background", 0)
		set(value) { sharedPreferences.edit().putInt("home_background", value).apply() }

	/** Settings > Home: the floating particles behind the New Gen Wave */
	var homeParticles: Boolean
		get() = sharedPreferences.getBoolean("home_particles", true)
		set(value) { sharedPreferences.edit().putBoolean("home_particles", value).apply() }

	/** Settings > Home: the focused Recently played game's art behind the wave */
	var homeGameArt: Boolean
		get() = sharedPreferences.getBoolean("home_game_art", true)
		set(value) { sharedPreferences.edit().putBoolean("home_game_art", value).apply() }

	/** Settings > Home: the New Gen Wave's blue strands in the focused game's colours */
	var homeWaveTint: Boolean
		get() = sharedPreferences.getBoolean("home_wave_tint", true)
		set(value) { sharedPreferences.edit().putBoolean("home_wave_tint", value).apply() }

	/** Settings > Home: the wave fades back while a game's art shows behind it */
	var homeWaveFade: Boolean
		get() = sharedPreferences.getBoolean("home_wave_fade", false)
		set(value) { sharedPreferences.edit().putBoolean("home_wave_fade", value).apply() }

	/** Settings > Home: how strong that art shows, percent */
	var homeArtStrength: Int
		get() = sharedPreferences.getInt("home_art_strength", 40)
		set(value) { sharedPreferences.edit().putInt("home_art_strength", value).apply() }

	/** Settings > Home: how opaque the widgets are while a game's art is behind them, percent */
	var homeWidgetOpacity: Int
		get() = sharedPreferences.getInt("home_widget_opacity", 30)
		set(value) { sharedPreferences.edit().putInt("home_widget_opacity", value).apply() }

	/** Settings > Home: how loud a game's menu music plays, percent */
	var homeMenuMusicVolume: Int
		get() = sharedPreferences.getInt("home_menu_music_volume", 70)
		set(value) { sharedPreferences.edit().putInt("home_menu_music_volume", value).apply() }

	/** Settings > Home: the glitter riding the New Gen Wave's strands */
	var homeGlitter: Boolean
		get() = sharedPreferences.getBoolean("home_glitter", false)
		set(value) { sharedPreferences.edit().putBoolean("home_glitter", value).apply() }

	/** Settings > Home: the time at the right of the top bar */
	var topBarClock: Boolean
		get() = sharedPreferences.getBoolean("top_bar_clock", true)
		set(value) { sharedPreferences.edit().putBoolean("top_bar_clock", value).apply() }

	/** Settings > Home: the clock in 24-hour time (false: 12-hour) */
	var clock24h: Boolean
		get() = sharedPreferences.getBoolean("clock_24h", true)
		set(value) { sharedPreferences.edit().putBoolean("clock_24h", value).apply() }

	/** Settings > Home: AM / PM after the 12-hour time */
	var clockAmPm: Boolean
		get() = sharedPreferences.getBoolean("clock_am_pm", false)
		set(value) { sharedPreferences.edit().putBoolean("clock_am_pm", value).apply() }

	/** Settings > Home: a game's menu music while its tile is selected */
	var homeMenuMusic: Boolean
		get() = sharedPreferences.getBoolean("home_menu_music", true)
		set(value) { sharedPreferences.edit().putBoolean("home_menu_music", value).apply() }

	/** Home tab: the widgets' order as their ids ("consoles,friends,..."), null for the default order. */
	var homeWidgetOrder: String?
		get() = sharedPreferences.getString("home_widget_order", null)
		set(value) { sharedPreferences.edit().putString("home_widget_order", value).apply() }

	/** 10..100: how bright the glow gets at the picture's edge (65 by default). */
	var ambientGlowLevel
		get() = sharedPreferences.getInt("ambient_glow_level", 65).coerceIn(10, 100)
		set(value) { sharedPreferences.edit().putInt("ambient_glow_level", value.coerceIn(10, 100)).apply() }

	val fsrSharpeningKey get() = resources.getString(R.string.preferences_fsr_sharpening_key)
	var fsrSharpening
		get() = sharedPreferences.getInt(fsrSharpeningKey, FSR_SHARPENING_DEFAULT).coerceIn(FSR_SHARPENING_MIN, FSR_SHARPENING_MAX)
		set(value) { sharedPreferences.edit().putInt(fsrSharpeningKey, value.coerceIn(FSR_SHARPENING_MIN, FSR_SHARPENING_MAX)).apply() }

	val imageProcessingKey get() = resources.getString(R.string.preferences_image_processing_key)
	var imageProcessing: String
		get() = when { fsrEnabled -> "fsr"; casSharpeningEnabled -> "cas"; else -> "off" }
		set(value) {
			sharedPreferences.edit()
				.putBoolean(fsrEnabledKey, value == "fsr")
				.putBoolean(casSharpeningEnabledKey, value == "cas")
				.apply()
		}

	fun resetImageQuality()
	{
		resolution = resolutionDefault; fps = fpsDefault; codec = codecDefault; bitrate = null
		remotePlayLowLatency = false
		imageProcessing = "off"; fsrUpscalingEnabled = false; fsrSharpening = FSR_SHARPENING_DEFAULT
		casSharpeningLevel = CAS_SHARPENING_LEVEL_DEFAULT
	}

	val swapCrossMoonKey get() = resources.getString(R.string.preferences_swap_cross_moon_key)
	var swapCrossMoon
		get() = sharedPreferences.getBoolean(swapCrossMoonKey, false)
		set(value) { sharedPreferences.edit().putBoolean(swapCrossMoonKey, value).apply() }

	val resolutionKey get() = resources.getString(R.string.preferences_resolution_key)
	var resolution
		get() = sharedPreferences.getString(resolutionKey, resolutionDefault.value)?.let { value ->
			Resolution.values().firstOrNull { it.value == value }
		} ?: resolutionDefault
		set(value) { sharedPreferences.edit().putString(resolutionKey, value.value).apply() }

	val fpsKey get() = resources.getString(R.string.preferences_fps_key)
	var fps
		get() = sharedPreferences.getString(fpsKey, fpsDefault.value)?.let { value ->
			FPS.values().firstOrNull { it.value == value }
		}  ?: fpsDefault
		set(value) { sharedPreferences.edit().putString(fpsKey, value.value).apply() }

	/** Remote Play's highest bitrate. A PS5 takes up to 250 Mbps at 60 fps; it's lowered to 120 at 30 fps and to 50 for a
	 *  PS4 when connecting (streamconnection.c). A TV goes up to 100 */
	val bitrateMaxKbps get() = if(isTvDevice()) 100000 else 250000
	fun validateBitrate(bitrate: Int) = max(2000, min(bitrateMaxKbps, bitrate))
	val bitrateKey get() = resources.getString(R.string.preferences_bitrate_key)
	var bitrate
		get() = sharedPreferences.getInt(bitrateKey, 0).let { if(it == 0) null else validateBitrate(it) }
		set(value) { sharedPreferences.edit().putInt(bitrateKey, if(value != null) validateBitrate(value) else 0).apply() }
	val bitrateAuto get() = videoProfileDefaultBitrate.bitrate
	private val bitrateAutoSubject by lazy { BehaviorSubject.createDefault(bitrateAuto) }
	val bitrateAutoObservable: Observable<Int> get() = bitrateAutoSubject

	val codecKey get() = resources.getString(R.string.preferences_codec_key)
	var codec
		get() = sharedPreferences.getString(codecKey, codecDefault.value)?.let { value ->
			Codec.values().firstOrNull { it.value == value }
		}  ?: codecDefault
		set(value) { sharedPreferences.edit().putString(codecKey, value.value).apply() }

	/** Remote Play HDR (Settings > Remote Play > HDR, on by default): with H.265 on a screen that shows HDR10 the PS5
	 *  is asked for HDR, which the launch spec sends as "AUTO" (lib/src/launchspec.c), as libchiaki-core and
	 *  chiaki-dev-swift's "Use HDR when the screen supports it" do. AUTO returns tagged 10-bit HDR10 whatever the
	 *  PS5's own TV is doing (ps-re-knowledgebase PS5_LOCAL_AUTO_HDR_REMOTE_PLAY.md). */
	var remotePlayHdr: Boolean
		get() = sharedPreferences.getBoolean("remote_play_hdr", true)
		set(value) { sharedPreferences.edit().putBoolean("remote_play_hdr", value).apply() }

	/** The screen this device draws on reports HDR10, and the user hasn't turned HDR10 off in the system's display settings. */
	fun screenSupportsHdr10(): Boolean = runCatching {
		val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
		val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching false
		@Suppress("DEPRECATION")
		display.hdrCapabilities?.supportedHdrTypes?.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10) == true &&
			!userDisabledHdr10()
	}.getOrDefault(false)

	/**
	 * HDR10 switched off in the system's display settings (Settings.Global "user_disabled_hdr_formats", a comma list of
	 * HDR types). Android 14 already leaves those out of the display's HDR capabilities - the Mi TV stick reported
	 * none - but older and vendor builds can still list them, and an HDR stream then came out washed out.
	 */
	private fun userDisabledHdr10(): Boolean = runCatching {
		val cr = appContext.contentResolver
		// "allowed" = 1 means the user lets every format through regardless of the list
		if(android.provider.Settings.Global.getInt(cr, "are_user_disabled_hdr_formats_allowed", 0) == 1)
			return@runCatching false
		android.provider.Settings.Global.getString(cr, "user_disabled_hdr_formats").orEmpty()
			.split(',').mapNotNull { it.trim().toIntOrNull() }
			.contains(android.view.Display.HdrCapabilities.HDR_TYPE_HDR10)
	}.getOrDefault(false)

	private val remotePlayCodec: com.metallic.chiaki.lib.Codec get() =
		if(codec == Codec.CODEC_H265 && remotePlayHdr && screenSupportsHdr10()) com.metallic.chiaki.lib.Codec.CODEC_H265_HDR
		else codec.codec

	/** Remote Play > Mode "Low latency": a small, quick picture (720p, 60 fps, 8 Mbps, H.264, no HDR) whatever the other
	 *  rows say, and nothing held back for smoothness. The user's own resolution, bitrate and codec stay saved. */
	var remotePlayLowLatency: Boolean
		get() = sharedPreferences.getBoolean("remote_play_low_latency", false)
		set(value) { sharedPreferences.edit().putBoolean("remote_play_low_latency", value).apply() }

	private val lowLatencyProfile get() = ConnectVideoProfile.preset(
		Resolution.RES_720P.preset, FPS.FPS_60.preset, Codec.CODEC_H264.codec)
		.copy(bitrate = LOW_LATENCY_KBPS)

	private val videoProfileDefaultBitrate get() = ConnectVideoProfile.preset(resolution.preset, fps.preset, remotePlayCodec)
	val videoProfile get() = if(remotePlayLowLatency) lowLatencyProfile else videoProfileDefaultBitrate.let {
		val bitrate = bitrate
		if(bitrate == null)
			it
		else
			it.copy(bitrate = bitrate)
	}

	// Cloud Play settings
	/**
	 * Get NPSSO token from secure storage
	 */
	fun getNpssoToken(): String
	{
		return tokenManager.getNpssoToken()
	}

	/**
	 * Save NPSSO token to secure storage
	 */
	fun setNpssoToken(token: String)
	{
		tokenManager.saveNpssoToken(token)
	}
	
	/**
	 * Check if NPSSO token exists
	 */
	fun hasNpssoToken(): Boolean
	{
		return tokenManager.hasNpssoToken()
	}
	
	/**
	 * Clear NPSSO token (logout)
	 */
	fun clearNpssoToken()
	{
		tokenManager.clearNpssoToken()
	}

	// ==========================================================================
	// PSN Remote Play token storage (for holepunch-based console connections)
	// These are separate from the NPSSO token used for cloud play
	// ==========================================================================
	private val PSN_AUTH_TOKEN_KEY = "psn_rp_auth_token"
	private val PSN_REFRESH_TOKEN_KEY = "psn_rp_refresh_token"
	private val PSN_AUTH_TOKEN_EXPIRY_KEY = "psn_rp_auth_token_expiry"
	private val PSN_ACCOUNT_ID_KEY = "psn_rp_account_id"
	private val PSN_ACCOUNT_ID_P2_KEY = "psn_rp_account_id_p2"
	private val PSN_DUID_KEY = "psn_rp_duid"
	private val PSN_AVATAR_URL_KEY = "psn_avatar_url"

	var psnAuthToken: String
		get() = sharedPreferences.getString(PSN_AUTH_TOKEN_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_AUTH_TOKEN_KEY, value).apply() }

	var psnRefreshToken: String
		get() = sharedPreferences.getString(PSN_REFRESH_TOKEN_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_REFRESH_TOKEN_KEY, value).apply() }

	var psnAuthTokenExpiry: Long
		get() = sharedPreferences.getLong(PSN_AUTH_TOKEN_EXPIRY_KEY, 0L)
		set(value) { sharedPreferences.edit().putLong(PSN_AUTH_TOKEN_EXPIRY_KEY, value).apply() }

	/** Base64-encoded 8-byte PSN account ID */
	var psnAccountId: String
		get() = sharedPreferences.getString(PSN_ACCOUNT_ID_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_ACCOUNT_ID_KEY, value).apply() }

	/** Base64-encoded 8-byte PSN account ID of a DISTINCT second console user, used to
	 *  bind multiplayer controller slot 1 (0x0068). Must be signed in on the PS5. */
	var psnAccountIdPlayer2: String
		get() = sharedPreferences.getString(PSN_ACCOUNT_ID_P2_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_ACCOUNT_ID_P2_KEY, value).apply() }

	/** Client device DUID for PSN holepunch auth (generated once, reused) */
	var psnDuid: String
		get() = sharedPreferences.getString(PSN_DUID_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_DUID_KEY, value).apply() }

	/** Cached signed-in profile picture URL, shown as the main screen's account icon — fetched
	 *  lazily (see MainActivity) rather than at login time, so login itself doesn't grow another
	 *  network dependency; empty until that first fetch succeeds. */
	var psnAvatarUrl: String
		get() = sharedPreferences.getString(PSN_AVATAR_URL_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_AVATAR_URL_KEY, value).apply() }

	/** Cached signed-in PSN online ID (display name), fetched lazily like [psnAvatarUrl]. */
	var psnOnlineId: String
		get() = sharedPreferences.getString("psn_online_id", "") ?: ""
		set(value) { sharedPreferences.edit().putString("psn_online_id", value).apply() }

	val hasPsnRemotePlayTokens: Boolean
		get() = psnAuthToken.isNotEmpty() && psnRefreshToken.isNotEmpty()

	val isPsnTokenExpired: Boolean
		get()
		{
			val expiry = psnAuthTokenExpiry
			if(expiry == 0L) return true
			// Give 60 seconds buffer
			return System.currentTimeMillis() + 60_000 >= expiry
		}

	fun clearPsnRemotePlayTokens()
	{
		sharedPreferences.edit()
			.remove(PSN_AUTH_TOKEN_KEY)
			.remove(PSN_REFRESH_TOKEN_KEY)
			.remove(PSN_AUTH_TOKEN_EXPIRY_KEY)
			.remove(PSN_ACCOUNT_ID_KEY)
			.apply()
	}

	// ==========================================================================
	// PSN Trophy token storage — separate scope/client from the Remote Play tokens above,
	// exchanged from the same stored NPSSO cookie (see PsnTrophyTokenManager).
	// ==========================================================================
	private val PSN_TROPHY_AUTH_TOKEN_KEY = "psn_trophy_auth_token"
	private val PSN_TROPHY_REFRESH_TOKEN_KEY = "psn_trophy_refresh_token"
	private val PSN_TROPHY_AUTH_TOKEN_EXPIRY_KEY = "psn_trophy_auth_token_expiry"

	var psnTrophyAuthToken: String
		get() = sharedPreferences.getString(PSN_TROPHY_AUTH_TOKEN_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_TROPHY_AUTH_TOKEN_KEY, value).apply() }

	var psnTrophyRefreshToken: String
		get() = sharedPreferences.getString(PSN_TROPHY_REFRESH_TOKEN_KEY, "") ?: ""
		set(value) { sharedPreferences.edit().putString(PSN_TROPHY_REFRESH_TOKEN_KEY, value).apply() }

	var psnTrophyAuthTokenExpiry: Long
		get() = sharedPreferences.getLong(PSN_TROPHY_AUTH_TOKEN_EXPIRY_KEY, 0L)
		set(value) { sharedPreferences.edit().putLong(PSN_TROPHY_AUTH_TOKEN_EXPIRY_KEY, value).apply() }

	/** Which sign-in the trophy token above came from ([com.metallic.chiaki.trophy.PsnTrophyTokenManager.ownerOf] its NPSSO, a
	 *  hash of it): a token refreshed while a profile switch was under way was written back after it, and the new profile
	 *  used the old one's. */
	var psnTrophyTokenOwner: String
		get() = sharedPreferences.getString("psn_trophy_token_owner", "") ?: ""
		set(value) { sharedPreferences.edit().putString("psn_trophy_token_owner", value).apply() }

	// Only the access token is required here — Sony's response for this client/scope doesn't
	// always include a refresh_token, which used to make this permanently false and force a
	// full NPSSO->code->token re-exchange on every single call (confirmed live: every ~30s poll
	// from TrophyUnlockWatcher was re-authenticating from scratch instead of reusing the still-
	// valid cached access token). getValidToken()/refreshToken() already fall back to a fresh
	// exchange once the access token actually expires and no refresh token is available.
	val hasPsnTrophyTokens: Boolean
		get() = psnTrophyAuthToken.isNotEmpty()

	val isPsnTrophyTokenExpired: Boolean
		get()
		{
			val expiry = psnTrophyAuthTokenExpiry
			if (expiry == 0L) return true
			return System.currentTimeMillis() + 60_000 >= expiry
		}

	// Cached account-wide trophy titles list (Trophies feature) — avoids re-fetching all ~hundreds
	// of titles on every "Trophies" menu tap. Serialization lives in TrophyService to avoid
	// duplicating its JSON parsing here.
	private val TROPHY_TITLES_CACHE_KEY = "trophy_titles_cache"
	private val TROPHY_TITLES_CACHE_FETCHED_AT_KEY = "trophy_titles_cache_fetched_at"
	private val TROPHY_TITLES_CACHE_MAX_AGE_MS = 60 * 60 * 1000L // 1 hour

	/** [key] for the signed-in PSN account: the trophy and friends lists were shared by every profile, so a switch showed
	 *  the previous account's until they expired (an hour for trophies). */
	private fun forAccount(key: String) = psnAccountId.let { if (it.isEmpty()) key else "${key}_$it" }

	fun getCachedTrophyTitlesJson(): String? = sharedPreferences.getString(forAccount(TROPHY_TITLES_CACHE_KEY), null)

	val isTrophyTitlesCacheFresh: Boolean
		get()
		{
			val fetchedAt = sharedPreferences.getLong(forAccount(TROPHY_TITLES_CACHE_FETCHED_AT_KEY), 0L)
			if (fetchedAt == 0L) return false
			return System.currentTimeMillis() - fetchedAt < TROPHY_TITLES_CACHE_MAX_AGE_MS
		}

	fun setCachedTrophyTitlesJson(json: String)
	{
		sharedPreferences.edit()
			.putString(forAccount(TROPHY_TITLES_CACHE_KEY), json)
			.putLong(forAccount(TROPHY_TITLES_CACHE_FETCHED_AT_KEY), System.currentTimeMillis())
			.also { if (psnAccountId.isNotEmpty()) it.remove(TROPHY_TITLES_CACHE_KEY).remove(TROPHY_TITLES_CACHE_FETCHED_AT_KEY) }
			.apply()
	}

	// Cached friends list (Friends feature) — same shape as the trophy titles cache above, but a
	// much shorter TTL: presence (online status/current game) goes stale within minutes, unlike
	// trophy titles which barely change. Serialization lives in FriendsService, same reasoning as
	// TrophyService's above.
	private val FRIENDS_CACHE_KEY = "friends_cache"
	private val FRIENDS_CACHE_FETCHED_AT_KEY = "friends_cache_fetched_at"
	private val FRIENDS_CACHE_MAX_AGE_MS = 2 * 60 * 1000L // 2 minutes

	fun getCachedFriendsJson(): String? = sharedPreferences.getString(forAccount(FRIENDS_CACHE_KEY), null)

	val isFriendsCacheFresh: Boolean
		get()
		{
			val fetchedAt = sharedPreferences.getLong(forAccount(FRIENDS_CACHE_FETCHED_AT_KEY), 0L)
			if (fetchedAt == 0L) return false
			return System.currentTimeMillis() - fetchedAt < FRIENDS_CACHE_MAX_AGE_MS
		}

	fun setCachedFriendsJson(json: String)
	{
		sharedPreferences.edit()
			.putString(forAccount(FRIENDS_CACHE_KEY), json)
			.putLong(forAccount(FRIENDS_CACHE_FETCHED_AT_KEY), System.currentTimeMillis())
			.also { if (psnAccountId.isNotEmpty()) it.remove(FRIENDS_CACHE_KEY).remove(FRIENDS_CACHE_FETCHED_AT_KEY) }
			.apply()
	}

	// Store/catalog locale and game-language settings.
	// Store locale controls PS Store/Kamaji catalog/container requests.
	// Game language controls the actual Gaikai stream language.
	fun migrateLocaleIfNeeded()
	{
		// Legacy migration is now handled lazily by getCloudStoreLocale()
		// and getCloudGameLanguage().
	}

	private fun deviceDefaultStoreLocale(): String
	{
		// the store rule, not the raw device locale: ro-RO has no store and every PS5 list answered 404
		return com.metallic.chiaki.cloudplay.CloudLocale.storeLocaleFor(java.util.Locale.getDefault().country)
	}

	fun isCloudStoreLocaleConfigured(): Boolean =
		sharedPreferences.contains(CLOUD_STORE_LOCALE_KEY) ||
			sharedPreferences.contains(LEGACY_CLOUD_LANGUAGE_PSCLOUD_KEY)

	private fun migrateCloudStoreLocaleIfNeeded(): String
	{
		if (sharedPreferences.contains(CLOUD_STORE_LOCALE_KEY))
		{
			val stored = sharedPreferences.getString(CLOUD_STORE_LOCALE_KEY, null) ?: deviceDefaultStoreLocale()
			// an older build saved the account's raw locale (en-RO): put it back on the store rule unless the user chose it
			if (!sharedPreferences.getBoolean(CLOUD_STORE_LOCALE_USER_SELECTED_KEY, false) &&
				com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(stored).first !in setOf("US", "GB", "JP", "KR"))
			{
				val fixed = com.metallic.chiaki.cloudplay.CloudLocale.storeLocaleFor(
					com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(stored).first)
				sharedPreferences.edit().putString(CLOUD_STORE_LOCALE_KEY, fixed).apply()
				Log.i("Preferences", "Cloud store locale $stored has no store: using $fixed")
				return fixed
			}
			return stored
		}

		val legacy = sharedPreferences.getString(LEGACY_CLOUD_LANGUAGE_PSCLOUD_KEY, null)

		if (!legacy.isNullOrEmpty())
		{
			sharedPreferences.edit()
				.putString(CLOUD_STORE_LOCALE_KEY, legacy)
				.apply()
			return legacy
		}

		return deviceDefaultStoreLocale()
	}

	fun getCloudStoreLocale(): String = migrateCloudStoreLocaleIfNeeded()

	fun setCloudStoreLocale(value: String)
	{
		val configured = isCloudStoreLocaleConfigured()
		val previous = getCloudStoreLocale()

		if (configured && previous == value) return

		sharedPreferences.edit()
			.putString(CLOUD_STORE_LOCALE_KEY, value)
			.apply()

		Log.i(
			"Preferences",
			"Cloud store locale ${if (configured) "changed" else "configured"}: $previous -> $value"
		)

		CloudGameRepository.invalidateCatalogCache(appContext, "locale change")
	}

	fun setUserSelectedCloudStoreLocale(value: String)
	{
		sharedPreferences.edit()
			.putBoolean(CLOUD_STORE_LOCALE_USER_SELECTED_KEY, true)
			.apply()
		setCloudStoreLocale(value)
	}

	fun noteCloudStoreLocaleSettled(value: String)
	{
		if (value.isEmpty()) return
		if (sharedPreferences.getBoolean(CLOUD_STORE_LOCALE_USER_SELECTED_KEY, false)) return
		if (isCloudStoreLocaleConfigured() && getCloudStoreLocale() == value) return

		sharedPreferences.edit()
			.putString(CLOUD_STORE_LOCALE_KEY, value)
			.apply()

		Log.i("Preferences", "Cloud store locale settled: $value")
	}

	fun setCloudStoreLocaleFromSession(language: String?, country: String?)
	{
		val accountLocale = com.metallic.chiaki.cloudplay.CloudLocale.fromSession(language, country)
			?: return

		sharedPreferences.edit()
			.putString(CLOUD_ACCOUNT_LOCALE_KEY, accountLocale)
			.apply()
		// the store follows the rule (Americas en-US, everyone else en-GB), not the account's own locale
		val locale = com.metallic.chiaki.cloudplay.CloudLocale.storeLocaleFor(country)

		if (sharedPreferences.getBoolean(CLOUD_STORE_LOCALE_USER_SELECTED_KEY, false))
		{
			Log.i("Preferences", "Keeping user-selected store locale ${getCloudStoreLocale()}")
			return
		}

		if (isCloudStoreLocaleConfigured())
		{
			val storedCountry =
				com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(getCloudStoreLocale()).first

			val sessionCountry =
				com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(locale).first

			if (storedCountry == sessionCountry)
			{
				Log.i(
					"Preferences",
					"Kamaji session country unchanged ($sessionCountry), keeping ${getCloudStoreLocale()}"
				)
				return
			}
		}

		setCloudStoreLocale(locale)
	}

	private fun migrateCloudGameLanguageIfNeeded(): String
	{
		if (sharedPreferences.contains(CLOUD_GAME_LANGUAGE_KEY))
		{
			return sharedPreferences.getString(CLOUD_GAME_LANGUAGE_KEY, "") ?: ""
		}

		val legacy = sharedPreferences.getString(LEGACY_CLOUD_STREAM_LANGUAGE_KEY, "") ?: ""

		sharedPreferences.edit()
			.putString(CLOUD_GAME_LANGUAGE_KEY, legacy)
			.apply()

		return legacy
	}

	fun getCloudGameLanguage(): String = migrateCloudGameLanguageIfNeeded()

	fun setCloudGameLanguage(value: String)
	{
		sharedPreferences.edit()
			.putString(CLOUD_GAME_LANGUAGE_KEY, value)
			.apply()
	}

	fun getCloudResolvedStoreCountry(): String
	{
		if (sharedPreferences.contains(CLOUD_RESOLVED_STORE_COUNTRY_KEY))
		{
			return sharedPreferences.getString(CLOUD_RESOLVED_STORE_COUNTRY_KEY, "") ?: ""
		}

		val legacy = sharedPreferences.getString(LEGACY_CLOUD_FALLBACK_REGION_KEY, "") ?: ""

		sharedPreferences.edit()
			.putString(CLOUD_RESOLVED_STORE_COUNTRY_KEY, legacy)
			.apply()

		return legacy
	}

	/** the account's country as PSN signs it (the id_token's legal_country, e.g. "RO"); "" until a sign-in reported it */
	var psnLegalCountry: String
		get() = sharedPreferences.getString(PSN_LEGAL_COUNTRY_KEY, "") ?: ""
		set(value) {
			sharedPreferences.edit().putString(PSN_LEGAL_COUNTRY_KEY, value).apply()
			if (value.isEmpty()) return
			// the PS Now session used to settle the store region; without it the DEVICE's region stayed (a US account on a
			// European device got the GB store). An account locale already read for this country is kept as it is
			val known = sharedPreferences.getString(CLOUD_ACCOUNT_LOCALE_KEY, null)
			val (country, language) = com.metallic.chiaki.cloudplay.CloudLocale.homeStore(value)
			if (known != null && com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(known).first == country)
				setCloudStoreLocaleFromSession(known.substringBefore('-'), country)
			else setCloudStoreLocaleFromSession(language, country)
		}

	/** The country of the signed-in account, which decides every store lookup (never the device's region, nor the Region
	 *  setting): from its PSN sign-in, else what an older version read, else the store in use. */
	fun accountCountry(): String = psnLegalCountry.ifEmpty { getCloudResolvedStoreCountry() }.ifEmpty {
		com.metallic.chiaki.cloudplay.CloudLocale.parseStorePath(getRawStoredLocale() ?: getCloudStoreLocale()).first }.uppercase()

	fun setCloudResolvedStoreCountry(country: String)
	{
		sharedPreferences.edit()
			.putString(CLOUD_RESOLVED_STORE_COUNTRY_KEY, country)
			.apply()
	}

	fun getCloudResolvedStoreLang(): String =
		sharedPreferences.getString(CLOUD_RESOLVED_STORE_LANG_KEY, "") ?: ""

	fun setCloudResolvedStoreLang(lang: String)
	{
		sharedPreferences.edit()
			.putString(CLOUD_RESOLVED_STORE_LANG_KEY, lang)
			.apply()
	}

	fun getCloudCatalogNativeMode(): Boolean
	{
		if (sharedPreferences.contains(CLOUD_CATALOG_NATIVE_MODE_KEY))
		{
			return sharedPreferences.getBoolean(CLOUD_CATALOG_NATIVE_MODE_KEY, true)
		}

		val native = getCloudResolvedStoreCountry().isEmpty()

		sharedPreferences.edit()
			.putBoolean(CLOUD_CATALOG_NATIVE_MODE_KEY, native)
			.apply()

		return native
	}

	fun setCloudCatalogNativeMode(nativeMode: Boolean)
	{
		sharedPreferences.edit()
			.putBoolean(CLOUD_CATALOG_NATIVE_MODE_KEY, nativeMode)
			.apply()
	}

	fun isCloudCatalogIsForeign(): Boolean = !getCloudCatalogNativeMode()

	// Compatibility wrappers so existing code paths keep compiling.
	fun getCloudLanguage(): String = getCloudStoreLocale()
	fun setCloudLanguage(value: String) = setCloudStoreLocale(value)
	fun isCloudLanguageConfigured(): Boolean = isCloudStoreLocaleConfigured()
	fun setCloudLanguageFromSession(language: String?, country: String?) = setCloudStoreLocaleFromSession(language, country)

	/** The account's own region, read at its sign-in: not the next profile's. */
	fun clearAccountLocale() { sharedPreferences.edit().remove(CLOUD_ACCOUNT_LOCALE_KEY).apply() }

	fun getRawStoredLocale(): String? =
		sharedPreferences.getString(CLOUD_ACCOUNT_LOCALE_KEY, null)
			?: sharedPreferences.getString(CLOUD_STORE_LOCALE_KEY, null)
			?: sharedPreferences.getString(LEGACY_CLOUD_LANGUAGE_PSCLOUD_KEY, null)
	
	// Cloud resolution settings (matching Qt GetCloudResolutionPSNOW/SetCloudResolutionPSNOW)
	val cloudResolutionPsnowKey get() = resources.getString(R.string.preferences_cloud_resolution_psnow_key)
	fun getCloudResolutionPsnow(): Int
	{
		return sharedPreferences.getString(cloudResolutionPsnowKey, "720")?.toIntOrNull() ?: 720
	}
	
	fun setCloudResolutionPsnow(value: Int)
	{
		sharedPreferences.edit().putString(cloudResolutionPsnowKey, value.toString()).apply()
	}
	
	// Cloud resolution settings for PSCloud (matching Qt GetCloudResolutionPSCloud/SetCloudResolutionPSCloud)
	val cloudResolutionPscloudKey get() = resources.getString(R.string.preferences_cloud_resolution_pscloud_key)
	fun getCloudResolutionPscloud(): Int
	{
		return sharedPreferences.getString(cloudResolutionPscloudKey, "1080")?.toIntOrNull() ?: 1080
	}
	
	fun setCloudResolutionPscloud(value: Int)
	{
		sharedPreferences.edit().putString(cloudResolutionPscloudKey, value.toString()).apply()
	}

	// Audio bed requested from the cloud allocator. Sony's API uses layout
	// names, not numeric channel counts (2, 5.1, 7.1, 7.1.4).
	val cloudAudioLayoutKey get() = resources.getString(R.string.preferences_cloud_audio_layout_key)
	fun getCloudAudioLayout(): String
	{
		val value = sharedPreferences.getString(cloudAudioLayoutKey, "2") ?: "2"
		return if(value in setOf("2", "5.1", "7.1", "7.1.4")) value else "2"
	}

	fun setCloudAudioLayout(value: String)
	{
		val safe = if(value in setOf("2", "5.1", "7.1", "7.1.4")) value else "2"
		sharedPreferences.edit().putString(cloudAudioLayoutKey, safe).apply()
	}

	// Cloud bitrate settings
	val cloudBitratePsnowKey get() = resources.getString(R.string.preferences_cloud_bitrate_psnow_key)
	val cloudBitratePscloudKey get() = resources.getString(R.string.preferences_cloud_bitrate_pscloud_key)

	private fun clampCloudBitrateKbps(value: Int): Int =
		value.coerceIn(CLOUD_BITRATE_MIN_KBPS, CLOUD_BITRATE_MAX_KBPS)

	fun getCloudBitratePsnow(): Int {
		val legacy = sharedPreferences.getInt("cloud_bitrate", CLOUD_BITRATE_DEFAULT_KBPS)
		return clampCloudBitrateKbps(sharedPreferences.getInt(cloudBitratePsnowKey, legacy))
	}

	fun setCloudBitratePsnow(value: Int) {
		sharedPreferences.edit()
			.putInt(cloudBitratePsnowKey, clampCloudBitrateKbps(value))
			.apply()
	}

	fun getCloudBitratePscloud(): Int {
		val legacy = sharedPreferences.getInt("cloud_bitrate", CLOUD_BITRATE_DEFAULT_KBPS)
		return clampCloudBitrateKbps(sharedPreferences.getInt(cloudBitratePscloudKey, legacy))
	}

	fun setCloudBitratePscloud(value: Int) {
		sharedPreferences.edit()
			.putInt(cloudBitratePscloudKey, clampCloudBitrateKbps(value))
			.apply()
	}

	// Cloud datacenter settings (matching Qt GetCloudDatacenterPSNOW/SetCloudDatacenterPSNOW)
	val cloudDatacenterPsnowKey get() = resources.getString(R.string.preferences_cloud_datacenter_psnow_key)
	fun getCloudDatacenterPsnow(): String
	{
		return sharedPreferences.getString(cloudDatacenterPsnowKey, "Auto") ?: "Auto"
	}

	fun setCloudDatacenterPsnow(value: String)
	{
		sharedPreferences.edit().putString(cloudDatacenterPsnowKey, value).apply()
	}

	// Cloud datacenters JSON (matching Qt GetCloudDatacentersJsonPSNOW/SetCloudDatacentersJsonPSNOW)
	val cloudDatacentersJsonPsnowKey get() = resources.getString(R.string.preferences_cloud_datacenters_json_psnow_key)
	fun getCloudDatacentersJsonPsnow(): String
	{
		return sharedPreferences.getString(cloudDatacentersJsonPsnowKey, "") ?: ""
	}

	fun setCloudDatacentersJsonPsnow(json: String)
	{
		sharedPreferences.edit().putString(cloudDatacentersJsonPsnowKey, json).apply()
	}

	// PSCloud datacenter settings (matching Qt GetCloudDatacenterPSCloud/SetCloudDatacenterPSCloud)
	val cloudDatacenterPscloudKey get() = resources.getString(R.string.preferences_cloud_datacenter_pscloud_key)
	fun getCloudDatacenterPscloud(): String
	{
		return sharedPreferences.getString(cloudDatacenterPscloudKey, "Auto") ?: "Auto"
	}

	fun setCloudDatacenterPscloud(value: String)
	{
		sharedPreferences.edit().putString(cloudDatacenterPscloudKey, value).apply()
	}

	// PSCloud datacenters JSON (matching Qt GetCloudDatacentersJsonPSCloud/SetCloudDatacentersJsonPSCloud)
	val cloudDatacentersJsonPscloudKey get() = resources.getString(R.string.preferences_cloud_datacenters_json_pscloud_key)
	fun getCloudDatacentersJsonPscloud(): String
	{
		return sharedPreferences.getString(cloudDatacentersJsonPscloudKey, "") ?: ""
	}

	fun setCloudDatacentersJsonPscloud(json: String)
	{
		sharedPreferences.edit().putString(cloudDatacentersJsonPscloudKey, json).apply()
	}

	// Cloud Play UI state
	private val LAST_CLOUD_SECTION_KEY = "last_cloud_section"
	private val PSCLOUD_FILTER_OWNED_KEY = "pscloud_filter_owned"
	private val LAST_MAIN_TAB_KEY = "last_main_tab"
	private val CLOUD_SORT_STATE_KEY = "cloud_sort_state"
	private val PSCLOUD_STREAMABILITY_FILTER_KEY = "pscloud_streamability_filter"
	private val FAVORITE_GAMES_KEY = "favorite_games"
	private val CONFIRMED_STREAMABLE_KEY = "confirmed_streamable_status"
	private val PSNOW_FILTER_FAVORITES_KEY = "psnow_filter_favorites"
	private val PSCLOUD_FILTER_FAVORITES_KEY = "pscloud_filter_favorites"
	private val LICENSE_AGREED_KEY = "license_agreed"
	private val TOTAL_STREAM_TIME_MS_KEY = "total_stream_time_ms"
	private val GAME_PLAYTIME_KEY = "game_playtime_stats"
	/** Playtime belongs to the profile: the first profile keeps the original key, other profiles get their own. */
	private val playtimeKey: String
		get() = activeDatabaseName(appContext).let { if (it == "chiaki") GAME_PLAYTIME_KEY else "${GAME_PLAYTIME_KEY}_$it" }
	/** Migrated from one-time flag; removed after [lastDonationPromptWallClockMs] is seeded. */
	private val DONATION_STREAM_AUTO_PROMPT_SHOWN_KEY = "donation_stream_auto_prompt_shown"
	private val LAST_DONATION_PROMPT_WALL_MS_KEY = "last_donation_prompt_wall_ms"
	private val DONATION_PAYWALL_SHOW_COUNT_KEY = "donation_paywall_show_count"

	/** Total times the support paywall was opened (1-based after [incrementDonationPaywallShowCount]). */
	val donationPaywallShowCount: Int
		get() = sharedPreferences.getInt(DONATION_PAYWALL_SHOW_COUNT_KEY, 0)

	/** @return New total paywall open count after increment. */
	fun incrementDonationPaywallShowCount(): Int
	{
		val next = donationPaywallShowCount + 1
		sharedPreferences.edit().putInt(DONATION_PAYWALL_SHOW_COUNT_KEY, next).apply()
		return next
	}

	fun getLastCloudSection(): String
	{
		return sharedPreferences.getString(LAST_CLOUD_SECTION_KEY, "psnow") ?: "psnow"
	}

	fun setLastCloudSection(section: String)
	{
		sharedPreferences.edit().putString(LAST_CLOUD_SECTION_KEY, section).apply()
	}

	fun getPsCloudFilterOwned(): Boolean
	{
		return sharedPreferences.getBoolean(PSCLOUD_FILTER_OWNED_KEY, false)
	}

	fun setPsCloudFilterOwned(isOwned: Boolean)
	{
		sharedPreferences.edit().putBoolean(PSCLOUD_FILTER_OWNED_KEY, isOwned).apply()
	}

	fun getLastMainTab(): Int
	{
		return sharedPreferences.getInt(LAST_MAIN_TAB_KEY, 0) // Default to Remote Play (0)
	}

	fun setLastMainTab(tabPosition: Int)
	{
		sharedPreferences.edit().putInt(LAST_MAIN_TAB_KEY, tabPosition).apply()
	}
	
	fun getCloudSortState(): Int
	{
		return sharedPreferences.getInt(CLOUD_SORT_STATE_KEY, 0) // Default to Name: A→Z (0)
	}
	
	fun setCloudSortState(sortState: Int)
	{
		sharedPreferences.edit().putInt(CLOUD_SORT_STATE_KEY, sortState).apply()
	}

	/** PS5 Library streamability filter: 0=All, 1=Streamable, 2=Non-streamable, 3=Not Verified. */
	fun getPsCloudStreamabilityFilter(): Int
	{
		return sharedPreferences.getInt(PSCLOUD_STREAMABILITY_FILTER_KEY, 0)
	}

	fun setPsCloudStreamabilityFilter(filterState: Int)
	{
		sharedPreferences.edit().putInt(PSCLOUD_STREAMABILITY_FILTER_KEY, filterState).apply()
	}

	// Favorite games management
	fun getFavoriteGames(): Set<String>
	{
		return sharedPreferences.getStringSet(FAVORITE_GAMES_KEY, emptySet()) ?: emptySet()
	}
	
	fun addFavoriteGame(productId: String)
	{
		val favorites = getFavoriteGames().toMutableSet()
		favorites.add(productId)
		sharedPreferences.edit().putStringSet(FAVORITE_GAMES_KEY, favorites).apply()
	}
	
	fun removeFavoriteGame(productId: String)
	{
		val favorites = getFavoriteGames().toMutableSet()
		favorites.remove(productId)
		sharedPreferences.edit().putStringSet(FAVORITE_GAMES_KEY, favorites).apply()
	}
	
	fun isFavoriteGame(productId: String): Boolean
	{
		return getFavoriteGames().contains(productId)
	}

	/**
	 * Streamability overrides confirmed by an actual launch attempt (success or Gaikai-rejected
	 * failure), keyed by productId. Takes priority over the catalog-derived best-guess shown
	 * before any real attempt, and persists across library refreshes and app restarts.
	 */
	fun getConfirmedStreamableOverrides(): Map<String, Boolean>
	{
		val json = sharedPreferences.getString(CONFIRMED_STREAMABLE_KEY, null) ?: return emptyMap()
		return try
		{
			val obj = org.json.JSONObject(json)
			val map = mutableMapOf<String, Boolean>()
			obj.keys().forEach { key -> map[key] = obj.getBoolean(key) }
			map
		}
		catch (e: Exception)
		{
			Log.w("Preferences", "Error reading confirmed streamable overrides", e)
			emptyMap()
		}
	}

	fun setConfirmedStreamable(productId: String, streamable: Boolean)
	{
		val current = getConfirmedStreamableOverrides().toMutableMap()
		current[productId] = streamable
		val obj = org.json.JSONObject()
		current.forEach { (key, value) -> obj.put(key, value) }
		sharedPreferences.edit().putString(CONFIRMED_STREAMABLE_KEY, obj.toString()).apply()
	}

	/**
	 * Per-game playtime stats (PS3/PS4 Catalog and PS5 Library), keyed by [CloudGame.productId].
	 * Written by [recordPlaySession] once per stream disconnect (see StreamActivity.flushStreamTimeSegment).
	 */
	fun getGamePlaytimeStats(): Map<String, GamePlaytimeStats>
	{
		val json = sharedPreferences.getString(playtimeKey, null) ?: return emptyMap()
		return try
		{
			val obj = org.json.JSONObject(json)
			val map = mutableMapOf<String, GamePlaytimeStats>()
			obj.keys().forEach { key ->
				val entry = obj.getJSONObject(key)
				map[key] = GamePlaytimeStats(
					totalPlaytimeMs = entry.optLong("totalPlaytimeMs", 0L),
					lastPlayedMs = entry.optLong("lastPlayedMs", 0L),
					longestSessionMs = entry.optLong("longestSessionMs", 0L)
				)
			}
			map
		}
		catch (e: Exception)
		{
			Log.w("Preferences", "Error reading game playtime stats", e)
			emptyMap()
		}
	}

	fun getGamePlaytimeStats(productId: String): GamePlaytimeStats? = getGamePlaytimeStats()[productId]

	fun getLastPlayedMs(productId: String): Long = getGamePlaytimeStats(productId)?.lastPlayedMs ?: 0L

	/**
	 * Records a completed play session against [productId] — accumulates total playtime, bumps
	 * the longest single session if this one was longer, and overwrites the last-played timestamp.
	 */
	fun recordPlaySession(productId: String, sessionDurationMs: Long, sessionStartedWallClockMs: Long)
	{
		if (sessionDurationMs <= 0L) return

		val current = getGamePlaytimeStats().toMutableMap()
		val existing = current[productId]
		current[productId] = GamePlaytimeStats(
			totalPlaytimeMs = (existing?.totalPlaytimeMs ?: 0L) + sessionDurationMs,
			// when it was last played = when the session ended: the start made the card say "30 minutes ago" right
			// after a 30-minute session
			lastPlayedMs = maxOf(existing?.lastPlayedMs ?: 0L, sessionStartedWallClockMs + sessionDurationMs),
			longestSessionMs = maxOf(existing?.longestSessionMs ?: 0L, sessionDurationMs)
		)
		saveGamePlaytimeStats(current)
	}

	/**
	 * [productId] played until [startedWallClockMs] (the stream connecting, then the stream screen leaving), play time
	 * untouched (added at the end by [recordPlaySession]). Home's reload on return runs before the stream screen's
	 * teardown writes the session, so without this the game just played showed in Recently Played 90 s later, and
	 * "played X minutes ago" counted from the start.
	 */
	fun markPlayed(productId: String, startedWallClockMs: Long)
	{
		val current = getGamePlaytimeStats().toMutableMap()
		val existing = current[productId]
		current[productId] = GamePlaytimeStats(
			totalPlaytimeMs = existing?.totalPlaytimeMs ?: 0L,
			lastPlayedMs = startedWallClockMs,
			longestSessionMs = existing?.longestSessionMs ?: 0L
		)
		saveGamePlaytimeStats(current)
	}

	private val cloudRowRemovedKey get() = "${playtimeKey}_cloud_row_removed"

	/** Games taken off the Cloud tab's row (product id -> when). One shows again once it was played after that. */
	fun getCloudRowRemoved(): Map<String, Long> = try
	{
		val obj = org.json.JSONObject(sharedPreferences.getString(cloudRowRemovedKey, null) ?: "{}")
		obj.keys().asSequence().associateWith { obj.optLong(it) }
	}
	catch (e: org.json.JSONException) { emptyMap() }

	fun setCloudRowRemoved(removed: Map<String, Long>)
	{
		sharedPreferences.edit().putString(cloudRowRemovedKey, org.json.JSONObject(removed).toString()).apply()
	}

	private fun saveGamePlaytimeStats(current: Map<String, GamePlaytimeStats>)
	{
		val obj = org.json.JSONObject()
		current.forEach { (key, stats) ->
			val entryObj = org.json.JSONObject()
			entryObj.put("totalPlaytimeMs", stats.totalPlaytimeMs)
			entryObj.put("lastPlayedMs", stats.lastPlayedMs)
			entryObj.put("longestSessionMs", stats.longestSessionMs)
			obj.put(key, entryObj)
		}
		sharedPreferences.edit().putString(playtimeKey, obj.toString()).apply()
	}

	// Filter states for favorites
	fun getPsnowFilterFavorites(): Boolean
	{
		return sharedPreferences.getBoolean(PSNOW_FILTER_FAVORITES_KEY, false)
	}
	
	fun setPsnowFilterFavorites(isFavorites: Boolean)
	{
		sharedPreferences.edit().putBoolean(PSNOW_FILTER_FAVORITES_KEY, isFavorites).apply()
	}
	
	fun getPsCloudFilterFavorites(): Boolean
	{
		return sharedPreferences.getBoolean(PSCLOUD_FILTER_FAVORITES_KEY, false)
	}
	
	fun setPsCloudFilterFavorites(isFavorites: Boolean)
	{
		sharedPreferences.edit().putBoolean(PSCLOUD_FILTER_FAVORITES_KEY, isFavorites).apply()
	}
	
	// License agreement
	fun hasAgreedToLicense(): Boolean
	{
		return sharedPreferences.getBoolean(LICENSE_AGREED_KEY, false)
	}
	
	fun setLicenseAgreed(agreed: Boolean)
	{
		sharedPreferences.edit().putBoolean(LICENSE_AGREED_KEY, agreed).apply()
	}

	val themeColourKey get() = resources.getString(R.string.preferences_theme_colour_key)

	// No get/set here — state lives in AppCompatDelegate.getApplicationLocales() /
	// setApplicationLocales() (AndroidX per-app language), not SharedPreferences. See
	// SettingsFragment's DataStore.getString/putString for the "preferences_app_language_key" branch.
	val appLanguageKey get() = resources.getString(R.string.preferences_app_language_key)

	fun getThemeColour(): String = sharedPreferences.getString(themeColourKey, "pink") ?: "pink"

	fun setThemeColour(value: String) {
		sharedPreferences.edit().putString(themeColourKey, value).apply()
	}

	fun isBlueTheme(): Boolean = getThemeColour() == "blue"

	fun getThemeStyleRes(): Int = when (getThemeColour()) {
		"blue"   -> R.style.AppTheme_Blue
		"green"  -> R.style.AppTheme_Green
		"yellow" -> R.style.AppTheme_Yellow
		"orange" -> R.style.AppTheme_Orange
		else     -> R.style.AppTheme
	}

	/** Like [getThemeStyleRes], but for StreamActivity specifically — StreamTheme.<colour>
	 *  instead of AppTheme.<colour>, since only StreamTheme carries the translucent status/nav
	 *  bar flags the stream screen's window needs to actually fill the screen. */
	fun getStreamThemeStyleRes(): Int = when (getThemeColour()) {
		"blue"   -> R.style.StreamTheme_Blue
		"green"  -> R.style.StreamTheme_Green
		"yellow" -> R.style.StreamTheme_Yellow
		"orange" -> R.style.StreamTheme_Orange
		else     -> R.style.StreamTheme
	}

	private val CONTROLLER_MAPPING_KEY = "controller_mapping_json"
	private val CONTROLLER_EXTRAS_KEY = "controller_extras_json"

	// descriptor = one physical controller (InputDevice.getDescriptor); null = All controllers, what a controller without
	// its own buttons uses
	private fun mappingKey(descriptor: String?) = if(descriptor.isNullOrEmpty()) CONTROLLER_MAPPING_KEY else "$CONTROLLER_MAPPING_KEY:$descriptor"
	private fun extrasKey(descriptor: String?) = if(descriptor.isNullOrEmpty()) CONTROLLER_EXTRAS_KEY else "$CONTROLLER_EXTRAS_KEY:$descriptor"

	/** Has this controller been given its own buttons? */
	fun hasOwnControllerMapping(descriptor: String): Boolean =
		sharedPreferences.contains(mappingKey(descriptor)) || sharedPreferences.contains(extrasKey(descriptor))

	private fun mappingScope(descriptor: String?) = descriptor?.takeIf { it.isNotEmpty() && hasOwnControllerMapping(it) }

	fun saveControllerMapping(mapping: Map<com.metallic.chiaki.session.ControllerAction, com.metallic.chiaki.session.PhysicalInput>, descriptor: String? = null)
	{
		sharedPreferences.edit()
			.putString(mappingKey(descriptor), com.metallic.chiaki.session.PhysicalInput.mappingToJson(mapping))
			.apply()
	}

	/** This controller's buttons, or All controllers' when it has none of its own. */
	fun loadControllerMapping(descriptor: String? = null): Map<com.metallic.chiaki.session.ControllerAction, com.metallic.chiaki.session.PhysicalInput>
	{
		val json = sharedPreferences.getString(mappingKey(mappingScope(descriptor)), null) ?: return emptyMap()
		return com.metallic.chiaki.session.PhysicalInput.mappingFromJson(json)
	}

	fun saveControllerExtras(extras: Map<Int, com.metallic.chiaki.session.ControllerAction>, descriptor: String? = null)
	{
		sharedPreferences.edit()
			.putString(extrasKey(descriptor), com.metallic.chiaki.session.PhysicalInput.extrasToJson(extras))
			.apply()
	}

	fun loadControllerExtras(descriptor: String? = null): Map<Int, com.metallic.chiaki.session.ControllerAction>
	{
		val json = sharedPreferences.getString(extrasKey(mappingScope(descriptor)), null) ?: return emptyMap()
		return com.metallic.chiaki.session.PhysicalInput.extrasFromJson(json)
	}

	/** null: All controllers back to the defaults. A controller: it goes back to using All controllers' buttons. */
	fun clearControllerMapping(descriptor: String? = null)
	{
		sharedPreferences.edit().remove(mappingKey(descriptor)).remove(extrasKey(descriptor)).apply()
	}

	/** Cumulative time spent in connected remote play sessions (client-side estimate). */
	val totalStreamTimeMs: Long
		get() = sharedPreferences.getLong(TOTAL_STREAM_TIME_MS_KEY, 0L)

	fun addTotalStreamTimeMs(deltaMs: Long)
	{
		if (deltaMs <= 0L) return
		val sum = totalStreamTimeMs + deltaMs
		sharedPreferences.edit().putLong(TOTAL_STREAM_TIME_MS_KEY, sum).apply()
	}

	/**
	 * Wall clock: last time the in-stream auto donation prompt ran (dialog or “already supporting” toast).
	 * Used to enforce at most one such prompt per hour; 0 means none yet.
	 */
	var lastDonationPromptWallClockMs: Long
		get()
		{
			var wall = sharedPreferences.getLong(LAST_DONATION_PROMPT_WALL_MS_KEY, 0L)
			if (wall == 0L && sharedPreferences.getBoolean(DONATION_STREAM_AUTO_PROMPT_SHOWN_KEY, false))
			{
				wall = System.currentTimeMillis()
				sharedPreferences.edit()
					.putLong(LAST_DONATION_PROMPT_WALL_MS_KEY, wall)
					.remove(DONATION_STREAM_AUTO_PROMPT_SHOWN_KEY)
					.apply()
				return wall
			}
			return wall
		}
		set(value)
		{
			sharedPreferences.edit()
				.putLong(LAST_DONATION_PROMPT_WALL_MS_KEY, value)
				.remove(DONATION_STREAM_AUTO_PROMPT_SHOWN_KEY)
				.apply()
		}

	// ---------------------------------------------------------------------
	// DualSense wireless output tuning.
	//
	// These are tuning knobs only -- the DualSense feedback stack itself is
	// always on when a DualSense is connected over Bluetooth. Nothing here
	// gates whether haptics / triggers / lightbar run.
	// ---------------------------------------------------------------------

	/** Controller built-in speaker volume, 0..100. */
	val controllerSpeakerVolumeKey = "controller_speaker_volume"
	var controllerSpeakerVolumePercent
		get() = sharedPreferences.getInt(controllerSpeakerVolumeKey, 100)
		set(value) { sharedPreferences.edit().putInt(controllerSpeakerVolumeKey, value.coerceIn(0, 100)).apply() }

	/** Mirror live system audio to the controller speaker / jack. */
	val controllerSpeakerLiveAudioKey = "controller_speaker_live_audio"
	var controllerSpeakerLiveAudio
		get() = sharedPreferences.getBoolean(controllerSpeakerLiveAudioKey, false)
		set(value) { sharedPreferences.edit().putBoolean(controllerSpeakerLiveAudioKey, value).apply() }

	/** Route controller audio to the 3.5mm headphone jack instead of the speaker. */
	val controllerHeadphoneOutputKey = "controller_headphone_output"
	var controllerHeadphoneOutput
		get() = sharedPreferences.getBoolean(controllerHeadphoneOutputKey, false)
		set(value) { sharedPreferences.edit().putBoolean(controllerHeadphoneOutputKey, value).apply() }

	/** One controller's speaker volume (0..100), by Bluetooth address; until it is set, the shared [controllerSpeakerVolumePercent]. */
	fun padSpeakerVolume(address: String?): Int =
		address?.let { sharedPreferences.getInt("pad_speaker_volume_${it.uppercase()}", -1).takeIf { v -> v >= 0 } } ?: controllerSpeakerVolumePercent

	fun setPadSpeakerVolume(address: String?, value: Int)
	{
		if(address == null) controllerSpeakerVolumePercent = value
		else sharedPreferences.edit().putInt("pad_speaker_volume_${address.uppercase()}", value.coerceIn(0, 100)).apply()
	}

	/** A controller's speaker is off at volume 0: nothing plays from it, and when it's Player 1's the console is told the
	 *  audio goes to headphones (StreamActivity.sendAudioRoute) - there's no separate switch. */
	fun padSpeakerEnabled(address: String?): Boolean = padSpeakerVolume(address) > 0

	/** One DualSense's lightbar on Home (outside a stream), by Bluetooth address: off by default (the native look,
	 *  lightbar dark, player LED on); when on, lit in [padHomeLightbarColor] (0xRRGGBB). A stream's colours are untouched. */
	fun padHomeLightbar(address: String?): Boolean =
		address != null && sharedPreferences.getBoolean("pad_home_lightbar_${address.uppercase()}", false)

	fun setPadHomeLightbar(address: String, on: Boolean) =
		sharedPreferences.edit().putBoolean("pad_home_lightbar_${address.uppercase()}", on).apply()

	fun padHomeLightbarColor(address: String?): Int =
		address?.let { sharedPreferences.getInt("pad_home_lightbar_color_${it.uppercase()}", 0x0050FF) } ?: 0x0050FF

	fun setPadHomeLightbarColor(address: String, rgb: Int) =
		sharedPreferences.edit().putInt("pad_home_lightbar_color_${address.uppercase()}", rgb and 0xFFFFFF).apply()

	/** The pad's "Lightbar on Home" cycles through the hues (instead of its colour) while Home is on screen. */
	fun padHomeLightbarRainbow(address: String?): Boolean =
		address != null && sharedPreferences.getBoolean("pad_home_lightbar_rainbow_${address.uppercase()}", false)

	fun setPadHomeLightbarRainbow(address: String, on: Boolean) =
		sharedPreferences.edit().putBoolean("pad_home_lightbar_rainbow_${address.uppercase()}", on).apply()

	/** How bright the pad's "Lightbar on Home" is, 10..100 % (the colour scaled: the lightbar has no brightness of its own). */
	fun padHomeLightbarBrightness(address: String?): Int =
		address?.let { sharedPreferences.getInt("pad_home_lightbar_brightness_${it.uppercase()}", 100) } ?: 100

	fun setPadHomeLightbarBrightness(address: String, pct: Int) =
		sharedPreferences.edit().putInt("pad_home_lightbar_brightness_${address.uppercase()}", pct.coerceIn(10, 100)).apply()

	/** One controller's headphone-jack volume (0..100), by Bluetooth address; until set, [controllerHeadphoneVolumePercent]. */
	fun padHeadphoneVolume(address: String?): Int =
		address?.let { sharedPreferences.getInt("pad_headphone_volume_${it.uppercase()}", -1).takeIf { v -> v >= 0 } } ?: controllerHeadphoneVolumePercent

	fun setPadHeadphoneVolume(address: String?, value: Int)
	{
		if(address == null) controllerHeadphoneVolumePercent = value
		else sharedPreferences.edit().putInt("pad_headphone_volume_${address.uppercase()}", value.coerceIn(0, 100)).apply()
	}

	/** Headphone jack volume, 0..100. Independent of [controllerSpeakerVolumePercent]. */
	val controllerHeadphoneVolumeKey = "controller_headphone_volume"
	var controllerHeadphoneVolumePercent
		get() = sharedPreferences.getInt(controllerHeadphoneVolumeKey, 100)
		set(value) { sharedPreferences.edit().putInt(controllerHeadphoneVolumeKey, value.coerceIn(0, 100)).apply() }


	/** Auto-switch speaker <-> headphone when the jack is plugged / unplugged. */
	val controllerAutoSwitchOutputKey = "controller_auto_switch_output"
	var controllerAutoSwitchOutput
		get() = sharedPreferences.getBoolean(controllerAutoSwitchOutputKey, true)
		set(value) { sharedPreferences.edit().putBoolean(controllerAutoSwitchOutputKey, value).apply() }
}
