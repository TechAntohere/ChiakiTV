// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_STREAMCONNECTION_H
#define CHIAKI_STREAMCONNECTION_H

#include "feedbacksender.h"
#include "takion.h"
#include "log.h"
#include "ecdh.h"
#include "gkcrypt.h"
#include "audioreceiver.h"
#include "videoreceiver.h"
#include "congestioncontrol.h"

#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct chiaki_session_t ChiakiSession;

typedef enum chiaki_dualsense_effect_intensity_t
{
	Off = 0,
	Weak = 3,
	Medium = 2,
	Strong = 1,
} ChiakiDualSenseEffectIntensity;
typedef struct chiaki_stream_connection_t
{
	struct chiaki_session_t *session;
	ChiakiLog *log;
	ChiakiTakion takion;
	uint8_t *ecdh_secret;
	ChiakiGKCrypt *gkcrypt_local;
	ChiakiGKCrypt *gkcrypt_remote;
	uint8_t *streaminfo_early_buf;
	size_t streaminfo_early_buf_size;

	ChiakiPacketStats packet_stats;
	ChiakiAudioReceiver *audio_receiver;
	ChiakiVideoReceiver *video_receiver;
	ChiakiAudioReceiver *haptics_receiver;
	double packet_loss_max;
	uint8_t motion_counter[4];
	uint8_t led_state[3];
	uint8_t player_index;
	/* Multiplayer pad-info rows, per console pad: last light bar reported (only changes are reported) and
	 * whether the pad's row has been seen yet (its player index is reported once). */
	uint8_t pad_led_state[CHIAKI_CONTROLLERS_MAX][3];
	bool pad_led_known[CHIAKI_CONTROLLERS_MAX];
	bool pad_seen[CHIAKI_CONTROLLERS_MAX];
	ChiakiDualSenseEffectIntensity haptic_intensity;
	ChiakiDualSenseEffectIntensity trigger_intensity;
	/* The console's motion settings from pad 0's pad-info row: tilt correction, angular velocity dead band. */
	uint8_t motion_settings[2];
	bool motion_settings_known;
	ChiakiFeedbackSender feedback_sender[CHIAKI_CONTROLLERS_MAX];
	ChiakiSeqNum16 feedback_state_seq_num;
	ChiakiSeqNum16 feedback_history_seq_num;
	/* Serializes sequence allocation with transmission across all pad senders. */
	ChiakiMutex feedback_seq_mutex;
	ChiakiCongestionControl congestion_control;
	/**
	 * whether feedback_sender is initialized
	 * only if this is true, feedback_sender may be accessed!
	 */
	bool feedback_sender_active[CHIAKI_CONTROLLERS_MAX];
	/**
	 * protects feedback_sender and feedback_sender_active
	 */
	ChiakiMutex feedback_sender_mutex;

	/**
	 * signaled on change of state_finished or should_stop
	 */
	ChiakiCond state_cond;

	/**
	 * protects state, state_finished, state_failed and should_stop
	 */
	ChiakiMutex state_mutex;

	int state;
	bool state_finished;
	bool state_failed;
	bool should_stop;
	bool remote_disconnected;
	char *remote_disconnect_reason;

	double measured_bitrate;
	double measured_rtt;
	double measured_loss;

	/**
	 * RTT of the periodic HEARTBEAT message measured via its transport-layer DATA_ACK,
	 * i.e. real wire round-trip time on the live connection (unlike measured_rtt, which
	 * comes from the console's CONNECTIONQUALITY telemetry and reflects bitrate/encode
	 * feedback rather than network RTT).
	 */
	double measured_ping_rtt;
	bool ping_probe_pending;
	ChiakiSeqNum32 ping_probe_seq_num;
	uint64_t ping_probe_send_time_us;
} ChiakiStreamConnection;

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_init(ChiakiStreamConnection *stream_connection, ChiakiSession *session, double packet_loss_max);
CHIAKI_EXPORT void chiaki_stream_connection_fini(ChiakiStreamConnection *stream_connection);
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_set_controller_connected(
		ChiakiStreamConnection *stream_connection, uint8_t controller_id,
		bool connected, bool dualsense);

/**
 * Run stream_connection synchronously
 */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_run(ChiakiStreamConnection *stream_connection, chiaki_socket_t *socket);

CHIAKI_EXPORT ChiakiErrorCode stream_connection_send_toggle_mute_direct_message(ChiakiStreamConnection *stream_connection, bool muted);
/**
 * To be called from a thread other than the one chiaki_stream_connection_run() is running on to stop stream_connection
 */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_stop(ChiakiStreamConnection *stream_connection);

CHIAKI_EXPORT ChiakiErrorCode stream_connection_send_corrupt_frame(ChiakiStreamConnection *stream_connection, ChiakiSeqNum16 start, ChiakiSeqNum16 end);

CHIAKI_EXPORT ChiakiErrorCode stream_connection_send_idr_request(ChiakiStreamConnection *stream_connection);

/**
 * Advertise the client's live AudioOut routing in the same 33-byte PORTSTATES
 * layout used by Sony's Prospero cloud client.
 *
 * group 0 contains the four per-controller PADSPK ports. group 1 contains the
 * mirrored/main output ports. output_mask is an AudioOut destination mask
 * (0x01 primary, 0x04 controller speaker, 0x40 controller headphones).
 */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_port_states(
		ChiakiStreamConnection *stream_connection, uint8_t group,
		uint16_t output_mask, uint16_t volume);

/** DIRECTMESSAGE DEEPLINK to GAIKAI_CONTROLLER, data encrypted per Takion feature 4 (0 = SAVE_DATA: a PS Now PS4
 *  title's Application Saved Data Management screen; 5 = RAW with [raw_data], e.g. "psaction:..." on PS5 cloud). */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_deep_link(
		ChiakiStreamConnection *stream_connection, int deep_link_type, const char *raw_data);

/** AUDIOSTATE CHANNELNUM: switch main audio to a profile declared in the launch spec (4 = 3D stereo, 0 = stereo). */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_audio_profile(
		ChiakiStreamConnection *stream_connection, uint8_t profile);

/** PS5 cloud: 3D Audio on / off (AUDIOSTATE FLAGS). */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_audio_3d_flag(
		ChiakiStreamConnection *stream_connection, bool enabled);

/** Send Sony's 73-byte Prospero speaker-capability AUDIOSTATE/FULL snapshot. */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_prospero_audio_full_bits(
		ChiakiStreamConnection *stream_connection, uint32_t available_bits);
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_prospero_audio_full(
		ChiakiStreamConnection *stream_connection);

#ifdef __cplusplus
}
#endif

#endif //CHIAKI_STREAMCONNECTION_H
