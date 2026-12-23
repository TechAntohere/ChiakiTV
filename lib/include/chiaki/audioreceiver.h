// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_AUDIORECEIVER_H
#define CHIAKI_AUDIORECEIVER_H

#include "common.h"
#include "log.h"
#include "audio.h"
#include "takion.h"
#include "thread.h"
#include "packetstats.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef void (*ChiakiAudioSinkHeader)(ChiakiAudioHeader *header, void *user);
typedef void (*ChiakiAudioSinkFrame)(uint8_t *buf, size_t buf_size, void *user);

/**
 * Sink that receives Audio encoded as Opus
 */
typedef struct chiaki_audio_sink_t
{
	void *user;
	ChiakiAudioSinkHeader header_cb;
	ChiakiAudioSinkFrame frame_cb;
} ChiakiAudioSink;

typedef struct chiaki_audio_receiver_t
{
	struct chiaki_session_t *session;
	ChiakiLog *log;
	ChiakiMutex mutex;
	ChiakiSeqNum16 frame_index_prev;
	/*
	 * Per-channel sequence tracking, indexed by the raw AV channel byte.
	 *
	 * Every advertised lane (main 0, voice 1, haptic 2-5, padspk 6-9) carries
	 * its OWN frame_index sequence. A single shared cursor let whichever lane
	 * advanced first starve the others: with main at 100 fps every haptics or
	 * pad-speaker frame compared "old" and was dropped before reaching a sink
	 * (and, earlier, the reverse duplicated haptics ~3.4x on PS Cloud).
	 */
	ChiakiSeqNum16 frame_index_prev_ch[256];
	bool frame_index_seen_ch[256];
	bool frame_index_startup; // whether frame_index_prev has definitely not wrapped yet
	ChiakiPacketStats *packet_stats;
	/*
	 * PSCLOUD only: one ChiakiPSCLOUDAudioReassembler per AV channel byte,
	 * allocated lazily on first use (opaque pointers).
	 *
	 * Lanes are interleaved on the same AV stream but are independent
	 * generations with different unit sizes and totals; feeding two lanes into
	 * one reassembler makes each look like a new generation to the other, so
	 * neither ever completes. This generalises the earlier audio+haptics pair
	 * to every lane the server can grant (voice, pad speaker 6..9).
	 */
	void *pscloud_reassembler_ch[256];
	/* Delivered-frame counters per channel byte, for the once-a-second RATE log. */
	unsigned rate_cnt_ch[256];
	size_t rate_last_size_ch[256];
	uint32_t missing_frames;    // frames that never arrived, per second (all lanes)
	uint32_t concealed_frames;  // of those, filled by conceal_missing_frames()
	uint32_t recovered_frames;  // frames (any fecMode-2 lane) rebuilt from a later packet's temporal-repair units, per second
	uint64_t rate_t0_us;
	/* STREAMINFO audio_channel_type bits, used to resolve host-specific wire
	 * tags that do not directly encode their logical channel type. */
	uint32_t granted_audio_type_mask;
} ChiakiAudioReceiver;

CHIAKI_EXPORT ChiakiErrorCode chiaki_audio_receiver_init(ChiakiAudioReceiver *audio_receiver, struct chiaki_session_t *session, ChiakiPacketStats *packet_stats);
CHIAKI_EXPORT void chiaki_audio_receiver_fini(ChiakiAudioReceiver *audio_receiver);
CHIAKI_EXPORT void chiaki_audio_receiver_stream_info(ChiakiAudioReceiver *audio_receiver, ChiakiAudioHeader *audio_header);
CHIAKI_EXPORT void chiaki_audio_receiver_av_packet(ChiakiAudioReceiver *audio_receiver, ChiakiTakionAVPacket *packet);

static inline ChiakiAudioReceiver *chiaki_audio_receiver_new(struct chiaki_session_t *session, ChiakiPacketStats *packet_stats)
{
	ChiakiAudioReceiver *audio_receiver = CHIAKI_NEW(ChiakiAudioReceiver);
	if(!audio_receiver)
		return NULL;
	ChiakiErrorCode err = chiaki_audio_receiver_init(audio_receiver, session, packet_stats);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		free(audio_receiver);
		return NULL;
	}
	return audio_receiver;
}

static inline void chiaki_audio_receiver_free(ChiakiAudioReceiver *audio_receiver)
{
	if(!audio_receiver)
		return;
	chiaki_audio_receiver_fini(audio_receiver);
	free(audio_receiver);
}

#ifdef __cplusplus
}
#endif

#endif // CHIAKI_AUDIORECEIVER_H
