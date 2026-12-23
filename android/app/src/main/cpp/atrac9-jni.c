// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
// PS5 menu music: decodes an ATRAC9 stream (snd0.at9's data chunk) with LibAtrac9 (libatrac9/, MIT) to 16-bit PCM.

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "libatrac9/libatrac9.h"

/** config: the 4 configuration bytes from the RIFF fmt chunk; data: the data chunk (whole superframes).
 *  Returns interleaved PCM (channels x samples), or null when the stream can't be decoded. */
JNIEXPORT jshortArray JNICALL Java_com_metallic_chiaki_cloudpadui_data_Atrac9_decodeNative(JNIEnv *env, jclass cls, jbyteArray config, jbyteArray data)
{
	if(!config || !data || (*env)->GetArrayLength(env, config) < ATRAC9_CONFIG_DATA_SIZE)
		return NULL;
	unsigned char cfg[ATRAC9_CONFIG_DATA_SIZE];
	(*env)->GetByteArrayRegion(env, config, 0, ATRAC9_CONFIG_DATA_SIZE, (jbyte *)cfg);

	void *h = Atrac9GetHandle();
	if(!h)
		return NULL;
	Atrac9CodecInfo info;
	if(Atrac9InitDecoder(h, cfg) != 0 || Atrac9GetCodecInfo(h, &info) != 0 || info.superframeSize <= 0 || info.frameSamples <= 0)
	{
		Atrac9ReleaseHandle(h);
		return NULL;
	}

	jsize len = (*env)->GetArrayLength(env, data);
	jbyte *in = (*env)->GetByteArrayElements(env, data, NULL);
	if(!in)
	{
		Atrac9ReleaseHandle(h);
		return NULL;
	}
	int superframes = len / info.superframeSize;
	size_t perFrame = (size_t)info.frameSamples * (size_t)info.channels;
	size_t total = (size_t)superframes * (size_t)info.framesInSuperframe * perFrame;
	short *pcm = (short *)malloc(total * sizeof(short));
	size_t written = 0;
	if(pcm)
	{
		for(int s = 0; s < superframes; s++)
		{
			const unsigned char *p = (const unsigned char *)in + (size_t)s * (size_t)info.superframeSize;
			for(int f = 0; f < info.framesInSuperframe; f++)
			{
				int used = 0;
				if(Atrac9Decode(h, p, pcm + written, &used) != 0 || used <= 0)
					goto done;
				p += used;
				written += perFrame;
			}
		}
	}
done:
	(*env)->ReleaseByteArrayElements(env, data, in, JNI_ABORT);
	Atrac9ReleaseHandle(h);
	if(!pcm)
		return NULL;
	jshortArray out = written ? (*env)->NewShortArray(env, (jsize)written) : NULL;
	if(out)
		(*env)->SetShortArrayRegion(env, out, 0, (jsize)written, pcm);
	free(pcm);
	return out;
}
