// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <chiaki/audioreceiver.h>
#include <chiaki/session.h>
#include <chiaki/log.h>
#include <chiaki/time.h>
#include "pscloud_audio_reassembler.h"

#include <string.h>
#include <stdlib.h>

/*
 * Lane classification.
 *
 * The AV channel byte's low nibble is the StreamInfoPayload
 * audio_channel_type: 0 main, 1 voice (mono downmix of main), 2..5 haptics
 * (one per pad), 6..9 pad speaker (one per pad). Observed bytes on a PS5 are
 * 0x20 / 0x22 / 0x11 / 0x16; on PS Cloud the haptics lane has also been seen
 * as the bare 0x02 upstream tests for. A v9 packet carries no byte at all
 * (channel == 0), which is main by construction.
 */
#define LANE_TYPE(ch) ((ch) & 0x0f)
#define LANE_IS_MAIN(ch)     (LANE_TYPE(ch) == 0)
#define LANE_IS_VOICE(ch)    (LANE_TYPE(ch) == 1)
#define LANE_IS_HAPTICS(ch)  (LANE_TYPE(ch) >= 2 && LANE_TYPE(ch) <= 5)
#define LANE_IS_PADSPK(ch)   (LANE_TYPE(ch) >= 6 && LANE_TYPE(ch) <= 9)

static void chiaki_audio_receiver_frame(ChiakiAudioReceiver *audio_receiver, ChiakiSeqNum16 frame_index, uint8_t channel, bool is_haptics, uint8_t *buf, size_t buf_size);

/* Packet-loss stats come from ONE sequence: the main lane's frame index. Every lane (main, voice,
 * haptics, pad speaker) numbers its frames independently, so pushing them all into the one counter
 * looked like constant heavy loss (the "Increasing received packets" warning every 200 ms). */
static void audio_stats_push(ChiakiAudioReceiver *audio_receiver, uint8_t channel, ChiakiSeqNum16 frame_index)
{
	if(audio_receiver->packet_stats && LANE_IS_MAIN(channel) && channel != 0x00)
		chiaki_packet_stats_push_seq(audio_receiver->packet_stats, frame_index);
}

// Callback for PSCLOUD audio reassembler - emits units with frame_index from reassembler
static void pscloud_audio_reassembler_frame_cb(ChiakiSeqNum16 frame_index, uint8_t *buf, size_t buf_size, bool is_haptics, uint8_t channel, void *user)
{
	ChiakiAudioReceiver *audio_receiver = (ChiakiAudioReceiver *)user;
	chiaki_audio_receiver_frame(audio_receiver, frame_index, channel, is_haptics, buf, buf_size);
	audio_stats_push(audio_receiver, channel, frame_index);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_audio_receiver_init(ChiakiAudioReceiver *audio_receiver, ChiakiSession *session, ChiakiPacketStats *packet_stats)
{
	audio_receiver->session = session;
	audio_receiver->log = session->log;
	audio_receiver->packet_stats = packet_stats;

	audio_receiver->frame_index_prev = 0;
	memset(audio_receiver->frame_index_prev_ch, 0, sizeof(audio_receiver->frame_index_prev_ch));
	memset(audio_receiver->frame_index_seen_ch, 0, sizeof(audio_receiver->frame_index_seen_ch));
	audio_receiver->frame_index_startup = true;
	memset(audio_receiver->pscloud_reassembler_ch, 0, sizeof(audio_receiver->pscloud_reassembler_ch));
	memset(audio_receiver->rate_cnt_ch, 0, sizeof(audio_receiver->rate_cnt_ch));
	memset(audio_receiver->rate_last_size_ch, 0, sizeof(audio_receiver->rate_last_size_ch));
	audio_receiver->rate_t0_us = 0;
	audio_receiver->missing_frames = 0;
	audio_receiver->concealed_frames = 0;
	audio_receiver->recovered_frames = 0;
	audio_receiver->granted_audio_type_mask = 0;

	ChiakiErrorCode err = chiaki_mutex_init(&audio_receiver->mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	if(session && session->service_type == CHIAKI_SERVICE_TYPE_PSCLOUD)
		CHIAKI_LOGI(session->log, "Audio Receiver: PSCLOUD service type - per-lane reassemblers allocated on demand");
	else if(session)
		CHIAKI_LOGI(session->log, "Audio Receiver: Using standard audio decoder (service_type=%s)",
			chiaki_service_type_string(session->service_type));

	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT void chiaki_audio_receiver_fini(ChiakiAudioReceiver *audio_receiver)
{
	for(unsigned i = 0; i < 256; i++)
	{
		ChiakiPSCLOUDAudioReassembler *r = (ChiakiPSCLOUDAudioReassembler *)audio_receiver->pscloud_reassembler_ch[i];
		if(!r)
			continue;
		chiaki_pscloud_audio_reassembler_fini(r);
		free(r);
		audio_receiver->pscloud_reassembler_ch[i] = NULL;
	}
	chiaki_mutex_fini(&audio_receiver->mutex);
}

CHIAKI_EXPORT void chiaki_audio_receiver_stream_info(ChiakiAudioReceiver *audio_receiver, ChiakiAudioHeader *audio_header)
{
	chiaki_mutex_lock(&audio_receiver->mutex);

	CHIAKI_LOGI(audio_receiver->log, "Audio Header:");
	CHIAKI_LOGI(audio_receiver->log, "  channels = %d", audio_header->channels);
	CHIAKI_LOGI(audio_receiver->log, "  bits = %d", audio_header->bits);
	CHIAKI_LOGI(audio_receiver->log, "  rate = %d", audio_header->rate);
	CHIAKI_LOGI(audio_receiver->log, "  frame size = %d", audio_header->frame_size);
	CHIAKI_LOGI(audio_receiver->log, "  unknown = %d", audio_header->unknown);

	if(audio_receiver->session->audio_sink.header_cb)
		audio_receiver->session->audio_sink.header_cb(audio_header, audio_receiver->session->audio_sink.user);

	chiaki_mutex_unlock(&audio_receiver->mutex);
}

/* Lazily create the PSCLOUD reassembler for one channel byte. */
static ChiakiPSCLOUDAudioReassembler *pscloud_reassembler_for(ChiakiAudioReceiver *audio_receiver, uint8_t channel)
{
	ChiakiPSCLOUDAudioReassembler *r = (ChiakiPSCLOUDAudioReassembler *)audio_receiver->pscloud_reassembler_ch[channel];
	if(r)
		return r;
	r = malloc(sizeof(ChiakiPSCLOUDAudioReassembler));
	if(!r)
		return NULL;
	if(chiaki_pscloud_audio_reassembler_init(r, audio_receiver->log) != CHIAKI_ERR_SUCCESS)
	{
		free(r);
		return NULL;
	}
	audio_receiver->pscloud_reassembler_ch[channel] = r;
	CHIAKI_LOGI(audio_receiver->log, "Audio Receiver: PSCLOUD reassembler created for lane 0x%02x (type %u)",
		(unsigned)channel, (unsigned)LANE_TYPE(channel));
	return r;
}

CHIAKI_EXPORT void chiaki_audio_receiver_av_packet(ChiakiAudioReceiver *audio_receiver, ChiakiTakionAVPacket *packet)
{
	if(packet->codec != 5)
	{
		CHIAKI_LOGE(audio_receiver->log, "Received Audio Packet with unknown Codec");
		return;
	}

	if(!packet->data_size)
	{
		CHIAKI_LOGE(audio_receiver->log, "Audio AV Packet is empty");
		return;
	}

	// PSCLOUD uses unitized format: one unit per AV packet, units_in_frame_fec is literal FEC count
	bool is_pscloud = audio_receiver->session
		&& audio_receiver->session->service_type == CHIAKI_SERVICE_TYPE_PSCLOUD;

	/*
	 * Which unit model is this packet using?
	 *
	 * PS Cloud without an audio declaration sends ONE unit per AV packet with
	 * units_in_frame_fec as a literal FEC count (or the self-consistent packed
	 * form on haptics) -- the unitized model the reassembler implements.
	 *
	 * With a v19 launchspec audio declaration attached (2026-09-11 run), the
	 * cloud server switched to the same packing Remote Play v19 uses: main
	 * 0x3002 / haptics 0x2002 with total=3, where neither reading is
	 * self-consistent (source 2 + fec 0 != 3) and the reassembler rejected
	 * every packet ("invalid totals"). That shape is the PACKED/SPLIT model
	 * below, verified on RP: unit_size = data_size / total, source = unit 0.
	 */
	/*
	 * Runs 2-4 (2026-09-11) resolved the field's high nibble: it is the fecMode.
	 *
	 *   0x2002 haptics -> PACKED    : 360 B = 3 x 120 B units in ONE packet;
	 *                                 the RP packed path below takes unit 0.
	 *   0x3002 main    -> REPEATED  : every packet is ONE complete 200 B Opus
	 *                                 frame (TOC 0xf4) tagged with its own
	 *                                 frame_index, and each frame is sent three
	 *                                 times in consecutive packets (unit_index
	 *                                 2,1,0 = position in the repeat window).
	 *                                 No parity: the reassembler's FEC XOR of
	 *                                 "units 1-2" produced the garbage that
	 *                                 failed 100/s as "corrupted stream".
	 *                                 Deliver directly; per-lane dedup drops
	 *                                 the repeats.
	 */
	bool literal_or_packed_ok = true;
	bool repeated_mode3 = false;
	{
		uint16_t total = packet->units_in_frame_total;
		uint16_t fec = packet->units_in_frame_fec;
		if(total && fec > total)
		{
			uint16_t ps = fec & 0x0f, pf = (fec >> 4) & 0x0f;
			literal_or_packed_ok = ((uint16_t)(ps + pf) == total);
			repeated_mode3 = ((fec >> 12) == 3);
		}
	}

	/* Wire dump: first 24 packets per lane -- header fields + leading bytes. */
	{
		static unsigned dump_n[256];
		unsigned ch = packet->channel;
		if(dump_n[ch] < 24)
		{
			dump_n[ch]++;
			const uint8_t *d = packet->data;
			uint64_t hash = UINT64_C(1469598103934665603);
			for(size_t i = 0; i < packet->data_size; i++)
			{
				hash ^= d[i];
				hash *= UINT64_C(1099511628211);
			}
			CHIAKI_LOGI(audio_receiver->log,
				"AUDIOPKT lane=0x%02x fi=%u ui=%u total=%u fec=0x%04x size=%u hash=%016llx head=%02x%02x%02x%02x%02x%02x tail=%02x%02x%02x%02x",
				ch, (unsigned)packet->frame_index, (unsigned)packet->unit_index,
				(unsigned)packet->units_in_frame_total, (unsigned)packet->units_in_frame_fec,
				(unsigned)packet->data_size, (unsigned long long)hash,
				packet->data_size > 0 ? d[0] : 0, packet->data_size > 1 ? d[1] : 0,
				packet->data_size > 2 ? d[2] : 0, packet->data_size > 3 ? d[3] : 0,
				packet->data_size > 4 ? d[4] : 0, packet->data_size > 5 ? d[5] : 0,
				packet->data_size > 3 ? d[packet->data_size-4] : 0,
				packet->data_size > 2 ? d[packet->data_size-3] : 0,
				packet->data_size > 1 ? d[packet->data_size-2] : 0,
				packet->data_size > 0 ? d[packet->data_size-1] : 0);
		}
	}

	/* Cloud v19 mode 3 repeats complete frames. Local RP mode 3 instead sends
	 * one wrapped source followed by repair symbols, handled below. */
	if(is_pscloud && repeated_mode3)
	{
		chiaki_audio_receiver_frame(audio_receiver, packet->frame_index,
				packet->channel, packet->is_haptics, packet->data, packet->data_size);
		audio_stats_push(audio_receiver, packet->channel, packet->frame_index);
		return;
	}

	if(is_pscloud && literal_or_packed_ok)
	{
		/* Route each lane to its OWN reassembler (see audioreceiver.h). */
		chiaki_mutex_lock(&audio_receiver->mutex);
		ChiakiPSCLOUDAudioReassembler *reassembler = pscloud_reassembler_for(audio_receiver, packet->channel);
		chiaki_mutex_unlock(&audio_receiver->mutex);
		if(!reassembler)
			return;
		ChiakiErrorCode err = chiaki_pscloud_audio_reassembler_put_packet(
			reassembler, packet, pscloud_audio_reassembler_frame_cb, audio_receiver);
		if(err != CHIAKI_ERR_SUCCESS && err != CHIAKI_ERR_FEC_FAILED)
		{
			CHIAKI_LOGW(audio_receiver->log, "PSCLOUD lane 0x%02x reassembler error: %d",
				(unsigned)packet->channel, (int)err);
		}
		return;
	}

	/*
	 * Remote Play. Two packing layouts exist, and which one the console uses
	 * depends on the launchspec audio declaration (verified on the wire with
	 * paired v12/v19 captures, see chiaki-ng audioreceiver.c and
	 * PS5_PROGRESS.md sections 37, 41):
	 *
	 *   PACKED  (fecMode 2)   data=240  frame_index=1,2,3..  unit_index always 0
	 *                         -> one packet carries ALL `total` units; the
	 *                            source frame is the first data_size/total bytes
	 *   SPLIT   (fecMode 3)   data=129/132  frame_index=1,1,1  unit_index=0,1,2
	 *                         -> unit 0 is one complete wrapped Opus frame;
	 *                            units 1+ are Reed--Solomon repair symbols
	 *
	 * The units_in_frame_fec unit_size byte cannot tell them apart (0x20 in
	 * one case and 0x10 in the other, matching neither). FecMode is the high
	 * nibble. Split unit 0 begins with the firmware's
	 * two-byte big-endian FEC padding count, which is removed before delivery.
	 */
	{
		static bool wire_logged[256];
		unsigned ch = packet->channel;
		if(!wire_logged[ch])
		{
			wire_logged[ch] = true;
			CHIAKI_LOGI(audio_receiver->log,
				"AUDIOWIRE lane=0x%02x model=%s data=%u total=%u fec_field=0x%04x unit_index=%u frame_index=%u",
				ch, is_pscloud ? "cloud-v19-packed" : "rp", (unsigned)packet->data_size,
				(unsigned)packet->units_in_frame_total, (unsigned)packet->units_in_frame_fec,
				(unsigned)packet->unit_index, (unsigned)packet->frame_index);
		}

		if(packet->frame_index > (1 << 15))
			audio_receiver->frame_index_startup = false;

		size_t total = packet->units_in_frame_total ? packet->units_in_frame_total : 1;
		unsigned fec_mode = (packet->units_in_frame_fec >> 12) & 0xf;
		if(fec_mode == 3)
		{
			/* Decode the sole source unit; parity is useful only for recovery. */
			if(packet->unit_index == 0 && packet->data_size > 2)
				chiaki_audio_receiver_frame(audio_receiver, packet->frame_index,
						packet->channel, packet->is_haptics,
						packet->data + 2, packet->data_size - 2);
		}
		else
		{
			size_t usz = packet->data_size / total;
			if(usz > 0 && usz * total == packet->data_size)
			{
				/*
				 * Temporal redundancy (fecMode 2, Sony libScePSNowGkp worker 0x81EF0 / gaikai-player 0x8ADC6): a
				 * packet for frame n carries [U0 = n][U1 = n-2][U2 = n-1], repairs ordered oldest to newest (haptics:
				 * 360 B = 3 x 120 B PCM; game audio 0x11 and pad speaker 0x16..: 180 B = 3 x 60 B Opus). When frames
				 * before n never arrived, Sony's worker - for every mode-2 lane, not only haptics - rebuilds up to
				 * `total - 1` of them from these units, in order, before n:
				 *   recover = min(gap, redundancy), first unit offset = L + L * (redundancy - recover).
				 * chiaki_audio_receiver_frame() then drops anything already played (per-lane monotonic index)
				 * and still conceals a hole the repairs don't cover. Gaps over 64 frames resync instead.
				 * (Haptics only until 2026-10-31: the TV lost 11 audio frames in one Wi-Fi hiccup, all concealed.)
				 */
				if(fec_mode == 2 && total >= 2)
				{
					unsigned redundancy = (unsigned)total - 1;
					unsigned recover = 0;
					chiaki_mutex_lock(&audio_receiver->mutex);
					if(audio_receiver->frame_index_seen_ch[packet->channel]
							&& chiaki_seq_num_16_gt(packet->frame_index, audio_receiver->frame_index_prev_ch[packet->channel]))
					{
						uint16_t gap = (uint16_t)(packet->frame_index - audio_receiver->frame_index_prev_ch[packet->channel] - 1);
						if(gap <= 64)
							recover = gap < redundancy ? gap : redundancy;
					}
					audio_receiver->recovered_frames += recover;
					chiaki_mutex_unlock(&audio_receiver->mutex);
					for(unsigned i = 0; i < recover; i++)
						chiaki_audio_receiver_frame(audio_receiver, (ChiakiSeqNum16)(packet->frame_index - recover + i),
								packet->channel, packet->is_haptics,
								packet->data + usz + usz * (redundancy - recover + i), usz);
				}
				chiaki_audio_receiver_frame(audio_receiver, packet->frame_index,
						packet->channel, packet->is_haptics, packet->data, usz);
			}
			else
				chiaki_audio_receiver_frame(audio_receiver, packet->frame_index,
						packet->channel, packet->is_haptics, packet->data, packet->data_size);
		}
	}

	audio_stats_push(audio_receiver, packet->channel, packet->frame_index);
}

/* Up to this many consecutive missing frames on a lane are concealed; a longer hole is a real
 * outage (or a lane restart) and is left alone rather than filled with synthetic audio. */
#define AUDIO_CONCEAL_MAX_FRAMES 3

/* Missing frames on a lane: feed the sink something in their place so its clock and jitter buffer
 * keep running instead of draining (an audible cut, then a re-buffer). Opus lanes get Opus packet
 * loss concealment (NULL frame); haptics get silence of the lane's usual frame size. Remote Play's
 * main lane only when its sink is an Opus decoder (session->audio_sink_conceals): MediaCodec cannot conceal. */
static void conceal_missing_frames(ChiakiAudioReceiver *audio_receiver, uint8_t channel, unsigned lane_type,
		bool haptics, unsigned missing)
{
	static uint8_t silence[1024];
	ChiakiSession *session = audio_receiver->session;
	if(!session)
		return;
	for(unsigned n = 0; n < missing; n++)
	{
		if(haptics)
		{
			size_t size = audio_receiver->rate_last_size_ch[channel];
			uint8_t pad = (lane_type >= 2 && lane_type <= 5) ? (uint8_t)(lane_type - 2) : 0;
			ChiakiAudioSink *sink = &session->haptics_sinks[pad];
			if(sink->frame_cb && size >= 4 && size <= sizeof(silence))
				sink->frame_cb(silence, size, sink->user);
		}
		else if(lane_type >= 6 && lane_type <= 9)
		{
			ChiakiAudioSink *sink = &session->pad_speaker_sinks[lane_type - 6];
			if(sink->frame_cb)
				sink->frame_cb(NULL, 0, sink->user);
		}
		else if(lane_type == 0 && (session->service_type == CHIAKI_SERVICE_TYPE_PSCLOUD || session->audio_sink_conceals))
		{
			if(session->audio_sink.frame_cb)
				session->audio_sink.frame_cb(NULL, 0, session->audio_sink.user);
		}
	}
	audio_receiver->concealed_frames += missing;
}

static void chiaki_audio_receiver_frame(ChiakiAudioReceiver *audio_receiver, ChiakiSeqNum16 frame_index, uint8_t channel, bool is_haptics, uint8_t *buf, size_t buf_size)
{
	chiaki_mutex_lock(&audio_receiver->mutex);

	/*
	 * Local PS5 v19 normally uses 0x20 for main and 0x22..0x25 for haptics.
	 * With the restored category-8 reader, pad slot 0 is emitted as 0x00 even
	 * though STREAMINFO identifies the sixth logical channel as type 6.  Since
	 * main is already present as 0x20, treating this finite 0x00 burst as main
	 * feeds mono pad Opus into the stereo decoder and produces stutter/noise.
	 * Scope the remap to local Remote Play sessions that actually granted
	 * pad-speaker channels; cloud and legacy untagged streams keep their
	 * existing mapping.
	 */
	unsigned lane_type = LANE_TYPE(channel);
	bool local_zero_is_pad0 = audio_receiver->session
		&& audio_receiver->session->service_type == CHIAKI_SERVICE_TYPE_REMOTE_PLAY
		&& channel == 0x00
		&& (audio_receiver->granted_audio_type_mask & (1u << 6));
	if(local_zero_is_pad0)
		lane_type = 6;

	/* Per-channel monotonicity: see frame_index_prev_ch in audioreceiver.h. */
	if(audio_receiver->frame_index_seen_ch[channel]
			&& !chiaki_seq_num_16_gt(frame_index, audio_receiver->frame_index_prev_ch[channel]))
		goto beach;
	if(audio_receiver->frame_index_seen_ch[channel])
	{
		uint16_t missing = (uint16_t)(frame_index - audio_receiver->frame_index_prev_ch[channel] - 1);
		if(missing > 0 && missing <= AUDIO_CONCEAL_MAX_FRAMES)
			conceal_missing_frames(audio_receiver, channel, lane_type,
				is_haptics || (lane_type >= 2 && lane_type <= 5), missing);
		if(missing > 0)
			audio_receiver->missing_frames += missing;
	}
	audio_receiver->frame_index_seen_ch[channel] = true;
	audio_receiver->frame_index_prev_ch[channel] = frame_index;
	audio_receiver->frame_index_prev = frame_index;

	/*
	 * Delivered-frame rate per channel, logged once a second. Type 0 is
	 * 48000 Hz / 480 samples = exactly 100 frames/s, so this says directly
	 * whether each lane delivers the right number of frames -- and, for the
	 * pad-speaker lanes 0x16..0x19, whether ANY frame arrives at all.
	 */
	{
		uint64_t now = chiaki_time_now_monotonic_us();
		audio_receiver->rate_cnt_ch[channel]++;
		audio_receiver->rate_last_size_ch[channel] = buf_size;
		if(!audio_receiver->rate_t0_us)
			audio_receiver->rate_t0_us = now;
		else if(now - audio_receiver->rate_t0_us >= 1000000)
		{
			for(unsigned i = 0; i < 256; i++)
				if(audio_receiver->rate_cnt_ch[i])
					CHIAKI_LOGI(audio_receiver->log, "RATE ch=0x%02x type=%u %u frames/s last_size=%u",
						i, (i == 0x00 && audio_receiver->session
							&& audio_receiver->session->service_type == CHIAKI_SERVICE_TYPE_REMOTE_PLAY
							&& (audio_receiver->granted_audio_type_mask & (1u << 6))) ? 6u : (i & 0x0f),
							audio_receiver->rate_cnt_ch[i], (unsigned)audio_receiver->rate_last_size_ch[i]);
			if(audio_receiver->missing_frames || audio_receiver->recovered_frames)
				CHIAKI_LOGI(audio_receiver->log, "AUDIO_LOSS missing=%u concealed=%u recovered=%u (last second, all lanes)",
					(unsigned)audio_receiver->missing_frames, (unsigned)audio_receiver->concealed_frames,
					(unsigned)audio_receiver->recovered_frames);
			audio_receiver->missing_frames = 0;
			audio_receiver->concealed_frames = 0;
			audio_receiver->recovered_frames = 0;
			memset(audio_receiver->rate_cnt_ch, 0, sizeof(audio_receiver->rate_cnt_ch));
			audio_receiver->rate_t0_us = now;
		}
	}

	bool haptics = is_haptics || (lane_type >= 2 && lane_type <= 5);

	{
		static unsigned fr_n[256];
		if(fr_n[channel] < 12)
		{
			fr_n[channel]++;
			CHIAKI_LOGI(audio_receiver->log, "AUDIOFRAME lane=0x%02x fi=%u size=%u head=%02x%02x%02x%02x",
				channel, (unsigned)frame_index, (unsigned)buf_size,
				buf_size > 0 ? buf[0] : 0, buf_size > 1 ? buf[1] : 0, buf_size > 2 ? buf[2] : 0, buf_size > 3 ? buf[3] : 0);
		}
	}

	/*
	 * Route by lane type. Anything without a sink is dropped rather than fed
	 * to the main decoder as foreign frames (which is what produced crackle
	 * once ten lanes were granted).
	 */
	if(haptics)
	{
		/* One sink per pad slot: type 2 + slot (player 2's haptics are type 3, ...). A bare haptics packet
		 * without a lane type (is_haptics, type 0/1) is player 1's. */
		uint8_t haptics_pad = (lane_type >= 2 && lane_type <= 5) ? (uint8_t)(lane_type - 2) : 0;
		ChiakiAudioSink *haptics_sink = &audio_receiver->session->haptics_sinks[haptics_pad];
		if(haptics_sink->frame_cb)
			haptics_sink->frame_cb(buf, buf_size, haptics_sink->user);
	}
	else if(lane_type >= 6 && lane_type <= 9)
	{
		/* One sink per pad slot: type 6 + slot (player 2's controller speaker is type 7, ...). */
		ChiakiAudioSink *pad_sink = &audio_receiver->session->pad_speaker_sinks[lane_type - 6];
		if(pad_sink->frame_cb)
			pad_sink->frame_cb(buf, buf_size, pad_sink->user);
	}
	else if(lane_type == 0)
	{
		if(audio_receiver->session->audio_sink.frame_cb)
			audio_receiver->session->audio_sink.frame_cb(buf, buf_size, audio_receiver->session->audio_sink.user);
	}
	/* type 1 (voice / mono downmix of main) and anything unknown: counted, dropped. */

beach:
	chiaki_mutex_unlock(&audio_receiver->mutex);
}
