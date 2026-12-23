// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_SESSION_H
#define CHIAKI_SESSION_H

#include "streamconnection.h"
#include "common.h"
#include "thread.h"
#include "log.h"
#include "ctrl.h"
#include "rpcrypt.h"
#include "takion.h"
#include "ecdh.h"
#include "audio.h"
#include "controller.h"
#include "stoppipe.h"
#include "remote/holepunch.h"
#include "remote/rudp.h"
#include "regist.h"

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CHIAKI_RP_APPLICATION_REASON_REGIST_FAILED		0x80108b09
#define CHIAKI_RP_APPLICATION_REASON_INVALID_PSN_ID		0x80108b02
#define CHIAKI_RP_APPLICATION_REASON_IN_USE				0x80108b10
#define CHIAKI_RP_APPLICATION_REASON_CRASH				0x80108b15
#define CHIAKI_RP_APPLICATION_REASON_RP_VERSION			0x80108b11
#define CHIAKI_RP_APPLICATION_REASON_UNKNOWN			0x80108bff

CHIAKI_EXPORT const char *chiaki_rp_application_reason_string(uint32_t reason);

/**
 * @return RP-Version string or NULL
 */
CHIAKI_EXPORT const char *chiaki_rp_version_string(ChiakiTarget target);

CHIAKI_EXPORT ChiakiTarget chiaki_rp_version_parse(const char *rp_version_str, bool is_ps5);


#define CHIAKI_RP_DID_SIZE 32
#define CHIAKI_SESSION_ID_SIZE_MAX 80
#define CHIAKI_HANDSHAKE_KEY_SIZE 0x10

typedef struct chiaki_connect_video_profile_t
{
	unsigned int width;
	unsigned int height;
	unsigned int max_fps;
	unsigned int bitrate;
	ChiakiCodec codec;
} ChiakiConnectVideoProfile;

typedef enum {
	// values must not change
	CHIAKI_VIDEO_RESOLUTION_PRESET_360p = 1,
	CHIAKI_VIDEO_RESOLUTION_PRESET_540p = 2,
	CHIAKI_VIDEO_RESOLUTION_PRESET_720p = 3,
	CHIAKI_VIDEO_RESOLUTION_PRESET_1080p = 4,
	CHIAKI_VIDEO_RESOLUTION_PRESET_1440p = 5,
	CHIAKI_VIDEO_RESOLUTION_PRESET_2160p = 6
} ChiakiVideoResolutionPreset;

typedef enum {
	// values must not change
	CHIAKI_VIDEO_FPS_PRESET_30 = 30,
	CHIAKI_VIDEO_FPS_PRESET_60 = 60
} ChiakiVideoFPSPreset;

CHIAKI_EXPORT void chiaki_connect_video_profile_preset(ChiakiConnectVideoProfile *profile, ChiakiVideoResolutionPreset resolution, ChiakiVideoFPSPreset fps);

#define CHIAKI_SESSION_AUTH_SIZE 0x10

typedef struct chiaki_connect_info_t
{
	bool ps5;
	const char *host; // null terminated
	char regist_key[CHIAKI_SESSION_AUTH_SIZE]; // must be completely filled (pad with \0)
	uint8_t morning[0x10];
	ChiakiConnectVideoProfile video_profile;
	bool video_profile_auto_downgrade; // Downgrade video_profile if server does not seem to support it.
	bool enable_keyboard;
	bool enable_dualsense;
	ChiakiDisableAudioVideo audio_video_disabled;
	bool auto_regist;
	ChiakiHolepunchSession holepunch_session;
	chiaki_socket_t *rudp_sock;
	uint8_t psn_account_id[CHIAKI_PSN_ACCOUNT_ID_SIZE];
	// Secondary signed-in PSN account for multiplayer slot >=1 (0x0068 binding).
	// Must be a DISTINCT account that is already signed in on the console, else
	// the host's sceNpManagerIntGetUserIdByAccountId lookup fails. All-zero = unset.
	uint8_t psn_account_id_p2[CHIAKI_PSN_ACCOUNT_ID_SIZE];
	double packet_loss_max;
	// Streaming service type (REMOTE_PLAY/PSNOW/PSCLOUD)
	ChiakiServiceType service_type;
	const char *cloud_launch_spec; // pre-encoded launch spec JSON (base64)
	const char *cloud_handshake_key; // pre-encoded handshake key (base64)
	const char *cloud_session_id; // session ID from Gaikai
	uint16_t cloud_port; // port for cloud streaming connection (0 if not cloud mode)
	uint8_t cloud_psn_wrapper_type; // PSN wrapper type (last octet of private IP)
	// NOTE: service_type replaces cloud_mode + cloud_service_type
	uint32_t cloud_mtu_in; // MTU in from ping results (0 if not set, will use default)
	uint32_t cloud_mtu_out; // MTU out from ping results (0 if not set, will use default)
	uint64_t cloud_rtt_us; // RTT in microseconds from ping results (0 if not set, will use default)
} ChiakiConnectInfo;


typedef enum {
	CHIAKI_QUIT_REASON_NONE,
	CHIAKI_QUIT_REASON_STOPPED,
	CHIAKI_QUIT_REASON_SESSION_REQUEST_UNKNOWN,
	CHIAKI_QUIT_REASON_SESSION_REQUEST_CONNECTION_REFUSED,
	CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_IN_USE,
	CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_CRASH,
	CHIAKI_QUIT_REASON_SESSION_REQUEST_RP_VERSION_MISMATCH,
	CHIAKI_QUIT_REASON_CTRL_UNKNOWN,
	CHIAKI_QUIT_REASON_CTRL_CONNECT_FAILED,
	CHIAKI_QUIT_REASON_CTRL_CONNECTION_REFUSED,
	CHIAKI_QUIT_REASON_STREAM_CONNECTION_UNKNOWN,
	CHIAKI_QUIT_REASON_STREAM_CONNECTION_REMOTE_DISCONNECTED,
	CHIAKI_QUIT_REASON_STREAM_CONNECTION_REMOTE_SHUTDOWN, // like REMOTE_DISCONNECTED, but because the server shut down
	CHIAKI_QUIT_REASON_PSN_REGIST_FAILED,
} ChiakiQuitReason;

CHIAKI_EXPORT const char *chiaki_quit_reason_string(ChiakiQuitReason reason);

static inline bool chiaki_quit_reason_is_error(ChiakiQuitReason reason)
{
	return reason != CHIAKI_QUIT_REASON_STOPPED && reason != CHIAKI_QUIT_REASON_STREAM_CONNECTION_REMOTE_SHUTDOWN;
}

typedef struct chiaki_quit_event_t
{
	ChiakiQuitReason reason;
	const char *reason_str;
} ChiakiQuitEvent;

typedef struct chiaki_keyboard_event_t
{
	const char *text_str;
} ChiakiKeyboardEvent;

typedef struct chiaki_audio_stream_info_event_t
{
	ChiakiAudioHeader audio_header;
} ChiakiAudioStreamInfoEvent;

typedef struct chiaki_rumble_event_t
{
	uint8_t unknown;
	uint8_t left; // low-frequency
	uint8_t right; // high-frequency
} ChiakiRumbleEvent;

typedef struct chiaki_trigger_effects_event_t
{
	uint8_t type_left;
	uint8_t type_right;
	uint8_t left[10];
	uint8_t right[10];
} ChiakiTriggerEffectsEvent;

typedef enum {
	CHIAKI_EVENT_CONNECTED,
	CHIAKI_EVENT_LOGIN_PIN_REQUEST,
	CHIAKI_EVENT_HOLEPUNCH,
	CHIAKI_EVENT_REGIST,
	CHIAKI_EVENT_NICKNAME_RECEIVED,
	CHIAKI_EVENT_KEYBOARD_OPEN,
	CHIAKI_EVENT_KEYBOARD_TEXT_CHANGE,
	CHIAKI_EVENT_KEYBOARD_REMOTE_CLOSE,
	CHIAKI_EVENT_RUMBLE,
	CHIAKI_EVENT_QUIT,
	CHIAKI_EVENT_TRIGGER_EFFECTS,
	CHIAKI_EVENT_MOTION_RESET,
	CHIAKI_EVENT_LED_COLOR,
	CHIAKI_EVENT_PLAYER_INDEX,
	CHIAKI_EVENT_HAPTIC_INTENSITY,
	CHIAKI_EVENT_TRIGGER_INTENSITY,
	CHIAKI_EVENT_MULTIPLAYER_PASSCODE_REQUEST,
	CHIAKI_EVENT_MULTIPLAYER_JOIN_RESULT,
	CHIAKI_EVENT_MOTION_SETTINGS,
} ChiakiEventType;

typedef struct chiaki_event_t
{
	ChiakiEventType type;
	/* Multiplayer: which console pad (0..3) a rumble / trigger / light bar / player index event is for. 0 otherwise. */
	uint8_t pad;
	union
	{
		ChiakiQuitEvent quit;
		ChiakiKeyboardEvent keyboard;
		ChiakiRumbleEvent rumble;
		ChiakiRegisteredHost host;
		ChiakiTriggerEffectsEvent trigger_effects;
		uint8_t led_state[0x3];
		uint8_t player_index;
		struct
		{
			bool pin_incorrect; // false on first request, true if the pin entered before was incorrect
		} login_pin_request;
		struct
		{
			uint8_t controller_id;
		} multiplayer_passcode_request;
		struct
		{
			uint8_t controller_id;
			/* 0 = seated. Otherwise the console's 0x8068 / legacy 0x8008 status byte as sent (1 = generic
			 * failure, 2/4/5/6 = login-manager results), or 0x61 = the account is not on this console. */
			uint8_t status;
		} multiplayer_join_result;
		struct
		{
			bool finished; // false when punching hole, true when finished
		} data_holepunch;
		ChiakiDualSenseEffectIntensity intensity;
		struct
		{
			uint8_t tilt_correction; // 0 = off: orientation from the gyroscope alone after warm-up
			uint8_t angular_velocity_deadband; // 0 = off: no 1 deg/s gyroscope dead band
		} motion_settings;
		char server_nickname[0x20];
	};
} ChiakiEvent;

typedef void (*ChiakiEventCallback)(ChiakiEvent *event, void *user);

/**
 * buf will always have an allocated padding of at least CHIAKI_VIDEO_BUFFER_PADDING_SIZE after buf_size
 * @return whether the sample was successfully pushed into the decoder. On false, a corrupt frame will be reported to get a new keyframe.
 */
typedef bool (*ChiakiVideoSampleCallback)(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user);



// WARNING: iOS ABI mismatch — do NOT access fields of this struct directly from
// Xcode-compiled code (.m/.mm). Use the bridge helpers in <chiaki/ios_bridge_helpers.h>.
// See that header for full explanation.
typedef struct chiaki_session_t
{
	struct
	{
		bool ps5;
		struct addrinfo *host_addrinfos;
		struct addrinfo *host_addrinfo_selected;
		char hostname[256];
		char regist_key[CHIAKI_RPCRYPT_KEY_SIZE];
		uint8_t morning[CHIAKI_RPCRYPT_KEY_SIZE];
		uint8_t did[CHIAKI_RP_DID_SIZE];
		ChiakiConnectVideoProfile video_profile;
		bool video_profile_auto_downgrade;
		ChiakiDisableAudioVideo disable_audio_video;
		bool enable_keyboard;
		bool enable_dualsense;
		uint8_t psn_account_id[CHIAKI_PSN_ACCOUNT_ID_SIZE];
		uint8_t psn_account_id_p2[CHIAKI_PSN_ACCOUNT_ID_SIZE];
	} connect_info;

	ChiakiTarget target;

	uint8_t nonce[CHIAKI_RPCRYPT_KEY_SIZE];
	ChiakiRPCrypt rpcrypt;
	char session_id[CHIAKI_SESSION_ID_SIZE_MAX]; // zero-terminated
	uint8_t handshake_key[CHIAKI_HANDSHAKE_KEY_SIZE];
	uint32_t mtu_in;
	uint32_t mtu_out;
	uint64_t rtt_us;
	bool dontfrag;
	ChiakiECDH ecdh;
	// Streaming service type (REMOTE_PLAY/PSNOW/PSCLOUD)
	ChiakiServiceType service_type;
	const char *cloud_launch_spec; // pre-encoded launch spec JSON (base64)
	const char *cloud_handshake_key; // pre-encoded handshake key (base64)
	uint16_t cloud_port; // port for cloud streaming connection (0 if not cloud mode)
	uint8_t cloud_psn_wrapper_type; // PSN wrapper type (last octet of private IP)
	// NOTE: service_type replaces cloud_mode + cloud_service_type

	ChiakiQuitReason quit_reason;
	char *quit_reason_str; // additional reason string from remote

	ChiakiEventCallback event_cb;
	void *event_cb_user;
	ChiakiVideoSampleCallback video_sample_cb;
	void *video_sample_cb_user;
	ChiakiAudioSink audio_sink;
	/* audio_sink takes NULL frames for lost audio and conceals them (an Opus decoder; Android's MediaCodec can't) */
	bool audio_sink_conceals;
	/* HD-haptics lanes, one per pad slot: audio type 2 + slot goes to haptics_sinks[slot]. */
	ChiakiAudioSink haptics_sinks[CHIAKI_CONTROLLERS_MAX];
	/*
	 * Third sink: the pad-speaker lanes (StreamInfoPayload audio_channel_type
	 * 6..9, mono 16-bit 48 kHz Opus, one per pad slot). Without it those frames
	 * would either be dropped or, worse, fed to the main stereo decoder. One
	 * sink per pad slot: type 6 + slot goes to pad_speaker_sinks[slot].
	 */
	ChiakiAudioSink pad_speaker_sinks[CHIAKI_CONTROLLERS_MAX];
	ChiakiCtrlDisplaySink display_sink;

	ChiakiThread session_thread;

	ChiakiCond state_cond;
	ChiakiMutex state_mutex;
	ChiakiStopPipe stop_pipe;
	bool auto_regist;
	bool should_stop;
	bool ctrl_failed;
	bool ctrl_session_id_received;
	bool ctrl_login_pin_requested;
	bool ctrl_first_heartbeat_received;
	bool login_pin_entered;
	bool psn_regist_succeeded;
	bool stream_connection_switch_received;
	uint8_t *login_pin;
	size_t login_pin_size;

	ChiakiCtrl ctrl;
	ChiakiHolepunchSession holepunch_session;
	ChiakiRudp rudp;

	ChiakiLog *log;

	ChiakiStreamConnection stream_connection;

	ChiakiControllerState controller_state[CHIAKI_CONTROLLERS_MAX];
	bool controller_connected[CHIAKI_CONTROLLERS_MAX];
	/* Local PS5 co-op has one CTRL add in flight at a time. 0x8008 replies do
	 * not carry a slot, so retain it until the host answers. */
	bool multiplayer_join_pending;
	uint8_t multiplayer_pending_controller_id;
	/* Per-slot PSN account id (8-byte little endian) used by the 0x0068 join; falls back to
	 * connect_info.psn_account_id_p2 when a slot has none. */
	uint8_t multiplayer_account_id[CHIAKI_CONTROLLERS_MAX][8];
	bool multiplayer_account_set[CHIAKI_CONTROLLERS_MAX];
} ChiakiSession;

CHIAKI_EXPORT ChiakiErrorCode chiaki_session_init(ChiakiSession *session, ChiakiConnectInfo *connect_info, ChiakiLog *log);
CHIAKI_EXPORT void chiaki_session_fini(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_start(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_stop(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_join(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_controller_state(ChiakiSession *session, ChiakiControllerState *state);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_controller_state_for_id(ChiakiSession *session, uint8_t controller_id, ChiakiControllerState *state);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_controller_connected(ChiakiSession *session, uint8_t controller_id, bool connected);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_multiplayer_passcode(ChiakiSession *session, uint8_t controller_id, const uint8_t *pin, size_t pin_size);
/* Which PSN account joins in [controller_id] (>= 1). account_id = 8 bytes little endian, NULL clears it. */
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_multiplayer_account(ChiakiSession *session, uint8_t controller_id, const uint8_t *account_id);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_login_pin(ChiakiSession *session, const uint8_t *pin, size_t pin_size);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_stream_connection_switch_received(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_goto_bed(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_toggle_microphone(ChiakiSession *session, bool muted);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_connect_microphone(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_keyboard_set_text(ChiakiSession *session, const char *text);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_keyboard_reject(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_keyboard_accept(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_go_home(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_send_audio_output_state(ChiakiSession *session, bool headphones);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_send_audio_capability_state(ChiakiSession *session);
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_send_audio_capability_state_bits(ChiakiSession *session, uint32_t available_bits);
/** PS Now: open the PS4 title's Application Saved Data Management screen. */
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_open_saved_data(ChiakiSession *session);
/** PS5 cloud: a raw "psaction:" deep link (background / overlay state, accessibility settings). */
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_send_raw_deep_link(ChiakiSession *session, const char *text);
/** PS5: switch the running stream's main audio to 3D Audio (true) or plain stereo (false). */
CHIAKI_EXPORT ChiakiErrorCode chiaki_session_set_audio_3d(ChiakiSession *session, bool enabled);
/** TEMPORARY experiment (Debug switch): PS Now PS4 titles connect as a PS4 Remote Play client - pads announced as
 *  DUALSHOCK4 and only Takion v15 offered - to see whether v15 allocates and whether a padspk lane comes with it.
 *  Process-wide, read when a session connects. */
CHIAKI_EXPORT void chiaki_session_set_psnow_orbis_test(bool enabled);
CHIAKI_EXPORT bool chiaki_session_psnow_orbis_test(void);

static inline void chiaki_session_set_event_cb(ChiakiSession *session, ChiakiEventCallback cb, void *user)
{
	session->event_cb = cb;
	session->event_cb_user = user;
}

static inline void chiaki_session_set_video_sample_cb(ChiakiSession *session, ChiakiVideoSampleCallback cb, void *user)
{
	session->video_sample_cb = cb;
	session->video_sample_cb_user = user;
}

/**
 * @param sink contents are copied
 */
static inline void chiaki_session_set_audio_sink(ChiakiSession *session, ChiakiAudioSink *sink)
{
	session->audio_sink = *sink;
}

/**
 * @param sink contents are copied
 */
static inline void chiaki_session_set_haptics_sink(ChiakiSession *session, ChiakiAudioSink *sink)
{
	session->haptics_sinks[0] = *sink;
}

/**
 * HD-haptics sink for controller slot @p pad (0..CHIAKI_CONTROLLERS_MAX-1), fed by audio lane type 2 + pad.
 * @param sink contents are copied
 */
static inline void chiaki_session_set_haptics_sink_for_pad(ChiakiSession *session, uint8_t pad, ChiakiAudioSink *sink)
{
	if(pad < CHIAKI_CONTROLLERS_MAX)
		session->haptics_sinks[pad] = *sink;
}

/**
 * @param sink contents are copied
 */
static inline void chiaki_session_set_pad_speaker_sink(ChiakiSession *session, ChiakiAudioSink *sink)
{
	session->pad_speaker_sinks[0] = *sink;
}

/**
 * Pad-speaker sink for controller slot @p pad (0..CHIAKI_CONTROLLERS_MAX-1), fed by audio lane type 6 + pad.
 * @param sink contents are copied
 */
static inline void chiaki_session_set_pad_speaker_sink_for_pad(ChiakiSession *session, uint8_t pad, ChiakiAudioSink *sink)
{
	if(pad < CHIAKI_CONTROLLERS_MAX)
		session->pad_speaker_sinks[pad] = *sink;
}

/**
 * @param sink contents are copied
 */
static inline void chiaki_session_ctrl_set_display_sink(ChiakiSession *session, ChiakiCtrlDisplaySink *sink)
{
	session->display_sink = *sink;
}

#ifdef __cplusplus
}
#endif

#endif // CHIAKI_SESSION_H
