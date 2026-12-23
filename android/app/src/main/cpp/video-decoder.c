// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "video-decoder.h"

#include <jni.h>

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <android/native_window_jni.h>
#include <android/native_window.h>
#include <android/api-level.h>

#include <string.h>
#include <strings.h>
#include <stdlib.h>
#include <sys/resource.h>

#include <time.h>
#include <inttypes.h>
#include <limits.h>
#include <dlfcn.h>
#include <pthread.h>

#include <android/choreographer.h>
#include <android/looper.h>

#ifndef AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME
#define AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME 8
#endif

static int64_t now_us()
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ((int64_t)ts.tv_sec * 1000000) + (ts.tv_nsec / 1000);
}

/* minSdk is 24, so anything newer is resolved at runtime: an `#if __ANDROID_API__ >= 30` block
 * is compiled out entirely in this build (that is why the frame-rate hint never ran). */
typedef media_status_t (*GetNameFn)(AMediaCodec *, char **);
typedef void (*ReleaseNameFn)(AMediaCodec *, char *);
typedef int32_t (*SetFrameRateFn)(ANativeWindow *, float, int8_t);
typedef int32_t (*SetFrameRateStrategyFn)(ANativeWindow *, float, int8_t, int8_t);
typedef void (*FrameCallback64)(int64_t frame_time_ns, void *data);
typedef void (*PostFrameCallback64Fn)(AChoreographer *, FrameCallback64, void *);
/* Android 13 frame timelines (AChoreographer_postVsyncCallback); the callback data is opaque here */
typedef void (*VsyncCallbackFn)(const void *callback_data, void *user);
typedef int (*PostVsyncCallbackFn)(AChoreographer *, VsyncCallbackFn, void *);
typedef int64_t (*CbFrameTimeFn)(const void *);
typedef size_t (*CbPreferredIndexFn)(const void *);
typedef int64_t (*CbExpectedPresentFn)(const void *, size_t);

static struct
{
	GetNameFn get_name;
	ReleaseNameFn release_name;
	SetFrameRateFn set_frame_rate;
	SetFrameRateStrategyFn set_frame_rate_strategy;
	PostFrameCallback64Fn post_frame_callback64;
	PostVsyncCallbackFn post_vsync_callback;
	CbFrameTimeFn cb_frame_time;
	CbPreferredIndexFn cb_preferred_index;
	CbExpectedPresentFn cb_expected_present;
} ndk;
static pthread_once_t ndk_once = PTHREAD_ONCE_INIT;

static void ndk_resolve()
{
	void *media = dlopen("libmediandk.so", RTLD_NOW);
	void *android = dlopen("libandroid.so", RTLD_NOW);
	if(media)
	{
		ndk.get_name = (GetNameFn)dlsym(media, "AMediaCodec_getName");
		ndk.release_name = (ReleaseNameFn)dlsym(media, "AMediaCodec_releaseName");
	}
	if(android)
	{
		ndk.set_frame_rate = (SetFrameRateFn)dlsym(android, "ANativeWindow_setFrameRate");
		ndk.set_frame_rate_strategy = (SetFrameRateStrategyFn)dlsym(android, "ANativeWindow_setFrameRateWithChangeStrategy");
		ndk.post_frame_callback64 = (PostFrameCallback64Fn)dlsym(android, "AChoreographer_postFrameCallback64");
		ndk.post_vsync_callback = (PostVsyncCallbackFn)dlsym(android, "AChoreographer_postVsyncCallback");
		ndk.cb_frame_time = (CbFrameTimeFn)dlsym(android, "AChoreographerFrameCallbackData_getFrameTimeNanos");
		ndk.cb_preferred_index = (CbPreferredIndexFn)dlsym(android, "AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex");
		ndk.cb_expected_present = (CbExpectedPresentFn)dlsym(android, "AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos");
		if(!ndk.cb_frame_time || !ndk.cb_preferred_index || !ndk.cb_expected_present)
			ndk.post_vsync_callback = NULL;
	}
}

/* Tell the display what we play so it can pick a matching mode. Only when adaptive pacing is on
 * (never on TV) and only as a seamless switch: on the Mi TV (Amlogic) a display-mode change
 * triggered by this request renegotiated the output ~10 s in and the H.264 decoder then rejected
 * every frame ("frame number gap"), per Codex's 2026-10-14 trace. */
static void apply_window_frame_rate(AndroidChiakiVideoDecoder *decoder, ANativeWindow *window)
{
	pthread_once(&ndk_once, ndk_resolve);
	if(!window || decoder->target_fps <= 0 || !decoder->adaptive_frame_pacing_enabled)
		return;
	// ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_FIXED_SOURCE = 1, CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS = 0
	int32_t r = -1;
	if(ndk.set_frame_rate_strategy)
		r = ndk.set_frame_rate_strategy(window, (float)decoder->target_fps, 1, 0);
	else if(ndk.set_frame_rate)
		r = ndk.set_frame_rate(window, (float)decoder->target_fps, 1);
	else
		return;
	CHIAKI_LOGI(decoder->log, "Display frame rate hint %d fps -> %d", decoder->target_fps, (int)r);
}

static bool codec_name_has_prefix(const char *name, const char *prefix)
{
	return name && strncasecmp(name, prefix, strlen(prefix)) == 0;
}

/* ---- Vsync pacing -------------------------------------------------------------------------
 * Port of Moonlight's default "balanced" frame pacing (MediaCodecDecoderRenderer.doFrame).
 * Rendering every buffer the instant it decodes lets two frames land in one vsync: one is
 * shown late or dropped by SurfaceFlinger and the queue (and latency) creeps. Instead the
 * output thread parks at most two buffers and a Choreographer callback releases one per
 * vsync, stamped with that vsync's time. Rendering only once at least 80% of a stream frame
 * has passed keeps 60 fps steady on 90/120 Hz panels. */

static void pacer_frame_callback(int64_t frame_time_ns, void *user);
static void pacer_on_vsync(AndroidChiakiVideoDecoder *decoder, int64_t frame_time_ns, int64_t present_ns);

/* Debug switches and the low latency mode (see video-decoder.h), set before a session starts */
static volatile int g_decoder_options = 0;

/* Frame-timeline variant (Android 13+): besides the vsync time, Android says when a buffer queued now will actually
 * be on screen. Releasing each frame tagged with that expected-presentation time makes SurfaceFlinger show it on
 * exactly that refresh instead of "as soon as possible": a hand-over that lands just after the latch point no longer
 * slips a refresh and collides with the next frame (TV: ~1 in 5 frames held for 2 refreshes at high bitrate).
 * A little before that time, never at it: SurfaceFlinger takes a frame only once its time is BEFORE the refresh being
 * drawn (transactionReadyTimelineCheck: desired >= expected = not ready). Tagged with the exact time every frame was a
 * tie, decided by a few us between its vsync estimate and ours: one waited a refresh and landed together with the next,
 * which was the only one seen - judder with "shown=60 dropped=0". 4 ms is well past that error and under one refresh
 * even at 144 Hz, so it can't come a refresh early either. */
#define PACER_PRESENT_LEAD_NS 4000000LL
static void pacer_vsync_callback(const void *data, void *user)
{
	int64_t frame_time = ndk.cb_frame_time(data);
	size_t idx = ndk.cb_preferred_index(data);
	int64_t present = ndk.cb_expected_present(data, idx);
	/* lowest latency: no target time, so the next refresh takes it. The preferred timeline can be a refresh later */
	bool lowest = (g_decoder_options & ANDROID_VIDEO_DECODER_LOWEST_LATENCY) != 0;
	pacer_on_vsync(user, frame_time, present > 0 && !lowest ? present - PACER_PRESENT_LEAD_NS : frame_time);
}

// API 24-28 variant: its `long` time overflows on 32-bit, so use the monotonic clock instead
static void pacer_frame_callback_long(long frame_time_ns, void *user)
{
	(void)frame_time_ns;
	pacer_frame_callback(now_us() * 1000LL, user);
}

static void pacer_post(AndroidChiakiVideoDecoder *decoder)
{
	AChoreographer *choreographer = AChoreographer_getInstance();
	if(!choreographer)
		return;
	if(ndk.post_vsync_callback)
		ndk.post_vsync_callback(choreographer, pacer_vsync_callback, decoder);
	else if(ndk.post_frame_callback64)
		ndk.post_frame_callback64(choreographer, pacer_frame_callback, decoder);
	else
		AChoreographer_postFrameCallback(choreographer, pacer_frame_callback_long, decoder);
}

static void pacer_frame_callback(int64_t frame_time_ns, void *user)
{
	pacer_on_vsync(user, frame_time_ns, frame_time_ns);
}

static void pacer_on_vsync(AndroidChiakiVideoDecoder *decoder, int64_t frame_time_ns, int64_t present_ns)
{
	if(decoder->pacer_stop)
		return;
	/* Lowest latency: Wi-Fi hands over frames in pairs, and holding only one dropped ~5 a second (Tab S9, 2026-12-23).
	 * Room for two instead, never as a standing queue. A screen at twice the stream's rate or more shows the second one
	 * refresh (8 ms) later, so nothing builds up. At the stream's own rate the second shows one refresh later too; if one
	 * is still left over 15 refreshes in a row the oldest goes, which brings the delay back down. */
	bool lowest = (g_decoder_options & ANDROID_VIDEO_DECODER_LOWEST_LATENCY) != 0;
	int64_t refresh_ns = frame_time_ns - decoder->pacer_last_vsync_ns;
	decoder->pacer_last_vsync_ns = frame_time_ns;
	// pacer_min_interval_ns is 80% of a stream frame: under 60% of a stream frame = under 75% of it
	bool fast_screen = lowest && refresh_ns > 0 && refresh_ns < decoder->pacer_min_interval_ns * 3 / 4;
	if(fast_screen || frame_time_ns - decoder->pacer_last_render_ns >= decoder->pacer_min_interval_ns)
	{
		ssize_t index = -1;
		ssize_t stale = -1;
		chiaki_mutex_lock(&decoder->pacer_mutex);
		/* A vsync with no frame while video flows = the old frame stays up for another refresh (judder; measured
		 * ~3 per second on the TV's Wi-Fi from frames arriving a few ms late). From then on there is a frame in reserve by
		 * itself: the late one and the next arrive in the same vsync, one is shown, one waits. For 30 s room for three
		 * keeps an early pair from pushing it out. A late frame is covered by showing the reserve, never by holding it
		 * back: that repeated the old picture on every late frame, uncounted (the TV showed 56-59 of 60, starved=0),
		 * and the queue it built up then dropped one. */
		bool flowing = decoder->pacer_last_render_ns != 0 && frame_time_ns - decoder->pacer_last_render_ns < 100000000LL;
		if(decoder->pacer_pending_count == 0 && flowing && !lowest)
		{
			// counted in shallow mode too (it showed starved=0 while ~9 late frames a minute held a refresh)
			decoder->pacer_starved++;
			if(!decoder->pacer_shallow)
			{
				decoder->pacer_cushion = 1;
				decoder->pacer_cushion_until_ns = frame_time_ns + 30000000000LL;
				if(decoder->pacer_limit < 3)
					decoder->pacer_limit = 3;
			}
		}
		else if(decoder->pacer_cushion && frame_time_ns > decoder->pacer_cushion_until_ns)
			decoder->pacer_cushion = 0;
		if(lowest && decoder->pacer_leftover >= 15 && decoder->pacer_pending_count > 1)
		{
			stale = decoder->pacer_pending[0];
			for(int i = 1; i < decoder->pacer_pending_count; i++)
				decoder->pacer_pending[i - 1] = decoder->pacer_pending[i];
			decoder->pacer_pending_count--;
		}
		if(decoder->pacer_pending_count > 0)
		{
			index = decoder->pacer_pending[0];
			for(int i = 1; i < decoder->pacer_pending_count; i++)
				decoder->pacer_pending[i - 1] = decoder->pacer_pending[i];
			decoder->pacer_pending_count--;
		}
		decoder->pacer_leftover = decoder->pacer_pending_count > 0 ? decoder->pacer_leftover + 1 : 0;
		chiaki_mutex_unlock(&decoder->pacer_mutex);
		if(stale >= 0)
		{
			AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)stale, false);
			decoder->pacer_dropped++;
		}
		if(index >= 0)
		{
			AMediaCodec_releaseOutputBufferAtTime(decoder->codec, (size_t)index, present_ns);
			decoder->pacer_last_render_ns = frame_time_ns;
			decoder->pacer_rendered++;
		}
	}
	if(decoder->pacer_bucket_ns == 0)
		decoder->pacer_bucket_ns = frame_time_ns;
	else if(frame_time_ns - decoder->pacer_bucket_ns >= 1000000000LL)
	{
		uint32_t dropped = decoder->pacer_dropped;
		decoder->pacer_dropped = 0;
		/* Adaptive depth: 2 frames is Moonlight's minimum-latency queue, but on Wi-Fi a burst of 3 frames drops
		 * one (a visible hitch). After a second with 2+ drops hold one extra frame (<= 16 ms more latency);
		 * go back to 2 after 10 clean seconds. */
		chiaki_mutex_lock(&decoder->pacer_mutex);
		if(dropped >= 2 && !decoder->pacer_shallow)
		{
			decoder->pacer_limit = 3;
			decoder->pacer_clean_seconds = 0;
		}
		else if(dropped == 0 && decoder->pacer_limit > 2 && !decoder->pacer_cushion && ++decoder->pacer_clean_seconds >= 10)
			decoder->pacer_limit = 2;
		/* lowest latency: room for a pair, never deepened */
		if(lowest)
			decoder->pacer_limit = 2;
		int limit = decoder->pacer_limit;
		int cushion = decoder->pacer_cushion;
		uint32_t starved = decoder->pacer_starved;
		decoder->pacer_starved = 0;
		chiaki_mutex_unlock(&decoder->pacer_mutex);
		CHIAKI_LOGI(decoder->log, "VIDEO_PACING shown=%u dropped=%u starved=%u depth=%d cushion=%d",
			decoder->pacer_rendered, dropped, starved, limit, cushion);
		decoder->pacer_rendered = 0;
		decoder->pacer_bucket_ns = frame_time_ns;
	}
	pacer_post(decoder);
}

static void *pacer_thread_func(void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;
	setpriority(PRIO_PROCESS, 0, -8);
	// AChoreographer needs a looper on the calling thread
	ALooper_prepare(0);
	pacer_post(decoder);
	// the vsync callbacks wake pollOnce every frame; the timeout only bounds shutdown
	while(!decoder->pacer_stop)
		ALooper_pollOnce(50, NULL, NULL, NULL);
	return NULL;
}

/* Output thread: hand a decoded buffer to the pacer. Returns false when the pacer is not
 * running, in which case the caller renders it itself. */
static bool pacer_submit(AndroidChiakiVideoDecoder *decoder, ssize_t index)
{
	ssize_t dropped = -1;
	chiaki_mutex_lock(&decoder->pacer_mutex);
	if(!decoder->pacer_running)
	{
		chiaki_mutex_unlock(&decoder->pacer_mutex);
		return false;
	}
	if(decoder->pacer_pending_count >= decoder->pacer_limit)
	{
		dropped = decoder->pacer_pending[0];
		for(int i = 1; i < decoder->pacer_pending_count; i++)
			decoder->pacer_pending[i - 1] = decoder->pacer_pending[i];
		decoder->pacer_pending_count--;
	}
	decoder->pacer_pending[decoder->pacer_pending_count++] = index;
	chiaki_mutex_unlock(&decoder->pacer_mutex);
	if(dropped >= 0)
	{
		AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)dropped, false);
		decoder->pacer_dropped++;
	}
	return true;
}

static void pacer_start(AndroidChiakiVideoDecoder *decoder)
{
	pthread_once(&ndk_once, ndk_resolve);
	decoder->pacer_stop = false;
	decoder->pacer_pending_count = 0;
	decoder->pacer_limit = 2;
	decoder->pacer_last_vsync_ns = 0;
	decoder->pacer_leftover = 0;
	decoder->pacer_clean_seconds = 0;
	decoder->pacer_cushion = 0;
	decoder->pacer_cushion_until_ns = 0;
	decoder->pacer_starved = 0;
	decoder->pacer_last_render_ns = 0;
	decoder->pacer_dropped = 0;
	decoder->pacer_bucket_ns = 0;
	decoder->pacer_rendered = 0;
	int fps = decoder->target_fps > 0 ? decoder->target_fps : 60;
	decoder->pacer_min_interval_ns = 800000000LL / fps;
	chiaki_mutex_lock(&decoder->pacer_mutex);
	decoder->pacer_running = chiaki_thread_create(&decoder->pacer_thread, pacer_thread_func, decoder) == CHIAKI_ERR_SUCCESS;
	chiaki_mutex_unlock(&decoder->pacer_mutex);
	CHIAKI_LOGI(decoder->log, "Vsync frame pacing: %s (%s)", decoder->pacer_running ? "on" : "failed to start, rendering immediately",
		ndk.post_vsync_callback ? "frame timeline: release at expected presentation time" : "vsync time");
}

// Must run while the codec is still alive (before AMediaCodec_stop/delete).
static void pacer_stop(AndroidChiakiVideoDecoder *decoder)
{
	chiaki_mutex_lock(&decoder->pacer_mutex);
	bool running = decoder->pacer_running;
	decoder->pacer_running = false;
	chiaki_mutex_unlock(&decoder->pacer_mutex);
	if(!running)
		return;
	decoder->pacer_stop = true;
	chiaki_thread_join(&decoder->pacer_thread, NULL);
	chiaki_mutex_lock(&decoder->pacer_mutex);
	for(int i = 0; i < decoder->pacer_pending_count; i++)
		AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)decoder->pacer_pending[i], false);
	decoder->pacer_pending_count = 0;
	chiaki_mutex_unlock(&decoder->pacer_mutex);
}


void android_chiaki_video_decoder_set_options(int flags)
{
	g_decoder_options = flags;
}

static void *android_chiaki_video_decoder_output_thread_func(void *user);
static void *android_chiaki_video_decoder_input_thread_func(void *user);

ChiakiErrorCode android_chiaki_video_decoder_init(AndroidChiakiVideoDecoder *decoder, ChiakiLog *log, int32_t target_width, int32_t target_height, int32_t target_fps, ChiakiCodec codec, bool adaptive_frame_pacing_enabled)
{
	decoder->log = log;
	decoder->codec = NULL;
	decoder->target_width = target_width;
	decoder->target_height = target_height;
	decoder->target_fps = target_fps;
	decoder->target_codec = codec;
	decoder->shutdown_output = false;
	decoder->output_frames_total = 0;
	decoder->next_render_ns = 0;
	decoder->input_timeouts = 0;
	decoder->adaptive_frame_pacing_enabled = adaptive_frame_pacing_enabled;

	decoder->frame_queue_head = 0;
	decoder->frame_queue_tail = 0;
	decoder->frame_queue_count = 0;
	decoder->frame_queue_shutdown = true;
	decoder->input_thread_running = false;
	decoder->codec_config_data = NULL;
	decoder->codec_config_size = 0;
	decoder->pacer_running = false;
	decoder->pacer_stop = true;
	decoder->pacer_pending_count = 0;

	ChiakiErrorCode err = chiaki_mutex_init(&decoder->codec_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	err = chiaki_mutex_init(&decoder->pacer_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		chiaki_mutex_fini(&decoder->codec_mutex);
		return err;
	}

	err = chiaki_mutex_init(&decoder->frame_queue_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		chiaki_mutex_fini(&decoder->pacer_mutex);
		chiaki_mutex_fini(&decoder->codec_mutex);
		return err;
	}

	err = chiaki_cond_init(&decoder->frame_queue_cond);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		chiaki_mutex_fini(&decoder->frame_queue_mutex);
		chiaki_mutex_fini(&decoder->pacer_mutex);
		chiaki_mutex_fini(&decoder->codec_mutex);
		return err;
	}

	return CHIAKI_ERR_SUCCESS;
}

static void stop_input_thread(AndroidChiakiVideoDecoder *decoder)
{
	chiaki_mutex_lock(&decoder->frame_queue_mutex);
	decoder->frame_queue_shutdown = true;
	chiaki_cond_signal(&decoder->frame_queue_cond);
	chiaki_mutex_unlock(&decoder->frame_queue_mutex);
	chiaki_thread_join(&decoder->input_thread, NULL);
	decoder->input_thread_running = false;
}

static void kill_decoder(AndroidChiakiVideoDecoder *decoder)
{
	// the pacer releases buffers on its own thread: stop it while the codec is still alive
	pacer_stop(decoder);
	chiaki_mutex_lock(&decoder->codec_mutex);
	decoder->shutdown_output = true;
	ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, 1000);
	if(codec_buf_index >= 0)
	{
		CHIAKI_LOGI(decoder->log, "Video Decoder sending EOS buffer");
		AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, 0, now_us(), AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
		chiaki_thread_join(&decoder->output_thread, NULL);
	}
	else
	{
		CHIAKI_LOGE(decoder->log, "Failed to get input buffer for shutting down Video Decoder!");
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
		/* stop() fails the output thread's blocking dequeue and it exits on shutdown_output.
		 * Deleting the codec without joining it (as before) left that thread calling into a
		 * freed codec: the native abort seen when a stream closes. */
		chiaki_thread_join(&decoder->output_thread, NULL);
	}
	AMediaCodec_delete(decoder->codec);
	decoder->codec = NULL;
	decoder->shutdown_output = false;
}

void android_chiaki_video_decoder_fini(AndroidChiakiVideoDecoder *decoder)
{
	if(decoder->input_thread_running)
		stop_input_thread(decoder);
	if(decoder->codec)
		kill_decoder(decoder);
	free(decoder->codec_config_data);
	decoder->codec_config_data = NULL;
	decoder->codec_config_size = 0;
	chiaki_cond_fini(&decoder->frame_queue_cond);
	chiaki_mutex_fini(&decoder->frame_queue_mutex);
	chiaki_mutex_fini(&decoder->pacer_mutex);
	chiaki_mutex_fini(&decoder->codec_mutex);
}

// codec_mutex must be held.  Keeping HEVC configuration here lets a surface
// arriving before or after STREAMINFO use the same deterministic startup path.
static bool start_decoder_locked(AndroidChiakiVideoDecoder *decoder)
{
	if(decoder->codec || !decoder->window)
		return decoder->codec != NULL;
	if(chiaki_codec_is_h265(decoder->target_codec) && decoder->codec_config_size == 0)
	{
		CHIAKI_LOGI(decoder->log, "Deferring HEVC MediaCodec start until VPS/SPS/PPS is available");
		return true;
	}

	const char *mime = chiaki_codec_is_h265(decoder->target_codec) ? "video/hevc" : "video/avc";
	CHIAKI_LOGI(decoder->log, "Initializing decoder with mime %s (%dx%d@%d, csd=%zu)", mime,
		decoder->target_width, decoder->target_height, decoder->target_fps, decoder->codec_config_size);
	decoder->codec = AMediaCodec_createDecoderByType(mime);
	if(!decoder->codec)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create AMediaCodec for mime type %s", mime);
		return false;
	}

	pthread_once(&ndk_once, ndk_resolve);
	char *codec_name = NULL;
	if(ndk.get_name)
		ndk.get_name(decoder->codec, &codec_name);
	bool amlogic = codec_name_has_prefix(codec_name, "c2.amlogic") || codec_name_has_prefix(codec_name, "omx.amlogic");
	bool qualcomm = codec_name_has_prefix(codec_name, "c2.qti") || codec_name_has_prefix(codec_name, "omx.qcom");
	/* Moonlight's other vendor lists: HiSilicon (Huawei / Honor TV boxes) and Samsung Exynos */
	bool hisilicon = codec_name_has_prefix(codec_name, "c2.hisi") || codec_name_has_prefix(codec_name, "omx.hisi");
	bool exynos = codec_name_has_prefix(codec_name, "c2.exynos") || codec_name_has_prefix(codec_name, "omx.exynos");
	/* the rest of the common TV chips (Nvidia Shield's Tegra, MediaTek in Sony / TCL / Philips / Hisense TVs, Realtek,
	 * Broadcom) have no vendor keys in Moonlight's list: they get Android's standard low-latency key only. Named in
	 * the log so a tester's first report shows which family their TV / box is. */
	const char *family = amlogic ? "Amlogic" : qualcomm ? "Qualcomm" : hisilicon ? "HiSilicon" : exynos ? "Exynos"
		: codec_name_has_prefix(codec_name, "omx.nvidia") || codec_name_has_prefix(codec_name, "c2.nvidia") ? "Nvidia Tegra"
		: codec_name_has_prefix(codec_name, "omx.mtk") || codec_name_has_prefix(codec_name, "c2.mtk") ? "MediaTek"
		: codec_name_has_prefix(codec_name, "omx.realtek") || codec_name_has_prefix(codec_name, "c2.realtek") ? "Realtek"
		: codec_name_has_prefix(codec_name, "omx.brcm") || codec_name_has_prefix(codec_name, "c2.brcm") ? "Broadcom"
		: codec_name_has_prefix(codec_name, "c2.android") || codec_name_has_prefix(codec_name, "omx.google") ? "software (no hardware decoder!)"
		: "other";
	CHIAKI_LOGI(decoder->log, "Decoder component: %s (%s, Android API %d)", codec_name ? codec_name : "(unknown)", family,
		android_get_device_api_level());
	if(codec_name && ndk.release_name)
		ndk.release_name(decoder->codec, codec_name);

	/* Like Moonlight's setDecoderLowLatencyOptions: configure with the low-latency keys first and,
	 * if the component rejects that format, recreate it and configure without them. */
	media_status_t r = AMEDIA_ERROR_UNKNOWN;
	for(int attempt = 0; attempt < 2; attempt++)
	{
		bool low_latency = attempt == 0;
		if(attempt > 0)
		{
			CHIAKI_LOGW(decoder->log, "MediaCodec rejected the low-latency format (%d), retrying without it", (int)r);
			AMediaCodec_delete(decoder->codec);
			decoder->codec = AMediaCodec_createDecoderByType(mime);
			if(!decoder->codec)
				return false;
		}
		AMediaFormat *format = AMediaFormat_new();
		AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, decoder->target_width);
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, decoder->target_height);
		int64_t frame_pixels = (int64_t)decoder->target_width * decoder->target_height;
		int32_t max_input_size = (int32_t)(frame_pixels > 4 * 1024 * 1024 ? frame_pixels : 4 * 1024 * 1024);
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, max_input_size);
		if(decoder->codec_config_size > 0)
			AMediaFormat_setBuffer(format, "csd-0", decoder->codec_config_data, decoder->codec_config_size);
		bool hevc = chiaki_codec_is_h265(decoder->target_codec);
		int options = g_decoder_options;
		/* Without low-latency, the Mi TV's Amlogic HEVC decoder asked for 12 picture buffers while its output queue
		 * allowed 10, so 1440p HEVC deadlocked before the first frame (black screen, input queue full; 2026-10-23).
		 * Both keys below change that buffer budget: Debug switches until one is proven on the device. */
		if(!(hevc && (options & ANDROID_VIDEO_DECODER_HEVC_NO_MAX_SIZE)))
		{
			AMediaFormat_setInt32(format, "max-width", decoder->target_width);
			AMediaFormat_setInt32(format, "max-height", decoder->target_height);
		}
		AMediaFormat_setInt32(format, "priority", 0);
		AMediaFormat_setFloat(format, "operating-rate", (float)decoder->target_fps);
		/* Android 11's standard low-latency decoder mode is intended for games and
		 * realtime streams.  Not for HEVC on Amlogic unless the Debug switch asks: current
		 * Xiaomi/Amlogic Android 14 firmware has a known HEVC low-latency failure mode where
		 * decoded output turns into a slideshow. Other decoders (the tablet's Qualcomm) get it
		 * for HEVC too: it was skipped on every device, so HEVC held extra frames everywhere. */
		if(low_latency && (!hevc || !amlogic || (options & ANDROID_VIDEO_DECODER_HEVC_LOW_LATENCY)))
		{
			if(android_get_device_api_level() >= 30)
				AMediaFormat_setInt32(format, "low-latency", 1);
			/* Amlogic's own vendor extension (what Moonlight sets for c2./omx.amlogic). Its
			 * "vdec-lowlatency" key is skipped: Moonlight found it breaks Xiaomi MiTV Amlogic boards. */
			if(amlogic)
				AMediaFormat_setInt32(format, "vendor.low-latency.enable", 1);
			/* Qualcomm's vendor extensions, as Moonlight sets them: output in decode order (no reorder hold)
			 * and the decoder's own low-latency path */
			if(qualcomm)
			{
				AMediaFormat_setInt32(format, "vendor.qti-ext-dec-picture-order.enable", 1);
				AMediaFormat_setInt32(format, "vendor.qti-ext-dec-low-latency.enable", 1);
			}
			/* HiSilicon and Exynos low-latency extensions, as Moonlight sets them (a component that doesn't know a
			 * key ignores it; one that rejects the format gets the retry without any of these) */
			if(hisilicon)
			{
				AMediaFormat_setInt32(format, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1);
				AMediaFormat_setInt32(format, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1);
			}
			if(exynos)
				AMediaFormat_setInt32(format, "vendor.rtc-ext-dec-low-latency.enable", 1);
		}

		if(hevc && attempt == 0)
			CHIAKI_LOGI(decoder->log, "HEVC decoder options: low-latency=%s max-size keys=%s",
				(options & ANDROID_VIDEO_DECODER_HEVC_LOW_LATENCY) ? "on" : "off",
				(options & ANDROID_VIDEO_DECODER_HEVC_NO_MAX_SIZE) ? "off" : "on");
		r = AMediaCodec_configure(decoder->codec, format, decoder->window, NULL, 0);
		AMediaFormat_delete(format);
		if(r == AMEDIA_OK)
			break;
	}
	if(r == AMEDIA_OK)
		r = AMediaCodec_start(decoder->codec);
	if(r != AMEDIA_OK)
	{
		CHIAKI_LOGE(decoder->log, "MediaCodec configure/start failed: %d", (int)r);
		AMediaCodec_delete(decoder->codec);
		decoder->codec = NULL;
		return false;
	}

	ChiakiErrorCode err = chiaki_thread_create(&decoder->output_thread, android_chiaki_video_decoder_output_thread_func, decoder);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create output thread for AMediaCodec");
		AMediaCodec_stop(decoder->codec);
		AMediaCodec_delete(decoder->codec);
		decoder->codec = NULL;
		return false;
	}

	/* Amlogic (the TV stick): no vsync pacer - every frame renders the moment it decodes and SurfaceFlinger latches
	 * it at the next vsync. The pacer held up to 3 decoded buffers on top of the screen's and HEVC's reference
	 * frames; Amlogic's small output pool then ran dry mid-stream (1440p HEVC froze: frames in, nothing out,
	 * shown=0) and those queued frames were 1-3 frames of input lag. */
	/* Amlogic gets the pacer in its shallow form: rendering each frame as it decoded lost frames anyway - the
	 * decoder hands them out in pairs, and a video surface keeps only the newest of two queued before a vsync
	 * (Mi TV: 60 decoded/s, ~47-55 shown, runs of 1-2-1-2 refreshes). Shallow = one frame released per vsync and
	 * one waiting (the second of a pair), never deepened, no reserve: at most 2 output buffers held, not the
	 * 3-4 that starved Amlogic's pool. */
	/* Shallow only above 1080p: Amlogic's output pool is tight at 1440p / 4K (the freeze), not at 1080p. At 1080p the
	 * full pacer (a reserve frame for 30 s after a late one, depth up to 3) covers what shallow still showed on the
	 * Mi TV at 1080p: ~9 frames a minute held a refresh (a frame a few ms late) and ~4 dropped (3 inside a vsync). */
	decoder->pacer_shallow = amlogic && decoder->target_height > 1080;
	if(!decoder->adaptive_frame_pacing_enabled)
	{
		pacer_start(decoder);
		if(amlogic)
			CHIAKI_LOGI(decoder->log, "Frame pacing on Amlogic: %s", decoder->pacer_shallow
				? "shallow (one frame per vsync, one waiting)" : "full (up to 1080p: reserve frame + depth 3)");
	}

	chiaki_mutex_lock(&decoder->frame_queue_mutex);
	decoder->frame_queue_head = 0;
	decoder->frame_queue_tail = 0;
	decoder->frame_queue_count = 0;
	decoder->frame_queue_shutdown = false;
	chiaki_mutex_unlock(&decoder->frame_queue_mutex);
	decoder->next_render_ns = 0;
	err = chiaki_thread_create(&decoder->input_thread, android_chiaki_video_decoder_input_thread_func, decoder);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create decoder input thread");
		decoder->frame_queue_shutdown = true;
		pacer_stop(decoder);
		AMediaCodec_stop(decoder->codec);
		AMediaCodec_delete(decoder->codec);
		decoder->codec = NULL;
		return false;
	}
	decoder->input_thread_running = true;
	return true;
}

void android_chiaki_video_decoder_set_surface(AndroidChiakiVideoDecoder *decoder, JNIEnv *env, jobject surface)
{
	if(!surface)
	{
		if(decoder->input_thread_running)
			stop_input_thread(decoder);
		chiaki_mutex_lock(&decoder->codec_mutex);
		if(decoder->codec)
		{
			chiaki_mutex_unlock(&decoder->codec_mutex);
			kill_decoder(decoder);
			CHIAKI_LOGI(decoder->log, "Decoder shut down after surface was removed");
		}
		else
		{
			chiaki_mutex_unlock(&decoder->codec_mutex);
		}
		return;
	}

	chiaki_mutex_lock(&decoder->codec_mutex);

	if(decoder->codec)
	{
#if __ANDROID_API__ >= 23
		CHIAKI_LOGI(decoder->log, "Video decoder already initialized, swapping surface");
		ANativeWindow *new_window = ANativeWindow_fromSurface(env, surface);
		AMediaCodec_setOutputSurface(decoder->codec, new_window);
		ANativeWindow_release(decoder->window);
		decoder->window = new_window;
		apply_window_frame_rate(decoder, new_window);
#else
		CHIAKI_LOGE(decoder->log, "Video Decoder already initialized");
#endif
		goto beach;
	}

	if(decoder->window)
		ANativeWindow_release(decoder->window);
	decoder->window = ANativeWindow_fromSurface(env, surface);

	apply_window_frame_rate(decoder, decoder->window);

	CHIAKI_LOGI(decoder->log, "Adaptive Frame Pacing: %s", decoder->adaptive_frame_pacing_enabled ? "enabled" : "disabled");

	if(!start_decoder_locked(decoder))
		CHIAKI_LOGE(decoder->log, "Video decoder could not be started");

beach:
	chiaki_mutex_unlock(&decoder->codec_mutex);
}

// Called on the stream thread. Copies the frame into the ring buffer and signals
// the input thread, then returns immediately — the stream thread is never blocked
// waiting for MediaCodec input buffers.
bool android_chiaki_video_decoder_video_sample(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;
	/* videoreceiver marks the STREAMINFO profile header with frames_lost=-1.
	 * Do not infer this from repeated VPS/SPS/PPS: Sony prepends those NALs to
	 * normal access units too, and doing so starves MediaCodec of video frames. */
	bool codec_config = frames_lost < 0;

	if(codec_config)
	{
		uint8_t *copy = malloc(buf_size);
		if(!copy)
			return false;
		memcpy(copy, buf, buf_size);
		chiaki_mutex_lock(&decoder->codec_mutex);
		ChiakiCodec stream_codec = frames_lost == -2
			? (decoder->target_codec == CHIAKI_CODEC_H265_HDR ? CHIAKI_CODEC_H265_HDR : CHIAKI_CODEC_H265)
			: CHIAKI_CODEC_H264;
		if(decoder->target_codec != stream_codec)
		{
			CHIAKI_LOGI(decoder->log, "STREAMINFO overrides requested codec %s -> %s",
				chiaki_codec_name(decoder->target_codec), chiaki_codec_name(stream_codec));
			decoder->target_codec = stream_codec;
		}
		bool was_running = decoder->codec != NULL;
		free(decoder->codec_config_data);
		decoder->codec_config_data = copy;
		decoder->codec_config_size = buf_size;
		bool ok = !decoder->window || start_decoder_locked(decoder);
		chiaki_mutex_unlock(&decoder->codec_mutex);
		// csd-0 is consumed by configure(); do not submit the same setup block as
		// a timed media access unit as well.
		if(!was_running)
			return ok;
		/* The decoder was already running: H.264 starts before STREAMINFO, without csd-0, so configure() never
		 * saw this SPS/PPS (and a profile switch brings new ones). PS5 cloud streams repeat them inside every IDR,
		 * which hid this; PS4 cloud (PS Now) streams don't, and MediaCodec decoded nothing at all - video data in,
		 * no picture out. Submit the block in-band, flagged CODEC_CONFIG, ahead of the next frame. */
		CHIAKI_LOGI(decoder->log, "Codec config arrived after the decoder started: submitting it in-band (%zu bytes)", buf_size);
	}

	chiaki_mutex_lock(&decoder->frame_queue_mutex);

	if(decoder->frame_queue_shutdown)
	{
		chiaki_mutex_unlock(&decoder->frame_queue_mutex);
		return false;
	}

	uint8_t *data = malloc(buf_size);
	if(!data)
	{
		chiaki_mutex_unlock(&decoder->frame_queue_mutex);
		return false;
	}
	memcpy(data, buf, buf_size);

	if(decoder->frame_queue_count == ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY)
	{
		/* Preserve every frame already accepted by the decoder.  Evicting the
		 * oldest entry silently removes a likely reference picture and poisons the
		 * following P-frame chain.  Reject this newest sample instead; the receiver
		 * then excludes it from its reference set and can repair later references. */
		free(data);
		chiaki_mutex_unlock(&decoder->frame_queue_mutex);
		CHIAKI_LOGW(decoder->log, "Video decoder input queue full; rejecting newest frame");
		return false;
	}

	decoder->frame_queue[decoder->frame_queue_tail].data = data;
	decoder->frame_queue[decoder->frame_queue_tail].size = buf_size;
	decoder->frame_queue[decoder->frame_queue_tail].codec_config = codec_config;
	decoder->frame_queue_tail = (decoder->frame_queue_tail + 1) % ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY;
	decoder->frame_queue_count++;

	chiaki_cond_signal(&decoder->frame_queue_cond);
	chiaki_mutex_unlock(&decoder->frame_queue_mutex);

	return true;
}

// Dedicated thread: pops frames from the ring buffer and submits them to MediaCodec.
// Codec back-pressure is absorbed here with a 5ms timeout per buffer, without ever
// stalling the stream thread.
static void *android_chiaki_video_decoder_input_thread_func(void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;

	// Raise above default so codec back-pressure is resolved promptly,
	// reducing input timing jitter that causes output bunching.
	setpriority(PRIO_PROCESS, 0, -4);

	while(1)
	{
		chiaki_mutex_lock(&decoder->frame_queue_mutex);
		while(decoder->frame_queue_count == 0 && !decoder->frame_queue_shutdown)
			chiaki_cond_wait(&decoder->frame_queue_cond, &decoder->frame_queue_mutex);

		if(decoder->frame_queue_shutdown)
		{
			while(decoder->frame_queue_count > 0)
			{
				free(decoder->frame_queue[decoder->frame_queue_head].data);
				decoder->frame_queue_head = (decoder->frame_queue_head + 1) % ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY;
				decoder->frame_queue_count--;
			}
			chiaki_mutex_unlock(&decoder->frame_queue_mutex);
			break;
		}

		AndroidChiakiVideoDecoderFrame frame = decoder->frame_queue[decoder->frame_queue_head];
		decoder->frame_queue_head = (decoder->frame_queue_head + 1) % ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY;
		decoder->frame_queue_count--;
		chiaki_mutex_unlock(&decoder->frame_queue_mutex);

		chiaki_mutex_lock(&decoder->codec_mutex);
		if(decoder->codec)
		{
			uint8_t *buf = frame.data;
			size_t buf_size = frame.size;
			const int64_t presentation_time_us = now_us();
			/* frames reaching the decoder more than 50 ms apart: the network delivered late (compare "output gap") */
			static int64_t last_input_us = 0;
			if(last_input_us > 0 && presentation_time_us - last_input_us > 50000)
				CHIAKI_LOGW(decoder->log, "Video input gap: %d ms", (int)((presentation_time_us - last_input_us) / 1000));
			last_input_us = presentation_time_us;
			while(buf_size > 0)
			{
				ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, 50000);
				if(codec_buf_index < 0)
				{
					decoder->input_timeouts++;
					chiaki_mutex_lock(&decoder->frame_queue_mutex);
					bool shutting_down = decoder->frame_queue_shutdown;
					chiaki_mutex_unlock(&decoder->frame_queue_mutex);
					if(shutting_down)
						break;
					continue;
				}
				size_t codec_buf_size;
				uint8_t *codec_buf = AMediaCodec_getInputBuffer(decoder->codec, (size_t)codec_buf_index, &codec_buf_size);
				if(!codec_buf || codec_buf_size == 0)
				{
					CHIAKI_LOGE(decoder->log, "Decoder input thread: codec returned an empty input buffer");
					break;
				}
				size_t chunk = buf_size < codec_buf_size ? buf_size : codec_buf_size;
				memcpy(codec_buf, buf, chunk);
				uint32_t flags = frame.codec_config ? AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG : 0;
				if(chunk < buf_size)
					flags |= AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME;
				media_status_t queue_result = AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, chunk, presentation_time_us, flags);
				if(queue_result != AMEDIA_OK)
					CHIAKI_LOGE(decoder->log, "queueInputBuffer failed: %d", (int)queue_result);
				buf += chunk;
				buf_size -= chunk;
			}
		}
		chiaki_mutex_unlock(&decoder->codec_mutex);

		free(frame.data);
	}

	CHIAKI_LOGI(decoder->log, "Video Decoder Input Thread exiting");
	return NULL;
}

static void *android_chiaki_video_decoder_output_thread_func(void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;

	// Raise to display-class priority so the OS schedules us promptly when a
	// decoded frame is ready — at 60fps there is only 16ms per vsync window.
	setpriority(PRIO_PROCESS, 0, -8);

	// Vsync grid period in nanoseconds (e.g. 16666667 ns at 60fps, 8333333 ns at 120fps).
	const int64_t vsync_period_ns = 1000000000LL / decoder->target_fps;

	// Short/long thresholds scaled to vsync_period so they work at any target fps.
	// At 60fps: short < 10ms, long > 25ms. At 120fps: short < 5ms, long > 12.5ms.
	const int64_t short_threshold_us = vsync_period_ns * 6 / 10000LL;  // 0.6 × vsync in µs
	const int64_t long_threshold_us  = vsync_period_ns * 15 / 10000LL; // 1.5 × vsync in µs

	// Per-second diagnostics
	int64_t bucket_start_ns   = 0;
	int     bucket_frames     = 0;
	int     short_intervals   = 0; // < 0.6× vsync — frame bunching
	int     long_intervals    = 0; // > 1.5× vsync — frame stalls or drops
	int64_t last_frame_ns     = 0;
	int32_t last_input_timeouts = 0;
	int64_t min_headroom_ns   = INT64_MAX; // minimum raw grid headroom per bucket
	int64_t ema_inter_frame_ns = vsync_period_ns; // EMA of actual inter-frame interval

	// Adaptive Frame Pacing: continuously-updated jitter magnitude (independent of the
	// short/long bucket counts above, which reset every second) used to size the
	// presentation buffer dynamically instead of a fixed constant. Computed unconditionally
	// (cheap) but only changes presentation behavior when adaptive_frame_pacing_enabled.
	int64_t ema_jitter_ns    = 0;
	int     adaptive_dropped = 0; // frames dropped this second to thin a burst
	// no vsync pacer (Amlogic): when the last frame was scheduled, and when the last one came out of the decoder
	int64_t light_pace_last_ns = 0;
	int64_t last_output_ns     = 0;

	decoder->next_render_ns = 0;

	while(1)
	{
		AMediaCodecBufferInfo info = {0};
		ssize_t status = AMediaCodec_dequeueOutputBuffer(decoder->codec, &info, -1);
		if(status >= 0)
		{
			/* With a Surface output, the decoded pixels live in a graphics buffer,
			 * not in the MediaCodec byte buffer.  Several Codec2 vendors (including
			 * Amlogic) therefore report size==0 for a perfectly valid frame.  The old
			 * size check released those handles with render=false, producing audio
			 * with a permanently black surface. */
			bool display_frame = !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)
				&& !(info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
			if(display_frame)
			{
				/* TV uses a direct SurfaceView and its display is already running at
				 * the requested refresh rate.  Render immediately and let SurfaceFlinger
				 * latch at vsync.  Building a second, future-dated queue here adds
				 * latency/back-pressure and interacts badly with Amlogic's output pool. */
				if(!decoder->adaptive_frame_pacing_enabled)
				{
					// vsync pacing (see pacer_*); render immediately only if the pacer is not running
					if(!pacer_submit(decoder, status))
					{
						/* No pacer (Amlogic): released at once, no codec buffer held (holding them was the 1440p
						 * freeze), but scheduled at least one frame interval after the previous frame. Two frames
						 * decoded back to back (a network clump) used to land in one vsync and one never showed:
						 * on the Mi TV ~55 fps with runs of 1-2-1-2 refreshes. A backlog over 2 intervals goes
						 * back to "now", so latency can't build up. */
						int64_t out_ns = now_us() * 1000LL;
						if(last_output_ns > 0 && out_ns - last_output_ns > 50000000LL)
							CHIAKI_LOGW(decoder->log, "Video output gap: %d ms", (int)((out_ns - last_output_ns) / 1000000LL));
						last_output_ns = out_ns;
						int64_t at_ns = light_pace_last_ns + vsync_period_ns;
						if(light_pace_last_ns == 0 || at_ns < out_ns || at_ns > out_ns + 2 * vsync_period_ns)
							at_ns = out_ns;
						light_pace_last_ns = at_ns;
						AMediaCodec_releaseOutputBufferAtTime(decoder->codec, (size_t)status, at_ns);
					}
					decoder->output_frames_total++;
					continue;
				}

				int64_t now_ns = now_us() * 1000LL;

				// Track wall-clock interval between consecutive output frames.
				// EMA of normal intervals (10-25ms) tracks actual server FPS so the
				// vsync grid advances at the real rate, preventing headroom drain.
				if(last_frame_ns > 0)
				{
					int64_t delta_ns = now_ns - last_frame_ns;
					int64_t delta_us = delta_ns / 1000LL;
					if(delta_us < short_threshold_us)
						short_intervals++;
					else if(delta_us > long_threshold_us)
						long_intervals++;
					else
						ema_inter_frame_ns = (ema_inter_frame_ns * 7 + delta_ns) / 8;

					int64_t deviation_ns = delta_ns > vsync_period_ns ? delta_ns - vsync_period_ns : vsync_period_ns - delta_ns;
					ema_jitter_ns = (ema_jitter_ns * 7 + deviation_ns) / 8;
				}
				last_frame_ns = now_ns;

				// Per-second summary log
				if(bucket_start_ns == 0) bucket_start_ns = now_ns;
				bucket_frames++;
				int64_t elapsed_ns = now_ns - bucket_start_ns;
				if(elapsed_ns >= 1000000000LL)
				{
					int32_t cur_timeouts = decoder->input_timeouts;
					int32_t new_timeouts = cur_timeouts - last_input_timeouts;
					last_input_timeouts = cur_timeouts;
					int min_hdm_ms = (min_headroom_ns == INT64_MAX) ? 0 : (int)(min_headroom_ns / 1000000LL);
					CHIAKI_LOGI(decoder->log, "VIDEO_FRAME_TIMING fps=%.1f short=%d long=%d in_tout=%d min_hdm=%d",
						bucket_frames * 1e9f / (float)elapsed_ns,
						short_intervals, long_intervals, new_timeouts, min_hdm_ms);
					if(decoder->adaptive_frame_pacing_enabled)
					{
						CHIAKI_LOGI(decoder->log, "ADAPTIVE_PACING jitter_ms=%.1f dropped=%d",
							(double)ema_jitter_ns / 1000000.0, adaptive_dropped);
						adaptive_dropped = 0;
					}
					bucket_start_ns   = now_ns;
					bucket_frames     = 0;
					short_intervals   = 0;
					long_intervals    = 0;
					min_headroom_ns   = INT64_MAX;
				}

				// Vsync-grid presentation: schedule each frame for a distinct vsync boundary
				// (one period after the previous frame) so SurfaceFlinger never receives two
				// frames in the same window.
				//
				// 2x vsync (33ms at 60fps) baseline minimises display-side input latency.
				// Cap at 8x vsync (133ms at 60fps) as a safety net for extreme jitter bursts.
				// Adaptive Frame Pacing (when enabled) scales the baseline up with recently
				// observed jitter (ema_jitter_ns above) instead of using the fixed value, and
				// proactively drops frames that arrive well ahead of schedule during a burst —
				// see below — rather than queueing them further into the future and letting
				// latency creep up until a hard cap-reset is needed.
				int64_t baseline_ns = 2 * vsync_period_ns;
				if(decoder->adaptive_frame_pacing_enabled)
				{
					const int64_t adaptive_max_ns = 8 * vsync_period_ns;
					int64_t adaptive_baseline_ns = baseline_ns + ema_jitter_ns * 2;
					baseline_ns = adaptive_baseline_ns > adaptive_max_ns ? adaptive_max_ns : adaptive_baseline_ns;
				}
				const int64_t cap_ns = 4 * baseline_ns;
				int64_t render_ns = decoder->next_render_ns;
				int64_t headroom_ns = render_ns - now_ns;
				// Skip headroom recording on the very first frame (next_render_ns==0
				// gives a boot-time-sized negative that pollutes the min_hdm log).
				if(decoder->next_render_ns > 0 && headroom_ns < min_headroom_ns)
					min_headroom_ns = headroom_ns;

				// Adaptive Frame Pacing: this frame arrived as part of a burst and the
				// schedule is already comfortably ahead — drop it instead of queueing yet
				// another vsync_period_ns onto next_render_ns, which would otherwise let
				// presentation latency creep up through the whole burst until the cap-reset
				// below eventually fires (itself a visible stutter).
				if(decoder->adaptive_frame_pacing_enabled && decoder->next_render_ns > 0
					&& headroom_ns > baseline_ns + 2 * vsync_period_ns)
				{
					AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)status, false);
					adaptive_dropped++;
				}
				else
				{
					if(headroom_ns <= 1000000LL || headroom_ns > cap_ns)
						render_ns = now_ns + baseline_ns;

					AMediaCodec_releaseOutputBufferAtTime(decoder->codec, (size_t)status, render_ns);
					// Target baseline headroom: when above baseline use vsync_period so excess
					// bleeds off naturally; when at/below baseline use EMA (>= vsync_period) to
					// counteract systematic drain if server delivers slightly below 60fps.
					// This keeps headroom near baseline and prevents cap-overflow resets, which
					// cause timestamp inversions (newer frame scheduled before older frame in
					// SurfaceFlinger queue → visible stutter every ~13s).
					int64_t advance_ns = (headroom_ns > baseline_ns)
						? vsync_period_ns
						: (ema_inter_frame_ns > vsync_period_ns ? ema_inter_frame_ns : vsync_period_ns);
					decoder->next_render_ns = render_ns + advance_ns;
					decoder->output_frames_total++;
				}
			}
			else
			{
				AMediaCodec_releaseOutputBuffer(decoder->codec, (size_t)status, false);
			}

			if(info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)
			{
				CHIAKI_LOGI(decoder->log, "AMediaCodec reported EOS");
				break;
			}
		}
		else
		{
			chiaki_mutex_lock(&decoder->codec_mutex);
			bool shutdown = decoder->shutdown_output;
			chiaki_mutex_unlock(&decoder->codec_mutex);
			if(shutdown)
			{
				CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread detected shutdown after reported error");
				break;
			}
		}
	}

	CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread exiting");
	return NULL;
}
