// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL


#include "chiaki/common.h"
#include <chiaki/streamconnection.h>
#include <chiaki/session.h>
#include <chiaki/launchspec.h>
#include <chiaki/v23.h>
#include <chiaki/base64.h>
#include <chiaki/audio.h>
#include <chiaki/video.h>
#include <chiaki/time.h>

#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>
#include <assert.h>
#ifndef _WIN32
#include <unistd.h>
#include <sys/types.h>
#include <sys/socket.h>
#include <netdb.h>
#endif

#include <takion.pb.h>
#include <pb_encode.h>
#include <pb_decode.h>
#include <pb.h>

#include "utils.h"
#include "pb_utils.h"


#define STREAM_CONNECTION_PORT 9296

#define EXPECT_TIMEOUT_MS 5000

#define HEARTBEAT_INTERVAL_MS 1000


typedef enum {
	STATE_IDLE,
	STATE_TAKION_CONNECT,
	STATE_EXPECT_PROTOCOL_ACK,
	STATE_EXPECT_BANG,
	STATE_EXPECT_STREAMINFO
} StreamConnectionState;

void chiaki_session_send_event(ChiakiSession *session, ChiakiEvent *event);

static void stream_connection_takion_cb(ChiakiTakionEvent *event, void *user);
static void stream_connection_takion_data(ChiakiStreamConnection *stream_connection, ChiakiTakionMessageDataType data_type, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_protobuf(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_rumble(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_pad_info(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_trigger_effects(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static ChiakiErrorCode stream_connection_send_big(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_controller_connection(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_one_controller_connection(
	ChiakiStreamConnection *stream_connection, bool send_id, int32_t controller_id, int controller_type);
static ChiakiErrorCode stream_connection_send_header_request_audio(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_audio_state(ChiakiStreamConnection *stream_connection, int type, uint32_t bits);
static ChiakiErrorCode stream_connection_enable_microphone(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_disconnect(ChiakiStreamConnection *stream_connection);
static void stream_connection_takion_data_idle(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_expect_bang(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_expect_protocol_ack(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static void stream_connection_takion_data_expect_streaminfo(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size);
static ChiakiErrorCode stream_connection_send_protocol_request(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_streaminfo_ack(ChiakiStreamConnection *stream_connection);
static ChiakiErrorCode stream_connection_send_audio_capture(ChiakiStreamConnection *stream_connection, bool server_side);
static void stream_connection_takion_av(ChiakiStreamConnection *stream_connection, ChiakiTakionAVPacket *packet);
static ChiakiErrorCode stream_connection_send_heartbeat(ChiakiStreamConnection *stream_connection);

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_init(ChiakiStreamConnection *stream_connection, ChiakiSession *session, double packet_loss_max)
{
	stream_connection->session = session;
	stream_connection->log = session->log;
	stream_connection->packet_loss_max = packet_loss_max;

	stream_connection->measured_bitrate = 0.0;
	stream_connection->measured_rtt = 0.0;
	stream_connection->measured_loss = 0.0;
	stream_connection->measured_ping_rtt = 0.0;
	stream_connection->ping_probe_pending = false;
	stream_connection->ping_probe_seq_num = 0;
	stream_connection->ping_probe_send_time_us = 0;

	stream_connection->ecdh_secret = NULL;
	stream_connection->gkcrypt_remote = NULL;
	stream_connection->gkcrypt_local = NULL;
	stream_connection->streaminfo_early_buf = NULL;
	stream_connection->streaminfo_early_buf_size = 0;
	stream_connection->player_index = 0;
	memset(stream_connection->led_state, 0, sizeof(stream_connection->led_state));
	memset(stream_connection->pad_led_state, 0, sizeof(stream_connection->pad_led_state));
	memset(stream_connection->pad_led_known, 0, sizeof(stream_connection->pad_led_known));
	memset(stream_connection->pad_seen, 0, sizeof(stream_connection->pad_seen));

	stream_connection->haptic_intensity = Strong;
	stream_connection->trigger_intensity = Strong;
	memset(stream_connection->motion_settings, 0, sizeof(stream_connection->motion_settings));
	stream_connection->motion_settings_known = false;

	ChiakiErrorCode err = chiaki_mutex_init(&stream_connection->state_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
		goto error;

	err = chiaki_cond_init(&stream_connection->state_cond);
	if(err != CHIAKI_ERR_SUCCESS)
		goto error_state_mutex;

	err = chiaki_packet_stats_init(&stream_connection->packet_stats);
	if(err != CHIAKI_ERR_SUCCESS)
		goto error_state_cond;

	stream_connection->video_receiver = NULL;
	stream_connection->audio_receiver = NULL;
	stream_connection->haptics_receiver = NULL;

	err = chiaki_mutex_init(&stream_connection->feedback_sender_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
		goto error_packet_stats;
	stream_connection->feedback_state_seq_num = 0;
	stream_connection->feedback_history_seq_num = 0;
	err = chiaki_mutex_init(&stream_connection->feedback_seq_mutex, false);
	if(err != CHIAKI_ERR_SUCCESS)
		goto error_feedback_sender_mutex;

	stream_connection->state = STATE_IDLE;
	stream_connection->state_finished = false;
	stream_connection->state_failed = false;
	stream_connection->should_stop = false;
	stream_connection->remote_disconnected = false;
	stream_connection->remote_disconnect_reason = NULL;

	return CHIAKI_ERR_SUCCESS;

error_feedback_sender_mutex:
	chiaki_mutex_fini(&stream_connection->feedback_sender_mutex);
error_packet_stats:
	chiaki_packet_stats_fini(&stream_connection->packet_stats);
error_state_cond:
	chiaki_cond_fini(&stream_connection->state_cond);
error_state_mutex:
	chiaki_mutex_fini(&stream_connection->state_mutex);
error:
	return err;
}

CHIAKI_EXPORT void chiaki_stream_connection_fini(ChiakiStreamConnection *stream_connection)
{
	free(stream_connection->remote_disconnect_reason);

	chiaki_gkcrypt_free(stream_connection->gkcrypt_remote);
	chiaki_gkcrypt_free(stream_connection->gkcrypt_local);

	free(stream_connection->ecdh_secret);
	if (stream_connection->congestion_control.thread.thread)
		chiaki_congestion_control_stop(&stream_connection->congestion_control);

	chiaki_packet_stats_fini(&stream_connection->packet_stats);

	chiaki_mutex_fini(&stream_connection->feedback_seq_mutex);
	chiaki_mutex_fini(&stream_connection->feedback_sender_mutex);

	chiaki_cond_fini(&stream_connection->state_cond);
	chiaki_mutex_fini(&stream_connection->state_mutex);
}

static bool state_finished_cond_check(void *user)
{
	ChiakiStreamConnection *stream_connection = user;
	return stream_connection->state_finished || stream_connection->should_stop || stream_connection->remote_disconnected;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_run(ChiakiStreamConnection *stream_connection, chiaki_socket_t *socket)
{
	ChiakiSession *session = stream_connection->session;
	ChiakiErrorCode err;

	ChiakiTakionConnectInfo takion_info;
	takion_info.log = stream_connection->log;
	takion_info.disable_audio_video = stream_connection->session->connect_info.disable_audio_video;
	takion_info.close_socket = true;
	if(!socket)
	{
		takion_info.sa_len = session->connect_info.host_addrinfo_selected->ai_addrlen;
		takion_info.sa = malloc(takion_info.sa_len);
		if(!takion_info.sa)
			return CHIAKI_ERR_MEMORY;
		memcpy(takion_info.sa, session->connect_info.host_addrinfo_selected->ai_addr, takion_info.sa_len);
		// Cloud streaming: use API-provided port, Remote play: use default port
		const bool is_cloud = chiaki_service_type_is_cloud(session->service_type);
		uint16_t port = (is_cloud && session->cloud_port > 0) ? session->cloud_port : STREAM_CONNECTION_PORT;
		CHIAKI_LOGI(session->log, "Setting Takion connection port=%u (service_type=%s, cloud_port=%u)", 
			port, chiaki_service_type_string(session->service_type), session->cloud_port);
		err = set_port(takion_info.sa, htons(port));
		assert(err == CHIAKI_ERR_SUCCESS);
	}
	takion_info.ip_dontfrag = session->dontfrag;

	// Cloud Play and Remote Play should behave identically (except PSN wrapper)
	takion_info.enable_crypt = true; // Both use encryption
	takion_info.enable_dualsense = session->connect_info.enable_dualsense;
	// Cloud streaming: Kratos/PSNOW uses v9; PSCLOUD uses v19.
	// Remote play: PS5 stream Takion uses v12, PS4 uses v9 (matches chiaki-ng streamconnection).
	if(chiaki_service_type_is_cloud(session->service_type))
#if CHIAKI_CLOUD_TAKION_V23
		takion_info.protocol_version = session->service_type == CHIAKI_SERVICE_TYPE_PSCLOUD
			? CHIAKI_CLOUD_TAKION_VER
			: ((session->service_type == CHIAKI_SERVICE_TYPE_PSNOW
				&& chiaki_target_is_ps5(session->target)) ? CHIAKI_KRATOS_TAKION_VER : 9);
#else
		takion_info.protocol_version = (session->service_type == CHIAKI_SERVICE_TYPE_PSCLOUD) ? 12 : 9;
#endif
	else
		/*
		 * Remote Play. PS5 was pinned to 12, where Takion feature 10 is DENIED
		 * and the server strips the channel named "padspk" by name
		 * (remoteplay_server 0x21BFD7 / 0x21C001). Feature 10 is permitted for
		 * categories 15..20; 19 also clears feature 15/16. Verified on local
		 * Remote Play: v19 + the full audioSettings declaration yields ten
		 * lanes (types 0,1,2-5,6-9). See PS5_PROGRESS.md sections 18 and 22.
		 * Category 13+ requires P-521 (feature 5), which lib/src/ecdh.c has.
		 */
		takion_info.protocol_version = chiaki_target_is_ps5(session->target)
			? CHIAKI_RP_TAKION_VER : 9;
	takion_info.service_type = session->service_type;
	takion_info.psn_wrapper_type = chiaki_service_type_is_cloud(session->service_type) ? session->cloud_psn_wrapper_type : 0;
	takion_info.is_ping_handshake = false; // This is normal streaming, not a ping handshake
	
	if(chiaki_service_type_is_cloud(session->service_type))
		CHIAKI_LOGI(session->log, "Cloud Play PSN wrapper type: 0x%02x (from private IP last octet)", session->cloud_psn_wrapper_type);
	
	CHIAKI_LOGI(session->log, "Takion config: enable_crypt=%d, protocol_version=%u, protocol=%s",
		takion_info.enable_crypt, takion_info.protocol_version,
		chiaki_service_type_is_cloud(session->service_type) ? "Cloud Play" : "Remote Play");

	takion_info.cb = stream_connection_takion_cb;
	takion_info.cb_user = stream_connection;

	err = chiaki_mutex_lock(&stream_connection->state_mutex);
	assert(err == CHIAKI_ERR_SUCCESS);

#define CHECK_STOP(quit_label) do { \
	if(stream_connection->should_stop) \
	{ \
		goto quit_label; \
	} } while(0)

	stream_connection->audio_receiver = chiaki_audio_receiver_new(session, &stream_connection->packet_stats);
	if(!stream_connection->audio_receiver)
	{
		CHIAKI_LOGE(session->log, "StreamConnection failed to initialize Audio Receiver");
		if(!socket)
			free(takion_info.sa);
		chiaki_mutex_unlock(&stream_connection->state_mutex);
		return CHIAKI_ERR_UNKNOWN;
	}

	stream_connection->haptics_receiver = chiaki_audio_receiver_new(session, NULL);
	if(!stream_connection->haptics_receiver)
	{
		CHIAKI_LOGE(session->log, "StreamConnection failed to initialize Haptics Receiver");
		err = CHIAKI_ERR_UNKNOWN;
		chiaki_mutex_unlock(&stream_connection->state_mutex);
		goto err_audio_receiver;
	}

	stream_connection->video_receiver = chiaki_video_receiver_new(session, &stream_connection->packet_stats);
	if(!stream_connection->video_receiver)
	{
		CHIAKI_LOGE(session->log, "StreamConnection failed to initialize Video Receiver");
		err = CHIAKI_ERR_UNKNOWN;
		chiaki_mutex_unlock(&stream_connection->state_mutex);
		goto err_haptics_receiver;
	}

	stream_connection->state = STATE_TAKION_CONNECT;
	stream_connection->state_finished = false;
	stream_connection->state_failed = false;
	err = chiaki_takion_connect(&stream_connection->takion, &takion_info, socket);

	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(session->log, "StreamConnection connect failed");
		chiaki_mutex_unlock(&stream_connection->state_mutex);
		goto err_video_receiver;
	}

	err = chiaki_congestion_control_start(&stream_connection->congestion_control, &stream_connection->takion, &stream_connection->packet_stats, stream_connection->packet_loss_max);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(session->log, "StreamConnection failed to start Congestion Control");
		goto close_takion;
	}

	err = chiaki_cond_timedwait_pred(&stream_connection->state_cond, &stream_connection->state_mutex, EXPECT_TIMEOUT_MS, state_finished_cond_check, stream_connection);
	assert(err == CHIAKI_ERR_SUCCESS || err == CHIAKI_ERR_TIMEOUT);
	CHECK_STOP(close_takion);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(session->log, "StreamConnection Takion connect failed");
		goto err_congestion_control;
	}

	CHIAKI_LOGI(session->log, "StreamConnection sending big");
	/* A physical PS5 does not simply put v14 in BIG for a Kratos blade.  It
	 * advertises its complete Takion ladder and consumes the server's selected
	 * version first.  The allocator already received the same ladder in the
	 * launch specification; perform the matching on-wire negotiation here. */
	if(session->service_type == CHIAKI_SERVICE_TYPE_PSNOW && chiaki_target_is_ps5(session->target))
	{
		stream_connection->state = STATE_EXPECT_PROTOCOL_ACK;
		stream_connection->state_finished = false;
		stream_connection->state_failed = false;
		err = stream_connection_send_protocol_request(stream_connection);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			CHIAKI_LOGE(session->log, "StreamConnection failed to send Takion protocol request");
			goto disconnect;
		}
		err = chiaki_cond_timedwait_pred(&stream_connection->state_cond, &stream_connection->state_mutex,
			EXPECT_TIMEOUT_MS, state_finished_cond_check, stream_connection);
		CHECK_STOP(disconnect);
		if(!stream_connection->state_finished || stream_connection->state_failed)
		{
			CHIAKI_LOGE(session->log, "StreamConnection did not receive an accepted Takion protocol selection");
			err = CHIAKI_ERR_UNKNOWN;
			goto disconnect;
		}
		CHIAKI_LOGI(session->log, "StreamConnection negotiated Takion v%u before BIG", stream_connection->takion.version);
	}

	stream_connection->state = STATE_EXPECT_BANG;
	stream_connection->state_finished = false;
	stream_connection->state_failed = false;
	err = stream_connection_send_big(stream_connection);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(session->log, "StreamConnection failed to send big");
		goto disconnect;
	}

	err = chiaki_cond_timedwait_pred(&stream_connection->state_cond, &stream_connection->state_mutex, EXPECT_TIMEOUT_MS, state_finished_cond_check, stream_connection);
	assert(err == CHIAKI_ERR_SUCCESS || err == CHIAKI_ERR_TIMEOUT);
	CHECK_STOP(disconnect);

	if(!stream_connection->state_finished)
	{
		if(err == CHIAKI_ERR_TIMEOUT)
			CHIAKI_LOGE(session->log, "StreamConnection bang receive timeout");

		CHIAKI_LOGE(session->log, "StreamConnection didn't receive bang or failed to handle it");
		err = CHIAKI_ERR_UNKNOWN;
		goto disconnect;
	}
	CHIAKI_LOGI(session->log, "StreamConnection successfully received bang");
	stream_connection->state = STATE_EXPECT_STREAMINFO;
	stream_connection->state_finished = false;
	stream_connection->state_failed = false;
	if(stream_connection->streaminfo_early_buf)
	{
		stream_connection_takion_data_expect_streaminfo(stream_connection, stream_connection->streaminfo_early_buf, stream_connection->streaminfo_early_buf_size);
		free(stream_connection->streaminfo_early_buf);
		stream_connection->streaminfo_early_buf = NULL;
	}
	if(!stream_connection->state_finished)
		err = chiaki_cond_timedwait_pred(&stream_connection->state_cond, &stream_connection->state_mutex, EXPECT_TIMEOUT_MS, state_finished_cond_check, stream_connection);
	assert(err == CHIAKI_ERR_SUCCESS || err == CHIAKI_ERR_TIMEOUT);
	CHECK_STOP(disconnect);

	if(!stream_connection->state_finished)
	{
		if(err == CHIAKI_ERR_TIMEOUT)
			CHIAKI_LOGE(session->log, "StreamConnection streaminfo receive timeout");

		CHIAKI_LOGE(session->log, "StreamConnection didn't receive streaminfo");
		err = CHIAKI_ERR_UNKNOWN;
		goto disconnect;
	}

	CHIAKI_LOGI(session->log, "StreamConnection successfully received streaminfo");

	err = chiaki_mutex_lock(&stream_connection->feedback_sender_mutex);
	assert(err == CHIAKI_ERR_SUCCESS);
	for(uint8_t controller_id = 0; controller_id < CHIAKI_CONTROLLERS_MAX; controller_id++)
	{
		if(!session->controller_connected[controller_id])
			continue;
		err = chiaki_feedback_sender_init(&stream_connection->feedback_sender[controller_id],
				&stream_connection->takion, controller_id,
				&stream_connection->feedback_state_seq_num,
				&stream_connection->feedback_history_seq_num,
				&stream_connection->feedback_seq_mutex);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			for(uint8_t cleanup_id = 0; cleanup_id < controller_id; cleanup_id++)
			{
				if(stream_connection->feedback_sender_active[cleanup_id])
				{
					stream_connection->feedback_sender_active[cleanup_id] = false;
					chiaki_feedback_sender_fini(&stream_connection->feedback_sender[cleanup_id]);
				}
			}
			chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);
			CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to start Feedback Sender for controller %u", controller_id);
			goto disconnect;
		}
		stream_connection->feedback_sender_active[controller_id] = true;
		chiaki_feedback_sender_set_controller_state(&stream_connection->feedback_sender[controller_id],
				&session->controller_state[controller_id]);
	}
	chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);

	stream_connection->state = STATE_IDLE;
	stream_connection->state_finished = false;
	stream_connection->state_failed = false;

	ChiakiEvent event = { 0 };
	event.type = CHIAKI_EVENT_CONNECTED;
	chiaki_mutex_unlock(&stream_connection->state_mutex);
	chiaki_session_send_event(session, &event);
	err = chiaki_mutex_lock(&stream_connection->state_mutex);
	assert(err == CHIAKI_ERR_SUCCESS);

	while(true)
	{
		err = chiaki_cond_timedwait_pred(&stream_connection->state_cond, &stream_connection->state_mutex, HEARTBEAT_INTERVAL_MS, state_finished_cond_check, stream_connection);
		if(err != CHIAKI_ERR_TIMEOUT)
			break;

		err = stream_connection_send_heartbeat(stream_connection);
		if(err != CHIAKI_ERR_SUCCESS)
			CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to send heartbeat");
		else
			CHIAKI_LOGV(stream_connection->log, "StreamConnection sent heartbeat");
	}

	err = chiaki_mutex_lock(&stream_connection->feedback_sender_mutex);
	assert(err == CHIAKI_ERR_SUCCESS);
	for(uint8_t controller_id = 0; controller_id < CHIAKI_CONTROLLERS_MAX; controller_id++)
	{
		if(stream_connection->feedback_sender_active[controller_id])
		{
			stream_connection->feedback_sender_active[controller_id] = false;
			chiaki_feedback_sender_fini(&stream_connection->feedback_sender[controller_id]);
		}
	}
	chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);

	err = CHIAKI_ERR_SUCCESS;

disconnect:
	CHIAKI_LOGI(session->log, "StreamConnection is disconnecting");
	if(stream_connection->streaminfo_early_buf)
	{
		free(stream_connection->streaminfo_early_buf);
		stream_connection->streaminfo_early_buf = NULL;
	}
	stream_connection_send_disconnect(stream_connection);

	if(stream_connection->should_stop)
	{
		CHIAKI_LOGI(stream_connection->log, "StreamConnection was requested to stop");
		err = CHIAKI_ERR_CANCELED;
	}
	else if(stream_connection->remote_disconnected)
	{
		CHIAKI_LOGI(stream_connection->log, "StreamConnection closing after Remote disconnected");
		err = CHIAKI_ERR_DISCONNECTED;
	}

err_congestion_control:
	chiaki_congestion_control_stop(&stream_connection->congestion_control);

close_takion:
	chiaki_mutex_unlock(&stream_connection->state_mutex);

	chiaki_takion_close(&stream_connection->takion);
	CHIAKI_LOGI(session->log, "StreamConnection closed takion");

err_video_receiver:
	chiaki_mutex_lock(&stream_connection->state_mutex);
	chiaki_video_receiver_free(stream_connection->video_receiver);
	stream_connection->video_receiver = NULL;
	chiaki_mutex_unlock(&stream_connection->state_mutex);

err_haptics_receiver:
	chiaki_mutex_lock(&stream_connection->state_mutex);
	chiaki_audio_receiver_free(stream_connection->haptics_receiver);
	stream_connection->haptics_receiver = NULL;
	chiaki_mutex_unlock(&stream_connection->state_mutex);

err_audio_receiver:
	chiaki_mutex_lock(&stream_connection->state_mutex);
	chiaki_audio_receiver_free(stream_connection->audio_receiver);
	stream_connection->audio_receiver = NULL;
	chiaki_mutex_unlock(&stream_connection->state_mutex);
	if(!socket)
		free(takion_info.sa);
	return err;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_stop(ChiakiStreamConnection *stream_connection)
{
	ChiakiErrorCode err = chiaki_mutex_lock(&stream_connection->state_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	stream_connection->should_stop = true;
	ChiakiErrorCode unlock_err = chiaki_mutex_unlock(&stream_connection->state_mutex);
	err = chiaki_cond_signal(&stream_connection->state_cond);
	return err == CHIAKI_ERR_SUCCESS ? unlock_err : err;
}

static void stream_connection_takion_cb(ChiakiTakionEvent *event, void *user)
{
	ChiakiStreamConnection *stream_connection = user;
	switch(event->type)
	{
		case CHIAKI_TAKION_EVENT_TYPE_CONNECTED:
		case CHIAKI_TAKION_EVENT_TYPE_DISCONNECT:
			chiaki_mutex_lock(&stream_connection->state_mutex);
			if(stream_connection->state == STATE_TAKION_CONNECT)
			{
				stream_connection->state_finished = event->type == CHIAKI_TAKION_EVENT_TYPE_CONNECTED;
				stream_connection->state_failed = event->type == CHIAKI_TAKION_EVENT_TYPE_DISCONNECT;
				chiaki_cond_signal(&stream_connection->state_cond);
			}
			chiaki_mutex_unlock(&stream_connection->state_mutex);
			break;
		case CHIAKI_TAKION_EVENT_TYPE_DATA:
			stream_connection_takion_data(stream_connection, event->data.data_type, event->data.buf, event->data.buf_size);
			break;
		case CHIAKI_TAKION_EVENT_TYPE_DATA_ACK:
			if(stream_connection->ping_probe_pending && event->data_ack.seq_num == stream_connection->ping_probe_seq_num)
			{
				uint64_t rtt_us = chiaki_time_now_monotonic_us() - stream_connection->ping_probe_send_time_us;
				stream_connection->measured_ping_rtt = (double)rtt_us / 1000.0;
				stream_connection->ping_probe_pending = false;
			}
			break;
		case CHIAKI_TAKION_EVENT_TYPE_AV:
			stream_connection_takion_av(stream_connection, event->av);
			break;
		default:
			break;
	}
}

static void stream_connection_takion_data(ChiakiStreamConnection *stream_connection, ChiakiTakionMessageDataType data_type, uint8_t *buf, size_t buf_size)
{
	switch(data_type)
	{
		case CHIAKI_TAKION_MESSAGE_DATA_TYPE_PROTOBUF:
			stream_connection_takion_data_protobuf(stream_connection, buf, buf_size);
			break;
		case CHIAKI_TAKION_MESSAGE_DATA_TYPE_RUMBLE:
			stream_connection_takion_data_rumble(stream_connection, buf, buf_size);
			break;
		case CHIAKI_TAKION_MESSAGE_DATA_TYPE_PAD_INFO:
			stream_connection_takion_data_pad_info(stream_connection, buf, buf_size);
			break;
		case CHIAKI_TAKION_MESSAGE_DATA_TYPE_TRIGGER_EFFECTS:
			stream_connection_takion_data_trigger_effects(stream_connection, buf, buf_size);
			break;
		default:
			break;
	}
}

static void stream_connection_takion_data_protobuf(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	chiaki_mutex_lock(&stream_connection->state_mutex);
	switch(stream_connection->state)
	{
		case STATE_EXPECT_PROTOCOL_ACK:
			stream_connection_takion_data_expect_protocol_ack(stream_connection, buf, buf_size);
			break;
		case STATE_EXPECT_BANG:
			stream_connection_takion_data_expect_bang(stream_connection, buf, buf_size);
			break;
		case STATE_EXPECT_STREAMINFO:
			stream_connection_takion_data_expect_streaminfo(stream_connection, buf, buf_size);
			break;
		default: // STATE_IDLE
			stream_connection_takion_data_idle(stream_connection, buf, buf_size);
			break;
	}
	chiaki_mutex_unlock(&stream_connection->state_mutex);
}

static ChiakiErrorCode stream_connection_send_protocol_request(ChiakiStreamConnection *stream_connection)
{
	/* Exact PS5 GKP order. The server selects the highest compatible version;
	 * the currently allocated Kratos blade selects v13. */
	static const int32_t ps5_versions[] = { 9, 10, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 23 };
	/* PS4-identity experiment (Debug switch): the same full ladder. Offering v15 alone (2026-10-28, Tab S9) got
	 * "selected 0" from the Kratos blade - it does not speak v15 - so the blade picks its own version and the run
	 * shows whether the PS4 identity alone changes the audio lanes */
	const bool orbis_test = chiaki_session_psnow_orbis_test();
	List versions;
	memset(&versions, 0, sizeof(versions));
	versions.num_items = (int32_t)(sizeof(ps5_versions) / sizeof(ps5_versions[0]));
	memcpy(versions.items, ps5_versions, sizeof(ps5_versions));

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	msg.type = tkproto_TakionMessage_PayloadType_TAKIONPROTOCOLREQUEST;
	msg.has_takion_protocol_request = true;
	msg.takion_protocol_request.supported_takion_versions.arg = &versions;
	msg.takion_protocol_request.supported_takion_versions.funcs.encode = chiaki_pb_encode_list;

	uint8_t buf[64];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
		return CHIAKI_ERR_UNKNOWN;
	if(orbis_test)
		CHIAKI_LOGI(stream_connection->log, "ORBIS TEST: sending the full Takion protocol ladder (9,10,11,13..21,23)");
	else
		CHIAKI_LOGI(stream_connection->log, "Sending PS5 Takion protocol ladder (9,10,11,13..21,23)");
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

static void stream_connection_takion_data_expect_protocol_ack(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	pb_istream_t stream = pb_istream_from_buffer(buf, buf_size);
	if(!pb_decode(&stream, tkproto_TakionMessage_fields, &msg)
			|| msg.type != tkproto_TakionMessage_PayloadType_TAKIONPROTOCOLREQUESTACK
			|| !msg.has_takion_protocol_request_ack)
	{
		CHIAKI_LOGW(stream_connection->log, "Expected Takion protocol selection ACK; received another message");
		return;
	}

	uint32_t selected = msg.takion_protocol_request_ack.takion_protocol_version;
	CHIAKI_LOGI(stream_connection->log, "Server selected Takion protocol version %u", selected);
	/* The current PS5-on-Kratos session has already initialized P-521.  Versions
	 * below 13 use the older curve and cannot safely share this BIG. */
	/* v15 only in the PS4-identity experiment: below 20 it keeps the v12 AV layout (no extended header) */
	const uint32_t max_selected = chiaki_session_psnow_orbis_test() ? 15 : 14;
	if(selected < 13 || selected > max_selected)
	{
		CHIAKI_LOGE(stream_connection->log, "Kratos selected unsupported version %u (expected 13..%u)", selected, max_selected);
		stream_connection->state_failed = true;
	}
	else
	{
		stream_connection->takion.version = selected;
		stream_connection->state_finished = true;
	}
	chiaki_cond_signal(&stream_connection->state_cond);
}

/*
 * The console pad a rumble / trigger effects message is for, from its first (selector) byte, as libchiaki-core reads it
 * (ClientInbound::fixed_controller_index): from Takion v16 only the low nibble is the index, then masked to the four
 * pads. The raw byte was used as the pad: with any high bit set (v19 PS5 Remote Play) it matched no controller and the
 * rumble - PS4 games' only vibration - was dropped.
 */
static uint8_t stream_connection_selector_pad(ChiakiStreamConnection *stream_connection, uint8_t selector)
{
	uint8_t index = stream_connection->takion.version >= 16 ? (selector & 0x0f) : selector;
	return index & 0x03;
}

static void stream_connection_takion_data_rumble(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	if(buf_size < 3)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection got rumble packet with size %#llx < 3",
				(unsigned long long)buf_size);
		return;
	}
	ChiakiEvent event = { 0 };
	event.type = CHIAKI_EVENT_RUMBLE;
	event.pad = stream_connection_selector_pad(stream_connection, buf[0]);
	/* the first few since the app started: which selector byte the console sends and the pad it maps to (PS4 games' rumble) */
	static unsigned rumble_logged = 0;
	if(rumble_logged < 6)
	{
		rumble_logged++;
		CHIAKI_LOGI(stream_connection->log, "Rumble: selector=0x%02x -> pad %u, left=%u right=%u (takion v%u)",
				buf[0], (unsigned)event.pad, buf[1], buf[2], (unsigned)stream_connection->takion.version);
	}
	event.rumble.unknown = buf[0];
	event.rumble.left = buf[1];
	event.rumble.right = buf[2];
	chiaki_session_send_event(stream_connection->session, &event);
}


static void stream_connection_takion_data_trigger_effects(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	if(buf_size < 25)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection got trigger effects packet with size %#llx < 25",
				(unsigned long long)buf_size);
		return;
	}
	ChiakiEvent event = { 0 };
	event.type = CHIAKI_EVENT_TRIGGER_EFFECTS;
	event.pad = stream_connection_selector_pad(stream_connection, buf[0]);
	event.trigger_effects.type_left = buf[1];
	event.trigger_effects.type_right = buf[2];
	memcpy(&event.trigger_effects.left, buf + 5, 10);
	memcpy(&event.trigger_effects.right, buf + 15, 10);
	chiaki_session_send_event(stream_connection->session, &event);
}

static char* DualSenseIntensity(ChiakiDualSenseEffectIntensity intensity)
{
	switch(intensity)
	{
		case Strong:
			return "Strong";
			break;
		case Weak:
			return "Weak";
			break;
		case Medium:
			return "Medium";
			break;
		case Off:
			return "Off";
			break;
		default:
			return "Invalid";
			break;
	}
}
static void stream_connection_takion_data_pad_info(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	CHIAKI_LOGV(stream_connection->log, "Pad info packet: ");
	chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_VERBOSE, buf, buf_size);

	/* One row per console pad (multiplayer spec 6.4). row[0] is the PAD, not a player index: with two players the
	 * rows alternate, and treating row[0] as one global player index / colour flipped both every repeat.
	 * Lengths overlap, so test in this order: 17 -> row at 0 with user id; >= 12 -> row at 8, user id when > 15;
	 * 7 -> row at 0, no user id (PS4). */
	size_t off;
	bool has_user;
	if(buf_size == 0x11) { off = 0; has_user = true; }
	else if(buf_size >= 12) { off = 8; has_user = buf_size > 15; }
	else if(buf_size == 7) { off = 0; has_user = false; }
	else
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection got pad info with unexpected size %#llx", (unsigned long long)buf_size);
		return;
	}
	const uint8_t *row = buf + off;
	size_t row_size = buf_size - off;
	uint8_t pad = row[0];
	if(pad >= CHIAKI_CONTROLLERS_MAX)
		return;

	if(pad == 0 && row_size >= 14)
	{
		/* stream-wide settings: taken from pad 0's row only so two players' rows can't flap them */
		if(row[4])
		{
			CHIAKI_LOGI(stream_connection->log, "Setting motion control origin to current position");
			ChiakiEvent event = { 0 };
			event.type = CHIAKI_EVENT_MOTION_RESET;
			chiaki_session_send_event(stream_connection->session, &event);
		}
		if(stream_connection->haptic_intensity != row[12])
		{
			stream_connection->haptic_intensity = row[12];
			CHIAKI_LOGI(stream_connection->log, "Set haptic intensity to: %s", DualSenseIntensity(stream_connection->haptic_intensity));
			ChiakiEvent event = { 0 };
			event.type = CHIAKI_EVENT_HAPTIC_INTENSITY;
			event.intensity = stream_connection->haptic_intensity;
			chiaki_session_send_event(stream_connection->session, &event);
		}
		if(stream_connection->trigger_intensity != row[13])
		{
			stream_connection->trigger_intensity = row[13];
			CHIAKI_LOGI(stream_connection->log, "Set adaptive trigger intensity to: %s", DualSenseIntensity(stream_connection->trigger_intensity));
			ChiakiEvent event = { 0 };
			event.type = CHIAKI_EVENT_TRIGGER_INTENSITY;
			event.intensity = stream_connection->trigger_intensity;
			chiaki_session_send_event(stream_connection->session, &event);
		}
		/* Bytes 5 and 6: the console's tilt correction and angular velocity dead band, applied to the motion
		 * tracker the way Sony's clients do (libchiaki-core 829fd46e). The first row also logs what the host's
		 * settings are, which shows whether a cloud host sends them at all. */
		if(!stream_connection->motion_settings_known
			|| stream_connection->motion_settings[0] != row[5] || stream_connection->motion_settings[1] != row[6])
		{
			if(!stream_connection->motion_settings_known)
				CHIAKI_LOGI(stream_connection->log, "Pad info from host: haptic intensity %s, trigger intensity %s",
					DualSenseIntensity(row[12]), DualSenseIntensity(row[13]));
			stream_connection->motion_settings_known = true;
			stream_connection->motion_settings[0] = row[5];
			stream_connection->motion_settings[1] = row[6];
			CHIAKI_LOGI(stream_connection->log, "Motion settings: tilt correction %u, dead band %u", row[5], row[6]);
			ChiakiEvent event = { 0 };
			event.type = CHIAKI_EVENT_MOTION_SETTINGS;
			event.motion_settings.tilt_correction = row[5];
			event.motion_settings.angular_velocity_deadband = row[6];
			chiaki_session_send_event(stream_connection->session, &event);
		}
	}

	if(!stream_connection->pad_seen[pad])
	{
		stream_connection->pad_seen[pad] = true;
		if(pad == 0)
			stream_connection->player_index = 0;
		ChiakiEvent event = { 0 };
		event.type = CHIAKI_EVENT_PLAYER_INDEX;
		event.pad = pad;
		event.player_index = pad + 1;
		chiaki_session_send_event(stream_connection->session, &event);
	}

	/* the first rows as they arrive (pad, colour, user byte): which form a host sends and why a colour is or isn't taken */
	static unsigned pad_rows_logged = 0;
	if(pad_rows_logged < 4)
	{
		pad_rows_logged++;
		CHIAKI_LOGI(stream_connection->log, "Pad info row: %zu bytes, pad %u, rgb %02x%02x%02x, user byte %s%02x",
				buf_size, (unsigned)pad, row[1], row[2], row[3], has_user ? "" : "(none) ", row_size >= 8 ? row[7] : 0);
	}

	/* a row with a user id whose user byte is 0 has no user seated: its colour is a placeholder (a multiplayer pad
	 * before anyone joins). Not pad 0 of a cloud stream: that is always the streaming player, and a PS Now host sends
	 * its user byte as 0 - the game's own colour (orange) was dropped and the pad stayed on the neutral blue.
	 * A PS Now host sends 0 for every pad, so none of its pads is a placeholder: player 2's colour never arrived. */
	bool cloud = chiaki_service_type_is_cloud(stream_connection->session->service_type);
	bool psnow = chiaki_service_type_normalize(stream_connection->session->service_type) == CHIAKI_SERVICE_TYPE_PSNOW;
	if(has_user && row_size >= 8 && row[7] == 0 && !(cloud && pad == 0) && !psnow)
		return;
	/* report a colour only when it changed: the console repeats each pad's row on its own schedule */
	if(stream_connection->pad_led_known[pad] && memcmp(row + 1, stream_connection->pad_led_state[pad], 3) == 0)
		return;
	stream_connection->pad_led_known[pad] = true;
	memcpy(stream_connection->pad_led_state[pad], row + 1, 3);
	if(pad == 0)
		memcpy(stream_connection->led_state, row + 1, 3);
	CHIAKI_LOGV(stream_connection->log, "Pad %u LED - red: %x, green: %x, blue: %x", (unsigned int)pad, row[1], row[2], row[3]);
	ChiakiEvent event = { 0 };
	event.type = CHIAKI_EVENT_LED_COLOR;
	event.pad = pad;
	memcpy(event.led_state, row + 1, 3);
	chiaki_session_send_event(stream_connection->session, &event);
}

static void stream_connection_takion_data_handle_disconnect(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	char reason[256];
	ChiakiPBDecodeBuf decode_buf;
	decode_buf.size = 0;
	decode_buf.max_size = sizeof(reason) - 1;
	decode_buf.buf = (uint8_t *)reason;
	msg.disconnect_payload.reason.arg = &decode_buf;
	msg.disconnect_payload.reason.funcs.decode = chiaki_pb_decode_buf;

	pb_istream_t stream = pb_istream_from_buffer(buf, buf_size);
	bool r = pb_decode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!r)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to decode data protobuf");
		chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_ERROR, buf, buf_size);
		return;
	}

	reason[decode_buf.size] = '\0';
	CHIAKI_LOGI(stream_connection->log, "Remote disconnected from StreamConnection with reason \"%s\"", reason);

	stream_connection->remote_disconnected = true;
	free(stream_connection->remote_disconnect_reason);
	stream_connection->remote_disconnect_reason = strdup(reason);
	chiaki_cond_signal(&stream_connection->state_cond);
}

static void stream_connection_takion_data_idle(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	pb_istream_t stream = pb_istream_from_buffer(buf, buf_size);
	bool r = pb_decode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!r)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to decode data protobuf");
		chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_ERROR, buf, buf_size);
		return;
	}

	CHIAKI_LOGV(stream_connection->log, "StreamConnection received data with msg.type == %d", msg.type);
	chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_VERBOSE, buf, buf_size);

	switch (msg.type)
	{
	case tkproto_TakionMessage_PayloadType_DISCONNECT:
		stream_connection_takion_data_handle_disconnect(stream_connection, buf, buf_size);
		break;
	case tkproto_TakionMessage_PayloadType_CONNECTIONQUALITY:
	{
		tkproto_ConnectionQualityPayload q = msg.connection_quality_payload;
		CHIAKI_LOGI(
			stream_connection->log,
			"StreamConnection received connection quality: target_bitrate=%d, "
			"upstream_bitrate=%d, upstream_loss=%.4f, "
			"disable_upstream_audio=%d, rtt=%.4f, loss=%lld",
			 q.target_bitrate, q.upstream_bitrate,
			 q.upstream_loss,
			 q.disable_upstream_audio, q.rtt, q.loss);
		stream_connection->measured_rtt = q.has_rtt ? q.rtt : 0.0;
		stream_connection->measured_loss = q.has_loss ? (double)q.loss : 0.0;
		stream_connection->measured_bitrate = chiaki_stream_stats_bitrate(&stream_connection->video_receiver->frame_processor.stream_stats, stream_connection->session->connect_info.video_profile.max_fps) / 1000000.0;
		CHIAKI_LOGI(stream_connection->log, "StreamConnection measured bitrate: %.4f MBit/s", stream_connection->measured_bitrate);
		chiaki_stream_stats_reset(&stream_connection->video_receiver->frame_processor.stream_stats);
		break;
	}
	case tkproto_TakionMessage_PayloadType_CORRUPTFRAME:
		CHIAKI_LOGE(stream_connection->log, "StreamConnection received corrupt frame from %d to %d",
			msg.corrupt_payload.start, msg.corrupt_payload.end);
		break;
	case tkproto_TakionMessage_PayloadType_STREAMINFOACK:
		CHIAKI_LOGV(stream_connection->log, "StreamConnection received streaminfo ack");
		break;
	default:
		break;
	}
}

static ChiakiErrorCode stream_connection_init_crypt(ChiakiStreamConnection *stream_connection)
{
	ChiakiSession *session = stream_connection->session;

	stream_connection->gkcrypt_local = chiaki_gkcrypt_new(stream_connection->log, CHIAKI_GKCRYPT_KEY_BUF_BLOCKS_DEFAULT, 2, session->handshake_key, stream_connection->ecdh_secret, chiaki_ecdh_secret_size(&session->ecdh));
	if(!stream_connection->gkcrypt_local)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to initialize local GKCrypt with index 2");
		return CHIAKI_ERR_UNKNOWN;
	}
	stream_connection->gkcrypt_remote = chiaki_gkcrypt_new(stream_connection->log, CHIAKI_GKCRYPT_KEY_BUF_BLOCKS_DEFAULT, 3, session->handshake_key, stream_connection->ecdh_secret, chiaki_ecdh_secret_size(&session->ecdh));
	if(!stream_connection->gkcrypt_remote)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to initialize remote GKCrypt with index 3");
		free(stream_connection->gkcrypt_local);
		stream_connection->gkcrypt_local = NULL;
		return CHIAKI_ERR_UNKNOWN;
	}

	chiaki_takion_set_crypt(&stream_connection->takion, stream_connection->gkcrypt_local, stream_connection->gkcrypt_remote);

	return CHIAKI_ERR_SUCCESS;
}

static void log_raw_message(ChiakiLog *log, const char *tag, const uint8_t *buf, size_t buf_size);

static void stream_connection_takion_data_expect_bang(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	log_raw_message(stream_connection->log, "BANG", buf, buf_size);

	/*
	 * 128 was enough for P-256 (65B uncompressed: 0x04 + 32 + 32), which is what
	 * a v12 session negotiates. A real PS5 cloud client negotiates Takion v23 and
	 * the server's BANG then carries a 133-byte key -- uncompressed P-521
	 * (0x04 + 66 + 66), measured in both captures. That does not fit here, so
	 * chiaki_pb_decode_buf would reject it and the whole BANG parse would fail:
	 * v23 could never work while this buffer is 128 bytes, and the failure would
	 * look like "v23 is rejected" rather than "our buffer is too small".
	 */
	char ecdh_pub_key[256];
	ChiakiPBDecodeBuf ecdh_pub_key_buf = { sizeof(ecdh_pub_key), 0, (uint8_t *)ecdh_pub_key };
	char ecdh_sig[64];   /* 32 observed; headroom in case v23 widens it too */
	ChiakiPBDecodeBuf ecdh_sig_buf = { sizeof(ecdh_sig), 0, (uint8_t *)ecdh_sig };

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.bang_payload.ecdh_pub_key.arg = &ecdh_pub_key_buf;
	msg.bang_payload.ecdh_pub_key.funcs.decode = chiaki_pb_decode_buf;
	msg.bang_payload.ecdh_sig.arg = &ecdh_sig_buf;
	msg.bang_payload.ecdh_sig.funcs.decode = chiaki_pb_decode_buf;

	pb_istream_t stream = pb_istream_from_buffer(buf, buf_size);
	bool r = pb_decode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!r)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to decode data protobuf");
		return;
	}

	if(msg.type != tkproto_TakionMessage_PayloadType_BANG || !msg.has_bang_payload)
	{
		if(msg.type == tkproto_TakionMessage_PayloadType_DISCONNECT)
		{
			stream_connection_takion_data_handle_disconnect(stream_connection, buf, buf_size);
			return;
		}
		if(msg.type == tkproto_TakionMessage_PayloadType_STREAMINFO)
		{
			if(!stream_connection->streaminfo_early_buf)
			{
				stream_connection->streaminfo_early_buf = malloc(buf_size);
				memcpy(stream_connection->streaminfo_early_buf, buf, buf_size);
				stream_connection->streaminfo_early_buf_size = buf_size;
				CHIAKI_LOGI(stream_connection->log, "StreamConnection received streaminfo early, saving ...");
				return;
			}

		}
		CHIAKI_LOGW(stream_connection->log, "StreamConnection expected bang payload but received something else: %d", msg.type);
		chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_WARNING, buf, buf_size);
		return;
	}

	CHIAKI_LOGI(stream_connection->log, "BANG received: server_version=%u, token=%u, encrypted_key_accepted=%d, version_accepted=%d",
		msg.bang_payload.server_version, msg.bang_payload.token,
		msg.bang_payload.encrypted_key_accepted, msg.bang_payload.version_accepted);

	if(!msg.bang_payload.version_accepted)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection bang remote didn't accept version (sent client_version=%u, server reports server_version=%u)",
			stream_connection->takion.version, msg.bang_payload.server_version);
		goto error;
	}

	if(!msg.bang_payload.encrypted_key_accepted)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection bang remote didn't accept encrypted key");
		goto error;
	}

	if(!ecdh_pub_key_buf.size)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection didn't get remote ECDH pub key from bang");
		goto error;
	}

	if(!ecdh_sig_buf.size)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection didn't get remote ECDH sig from bang");
		goto error;
	}

	assert(!stream_connection->ecdh_secret);
	stream_connection->ecdh_secret = malloc(CHIAKI_ECDH_SECRET_SIZE_MAX);
	if(!stream_connection->ecdh_secret)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to alloc ECDH secret memory");
		goto error;
	}

	ChiakiErrorCode err = chiaki_ecdh_derive_secret(&stream_connection->session->ecdh,
			stream_connection->ecdh_secret,
			ecdh_pub_key_buf.buf, ecdh_pub_key_buf.size,
			stream_connection->session->handshake_key,
			ecdh_sig_buf.buf, ecdh_sig_buf.size);

	if(err != CHIAKI_ERR_SUCCESS)
	{
		free(stream_connection->ecdh_secret);
		stream_connection->ecdh_secret = NULL;
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to derive secret from bang");
		goto error;
	}

	err = stream_connection_init_crypt(stream_connection);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to init crypt after receiving bang");
		goto error;
	}

	/*
	 * Declare controllers EARLY -- before STREAMINFO, not after.
	 *
	 * Message order in a PS5 cloud capture:
	 *   0.590 BIG -> 0.854 BANG -> 1.554 CONTROLLERCONNECTION -> 1.773 STREAMINFO
	 *
	 * Upstream (and this client) instead send CONTROLLERCONNECTION only after the
	 * STREAMINFO ack -- i.e. after the server has already committed to its channel
	 * list. STREAMINFO is sent exactly once, so that ordering means the server
	 * decides which audio lanes exist while it still believes no DualSense is
	 * attached.
	 *
	 * This matters because the advertisement is per pad SLOT: four haptics lanes
	 * (types 2-5) are handed out to any client, but the four mono 48 kHz lanes a
	 * PS5 gets (types 6-9) are one per pad. A server sizing that list at
	 * advertisement time cannot allocate a speaker lane for a pad it has not been
	 * told about yet.
	 *
	 * The same early-send was tested against a LOCAL console and did nothing --
	 * but that console advertises exactly one 2ch format with no alternatives, so
	 * it has nothing else to give and the negative does not transfer to cloud,
	 * where the server demonstrably offers a menu (12/8/6/2 on type 0).
	 *
	 * CHIAKI_EARLY_CONTROLLERS=<n> declares n controllers (ids 0..n-1).
	 * On Android there is no environment to set, so this defaults to 4 (one per
	 * pad slot, matching the four haptics lanes the server always advertises).
	 * Set it to 0 to restore the original ordering.
	 */
	{
		/*
		 * ISOLATION RUN: default 0 (off).
		 *
		 * With this ON at 4 pads, a session asking maxAudioChannels "7.1.4" came
		 * back with a single 2ch alternative instead of the known-good four
		 * (12/8/6/2) -- and client identity, audioChannels and
		 * preferredNumberAudioChannels were all verified identical to the winning
		 * run, as was the string form of input.controllers. This send is the only
		 * remaining difference, so it is now the suspect for the regression.
		 *
		 * If 12ch returns with this off, then declaring pads before STREAMINFO
		 * measurably CHANGES the audio grant -- downward, but it reaches the
		 * decision, which nothing else we have tried does. That would make the
		 * count and the type worth sweeping (1 pad instead of 4, DUALSHOCK4
		 * instead of DUALSENSE) rather than abandoning.
		 */
		const char *ec = getenv("CHIAKI_EARLY_CONTROLLERS");
		long n = (ec && *ec) ? strtol(ec, NULL, 0) : 0;
		if(n > 0)
		{
			if(n > 8) n = 8;
			int ctype = tkproto_ControllerConnectionPayload_ControllerType_DUALSENSE;
			const char *tenv = getenv("CHIAKI_CONTROLLER_TYPE");
			if(tenv && *tenv)
				ctype = (int)strtol(tenv, NULL, 0);
			for(long i = 0; i < n; i++)
			{
				CHIAKI_LOGI(stream_connection->log,
					"Early CONTROLLERCONNECTION (pre-STREAMINFO): id=%ld type=%d", i, ctype);
				stream_connection_send_one_controller_connection(stream_connection, true, (int32_t)i, ctype);
			}
		}
	}

	/*
	 * AUDIOSTATE, pre-STREAMINFO. This is the negotiation Sony's client speaks and
	 * chiaki never has (PayloadType 33, absent from our proto until now).
	 *
	 * Which audioStateType carries the pad ports is not yet known, so by default we
	 * declare all three plausible ones. FLAGS/PORTSTATES take a port bitmask
	 * (0x3ff = 10 ports, i.e. lanes 0-9); CHANNELNUM takes a count, so it gets 10.
	 *
	 * CHIAKI_AUDIOSTATE=0 disables. CHIAKI_AUDIOSTATE_TYPE / _BITS force a single
	 * (type, value) pair instead, for bisecting once something moves.
	 */
	{
		/* Proven inert: nothing in remoteplay_server ever calls has_audiostate()
		 * (parser case 0x08642A stores at +0x110; zero consumers of has-bit
		 * byte[0x13]&0x40). Off by default; set CHIAKI_AUDIOSTATE=1 to re-enable. */
		const char *as = getenv("CHIAKI_AUDIOSTATE");
		if(as && *as && strtol(as, NULL, 0) != 0)
		{
			const char *ts = getenv("CHIAKI_AUDIOSTATE_TYPE");
			const char *bs = getenv("CHIAKI_AUDIOSTATE_BITS");
			if(ts && *ts)
			{
				uint32_t bits = (bs && *bs) ? (uint32_t)strtoul(bs, NULL, 0) : 0x3ff;
				stream_connection_send_audio_state(stream_connection, (int)strtol(ts, NULL, 0), bits);
			}
			else
			{
				uint32_t bits = (bs && *bs) ? (uint32_t)strtoul(bs, NULL, 0) : 0x3ff;
				stream_connection_send_audio_state(stream_connection, tkproto_AudioStatePayload_AudioStateType_FLAGS, bits);
				stream_connection_send_audio_state(stream_connection, tkproto_AudioStatePayload_AudioStateType_PORTSTATES, bits);
				stream_connection_send_audio_state(stream_connection, tkproto_AudioStatePayload_AudioStateType_CHANNELNUM, 10);
			}
		}
	}

	// stream_connection->state_mutex is expected to be locked by the caller of this function
	stream_connection->state_finished = true;
	chiaki_cond_signal(&stream_connection->state_cond);
	return;
error:
	stream_connection->state_failed = true;
	chiaki_cond_signal(&stream_connection->state_cond);
}

typedef struct decode_resolutions_context_t
{
	ChiakiStreamConnection *stream_connection;
	ChiakiVideoProfile video_profiles[CHIAKI_VIDEO_PROFILES_MAX];
	size_t video_profiles_count;
} DecodeResolutionsContext;

static bool pb_decode_resolution(pb_istream_t *stream, const pb_field_t *field, void **arg)
{
	DecodeResolutionsContext *ctx = *arg;

	tkproto_ResolutionPayload resolution = { 0 };
	ChiakiPBDecodeBufAlloc header_buf = { 0 };
	resolution.video_header.arg = &header_buf;
	resolution.video_header.funcs.decode = chiaki_pb_decode_buf_alloc;
	if(!pb_decode(stream, tkproto_ResolutionPayload_fields, &resolution))
		return false;

	if(!header_buf.buf)
	{
		CHIAKI_LOGE(ctx->stream_connection->session->log, "Failed to decode video header");
		return true;
	}

	uint8_t *header_buf_padded = realloc(header_buf.buf, header_buf.size + CHIAKI_VIDEO_BUFFER_PADDING_SIZE);
	if(!header_buf_padded)
	{
		free(header_buf.buf);
		CHIAKI_LOGE(ctx->stream_connection->session->log, "Failed to realloc video header with padding");
		return true;
	}
	memset(header_buf_padded + header_buf.size, 0, CHIAKI_VIDEO_BUFFER_PADDING_SIZE);

	if(ctx->video_profiles_count >= CHIAKI_VIDEO_PROFILES_MAX)
	{
		CHIAKI_LOGE(ctx->stream_connection->session->log, "Received more resolutions than the maximum");
		return true;
	}

	ChiakiVideoProfile *profile = &ctx->video_profiles[ctx->video_profiles_count++];
	profile->width = resolution.width;
	profile->height = resolution.height;
	profile->header_sz = header_buf.size;
	profile->header = header_buf_padded;
	
	// Log the full profile header for Cloud Play debugging
	if(chiaki_service_type_is_cloud(ctx->stream_connection->session->service_type))
	{
		CHIAKI_LOGI(ctx->stream_connection->session->log, "Cloud Play profile %zu (%ux%u) header (%zu bytes):", 
			ctx->video_profiles_count - 1, profile->width, profile->height, profile->header_sz);
		chiaki_log_hexdump(ctx->stream_connection->session->log, CHIAKI_LOG_INFO, profile->header, profile->header_sz);
	}
	
	return true;
}

/*
 * Decode STREAMINFO's audio_channel list (field 7).
 *
 * Nothing consumes this yet -- it exists to SEE what the server advertises.
 * Without a callback here nanopb skips the field entirely, which is why the
 * channel advertisement has been invisible in every log so far.
 *
 * What we are looking for: a PS5 capture shows ten channels, ours shows five.
 * The extra ones are types 1 and 6-9, all 1ch/48 kHz -- the pad-audio shape.
 * Types 2-5 (2ch/3 kHz) are the haptics lanes we already receive.
 *
 * profileHeader (field 4) is the list of ALTERNATIVE formats the server is
 * willing to serve on that channel, and fecMode (field 5) is how many there
 * are -- so a channel's alternatives show what it could have been, not just
 * what it is. Both are logged for the same reason.
 */
typedef struct decode_audio_channels_context_t
{
	ChiakiStreamConnection *stream_connection;
	size_t count;
	uint32_t type_mask;   /* bit N set = audio_channel_type N was granted */
} DecodeAudioChannelsContext;

typedef struct decode_profile_headers_context_t
{
	ChiakiStreamConnection *stream_connection;
	size_t channel_index;
	size_t count;
} DecodeProfileHeadersContext;

/*
 * An audio header is 14 bytes, big-endian:
 *   [0]      channels
 *   [1]      bits
 *   [2..5]   rate
 *   [6..9]   frame_size
 *   [10..13] unknown
 *
 * Verified against a real console header:
 *   02 10 0000bb80 000001e0 00000001
 *    |  |   48000     480
 *    |  bits=16
 *    channels=2
 */
static void log_audio_header_fields(ChiakiLog *log, const char *tag, const uint8_t *h, size_t sz)
{
	if(sz < CHIAKI_AUDIO_HEADER_SIZE)
	{
		CHIAKI_LOGI(log, "%s  (short header, %zu bytes)", tag, sz);
		return;
	}
	uint32_t rate  = ((uint32_t)h[2] << 24) | ((uint32_t)h[3] << 16) | ((uint32_t)h[4] << 8) | h[5];
	uint32_t frame = ((uint32_t)h[6] << 24) | ((uint32_t)h[7] << 16) | ((uint32_t)h[8] << 8) | h[9];
	CHIAKI_LOGI(log, "%s  channels=%u bits=%u rate=%u frame_size=%u", tag, h[0], h[1], rate, frame);
}

static bool pb_decode_profile_header(pb_istream_t *stream, const pb_field_t *field, void **arg)
{
	DecodeProfileHeadersContext *ctx = *arg;
	ChiakiLog *log = ctx->stream_connection->session->log;

	uint8_t hdr[CHIAKI_AUDIO_HEADER_SIZE];
	ChiakiPBDecodeBuf hdr_buf = { sizeof(hdr), 0, hdr };
	void *hdr_arg = &hdr_buf;
	if(!chiaki_pb_decode_buf(stream, field, &hdr_arg))
		return true;                        /* non-fatal: keep decoding the rest */

	char tag[64];
	snprintf(tag, sizeof(tag), "AUDIO CH[%zu]   alt[%zu]:", ctx->channel_index, ctx->count++);
	log_audio_header_fields(log, tag, hdr, hdr_buf.size);
	return true;
}

static bool pb_decode_audio_channel(pb_istream_t *stream, const pb_field_t *field, void **arg)
{
	DecodeAudioChannelsContext *ctx = *arg;
	ChiakiLog *log = ctx->stream_connection->session->log;
	size_t index = ctx->count++;

	tkproto_AudioChannelPayload ch = { 0 };

	uint8_t hdr[CHIAKI_AUDIO_HEADER_SIZE];
	ChiakiPBDecodeBuf hdr_buf = { sizeof(hdr), 0, hdr };
	ch.audio_header.arg = &hdr_buf;
	ch.audio_header.funcs.decode = chiaki_pb_decode_buf;

	DecodeProfileHeadersContext ph_ctx = { ctx->stream_connection, index, 0 };
	ch.profileHeader.arg = &ph_ctx;
	ch.profileHeader.funcs.decode = pb_decode_profile_header;

	if(!pb_decode(stream, tkproto_AudioChannelPayload_fields, &ch))
	{
		CHIAKI_LOGW(log, "AUDIO CH[%zu]: failed to decode channel payload", index);
		return true;
	}

	if(ch.audio_channel_type < 32)
		ctx->type_mask |= (1u << ch.audio_channel_type);

	CHIAKI_LOGI(log, "AUDIO CH[%zu]: type=%u is_raw_pcm=%s fecMode=%s%u alts=%zu",
			index, ch.audio_channel_type,
			ch.has_is_raw_pcm ? (ch.is_raw_pcm ? "true" : "false") : "unset",
			ch.has_fecMode ? "" : "unset:", ch.has_fecMode ? ch.fecMode : 0,
			ph_ctx.count);
	log_audio_header_fields(log, "AUDIO CH   header:", hdr, hdr_buf.size);
	return true;
}

/*
 * Dump a raw message so it can be walked GENERICALLY offline.
 *
 * Everything else we log is a DECLARED field: nanopb hands us only what our
 * proto knows, so a field we have not declared is invisible by construction.
 * That is a trap -- StreamInfoPayload field 8 only became visible after we
 * declared it, which required already knowing it existed.
 *
 * Dumping the bytes removes that circularity. Feed the hex to
 * pcap-takion-dump.py's walker and every field shows up, named or not, with no
 * need to guess names first. We own this client, so this is strictly better
 * than sniffing the wire: it is the same plaintext, without TLS or capture
 * setup in the way.
 */
static void log_raw_message(ChiakiLog *log, const char *tag, const uint8_t *buf, size_t buf_size)
{
	CHIAKI_LOGI(log, "RAWMSG %s %zu bytes", tag, buf_size);
	/* One long hex line per 64 bytes: easy to reassemble from logcat. */
	char line[64 * 2 + 1];
	for(size_t off = 0; off < buf_size; off += 64)
	{
		size_t n = buf_size - off < 64 ? buf_size - off : 64;
		for(size_t i = 0; i < n; i++)
			snprintf(line + i * 2, 3, "%02x", buf[off + i]);
		line[n * 2] = 0;
		CHIAKI_LOGI(log, "RAWMSG %s %04zu %s", tag, off, line);
	}
	CHIAKI_LOGI(log, "RAWMSG %s END", tag);
}

/*
 * Ask the server for specific audio channels, by sending an UPSTREAM STREAMINFO
 * (client -> server) carrying our own audio_channel list.
 *
 * This is the only "request" verb the protocol has for audio. Ported from
 * chiaki-ng, where it was tested against a LOCAL console and ignored outright
 * (with a 5.1 positive control). That negative does not transfer: the local
 * console advertises a single 2ch format with no alternatives and has nothing
 * else to give, whereas a cloud server advertises a four-entry menu on channel 0
 * and hands a real PS5 client ten lanes. It has never been tried on cloud.
 *
 * We ask for the exact shape the captures show for the pad-speaker lanes:
 *   types 6,7,8,9 -- 1ch, 16-bit, 48000 Hz, frame 480, Opus (raw_pcm=0)
 * plus type 1, the fifth mono lane, in the same format.
 *
 * Types 6-9 were never advertised to us, so they must be sent as CUSTOM specs;
 * echoing an advertised format is impossible for a channel we were never
 * offered. That is the whole point of the test.
 */
typedef struct
{
	uint32_t type;
	uint8_t channels;
	uint8_t bits;
	uint32_t rate;
	uint32_t frame_size;
	bool is_raw_pcm;
} PadChannelRequestEntry;

typedef struct
{
	ChiakiLog *log;
	const PadChannelRequestEntry *entries;
	size_t count;
} PadChannelRequest;

static bool pb_encode_pad_channels(pb_ostream_t *stream, const pb_field_t *field, void * const *arg)
{
	PadChannelRequest *req = (PadChannelRequest *)*arg;
	for(size_t i = 0; i < req->count; i++)
	{
		const PadChannelRequestEntry *e = &req->entries[i];

		uint8_t header[CHIAKI_AUDIO_HEADER_SIZE];
		ChiakiAudioHeader ah;
		chiaki_audio_header_set(&ah, e->channels, e->bits, e->rate, e->frame_size);
		chiaki_audio_header_save(&ah, header);

		ChiakiPBBuf header_buf = { CHIAKI_AUDIO_HEADER_SIZE, header };

		tkproto_AudioChannelPayload channel;
		memset(&channel, 0, sizeof(channel));
		channel.audio_channel_type = e->type;
		channel.audio_header.arg = &header_buf;
		channel.audio_header.funcs.encode = chiaki_pb_encode_buf;
		channel.has_is_raw_pcm = true;
		channel.is_raw_pcm = e->is_raw_pcm;

		CHIAKI_LOGI(req->log, "RequestChannels: asking for type=%u channels=%u rate=%u frame=%u raw_pcm=%d",
			(unsigned)e->type, (unsigned)e->channels, (unsigned)e->rate,
			(unsigned)e->frame_size, (int)e->is_raw_pcm);

		if(!pb_encode_tag_for_field(stream, field))
			return false;
		if(!pb_encode_submessage(stream, tkproto_AudioChannelPayload_fields, &channel))
			return false;
	}
	return true;
}

static ChiakiErrorCode stream_connection_request_pad_channels(
	ChiakiStreamConnection *stream_connection, const uint8_t *main_audio_header)
{
	/* The pad-speaker shape, measured on the wire in both PS5 cloud captures. */
	static const PadChannelRequestEntry entries[] = {
		{ 1, 1, 16, 48000, 480, false },
		{ 6, 1, 16, 48000, 480, false },
		{ 7, 1, 16, 48000, 480, false },
		{ 8, 1, 16, 48000, 480, false },
		{ 9, 1, 16, 48000, 480, false },
	};

	PadChannelRequest req;
	req.log = stream_connection->log;
	req.entries = entries;
	req.count = sizeof(entries) / sizeof(entries[0]);

	/* Mirror the console's own main audio header so the message is well-formed;
	 * the audio_channel list is the part that matters. */
	uint8_t audio_header[CHIAKI_AUDIO_HEADER_SIZE];
	memcpy(audio_header, main_audio_header, CHIAKI_AUDIO_HEADER_SIZE);
	ChiakiPBBuf audio_header_buf = { sizeof(audio_header), audio_header };

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	msg.type = tkproto_TakionMessage_PayloadType_STREAMINFO;
	msg.has_stream_info_payload = true;
	msg.stream_info_payload.audio_header.arg = &audio_header_buf;
	msg.stream_info_payload.audio_header.funcs.encode = chiaki_pb_encode_buf;
	msg.stream_info_payload.audio_channel.arg = &req;
	msg.stream_info_payload.audio_channel.funcs.encode = pb_encode_pad_channels;

	uint8_t buf[2048];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "RequestChannels: protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log,
		"RequestChannels: sending upstream STREAMINFO with %zu channel(s), %zu bytes",
		req.count, stream.bytes_written);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

static void stream_connection_takion_data_expect_streaminfo(ChiakiStreamConnection *stream_connection, uint8_t *buf, size_t buf_size)
{
	log_raw_message(stream_connection->log, "STREAMINFO", buf, buf_size);

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	uint8_t audio_header[CHIAKI_AUDIO_HEADER_SIZE];
	ChiakiPBDecodeBuf audio_header_buf = { sizeof(audio_header), 0, (uint8_t *)audio_header };
	msg.stream_info_payload.audio_header.arg = &audio_header_buf;
	msg.stream_info_payload.audio_header.funcs.decode = chiaki_pb_decode_buf;

	DecodeResolutionsContext decode_resolutions_context;
	decode_resolutions_context.stream_connection = stream_connection;
	memset(decode_resolutions_context.video_profiles, 0, sizeof(decode_resolutions_context.video_profiles));
	decode_resolutions_context.video_profiles_count = 0;
	msg.stream_info_payload.resolution.arg = &decode_resolutions_context;
	msg.stream_info_payload.resolution.funcs.decode = pb_decode_resolution;

	DecodeAudioChannelsContext decode_audio_channels_context = { stream_connection, 0, 0 };
	msg.stream_info_payload.audio_channel.arg = &decode_audio_channels_context;
	msg.stream_info_payload.audio_channel.funcs.decode = pb_decode_audio_channel;

	pb_istream_t stream = pb_istream_from_buffer(buf, buf_size);
	bool r = pb_decode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!r)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to decode data protobuf");
		return;
	}

	/*
	 * ONE-LINE VERDICT for allocation experiments.
	 *
	 * The pad-speaker lanes (types 6-9) and the mono downmix (type 1) are the
	 * ONLY things our grant lacks -- type 0 and the four haptics lanes 2-5
	 * already match the PS5 byte for byte (PROSPERO_CAPTURE_SPEC.md 14.3).
	 * All five missing lanes are mono/48k/480/Opus/fec=2, i.e. one homogeneous
	 * class, so they are likely granted or withheld together.
	 *
	 * Type 1 is the cheap tell: in the PS5 capture it starts at t=1.98s,
	 * unconditionally, the same instant as type 0 -- no gameplay needed, unlike
	 * types 2 and 6 which only start when the game makes a sound (31.6s/35.3s).
	 * So MONO=no/yes here is a verdict available ~2 seconds after connecting.
	 *
	 * Change ONE field in the HTTP allocation per run and read this line.
	 *
	 * Guarded on the message actually being a STREAMINFO: this handler also sees
	 * short non-STREAMINFO messages, which would otherwise print a meaningless
	 * "lanes=[] count=0" and make a run look like a catastrophic regression.
	 */
	if(msg.type == tkproto_TakionMessage_PayloadType_STREAMINFO && msg.has_stream_info_payload)
	{
		uint32_t m = decode_audio_channels_context.type_mask;
		if(stream_connection->audio_receiver)
			stream_connection->audio_receiver->granted_audio_type_mask = m;
		char types[64]; size_t o = 0;
		for(unsigned i = 0; i < 16 && o + 4 < sizeof(types); i++)
			if(m & (1u << i)) o += (size_t)snprintf(types + o, sizeof(types) - o, "%u,", i);
		if(o) types[o - 1] = '\0'; else types[0] = '\0';
		CHIAKI_LOGI(stream_connection->log,
			"GRANT: lanes=[%s] count=%zu  MONO(type1)=%s  PADSPK(types6-9)=%s",
			types, decode_audio_channels_context.count,
			(m & (1u << 1)) ? "YES" : "no",
			(m & (0xFu << 6)) ? "YES" : "no");
	}

	if(msg.type != tkproto_TakionMessage_PayloadType_STREAMINFO || !msg.has_stream_info_payload)
	{
		if(msg.type == tkproto_TakionMessage_PayloadType_DISCONNECT)
		{
			stream_connection_takion_data_handle_disconnect(stream_connection, buf, buf_size);
			return;
		}

		CHIAKI_LOGW(stream_connection->log, "StreamConnection expected streaminfo payload but received something else");
		chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_WARNING, buf, buf_size);
		return;
	}

	CHIAKI_LOGI(stream_connection->log, "AUDIO CH: server advertised %zu audio channel(s)",
			decode_audio_channels_context.count);

	/*
	 * T2: the undocumented StreamInfoPayload field 8.
	 *
	 * Present in BOTH PS5 cloud captures (varint 0) and unknown to every client
	 * proto including Asobi's. "absent" here is as meaningful as any value --
	 * it would mean the server sends a real client something it does not send
	 * us, in the very message that carries the channel list.
	 */
	CHIAKI_LOGI(stream_connection->log, "STREAMINFO unknown8: %s%u  (capture had: present, 0)",
			msg.stream_info_payload.has_unknown8 ? "" : "ABSENT:",
			msg.stream_info_payload.has_unknown8 ? msg.stream_info_payload.unknown8 : 0);

	CHIAKI_LOGD(stream_connection->log, "StreamConnection received audio header:");
	chiaki_log_hexdump(stream_connection->log, CHIAKI_LOG_DEBUG, audio_header, audio_header_buf.size);

	if(audio_header_buf.size != CHIAKI_AUDIO_HEADER_SIZE)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection received invalid audio header in streaminfo");
		goto error;
	}

	ChiakiAudioHeader audio_header_s;
	chiaki_audio_header_load(&audio_header_s, audio_header);
	chiaki_audio_receiver_stream_info(stream_connection->audio_receiver, &audio_header_s);

	chiaki_video_receiver_stream_info(stream_connection->video_receiver,
			decode_resolutions_context.video_profiles,
			decode_resolutions_context.video_profiles_count);

	// TODO: do some checks?

	/*
	 * Pad-speaker channel request: BUILT AND READY, DELIBERATELY OFF.
	 *
	 * Flip CHIAKI_REQUEST_PAD_CHANNELS to 1 to send an upstream STREAMINFO
	 * asking for types 1 and 6-9 in the exact shape the captures show
	 * (1ch/16-bit/48000/frame 480/Opus), before the ack. Left disabled so
	 * ordinary sessions and the error-oracle probes run unperturbed -- one
	 * experiment at a time.
	 */
#define CHIAKI_REQUEST_PAD_CHANNELS 0
#if CHIAKI_REQUEST_PAD_CHANNELS
	if(stream_connection_request_pad_channels(stream_connection, audio_header) != CHIAKI_ERR_SUCCESS)
		CHIAKI_LOGE(stream_connection->log, "RequestChannels: send failed (non-fatal)");
#else
	(void)stream_connection_request_pad_channels;   /* keep it referenced */
#endif

	stream_connection_send_streaminfo_ack(stream_connection);

	ChiakiErrorCode err = stream_connection_send_controller_connection(stream_connection);

	/* 3D Audio: switch main audio to the declared 3D stereo profile now the stream runs, as libchiaki-core does on
	 * "stream ready" (AUDIOSTATE CHANNELNUM, one byte: 4 = 3D, 0 = plain stereo). Non-fatal: stereo plays on. */
	/* Remote Play only: a cloud stream's launch spec comes from the server and declares no 3D profile to switch to */
	if(chiaki_target_is_ps5(stream_connection->session->target) && chiaki_launchspec_audio_3d() &&
			!chiaki_service_type_is_cloud(stream_connection->session->service_type))
	{
		if(chiaki_stream_connection_send_audio_profile(stream_connection, 4) != CHIAKI_ERR_SUCCESS)
			CHIAKI_LOGW(stream_connection->log, "3D Audio: profile switch failed to send");
	}

	/*
	 * Lever 2: ask the server to re-emit the audio header now that a controller
	 * has been declared. Non-fatal by design -- if the server ignores it or the
	 * send fails, the session continues exactly as before.
	 *
	 * Disabled by default. The earlier combined experiment already showed that
	 * this does not add server audio lanes, and a clean grant test must not send
	 * extra post-STREAMINFO control messages.
	 */
	{
		const char *hr = getenv("CHIAKI_HEADER_REQUEST_AUDIO");
		if(hr && *hr == '1')
			stream_connection_send_header_request_audio(stream_connection);
	}

	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to send controller connection");
		goto error;
	}

	err = stream_connection_enable_microphone(stream_connection);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to enable microphone input");
		goto error;
	}
	CHIAKI_LOGI(stream_connection->log, "StreamConnection sent microphone capability STREAMINFO successfully");

	/*
	 * Sony's v23 client sends AUDIOCAPTURE after STREAMINFOACK, controller
	 * connection and microphone setup.  Keep the request cloud-only: the retail
	 * Remote Play host has no handler that creates its missing padspk reader.
	 * This does not alter the Portal allocation identity or the requested video
	 * settings; it exercises the one official post-grant audio-capture control.
	 */
	#define CHIAKI_SEND_AUDIO_CAPTURE 0
	#if CHIAKI_SEND_AUDIO_CAPTURE
	if(chiaki_service_type_is_cloud(stream_connection->session->service_type))
	{
		err = stream_connection_send_audio_capture(stream_connection, true);
		if(err != CHIAKI_ERR_SUCCESS)
			CHIAKI_LOGE(stream_connection->log, "AUDIOCAPTURE: server-side start send failed (non-fatal)");
	}
	#else
	(void)stream_connection_send_audio_capture;
	#endif

	// stream_connection->state_mutex is expected to be locked by the caller of this function
	stream_connection->state_finished = true;
	chiaki_cond_signal(&stream_connection->state_cond);
	return;
error:
	stream_connection->state_failed = true;
	chiaki_cond_signal(&stream_connection->state_cond);
}

static ChiakiErrorCode stream_connection_send_audio_capture(ChiakiStreamConnection *stream_connection, bool server_side)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.type = tkproto_TakionMessage_PayloadType_AUDIOCAPTURE;
	msg.has_audio_capture_payload = true;
	msg.audio_capture_payload.has_server_side = true;
	msg.audio_capture_payload.server_side = server_side;

	uint8_t buf[64];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "AUDIOCAPTURE: protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log, "AUDIOCAPTURE: sending server_side=%s (%zu bytes)",
		server_side ? "true" : "false", stream.bytes_written);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1,
		buf, stream.bytes_written, NULL);
}

static bool chiaki_pb_encode_zero_encrypted_key(pb_ostream_t *stream, const pb_field_t *field, void *const *arg)
{
	if(!pb_encode_tag_for_field(stream, field))
		return false;
	uint8_t data[] = { 0, 0, 0, 0 };
	return pb_encode_string(stream, data, sizeof(data));
}

/*
 * Was 1024. The full audio channel declaration (main/voice/haptic/padspk, each
 * with a settings array) adds ~700 bytes, overflowing it -- chiaki_launchspec_format
 * then returns -1 and the session dies with "failed to format LaunchSpec json".
 */
#define LAUNCH_SPEC_JSON_BUF_SIZE 4096

/* Remote Play above 100 Mbps (method and limits measured by P5M, github.com/beecrepaldi-afk/P5M-mac): the LaunchSpec
 * asks for 100 at most, the streaminfo ack then carries the real figure. The PS5's encoder stops when one picture's
 * share passes about 4 Mbit, so the most it takes is 250 Mbps at 60 fps and 120 at 30. */
#define LAUNCH_SPEC_BITRATE_MAX_KBPS 100000
#define PS5_BITRATE_MAX_KBPS 250000
#define PS5_BITRATE_MAX_30FPS_KBPS 120000
#define PS4_BITRATE_MAX_KBPS 50000

static unsigned int remote_play_bitrate_kbps(ChiakiSession *session)
{
	unsigned int kbps = session->connect_info.video_profile.bitrate;
	unsigned int max = PS4_BITRATE_MAX_KBPS;
	if(chiaki_target_is_ps5(session->target))
		max = session->connect_info.video_profile.max_fps <= 30 ? PS5_BITRATE_MAX_30FPS_KBPS : PS5_BITRATE_MAX_KBPS;
	return kbps > max ? max : kbps;
}

static ChiakiErrorCode stream_connection_send_big(ChiakiStreamConnection *stream_connection)
{
	ChiakiSession *session = stream_connection->session;
	ChiakiErrorCode err;
	const char *launch_spec_b64_ptr;

	CHIAKI_LOGI(
	stream_connection->log,
	"StreamConnection requested bitrate=%u kbps, service_type=%s",
	session->connect_info.video_profile.bitrate,
	chiaki_service_type_string(session->service_type)
	);

	// Cloud streaming: use API-provided launch spec directly
	if(chiaki_service_type_is_cloud(session->service_type))
	{
		if(!session->cloud_launch_spec)
			return CHIAKI_ERR_INVALID_DATA;
		
		// Use API-provided launch spec as-is (full compound format)
		launch_spec_b64_ptr = session->cloud_launch_spec;
	}
	// Declare launch spec buffers at function scope so they stay alive through pb_encode
	ChiakiLaunchSpec launch_spec;
	union
	{
		char json[LAUNCH_SPEC_JSON_BUF_SIZE];
		char b64[LAUNCH_SPEC_JSON_BUF_SIZE * 2];
	} launch_spec_buf;

	if(!chiaki_service_type_is_cloud(session->service_type))
	{
		// Remote Play: generate and encrypt launch spec
		launch_spec.target = session->target;
		launch_spec.mtu = session->mtu_in;
		launch_spec.rtt = session->rtt_us / 1000;
		launch_spec.handshake_key = session->handshake_key;
		launch_spec.width = session->connect_info.video_profile.width;
		launch_spec.height = session->connect_info.video_profile.height;
		launch_spec.max_fps = session->connect_info.video_profile.max_fps;
		launch_spec.codec = session->connect_info.video_profile.codec;
		launch_spec.bw_kbps_sent = remote_play_bitrate_kbps(session);
		if(launch_spec.bw_kbps_sent > LAUNCH_SPEC_BITRATE_MAX_KBPS)
			launch_spec.bw_kbps_sent = LAUNCH_SPEC_BITRATE_MAX_KBPS;

		int launch_spec_json_size = chiaki_launchspec_format(launch_spec_buf.json, sizeof(launch_spec_buf.json), &launch_spec);
		if(launch_spec_json_size < 0)
		{
			CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to format LaunchSpec json");
			return CHIAKI_ERR_UNKNOWN;
		}
		launch_spec_json_size += 1;

		CHIAKI_LOGV(stream_connection->log, "LaunchSpec: %s", launch_spec_buf.json);
		uint8_t launch_spec_json_enc[LAUNCH_SPEC_JSON_BUF_SIZE];
		memset(launch_spec_json_enc, 0, (size_t)launch_spec_json_size);
		err = chiaki_rpcrypt_encrypt(&session->rpcrypt, 0, launch_spec_json_enc, launch_spec_json_enc,
				(size_t)launch_spec_json_size);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to encrypt LaunchSpec");
			return err;
		}

		xor_bytes(launch_spec_json_enc, (uint8_t *)launch_spec_buf.json, (size_t)launch_spec_json_size);

		err = chiaki_base64_encode(launch_spec_json_enc, (size_t)launch_spec_json_size, launch_spec_buf.b64, sizeof(launch_spec_buf.b64));
		if(err != CHIAKI_ERR_SUCCESS)
		{
			CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to encode LaunchSpec as base64");
			return err;
		}
		launch_spec_b64_ptr = launch_spec_buf.b64;
	}

	/*
	 * SEND path for our own BIG. Sized 256/64, not 128/32: a P-521 (v23) public
	 * key is 133 bytes uncompressed (1 + 2*66), which does not fit the old
	 * 128-byte buffer. EC_POINT_point2oct treats *key_out_size as capacity and
	 * returns 0 rather than overflowing, so the old size failed cleanly -- but
	 * it failed. The matching RECEIVE buffers near the top of this file were
	 * widened earlier; this send site was missed. Both must be wide for v23.
	 *
	 * The signature stays 32 bytes (HMAC-SHA256) at every version -- the PS5's
	 * own BIG and BANG both carry a 32-byte ecdh_sig. 64 here is pure headroom.
	 */
	uint8_t ecdh_pub_key[256];
	ChiakiPBBuf ecdh_pub_key_buf = { sizeof(ecdh_pub_key), ecdh_pub_key };
	uint8_t ecdh_sig[64];
	ChiakiPBBuf ecdh_sig_buf = { sizeof(ecdh_sig), ecdh_sig };
	err = chiaki_ecdh_get_local_pub_key(&session->ecdh,
			ecdh_pub_key, &ecdh_pub_key_buf.size,
			session->handshake_key,
			ecdh_sig, &ecdh_sig_buf.size);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection failed to get ECDH key and sig");
		return err;
	}
	
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.type = tkproto_TakionMessage_PayloadType_BIG;
	msg.has_big_payload = true;
	msg.big_payload.client_version = stream_connection->takion.version;
	msg.big_payload.session_key.arg = session->session_id;
	msg.big_payload.session_key.funcs.encode = chiaki_pb_encode_string;
	msg.big_payload.launch_spec.arg = launch_spec_b64_ptr;
	msg.big_payload.launch_spec.funcs.encode = chiaki_pb_encode_string;
	msg.big_payload.encrypted_key.funcs.encode = chiaki_pb_encode_zero_encrypted_key;
	msg.big_payload.ecdh_pub_key.arg = &ecdh_pub_key_buf;
	msg.big_payload.ecdh_pub_key.funcs.encode = chiaki_pb_encode_buf;
	msg.big_payload.ecdh_sig.arg = &ecdh_sig_buf;
	msg.big_payload.ecdh_sig.funcs.encode = chiaki_pb_encode_buf;

	// Cloud play needs larger buffer for API-provided launch spec (~5000+ bytes)
	// Increased to 32768 to handle very large launch specs with protobuf overhead
	uint8_t buf[32768];
	size_t buf_size;

	// Validate cloud launch spec is not empty
	if(chiaki_service_type_is_cloud(session->service_type))
	{
		if(strlen(launch_spec_b64_ptr) == 0)
		{
			CHIAKI_LOGE(stream_connection->log, "StreamConnection cloud launch spec is empty");
			return CHIAKI_ERR_INVALID_DATA;
		}
	}

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection big protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	int32_t total_size = stream.bytes_written;
	uint32_t mtu = (session->mtu_in < session->mtu_out) ? session->mtu_in : session->mtu_out;
	// Cloud play: 28 bytes overhead, 30/29 chunk overhead (PSN wrapper adds 4 bytes)
	// Remote play: 50 bytes overhead, 26/25 chunk overhead
	uint32_t net_overhead = chiaki_service_type_is_cloud(session->service_type) ? 28 : 50;
	uint32_t first_chunk_overhead = chiaki_service_type_is_cloud(session->service_type) ? 30 : 26;
	uint32_t cont_chunk_overhead = chiaki_service_type_is_cloud(session->service_type) ? 29 : 25;
	mtu -= net_overhead;
	uint32_t buf_pos = 0;
	bool first = true;
	while((mtu < total_size + first_chunk_overhead) || (mtu < total_size + cont_chunk_overhead && !first))
	{
		if(first)
		{
			buf_size = mtu - first_chunk_overhead;
			err = chiaki_takion_send_message_data(&stream_connection->takion, 0, 1, buf + buf_pos, buf_size, NULL);
			first = false;
		}
		else
		{
			buf_size = mtu - cont_chunk_overhead;
			err = chiaki_takion_send_message_data_cont(&stream_connection->takion, 0, 1, buf + buf_pos, buf_size, NULL);
		}
		buf_pos += buf_size;
		total_size -= buf_size;
	}
	if(total_size > 0)
	{
		if(first)
		  err = chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf + buf_pos, total_size, NULL);
		else
		  err = chiaki_takion_send_message_data_cont(&stream_connection->takion, 1, 1, buf + buf_pos, total_size, NULL);
	}
	return err;
}

/**
 * Send a single CONTROLLERCONNECTION, with control over controller_id.
 *
 * Upstream leaves has_controller_id false, so the server is never told which
 * slot the pad occupies. The advertisement is structured per slot -- four
 * haptics lanes (types 2-5) and, on a PS5 cloud capture, four mono Opus lanes
 * (types 6-9), one pair per pad -- so the slot may well be what the server
 * sizes the list against.
 */
static ChiakiErrorCode stream_connection_send_one_controller_connection(
	ChiakiStreamConnection *stream_connection, bool send_id, int32_t controller_id, int controller_type)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.type = tkproto_TakionMessage_PayloadType_CONTROLLERCONNECTION;
	msg.has_controller_connection_payload = true;
	msg.controller_connection_payload.has_connected = true;
	msg.controller_connection_payload.connected = true;
	msg.controller_connection_payload.has_controller_id = send_id;
	msg.controller_connection_payload.controller_id = controller_id;
	msg.controller_connection_payload.has_controller_type = true;
	msg.controller_connection_payload.controller_type = controller_type;

	uint8_t buf[2048];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection controller connection protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log, "ControllerConnection: id=%s%d type=%d connected=1",
		send_id ? "" : "(absent)", send_id ? (int)controller_id : 0, controller_type);

	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_set_controller_connected(
		ChiakiStreamConnection *stream_connection, uint8_t controller_id,
		bool connected, bool dualsense)
{
	if(controller_id >= CHIAKI_CONTROLLERS_MAX)
		return CHIAKI_ERR_INVALID_DATA;

	ChiakiErrorCode err = chiaki_mutex_lock(&stream_connection->feedback_sender_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	/* Before STREAMINFO there is no sender yet. The normal handshake path reads
	 * session->controller_connected[] and advertises/starts every pending slot. */
	bool stream_live = stream_connection->feedback_sender_active[0];
	if(!stream_live)
	{
		chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);
		return CHIAKI_ERR_SUCCESS;
	}

	chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);

	// PS4-identity experiment (PS Now): every pad announced as a DUALSHOCK4
	int controller_type = dualsense && !(stream_connection->session->service_type == CHIAKI_SERVICE_TYPE_PSNOW
			&& chiaki_session_psnow_orbis_test())
		? tkproto_ControllerConnectionPayload_ControllerType_DUALSENSE
		: tkproto_ControllerConnectionPayload_ControllerType_DUALSHOCK4;
	if(connected)
	{
		/* Official Asobi order: announce presence first, then enable the slot's
		 * independent feedback sender. */
		err = stream_connection_send_one_controller_connection(stream_connection, true,
				(int32_t)controller_id, controller_type);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;

		err = chiaki_mutex_lock(&stream_connection->feedback_sender_mutex);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
		if(!stream_connection->feedback_sender_active[controller_id])
		{
			err = chiaki_feedback_sender_init(&stream_connection->feedback_sender[controller_id],
					&stream_connection->takion, controller_id,
					&stream_connection->feedback_state_seq_num,
					&stream_connection->feedback_history_seq_num,
					&stream_connection->feedback_seq_mutex);
			if(err == CHIAKI_ERR_SUCCESS)
			{
				stream_connection->feedback_sender_active[controller_id] = true;
				chiaki_feedback_sender_set_controller_state(&stream_connection->feedback_sender[controller_id],
						&stream_connection->session->controller_state[controller_id]);
			}
		}
		chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);
	}
	else
	{
		/* Official Asobi order on leave: stop the per-slot sender, then announce
		 * the disconnected state. */
		chiaki_mutex_lock(&stream_connection->feedback_sender_mutex);
		if(stream_connection->feedback_sender_active[controller_id])
		{
			stream_connection->feedback_sender_active[controller_id] = false;
			chiaki_feedback_sender_fini(&stream_connection->feedback_sender[controller_id]);
		}
		chiaki_mutex_unlock(&stream_connection->feedback_sender_mutex);

		tkproto_TakionMessage msg;
		memset(&msg, 0, sizeof(msg));
		msg.type = tkproto_TakionMessage_PayloadType_CONTROLLERCONNECTION;
		msg.has_controller_connection_payload = true;
		msg.controller_connection_payload.has_controller_id = true;
		msg.controller_connection_payload.controller_id = controller_id;
		msg.controller_connection_payload.has_connected = true;
		msg.controller_connection_payload.connected = false;
		msg.controller_connection_payload.has_controller_type = true;
		msg.controller_connection_payload.controller_type = controller_type;
		uint8_t buf[128];
		pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
		if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
			err = CHIAKI_ERR_UNKNOWN;
		else
			err = chiaki_takion_send_message_data(&stream_connection->takion, 1, 1,
					buf, stream.bytes_written, NULL);
	}

	return err;
}

/**
 * Send HEADERREQUEST(AUDIO).
 *
 * PayloadType 10. The payload carries exactly one field -- AUDIO or VIDEO -- so
 * it cannot SELECT a format; the only sane reading is "(re)send me the header".
 *
 * That is the point. STREAMINFO is sent exactly once, and it is the single
 * moment the server commits to a channel list. If this makes the server re-emit
 * audio info AFTER we have declared a DualSense, it is the only known way to
 * get the list re-evaluated mid-session.
 */
/*
 * AUDIOSTATE (PayloadType 33) -- the audio-capability negotiation Sony's client
 * speaks and chiaki never has. Recovered from the console's embedded protobuf
 * descriptor; see takion.proto and PS5_PROGRESS.md section 7.
 *
 * audioStateData is a 4-byte LE port bitmask ("availableBits" in gaikai-player).
 * 0xff = 8 ports; a mask >= 0x100 needs more than 8 and is what should carry the
 * mono pad-speaker lanes (audio_channel_type 6-9).
 *
 * CHIAKI_AUDIOSTATE_TYPE  : 1 FLAGS, 5 PORTSTATES, 6 CHANNELNUM (default 5)
 * CHIAKI_AUDIOSTATE_BITS  : mask to declare (default 0x3ff = 10 ports)
 */
static ChiakiErrorCode stream_connection_send_audio_state(ChiakiStreamConnection *stream_connection, int type, uint32_t bits)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	uint8_t data[4] = { (uint8_t)(bits & 0xff), (uint8_t)((bits >> 8) & 0xff),
	                    (uint8_t)((bits >> 16) & 0xff), (uint8_t)((bits >> 24) & 0xff) };
	ChiakiPBBuf databuf = { sizeof(data), data };

	msg.type = tkproto_TakionMessage_PayloadType_AUDIOSTATE;
	msg.has_audio_state = true;
	msg.audio_state.audioStateType = (tkproto_AudioStatePayload_AudioStateType)type;
	msg.audio_state.audioStateData.arg = &databuf;
	msg.audio_state.audioStateData.funcs.encode = chiaki_pb_encode_buf;

	uint8_t buf[128];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "AUDIOSTATE protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log, "AUDIOSTATE sent: audioStateType=%d availableBits=0x%x (%zu B)",
			type, (unsigned)bits, stream.bytes_written);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_port_states(
		ChiakiStreamConnection *stream_connection, uint8_t group,
		uint16_t output_mask, uint16_t volume)
{
	/*
	 * Recovered from gaikai-player.sprx ProsperoAudioState::poll at 0x321e0:
	 *
	 *   u8  group;
	 *   u16 output[4];
	 *   i16 volume[4];
	 *   u32 flag[4];
	 *
	 * Only slot zero is live until multiplayer/controller assignment exists.
	 * Sony zeroes unused slots, and libSceAudioOut reports flag=0.
	 */
	uint8_t data[33] = { 0 };
	data[0] = group;
	data[1] = (uint8_t)(output_mask & 0xff);
	data[2] = (uint8_t)(output_mask >> 8);
	data[9] = (uint8_t)(volume & 0xff);
	data[10] = (uint8_t)(volume >> 8);

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	ChiakiPBBuf databuf = { sizeof(data), data };
	msg.type = tkproto_TakionMessage_PayloadType_AUDIOSTATE;
	msg.has_audio_state = true;
	msg.audio_state.audioStateType = tkproto_AudioStatePayload_AudioStateType_PORTSTATES;
	msg.audio_state.audioStateData.arg = &databuf;
	msg.audio_state.audioStateData.funcs.encode = chiaki_pb_encode_buf;

	uint8_t buf[128];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "PORTSTATES protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log,
			"PORTSTATES sent: group=%u slot=0 output=0x%04x volume=0x%04x data=33B",
			(unsigned)group, (unsigned)output_mask, (unsigned)volume);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1,
			buf, stream.bytes_written, NULL);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_deep_link(
		ChiakiStreamConnection *stream_connection, int deep_link_type, const char *raw_data)
{
	static uint32_t request_id = 0;

	/* the DeepLinkPayload, carried as the DIRECTMESSAGE data */
	tkproto_DeepLinkPayload link;
	memset(&link, 0, sizeof(link));
	link.deep_link_type = (tkproto_DeepLinkPayload_DeepLinkType)deep_link_type;
	link.has_request_id = true;
	link.request_id = ++request_id;
	if(raw_data)
	{
		link.raw_data.arg = (void *)raw_data;
		link.raw_data.funcs.encode = chiaki_pb_encode_string;
	}
	uint8_t link_buf[512];
	pb_ostream_t link_stream = pb_ostream_from_buffer(link_buf, sizeof(link_buf));
	if(!pb_encode(&link_stream, tkproto_DeepLinkPayload_fields, &link))
	{
		CHIAKI_LOGE(stream_connection->log, "DeepLink protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	ChiakiPBBuf data = { link_stream.bytes_written, link_buf };
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	msg.type = tkproto_TakionMessage_PayloadType_DIRECTMESSAGE;
	msg.has_direct_message_payload = true;
	msg.direct_message_payload.direct_message_type = tkproto_DirectMessagePayload_DirectMessageType_DEEPLINK;
	msg.direct_message_payload.destination = tkproto_DirectMessagePayload_Destination_GAIKAI_CONTROLLER;
	msg.direct_message_payload.data.arg = &data;
	msg.direct_message_payload.data.funcs.encode = chiaki_pb_encode_buf;

	/*
	 * With Takion feature 4 (direct message encryption; every version but v10), the data is XORed with our keystream
	 * at the carrying packet's key position plus 16 (ps-re-knowledgebase PS5_CLOUD_SYSTEM_UI_AND_MESSAGING.md section
	 * 5). XOR keeps the length, so: size the message, reserve its key position, encrypt the data, encode, send there.
	 */
	uint8_t buf[640];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "DIRECTMESSAGE protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}
	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(&stream_connection->takion, stream.bytes_written, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	ChiakiTakion *takion = &stream_connection->takion;
	if(takion->version != 10 && takion->gkcrypt_local)
	{
		chiaki_mutex_lock(&takion->gkcrypt_local_mutex);
		err = chiaki_gkcrypt_encrypt(takion->gkcrypt_local, key_pos + 16, link_buf, link_stream.bytes_written);
		chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
	}
	stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
		return CHIAKI_ERR_UNKNOWN;

	CHIAKI_LOGI(stream_connection->log, "DIRECTMESSAGE deep link sent: type %d, request %u%s%s", deep_link_type,
			(unsigned)request_id, raw_data ? ": " : "", raw_data ? raw_data : "");
	return chiaki_takion_send_message_data_at(takion, 1, 1, buf, stream.bytes_written, NULL, key_pos);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_audio_profile(
		ChiakiStreamConnection *stream_connection, uint8_t profile)
{
	uint8_t data[1] = { profile };
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	ChiakiPBBuf databuf = { sizeof(data), data };
	msg.type = tkproto_TakionMessage_PayloadType_AUDIOSTATE;
	msg.has_audio_state = true;
	msg.audio_state.audioStateType = tkproto_AudioStatePayload_AudioStateType_CHANNELNUM;
	msg.audio_state.audioStateData.arg = &databuf;
	msg.audio_state.audioStateData.funcs.encode = chiaki_pb_encode_buf;

	uint8_t buf[64];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "CHANNELNUM protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}
	CHIAKI_LOGI(stream_connection->log, "AUDIOSTATE CHANNELNUM sent: audio profile %u", (unsigned)profile);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

/* PS5 cloud's 3D Audio switch (libchiaki-core 2.0.0): AUDIOSTATE FLAGS, a selector byte then little-endian available
 * bits and flags. The server renders the stereo stream binaurally while the flag is set. */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_audio_3d_flag(
		ChiakiStreamConnection *stream_connection, bool enabled)
{
	uint8_t data[9] = { 3, 0xff, 0, 0, 0, enabled ? 1 : 0, 0, 0, 0 };
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	ChiakiPBBuf databuf = { sizeof(data), data };
	msg.type = tkproto_TakionMessage_PayloadType_AUDIOSTATE;
	msg.has_audio_state = true;
	msg.audio_state.audioStateType = tkproto_AudioStatePayload_AudioStateType_FLAGS;
	msg.audio_state.audioStateData.arg = &databuf;
	msg.audio_state.audioStateData.funcs.encode = chiaki_pb_encode_buf;

	uint8_t buf[64];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "FLAGS protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}
	CHIAKI_LOGI(stream_connection->log, "AUDIOSTATE FLAGS sent: cloud 3D Audio %s", enabled ? "on" : "off");
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_prospero_audio_full(
		ChiakiStreamConnection *stream_connection)
{
	return chiaki_stream_connection_send_prospero_audio_full_bits(stream_connection, 0xff);
}

/* [available_bits]: the speakers declared, 0xff = the 7.1 bed Sony's client sends, 0x03 = front L/R only (a Debug
 * test: does a game keep pad sounds in the main mix because it sees surround speakers) */
CHIAKI_EXPORT ChiakiErrorCode chiaki_stream_connection_send_prospero_audio_full_bits(
		ChiakiStreamConnection *stream_connection, uint32_t available_bits)
{
	/*
	 * Exact ProsperoAudioState FULL snapshot serialized by gaikai-player.sprx:
	 *   u8 type; u32 available_bits; u32 flags; 16 * { i16 azimuth, elevation }
	 * Unlike the source AudioOut2SpeakerInfo, the wire form has no alignment pad.
	 */
	static const int16_t angles[16][2] = {
		{  30,    0 }, { -30,    0 }, {   0,    0 }, { -360, -360 },
		{  90,    0 }, { -90,    0 }, { 135,    0 }, { -135,    0 },
		{   0,    0 }, {   0,    0 }, {   0,    0 }, {    0,    0 },
		{   0,    0 }, {   0,    0 }, {   0,    0 }, {    0,    0 },
	};
	uint8_t data[73] = { 0 };
	data[0] = 3;
	/* available speaker bits, little endian u32 */
	data[1] = (uint8_t)(available_bits & 0xff);
	data[2] = (uint8_t)((available_bits >> 8) & 0xff);
	data[3] = (uint8_t)((available_bits >> 16) & 0xff);
	data[4] = (uint8_t)((available_bits >> 24) & 0xff);
	data[5] = 1;    /* extended PS5 speaker layout flag, little endian u32 */
	for(size_t i = 0; i < 16; i++)
	{
		const uint16_t azimuth = (uint16_t)angles[i][0];
		const uint16_t elevation = (uint16_t)angles[i][1];
		const size_t off = 9 + i * 4;
		data[off] = (uint8_t)azimuth;
		data[off + 1] = (uint8_t)(azimuth >> 8);
		data[off + 2] = (uint8_t)elevation;
		data[off + 3] = (uint8_t)(elevation >> 8);
	}

	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	ChiakiPBBuf databuf = { sizeof(data), data };
	msg.type = tkproto_TakionMessage_PayloadType_AUDIOSTATE;
	msg.has_audio_state = true;
	msg.audio_state.audioStateType = tkproto_AudioStatePayload_AudioStateType_FULL;
	msg.audio_state.audioStateData.arg = &databuf;
	msg.audio_state.audioStateData.funcs.encode = chiaki_pb_encode_buf;

	uint8_t buf[192];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "AUDIOSTATE/FULL protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log,
			"AUDIOSTATE/FULL sent: type=3 availableBits=0x%x layoutFlags=1 data=73B", (unsigned)available_bits);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1,
			buf, stream.bytes_written, NULL);
}

static ChiakiErrorCode stream_connection_send_header_request_audio(ChiakiStreamConnection *stream_connection)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.type = tkproto_TakionMessage_PayloadType_HEADERREQUEST;
	msg.has_header_payload = true;
	msg.header_payload.type = tkproto_HeaderRequestPayload_HeaderType_AUDIO;

	uint8_t buf[512];
	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	if(!pb_encode(&stream, tkproto_TakionMessage_fields, &msg))
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection header request protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log, "HEADERREQUEST(AUDIO) sent -- watch for a re-emitted audio header");
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, NULL);
}

static ChiakiErrorCode stream_connection_send_controller_connection(ChiakiStreamConnection *stream_connection)
{
	ChiakiSession *session = stream_connection->session;
	// PS4-identity experiment (PS Now): every pad announced as a DUALSHOCK4
	int controller_type = session->connect_info.enable_dualsense
			&& !(session->service_type == CHIAKI_SERVICE_TYPE_PSNOW && chiaki_session_psnow_orbis_test())
		? tkproto_ControllerConnectionPayload_ControllerType_DUALSENSE
		: tkproto_ControllerConnectionPayload_ControllerType_DUALSHOCK4;
	for(uint8_t controller_id = 0; controller_id < CHIAKI_CONTROLLERS_MAX; controller_id++)
	{
		if(!session->controller_connected[controller_id])
			continue;
		ChiakiErrorCode err = stream_connection_send_one_controller_connection(stream_connection,
				true, controller_id, controller_type);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
	}
	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode stream_connection_enable_microphone(ChiakiStreamConnection *stream_connection)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	ChiakiAudioHeader audio_header_input;
	// channels, bits, rate, frame_size — must match the header the opus encoder actually
	// uses to send mic audio (2ch/16bit/48000Hz/480 samples), otherwise the console never
	// considers the announced mic capability valid.
	chiaki_audio_header_set(&audio_header_input, 2, 16, 48000, 480);
	uint8_t audio_header[CHIAKI_AUDIO_HEADER_SIZE];
	chiaki_audio_header_save(&audio_header_input, audio_header);
	ChiakiPBBuf audio_header_buf = { sizeof(audio_header), (uint8_t *)audio_header };

	msg.type = tkproto_TakionMessage_PayloadType_STREAMINFO;
	msg.has_stream_info_payload = true;
	msg.stream_info_payload.audio_header.arg = &audio_header_buf;
	msg.stream_info_payload.audio_header.funcs.encode = chiaki_pb_encode_buf;
	msg.stream_info_payload.has_start_timeout = false;
	msg.stream_info_payload.has_afk_timeout = false;
	msg.stream_info_payload.has_afk_timeout_disconnect = false;
	msg.stream_info_payload.has_congestion_control_interval = false;

	uint8_t buf[2048];
	size_t buf_size;

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection controller connection protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	buf_size = stream.bytes_written;
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, buf_size, NULL);
}

static ChiakiErrorCode stream_connection_send_streaminfo_ack(ChiakiStreamConnection *stream_connection)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));
	msg.type = tkproto_TakionMessage_PayloadType_STREAMINFOACK;

	// only above what the LaunchSpec can ask for: at 100 Mbps and below, and on cloud, the ack stays as it was
	ChiakiSession *session = stream_connection->session;
	if(!chiaki_service_type_is_cloud(session->service_type))
	{
		unsigned int kbps = remote_play_bitrate_kbps(session);
		if(kbps > LAUNCH_SPEC_BITRATE_MAX_KBPS)
		{
			msg.has_stream_info_ack_payload = true;
			msg.stream_info_ack_payload.has_bandwidth = true;
			msg.stream_info_ack_payload.bandwidth = kbps;
			CHIAKI_LOGI(stream_connection->log, "StreamConnection asking for %u kbps in the streaminfo ack", kbps);
		}
	}

	uint8_t buf[16];
	size_t buf_size;

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection streaminfo ack protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	buf_size = stream.bytes_written;
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 9, buf, buf_size, NULL);
}

static ChiakiErrorCode stream_connection_send_disconnect(ChiakiStreamConnection *stream_connection)
{
	tkproto_TakionMessage msg;
	memset(&msg, 0, sizeof(msg));

	msg.type = tkproto_TakionMessage_PayloadType_DISCONNECT;
	msg.has_disconnect_payload = true;
	msg.disconnect_payload.reason.arg = "Client Disconnecting";
	msg.disconnect_payload.reason.funcs.encode = chiaki_pb_encode_string;

	uint8_t buf[26];
	size_t buf_size;

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection disconnect protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGI(stream_connection->log, "StreamConnection sending Disconnect");

	buf_size = stream.bytes_written;
	ChiakiErrorCode err = chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, buf_size, NULL);

	return err;
}

static void stream_connection_takion_av(ChiakiStreamConnection *stream_connection, ChiakiTakionAVPacket *packet)
{
	chiaki_gkcrypt_decrypt(stream_connection->gkcrypt_remote, packet->key_pos + CHIAKI_GKCRYPT_BLOCK_SIZE, packet->data, packet->data_size);
	
	// Cloud codec id 3 carries Annex-B AVC in the current PS5 allocation. This is
	// confirmed by STREAMINFO SPS/PPS bytes 0x67/0x68 and frame NAL bytes 0x65/0x41.
	if(packet->codec == 3)
		packet->codec = CHIAKI_CODEC_H264;

	if(packet->is_video)
		chiaki_video_receiver_av_packet(stream_connection->video_receiver, packet);
	else if(packet->is_haptics)
	    chiaki_audio_receiver_av_packet(stream_connection->haptics_receiver, packet);
	else
		chiaki_audio_receiver_av_packet(stream_connection->audio_receiver, packet);
}

static ChiakiErrorCode stream_connection_send_heartbeat(ChiakiStreamConnection *stream_connection)
{
	tkproto_TakionMessage msg = { 0 };
	msg.type = tkproto_TakionMessage_PayloadType_HEARTBEAT;

	uint8_t buf[8];

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection heartbeat protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	ChiakiSeqNum32 seq_num;
	ChiakiErrorCode err = chiaki_takion_send_message_data(&stream_connection->takion, 1, 1, buf, stream.bytes_written, &seq_num);
	if(err == CHIAKI_ERR_SUCCESS)
	{
		stream_connection->ping_probe_seq_num = seq_num;
		stream_connection->ping_probe_send_time_us = chiaki_time_now_monotonic_us();
		stream_connection->ping_probe_pending = true;
	}
	return err;
}

CHIAKI_EXPORT ChiakiErrorCode stream_connection_send_corrupt_frame(ChiakiStreamConnection *stream_connection, ChiakiSeqNum16 start, ChiakiSeqNum16 end)
{
	tkproto_TakionMessage msg = { 0 };
	msg.type = tkproto_TakionMessage_PayloadType_CORRUPTFRAME;
	msg.has_corrupt_payload = true;
	msg.corrupt_payload.start = start;
	msg.corrupt_payload.end = end;

	uint8_t buf[0x10];

	pb_ostream_t stream = pb_ostream_from_buffer(buf, sizeof(buf));
	bool pbr = pb_encode(&stream, tkproto_TakionMessage_fields, &msg);
	if(!pbr)
	{
		CHIAKI_LOGE(stream_connection->log, "StreamConnection heartbeat protobuf encoding failed");
		return CHIAKI_ERR_UNKNOWN;
	}

	CHIAKI_LOGD(stream_connection->log, "StreamConnection reporting corrupt frame(s) from %u to %u", (unsigned int)start, (unsigned int)end);
	return chiaki_takion_send_message_data(&stream_connection->takion, 1, 2, buf, stream.bytes_written, NULL);
}

CHIAKI_EXPORT ChiakiErrorCode stream_connection_send_idr_request(ChiakiStreamConnection *stream_connection)
{
    CHIAKI_LOGI(stream_connection->log, "StreamConnection requesting IDR via corrupt frame report");

    /*
     * Cloud Play/Remote Play does not use a raw 8-byte IDR command here.
     * The safest recovery request is to use the existing CORRUPTFRAME
     * protobuf path, because that is already understood by the stream server.
     */
    return stream_connection_send_corrupt_frame(
        stream_connection,
        0xffff,
        0xffff
    );
}
