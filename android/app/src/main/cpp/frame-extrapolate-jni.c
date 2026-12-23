// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

/* Frame generation (stream/FrameGen.kt): GL_QCOM_frame_extrapolation, a feature of Qualcomm's own graphics driver that
 * predicts the next frame from the last two. Android has no Java binding for it. All calls need a current GL context. */

#include <jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <string.h>

typedef void (*ExtrapolateTex2D)(GLuint src1, GLuint src2, GLuint output, GLfloat scale_factor);

static ExtrapolateTex2D extrapolate_tex_2d = NULL;

JNIEXPORT jboolean JNICALL
Java_com_metallic_chiaki_stream_FrameExtrapolation_load(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	/* eglGetProcAddress can return a stub for a function the driver doesn't have: the extension list decides */
	const char *extensions = (const char *)glGetString(GL_EXTENSIONS);
	if(!extensions || !strstr(extensions, "GL_QCOM_frame_extrapolation"))
		return JNI_FALSE;
	extrapolate_tex_2d = (ExtrapolateTex2D)eglGetProcAddress("glExtrapolateTex2DQCOM");
	return extrapolate_tex_2d ? JNI_TRUE : JNI_FALSE;
}

/* output = the picture scale (0..1) of the way from newer to the one after it. All three textures: same size and format.
 * Returns the GL error, 0 = none, -1 = not loaded. */
JNIEXPORT jint JNICALL
Java_com_metallic_chiaki_stream_FrameExtrapolation_extrapolate(
	JNIEnv *env, jclass clazz, jint older, jint newer, jint output, jfloat scale)
{
	(void)env;
	(void)clazz;
	if(!extrapolate_tex_2d)
		return -1;
	/* an error left by earlier calls isn't this one's; bounded, a lost context reports errors forever */
	for(int i = 0; i < 8 && glGetError() != GL_NO_ERROR; i++);
	extrapolate_tex_2d((GLuint)older, (GLuint)newer, (GLuint)output, scale);
	return (jint)glGetError();
}

/* When frames really reach the screen (EGL_ANDROID_get_frame_timestamps), to see and undo a queue building up. */
static PFNEGLGETNEXTFRAMEIDANDROIDPROC get_next_frame_id = NULL;
static PFNEGLGETFRAMETIMESTAMPSANDROIDPROC get_frame_timestamps = NULL;

/* Turns it on for the surface being drawn to. False: this device doesn't tell. */
JNIEXPORT jboolean JNICALL
Java_com_metallic_chiaki_stream_FrameExtrapolation_trackScreenTimes(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	EGLDisplay display = eglGetCurrentDisplay();
	const char *extensions = eglQueryString(display, EGL_EXTENSIONS);
	if(!extensions || !strstr(extensions, "EGL_ANDROID_get_frame_timestamps"))
		return JNI_FALSE;
	get_next_frame_id = (PFNEGLGETNEXTFRAMEIDANDROIDPROC)eglGetProcAddress("eglGetNextFrameIdANDROID");
	get_frame_timestamps = (PFNEGLGETFRAMETIMESTAMPSANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampsANDROID");
	if(!get_next_frame_id || !get_frame_timestamps)
		return JNI_FALSE;
	return eglSurfaceAttrib(display, eglGetCurrentSurface(EGL_DRAW), EGL_TIMESTAMPS_ANDROID, EGL_TRUE) ? JNI_TRUE : JNI_FALSE;
}

/* The number of the frame about to be handed over, -1 = unknown. */
JNIEXPORT jlong JNICALL
Java_com_metallic_chiaki_stream_FrameExtrapolation_nextFrame(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	EGLuint64KHR id = 0;
	if(!get_next_frame_id || !get_next_frame_id(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW), &id))
		return -1;
	return (jlong)id;
}

/* When that frame came on screen, in System.nanoTime(); -1 = never (a newer one took its place) or unknown, -2 = not yet. */
JNIEXPORT jlong JNICALL
Java_com_metallic_chiaki_stream_FrameExtrapolation_shownAt(JNIEnv *env, jclass clazz, jlong frame)
{
	(void)env;
	(void)clazz;
	const EGLint what = EGL_DISPLAY_PRESENT_TIME_ANDROID;
	EGLnsecsANDROID at = EGL_TIMESTAMP_INVALID_ANDROID;
	if(!get_frame_timestamps || !get_frame_timestamps(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW),
			(EGLuint64KHR)frame, 1, &what, &at))
		return -1;
	return (jlong)at;
}
