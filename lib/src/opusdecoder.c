// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <chiaki/config.h>
#if CHIAKI_LIB_ENABLE_OPUS

#include <chiaki/opusdecoder.h>

#include <opus/opus.h>
#include <opus/opus_multistream.h>

#include <stdbool.h>
#include <string.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

static void chiaki_opus_decoder_header(ChiakiAudioHeader *header, void *user);
static void chiaki_opus_decoder_frame(uint8_t *buf, size_t buf_size, void *user);

/* Sony's PS5 Remote Play client decodes without Opus phase inversion; with it, intensity-stereo frames sound hollow
 * or metallic once channels are mixed down (the downmix to stereo below, mono speakers, soundbar modes). */
#ifdef OPUS_SET_PHASE_INVERSION_DISABLED_REQUEST
#define CHIAKI_OPUS_NO_PHASE_INVERSION(ctl, dec) ctl(dec, OPUS_SET_PHASE_INVERSION_DISABLED(1))
#else
#define CHIAKI_OPUS_NO_PHASE_INVERSION(ctl, dec) ((void)0)
#endif

/*
 * Candidate Opus stream layouts for a given channel count, most likely first.
 *
 * Constraint: channels = coupled*2 + (streams - coupled), i.e.
 *             streams = channels - coupled.
 * So the only free parameter is how many streams are coupled (stereo pairs).
 *
 * Index 0 is the layout the PS5 encoder ACTUALLY uses, read out of
 * remoteplay_server's multistream encoder setup (PS5_PROGRESS.md section
 * 44.4): identity mapping and
 *
 *     6 ch  (5.1)    4 streams, 2 coupled   (L/R, Ls/Rs coupled; C, LFE mono)
 *     8 ch  (7.1)    5 streams, 3 coupled
 *    12 ch  (7.1.4)  7 streams, 5 coupled
 *
 * i.e. NOT all-coupled, which is what the old first guess assumed (12 -> 6/6)
 * and why every 12-channel session burned through the fail limit before
 * landing on a working layout, if it ever did. The remaining candidates keep
 * the self-calibrating search as a fallback for any other width.
 */
static void chiaki_opus_ms_layout(unsigned channels, int idx, int *streams, int *coupled)
{
	int max_coupled = (int)channels / 2;
	int order[16];
	int n = 0;
	int fw_coupled = -1;
	switch(channels)
	{
		case 6:  fw_coupled = 2; break;
		case 8:  fw_coupled = 3; break;
		case 12: fw_coupled = 5; break;
		default: break;
	}
	if(fw_coupled >= 0)
		order[n++] = fw_coupled;       /* firmware-exact layout */
	if(fw_coupled != max_coupled)
		order[n++] = max_coupled;      /* all coupled */
	if(fw_coupled != 0)
		order[n++] = 0;                /* all mono */
	for(int c = max_coupled - 1; c > 0 && n < 16; c--)
		if(c != fw_coupled)
			order[n++] = c;
	if(idx < 0) idx = 0;
	if(idx >= n) idx = n - 1;
	*coupled = order[idx];
	*streams = (int)channels - *coupled;
}

/*
 * Channel mixing. The PS5 sends L, R, C, LFE, then the sides, the rears and the four heights (libchiaki-core
 * 6043c611: assuming any other order played front right from the centre). Android wants 5.1 as FL FR FC LFE BL BR
 * and 7.1 as FL FR FC LFE BL BR SL SR. Routing follows libchiaki-core's AudioOutputLayout: a 5.1 output plays the
 * sides and rears from its surround pair, heights fold onto the speaker below them, and stereo keeps the centre and
 * surrounds at -3 dB instead of dropping them.
 */
enum { POS_FL, POS_FR, POS_FC, POS_LFE, POS_SL, POS_SR, POS_BL, POS_BR, POS_TFL, POS_TFR, POS_TBL, POS_TBR };
static const uint8_t ps5_order[12] = { POS_FL, POS_FR, POS_FC, POS_LFE, POS_SL, POS_SR, POS_BL, POS_BR,
	POS_TFL, POS_TFR, POS_TBL, POS_TBR };
static const uint8_t android_order_6[6] = { POS_FL, POS_FR, POS_FC, POS_LFE, POS_BL, POS_BR };
static const uint8_t android_order_8[8] = { POS_FL, POS_FR, POS_FC, POS_LFE, POS_BL, POS_BR, POS_SL, POS_SR };

#define MIX_HALF_POWER 0.70710678f
/* Unity: a PS5's surround beds carry the game's stereo in front L/R and silence elsewhere (a trim would only make
 * cloud quieter); a real surround mix that clips is clamped in mix_apply. */
#define MIX_STEREO_TRIM 1.0f

/* Adds [position]'s contribution to output layout [out_channels] (2, 6 or 8) into column [in] of [mix]. */
static void mix_route(float mix[8][12], unsigned in, uint8_t position, unsigned out_channels)
{
	const bool height = position >= POS_TFL;
	const float g = height ? MIX_HALF_POWER : 1.0f;
	if(out_channels == 2)
	{
		const float t = MIX_STEREO_TRIM;
		switch(position)
		{
			case POS_FL: mix[0][in] += t; break;
			case POS_FR: mix[1][in] += t; break;
			case POS_FC: mix[0][in] += t * MIX_HALF_POWER; mix[1][in] += t * MIX_HALF_POWER; break;
			case POS_LFE: break;
			case POS_SL: case POS_BL: case POS_TFL: case POS_TBL: mix[0][in] += t * MIX_HALF_POWER; break;
			default: mix[1][in] += t * MIX_HALF_POWER; break;
		}
		return;
	}
	int out;
	switch(position)
	{
		case POS_FL: case POS_TFL: out = 0; break;
		case POS_FR: case POS_TFR: out = 1; break;
		case POS_FC: out = 2; break;
		case POS_LFE: out = 3; break;
		case POS_BL: case POS_TBL: out = 4; break;
		case POS_BR: case POS_TBR: out = 5; break;
		case POS_SL: out = out_channels == 8 ? 6 : 4; break;
		case POS_SR: out = out_channels == 8 ? 7 : 5; break;
		default: return;
	}
	mix[out][in] += g;
}

/* In place: [frames] frames of [in_channels] become frames of [out_channels]; out <= in, and each input frame is
 * read whole before its output frame is written, so the forward pass never overwrites unread samples. */
static void mix_apply(float mix[8][12], int16_t *buf, unsigned in_channels, unsigned out_channels, size_t frames)
{
	int16_t frame[12];
	for(size_t i = 0; i < frames; i++)
	{
		memcpy(frame, buf + i * in_channels, in_channels * sizeof(int16_t));
		for(unsigned o = 0; o < out_channels; o++)
		{
			float acc = 0.0f;
			for(unsigned c = 0; c < in_channels; c++)
				acc += mix[o][c] * frame[c];
			if(acc > 32767.0f) acc = 32767.0f;
			else if(acc < -32768.0f) acc = -32768.0f;
			buf[i * out_channels + o] = (int16_t)lrintf(acc);
		}
	}
}

CHIAKI_EXPORT void chiaki_audio_downmix_to_stereo(int16_t *buf, unsigned channels, size_t frames)
{
	const uint8_t *order = channels == 6 ? android_order_6 : channels == 8 ? android_order_8 : NULL;
	if(!order)
		return;
	float mix[8][12] = { { 0 } };
	for(unsigned c = 0; c < channels; c++)
		mix_route(mix, c, order[c], 2);
	mix_apply(mix, buf, channels, 2, frames);
}

#define CHIAKI_OPUS_MS_LAYOUTS 8
/* Frames to tolerate before concluding a layout is wrong. Opus reports
 * "corrupted stream" immediately, so this only needs to survive a few genuinely
 * damaged packets. */
#define CHIAKI_OPUS_MS_FAIL_LIMIT 25

CHIAKI_EXPORT void chiaki_opus_decoder_init(ChiakiOpusDecoder *decoder, ChiakiLog *log)
{
	decoder->log = log;
	decoder->opus_decoder = NULL;
	decoder->opus_ms_decoder = NULL;
	decoder->ms_layout_idx = 0;
	decoder->ms_fail_count = 0;
	memset(&decoder->audio_header, 0, sizeof(decoder->audio_header));

	decoder->pcm_buf = NULL;
	decoder->pcm_buf_size = 0;
	decoder->max_output_channels = 2;
	decoder->output_channels = 0;
	memset(decoder->mix, 0, sizeof(decoder->mix));

	decoder->cb_user = NULL;
	decoder->settings_cb = NULL;
	decoder->frame_cb = NULL;
}

CHIAKI_EXPORT void chiaki_opus_decoder_fini(ChiakiOpusDecoder *decoder)
{
	free(decoder->pcm_buf);
	if(decoder->opus_decoder)
		opus_decoder_destroy(decoder->opus_decoder);
	if(decoder->opus_ms_decoder)
		opus_multistream_decoder_destroy(decoder->opus_ms_decoder);
}

CHIAKI_EXPORT void chiaki_opus_decoder_get_sink(ChiakiOpusDecoder *decoder, ChiakiAudioSink *sink)
{
	sink->user = decoder;
	sink->header_cb = chiaki_opus_decoder_header;
	sink->frame_cb = chiaki_opus_decoder_frame;
}

static void chiaki_opus_decoder_header(ChiakiAudioHeader *header, void *user)
{
	ChiakiOpusDecoder *decoder = user;
	memcpy(&decoder->audio_header, header, sizeof(decoder->audio_header));

	/* the layout this stream plays on: as sent up to 2 channels, else the player's 7.1 / 5.1 / stereo */
	const unsigned in_channels = header->channels;
	const unsigned max_out = decoder->max_output_channels;
	if(in_channels <= 2 || in_channels > 12)
		decoder->output_channels = in_channels;
	else if(in_channels >= 8 && max_out >= 8)
		decoder->output_channels = 8;
	else if(max_out >= 6)
		decoder->output_channels = 6;
	else
		decoder->output_channels = 2;
	memset(decoder->mix, 0, sizeof(decoder->mix));
	if(in_channels > 2 && in_channels <= 12)
	{
		for(unsigned c = 0; c < in_channels; c++)
			mix_route(decoder->mix, c, ps5_order[c], decoder->output_channels);
		CHIAKI_LOGI(decoder->log, "ChiakiOpusDecoder: %u-channel stream plays as %u channels",
			in_channels, (unsigned)decoder->output_channels);
	}

	if(decoder->opus_decoder)
	{
		opus_decoder_destroy(decoder->opus_decoder);
		decoder->opus_decoder = NULL;
	}
	if(decoder->opus_ms_decoder)
	{
		opus_multistream_decoder_destroy(decoder->opus_ms_decoder);
		decoder->opus_ms_decoder = NULL;
	}

	int error = OPUS_OK;
	if(header->channels > 2)
	{
		/*
		 * MULTISTREAM PATH.
		 *
		 * The audio header carries only channels/bits/rate/frame_size -- there
		 * is no Opus channel mapping table on the wire. The layout comes from
		 * the console firmware (see chiaki_opus_ms_layout): 6ch=4/2, 8ch=5/3,
		 * 12ch=7/5 with identity mapping. A wrong layout fails cleanly (logged)
		 * rather than producing noise, because opus validates the stream/
		 * coupled counts against the packet contents, and the frame path then
		 * walks the remaining candidates.
		 */
		decoder->ms_layout_idx = 0;
		decoder->ms_fail_count = 0;
		int streams = 0, coupled = 0;
		unsigned char mapping[255];
		for(int i = 0; i < header->channels && i < 255; i++)
			mapping[i] = (unsigned char)i;
		chiaki_opus_ms_layout(header->channels, decoder->ms_layout_idx, &streams, &coupled);

		decoder->opus_ms_decoder = opus_multistream_decoder_create(
			header->rate, header->channels, streams, coupled, mapping, &error);

		if(error != OPUS_OK || !decoder->opus_ms_decoder)
		{
			CHIAKI_LOGE(decoder->log,
				"ChiakiOpusDecoder multistream init FAILED for %u channels (streams=%d coupled=%d): %s",
				(unsigned)header->channels, streams, coupled, opus_strerror(error));
			decoder->opus_ms_decoder = NULL;
			return;
		}
		CHIAKI_OPUS_NO_PHASE_INVERSION(opus_multistream_decoder_ctl, decoder->opus_ms_decoder);
		CHIAKI_LOGI(decoder->log,
			"ChiakiOpusDecoder MULTISTREAM initialized: %u channels, %d streams, %d coupled, rate=%u frame=%u",
			(unsigned)header->channels, streams, coupled,
			(unsigned)header->rate, (unsigned)header->frame_size);
	}
	else
	{
		decoder->opus_decoder = opus_decoder_create(header->rate, header->channels, &error);
		if(error != OPUS_OK)
		{
			CHIAKI_LOGE(decoder->log, "ChiakiOpusDecoder failed to initialize opus decoder: %s", opus_strerror(error));
			decoder->opus_decoder = NULL;
			return;
		}
		CHIAKI_OPUS_NO_PHASE_INVERSION(opus_decoder_ctl, decoder->opus_decoder);
		CHIAKI_LOGI(decoder->log, "ChiakiOpusDecoder initialized (%u ch)", (unsigned)header->channels);
	}

	size_t pcm_buf_size_required = chiaki_audio_header_frame_buf_size(header);
	int16_t *pcm_buf_old = decoder->pcm_buf;
	if(!decoder->pcm_buf || decoder->pcm_buf_size != pcm_buf_size_required)
		decoder->pcm_buf = realloc(decoder->pcm_buf, pcm_buf_size_required);

	if(!decoder->pcm_buf)
	{
		free(pcm_buf_old);
		CHIAKI_LOGE(decoder->log, "ChiakiOpusDecoder failed to alloc pcm buffer");
		opus_decoder_destroy(decoder->opus_decoder);
		decoder->opus_decoder = NULL;
		decoder->pcm_buf_size = 0;
		return;
	}

	decoder->pcm_buf_size = pcm_buf_size_required;

	if(decoder->settings_cb)
	{
		/* The player gets the mixed layout, not the stream's: passing the negotiated cloud width here made a
		 * 12-channel, 10 ms frame look like 60 ms of stereo PCM to the output, which caused the characteristic
		 * stutter/backlog. chiaki_opus_decoder_frame() mixes every frame onto output_channels. */
		decoder->settings_cb(decoder->output_channels, header->rate, decoder->cb_user);
	}
}

static void chiaki_opus_decoder_frame(uint8_t *buf, size_t buf_size, void *user)
{
	ChiakiOpusDecoder *decoder = user;
	if(!decoder->opus_decoder && !decoder->opus_ms_decoder)
	{
		CHIAKI_LOGE(decoder->log, "Received audio frame, but opus decoder is not initialized");
		return;
	}

	/* buf == NULL: the audio receiver saw this frame go missing. Opus packet-loss concealment
	 * synthesises a plausible continuation from the decoder state instead of leaving a hole. */
	bool conceal = !buf || !buf_size;
	if(conceal)
	{
		buf = NULL;
		buf_size = 0;
	}

	int r;
	if(decoder->opus_ms_decoder)
		r = opus_multistream_decode(decoder->opus_ms_decoder, buf, (opus_int32)buf_size,
			decoder->pcm_buf, decoder->audio_header.frame_size, 0);
	else
		r = opus_decode(decoder->opus_decoder, buf, (opus_int32)buf_size,
			decoder->pcm_buf, decoder->audio_header.frame_size, 0);

	if(r < 1 && conceal)
		return;   // nothing to conceal from yet: not a stream/layout failure
	if(r < 1)
	{
		/*
		 * Self-calibrate the multistream layout. A wrong stream/coupled split
		 * builds fine and then fails EVERY frame with "corrupted stream", so
		 * sustained failure is the signal to try the next candidate rather than
		 * to give up. Without this the only alternative is a rebuild per guess.
		 */
		if(decoder->opus_ms_decoder && ++decoder->ms_fail_count >= CHIAKI_OPUS_MS_FAIL_LIMIT)
		{
			decoder->ms_fail_count = 0;
			decoder->ms_layout_idx++;
			if(decoder->ms_layout_idx >= CHIAKI_OPUS_MS_LAYOUTS)
			{
				CHIAKI_LOGE(decoder->log,
					"ChiakiOpusDecoder: exhausted all multistream layouts for %u channels; giving up",
					(unsigned)decoder->audio_header.channels);
				opus_multistream_decoder_destroy(decoder->opus_ms_decoder);
				decoder->opus_ms_decoder = NULL;
				return;
			}
			int streams = 0, coupled = 0;
			chiaki_opus_ms_layout(decoder->audio_header.channels, decoder->ms_layout_idx, &streams, &coupled);
			unsigned char mapping[255];
			for(unsigned i = 0; i < decoder->audio_header.channels && i < 255; i++)
				mapping[i] = (unsigned char)i;
			opus_multistream_decoder_destroy(decoder->opus_ms_decoder);
			int err2 = OPUS_OK;
			decoder->opus_ms_decoder = opus_multistream_decoder_create(
				decoder->audio_header.rate, decoder->audio_header.channels,
				streams, coupled, mapping, &err2);
			CHIAKI_LOGI(decoder->log,
				"ChiakiOpusDecoder: retrying multistream layout #%d -- streams=%d coupled=%d (%s)",
				decoder->ms_layout_idx, streams, coupled, opus_strerror(err2));
			if(err2 != OPUS_OK)
				decoder->opus_ms_decoder = NULL;
			else
				CHIAKI_OPUS_NO_PHASE_INVERSION(opus_multistream_decoder_ctl, decoder->opus_ms_decoder);
		}
		else if(!decoder->opus_ms_decoder)
			CHIAKI_LOGW(decoder->log, "Decoding audio frame with opus failed: %s", opus_strerror(r));
		return;
	}

	if(decoder->opus_ms_decoder && decoder->ms_fail_count)
	{
		int streams = 0, coupled = 0;
		chiaki_opus_ms_layout(decoder->audio_header.channels, decoder->ms_layout_idx, &streams, &coupled);
		CHIAKI_LOGI(decoder->log,
			"ChiakiOpusDecoder: multistream layout #%d WORKS -- streams=%d coupled=%d",
			decoder->ms_layout_idx, streams, coupled);
		decoder->ms_fail_count = 0;
	}

	/*
	 * PER-CHANNEL LEVEL METER (multichannel only).
	 *
	 * The reason the multistream path exists at all: if a cloud client is not
	 * granted the pad-speaker lanes (types 6-9), the virtual console has to put
	 * that game audio SOMEWHERE, and folding it into the main bed is the obvious
	 * choice -- otherwise those sounds would be silently lost. We have never
	 * decoded the 12ch bed, so nobody has looked.
	 *
	 * In a 7.1.4 layout the first 8 are the bed + LFE and the last 4 are the
	 * height channels. A channel carrying pad audio instead would stand out:
	 * mostly silent, then bursts, uncorrelated with the others.
	 */
	unsigned ch = decoder->audio_header.channels;
	if(ch > 2)
	{
		static uint32_t meter_frames;
		static double meter_acc[16];
		if(ch > 16) ch = 16;
		for(unsigned c = 0; c < ch; c++)
		{
			double acc = 0.0;
			for(int i = 0; i < r; i++)
			{
				double v = decoder->pcm_buf[(size_t)i * decoder->audio_header.channels + c] / 32768.0;
				acc += v * v;
			}
			meter_acc[c] += acc / (r > 0 ? r : 1);
		}
		/* ~1 s at 10 ms frames */
		if(++meter_frames >= 100)
		{
			char line[256];
			int off = 0;
			for(unsigned c = 0; c < ch && off < (int)sizeof(line) - 12; c++)
			{
				double rms = sqrt(meter_acc[c] / meter_frames);
				double db = rms > 1e-9 ? 20.0 * log10(rms) : -99.0;
				off += snprintf(line + off, sizeof(line) - off, "%s%.0f", c ? " " : "", db);
			}
			CHIAKI_LOGI(decoder->log, "MULTICH dBFS per channel [%u]: %s", (unsigned)decoder->audio_header.channels, line);
			memset(meter_acc, 0, sizeof(meter_acc));
			meter_frames = 0;
		}
	}

	/* A 6/8/12-channel bed onto the player's layout (see mix_route). Stereo used to keep only the front L/R pair,
	 * which dropped the centre - where game dialogue lives - and every surround channel. */
	const unsigned input_channels = decoder->audio_header.channels;
	if(input_channels > 2 && input_channels <= 12)
		mix_apply(decoder->mix, decoder->pcm_buf, input_channels, decoder->output_channels, (size_t)r);

	if(decoder->frame_cb)
		decoder->frame_cb(decoder->pcm_buf, (size_t)r * decoder->output_channels, decoder->cb_user);
}

#endif
