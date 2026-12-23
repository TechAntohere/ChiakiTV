// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <chiaki/launchspec.h>

/* 1 = declare the full audio channel set (adds voice + the four padspk lanes). */
#ifndef CHIAKI_LS_PADSPK_DEFAULT
#define CHIAKI_LS_PADSPK_DEFAULT 1
#endif
#include <chiaki/session.h>
#include <chiaki/base64.h>

#include <stdio.h>

static const char launchspec_fmt[] =
	"{"
		"\"sessionId\":\"sessionId4321\","
		"\"streamResolutions\":["
			"{"
				"\"resolution\":"
				"{"
					"\"width\":%u," // 0
					"\"height\":%u" // 1
				"},"
				"\"maxFps\":%u," // 2
				"\"score\":10"
			"}"
		"],"
		"\"network\":{"
			"\"bwKbpsSent\":%u," // 3
			"\"bwLoss\":0.001000,"
			"\"mtu\":%u," // 4
			"\"rtt\":%u," // 5
			"\"ports\":[53,2053]"
		"},"
		"\"slotId\":1,"
		"\"appSpecification\":{"
			"\"minFps\":30,"
			"\"minBandwidth\":0,"
			"\"extTitleId\":\"ps3\","
			"\"version\":1,"
			"\"timeLimit\":1,"
			"\"startTimeout\":100,"
			"\"afkTimeout\":100,"
			"\"afkTimeoutDisconnect\":100"
		"},"
		"\"konan\":{"
			"\"ps3AccessToken\":\"accessToken\","
			"\"ps3RefreshToken\":\"refreshToken\""
		"},\"requestGameSpecification\":{"
			"\"model\":\"bravia_tv\","
			"\"platform\":\"android\","
			"\"audioChannels\":\"5.1\","
			"\"language\":\"sp\","
			"\"acceptButton\":\"X\","
			"\"connectedControllers\":[\"xinput\",\"ds3\",\"ds4\"],"
			"\"yuvCoefficient\":\"bt601\","
			"\"videoEncoderProfile\":\"hw4.1\","
			"\"audioEncoderProfile\":\"audio1\"" // 6
			"%s"
		"},"
		"\"userProfile\":{"
			"\"onlineId\":\"psnId\","
			"\"npId\":\"npId\","
			"\"region\":\"US\","
			"\"languagesUsed\":[\"en\",\"jp\"]"
		"},"
		"%s" // 7
		"%s" // 8
		"%s" // 8b  audio channel declaration (root level, must end with a comma)
		"\"handshakeKey\":\"%s\"" // 9
	"}";

/*
 * Audio channel declaration -- the shape that produced clean main audio,
 * working haptics AND a granted pad-speaker lane set on local Remote Play
 * (PS5_PROGRESS.md sections 22, 50-52, 55; chiaki-experiments
 * capture-v19-main0-padspk5-*).
 *
 * Things that were got wrong for a long time and must stay this way:
 *   1. the client supplies the ENTIRE list; it REPLACES the console defaults
 *      rather than merging. main must therefore be listed. haptic need NOT:
 *      the registry synthesises the ordinary haptic records when absent, and
 *      an explicit non-raw haptic record crashed the console (0x80108b15).
 *   2. "settings" is an ARRAY of profile alternatives, not an object. The
 *      server looks it up with JSON type 5 and walks it with array count/index;
 *      an object is a type mismatch, the whole spec is rejected, and the
 *      session dies with "Nagare did not init!".
 *   3. bitrate is in KILOBITS per second (encoder setup multiplies by 1000).
 *      48000 asked for 48 Mbps and produced fragmented, mangled frames.
 *      main 64 reproduces the console's own 80-byte main frames; padspk 48 is
 *      the console's own synthesised default for that lane.
 *   4. voice (type 1) is omitted: declaring it produced a second mono lane that
 *      carried the same corrupted signal as main in the enum-5 runs.
 *   5. padspk uses profileEnumType 5, Sony's wildcard enum for the synthesised
 *      per-pad records; main keeps enum 0 (mode-0 stereo).
 *
 * Requires a Takion category where feature 10 permits the padspk name past
 * the server filter (15..20 on the RP build); at 12 the channel is stripped
 * by name. Granting the lanes is a transport-layer decision; whether packets
 * ever flow on types 6..9 depends on the host capture binding (section 56+).
 */
static const char audio_channels_decl_fmt[] =
	"\"audioSettings\":{"
		"\"mixToMain\":false,"
		"\"audioChannels\":["
			"{\"name\":\"main\",\"fecMode\":2,\"settings\":[{"
				"\"channels\":2,\"sampleRate\":48000,\"samplesPerFrame\":480,"
				"\"bitrate\":%u,\"isRawPcm\":false,\"profileEnumType\":0}%s]},"
			"{\"name\":\"padspk\",\"fecMode\":2,\"settings\":[{"
				"\"channels\":1,\"sampleRate\":48000,\"samplesPerFrame\":480,"
				"\"bitrate\":48,\"isRawPcm\":false,\"profileEnumType\":5}]}"
		"]"
	"},"
	"%s";

/*
 * NOT USED (the app passes surround_channels 0): a PS5 pads the game's stereo mix into every surround layout - only
 * front L/R carry sound, measured on a retail PS5 and on PS5 cloud, and Sony's own PS5 client never asks for it
 * (ps-re-knowledgebase PS5_SURROUND_AND_MICROPHONE_AUDIO.md). Kept for a console that ever sends real surround.
 * Surround, as libchiaki-core asks a PS5 for it: main's settings list the layouts the client can play (enum 1 = 5.1,
 * 2 = 7.1; 3 = 7.1.4 is never offered, Android outputs no height channels) and root-level audioChannelNumRP picks the
 * one to start on. 256 kbps each: the PS5 sends only ~800 kbps of audio with the units' redundancy, and Sony's own
 * 312 / 416 kbps lost about a third of the frames (libchiaki-core 6043c611). Channels arrive in the PS5's order
 * (L R C LFE, sides, rears); opusdecoder.c maps them onto the device's layout.
 */
static const char surround_profile_5_1[] =
	",{\"channels\":6,\"sampleRate\":48000,\"samplesPerFrame\":480,"
	"\"bitrate\":256,\"isRawPcm\":false,\"profileEnumType\":1}";
static const char surround_profile_7_1[] =
	",{\"channels\":8,\"sampleRate\":48000,\"samplesPerFrame\":480,"
	"\"bitrate\":256,\"isRawPcm\":false,\"profileEnumType\":2}";
/* 3D Audio: the "special stereo" profile (enum 4). The stream starts on plain stereo and is switched to it with an
 * AUDIOSTATE CHANNELNUM once it runs (streamconnection.c); the console only takes that switch to a declared profile.
 * As the PS5's own client and the verified recipe (ps-re-knowledgebase PS5_LOCAL_3D_AUDIO_REMOTE_PLAY.md, heard live
 * on 13.60) do, all five profiles are listed, each at its own index, with audioChannelNumRP 0. */
/* 64 kbps for every profile but stereo, as in the verified request: fecMode 2 with surround at higher listed bitrates
 * (7.1 at 416) crashed Remote Play on a retail PS5 (PS5_SURROUND_AND_MICROPHONE_AUDIO.md section 2). */
static const char audio_3d_profiles[] =
	",{\"channels\":6,\"sampleRate\":48000,\"samplesPerFrame\":480,\"bitrate\":64,\"profileEnumType\":1}"
	",{\"channels\":8,\"sampleRate\":48000,\"samplesPerFrame\":480,\"bitrate\":64,\"profileEnumType\":2}"
	",{\"channels\":12,\"sampleRate\":48000,\"samplesPerFrame\":480,\"bitrate\":64,\"profileEnumType\":3}"
	",{\"channels\":2,\"sampleRate\":48000,\"samplesPerFrame\":480,\"bitrate\":64,\"profileEnumType\":4}";

static unsigned int audio_stereo_kbps = 64;
static unsigned int audio_surround_channels = 0;
static bool audio_3d_requested = false;

CHIAKI_EXPORT void chiaki_launchspec_set_audio(unsigned int stereo_kbps, unsigned int surround_channels, bool audio_3d)
{
	audio_stereo_kbps = stereo_kbps ? stereo_kbps : 64;
	audio_surround_channels = surround_channels == 6 || surround_channels == 8 ? surround_channels : 0;
	audio_3d_requested = audio_3d;
}

CHIAKI_EXPORT bool chiaki_launchspec_audio_3d(void)
{
	return audio_3d_requested;
}

CHIAKI_EXPORT int chiaki_launchspec_format(char *buf, size_t buf_size, ChiakiLaunchSpec *launch_spec)
{
	char handshake_key_b64[CHIAKI_HANDSHAKE_KEY_SIZE * 2];
	ChiakiErrorCode err = chiaki_base64_encode(launch_spec->handshake_key, CHIAKI_HANDSHAKE_KEY_SIZE, handshake_key_b64, sizeof(handshake_key_b64));
	if(err != CHIAKI_ERR_SUCCESS)
		return -1;

	char *extras[3];
	if(chiaki_target_is_ps5(launch_spec->target)) // TODO: probably also for ps4, but only 12
	{
		extras[0] = ",\"adaptiveStreamMode\": \"resize\"";
		extras[1] = chiaki_codec_is_h265(launch_spec->codec)
			? "\"videoCodec\":\"hevc\","
			: "\"videoCodec\":\"avc\",";
		// AUTO, as Sony's clients ask: the console then sends tagged HDR10 even while its own TV is off or SDR
		// (libchiaki-core cc88bf86)
		extras[2] = chiaki_codec_is_hdr(launch_spec->codec)
			? "\"dynamicRange\":\"AUTO\","
			: "\"dynamicRange\":\"SDR\",";
	}
	else
		extras[0] = extras[1] = extras[2] = "";

	// PS5 only: PS4 Remote Play keeps the console's own 64 kbps stereo
	bool ps5 = chiaki_target_is_ps5(launch_spec->target);
	unsigned int surround = ps5 ? audio_surround_channels : 0;
	// The 3D profiles are declared on every PS5 stream without surround, not only when 3D starts on: the console takes a
	// CHANNELNUM switch only to a declared profile, and 3D can be switched on or off while the stream runs. Stereo plays
	// until the switch (audio_3d_requested decides the one sent at stream start, streamconnection.c).
	bool audio_3d = ps5 && !surround;
	char surround_profiles[sizeof(surround_profile_5_1) + sizeof(surround_profile_7_1) + sizeof(audio_3d_profiles)];
	if(audio_3d)
		snprintf(surround_profiles, sizeof(surround_profiles), "%s", audio_3d_profiles);
	else
		snprintf(surround_profiles, sizeof(surround_profiles), "%s%s",
				surround ? surround_profile_5_1 : "", surround == 8 ? surround_profile_7_1 : "");
	char audio_decl[1536];
	snprintf(audio_decl, sizeof(audio_decl), audio_channels_decl_fmt,
			ps5 ? audio_stereo_kbps : 64, surround_profiles,
			audio_3d ? "\"audioChannelNumRP\":0," :
			surround == 8 ? "\"audioChannelNumRP\":2," : surround == 6 ? "\"audioChannelNumRP\":1," : "");

	int written = snprintf(buf, buf_size, launchspec_fmt,
			launch_spec->width, launch_spec->height, launch_spec->max_fps,
			launch_spec->bw_kbps_sent, launch_spec->mtu, launch_spec->rtt,
			extras[0], extras[1], extras[2],
			CHIAKI_LS_PADSPK_DEFAULT ? audio_decl : "",
			handshake_key_b64);
	if(written < 0 || written >= buf_size)
		return -1;
	return written;
}
