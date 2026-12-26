package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Test switches (sidebar -> Settings -> Debug), read from any thread. Defaults = what the app ships with. Once a new version
 * has proven itself its switch goes and the value stays here, "fixed"; a value saved while it was a choice is no longer read.
 */
object DebugFlags {
    private const val FILE = "cloudpad_debug_flags"
    private var prefs: SharedPreferences? = null

    // Mirroring one engine's reports to every DualSense is gone for good (2026-10-23): the per-controller engines
    // replaced it, and mirrored reports gave each pad a second, interleaved audio stream.
    const val mirrorControllerOutput = false
    val perControllerNavigation = true   // fixed (was a Debug choice); PadNavigator instead of Android's shared synthetic D-pad
    val playerOneOnlyMenus = true   // fixed (was a Debug choice); InputGate
    val keepSpeakerRoutingInState = true   // fixed (was a Debug choice); review fix #6: don't force speakerRegularBtOutput=false
    val jackPolling = true   // fixed (was a Debug choice); 1 s jack getReport poll during streams
    val perControllerEngines = true   // fixed (was a Debug choice); one output engine per DualSense (replaces mirroring)
    val rumbleThroughWriter = true   // fixed (was a Debug choice); review fix #4: classic rumble sent by the writer thread
    val fullStateCarriers = true   // fixed (was a Debug choice); review fix #7: no two-frame catch-up carrier (it drops triggers/LEDs)
    val hapticsSingleClock = true   // fixed (was a Debug choice); review #3/#4/#10: writer packetizes on its own clock, 70 ms max lead
    /** Haptics 16 -> 8 bit: Sony's PS5 quantiser trunc(x * 127 / 32768), the default (the firmware's own) vs the
     *  rounded x / 256 (zeroes less quiet detail, a little "fuller" on subtle textures) for comparison. */
    val hapticsSonyQuantizer = true   // fixed (was a Debug choice)
    /** The console's rumble plays even while HD haptics carry signal (off, it was left out then) */
    val rumbleUnderHaptics = true   // fixed (was a Debug choice)
    /** Debug "Haptics: record 20 s": when it was last pressed (each engine records once per press). Not saved */
    @Volatile var hapticsRecordAt = 0L
    /** Debug "Haptics: Sony client filter": the PS5 client's own interpolation filter on the lane (on = as Sony). Live */
    val hapticsSonyFilter = true   // fixed (was a Debug choice)
    /** Debug "Haptics: gap repair", on: the holes Remote Play leaves in the haptics lane filled (HapticGapRepair). Sony's
     *  client plays them, and a clean 250 Hz footstep then comes out as a weak tick over a false 62.5 Hz thump
     *  (HAPTICS_CONVERSION_ANDROID.md 15). Live. Key V2: the old one was saved off while comparing */
    val hapticsGapRepair = true   // fixed (was a Debug choice)
    /** Debug "Haptics: both handles", with the gap repair on: the console overwrites the right handle's haptics with the
     *  left's, all but 1 in 16 samples; they are rebuilt and each handle gets its own (HapticHandleSplit). Off = the
     *  left's on both, the right's a faint tick. Live */
    val hapticsBothHandles = true   // fixed (was a Debug choice)
    /** Debug "Haptics: fuller right side": right effects the left never played have their few samples joined up instead of
     *  played as faint ticks (HapticHandleSplit.joinRight). Live */
    @Volatile var hapticsJoinRight = true
    /** Debug "Controller: mute button": the pad's mute button mutes the mic of a Remote Play stream, its light stays on
     *  (our reports leave both to Android) and a notice says which */
    @Volatile var micButton = false
    /** Debug "Haptics: strength": index into [HAPTICS_STRENGTHS], on top of the console's own setting. Live */
    val HAPTICS_STRENGTHS = doubleArrayOf(1.0, 0.75, 0.5)
    @Volatile var hapticsStrengthIndex = 0
    val hapticsStrength: Double get() = HAPTICS_STRENGTHS[hapticsStrengthIndex.coerceIn(0, HAPTICS_STRENGTHS.size - 1)]
    /** Debug "Haptics: reserve": how much haptics waits before playing, so a Wi-Fi stall up to that long isn't felt. 50 =
     *  Sony's client; more is that much later on every effect. Live, from the next pause on */
    val HAPTICS_RESERVES_MS = intArrayOf(50, 60, 70, 80, 90, 110)
    @Volatile var hapticsReserveIndex = 0
    val hapticsReserveMs: Int get() = HAPTICS_RESERVES_MS[hapticsReserveIndex.coerceIn(0, HAPTICS_RESERVES_MS.size - 1)]
    // The DualSense Bluetooth packets as the PS5 sends them (kernel 11.40, HAPTICS_CONVERSION_ANDROID.md 14b). All live
    /** Debug "PS5 match: power saving off": state byte 9 is 0x00. Off = 0x0F (touch, motion, haptics, audio power save),
     *  copied from a one-time connect packet and sent with every haptics packet */
    val ps5NoPowerSave = true   // fixed (was a Debug choice)
    /** Debug "PS5 match: haptics flags": the pad's low-pass left alone, no rumble bit during haptics. Off = both sent */
    val ps5HapticsFlags = true   // fixed (was a Debug choice)
    /** Debug "PS5 match: audio header": the 0x91 block with only the PS5's fields, and the speaker path in the state. Off =
     *  all fields, the buffer size in the three volumes too and the packet counter one field late */
    val ps5AudioHeader = true   // fixed (was a Debug choice)
    /** Debug "PS5 match: play leftovers": the samples left of the right handle's effects are played (gap repair off only), as Sony's client does (then every
     *  byte is the same as its chain gives). Off = taken out (HapticStaleSamples) */
    val hapticsPlayLeftovers = true   // fixed (was a Debug choice)
    /** Debug "PS5 match: controller buffer", one pad: index into [PAD_BUFFERS]; the PS5 uses 0x28 */
    val PAD_BUFFERS = intArrayOf(0x80, 0x60, 0x50, 0x40, 0x30, 0x28)
    @Volatile var padBufferIndex = 0
    val padBuffer: Int get() = PAD_BUFFERS[padBufferIndex.coerceIn(0, PAD_BUFFERS.size - 1)]
    val polyphaseResampler = true   // fixed (was a Debug choice); review #7: stateful 15/16 polyphase 48->45 kHz for controller audio
    // 2+ pads: 0x39 two-frame speaker carriers (half the reports per pad). On (2026-10-23, TV): our side sent 0x36 on
    // time for two pads, yet both stuttered - Android's only HID send path (BluetoothHidHost.sendData, a hex string)
    // costs the TV's Bluetooth service a hex parse + an error-level log line per report on 4 small cores, so the limit
    // is reports per second, not bytes. 0x39 halves them (+10.7 ms) and sounded better. Key "twoFrameV2": the old
    // saved "off" from the 0x36 test must not override this default.
    val twoFrameCarriers = true   // fixed (was a Debug choice)
    /** Multiplayer controller-side audio buffer (latencyScale for the 0x36 / 0x39 carriers), index into [MULTI_LATENCY_SCALES]. */
    // ~200 ms default (2026-10-23 TV test: 180 had occasional stutters, 230 sounded good); key "multiLatencyV2" so an
    // index saved against the old 4-option list does not carry over
    val MULTI_LATENCY_SCALES = intArrayOf(0x80, 0xA0, 0xC0, 0xE0, 0xFF)
    @Volatile var multiPadLatencyIndex = 3
    val multiPadLatencyScale: Int get() = MULTI_LATENCY_SCALES[multiPadLatencyIndex.coerceIn(0, MULTI_LATENCY_SCALES.size - 1)]
    // HEVC decoder experiments (1440p / 4K went black on the Mi TV: the decoder wanted 12 buffers, could hold 10)
    @Volatile var hevcLowLatency = false
    @Volatile var hevcNoMaxSize = false
    /** Stream sockets marked DSCP EF (high priority, Wi-Fi video queue), as the PS5's own cloud client does. */
    val packetPriority = true   // fixed (was a Debug choice)
    /** Packet-receive and input-send threads at nice -8, send buffer / congestion at -4 (below the -16/-19 audio threads). */
    val streamThreadPriority = true   // fixed (was a Debug choice)
    /** The PS4 background on the Remote Play page without a PS4, with memory / frame rate logged (tag Ps4Backdrop). */
    val previewPs4Backdrop = false   // fixed (was a Debug choice)
    /** A Home tab before Remote Play and Cloud: widgets now, the recently played row next. */
    /** The Home tab's trophies widget in its small size. */
    /** With the Home tab on: 0 the app opens on Home, 1 on Remote Play, 2 on Cloud. */
    var homeStartTab by mutableStateOf(0)
    /** Plain 0x31 reports in the Linux driver's layout (tag 0x10, state one byte later), to test whether the pad acts on them. */
    val report31LinuxForm = false   // fixed (was a Debug choice)
    /** The ribbon's old drawing (animated Path + anti-aliased lines), to compare looks and memory with the triangles. */
    val ribbonOldDrawing = false   // fixed (was a Debug choice)
    /** One selector per screen that glides between items on a spring (PS5), instead of a ring per item crossfading. */
    val glideSelector = true   // fixed (was a Debug choice)
    /** The time at the right end of the Home top bar, like the PS5's. */
    var topBarClock by mutableStateOf(false)
    /** The status wash behind the New Gen Wave at 20% instead of 50%. */
    val homeWashDark = false   // fixed (was a Debug choice)
    /** Debug "Preview: cloud close dissolve": closing a cloud stream dissolves its last frame into Home */
    /** Debug "Preview: stream side menu": Home's side menu opens as it looks during a cloud stream (temporary) */
    val previewStreamMenu = false   // fixed (was a Debug choice)
    /** Debug "Preview: PS5 selector fade": instant in, 0.2 s out, 3x faster out while scrolling fast (firmware UI2) */
    val ps5SelectorFade = true   // fixed (was a Debug choice)
    /** Debug "Preview: app opening animation": Home revealed bottom to top when the app opens */
    val appOpenReveal = true   // fixed (was a Debug choice)
    /** Debug "Home background tint" behind the New Gen Wave: 0 status wash (as before), 1 strand glow, 2 deep strand blue */
    val homeTint = 0   // fixed (was a Debug choice)
    /** Debug "Tint brightness" 0..100 (50 = the status wash's usual 5%) */
    val homeTintLevel = 20   // fixed (was a Debug choice)
    /** Debug "Clock weight": the top-bar clock's font weight, 0 Regular (400), 1 Medium, 2 Semibold, 3 Bold */
    val clockWeight = 0   // fixed (was a Debug choice)
    @Volatile var lowestLatencyVideo = false   // vsync pacer holds 1 frame instead of 2-3 (~16-33 ms less, less smoothing)
    /** Debug "Frame generation": the stream menu offers it (Picture quality). Only where the graphics driver has it
     *  (stream/FrameGenSupport). Next stream */
    @Volatile var frameGenOffered = false
    /** The stream menu's own rows for it, live: 0 off, 1 at most twice the game's frames, 2 as many as the screen shows */
    @Volatile var frameGenMode = 0
    /** How far ahead a frame is predicted: index into [FRAME_GEN_REACH] */
    val FRAME_GEN_REACH = floatArrayOf(1f, 0.75f, 0.5f)
    @Volatile var frameGenReachIndex = 0
    /** 0 the game's own frame rate is found by comparing frames, 1 every frame is a new one (60 fps games, no comparing) */
    @Volatile var frameGenPace = 0
    /** How much further ahead everything is shown, in ms: index into [FRAME_GEN_AHEAD] */
    val FRAME_GEN_AHEAD = intArrayOf(0, 8, 16)
    @Volatile var frameGenAheadIndex = 1
    /** bits for the native decoder: see video-decoder.h */
    val videoDecoderOptions: Int get() = (if (hevcLowLatency) 0x1 else 0) or (if (hevcNoMaxSize) 0x2 else 0) or
        (if (lowestLatencyVideo) 0x4 else 0)
    val steadyTwoFrame = true   // fixed (was a Debug choice); 0x39 by pads in the stream, not by whose audio is live this moment
    // Main stream audio (2026-10-23, from libchiaki-core): 160 kbps stereo like Sony's clients (off = the console's
    // own 64); libopus for Remote Play (no phase inversion, loss concealment, surround) instead of MediaCodec.
    // Surround / 3D Audio are a real setting (Remote Play -> Audio), not a switch here.
    // 160 kbps stereo as libchiaki-core sends it. Our fecMode 2 (temporal redundancy: each packet repeats the two
    // frames before it) costs 3x on the wire like their fecMode 1 = ~480 kbps, under the PS5's ~800 kbps audio
    // ceiling; the PS5 crashes on record were surround at 416 kbps (~1.25 Mbps) and fecMode 0 (key "audio160V3": the
    // earlier "off" default doesn't carry over)
    val audio160Kbps = true   // fixed (was a Debug choice)
    /** The "Debug (temporary)" settings are hidden from testers; pressing About > Version 7 times shows / hides them. */
    var debugMenuVisible by mutableStateOf(false)
    val nativeOpusAudio = true   // fixed (was a Debug choice)
    /** cloud idle timeout shortened to 1 minute (warnings at 30 and 50 s) to test it without waiting 20 */
    val idleTimeoutTest = false   // fixed (was a Debug choice)
    /** PSN cloud co-op A/B (PSN_CLOUD_MULTIPLAYER_FINAL_HANDOFF): 0 off, 1 = A (P1 + P2 in homeShare.accountIdList),
     *  2 = B (P1 only, the control). Read when the cloud launch request is built. */
    val homeShareTest = 0   // fixed (was a Debug choice)
    /** PS Now PS4 titles launched as a physical PS4 (orbis / ps4, the PS4 agent, rp4p.2.5.3, DS4, protocolVersion 15,
     *  the server's own Takion pick) instead of the PS5 profile: does a padspk lane come with the PS4 identity */
    val psNowOrbisTest = false   // fixed (was a Debug choice)
    /** A Bluetooth device with a microphone connected: player 1's pad on 0x39 (two frames a report, half as many
     *  reports). Off = 0x36 as without one, to compare the pad's input holes with Bluetooth headphones on */
    val btMicTwoFrame = true   // fixed (was a Debug choice)
    /** AUDIOSTATE/FULL at stream start: 0 the 7.1 bed (as Sony's client), 1 front L/R only, 2 not sent. A test for a
     *  game keeping the pad's sounds in the main mix as well as on the pad speaker */
    @Volatile var audioFullMode = 0
    /** Trophies screens and the Cloud library over a still, blurred picture of Home, their cards see-through (BlurBackdrop) */
    val seeThroughMenus = false   // fixed (the blurred-Home option, replaced by wave only + see-through blur)
    /** Debug "See-through blur": the see-through screens over a blurred picture (0 off = clear, 1 light, 2 medium,
     *  3 strong); live over a stream's video, a still of Home on Home (LiveBlur) */
    var seeThroughBlur by mutableStateOf(0)
    /** Debug "Remote Play card: game art": how strongly the game you're in shows behind the console icon on the stream
     *  menu's Close stream card, in %. 0 = not at all */
    var remoteCardArt by mutableStateOf(20)
    /** The tag on the selected tile in Home's Recently Played row, in % of the Cloud library's
     *  (was 80 from 2026-12-16: the widest tag, PS5 + PS4 with Remote Play and cloud, fits up to about 91 % of the 130 dp tile) */
    val homeTileTagSize = 90   // fixed (was a Debug choice)
    /** Debug "See-through, wave only": the trophy screens, the Cloud library and the side menu over Home's LIVE background with
     *  Home's UI faded out (no snapshot, no blur), their cards and the side panel see-through */
    var seeThroughWaveOnly by mutableStateOf(false)
    /** Debug "Preview: extra PS4 console": a PS4 in rest mode after your consoles on the Remote Play tab (PreviewConsole) */
    var previewPs4Console by mutableStateOf(false)
    /** Debug "Screenshots: consoles show online": every console on Home and Remote Play shows as Ready (for store
     *  screenshots and the trailer, nothing is woken or connected). Applies at once */
    var screenshotConsolesOnline by mutableStateOf(false)
    /** Debug "Release end card": after a cloud stream's close dissolve the wave sinks, turns green to blue and the logo
     *  with "ChiakiTV / Release" comes up instead of Home (ReleaseCard); any button brings Home back */
    var releaseEndCard by mutableStateOf(false)
    /** Debug "Live blur (system)": Android 12's window blur behind the see-through screens (full quality, live, over
     *  the game too) where the device has it; else the CPU blur (LiveBlur) */
    var systemBlur by mutableStateOf(false)
    /** Debug "Preview: launch ripple via OpenGL": the launch transition drawn with OpenGL, the way Android 11 / 12 can
     *  run it (their drawing has no shaders), forced on newer devices too so it can be checked there */
    var glLaunchRipple by mutableStateOf(false)
    /** Debug "Preview: widget art fades for any game": the Recently Played widget's art fades out while any game's art is
     *  behind Home (the default), not only its own game's */
    val recentArtFadeAny = true   // fixed (was a Debug choice)
    /** Debug "Widget text: <widget>": its emphasised texts (title, value), by Home widget id: 0 Bold (W600
     *  drew Noto's 700), 1 Semibold (a real 600), 2 Medium - the default, 3 Regular. Applies at once */
    val WIDGET_WEIGHT_IDS = listOf("recent", "trophies", "wishlist", "friends", "controllers")
    val widgetWeights = androidx.compose.runtime.mutableStateMapOf<String, Int>()
    fun widgetWeight(id: String): Int = widgetWeights[id] ?: 2
    /** FULL's speaker mask for [audioFullMode], null = FULL not sent */
    val audioFullBits: Int? get() = when (audioFullMode) { 1 -> 0x03; 2 -> null; else -> 0xff }

    /** Debug "Phone layout": the phone's screens on a tablet too, to try them there (phones always have them). Off by
     *  default; Home restarts when it's switched */
    var phoneLayout by mutableStateOf(false)
    /** Debug "Phone menus: narrower": the side menu sideways and the stream menu 294 dp wide (the default), 304 before */
    var narrowMenus by mutableStateOf(true)
    /** Phones: the cloud library's flowing sparkles on the Remote Play tab too */
    var remoteSparkles by mutableStateOf(false)
    /** Debug "Stream menu: game colour", on a phone: the panel takes a little of the game's colour (SideTint) */
    var streamMenuTint by mutableStateOf(false)
    /** Debug "Stream menu: game colour on cards": its cards and buttons too */
    var streamCardTint by mutableStateOf(false)

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        phoneLayout = p.getBoolean("phoneLayout", phoneLayout)
        narrowMenus = p.getBoolean("narrowMenus", narrowMenus)
        remoteSparkles = p.getBoolean("remoteSparkles", remoteSparkles)
        streamMenuTint = p.getBoolean("streamMenuTint", streamMenuTint)
        streamCardTint = p.getBoolean("streamCardTint", streamCardTint)
        hapticsJoinRight = p.getBoolean("hapticsJoinRight", hapticsJoinRight)
        micButton = p.getBoolean("micButton", micButton)
        hapticsStrengthIndex = p.getInt("hapStrengthV2", hapticsStrengthIndex)
        hapticsReserveIndex = p.getInt("hapReserve", hapticsReserveIndex)
        padBufferIndex = p.getInt("padBuffer", padBufferIndex)
        multiPadLatencyIndex = p.getInt("multiLatencyV2", multiPadLatencyIndex)
        frameGenOffered = p.getBoolean("frameGenOffered", frameGenOffered)
        frameGenMode = p.getInt("frameGenMode", if (p.getBoolean("frameGenOn", false)) 2 else 0)   // was a switch for one build
        frameGenReachIndex = p.getInt("frameGenReach", frameGenReachIndex)
        frameGenPace = p.getInt("frameGenPace", frameGenPace)
        frameGenAheadIndex = p.getInt("frameGenAhead", frameGenAheadIndex)
        hevcLowLatency = p.getBoolean("hevcLowLatency", hevcLowLatency)
        hevcNoMaxSize = p.getBoolean("hevcNoMaxSize", hevcNoMaxSize)
        lowestLatencyVideo = p.getBoolean("lowestLatencyVideo", lowestLatencyVideo)
        runCatching { com.metallic.chiaki.lib.setStreamPacketPriority(packetPriority) }
        homeStartTab = p.getInt("homeStartTab", homeStartTab)
        topBarClock = p.getBoolean("topBarClock", topBarClock)
        runCatching { com.metallic.chiaki.lib.setStreamThreadPriority(streamThreadPriority) }
        debugMenuVisible = p.getBoolean("debugMenuVisible", false)
        audioFullMode = p.getInt("audioFullMode", audioFullMode)
        seeThroughBlur = p.getInt("seeThroughBlur", seeThroughBlur)
        remoteCardArt = p.getInt("remoteCardArt", remoteCardArt)
        seeThroughWaveOnly = p.getBoolean("seeThroughWaveOnly", seeThroughWaveOnly)
        previewPs4Console = p.getBoolean("previewPs4Console", previewPs4Console)
        screenshotConsolesOnline = p.getBoolean("screenshotConsolesOnline", screenshotConsolesOnline)
        releaseEndCard = p.getBoolean("releaseEndCard", releaseEndCard)
        systemBlur = p.getBoolean("systemBlur", systemBlur)
        glLaunchRipple = p.getBoolean("glLaunchRipple", glLaunchRipple)
        // Medium became the default (2026-12-06): saved picks from before it go once, so every widget starts on Medium
        if (p.getInt("ww_defaultVersion", 0) < 2) p.edit().apply { WIDGET_WEIGHT_IDS.forEach { remove("ww_$it") } }
            .putInt("ww_defaultVersion", 2).apply()
        for (id in WIDGET_WEIGHT_IDS) widgetWeights[id] = p.getInt("ww_$id", 2)
    }

    fun set(key: String, value: Boolean) {
        when (key) {
            "topBarClock" -> topBarClock = value
            "phoneLayout" -> phoneLayout = value
            "narrowMenus" -> narrowMenus = value
            "remoteSparkles" -> remoteSparkles = value
            "streamMenuTint" -> streamMenuTint = value
            "streamCardTint" -> streamCardTint = value
            "hapticsJoinRight" -> hapticsJoinRight = value
            "micButton" -> micButton = value
            "frameGenOffered" -> frameGenOffered = value
            "hevcLowLatency" -> hevcLowLatency = value
            "hevcNoMaxSize" -> hevcNoMaxSize = value
            "lowestLatencyVideo" -> lowestLatencyVideo = value
            "debugMenuVisible" -> debugMenuVisible = value
            "seeThroughWaveOnly" -> seeThroughWaveOnly = value
            "previewPs4Console" -> previewPs4Console = value
            "screenshotConsolesOnline" -> screenshotConsolesOnline = value
            "releaseEndCard" -> releaseEndCard = value
            "systemBlur" -> systemBlur = value
            "glLaunchRipple" -> glLaunchRipple = value
        }
        prefs?.edit()?.putBoolean(key, value)?.apply()
    }

    fun setInt(key: String, value: Int) {
        when (key) {
            "multiLatencyV2" -> multiPadLatencyIndex = value
            "hapStrengthV2" -> hapticsStrengthIndex = value
            "hapReserve" -> hapticsReserveIndex = value
            "padBuffer" -> padBufferIndex = value
            "frameGenMode" -> frameGenMode = value
            "frameGenReach" -> frameGenReachIndex = value
            "frameGenPace" -> frameGenPace = value
            "frameGenAhead" -> frameGenAheadIndex = value
            "homeStartTab" -> homeStartTab = value
            "audioFullMode" -> audioFullMode = value
            "seeThroughBlur" -> seeThroughBlur = value
            "remoteCardArt" -> remoteCardArt = value
            else -> if (key.startsWith("ww_")) widgetWeights[key.removePrefix("ww_")] = value
        }
        prefs?.edit()?.putInt(key, value)?.apply()
    }
}
