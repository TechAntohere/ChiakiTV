// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include <jni.h>
#include <stdint.h>

#include <opus.h>

JNIEXPORT jlong JNICALL
Java_com_metallic_chiaki_lib_OpusEncoderNative_create(
	JNIEnv *env, jclass clazz, jint sample_rate, jint channels)
{
	(void)env;
	(void)clazz;
	int error = OPUS_OK;
	OpusEncoder *encoder = opus_encoder_create(
		sample_rate, channels, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error);
	if(!encoder || error != OPUS_OK)
		return 0;

	/* DualSense consumes one fixed 200-byte packet every 10 ms. */
	opus_encoder_ctl(encoder, OPUS_SET_BITRATE(160000));
	opus_encoder_ctl(encoder, OPUS_SET_VBR(0));
	opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(0));
	// 0 like Sony's own encoder: the controller decodes every complexity the same, and at these fixed 200-byte frames
	// 10 bought no audible quality while costing CPU on every 10.667 ms frame (a late encode = a missed slot).
	opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(0));
	opus_encoder_ctl(encoder, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
	return (jlong)(intptr_t)encoder;
}

JNIEXPORT void JNICALL
Java_com_metallic_chiaki_lib_OpusEncoderNative_destroy(
	JNIEnv *env, jclass clazz, jlong handle)
{
	(void)env;
	(void)clazz;
	if(handle)
		opus_encoder_destroy((OpusEncoder *)(intptr_t)handle);
}

JNIEXPORT jint JNICALL
Java_com_metallic_chiaki_lib_OpusEncoderNative_encode(
	JNIEnv *env, jclass clazz, jlong handle,
	jshortArray pcm_buf, jint pcm_offset, jint frame_size,
	jbyteArray out_buf, jint out_offset, jint max_bytes)
{
	(void)clazz;
	if(!handle || !pcm_buf || !out_buf || pcm_offset < 0 || out_offset < 0 ||
		frame_size <= 0 || max_bytes <= 0)
		return OPUS_BAD_ARG;

	jsize pcm_len = (*env)->GetArrayLength(env, pcm_buf);
	jsize out_len = (*env)->GetArrayLength(env, out_buf);
	if(pcm_offset >= pcm_len || out_offset > out_len || max_bytes > out_len - out_offset)
		return OPUS_BAD_ARG;

	jshort *pcm = (*env)->GetPrimitiveArrayCritical(env, pcm_buf, NULL);
	if(!pcm)
		return OPUS_ALLOC_FAIL;
	jbyte *out = (*env)->GetPrimitiveArrayCritical(env, out_buf, NULL);
	if(!out)
	{
		(*env)->ReleasePrimitiveArrayCritical(env, pcm_buf, pcm, JNI_ABORT);
		return OPUS_ALLOC_FAIL;
	}

	int result = opus_encode((OpusEncoder *)(intptr_t)handle,
		(const opus_int16 *)pcm + pcm_offset, frame_size,
		(unsigned char *)out + out_offset, max_bytes);

	(*env)->ReleasePrimitiveArrayCritical(env, out_buf, out, 0);
	(*env)->ReleasePrimitiveArrayCritical(env, pcm_buf, pcm, JNI_ABORT);
	return result;
}

JNIEXPORT void JNICALL
Java_com_metallic_chiaki_lib_OpusEncoderNative_reset(
	JNIEnv *env, jclass clazz, jlong handle)
{
	(void)env;
	(void)clazz;
	if(handle)
		opus_encoder_ctl((OpusEncoder *)(intptr_t)handle, OPUS_RESET_STATE);
}
