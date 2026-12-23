// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_OPUSDECODER_H
#define CHIAKI_OPUSDECODER_H

#include <chiaki/config.h>
#if CHIAKI_LIB_ENABLE_OPUS

#include "audioreceiver.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*ChiakiOpusDecoderSettingsCallback)(uint32_t channels, uint32_t rate, void *user);
typedef void (*ChiakiOpusDecoderFrameCallback)(int16_t *buf, size_t samples_count, void *user);

typedef struct chiaki_opus_decoder_t
{
	ChiakiLog *log;
	struct OpusDecoder *opus_decoder;
	/*
	 * opus_decoder_create() accepts 1 or 2 channels ONLY. A PS Cloud session
	 * asked for "7.1.4" advertises a 12-channel bed, so the plain decoder fails
	 * with "invalid argument" and every frame is dropped -- measured: no cloud
	 * audio at all in 12ch mode. Anything above 2 channels goes through the
	 * multistream decoder instead.
	 */
	struct OpusMSDecoder *opus_ms_decoder;
	/*
	 * The Opus stream layout is NOT on the wire -- the audio header carries only
	 * channels/bits/rate/frame_size. opus_multistream_decoder_create() validates
	 * the stream/coupled counts but not the content, so a wrong layout builds
	 * happily and then fails every frame with "corrupted stream". These track a
	 * self-calibrating search over the valid layouts.
	 */
	int ms_layout_idx;
	uint32_t ms_fail_count;
	ChiakiAudioHeader audio_header;
	int16_t *pcm_buf;
	size_t pcm_buf_size;
	/*
	 * Surround: the most channels the player can take (2 by default; 6 = 5.1, 8 = 7.1). A 6/8/12-channel stream is
	 * mixed onto that layout in Android's channel order (FL FR FC LFE BL BR [SL SR]); output_channels is what
	 * settings_cb / frame_cb get. mix is the output x input gain matrix for the current stream.
	 */
	uint32_t max_output_channels;
	uint32_t output_channels;
	float mix[8][12];

	ChiakiOpusDecoderSettingsCallback settings_cb;
	ChiakiOpusDecoderFrameCallback frame_cb;
	void *cb_user;
} ChiakiOpusDecoder;

CHIAKI_EXPORT void chiaki_opus_decoder_init(ChiakiOpusDecoder *decoder, ChiakiLog *log);
CHIAKI_EXPORT void chiaki_opus_decoder_fini(ChiakiOpusDecoder *decoder);
CHIAKI_EXPORT void chiaki_opus_decoder_get_sink(ChiakiOpusDecoder *decoder, ChiakiAudioSink *sink);

/** In place: 5.1 / 7.1 in Android's channel order (as the decoder outputs them) down to stereo, keeping centre and
 *  surrounds. For players that can only take stereo after all (the controllers' headphone jack, a stereo fallback). */
CHIAKI_EXPORT void chiaki_audio_downmix_to_stereo(int16_t *buf, unsigned channels, size_t frames);

static inline void chiaki_opus_decoder_set_cb(ChiakiOpusDecoder *decoder, ChiakiOpusDecoderSettingsCallback settings_cb, ChiakiOpusDecoderFrameCallback frame_cb, void *user)
{
	decoder->settings_cb = settings_cb;
	decoder->frame_cb = frame_cb;
	decoder->cb_user = user;
}

#ifdef __cplusplus
}
#endif

#endif

#endif // CHIAKI_OPUSDECODER_H
