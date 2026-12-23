// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <chiaki/audio.h>

#ifdef _WIN32
#include <winsock2.h>
#else
#include <netinet/in.h>
#endif

#ifdef __SWITCH__
#include <arpa/inet.h>
#endif

void chiaki_audio_header_load(ChiakiAudioHeader *audio_header, const uint8_t *buf)
{
	audio_header->channels = buf[0];
	audio_header->bits = buf[1];
	audio_header->rate = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 2)));
	audio_header->frame_size = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 6)));
	audio_header->unknown = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 0xa)));
}

void chiaki_audio_header_save(ChiakiAudioHeader *audio_header, uint8_t *buf)
{
	/*
	 * BUG FIX: these were swapped relative to chiaki_audio_header_load() above,
	 * which reads buf[0] as channels and buf[1] as bits. The load order is the
	 * correct one -- verified against a real console header captured on the
	 * wire: 02 10 0000bb80 000001e0 00000001 = channels 2, bits 16, 48000 Hz,
	 * frame 480.
	 *
	 * Every audio header this client SENT was therefore byte-swapped: a
	 * 2ch/16-bit header went out as channels=16, bits=2. That silently corrupted
	 * stream_connection_request_pad_channels() (the pad-lane request, which asked
	 * for 1ch/16-bit and transmitted channels=16/bits=1) and the mic capability
	 * header in stream_connection_enable_microphone(). Any experiment that sent
	 * an audio header before this fix must be re-run.
	 */
	buf[0] = audio_header->channels;
	buf[1] = audio_header->bits;
	*((chiaki_unaligned_uint32_t *)(buf + 2)) = htonl(audio_header->rate);
	*((chiaki_unaligned_uint32_t *)(buf + 6)) = htonl(audio_header->frame_size);
	*((chiaki_unaligned_uint32_t *)(buf + 0xa)) = htonl(audio_header->unknown);
}

void chiaki_audio_header_set(ChiakiAudioHeader * audio_header, uint8_t channels, uint8_t bits, uint32_t rate, uint32_t frame_size)
{
	audio_header->channels = channels;
	audio_header->bits = bits;
	audio_header->rate = rate;
	audio_header->frame_size = frame_size;
	audio_header->unknown = 1;
}
