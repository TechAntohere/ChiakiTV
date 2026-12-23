#include "chiaki/feedback.h"
#include <chiaki/takion.h>
#include <chiaki/congestioncontrol.h>
#include <chiaki/random.h>
#include <chiaki/gkcrypt.h>
#include <chiaki/time.h>
#include <chiaki/v23.h>

#include <fcntl.h>
#include <stdbool.h>
#include <stdio.h>
#include <errno.h>
#include <string.h>
#include <assert.h>

#if defined(__APPLE__)
#include <TargetConditionals.h>
#if TARGET_OS_OSX
#include <CoreServices/CoreServices.h>
#endif
#endif

#ifdef _WIN32
#include <ws2tcpip.h>
#elif defined(__SWITCH__)
#include <unistd.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#else
#include <unistd.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <sys/socket.h>
#endif


// VERY similar to SCTP, see RFC 4960

#define TAKION_A_RWND 0x400000
#define TAKION_OUTBOUND_STREAMS 0x64
#define TAKION_INBOUND_STREAMS 0x64

#define TAKION_REORDER_QUEUE_SIZE_EXP 8 // => 128 entries
#define TAKION_SEND_BUFFER_SIZE 16

#define TAKION_POSTPONE_PACKETS_SIZE 32

#define TAKION_MESSAGE_HEADER_SIZE 0x10

#define TAKION_PACKET_BASE_TYPE_MASK 0xf

#define TAKION_EXPECT_TIMEOUT_MS 5000

#define MAX_CONNECT_RESEND_TRIES 3
/**
 * Base type of Takion packets. Lower nibble of the first byte in datagrams.
 */
typedef enum takion_packet_type_t {
	TAKION_PACKET_TYPE_CONTROL = 0,
	TAKION_PACKET_TYPE_FEEDBACK_HISTORY = 1,
	TAKION_PACKET_TYPE_VIDEO = 2,
	TAKION_PACKET_TYPE_AUDIO = 3,
	TAKION_PACKET_TYPE_HANDSHAKE = 4,
	TAKION_PACKET_TYPE_CONGESTION = 5,
	TAKION_PACKET_TYPE_FEEDBACK_STATE = 6,
	TAKION_PACKET_TYPE_CLIENT_INFO = 8,
	TAKION_PACKET_TYPE_EXT_MESSAGE = 14, // v18+ (feature 13): GMAC[4] keypos[4] version=1 outer-type=0 flags[2] || ExtMessage protobuf
} TakionPacketType;

#define TAKION_EXT_MESSAGE_HEADER_SIZE 12
#define TAKION_EXT_MESSAGE_FLAG_ENCRYPTED 0x1

/**
 * @return The offset of the mac of size CHIAKI_GKCRYPT_GMAC_SIZE inside a packet of type or -1 if unknown.
 */
int takion_packet_type_mac_offset(TakionPacketType type)
{
	switch(type)
	{
		case TAKION_PACKET_TYPE_CONTROL:
			return 5;
		case TAKION_PACKET_TYPE_VIDEO:
		case TAKION_PACKET_TYPE_AUDIO:
			return 0xa;
		case TAKION_PACKET_TYPE_CONGESTION:
			return 7;
		case TAKION_PACKET_TYPE_EXT_MESSAGE:
			return 1;
		default:
			return -1;
	}
}

/**
 * @return The offset of the 4-byte key_pos inside a packet of type or -1 if unknown.
 */
int takion_packet_type_key_pos_offset(TakionPacketType type)
{
	switch(type)
	{
		case TAKION_PACKET_TYPE_CONTROL:
			return 0x9;
		case TAKION_PACKET_TYPE_VIDEO:
		case TAKION_PACKET_TYPE_AUDIO:
			return 0xe;
		case TAKION_PACKET_TYPE_CONGESTION:
			return 0xb;
		case TAKION_PACKET_TYPE_EXT_MESSAGE:
			return 5;
		default:
			return -1;
	}
}

typedef enum takion_chunk_type_t {
	TAKION_CHUNK_TYPE_DATA = 0,
	TAKION_CHUNK_TYPE_INIT = 1,
	TAKION_CHUNK_TYPE_INIT_ACK = 2,
	TAKION_CHUNK_TYPE_DATA_ACK = 3,
	TAKION_CHUNK_TYPE_COOKIE = 0xa,
	TAKION_CHUNK_TYPE_COOKIE_ACK = 0xb,
} TakionChunkType;

typedef struct takion_message_t
{
	uint32_t tag;
	//uint8_t zero[4];
	uint64_t key_pos;

	uint8_t chunk_type;
	uint8_t chunk_flags;
	uint16_t payload_size;
	uint8_t *payload;
} TakionMessage;

typedef struct takion_message_payload_init_t
{
	uint32_t tag;
	uint32_t a_rwnd;
	uint16_t outbound_streams;
	uint16_t inbound_streams;
	uint32_t initial_seq_num;
} TakionMessagePayloadInit;

#define TAKION_COOKIE_SIZE 0x20
#define TAKION_PSN_WRAPPER_TYPE 0x01
#define TAKION_PSN_WRAPPER_SIZE 4

/**
 * Prepends the 4-byte PSN wrapper for Cloud Play packets.
 * Shifts the existing data down by 4 bytes and adds the wrapper at the beginning.
 * Format: 00 00 00 XX where XX is the last octet of the private IP from the API
 * @param buf Buffer containing the packet (must have 4 extra bytes of space at the beginning)
 * @param size Current size of the packet
 * @param psn_wrapper_type The PSN wrapper type byte (last octet of private IP)
 * @return New size of the packet (size + 4)
 */
static size_t takion_add_cloud_wrapper(uint8_t *buf, size_t size, uint8_t psn_wrapper_type)
{
	// Shift everything down by 4 bytes
	memmove(buf + TAKION_PSN_WRAPPER_SIZE, buf, size);
	
	// Add the 4-byte PSN wrapper at the beginning
	buf[0] = 0x00;
	buf[1] = 0x00;
	buf[2] = 0x00;
	buf[3] = psn_wrapper_type;
	
	return size + TAKION_PSN_WRAPPER_SIZE;
}

typedef struct takion_message_payload_init_ack_t
{
	uint32_t tag;
	uint32_t a_rwnd;
	uint16_t outbound_streams;
	uint16_t inbound_streams;
	uint32_t initial_seq_num;
	uint8_t cookie[TAKION_COOKIE_SIZE];
} TakionMessagePayloadInitAck;

typedef struct
{
	uint8_t *packet_buf;
	size_t packet_size;
	uint8_t type_b;
	uint8_t *payload; // inside packet_buf
	size_t payload_size;
	uint16_t channel;
} TakionDataPacketEntry;

typedef struct chiaki_takion_postponed_packet_t
{
	uint8_t *buf;
	size_t buf_size;
} ChiakiTakionPostponedPacket;

static void *takion_thread_func(void *user);
static void takion_handle_packet(ChiakiTakion *takion, uint8_t *buf, size_t buf_size);
static ChiakiErrorCode takion_handle_packet_mac(ChiakiTakion *takion, uint8_t base_type, uint8_t *buf, size_t buf_size);
static void takion_handle_packet_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size);
static void takion_handle_packet_message_data(ChiakiTakion *takion, uint8_t *packet_buf, size_t packet_buf_size, uint8_t type_b, uint8_t *payload, size_t payload_size);
static void takion_handle_packet_message_data_ack(ChiakiTakion *takion, uint8_t flags, uint8_t *buf, size_t buf_size);
static ChiakiErrorCode takion_parse_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size, TakionMessage *msg);
static void takion_write_message_header(uint8_t *buf, uint32_t tag, uint64_t key_pos, uint8_t chunk_type, uint8_t chunk_flags, size_t payload_data_size);
static ChiakiErrorCode takion_send_message_init(ChiakiTakion *takion, TakionMessagePayloadInit *payload);
static ChiakiErrorCode takion_send_message_cookie(ChiakiTakion *takion, uint8_t *cookie);
static ChiakiErrorCode takion_recv(ChiakiTakion *takion, uint8_t *buf, size_t *buf_size, uint64_t timeout_ms);
static ChiakiErrorCode takion_recv_message_init_ack(ChiakiTakion *takion, TakionMessagePayloadInitAck *payload);
static ChiakiErrorCode takion_recv_message_cookie_ack(ChiakiTakion *takion);
static void takion_handle_packet_av(ChiakiTakion *takion, uint8_t base_type, uint8_t *buf, size_t buf_size);
static void takion_handle_packet_ext_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size);
static ChiakiErrorCode takion_read_extra_sock_messages(ChiakiTakion *takion);

static volatile bool takion_qos_enabled = true;

CHIAKI_EXPORT void chiaki_takion_set_qos(bool enabled)
{
	takion_qos_enabled = enabled;
}

/* DSCP EF (46) in the TOS / traffic-class byte. Wi-Fi (WMM) maps it to the video access category, ahead of
 * best-effort traffic; routers that ignore DSCP just forward it as before. Failure is logged, never fatal. */
static void takion_apply_qos(ChiakiTakion *takion)
{
#ifndef _WIN32
	if(!takion_qos_enabled)
	{
		CHIAKI_LOGI(takion->log, "Takion packet priority off");
		return;
	}
	const int tos = 46 << 2;
	struct sockaddr_storage local;
	socklen_t local_len = sizeof(local);
	int family = AF_INET;
	if(getsockname(takion->sock, (struct sockaddr *)&local, &local_len) == 0)
		family = local.ss_family;
	int r = -1;
#ifdef IPV6_TCLASS
	if(family == AF_INET6)
		r = setsockopt(takion->sock, IPPROTO_IPV6, IPV6_TCLASS, (const CHIAKI_SOCKET_BUF_TYPE)&tos, sizeof(tos));
	else
#endif
		r = setsockopt(takion->sock, IPPROTO_IP, IP_TOS, (const CHIAKI_SOCKET_BUF_TYPE)&tos, sizeof(tos));
	if(r < 0)
		CHIAKI_LOGW(takion->log, "Takion failed to set packet priority (DSCP EF): " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
	else
		CHIAKI_LOGI(takion->log, "Takion packet priority on (DSCP EF, %s)", family == AF_INET6 ? "IPv6" : "IPv4");
#endif
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_connect(ChiakiTakion *takion, ChiakiTakionConnectInfo *info, chiaki_socket_t *sock)
{
	ChiakiErrorCode ret = CHIAKI_ERR_SUCCESS;

	takion->log = info->log;
	takion->close_socket = info->close_socket;
	takion->version = info->protocol_version;
	/*
	 * Takion feature 17 ("extended header"). isValid @0x2CA640 in
	 * libScePSNowGkp permits feature 0x11 only for categories 20 (f < 0x13),
	 * 21 (f < 0x14) and 22/23 (f < 0x16). 19 caps at f < 0x11, so 19 and below
	 * are off. See the field comment in takion.h for the wire effect.
	 */
	/*
	 * Takion feature 17 ("extended header"): 8 bytes inserted at packet offset
	 * 1, shifting mac/key_pos and the AV header. Firmware and live MAC checks
	 * establish that the extension applies to VIDEO/AUDIO packets only. Control,
	 * congestion and handshake packets retain their legacy layout. The receive
	 * parser and MAC/key-position helpers below already use that scope; the send
	 * insertion path still needs the same packet-type check before a full v23 run.
	 */
#ifndef CHIAKI_EXT_HEADER_ENABLE
#define CHIAKI_EXT_HEADER_ENABLE 1
#endif
	takion->ext_header = CHIAKI_EXT_HEADER_ENABLE
		&& (takion->version == 20 || takion->version == 21
			|| takion->version == 22 || takion->version == 23);
	takion->service_type = chiaki_service_type_normalize(info->service_type);
	takion->psn_wrapper_type = info->psn_wrapper_type;
	takion->is_ping_handshake = info->is_ping_handshake;
	takion->disable_audio_video = info->disable_audio_video;

	switch(takion->version)
	{
		case 7:
			takion->av_packet_parse = chiaki_takion_v7_av_packet_parse;
			break;
		case 9:
			takion->av_packet_parse = chiaki_takion_v9_av_packet_parse;
			break;
		case 12:
			takion->av_packet_parse = chiaki_takion_v12_av_packet_parse;
			break;
		case CHIAKI_KRATOS_TAKION_VER:
			takion->av_packet_parse = chiaki_takion_v12_av_packet_parse;
			break;
#if CHIAKI_RP_TAKION_VER != 12 && CHIAKI_RP_TAKION_VER != 9 && CHIAKI_RP_TAKION_VER != CHIAKI_CLOUD_TAKION_VER
		case CHIAKI_RP_TAKION_VER:
			/*
			 * Remote Play at a category that permits feature 10 (15..20), so a
			 * declared "padspk" channel survives the server's name filter.
			 * Feature 17 (extended header) only turns on at 20+, so below that
			 * the v12 AV header layout still applies and its parser is correct.
			 */
			takion->av_packet_parse = chiaki_takion_v12_av_packet_parse;
			break;
#endif
#if CHIAKI_CLOUD_TAKION_V23
		case CHIAKI_CLOUD_TAKION_VER:
			/*
			 * PHASE 1 ONLY. There is no v23 AV parser yet, so v12's is aliased
			 * in purely so that init does not bail before the handshake runs.
			 *
			 * The v23 AV header layout genuinely differs (channel discriminator
			 * is the low nibble of offset 27, FEC class at offset 15, vs v12's
			 * byte at 0x13), so video/audio WILL be wrong or absent. That is
			 * expected and is not what this run is measuring.
			 *
			 * What matters is STREAMINFO, which is plaintext and arrives before
			 * any AV packet: 5 audio channels means version is not the gate,
			 * 10 means it is. Read the channel table in the log, not the picture.
			 */
			if(takion->ext_header)
			{
				CHIAKI_LOGI(takion->log, "V23: extended header ON (feature 17) -- 8 bytes inserted at offset 1, all fields shifted by 8.");
				takion->av_packet_parse = chiaki_takion_v23_av_packet_parse;
			}
			else
			{
				CHIAKI_LOGI(takion->log, "V%u: extended header OFF -- v12 AV layout applies.", (unsigned int)takion->version);
				takion->av_packet_parse = chiaki_takion_v12_av_packet_parse;
			}
			break;
#endif
		default:
			CHIAKI_LOGE(takion->log, "Unknown Takion Protocol Version %u", (unsigned int)takion->version);
			return CHIAKI_ERR_INVALID_DATA;
	}

	takion->gkcrypt_local = NULL;
	ret = chiaki_mutex_init(&takion->gkcrypt_local_mutex, true);
	if(ret != CHIAKI_ERR_SUCCESS)
		return ret;
	takion->key_pos_local = 0;
	takion->gkcrypt_remote = NULL;
	takion->cb = info->cb;
	takion->cb_user = info->cb_user;
	takion->a_rwnd = TAKION_A_RWND;

	takion->tag_local = chiaki_random_32();
	takion->seq_num_local = takion->tag_local;
	ret = chiaki_mutex_init(&takion->seq_num_local_mutex, false);
	if(ret != CHIAKI_ERR_SUCCESS)
		goto error_gkcrypt_local_mutex;
	takion->tag_remote = 0;

	takion->enable_crypt = info->enable_crypt;
	takion->postponed_packets = NULL;
	takion->postponed_packets_size = 0;
	takion->postponed_packets_count = 0;
	takion->enable_dualsense = info->enable_dualsense;

	CHIAKI_LOGI(takion->log, "Takion connecting (version %u, service_type: %s)", (unsigned int)info->protocol_version,
		chiaki_service_type_string(takion->service_type));
	bool mac_dontfrag = true;

	ChiakiErrorCode err = chiaki_stop_pipe_init(&takion->stop_pipe);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to create stop pipe");
		goto error_seq_num_local_mutex;
	}

	if(sock)
	{
		takion->sock = *sock;
		err = takion_read_extra_sock_messages(takion);
		if(err != CHIAKI_ERR_SUCCESS && err != CHIAKI_ERR_TIMEOUT)
		{
			CHIAKI_LOGE(takion->log, "Takion had problem reading extra messages from socket using PSN Connection with error: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
			goto error_sock;
		}
		const int rcvbuf_val = takion->a_rwnd;
		int r = setsockopt(takion->sock, SOL_SOCKET, SO_RCVBUF, (const CHIAKI_SOCKET_BUF_TYPE)&rcvbuf_val, sizeof(rcvbuf_val));
		if(r < 0)
		{
			CHIAKI_LOGE(takion->log, "Takion failed to setsockopt SO_RCVBUF: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
			ret = CHIAKI_ERR_NETWORK;
			goto error_sock;
		}

		int actual_rcvbuf = 0;
		socklen_t actual_rcvbuf_len = sizeof(actual_rcvbuf);
		if(getsockopt(takion->sock, SOL_SOCKET, SO_RCVBUF, (CHIAKI_SOCKET_BUF_TYPE)&actual_rcvbuf, &actual_rcvbuf_len) == 0)
		{
			CHIAKI_LOGI(
				takion->log,
				"TAKION_RCVBUF_DETAIL requested=%d actual=%d",
				rcvbuf_val,
				actual_rcvbuf
			);
		}
		else
		{
			CHIAKI_LOGW(takion->log, "TAKION_RCVBUF_DETAIL getsockopt failed");
		}

#if defined(__APPLE__) && TARGET_OS_OSX
		// macOS < 11 doesn't support IP_DONTFRAG
		SInt32 majorVersion;
		Gestalt(gestaltSystemVersionMajor, &majorVersion);
		if(majorVersion < 11)
		{
			mac_dontfrag = false;
		}
#elif defined(__APPLE__)
		// iOS/tvOS/watchOS always support IP_DONTFRAG
		mac_dontfrag = true;
#endif
		if(info->ip_dontfrag)
		{
#if defined(_WIN32)
			const DWORD dontfragment_val = 1;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAGMENT, (const CHIAKI_SOCKET_BUF_TYPE)&dontfragment_val, sizeof(dontfragment_val));
#elif defined(__FreeBSD__) || defined(__SWITCH__) || defined(__APPLE__)
			if(mac_dontfrag)
			{
				const int dontfrag_val = 1;
				r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAG, (const CHIAKI_SOCKET_BUF_TYPE)&dontfrag_val, sizeof(dontfrag_val));
			}
			else
				CHIAKI_LOGW(takion->log, "Don't fragment is not supported on this platform, MTU values may be incorrect.");
#elif defined(IP_PMTUDISC_DO)
			const int mtu_discover_val = IP_PMTUDISC_DO;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_MTU_DISCOVER, (const CHIAKI_SOCKET_BUF_TYPE)&mtu_discover_val, sizeof(mtu_discover_val));
#else
			// macOS older than MacOS Big Sur (11) and OpenBSD
			CHIAKI_LOGW(takion->log, "Don't fragment is not supported on this platform, MTU values may be incorrect.");
#define NO_DONTFRAG
#endif

#ifndef NO_DONTFRAG
			if(r < 0 && mac_dontfrag)
			{
				CHIAKI_LOGE(takion->log, "Takion failed to setsockopt IP_MTU_DISCOVER: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
				ret = CHIAKI_ERR_NETWORK;
				goto error_sock;
			}
			CHIAKI_LOGI(takion->log, "Takion enabled Don't Fragment Bit");
#endif
		}
		else
		{
#if defined(_WIN32)
			const DWORD dontfragment_val = 0;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAGMENT, (const CHIAKI_SOCKET_BUF_TYPE)&dontfragment_val, sizeof(dontfragment_val));
#elif defined(__FreeBSD__) || defined(__SWITCH__) || defined(__APPLE__)
			if(mac_dontfrag)
			{
				const int dontfrag_val = 0;
				r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAG, (const CHIAKI_SOCKET_BUF_TYPE)&dontfrag_val, sizeof(dontfrag_val));
			}
#elif defined(IP_PMTUDISC_DO)
			const int mtu_discover_val = IP_PMTUDISC_DONT;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_MTU_DISCOVER, (const CHIAKI_SOCKET_BUF_TYPE)&mtu_discover_val, sizeof(mtu_discover_val));
#else
			// macOS older than MacOS Big Sur (11) and OpenBSD
#define NO_DONTFRAG
#endif

#ifndef NO_DONTFRAG
			if(r < 0 && mac_dontfrag)
			{
				CHIAKI_LOGE(takion->log, "Takion failed to unset setsockopt IP_MTU_DISCOVER: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
				ret = CHIAKI_ERR_NETWORK;
				goto error_sock;
			}
			CHIAKI_LOGI(takion->log, "Takion disabled Don't Fragment Bit");
#endif
		}
	}
	else
	{
		takion->sock = socket(info->sa->sa_family, SOCK_DGRAM, IPPROTO_UDP);
		if(CHIAKI_SOCKET_IS_INVALID(takion->sock))
		{
			CHIAKI_LOGE(takion->log, "Takion failed to create socket");
			ret = CHIAKI_ERR_NETWORK;
			goto error_pipe;
		}
		const int rcvbuf_val = takion->a_rwnd;
		int r = setsockopt(takion->sock, SOL_SOCKET, SO_RCVBUF, (const CHIAKI_SOCKET_BUF_TYPE)&rcvbuf_val, sizeof(rcvbuf_val));
		if(r < 0)
		{
			CHIAKI_LOGE(takion->log, "Takion failed to setsockopt SO_RCVBUF: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
			ret = CHIAKI_ERR_NETWORK;
			goto error_sock;
		}
		int actual_rcvbuf = 0;
		socklen_t actual_rcvbuf_len = sizeof(actual_rcvbuf);
		if(getsockopt(takion->sock, SOL_SOCKET, SO_RCVBUF, (CHIAKI_SOCKET_BUF_TYPE)&actual_rcvbuf, &actual_rcvbuf_len) == 0)
		{
			CHIAKI_LOGI(
				takion->log,
				"TAKION_RCVBUF_DETAIL requested=%d actual=%d",
				rcvbuf_val,
				actual_rcvbuf
			);
		}
		else
		{
			CHIAKI_LOGW(takion->log, "TAKION_RCVBUF_DETAIL getsockopt failed");
		}
		if(info->ip_dontfrag)
		{
#if defined(__APPLE__) && TARGET_OS_OSX
			// macOS < 11 doesn't support IP_DONTFRAG
			SInt32 majorVersion;
			Gestalt(gestaltSystemVersionMajor, &majorVersion);
			if(majorVersion < 11)
			{
				mac_dontfrag = false;
			}
#elif defined(__APPLE__)
			// iOS/tvOS/watchOS always support IP_DONTFRAG
			mac_dontfrag = true;
#endif
#if defined(_WIN32)
			const DWORD dontfragment_val = 1;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAGMENT, (const CHIAKI_SOCKET_BUF_TYPE)&dontfragment_val, sizeof(dontfragment_val));
#elif defined(__FreeBSD__) || defined(__SWITCH__) || defined(__APPLE__)
			const int dontfrag_val = 1;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAG, (const CHIAKI_SOCKET_BUF_TYPE)&dontfrag_val, sizeof(dontfrag_val));
#elif defined(IP_PMTUDISC_DO)
			if(mac_dontfrag)
			{
				const int mtu_discover_val = IP_PMTUDISC_DO;
				r = setsockopt(takion->sock, IPPROTO_IP, IP_MTU_DISCOVER, (const CHIAKI_SOCKET_BUF_TYPE)&mtu_discover_val, sizeof(mtu_discover_val));
			}
			else
				CHIAKI_LOGW(takion->log, "Don't fragment is not supported on this platform, MTU values may be incorrect.");
#else
			// macOS older than MacOS Big Sur (11) and OpenBSD
			CHIAKI_LOGW(takion->log, "Don't fragment is not supported on this platform, MTU values may be incorrect.");
#define NO_DONTFRAG
#endif

#ifndef NO_DONTFRAG
			if(r < 0 && mac_dontfrag)
			{
				CHIAKI_LOGE(takion->log, "Takion failed to setsockopt IP_MTU_DISCOVER: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
				ret = CHIAKI_ERR_NETWORK;
				goto error_sock;
			}
			CHIAKI_LOGI(takion->log, "Takion enabled Don't Fragment Bit");
#endif
		}
		else
		{
#if defined(_WIN32)
			const DWORD dontfragment_val = 0;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAGMENT, (const CHIAKI_SOCKET_BUF_TYPE)&dontfragment_val, sizeof(dontfragment_val));
#elif defined(__FreeBSD__) || defined(__SWITCH__) || defined(__APPLE__)
			if(mac_dontfrag)
			{
				const int dontfrag_val = 0;
				r = setsockopt(takion->sock, IPPROTO_IP, IP_DONTFRAG, (const CHIAKI_SOCKET_BUF_TYPE)&dontfrag_val, sizeof(dontfrag_val));
			}
#elif defined(IP_PMTUDISC_DO)
			const int mtu_discover_val = IP_PMTUDISC_DONT;
			r = setsockopt(takion->sock, IPPROTO_IP, IP_MTU_DISCOVER, (const CHIAKI_SOCKET_BUF_TYPE)&mtu_discover_val, sizeof(mtu_discover_val));
#else
			// macOS older than MacOS Big Sur (11) and OpenBSD
#define NO_DONTFRAG
#endif

#ifndef NO_DONTFRAG
			if(r < 0 && mac_dontfrag)
			{
				CHIAKI_LOGE(takion->log, "Takion failed to unset setsockopt IP_MTU_DISCOVER: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
				ret = CHIAKI_ERR_NETWORK;
				goto error_sock;
			}
			CHIAKI_LOGI(takion->log, "Takion disabled Don't Fragment Bit");
#endif
		}

		r = connect(takion->sock, info->sa, info->sa_len);
		if(r < 0)
		{
			CHIAKI_LOGE(takion->log, "Takion failed to connect: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
			ret = CHIAKI_ERR_NETWORK;
			goto error_sock;
		}
		if(r != CHIAKI_ERR_SUCCESS)
		{
			ret = err;
			goto error_sock;
		}
	}

	takion_apply_qos(takion);

	err = chiaki_thread_create(&takion->thread, takion_thread_func, takion);

	chiaki_thread_set_name(&takion->thread, "Chiaki Takion");

	return CHIAKI_ERR_SUCCESS;

error_sock:
	if(!CHIAKI_SOCKET_IS_INVALID(takion->sock))
	{
		CHIAKI_SOCKET_CLOSE(takion->sock);
		takion->sock = CHIAKI_INVALID_SOCKET;
	}
error_pipe:
	chiaki_stop_pipe_fini(&takion->stop_pipe);
error_seq_num_local_mutex:
	chiaki_mutex_fini(&takion->seq_num_local_mutex);
error_gkcrypt_local_mutex:
	chiaki_mutex_fini(&takion->gkcrypt_local_mutex);
	return ret;
}

CHIAKI_EXPORT void chiaki_takion_close(ChiakiTakion *takion)
{
	chiaki_stop_pipe_stop(&takion->stop_pipe);
	chiaki_thread_join(&takion->thread, NULL);
	chiaki_stop_pipe_fini(&takion->stop_pipe);
	chiaki_mutex_fini(&takion->seq_num_local_mutex);
	chiaki_mutex_fini(&takion->gkcrypt_local_mutex);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_crypt_advance_key_pos(ChiakiTakion *takion, size_t data_size, uint64_t *key_pos)
{
	data_size += data_size % CHIAKI_GKCRYPT_BLOCK_SIZE;
	ChiakiErrorCode err = chiaki_mutex_lock(&takion->gkcrypt_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	if(takion->gkcrypt_local)
	{
		uint64_t cur = takion->key_pos_local;
		if(SIZE_MAX - cur < data_size)
		{
			chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
			return CHIAKI_ERR_OVERFLOW;
		}

		*key_pos = cur;
		takion->key_pos_local = cur + data_size;
	}
	else
		*key_pos = 0;

	chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_raw(ChiakiTakion *takion, const uint8_t *buf, size_t buf_size)
{
	int r = send(takion->sock, buf, buf_size, 0);
	if(r < 0)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to send raw: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
		return CHIAKI_ERR_NETWORK;
	}
	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode chiaki_takion_packet_read_key_pos(ChiakiTakion *takion, uint8_t *buf, size_t buf_size, uint64_t *key_pos_out)
{
	if(buf_size < 1)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	// Incoming packets do NOT have PSN wrapper (only outgoing packets have it)
	TakionPacketType base_type = buf[0] & TAKION_PACKET_BASE_TYPE_MASK;
	int key_pos_offset = takion_packet_type_key_pos_offset(base_type);
	if(takion->ext_header && key_pos_offset >= 0
			&& (base_type == TAKION_PACKET_TYPE_VIDEO || base_type == TAKION_PACKET_TYPE_AUDIO
				|| base_type == TAKION_PACKET_TYPE_EXT_MESSAGE))
		key_pos_offset += CHIAKI_TAKION_EXT_HEADER_SIZE;
	if(key_pos_offset < 0)
		return CHIAKI_ERR_INVALID_DATA;

	if(buf_size < key_pos_offset + sizeof(uint32_t))
		return CHIAKI_ERR_BUF_TOO_SMALL;

	uint32_t key_pos_low = ntohl(*((chiaki_unaligned_uint32_t *)(buf + key_pos_offset)));
	*key_pos_out = chiaki_key_state_request_pos(&takion->key_state, key_pos_low, false);

	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_packet_mac(ChiakiGKCrypt *crypt, uint8_t *buf, size_t buf_size, uint64_t key_pos, uint8_t *mac_out, uint8_t *mac_old_out, bool has_psn_wrapper, bool ext_header)
{
	if(buf_size < 1)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	// Adjust offsets if PSN wrapper is present (cloud play)
	int psn_offset = has_psn_wrapper ? TAKION_PSN_WRAPPER_SIZE : 0;

	TakionPacketType base_type = buf[psn_offset] & TAKION_PACKET_BASE_TYPE_MASK;
	int mac_offset = takion_packet_type_mac_offset(base_type);
	int key_pos_offset = takion_packet_type_key_pos_offset(base_type);
	if(mac_offset < 0 || key_pos_offset < 0)
		return CHIAKI_ERR_INVALID_DATA;
	
	// Add PSN wrapper offset to all field positions
	mac_offset += psn_offset;
	key_pos_offset += psn_offset;
	/*
	 * Feature 17 shifts AV packets ONLY -- not control/congestion.
	 *
	 * Evidence: with the shift applied to everything, BANG is accepted and then
	 * STREAMINFO never arrives (control messages fail their MAC and are
	 * dropped). With it applied to nothing, STREAMINFO arrives fine but every
	 * video/audio packet fails its MAC with a nonsense key_pos (0x9ffc0006),
	 * i.e. read from the wrong offset. Only the AV path is shifted, plus the
	 * type-14 ExtMessage (`0x0E || extension[8, v20+] || header[12]`).
	 */
	if(ext_header && (base_type == TAKION_PACKET_TYPE_VIDEO || base_type == TAKION_PACKET_TYPE_AUDIO
			|| base_type == TAKION_PACKET_TYPE_EXT_MESSAGE))
	{
		mac_offset += CHIAKI_TAKION_EXT_HEADER_SIZE;
		key_pos_offset += CHIAKI_TAKION_EXT_HEADER_SIZE;
	}

	if(buf_size < mac_offset + CHIAKI_GKCRYPT_GMAC_SIZE || buf_size < key_pos_offset + sizeof(uint32_t))
		return CHIAKI_ERR_BUF_TOO_SMALL;

	if(mac_old_out)
		memcpy(mac_old_out, buf + mac_offset, CHIAKI_GKCRYPT_GMAC_SIZE);

	memset(buf + mac_offset, 0, CHIAKI_GKCRYPT_GMAC_SIZE);

	if(crypt)
	{
		uint8_t key_pos_tmp[sizeof(uint32_t)];
		if(base_type == TAKION_PACKET_TYPE_CONTROL || base_type == TAKION_PACKET_TYPE_CONGESTION)
		{
			memcpy(key_pos_tmp, buf + key_pos_offset, sizeof(uint32_t));
			memset(buf + key_pos_offset, 0, sizeof(uint32_t));
		}
		// For Cloud Play, compute MAC over the Takion packet only (skip PSN wrapper)
		uint8_t *mac_buf = buf + psn_offset;
		size_t mac_buf_size = buf_size - psn_offset;
		ChiakiErrorCode err = chiaki_gkcrypt_gmac(crypt, key_pos, mac_buf, mac_buf_size, buf + mac_offset);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
		if(base_type == TAKION_PACKET_TYPE_CONTROL || base_type == TAKION_PACKET_TYPE_CONGESTION)
			memcpy(buf + key_pos_offset, key_pos_tmp, sizeof(uint32_t));
	}

	if(mac_out)
		memcpy(mac_out, buf + mac_offset, CHIAKI_GKCRYPT_GMAC_SIZE);

	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send(ChiakiTakion *takion, uint8_t *buf, size_t buf_size, uint64_t key_pos)
{
	ChiakiErrorCode err = chiaki_mutex_lock(&takion->gkcrypt_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	uint8_t mac[CHIAKI_GKCRYPT_GMAC_SIZE];
	// Simplified: trust that callers add wrapper when psn_wrapper_type > 0
	// All callers of chiaki_takion_send correctly add wrapper:
	// - chiaki_takion_send_message_data (line 643)
	// - chiaki_takion_send_message_data_cont (line 695)
	// - chiaki_takion_send_message_data_ack (line 735)
	// - chiaki_takion_send_congestion (line 764)
	bool has_psn_wrapper = (takion->psn_wrapper_type > 0);
	
	// OLD CODE: Byte-checking detection (commented out for potential revert)
	// Detect if packet actually has PSN wrapper by checking first 4 bytes
	// PSN wrapper pattern is: 00 00 00 <psn_wrapper_type>
	// Only check if psn_wrapper_type is non-zero (0 means no wrapper)
	// bool has_psn_wrapper = false;
	// if(takion->psn_wrapper_type > 0 && buf_size >= 4)
	// {
	// 	// Check if packet starts with PSN wrapper pattern (00 00 00 <type>)
	// 	// The wrapper type should match takion->psn_wrapper_type
	// 	if(buf[0] == 0x00 && buf[1] == 0x00 && buf[2] == 0x00 && buf[3] == takion->psn_wrapper_type)
	// 		has_psn_wrapper = true;
	// }
	
	/*
	 * Takion feature 17: the sender inserts 8 bytes at Takion offset 1
	 * (BE32 timestamp, BE32 sequence) before MACing. Firmware encode is
	 * libScePSNowGkp @0x2C4EE0; the send path @0x2B9A40 calls it with
	 * (buf + 1, total_len) and grows the header length by 8 (@0x2BB5E4).
	 */
	uint8_t *send_buf = buf;
	size_t send_size = buf_size;
	uint8_t *ext_buf = NULL;
	if(takion->ext_header)
	{
		size_t po = has_psn_wrapper ? TAKION_PSN_WRAPPER_SIZE : 0;
		if(buf_size < po + 1)
		{
			chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
			return CHIAKI_ERR_BUF_TOO_SMALL;
		}
		ext_buf = malloc(buf_size + CHIAKI_TAKION_EXT_HEADER_SIZE);
		if(!ext_buf)
		{
			chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
			return CHIAKI_ERR_MEMORY;
		}
		memcpy(ext_buf, buf, po + 1);
		uint32_t ts_be = htonl((uint32_t)chiaki_time_now_monotonic_ms());
		uint32_t seq_be = htonl(takion->ext_header_seq++);
		memcpy(ext_buf + po + 1, &ts_be, sizeof(ts_be));
		memcpy(ext_buf + po + 1 + sizeof(ts_be), &seq_be, sizeof(seq_be));
		memcpy(ext_buf + po + 1 + CHIAKI_TAKION_EXT_HEADER_SIZE,
			buf + po + 1, buf_size - po - 1);
		send_buf = ext_buf;
		send_size = buf_size + CHIAKI_TAKION_EXT_HEADER_SIZE;
	}

	err = chiaki_takion_packet_mac(takion->gkcrypt_local, send_buf, send_size, key_pos, mac, NULL, has_psn_wrapper, takion->ext_header);
	chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		free(ext_buf);
		return err;
	}

	//CHIAKI_LOGD(takion->log, "Takion sending:");
	//chiaki_log_hexdump(takion->log, CHIAKI_LOG_DEBUG, buf, buf_size);

	err = chiaki_takion_send_raw(takion, send_buf, send_size);
	free(ext_buf);
	return err;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_message_data(ChiakiTakion *takion, uint8_t chunk_flags, uint16_t channel, uint8_t *buf, size_t buf_size, ChiakiSeqNum32 *seq_num)
{
	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(takion, buf_size, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	return chiaki_takion_send_message_data_at(takion, chunk_flags, channel, buf, buf_size, seq_num, key_pos);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_message_data_at(ChiakiTakion *takion, uint8_t chunk_flags, uint16_t channel, uint8_t *buf, size_t buf_size, ChiakiSeqNum32 *seq_num, uint64_t key_pos)
{
	// TODO: can we make this more memory-efficient?
	// TODO: split packet if necessary?
	ChiakiErrorCode err;

	size_t packet_size = 1 + (TAKION_MESSAGE_HEADER_SIZE + TAKION_PSN_WRAPPER_SIZE) + 9 + buf_size;
	uint8_t *packet_buf = malloc(packet_size);
	if(!packet_buf)
		return CHIAKI_ERR_MEMORY;
	packet_buf[0] = TAKION_PACKET_TYPE_CONTROL;

	takion_write_message_header(packet_buf + 1, takion->tag_remote, key_pos, TAKION_CHUNK_TYPE_DATA, chunk_flags, 9 + buf_size);

	uint8_t *msg_payload = packet_buf + 1 + TAKION_MESSAGE_HEADER_SIZE;

	err = chiaki_mutex_lock(&takion->seq_num_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	ChiakiSeqNum32 seq_num_val = takion->seq_num_local++;
	chiaki_mutex_unlock(&takion->seq_num_local_mutex);

	*((chiaki_unaligned_uint32_t *)(msg_payload + 0)) = htonl(seq_num_val);
	*((chiaki_unaligned_uint16_t *)(msg_payload + 4)) = htons(channel);
	*((chiaki_unaligned_uint16_t *)(msg_payload + 6)) = 0;
	*(msg_payload + 8) = 0;
	memcpy(msg_payload + 9, buf, buf_size);

	size_t actual_packet_size = 1 + TAKION_MESSAGE_HEADER_SIZE + 9 + buf_size;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
		actual_packet_size = takion_add_cloud_wrapper(packet_buf, actual_packet_size, takion->psn_wrapper_type);
	
	err = chiaki_takion_send(takion, packet_buf, actual_packet_size, key_pos); // will alter packet_buf with gmac
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to send data packet: %s", chiaki_error_string(err));
		free(packet_buf);
		return err;
	}

	chiaki_takion_send_buffer_push(&takion->send_buffer, seq_num_val, packet_buf, actual_packet_size);

	if(seq_num)
		*seq_num = seq_num_val;

	return err;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_message_data_cont(ChiakiTakion *takion, uint8_t chunk_flags, uint16_t channel, uint8_t *buf, size_t buf_size, ChiakiSeqNum32 *seq_num)
{
	// TODO: can we make this more memory-efficient?
	// TODO: split packet if necessary?

	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(takion, buf_size, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	size_t packet_size = 1 + (TAKION_MESSAGE_HEADER_SIZE + TAKION_PSN_WRAPPER_SIZE) + 8 + buf_size;
	uint8_t *packet_buf = malloc(packet_size);
	if(!packet_buf)
		return CHIAKI_ERR_MEMORY;
	packet_buf[0] = TAKION_PACKET_TYPE_CONTROL;

	takion_write_message_header(packet_buf + 1, takion->tag_remote, key_pos, TAKION_CHUNK_TYPE_DATA, chunk_flags, 8 + buf_size);

	uint8_t *msg_payload = packet_buf + 1 + TAKION_MESSAGE_HEADER_SIZE;

	err = chiaki_mutex_lock(&takion->seq_num_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	ChiakiSeqNum32 seq_num_val = takion->seq_num_local++;
	chiaki_mutex_unlock(&takion->seq_num_local_mutex);

	*((chiaki_unaligned_uint32_t *)(msg_payload + 0)) = htonl(seq_num_val);
	*((chiaki_unaligned_uint16_t *)(msg_payload + 4)) = htons(channel);
	*((chiaki_unaligned_uint16_t *)(msg_payload + 6)) = 0;
	memcpy(msg_payload + 8, buf, buf_size);

	size_t actual_packet_size = 1 + TAKION_MESSAGE_HEADER_SIZE + 8 + buf_size;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
		actual_packet_size = takion_add_cloud_wrapper(packet_buf, actual_packet_size, takion->psn_wrapper_type);
	
	// CHIAKI_LOGV(takion->log, "Takion sending DATA_CONT message: seq_num=%#x, channel=%u, size=%zu", seq_num_val, channel, buf_size);
	err = chiaki_takion_send(takion, packet_buf, actual_packet_size, key_pos); // will alter packet_buf with gmac
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to send data packet: %s", chiaki_error_string(err));
		free(packet_buf);
		return err;
	}

	chiaki_takion_send_buffer_push(&takion->send_buffer, seq_num_val, packet_buf, actual_packet_size);

	if(seq_num)
		*seq_num = seq_num_val;

	return err;
}

static ChiakiErrorCode chiaki_takion_send_message_data_ack(ChiakiTakion *takion, uint32_t seq_num)
{
	uint8_t buf[1 + (TAKION_MESSAGE_HEADER_SIZE + TAKION_PSN_WRAPPER_SIZE) + 0xc];
	buf[0] = TAKION_PACKET_TYPE_CONTROL;

	// Advance key_pos by actual on-wire size, not sizeof(buf) which includes PSN wrapper slack.
	const size_t base_packet_size = 1 + TAKION_MESSAGE_HEADER_SIZE + 0xc;
	const size_t wire_packet_size = base_packet_size + (takion->psn_wrapper_type > 0 ? TAKION_PSN_WRAPPER_SIZE : 0);

	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(takion, wire_packet_size, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	takion_write_message_header(buf + 1, takion->tag_remote, key_pos, TAKION_CHUNK_TYPE_DATA_ACK, 0, 0xc);

	uint8_t *data_ack = buf + 1 + TAKION_MESSAGE_HEADER_SIZE;
	*((chiaki_unaligned_uint32_t *)(data_ack + 0)) = htonl(seq_num);
	*((chiaki_unaligned_uint32_t *)(data_ack + 4)) = htonl(takion->a_rwnd);
	*((chiaki_unaligned_uint16_t *)(data_ack + 8)) = 0;
	*((chiaki_unaligned_uint16_t *)(data_ack + 0xa)) = 0;

	size_t actual_packet_size = base_packet_size;
	if(takion->psn_wrapper_type > 0)
		actual_packet_size = takion_add_cloud_wrapper(buf, actual_packet_size, takion->psn_wrapper_type);

	return chiaki_takion_send(takion, buf, actual_packet_size, key_pos);
}

CHIAKI_EXPORT void chiaki_takion_format_congestion(uint8_t *buf, ChiakiTakionCongestionPacket *packet, uint64_t key_pos)
{
	buf[0] = TAKION_PACKET_TYPE_CONGESTION;
	*((chiaki_unaligned_uint16_t *)(buf + 1)) = htons(packet->word_0);
	*((chiaki_unaligned_uint16_t *)(buf + 3)) = htons(packet->received);
	*((chiaki_unaligned_uint16_t *)(buf + 5)) = htons(packet->lost);
	*((chiaki_unaligned_uint32_t *)(buf + 7)) = 0;
	*((chiaki_unaligned_uint32_t *)(buf + 0xb)) = htonl((uint32_t)key_pos);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_congestion(ChiakiTakion *takion, ChiakiTakionCongestionPacket *packet)
{
	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(takion, CHIAKI_TAKION_CONGESTION_PACKET_SIZE, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	// Allocate buffer with space for PSN wrapper if needed
	uint8_t buf[CHIAKI_TAKION_CONGESTION_PACKET_SIZE + TAKION_PSN_WRAPPER_SIZE];
	chiaki_takion_format_congestion(buf, packet, key_pos);
	
	size_t actual_size = CHIAKI_TAKION_CONGESTION_PACKET_SIZE;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
		actual_size = takion_add_cloud_wrapper(buf, actual_size, takion->psn_wrapper_type);
	
	// CHIAKI_LOGV(takion->log, "[OUTGOING CONGESTION] Sending CONGESTION packet: size=%zu", actual_size);
	// Use chiaki_takion_send to compute MAC instead of chiaki_takion_send_raw
	return chiaki_takion_send(takion, buf, actual_size, key_pos);
}

static ChiakiErrorCode takion_send_feedback_packet(ChiakiTakion *takion, uint8_t *buf, size_t buf_size)
{
	assert(buf_size >= 0xc);

	size_t payload_size = buf_size - 0xc;

	ChiakiErrorCode err = chiaki_mutex_lock(&takion->gkcrypt_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	uint64_t key_pos;
	err = chiaki_takion_crypt_advance_key_pos(takion, payload_size + CHIAKI_GKCRYPT_BLOCK_SIZE, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;

	err = chiaki_gkcrypt_encrypt(takion->gkcrypt_local, key_pos + CHIAKI_GKCRYPT_BLOCK_SIZE, buf + 0xc, payload_size);
	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;

	*((chiaki_unaligned_uint32_t *)(buf + 4)) = htonl((uint32_t)key_pos);

	// For Cloud Play, add wrapper first so MAC is computed over correct data
	size_t actual_size = buf_size;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
		actual_size = takion_add_cloud_wrapper(buf, actual_size, takion->psn_wrapper_type);
	
	// Compute MAC with knowledge of whether PSN wrapper is present
	bool has_psn_wrapper = (takion->psn_wrapper_type > 0);
	uint8_t *mac_buf = buf + (has_psn_wrapper ? TAKION_PSN_WRAPPER_SIZE : 0);
	size_t mac_buf_size = has_psn_wrapper ? buf_size : actual_size;
	err = chiaki_gkcrypt_gmac(takion->gkcrypt_local, key_pos, mac_buf, mac_buf_size, 
		mac_buf + 8);
	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;
	
	chiaki_takion_send_raw(takion, buf, actual_size);

beach:
	chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
	return err;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_feedback_state(ChiakiTakion *takion, uint8_t controller_id, ChiakiSeqNum16 seq_num, ChiakiFeedbackState *feedback_state)
{
	uint8_t buf[0xc + CHIAKI_FEEDBACK_STATE_BUF_SIZE_MAX + TAKION_PSN_WRAPPER_SIZE];
	buf[0] = TAKION_PACKET_TYPE_FEEDBACK_STATE;
	*((chiaki_unaligned_uint16_t *)(buf + 1)) = htons(seq_num);
	buf[3] = 0; // not a pad field: the pad is stamped into the state event below (multiplayer spec 6.2)
	*((chiaki_unaligned_uint32_t *)(buf + 4)) = 0; // key pos
	*((chiaki_unaligned_uint32_t *)(buf + 8)) = 0; // gmac
	size_t buf_sz;
	if(takion->version <= 9)
	{
		buf_sz = 0xc + CHIAKI_FEEDBACK_STATE_BUF_SIZE_V9;
		chiaki_feedback_state_format_v9(buf + 0xc, feedback_state);
	}
	else
	{
		buf_sz = 0xc + CHIAKI_FEEDBACK_STATE_BUF_SIZE_V12;
		chiaki_feedback_state_format_v12(buf + 0xc, feedback_state);
	}
	chiaki_feedback_stamp_pad(buf + 0xc, controller_id);
	return takion_send_feedback_packet(takion, buf, buf_sz);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_mic_packet(ChiakiTakion *takion, uint8_t *buf, size_t buf_size, bool ps5)
{
	uint8_t ps5_packet = 0;
	if(ps5)
		ps5_packet = 1;
	size_t payload_size = buf_size - 19 - ps5_packet;

	ChiakiErrorCode err = chiaki_mutex_lock(&takion->gkcrypt_local_mutex);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;
	uint64_t key_pos;
	err = chiaki_takion_crypt_advance_key_pos(takion, payload_size + CHIAKI_GKCRYPT_BLOCK_SIZE, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;

	err = chiaki_gkcrypt_encrypt(takion->gkcrypt_local, key_pos + CHIAKI_GKCRYPT_BLOCK_SIZE, buf + 19 + ps5_packet, payload_size);
	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;

	*((chiaki_unaligned_uint32_t *)(buf + 14)) = htonl((uint32_t)key_pos);

	// For Cloud Play, add wrapper first so MAC is computed over correct data
	size_t actual_size = buf_size;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
		actual_size = takion_add_cloud_wrapper(buf, actual_size, takion->psn_wrapper_type);
	
	// Compute MAC with knowledge of whether PSN wrapper is present
	bool has_psn_wrapper = (takion->psn_wrapper_type > 0);
	uint8_t *mac_buf = buf + (has_psn_wrapper ? TAKION_PSN_WRAPPER_SIZE : 0);
	size_t mac_buf_size = has_psn_wrapper ? buf_size : actual_size;
	err = chiaki_gkcrypt_gmac(takion->gkcrypt_local, key_pos, mac_buf, mac_buf_size, 
		mac_buf + 10);

	if(err != CHIAKI_ERR_SUCCESS)
		goto beach;
	
	chiaki_takion_send_raw(takion, buf, actual_size);
beach:
	chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
	return err;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_send_feedback_history(ChiakiTakion *takion, uint8_t controller_id, ChiakiSeqNum16 seq_num, uint8_t *payload, size_t payload_size)
{
	size_t buf_size = 0xc + payload_size + TAKION_PSN_WRAPPER_SIZE;
	uint8_t *buf = malloc(buf_size);
	if(!buf)
		return CHIAKI_ERR_MEMORY;
	buf[0] = TAKION_PACKET_TYPE_FEEDBACK_HISTORY;
	*((chiaki_unaligned_uint16_t *)(buf + 1)) = htons(seq_num);
	buf[3] = 0; // not a pad field: each history event carries its own pad (stamped by the feedback sender)
	(void)controller_id;
	*((chiaki_unaligned_uint32_t *)(buf + 4)) = 0; // key pos
	*((chiaki_unaligned_uint32_t *)(buf + 8)) = 0; // gmac
	memcpy(buf + 0xc, payload, payload_size);
	ChiakiErrorCode err = takion_send_feedback_packet(takion, buf, 0xc + payload_size);
	free(buf);
	return err;
}

static ChiakiErrorCode takion_handshake(ChiakiTakion *takion, uint32_t *seq_num_remote_initial)
{
	ChiakiErrorCode err;

	// INIT ->

	TakionMessagePayloadInit init_payload;
	init_payload.tag = takion->tag_local;
	init_payload.a_rwnd = TAKION_A_RWND;
	init_payload.outbound_streams = TAKION_OUTBOUND_STREAMS;
	init_payload.inbound_streams = TAKION_INBOUND_STREAMS;
	init_payload.initial_seq_num = takion->seq_num_local;
	int tries = 0;
	TakionMessagePayloadInitAck init_ack_payload;
	for(; tries < MAX_CONNECT_RESEND_TRIES; tries++)
	{
		if(tries > 0)
			CHIAKI_LOGW(takion->log, "Takion hasn't received init ack yet, retrying init [attempt %d] ...", tries + 1);
		memset(&init_ack_payload, 0, sizeof(TakionMessagePayloadInitAck));
		err = takion_send_message_init(takion, &init_payload);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			CHIAKI_LOGE(takion->log, "Takion failed to send init");
			return err;
		}

		CHIAKI_LOGI(takion->log, "Takion sent init");

		// INIT_ACK <-
		err = takion_recv_message_init_ack(takion, &init_ack_payload);
		if(err == CHIAKI_ERR_SUCCESS)
			break;
	}
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to receive init ack");
		return err;
	}

	if(init_ack_payload.tag == 0)
	{
		CHIAKI_LOGE(takion->log, "Takion remote tag in init ack is 0");
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	CHIAKI_LOGI(takion->log, "Takion received init ack with remote tag %#x, outbound streams: %#x, inbound streams: %#x",
		init_ack_payload.tag, init_ack_payload.outbound_streams, init_ack_payload.inbound_streams);

	takion->tag_remote = init_ack_payload.tag;
	// Changed from tag_remote to initial_seq_num for cloud play (seq numbers don't match tag)
	// TODO: Verify this still works correctly with PS4/PS5 Remote Play
	*seq_num_remote_initial = init_ack_payload.initial_seq_num;
	CHIAKI_LOGI(takion->log, "Takion init ack: initial_seq_num=0x%x (was using tag_remote=0x%x)", 
		(unsigned int)init_ack_payload.initial_seq_num, (unsigned int)takion->tag_remote);

	if(init_ack_payload.outbound_streams == 0 || init_ack_payload.inbound_streams == 0 || init_ack_payload.outbound_streams > TAKION_INBOUND_STREAMS || init_ack_payload.inbound_streams < TAKION_OUTBOUND_STREAMS)
	{
		CHIAKI_LOGE(takion->log, "Takion min/max check failed");
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	// COOKIE ->
	tries = 0;
	for(; tries < MAX_CONNECT_RESEND_TRIES; tries++)
	{
		if(tries > 0)
			CHIAKI_LOGW(takion->log, "Takion hasn't received cookie ack yet, resending cookie [attempt %d] ...", tries + 1);
		err = takion_send_message_cookie(takion, init_ack_payload.cookie);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			CHIAKI_LOGE(takion->log, "Takion failed to send cookie");
			return err;
		}

		CHIAKI_LOGI(takion->log, "Takion sent cookie");


		// COOKIE_ACK <-

		err = takion_recv_message_cookie_ack(takion);
		if(err == CHIAKI_ERR_SUCCESS)
			break;
	}
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to receive cookie ack");
		return err;
	}

	CHIAKI_LOGI(takion->log, "Takion received cookie ack");


	// done!

	CHIAKI_LOGI(takion->log, "Takion connected");

	return CHIAKI_ERR_SUCCESS;
}

static void takion_data_drop(uint64_t seq_num, void *elem_user, void *cb_user)
{
	ChiakiTakion *takion = cb_user;
	CHIAKI_LOGW(takion->log, "Takion dropping data with seq num %#llx", (unsigned long long)seq_num);
	TakionDataPacketEntry *entry = elem_user;
	free(entry->packet_buf);
	free(entry);
}

static void *takion_thread_func(void *user)
{
	ChiakiTakion *takion = user;
	// receives every video / audio / haptics packet: as important as the decoder output it feeds
	chiaki_thread_set_stream_priority(-8);

	uint32_t seq_num_remote_initial;
	if(takion_handshake(takion, &seq_num_remote_initial) != CHIAKI_ERR_SUCCESS)
		goto beach;

	if(chiaki_reorder_queue_init_32(&takion->data_queue, TAKION_REORDER_QUEUE_SIZE_EXP, seq_num_remote_initial) != CHIAKI_ERR_SUCCESS)
		goto beach;

	chiaki_reorder_queue_set_drop_cb(&takion->data_queue, takion_data_drop, takion);

	// The send buffer size MUST be consistent with the acked seqnums array size in takion_handle_packet_message_data_ack()
	if(chiaki_takion_send_buffer_init(&takion->send_buffer, takion, TAKION_SEND_BUFFER_SIZE) != CHIAKI_ERR_SUCCESS)
		goto error_reoder_queue;


	if(takion->cb)
	{
		ChiakiTakionEvent event = { 0 };
		event.type = CHIAKI_TAKION_EVENT_TYPE_CONNECTED;
		takion->cb(&event, takion->cb_user);
	}

	bool crypt_available = takion->gkcrypt_remote ? true : false;

	while(true)
	{
		if(takion->enable_crypt && !crypt_available && takion->gkcrypt_remote)
		{
			crypt_available = true;
			CHIAKI_LOGI(takion->log, "Crypt has become available. Re-checking MACs of %llu packets", (unsigned long long)chiaki_reorder_queue_count(&takion->data_queue));
			for(uint64_t i=0; i<chiaki_reorder_queue_count(&takion->data_queue); i++)
			{
				TakionDataPacketEntry *packet;
				bool peeked = chiaki_reorder_queue_peek(&takion->data_queue, i, NULL, (void **)&packet);
				if(!peeked)
					continue;
				if(packet->packet_size == 0)
					continue;
				uint8_t base_type = (uint8_t)(packet->packet_buf[0] & TAKION_PACKET_BASE_TYPE_MASK);
				if(takion_handle_packet_mac(takion, base_type, packet->packet_buf, packet->packet_size) != CHIAKI_ERR_SUCCESS)
				{
					CHIAKI_LOGW(takion->log, "Found an invalid MAC");
					chiaki_reorder_queue_drop(&takion->data_queue, i);
				}
			}

		}

		if(takion->postponed_packets && takion->gkcrypt_remote)
		{
			// there are some postponed packets that were waiting until crypt is initialized and it is now :-)

			CHIAKI_LOGI(takion->log, "Takion flushing %llu postpone packet(s)", (unsigned long long)takion->postponed_packets_count);

			for(size_t i=0; i<takion->postponed_packets_count; i++)
			{
				ChiakiTakionPostponedPacket *packet = &takion->postponed_packets[i];
				takion_handle_packet(takion, packet->buf, packet->buf_size);
			}
			free(takion->postponed_packets);
			takion->postponed_packets = NULL;
			takion->postponed_packets_size = 0;
			takion->postponed_packets_count = 0;
		}

		size_t received_size = 1500;
		uint8_t *buf = malloc(received_size); // TODO: no malloc?
		if(!buf)
			break;
		ChiakiErrorCode err = takion_recv(takion, buf, &received_size, UINT64_MAX);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			free(buf);
			break;
		}
		
		// CHIAKI_LOGV(takion->log, "Takion received packet: %zu bytes, type=%#x", received_size, buf[0]);
		
		uint8_t *resized_buf = realloc(buf, received_size);
		if(!resized_buf)
		{
		    free(buf);
		    continue;
		}
		takion_handle_packet(takion, resized_buf, received_size);
	}

	chiaki_takion_send_buffer_fini(&takion->send_buffer);

error_reoder_queue:
	chiaki_reorder_queue_fini(&takion->data_queue);

beach:
	if(takion->cb)
	{
		ChiakiTakionEvent event = { 0 };
		event.type = CHIAKI_TAKION_EVENT_TYPE_DISCONNECT;
		takion->cb(&event, takion->cb_user);
	}
	if(takion->close_socket)
	{
		if(!CHIAKI_SOCKET_IS_INVALID(takion->sock))
		{
			CHIAKI_SOCKET_CLOSE(takion->sock);
			takion->sock = CHIAKI_INVALID_SOCKET;
		}
	}
	return NULL;
}

static ChiakiErrorCode takion_recv(ChiakiTakion *takion, uint8_t *buf, size_t *buf_size, uint64_t timeout_ms)
{
	ChiakiErrorCode err = chiaki_stop_pipe_select_single(&takion->stop_pipe, takion->sock, false, timeout_ms);
	if(err == CHIAKI_ERR_TIMEOUT || err == CHIAKI_ERR_CANCELED)
		return err;
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion select failed: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
		return err;
	}

	CHIAKI_SSIZET_TYPE received_sz = recv(takion->sock, buf, *buf_size, 0);
	if(received_sz <= 0)
	{
		if(received_sz < 0)
			CHIAKI_LOGE(takion->log, "Takion recv failed: " CHIAKI_SOCKET_ERROR_FMT, CHIAKI_SOCKET_ERROR_VALUE);
		else
			CHIAKI_LOGE(takion->log, "Takion recv returned 0");
		return CHIAKI_ERR_NETWORK;
	}

	*buf_size = (size_t)received_sz;
	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode takion_handle_packet_mac(ChiakiTakion *takion, uint8_t base_type, uint8_t *buf, size_t buf_size)
{
	if(!takion->gkcrypt_remote)
		return CHIAKI_ERR_SUCCESS;

	uint8_t mac[CHIAKI_GKCRYPT_GMAC_SIZE];
	uint8_t mac_expected[CHIAKI_GKCRYPT_GMAC_SIZE];
	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_packet_read_key_pos(takion, buf, buf_size, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log,
				"Takion failed to pull key_pos: base_type=%u raw_type=0x%02x size=%zu ext_header=%u",
				(unsigned)base_type, buf_size ? (unsigned)buf[0] : 0,
				buf_size, takion->ext_header ? 1u : 0u);
		return err;
	}
	// Incoming packets do NOT have PSN wrapper (only outgoing packets have it)
	err = chiaki_takion_packet_mac(takion->gkcrypt_remote, buf, buf_size, key_pos, mac_expected, mac, false, takion->ext_header);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Takion failed to calculate mac for received packet");
		return err;
	}

	if(memcmp(mac_expected, mac, sizeof(mac)) != 0)
	{
		CHIAKI_LOGE(takion->log, "Takion packet MAC mismatch for packet type %#x with key_pos %#llx", base_type, key_pos);
		chiaki_log_hexdump(takion->log, CHIAKI_LOG_ERROR, buf, buf_size);
		CHIAKI_LOGD(takion->log, "GMAC:");
		chiaki_log_hexdump(takion->log, CHIAKI_LOG_DEBUG, mac, sizeof(mac));
		CHIAKI_LOGD(takion->log, "GMAC expected:");
		chiaki_log_hexdump(takion->log, CHIAKI_LOG_DEBUG, mac_expected, sizeof(mac_expected));
		return CHIAKI_ERR_INVALID_MAC;
	}

	chiaki_key_state_commit(&takion->key_state, key_pos);

	return CHIAKI_ERR_SUCCESS;
}

static void takion_postpone_packet(ChiakiTakion *takion, uint8_t *buf, size_t buf_size)
{
	if(!takion->postponed_packets)
	{
		takion->postponed_packets = calloc(TAKION_POSTPONE_PACKETS_SIZE, sizeof(ChiakiTakionPostponedPacket));
		if(!takion->postponed_packets)
			return;
		takion->postponed_packets_size = TAKION_POSTPONE_PACKETS_SIZE;
		takion->postponed_packets_count = 0;
	}

	if(takion->postponed_packets_count >= takion->postponed_packets_size)
	{
		CHIAKI_LOGE(takion->log, "Should postpone a packet, but there is no space left");
		return;
	}

	CHIAKI_LOGI(takion->log, "Postpone packet of size %#llx", (unsigned long long)buf_size);
	ChiakiTakionPostponedPacket *packet = &takion->postponed_packets[takion->postponed_packets_count++];
	packet->buf = buf;
	packet->buf_size = buf_size;
}

/**
 * @param buf ownership of this buf is taken.
 */
static void takion_handle_packet(ChiakiTakion *takion, uint8_t *buf, size_t buf_size)
{
	assert(buf_size > 0);
	uint8_t base_type = (uint8_t)(buf[0] & TAKION_PACKET_BASE_TYPE_MASK);

	if(takion_handle_packet_mac(takion, base_type, buf, buf_size) != CHIAKI_ERR_SUCCESS)
	{
		free(buf);
		return;
	}

	switch(base_type)
	{
		case TAKION_PACKET_TYPE_CONTROL:
			takion_handle_packet_message(takion, buf, buf_size);
			break;
		case TAKION_PACKET_TYPE_VIDEO:
		case TAKION_PACKET_TYPE_AUDIO:
			if(takion->enable_crypt && !takion->gkcrypt_remote)
				takion_postpone_packet(takion, buf, buf_size);
			else
			{
				takion_handle_packet_av(takion, base_type, buf, buf_size);
				free(buf);
			}
			break;
		case TAKION_PACKET_TYPE_EXT_MESSAGE:
			takion_handle_packet_ext_message(takion, buf, buf_size);
			free(buf);
			break;
		default:
			CHIAKI_LOGW(takion->log, "Takion packet with unknown type %#x received", base_type);
			chiaki_log_hexdump(takion->log, CHIAKI_LOG_WARNING, buf, buf_size);
			free(buf);
			break;
	}
}


static bool takion_pb_read_varint(const uint8_t **p, const uint8_t *end, uint64_t *out)
{
	uint64_t v = 0;
	for(unsigned shift = 0; shift < 64; shift += 7)
	{
		if(*p >= end)
			return false;
		uint8_t b = *(*p)++;
		v |= (uint64_t)(b & 0x7f) << shift;
		if(!(b & 0x80))
		{
			*out = v;
			return true;
		}
	}
	return false;
}

static size_t takion_pb_write_varint(uint8_t *out, uint64_t v)
{
	size_t n = 0;
	do
	{
		uint8_t b = v & 0x7f;
		v >>= 7;
		out[n++] = b | (v ? 0x80 : 0);
	} while(v);
	return n;
}

/**
 * Skip one protobuf field value of wire type wt. Returns false on malformed input.
 */
static bool takion_pb_skip(const uint8_t **p, const uint8_t *end, unsigned wt)
{
	uint64_t len;
	switch(wt)
	{
		case 0: return takion_pb_read_varint(p, end, &len);
		case 1: len = 8; break;
		case 5: len = 4; break;
		case 2:
			if(!takion_pb_read_varint(p, end, &len))
				return false;
			break;
		default: return false;
	}
	if(len > (uint64_t)(end - *p))
		return false;
	*p += len;
	return true;
}

/**
 * Answer an ExtMessage RTT ping (ping=true) with its pong (ping=false, same entryIndex and origSendTimestampUs), as
 * libchiaki-core's ClientInbound::process_extended_message does. The cloud server (v18+, feature 13) pings about once
 * a second to measure the round trip for its congestion control; unanswered pings were dropped as an unknown packet.
 */
static void takion_handle_packet_ext_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size)
{
	size_t prefix = 1 + (takion->ext_header ? CHIAKI_TAKION_EXT_HEADER_SIZE : 0);
	if(buf_size < prefix + TAKION_EXT_MESSAGE_HEADER_SIZE)
		return;
	uint8_t *header = buf + prefix;
	if(header[8] != 1 || header[9] != 0) // header version 1, outer type 0 = protobuf
		return;
	uint16_t flags = ntohs(*((chiaki_unaligned_uint16_t *)(header + 10)));
	uint8_t *body = header + TAKION_EXT_MESSAGE_HEADER_SIZE;
	size_t body_size = buf_size - prefix - TAKION_EXT_MESSAGE_HEADER_SIZE;
	bool encrypted = (flags & TAKION_EXT_MESSAGE_FLAG_ENCRYPTED) != 0;
	if(encrypted)
	{
		if(!takion->gkcrypt_remote)
			return;
		uint32_t key_pos_low = ntohl(*((chiaki_unaligned_uint32_t *)(header + 4)));
		uint64_t key_pos = chiaki_key_state_request_pos(&takion->key_state, key_pos_low, false);
		if(chiaki_gkcrypt_decrypt(takion->gkcrypt_remote, key_pos + CHIAKI_GKCRYPT_BLOCK_SIZE, body, body_size) != CHIAKI_ERR_SUCCESS)
			return;
	}

	// ExtMessage { type = 1 (RTT = 0, the default), rttPayload = 2 { ping = 1, entryIndex = 2, origSendTimestampUs = 3 } }
	const uint8_t *p = body, *end = body + body_size;
	uint64_t type = 0;
	const uint8_t *rtt = NULL;
	uint64_t rtt_size = 0;
	while(p < end)
	{
		uint64_t key;
		if(!takion_pb_read_varint(&p, end, &key))
			return;
		if(key == ((1 << 3) | 0))
		{
			if(!takion_pb_read_varint(&p, end, &type))
				return;
		}
		else if(key == ((2 << 3) | 2))
		{
			if(!takion_pb_read_varint(&p, end, &rtt_size) || rtt_size > (uint64_t)(end - p))
				return;
			rtt = p;
			p += rtt_size;
		}
		else if(!takion_pb_skip(&p, end, (unsigned)(key & 7)))
			return;
	}
	if(type != 0 || !rtt)
		return;

	uint64_t ping = 0, entry_index = 0, timestamp = 0; // timestamp stays zigzag-encoded: it is echoed, not read
	bool has_entry_index = false, has_timestamp = false;
	p = rtt;
	end = rtt + rtt_size;
	while(p < end)
	{
		uint64_t key;
		if(!takion_pb_read_varint(&p, end, &key))
			return;
		uint64_t *field = NULL;
		switch(key)
		{
			case (1 << 3) | 0: field = &ping; break;
			case (2 << 3) | 0: field = &entry_index; has_entry_index = true; break;
			case (3 << 3) | 0: field = &timestamp; has_timestamp = true; break;
			default:
				if(!takion_pb_skip(&p, end, (unsigned)(key & 7)))
					return;
				continue;
		}
		if(!takion_pb_read_varint(&p, end, field))
			return;
	}
	if(!ping)
		return;

	uint8_t rtt_out[2 + 1 + 10 + 1 + 10];
	size_t rtt_out_size = 0;
	rtt_out[rtt_out_size++] = (1 << 3) | 0; // ping = false
	rtt_out[rtt_out_size++] = 0;
	if(has_entry_index)
	{
		rtt_out[rtt_out_size++] = (2 << 3) | 0;
		rtt_out_size += takion_pb_write_varint(rtt_out + rtt_out_size, entry_index);
	}
	if(has_timestamp)
	{
		rtt_out[rtt_out_size++] = (3 << 3) | 0;
		rtt_out_size += takion_pb_write_varint(rtt_out + rtt_out_size, timestamp);
	}

	uint8_t pong[2 + 2 + sizeof(rtt_out)];
	size_t pong_size = 0;
	pong[pong_size++] = (1 << 3) | 0; // type = RTT
	pong[pong_size++] = 0;
	pong[pong_size++] = (2 << 3) | 2;
	pong[pong_size++] = (uint8_t)rtt_out_size;
	memcpy(pong + pong_size, rtt_out, rtt_out_size);
	pong_size += rtt_out_size;

	// Encrypted like the ping was, which needs our own crypto (installed together with the remote one).
	bool encrypt = encrypted && takion->gkcrypt_local;

	// 0x0E || header[12] || pong, then the PSN wrapper in front; chiaki_takion_send adds the v20+ extension and MAC.
	uint8_t packet[TAKION_PSN_WRAPPER_SIZE + 1 + TAKION_EXT_MESSAGE_HEADER_SIZE + sizeof(pong)];
	size_t packet_size = 1 + TAKION_EXT_MESSAGE_HEADER_SIZE + pong_size;
	uint64_t key_pos;
	ChiakiErrorCode err = chiaki_takion_crypt_advance_key_pos(takion,
		packet_size + (takion->ext_header ? CHIAKI_TAKION_EXT_HEADER_SIZE : 0) + CHIAKI_GKCRYPT_BLOCK_SIZE, &key_pos);
	if(err != CHIAKI_ERR_SUCCESS)
		return;

	packet[0] = TAKION_PACKET_TYPE_EXT_MESSAGE;
	uint8_t *out_header = packet + 1;
	memset(out_header, 0, TAKION_EXT_MESSAGE_HEADER_SIZE); // GMAC stays zero until chiaki_takion_send
	*((chiaki_unaligned_uint32_t *)(out_header + 4)) = htonl((uint32_t)key_pos);
	out_header[8] = 1;
	out_header[9] = 0;
	*((chiaki_unaligned_uint16_t *)(out_header + 10)) = htons(encrypt ? TAKION_EXT_MESSAGE_FLAG_ENCRYPTED : 0);
	uint8_t *out_body = out_header + TAKION_EXT_MESSAGE_HEADER_SIZE;
	memcpy(out_body, pong, pong_size);
	if(encrypt)
	{
		if(chiaki_mutex_lock(&takion->gkcrypt_local_mutex) != CHIAKI_ERR_SUCCESS)
			return;
		err = chiaki_gkcrypt_encrypt(takion->gkcrypt_local, key_pos + CHIAKI_GKCRYPT_BLOCK_SIZE, out_body, pong_size);
		chiaki_mutex_unlock(&takion->gkcrypt_local_mutex);
		if(err != CHIAKI_ERR_SUCCESS)
			return;
	}

	if(takion->psn_wrapper_type > 0)
		packet_size = takion_add_cloud_wrapper(packet, packet_size, takion->psn_wrapper_type);
	chiaki_takion_send(takion, packet, packet_size, key_pos);
}

static void takion_handle_packet_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size)
{
	TakionMessage msg;
	ChiakiErrorCode err = takion_parse_message(takion, buf+1, buf_size-1, &msg);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		free(buf);
		return;
	}

	CHIAKI_LOGV(takion->log, "Takion received message: chunk_type=%#x, chunk_flags=%#x, tag=%#x, payload_size=%#x", 
		msg.chunk_type, msg.chunk_flags, msg.tag, msg.payload_size);
	// CHIAKI_LOGD(takion->log, "Takion received message with tag %#x, key pos %#llx, chunk_type=%#x, chunk_flags=%#x, payload size %#x", 
	// 	msg.tag, (unsigned long long)msg.key_pos, msg.chunk_type, msg.chunk_flags, msg.payload_size);

	switch(msg.chunk_type)
	{
		case TAKION_CHUNK_TYPE_DATA:
			takion_handle_packet_message_data(takion, buf, buf_size, msg.chunk_flags, msg.payload, msg.payload_size);
			break;
		case TAKION_CHUNK_TYPE_DATA_ACK:
			takion_handle_packet_message_data_ack(takion, msg.chunk_flags, msg.payload, msg.payload_size);
			free(buf);
			break;
		default:
			CHIAKI_LOGW(takion->log, "Takion received message with unknown chunk type = %#x", msg.chunk_type);
			free(buf);
			break;
	}
}

static void takion_flush_data_queue(ChiakiTakion *takion)
{
	uint64_t seq_num = 0;
	bool ack = false;
	while(true)
	{
		TakionDataPacketEntry *entry;
		bool pulled = chiaki_reorder_queue_pull(&takion->data_queue, &seq_num, (void **)&entry);
		if(!pulled)
			break;
		ack = true;

		if(entry->payload_size < 9)
		{
			free(entry->packet_buf);
			free(entry);
			continue;
		}

		uint16_t zero_a = *((chiaki_unaligned_uint16_t *)(entry->payload + 6));
		uint8_t data_type = entry->payload[8]; // & 0xf

		if(zero_a != 0)
			CHIAKI_LOGW(takion->log, "Takion received data with unexpected nonzero %#x at buf+6", zero_a);

		if(data_type != CHIAKI_TAKION_MESSAGE_DATA_TYPE_PROTOBUF
				&& data_type != CHIAKI_TAKION_MESSAGE_DATA_TYPE_RUMBLE
				&& data_type != CHIAKI_TAKION_MESSAGE_DATA_TYPE_TRIGGER_EFFECTS
				&& data_type != CHIAKI_TAKION_MESSAGE_DATA_TYPE_PAD_INFO)
		{
			if(takion->is_ping_handshake && takion->cb)
			{
				// Continuation echo chunk from cloud BIG echo: the server uses an
				// 8-byte payload header (no data_type field), so byte 8 is actually
				// the first byte of the protobuf content, not a data type.
				ChiakiTakionEvent event = { 0 };
				event.type = CHIAKI_TAKION_EVENT_TYPE_DATA;
				event.data.data_type = (ChiakiTakionMessageDataType)data_type;
				event.data.buf = entry->payload + 8;
				event.data.buf_size = (size_t)(entry->payload_size - 8);
				takion->cb(&event, takion->cb_user);
			}
			else
			{
				CHIAKI_LOGW(takion->log, "Takion received data with unexpected data type %#x", data_type);
				chiaki_log_hexdump(takion->log, CHIAKI_LOG_WARNING, entry->packet_buf, entry->packet_size);
			}
		}
		else if(takion->cb)
		{
			ChiakiTakionEvent event = { 0 };
			event.type = CHIAKI_TAKION_EVENT_TYPE_DATA;
			event.data.data_type = (ChiakiTakionMessageDataType)data_type;
			event.data.buf = entry->payload + 9;
			event.data.buf_size = (size_t)(entry->payload_size - 9);
			takion->cb(&event, takion->cb_user);
		}

		free(entry->packet_buf);
		free(entry);
	}

	if(ack)
		chiaki_takion_send_message_data_ack(takion, (uint32_t)seq_num);
}

static void takion_handle_packet_message_data(ChiakiTakion *takion, uint8_t *packet_buf, size_t packet_buf_size, uint8_t type_b, uint8_t *payload, size_t payload_size)
{
	if(type_b != 1 && !takion->is_ping_handshake)
		CHIAKI_LOGW(takion->log, "Takion received data with type_b = %#x (was expecting %#x)", type_b, 1);

	if(payload_size < 9)
	{
		CHIAKI_LOGE(takion->log, "Takion received data with a size less than the header size");
		return;
	}

	TakionDataPacketEntry *entry = malloc(sizeof(TakionDataPacketEntry));
	if(!entry)
		return;

	entry->type_b = type_b;
	entry->packet_buf = packet_buf;
	entry->packet_size = packet_buf_size;
	entry->payload = payload;
	entry->payload_size = payload_size;
	entry->channel = ntohs(*((chiaki_unaligned_uint16_t *)(payload + 4)));
	ChiakiSeqNum32 seq_num = ntohl(*((chiaki_unaligned_uint32_t *)(payload + 0)));

	// Debug logging before reorder queue push
	// CHIAKI_LOGD(takion->log, "Pushing to reorder queue: seq_num=0x%x, channel=%u", 
	// 	(unsigned int)seq_num, (unsigned int)entry->channel);

	chiaki_reorder_queue_push(&takion->data_queue, seq_num, entry);
	takion_flush_data_queue(takion);
}

static void takion_handle_packet_message_data_ack(ChiakiTakion *takion, uint8_t flags, uint8_t *buf, size_t buf_size)
{
	if(buf_size != 0xc)
	{
		CHIAKI_LOGE(takion->log, "Takion received data ack with size %zx != %#x", buf_size, 0xc);
		return;
	}

	uint32_t cumulative_seq_num = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 0)));
	uint32_t a_rwnd = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 4)));
	uint16_t gap_ack_blocks_count = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 8)));
	uint16_t dup_tsns_count = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 0xa)));

	if(buf_size != gap_ack_blocks_count * 4 + 0xc)
	{
		CHIAKI_LOGW(takion->log, "Takion received data ack with invalid gap_ack_blocks_count");
		return;
	}

	if(dup_tsns_count != 0)
		CHIAKI_LOGW(takion->log, "Takion received data ack with nonzero dup_tsns_count %#x", dup_tsns_count);

	CHIAKI_LOGV(takion->log, "Takion received DATA_ACK: cumulative_seq_num=%#x, a_rwnd=%#x, gap_ack_blocks=%#x",
			cumulative_seq_num, a_rwnd, gap_ack_blocks_count);
	CHIAKI_LOGV(takion->log, "Takion received data ack with cumulative_seq_num = %#x, a_rwnd = %#x, gap_ack_blocks_count = %#x, dup_tsns_count = %#x",
			cumulative_seq_num, a_rwnd, gap_ack_blocks_count, dup_tsns_count);

	ChiakiSeqNum32 acked_seq_nums[TAKION_SEND_BUFFER_SIZE];
	size_t acked_seq_nums_count = 0;
	chiaki_takion_send_buffer_ack(&takion->send_buffer, cumulative_seq_num, acked_seq_nums, &acked_seq_nums_count);

	for(size_t i=0; i<acked_seq_nums_count; i++)
	{
		ChiakiTakionEvent event = { 0 };
		event.type = CHIAKI_TAKION_EVENT_TYPE_DATA_ACK;
		event.data_ack.seq_num = acked_seq_nums[i];
		takion->cb(&event, takion->cb_user);
	}
}

/**
 * Write a Takion message header of size MESSAGE_HEADER_SIZE to buf.
 *
 * This includes chunk_type, chunk_flags and payload_size
 *
 * @param raw_payload_size size of the actual data of the payload excluding type_a, type_b and payload_size
 */
static void takion_write_message_header(uint8_t *buf, uint32_t tag, uint64_t key_pos, uint8_t chunk_type, uint8_t chunk_flags, size_t payload_data_size)
{
	*((chiaki_unaligned_uint32_t *)(buf + 0)) = htonl(tag);
	memset(buf + 4, 0, CHIAKI_GKCRYPT_GMAC_SIZE);
	*((chiaki_unaligned_uint32_t *)(buf + 8)) = htonl(key_pos);
	*(buf + 0xc) = chunk_type;
	*(buf + 0xd) = chunk_flags;
	*((chiaki_unaligned_uint16_t *)(buf + 0xe)) = htons((uint16_t)(payload_data_size + 4));
}

static ChiakiErrorCode takion_parse_message(ChiakiTakion *takion, uint8_t *buf, size_t buf_size, TakionMessage *msg)
{
	if(buf_size < TAKION_MESSAGE_HEADER_SIZE)
	{
		CHIAKI_LOGE(takion->log, "Takion message received that is too short");
		return CHIAKI_ERR_INVALID_DATA;
	}

	msg->tag = ntohl(*((chiaki_unaligned_uint32_t *)buf));
	uint32_t key_pos_low = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 0x8)));
	msg->key_pos = chiaki_key_state_request_pos(&takion->key_state, key_pos_low, true);
	msg->chunk_type = buf[0xc];
	msg->chunk_flags = buf[0xd];
	msg->payload_size = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 0xe)));

	if(msg->tag != takion->tag_local)
	{
		CHIAKI_LOGE(takion->log, "Takion received message tag mismatch");
		return CHIAKI_ERR_INVALID_DATA;
	}

	if(buf_size != msg->payload_size + 0xc)
	{
		CHIAKI_LOGE(takion->log, "Takion received message payload size mismatch");
		return CHIAKI_ERR_INVALID_DATA;
	}

	msg->payload_size -= 0x4;

	if(msg->payload_size > 0)
		msg->payload = buf + 0x10;
	else
		msg->payload = NULL;

	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode takion_send_message_init(ChiakiTakion *takion, TakionMessagePayloadInit *payload)
{
	uint8_t message[1 + (TAKION_MESSAGE_HEADER_SIZE + TAKION_PSN_WRAPPER_SIZE) + 0x10];
	message[0] = TAKION_PACKET_TYPE_CONTROL;
	takion_write_message_header(message + 1, takion->tag_remote, 0, TAKION_CHUNK_TYPE_INIT, 0, 0x10);

	uint8_t *pl = message + 1 + TAKION_MESSAGE_HEADER_SIZE;
	*((chiaki_unaligned_uint32_t *)(pl + 0)) = htonl(payload->tag);
	*((chiaki_unaligned_uint32_t *)(pl + 4)) = htonl(payload->a_rwnd);
	*((chiaki_unaligned_uint16_t *)(pl + 8)) = htons(payload->outbound_streams);
	*((chiaki_unaligned_uint16_t *)(pl + 0xa)) = htons(payload->inbound_streams);
	*((chiaki_unaligned_uint32_t *)(pl + 0xc)) = htonl(payload->initial_seq_num);

	size_t actual_message_size = 1 + TAKION_MESSAGE_HEADER_SIZE + 0x10;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
	{
		actual_message_size = takion_add_cloud_wrapper(message, actual_message_size, takion->psn_wrapper_type);
		CHIAKI_LOGI(takion->log, "[OUTGOING INIT] Sending INIT message: tag=0x%x, size=%zu (with PSN wrapper)", payload->tag, actual_message_size);
	}
	else
	{
		CHIAKI_LOGI(takion->log, "[OUTGOING INIT] Sending INIT message: tag=0x%x, size=%zu", payload->tag, actual_message_size);
	}
	return chiaki_takion_send_raw(takion, message, actual_message_size);
}

static ChiakiErrorCode takion_send_message_cookie(ChiakiTakion *takion, uint8_t *cookie)
{
	uint8_t message[1 + (TAKION_MESSAGE_HEADER_SIZE + TAKION_PSN_WRAPPER_SIZE) + TAKION_COOKIE_SIZE];
	message[0] = TAKION_PACKET_TYPE_CONTROL;
	takion_write_message_header(message + 1, takion->tag_remote, 0, TAKION_CHUNK_TYPE_COOKIE, 0, TAKION_COOKIE_SIZE);
	memcpy(message + 1 + TAKION_MESSAGE_HEADER_SIZE, cookie, TAKION_COOKIE_SIZE);
	
	size_t actual_message_size = 1 + TAKION_MESSAGE_HEADER_SIZE + TAKION_COOKIE_SIZE;
	// Only add PSN wrapper if psn_wrapper_type is non-zero (0 means no wrapper)
	if(takion->psn_wrapper_type > 0)
	{
		actual_message_size = takion_add_cloud_wrapper(message, actual_message_size, takion->psn_wrapper_type);
		CHIAKI_LOGI(takion->log, "[OUTGOING COOKIE] Sending COOKIE message: size=%zu (with PSN wrapper)", actual_message_size);
	}
	else
	{
		CHIAKI_LOGI(takion->log, "[OUTGOING COOKIE] Sending COOKIE message: size=%zu", actual_message_size);
	}
	return chiaki_takion_send_raw(takion, message, actual_message_size);
}

static ChiakiErrorCode takion_recv_message_init_ack(ChiakiTakion *takion, TakionMessagePayloadInitAck *payload)
{
	uint8_t message[1 + TAKION_MESSAGE_HEADER_SIZE + 0x10 + TAKION_COOKIE_SIZE];
	size_t received_size = sizeof(message);
	ChiakiErrorCode err = takion_recv(takion, message, &received_size, TAKION_EXPECT_TIMEOUT_MS);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	if(received_size < sizeof(message))
	{
		CHIAKI_LOGE(takion->log, "Takion received packet of size %zu while expecting init ack packet of exactly %zu", received_size, sizeof(message));
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	if(message[0] != TAKION_PACKET_TYPE_CONTROL)
	{
		CHIAKI_LOGE(takion->log, "Takion received packet of type %#x while expecting init ack message with type %#x", message[0], TAKION_PACKET_TYPE_CONTROL);
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	TakionMessage msg;
	err = takion_parse_message(takion, message + 1, received_size - 1, &msg);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Failed to parse message while expecting init ack");
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	if(msg.chunk_type != TAKION_CHUNK_TYPE_INIT_ACK || msg.chunk_flags != 0x0)
	{
		CHIAKI_LOGE(takion->log, "Takion received unexpected message with type (%#x, %#x) while expecting init ack", msg.chunk_type, msg.chunk_flags);
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	assert(msg.payload_size == 0x10 + TAKION_COOKIE_SIZE);

	uint8_t *pl = msg.payload;
	payload->tag = ntohl(*((chiaki_unaligned_uint32_t *)(pl + 0)));
	payload->a_rwnd = ntohl(*((chiaki_unaligned_uint32_t *)(pl + 4)));
	payload->outbound_streams = ntohs(*((chiaki_unaligned_uint16_t *)(pl + 8)));
	payload->inbound_streams = ntohs(*((chiaki_unaligned_uint16_t *)(pl + 0xa)));
	payload->initial_seq_num = ntohl(*((chiaki_unaligned_uint32_t *)(pl + 0xc)));
	memcpy(payload->cookie, pl + 0x10, TAKION_COOKIE_SIZE);

	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode takion_recv_message_cookie_ack(ChiakiTakion *takion)
{
	uint8_t message[1 + TAKION_MESSAGE_HEADER_SIZE];
	size_t received_size = sizeof(message);
	ChiakiErrorCode err = takion_recv(takion, message, &received_size, TAKION_EXPECT_TIMEOUT_MS);
	if(err != CHIAKI_ERR_SUCCESS)
		return err;

	if(message[0xd] == TAKION_CHUNK_TYPE_INIT_ACK)
	{
		CHIAKI_LOGI(takion->log, "Received second init ack, looking for cookie ack in next message");
		err = takion_recv(takion, message, &received_size, TAKION_EXPECT_TIMEOUT_MS);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
	}

	if(received_size < sizeof(message))
	{
		CHIAKI_LOGE(takion->log, "Takion received packet of size %zu while expecting cookie ack packet of exactly %zu", received_size, sizeof(message));
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	if(message[0] != TAKION_PACKET_TYPE_CONTROL)
	{
		CHIAKI_LOGE(takion->log, "Takion received packet of type %#x while expecting cookie ack message with type %#x", message[0], TAKION_PACKET_TYPE_CONTROL);
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	TakionMessage msg;
	err = takion_parse_message(takion, message + 1, received_size - 1, &msg);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(takion->log, "Failed to parse message while expecting cookie ack");
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	if(msg.chunk_type != TAKION_CHUNK_TYPE_COOKIE_ACK || msg.chunk_flags != 0x0)
	{
		CHIAKI_LOGE(takion->log, "Takion received unexpected message with type (%#x, %#x) while expecting cookie ack", msg.chunk_type, msg.chunk_flags);
		return CHIAKI_ERR_INVALID_RESPONSE;
	}

	assert(msg.payload_size == 0);

	return CHIAKI_ERR_SUCCESS;
}

static void takion_handle_packet_av(ChiakiTakion *takion, uint8_t base_type, uint8_t *buf, size_t buf_size)
{
	assert(base_type == TAKION_PACKET_TYPE_VIDEO || base_type == TAKION_PACKET_TYPE_AUDIO);

	if((takion->disable_audio_video & CHIAKI_VIDEO_DISABLED) && (base_type == TAKION_PACKET_TYPE_VIDEO))
		return;

	ChiakiTakionAVPacket packet;
	ChiakiErrorCode err = takion->av_packet_parse(&packet, &takion->key_state, buf, buf_size);

	/*
	 * AV CHANNEL-TAG HISTOGRAM (audio only).
	 *
	 * Ground truth for decoding a capture. chiaki only ever asks whether this
	 * byte == 0x02 (is_haptics) and lets everything else fall through to the
	 * Opus game-audio decoder, so the value distribution has never been looked
	 * at. Our own session is the calibration case: we KNOW the server advertised
	 * exactly five channels here (types 0 and 2-5), so whatever set of values
	 * appears is the mapping from this byte to channel type.
	 *
	 * Applying that mapping to the PS5 capture is what finally attributes its
	 * ~780 kbps of extra audio to specific lanes -- the offsets in our v23 map
	 * were wrong (27 gives 5 values; 22 is a FEC index that differs between two
	 * identically-configured sessions).
	 *
	 * Offset: buf + 1 + 0x11 + 1, i.e. 0x13, plus 3 when uses_nalu_info_structs
	 * -- mirroring av_packet_parse() exactly.
	 */
	if(base_type == TAKION_PACKET_TYPE_AUDIO && buf_size > 0x17)
	{
		static uint32_t av_tag_count[256];
		static uint64_t av_tag_bytes[256];
		static uint32_t av_tag_total;

		bool nalu = ((buf[0] >> 4) & 1) != 0;
		size_t tag_off = 0x13 + (nalu ? 3 : 0)
			+ (takion->ext_header ? CHIAKI_TAKION_EXT_HEADER_SIZE : 0);
		if(tag_off < buf_size)
		{
			uint8_t tag = buf[tag_off];
			av_tag_count[tag]++;
			av_tag_bytes[tag] += buf_size;
			if(1 && (++av_tag_total % 1500) == 0)   /* ENABLED: ground truth on which lanes actually arrive */
			{
				for(int i = 0; i < 256; i++)
				{
					if(!av_tag_count[i])
						continue;
					CHIAKI_LOGI(takion->log,
						"AVTAG 0x%02x  pkts=%u  bytes=%llu  (total audio pkts=%u)",
						i, (unsigned)av_tag_count[i],
						(unsigned long long)av_tag_bytes[i], (unsigned)av_tag_total);
				}
			}
		}
	}

	if(err != CHIAKI_ERR_SUCCESS)
	{
		uint8_t b0 = buf_size > 0 ? buf[0] : 0;
		uint8_t b1 = buf_size > 1 ? buf[1] : 0;
		uint8_t b2 = buf_size > 2 ? buf[2] : 0;
		uint8_t b3 = buf_size > 3 ? buf[3] : 0;

		CHIAKI_LOGW(
			takion->log,
			"AV_PARSE_FAIL_DETAIL type=%s err=%d size=%zu head=%02x %02x %02x %02x",
			base_type == TAKION_PACKET_TYPE_VIDEO ? "video" : "audio",
			(int)err,
			buf_size,
			b0, b1, b2, b3
		);

		if(err == CHIAKI_ERR_BUF_TOO_SMALL)
			CHIAKI_LOGE(takion->log, "Takion received AV packet that was too small");

		return;
	}

	if((takion->disable_audio_video & CHIAKI_AUDIO_DISABLED) && (base_type == TAKION_PACKET_TYPE_AUDIO) && !packet.is_haptics)
		return;

	if(packet.is_video)
	{
		static bool av_diag_have_video_frame = false;
		static ChiakiSeqNum16 av_diag_frame = 0;
		static unsigned int av_diag_total = 0;
		static unsigned int av_diag_fec = 0;
		static unsigned int av_diag_source_expected = 0;
		static unsigned int av_diag_source_seen = 0;
		static unsigned int av_diag_fec_seen = 0;
		static uint64_t av_diag_seen_mask_low64 = 0;

		bool new_frame = !av_diag_have_video_frame || packet.frame_index != av_diag_frame;

		if(new_frame)
		{
			if(av_diag_have_video_frame)
			{
				if(av_diag_source_seen < av_diag_source_expected)
				{
					CHIAKI_LOGW(
						takion->log,
						"AV_FRAME_INCOMPLETE_DETAIL frame=%u source_seen=%u/%u fec_seen=%u/%u total=%u mask_low64=%#llx",
						(unsigned int)av_diag_frame,
						av_diag_source_seen,
						av_diag_source_expected,
						av_diag_fec_seen,
						av_diag_fec,
						av_diag_total,
						(unsigned long long)av_diag_seen_mask_low64
					);
				}
			}

			av_diag_have_video_frame = true;
			av_diag_frame = packet.frame_index;
			av_diag_total = packet.units_in_frame_total;
			av_diag_fec = packet.units_in_frame_fec;
			av_diag_source_expected = packet.units_in_frame_total >= packet.units_in_frame_fec
				? packet.units_in_frame_total - packet.units_in_frame_fec
				: 0;
			av_diag_source_seen = 0;
			av_diag_fec_seen = 0;
			av_diag_seen_mask_low64 = 0;

			if(packet.unit_index != 0)
			{
				CHIAKI_LOGW(
					takion->log,
					"AV_FRAME_START_GAP_DETAIL frame=%u first_unit=%u total=%u source=%u fec=%u packet_index=%u data=%zu",
					(unsigned int)packet.frame_index,
					(unsigned int)packet.unit_index,
					(unsigned int)packet.units_in_frame_total,
					av_diag_source_expected,
					(unsigned int)packet.units_in_frame_fec,
					(unsigned int)packet.packet_index,
					packet.data_size
				);
			}
		}

		if(packet.unit_index >= packet.units_in_frame_total)
		{
			CHIAKI_LOGW(
				takion->log,
				"AV_UNIT_RANGE_DETAIL frame=%u unit=%u total=%u fec=%u packet_index=%u data=%zu",
				(unsigned int)packet.frame_index,
				(unsigned int)packet.unit_index,
				(unsigned int)packet.units_in_frame_total,
				(unsigned int)packet.units_in_frame_fec,
				(unsigned int)packet.packet_index,
				packet.data_size
			);
		}
		else
		{
			if(packet.unit_index < 64)
			{
				uint64_t bit = 1ULL << packet.unit_index;
				if(av_diag_seen_mask_low64 & bit)
				{
					CHIAKI_LOGW(
						takion->log,
						"AV_DUP_UNIT_DETAIL frame=%u unit=%u total=%u fec=%u packet_index=%u data=%zu",
						(unsigned int)packet.frame_index,
						(unsigned int)packet.unit_index,
						(unsigned int)packet.units_in_frame_total,
						(unsigned int)packet.units_in_frame_fec,
						(unsigned int)packet.packet_index,
						packet.data_size
					);
				}
				else
				{
					av_diag_seen_mask_low64 |= bit;
				}
			}

			if(packet.unit_index < av_diag_source_expected)
				av_diag_source_seen++;
			else
				av_diag_fec_seen++;
		}
	}

	if(takion->cb)
	{
		ChiakiTakionEvent event = { 0 };
		event.type = CHIAKI_TAKION_EVENT_TYPE_AV;
		event.av = &packet;
		takion->cb(&event, takion->cb_user);
	}
}

static ChiakiErrorCode av_packet_parse_ex(bool v12, size_t ext_off, ChiakiTakionAVPacket *packet, ChiakiKeyState *key_state, uint8_t *buf, size_t buf_size)
{
	memset(packet, 0, sizeof(ChiakiTakionAVPacket));

	if(buf_size < 1)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	uint8_t base_type = buf[0] & TAKION_PACKET_BASE_TYPE_MASK;

	if(base_type != TAKION_PACKET_TYPE_VIDEO && base_type != TAKION_PACKET_TYPE_AUDIO)
		return CHIAKI_ERR_INVALID_DATA;

	packet->is_video = base_type == TAKION_PACKET_TYPE_VIDEO;
	packet->is_haptics = false;
	packet->channel = 0;

	packet->uses_nalu_info_structs = ((buf[0] >> 4) & 1) != 0;

	/*
	 * Takion feature 17: 8 bytes (BE32 timestamp, BE32 sequence) are inserted
	 * at offset 1, so the AV header proper starts 8 bytes later. Every offset
	 * below is relative to av, so this single shift covers all of them.
	 */
	if(buf_size < 1 + ext_off)
		return CHIAKI_ERR_BUF_TOO_SMALL;
	uint8_t *av = buf+1+ext_off;
	size_t av_size = buf_size-1-ext_off;
	size_t av_header_size = v12
		? (packet->is_video ? CHIAKI_TAKION_V12_AV_HEADER_SIZE_VIDEO : CHIAKI_TAKION_V12_AV_HEADER_SIZE_AUDIO)
		: (packet->is_video ? CHIAKI_TAKION_V9_AV_HEADER_SIZE_VIDEO : CHIAKI_TAKION_V9_AV_HEADER_SIZE_AUDIO);
	if(av_size < av_header_size + 1)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	packet->packet_index = ntohs(*((chiaki_unaligned_uint16_t *)(av + 0)));
	packet->frame_index = ntohs(*((chiaki_unaligned_uint16_t *)(av + 2)));

	uint32_t dword_2 = ntohl(*((chiaki_unaligned_uint32_t *)(av + 4)));
	if(packet->is_video)
	{
		packet->unit_index = (uint16_t)((dword_2 >> 0x15) & 0x7ff);
		packet->units_in_frame_total = (uint16_t)(((dword_2 >> 0xa) & 0x7ff) + 1);
		packet->units_in_frame_fec = (uint16_t)(dword_2 & 0x3ff);
	}
	else
	{
		packet->unit_index = (uint16_t)((dword_2 >> 0x18) & 0xff);
		packet->units_in_frame_total = (uint16_t)(((dword_2 >> 0x10) & 0xff) + 1);
		packet->units_in_frame_fec = (uint16_t)(dword_2 & 0xffff);
	}

	packet->codec = av[8];
	uint32_t key_pos_low = ntohl(*((chiaki_unaligned_uint32_t *)(av + 0xd)));
	packet->key_pos = chiaki_key_state_request_pos(key_state, key_pos_low, true);

	uint8_t unknown_1 = av[0x11]; (void)unknown_1;

	av += 0x11;
	av_size -= 0x11;

	if(packet->is_video)
	{
		packet->word_at_0x18 = ntohs(*((chiaki_unaligned_uint16_t *)(av + 0)));
		packet->adaptive_stream_index = av[2] >> 5;
		av += 3;
		av_size -= 3;
	}
	else
	{
		av += 1;
		av_size -= 1;
		// unknown
	}

	// TODO: parsing for uses_nalu_info_structs (before: packet.byte_at_0x1a)

	if(packet->is_video)
	{
		packet->byte_at_0x2c = av[0];
		//av += 2;
		//av_size -= 2;
	}

	if(packet->uses_nalu_info_structs)
	{
		av += 3;
		av_size -= 3;
	}

	if(v12 && !packet->is_video)
	{
		packet->channel = *av;          /* keep the byte, not just the bool */
		packet->is_haptics = *av == 0x02;
		av += 1;
		av_size -= 1;
	}

	packet->data = av;
	packet->data_size = av_size;

	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_v9_av_packet_parse(ChiakiTakionAVPacket *packet, ChiakiKeyState *key_state, uint8_t *buf, size_t buf_size)
{
	return av_packet_parse_ex(false, 0, packet, key_state, buf, buf_size);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_v12_av_packet_parse(ChiakiTakionAVPacket *packet, ChiakiKeyState *key_state, uint8_t *buf, size_t buf_size)
{
	return av_packet_parse_ex(true, 0, packet, key_state, buf, buf_size);
}

/**
 * v20/v21/v23: identical to v12 except for the 8-byte extended header
 * inserted at offset 1 (Takion feature 17).
 */
CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_v23_av_packet_parse(ChiakiTakionAVPacket *packet, ChiakiKeyState *key_state, uint8_t *buf, size_t buf_size)
{
	return av_packet_parse_ex(true, CHIAKI_TAKION_EXT_HEADER_SIZE, packet, key_state, buf, buf_size);
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_v7_av_packet_format_header(uint8_t *buf, size_t buf_size, size_t *header_size_out, ChiakiTakionAVPacket *packet)
{
	size_t header_size = CHIAKI_TAKION_V7_AV_HEADER_SIZE_BASE;
	if(packet->is_video)
		header_size += CHIAKI_TAKION_V7_AV_HEADER_SIZE_VIDEO_ADD;
	if(packet->uses_nalu_info_structs)
		header_size += CHIAKI_TAKION_V7_AV_HEADER_SIZE_NALU_INFO_STRUCTS_ADD;
	*header_size_out = header_size;

	if(header_size > buf_size)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	buf[0] = packet->is_video ? TAKION_PACKET_TYPE_VIDEO : TAKION_PACKET_TYPE_AUDIO;
	if(packet->uses_nalu_info_structs)
		buf[0] |= 0x10;

	*(chiaki_unaligned_uint16_t *)(buf + 1) = htons(packet->packet_index);
	*(chiaki_unaligned_uint16_t *)(buf + 3) = htons(packet->frame_index);

	*(chiaki_unaligned_uint32_t *)(buf + 5) = htonl(
			(packet->units_in_frame_fec & 0x3ff)
			| (((packet->units_in_frame_total - 1) & 0x7ff) << 0xa)
			| ((packet->unit_index & 0xffff) << 0x15));

	buf[9] = packet->codec & 0xff;

	*(chiaki_unaligned_uint32_t *)(buf + 0xa) = 0; // unknown

	*(chiaki_unaligned_uint32_t *)(buf + 0xe) = (uint32_t)packet->key_pos;

	uint8_t *cur = buf + 0x12;
	if(packet->is_video)
	{
		*(chiaki_unaligned_uint16_t *)cur = htons(packet->word_at_0x18);
		cur[2] = packet->adaptive_stream_index << 5;
		cur += 3;
	}

	if(packet->uses_nalu_info_structs)
	{
		*(chiaki_unaligned_uint16_t *)cur = 0; // unknown
		cur[2] = 0; // unknown
	}

	return CHIAKI_ERR_SUCCESS;
}

CHIAKI_EXPORT ChiakiErrorCode chiaki_takion_v7_av_packet_parse(ChiakiTakionAVPacket *packet, ChiakiKeyState *key_state, uint8_t *buf, size_t buf_size)
{
	memset(packet, 0, sizeof(ChiakiTakionAVPacket));

	if(buf_size < 1)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	uint8_t base_type = buf[0] & TAKION_PACKET_BASE_TYPE_MASK;

	if(base_type != TAKION_PACKET_TYPE_VIDEO && base_type != TAKION_PACKET_TYPE_AUDIO)
		return CHIAKI_ERR_INVALID_DATA;

	packet->is_video = base_type == TAKION_PACKET_TYPE_VIDEO;
	packet->uses_nalu_info_structs = ((buf[0] >> 4) & 1) != 0;

	size_t header_size = CHIAKI_TAKION_V7_AV_HEADER_SIZE_BASE;
	if(packet->is_video)
		header_size += CHIAKI_TAKION_V7_AV_HEADER_SIZE_VIDEO_ADD;
	if(packet->uses_nalu_info_structs)
		header_size += CHIAKI_TAKION_V7_AV_HEADER_SIZE_NALU_INFO_STRUCTS_ADD;

	if(buf_size < header_size)
		return CHIAKI_ERR_BUF_TOO_SMALL;

	packet->packet_index = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 1)));
	packet->frame_index = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 3)));

	uint32_t dword_2 = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 5)));
	packet->unit_index = (uint16_t)((dword_2 >> 0x15) & 0x7ff);
	packet->units_in_frame_total = (uint16_t)(((dword_2 >> 0xa) & 0x7ff) + 1);
	packet->units_in_frame_fec = (uint16_t)(dword_2 & 0x3ff);

	packet->codec = buf[9];
	// unknown *(chiaki_unaligned_uint32_t *)(buf + 0xa)
	packet->key_pos = ntohl(*((chiaki_unaligned_uint32_t *)(buf + 0xe)));

	buf += 0x12;
	buf_size -= 0x12;

	if(packet->is_video)
	{
		packet->word_at_0x18 = ntohs(*((chiaki_unaligned_uint16_t *)(buf + 0)));
		packet->adaptive_stream_index = buf[2] >> 5;
		buf += 3;
		buf_size -= 3;
	}

	if(packet->uses_nalu_info_structs)
	{
		buf += 3;
		buf_size -= 3;
		// unknown
	}

	packet->data = buf;
	packet->data_size = buf_size;

	return CHIAKI_ERR_SUCCESS;
}

static ChiakiErrorCode takion_read_extra_sock_messages(ChiakiTakion *takion)
{
	// Stop trying after 1s
	uint64_t expired = 1000 + chiaki_time_now_monotonic_ms();
    while (true)
    {
		uint64_t now = chiaki_time_now_monotonic_ms();
		if(now > expired)
			return CHIAKI_ERR_TIMEOUT;
		uint8_t buf[1500];
		ChiakiErrorCode err = chiaki_stop_pipe_select_single(&takion->stop_pipe, takion->sock, false, 200);
		if(err != CHIAKI_ERR_SUCCESS)
			return err;
        CHIAKI_SSIZET_TYPE len = recv(takion->sock, (CHIAKI_SOCKET_BUF_TYPE) buf, sizeof(buf), 0);
        if (len < 0)
            return CHIAKI_ERR_NETWORK;
	}
}
