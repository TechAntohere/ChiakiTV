// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "audio-output.h"

#include "circular-buf.hpp"

#include <chiaki/log.h>
#include <chiaki/thread.h>
#include <chiaki/opusdecoder.h>

#include <oboe/Oboe.h>

#include <atomic>
#include <chrono>
#include <mutex>
#include <set>
#include <thread>
#include <vector>

#define BUFFER_CHUNK_SIZE 1024
#define BUFFER_CHUNKS_COUNT 32

using AudioBuffer = CircularBuffer<BUFFER_CHUNKS_COUNT, BUFFER_CHUNK_SIZE>;
// 5.1 / 7.1: 4x the bytes, so the same ~170 ms of headroom before the newest audio is dropped (a bigger buffer
// would let a burst become standing latency: nothing drains it faster than real time)
using SurroundAudioBuffer = CircularBuffer<BUFFER_CHUNKS_COUNT * 4, BUFFER_CHUNK_SIZE>;

// The new device may not be ready the moment the old one goes (an HDMI mode switch takes a moment)
#define AUDIO_REOPEN_TRIES 3
#define AUDIO_REOPEN_RETRY_MS 200

class AudioOutput;

// Oboe calls the error callbacks on a thread of its own, which can run while the session opens or frees its output.
// Process-wide, not in AudioOutput: a callback must be able to find out its output was already freed.
static std::mutex audio_output_mutex;
static std::set<const void *> live_audio_callbacks;

class AudioOutputCallback: public oboe::AudioStreamCallback
{
private:
	AudioOutput *audio_output;

public:
	AudioOutputCallback(AudioOutput *audio_output) : audio_output(audio_output) {}
	oboe::DataCallbackResult onAudioReady(oboe::AudioStream *stream, void *audioData, int32_t numFrames) override;
	void onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error) override;
	void onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error) override;
};

struct AudioOutput
{
	ChiakiLog *log;
	oboe::ManagedStream stream;
	AudioOutputCallback stream_callback;
	AudioBuffer buf;
	SurroundAudioBuffer surround_buf;
	// the decoder's channels, and the stream's: 2 when a 5.1 / 7.1 stream could not be opened and is downmixed here
	uint32_t in_channels = 2;
	std::atomic<uint32_t> out_channels{2};
	uint32_t rate = 48000;
	std::vector<int16_t> downmix;

	bool surround() const { return out_channels > 2; }
	// bytes waiting in each buffer (the latency we add before Android's own output path), one count per buffer: after
	// a channel-count change the old buffer's leftovers are never played, and one shared count stayed too high for
	// good (every trim then cut real audio)
	std::atomic<int64_t> buffered_stereo{0};
	std::atomic<int64_t> buffered_surround{0};
	int64_t Buffered() const { return surround() ? buffered_surround.load() : buffered_stereo.load(); }
	// callback-side bookkeeping (the audio thread only)
	uint32_t check_frames = 0;
	int over_seconds = 0;
	int log_seconds = 0;
	uint32_t trims = 0;
	// what the callback measured, logged by the producer thread: no file-writing log calls on the realtime thread
	std::atomic<int32_t> report_trim_ms{-1};
	std::atomic<int32_t> report_held_ms{-1};
	std::atomic<int32_t> report_android_ms{-1};
	std::atomic<int32_t> report_buffer_frames{0};
	std::atomic<int32_t> report_burst_frames{0};
	size_t Push(uint8_t *data, size_t size)
	{
		if(surround()) { size_t n = surround_buf.Push(data, size); buffered_surround += (int64_t)n; return n; }
		size_t n = buf.Push(data, size); buffered_stereo += (int64_t)n; return n;
	}
	size_t Pop(uint8_t *data, size_t size)
	{
		if(surround()) { size_t n = surround_buf.Pop(data, size); buffered_surround -= (int64_t)n; return n; }
		size_t n = buf.Pop(data, size); buffered_stereo -= (int64_t)n; return n;
	}

	AudioOutput() : stream_callback(this) {}
};

static bool android_chiaki_audio_output_open(AudioOutput *ao, uint32_t channels, uint32_t rate,
		oboe::PerformanceMode performance_mode)
{
	oboe::AudioStreamBuilder builder;
	builder.setPerformanceMode(performance_mode)
		->setSharingMode(oboe::SharingMode::Shared)
		->setUsage(oboe::Usage::Game)
		->setContentType(oboe::ContentType::Music)
		->setFormat(oboe::AudioFormat::I16)
		->setChannelCount(channels)
		->setSampleRate(rate)
		->setCallback(&ao->stream_callback);

	auto result = builder.openManagedStream(ao->stream);
	if(result != oboe::Result::OK || !ao->stream)
	{
		CHIAKI_LOGE(ao->log, "Audio Output failed to open Oboe stream (%s): %s",
				oboe::convertToText(performance_mode), oboe::convertToText(result));
		ao->stream = nullptr;
		return false;
	}

	result = ao->stream->start();
	if(result != oboe::Result::OK)
	{
		CHIAKI_LOGE(ao->log, "Audio Output failed to start Oboe stream (%s): %s",
				oboe::convertToText(performance_mode), oboe::convertToText(result));
		ao->stream = nullptr;
		return false;
	}

	CHIAKI_LOGI(ao->log, "Audio Output opened and started shared Oboe stream (%s)",
			oboe::convertToText(performance_mode));
	return true;
}

/** Open for the decoder's channels and rate, falling back to a stereo downmix / the normal path. Call with the mutex held. */
static void android_chiaki_audio_output_start(AudioOutput *ao)
{
	uint32_t channels = ao->in_channels;
	uint32_t rate = ao->rate;
	ao->out_channels = channels;
	if(channels > 2)
	{
		// 5.1 / 7.1 to HDMI: no low-latency (fast mixer) flag, which keeps a track on the stereo mixer; a
		// multichannel output (or the platform's own downmix on a stereo device) needs the normal path
		if(android_chiaki_audio_output_open(ao, channels, rate, oboe::PerformanceMode::None))
		{
			CHIAKI_LOGI(ao->log, "Audio Output playing %u channels", (unsigned)channels);
			return;
		}
		CHIAKI_LOGW(ao->log, "Audio Output could not open %u channels, downmixing to stereo", (unsigned)channels);
		ao->out_channels = 2;
		channels = 2;
	}
	if(!android_chiaki_audio_output_open(ao, channels, rate, oboe::PerformanceMode::LowLatency))
	{
		CHIAKI_LOGW(ao->log, "Audio Output retrying without low-latency mode");
		android_chiaki_audio_output_open(ao, channels, rate, oboe::PerformanceMode::None);
	}
}

static std::atomic<bool> audio_low_latency{false};

extern "C" void android_chiaki_audio_output_set_low_latency(bool enabled)
{
	audio_low_latency = enabled;
}

extern "C" void *android_chiaki_audio_output_new(ChiakiLog *log)
{
	auto r = new AudioOutput();
	r->log = log;
	std::lock_guard<std::mutex> lock(audio_output_mutex);
	live_audio_callbacks.insert(&r->stream_callback);
	return r;
}

extern "C" void android_chiaki_audio_output_free(void *audio_output)
{
	if(!audio_output)
		return;
	auto ao = reinterpret_cast<AudioOutput *>(audio_output);
	{
		std::lock_guard<std::mutex> lock(audio_output_mutex);
		live_audio_callbacks.erase(&ao->stream_callback);
		ao->stream = nullptr;
	}
	delete ao;
}

extern "C" void android_chiaki_audio_output_settings(uint32_t channels, uint32_t rate, void *audio_output)
{
	auto ao = reinterpret_cast<AudioOutput *>(audio_output);
	std::lock_guard<std::mutex> lock(audio_output_mutex);
	ao->stream = nullptr;
	ao->in_channels = channels;
	ao->rate = rate;
	android_chiaki_audio_output_start(ao);
}

extern "C" void android_chiaki_audio_output_frame(int16_t *buf, size_t samples_count, void *audio_output)
{
	auto ao = reinterpret_cast<AudioOutput *>(audio_output);

	if(ao->in_channels > 2 && ao->out_channels == 2)
	{
		size_t frames = samples_count / ao->in_channels;
		ao->downmix.assign(buf, buf + frames * ao->in_channels);
		chiaki_audio_downmix_to_stereo(ao->downmix.data(), ao->in_channels, frames);
		buf = ao->downmix.data();
		samples_count = frames * 2;
	}

	size_t buf_size = samples_count * sizeof(int16_t);
	size_t pushed = ao->Push(reinterpret_cast<uint8_t *>(buf), buf_size);
	if(pushed < buf_size)
		CHIAKI_LOGW(ao->log, "Audio Output Buffer Overflow!");

	// the callback's measurements, logged here (this thread may write the log file, the audio callback must not)
	int32_t trimmed = ao->report_trim_ms.exchange(-1);
	if(trimmed >= 0)
		CHIAKI_LOGI(ao->log, "Audio Output: %d ms held for 2 s, trimmed", (int)trimmed);
	int32_t held = ao->report_held_ms.exchange(-1);
	if(held >= 0)
	{
		int32_t android_ms = ao->report_android_ms.load();
		if(android_ms >= 0)
			CHIAKI_LOGI(ao->log, "Audio Output latency: ours %d ms, Android output %d ms (buffer %d frames, burst %d)",
					(int)held, (int)android_ms, (int)ao->report_buffer_frames.load(), (int)ao->report_burst_frames.load());
		else
			CHIAKI_LOGI(ao->log, "Audio Output latency: ours %d ms, Android output ? ms (buffer %d frames, burst %d)",
					(int)held, (int)ao->report_buffer_frames.load(), (int)ao->report_burst_frames.load());
	}
}

oboe::DataCallbackResult AudioOutputCallback::onAudioReady(oboe::AudioStream *stream, void *audio_data, int32_t num_frames)
{
	if(stream->getFormat() != oboe::AudioFormat::I16)
	{
		CHIAKI_LOGE(audio_output->log, "Oboe stream has invalid format in callback");
		return oboe::DataCallbackResult::Stop;
	}

	int32_t bytes_per_frame = stream->getBytesPerFrame();
	size_t buf_size_requested = static_cast<size_t>(bytes_per_frame * num_frames);
	auto buf = reinterpret_cast<uint8_t *>(audio_data);

	size_t buf_size_delivered = audio_output->Pop(buf, buf_size_requested);
	//CHIAKI_LOGW(audio_output->log, "Delivered %llu", (unsigned long long)buf_size_delivered);

	// Once a second: a burst from the network parks audio here that never drains (nothing plays faster than real
	// time), and on Bluetooth that sits on top of the headphones' own delay. Held over TRIM_ABOVE_MS for 2 s: the
	// oldest goes, down to TRIM_TO_MS. Every 5 s the log says what we hold and what Android's output path adds.
	AudioOutput *ao = audio_output;
	int32_t out_rate = stream->getSampleRate() > 0 ? stream->getSampleRate() : 48000;
	ao->check_frames += (uint32_t)num_frames;
	if(ao->check_frames >= (uint32_t)out_rate)
	{
		ao->check_frames = 0;
		const int64_t bytes_per_ms = (int64_t)bytes_per_frame * out_rate / 1000;
		int64_t held_ms = bytes_per_ms > 0 ? ao->Buffered() / bytes_per_ms : 0;
		// it normally holds 25-50 ms (Wi-Fi jitter needs that much cushion): trimmed only when it stays above 60
		// (low latency mode: above 40, down to 20)
		const bool low = audio_low_latency;
		const int64_t TRIM_ABOVE_MS = low ? 40 : 60, TRIM_TO_MS = low ? 20 : 30;
		ao->over_seconds = held_ms > TRIM_ABOVE_MS ? ao->over_seconds + 1 : 0;
		if(ao->over_seconds >= 2)
		{
			int64_t drop = (held_ms - TRIM_TO_MS) * bytes_per_ms;
			drop -= drop % bytes_per_frame;
			uint8_t scratch[BUFFER_CHUNK_SIZE];
			while(drop > 0)
			{
				size_t n = ao->Pop(scratch, (size_t)(drop < (int64_t)sizeof(scratch) ? drop : (int64_t)sizeof(scratch)));
				if(n == 0) break;
				drop -= (int64_t)n;
			}
			ao->over_seconds = 0;
			ao->trims++;
			ao->report_trim_ms.store((int32_t)held_ms);
		}
		if(++ao->log_seconds >= 5)
		{
			ao->log_seconds = 0;
			auto lat = stream->calculateLatencyMillis();
			ao->report_android_ms.store(lat ? (int32_t)lat.value() : -1);
			ao->report_buffer_frames.store(stream->getBufferSizeInFrames());
			ao->report_burst_frames.store(stream->getFramesPerBurst());
			ao->report_held_ms.store((int32_t)held_ms);
		}
	}

	if(buf_size_delivered < buf_size_requested)
	{
		CHIAKI_LOGV(audio_output->log, "Audio Output Buffer Underflow!");
		memset(buf + buf_size_delivered, 0, buf_size_requested - buf_size_delivered);
	}

	return oboe::DataCallbackResult::Continue;
}

void AudioOutputCallback::onErrorBeforeClose(oboe::AudioStream *stream, oboe::Result error)
{
	std::lock_guard<std::mutex> lock(audio_output_mutex);
	if(!live_audio_callbacks.count(this))
		return;
	CHIAKI_LOGE(audio_output->log, "Oboe reported error before close: %s", oboe::convertToText(error));
}

void AudioOutputCallback::onErrorAfterClose(oboe::AudioStream *stream, oboe::Result error)
{
	std::lock_guard<std::mutex> lock(audio_output_mutex);
	if(!live_audio_callbacks.count(this))
		return;
	AudioOutput *ao = audio_output;
	CHIAKI_LOGE(ao->log, "Oboe reported error after close: %s", oboe::convertToText(error));

	// The audio device changed under the stream (HDMI mode switch, headphones or a soundbar coming or going) and Oboe
	// closed it. Nothing reopened it: the game's sound stayed silent until the next stream, every packet an overflow.
	// Only this stream: the session may have replaced it already. Reopening here is what Oboe documents.
	if(error != oboe::Result::ErrorDisconnected || ao->stream.get() != stream)
		return;
	ao->stream = nullptr;
	for(int attempt = 0; attempt < AUDIO_REOPEN_TRIES; attempt++)
	{
		if(attempt > 0)
			std::this_thread::sleep_for(std::chrono::milliseconds(AUDIO_REOPEN_RETRY_MS));
		// What piled up while nothing played is stale, and kept it would be standing latency: nothing drains it faster
		// than real time. The closed stream no longer reads the buffer, so this thread is its only reader for now.
		uint8_t stale[BUFFER_CHUNK_SIZE];
		while(ao->Pop(stale, sizeof(stale)) > 0) {}
		android_chiaki_audio_output_start(ao);
		if(ao->stream)
		{
			CHIAKI_LOGI(ao->log, "Audio Output reopened after its device changed");
			return;
		}
	}
	CHIAKI_LOGE(ao->log, "Audio Output could not reopen after its device changed");
}
