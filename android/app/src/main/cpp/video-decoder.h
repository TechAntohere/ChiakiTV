// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_JNI_VIDEO_DECODER_H
#define CHIAKI_JNI_VIDEO_DECODER_H

#include <jni.h>
#include <stddef.h>
#include <sys/types.h>

#include <chiaki/thread.h>
#include <chiaki/log.h>

typedef struct AMediaCodec AMediaCodec;
typedef struct ANativeWindow ANativeWindow;

#define ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY 8

typedef struct
{
	uint8_t *data;
	size_t size;
	bool codec_config;
} AndroidChiakiVideoDecoderFrame;

typedef struct android_chiaki_video_decoder_t
{
	ChiakiLog *log;
	ChiakiMutex codec_mutex;
	AMediaCodec *codec;
	ANativeWindow *window;
	ChiakiThread output_thread;
	bool shutdown_output;
	int32_t target_width;
	int32_t target_height;
	int32_t target_fps;
	ChiakiCodec target_codec;
	volatile uint64_t output_frames_total;
	int64_t next_render_ns;
	volatile int32_t input_timeouts;

	// Applies to every session type. When true, the output thread scales its presentation
	// buffer to recently-observed jitter (instead of a fixed baseline) and proactively drops
	// frames that arrive well ahead of schedule during a burst. See
	// android_chiaki_video_decoder_output_thread_func in video-decoder.c.
	bool adaptive_frame_pacing_enabled;

	// Producer-consumer frame queue: stream thread enqueues, input thread submits to codec
	AndroidChiakiVideoDecoderFrame frame_queue[ANDROID_CHIAKI_VIDEO_DECODER_FRAME_QUEUE_CAPACITY];
	size_t frame_queue_head;
	size_t frame_queue_tail;
	size_t frame_queue_count;
	ChiakiMutex frame_queue_mutex;
	ChiakiCond frame_queue_cond;
	bool frame_queue_shutdown;
	ChiakiThread input_thread;
	bool input_thread_running;

	// Strict Android TV decoders (notably Amlogic Codec2) require the Annex-B
	// VPS/SPS/PPS block in csd-0 when MediaCodec is configured.  The stream
	// delivers that block separately, so retain it across surface recreation.
	uint8_t *codec_config_data;
	size_t codec_config_size;

	// Vsync pacing (Moonlight's "balanced" mode), used when adaptive pacing is off: the output
	// thread parks at most two decoded buffers here and a Choreographer thread releases one per
	// vsync, stamped with that vsync's time; a third arrival drops the oldest.
	ChiakiMutex pacer_mutex;
	ChiakiThread pacer_thread;
	bool pacer_running;
	volatile bool pacer_stop;
	ssize_t pacer_pending[3];
	int pacer_limit;              // 2 normally, 3 after drops (absorbs Wi-Fi bursts)
	int pacer_clean_seconds;
	int pacer_cushion;            // frames held in reserve (0, or 1 after a vsync found no frame: absorbs late frames)
	bool pacer_shallow;           // Amlogic: one frame shown per vsync + one waiting, never deepened, no reserve
	int64_t pacer_cushion_until_ns;
	uint32_t pacer_starved;       // vsyncs with no new frame while video was flowing (each one = a repeated frame)
	int pacer_pending_count;
	int64_t pacer_last_render_ns;
	int64_t pacer_min_interval_ns;
	int64_t pacer_last_vsync_ns; // lowest latency: the screen's refresh time is told from it
	int pacer_leftover; // lowest latency, 60 Hz: refreshes in a row that left a frame waiting
	volatile uint32_t pacer_dropped;
	int64_t pacer_bucket_ns;
	uint32_t pacer_rendered;
} AndroidChiakiVideoDecoder;

ChiakiErrorCode android_chiaki_video_decoder_init(AndroidChiakiVideoDecoder *decoder, ChiakiLog *log, int32_t target_width, int32_t target_height, int32_t target_fps, ChiakiCodec codec, bool adaptive_frame_pacing_enabled);
void android_chiaki_video_decoder_fini(AndroidChiakiVideoDecoder *decoder);
/** HEVC decoder experiments (Debug switches), read when a decoder is configured: bit 0 = low-latency mode for HEVC
 *  too, bit 1 = no max-width / max-height keys for HEVC. */
#define ANDROID_VIDEO_DECODER_HEVC_LOW_LATENCY 0x1
#define ANDROID_VIDEO_DECODER_HEVC_NO_MAX_SIZE 0x2
/** bit 2 = lowest latency: the vsync pacer holds 1 decoded frame instead of 2-3 (less smoothing on Wi-Fi) */
#define ANDROID_VIDEO_DECODER_LOWEST_LATENCY 0x4
/** bit 3 = the sound holds less too (audio-output.cpp): Remote Play's low latency mode sets it with bit 2 */
#define ANDROID_AUDIO_LOW_LATENCY 0x8
void android_chiaki_video_decoder_set_options(int flags);
void android_chiaki_video_decoder_set_surface(AndroidChiakiVideoDecoder *decoder, JNIEnv *env, jobject surface);
bool android_chiaki_video_decoder_video_sample(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user);

#endif
