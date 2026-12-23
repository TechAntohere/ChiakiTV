// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#ifndef CHIAKI_LAUNCHSPEC_H
#define CHIAKI_LAUNCHSPEC_H

#include "common.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct chiaki_launch_spec_t
{
	ChiakiTarget target;
	unsigned int mtu;
	unsigned int rtt;
	uint8_t *handshake_key;
	unsigned int width;
	unsigned int height;
	unsigned int max_fps;
	ChiakiCodec codec;
	unsigned int bw_kbps_sent;
} ChiakiLaunchSpec;

CHIAKI_EXPORT int chiaki_launchspec_format(char *buf, size_t buf_size, ChiakiLaunchSpec *launch_spec);

/**
 * Main audio asked of a PS5 in the next launch specs (process-wide, set before a session starts).
 * @param stereo_kbps stereo bitrate: 64 (the console's own default) or 160 (Sony's clients)
 * @param surround_channels 0 = stereo only; 6 or 8 = also offer 5.1 (and 7.1) at 256 kbps and start on that layout
 * @param audio_3d also offer the 3D stereo profile; the stream switches to it once it runs (Tempest 3D for headphones)
 */
CHIAKI_EXPORT void chiaki_launchspec_set_audio(unsigned int stereo_kbps, unsigned int surround_channels, bool audio_3d);
/** Whether the launch specs ask for 3D Audio (see chiaki_launchspec_set_audio). */
CHIAKI_EXPORT bool chiaki_launchspec_audio_3d(void);

#ifdef __cplusplus
}
#endif

#endif // CHIAKI_LAUNCHSPEC_H
