// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.metallic.chiaki.lib.TriggerEffectsEvent
import com.metallic.chiaki.dualsense.DualSenseBtAudioHapticsBuilder
import com.metallic.chiaki.dualsense.DualSenseBtHidBridge
import com.metallic.chiaki.dualsense.DualSenseBtReportBuilder
import com.metallic.chiaki.dualsense.DualSenseBtSpeakerAudio
import com.metallic.chiaki.dualsense.DualSenseInfoParser
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.stream.AudioOutputRoute
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.PI

class DualSenseBtStreamFeedback(
    context: Context,
    /** Own report state when this engine drives one specific controller (null = shared default, old behaviour). */
    val reportContext: DualSenseBtReportBuilder.ReportContext? = null,
    /** Bluetooth address this engine is bound to (null = the bridge's usual "most likely DualSense"). */
    pinnedAddress: String? = null,
) : ControllerSpeakerBus.PadAudioConsumer
{
    /** Bound controller; set once more by [pinTo] when a stream that started with none gets its first DualSense. */
    @Volatile var pinnedAddress: String? = pinnedAddress
        private set

    /**
     * The stream started with no controller, so this is the shared engine; [address] is the first DualSense to connect.
     * It becomes that pad's own engine, so the pad has one writer: a second engine for it (and this one still sending
     * to whatever DualSense it found) meant two report streams on one pad, the speaker full of static.
     */
    fun pinTo(address: String)
    {
        if(pinnedAddress != null) return
        pinnedAddress = address
        bridge?.let { it.mirrorOutputToAllDualSenses = false; it.pin(address) }
    }

    /** Stream controller slot of this engine's pad: its own pad-speaker channel (Takion type 6 + slot) plays here. */
    @Volatile override var padSlot: Int = 0

    data class TestOutputState(
        val playerLedBrightness: Int,
        val playerLedMask: Int,
        val lightbarRed: Int,
        val lightbarGreen: Int,
        val lightbarBlue: Int,
        val triggerStateReport: ByteArray?,
        val leftTriggerControllerData: ByteArray?,
        val rightTriggerControllerData: ByteArray?,
    )
    companion object
    {
        /** Singleton owned by ControllerBtForegroundService — keeps BT alive when app is backgrounded. */
        @Volatile private var _shared: DualSenseBtStreamFeedback? = null
        val shared: DualSenseBtStreamFeedback? get() = _shared
        fun acquireShared(context: android.content.Context): DualSenseBtStreamFeedback =
            _shared ?: DualSenseBtStreamFeedback(context.applicationContext).also { _shared = it }
        fun releaseShared() { _shared = null }

        private const val PCM16_FRAME_BYTES = 4
        private const val BT_PACKET_SAMPLE_BYTES = 64
        private const val BT_HAPTICS_OUTPUT_FRAMES = BT_PACKET_SAMPLE_BYTES / 2
        // Chiaki's live haptics sink delivers 3 kHz stereo PCM16 blocks. A Bluetooth
        // haptics report carries 32 stereo actuator samples and is sent every 10.667 ms:
        // 32 / 0.010667s = 3000 Hz. Consume 32 source frames per report so the source
        // ring and controller output ring run at the same rate. The old 30->32 per
        // packet stretch consumed only 2812.5 source frames/sec and slowly built stale
        // backlog before dropping packets.
        private const val NATIVE_HAPTICS_BLOCK_FRAMES_STREAM = BT_HAPTICS_OUTPUT_FRAMES
        private const val NATIVE_HAPTICS_BLOCK_FRAMES_TESTER = 32
        private const val NATIVE_HAPTICS_BLOCK_BYTES_STREAM = NATIVE_HAPTICS_BLOCK_FRAMES_STREAM * PCM16_FRAME_BYTES
        private const val REMOTE_PLAY_HAPTICS_FRAME_BYTES = 30 * PCM16_FRAME_BYTES
        private const val NATIVE_HAPTICS_CALLBACK_FRAMES_STREAM = 90
        private const val NATIVE_HAPTICS_CALLBACK_BYTES_STREAM = NATIVE_HAPTICS_CALLBACK_FRAMES_STREAM * PCM16_FRAME_BYTES
        // Larger source staging reduces underrun risk when callbacks arrive in bursts.
        // This keeps a few callback blocks buffered before the packetizer drains them
        // into the output ring.
        private const val NATIVE_HAPTICS_STAGING_CAPACITY_BYTES = 7680
        // keep controller data inside live packets so triggers and lightbar stay in sync.
        private const val USE_COMBINED_BT_HAPTICS = true
        /** Single-clock haptics: most source data kept waiting for the writer (70 ms = 210 frames at 3 kHz). */
        // Sony's client (gaikai-player 0x8BC10 / libScePSNowGkp 0x82BF0): starts at 5 source units, drops whole oldest
        // units above 7, i.e. a 50 ms reserve ([HAPTICS_JITTER_RESERVE_NS]) and a 70 ms ceiling. Wi-Fi delivers a
        // burst after a stall; what exceeds this is dropped from the oldest end rather than played late.
        // Both follow Debug "Haptics: reserve" (50 to 110 ms), the ceiling 20 ms above it; 3 frames a millisecond.
        private val HAPTICS_SINGLE_CLOCK_MAX_LEAD_BYTES: Int
            get() = (com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsReserveMs + 20) * 3 * PCM16_FRAME_BYTES
        /** No audio / haptics carrier for this long: treat the pad's combined route as gone and re-arm before the next. */
        private const val ROUTE_IDLE_REARM_NS = 30_000_000_000L
        /** Speaker preview length in two-frame packets (~21.3 ms each). */
        private const val PREVIEW_PACKET_LIMIT = 20

        /** Engines whose pad has headphones plugged in right now (any = the main mix goes to the jacks). */
        private val pluggedJacks: MutableSet<DualSenseBtStreamFeedback> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile private var anyJackApplied = false
        /** A controller has headphones in its jack right now (an engine for it is running). */
        val anyJackPlugged: Boolean get() = pluggedJacks.isNotEmpty() || usbJack
        /** The jack of the pad on the cable, which has no engine here (DualSenseUsb). */
        @Volatile private var usbJack = false
        internal fun setUsbJack(plugged: Boolean) { usbJack = plugged; applyAnyJackRoute() }
        /** Stream: switches the main mix between the tablet and the controllers' jacks. */
        @Volatile var anyJackListener: ((Boolean) -> Unit)? = null
        /** Any pad's jack changed (its player slot, plugged): the stream screen's notification cards. */
        @Volatile var jackNoticeListener: ((Int, Boolean) -> Unit)? = null
        /** Player 1's mute button (Debug "Controller: mute button"), read with the jack: up to 1.5 s after the press.
         *  (muted, pressed): not pressed = how the controller is on its first reading, or once it's back after a drop. */
        @Volatile var micMuteListener: ((Boolean, Boolean) -> Unit)? = null

        private fun applyAnyJackRoute()
        {
            val any = anyJackPlugged
            synchronized(pluggedJacks) {
                if(any == anyJackApplied)
                    return
                anyJackApplied = any
            }
            ControllerSystemAudioService.audioOutputRoute = if(any) AudioOutputRoute.HEADPHONE else AudioOutputRoute.SPEAKER
            anyJackListener?.invoke(any)
        }

        /** Debug test tones are quiet (the volume preview clip stays at its normal level). */
        private const val TEST_TONE_AMPLITUDE = 3500.0

        /** Encoded test tones by duration, shared by every engine: encoding a few seconds of Opus delayed the tone. */
        private val toneCache = java.util.concurrent.ConcurrentHashMap<Int, List<DualSenseBtSpeakerAudio.DualFramePacket>>()

        /** The volume slider's click (assets), encoded once and shared by every engine. */
        private const val VOLUME_CLICK_ASSET = "sounds/volume_click.wav"
        @Volatile private var volumeClickPackets: List<DualSenseBtSpeakerAudio.DualFramePacket>? = null

        /** Encode tones ahead of time (off the UI thread) so a test's speaker starts immediately. */
        fun warmTestTones(vararg durationsMs: Int) = Thread {
            for(d in durationsMs)
                if(d > 0 && !toneCache.containsKey(d))
                    runCatching { DualSenseBtSpeakerAudio.generateTestTonePackets(d, amplitude = TEST_TONE_AMPLITUDE) }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }?.let { toneCache[d] = it }
        }.apply { isDaemon = true; start() }
        private const val USE_DIRECT_BT_HAPTICS_REPORT = false
        private const val SEND_DIRECT_36_WAKE_PACKET_ON_ARM = true
        private const val COMBINED_ROUTE_SETTLE_MS = 80L
        private const val COMBINED_ROUTE_LED_SETTLE_MS = 100L
        // speaker route off -> re-arm gap at every stream start / resume (see armCombinedHapticsRouteIfNeeded)
        private const val AUDIO_ROUTE_RESET_MS = 150L
        private const val VISUAL_WARMUP_MS = 0L
        private const val HAPTICS_PRIME_SETTLE_MS = 60L
        private const val HAPTICS_REPRIME_COOLDOWN_MS = 80L
        private const val WRITER_JOIN_TIMEOUT_MS = 300L
        private const val FAST_STATE_REPORT_MIN_INTERVAL_MS = 16L
        private const val FAST_STATE_REPORT_MIN_INTERVAL_DURING_HAPTICS_MS = 32L
        private const val SLOW_STATE_REPORT_MIN_INTERVAL_DURING_HAPTICS_MS = 96L
        private const val HAPTICS_KEEPALIVE_GRACE_PERIODS = 10L
        private const val HAPTICS_DRAIN_RESET_GRACE_PERIODS = 24L
        private const val HAPTICS_QUEUE_PACKET_LIMIT = 32
        // App-side lead only hides source/packetizer jitter; it cannot fix Bluetooth HID
        // delivery jitter after sendData accepts the report. Six packets is ~64 ms: enough
        // to avoid a thin app queue without adding the 12-packet test's obvious delay.
        private const val HAPTICS_OUTPUT_LEAD_TARGET_PACKETS = 6
        /*
         * FIX 1 (2026-08-31): the drop threshold is now SEPARATE from the lead
         * target above. Previously one constant did both jobs, and because the
         * eviction loop drains to (target - 1) and then writes one back, the
         * queue sat pinned at exactly 6 with 26 of the ring's 32 slots unused.
         *
         * Cloud delivers 90-frame callbacks = 3 packets at once every 30 ms,
         * so at saturation every arriving packet evicted the OLDEST -- the one
         * the consumer was about to play. For a transient that is the attack.
         *
         * The "12-packet test's obvious delay" noted above PREDATES the 0x80
         * buffer, so it measured a different transport and does not constrain
         * this value. Be aware there is still no separate pacing loop -- the
         * drop IS the pacing -- so steady-state depth tends toward this
         * threshold (~150 ms worst case vs 64 ms before). If the added delay
         * becomes audible, step down to 10 rather than reverting to 6: 6 leaves
         * no headroom for a 3-packet burst at all.
         */
        private const val HAPTICS_OUTPUT_DROP_THRESHOLD_PACKETS = 14
        private const val HAPTICS_PACKETIZER_MAX_PACKETS_PER_TICK = 6
        private const val HAPTICS_PARTIAL_FLUSH_IDLE_MS = 40L
        private const val HAPTICS_STATE_GUARD_NS = 1_500_000L
        private const val HAPTICS_SEND_FAILURE_BASE_BACKOFF_NS = 500_000L
        private const val HAPTICS_SEND_FAILURE_MAX_BACKOFF_NS = 3_000_000L
        /** Jitter reserve: after a gap, haptics start this long after the first new frame is staged, so a frame
         *  that is late (or rebuilt from the next packet's repair copy) still makes its slot, and a Wi-Fi stall under
         *  this length is not felt. 50 ms = Sony's 5-unit start target. 21 ms still left holes in the tablet's
         *  65-97 ms stalls (2026-10-30). */
        private val HAPTICS_JITTER_RESERVE_NS: Long
            get() = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsReserveMs * 1_000_000L
        /** Single clock: no new source for this long = the effect ended. 10 ms short of the reserve, so a stall the
         *  reserve covers doesn't end it early, and a real tail still goes out in time (40 ms at 50). */
        private val HAPTICS_SOURCE_QUIET_NS: Long
            get() = HAPTICS_JITTER_RESERVE_NS - 10_000_000L
        private const val SUSPEND_JACK_POLLER_DURING_HAPTICS = false
        private const val JACK_READ_INTERVAL_WHILE_STREAMING_MS = 1500L
        private const val JACK_READ_INTERVAL_MULTI_PAD_MS = 5_000L
        private const val JACK_READ_BACKOFF_MS = 30_000L
        private const val TAG_STREAM = "DSJackPoll"
        // keep the 0x39 catch-up carrier off until we have a capture.
        private const val ENABLE_TWO_FRAME_HAPTICS_CATCHUP = false
        // Two or more DualSenses streaming: each carrier holds two frames (0x39 every 21.3 ms instead of 0x36 every
        // 10.7 ms). The Mi TV's Bluetooth service handles ~130-160 sends/s; two pads at one frame per send need 188,
        // and the shortfall was skipped carriers (stutter on both pads). One pad is unchanged.
        private const val MULTI_PAD_TWO_FRAME_CARRIERS = true
        // engine identity -> time of its last carrier slot (any engine streaming in the last 200 ms counts as live)
        private val carrierLastSlotNs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        private fun liveCarrierCount(nowNs: Long): Int = carrierLastSlotNs.values.count { nowNs - it < 200_000_000L }
        private const val HAPTICS_TWO_FRAME_CATCHUP_LATE_NS = 1_500_000L
        private const val NATIVE_STREAM_HAPTICS_GAIN = 1.0
        /** A haptics sample above this (16-bit) is real signal, not the silent stream */
        private const val HAPTICS_SIGNAL_FLOOR = 128
        /** HD haptics count as playing for this long after their last real sample: 24 silent report cycles
         *  (24 x 10.667 ms), the delivery flag's clear time in the 13.60 protocol research (6.7) */
        private const val HAPTICS_SIGNAL_WINDOW_MS = 256L
        private const val SINC_RESAMPLER_RADIUS = 8
        // fixed cadence: advance by one 10 ms period and never reset to now.
        private const val HAPTICS_PRODUCER_INTERVAL_NS = 10_000_000L  // 10 ms keeps producer and consumer from phase-locking.
        private const val LIVE_STREAM_HAPTICS_PERIOD_NS = DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS
        private const val LIGHTBAR_ROUTE_MIN_INTERVAL_MS = 80L
        // clear triggers when output ownership changes and the last state is stale.
        private const val STALE_TRIGGER_CLEAR_ON_STATUS_CHANGE_MS = 1_250L
        // chiaki-dev-swift RumbleMix.minimumInterval: a console rumble plays at least this long before its stop is sent
        private const val RUMBLE_MIN_ON_NS = 30_000_000L
        private const val RUMBLE_DIAG_LOG_LIMIT = 12
        internal const val PLAYER_LED_BRIGHTNESS = 0x01
        private const val DEFAULT_PLAYER_LED_MASK = 0x04

        /** Player [playerIndex]'s (1-4) LEDs, as a stream shows them: Home uses the same outside a stream. */
        internal fun playerLedMaskFor(playerIndex: Int): Int = when(playerIndex)
        {
            2 -> 0x0A
            3 -> 0x15
            4 -> 0x1B
            else -> DEFAULT_PLAYER_LED_MASK
        }
        /** Stream start: keepalives may arm the controller before the game's first haptics for this long. */
        private const val STARTUP_ARM_WINDOW_MS = 3_000L
        private const val DUALSENSE_EFFECT_OFF = 0
        private const val DUALSENSE_EFFECT_STRONG = 1
        private const val DUALSENSE_EFFECT_MEDIUM = 2
        private const val DUALSENSE_EFFECT_WEAK = 3
        private const val STATE_REPORT_TOGGLE_INDEX = 40
        private const val STATE_REPORT_CRC_OFFSET = 74
        private const val STATE_REPORT_CRC_LENGTH = 4
        private const val STATE_REPORT_CRC_OFFSET_32 = 138
    }

    private data class PendingStateSnapshot(
        val snapshot: ControllerOutputSnapshot,
        val semantic: ByteArray,
        val kind: Kind,
    ) {
        enum class Kind {
            FAST,
            SLOW,
        }
    }

    private data class MutableControllerOutputState(
        var playerLedBrightness: Int = PLAYER_LED_BRIGHTNESS,
        var playerLedMask: Int = DEFAULT_PLAYER_LED_MASK,
        var triggerSoftnessLevel: Int = 0x00,
        var softRumbleReduce: Int = 0x00,
        var lightbarRed: Int = 0x00,
        var lightbarGreen: Int = 0x00,
        var lightbarBlue: Int = 0x00,
        var motorLeft: Int = 0,
        var motorRight: Int = 0,
        var triggerStateReport: ByteArray? = null,
        var leftTriggerControllerData: ByteArray? = null,
        var rightTriggerControllerData: ByteArray? = null,
    ) {
        fun persistentStateSnapshot(): DualSenseBtReportBuilder.PersistentOutputState =
            DualSenseBtReportBuilder.PersistentOutputState(
                playerLedBrightness = playerLedBrightness,
                playerLedMask = playerLedMask,
                triggerSoftnessLevel = triggerSoftnessLevel,
                softRumbleReduce = softRumbleReduce,
                lightbarRed = lightbarRed,
                lightbarGreen = lightbarGreen,
                lightbarBlue = lightbarBlue,
                motorLeft = motorLeft,
                motorRight = motorRight,
            )

        fun snapshot(speakerRegularBtOutput: Boolean): ControllerOutputSnapshot =
            ControllerOutputSnapshot(
                persistentState = persistentStateSnapshot(),
                triggerStateReport = triggerStateReport?.copyOf(),
                leftTriggerControllerData = leftTriggerControllerData?.copyOf(),
                rightTriggerControllerData = rightTriggerControllerData?.copyOf(),
                speakerRegularBtOutput = speakerRegularBtOutput,
            )
    }

    private data class ControllerOutputSnapshot(
        val persistentState: DualSenseBtReportBuilder.PersistentOutputState,
        val triggerStateReport: ByteArray?,
        val leftTriggerControllerData: ByteArray?,
        val rightTriggerControllerData: ByteArray?,
        val speakerRegularBtOutput: Boolean,
    )

    private data class HapticsCadenceState(
        val anchorNs: Long,
        val packetsSent: Long,
        val nextDeadlineNs: Long,
    )

    data class BtHapticsDebugSnapshot(
        val queuePackets: Int,
        val stagingBytes: Int,
        val framesAvailableGeneration: Long,
        val cadenceResetCount: Long,
        val keepaliveSendCount: Long,
        val deadlineCatchupCount: Long,
        val stagingOverwriteBytes: Long,
        val packetOverwriteCount: Long,
        val deferredStateTrafficCount: Long,
        val combinedRouteArmed: Boolean,
        val pendingCombinedStateFlush: Boolean,
        // Packetizer thread telemetry (Patch 2)
        val packetizerSkippedCycles: Long,
        val packetizerProducedPackets: Long,
        val sourcePacketizerProducedPackets: Long = 0L,
        val sourcePacketizerLastProducedPackets: Long = 0L,
        val sourcePacketizerQueueFullCount: Long = 0L,
        val hapticsSendAttempts: Long = 0L,
        val hapticsSendSuccesses: Long = 0L,
        val hapticsSendFailures: Long = 0L,
        val hapticsSendBackoffRemainingUs: Long = 0L,
        val hapticsLastSendDurationUs: Long = 0L,
        val hapticsMaxSendDurationUs: Long = 0L,
        val hapticsSlowSendOver8MsCount: Long = 0L,
        val hapticsSlowSendOver12MsCount: Long = 0L,
        val hapticsSlowSendOver20MsCount: Long = 0L,
        val hapticsSlowSendOver50MsCount: Long = 0L,
        val hapticsLastSuccessAgeMs: Long = 0L,
        val hapticsLastFailureAgeMs: Long = 0L,
        val hapticsFastPathFallbackCount: Long = 0L,
        val hapticsFastPathFallbackSuccessCount: Long = 0L,
        val hapticsLastSendIntervalUs: Long = 0L,
        val hapticsMaxSendIntervalUs: Long = 0L,
        val hapticsSendIntervalOver15MsCount: Long = 0L,
        val hapticsSendIntervalOver20MsCount: Long = 0L,
        val hapticsSendIntervalOver30MsCount: Long = 0L,
        val hapticsSendIntervalOver50MsCount: Long = 0L,
        val hapticsLastLargeSendIntervalUs: Long = 0L,
        val hapticsLastLargeSendIntervalAgeMs: Long = 0L,
        val hapticsLastDeadlineMissUs: Long = 0L,
        val hapticsMaxDeadlineMissUs: Long = 0L,
        val hapticsDeadlineMissCount: Long = 0L,
        val hapticsImmediateCatchupCount: Long = 0L,
        val speakerRouteArms: Long = 0L,
        val speakerRouteArmFailures: Long = 0L,
        val speakerUnderrunReports: Long = 0L,
        val speakerSendAttempts: Long = 0L,
        val speakerSendFailures: Long = 0L,
        val speakerLastSendDurationUs: Long = 0L,
        val speakerMaxSendDurationUs: Long = 0L,
        val nowMs: Long = 0L,
        val hapticsFramesReceived: Long = 0L,
        val lastHapticsFrameBytes: Int = 0,
        val lastHapticsFrameAgeMs: Long = 0L,
        val lastHapticsFrameDeltaUs: Long = 0L,
        val maxHapticsFrameDeltaUs: Long = 0L,
        val hapticsSourceGapOver20MsCount: Long = 0L,
        val hapticsSourceGapOver30MsCount: Long = 0L,
        val hapticsSourceGapOver50MsCount: Long = 0L,
        val hapticsLastLargeSourceGapUs: Long = 0L,
        val hapticsLastLargeSourceGapAgeMs: Long = 0L,
        val hapticsNativeTimestampFrames: Long = 0L,
        val hapticsNativeToKotlinLastDelayUs: Long = 0L,
        val hapticsNativeToKotlinMaxDelayUs: Long = 0L,
        val hapticsNativeToKotlinDelayOver1MsCount: Long = 0L,
        val hapticsNativeToKotlinDelayOver2MsCount: Long = 0L,
        val hapticsNativeToKotlinDelayOver5MsCount: Long = 0L,
        val hapticsNativeToKotlinDelayOver10MsCount: Long = 0L,
        val hapticsNativeToKotlinDelayOver20MsCount: Long = 0L,
        val hapticsNativeToKotlinLastLargeDelayUs: Long = 0L,
        val hapticsNativeToKotlinLastLargeDelayAgeMs: Long = 0L,
        val unexpectedHapticsFrameBytesCount: Long = 0L,
        val lastStagingOverwriteBytes: Long = 0L,
        val lastStagingOverwriteAgeMs: Long = 0L,
        val partialFlushCount: Long = 0L,
        val packetizerLastTickAgeMs: Long = 0L,
        val packetizerLastTickLateUs: Long = 0L,
        val packetizerMaxTickLateUs: Long = 0L,
        val packetizerLateTickCount: Long = 0L,
        val packetizerLastProducedPackets: Long = 0L,
        val hapticsTransportMode: String = "none",
        val hidSelectedDeviceName: String? = null,
        val hidSelectedDeviceAddress: String? = null,
        val hidConnectedDeviceCount: Int = 0,
        val hidCachedTransportMode: String? = null,
        val hidSendDataRawReady: Boolean = false,
        val hidSendDataHexReady: Boolean = false,
        val hidSetReportRawReady: Boolean = false,
        val hidSetReportHexReady: Boolean = false,
        val hidGetReportReady: Boolean = false,
        val hidSendDataRawSignature: String? = null,
        val hidSendDataHexSignature: String? = null,
        val hidSetReportRawSignature: String? = null,
        val hidSetReportHexSignature: String? = null,
        val hidGetReportSignature: String? = null,
    )

    private val appContext = context.applicationContext
    private val writerLock = Object()
    /**
     * Debug "rumble through the writer": classic rumble levels waiting for the writer thread, oldest first (guarded by
     * writerLock). At most an unsent start and the stop after it - see [queueRumbleLocked].
     */
    private val pendingRumbles = ArrayDeque<Pair<Int, Int>>()
    /** When the writer last sent a non-zero rumble (elapsedRealtimeNanos); a stop waits [RUMBLE_MIN_ON_NS] after it. */
    private var lastRumbleStartSentNs = 0L
    private var rumbleDiagLogged = 0
    private val sourcePcmLock = Object()
    private val outputState = MutableControllerOutputState()
    private val hapticsOutputFrameRing = ByteArray(HAPTICS_QUEUE_PACKET_LIMIT * BT_PACKET_SAMPLE_BYTES)
    private val hapticsPreBuffer = ByteArray(NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
    // Dedicated scratch for inline packetization in handleHapticsFrame (separate from
    // packetizerLoop's pre-buffer to avoid cross-thread data races).
    private val inlinePacketizePreBuffer = ByteArray(NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
    private val inlinePacketizeScratch = ByteArray(BT_PACKET_SAMPLE_BYTES)
    private var nativeHapticsStaging = ByteArray(NATIVE_HAPTICS_STAGING_CAPACITY_BYTES)
    // nativeHapticsPacketScratch is a local in packetizerLoop — NOT a shared field.
    private var hapticsOutputReadFrame = 0
    private var hapticsOutputFrameCount = 0
    private var nativeHapticsStagingHead = 0
    private var nativeHapticsStagingCount = 0
    @Volatile private var nativeHapticsStagingCountVolatile = 0
    @Volatile private var lastHapticsSourceNs = 0L
    private var hapticsFramesAvailableGeneration = 0L
    private var bridge: DualSenseBtHidBridge? = null
    private var writerThread: Thread? = null
    @Volatile private var writerStopRequested = false
    // dedicated packetizer thread, decoupled from callback timing
    @Volatile private var packetizerRunning = false
    private var packetizerThread: Thread? = null
    private var packetizerSkippedCycles = 0L
    private var packetizerProducedPackets = 0L
    private var hapticsSequence = 0
    private var lastPrimeTriggerStateReport: ByteArray? = null
    private var lastSentStateSemantic: ByteArray? = null
    private var lastStateTransportReport: ByteArray? = null
    private var pendingFastState: PendingStateSnapshot? = null
    private var pendingSlowState: PendingStateSnapshot? = null
    private var lastFastStateReportMs = 0L
    private var lastSlowStateReportMs = 0L
    @Volatile private var lastTriggerEffectsUpdateMs = 0L
    /** The trigger effects in force (writerLock), rebuilt at the new strength when the console's setting changes. */
    private var lastTriggerEffectsEvent: TriggerEffectsEvent? = null
    private var primeBeforeNextHaptics = false
    private var lastHapticsPrimeNs = 0L
    private var lastSuccessfulHapticsSendNs = 0L
    /** Single clock: refilling the jitter reserve after a gap (writerLock); see [pullSingleClockHapticsBlockLocked]. */
    private var hapticsReserveFilling = true
    private var hapticsReserveStartNs = 0L
    private var combinedHapticsRouteArmed = false
    @Volatile private var currentHapticIntensity = DUALSENSE_EFFECT_STRONG
    @Volatile private var currentTriggerIntensity = DUALSENSE_EFFECT_STRONG
    private var pendingCombinedStateFlush = false
    private var pendingTriggerOffReport = false
    private var pendingRouteUpdate = false
    private var lastRouteUpdateMs = 0L
    private var lastAudioStateCarrierMs = 0L
    private var restartCombinedStreamPending = false
    @Volatile private var visualActivationStartedMs = 0L
    private var hapticsCadenceResetCount = 0L
    private var hapticsKeepaliveSendCount = 0L
    private var hapticsDeadlineCatchupCount = 0L
    private var hapticsSendBackoffUntilNs = 0L
    private var hapticsSendFailureCount = 0
    private var hapticsStagingOverwriteBytes = 0L
    /** Late haptics made up by shortening the pauses between effects, so nothing you feel was lost (sourcePcmLock) */
    private var hapticsPauseCutBytes = 0L
    private val hapticsTrimScratch = ByteArray(NATIVE_HAPTICS_STAGING_CAPACITY_BYTES)
    private var lastHapticsStagingOverwriteBytes = 0L
    private var lastHapticsStagingOverwriteNs = 0L
    private var hapticsPacketOverwriteCount = 0L
    private var deferredStateTrafficCount = 0L
    private var hapticsSendAttempts = 0L
    private var hapticsSendSuccesses = 0L
    private var hapticsSendFailures = 0L
    private var hapticsLastSendDurationNs = 0L
    private var hapticsMaxSendDurationNs = 0L
    private var hapticsSlowSendOver8MsCount = 0L
    private var hapticsSlowSendOver12MsCount = 0L
    private var hapticsSlowSendOver20MsCount = 0L
    private var hapticsSlowSendOver50MsCount = 0L
    private var hapticsFastPathFallbackCount = 0L
    private var hapticsFastPathFallbackSuccessCount = 0L
    private var hapticsLastSendIntervalNs = 0L
    private var hapticsMaxSendIntervalNs = 0L
    private var hapticsSendIntervalOver15MsCount = 0L
    private var hapticsSendIntervalOver20MsCount = 0L
    private var hapticsSendIntervalOver30MsCount = 0L
    private var hapticsSendIntervalOver50MsCount = 0L
    private var hapticsLastLargeSendIntervalNs = 0L
    private var hapticsLastLargeSendIntervalTimestampNs = 0L
    private var lastFailedHapticsSendNs = 0L
    private var hapticsLastDeadlineMissNs = 0L
    private var hapticsMaxDeadlineMissNs = 0L
    private var hapticsDeadlineMissCount = 0L
    private var hapticsImmediateCatchupCount = 0L
    @Volatile private var hapticsFramesReceived = 0L
    @Volatile private var lastHapticsFrameBytes = 0
    @Volatile private var lastHapticsFrameNs = 0L
    @Volatile private var lastHapticsFrameDeltaNs = 0L
    @Volatile private var maxHapticsFrameDeltaNs = 0L
    @Volatile private var hapticsSourceGapOver20MsCount = 0L
    @Volatile private var hapticsSourceGapOver30MsCount = 0L
    @Volatile private var hapticsSourceGapOver50MsCount = 0L
    @Volatile private var hapticsLastLargeSourceGapNs = 0L
    @Volatile private var hapticsLastLargeSourceGapTimestampNs = 0L
    @Volatile private var hapticsNativeTimestampFrames = 0L
    @Volatile private var hapticsNativeToKotlinLastDelayNs = 0L
    @Volatile private var hapticsNativeToKotlinMaxDelayNs = 0L
    @Volatile private var hapticsNativeToKotlinDelayOver1MsCount = 0L
    @Volatile private var hapticsNativeToKotlinDelayOver2MsCount = 0L
    @Volatile private var hapticsNativeToKotlinDelayOver5MsCount = 0L
    @Volatile private var hapticsNativeToKotlinDelayOver10MsCount = 0L
    @Volatile private var hapticsNativeToKotlinDelayOver20MsCount = 0L
    @Volatile private var hapticsNativeToKotlinLastLargeDelayNs = 0L
    @Volatile private var hapticsNativeToKotlinLastLargeDelayTimestampNs = 0L
    @Volatile private var unexpectedHapticsFrameBytesCount = 0L
    private var partialFlushCount = 0L
    private var sourcePacketizerProducedPackets = 0L
    private var sourcePacketizerLastProducedPackets = 0L
    private var sourcePacketizerQueueFullCount = 0L
    private var packetizerLastTickNs = 0L
    private var packetizerLastTickLateNs = 0L
    private var packetizerMaxTickLateNs = 0L
    private var packetizerLateTickCount = 0L
    // periods skipped by the FIX 2 deadline resync; non-zero means real descheduling
    private var packetizerResyncSkipCount = 0L
    /*
     * HAPTICS DIAGNOSTICS (2026-08-31).
     *
     * queuePackets in the debug snapshot is instantaneous, which misses exactly
     * the case we care about: a burst-heavy transient (hoof strike, gallop)
     * briefly filling the ring. Depth IS latency -- ~10.7 ms per packet -- so a
     * burst that pushes the queue toward HAPTICS_OUTPUT_DROP_THRESHOLD_PACKETS
     * makes that one effect land late while sustained content stays fine.
     * Track the peak and report it, then reset per window.
     */
    private var hapticsQueuePeakPackets = 0
    private var lastHapticsDiagMs = 0L
    private var packetizerLastProducedPackets = 0L
    private var hapticsWakeLock: PowerManager.WakeLock? = null
    // Speaker preview (real 0x39 path) + live audio streaming
    private var pendingSpeakerPreview = false
    /** Preview Opus frames waiting for the writer's 0x36 carrier (only while HD haptics own the audio); writerLock. */
    private val previewOpus = ArrayDeque<ByteArray>()
    // single-clock haptics scratch (writer thread only)
    private val singleClockSource = ByteArray(NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
    private val singleClockPacket = ByteArray(BT_PACKET_SAMPLE_BYTES)
    /**
     * This engine's pad is player 1 (stream slot 0). Player 1 owns what the console sends without a pad number: the
     * HD-haptics stream and the pad-speaker channel, and the stream's audio route. Other pads only get the shared
     * main mix when their own headphone jack is in use. Set by DualSenseFeedbackFanOut; true for a lone engine.
     */
    @Volatile var isSlotZero = true

    /** Last jack state this pad's poller read (null until the first poll). */
    @Volatile private var knownJackPlugged: Boolean? = null

    /**
     * Whether this pad plays ControllerSpeakerBus frames (call on this engine's threads / context). While any jack is
     * plugged the bus carries the stream's main mix, for every pad whose own jack is plugged; otherwise it carries
     * the console's pad-speaker channel, which is player 1's.
     */
    private fun busAudioForMe(): Boolean =
        if(ControllerSystemAudioService.audioOutputRoute == AudioOutputRoute.HEADPHONE) DualSenseBtReportBuilder.headphoneMode
        // per-pad queues only ever hold this pad's own speaker channel; the classic shared queue is player 1's
        else speakerConsumer != null || isSlotZero
    /** What the speaker thread's 0x39 preview plays next (set with pendingSpeakerPreview). */
    @Volatile private var pendingPreviewPackets: List<DualSenseBtSpeakerAudio.DualFramePacket> = emptyList()
    @Volatile private var speakerPreviewPackets: List<DualSenseBtSpeakerAudio.DualFramePacket>? = null
    private var speakerThread: Thread? = null
    @Volatile private var speakerThreadRunning = false
    /** speakerLoop has the controller speaker route armed (mirrors its local speakerRouteArmed). */
    @Volatile private var speakerRouteLive = false

    /**
     * Count of isochronous slots skipped because a BT stall pushed the send
     * deadline into the past. Pair this against ControllerSpeakerBus's
     * overflowDrops / emptyPops when chasing audible stutters: whichever
     * counter tracks the dropouts identifies the cause (stall vs producer
     * clock drift). See TechAntohere/Senshi#1.
     */
    @Volatile var speakerDeadlineSkips = 0L
    // speaker audio clock (writer thread only), logged every 5 s as DSSpeakerClock
    private var writerUrgentPriority = false   // writer thread only
    @Volatile private var lastJackReadMs = 0L   // jack poller thread
    private var jackReadFailures = 0             // jack poller thread
    @Volatile private var jackReadPausedUntilMs = 0L
    @Volatile private var unresponsiveNoticeShown = false
    private var speakerClockSlots = 0L
    private var speakerClockLateSlots = 0L
    private var speakerClockReanchors = 0L
    private var speakerClockTwoFrameSlots = 0L
    private var speakerClockFlips = 0L
    private var speakerLastSlotTwoFrame: Boolean? = null
    private var lastSpeakerClockLogMs = 0L
        private set
    private var jackPollerThread: Thread? = null
    @Volatile private var jackPollerRunning = false
    @Volatile var controllerJackStateCallback: ((Boolean) -> Unit)? = null
    /** Per-controller engine reads its own speaker queue (every engine gets every frame); null = classic shared queue. */
    private val speakerConsumer: Any? get() = if(reportContext != null) this else null

    /**
     * Last battery level read from the controller, 0..100, or null if unknown.
     * Populated by the jack poller from the same input report it already
     * requests -- reading this costs no additional Bluetooth traffic, but it is
     * only as fresh as the poll interval.
     */
    @Volatile var controllerBatteryPercent: Int? = null
        private set

    /** Raw power state string from the same report, e.g. "discharging". */
    @Volatile var controllerPowerState: String? = null
        private set

    fun onResume()
    {
        if(!isSupported() || !hasBluetoothPermission())
            return
        // Sync volume prefs and audio routing into the report builder before the first report goes out.
        val _prefs = Preferences(appContext)
        // this pad's own volumes (per controller, by Bluetooth address; the shared ones until it has its own)
        DualSenseBtReportBuilder.speakerVolumePercent = _prefs.padSpeakerVolume(pinnedAddress)
        DualSenseBtReportBuilder.headphoneVolumePercent = _prefs.padHeadphoneVolume(pinnedAddress)
        // the pad's real jack state once the poller has read it (a resume used to reset it to the preference here,
        // and the poller, reacting only to changes, never put it back). The shared route comes from the jacks only.
        DualSenseBtReportBuilder.headphoneMode = knownJackPlugged ?: _prefs.controllerHeadphoneOutput
        // If already fully active, just re-sync volume prefs and return — don't reset state or restart threads
        if (speakerThreadRunning && bridge != null) {
            acquireHapticsWakeLock()
            getBridge().start()
            return
        }
        DualSenseBtReportBuilder.resetStreamingState()
        if(USE_COMBINED_BT_HAPTICS)
            DualSenseBtSpeakerAudio.resetCounters()
        acquireHapticsWakeLock()
        getBridge().start()
        synchronized(writerLock) {
            visualActivationStartedMs = SystemClock.uptimeMillis()
            // No colour yet: the lightbar stays off (black, as Home leaves it) until the game sends its own. The player
            // light stays on (player 1 by default), so the pad isn't dark. It used to start on a forced player-1 blue.
            outputState.triggerStateReport = null
            outputState.leftTriggerControllerData = null
            outputState.rightTriggerControllerData = null
            lastTriggerEffectsEvent = null
            syncPersistentOutputStateLocked()
            lastPrimeTriggerStateReport = null
            lastTriggerEffectsUpdateMs = 0L
            // keep the regular output path until the bt audio route is armed.
            primeBeforeNextHaptics = false
            combinedHapticsRouteArmed = false
            pendingCombinedStateFlush = false
            pendingTriggerOffReport = false
            pendingRouteUpdate = false
            lastRouteUpdateMs = 0L
            lastAudioStateCarrierMs = 0L
            restartCombinedStreamPending = USE_COMBINED_BT_HAPTICS
            hapticsSendBackoffUntilNs = 0L
            hapticsSendFailureCount = 0
            lastStateTransportReport = null
            queueSlowStateLocked(force = true)
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
        // Preview packets are now loaded lazily on the first feedPreviewTone()
        // call. This used to spawn a bare Thread on every single stream start to
        // decode a bundled demo clip that only the volume preview ever reads --
        // and with no exception handler on that thread, a missing asset took the
        // whole process down mid-stream.
        // Start live speaker streaming thread
        startSpeakerThread()
        startJackPoller()
    }

    fun onPause()
    {
        // a paused engine no longer holds the main mix on the jacks (its poller re-adds it on resume)
        pluggedJacks.remove(this)
        applyAnyJackRoute()
        if(!ControllerSystemAudioService.isRunning) stopJackPoller()
        stopWriterThread()
        if(!isSupported() || !hasBluetoothPermission())
        {
            stopBtForegroundWork()
            return
        }

        synchronized(this) {
            bridge?.let { liveBridge ->
                val hapticsTransport = resolveHapticsTransport(liveBridge)
                val stateTransport = resolveStateTransport(liveBridge)
                liveBridge.sendOutputReport(
                    DualSenseBtAudioHapticsBuilder.buildSilenceReport(hapticsSequence and 0xFF),
                    streaming = true,
                    transportMode = hapticsTransport,
                )
                hapticsSequence = (hapticsSequence + 1) and 0xFF
                // Back to Home: triggers released, lightbar off, player LED kept on. The clear report used to re-send
                // the game's lightbar colour, which then stayed on the pad on Home.
                val clearState = synchronized(writerLock) {
                    outputState.lightbarRed = 0
                    outputState.lightbarGreen = 0
                    outputState.lightbarBlue = 0
                    outputState.persistentStateSnapshot()
                }
                liveBridge.sendOutputReport(
                    DualSenseBtReportBuilder.buildClearTriggerReport(state = clearState),
                    streaming = true,
                    transportMode = stateTransport,
                )
                liveBridge.sendOutputReport(
                    // the form the pad takes outside a stream (the regular visual report's lightbar was ignored)
                    DualSenseBtReportBuilder.buildHostVisualReport(0, 0, 0, clearState.playerLedMask, clearState.playerLedBrightness),
                    streaming = true,
                    transportMode = stateTransport,
                )
            }
        }

        if (!ControllerSystemAudioService.isRunning) {
            stopSpeakerThread()
            ControllerSpeakerBus.flush()
            bridge?.close()
            bridge = null
        }
        if(!ControllerSystemAudioService.isRunning)
        {
        outputState.triggerStateReport = null
        outputState.leftTriggerControllerData = null
        outputState.rightTriggerControllerData = null
        lastTriggerEffectsEvent = null
        lastPrimeTriggerStateReport = null
        lastTriggerEffectsUpdateMs = 0L
        lastSentStateSemantic = null
        pendingFastState = null
        pendingSlowState = null
        lastFastStateReportMs = 0L
        lastSlowStateReportMs = 0L
        primeBeforeNextHaptics = false
        lastHapticsPrimeNs = 0L
        lastSuccessfulHapticsSendNs = 0L
        resetHapticsReserveLocked()
        combinedHapticsRouteArmed = false
        pendingCombinedStateFlush = false
        pendingTriggerOffReport = false
        hapticsSequence = 0
        outputState.lightbarRed = 0
        outputState.lightbarGreen = 0
        outputState.lightbarBlue = 0
        pendingRouteUpdate = false
        lastRouteUpdateMs = 0L
        lastAudioStateCarrierMs = 0L
        restartCombinedStreamPending = false
        hapticsSendBackoffUntilNs = 0L
        hapticsSendFailureCount = 0
        lastStateTransportReport = null
        visualActivationStartedMs = 0L
        hapticsCadenceResetCount = 0L
        hapticsKeepaliveSendCount = 0L
        hapticsDeadlineCatchupCount = 0L
        hapticsStagingOverwriteBytes = 0L
        hapticsPacketOverwriteCount = 0L
        deferredStateTrafficCount = 0L
        packetizerSkippedCycles = 0L
        packetizerProducedPackets = 0L
        DualSenseBtReportBuilder.resetStreamingState()
        resetHapticsPackingState()
        stopBtForegroundWork()
        }
    }
    fun requestStreamRestart(clearBufferedHaptics: Boolean = true)
    {
        if(clearBufferedHaptics)
            resetHapticsPackingState()
        synchronized(writerLock) {
            if(hasTriggerStateLocked())
            {
                clearTriggerStateLocked()
                pendingTriggerOffReport = true
            }
            if(clearBufferedHaptics)
                clearQueuedHapticsQueueLocked()
            resetHapticsBufferLocked()
            combinedHapticsRouteArmed = false
            pendingCombinedStateFlush = false
            pendingRouteUpdate = false
            lastRouteUpdateMs = 0L
            lastAudioStateCarrierMs = 0L
            restartCombinedStreamPending = USE_COMBINED_BT_HAPTICS
            hapticsSendBackoffUntilNs = 0L
            hapticsSendFailureCount = 0
            lastStateTransportReport = null
            queueSlowStateLocked(force = true)
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    fun prearmCombinedHapticsRoute(): Boolean
    {
        if(!isSupported() || !hasBluetoothPermission())
            return false
        if(!USE_COMBINED_BT_HAPTICS)
            return true

        acquireHapticsWakeLock()
        getBridge().start()
        synchronized(writerLock) {
            if(combinedHapticsRouteArmed)
                return true
            restartCombinedStreamPending = true
            if(pendingFastState == null && pendingSlowState == null)
                queueSlowStateLocked(force = true)
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
        return true
    }

    /** The lights this engine keeps on its pad, for the pad's drawing in the menu: 0xRRGGBB and the player lights' mask over it.
     *  Read without the writer's lock (a menu never holds the stream up; at worst a colour is one frame old). */
    val lightsNow: Int
        get() = (outputState.playerLedMask and 0x1F shl 24) or (outputState.lightbarRed shl 16) or (outputState.lightbarGreen shl 8) or outputState.lightbarBlue

    fun updatePersistentLightbar(red: Int, green: Int, blue: Int, sendReport: Boolean = true)
    {
        synchronized(writerLock) {
            val changed = red != outputState.lightbarRed || green != outputState.lightbarGreen || blue != outputState.lightbarBlue
            if(!changed)
                return
            outputState.lightbarRed = red.coerceIn(0, 255)
            outputState.lightbarGreen = green.coerceIn(0, 255)
            outputState.lightbarBlue = blue.coerceIn(0, 255)
            if(sendReport)
            {
                queueLightbarFastStateLocked()
                ensureWriterStartedLocked()
                writerLock.notifyAll()
            }
        }
    }

    fun syncTesterVisualState(playerLedMask: Int, playerLedBrightness: Int, red: Int, green: Int, blue: Int)
    {
        synchronized(writerLock) {
            val clampedMask = playerLedMask.coerceIn(0, 0x3F)
            val clampedBrightness = playerLedBrightness.coerceIn(0, 0xFF)
            val clampedRed = red.coerceIn(0, 255)
            val clampedGreen = green.coerceIn(0, 255)
            val clampedBlue = blue.coerceIn(0, 255)
            val changed =
                outputState.playerLedMask != clampedMask ||
                outputState.playerLedBrightness != clampedBrightness ||
                outputState.lightbarRed != clampedRed ||
                outputState.lightbarGreen != clampedGreen ||
                outputState.lightbarBlue != clampedBlue
            if(!changed)
                return

            outputState.playerLedMask = clampedMask
            outputState.playerLedBrightness = clampedBrightness
            outputState.lightbarRed = clampedRed
            outputState.lightbarGreen = clampedGreen
            outputState.lightbarBlue = clampedBlue

            queueLightbarFastStateLocked()
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    fun captureTestOutputState(): TestOutputState = synchronized(writerLock) {
        TestOutputState(
            playerLedBrightness = outputState.playerLedBrightness,
            playerLedMask = outputState.playerLedMask,
            lightbarRed = outputState.lightbarRed,
            lightbarGreen = outputState.lightbarGreen,
            lightbarBlue = outputState.lightbarBlue,
            triggerStateReport = outputState.triggerStateReport?.copyOf(),
            leftTriggerControllerData = outputState.leftTriggerControllerData?.copyOf(),
            rightTriggerControllerData = outputState.rightTriggerControllerData?.copyOf(),
        )
    }

    fun restoreTestOutputState(state: TestOutputState, visuals: Boolean, triggers: Boolean)
    {
        synchronized(writerLock) {
            if(visuals) {
                outputState.playerLedBrightness = state.playerLedBrightness
                outputState.playerLedMask = state.playerLedMask
                outputState.lightbarRed = state.lightbarRed
                outputState.lightbarGreen = state.lightbarGreen
                outputState.lightbarBlue = state.lightbarBlue
            }
            if(triggers) {
                outputState.triggerStateReport = state.triggerStateReport?.copyOf()
                outputState.leftTriggerControllerData = state.leftTriggerControllerData?.copyOf()
                outputState.rightTriggerControllerData = state.rightTriggerControllerData?.copyOf()
            }
            queueLightbarFastStateLocked()
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    /** This pad's player number (1-4): player 1 is the main pad (the Bluetooth-headphones 0x39 rule). */
    @Volatile private var playerIndexNow = 1

    fun updatePlayerIndex(playerIndex: Int)
    {
        playerIndexNow = playerIndex
        val mask = playerLedMaskForIndex(playerIndex)
        synchronized(writerLock) {
            if(mask == outputState.playerLedMask)
                return
            outputState.playerLedMask = mask
            outputState.playerLedBrightness = PLAYER_LED_BRIGHTNESS
            queueSlowStateLocked(force = true)
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    fun updateHapticIntensity(intensity: Int)
    {
        val normalizedIntensity = normalizeDualSenseEffectIntensity(intensity)
        if(currentHapticIntensity == normalizedIntensity)
            return
        currentHapticIntensity = normalizedIntensity
        applyPersistentState(sendReport = true)
    }

    fun updateTriggerIntensity(intensity: Int)
    {
        val normalizedIntensity = normalizeDualSenseEffectIntensity(intensity)
        if(currentTriggerIntensity == normalizedIntensity)
            return
        currentTriggerIntensity = normalizedIntensity
        applyPersistentState(sendReport = true)
        // As libchiaki-core does: re-send the effects in force at the new strength straight away. The cached trigger
        // report carries the trigger strength it was built with, so without this a held effect kept the old one.
        synchronized(writerLock) { lastTriggerEffectsEvent }?.let { handleTriggerEffects(it, resend = true) }
    }

    private fun applyPersistentState(sendReport: Boolean = true)
    {
        synchronized(writerLock) {
            syncPersistentOutputStateLocked()
            if(sendReport)
            {
                queueSlowStateLocked(force = false)
                ensureWriterStartedLocked()
                writerLock.notifyAll()
            }
        }
    }

    private fun normalizeDualSenseEffectIntensity(intensity: Int): Int = when(intensity)
    {
        DUALSENSE_EFFECT_OFF, DUALSENSE_EFFECT_WEAK, DUALSENSE_EFFECT_MEDIUM, DUALSENSE_EFFECT_STRONG -> intensity
        else -> DUALSENSE_EFFECT_STRONG
    }

    private fun triggerIntensityNibble(intensity: Int): Int = when(normalizeDualSenseEffectIntensity(intensity))
    {
        DUALSENSE_EFFECT_OFF -> 0x0F
        DUALSENSE_EFFECT_WEAK -> 0x09
        DUALSENSE_EFFECT_MEDIUM -> 0x06
        else -> 0x00
    }

    /** The console's vibration intensity applied to the haptic audio itself, at the scale libchiaki-core uses
     *  (strong 1, medium 1/2, weak 1/3, off 0). The pad's rumble-reduce nibble below only covers rumble emulation. */
    private fun hapticIntensityGain(intensity: Int): Double = when(normalizeDualSenseEffectIntensity(intensity))
    {
        DUALSENSE_EFFECT_OFF -> 0.0
        DUALSENSE_EFFECT_WEAK -> 0.33
        DUALSENSE_EFFECT_MEDIUM -> 0.5
        else -> 1.0
    }

    private fun hapticIntensityNibble(intensity: Int): Int = when(normalizeDualSenseEffectIntensity(intensity))
    {
        DUALSENSE_EFFECT_OFF -> 0x0F
        DUALSENSE_EFFECT_WEAK -> 0x03
        DUALSENSE_EFFECT_MEDIUM -> 0x02
        else -> 0x00
    }

    private fun playerLedMaskForIndex(playerIndex: Int): Int = playerLedMaskFor(playerIndex)

    /** [resend]: the effect already in force, rebuilt for a new trigger strength - not a new effect from the game, so
     *  it doesn't count as fresh for [expireStaleTriggerEffectsOnHostStatusChange]. */
    fun handleTriggerEffects(event: TriggerEffectsEvent, resend: Boolean = false): Boolean
    {
        if(readyBridge() == null)
            return false

        synchronized(writerLock) {
            if(resend && lastTriggerEffectsEvent !== event)
                return false  // a newer effect (or a clear) got in first
            if(!resend)
                lastTriggerEffectsUpdateMs = SystemClock.uptimeMillis()
            lastTriggerEffectsEvent = event
            val persistentState = outputState.persistentStateSnapshot()
            val stateReport = DualSenseBtReportBuilder.buildTriggerEffectsReport(
                state = persistentState,
                leftType = event.leftType,
                leftData = event.leftData,
                rightType = event.rightType,
                rightData = event.rightData,
            )
            val rightControllerData = packControllerDataTrigger(event.rightType, event.rightData)
            val leftControllerData = packControllerDataTrigger(event.leftType, event.leftData)
            if(triggerStateEquals(outputState.triggerStateReport, stateReport) &&
                triggerDataEquals(outputState.rightTriggerControllerData, rightControllerData) &&
                triggerDataEquals(outputState.leftTriggerControllerData, leftControllerData))
            {
                return true
            }

            outputState.triggerStateReport = stateReport
            outputState.rightTriggerControllerData = rightControllerData
            outputState.leftTriggerControllerData = leftControllerData
            if(combinedStreamOwnsStateLocked())
            {
                pendingCombinedStateFlush = true
                lastAudioStateCarrierMs = 0L  // force immediate carrier so triggers apply without waiting for next haptics packet
            }
            else
            {
                val snapshot = snapshotOutputStateLocked()
                pendingFastState = PendingStateSnapshot(
                    snapshot = snapshot,
                    semantic = semanticStateSnapshot(snapshot, PendingStateSnapshot.Kind.FAST),
                    kind = PendingStateSnapshot.Kind.FAST,
                )
            }
            ensureWriterStartedLocked()
            writerLock.notifyAll()
            return true
        }
    }

    fun handleClassicRumble(leftMotor: Int, rightMotor: Int): Boolean
    {
        val left = leftMotor.coerceIn(0, 255)
        val right = rightMotor.coerceIn(0, 255)
        // As chiaki-dev-swift: the console's rumble always plays (a game uses rumble or haptics, not both at once),
        // and the level stays in the output state so every following report keeps the motors at it

        // review fix #4 (debug switch): only record the rumble; the writer thread sends it in order with everything else,
        // and puts each level into the output state as it sends it
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.rumbleThroughWriter)
        {
            synchronized(writerLock) {
                queueRumbleLocked(left, right)
                ensureWriterStartedLocked()
                writerLock.notifyAll()
            }
            return true
        }

        synchronized(writerLock) {
            outputState.motorLeft = left
            outputState.motorRight = right
        }

        val liveBridge = readyBridge() ?: return false
        val transport = resolveStateTransport(liveBridge)
        val report = synchronized(writerLock) {
            DualSenseBtReportBuilder.buildClassicRumbleReport(
                state = outputState.persistentStateSnapshot(),
                leftMotor = left,
                rightMotor = right,
                triggerStateReport = outputState.triggerStateReport,
                ledReady = isVisualSteadyStateLocked(),
                // debug: don't switch a live controller speaker off with every rumble report
                speakerRegularBtOutput = com.metallic.chiaki.cloudpadui.data.DebugFlags.keepSpeakerRoutingInState && (ControllerSpeakerBus.enabled || speakerRouteLive),
            )
        }

        val sent = liveBridge.sendOutputReportFast(report, transport) || liveBridge.sendOutputReport(
            report,
            streaming = true,
            transportMode = transport,
        ).success
        if(sent)
        {
            synchronized(writerLock) {
                markStateTransportReportSentLocked(report)
            }
        }
        return sent
    }

    private fun isRumbleOff(level: Pair<Int, Int>): Boolean = level.first == 0 && level.second == 0

    /** The first few rumble sends per controller, and every failure. Warning level: release builds strip Log.i. */
    private fun logRumbleDiag(message: String, always: Boolean = false)
    {
        if(!always && rumbleDiagLogged >= RUMBLE_DIAG_LOG_LIMIT)
            return
        rumbleDiagLogged++
        android.util.Log.w("DSRumble", "${pinnedAddress?.takeLast(5) ?: "all"}: $message")
    }

    /**
     * The console often sends a rumble level and its 0 a few ms apart (PS4 games' short pulses). One slot let the 0
     * overwrite the level before the writer woke, so only "stop" reached the pad and PS4 games never vibrated. As
     * chiaki-dev-swift's RumbleMix: every start is sent, and its stop is queued behind it.
     */
    private fun queueRumbleLocked(left: Int, right: Int)
    {
        val level = left to right
        val last = pendingRumbles.lastOrNull()
        when
        {
            last == null -> pendingRumbles.addLast(level)
            // a newer level of the same kind (start / stop) replaces the one still waiting
            isRumbleOff(last) == isRumbleOff(level) || pendingRumbles.size >= 2 -> pendingRumbles[pendingRumbles.lastIndex] = level
            else -> pendingRumbles.addLast(level)
        }
    }

    /** How long a queued stop must still wait so its start plays at least [RUMBLE_MIN_ON_NS]; 0 when it can go now. */
    private fun heldRumbleStopWaitNsLocked(nowNs: Long): Long
    {
        val next = pendingRumbles.firstOrNull() ?: return 0L
        if(!isRumbleOff(next) || lastRumbleStartSentNs == 0L)
            return 0L
        return (lastRumbleStartSentNs + RUMBLE_MIN_ON_NS - nowNs).coerceAtLeast(0L)
    }

    fun expireStaleTriggerEffectsOnHostStatusChange(nowMs: Long = SystemClock.uptimeMillis()): Boolean
    {
        synchronized(writerLock) {
            if(!hasTriggerStateLocked())
                return false
            val lastUpdateMs = lastTriggerEffectsUpdateMs
            if(lastUpdateMs == 0L || nowMs - lastUpdateMs < STALE_TRIGGER_CLEAR_ON_STATUS_CHANGE_MS)
                return false
            if(isNativeHapticsActive())
                return false

            clearTriggerStateLocked()
            pendingTriggerOffReport = true
            ensureWriterStartedLocked()
            writerLock.notifyAll()
            return true
        }
    }

    fun clearTriggerEffects(sendReport: Boolean = true): Boolean
    {
        synchronized(writerLock) {
            if(!hasTriggerStateLocked())
                return false

            clearTriggerStateLocked()
            if(sendReport)
            {
                pendingTriggerOffReport = true
                ensureWriterStartedLocked()
                writerLock.notifyAll()
            }
            return true
        }
    }

    fun handleHapticsFrame(data: ByteArray): Boolean = handleHapticsFrame(data, 0L)

    /**
     * When the HD haptics stream last carried real signal (not the silent stream a PS5 also sends for PS4 games).
     * Sony's own client keeps rumble and HD haptics apart (the PS Portal app: rumble goes through its compatible-
     * vibration generator only in PS4 backward-compatibility mode). We played the console's rumble on top of the HD
     * haptics, and the controller turns rumble into a strong low push: subtle haptics felt heavy, bass-boosted.
     */
    @Volatile private var lastHapticsSignalNs = 0L
    @Volatile var rumbleIgnoredCount = 0L
    @Volatile var rumbleKeptCount = 0L

    /** Debug: what the haptics lane carries and what we send (DSHapticsDiag "meter:"), and the 20 s recorder. */
    private val hapticsMeter by lazy { HapticsMeter(appContext, "e" + Integer.toHexString(System.identityHashCode(this))) }
    /** Sony's client haptic filter (zero-stuff x16, three biquads, every 16th sample), on by default. */
    private val sonyHapticFilter = SonyHapticFilter()
    /** Debug "Haptics: gap repair": fills the holes in the console's haptics lane, in front of the filter. */
    private val hapticGapRepair = HapticGapRepair()
    /** Debug "Haptics: both handles", in its place: the holes filled and the right handle's effects given back. */
    private val hapticHandleSplit = HapticHandleSplit()
    /** Debug "PS5 match: play leftovers" off: only the console's leftover samples go, the holes stay. */
    private val hapticStaleSamples = HapticStaleSamples()
    /** Guards the repair and the filter. Taken before sourcePcmLock, never around writerLock (the writer takes it). */
    private val hapticsLaneLock = Object()
    /** Bytes the repair holds back, so the writer knows a tail is waiting without taking the lock. */
    @Volatile private var hapticsLaneHeldBytes = 0

    /** One received lane packet: stale samples out (or the holes filled), Sony's filter, then into staging. */
    private fun stageHapticsLane(data: ByteArray)
    {
        val fill = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsGapRepair
        synchronized(hapticsLaneLock) {
            if(SystemClock.elapsedRealtimeNanos() - lastHapticsSourceNs >= HAPTICS_SOURCE_QUIET_NS)
            {
                flushHapticsLaneLocked()
                sonyHapticFilter.startNewBlock()
            }
            // the repairs hold up to 8 ms, and only the single-clock writer flushes them
            val lane = if(fill && com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock)
            {
                val split = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsBothHandles
                // switched just now: the other one's last samples first
                if((if(split) hapticGapRepair.heldBytes else hapticHandleSplit.heldBytes) > 0)
                    flushHapticsLaneLocked()
                hapticHandleSplit.joinRight = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsJoinRight
                if(split) hapticHandleSplit.process(data) else hapticGapRepair.process(data)
            }
            else
            {
                flushHapticsLaneLocked()
                if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsPlayLeftovers) data else hapticStaleSamples.process(data)
            }
            hapticsLaneHeldBytes = hapticGapRepair.heldBytes + hapticHandleSplit.heldBytes
            appendNativeHapticsDataLocked(filterHapticsLane(lane))
        }
    }

    private fun filterHapticsLane(lane: ByteArray): ByteArray =
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSonyFilter)
            sonyHapticFilter.process(lane, restart = !com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsGapRepair)
        else lane

    /** The samples the repair still holds go to staging as they are. Leaves lastHapticsSourceNs alone: nothing came in. */
    private fun flushHapticsLaneLocked()
    {
        val rest = hapticGapRepair.flush() + hapticHandleSplit.flush()
        hapticsLaneHeldBytes = 0
        if(rest.isNotEmpty())
            appendNativeHapticsDataLocked(filterHapticsLane(rest), fromSource = false)
    }
    /** The Debug "Haptics: record 20 s" press this engine has already acted on. */
    private var hapticsRecordSeen = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsRecordAt

    private fun noteHapticsSignal(data: ByteArray)
    {
        // any sample above ~0.4% of full scale (|x| > 128 of 32767) counts as signal
        var i = 0
        while(i + 1 < data.size)
        {
            val v = (data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)
            if(v > HAPTICS_SIGNAL_FLOOR || v < -HAPTICS_SIGNAL_FLOOR)
            {
                val wasLive = hasLiveHapticsSignal()
                lastHapticsSignalNs = SystemClock.elapsedRealtimeNanos()
                // haptics started while a rumble was held (up to 5 s): the rumble goes, as on a PS5
                if(!wasLive && !com.metallic.chiaki.cloudpadui.data.DebugFlags.rumbleUnderHaptics &&
                    (outputState.motorLeft != 0 || outputState.motorRight != 0))
                    handleClassicRumble(0, 0)
                return
            }
            i += 2
        }
    }

    /** The HD haptics stream carried signal in the last [HAPTICS_SIGNAL_WINDOW_MS]. */
    fun hasLiveHapticsSignal(): Boolean
    {
        val t = lastHapticsSignalNs
        return t != 0L && SystemClock.elapsedRealtimeNanos() - t < HAPTICS_SIGNAL_WINDOW_MS * 1_000_000L
    }

    fun handleHapticsFrame(data: ByteArray, nativeElapsedRealtimeNs: Long): Boolean
    {
        if(data.size < 4)
            return false
        if(!isSupported() || !hasBluetoothPermission())
            return false

        noteHapticsSourceFrame(data.size, SystemClock.elapsedRealtimeNanos(), nativeElapsedRealtimeNs)
        noteHapticsSignal(data)
        val recordAt = com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsRecordAt
        if(recordAt != hapticsRecordSeen) { hapticsRecordSeen = recordAt; hapticsMeter.requestRecording() }
        hapticsMeter.addSource(data)
        // Sony's own client filter (SonyHapticFilter, PS5 CloudClientApp), Debug "Haptics: Sony client filter", live,
        // behind the stale sample removal, or the gap repair (Debug "Haptics: gap repair")
        stageHapticsLane(data)

        // Single clock (review #3/#4/#10): only stage here. The writer cuts each 32-frame packet itself on its 10.667 ms
        // tick, and staging is trimmed to 70 ms: the source runs at a fixed 3 kHz, so depth == age, and anything
        // older is late haptics, dropped rather than played late. (The two packetizers below fed up to ~150 ms.)
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock)
        {
            synchronized(sourcePcmLock) {
                val excess = nativeHapticsStagingCount - HAPTICS_SINGLE_CLOCK_MAX_LEAD_BYTES
                if(excess > 0)
                    trimHapticsLeadLocked((excess + PCM16_FRAME_BYTES - 1) / PCM16_FRAME_BYTES)
            }
            synchronized(writerLock) {
                signalHapticsFramesAvailableLocked(1)
                ensureWriterStartedLocked()
                writerLock.notifyAll()
            }
            return true
        }

        // Inline packetization: immediately drain any newly-complete 32-frame blocks from
        // staging into the output ring. Without this, the first packet of each effect waits
        // up to HAPTICS_PRODUCER_INTERVAL_NS (10 ms) before the packetizer thread fires.
        var inlineProduced = 0
        while(inlineProduced < HAPTICS_PACKETIZER_MAX_PACKETS_PER_TICK)
        {
            if(!tryPopNativeHapticsBlock(inlinePacketizePreBuffer, NATIVE_HAPTICS_BLOCK_BYTES_STREAM)) break
            convertNativeBlockToPacket(
                source = inlinePacketizePreBuffer,
                sourceOffset = 0,
                sourceLength = NATIVE_HAPTICS_BLOCK_BYTES_STREAM,
                target = inlinePacketizeScratch,
            )
            synchronized(writerLock) {
                copyPacketIntoOutputRingLocked(inlinePacketizeScratch)
                inlineProduced += 1
            }
        }

        synchronized(writerLock) {
            sourcePacketizerLastProducedPackets = inlineProduced.toLong()
            if(inlineProduced > 0)
            {
                sourcePacketizerProducedPackets += inlineProduced.toLong()
                packetizerProducedPackets += inlineProduced.toLong()
                signalHapticsFramesAvailableLocked(inlineProduced)
            }
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
        return true
    }

    fun isNativeHapticsActive(): Boolean
    {
        synchronized(writerLock) {
            if(hapticsOutputFrameCount > 0)
                return true
            if(nativeHapticsStagingCountVolatile >= NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
                return true
            return isHapticsCadenceLiveLocked(SystemClock.elapsedRealtimeNanos())
        }
    }

    fun getBtHapticsDebugSnapshot(): BtHapticsDebugSnapshot
    {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowMs = SystemClock.uptimeMillis()
        val sourceLastNs = lastHapticsFrameNs
        val sourceLastAgeMs = if(sourceLastNs > 0L) (nowNs - sourceLastNs).coerceAtLeast(0L) / 1_000_000L else 0L
        val liveBridge = bridge
        val transportDiagnostics = liveBridge?.getTransportDiagnostics()
        val hapticsTransportMode = liveBridge?.let { resolveHapticsTransport(it).transportName } ?: "none"
        synchronized(writerLock) {
            return BtHapticsDebugSnapshot(
                queuePackets = hapticsOutputFrameCount,
                stagingBytes = nativeHapticsStagingCountVolatile,
                framesAvailableGeneration = hapticsFramesAvailableGeneration,
                cadenceResetCount = hapticsCadenceResetCount,
                keepaliveSendCount = hapticsKeepaliveSendCount,
                deadlineCatchupCount = hapticsDeadlineCatchupCount,
                stagingOverwriteBytes = hapticsStagingOverwriteBytes,
                packetOverwriteCount = hapticsPacketOverwriteCount,
                deferredStateTrafficCount = deferredStateTrafficCount,
                combinedRouteArmed = combinedHapticsRouteArmed,
                pendingCombinedStateFlush = pendingCombinedStateFlush,
                packetizerSkippedCycles = packetizerSkippedCycles,
                packetizerProducedPackets = packetizerProducedPackets,
                sourcePacketizerProducedPackets = sourcePacketizerProducedPackets,
                sourcePacketizerLastProducedPackets = sourcePacketizerLastProducedPackets,
                sourcePacketizerQueueFullCount = sourcePacketizerQueueFullCount,
                hapticsSendAttempts = hapticsSendAttempts,
                hapticsSendSuccesses = hapticsSendSuccesses,
                hapticsSendFailures = hapticsSendFailures,
                hapticsSendBackoffRemainingUs = (hapticsSendBackoffUntilNs - nowNs)
                    .coerceAtLeast(0L) / 1_000L,
                hapticsLastSendDurationUs = hapticsLastSendDurationNs / 1_000L,
                hapticsMaxSendDurationUs = hapticsMaxSendDurationNs / 1_000L,
                hapticsSlowSendOver8MsCount = hapticsSlowSendOver8MsCount,
                hapticsSlowSendOver12MsCount = hapticsSlowSendOver12MsCount,
                hapticsSlowSendOver20MsCount = hapticsSlowSendOver20MsCount,
                hapticsSlowSendOver50MsCount = hapticsSlowSendOver50MsCount,
                hapticsLastSuccessAgeMs = if(lastSuccessfulHapticsSendNs > 0L)
                    (nowNs - lastSuccessfulHapticsSendNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                hapticsLastFailureAgeMs = if(lastFailedHapticsSendNs > 0L)
                    (nowNs - lastFailedHapticsSendNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                hapticsFastPathFallbackCount = hapticsFastPathFallbackCount,
                hapticsFastPathFallbackSuccessCount = hapticsFastPathFallbackSuccessCount,
                hapticsLastSendIntervalUs = hapticsLastSendIntervalNs / 1_000L,
                hapticsMaxSendIntervalUs = hapticsMaxSendIntervalNs / 1_000L,
                hapticsSendIntervalOver15MsCount = hapticsSendIntervalOver15MsCount,
                hapticsSendIntervalOver20MsCount = hapticsSendIntervalOver20MsCount,
                hapticsSendIntervalOver30MsCount = hapticsSendIntervalOver30MsCount,
                hapticsSendIntervalOver50MsCount = hapticsSendIntervalOver50MsCount,
                hapticsLastLargeSendIntervalUs = hapticsLastLargeSendIntervalNs / 1_000L,
                hapticsLastLargeSendIntervalAgeMs = if(hapticsLastLargeSendIntervalTimestampNs > 0L)
                    (nowNs - hapticsLastLargeSendIntervalTimestampNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                hapticsLastDeadlineMissUs = hapticsLastDeadlineMissNs / 1_000L,
                hapticsMaxDeadlineMissUs = hapticsMaxDeadlineMissNs / 1_000L,
                hapticsDeadlineMissCount = hapticsDeadlineMissCount,
                hapticsImmediateCatchupCount = hapticsImmediateCatchupCount,
                nowMs = nowMs,
                hapticsFramesReceived = hapticsFramesReceived,
                lastHapticsFrameBytes = lastHapticsFrameBytes,
                lastHapticsFrameAgeMs = sourceLastAgeMs,
                lastHapticsFrameDeltaUs = lastHapticsFrameDeltaNs / 1_000L,
                maxHapticsFrameDeltaUs = maxHapticsFrameDeltaNs / 1_000L,
                hapticsSourceGapOver20MsCount = hapticsSourceGapOver20MsCount,
                hapticsSourceGapOver30MsCount = hapticsSourceGapOver30MsCount,
                hapticsSourceGapOver50MsCount = hapticsSourceGapOver50MsCount,
                hapticsLastLargeSourceGapUs = hapticsLastLargeSourceGapNs / 1_000L,
                hapticsLastLargeSourceGapAgeMs = if(hapticsLastLargeSourceGapTimestampNs > 0L)
                    (nowNs - hapticsLastLargeSourceGapTimestampNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                hapticsNativeTimestampFrames = hapticsNativeTimestampFrames,
                hapticsNativeToKotlinLastDelayUs = hapticsNativeToKotlinLastDelayNs / 1_000L,
                hapticsNativeToKotlinMaxDelayUs = hapticsNativeToKotlinMaxDelayNs / 1_000L,
                hapticsNativeToKotlinDelayOver1MsCount = hapticsNativeToKotlinDelayOver1MsCount,
                hapticsNativeToKotlinDelayOver2MsCount = hapticsNativeToKotlinDelayOver2MsCount,
                hapticsNativeToKotlinDelayOver5MsCount = hapticsNativeToKotlinDelayOver5MsCount,
                hapticsNativeToKotlinDelayOver10MsCount = hapticsNativeToKotlinDelayOver10MsCount,
                hapticsNativeToKotlinDelayOver20MsCount = hapticsNativeToKotlinDelayOver20MsCount,
                hapticsNativeToKotlinLastLargeDelayUs = hapticsNativeToKotlinLastLargeDelayNs / 1_000L,
                hapticsNativeToKotlinLastLargeDelayAgeMs = if(hapticsNativeToKotlinLastLargeDelayTimestampNs > 0L)
                    (nowNs - hapticsNativeToKotlinLastLargeDelayTimestampNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                unexpectedHapticsFrameBytesCount = unexpectedHapticsFrameBytesCount,
                lastStagingOverwriteBytes = lastHapticsStagingOverwriteBytes,
                lastStagingOverwriteAgeMs = if(lastHapticsStagingOverwriteNs > 0L)
                    (nowNs - lastHapticsStagingOverwriteNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                partialFlushCount = partialFlushCount,
                packetizerLastTickAgeMs = if(packetizerLastTickNs > 0L)
                    (nowNs - packetizerLastTickNs).coerceAtLeast(0L) / 1_000_000L else 0L,
                packetizerLastTickLateUs = packetizerLastTickLateNs / 1_000L,
                packetizerMaxTickLateUs = packetizerMaxTickLateNs / 1_000L,
                packetizerLateTickCount = packetizerLateTickCount,
                packetizerLastProducedPackets = packetizerLastProducedPackets,
                hapticsTransportMode = hapticsTransportMode,
                hidSelectedDeviceName = transportDiagnostics?.selectedDeviceName,
                hidSelectedDeviceAddress = transportDiagnostics?.selectedDeviceAddress,
                hidConnectedDeviceCount = transportDiagnostics?.connectedDeviceCount ?: 0,
                hidCachedTransportMode = transportDiagnostics?.cachedTransportMode,
                hidSendDataRawReady = transportDiagnostics?.sendDataRawReady ?: false,
                hidSendDataHexReady = transportDiagnostics?.sendDataHexReady ?: false,
                hidSetReportRawReady = transportDiagnostics?.setReportRawReady ?: false,
                hidSetReportHexReady = transportDiagnostics?.setReportHexReady ?: false,
                hidGetReportReady = transportDiagnostics?.getReportReady ?: false,
                hidSendDataRawSignature = transportDiagnostics?.sendDataRawSignature,
                hidSendDataHexSignature = transportDiagnostics?.sendDataHexSignature,
                hidSetReportRawSignature = transportDiagnostics?.setReportRawSignature,
                hidSetReportHexSignature = transportDiagnostics?.setReportHexSignature,
                hidGetReportSignature = transportDiagnostics?.getReportSignature,
            )
        }
    }

    fun isControllerOutputAvailable(): Boolean = isSupported() && hasBluetoothPermission()

    private fun noteHapticsSourceFrame(size: Int, nowNs: Long, nativeElapsedRealtimeNs: Long)
    {
        val previousNs = lastHapticsFrameNs
        hapticsFramesReceived += 1L
        lastHapticsFrameBytes = size
        if(nativeElapsedRealtimeNs > 0L && nowNs >= nativeElapsedRealtimeNs)
        {
            val delayNs = nowNs - nativeElapsedRealtimeNs
            hapticsNativeTimestampFrames += 1L
            hapticsNativeToKotlinLastDelayNs = delayNs
            if(delayNs > hapticsNativeToKotlinMaxDelayNs)
                hapticsNativeToKotlinMaxDelayNs = delayNs
            if(delayNs >= 1_000_000L)
                hapticsNativeToKotlinDelayOver1MsCount += 1L
            if(delayNs >= 2_000_000L)
                hapticsNativeToKotlinDelayOver2MsCount += 1L
            if(delayNs >= 5_000_000L)
            {
                hapticsNativeToKotlinDelayOver5MsCount += 1L
                hapticsNativeToKotlinLastLargeDelayNs = delayNs
                hapticsNativeToKotlinLastLargeDelayTimestampNs = nowNs
            }
            if(delayNs >= 10_000_000L)
                hapticsNativeToKotlinDelayOver10MsCount += 1L
            if(delayNs >= 20_000_000L)
                hapticsNativeToKotlinDelayOver20MsCount += 1L
        }
        if(previousNs > 0L)
        {
            val deltaNs = (nowNs - previousNs).coerceAtLeast(0L)
            lastHapticsFrameDeltaNs = deltaNs
            if(deltaNs > maxHapticsFrameDeltaNs)
                maxHapticsFrameDeltaNs = deltaNs
            if(deltaNs >= 20_000_000L)
            {
                hapticsSourceGapOver20MsCount += 1L
                hapticsLastLargeSourceGapNs = deltaNs
                hapticsLastLargeSourceGapTimestampNs = nowNs
            }
            if(deltaNs >= 30_000_000L)
                hapticsSourceGapOver30MsCount += 1L
            if(deltaNs >= 50_000_000L)
                hapticsSourceGapOver50MsCount += 1L
        }
        if(size != REMOTE_PLAY_HAPTICS_FRAME_BYTES)
            unexpectedHapticsFrameBytesCount += 1L
        lastHapticsFrameNs = nowNs
    }

    /**
     * Request a short preview tone from the real DualSense BT speaker (0x39 Opus path) so the
     * user can hear the current volume level.  The writer thread picks up the flag and plays a
     * handful of savannah Opus packets.  Safe to call from any thread.
     */
    /** [durationMs] 0 = the short volume-preview clip; a duration (debug tests) plays a tone that long. */
    fun feedPreviewTone(volumePercent: Int, durationMs: Int = 0)
    {
        if(!isSupported() || !hasBluetoothPermission()) return
        DualSenseBtReportBuilder.speakerVolumePercent = volumePercent.coerceIn(0, 100)
        val cached = speakerPreviewPackets
        if(durationMs <= 0 && cached != null)
        {
            queuePreview(cached.take(PREVIEW_PACKET_LIMIT))
            return
        }
        toneCache[durationMs]?.let { queuePreview(it); return }
        // Encode off the caller thread. Failure must never be fatal: the preview is a nicety.
        Thread {
            try
            {
                val packets = if(durationMs > 0) DualSenseBtSpeakerAudio.generateTestTonePackets(durationMs, amplitude = TEST_TONE_AMPLITUDE)
                    else DualSenseBtSpeakerAudio.generateTestTonePackets()
                if(durationMs > 0 && packets.isNotEmpty()) toneCache[durationMs] = packets
                if(packets.isEmpty())
                    Log.w("DualSenseBtStream", "Speaker preview contains no packets")
                else if(durationMs > 0)
                    queuePreview(packets)
                else
                {
                    speakerPreviewPackets = packets
                    queuePreview(packets.take(PREVIEW_PACKET_LIMIT))
                }
            }
            catch(e: Throwable)
            {
                Log.w("DualSenseBtStream", "Speaker preview clip unavailable; skipping preview", e)
            }
        }.start()
    }

    /**
     * One volume-slider step: sets the new speaker ([headphone] false) or headphone volume and plays the click at it,
     * cutting off a click still playing so holding the slider doesn't pile them up. 0 % is silent. The click follows
     * the pad's route (jack while headphones are in). Safe to call from any thread.
     */
    fun feedVolumeClick(volumePercent: Int, headphone: Boolean)
    {
        if(!isSupported() || !hasBluetoothPermission()) return
        val v = volumePercent.coerceIn(0, 100)
        if(headphone) DualSenseBtReportBuilder.headphoneVolumePercent = v else DualSenseBtReportBuilder.speakerVolumePercent = v
        if(v == 0) return
        val packets = volumeClickPackets ?: runCatching {
            DualSenseBtSpeakerAudio.loadClipPackets(appContext, VOLUME_CLICK_ASSET).takeIf { it.isNotEmpty() }
        }.onFailure { Log.w("DualSenseBtStream", "Volume click unavailable", it) }.getOrNull()?.also { volumeClickPackets = it }
        packets ?: return
        // never cut a click in the middle of its sound: chopping the waveform there is an audible crack. But every step
        // must be heard (spamming the slider skipped clicks when they were just dropped), so:
        //  - nothing playing, or only the click's faded tail / trailing silence left: this one starts now
        //  - a click still sounding: this one plays right after it; at most one waits, so a burst never lags behind
        synchronized(writerLock) {
            val clip = packets.size * 2
            val left = previewOpus.size
            when {
                left <= clip * 3 / 10 -> {
                    previewOpus.clear()
                    packets.forEach { previewOpus.addLast(it.opus1); previewOpus.addLast(it.opus2) }
                }
                left <= clip -> packets.forEach { previewOpus.addLast(it.opus1); previewOpus.addLast(it.opus2) }
                else -> return   // one already waiting: the volume above is what it plays at
            }
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    /**
     * The pad takes ONE audio stream, and the controller state must not be sent beside it. So the preview's frames
     * ride the writer's 0x36 carrier (one Opus frame per 10.667 ms report, with haptics when they run and the full
     * controller state every time), like the stream's controller audio. A separate 0x39 speaker stream competed with
     * haptics and stuttered whenever a trigger / LED report was slipped between its packets.
     */
    private fun queuePreview(packets: List<DualSenseBtSpeakerAudio.DualFramePacket>)
    {
        synchronized(writerLock) {
            previewOpus.clear()
            packets.forEach { previewOpus.addLast(it.opus1); previewOpus.addLast(it.opus2) }
            ensureWriterStartedLocked()
            writerLock.notifyAll()
        }
    }

    /** HD haptics are live on the combined carrier (armed, queued, or within their cadence grace). */
    private fun hapticsOwnAudioLocked(): Boolean =
        combinedHapticsRouteArmed || hapticsOutputFrameCount > 0 ||
            isHapticsCadenceLiveLocked(SystemClock.elapsedRealtimeNanos())

    /** Speaker audio for this pad is playing (preview queued, or the stream's controller audio is on for this pad). */
    private fun speakerAudioLiveLocked(): Boolean =
        previewOpus.isNotEmpty() || (ControllerSpeakerBus.enabled && busAudioForMe() &&
            // a per-pad engine keeps its audio clock only while its own channel has had audio lately, so player 2's
            // pad doesn't stream silence just because player 1's channel is active. Except with 2+ pads: there every
            // pad's carrier runs the whole time (silence between sounds). Starting player 2's carrier on its first
            // sound doubled the TV's Bluetooth traffic at once, delayed player 1's reports in the air and cut player
            // 1's sound off (2026-10-23). A constant load never surprises the radio.
            (speakerConsumer == null || ControllerSpeakerBus.hasRecentAudio(this) ||
                (DualSenseFeedbackFanOut.active?.engineCount ?: 1) >= 2))

    /** The writer is streaming 0x36 carriers right now (each one already carries the full controller state). */
    private fun mediaCarrierLiveLocked(nowNs: Long): Boolean =
        hapticsOutputFrameCount > 0 || isHapticsCadenceLiveLocked(nowNs) || speakerAudioLiveLocked()

    fun updateHeadphoneVolume(volumePercent: Int)
    {
        DualSenseBtReportBuilder.headphoneVolumePercent = volumePercent.coerceIn(0, 100)
        synchronized(writerLock)
        {
            queueSlowStateLocked(force = true)
            lastAudioStateCarrierMs = 0L
            writerLock.notifyAll()
        }
    }

    fun updateSpeakerVolume(volumePercent: Int)
    {
        DualSenseBtReportBuilder.speakerVolumePercent = volumePercent.coerceIn(0, 100)
        synchronized(writerLock)
        {
            queueSlowStateLocked(force = true)
            lastAudioStateCarrierMs = 0L
            writerLock.notifyAll()
        }
    }

    // -------------------------------------------------------------------------
    // Speaker live audio streaming thread + preview tone via real 0x39 path
    // -------------------------------------------------------------------------

    private fun startSpeakerThread()
    {
        if(speakerThreadRunning) return
        speakerThreadRunning = true
        if(reportContext != null) ControllerSpeakerBus.registerConsumer(this)
        speakerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            DualSenseBtReportBuilder.bindThread(reportContext)
            speakerLoop()
            speakerThreadRunning = false
        }, "DualSenseBtSpeaker").also { it.isDaemon = true; it.start() }
    }

    private fun stopSpeakerThread()
    {
        if(reportContext != null) ControllerSpeakerBus.unregisterConsumer(this)
        speakerThreadRunning = false
        speakerThread?.interrupt()
        runCatching { speakerThread?.join(500) }
        speakerThread = null
    }

    private fun startJackPoller()
    {
        jackPollerRunning = true
        jackPollerThread = Thread(
        {
            DualSenseBtReportBuilder.bindThread(reportContext)
            var lastPlugged: Boolean? = null
            var lastMicMuted: Boolean? = null
            var lastRouteActive = false
            while(jackPollerRunning)
            {
                try
                {
                    val liveBridge = bridge
                    if(liveBridge != null)
                    {
                        // Re-assert this pad's full state once a second while nothing else streams it (HD haptics
                        // re-send it ~94x/s). State reports otherwise only go out on change, so any foreign write to
                        // the pad's lights / triggers stuck until the next change.
                        synchronized(writerLock) {
                            if(!mediaCarrierLiveLocked(SystemClock.elapsedRealtimeNanos()))
                            {
                                lastStateTransportReport = null
                                queueSlowStateLocked(force = true)
                                ensureWriterStartedLocked()
                                writerLock.notifyAll()
                            }
                        }
                        if(!com.metallic.chiaki.cloudpadui.data.DebugFlags.jackPolling)
                        {
                            Thread.sleep(1000)
                            continue
                        }
                        val prefs = Preferences(appContext)
                        val autoSwitchEnabled = prefs.controllerAutoSwitchOutput
                        if(!autoSwitchEnabled)
                        {
                            if(lastRouteActive)
                            {
                                lastRouteActive = false
                                if(isSlotZero)
                                    controllerJackStateCallback?.invoke(false)
                            }
                            Thread.sleep(1000)
                            continue
                        }
                        if(SUSPEND_JACK_POLLER_DURING_HAPTICS && isNativeHapticsActive())
                        {
                            Thread.sleep(1000)
                            continue
                        }
                        // While the 0x36 carrier streams audio/haptics, read the pad only every 4 s. Each read is a
                        // request/reply that keeps the Bluetooth service busy until the pad answers, and Android's
                        // sendData() waits for the service: TV logs showed ~1 in 5 carrier sends taking >12 ms and up
                        // to 260 ms - the pad-speaker / haptics stutter. A jack change still shows within a few seconds.
                        val carrierLive = synchronized(writerLock) { mediaCarrierLiveLocked(SystemClock.elapsedRealtimeNanos()) }
                        if(carrierLive)
                        {
                            val nowMs = SystemClock.uptimeMillis()
                            // 2+ pads share the one Bluetooth service, so a read on either pad stalls both pads' audio
                            // (TV, 2026-10-23: ~1.2 reads/s, a hiccup on one pad or the other every ~0.75 s). Multiplayer
                            // reads every 5 s per pad, the pads 2.5 s apart so two reads never stack (a headset still
                            // switches over within ~5 s).
                            val multiPad = (DualSenseFeedbackFanOut.active?.engineCount ?: 1) >= 2
                            val dueMs = if(!multiPad) lastJackReadMs + JACK_READ_INTERVAL_WHILE_STREAMING_MS
                                else if(lastJackReadMs == 0L) 0L
                                else lastJackReadMs + JACK_READ_INTERVAL_MULTI_PAD_MS
                            val slotPhaseOk = !multiPad || lastJackReadMs != 0L ||
                                (nowMs / (JACK_READ_INTERVAL_MULTI_PAD_MS / 2)) % 2L == (padSlot % 2).toLong()
                            if(nowMs < dueMs || !slotPhaseOk || nowMs < jackReadPausedUntilMs)
                            {
                                Thread.sleep(250)
                                continue
                            }
                            lastJackReadMs = nowMs
                        }
                        val result = liveBridge.requestInputReport()
                        // A pad that stops answering these reads (seen after the app was killed mid-session, e.g. by
                        // an update) holds Android's per-device HID queue for the whole handshake timeout each time,
                        // and the speaker audio queues behind it: clumps and gaps although every carrier is sent on
                        // time. Two failures in a row while streaming: pause the reads 30 s and tell the user once.
                        // Only a pad that is connected and doesn't answer counts: with no controller at all every read
                        // fails at once, and the notice told users with none to "turn the controller off and on".
                        if(carrierLive && (result.success || liveBridge.hasSelectedDevice))
                        {
                            if(result.success) jackReadFailures = 0
                            else if(++jackReadFailures >= 2)
                            {
                                jackReadFailures = 0
                                jackReadPausedUntilMs = SystemClock.uptimeMillis() + JACK_READ_BACKOFF_MS
                                Log.w(TAG_STREAM, "jack reads timing out: paused ${JACK_READ_BACKOFF_MS / 1000} s")
                                if(!unresponsiveNoticeShown)
                                {
                                    unresponsiveNoticeShown = true
                                    com.metallic.chiaki.cloudpadui.data.Notices.post(
                                        "Controller connection unstable",
                                        "Turn the controller off and on to restore its audio", alert = true)
                                }
                            }
                        }
                        // Player 1's controller gone, or not answering: it comes back unmuted by itself, so its next
                        // reading is where it stands and no press (that switched the microphone on). Without it the bridge
                        // reads another DualSense, whose mute button isn't player 1's
                        val ownPad = pinnedAddress == null ||
                            runCatching { liveBridge.getSelectedDevice()?.address }.getOrNull().equals(pinnedAddress, ignoreCase = true)
                        if(!result.success || !ownPad) lastMicMuted = null
                        if(result.success && result.report != null)
                        {
                            val status = DualSenseInfoParser.parseInputStatus(result.report)
                            if(status != null)
                            {
                                // Battery rides along on the report the jack poller
                                // already requests, so surfacing it costs no extra
                                // BT traffic. Null while unparseable/unknown.
                                controllerBatteryPercent =
                                    status.batteryPercent.removeSuffix("%").toIntOrNull()?.coerceIn(0, 100)
                                controllerPowerState = status.powerState
                                if(isSlotZero && ownPad && com.metallic.chiaki.cloudpadui.data.DebugFlags.micButton && status.micMuted != lastMicMuted)
                                {
                                    val pressed = lastMicMuted != null
                                    lastMicMuted = status.micMuted
                                    Log.i(TAG_STREAM, "mute button: muted=${status.micMuted} pressed=$pressed")
                                    micMuteListener?.invoke(status.micMuted, pressed)
                                }
                                val plugged = status.headphonesPlugged
                                // this pad's own route, re-applied every poll so nothing (a resume re-sync) can leave
                                // it stale: the poller only reacts to changes below
                                DualSenseBtReportBuilder.headphoneMode = plugged
                                knownJackPlugged = plugged
                                if(plugged != lastPlugged)
                                {
                                    lastPlugged = plugged
                                    lastRouteActive = plugged
                                    // the controller card: its headphone volume shows only while a headset is in
                                    com.metallic.chiaki.cloudpadui.data.ControllerJacks.set(pinnedAddress, plugged)
                                    // shared: the stream's main mix goes to every plugged jack (tablet muted) while any
                                    // pad has headphones in
                                    if(plugged) pluggedJacks.add(this) else pluggedJacks.remove(this)
                                    applyAnyJackRoute()
                                    jackNoticeListener?.invoke(padSlot, plugged)
                                    // player 1's own jack state: what the console and the stream UI are told
                                    if(isSlotZero)
                                        controllerJackStateCallback?.invoke(plugged)
                                    synchronized(writerLock)
                                    {
                                        queueSlowStateLocked(force = true)
                                        lastAudioStateCarrierMs = 0L
                                        writerLock.notifyAll()
                                    }
                                }
                            }
                        }
                    }
                    Thread.sleep(1000)
                }
                catch(e: InterruptedException) { break }
                catch(e: Exception)
                {
                    try { Thread.sleep(1000) } catch(_: InterruptedException) { break }
                }
            }
        }, "DualSenseBtJackPoller").also { it.isDaemon = true; it.start() }
    }

    private fun stopJackPoller()
    {
        jackPollerRunning = false
        jackPollerThread?.interrupt()
        jackPollerThread = null
    }

    /**
     * Speaker streaming loop — runs while the BT feedback is active.
     *
     * Two modes:
     *  1. PREVIEW: when [pendingSpeakerPreview] is set, play a few savannah packets
     *     through the real 0x39 path so the user hears the new volume level.
     *  2. LIVE: when [ControllerSpeakerBus.enabled], pop two 10.667 ms Opus
     *     frames and send them through the known-audible 0x39 two-frame report.
     *
     * Deadline model (Patch 2 speaker fix):
     *  nextDeadlineNs is the UPCOMING send deadline, set to now+period at arm time
     *  and advanced by period AFTER each send. Pop-wait windows are always anchored
     *  to nextDeadlineNs, so they have ~19 ms to wait for frames regardless of how
     *  long the previous BT send took. The drift guard after each send clamps
     *  nextDeadlineNs forward if a stall pushed us more than one period behind,
     *  preventing back-to-back sends that drain the thin frame buffer.
     */
    private fun speakerLoop()
    {
        val periodNs = DualSenseBtSpeakerAudio.REPORT_PERIOD_TWO_NS
        var nextDeadlineNs = 0L
        var speakerRouteArmed = false
        var armedBridge: DualSenseBtHidBridge? = null
        val zeroOpus = ByteArray(DualSenseBtSpeakerAudio.OPUS_BYTES_PER_FRAME)
        val zeroPcm = ByteArray(DualSenseBtSpeakerAudio.PCM_BYTES_PER_FRAME)
        var lastHeadphoneMode = DualSenseBtReportBuilder.headphoneMode
		var lastSpeakerDiagMs = 0L

        while(speakerThreadRunning && !Thread.currentThread().isInterrupted)
        {
            val liveBridge = bridge
            if(armedBridge !== liveBridge)
            {
                speakerRouteArmed = false; speakerRouteLive = false
                armedBridge = liveBridge
                nextDeadlineNs = 0L
            }

            // Re-arm when headphone/speaker mode changes mid-stream
            val currentHeadphoneMode = DualSenseBtReportBuilder.headphoneMode
            if (currentHeadphoneMode != lastHeadphoneMode) {
                lastHeadphoneMode = currentHeadphoneMode
                speakerRouteArmed = false; speakerRouteLive = false
                nextDeadlineNs = 0L
            }

            // --- Preview ---
            val doPreview = synchronized(writerLock) {
                if(pendingSpeakerPreview) { pendingSpeakerPreview = false; true } else false
            }
            if(doPreview)
            {
                val packets = pendingPreviewPackets.takeIf { it.isNotEmpty() }
                if(packets != null && liveBridge != null)
                {
                    if(!armSpeakerRouteForPreview(liveBridge))
                    {
                        nextDeadlineNs = 0L
                        continue
                    }
                    DualSenseBtSpeakerAudio.resetCounters()
                    speakerRouteArmed = true; speakerRouteLive = true
                    val count = packets.size
                    var pDeadline = SystemClock.elapsedRealtimeNanos()
                    val transport = resolveSpeakerTransport(liveBridge)
                    for(i in 0 until count)
                    {
                        if(!speakerThreadRunning) break
                        // HD haptics started mid-preview: hand the rest to the writer's 0x36 carrier, which now owns
                        // the pad's audio, instead of competing with it
                        val handedOver = synchronized(writerLock) {
                            if(!hapticsOwnAudioLocked()) false else {
                                previewOpus.clear()
                                for(j in i until count) { previewOpus.addLast(packets[j].opus1); previewOpus.addLast(packets[j].opus2) }
                                writerLock.notifyAll()
                                true
                            }
                        }
                        if(handedOver) break
                        val report = DualSenseBtSpeakerAudio.buildTwoFrameReport(
                            packets[i],
                            includeHapticsTail = false,
                        )
                        sendSpeakerReport(liveBridge, report, transport)
                        pDeadline += DualSenseBtSpeakerAudio.REPORT_PERIOD_TWO_NS
                        parkSpeakerUntil(pDeadline)
                    }
                }
                nextDeadlineNs = 0L
                continue
            }

            // --- Live streaming ---
            if(ControllerSpeakerBus.enabled && liveBridge != null && busAudioForMe())
            {
                // Double-drain guard: when the combined haptics route is armed, the writerLoop
                // already carries one Opus frame per 10.666ms inside every 0x36 report.
                // Running the 0x39 speakerLoop simultaneously drains ControllerSpeakerBus at
                // ~187.5 fps combined vs 100 fps production — starvation in ~180ms → silence.
                // Yield here; when haptics stop and combinedHapticsRouteArmed resets to false,
                // this loop re-arms the 0x39 path automatically on the next iteration.
                // Speaker audio always rides the writer's 0x36 carrier now (see shouldSendKeepaliveLocked); this thread's
                // own 0x39 path no longer sends live audio.
                val combinedOwnsAudio = true
                if(combinedOwnsAudio) {
					// The combined 0x36 writer owns the Opus slot. Wake it when PADSPK
					// becomes active even if there are currently no haptics packets.
					synchronized(writerLock) { writerLock.notifyAll() }
					val nowMs = SystemClock.uptimeMillis()
					if(nowMs - lastSpeakerDiagMs >= 5000L)
					{
						lastSpeakerDiagMs = nowMs
						val d = ControllerSpeakerBus.debugSnapshot()
						Log.w("DSSpeakerDiag", "owner=combined depth=${d.depth} in=${d.framesIn} out=${d.framesOut} " +
							"overflow=${d.overflowDrops} empty=${d.emptyPops} conceal=${d.concealedPops} " +
							"deadlineSkips=$speakerDeadlineSkips pushAgeMs=${d.lastPushAgeMs}")
					}
                    speakerRouteArmed = false; speakerRouteLive = false
                    nextDeadlineNs = 0L
                    LockSupport.parkNanos(8_000_000L)
                    continue
                }
                if(!speakerRouteArmed)
                {
                    if(ControllerSpeakerBus.depth() < 4)  // wait for 4-frame buffer (~42ms) before arming
                    {
                        LockSupport.parkNanos(4_000_000L)
                        continue
                    }
                    if(!armSpeakerRouteForPreview(liveBridge))
                    {
                        speakerRouteArmed = false; speakerRouteLive = false
                        nextDeadlineNs = 0L
                        LockSupport.parkNanos(40_000_000L)
                        continue
                    }
                    DualSenseBtSpeakerAudio.resetCounters()
                    speakerRouteArmed = true; speakerRouteLive = true
                    // Set deadline one period ahead so the very first pop-wait window
                    // has the full ~19 ms to wait for frames.
                    nextDeadlineNs = SystemClock.elapsedRealtimeNanos() + periodNs
                }
                else if(nextDeadlineNs == 0L)
                {
                    nextDeadlineNs = SystemClock.elapsedRealtimeNanos() + periodNs
                }

                // Pop-wait windows are anchored to nextDeadlineNs (the upcoming send
                // deadline), guaranteeing ~19 ms of wait time even right after a park.
                // Previously nextDeadlineNs was set to 'now' at arm time, making these
                // windows immediately expire on every second-and-later iteration.
                val popDeadline = nextDeadlineNs - 2_000_000L
                while(ControllerSpeakerBus.depth() < 1 && SystemClock.elapsedRealtimeNanos() < popDeadline && speakerThreadRunning)
                    LockSupport.parkNanos(300_000L)
                // Underrun must emit a REAL encoded silence packet, not 200 zero
                // bytes: 0x00 is a SILK-mode mono TOC, so feeding it mid
                // CELT-stereo stream makes the firmware decoder swallow a
                // codec/channel switch and renders as an artifact rather than
                // silence. zeroOpus stays only as a last resort if the service
                // never published a silence frame. See TechAntohere/Senshi#1.
                val underrunFrame = ControllerSpeakerBus.getSilenceFrame() ?: zeroOpus
                val opus1 = ControllerSpeakerBus.popFrame(speakerConsumer) ?: underrunFrame
                val pop2Deadline = nextDeadlineNs - 1_000_000L
                while(ControllerSpeakerBus.depth() < 1 && SystemClock.elapsedRealtimeNanos() < pop2Deadline && speakerThreadRunning)
                    LockSupport.parkNanos(200_000L)
                val opus2 = ControllerSpeakerBus.popFrame(speakerConsumer) ?: underrunFrame
                val report = DualSenseBtSpeakerAudio.buildTwoFrameReport(
                    DualSenseBtSpeakerAudio.DualFramePacket(
                        opus1 = opus1,
                        opus2 = opus2,
                        pcm1 = zeroPcm,
                        pcm2 = zeroPcm,
                    ),
                    routeSpeaker = !DualSenseBtReportBuilder.headphoneMode,
                    includeHapticsTail = false,
                )
                // Park until the deadline, then send. This keeps send timing at the
                // deadline boundary rather than send-to-send relative, so pop-wait
                // windows in the next iteration are always relative to a future point.
                parkSpeakerUntil(nextDeadlineNs)
                sendSpeakerReport(liveBridge, report, resolveSpeakerTransport(liveBridge))
                nextDeadlineNs += periodNs
                // Drift guard. The pad consumes audio on a strict isochronous
                // grid: exactly one report per period. Lateness must NOT be
                // repaid -- arriving early, even once, overflows a shallow
                // firmware-side intake buffer and audibly cuts out.
                //
                // The previous rule (nowAfterSend + periodNs/4) did exactly
                // that: it scheduled the next report ~5 ms after a late one,
                // off-grid, producing the late-then-early pattern that triggers
                // the dropout. Instead advance by WHOLE periods until at least
                // one full period ahead, staying on the original grid, and drop
                // the frames belonging to the slots we skipped rather than
                // playing them back late. The haptics writer already does this.
                // See hifihedgehog, TechAntohere/Senshi#1.
                val nowAfterSendNs = SystemClock.elapsedRealtimeNanos()
                if(nextDeadlineNs < nowAfterSendNs)
                {
                    var skippedSlots = 0
                    while(nextDeadlineNs < nowAfterSendNs + periodNs)
                    {
                        nextDeadlineNs += periodNs
                        skippedSlots++
                    }
                    // Two Opus frames per report.
                    repeat(skippedSlots * 2) { ControllerSpeakerBus.popFrame(speakerConsumer) }
                    speakerDeadlineSkips += skippedSlots
                }
            }
            else
            {
                speakerRouteArmed = false; speakerRouteLive = false
                nextDeadlineNs = 0L
                LockSupport.parkNanos(8_000_000L)
            }
        }
    }

    private fun resolveSpeakerTransport(
        liveBridge: DualSenseBtHidBridge,
    ): DualSenseBtHidBridge.OutputTransportMode =
        liveBridge.resolveBestAvailableTransport(
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_HEX,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_HEX,
        )

    private fun sendSpeakerReport(
        liveBridge: DualSenseBtHidBridge,
        report: ByteArray,
        transport: DualSenseBtHidBridge.OutputTransportMode,
    )
    {
        if(!liveBridge.sendOutputReportFast(report, transport))
        {
            liveBridge.sendOutputReport(report, streaming = true, transportMode = transport)
        }
    }

    private fun parkSpeakerUntil(deadlineNs: Long)
    {
        while(speakerThreadRunning && !Thread.currentThread().isInterrupted)
        {
            val remainingNs = deadlineNs - SystemClock.elapsedRealtimeNanos()
            if(remainingNs <= 0L) return
            if(remainingNs > 1_500_000L)
            {
                LockSupport.parkNanos(remainingNs - 500_000L)
            }
            else
            {
                spinPause()
            }
        }
    }

    /** Send the speaker activation sequence needed before any 0x39 audio reports. */
    private fun armSpeakerRouteForPreview(liveBridge: DualSenseBtHidBridge): Boolean
    {
        val state = synchronized(writerLock) { outputState.persistentStateSnapshot() }
        val bt = DualSenseBtHidBridge.OutputTransportMode.AUTO
        fun sleepMs(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } }
        fun sendRoute(report: ByteArray): Boolean =
            liveBridge.sendOutputReport(report, streaming = true, transportMode = bt).success

        if(!sendRoute(DualSenseBtReportBuilder.buildPrimeReport(state)))
            return false
        sleepMs(8)
        if(!sendRoute(DualSenseBtReportBuilder.buildSpeakerActivationReport(state)))
            return false
        sleepMs(15)
        if(!sendRoute(DualSenseBtReportBuilder.buildControllerDataReport(state = state, ledReady = false, speakerRegularBtOutput = true)))
            return false
        sleepMs(8)
        if(!sendRoute(DualSenseBtReportBuilder.buildControllerDataReport(state = state, ledReady = true, speakerRegularBtOutput = true)))
            return false
        sleepMs(8)
        if(!sendRoute(DualSenseBtReportBuilder.buildSpeakerActivationReport(state)))
            return false
        sleepMs(15)
        return true
    }

    // -------------------------------------------------------------------------
    // fixed-rate packetizer thread.
    //
    // runs independently from the native audio callback. every controller period
    // drains full pcm blocks from the source staging ring into the packet queue.
    // advance nextFireNs by a fixed interval so jitter corrects on the next cycle.
    // -------------------------------------------------------------------------

    private fun packetizerLoop()
    {
        DualSenseBtReportBuilder.bindThread(reportContext)
        // use audio priority here; urgent audio was too aggressive.
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        // advance the target by a fixed interval.
        var nextFireNs = SystemClock.elapsedRealtimeNanos() + HAPTICS_PRODUCER_INTERVAL_NS
        val packetScratch = ByteArray(BT_PACKET_SAMPLE_BYTES)

        while(packetizerRunning)
        {
            // Coarse sleep when more than 2 ms remains
            val remainingNs = nextFireNs - SystemClock.elapsedRealtimeNanos()
            if(remainingNs > 2_000_000L)
            {
                try
                {
                    Thread.sleep((remainingNs / 1_000_000L) - 1L)
                }
                catch(_: InterruptedException)
                {
                    if(!packetizerRunning)
                        return
                }
            }
            else if(remainingNs > 250_000L)
            {
                LockSupport.parkNanos(remainingNs - 200_000L)
                if(Thread.interrupted())
                    return
            }
            // Fine spin - sub-0.2ms precision
            while(packetizerRunning && SystemClock.elapsedRealtimeNanos() < nextFireNs)
            {
                spinPause()
            }
            if(!packetizerRunning) return

            val tickNs = SystemClock.elapsedRealtimeNanos()
            val tickLateNs = (tickNs - nextFireNs).coerceAtLeast(0L)
            synchronized(writerLock) {
                packetizerLastTickNs = tickNs
                packetizerLastTickLateNs = tickLateNs
                if(tickLateNs > 250_000L)
                {
                    packetizerLateTickCount += 1L
                }
                if(tickLateNs > packetizerMaxTickLateNs)
                    packetizerMaxTickLateNs = tickLateNs
            }

            // advance by one fixed interval.
            nextFireNs += HAPTICS_PRODUCER_INTERVAL_NS

            /*
             * FIX 2 (2026-08-31): clamp the deadline.
             *
             * The single += above is unbounded, so after any long descheduling
             * the loop replays history in a catch-up burst instead of resuming
             * on the grid. The speaker writer already handles this correctly;
             * its comment claims "the haptics writer already does this" -- it
             * did not. Same pattern here: walk forward in WHOLE periods until
             * at least one period ahead of now, staying on the original grid.
             */
            val resyncNowNs = SystemClock.elapsedRealtimeNanos()
            if(nextFireNs < resyncNowNs)
            {
                while(nextFireNs < resyncNowNs + HAPTICS_PRODUCER_INTERVAL_NS)
                {
                    nextFireNs += HAPTICS_PRODUCER_INTERVAL_NS
                    packetizerResyncSkipCount += 1L
                }
            }

            if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock)
                continue  // switched to single clock while running: the writer owns packetizing now

            var produced = 0
            while(packetizerRunning && produced < HAPTICS_PACKETIZER_MAX_PACKETS_PER_TICK)
            {
                if(!tryPopNativeHapticsBlock(hapticsPreBuffer, NATIVE_HAPTICS_BLOCK_BYTES_STREAM))
                    break

                convertNativeBlockToPacket(
                    source = hapticsPreBuffer,
                    sourceOffset = 0,
                    sourceLength = NATIVE_HAPTICS_BLOCK_BYTES_STREAM,
                    target = packetScratch,
                )
                synchronized(writerLock) {
                    if(!packetizerRunning)
                        return
                    copyPacketIntoOutputRingLocked(packetScratch)
                    produced += 1
                }
            }

            // flush partial blocks after they sit idle long enough.
            if(produced == 0 && packetizerRunning)
            {
                val stagingCount: Int
                synchronized(sourcePcmLock) { stagingCount = nativeHapticsStagingCount }
                if(stagingCount in 1 until NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
                {
                    val sourceIdleNs = SystemClock.elapsedRealtimeNanos() - lastHapticsSourceNs
                    if(sourceIdleNs >= HAPTICS_PARTIAL_FLUSH_IDLE_MS * 1_000_000L)
                    {
                        hapticsPreBuffer.fill(0)
                        val flushed = synchronized(sourcePcmLock) {
                            val count = nativeHapticsStagingCount.coerceAtMost(NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
                            if(count > 0)
                            {
                                val chunk1 = minOf(count, nativeHapticsStaging.size - nativeHapticsStagingHead)
                                System.arraycopy(nativeHapticsStaging, nativeHapticsStagingHead, hapticsPreBuffer, 0, chunk1)
                                if(chunk1 < count)
                                    System.arraycopy(nativeHapticsStaging, 0, hapticsPreBuffer, chunk1, count - chunk1)
                                nativeHapticsStagingHead = (nativeHapticsStagingHead + count) % nativeHapticsStaging.size
                                nativeHapticsStagingCount -= count
                                nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
                                true
                            }
                            else false
                        }
                        if(flushed)
                        {
                            convertNativeBlockToPacket(
                                source = hapticsPreBuffer,
                                sourceOffset = 0,
                                sourceLength = NATIVE_HAPTICS_BLOCK_BYTES_STREAM,
                                target = packetScratch,
                            )
                            synchronized(writerLock) {
                                if(packetizerRunning)
                                {
                                    copyPacketIntoOutputRingLocked(packetScratch)
                                    produced += 1
                                    partialFlushCount += 1L
                                }
                            }
                        }
                    }
                }
            }

            synchronized(writerLock) {
                packetizerLastProducedPackets = produced.toLong()
                if(produced > 0)
                {
                    packetizerProducedPackets += produced.toLong()
                    signalHapticsFramesAvailableLocked(produced)
                }
                else
                {
                    packetizerSkippedCycles += 1L
                }
            }

        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireHapticsWakeLock()
    {
        val existingWakeLock = hapticsWakeLock
        if(existingWakeLock?.isHeld == true)
            return

        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        hapticsWakeLock = (existingWakeLock ?: powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Chiaki:DualSenseBtHaptics",
        ).apply {
            setReferenceCounted(false)
        }).also { wakeLock ->
            runCatching {
                if(!wakeLock.isHeld)
                    wakeLock.acquire()
            }
        }
    }

    private fun releaseHapticsWakeLock()
    {
        hapticsWakeLock?.let { wakeLock ->
            runCatching {
                if(wakeLock.isHeld)
                    wakeLock.release()
            }
        }
    }

    private fun stopBtForegroundWork()
    {
        releaseHapticsWakeLock()
        ControllerBtForegroundService.stop(appContext)
    }

    private fun ensurePacketizerStartedLocked()
    {
        // single clock: the writer packetizes on its own tick (see pullSingleClockHapticsBlockLocked)
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock)
            return
        val existing = packetizerThread
        if(existing != null && existing.isAlive)
            return

        packetizerRunning = true
        val worker = Thread {
            try { packetizerLoop() }
            finally {
                synchronized(writerLock) {
                    if(Thread.currentThread() === packetizerThread)
                        packetizerThread = null
                }
            }
        }.apply {
            name = "DualSenseBtPacketizer"
            isDaemon = true
        }
        packetizerThread = worker
        worker.start()
    }

    private fun writerLoop()
    {
        DualSenseBtReportBuilder.bindThread(reportContext)
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        writerUrgentPriority = false
        val packetBuffer = ByteArray(BT_PACKET_SAMPLE_BYTES)
        val secondPacketBuffer = ByteArray(BT_PACKET_SAMPLE_BYTES)
        val reportBuffer = ByteArray(DualSenseBtAudioHapticsBuilder.REPORT_SIZE)
        val combinedReportBuffer = ByteArray(DualSenseBtReportBuilder.COMBINED_CONTROLLER_HAPTICS_REPORT_SIZE)
        var nextHapticsDeadlineNs = 0L
        var hapticsCadenceAnchorNs = 0L
        var hapticsCadencePacketsSent = 0L

        while(true)
        {
            var stateToSend: PendingStateSnapshot? = null
            var stateSendPreferInterrupt = false
            var sendHapticsPacket = false
            var sendHapticsFrameCount = 1
            var sendKeepalive = false
            var sendRouteUpdateNow = false
            var sendCombinedStateCarrier = false
            var sendTriggerOffReport = false
            var prearmCombinedRoute = false
            var preciseWaitUntilNs = 0L
            var restartHapticsStreamNow = false
            var rumbleToSend: Pair<Int, Int>? = null
            var keepaliveIsSpeakerClock = false
            var carrierClockSlot = false

            synchronized(writerLock) {
                while(!writerStopRequested)
                {
                    if(pendingRumbles.isNotEmpty() && heldRumbleStopWaitNsLocked(SystemClock.elapsedRealtimeNanos()) == 0L)
                    {
                        rumbleToSend = pendingRumbles.removeFirst()
                        break
                    }
                    val nowMs = SystemClock.uptimeMillis()
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    if(maybeResetHapticsCadenceLocked(nowNs))
                    {
                        nextHapticsDeadlineNs = 0L
                        hapticsCadenceAnchorNs = 0L
                        hapticsCadencePacketsSent = 0L
                    }
                    // The pad drops out of the combined audio route when no carrier reaches it for a long while (app
                    // left, another writer, power save), but this flag stayed "armed" forever, so audio resumed into a
                    // pad that wasn't expecting it. After a long idle gap, re-arm with the warm-up first.
                    if(combinedHapticsRouteArmed && lastSuccessfulHapticsSendNs != 0L &&
                        nowNs - lastSuccessfulHapticsSendNs > ROUTE_IDLE_REARM_NS)
                    {
                        combinedHapticsRouteArmed = false
                        restartCombinedStreamPending = USE_COMBINED_BT_HAPTICS
                    }
                    // two-frame (0x39) slots carry two haptics frames: cut two blocks per slot, else every slot with
                    // haptics went out as a one-frame 0x36 and the pad flipped 0x36 / 0x39 all through each sound
                    if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock)
                    {
                        val target = if(twoFrameModeLocked(nowNs)) 2 else 1
                        while(hapticsOutputFrameCount < target)
                        {
                            val before = hapticsOutputFrameCount
                            pullSingleClockHapticsBlockLocked(nowNs)
                            if(hapticsOutputFrameCount == before) break
                        }
                    }
                    if(nowMs - lastHapticsDiagMs >= 5000L)
                    {
                        lastHapticsDiagMs = nowMs
                        // warning level: release builds strip Log.i, and these send timings are what the TV needs
                        android.util.Log.w("DSHapticsDiag",
                            "q=" + hapticsOutputFrameCount + " peak=" + hapticsQueuePeakPackets +
                            "/" + HAPTICS_OUTPUT_DROP_THRESHOLD_PACKETS +
                            " drops=" + hapticsPacketOverwriteCount +
                            " stagingOvr=" + hapticsStagingOverwriteBytes +
                            " pauseCut=" + hapticsPauseCutBytes +
                            " rightRebuilt=" + hapticHandleSplit.rebuiltCycles + " rightBare=" + hapticHandleSplit.bareCycles +
                            (if(hapticHandleSplit.joinRight) " (joined)" else "") +
                            " lateTicks=" + packetizerLateTickCount +
                            " maxLateUs=" + (packetizerMaxTickLateNs / 1000L) +
                            " resyncSkips=" + packetizerResyncSkipCount +
                            " sendFail=" + hapticsSendFailureCount +
                            " slow12ms=" + hapticsSlowSendOver12MsCount +
                            " slow20ms=" + hapticsSlowSendOver20MsCount +
                            " maxSendUs=" + (hapticsMaxSendDurationNs / 1000L) +
                            // carriers the direct sender dropped (flow skip / full binder buffer) although it reported
                            // success: each is a lost 10.7 ms of haptics and speaker audio. Cumulative, all pads.
                            " btDropped=" + com.metallic.chiaki.dualsense.DirectSendFlow.droppedTotal.get() +
                            /*
                             * RATE ACCOUNTING. Consumer is exactly 93.75 pkt/s
                             * (one 32-frame report per 10.667 ms at 3 kHz), so
                             * these two deltas say WHO is over-producing:
                             *   srcFrames delta / 5 s  should be ~3000/s
                             *   produced  delta / 5 s  should be ~93.75/s
                             * srcFrames high  -> the source/reassembler is
                             *   over-delivering; the packetizer is innocent.
                             * srcFrames right but produced high -> the
                             *   packetizer is inventing packets.
                             */
                            " srcFrames=" + hapticsFramesReceived +
                            " produced=" + packetizerProducedPackets +
                            " srcProduced=" + sourcePacketizerProducedPackets +
                            // the console's rumble: dropped while HD haptics carried signal / played
                            " rumbleIgnored=" + rumbleIgnoredCount + " rumbleKept=" + rumbleKeptCount +
                            // what the lane carries / what we send (level, lost detail, low-frequency share)
                            hapticsMeter.summary())
                        hapticsQueuePeakPackets = hapticsOutputFrameCount
                    }
                    val fastDue = pendingFastState != null && nowMs - lastFastStateReportMs >= fastStateMinIntervalLocked()
                    val slowDue = pendingSlowState != null && nowMs - lastSlowStateReportMs >= slowStateMinIntervalLocked()
                    val hasQueuedHaptics = hapticsOutputFrameCount > 0
                    val cadenceLive = isHapticsCadenceLiveLocked(nowNs)
                    val wantsKeepalive = shouldSendKeepaliveLocked(nowNs, nextHapticsDeadlineNs)
                    val hapticsSendBlocked = nowNs < hapticsSendBackoffUntilNs
                    val routeDue = pendingRouteUpdate && nowMs - lastRouteUpdateMs >= LIGHTBAR_ROUTE_MIN_INTERVAL_MS
                    val triggerOffDue = pendingTriggerOffReport
                    // While 0x36 carriers stream, the next one (<= 10.7 ms away) carries the new state. A separate 0x35
                    // carrier with an empty audio slot dropped into the stream switched audio off for a report: a stutter.
                    val combinedStateCarrierDue = combinedHapticsRouteArmed &&
                        pendingCombinedStateFlush &&
                        !mediaCarrierLiveLocked(nowNs) &&
                        nowMs - lastAudioStateCarrierMs >= fastStateMinIntervalLocked()
                    val shouldPrioritizeCombinedHaptics = shouldPrioritizeCombinedHapticsLocked(
                        nowNs = nowNs,
                        nextHapticsDeadlineNs = nextHapticsDeadlineNs,
                    )

                    val timeUntilNextHapticsNs = when
                    {
                        nextHapticsDeadlineNs == 0L || (!wantsHapticsLocked() && !cadenceLive) -> Long.MAX_VALUE
                        else -> nextHapticsDeadlineNs - nowNs
                    }

                    val canInterleaveState = canInterleaveStateLocked(
                        timeUntilNextHapticsNs = timeUntilNextHapticsNs,
                        cadenceLive = cadenceLive,
                    )

                    // Carrier clock (option 3): while the armed 0x36 stream carries the pad's audio and/or haptics, it is
                    // a fixed 10.667 ms clock. Sleep precisely to the slot, then send exactly one carrier: a haptics block
                    // if one is staged, else speaker audio / encoded silence. Every carrier holds the full controller
                    // state, so state / LED / trigger changes simply ride the next one. The decision chain below used to
                    // let ~20% of slots go out a whole period late and get skipped (73.8 reports/s measured, not 93.75):
                    // each skipped slot is a hole in the pad's audio.
                    if(USE_COMBINED_BT_HAPTICS && combinedHapticsRouteArmed && !restartCombinedStreamPending &&
                        !hapticsSendBlocked && mediaCarrierLiveLocked(nowNs))
                    {
                        if(nextHapticsDeadlineNs != 0L && nowNs < nextHapticsDeadlineNs)
                        {
                            preciseWaitUntilNs = nextHapticsDeadlineNs
                            break
                        }
                        carrierClockSlot = true
                        carrierLastSlotNs[System.identityHashCode(this@DualSenseBtStreamFeedback)] = nowNs
                        // two frames per carrier while 2+ pads stream, unless this slot must carry a state change
                        // (the 0x39 has no controller state) or the pad gets no speaker audio (no Opus to pair).
                        // Not while the console's rumble is on either: the 0x39 carries no motor bytes or rumble flag,
                        // so the next one (~10 ms later) handed the pad back to haptics and player 2 never vibrated.
                        // The 0x36 holds the motors at the level and the pad on rumble until the console says 0.
                        val twoFrame = twoFrameModeLocked(nowNs) &&
                            pendingFastState == null && pendingSlowState == null && !pendingRouteUpdate &&
                            !pendingCombinedStateFlush && !pendingTriggerOffReport &&
                            outputState.motorLeft == 0 && outputState.motorRight == 0
                        if(hasQueuedHaptics && canSendQueuedHapticsLocked())
                        {
                            peekHapticsPacketLocked(packetBuffer)
                            sendHapticsFrameCount = if(twoFrame)
                            {
                                // a lone last frame (an effect's tail) still rides a 0x39, its second half silent,
                                // instead of flipping the pad to a one-frame 0x36 for that slot
                                if(!peekHapticsPacketLocked(secondPacketBuffer, 1)) secondPacketBuffer.fill(0)
                                2
                            }
                            else 1
                            sendHapticsPacket = true
                        }
                        else
                        {
                            sendKeepalive = true
                            keepaliveIsSpeakerClock = true
                            if(twoFrame) sendHapticsFrameCount = 2
                        }
                        // DSSpeakerClock: how many slots went out as 0x39, and how often the report type flipped
                        val slotTwoFrame = sendHapticsFrameCount == 2
                        if(speakerLastSlotTwoFrame != null && speakerLastSlotTwoFrame != slotTwoFrame) speakerClockFlips++
                        speakerLastSlotTwoFrame = slotTwoFrame
                        if(slotTwoFrame) speakerClockTwoFrameSlots++
                        break
                    }

                    if(shouldPrioritizeCombinedHaptics && (fastDue || slowDue || routeDue || combinedStateCarrierDue || triggerOffDue))
                        deferredStateTrafficCount += 1L

                    if(hasQueuedHaptics && !hapticsSendBlocked && canSendQueuedHapticsLocked() &&
                        (nextHapticsDeadlineNs == 0L || nowNs >= nextHapticsDeadlineNs || !canInterleaveState))
                    {
                        restartHapticsStreamNow = restartCombinedStreamPending
                        peekHapticsPacketLocked(packetBuffer)
                        val lateByNs = if(nextHapticsDeadlineNs > 0L) nowNs - nextHapticsDeadlineNs else 0L
                        if(lateByNs > 0L)
                            noteHapticsDeadlineMissLocked(lateByNs)
                        val canCatchUpTwoFrames = USE_COMBINED_BT_HAPTICS &&
                            ENABLE_TWO_FRAME_HAPTICS_CATCHUP &&
							!ControllerSpeakerBus.enabled &&
                            hapticsOutputFrameCount >= 2 &&
                            lateByNs >= HAPTICS_TWO_FRAME_CATCHUP_LATE_NS &&
                            pendingFastState == null &&
                            pendingSlowState == null &&
                            !pendingRouteUpdate &&
                            !pendingCombinedStateFlush &&
                            !pendingTriggerOffReport
                        // debug "full state in every carrier" (review #7): the two-frame catch-up carrier has no controller state
                        sendHapticsFrameCount = if(canCatchUpTwoFrames && !com.metallic.chiaki.cloudpadui.data.DebugFlags.fullStateCarriers && peekHapticsPacketLocked(secondPacketBuffer, 1)) 2 else 1
                        sendHapticsPacket = true
                        break
                    }

                    if(triggerOffDue && canInterleaveState)
                    {
                        sendTriggerOffReport = true
                        break
                    }

                    if(fastDue && canInterleaveState && (!USE_COMBINED_BT_HAPTICS || !shouldPrioritizeCombinedHaptics || !combinedHapticsRouteArmed))
                    {
                        stateToSend = pendingFastState
                        stateSendPreferInterrupt = true
                        break
                    }

                    if(slowDue && canInterleaveState && (!USE_COMBINED_BT_HAPTICS || !shouldPrioritizeCombinedHaptics || !combinedHapticsRouteArmed))
                    {
                        stateToSend = pendingSlowState
                        stateSendPreferInterrupt = false
                        break
                    }

                    if(routeDue && !fastDue && canInterleaveState && !shouldPrioritizeCombinedHaptics)
                    {
                        sendRouteUpdateNow = true
                        break
                    }

                    if(combinedStateCarrierDue && canInterleaveState)
                    {
                        sendCombinedStateCarrier = true
                        break
                    }

                    if(shouldPrearmCombinedRouteLocked())
                    {
                        prearmCombinedRoute = true
                        break
                    }

                    if(wantsKeepalive && !hapticsSendBlocked)
                    {
                        restartHapticsStreamNow = restartCombinedStreamPending
                        sendKeepalive = true
                        keepaliveIsSpeakerClock = speakerAudioLiveLocked()
                        break
                    }

                    var waitNs = computeWriterWaitNsLocked(
                        nowMs = nowMs,
                        nowNs = nowNs,
                        nextHapticsDeadlineNs = nextHapticsDeadlineNs,
                    )
                    if(hapticsSendBlocked)
                    {
                        val blockedWaitNs = (hapticsSendBackoffUntilNs - nowNs).coerceAtLeast(1L)
                        waitNs = minOf(waitNs, blockedWaitNs)
                    }
                    // a rumble stop held back behind its start: wake when it may go
                    val rumbleStopWaitNs = heldRumbleStopWaitNsLocked(nowNs)
                    if(rumbleStopWaitNs > 0L)
                        waitNs = minOf(waitNs, rumbleStopWaitNs)
                    if(waitNs == Long.MAX_VALUE)
                        waitForHapticsFramesAvailableLocked()
                    else if(
                        nextHapticsDeadlineNs > nowNs &&
                        waitNs == nextHapticsDeadlineNs - nowNs &&
                        (hasQueuedHaptics || wantsKeepalive || speakerAudioLiveLocked()) &&
                        !hapticsSendBlocked &&
                        waitNs <= 8_000_000L  // 8 ms: packetizer (10 ms) wakes writer at T+10ms, leaving 0.667ms to precise-spin
                    )
                    {
                        preciseWaitUntilNs = nextHapticsDeadlineNs
                        break
                    }
                    else
                        waitOnWriterLockLocked(waitNs)
                }

                if(writerStopRequested)
                    return
            }

            if(preciseWaitUntilNs != 0L)
            {
                parkWriterUntil(preciseWaitUntilNs)
                continue
            }

            val rumble = rumbleToSend
            if(rumble != null)
            {
                val (left, right) = rumble
                // the level goes into the output state as it is sent, so state reports in between keep the motors at it
                synchronized(writerLock) {
                    outputState.motorLeft = left
                    outputState.motorRight = right
                }
                val rumbleBridge = readyBridge()
                if(rumbleBridge == null)
                    logRumbleDiag("no bridge: dropped left=$left right=$right", always = true)
                if(rumbleBridge != null)
                {
                    val transport = resolveStateTransport(rumbleBridge)
                    val report = synchronized(writerLock) {
                        DualSenseBtReportBuilder.buildClassicRumbleReport(
                            state = outputState.persistentStateSnapshot(),
                            leftMotor = left,
                            rightMotor = right,
                            triggerStateReport = outputState.triggerStateReport,
                            ledReady = isVisualSteadyStateLocked(),
                            speakerRegularBtOutput = com.metallic.chiaki.cloudpadui.data.DebugFlags.keepSpeakerRoutingInState && (ControllerSpeakerBus.enabled || speakerRouteLive),
                        )
                    }
                    val sent = rumbleBridge.sendOutputReportFast(report, transport) ||
                        rumbleBridge.sendOutputReport(report, streaming = true, transportMode = transport).success
                    if(sent) synchronized(writerLock) {
                        markStateTransportReportSentLocked(report)
                        if(left != 0 || right != 0)
                            lastRumbleStartSentNs = SystemClock.elapsedRealtimeNanos()
                    }
                    logRumbleDiag(
                        (if(sent) "sent" else "SEND FAILED") + " left=$left right=$right transport=$transport " +
                            "flags=%02x/%02x/%02x".format(report[2].toInt() and 0xFF, report[3].toInt() and 0xFF, report[40].toInt() and 0xFF),
                        always = !sent,
                    )
                }
                continue
            }

            val bridge = readyBridge()
            if(bridge == null)
            {
                try
                {
                    Thread.sleep(6L)
                }
                catch(_: InterruptedException)
                {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }

            if(stateToSend != null)
            {
                val state = stateToSend!!
                val stateTransport = resolveStateTransport(bridge)
                val report = buildReportForPendingState(state)
                val skipDueToDedupe = synchronized(writerLock) { shouldSkipStateTransportReportLocked(report) }
                if(skipDueToDedupe)
                {
                    val nowMs = SystemClock.uptimeMillis()
                    synchronized(writerLock) {
                        clearMatchingPendingStatesLocked(state.semantic)
                        lastPrimeTriggerStateReport = state.snapshot.triggerStateReport?.copyOf()
                        lastSentStateSemantic = state.semantic
                        when(state.kind)
                        {
                            PendingStateSnapshot.Kind.FAST -> lastFastStateReportMs = nowMs
                            PendingStateSnapshot.Kind.SLOW -> lastSlowStateReportMs = nowMs
                        }
                    }
                    continue
                }
                val result = bridge.sendOutputReport(
                    report,
                    streaming = true,
                    preferInterrupt = stateSendPreferInterrupt,
                    transportMode = stateTransport,
                )
                if(result.success)
                {
                    synchronized(writerLock) {
                        clearMatchingPendingStatesLocked(state.semantic)
                        lastPrimeTriggerStateReport = state.snapshot.triggerStateReport?.copyOf()
                        lastSentStateSemantic = state.semantic
                        markStateTransportReportSentLocked(report)
                        when(state.kind)
                        {
                            PendingStateSnapshot.Kind.FAST -> lastFastStateReportMs = SystemClock.uptimeMillis()
                            PendingStateSnapshot.Kind.SLOW -> lastSlowStateReportMs = SystemClock.uptimeMillis()
                        }
                    }
                }
                continue
            }

            if(sendTriggerOffReport)
            {
                val stateTransport = resolveStateTransport(bridge)
                val clearState = synchronized(writerLock) { outputState.persistentStateSnapshot() }
                val report = DualSenseBtReportBuilder.buildClearTriggerReport(state = clearState)
                val sent = bridge.sendOutputReportFast(report, stateTransport) || bridge.sendOutputReport(
                    report,
                    streaming = true,
                    transportMode = stateTransport,
                ).success
                if(sent)
                {
                    synchronized(writerLock) {
                        pendingTriggerOffReport = false
                        lastSentStateSemantic = null
                        markStateTransportReportSentLocked(report)
                        lastFastStateReportMs = SystemClock.uptimeMillis()
                    }
                }
                continue
            }

            if(sendCombinedStateCarrier)
            {
                val stateTransport = resolveStateTransport(bridge)
                if(!armCombinedHapticsRouteIfNeeded(bridge, stateTransport))
                    continue
                val snapshot = synchronized(writerLock) { snapshotOutputStateLocked() }
                val report = DualSenseBtReportBuilder.buildAudioStateCarrierReport(
                    state = snapshot.persistentState,
                    ledReady = synchronized(writerLock) { isVisualSteadyStateLocked() },
                    leftTrigger = snapshot.leftTriggerControllerData,
                    rightTrigger = snapshot.rightTriggerControllerData,
                )
                val skipDueToDedupe = synchronized(writerLock) { shouldSkipStateTransportReportLocked(report) }
                if(skipDueToDedupe)
                {
                    synchronized(writerLock) {
                        markCombinedStateFlushedLocked(snapshot, SystemClock.uptimeMillis())
                    }
                    continue
                }
                val sent = bridge.sendOutputReportFast(report, stateTransport) || bridge.sendOutputReport(
                    report,
                    streaming = true,
                    transportMode = stateTransport,
                ).success
                if(sent)
                {
                    synchronized(writerLock) {
                        markStateTransportReportSentLocked(report)
                        markCombinedStateFlushedLocked(snapshot, SystemClock.uptimeMillis())
                    }
                }
                continue
            }

            if(prearmCombinedRoute)
            {
                armCombinedHapticsRouteIfNeeded(
                    bridge = bridge,
                    transportMode = resolveHapticsTransport(bridge),
                )
                continue
            }

            if(sendRouteUpdateNow)
            {
                if(sendRouteUpdate(bridge, resolveStateTransport(bridge)))
                    continue
            }

            if(sendHapticsPacket)
            {
                val completionNs = sendHapticsReport(
                    bridge = bridge,
                    packetBuffer = packetBuffer,
                    secondPacketBuffer = if(sendHapticsFrameCount == 2) secondPacketBuffer else null,
                    reportBuffer = reportBuffer,
                    combinedReportBuffer = combinedReportBuffer,
                    transportMode = resolveHapticsTransport(bridge),
                    sendSamples = true,
                    sendFrameCount = sendHapticsFrameCount,
                    restartStream = restartHapticsStreamNow,
                    keepalive = false,
                )
                if(completionNs == null)
                {
                    synchronized(writerLock) {
                        noteHapticsSendFailureLocked(SystemClock.elapsedRealtimeNanos())
                    }
                    continue
                }
                if(restartHapticsStreamNow)
                {
                    hapticsCadenceAnchorNs = 0L
                    hapticsCadencePacketsSent = 0L
                    nextHapticsDeadlineNs = 0L
                }
                var cadenceState = advanceHapticsCadenceState(
                    previousAnchorNs = hapticsCadenceAnchorNs,
                    previousPacketsSent = hapticsCadencePacketsSent,
                    completionNs = completionNs,
                    framesSent = sendHapticsFrameCount,
                    skipMissedDeadlines = false,
                )
                if(carrierClockSlot) cadenceState = carrierClockAdvance(cadenceState, completionNs)
                hapticsCadenceAnchorNs = cadenceState.anchorNs
                hapticsCadencePacketsSent = cadenceState.packetsSent
                nextHapticsDeadlineNs = cadenceState.nextDeadlineNs
                continue
            }

            if(sendKeepalive)
            {
                val completionNs = sendHapticsReport(
                    bridge = bridge,
                    packetBuffer = packetBuffer,
                    secondPacketBuffer = null,
                    reportBuffer = reportBuffer,
                    combinedReportBuffer = combinedReportBuffer,
                    transportMode = resolveHapticsTransport(bridge),
                    sendSamples = false,
                    sendFrameCount = sendHapticsFrameCount,   // 2 = two-frame speaker carrier (2+ pads)
                    restartStream = restartHapticsStreamNow,
                    keepalive = true,
                )
                if(completionNs == null)
                {
                    synchronized(writerLock) {
                        noteHapticsSendFailureLocked(SystemClock.elapsedRealtimeNanos())
                    }
                    continue
                }
                if(restartHapticsStreamNow)
                {
                    hapticsCadenceAnchorNs = 0L
                    hapticsCadencePacketsSent = 0L
                    nextHapticsDeadlineNs = 0L
                }
                // Speaker audio: every slot carries one frame of the controller's 10.667 ms audio clock, so a late
                // slot is sent late (caught up), never skipped - a skipped slot is a hole in the pad's audio.
                // After a real stall (> 3 slots behind) re-anchor instead of bursting the backlog.
                var cadenceState = advanceHapticsCadenceState(
                    previousAnchorNs = hapticsCadenceAnchorNs,
                    previousPacketsSent = hapticsCadencePacketsSent,
                    completionNs = completionNs,
                    framesSent = sendHapticsFrameCount,
                    skipMissedDeadlines = !keepaliveIsSpeakerClock,
                )
                if(keepaliveIsSpeakerClock) cadenceState = carrierClockAdvance(cadenceState, completionNs)
                hapticsCadenceAnchorNs = cadenceState.anchorNs
                hapticsCadencePacketsSent = cadenceState.packetsSent
                nextHapticsDeadlineNs = cadenceState.nextDeadlineNs
            }
        }
    }

    private fun sendHapticsReport(
        bridge: DualSenseBtHidBridge,
        packetBuffer: ByteArray,
        secondPacketBuffer: ByteArray?,
        reportBuffer: ByteArray,
        combinedReportBuffer: ByteArray,
        transportMode: DualSenseBtHidBridge.OutputTransportMode,
        sendSamples: Boolean,
        sendFrameCount: Int,
        restartStream: Boolean,
        keepalive: Boolean,
    ): Long?
    {
        val attemptStartNs = SystemClock.elapsedRealtimeNanos()
        synchronized(writerLock) {
            hapticsSendAttempts += 1L
        }
        if(USE_COMBINED_BT_HAPTICS)
        {
            if(restartStream)
            {
                synchronized(writerLock) {
                    resetHapticsBufferLocked()
                    combinedHapticsRouteArmed = false
                    pendingCombinedStateFlush = true
                    lastAudioStateCarrierMs = 0L
                    hapticsSequence = 0
                }
            }

            if(!armCombinedHapticsRouteIfNeeded(bridge, transportMode))
            {
                val failureNs = SystemClock.elapsedRealtimeNanos()
                synchronized(writerLock) {
                    recordHapticsSendResultLocked(success = false, startedNs = attemptStartNs, finishedNs = failureNs)
                }
                return null
            }
            if(!sendSamples && !keepalive)
            {
                val failureNs = SystemClock.elapsedRealtimeNanos()
                synchronized(writerLock) {
                    recordHapticsSendResultLocked(success = false, startedNs = attemptStartNs, finishedNs = failureNs)
                }
                return null
            }
        }

        val sequence = synchronized(writerLock) {
            hapticsSequence and 0xFF
        }
        val combinedSnapshot: ControllerOutputSnapshot?
        val report = if(USE_COMBINED_BT_HAPTICS)
        {
            if(sendFrameCount == 2 && (keepalive || (sendSamples && secondPacketBuffer != null)))
            {
                // two-frame carrier (2+ pads): two speaker frames + two haptics frames, no state. The writer only
                // picks it when no state flush is pending. Keepalive = no haptics queued: both frames silence (as the
                // PS5 and Sony's Remote Play client do on a gap: zeros, never a faded replay of the last tap).
                combinedSnapshot = null
                val busAudio = busAudioForMe()
                // real audio for this pad's speaker: a volume preview, or the stream's controller audio switched on for it
                val speakerAudio = synchronized(writerLock) { previewOpus.isNotEmpty() } ||
                    (busAudio && ControllerSpeakerBus.enabled)
                fun nextOpus(): ByteArray? = synchronized(writerLock) { previewOpus.removeFirstOrNull() }
                    ?: (if(busAudio) ControllerSpeakerBus.popFrame(speakerConsumer) else null)
                    // with Bluetooth headphones no audio route publishes a silence frame: encode one
                    ?: ControllerSpeakerBus.silenceFrameOrEncode()
                val opus1 = nextOpus()
                val opus2 = nextOpus()
                if(opus1 == null || opus2 == null) return null
                DualSenseBtReportBuilder.buildTwoFrameAudioHapticsReport(
                    opus1 = opus1,
                    opus2 = opus2,
                    packedHaptics1 = if(sendSamples) packetBuffer else null,
                    packedHaptics2 = if(sendSamples) secondPacketBuffer else null,
                    // silence only: not to the speaker (0x36's haptics-only reports in between don't route it either)
                    speakerRoute = speakerAudio,
                )
            }
            else
            {
				// Keep the Opus mode and codec state continuous across short source
				// gaps. A null frame changes the report to haptics-only mode; toggling
				// that mode during a live speaker stream is audible as a click/crackle.
				val busAudio = busAudioForMe()
				val opusFrame = synchronized(writerLock) { previewOpus.removeFirstOrNull() }
					?: (if(busAudio) ControllerSpeakerBus.popFrame(speakerConsumer) else null)
					?: if(busAudio && ControllerSpeakerBus.enabled) ControllerSpeakerBus.getSilenceFrame() else null
                if(USE_DIRECT_BT_HAPTICS_REPORT && sendSamples && sendFrameCount == 1)
                {
                    combinedSnapshot = null
                    DualSenseBtReportBuilder.writeDirectAudioHapticsReport(
                        report = combinedReportBuffer,
                        packedHaptics = packetBuffer,
                        opusFrame = opusFrame,
                    )
                }
                else
                {
                    val snapshot = synchronized(writerLock) { snapshotOutputStateLocked() }
                    combinedSnapshot = snapshot
                    DualSenseBtReportBuilder.writeCombinedControllerHapticsReport(
                        report = combinedReportBuffer,
                        state = snapshot.persistentState,
                        packedHaptics = if(sendSamples) packetBuffer else null,
                        opusFrame = opusFrame,
                        ledReady = synchronized(writerLock) { isVisualSteadyStateLocked() },
                        leftTrigger = snapshot.leftTriggerControllerData,
                        rightTrigger = snapshot.rightTriggerControllerData,
                    )
                }
                combinedReportBuffer
            }
        }
        else
        {
            combinedSnapshot = null
            if(sendSamples)
                DualSenseBtAudioHapticsBuilder.writeSampleReport(reportBuffer, sequence, packetBuffer, packetBuffer.size)
            else
                DualSenseBtAudioHapticsBuilder.writeSilenceReport(reportBuffer, sequence)
            reportBuffer
        }

        // Try fast path first; fall back to the general send path on miss so a
        // transient BT scheduler bubble doesn't silently drop the haptics packet.
        val fastSent = bridge.sendOutputReportFast(report, transportMode)
        var fallbackSent = false
        if(!fastSent)
        {
            fallbackSent = bridge.sendOutputReport(report, streaming = true, transportMode = transportMode).success
            synchronized(writerLock) {
                hapticsFastPathFallbackCount += 1L
                if(fallbackSent)
                    hapticsFastPathFallbackSuccessCount += 1L
            }
        }
        val sent = fastSent || fallbackSent
        if(!sent)
        {
            val failureNs = SystemClock.elapsedRealtimeNanos()
            synchronized(writerLock) {
                recordHapticsSendResultLocked(success = false, startedNs = attemptStartNs, finishedNs = failureNs)
            }
            return null
        }

        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowMs = SystemClock.uptimeMillis()
        synchronized(writerLock) {
            recordHapticsSendResultLocked(success = true, startedNs = attemptStartNs, finishedNs = nowNs)
            hapticsSequence = (hapticsSequence + sendFrameCount.coerceIn(1, 2)) and 0xFF
            lastSuccessfulHapticsSendNs = nowNs
            clearHapticsSendFailureLocked()
            recordBufferedHapticsSendLocked(nowNs)
            if(keepalive)
                hapticsKeepaliveSendCount += 1L
            if(restartStream)
                restartCombinedStreamPending = false
            combinedSnapshot?.let { snapshot ->
                markCombinedStateFlushedLocked(snapshot, nowMs)
            }
            if(sendSamples)
                repeat(sendFrameCount.coerceIn(1, 2)) {
                    advanceHapticsOutputReadLocked()
                }
            if(sendSamples && sendFrameCount >= 2)
                hapticsImmediateCatchupCount += 1L
        }
        return nowNs
    }

    private fun parkWriterUntil(deadlineNs: Long)
    {
        // Keep the spin window short on Android. Long busy-spin sections here can
        // steal time from stream decode and look like hitches/freezes.
        val SPIN_THRESHOLD_NS = 100_000L
        while(!writerStopRequested)
        {
            val remainingNs = deadlineNs - SystemClock.elapsedRealtimeNanos()
            if(remainingNs <= 0L)
                return
            if(remainingNs > 2_000_000L)
            {
                val sleepMs = (remainingNs / 1_000_000L) - 1L
                if(sleepMs > 0L)
                {
                    try
                    {
                        Thread.sleep(sleepMs)
                    }
                    catch(_: InterruptedException)
                    {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                continue
            }
            if(remainingNs > SPIN_THRESHOLD_NS)
            {
                LockSupport.parkNanos(remainingNs - SPIN_THRESHOLD_NS)
                if(Thread.interrupted())
                    return
                continue
            }
            while(SystemClock.elapsedRealtimeNanos() < deadlineNs)
            {
                if(writerStopRequested)
                    return
                spinPause()
            }
            return
        }
    }

    private fun armCombinedHapticsRouteIfNeeded(
        bridge: DualSenseBtHidBridge,
        transportMode: DualSenseBtHidBridge.OutputTransportMode,
    ): Boolean
    {
        if(!USE_COMBINED_BT_HAPTICS)
            return true

        synchronized(writerLock) {
            if(combinedHapticsRouteArmed)
                return true
        }

        val startupSnapshot = synchronized(writerLock) { snapshotOutputStateLocked() }
        val triggerStateReport = startupSnapshot.triggerStateReport?.copyOf()
        val needsStartupWarmup = synchronized(writerLock) { restartCombinedStreamPending }

        // Clean audio start (every stream start / return to a running stream): the pad's audio engine keeps its
        // buffer and frame timeline across a gap in the feed (leaving the app stops it), and the re-arm used to
        // continue onto that stale state: stutter and a second or two of backlog played out on disconnect, which
        // only a reconnect cleared. Switch the speaker route off first (a plain state report, lights kept) and let
        // the pad drop its audio state, so the arm below starts from what a fresh connection has.
        if(needsStartupWarmup)
        {
            val routeOff = bridge.sendOutputReport(
                DualSenseBtReportBuilder.buildStateReport(
                    state = startupSnapshot.persistentState,
                    triggerStateReport = triggerStateReport,
                    speakerRegularBtOutput = false,
                    ledReady = synchronized(writerLock) { isVisualSteadyStateLocked() },
                ),
                streaming = true,
                transportMode = transportMode,
            )
            Log.w("DSAudioReset", "route off before re-arm: sent=${routeOff.success}")
            parkWriterUntil(SystemClock.elapsedRealtimeNanos() + AUDIO_ROUTE_RESET_MS * 1_000_000L)
            if(writerStopRequested)
                return false
        }

        // Single-packet arm: 0xFF at payload[0] enables all field sections, 0x07 at
        // REGULAR_BT_FLAG_INDEX selects speaker routing. One packet does what prime +
        // activation + ctrlFalse/ctrlTrue previously did across multiple round-trips.
        val arm = bridge.sendOutputReport(
            DualSenseBtReportBuilder.buildCombinedArmPacket(
                state = startupSnapshot.persistentState,
                triggerStateReport = triggerStateReport,
            ),
            streaming = true,
            transportMode = transportMode,
        )
        if(!arm.success)
            return false
        // One settle wait for the hardware audio route switch — still needed.
        parkWriterUntil(SystemClock.elapsedRealtimeNanos() + COMBINED_ROUTE_LED_SETTLE_MS * 1_000_000L)
        if(writerStopRequested)
            return false

        if(needsStartupWarmup)
        {
            val initResult = bridge.sendOutputReport(
                DualSenseBtReportBuilder.buildBluetoothInitPacketKeepVisuals(),   // must not switch the lights off
                streaming = true,
                transportMode = transportMode,
            )
            if(!initResult.success)
                return false
            parkWriterUntil(SystemClock.elapsedRealtimeNanos() + 50_000_000L)
            if(writerStopRequested)
                return false

            val warmupSequence = synchronized(writerLock) { hapticsSequence and 0xFF }
            val silenceWarmup = bridge.sendOutputReport(
                DualSenseBtAudioHapticsBuilder.buildSilenceReport(warmupSequence, false, 6),
                streaming = true,
                transportMode = transportMode,
            )
            if(!silenceWarmup.success)
                return false
            synchronized(writerLock) {
                hapticsSequence = (hapticsSequence + 1) and 0xFF
            }
            parkWriterUntil(SystemClock.elapsedRealtimeNanos() + DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS)
            if(writerStopRequested)
                return false

            if(SEND_DIRECT_36_WAKE_PACKET_ON_ARM)
            {
                val wakeReport = DualSenseBtReportBuilder.buildDirectAudioHapticsReport(
                    packedHaptics = ByteArray(BT_PACKET_SAMPLE_BYTES),
                    opusFrame = null,
                )
                val wakeResult = bridge.sendOutputReport(
                    wakeReport,
                    streaming = true,
                    transportMode = transportMode,
                )
                if(!wakeResult.success)
                    return false
                parkWriterUntil(SystemClock.elapsedRealtimeNanos() + DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS)
                if(writerStopRequested)
                    return false
            }
        }

        synchronized(writerLock) {
            combinedHapticsRouteArmed = true
            pendingRouteUpdate = false
            lastSlowStateReportMs = SystemClock.uptimeMillis()
            lastRouteUpdateMs = lastSlowStateReportMs
            // Any lightbar/trigger state that arrived during the 408ms arm sequence was
            // queued into pendingFastState/pendingSlowState because combined stream did
            // not own state yet. Now that the route is armed those states are stranded:
            // fastDue is blocked (combinedHapticsRouteArmed=true) and
            // combinedStateCarrierDue needs pendingCombinedStateFlush which was never
            // set from the stuck states. Absorb them now and reset lastAudioStateCarrierMs
            // so the carrier fires immediately on the next writer loop iteration.
            if(pendingFastState != null || pendingSlowState != null)
                pendingCombinedStateFlush = true
            // Discard all haptic packets accumulated during the ~408ms arm sequence.
            // PS5 sends haptic data from t=0; by arm-complete those packets are stale.
            // Only post-arm fresh data should play. Staging is flushed below (outside lock).
            clearQueuedHapticsQueueLocked()
            pendingFastState = null
            pendingSlowState = null
            lastAudioStateCarrierMs = 0L
        }
        resetHapticsPackingState()  // flush staging PCM buffered during the arm; packetizer sees empty on next tick
        DualSenseBtSpeakerAudio.resetCounters()
        // The pad drops its lights when its audio route switches, and after arming the only state traffic is the 0x35
        // audio-state carrier, which has no visual fields: light bar + player LED stayed off until the game's first
        // haptics/audio (27-34 s in TV captures). Re-assert the current visual state once, right after arming.
        runCatching {
            val visual = synchronized(writerLock) {
                val snap = snapshotOutputStateLocked()
                DualSenseBtReportBuilder.buildStateReport(
                    state = snap.persistentState,
                    triggerStateReport = snap.triggerStateReport,
                    speakerRegularBtOutput = com.metallic.chiaki.cloudpadui.data.DebugFlags.keepSpeakerRoutingInState && (ControllerSpeakerBus.enabled || speakerRouteLive),
                    ledReady = true,
                )
            }
            bridge.sendOutputReport(visual, streaming = true, transportMode = resolveStateTransport(bridge))
        }
        return true
    }

    private fun resetHapticsBufferLocked()
    {
        lastSuccessfulHapticsSendNs = 0L
        lastHapticsPrimeNs = 0L
        primeBeforeNextHaptics = false
        resetHapticsReserveLocked()
    }

    private fun recordBufferedHapticsSendLocked(@Suppress("UNUSED_PARAMETER") nowNs: Long)
    {
        // Output ring policy is enforced during enqueue. Keep send-side logic cadence-only.
    }

    private fun resetHapticsReserveLocked()
    {
        hapticsReserveFilling = true
        hapticsReserveStartNs = 0L
    }

    private fun recordHapticsSendResultLocked(success: Boolean, startedNs: Long, finishedNs: Long)
    {
        val durationNs = (finishedNs - startedNs).coerceAtLeast(0L)
        hapticsLastSendDurationNs = durationNs
        if(durationNs > hapticsMaxSendDurationNs)
            hapticsMaxSendDurationNs = durationNs
        if(durationNs >= 8_000_000L)
            hapticsSlowSendOver8MsCount += 1L
        if(durationNs >= 12_000_000L)
            hapticsSlowSendOver12MsCount += 1L
        if(durationNs >= 20_000_000L)
            hapticsSlowSendOver20MsCount += 1L
        if(durationNs >= 50_000_000L)
            hapticsSlowSendOver50MsCount += 1L
        if(success)
        {
            val lastSuccessNs = lastSuccessfulHapticsSendNs
            if(lastSuccessNs > 0L)
            {
                val intervalNs = (finishedNs - lastSuccessNs).coerceAtLeast(0L)
                hapticsLastSendIntervalNs = intervalNs
                if(intervalNs > hapticsMaxSendIntervalNs)
                    hapticsMaxSendIntervalNs = intervalNs
                if(intervalNs >= 15_000_000L)
                {
                    hapticsSendIntervalOver15MsCount += 1L
                    hapticsLastLargeSendIntervalNs = intervalNs
                    hapticsLastLargeSendIntervalTimestampNs = finishedNs
                }
                if(intervalNs >= 20_000_000L)
                    hapticsSendIntervalOver20MsCount += 1L
                if(intervalNs >= 30_000_000L)
                    hapticsSendIntervalOver30MsCount += 1L
                if(intervalNs >= 50_000_000L)
                    hapticsSendIntervalOver50MsCount += 1L
            }
            hapticsSendSuccesses += 1L
        }
        else
        {
            hapticsSendFailures += 1L
            lastFailedHapticsSendNs = finishedNs
        }
    }

    private fun noteHapticsDeadlineMissLocked(lateByNs: Long)
    {
        hapticsLastDeadlineMissNs = lateByNs
        if(lateByNs > hapticsMaxDeadlineMissNs)
            hapticsMaxDeadlineMissNs = lateByNs
        hapticsDeadlineMissCount += 1L
    }

    /** Carrier clock bookkeeping after a slot was sent (writer thread): the cadence already advanced by one slot
     *  without skipping; re-anchor only after a real stall (> 3 slots behind) instead of bursting the backlog.
     *  Logged every 5 s as DSSpeakerClock (expect ~469 slots per 5 s while the carrier streams). */
    private fun carrierClockAdvance(state: HapticsCadenceState, completionNs: Long): HapticsCadenceState
    {
        // While the carrier streams the pad's audio, the writer is a 10.667 ms real-time clock: at THREAD_PRIORITY_AUDIO
        // it shared the TV's four small cores with the decoder / network / UI threads and was sometimes preempted
        // (late carriers, ~1 stall a minute = the remaining speaker stutter). Its work is ~0.5 ms per slot, so urgent
        // audio priority can't starve anything. (The packetizer note "urgent audio was too aggressive" was about a
        // spinning thread; the writer parks and spins at most 0.1 ms.)
        if(!writerUrgentPriority)
        {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            writerUrgentPriority = true
        }
        val periodNs = DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS
        val lateNs = completionNs - state.nextDeadlineNs
        var next = state
        if(lateNs > 0L) speakerClockLateSlots++
        if(lateNs > 3L * periodNs)
        {
            speakerClockReanchors++
            next = HapticsCadenceState(anchorNs = completionNs, packetsSent = 1L, nextDeadlineNs = completionNs + periodNs)
        }
        speakerClockSlots++
        val nowMs = SystemClock.uptimeMillis()
        if(nowMs - lastSpeakerClockLogMs >= 5000L)
        {
            if(lastSpeakerClockLogMs != 0L)
                android.util.Log.w("DSSpeakerClock", "carriers=$speakerClockSlots (expect ~469/5s, ~235 if all 0x39) " +
                    "x39=$speakerClockTwoFrameSlots flips=$speakerClockFlips late=$speakerClockLateSlots " +
                    "reanchors=$speakerClockReanchors pad=${(this as? ControllerSpeakerBus.PadAudioConsumer)?.padSlot}")
            lastSpeakerClockLogMs = nowMs
            speakerClockSlots = 0L; speakerClockLateSlots = 0L; speakerClockReanchors = 0L
            speakerClockTwoFrameSlots = 0L; speakerClockFlips = 0L
        }
        return next
    }

    private fun advanceHapticsCadenceState(
        previousAnchorNs: Long,
        previousPacketsSent: Long,
        completionNs: Long,
        framesSent: Int,
        skipMissedDeadlines: Boolean,
    ): HapticsCadenceState
    {
        val periodNs = DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS
        val sentFrames = framesSent.coerceAtLeast(1).toLong()
        if(previousAnchorNs <= 0L || previousPacketsSent <= 0L)
        {
            return HapticsCadenceState(
                anchorNs = completionNs,
                packetsSent = sentFrames,
                nextDeadlineNs = completionNs + sentFrames * periodNs,
            )
        }

        var packetsSent = previousPacketsSent + sentFrames
        var nextDeadlineNs = previousAnchorNs + packetsSent * periodNs
        if(skipMissedDeadlines)
        {
            var catchupCount = 0L
            while(nextDeadlineNs <= completionNs)
            {
                packetsSent += 1L
                nextDeadlineNs = previousAnchorNs + packetsSent * periodNs
                catchupCount += 1L
            }
            if(catchupCount > 0L)
                hapticsDeadlineCatchupCount += catchupCount
        }
        // If a real haptics send is late, keep nextDeadlineNs in the past. That makes
        // the writer drain actual queued packets instead of counting unsent source
        // haptics as delivered.
        return HapticsCadenceState(
            anchorNs = previousAnchorNs,
            packetsSent = packetsSent,
            nextDeadlineNs = nextDeadlineNs,
        )
    }

    private fun selectDeliveryPeriodNsLocked(): Long
    {
        return if(USE_COMBINED_BT_HAPTICS)
            DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS
        else
            LIVE_STREAM_HAPTICS_PERIOD_NS
    }

    private fun maybeResetHapticsCadenceLocked(nowNs: Long): Boolean
    {
        val lastSendNs = lastSuccessfulHapticsSendNs
        if(lastSendNs == 0L)
            return false

        if(nowNs - lastSendNs < hapticsDrainResetGraceNs())
            return false

        val noBufferedSamples = hapticsOutputFrameCount == 0 && nativeHapticsStagingCountVolatile == 0

        // restart live streaming only after source and buffers go idle.
        if(!noBufferedSamples)
            return false

        // send explicit trigger-off when cadence ends.
        if(hasTriggerStateLocked())
        {
            clearTriggerStateLocked()
            pendingTriggerOffReport = true
        }

        clearQueuedHapticsQueueLocked()
        lastSuccessfulHapticsSendNs = 0L
        lastHapticsPrimeNs = 0L
        primeBeforeNextHaptics = false
        pendingCombinedStateFlush = USE_COMBINED_BT_HAPTICS
        lastAudioStateCarrierMs = 0L
        restartCombinedStreamPending = false
        hapticsSendBackoffUntilNs = 0L
        hapticsSendFailureCount = 0
        hapticsCadenceResetCount += 1L
        return true
    }

    private fun appendNativeHapticsDataLocked(data: ByteArray, fromSource: Boolean = true)
    {
        synchronized(sourcePcmLock) {
            // fixed circular buffers keep the newest samples on overflow.
            val capacity = nativeHapticsStaging.size
            if(data.size >= capacity)
            {
                val sourceOffset = data.size - capacity
                System.arraycopy(data, sourceOffset, nativeHapticsStaging, 0, capacity)
                nativeHapticsStagingHead = 0
                nativeHapticsStagingCount = capacity
                nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
                noteHapticsStagingOverwriteLocked(sourceOffset)
                return
            }

            val overflowBytes = nativeHapticsStagingCount + data.size - capacity
            if(overflowBytes > 0)
                dropNativeHapticsBytesLocked(overflowBytes)

            var sourceOffset = 0
            var remaining = data.size
            while(remaining > 0)
            {
                val writeIndex = (nativeHapticsStagingHead + nativeHapticsStagingCount) % nativeHapticsStaging.size
                val writable = minOf(remaining, nativeHapticsStaging.size - writeIndex)
                System.arraycopy(data, sourceOffset, nativeHapticsStaging, writeIndex, writable)
                sourceOffset += writable
                remaining -= writable
                nativeHapticsStagingCount += writable
            }
            nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
        }
        if(fromSource)
            lastHapticsSourceNs = SystemClock.elapsedRealtimeNanos()
    }

    private fun copyNativeHapticsFromRingLocked(target: ByteArray, targetOffset: Int, length: Int)
    {
        if(length <= 0)
            return
        var sourceIndex = nativeHapticsStagingHead
        var destinationOffset = targetOffset
        var remaining = length
        while(remaining > 0)
        {
            val chunk = minOf(remaining, nativeHapticsStaging.size - sourceIndex)
            System.arraycopy(nativeHapticsStaging, sourceIndex, target, destinationOffset, chunk)
            sourceIndex = (sourceIndex + chunk) % nativeHapticsStaging.size
            destinationOffset += chunk
            remaining -= chunk
        }
    }

    private fun popNativeHapticsBlockLocked(target: ByteArray, length: Int)
    {
        copyNativeHapticsFromRingLocked(target, 0, length)
        nativeHapticsStagingHead = (nativeHapticsStagingHead + length) % nativeHapticsStaging.size
        nativeHapticsStagingCount -= length
        nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
    }

    private fun tryPopNativeHapticsBlock(target: ByteArray, length: Int): Boolean
    {
        synchronized(sourcePcmLock) {
            if(nativeHapticsStagingCount < length)
                return false
            popNativeHapticsBlockLocked(target, length)
            return true
        }
    }

    private fun dropNativeHapticsBytesLocked(length: Int)
    {
        if(length <= 0 || nativeHapticsStagingCount <= 0)
            return
        val dropBytes = minOf(length, nativeHapticsStagingCount)
        nativeHapticsStagingHead = (nativeHapticsStagingHead + dropBytes) % nativeHapticsStaging.size
        nativeHapticsStagingCount -= dropBytes
        nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
        noteHapticsStagingOverwriteLocked(dropBytes)
    }

    /** Takes [frames] out of staging: from the pauses between effects first, then the quietest sound (sourcePcmLock). */
    private fun trimHapticsLeadLocked(frames: Int)
    {
        val count = nativeHapticsStagingCount
        if(count % PCM16_FRAME_BYTES != 0)
        {
            dropNativeHapticsBytesLocked(frames * PCM16_FRAME_BYTES)
            return
        }
        copyNativeHapticsFromRingLocked(hapticsTrimScratch, 0, count)
        val all = count / PCM16_FRAME_BYTES
        val noPauses = HapticLeadTrim.cutPauses(hapticsTrimScratch, all, frames)
        val kept = HapticLeadTrim.cutQuietest(hapticsTrimScratch, noPauses, frames - (all - noPauses))
        System.arraycopy(hapticsTrimScratch, 0, nativeHapticsStaging, 0, kept * PCM16_FRAME_BYTES)
        nativeHapticsStagingHead = 0
        nativeHapticsStagingCount = kept * PCM16_FRAME_BYTES
        nativeHapticsStagingCountVolatile = nativeHapticsStagingCount
        hapticsPauseCutBytes += (all - noPauses).toLong() * PCM16_FRAME_BYTES
        noteHapticsStagingOverwriteLocked((noPauses - kept) * PCM16_FRAME_BYTES)
    }

    private fun noteHapticsStagingOverwriteLocked(bytes: Int)
    {
        if(bytes <= 0)
            return
        hapticsStagingOverwriteBytes += bytes.toLong()
        lastHapticsStagingOverwriteBytes = bytes.toLong()
        lastHapticsStagingOverwriteNs = SystemClock.elapsedRealtimeNanos()
    }

    private fun convertNativeBlockToPacket(
        source: ByteArray,
        sourceOffset: Int,
        sourceLength: Int,
        target: ByteArray,
    )
    {
        target.fill(0)

        val gain = NATIVE_STREAM_HAPTICS_GAIN * hapticIntensityGain(currentHapticIntensity) *
            com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsStrength
        val sourceFrames = (sourceLength / PCM16_FRAME_BYTES).coerceAtLeast(1)
        if(sourceFrames == BT_HAPTICS_OUTPUT_FRAMES)
        {
            convertNativeDirectBlockToPacket(
                source = source,
                sourceOffset = sourceOffset,
                target = target,
                gain = gain,
            )
            return
        }
        if(sourceFrames == 1)
        {
            val left = pcm16ToSigned8(readSignedInt16LE(source, sourceOffset), gain)
            val right = pcm16ToSigned8(readSignedInt16LE(source, sourceOffset + 2), gain)
            for(outputFrame in 0 until BT_HAPTICS_OUTPUT_FRAMES)
            {
                val outputOffset = outputFrame * 2
                target[outputOffset] = left
                target[outputOffset + 1] = right
            }
            return
        }

        resampleNativeBlockToPacket(
            source = source,
            sourceOffset = sourceOffset,
            sourceFrames = sourceFrames,
            target = target,
            gain = gain,
        )
    }

    private fun resampleNativeBlockToPacket(
        source: ByteArray,
        sourceOffset: Int,
        sourceFrames: Int,
        target: ByteArray,
        gain: Double,
    )
    {
        target.fill(0)
        val sourceToOutputRatio = sourceFrames.toDouble() / BT_HAPTICS_OUTPUT_FRAMES.toDouble()
        for(outputFrame in 0 until BT_HAPTICS_OUTPUT_FRAMES)
        {
            val center = (outputFrame + 0.5) * sourceToOutputRatio - 0.5
            val centerFrame = floor(center).toInt()
            var weightedLeft = 0.0
            var weightedRight = 0.0
            var weightSum = 0.0

            for(tap in -SINC_RESAMPLER_RADIUS..SINC_RESAMPLER_RADIUS)
            {
                val sourceFrame = (centerFrame + tap).coerceIn(0, sourceFrames - 1)
                val weight = windowedSincWeight(center - sourceFrame)
                if(weight == 0.0)
                    continue
                val sampleOffset = sourceOffset + sourceFrame * PCM16_FRAME_BYTES
                weightedLeft += readSignedInt16LE(source, sampleOffset) * weight
                weightedRight += readSignedInt16LE(source, sampleOffset + 2) * weight
                weightSum += weight
            }

            val outputOffset = outputFrame * 2
            val left = if(weightSum == 0.0) 0 else (weightedLeft / weightSum).roundToInt()
            val right = if(weightSum == 0.0) 0 else (weightedRight / weightSum).roundToInt()
            target[outputOffset] = pcm16ToSigned8Scaled(left, gain)
            target[outputOffset + 1] = pcm16ToSigned8Scaled(right, gain)
        }
    }

    private fun windowedSincWeight(distance: Double): Double
    {
        val radius = SINC_RESAMPLER_RADIUS.toDouble()
        val absoluteDistance = abs(distance)
        if(absoluteDistance >= radius)
            return 0.0
        if(absoluteDistance < 1.0e-9)
            return 1.0

        val sinc = sin(PI * distance) / (PI * distance)
        val window = 0.5 + 0.5 * cos(PI * absoluteDistance / radius)
        return sinc * window
    }

    private fun convertNativeDirectBlockToPacket(
        source: ByteArray,
        sourceOffset: Int,
        target: ByteArray,
        gain: Double,
    )
    {
        target.fill(0)
        for(outputFrame in 0 until BT_HAPTICS_OUTPUT_FRAMES)
        {
            val sampleOffset = sourceOffset + outputFrame * PCM16_FRAME_BYTES
            val outputOffset = outputFrame * 2
            target[outputOffset] = pcm16ToSigned8(readSignedInt16LE(source, sampleOffset), gain)
            target[outputOffset + 1] = pcm16ToSigned8(readSignedInt16LE(source, sampleOffset + 2), gain)
        }
    }

    private fun readSignedInt16LE(buffer: ByteArray, offset: Int): Int
    {
        val value = (buffer[offset].toInt() and 0xFF) or ((buffer[offset + 1].toInt() and 0xFF) shl 8)
        return if((value and 0x8000) != 0) value - 0x10000 else value
    }

    /*
     * Two 16 -> 8 bit mappings, picked by DebugFlags.hapticsSonyQuantizer:
     *  - Sony's, the default (PS5 13.60 libSceAudioSystem controller worker, scalar and AVX paths alike): the float
     *    sample x 127.0, truncated toward zero (vcvttss2si), saturated. With Sony's 1/32768 that is
     *    trunc(sample * 127 / 32768); everything under ~|258| becomes 0.
     *  - Rounded x / 256 (FIX 3 2026-08-31), for comparison: half the zero bin, so subtle textures keep a little more
     *    body. Both are symmetric: no negative bias on quiet tails.
     */
    private fun pcm16ToSigned8(sample: Int): Byte =
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSonyQuantizer)
            ((sample * 127) / 32768).coerceIn(-128, 127).toByte()
        else
            ((sample + 128) shr 8).coerceIn(-128, 127).toByte()

    /** Full gain stays bit-identical to [pcm16ToSigned8]; anything lower scales in 16-bit first. */
    private fun pcm16ToSigned8(sample: Int, gain: Double): Byte =
        if(gain == 1.0) pcm16ToSigned8(sample) else pcm16ToSigned8Scaled(sample, gain)

    private fun pcm16ToSigned8Scaled(sample: Int, gain: Double): Byte
    {
        // Scale in 16-bit and quantise ONCE (the old form truncated to 8-bit first, losing resolution before the gain)
        val scaled = if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSonyQuantizer)
            (sample * gain * 127.0 / 32768.0).toInt()
        else
            ((sample * gain) / 256.0).roundToInt()
        return scaled.coerceIn(-128, 127).toByte()
    }

    private fun copyPacketIntoOutputRingLocked(packet: ByteArray)
    {
        while(hapticsOutputFrameCount >= HAPTICS_OUTPUT_DROP_THRESHOLD_PACKETS && hapticsOutputFrameCount > 0)
        {
            hapticsOutputReadFrame = (hapticsOutputReadFrame + 1) % HAPTICS_QUEUE_PACKET_LIMIT
            hapticsOutputFrameCount -= 1
            hapticsPacketOverwriteCount += 1L
        }

        val writeFrame = if(hapticsOutputFrameCount < HAPTICS_QUEUE_PACKET_LIMIT)
        {
            val frame = (hapticsOutputReadFrame + hapticsOutputFrameCount) % HAPTICS_QUEUE_PACKET_LIMIT
            hapticsOutputFrameCount += 1
            if(hapticsOutputFrameCount > hapticsQueuePeakPackets)
                hapticsQueuePeakPackets = hapticsOutputFrameCount
            frame
        }
        else
        {
            val frame = hapticsOutputReadFrame
            hapticsOutputReadFrame = (hapticsOutputReadFrame + 1) % HAPTICS_QUEUE_PACKET_LIMIT
            hapticsPacketOverwriteCount += 1L
            frame
        }
        val destinationOffset = writeFrame * BT_PACKET_SAMPLE_BYTES
        System.arraycopy(packet, 0, hapticsOutputFrameRing, destinationOffset, BT_PACKET_SAMPLE_BYTES)
        hapticsMeter.addOutput(packet, BT_PACKET_SAMPLE_BYTES)
    }

    /**
     * Single-clock haptics: the writer itself cuts the next 32-frame block from staging, at its own 10.667 ms tick,
     * so at most this one packet waits in the output ring. A tail shorter than a block is flushed (zero-padded) once
     * the source has gone quiet, so an effect's last few milliseconds aren't held back until the next one starts.
     *
     * After a gap (nothing staged), haptics resume [HAPTICS_JITTER_RESERVE_NS] after the first new frame arrives: that
     * reserve lets a frame a few ms late still make its slot instead of leaving the slot empty mid-effect (Sony's
     * client builds ~50 ms before playing). A source that has gone quiet skips the wait, so tails aren't held.
     */
    private fun pullSingleClockHapticsBlockLocked(nowNs: Long)
    {
        // the source went quiet with samples still in the gap repair: they belong to this tail
        if(hapticsLaneHeldBytes > 0 && nowNs - lastHapticsSourceNs >= HAPTICS_SOURCE_QUIET_NS)
            synchronized(hapticsLaneLock) {
                // a packet may have come in while waiting for the lock
                if(nowNs - lastHapticsSourceNs >= HAPTICS_SOURCE_QUIET_NS)
                    flushHapticsLaneLocked()
            }
        val pulled = synchronized(sourcePcmLock) {
            val count = nativeHapticsStagingCount
            val sourceQuiet = nowNs - lastHapticsSourceNs >= HAPTICS_SOURCE_QUIET_NS
            if(hapticsReserveFilling && !sourceQuiet)
            {
                if(count == 0)
                    return@synchronized false
                if(hapticsReserveStartNs == 0L)
                    hapticsReserveStartNs = nowNs
                if(nowNs - hapticsReserveStartNs < HAPTICS_JITTER_RESERVE_NS)
                    return@synchronized false
            }
            hapticsReserveFilling = false
            when
            {
                count >= NATIVE_HAPTICS_BLOCK_BYTES_STREAM ->
                {
                    popNativeHapticsBlockLocked(singleClockSource, NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
                    true
                }
                count > 0 && sourceQuiet ->
                {
                    singleClockSource.fill(0)
                    val chunk1 = minOf(count, nativeHapticsStaging.size - nativeHapticsStagingHead)
                    System.arraycopy(nativeHapticsStaging, nativeHapticsStagingHead, singleClockSource, 0, chunk1)
                    if(chunk1 < count)
                        System.arraycopy(nativeHapticsStaging, 0, singleClockSource, chunk1, count - chunk1)
                    nativeHapticsStagingHead = (nativeHapticsStagingHead + count) % nativeHapticsStaging.size
                    nativeHapticsStagingCount = 0
                    nativeHapticsStagingCountVolatile = 0
                    partialFlushCount += 1L
                    true
                }
                else ->
                {
                    // ran dry: refill the reserve before the next block (a mid-effect underrun or the effect's end)
                    if(count == 0)
                        resetHapticsReserveLocked()
                    false
                }
            }
        }
        if(!pulled)
            return
        convertNativeBlockToPacket(
            source = singleClockSource,
            sourceOffset = 0,
            sourceLength = NATIVE_HAPTICS_BLOCK_BYTES_STREAM,
            target = singleClockPacket,
        )
        copyPacketIntoOutputRingLocked(singleClockPacket)
        packetizerProducedPackets += 1L
    }

    private fun signalHapticsFramesAvailableLocked(producedPackets: Int)
    {
        if(producedPackets <= 0)
            return
        hapticsFramesAvailableGeneration += producedPackets.toLong()
        // wake the writer after every encode completion.
        writerLock.notifyAll()
    }

    private fun waitForHapticsFramesAvailableLocked()
    {
        val observedGeneration = hapticsFramesAvailableGeneration
        while(
            !writerStopRequested &&
            pendingFastState == null &&
            pendingSlowState == null &&
            !pendingRouteUpdate &&
            !pendingCombinedStateFlush &&
            hapticsOutputFrameCount == 0 &&
            hapticsFramesAvailableGeneration == observedGeneration
        ) {
            try { writerLock.wait() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
        }
    }

    private fun clearQueuedHapticsQueueLocked()
    {
        hapticsOutputReadFrame = 0
        hapticsOutputFrameCount = 0
        resetHapticsReserveLocked()
    }

    private fun clearQueuedHapticsLocked(resetStaging: Boolean)
    {
        clearQueuedHapticsQueueLocked()
        if(resetStaging)
            resetHapticsPackingState()
    }

    private fun resetHapticsPackingState()
    {
        synchronized(hapticsLaneLock) {
            hapticGapRepair.reset()
            hapticHandleSplit.reset()
            hapticStaleSamples.reset()
            hapticsLaneHeldBytes = 0
            sonyHapticFilter.startNewBlock()
        }
        synchronized(sourcePcmLock) {
            nativeHapticsStagingHead = 0
            nativeHapticsStagingCount = 0
            nativeHapticsStagingCountVolatile = 0
        }
    }

    private fun dequeueHapticsPacketLocked(packet: ByteArray): Boolean
    {
        if(!peekHapticsPacketLocked(packet))
            return false
        advanceHapticsOutputReadLocked()
        return true
    }

    /** This pad streams two-frame 0x39 carriers right now (2+ pads, speaker audio on). Which pads count: "steady" = every
     *  pad in the stream, so player 1 doesn't flip 0x36 / 0x39 each time player 2's channel starts or stops a sound. */
    private fun twoFrameModeLocked(nowNs: Long): Boolean
    {
        // A Bluetooth device with a microphone connected (the user's rule: keep the Bluetooth radio working well): the main
        // pad (player 1) sends its haptics as 0x39 carriers, two haptics frames per report (half as many reports) with
        // encoded silence in the Opus slots, instead of 0x36. Without one, 0x36 as before
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.btMicTwoFrame &&
            com.metallic.chiaki.cloudpadui.data.AudioDevices.btMicConnected && playerIndexNow <= 1) return true
        if(!MULTI_PAD_TWO_FRAME_CARRIERS || !com.metallic.chiaki.cloudpadui.data.DebugFlags.twoFrameCarriers) return false
        val multiPad = if(com.metallic.chiaki.cloudpadui.data.DebugFlags.steadyTwoFrame)
            (DualSenseFeedbackFanOut.active?.engineCount ?: 1) >= 2
        else liveCarrierCount(nowNs) >= 2
        return multiPad && busAudioForMe() && ControllerSpeakerBus.enabled
    }

    private fun peekHapticsPacketLocked(packet: ByteArray, frameOffset: Int = 0): Boolean
    {
        if(frameOffset < 0 || hapticsOutputFrameCount <= frameOffset)
            return false
        val sourceFrame = (hapticsOutputReadFrame + frameOffset) % HAPTICS_QUEUE_PACKET_LIMIT
        val sourceOffset = sourceFrame * BT_PACKET_SAMPLE_BYTES
        System.arraycopy(hapticsOutputFrameRing, sourceOffset, packet, 0, packet.size)
        return true
    }

    private fun advanceHapticsOutputReadLocked()
    {
        if(hapticsOutputFrameCount == 0)
            return
        hapticsOutputReadFrame = (hapticsOutputReadFrame + 1) % HAPTICS_QUEUE_PACKET_LIMIT
        hapticsOutputFrameCount -= 1
    }

    private fun queueLightbarFastStateLocked()
    {
        if(combinedStreamOwnsStateLocked())
        {
            pendingCombinedStateFlush = true
            return
        }
        val snapshot = snapshotOutputStateLocked()
        val semantic = semanticStateSnapshot(snapshot, PendingStateSnapshot.Kind.FAST)
        if(lastSentStateSemantic?.contentEquals(semantic) == true)
            return
        if(pendingFastState?.semantic?.contentEquals(semantic) == true)
            return
        pendingFastState = PendingStateSnapshot(
            snapshot = snapshot,
            semantic = semantic,
            kind = PendingStateSnapshot.Kind.FAST,
        )
    }

    private fun queueSlowStateLocked(force: Boolean)
    {
        if(combinedStreamOwnsStateLocked())
        {
            pendingCombinedStateFlush = true
            return
        }
        val snapshot = snapshotOutputStateLocked()
        val semantic = semanticStateSnapshot(snapshot, PendingStateSnapshot.Kind.SLOW)
        if(!force)
        {
            if(lastSentStateSemantic?.contentEquals(semantic) == true)
                return
            if(pendingFastState?.semantic?.contentEquals(semantic) == true)
                return
            if(pendingSlowState?.semantic?.contentEquals(semantic) == true)
                return
        }
        pendingSlowState = PendingStateSnapshot(
            snapshot = snapshot,
            semantic = semantic,
            kind = PendingStateSnapshot.Kind.SLOW,
        )
    }

    private fun markCombinedStateFlushedLocked(snapshot: ControllerOutputSnapshot, nowMs: Long)
    {
        val hadFastState = pendingFastState != null
        val hadSlowState = pendingSlowState != null
        val hadCombinedFlush = pendingCombinedStateFlush

        lastAudioStateCarrierMs = nowMs

        if(!hadFastState && !hadSlowState && !hadCombinedFlush)
            return

        lastPrimeTriggerStateReport = snapshot.triggerStateReport?.copyOf()
        if(hadFastState || hadCombinedFlush)
            lastFastStateReportMs = nowMs
        if(hadSlowState || hadCombinedFlush)
            lastSlowStateReportMs = nowMs

        lastSentStateSemantic = when
        {
            hadFastState || hadCombinedFlush -> semanticStateSnapshot(snapshot, PendingStateSnapshot.Kind.FAST)
            hadSlowState -> semanticStateSnapshot(snapshot, PendingStateSnapshot.Kind.SLOW)
            else -> lastSentStateSemantic
        }

        pendingFastState = null
        pendingSlowState = null
        pendingCombinedStateFlush = false
    }

    private fun sendRouteUpdate(
        bridge: DualSenseBtHidBridge,
        transportMode: DualSenseBtHidBridge.OutputTransportMode,
    ): Boolean
    {
        val shouldSend = synchronized(writerLock) {
            pendingRouteUpdate && SystemClock.uptimeMillis() - lastRouteUpdateMs >= LIGHTBAR_ROUTE_MIN_INTERVAL_MS
        }
        if(!shouldSend)
            return false

        val report = DualSenseBtReportBuilder.buildSpeakerAudioRouteOnlyReportFixed()
        val skipDueToDedupe = synchronized(writerLock) { shouldSkipStateTransportReportLocked(report) }
        if(skipDueToDedupe)
        {
            synchronized(writerLock) {
                pendingRouteUpdate = false
                lastRouteUpdateMs = SystemClock.uptimeMillis()
            }
            return true
        }
        val sent = bridge.sendOutputReportFast(report, transportMode) || bridge.sendOutputReport(
            report,
            streaming = true,
            transportMode = transportMode,
        ).success
        if(!sent)
            return false

        synchronized(writerLock) {
            pendingRouteUpdate = false
            markStateTransportReportSentLocked(report)
            lastRouteUpdateMs = SystemClock.uptimeMillis()
        }
        return true
    }

    private fun shouldPrearmCombinedRouteLocked(): Boolean
    {
        if(!USE_COMBINED_BT_HAPTICS)
            return false
        if(combinedHapticsRouteArmed || !restartCombinedStreamPending)
            return false
        if(hapticsOutputFrameCount > 0 || nativeHapticsStagingCountVolatile >= NATIVE_HAPTICS_BLOCK_BYTES_STREAM)
            return false
        if(pendingFastState != null || pendingSlowState != null)
            return false
        if(pendingTriggerOffReport || pendingCombinedStateFlush || pendingRouteUpdate)
            return false
        return true
    }

    private fun clearMatchingPendingStatesLocked(semantic: ByteArray)
    {
        if(pendingFastState?.semantic?.contentEquals(semantic) == true)
            pendingFastState = null
        if(pendingSlowState?.semantic?.contentEquals(semantic) == true)
            pendingSlowState = null
    }

    private fun hasTriggerStateLocked(): Boolean =
        outputState.triggerStateReport != null ||
            outputState.leftTriggerControllerData != null ||
            outputState.rightTriggerControllerData != null

    private fun clearTriggerStateLocked()
    {
        lastTriggerEffectsEvent = null
        outputState.triggerStateReport = null
        outputState.leftTriggerControllerData = null
        outputState.rightTriggerControllerData = null
        lastPrimeTriggerStateReport = null
        lastTriggerEffectsUpdateMs = 0L
    }

    private fun ensureWriterStartedLocked()
    {
        // start the packetizer before the writer so data is ready to drain.
        ensurePacketizerStartedLocked()

        val existing = writerThread
        if(existing != null && existing.isAlive)
            return

        writerStopRequested = false
        val worker = Thread {
            try
            {
                writerLoop()
            }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            finally
            {
                synchronized(writerLock) {
                    if(Thread.currentThread() === writerThread)
                        writerThread = null
                }
            }
        }.apply {
            name = "DualSenseBtWriter"
            isDaemon = true
        }
        writerThread = worker
        worker.start()
    }

    private fun stopWriterThread()
    {
        // Stop packetizer first so it does not race to enqueue while we clear buffers
        packetizerRunning = false
        synchronized(writerLock) {
            writerStopRequested = true
            clearQueuedHapticsQueueLocked()
            resetHapticsBufferLocked()
            writerLock.notifyAll()
        }
        resetHapticsPackingState()
        val worker = writerThread
        writerThread = null
        if(worker != null)
        {
            worker.interrupt()
            if(worker !== Thread.currentThread())
            {
                runCatching { worker.join(WRITER_JOIN_TIMEOUT_MS) }
            }
        }
        val packetizer = packetizerThread
        packetizerThread = null
        if(packetizer != null)
        {
            packetizer.interrupt()
            if(packetizer !== Thread.currentThread())
            {
                runCatching { packetizer.join(WRITER_JOIN_TIMEOUT_MS) }
            }
        }
    }

    private fun slowStateMinIntervalLocked(): Long
    {
        if(hasReadyHapticsFramesLocked() || isHapticsCadenceLiveLocked(SystemClock.elapsedRealtimeNanos()))
            return SLOW_STATE_REPORT_MIN_INTERVAL_DURING_HAPTICS_MS
        return FAST_STATE_REPORT_MIN_INTERVAL_MS
    }

    private fun fastStateMinIntervalLocked(): Long
    {
        if(hasReadyHapticsFramesLocked() || isHapticsCadenceLiveLocked(SystemClock.elapsedRealtimeNanos()))
            return FAST_STATE_REPORT_MIN_INTERVAL_DURING_HAPTICS_MS
        return FAST_STATE_REPORT_MIN_INTERVAL_MS
    }

    private fun combinedStreamOwnsStateLocked(): Boolean
    {
        return USE_COMBINED_BT_HAPTICS && combinedHapticsRouteArmed
    }

    private fun isVisualSteadyStateLocked(nowMs: Long = SystemClock.uptimeMillis()): Boolean
    {
        val startedMs = visualActivationStartedMs
        return startedMs != 0L && nowMs - startedMs >= VISUAL_WARMUP_MS
    }

    private fun wantsHapticsLocked(): Boolean
    {
        return hasReadyHapticsFramesLocked() ||
            isHapticsCadenceLiveLocked(SystemClock.elapsedRealtimeNanos())
    }

    private fun shouldSendKeepaliveLocked(nowNs: Long, nextHapticsDeadlineNs: Long): Boolean
    {
        if(hasReadyHapticsFramesLocked())
            return false

		// Controller-speaker audio (stream PADSPK / jack mix, or a preview) always rides this writer's 0x36 carrier at
		// the controller's 10.667 ms clock, haptics or not, including encoded-silence frames between sparse sounds.
		// The first keepalive arms the combined route. Every carrier also holds the full controller state, so a
		// trigger / LED change no longer needs a separate report cutting into a 0x39 speaker stream (audible stutter).
		if(speakerAudioLiveLocked())
		{
			if(nextHapticsDeadlineNs == 0L)
				return true
			return nowNs >= nextHapticsDeadlineNs
		}

        /*
         * FIX 8 REVERTED 2026-08-31 -- it corrupted the pad's visual state.
         *
         * Gating keepalives on combinedHapticsRouteArmed made silence frames
         * stream continuously while idle. But writePackedReport() does
         * report.fill(0) and then writes ONLY the audio header, samples and
         * CRC -- it never repopulates the lightbar or player-LED bytes. So
         * every keepalive shipped a zeroed visual tail, and at keepalive rate
         * that meant a flickering lightbar and a garbage player-LED mask.
         *
         * This is exactly bug #4 from the Cuphead DualSense project: "player-
         * count LED byte zeroed every continuous audio frame". The fix there
         * was to assert the LED/brightness/ready bytes on EVERY packet and gate
         * only the RGB behind an explicit apply flag.
         *
         * So fix 8 is not wrong in principle -- the cold-route problem it
         * targets is real -- but it cannot land until the keepalive path
         * preserves the visual tail. Do that first, then re-enable.
         *
         * 2026-10-18: re-enabled for the stream start only. Single-pad keepalives are now combined carriers built by
         * writeCombinedControllerHapticsReport, which writes the full controller state (lightbar, player LEDs,
         * triggers) into every packet, as VDS does; the zeroing 0x32 path is no longer used for them. Without this
         * the route was only armed by the game's first haptics, so controller audio and trigger effects waited for
         * it. After the first send the existing grace rule below keeps the cadence, exactly as after real haptics.
         */
        if(lastSuccessfulHapticsSendNs == 0L)
            return USE_COMBINED_BT_HAPTICS && visualActivationStartedMs != 0L &&
                SystemClock.uptimeMillis() - visualActivationStartedMs <= STARTUP_ARM_WINDOW_MS
        val withinGrace = isHapticsCadenceLiveLocked(nowNs)
        val producerActive = hapticsOutputFrameCount > 0 || nativeHapticsStagingCountVolatile >= NATIVE_HAPTICS_BLOCK_BYTES_STREAM
        if(!producerActive && !withinGrace)
            return false
        if(nextHapticsDeadlineNs == 0L)
            return true
        return nowNs >= nextHapticsDeadlineNs
    }

    private fun canSendQueuedHapticsLocked(): Boolean
    {
        return hapticsOutputFrameCount > 0
    }

    private fun canInterleaveStateLocked(timeUntilNextHapticsNs: Long, cadenceLive: Boolean): Boolean
    {
        if(!wantsHapticsLocked() && !cadenceLive)
            return true
        if(timeUntilNextHapticsNs <= HAPTICS_STATE_GUARD_NS)
            return false
        if(hapticsOutputFrameCount <= 0)
            return true   // ring empty - no queued haptics at risk; 1.5 ms deadline guard above already protects the window
        return true
    }

    private fun computeWriterWaitNsLocked(nowMs: Long, nowNs: Long, nextHapticsDeadlineNs: Long): Long
    {
        var waitNs = Long.MAX_VALUE

        pendingFastState?.let {
            val dueAtMs = lastFastStateReportMs + fastStateMinIntervalLocked()
            waitNs = minOf(waitNs, millisToWaitNs(dueAtMs - nowMs))
        }

        pendingSlowState?.let {
            val dueAtMs = lastSlowStateReportMs + slowStateMinIntervalLocked()
            waitNs = minOf(waitNs, millisToWaitNs(dueAtMs - nowMs))
        }

        if(pendingRouteUpdate)
        {
            val dueAtMs = lastRouteUpdateMs + LIGHTBAR_ROUTE_MIN_INTERVAL_MS
            waitNs = minOf(waitNs, millisToWaitNs(dueAtMs - nowMs))
        }

        if(pendingCombinedStateFlush)
        {
            val dueAtMs = lastAudioStateCarrierMs + fastStateMinIntervalLocked()
            waitNs = minOf(waitNs, millisToWaitNs(dueAtMs - nowMs))
        }

        if(pendingTriggerOffReport)
            waitNs = minOf(waitNs, 1L)

        // single clock: wake in time to flush an effect's sub-packet tail once the source goes quiet
        if(com.metallic.chiaki.cloudpadui.data.DebugFlags.hapticsSingleClock &&
            hapticsOutputFrameCount == 0 && (nativeHapticsStagingCountVolatile > 0 || hapticsLaneHeldBytes > 0))
        {
            val flushAtNs = lastHapticsSourceNs + HAPTICS_SOURCE_QUIET_NS
            waitNs = minOf(waitNs, (flushAtNs - nowNs).coerceAtLeast(1L))
        }

        if(
            (hapticsOutputFrameCount > 0 || isHapticsCadenceLiveLocked(nowNs) || shouldSendKeepaliveLocked(nowNs, nextHapticsDeadlineNs) ||
                // Speaker audio clock: shouldSendKeepaliveLocked() is only true once the deadline has PASSED, so with
                // speaker audio and no haptics the writer had no timer for its next 10.667 ms slot at all and only
                // sent when something else woke it (the speaker thread's 8 ms poke, Bluetooth callbacks): ~26% of
                // slots went out ~21 ms late and were skipped - the stutter. Wake for the slot itself.
                speakerAudioLiveLocked()) &&
            nextHapticsDeadlineNs > nowNs
        )
        {
            waitNs = minOf(waitNs, nextHapticsDeadlineNs - nowNs)
        }

        return waitNs
    }

    private fun millisToWaitNs(deltaMs: Long): Long
    {
        if(deltaMs <= 0L)
            return 1L
        return deltaMs * 1_000_000L
    }

    private fun waitOnWriterLockLocked(waitNs: Long)
    {
        val clampedWaitNs = waitNs.coerceAtLeast(1L)
        val waitMs = clampedWaitNs / 1_000_000L
        val waitSubNs = (clampedWaitNs % 1_000_000L).toInt()
        try { writerLock.wait(waitMs, waitSubNs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun readyBridge(): DualSenseBtHidBridge?
    {
        if(!isSupported() || !hasBluetoothPermission())
            return null
        return bridge ?: DualSenseBtHidBridge(appContext).also {
            // one engine per controller: pinned, no mirroring. Single engine: mirror the one stream to every pad.
            it.mirrorOutputToAllDualSenses = pinnedAddress == null
            pinnedAddress?.let(it::pin)
            bridge = it
            it.start()
        }
    }

    private fun getBridge(): DualSenseBtHidBridge
    {
        return bridge ?: DualSenseBtHidBridge(appContext).also {
            it.mirrorOutputToAllDualSenses = pinnedAddress == null
            pinnedAddress?.let(it::pin)
            bridge = it
        }
    }

    private fun hasReadyHapticsFramesLocked(): Boolean
    {
        // wake the writer on encoded frames, not raw staging depth.
        return hapticsOutputFrameCount > 0
    }

    private fun hapticsKeepaliveGraceNs(): Long =
        DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS * HAPTICS_KEEPALIVE_GRACE_PERIODS

    private fun hapticsDrainResetGraceNs(): Long =
        DualSenseBtAudioHapticsBuilder.REPORT_PERIOD_NANOS * HAPTICS_DRAIN_RESET_GRACE_PERIODS

    private fun isHapticsCadenceLiveLocked(nowNs: Long): Boolean
    {
        val lastSendNs = lastSuccessfulHapticsSendNs
        if(lastSendNs == 0L)
            return false
        return nowNs - lastSendNs <= hapticsKeepaliveGraceNs()
    }

    private fun noteHapticsSendFailureLocked(nowNs: Long)
    {
        hapticsSendFailureCount = (hapticsSendFailureCount + 1).coerceAtMost(8)
        val multiplier = when(hapticsSendFailureCount)
        {
            1 -> 1L
            2 -> 2L
            3 -> 4L
            4 -> 8L
            else -> 12L
        }
        val backoffNs = (HAPTICS_SEND_FAILURE_BASE_BACKOFF_NS * multiplier)
            .coerceAtMost(HAPTICS_SEND_FAILURE_MAX_BACKOFF_NS)
        hapticsSendBackoffUntilNs = nowNs + backoffNs
    }

    private fun clearHapticsSendFailureLocked()
    {
        hapticsSendFailureCount = 0
        hapticsSendBackoffUntilNs = 0L
    }

    private fun shouldPrioritizeCombinedHapticsLocked(nowNs: Long, nextHapticsDeadlineNs: Long): Boolean
    {
        if(!USE_COMBINED_BT_HAPTICS)
            return false
        if(hasReadyHapticsFramesLocked())
            return true
        if(pendingCombinedStateFlush || pendingTriggerOffReport)
            return true
        if(combinedHapticsRouteArmed && shouldSendKeepaliveLocked(nowNs, nextHapticsDeadlineNs))
            return true
        return false
    }

    private fun shouldSkipStateTransportReportLocked(report: ByteArray): Boolean
    {
        if(hasReadyHapticsFramesLocked())
            return false
        val previous = lastStateTransportReport ?: return false
        return previous.size == report.size && previous.contentEquals(report)
    }

    private fun markStateTransportReportSentLocked(report: ByteArray)
    {
        val existing = lastStateTransportReport
        if(existing != null && existing.size == report.size)
        {
            System.arraycopy(report, 0, existing, 0, report.size)
            return
        }
        lastStateTransportReport = report.copyOf()
    }

    private fun resolveStateTransport(bridge: DualSenseBtHidBridge): DualSenseBtHidBridge.OutputTransportMode
    {
        // prefer the bt interrupt/send-data lane for live control traffic.
        return firstAvailableTransport(
            bridge,
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_HEX,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_HEX,
        )
    }

    private fun resolveHapticsTransport(bridge: DualSenseBtHidBridge): DualSenseBtHidBridge.OutputTransportMode
    {
        return firstAvailableTransport(
            bridge,
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SEND_DATA_HEX,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_RAW,
            DualSenseBtHidBridge.OutputTransportMode.SET_REPORT_HEX,
        )
    }

    private fun firstAvailableTransport(
        bridge: DualSenseBtHidBridge,
        vararg preferredModes: DualSenseBtHidBridge.OutputTransportMode,
    ): DualSenseBtHidBridge.OutputTransportMode
    {
        preferredModes.firstOrNull { bridge.hasTransportMode(it) }?.let { return it }
        return DualSenseBtHidBridge.OutputTransportMode.AUTO
    }

    private fun semanticStateSnapshot(snapshot: ControllerOutputSnapshot, kind: PendingStateSnapshot.Kind): ByteArray
    {
        val semantic = ByteArray(1 + 7 + 1 + 22 + 11 + 11)
        semantic[0] = kind.ordinal.toByte()
        semantic[1] = snapshot.persistentState.playerLedBrightness.toByte()
        semantic[2] = snapshot.persistentState.playerLedMask.toByte()
        semantic[3] = snapshot.persistentState.triggerSoftnessLevel.toByte()
        semantic[4] = snapshot.persistentState.softRumbleReduce.toByte()
        semantic[5] = snapshot.persistentState.lightbarRed.toByte()
        semantic[6] = snapshot.persistentState.lightbarGreen.toByte()
        semantic[7] = snapshot.persistentState.lightbarBlue.toByte()
        semantic[8] = if(snapshot.speakerRegularBtOutput) 1 else 0
        snapshot.triggerStateReport?.let { report ->
            if(report.size >= 34)
                System.arraycopy(report, 12, semantic, 9, 22)
        }
        snapshot.leftTriggerControllerData?.let { trigger ->
            System.arraycopy(trigger, 0, semantic, 31, minOf(trigger.size, 11))
        }
        snapshot.rightTriggerControllerData?.let { trigger ->
            System.arraycopy(trigger, 0, semantic, 42, minOf(trigger.size, 11))
        }
        return semantic
    }

    private fun buildReportForPendingState(state: PendingStateSnapshot): ByteArray
    {
        return DualSenseBtReportBuilder.buildStateReport(
            state = state.snapshot.persistentState,
            triggerStateReport = state.snapshot.triggerStateReport,
            // debug switch (review fix #6): keep the speaker route armed while controller audio is active
            speakerRegularBtOutput = com.metallic.chiaki.cloudpadui.data.DebugFlags.keepSpeakerRoutingInState && (ControllerSpeakerBus.enabled || speakerRouteLive),
            ledReady = isVisualSteadyStateLocked(),
        )
    }

    private fun syncPersistentOutputStateLocked()
    {
        outputState.playerLedBrightness = PLAYER_LED_BRIGHTNESS
        outputState.triggerSoftnessLevel = triggerIntensityNibble(currentTriggerIntensity)
        outputState.softRumbleReduce = hapticIntensityNibble(currentHapticIntensity)
        // Push brightness into the report builder so the first slow state packet
        // goes out with brightness 0x01, not the default 0x00 that turns the player
        // LED off the moment connect is pressed (before setPlayerIndex arrives).
        DualSenseBtReportBuilder.setPersistentPlayerLeds(
            mask = outputState.playerLedMask,
            brightness = PLAYER_LED_BRIGHTNESS,
        )
    }

    private fun snapshotOutputStateLocked(): ControllerOutputSnapshot =
        // Keep speaker route armed when live system audio service is active,
        // so btFeedback's 0x31 state reports don't override the service's speaker arm
        outputState.snapshot(speakerRegularBtOutput = combinedHapticsRouteArmed || ControllerSystemAudioService.isRunning)

    private fun triggerStateEquals(first: ByteArray?, second: ByteArray?): Boolean
    {
        if(first == null || second == null)
            return first == null && second == null
        if(first.size < 34 || second.size < 34)
            return first.contentEquals(second)
        return first.copyOfRange(12, 34).contentEquals(second.copyOfRange(12, 34))
    }

    private fun triggerDataEquals(first: ByteArray?, second: ByteArray?): Boolean
    {
        if(first == null || second == null)
            return first == null && second == null
        return first.contentEquals(second)
    }

    private fun packControllerDataTrigger(type: Int, data: ByteArray): ByteArray
    {
        val packed = ByteArray(11)
        packed[0] = type.toByte()
        val copyLength = minOf(10, data.size)
        if(copyLength > 0)
            System.arraycopy(data, 0, packed, 1, copyLength)
        return packed
    }

    private fun hasBluetoothPermission(): Boolean
    {
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
            return true
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
}

/** Thread.onSpinWait exists from Android 13: called directly it crashed the writer thread on Android 11 and 12. */
private fun spinPause()
{
    if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Thread.onSpinWait()
}
