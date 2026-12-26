// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <jni.h>

#include <android/log.h>

#include <chiaki/common.h>
#include <chiaki/log.h>
#include <chiaki/session.h>
#include <chiaki/takion.h>
#include <chiaki/discoveryservice.h>
#include <chiaki/regist.h>
#include <chiaki/senkusha.h>
#include <chiaki/remote/holepunch.h>
#include <chiaki/base64.h>
#include <chiaki/opusencoder.h>
#include <chiaki/launchspec.h>

#include <string.h>
#include <pthread.h>
#include <stdlib.h>
#include <time.h>
#include <dirent.h>
#include <sys/stat.h>
#include <linux/in.h>
#include <linux/in6.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <sys/socket.h>

#include "video-decoder.h"
#include "audio-decoder.h"
#include "opus-decoder.h"
#include "audio-output.h"
#include "log.h"
#include "chiaki-jni.h"

#include <time.h>

static char *strdup_jni(const char *str)
{
	if(!str)
		return NULL;
	char *r = strdup(str);
	if(!r)
		return NULL;
	for(char *c=r; *c; c++)
	{
		if(*c & (1 << 7))
			*c = '?';
	}
	return r;
}

jobject jnistr_from_ascii(JNIEnv *env, const char *str)
{
	if(!str)
		return NULL;
	char *s = strdup_jni(str);
	if(!s)
		return NULL;
	jobject r = E->NewStringUTF(env, s);
	free(s);
	return r;
}

static jbyteArray jnibytearray_create(JNIEnv *env, const uint8_t *buf, size_t buf_size)
{
	jbyteArray r = E->NewByteArray(env, buf_size);
	E->SetByteArrayRegion(env, r, 0, buf_size, (const jbyte *)buf);
	return r;
}

static jobject get_kotlin_global_object(JNIEnv *env, const char *id)
{
	size_t idlen = strlen(id);
	char *sig = malloc(idlen + 3);
	if(!sig)
		return NULL;
	sig[0] = 'L';
	memcpy(sig + 1, id, idlen);
	sig[1 + idlen] = ';';
	sig[1 + idlen + 1] = '\0';
	jclass cls = E->FindClass(env, id);
	jfieldID field_id = E->GetStaticFieldID(env, cls, "INSTANCE", sig);
	jobject r = E->GetStaticObjectField(env, cls, field_id);
	free(sig);
	return r;
}

static ChiakiLog global_log;
JavaVM *global_vm;

// Path to the CA bundle created at startup for curl+mbedTLS
static char g_ca_bundle_path[512] = {0};

// PSN's push servers (wss://*-pushcl.np.communication.playstation.net) send only their own certificate, not the intermediate
// that signed it. Android's store holds roots only and mbedTLS fetches nothing, so the websocket failed with "SSL peer
// certificate" and registering or connecting over PSN ended in "Failed to create PSN session". libchiaki-core recovers
// it at run time (aia_chain.cpp); here it is the same certificate, valid to Feb 2029. Verification stays on.
// COMODO RSA Domain Validation Secure Server CA, sha256 02:AB:57:E4:E6:7A:0C:B4:8D:D2:FF:34:83:0E:8A:C4:0F:44:76:FB:08:CA:6B:E3:F5:CD:84:6F:64:68:40:F0
static const char psn_push_intermediate_pem[] =
	"-----BEGIN CERTIFICATE-----\n"
	"MIIGCDCCA/CgAwIBAgIQKy5u6tl1NmwUim7bo3yMBzANBgkqhkiG9w0BAQwFADCB\n"
	"hTELMAkGA1UEBhMCR0IxGzAZBgNVBAgTEkdyZWF0ZXIgTWFuY2hlc3RlcjEQMA4G\n"
	"A1UEBxMHU2FsZm9yZDEaMBgGA1UEChMRQ09NT0RPIENBIExpbWl0ZWQxKzApBgNV\n"
	"BAMTIkNPTU9ETyBSU0EgQ2VydGlmaWNhdGlvbiBBdXRob3JpdHkwHhcNMTQwMjEy\n"
	"MDAwMDAwWhcNMjkwMjExMjM1OTU5WjCBkDELMAkGA1UEBhMCR0IxGzAZBgNVBAgT\n"
	"EkdyZWF0ZXIgTWFuY2hlc3RlcjEQMA4GA1UEBxMHU2FsZm9yZDEaMBgGA1UEChMR\n"
	"Q09NT0RPIENBIExpbWl0ZWQxNjA0BgNVBAMTLUNPTU9ETyBSU0EgRG9tYWluIFZh\n"
	"bGlkYXRpb24gU2VjdXJlIFNlcnZlciBDQTCCASIwDQYJKoZIhvcNAQEBBQADggEP\n"
	"ADCCAQoCggEBAI7CAhnhoFmk6zg1jSz9AdDTScBkxwtiBUUWOqigwAwCfx3M28Sh\n"
	"bXcDow+G+eMGnD4LgYqbSRutA776S9uMIO3Vzl5ljj4Nr0zCsLdFXlIvNN5IJGS0\n"
	"Qa4Al/e+Z96e0HqnU4A7fK31llVvl0cKfIWLIpeNs4TgllfQcBhglo/uLQeTnaG6\n"
	"ytHNe+nEKpooIZFNb5JPJaXyejXdJtxGpdCsWTWM/06RQ1A/WZMebFEh7lgUq/51\n"
	"UHg+TLAchhP6a5i84DuUHoVS3AOTJBhuyydRReZw3iVDpA3hSqXttn7IzW3uLh0n\n"
	"c13cRTCAquOyQQuvvUSH2rnlG51/ruWFgqUCAwEAAaOCAWUwggFhMB8GA1UdIwQY\n"
	"MBaAFLuvfgI9+qbxPISOre44mOzZMjLUMB0GA1UdDgQWBBSQr2o6lFoL2JDqElZz\n"
	"30O0Oija5zAOBgNVHQ8BAf8EBAMCAYYwEgYDVR0TAQH/BAgwBgEB/wIBADAdBgNV\n"
	"HSUEFjAUBggrBgEFBQcDAQYIKwYBBQUHAwIwGwYDVR0gBBQwEjAGBgRVHSAAMAgG\n"
	"BmeBDAECATBMBgNVHR8ERTBDMEGgP6A9hjtodHRwOi8vY3JsLmNvbW9kb2NhLmNv\n"
	"bS9DT01PRE9SU0FDZXJ0aWZpY2F0aW9uQXV0aG9yaXR5LmNybDBxBggrBgEFBQcB\n"
	"AQRlMGMwOwYIKwYBBQUHMAKGL2h0dHA6Ly9jcnQuY29tb2RvY2EuY29tL0NPTU9E\n"
	"T1JTQUFkZFRydXN0Q0EuY3J0MCQGCCsGAQUFBzABhhhodHRwOi8vb2NzcC5jb21v\n"
	"ZG9jYS5jb20wDQYJKoZIhvcNAQEMBQADggIBAE4rdk+SHGI2ibp3wScF9BzWRJ2p\n"
	"mj6q1WZmAT7qSeaiNbz69t2Vjpk1mA42GHWx3d1Qcnyu3HeIzg/3kCDKo2cuH1Z/\n"
	"e+FE6kKVxF0NAVBGFfKBiVlsit2M8RKhjTpCipj4SzR7JzsItG8kO3KdY3RYPBps\n"
	"P0/HEZrIqPW1N+8QRcZs2eBelSaz662jue5/DJpmNXMyYE7l3YphLG5SEXdoltMY\n"
	"dVEVABt0iN3hxzgEQyjpFv3ZBdRdRydg1vs4O2xyopT4Qhrf7W8GjEXCBgCq5Ojc\n"
	"2bXhc3js9iPc0d1sjhqPpepUfJa3w/5Vjo1JXvxku88+vZbrac2/4EjxYoIQ5QxG\n"
	"V/Iz2tDIY+3GH5QFlkoakdH368+PUq4NCNk+qKBR6cGHdNXJ93SrLlP7u3r7l+L4\n"
	"HyaPs9Kg4DdbKDsx5Q5XLVq4rXmsXiBmGqW5prU5wfWYQ//u+aen/e7KJD2AFsQX\n"
	"j4rBYKEMrltDR5FL1ZoXX/nUh8HCjLfn4g8wGTeGrODcQgPmlKidrv0PJFGUzpII\n"
	"0fxQ8ANAe4hZ7Q7drNJ3gjTcBpUC2JD5Leo31Rpg0Gcg19hCC0Wvgmje3WYkN5Ap\n"
	"lBlGGSW4gNfL1IYoakRwJiNiqZ+Gb7+6kHDSVneFeO/qJakXzlByjAA6quPbYzSf\n"
	"+AZxAeKCINT+b72x\n"
	"-----END CERTIFICATE-----\n";

static void android_create_ca_bundle(const char *cache_dir)
{
	// mbedTLS (used by curl on Android) requires a single PEM bundle file via CURLOPT_CAINFO.
	// It does NOT support CURLOPT_CAPATH (directory) or env vars.
	// Concatenate system CA certs into a single PEM bundle in the app's cache dir.
	const char *ca_dir = "/system/etc/security/cacerts";
	snprintf(g_ca_bundle_path, sizeof(g_ca_bundle_path), "%s/ca-bundle-v2.pem", cache_dir);

	// the bundle cached by older versions, without the PSN push intermediate
	char old_bundle_path[512];
	snprintf(old_bundle_path, sizeof(old_bundle_path), "%s/ca-bundle.pem", cache_dir);
	remove(old_bundle_path);

	// Check if bundle already exists and is non-empty (skip recreation)
	struct stat st;
	if(stat(g_ca_bundle_path, &st) == 0 && st.st_size > 10000)
		return;

	FILE *bundle = fopen(g_ca_bundle_path, "w");
	if(!bundle)
		return;

	DIR *dir = opendir(ca_dir);
	if(!dir)
	{
		fclose(bundle);
		return;
	}

	struct dirent *entry;
	char filepath[512];
	while((entry = readdir(dir)) != NULL)
	{
		if(entry->d_name[0] == '.')
			continue;
		snprintf(filepath, sizeof(filepath), "%s/%s", ca_dir, entry->d_name);
		FILE *cert = fopen(filepath, "r");
		if(!cert)
			continue;
		char buf[4096];
		size_t n;
		while((n = fread(buf, 1, sizeof(buf), cert)) > 0)
			fwrite(buf, 1, n, bundle);
		fwrite("\n", 1, 1, bundle);
		fclose(cert);
	}
	closedir(dir);
	fwrite(psn_push_intermediate_pem, 1, sizeof(psn_push_intermediate_pem) - 1, bundle);
	fclose(bundle);
}


JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
	global_vm = vm;

	android_chiaki_file_log_init(&global_log, CHIAKI_LOG_ALL & ~CHIAKI_LOG_VERBOSE, NULL);
	CHIAKI_LOGI(&global_log, "Loading Chiaki Library");
	ChiakiErrorCode err = chiaki_lib_init();
	CHIAKI_LOGI(&global_log, "Chiaki Library Init Result: %s\n", chiaki_error_string(err));
	return JNI_VERSION;
}

JNIEnv *attach_thread_jni()
{
	JNIEnv *env;
	int r = (*global_vm)->GetEnv(global_vm, (void **)&env, JNI_VERSION);
	if(r == JNI_OK)
		return env;

	if((*global_vm)->AttachCurrentThread(global_vm, &env, NULL) == 0)
		return env;

	CHIAKI_LOGE(&global_log, "Failed to get JNIEnv from JavaVM or attach");
	return NULL;
}

/* For the per-frame audio/haptics callbacks on the stream's receive thread. Attaching and detaching
 * a native thread costs a java.lang.Thread allocation and VM bookkeeping each time; doing it per
 * 10 ms frame (several lanes) stalled the very thread that receives video and audio packets and
 * produced short audio gaps. Attach once and detach when the thread exits. Callers must not leave
 * local references behind (use PushLocalFrame/PopLocalFrame): the thread never returns to Java. */
static pthread_key_t stream_jni_key;
static pthread_once_t stream_jni_key_once = PTHREAD_ONCE_INIT;
static void stream_jni_detach(void *unused)
{
	(void)unused;
	if(global_vm)
		(*global_vm)->DetachCurrentThread(global_vm);
}
static void stream_jni_key_create(void) { pthread_key_create(&stream_jni_key, stream_jni_detach); }

static JNIEnv *stream_thread_jni(void)
{
	JNIEnv *env = NULL;
	if((*global_vm)->GetEnv(global_vm, (void **)&env, JNI_VERSION) == JNI_OK)
		return env;
	if((*global_vm)->AttachCurrentThread(global_vm, &env, NULL) != 0)
		return NULL;
	pthread_once(&stream_jni_key_once, stream_jni_key_create);
	pthread_setspecific(stream_jni_key, (void *)1);   // non-NULL: run the detach destructor at thread exit
	return env;
}

JNIEXPORT void JNICALL JNI_FCN(initNativeSsl)(JNIEnv *env, jobject obj, jstring cache_dir_str)
{
	const char *cache_dir = E->GetStringUTFChars(env, cache_dir_str, NULL);
	if(cache_dir)
	{
		android_create_ca_bundle(cache_dir);
		// Set env var so the #define macro in holepunch.c can pick it up
		setenv("CHIAKI_CA_BUNDLE", g_ca_bundle_path, 1);
		CHIAKI_LOGI(&global_log, "CA bundle created at: %s", g_ca_bundle_path);
		E->ReleaseStringUTFChars(env, cache_dir_str, cache_dir);
	}
}

JNIEXPORT void JNICALL JNI_FCN(setTakionQos)(JNIEnv *env, jobject obj, jboolean enabled)
{
	chiaki_takion_set_qos(enabled != JNI_FALSE);
}

JNIEXPORT void JNICALL JNI_FCN(setStreamThreadPriority)(JNIEnv *env, jobject obj, jboolean enabled)
{
	chiaki_thread_set_stream_priority_enabled(enabled != JNI_FALSE);
}

JNIEXPORT jstring JNICALL JNI_FCN(errorCodeToString)(JNIEnv *env, jobject obj, jint value)
{
	return E->NewStringUTF(env, chiaki_error_string((ChiakiErrorCode)value));
}

JNIEXPORT jstring JNICALL JNI_FCN(quitReasonToString)(JNIEnv *env, jobject obj, jint value)
{
	return E->NewStringUTF(env, chiaki_quit_reason_string((ChiakiQuitReason)value));
}

JNIEXPORT jboolean JNICALL JNI_FCN(quitReasonIsError)(JNIEnv *env, jobject obj, jint value)
{
	return chiaki_quit_reason_is_error(value);
}

JNIEXPORT jobject JNICALL JNI_FCN(videoProfilePreset)(JNIEnv *env, jobject obj, jint resolution_preset, jint fps_preset, jobject codec)
{
	ChiakiConnectVideoProfile profile = { 0 };
	chiaki_connect_video_profile_preset(&profile, (ChiakiVideoResolutionPreset)resolution_preset, (ChiakiVideoFPSPreset)fps_preset);
	jclass profile_class = E->FindClass(env, BASE_PACKAGE"/ConnectVideoProfile");
	jmethodID profile_ctor = E->GetMethodID(env, profile_class, "<init>", "(IIIIL"BASE_PACKAGE"/Codec;)V");
	return E->NewObject(env, profile_class, profile_ctor, profile.width, profile.height, profile.max_fps, profile.bitrate, codec);
}

typedef struct android_chiaki_session_t
{
	ChiakiSession session;
	ChiakiLog *log;
	jobject java_session;
	jclass java_session_class;
	jmethodID java_session_event_connected_meth;
	jmethodID java_session_event_login_pin_request_meth;
	jmethodID java_session_event_multiplayer_passcode_request_meth;
	jmethodID java_session_event_multiplayer_join_result_meth;
	jmethodID java_session_event_quit_meth;
	jmethodID java_session_event_rumble_meth;
	jmethodID java_session_event_regist_meth;
	jmethodID java_session_event_holepunch_meth;
	// DualSense wireless feedback: the lib already produces all of these,
	// they were simply never bridged to Kotlin on Android.
	jmethodID java_session_event_led_color_meth;
	jmethodID java_session_event_player_index_meth;
	jmethodID java_session_event_haptic_intensity_meth;
	jmethodID java_session_event_trigger_intensity_meth;
	jmethodID java_session_event_motion_settings_meth;
	jmethodID java_session_event_trigger_effects_meth;
	jmethodID java_session_event_haptics_frame_meth;
	jmethodID java_session_event_pad_speaker_pcm_meth;
	jmethodID java_session_event_main_audio_pcm_meth;
	uint32_t haptics_frames_received;
	uint32_t haptics_frames_dropped_small;
	// Cached class refs for CHIAKI_EVENT_REGIST (FindClass doesn't work from native threads)
	jclass java_target_class;
	jmethodID java_target_from_value;
	jclass java_regist_host_class;
	jmethodID java_regist_host_ctor;
	jfieldID java_controller_state_buttons;
	jfieldID java_controller_state_l2_state;
	jfieldID java_controller_state_r2_state;
	jfieldID java_controller_state_left_x;
	jfieldID java_controller_state_left_y;
	jfieldID java_controller_state_right_x;
	jfieldID java_controller_state_right_y;
	jfieldID java_controller_state_touches;
	jfieldID java_controller_state_gyro_x;
	jfieldID java_controller_state_gyro_y;
	jfieldID java_controller_state_gyro_z;
	jfieldID java_controller_state_accel_x;
	jfieldID java_controller_state_accel_y;
	jfieldID java_controller_state_accel_z;
	jfieldID java_controller_state_orient_x;
	jfieldID java_controller_state_orient_y;
	jfieldID java_controller_state_orient_z;
	jfieldID java_controller_state_orient_w;
	jfieldID java_controller_touch_x;
	jfieldID java_controller_touch_y;
	jfieldID java_controller_touch_id;
	uint64_t metrics_window_start_ms;
	uint64_t metrics_video_bytes_window;
	uint64_t metrics_video_frames_window;
	uint64_t metrics_video_lost_frames_window;

	uint64_t metrics_video_frames_total;
	uint64_t metrics_video_lost_frames_total;

	uint64_t metrics_fps_last_total;
	uint64_t metrics_fps_last_time_ms;

	uint64_t metrics_decoded_fps_last_total;
	uint64_t metrics_decoded_fps_last_time_ms;
	double metrics_live_decoded_fps;

	double metrics_live_bitrate_mbps;
	double metrics_live_fps;
	double metrics_ping_ms;
	double metrics_packet_loss;
	uint64_t metrics_drops;

	AndroidChiakiVideoDecoder video_decoder;
	AndroidChiakiAudioDecoder audio_decoder;
	AndroidChiakiOpusDecoder opus_decoder;
	bool use_opus_decoder; // true for PSCloud, false for PSNow/Remote Play
	/*
	 * Pad-speaker lane (audio_channel_type 6, mono 48 kHz Opus). Decoded by
	 * its own ChiakiOpusDecoder so it can never share state with -- or be fed
	 * into -- the stereo main decoder. Decoded PCM is passed to the Kotlin
	 * feedback layer for the physical DualSense speaker transport.
	 */
	/* HD-haptics lanes: one sink user per pad slot, so each frame knows whose controller it is for. */
	struct android_haptics_lane_t {
		struct android_chiaki_session_t *session;
		uint8_t pad;
	} haptics_lane[CHIAKI_CONTROLLERS_MAX];
	struct android_pad_speaker_lane_t {
		struct android_chiaki_session_t *session;
		uint8_t pad;  /* controller slot: Takion audio type 6 + pad */
		ChiakiOpusDecoder decoder;
		bool decoder_init;
		uint64_t frames;
		uint64_t samples;
		uint64_t log_ms;
		int peak_max;   /* loudest sample since the last log line */
		uint32_t channels;
		uint32_t rate;
	} pad_speaker[CHIAKI_CONTROLLERS_MAX];  /* one per player: each pad's speaker channel decodes on its own */
	void *audio_output;
	/* Headphone-jack mirror: while a DualSense has headphones plugged in, the stream's main mix goes to the
	 * controllers (sessionSetControllerAudioMirror) and the tablet plays silence instead. */
	volatile bool controller_audio_mirror;
	uint32_t main_audio_channels;
	uint32_t main_audio_rate;
	ChiakiOpusEncoder opus_encoder; // mic input: encodes captured PCM to Opus and sends it to the console
} AndroidChiakiSession;

/* set by setAudioOptions before a session starts */
static volatile bool g_audio_native_opus = true;
static volatile int g_audio_surround_channels = 0;

static uint64_t android_chiaki_now_ms()
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ((uint64_t)ts.tv_sec * 1000ULL) + ((uint64_t)ts.tv_nsec / 1000000ULL);
}

static bool android_chiaki_video_sample_with_metrics(
		uint8_t *buf,
		size_t buf_size,
		int32_t frames_lost,
		bool frame_recovered,
		void *user)
{
	AndroidChiakiSession *session = user;
	if(!session)
		return false;

	session->metrics_video_frames_total++;

	if(frames_lost > 0)
		session->metrics_drops += (uint64_t)frames_lost;

	return android_chiaki_video_decoder_video_sample(
			buf,
			buf_size,
			frames_lost,
			frame_recovered,
			&session->video_decoder
	);
}

// ---------------------------------------------------------------------------
// Pad-speaker lane: dedicated mono decoder and DualSense PCM delivery.
// ---------------------------------------------------------------------------

static void android_chiaki_pad_speaker_settings(uint32_t channels, uint32_t rate, void *user)
{
	struct android_pad_speaker_lane_t *lane = user;
	lane->channels = channels;
	lane->rate = rate;
	CHIAKI_LOGI(lane->session->log, "PADSPK pad %u decoder ready: %u ch @ %u Hz", (unsigned)lane->pad, (unsigned)channels, (unsigned)rate);
}

static void android_chiaki_pad_speaker_frame(int16_t *buf, size_t samples_count, void *user)
{
	struct android_pad_speaker_lane_t *lane = user;
	AndroidChiakiSession *session = lane->session;
	lane->frames++;
	lane->samples += samples_count;
	uint64_t now = android_chiaki_now_ms();
	if(lane->log_ms == 0)
		lane->log_ms = now;
	/* loudest sample over the whole second, not just the last frame: tells real pad sounds from silence */
	for(size_t i = 0; i < samples_count; i++)
	{
		int v = buf[i] < 0 ? -buf[i] : buf[i];
		if(v > lane->peak_max) lane->peak_max = v;
	}
	if(now - lane->log_ms >= 1000)
	{
		CHIAKI_LOGI(session->log, "PADSPK pad %u decoded: frames=%llu samples=%llu peak_1s=%d", (unsigned)lane->pad,
			(unsigned long long)lane->frames,
			(unsigned long long)lane->samples, lane->peak_max);
		lane->peak_max = 0;
		lane->log_ms = now;
	}

	/* Deliver decoded PCM to that player's DualSense. */
	JNIEnv *env = stream_thread_jni();
	if(env && E->PushLocalFrame(env, 4) == 0)
	{
		jbyteArray data = jnibytearray_create(env, (const uint8_t *)buf,
				samples_count * sizeof(int16_t));
		E->CallVoidMethod(env, session->java_session,
				session->java_session_event_pad_speaker_pcm_meth,
				data,
				(jint)(lane->channels ? lane->channels : 1),
				(jint)(lane->rate ? lane->rate : 48000),
				(jint)lane->pad);
		if(E->ExceptionCheck(env))
			E->ExceptionClear(env);
		E->PopLocalFrame(env, NULL);
	}
}

// ---------------------------------------------------------------------------
// Main stream audio: the tablet's output, or (headphone-jack mirror) the DualSense jack.
// ---------------------------------------------------------------------------

static void android_chiaki_main_audio_settings(uint32_t channels, uint32_t rate, void *user)
{
	AndroidChiakiSession *session = user;
	session->main_audio_channels = channels;
	session->main_audio_rate = rate;
	android_chiaki_audio_output_settings(channels, rate, session->audio_output);
}

static void android_chiaki_main_audio_frame(int16_t *buf, size_t samples_count, void *user)
{
	AndroidChiakiSession *session = user;
	if(!session->controller_audio_mirror)
	{
		android_chiaki_audio_output_frame(buf, samples_count, session->audio_output);
		return;
	}

	/* The main mix goes to the controllers' headphone jack (stereo: a 5.1 / 7.1 stream is downmixed first; the
	 * tablet-side output below only plays silence, so buf is free to reuse)... */
	size_t jack_samples = samples_count;
	uint32_t jack_channels = session->main_audio_channels ? session->main_audio_channels : 2;
	if(jack_channels > 2)
	{
		size_t frames = samples_count / jack_channels;
		chiaki_audio_downmix_to_stereo(buf, jack_channels, frames);
		jack_samples = frames * 2;
		jack_channels = 2;
	}
	JNIEnv *env = stream_thread_jni();
	if(env && E->PushLocalFrame(env, 4) == 0)
	{
		jbyteArray data = jnibytearray_create(env, (const uint8_t *)buf, jack_samples * sizeof(int16_t));
		E->CallVoidMethod(env, session->java_session,
				session->java_session_event_main_audio_pcm_meth,
				data,
				(jint)jack_channels,
				(jint)(session->main_audio_rate ? session->main_audio_rate : 48000));
		if(E->ExceptionCheck(env))
			E->ExceptionClear(env);
		E->PopLocalFrame(env, NULL);
	}

	/* ...and the tablet plays silence, keeping its output clock running for when the jack is unplugged. */
	static const int16_t silence[2048] = { 0 };
	size_t remaining = samples_count;
	while(remaining > 0)
	{
		size_t chunk = remaining < 2048 ? remaining : 2048;
		android_chiaki_audio_output_frame((int16_t *)silence, chunk, session->audio_output);
		remaining -= chunk;
	}
}

// ---------------------------------------------------------------------------
// DualSense wireless: raw haptics lane.
//
// The PS5 streams DualSense haptics as a second Opus audio lane. chiaki's
// audioreceiver already demuxes it on packet->is_haptics and hands the frames
// to session->haptics_sink -- that path is live in this tree and is consumed by
// the Qt and Switch frontends. It was simply never bridged to Kotlin, so on
// Android the frames were decoded and dropped on the floor.
//
// We attach a sink and forward each frame up to StreamSession, which feeds the
// DualSense BT HID output-report builder.
// ---------------------------------------------------------------------------

/** CLOCK_BOOTTIME in ns, to match Android's SystemClock.elapsedRealtimeNanos(). */
static int64_t android_chiaki_elapsed_realtime_nanos(void)
{
	struct timespec ts;
	if(clock_gettime(CLOCK_BOOTTIME, &ts) != 0)
		return 0;
	return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static void android_chiaki_emit_haptics_frame(JNIEnv *env, AndroidChiakiSession *session,
		const uint8_t *buf, size_t buf_size, int64_t native_elapsed_realtime_ns, uint8_t pad)
{
	jbyteArray data = jnibytearray_create(env, buf, buf_size);
	E->CallVoidMethod(env, session->java_session,
					  session->java_session_event_haptics_frame_meth,
					  data,
					  (jlong)native_elapsed_realtime_ns,
					  (jint)pad);
	E->DeleteLocalRef(env, data);
}

static void android_chiaki_haptics_header(ChiakiAudioHeader *header, void *user)
{
	struct android_haptics_lane_t *lane = user;
	if(!lane || !lane->session || !header)
		return;
	CHIAKI_LOGI(lane->session->log, "JNI haptics lane (pad %u) header: channels=%u rate=%u", (unsigned int)lane->pad,
		(unsigned int)header->channels, (unsigned int)header->rate);
}

static void android_chiaki_haptics_frame(uint8_t *buf, size_t buf_size, void *user)
{
	struct android_haptics_lane_t *lane = user;
	AndroidChiakiSession *session = lane->session;
	int64_t native_elapsed_realtime_ns = android_chiaki_elapsed_realtime_nanos();
	if(!buf || !buf_size)
		return;

	session->haptics_frames_received++;
	// Frames under 4 bytes carry no usable waveform and confuse the report
	// builder downstream; drop them but keep a counter so it is visible in logs.
	if(buf_size < 4)
	{
		session->haptics_frames_dropped_small++;
		if(session->haptics_frames_dropped_small <= 8 || session->haptics_frames_dropped_small % 64 == 0)
		{
			CHIAKI_LOGW(session->log, "JNI dropping tiny haptics frame #%u with size=%llu",
				(unsigned int)session->haptics_frames_dropped_small,
				(unsigned long long)buf_size);
		}
		return;
	}

	if(session->haptics_frames_received <= 8 || session->haptics_frames_received % 256 == 0)
	{
		CHIAKI_LOGI(session->log, "JNI live haptics frame #%u size=%llu",
			(unsigned int)session->haptics_frames_received,
			(unsigned long long)buf_size);
	}

	JNIEnv *env = stream_thread_jni();
	if(!env || E->PushLocalFrame(env, 4) != 0)
		return;
	android_chiaki_emit_haptics_frame(env, session, buf, buf_size, native_elapsed_realtime_ns, lane->pad);
	if(E->ExceptionCheck(env))
		E->ExceptionClear(env);
	E->PopLocalFrame(env, NULL);
}

static void android_chiaki_event_cb(ChiakiEvent *event, void *user)
{
	AndroidChiakiSession *session = user;

	JNIEnv *env = attach_thread_jni();
	if(!env)
		return;

	switch(event->type)
	{
		case CHIAKI_EVENT_CONNECTED:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_connected_meth);
			break;
		case CHIAKI_EVENT_LOGIN_PIN_REQUEST:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_login_pin_request_meth,
							  (jboolean)event->login_pin_request.pin_incorrect);
			break;
		case CHIAKI_EVENT_MULTIPLAYER_PASSCODE_REQUEST:
			E->CallVoidMethod(env, session->java_session,
						  session->java_session_event_multiplayer_passcode_request_meth,
						  (jint)event->multiplayer_passcode_request.controller_id);
			break;
		case CHIAKI_EVENT_MULTIPLAYER_JOIN_RESULT:
			E->CallVoidMethod(env, session->java_session,
						  session->java_session_event_multiplayer_join_result_meth,
						  (jint)event->multiplayer_join_result.controller_id,
						  (jint)event->multiplayer_join_result.status);
			break;
		case CHIAKI_EVENT_QUIT:
		{
			char *reason_str = strdup_jni(event->quit.reason_str);
			jstring reason_str_java = reason_str ? E->NewStringUTF(env, reason_str) : NULL;
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_quit_meth,
							  (jint)event->quit.reason,
							  reason_str_java);
			if(reason_str_java)
				E->DeleteLocalRef(env, reason_str_java);
			free(reason_str);
			break;
		}
		case CHIAKI_EVENT_RUMBLE:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_rumble_meth,
							  (jint)event->pad,
							  (jint)event->rumble.left,
							  (jint)event->rumble.right);
			break;
		case CHIAKI_EVENT_TRIGGER_EFFECTS:
		{
			jbyteArray left_data = jnibytearray_create(env, event->trigger_effects.left, sizeof(event->trigger_effects.left));
			jbyteArray right_data = jnibytearray_create(env, event->trigger_effects.right, sizeof(event->trigger_effects.right));
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_trigger_effects_meth,
							  (jint)event->pad,
							  (jint)event->trigger_effects.type_left,
							  left_data,
							  (jint)event->trigger_effects.type_right,
							  right_data);
			E->DeleteLocalRef(env, left_data);
			E->DeleteLocalRef(env, right_data);
			break;
		}
		// chiaki-ng calls this LED_COLOR and carries it as a raw 3-byte array,
		// where chiaki mainline used a lightbar struct. Same payload.
		case CHIAKI_EVENT_LED_COLOR:
			/* (not logged: a game pulsing its lightbar sends ~16 a second, which filled the log in minutes) */
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_led_color_meth,
							  (jint)event->pad,
							  (jint)event->led_state[0],
							  (jint)event->led_state[1],
							  (jint)event->led_state[2]);
			break;
		case CHIAKI_EVENT_PLAYER_INDEX:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_player_index_meth,
							  (jint)event->pad,
							  (jint)event->player_index);
			break;
		case CHIAKI_EVENT_HAPTIC_INTENSITY:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_haptic_intensity_meth,
							  (jint)event->intensity);
			break;
		case CHIAKI_EVENT_TRIGGER_INTENSITY:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_trigger_intensity_meth,
							  (jint)event->intensity);
			break;
		case CHIAKI_EVENT_MOTION_SETTINGS:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_motion_settings_meth,
							  (jboolean)(event->motion_settings.tilt_correction != 0),
							  (jboolean)(event->motion_settings.angular_velocity_deadband != 0));
			break;
		case CHIAKI_EVENT_REGIST:
		{
			// Auto-registration succeeded - pass registered host data to Kotlin
			// Uses cached class refs (FindClass doesn't work from native-attached threads)
			ChiakiRegisteredHost *host = &event->host;
			jobject target_obj = E->CallStaticObjectMethod(env, session->java_target_class,
				session->java_target_from_value, (jint)host->target);

			jobject regist_host_obj = E->NewObject(env, session->java_regist_host_class,
				session->java_regist_host_ctor,
				target_obj,
				jnistr_from_ascii(env, host->ap_ssid),
				jnistr_from_ascii(env, host->ap_bssid),
				jnistr_from_ascii(env, host->ap_key),
				jnistr_from_ascii(env, host->ap_name),
				jnibytearray_create(env, host->server_mac, sizeof(host->server_mac)),
				jnistr_from_ascii(env, host->server_nickname),
				jnibytearray_create(env, (const uint8_t *)host->rp_regist_key, sizeof(host->rp_regist_key)),
				(jint)host->rp_key_type,
				jnibytearray_create(env, host->rp_key, sizeof(host->rp_key)));

			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_regist_meth,
							  regist_host_obj);
			break;
		}
		case CHIAKI_EVENT_HOLEPUNCH:
			E->CallVoidMethod(env, session->java_session,
							  session->java_session_event_holepunch_meth);
			break;
		default:
			break;
	}

	(*global_vm)->DetachCurrentThread(global_vm);
}

JNIEXPORT void JNICALL JNI_FCN(sessionCreate)(JNIEnv *env, jobject obj, jobject result, jobject connect_info_obj, jstring log_file_str, jboolean log_verbose, jobject java_session)
{
	AndroidChiakiSession *session = NULL;
	ChiakiLog *log = malloc(sizeof(ChiakiLog));
	const char *log_file = log_file_str ? E->GetStringUTFChars(env, log_file_str, NULL) : NULL;
	android_chiaki_file_log_init(log, log_verbose ? CHIAKI_LOG_ALL : (CHIAKI_LOG_ALL & ~CHIAKI_LOG_VERBOSE), log_file);
	if(log_file)
		E->ReleaseStringUTFChars(env, log_file_str, log_file);

	ChiakiErrorCode err = CHIAKI_ERR_SUCCESS;
	char *host_str = NULL;

	jclass result_class = E->GetObjectClass(env, result);

	jclass connect_info_class = E->GetObjectClass(env, connect_info_obj);
	jboolean ps5 = E->GetBooleanField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "ps5", "Z"));
	jstring host_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "host", "Ljava/lang/String;"));
	jbyteArray regist_key_array = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "registKey", "[B"));
	jbyteArray morning_array = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "morning", "[B"));
	jobject connect_video_profile_obj = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "videoProfile", "L"BASE_PACKAGE"/ConnectVideoProfile;"));
	jclass connect_video_profile_class = E->GetObjectClass(env, connect_video_profile_obj);

	ChiakiConnectInfo connect_info = { 0 };
	connect_info.ps5 = ps5;

	const char *str_borrow = E->GetStringUTFChars(env, host_string, NULL);
	connect_info.host = host_str = strdup(str_borrow);
	E->ReleaseStringUTFChars(env, host_string, str_borrow);
	if(!connect_info.host)
	{
		err = CHIAKI_ERR_MEMORY;
		goto beach;
	}

	// PSN Remote Play fields
	jstring duid_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "duid", "Ljava/lang/String;"));
	jlong holepunch_session_ptr = E->GetLongField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "holepunchSessionPtr", "J"));
	jstring psn_account_id_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "psnAccountId", "Ljava/lang/String;"));

	bool is_psn_connection = false;
	if(duid_string)
	{
		const char *duid_str = E->GetStringUTFChars(env, duid_string, NULL);
		if(duid_str && strlen(duid_str) > 0)
		{
			is_psn_connection = true;
			CHIAKI_LOGI(log, "JNI: PSN connection mode (duid=%s, holepunch_session=%p)", duid_str, (void *)holepunch_session_ptr);
		}
		E->ReleaseStringUTFChars(env, duid_string, duid_str);
	}

	/* Controller message 0x68 binds every additional Remote Play pad to a PSN
	 * account ID.  This is needed for direct LAN sessions too, not only for the
	 * PSN holepunch transport. */
	if(psn_account_id_string)
	{
		const char *account_id_b64 = E->GetStringUTFChars(env, psn_account_id_string, NULL);
		if(account_id_b64 && strlen(account_id_b64) > 0)
		{
			size_t account_id_len = sizeof(connect_info.psn_account_id);
			ChiakiErrorCode decode_err = chiaki_base64_decode(account_id_b64, strlen(account_id_b64),
				connect_info.psn_account_id, &account_id_len);
			if(decode_err != CHIAKI_ERR_SUCCESS || account_id_len != CHIAKI_PSN_ACCOUNT_ID_SIZE)
				CHIAKI_LOGE(log, "JNI: Failed to decode PSN account ID (err=%d, len=%zu)", decode_err, account_id_len);
			else
				CHIAKI_LOGI(log, "JNI: PSN account ID decoded successfully for controller binding (%zu bytes)", account_id_len);
		}
		E->ReleaseStringUTFChars(env, psn_account_id_string, account_id_b64);
	}

	/* Secondary signed-in PSN account for multiplayer slot >=1 (§118): a distinct
	 * console user so Player 2 input does not resolve to Player 1. */
	jstring psn_account_id_p2_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "psnAccountIdPlayer2", "Ljava/lang/String;"));
	if(psn_account_id_p2_string)
	{
		const char *p2_b64 = E->GetStringUTFChars(env, psn_account_id_p2_string, NULL);
		if(p2_b64 && strlen(p2_b64) > 0)
		{
			size_t p2_len = sizeof(connect_info.psn_account_id_p2);
			ChiakiErrorCode decode_err = chiaki_base64_decode(p2_b64, strlen(p2_b64),
				connect_info.psn_account_id_p2, &p2_len);
			if(decode_err != CHIAKI_ERR_SUCCESS || p2_len != CHIAKI_PSN_ACCOUNT_ID_SIZE)
				CHIAKI_LOGE(log, "JNI: Failed to decode P2 PSN account ID (err=%d, len=%zu)", decode_err, p2_len);
			else
				CHIAKI_LOGI(log, "JNI: P2 PSN account ID decoded for multiplayer slot binding (%zu bytes)", p2_len);
		}
		E->ReleaseStringUTFChars(env, psn_account_id_p2_string, p2_b64);
	}

	if(is_psn_connection)
	{
		// PSN connection: skip regist_key/morning validation, set holepunch session
		CHIAKI_LOGI(log, "JNI: PSN connection: skipping regist_key/morning validation (using holepunch)");
		connect_info.holepunch_session = (ChiakiHolepunchSession)holepunch_session_ptr;

	}
	else
	{
		// Local connection: validate regist_key and morning
		connect_info.holepunch_session = NULL;

		if(E->GetArrayLength(env, regist_key_array) != sizeof(connect_info.regist_key))
		{
			CHIAKI_LOGE(log, "Regist Key passed from Java has invalid length");
			err = CHIAKI_ERR_INVALID_DATA;
			goto beach;
		}
		jbyte *bytes = E->GetByteArrayElements(env, regist_key_array, NULL);
		memcpy(connect_info.regist_key, bytes, sizeof(connect_info.regist_key));
		E->ReleaseByteArrayElements(env, regist_key_array, bytes, JNI_ABORT);

		if(E->GetArrayLength(env, morning_array) != sizeof(connect_info.morning))
		{
			CHIAKI_LOGE(log, "Morning passed from Java has invalid length");
			err = CHIAKI_ERR_INVALID_DATA;
			goto beach;
		}
		bytes = E->GetByteArrayElements(env, morning_array, NULL);
		memcpy(connect_info.morning, bytes, sizeof(connect_info.morning));
		E->ReleaseByteArrayElements(env, morning_array, bytes, JNI_ABORT);
	}

	connect_info.video_profile.width = (unsigned int)E->GetIntField(env, connect_video_profile_obj, E->GetFieldID(env, connect_video_profile_class, "width", "I"));
	connect_info.video_profile.height = (unsigned int)E->GetIntField(env, connect_video_profile_obj, E->GetFieldID(env, connect_video_profile_class, "height", "I"));
	connect_info.video_profile.max_fps = (unsigned int)E->GetIntField(env, connect_video_profile_obj, E->GetFieldID(env, connect_video_profile_class, "maxFPS", "I"));
	connect_info.video_profile.bitrate = (unsigned int)E->GetIntField(env, connect_video_profile_obj, E->GetFieldID(env, connect_video_profile_class, "bitrate", "I"));

	CHIAKI_LOGI(log, "JNI requested video bitrate=%u kbps", connect_info.video_profile.bitrate);
	
	jobject codec_obj = E->GetObjectField(env, connect_video_profile_obj, E->GetFieldID(env, connect_video_profile_class, "codec", "L"BASE_PACKAGE"/Codec;"));
	jclass codec_class = E->GetObjectClass(env, codec_obj);
	jint target_value = E->GetIntField(env, codec_obj, E->GetFieldID(env, codec_class, "value", "I"));
	connect_info.video_profile.codec = (ChiakiCodec)target_value;

	connect_info.video_profile_auto_downgrade = true;

	// Applies to every session type — Android video-decoder presentation concern only, not
	// part of the core ChiakiConnectInfo/session protocol, so it's read straight into a local
	// rather than connect_info.
	bool adaptive_frame_pacing_enabled = E->GetBooleanField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "adaptiveFramePacingEnabled", "Z"));

	// DualSense feedback is a PS5-only feature. connect_info is zero-initialised
	// and this was never assigned on Android, so the console was never asked to
	// send the haptics lane or trigger-effect events at all.
	connect_info.enable_dualsense = ps5;

	// Auto-registration field (for PSN remote registration)
	jboolean auto_regist = E->GetBooleanField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "autoRegist", "Z"));
	connect_info.auto_regist = auto_regist;

	// Cloud streaming fields (optional, null for remote play)
	jstring service_type_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "serviceType", "Ljava/lang/String;"));
	if(service_type_string)
	{
		const char *service_type_str = E->GetStringUTFChars(env, service_type_string, NULL);
		CHIAKI_LOGI(log, "[ANDROID JNI] Service type string from Java: '%s'", service_type_str);
		if(strcmp(service_type_str, "pscloud") == 0)
		{
			connect_info.service_type = CHIAKI_SERVICE_TYPE_PSCLOUD;
			// Cloud sessions are always PS5-class regardless of the ps5 flag.
			connect_info.enable_dualsense = true;
			CHIAKI_LOGI(log, "[ANDROID JNI] Set service_type to PSCLOUD (%d)", CHIAKI_SERVICE_TYPE_PSCLOUD);
		}
		else if(strcmp(service_type_str, "psnow") == 0)
		{
			connect_info.service_type = CHIAKI_SERVICE_TYPE_PSNOW;
			CHIAKI_LOGI(log, "[ANDROID JNI] Set service_type to PSNOW (%d)", CHIAKI_SERVICE_TYPE_PSNOW);
		}
		else
		{
			connect_info.service_type = CHIAKI_SERVICE_TYPE_REMOTE_PLAY;
			CHIAKI_LOGI(log, "[ANDROID JNI] Service type '%s' not recognized, defaulting to REMOTE_PLAY (%d)", service_type_str, CHIAKI_SERVICE_TYPE_REMOTE_PLAY);
		}
		E->ReleaseStringUTFChars(env, service_type_string, service_type_str);
	}
	else
	{
		connect_info.service_type = CHIAKI_SERVICE_TYPE_REMOTE_PLAY;
		CHIAKI_LOGI(log, "[ANDROID JNI] No service type string from Java, defaulting to REMOTE_PLAY (%d)", CHIAKI_SERVICE_TYPE_REMOTE_PLAY);
	}

	jstring cloud_launch_spec_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudLaunchSpec", "Ljava/lang/String;"));
	if(cloud_launch_spec_string)
	{
		const char *str = E->GetStringUTFChars(env, cloud_launch_spec_string, NULL);
		connect_info.cloud_launch_spec = strdup(str);
		E->ReleaseStringUTFChars(env, cloud_launch_spec_string, str);
	}
	else
	{
		connect_info.cloud_launch_spec = NULL;
	}

	jstring cloud_handshake_key_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudHandshakeKey", "Ljava/lang/String;"));
	if(cloud_handshake_key_string)
	{
		const char *str = E->GetStringUTFChars(env, cloud_handshake_key_string, NULL);
		connect_info.cloud_handshake_key = strdup(str);
		E->ReleaseStringUTFChars(env, cloud_handshake_key_string, str);
	}
	else
	{
		connect_info.cloud_handshake_key = NULL;
	}

	jstring cloud_session_id_string = E->GetObjectField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudSessionId", "Ljava/lang/String;"));
	if(cloud_session_id_string)
	{
		const char *str = E->GetStringUTFChars(env, cloud_session_id_string, NULL);
		connect_info.cloud_session_id = strdup(str);
		E->ReleaseStringUTFChars(env, cloud_session_id_string, str);
	}
	else
	{
		connect_info.cloud_session_id = NULL;
	}

	connect_info.cloud_port = (uint16_t)E->GetIntField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudPort", "I"));
	connect_info.cloud_psn_wrapper_type = (uint8_t)E->GetIntField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudPsnWrapperType", "I"));
	connect_info.cloud_mtu_in = (uint32_t)E->GetIntField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudMtuIn", "I"));
	connect_info.cloud_mtu_out = (uint32_t)E->GetIntField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudMtuOut", "I"));
	connect_info.cloud_rtt_us = (uint64_t)E->GetLongField(env, connect_info_obj, E->GetFieldID(env, connect_info_class, "cloudRttUs", "J"));

	session = CHIAKI_NEW(AndroidChiakiSession);
	if(!session)
	{
		err = CHIAKI_ERR_MEMORY;
		goto beach;
	}
	memset(session, 0, sizeof(AndroidChiakiSession));
	session->log = log;

	session->metrics_ping_ms = connect_info.cloud_rtt_us > 0
		? ((double)connect_info.cloud_rtt_us) / 1000.0
		: 0.0;

	session->metrics_video_bytes_window = 0;
	session->metrics_video_frames_window = 0;
	session->metrics_video_lost_frames_window = 0;
	session->metrics_video_frames_total = 0;
	session->metrics_video_lost_frames_total = 0;

	session->metrics_fps_last_total = 0;
	session->metrics_fps_last_time_ms = 0;

	session->metrics_decoded_fps_last_total = 0;
	session->metrics_decoded_fps_last_time_ms = 0;
	session->metrics_live_decoded_fps = 0.0;

	session->metrics_live_bitrate_mbps = 0.0;
	session->metrics_live_fps = 0.0;
	session->metrics_packet_loss = 0.0;
	session->metrics_drops = 0;
	err = android_chiaki_video_decoder_init(&session->video_decoder, log, connect_info.video_profile.width, connect_info.video_profile.height,
			(int32_t)connect_info.video_profile.max_fps,
			connect_info.ps5 ? connect_info.video_profile.codec : CHIAKI_CODEC_H264,
			adaptive_frame_pacing_enabled);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		free(session);
		session = NULL;
		goto beach;
	}

	// Cloud always uses the native Opus (libopus) decoder. Remote Play does too unless the Debug switch picks the old
	// MediaCodec one: libopus decodes without phase inversion like Sony's clients, conceals lost frames, and takes
	// 5.1 / 7.1 (MediaCodec's Opus decoder is stereo only).
	session->use_opus_decoder = (connect_info.service_type == CHIAKI_SERVICE_TYPE_PSCLOUD) || g_audio_native_opus;
	
	if(session->use_opus_decoder)
	{
		CHIAKI_LOGI(log, "JNI: Using native Opus decoder (up to %d channels out)", g_audio_surround_channels ? g_audio_surround_channels : 2);
		err = android_chiaki_opus_decoder_init(&session->opus_decoder, log);
		session->opus_decoder.opus_decoder.max_output_channels = g_audio_surround_channels ? (uint32_t)g_audio_surround_channels : 2;
		if(err != CHIAKI_ERR_SUCCESS)
		{
			android_chiaki_video_decoder_fini(&session->video_decoder);
			free(session);
			session = NULL;
			goto beach;
		}
	}
	else
	{
		CHIAKI_LOGI(log, "JNI: Using MediaCodec for audio decoding");
		err = android_chiaki_audio_decoder_init(&session->audio_decoder, log);
		if(err != CHIAKI_ERR_SUCCESS)
		{
			android_chiaki_video_decoder_fini(&session->video_decoder);
			free(session);
			session = NULL;
			goto beach;
		}
	}

	session->audio_output = android_chiaki_audio_output_new(log);

	if(session->use_opus_decoder)
	{
		session->opus_decoder.cb_user = session;
		session->opus_decoder.settings_cb = android_chiaki_main_audio_settings;
		session->opus_decoder.frame_cb = android_chiaki_main_audio_frame;
	}
	else
	{
		android_chiaki_audio_decoder_set_cb(&session->audio_decoder, android_chiaki_main_audio_settings, android_chiaki_main_audio_frame, session);
	}

	err = chiaki_session_init(&session->session, &connect_info, log);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(log, "JNI ChiakiSession failed to init");
		android_chiaki_video_decoder_fini(&session->video_decoder);
		if(session->use_opus_decoder)
			android_chiaki_opus_decoder_fini(&session->opus_decoder);
		else
			android_chiaki_audio_decoder_fini(&session->audio_decoder);
		android_chiaki_audio_output_free(session->audio_output);
		free(session);
		session = NULL;
		goto beach;
	}

	// Mic input: the console only accepts the mic capability announced during the STREAMINFO
	// handshake (see stream_connection_enable_microphone) with this exact fixed format —
	// 2 channels, 16-bit, 48000 Hz, 480 samples (10ms) per frame — so the opus encoder used
	// to send mic audio must be initialized with a matching header or the console rejects it.
	chiaki_opus_encoder_init(&session->opus_encoder, log);
	ChiakiAudioHeader mic_audio_header;
	chiaki_audio_header_set(&mic_audio_header, 2, 16, 48000, 480);
	chiaki_opus_encoder_header(&mic_audio_header, &session->opus_encoder, &session->session);

	session->java_session = E->NewGlobalRef(env, java_session);
	session->java_session_class = E->NewGlobalRef(env, E->GetObjectClass(env, session->java_session));
	session->java_session_event_connected_meth = E->GetMethodID(env, session->java_session_class, "eventConnected", "()V");
	session->java_session_event_login_pin_request_meth = E->GetMethodID(env, session->java_session_class, "eventLoginPinRequest", "(Z)V");
	session->java_session_event_multiplayer_passcode_request_meth = E->GetMethodID(env, session->java_session_class, "eventMultiplayerPasscodeRequest", "(I)V");
	session->java_session_event_multiplayer_join_result_meth = E->GetMethodID(env, session->java_session_class, "eventMultiplayerJoinResult", "(II)V");
	session->java_session_event_quit_meth = E->GetMethodID(env, session->java_session_class, "eventQuit", "(ILjava/lang/String;)V");
	session->java_session_event_rumble_meth = E->GetMethodID(env, session->java_session_class, "eventRumble", "(III)V");
	session->java_session_event_regist_meth = E->GetMethodID(env, session->java_session_class, "eventRegist", "(L"BASE_PACKAGE"/RegistHost;)V");
	session->java_session_event_holepunch_meth = E->GetMethodID(env, session->java_session_class, "eventHolepunch", "()V");

	// DualSense wireless feedback bridge.
	session->java_session_event_led_color_meth = E->GetMethodID(env, session->java_session_class, "eventLedColor", "(IIII)V");
	session->java_session_event_player_index_meth = E->GetMethodID(env, session->java_session_class, "eventPlayerIndex", "(II)V");
	session->java_session_event_haptic_intensity_meth = E->GetMethodID(env, session->java_session_class, "eventHapticIntensity", "(I)V");
	session->java_session_event_trigger_intensity_meth = E->GetMethodID(env, session->java_session_class, "eventTriggerIntensity", "(I)V");
	session->java_session_event_motion_settings_meth = E->GetMethodID(env, session->java_session_class, "eventMotionSettings", "(ZZ)V");
	session->java_session_event_trigger_effects_meth = E->GetMethodID(env, session->java_session_class, "eventTriggerEffects", "(II[BI[B)V");
	session->java_session_event_haptics_frame_meth = E->GetMethodID(env, session->java_session_class, "eventHapticsFrame", "([BJI)V");
	session->java_session_event_pad_speaker_pcm_meth = E->GetMethodID(env, session->java_session_class, "eventPadSpeakerPcm", "([BIII)V");
	session->java_session_event_main_audio_pcm_meth = E->GetMethodID(env, session->java_session_class, "eventMainAudioPcm", "([BII)V");

	// Cache class refs for CHIAKI_EVENT_REGIST (FindClass won't work from native threads)
	session->java_target_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/Target"));
	session->java_target_from_value = E->GetStaticMethodID(env, session->java_target_class, "fromValue", "(I)L"BASE_PACKAGE"/Target;");
	session->java_regist_host_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/RegistHost"));
	session->java_regist_host_ctor = E->GetMethodID(env, session->java_regist_host_class, "<init>", "("
		"L"BASE_PACKAGE"/Target;"
		"Ljava/lang/String;"
		"Ljava/lang/String;"
		"Ljava/lang/String;"
		"Ljava/lang/String;"
		"[B"
		"Ljava/lang/String;"
		"[B"
		"I"
		"[B"
		")V");

	jclass controller_state_class = E->FindClass(env, BASE_PACKAGE"/ControllerState");
	session->java_controller_state_buttons = E->GetFieldID(env, controller_state_class, "buttons", "I");
	session->java_controller_state_l2_state = E->GetFieldID(env, controller_state_class, "l2State", "B");
	session->java_controller_state_r2_state = E->GetFieldID(env, controller_state_class, "r2State", "B");
	session->java_controller_state_left_x = E->GetFieldID(env, controller_state_class, "leftX", "S");
	session->java_controller_state_left_y = E->GetFieldID(env, controller_state_class, "leftY", "S");
	session->java_controller_state_right_x = E->GetFieldID(env, controller_state_class, "rightX", "S");
	session->java_controller_state_right_y = E->GetFieldID(env, controller_state_class, "rightY", "S");
	session->java_controller_state_touches = E->GetFieldID(env, controller_state_class, "touches", "[L"BASE_PACKAGE"/ControllerTouch;");
	session->java_controller_state_gyro_x = E->GetFieldID(env, controller_state_class, "gyroX", "F");
	session->java_controller_state_gyro_y = E->GetFieldID(env, controller_state_class, "gyroY", "F");
	session->java_controller_state_gyro_z = E->GetFieldID(env, controller_state_class, "gyroZ", "F");
	session->java_controller_state_accel_x = E->GetFieldID(env, controller_state_class, "accelX", "F");
	session->java_controller_state_accel_y = E->GetFieldID(env, controller_state_class, "accelY", "F");
	session->java_controller_state_accel_z = E->GetFieldID(env, controller_state_class, "accelZ", "F");
	session->java_controller_state_orient_x = E->GetFieldID(env, controller_state_class, "orientX", "F");
	session->java_controller_state_orient_y = E->GetFieldID(env, controller_state_class, "orientY", "F");
	session->java_controller_state_orient_z = E->GetFieldID(env, controller_state_class, "orientZ", "F");
	session->java_controller_state_orient_w = E->GetFieldID(env, controller_state_class, "orientW", "F");

	jclass controller_touch_class = E->FindClass(env, BASE_PACKAGE"/ControllerTouch");
	session->java_controller_touch_x = E->GetFieldID(env, controller_touch_class, "x", "S");
	session->java_controller_touch_y = E->GetFieldID(env, controller_touch_class, "y", "S");
	session->java_controller_touch_id = E->GetFieldID(env, controller_touch_class, "id", "B");

	chiaki_session_set_event_cb(&session->session, android_chiaki_event_cb, session);
	chiaki_session_set_video_sample_cb(&session->session, android_chiaki_video_sample_with_metrics, session);

	ChiakiAudioSink audio_sink;
	if(session->use_opus_decoder)
		android_chiaki_opus_decoder_get_sink(&session->opus_decoder, &audio_sink);
	else
		android_chiaki_audio_decoder_get_sink(&session->audio_decoder, &audio_sink);
	chiaki_session_set_audio_sink(&session->session, &audio_sink);
	session->session.audio_sink_conceals = session->use_opus_decoder;

	// Attach the raw haptics lane. Gated on enable_dualsense so non-DualSense
	// sessions don't pay for frames nothing will consume.
	if(connect_info.enable_dualsense)
	{
		// one per pad slot: player 2's haptics (lane type 3) used to land on player 1's controller
		for(uint8_t pad = 0; pad < CHIAKI_CONTROLLERS_MAX; pad++)
		{
			session->haptics_lane[pad].session = session;
			session->haptics_lane[pad].pad = pad;
			ChiakiAudioSink haptics_sink = { 0 };
			haptics_sink.user = &session->haptics_lane[pad];
			haptics_sink.header_cb = android_chiaki_haptics_header;
			haptics_sink.frame_cb = android_chiaki_haptics_frame;
			chiaki_session_set_haptics_sink_for_pad(&session->session, pad, &haptics_sink);
		}
		CHIAKI_LOGI(log, "JNI attached %d raw haptics sinks (one per pad)", CHIAKI_CONTROLLERS_MAX);
	}

	// Third sinks: the pad-speaker lanes (type 6 + slot), one decoder per player.
	// Always attached so a lane is decoded whenever the server emits on it.
	for(uint8_t pad = 0; pad < CHIAKI_CONTROLLERS_MAX; pad++)
	{
		struct android_pad_speaker_lane_t *lane = &session->pad_speaker[pad];
		lane->session = session;
		lane->pad = pad;
		chiaki_opus_decoder_init(&lane->decoder, log);
		chiaki_opus_decoder_set_cb(&lane->decoder,
			android_chiaki_pad_speaker_settings, android_chiaki_pad_speaker_frame, lane);
		lane->decoder_init = true;
		lane->frames = 0;
		lane->samples = 0;
		lane->log_ms = 0;
		lane->channels = 1;
		lane->rate = 48000;
		ChiakiAudioSink pad_speaker_sink;
		chiaki_opus_decoder_get_sink(&lane->decoder, &pad_speaker_sink);
		// The lane shape is fixed by the console (1ch / 48 kHz / 480 samples);
		// STREAMINFO only ever delivers the main header through the receiver.
		ChiakiAudioHeader pad_hdr;
		chiaki_audio_header_set(&pad_hdr, 1, 16, 48000, 480);
		if(pad_speaker_sink.header_cb)
			pad_speaker_sink.header_cb(&pad_hdr, pad_speaker_sink.user);
		chiaki_session_set_pad_speaker_sink_for_pad(&session->session, pad, &pad_speaker_sink);
	}
	CHIAKI_LOGI(log, "JNI attached %d pad-speaker sinks (mono 48 kHz decoder each)", CHIAKI_CONTROLLERS_MAX);

beach:
	if(!session && log)
	{
		android_chiaki_file_log_fini(log);
		free(log);
	}

	free(host_str);
	E->SetIntField(env, result, E->GetFieldID(env, result_class, "errorCode", "I"), (jint)err);
	E->SetLongField(env, result, E->GetFieldID(env, result_class, "ptr", "J"), (jlong)session);
}

JNIEXPORT void JNICALL JNI_FCN(sessionFree)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return;
	CHIAKI_LOGI(session->log, "Shutting down JNI Session");
	chiaki_opus_encoder_fini(&session->opus_encoder);
	chiaki_session_fini(&session->session);
	android_chiaki_video_decoder_fini(&session->video_decoder);
	for(int pad = 0; pad < CHIAKI_CONTROLLERS_MAX; pad++)
		if(session->pad_speaker[pad].decoder_init)
			chiaki_opus_decoder_fini(&session->pad_speaker[pad].decoder);
	if(session->use_opus_decoder)
		android_chiaki_opus_decoder_fini(&session->opus_decoder);
	else
		android_chiaki_audio_decoder_fini(&session->audio_decoder);
	android_chiaki_audio_output_free(session->audio_output);
	E->DeleteGlobalRef(env, session->java_session);
	E->DeleteGlobalRef(env, session->java_session_class);
	E->DeleteGlobalRef(env, session->java_target_class);
	E->DeleteGlobalRef(env, session->java_regist_host_class);
	CHIAKI_LOGI(session->log, "JNI Session has quit");
	android_chiaki_file_log_fini(session->log);
	free(session->log);
	free(session);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionStart)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	CHIAKI_LOGI(session->log, "Start JNI Session");
	return chiaki_session_start(&session->session);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionStop)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	CHIAKI_LOGI(session->log, "Stop JNI Session");
	return chiaki_session_stop(&session->session);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionJoin)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	CHIAKI_LOGI(session->log, "Join JNI Session");
	return chiaki_session_join(&session->session);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSetSurface)(JNIEnv *env, jobject obj, jlong ptr, jobject surface)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	android_chiaki_video_decoder_set_surface(&session->video_decoder, env, surface);
}

static void android_chiaki_session_set_controller_state(JNIEnv *env, AndroidChiakiSession *session,
		jint controller_id, jobject controller_state_java)
{
	ChiakiControllerState controller_state;
	chiaki_controller_state_set_idle(&controller_state);
	controller_state.buttons = (uint32_t)E->GetIntField(env, controller_state_java, session->java_controller_state_buttons);
	controller_state.l2_state = (uint8_t)E->GetByteField(env, controller_state_java, session->java_controller_state_l2_state);
	controller_state.r2_state = (uint8_t)E->GetByteField(env, controller_state_java, session->java_controller_state_r2_state);
	controller_state.left_x = (int16_t)E->GetShortField(env, controller_state_java, session->java_controller_state_left_x);
	controller_state.left_y = (int16_t)E->GetShortField(env, controller_state_java, session->java_controller_state_left_y);
	controller_state.right_x = (int16_t)E->GetShortField(env, controller_state_java, session->java_controller_state_right_x);
	controller_state.right_y = (int16_t)E->GetShortField(env, controller_state_java, session->java_controller_state_right_y);
	jobjectArray touch_array = E->GetObjectField(env, controller_state_java, session->java_controller_state_touches);
	size_t touch_array_len = (size_t)E->GetArrayLength(env, touch_array);
	for(size_t i = 0; i < CHIAKI_CONTROLLER_TOUCHES_MAX; i++)
	{
		if(i < touch_array_len)
		{
			jobject touch = E->GetObjectArrayElement(env, touch_array, i);
			controller_state.touches[i].x = (uint16_t)E->GetShortField(env, touch, session->java_controller_touch_x);
			controller_state.touches[i].y = (uint16_t)E->GetShortField(env, touch, session->java_controller_touch_y);
			controller_state.touches[i].id = (int8_t)E->GetByteField(env, touch, session->java_controller_touch_id);
		}
		else
		{
			controller_state.touches[i].x = 0;
			controller_state.touches[i].y = 0;
			controller_state.touches[i].id = -1;
		}
	}
	controller_state.gyro_x = E->GetFloatField(env, controller_state_java, session->java_controller_state_gyro_x);
	controller_state.gyro_y = E->GetFloatField(env, controller_state_java, session->java_controller_state_gyro_y);
	controller_state.gyro_z = E->GetFloatField(env, controller_state_java, session->java_controller_state_gyro_z);
	controller_state.accel_x = E->GetFloatField(env, controller_state_java, session->java_controller_state_accel_x);
	controller_state.accel_y = E->GetFloatField(env, controller_state_java, session->java_controller_state_accel_y);
	controller_state.accel_z = E->GetFloatField(env, controller_state_java, session->java_controller_state_accel_z);
	controller_state.orient_x = E->GetFloatField(env, controller_state_java, session->java_controller_state_orient_x);
	controller_state.orient_y = E->GetFloatField(env, controller_state_java, session->java_controller_state_orient_y);
	controller_state.orient_z = E->GetFloatField(env, controller_state_java, session->java_controller_state_orient_z);
	controller_state.orient_w = E->GetFloatField(env, controller_state_java, session->java_controller_state_orient_w);
	chiaki_session_set_controller_state_for_id(&session->session, (uint8_t)controller_id, &controller_state);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSetControllerState)(JNIEnv *env, jobject obj, jlong ptr, jobject controller_state_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	android_chiaki_session_set_controller_state(env, session, 0, controller_state_java);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSetControllerStateForId)(JNIEnv *env, jobject obj, jlong ptr, jint controller_id, jobject controller_state_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session || controller_id < 0 || controller_id >= CHIAKI_CONTROLLERS_MAX)
		return;
	if(!session->session.controller_connected[controller_id]
			&& !(session->session.multiplayer_join_pending
				&& session->session.multiplayer_pending_controller_id == controller_id))
		chiaki_session_set_controller_connected(&session->session, (uint8_t)controller_id, true);
	android_chiaki_session_set_controller_state(env, session, controller_id, controller_state_java);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSetControllerConnected)(JNIEnv *env, jobject obj, jlong ptr, jint controller_id, jboolean connected)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return chiaki_session_set_controller_connected(&session->session, (uint8_t)controller_id, connected == JNI_TRUE);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSetMultiplayerAccount)(JNIEnv *env, jobject obj, jlong ptr,
		jint controller_id, jbyteArray account_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	if(!account_java)
		return chiaki_session_set_multiplayer_account(&session->session, (uint8_t)controller_id, NULL);
	if(E->GetArrayLength(env, account_java) != 8)
		return CHIAKI_ERR_INVALID_DATA;
	jbyte account[8];
	E->GetByteArrayRegion(env, account_java, 0, 8, account);
	return chiaki_session_set_multiplayer_account(&session->session, (uint8_t)controller_id, (const uint8_t *)account);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSetMultiplayerPasscode)(JNIEnv *env, jobject obj, jlong ptr,
		jint controller_id, jstring pin_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session || !pin_java)
		return CHIAKI_ERR_INVALID_DATA;
	const char *pin = E->GetStringUTFChars(env, pin_java, NULL);
	if(!pin)
		return CHIAKI_ERR_INVALID_DATA;
	ChiakiErrorCode err = chiaki_session_set_multiplayer_passcode(&session->session,
			(uint8_t)controller_id, (const uint8_t *)pin, strlen(pin));
	E->ReleaseStringUTFChars(env, pin_java, pin);
	return err;
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSendAudioOutputState)(JNIEnv *env, jobject obj, jlong ptr, jboolean headphones)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return chiaki_session_send_audio_output_state(&session->session, headphones == JNI_TRUE);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionOpenSavedData)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return chiaki_session_open_saved_data(&session->session);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSetAudio3d)(JNIEnv *env, jobject obj, jlong ptr, jboolean enabled)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return chiaki_session_set_audio_3d(&session->session, enabled == JNI_TRUE);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSendRawDeepLink)(JNIEnv *env, jobject obj, jlong ptr, jstring text_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session || !text_java)
		return CHIAKI_ERR_INVALID_DATA;
	const char *text = E->GetStringUTFChars(env, text_java, NULL);
	if(!text)
		return CHIAKI_ERR_MEMORY;
	ChiakiErrorCode err = chiaki_session_send_raw_deep_link(&session->session, text);
	E->ReleaseStringUTFChars(env, text_java, text);
	return err;
}

JNIEXPORT jint JNICALL JNI_FCN(sessionSendAudioCapabilityState)(JNIEnv *env, jobject obj, jlong ptr, jint available_bits)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return chiaki_session_send_audio_capability_state_bits(&session->session, (uint32_t)available_bits);
}

JNIEXPORT void JNICALL JNI_FCN(setVideoDecoderOptions)(JNIEnv *env, jobject obj, jint flags)
{
	android_chiaki_video_decoder_set_options((int)flags);
	android_chiaki_audio_output_set_low_latency((flags & ANDROID_AUDIO_LOW_LATENCY) != 0);
}

/* Main audio for the next session: stereo bitrate asked of a PS5, surround channels the output can play (0, 6 or 8),
 * whether Remote Play decodes with libopus (needed for surround) instead of MediaCodec, and PS5 3D Audio. */
JNIEXPORT void JNICALL JNI_FCN(setAudioOptions)(JNIEnv *env, jobject obj, jint stereo_kbps, jint surround_channels, jboolean native_opus, jboolean audio_3d)
{
	g_audio_native_opus = native_opus == JNI_TRUE;
	g_audio_surround_channels = surround_channels == 6 || surround_channels == 8 ? surround_channels : 0;
	// Remote Play asks for surround only when it decodes with libopus; cloud has its own launch request
	chiaki_launchspec_set_audio((unsigned)stereo_kbps, g_audio_native_opus ? (unsigned)g_audio_surround_channels : 0,
			audio_3d == JNI_TRUE);
}

/* TEMPORARY Debug experiment for the next session: PS Now PS4 titles as a PS4 client (DUALSHOCK4, Takion v15 only) */
JNIEXPORT void JNICALL JNI_FCN(setPsNowOrbisTest)(JNIEnv *env, jobject obj, jboolean enabled)
{
	chiaki_session_set_psnow_orbis_test(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSetControllerAudioMirror)(JNIEnv *env, jobject obj, jlong ptr, jboolean enabled)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return;
	session->controller_audio_mirror = enabled == JNI_TRUE;
	CHIAKI_LOGI(session->log, "Main mix to the DualSense headphone jack: %s", enabled == JNI_TRUE ? "on (tablet muted)" : "off");
}

JNIEXPORT void JNICALL JNI_FCN(sessionConnectMicrophone)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return;
	chiaki_session_connect_microphone(&session->session);
}

JNIEXPORT void JNICALL JNI_FCN(sessionToggleMicrophone)(JNIEnv *env, jobject obj, jlong ptr, jboolean muted)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return;
	chiaki_session_toggle_microphone(&session->session, muted);
}

JNIEXPORT jint JNICALL JNI_FCN(sessionGotoBed)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return CHIAKI_ERR_UNKNOWN;
	return chiaki_session_goto_bed(&session->session);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSendMicFrame)(JNIEnv *env, jobject obj, jlong ptr, jshortArray pcm)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return;
	jshort *elems = E->GetShortArrayElements(env, pcm, NULL);
	if(!elems)
		return;
	chiaki_opus_encoder_frame((int16_t *)elems, &session->opus_encoder);
	E->ReleaseShortArrayElements(env, pcm, elems, JNI_ABORT);
}

JNIEXPORT void JNICALL JNI_FCN(sessionSetLoginPin)(JNIEnv *env, jobject obj, jlong ptr, jstring pin_java)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	const char *pin = E->GetStringUTFChars(env, pin_java, NULL);
	chiaki_session_set_login_pin(&session->session, (const uint8_t *)pin, strlen(pin));
	E->ReleaseStringUTFChars(env, pin_java, pin);
}

/* Pictures the decoder has put out so far: 0 until the video can be seen. */
JNIEXPORT jlong JNICALL JNI_FCN(sessionGetVideoFrames)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	return session ? (jlong)session->video_decoder.output_frames_total : 0;
}

JNIEXPORT jobject JNICALL JNI_FCN(sessionGetMetrics)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiSession *session = (AndroidChiakiSession *)ptr;
	if(!session)
		return NULL;

	jclass metrics_class = E->FindClass(env, BASE_PACKAGE"/SessionMetrics");
	if(!metrics_class)
		return NULL;

	jmethodID metrics_ctor = E->GetMethodID(
			env,
			metrics_class,
			"<init>",
			"(IIFFDDDDDJ)V"
	);

	if(!metrics_ctor)
		return NULL;

	int width = session->session.connect_info.video_profile.width;
	int height = session->session.connect_info.video_profile.height;
	uint64_t now_ms = android_chiaki_now_ms();

	if(session->metrics_fps_last_time_ms == 0)
	{
		session->metrics_fps_last_time_ms = now_ms;
		session->metrics_fps_last_total = session->metrics_video_frames_total;
	}
	else
	{
		uint64_t elapsed_ms = now_ms - session->metrics_fps_last_time_ms;

		if(elapsed_ms >= 500)
		{
			uint64_t frame_delta = session->metrics_video_frames_total - session->metrics_fps_last_total;
			double elapsed_sec = (double)elapsed_ms / 1000.0;

			session->metrics_live_fps = (double)frame_delta / elapsed_sec;

			session->metrics_fps_last_total = session->metrics_video_frames_total;
			session->metrics_fps_last_time_ms = now_ms;
		}
	}

	float fps = (float)session->metrics_live_fps;

	// Compute decoded (output) FPS from the video decoder's output frame counter
	uint64_t decoded_total = session->video_decoder.output_frames_total;
	if(session->metrics_decoded_fps_last_time_ms == 0)
	{
		session->metrics_decoded_fps_last_time_ms = now_ms;
		session->metrics_decoded_fps_last_total = decoded_total;
	}
	else
	{
		uint64_t elapsed_dec = now_ms - session->metrics_decoded_fps_last_time_ms;
		if(elapsed_dec >= 500)
		{
			uint64_t dec_delta = decoded_total - session->metrics_decoded_fps_last_total;
			session->metrics_live_decoded_fps = (double)dec_delta / ((double)elapsed_dec / 1000.0);
			session->metrics_decoded_fps_last_total = decoded_total;
			session->metrics_decoded_fps_last_time_ms = now_ms;
		}
	}
	float decoded_fps = (float)session->metrics_live_decoded_fps;
	double bitrate = session->session.stream_connection.measured_bitrate > 0.0
		? session->session.stream_connection.measured_bitrate
		: session->metrics_live_bitrate_mbps;

	// Prefer measured_ping_rtt: a real, live RTT derived from the transport-layer DATA_ACK
	// of the periodic HEARTBEAT message on the live connection (updates ~once/sec). Fall
	// back to the stable pre-connect datacenter/Senkusha ping (metrics_ping_ms) before the
	// first heartbeat ack lands, and finally to the noisy CONNECTIONQUALITY.rtt value
	// (measured_rtt), which reflects console-side bitrate/encode feedback rather than wire
	// RTT and previously caused the overlay to swing wildly (e.g. 11ms -> 200ms) even on a
	// smooth stream.
	double ping = session->session.stream_connection.measured_ping_rtt > 0.0
			? session->session.stream_connection.measured_ping_rtt
			: (session->metrics_ping_ms > 0.0
					? session->metrics_ping_ms
					: session->session.stream_connection.measured_rtt);

	double latency = 0.0;

	double packet_loss = session->session.stream_connection.measured_loss > 0.0
			? session->session.stream_connection.measured_loss
			: session->metrics_packet_loss;

	double decode_time = 0.0;
	jlong drops = (jlong)session->metrics_drops;

	return E->NewObject(
			env,
			metrics_class,
			metrics_ctor,
			(jint)width,
			(jint)height,
			(jfloat)fps,
			(jfloat)decoded_fps,
			(jdouble)bitrate,
			(jdouble)ping,
			(jdouble)latency,
			(jdouble)packet_loss,
			(jdouble)decode_time,
			(jlong)drops
	);
}

typedef struct android_discovery_service_t
{
	ChiakiDiscoveryService service;
	jobject java_service;
	jclass java_service_class;
	jmethodID java_service_hosts_updated_meth;

	jclass host_class;
	jmethodID host_ctor;
	jobject host_state_unknown;
	jobject host_state_ready;
	jobject host_state_standby;
} AndroidDiscoveryService;

static void android_discovery_service_cb(ChiakiDiscoveryHost *hosts, size_t hosts_count, void *user)
{
	AndroidDiscoveryService *service = user;

	CHIAKI_LOGI(&global_log, "JNI Discovery Callback got %llu hosts", (unsigned long long)hosts_count);

	JNIEnv *env = attach_thread_jni();
	if(!env)
		return;

	jobjectArray r = E->NewObjectArray(env, hosts_count, service->host_class, NULL);

	for(size_t i=0; i<hosts_count; i++)
	{
		jobject state;
		ChiakiDiscoveryHost *host = hosts + i;
		switch(host->state)
		{
			case CHIAKI_DISCOVERY_HOST_STATE_STANDBY:
				state = service->host_state_standby;
				break;
			case CHIAKI_DISCOVERY_HOST_STATE_READY:
				state = service->host_state_ready;
				break;
			default:
				state = service->host_state_unknown;
				break;
		}

		jobject o = E->NewObject(env, service->host_class, service->host_ctor,
				state,
				host->host_request_port,
				jnistr_from_ascii(env, host->host_addr),
				jnistr_from_ascii(env, host->system_version),
				jnistr_from_ascii(env, host->device_discovery_protocol_version),
				jnistr_from_ascii(env, host->host_name),
				jnistr_from_ascii(env, host->host_type),
				jnistr_from_ascii(env, host->host_id),
				jnistr_from_ascii(env, host->running_app_titleid),
				jnistr_from_ascii(env, host->running_app_name));

		E->SetObjectArrayElement(env, r, i, o);
	}

	E->CallVoidMethod(env, service->java_service, service->java_service_hosts_updated_meth, r);

	(*global_vm)->DetachCurrentThread(global_vm);
}

static ChiakiErrorCode sockaddr_from_java(JNIEnv *env, jobject /*InetSocketAddress*/ sockaddr_obj, struct sockaddr **addr, size_t *addr_size)
{
	jclass sockaddr_class = E->GetObjectClass(env, sockaddr_obj);
	uint16_t port = (uint16_t)E->CallIntMethod(env, sockaddr_obj, E->GetMethodID(env, sockaddr_class, "getPort", "()I"));
	jobject addr_obj = E->CallObjectMethod(env, sockaddr_obj, E->GetMethodID(env, sockaddr_class, "getAddress", "()Ljava/net/InetAddress;"));
	jclass addr_class = E->GetObjectClass(env, addr_obj);
	jbyteArray addr_byte_array = E->CallObjectMethod(env, addr_obj, E->GetMethodID(env, addr_class, "getAddress", "()[B"));
	jsize addr_byte_array_len = E->GetArrayLength(env, addr_byte_array);

	if(addr_byte_array_len == 4)
	{
		struct sockaddr_in *inaddr = CHIAKI_NEW(struct sockaddr_in);
		if(!inaddr)
			return CHIAKI_ERR_MEMORY;
		memset(inaddr, 0, sizeof(*inaddr));
		inaddr->sin_family = AF_INET;
		jbyte *bytes = E->GetByteArrayElements(env, addr_byte_array, NULL);
		memcpy(&inaddr->sin_addr.s_addr, bytes, sizeof(inaddr->sin_addr.s_addr));
		E->ReleaseByteArrayElements(env, addr_byte_array, bytes, JNI_ABORT);
		inaddr->sin_port = htons(port);

		*addr = (struct sockaddr *)inaddr;
		*addr_size = sizeof(*inaddr);
	}
	else if(addr_byte_array_len == 0x10)
	{
		struct sockaddr_in6 *inaddr6 = CHIAKI_NEW(struct sockaddr_in6);
		if(!inaddr6)
			return CHIAKI_ERR_MEMORY;
		memset(inaddr6, 0, sizeof(*inaddr6));
		inaddr6->sin6_family = AF_INET6;
		jbyte *bytes = E->GetByteArrayElements(env, addr_byte_array, NULL);
		memcpy(&inaddr6->sin6_addr.in6_u, bytes, sizeof(inaddr6->sin6_addr.in6_u));
		E->ReleaseByteArrayElements(env, addr_byte_array, bytes, JNI_ABORT);
		inaddr6->sin6_port = htons(port);

		*addr = (struct sockaddr *)inaddr6;
		*addr_size = sizeof(*inaddr6);
	}
	else
		return CHIAKI_ERR_INVALID_DATA;

	return CHIAKI_ERR_SUCCESS;
}

JNIEXPORT void JNICALL JNI_FCN(discoveryServiceCreate)(JNIEnv *env, jobject obj, jobject result, jobject options_obj, jobject java_service)
{
	jclass result_class = E->GetObjectClass(env, result);
	ChiakiErrorCode err = CHIAKI_ERR_SUCCESS;
	ChiakiDiscoveryServiceOptions options = { 0 };

	AndroidDiscoveryService *service = CHIAKI_NEW(AndroidDiscoveryService);
	if(!service)
	{
		err = CHIAKI_ERR_MEMORY;
		goto beach;
	}

	jclass options_class = E->GetObjectClass(env, options_obj);

	options.hosts_max = (size_t)E->GetLongField(env, options_obj, E->GetFieldID(env, options_class, "hostsMax", "J"));
	options.host_drop_pings = (uint64_t)E->GetLongField(env, options_obj, E->GetFieldID(env, options_class, "hostDropPings", "J"));
	options.ping_ms = (uint64_t)E->GetLongField(env, options_obj, E->GetFieldID(env, options_class, "pingMs", "J"));
	options.cb = android_discovery_service_cb;
	options.cb_user = service;

	err = sockaddr_from_java(env, E->GetObjectField(env, options_obj, E->GetFieldID(env, options_class, "sendAddr", "Ljava/net/InetSocketAddress;")), &options.send_addr, &options.send_addr_size);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(&global_log, "Failed to get sockaddr from InetSocketAddress");
		goto beach;
	}

	// each network's own broadcast address, pinged as well as 255.255.255.255 (as libchiaki-core's search does)
	jobjectArray broadcast_addrs = E->GetObjectField(env, options_obj, E->GetFieldID(env, options_class, "broadcastAddrs", "[Ljava/net/InetSocketAddress;"));
	jsize broadcast_count = E->GetArrayLength(env, broadcast_addrs);
	if(broadcast_count > 0)
	{
		options.broadcast_addrs = calloc((size_t)broadcast_count, sizeof(struct sockaddr_storage));
		if(options.broadcast_addrs)
		{
			for(jsize i = 0; i < broadcast_count; i++)
			{
				struct sockaddr *addr = NULL;
				size_t addr_size = 0;
				if(sockaddr_from_java(env, E->GetObjectArrayElement(env, broadcast_addrs, i), &addr, &addr_size) != CHIAKI_ERR_SUCCESS)
					continue;
				if(addr_size <= sizeof(struct sockaddr_storage) && addr->sa_family == AF_INET)
					memcpy(&options.broadcast_addrs[options.broadcast_num++], addr, addr_size);
				free(addr);
			}
		}
	}

	service->java_service = E->NewGlobalRef(env, java_service);
	service->java_service_class = E->GetObjectClass(env, service->java_service);
	service->java_service_hosts_updated_meth = E->GetMethodID(env, service->java_service_class, "hostsUpdated", "([L"BASE_PACKAGE"/DiscoveryHost;)V");

	service->host_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/DiscoveryHost"));
	service->host_ctor = E->GetMethodID(env, service->host_class, "<init>", "("
		"L"BASE_PACKAGE"/DiscoveryHost$State;"
		"S" // hostRequestPort: UShort
		"Ljava/lang/String;" // hostAddr: String?,
		"Ljava/lang/String;" // systemVersion: String?,
		"Ljava/lang/String;" // deviceDiscoveryProtocolVersion: String?,
		"Ljava/lang/String;" // hostName: String?,
		"Ljava/lang/String;" // hostType: String?,
		"Ljava/lang/String;" // hostId: String?,
		"Ljava/lang/String;" // runningAppTitleid: String?,
		"Ljava/lang/String;" // runningAppName: String?
		")V");

	jclass host_state_class = E->FindClass(env, BASE_PACKAGE"/DiscoveryHost$State");
	service->host_state_unknown = E->NewGlobalRef(env, E->GetStaticObjectField(env, host_state_class, E->GetStaticFieldID(env, host_state_class, "UNKNOWN", "L"BASE_PACKAGE"/DiscoveryHost$State;")));
	service->host_state_standby = E->NewGlobalRef(env, E->GetStaticObjectField(env, host_state_class, E->GetStaticFieldID(env, host_state_class, "STANDBY", "L"BASE_PACKAGE"/DiscoveryHost$State;")));
	service->host_state_ready = E->NewGlobalRef(env, E->GetStaticObjectField(env, host_state_class, E->GetStaticFieldID(env, host_state_class, "READY", "L"BASE_PACKAGE"/DiscoveryHost$State;")));


	err = chiaki_discovery_service_init(&service->service, &options, &global_log);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(&global_log, "Failed to create discovery service (JNI)");
		E->DeleteGlobalRef(env, service->java_service);
		E->DeleteGlobalRef(env, service->host_state_unknown);
		E->DeleteGlobalRef(env, service->host_state_standby);
		E->DeleteGlobalRef(env, service->host_state_ready);
		E->DeleteGlobalRef(env, service->host_class);
		free(service);
		goto beach;
	}

beach:
	free(options.send_addr);
	free(options.broadcast_addrs);
	E->SetIntField(env, result, E->GetFieldID(env, result_class, "errorCode", "I"), (jint)err);
	E->SetLongField(env, result, E->GetFieldID(env, result_class, "ptr", "J"), (jlong)service);
}

JNIEXPORT void JNICALL JNI_FCN(discoveryServiceFree)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidDiscoveryService *service = (AndroidDiscoveryService *)ptr;
	if(!service)
		return;
	chiaki_discovery_service_fini(&service->service);
	E->DeleteGlobalRef(env, service->java_service);
	E->DeleteGlobalRef(env, service->host_state_unknown);
	E->DeleteGlobalRef(env, service->host_state_standby);
	E->DeleteGlobalRef(env, service->host_state_ready);
	E->DeleteGlobalRef(env, service->host_class);
	free(service);
}

JNIEXPORT jint JNICALL JNI_FCN(discoveryServiceWakeup)(JNIEnv *env, jobject obj, jlong ptr, jstring host_string, jlong user_credential, jboolean ps5)
{
	AndroidDiscoveryService *service = (AndroidDiscoveryService *)ptr;
	const char *host = E->GetStringUTFChars(env, host_string, NULL);
	ChiakiErrorCode r = chiaki_discovery_wakeup(&global_log, service ? &service->service.discovery : NULL, host, (uint64_t)user_credential, ps5);
	E->ReleaseStringUTFChars(env, host_string, host);
	return r;
}


typedef struct android_chiaki_regist_t
{
	AndroidChiakiJNILog log;
	ChiakiRegist regist;

	jobject java_regist;
	jmethodID java_regist_event_meth;

	jclass java_target_class;

	jobject java_regist_event_canceled;
	jobject java_regist_event_failed;
	jclass java_regist_event_success_class;
	jmethodID java_regist_event_success_ctor;

	jclass java_regist_host_class;
	jmethodID java_regist_host_ctor;
} AndroidChiakiRegist;

static jobject create_jni_target(JNIEnv *env, jclass target_class, ChiakiTarget target)
{
	jmethodID meth = E->GetStaticMethodID(env, target_class, "fromValue", "(I)L"BASE_PACKAGE"/Target;");
	return E->CallStaticObjectMethod(env, target_class, meth, (jint)target);
}

static void android_chiaki_regist_cb(ChiakiRegistEvent *event, void *user)
{
	AndroidChiakiRegist *regist = user;

	JNIEnv *env = attach_thread_jni();
	if(!env)
		return;

	jobject java_event = NULL;
	switch(event->type)
	{
		case CHIAKI_REGIST_EVENT_TYPE_FINISHED_CANCELED:
			java_event = regist->java_regist_event_canceled;
			break;
		case CHIAKI_REGIST_EVENT_TYPE_FINISHED_FAILED:
			java_event = regist->java_regist_event_failed;
			break;
		case CHIAKI_REGIST_EVENT_TYPE_FINISHED_SUCCESS:
		{
			ChiakiRegisteredHost *host = event->registered_host;
			jobject java_host = E->NewObject(env, regist->java_regist_host_class, regist->java_regist_host_ctor,
					create_jni_target(env, regist->java_target_class, host->target),
					jnistr_from_ascii(env, host->ap_ssid),
					jnistr_from_ascii(env, host->ap_bssid),
					jnistr_from_ascii(env, host->ap_key),
					jnistr_from_ascii(env, host->ap_name),
					jnibytearray_create(env, host->server_mac, sizeof(host->server_mac)),
					jnistr_from_ascii(env, host->server_nickname),
					jnibytearray_create(env, (const uint8_t *)host->rp_regist_key, sizeof(host->rp_regist_key)),
					(jint)host->rp_key_type,
					jnibytearray_create(env, host->rp_key, sizeof(host->rp_key)));
			java_event = E->NewObject(env, regist->java_regist_event_success_class, regist->java_regist_event_success_ctor, java_host);
			break;
		}
	}

	if(java_event)
		E->CallVoidMethod(env, regist->java_regist, regist->java_regist_event_meth, java_event);

	(*global_vm)->DetachCurrentThread(global_vm);
}

static void android_chiaki_regist_fini_partial(JNIEnv *env, AndroidChiakiRegist *regist)
{
	android_chiaki_jni_log_fini(&regist->log, env);
	E->DeleteGlobalRef(env, regist->java_regist);
	E->DeleteGlobalRef(env, regist->java_target_class);
	E->DeleteGlobalRef(env, regist->java_regist_event_canceled);
	E->DeleteGlobalRef(env, regist->java_regist_event_failed);
	E->DeleteGlobalRef(env, regist->java_regist_event_success_class);
	E->DeleteGlobalRef(env, regist->java_regist_host_class);
}

JNIEXPORT void JNICALL JNI_FCN(registStart)(JNIEnv *env, jobject obj, jobject result, jobject regist_info_obj, jobject log_obj, jobject java_regist)
{
	jclass result_class = E->GetObjectClass(env, result);
	ChiakiErrorCode err = CHIAKI_ERR_SUCCESS;
	AndroidChiakiRegist *regist = CHIAKI_NEW(AndroidChiakiRegist);
	if(!regist)
	{
		err = CHIAKI_ERR_MEMORY;
		goto beach;
	}

	android_chiaki_jni_log_init(&regist->log, env, log_obj);

	regist->java_regist = E->NewGlobalRef(env, java_regist);
	regist->java_regist_event_meth = E->GetMethodID(env, E->GetObjectClass(env, regist->java_regist), "event", "(L"BASE_PACKAGE"/RegistEvent;)V");

	regist->java_target_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/Target"));

	regist->java_regist_event_canceled = E->NewGlobalRef(env, get_kotlin_global_object(env, BASE_PACKAGE"/RegistEventCanceled"));
	regist->java_regist_event_failed = E->NewGlobalRef(env, get_kotlin_global_object(env, BASE_PACKAGE"/RegistEventFailed"));
	regist->java_regist_event_success_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/RegistEventSuccess"));
	regist->java_regist_event_success_ctor = E->GetMethodID(env, regist->java_regist_event_success_class, "<init>", "(L"BASE_PACKAGE"/RegistHost;)V");

	regist->java_regist_host_class = E->NewGlobalRef(env, E->FindClass(env, BASE_PACKAGE"/RegistHost"));
	regist->java_regist_host_ctor = E->GetMethodID(env, regist->java_regist_host_class, "<init>", "("
			  "L"BASE_PACKAGE"/Target;" // target: Target
			  "Ljava/lang/String;" // apSsid: String
			  "Ljava/lang/String;" // apBssid: String
			  "Ljava/lang/String;" // apKey: String
			  "Ljava/lang/String;" // apName: String
			  "[B" // serverMac: ByteArray
			  "Ljava/lang/String;" // serverNickname: String
			  "[B" // rpRegistKey: ByteArray
			  "I" // rpKeyType: UInt
			  "[B" // rpKey: ByteArray
			  ")V");

	jclass regist_info_class = E->GetObjectClass(env, regist_info_obj);

	jobject target_obj = E->GetObjectField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "target", "L"BASE_PACKAGE"/Target;"));
	jclass target_class = E->GetObjectClass(env, target_obj);
	jint target_value = E->GetIntField(env, target_obj, E->GetFieldID(env, target_class, "value", "I"));

	jstring host_string = E->GetObjectField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "host", "Ljava/lang/String;"));
	jboolean broadcast = E->GetBooleanField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "broadcast", "Z"));
	jstring psn_online_id_string = E->GetObjectField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "psnOnlineId", "Ljava/lang/String;"));
	jbyteArray psn_account_id_array = E->GetObjectField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "psnAccountId", "[B"));
	jint pin = E->GetIntField(env, regist_info_obj, E->GetFieldID(env, regist_info_class, "pin", "I"));

	ChiakiRegistInfo regist_info = { 0 };
	regist_info.target = (ChiakiTarget)target_value;
	regist_info.host = E->GetStringUTFChars(env, host_string, NULL);
	regist_info.broadcast = broadcast;
	if(psn_online_id_string)
		regist_info.psn_online_id = E->GetStringUTFChars(env, psn_online_id_string, NULL);
	if(psn_account_id_array && E->GetArrayLength(env, psn_account_id_array) == sizeof(regist_info.psn_account_id))
		E->GetByteArrayRegion(env, psn_account_id_array, 0, sizeof(regist_info.psn_account_id), (jbyte *)regist_info.psn_account_id);
	regist_info.pin = (uint32_t)pin;

	err = chiaki_regist_start(&regist->regist, &regist->log.log, &regist_info, android_chiaki_regist_cb, regist);

	E->ReleaseStringUTFChars(env, host_string, regist_info.host);
	if(regist_info.psn_online_id)
		E->ReleaseStringUTFChars(env, psn_online_id_string, regist_info.psn_online_id);

	if(err != CHIAKI_ERR_SUCCESS)
	{
		android_chiaki_regist_fini_partial(env, regist);
		free(regist);
		regist = NULL;
	}

beach:
	E->SetIntField(env, result, E->GetFieldID(env, result_class, "errorCode", "I"), (jint)err);
	E->SetLongField(env, result, E->GetFieldID(env, result_class, "ptr", "J"), (jlong)regist);
}

JNIEXPORT void JNICALL JNI_FCN(registStop)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiRegist *regist = (AndroidChiakiRegist *)ptr;
	chiaki_regist_stop(&regist->regist);
}

JNIEXPORT void JNICALL JNI_FCN(registFree)(JNIEnv *env, jobject obj, jlong ptr)
{
	AndroidChiakiRegist *regist = (AndroidChiakiRegist *)ptr;
	chiaki_regist_fini(&regist->regist);
	android_chiaki_regist_fini_partial(env, regist);
	free(regist);
}

// ============================================================================
// Holepunch JNI functions for PSN Remote Play
// ============================================================================

static uint8_t hex_char_to_nibble(char c)
{
	if(c >= '0' && c <= '9') return c - '0';
	if(c >= 'a' && c <= 'f') return c - 'a' + 10;
	if(c >= 'A' && c <= 'F') return c - 'A' + 10;
	return 0;
}

static void hex_string_to_bytes(const char *hex, uint8_t *out, size_t out_len)
{
	for(size_t i = 0; i < out_len; i++)
	{
		out[i] = (hex_char_to_nibble(hex[i*2]) << 4) | hex_char_to_nibble(hex[i*2+1]);
	}
}

JNIEXPORT jobjectArray JNICALL JNI_FCN(holepunchListDevices)(JNIEnv *env, jobject obj, jstring token_str, jint console_type, jboolean sync_games)
{
	const char *token = E->GetStringUTFChars(env, token_str, NULL);
	if(!token)
		return NULL;

	ChiakiHolepunchDeviceInfo *devices = NULL;
	size_t device_count = 0;

	ChiakiLog log;
	chiaki_log_init(&log, CHIAKI_LOG_ALL, log_cb_android, NULL);

	ChiakiErrorCode err = chiaki_holepunch_list_devices(
		token, (ChiakiHolepunchConsoleType)console_type, &devices, &device_count, (bool)sync_games, &log);

	E->ReleaseStringUTFChars(env, token_str, token);

	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(&log, "JNI holepunchListDevices failed: %s", chiaki_error_string(err));
		return NULL;
	}

	jclass device_class = E->FindClass(env, BASE_PACKAGE"/PsnDevice");
	jmethodID device_ctor = E->GetMethodID(env, device_class, "<init>", "(ILjava/lang/String;[BZ)V");
	jobjectArray result = E->NewObjectArray(env, device_count, device_class, NULL);

	for(size_t i = 0; i < device_count; i++)
	{
		ChiakiHolepunchDeviceInfo *dev = &devices[i];
		jstring name = jnistr_from_ascii(env, dev->device_name);
		jbyteArray uid = jnibytearray_create(env, dev->device_uid, sizeof(dev->device_uid));
		jobject device_obj = E->NewObject(env, device_class, device_ctor,
			(jint)dev->type, name, uid, (jboolean)dev->remoteplay_enabled);
		E->SetObjectArrayElement(env, result, i, device_obj);
	}

	chiaki_holepunch_free_device_list(&devices);
	return result;
}

JNIEXPORT jlong JNICALL JNI_FCN(holepunchSessionInit)(JNIEnv *env, jobject obj, jstring token_str)
{
	const char *token = E->GetStringUTFChars(env, token_str, NULL);
	if(!token)
		return 0;

	ChiakiLog *log = malloc(sizeof(ChiakiLog));
	chiaki_log_init(log, CHIAKI_LOG_ALL, log_cb_android, NULL);

	ChiakiHolepunchSession session = chiaki_holepunch_session_init(token, log);
	E->ReleaseStringUTFChars(env, token_str, token);

	if(!session)
	{
		CHIAKI_LOGE(log, "JNI holepunchSessionInit failed");
		free(log);
		return 0;
	}

	return (jlong)session;
}

JNIEXPORT jint JNICALL JNI_FCN(holepunchSessionCreate)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return (jint)chiaki_holepunch_session_create(session);
}

JNIEXPORT jstring JNICALL JNI_FCN(holepunchSessionLastError)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	char buf[256] = { 0 };
	if(session_ptr)
		chiaki_holepunch_session_get_last_error((ChiakiHolepunchSession)session_ptr, buf, sizeof(buf));
	return E->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL JNI_FCN(holepunchSessionCreateOffer)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return (jint)holepunch_session_create_offer(session);
}

JNIEXPORT jint JNICALL JNI_FCN(holepunchSessionStart)(JNIEnv *env, jobject obj, jlong session_ptr, jbyteArray duid_bytes_arr, jint console_type)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;

	jsize duid_len = E->GetArrayLength(env, duid_bytes_arr);
	uint8_t *duid_bytes = (uint8_t *)malloc(duid_len);
	E->GetByteArrayRegion(env, duid_bytes_arr, 0, duid_len, (jbyte *)duid_bytes);

	ChiakiErrorCode err = chiaki_holepunch_session_start(session, duid_bytes, (ChiakiHolepunchConsoleType)console_type);
	free(duid_bytes);
	return (jint)err;
}

JNIEXPORT jint JNICALL JNI_FCN(holepunchSessionPunchHole)(JNIEnv *env, jobject obj, jlong session_ptr, jint port_type)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return (jint)chiaki_holepunch_session_punch_hole(session, (ChiakiHolepunchPortType)port_type);
}

JNIEXPORT jint JNICALL JNI_FCN(holepunchUpnpDiscover)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return CHIAKI_ERR_INVALID_DATA;
	return (jint)chiaki_holepunch_upnp_discover(session);
}

JNIEXPORT void JNICALL JNI_FCN(holepunchSessionFini)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(session)
		chiaki_holepunch_session_fini(session);
}

JNIEXPORT void JNICALL JNI_FCN(holepunchMainThreadCancel)(JNIEnv *env, jobject obj, jlong session_ptr, jboolean stop_thread)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(session)
		chiaki_holepunch_main_thread_cancel(session, (bool)stop_thread);
}

JNIEXPORT jbyteArray JNICALL JNI_FCN(holepunchGetRegistInfoData1)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return NULL;
	ChiakiHolepunchRegistInfo info = chiaki_get_regist_info(session);
	return jnibytearray_create(env, info.data1, sizeof(info.data1));
}

JNIEXPORT jbyteArray JNICALL JNI_FCN(holepunchGetRegistInfoData2)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return NULL;
	ChiakiHolepunchRegistInfo info = chiaki_get_regist_info(session);
	return jnibytearray_create(env, info.data2, sizeof(info.data2));
}

JNIEXPORT jbyteArray JNICALL JNI_FCN(holepunchGetRegistInfoCustomData1)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return NULL;
	ChiakiHolepunchRegistInfo info = chiaki_get_regist_info(session);
	return jnibytearray_create(env, info.custom_data1, sizeof(info.custom_data1));
}

JNIEXPORT jstring JNICALL JNI_FCN(holepunchGetRegistInfoLocalIp)(JNIEnv *env, jobject obj, jlong session_ptr)
{
	ChiakiHolepunchSession session = (ChiakiHolepunchSession)session_ptr;
	if(!session)
		return NULL;
	ChiakiHolepunchRegistInfo info = chiaki_get_regist_info(session);
	return E->NewStringUTF(env, info.regist_local_ip);
}

// Datacenter Ping JNI
JNIEXPORT jobject JNICALL Java_com_metallic_chiaki_cloudplay_ping_DatacenterPingNative_performPing(
	JNIEnv *env, jobject obj, jstring publicIp, jint port, jstring sessionKey, jstring serviceType)
{
	// Create a minimal logger (Qt line 54-55)
	ChiakiLog log;
	chiaki_log_init(&log, CHIAKI_LOG_ALL & ~CHIAKI_LOG_VERBOSE, chiaki_log_cb_print, NULL);
	
	const char *ip_str = (*env)->GetStringUTFChars(env, publicIp, NULL);
	const char *session_key_str = (*env)->GetStringUTFChars(env, sessionKey, NULL);
	const char *service_type_str = (*env)->GetStringUTFChars(env, serviceType, NULL);
	
	if(!ip_str || !session_key_str || !service_type_str)
	{
		CHIAKI_LOGI(&log, "DatacenterPing: Failed to get JNI strings");
		
		// Create failure result
		jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
		jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
		jobject result = (*env)->NewObject(env, pingResultClass, constructor, (jlong)-1, (jint)0, (jint)0);
		
		if(ip_str) (*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
		if(session_key_str) (*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
		if(service_type_str) (*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
		return result;
	}
	
	CHIAKI_LOGI(&log, "DatacenterPing: Pinging %s:%d (service=%s)", ip_str, port, service_type_str);
	
	// Resolve hostname to IP
	struct addrinfo hints;
	memset(&hints, 0, sizeof(hints));
	hints.ai_family = AF_INET;
	hints.ai_socktype = SOCK_DGRAM;
	hints.ai_protocol = IPPROTO_UDP;
	
	char port_str[16];
	snprintf(port_str, sizeof(port_str), "%d", port);
	
	struct addrinfo *addrinfo_result = NULL;
	int err = getaddrinfo(ip_str, port_str, &hints, &addrinfo_result);
	if(err != 0 || !addrinfo_result)
	{
		CHIAKI_LOGE(&log, "DatacenterPing: Failed to resolve %s:%d - %s", ip_str, port, gai_strerror(err));
		
		// Create failure result
		jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
		jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
		jobject result = (*env)->NewObject(env, pingResultClass, constructor, (jlong)-1, (jint)0, (jint)0);
		
		(*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
		(*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
		(*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
		return result;
	}
	
	// Allocate and initialize session buffer (Qt lines 115-132)
	size_t session_size = sizeof(ChiakiSession);
	ChiakiSession *session = (ChiakiSession *)calloc(1, session_size);
	if(!session)
	{
		CHIAKI_LOGE(&log, "DatacenterPing: Failed to allocate session buffer");
		freeaddrinfo(addrinfo_result);
		
		// Create failure result
		jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
		jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
		jobject result = (*env)->NewObject(env, pingResultClass, constructor, (jlong)-1, (jint)0, (jint)0);
		
		(*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
		(*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
		(*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
		return result;
	}
	
	session->log = &log;
	session->connect_info.host_addrinfo_selected = addrinfo_result;
	session->connect_info.enable_dualsense = false;
	session->target = CHIAKI_TARGET_PS5_1;
	session->cloud_port = port;
	
	// Set service type for cloud ping (Qt lines 133-145)
	if(strcmp(service_type_str, "pscloud") == 0)
	{
		session->cloud_psn_wrapper_type = 0;  // No PSN wrapper for PSCloud
		session->service_type = CHIAKI_SERVICE_TYPE_PSCLOUD;
	}
	else  // "psnow" or fallback
	{
		session->cloud_psn_wrapper_type = 0x01;  // PSN wrapper for PSNOW
		session->service_type = CHIAKI_SERVICE_TYPE_PSNOW;
	}
	
	// Initialize senkusha (Qt lines 148-159)
	ChiakiSenkusha senkusha;
	ChiakiErrorCode chiaki_err = chiaki_senkusha_init(&senkusha, session);
	if(chiaki_err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(&log, "DatacenterPing: Failed to initialize senkusha: %d", chiaki_err);
		freeaddrinfo(addrinfo_result);
		free(session);
		
		// Create failure result
		jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
		jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
		jobject result = (*env)->NewObject(env, pingResultClass, constructor, (jlong)-1, (jint)0, (jint)0);
		
		(*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
		(*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
		(*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
		return result;
	}
	
	// Force protocol version to 9 for cloud ping (Qt line 162)
	senkusha.protocol_version = 9;
	
	// Set session key (x-gaikai-session) for cloud mode BIG message (Qt lines 164-179)
	size_t session_key_len = strlen(session_key_str);
	senkusha.cloud_launch_spec = (char *)malloc(session_key_len + 1);
	if(!senkusha.cloud_launch_spec)
	{
		CHIAKI_LOGE(&log, "DatacenterPing: Failed to allocate session key string");
		chiaki_senkusha_fini(&senkusha);
		freeaddrinfo(addrinfo_result);
		free(session);
		
		// Create failure result
		jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
		jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
		jobject result = (*env)->NewObject(env, pingResultClass, constructor, (jlong)-1, (jint)0, (jint)0);
		
		(*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
		(*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
		(*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
		return result;
	}
	memcpy(senkusha.cloud_launch_spec, session_key_str, session_key_len);
	senkusha.cloud_launch_spec[session_key_len] = '\0';
	
	// Run senkusha (this will do the full handshake + echo/ping test) (Qt line 186)
	uint32_t mtu_in = 0;
	uint32_t mtu_out = 0;
	uint64_t rtt_us = 0;
	
	chiaki_err = chiaki_senkusha_run(&senkusha, &mtu_in, &mtu_out, &rtt_us, NULL);
	
	// Free resources (Qt lines 189-196)
	if(senkusha.cloud_launch_spec)
	{
		free(senkusha.cloud_launch_spec);
		senkusha.cloud_launch_spec = NULL;
	}
	
	chiaki_senkusha_fini(&senkusha);
	freeaddrinfo(addrinfo_result);
	free(session);
	
	// Create result object (Qt lines 198-210)
	jlong result_rtt_us = -1;
	jint result_mtu_in = 0;
	jint result_mtu_out = 0;
	
	if(chiaki_err == CHIAKI_ERR_SUCCESS)
	{
		result_rtt_us = (jlong)rtt_us;
		result_mtu_in = (jint)mtu_in;
		result_mtu_out = (jint)mtu_out;
		CHIAKI_LOGI(&log, "DatacenterPing: %s:%d - RTT: %lld us, MTU in: %d, MTU out: %d", 
			ip_str, port, (long long)rtt_us, mtu_in, mtu_out);
	}
	else
	{
		CHIAKI_LOGE(&log, "DatacenterPing: %s:%d - Ping failed with error: %d", ip_str, port, chiaki_err);
	}
	
	// Release JNI strings
	(*env)->ReleaseStringUTFChars(env, publicIp, ip_str);
	(*env)->ReleaseStringUTFChars(env, sessionKey, session_key_str);
	(*env)->ReleaseStringUTFChars(env, serviceType, service_type_str);
	
	// Create and return PingResult object
	jclass pingResultClass = (*env)->FindClass(env, "com/metallic/chiaki/cloudplay/ping/PingResult");
	jmethodID constructor = (*env)->GetMethodID(env, pingResultClass, "<init>", "(JII)V");
	jobject result = (*env)->NewObject(env, pingResultClass, constructor, result_rtt_us, result_mtu_in, result_mtu_out);
	
	return result;
}
