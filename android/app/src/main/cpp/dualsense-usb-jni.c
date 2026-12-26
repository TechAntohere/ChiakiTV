// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
// A DualSense on a cable (dualsense/DualSenseUsb.kt). The app takes the whole pad over from Android: its reports come in
// here, and its sound card is driven directly, 4 channels at 48 kHz (1-2 speaker / headphones, 3-4 the haptic actuators).
// Android offers neither: Java has no isochronous transfers, and its own audio path only opens the first two channels.
//
// One thread owns every transfer. It hands them to the kernel and waits for whichever finishes next.

#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <linux/usbdevice_fs.h>

#define TAG "DualSenseUsb"
#define LOGI(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

#define FN(name) Java_com_metallic_chiaki_dualsense_DualSenseUsbNative_##name

// a packet a millisecond; 4 in a transfer, 4 transfers queued: 16 ms from here to the pad
#define PACKETS 4
#define OUT_URBS 4
#define MIC_URBS 4
#define HID_URBS 4
#define FRAMES_PER_PACKET 48
#define OUT_FRAME_BYTES 8
#define REPORT_SIZE 64
#define REPORTS 64

/** Stereo 48 kHz sound waiting to be sent. Plays once `prefill` frames are in (or nothing more came for a while), holds at
 *  most `cap`: anything older is dropped, late sound is worse than a gap. */
typedef struct
{
	int16_t *data;
	int size, start, count, prefill, cap;
	bool playing;
	int waited;
	// the console's clock and the pad's differ a little: a frame more or less now and then keeps the ring where it should be
	int low, transfers, trim;
	long long in, dropped, dry;
} ring_t;

enum { SPEAKER, VOICE, HAPTICS, RINGS };
enum { KIND_OUT, KIND_MIC, KIND_HID };

typedef struct
{
	int kind;
	uint8_t *buf;
	struct usbdevfs_urb *urb;
	bool flying;
} xfer_t;

typedef struct
{
	int fd;
	int out_ep, mic_ep, mic_size, hid_ep;
	pthread_t thread;
	bool threaded;
	atomic_bool running;
	pthread_mutex_t lock;
	pthread_cond_t cond;
	ring_t ring[RINGS];
	uint8_t reports[REPORTS][REPORT_SIZE];
	int report_start, report_count;
	// the stream's microphone and the party's read it, each at its own place (frames counted from the start)
	int16_t mic[4800];
	long long mic_in, mic_at[3];
	bool mic_on;
	xfer_t xfer[OUT_URBS + MIC_URBS + HID_URBS];
	int xfers;
	atomic_int flying;
	atomic_bool ended;
	// for the log
	long long out_done, out_err, mic_done, mic_err, hid_done, hid_err;
	int last_errno;
} pad_t;

static void ring_init(ring_t *r, int prefill_ms, int cap_ms)
{
	memset(r, 0, sizeof(*r));
	r->size = 48 * 400;
	r->data = calloc((size_t)r->size * 2, sizeof(int16_t));
	r->prefill = prefill_ms * 48;
	r->cap = cap_ms * 48;
}

static void ring_push(ring_t *r, const int16_t *pcm, int frames)
{
	if(!r->data) return;
	r->in += frames;
	for(int i = 0; i < frames; i++)
	{
		if(r->count == r->size) { r->start = (r->start + 1) % r->size; r->count--; r->dropped++; }
		int w = (r->start + r->count) % r->size;
		r->data[w * 2] = pcm[i * 2];
		r->data[w * 2 + 1] = pcm[i * 2 + 1];
		r->count++;
	}
	if(r->count > r->cap)
	{
		int cut = r->count - r->prefill;
		r->start = (r->start + cut) % r->size;
		r->count -= cut;
		r->dropped += cut;
	}
	r->waited = 0;
}

static int16_t clamp16(int v) { return (int16_t)(v > 32767 ? 32767 : v < -32768 ? -32768 : v); }

/** Adds `frames` of [r] into channels `at` and `at + 1` of the 4-channel buffer. */
static void ring_mix(ring_t *r, int16_t *quad, int frames, int at)
{
	if(r->count == 0) { if(r->playing) r->dry++; r->playing = false; r->waited = 0; return; }
	if(!r->playing)
	{
		// a sound shorter than the prefill still has to play
		r->waited += frames;
		if(r->count < r->prefill && r->waited < r->prefill + 480) return;
		r->playing = true;
		r->low = r->count; r->transfers = 0; r->trim = 0;
	}
	if(r->count < r->low) r->low = r->count;
	if(++r->transfers >= 125)   // half a second
	{
		r->trim = r->low > r->prefill + 240 ? 1 : r->low < r->prefill / 4 ? -1 : 0;
		r->low = r->count;
		r->transfers = 0;
	}
	int n = r->count < frames ? r->count : frames;
	for(int i = 0; i < n; i++)
	{
		int s = (r->start + i) % r->size;
		quad[i * 4 + at] = clamp16(quad[i * 4 + at] + r->data[s * 2]);
		quad[i * 4 + at + 1] = clamp16(quad[i * 4 + at + 1] + r->data[s * 2 + 1]);
	}
	// one frame skipped, or the last one kept to play again
	if(r->trim > 0 && r->count > n) n++;
	else if(r->trim < 0 && n > 1) n--;
	r->start = (r->start + n) % r->size;
	r->count -= n;
}

static void fill_out(pad_t *p, xfer_t *x)
{
	const int frames = PACKETS * FRAMES_PER_PACKET;
	memset(x->buf, 0, (size_t)frames * OUT_FRAME_BYTES);
	pthread_mutex_lock(&p->lock);
	ring_mix(&p->ring[SPEAKER], (int16_t *)x->buf, frames, 0);
	ring_mix(&p->ring[VOICE], (int16_t *)x->buf, frames, 0);
	ring_mix(&p->ring[HAPTICS], (int16_t *)x->buf, frames, 2);
	pthread_mutex_unlock(&p->lock);
}

static bool submit(pad_t *p, xfer_t *x)
{
	struct usbdevfs_urb *u = x->urb;
	u->usercontext = x;
	u->status = 0;
	u->actual_length = 0;
	u->error_count = 0;
	u->buffer = x->buf;
	if(x->kind == KIND_HID)
	{
		u->type = USBDEVFS_URB_TYPE_INTERRUPT;
		u->endpoint = (unsigned char)p->hid_ep;
		u->buffer_length = REPORT_SIZE;
	}
	else
	{
		int size = x->kind == KIND_OUT ? FRAMES_PER_PACKET * OUT_FRAME_BYTES : p->mic_size;
		u->type = USBDEVFS_URB_TYPE_ISO;
		u->flags = USBDEVFS_URB_ISO_ASAP;
		u->endpoint = (unsigned char)(x->kind == KIND_OUT ? p->out_ep : p->mic_ep);
		u->number_of_packets = PACKETS;
		u->buffer_length = size * PACKETS;
		for(int i = 0; i < PACKETS; i++)
		{
			u->iso_frame_desc[i].length = (unsigned)size;
			u->iso_frame_desc[i].actual_length = 0;
			u->iso_frame_desc[i].status = 0;
		}
	}
	if(ioctl(p->fd, USBDEVFS_SUBMITURB, u) != 0)
	{
		p->last_errno = errno;
		return false;
	}
	x->flying = true;
	atomic_fetch_add(&p->flying, 1);
	return true;
}

static void take_mic(pad_t *p, xfer_t *x)
{
	pthread_mutex_lock(&p->lock);
	const int cap = (int)(sizeof(p->mic) / sizeof(p->mic[0]));
	for(int i = 0; i < PACKETS; i++)
	{
		if(x->urb->iso_frame_desc[i].status != 0) continue;
		const int16_t *s = (const int16_t *)(x->buf + (size_t)i * p->mic_size);
		int frames = (int)x->urb->iso_frame_desc[i].actual_length / 4;
		for(int f = 0; f < frames; f++)
		{
			p->mic[p->mic_in++ % cap] = (int16_t)((s[f * 2] + s[f * 2 + 1]) / 2);
		}
	}
	pthread_cond_broadcast(&p->cond);
	pthread_mutex_unlock(&p->lock);
}

static void take_report(pad_t *p, xfer_t *x)
{
	if(x->urb->actual_length < REPORT_SIZE || x->buf[0] != 0x01) return;
	pthread_mutex_lock(&p->lock);
	if(p->report_count == REPORTS) { p->report_start = (p->report_start + 1) % REPORTS; p->report_count--; }
	memcpy(p->reports[(p->report_start + p->report_count++) % REPORTS], x->buf, REPORT_SIZE);
	pthread_cond_broadcast(&p->cond);
	pthread_mutex_unlock(&p->lock);
}

static void *run(void *arg)
{
	pad_t *p = arg;
	setpriority(PRIO_PROCESS, 0, -19);
	pthread_setname_np(pthread_self(), "DualSenseUsb");
	for(int i = 0; i < p->xfers; i++)
	{
		if(p->xfer[i].kind == KIND_MIC && !p->mic_on) continue;
		if(!submit(p, &p->xfer[i])) LOGI("transfer %d (kind %d) not taken: errno %d", i, p->xfer[i].kind, p->last_errno);
	}
	int failures = 0;
	while(atomic_load(&p->flying) > 0)
	{
		struct usbdevfs_urb *done = NULL;
		if(ioctl(p->fd, USBDEVFS_REAPURB, &done) != 0)
		{
			if(errno == EINTR) continue;
			// ENODEV: unplugged, and nothing left to hand back
			LOGI("waiting for transfers ended: errno %d", errno);
			p->last_errno = errno;
			break;
		}
		if(!done) continue;
		xfer_t *x = done->usercontext;
		x->flying = false;
		atomic_fetch_sub(&p->flying, 1);
		int status = done->status;
		bool ok = status == 0;
		if(x->kind == KIND_OUT) { if(ok) p->out_done++; else p->out_err++; }
		else if(x->kind == KIND_MIC) { if(ok) { p->mic_done++; take_mic(p, x); } else p->mic_err++; }
		else { if(ok) { p->hid_done++; take_report(p, x); } else p->hid_err++; }
		if(status == -ENODEV || status == -ESHUTDOWN) atomic_store(&p->running, false);
		if(!atomic_load(&p->running)) continue;
		failures = ok ? 0 : failures + 1;
		if(failures > 200) { LOGI("transfers keep failing: status %d", status); atomic_store(&p->running, false); continue; }
		if(x->kind == KIND_OUT) fill_out(p, x);
		if(!submit(p, x)) { LOGI("transfer (kind %d) not taken again: errno %d", x->kind, p->last_errno); if(p->last_errno == ENODEV) atomic_store(&p->running, false); }
	}
	atomic_store(&p->running, false);
	atomic_store(&p->ended, true);
	pthread_mutex_lock(&p->lock);
	pthread_cond_broadcast(&p->cond);
	pthread_mutex_unlock(&p->lock);
	LOGI("ended: sound %lld (%lld failed), mic %lld (%lld), reports %lld (%lld); speaker in %lld dropped %lld dry %lld; haptics in %lld dropped %lld dry %lld",
		p->out_done, p->out_err, p->mic_done, p->mic_err, p->hid_done, p->hid_err,
		p->ring[SPEAKER].in, p->ring[SPEAKER].dropped, p->ring[SPEAKER].dry, p->ring[HAPTICS].in, p->ring[HAPTICS].dropped, p->ring[HAPTICS].dry);
	return NULL;
}

static void add_xfers(pad_t *p, int kind, int n, size_t bytes, int packets)
{
	for(int i = 0; i < n; i++)
	{
		xfer_t *x = &p->xfer[p->xfers++];
		x->kind = kind;
		x->buf = calloc(1, bytes);
		x->urb = calloc(1, sizeof(struct usbdevfs_urb) + (size_t)packets * sizeof(struct usbdevfs_iso_packet_desc));
	}
}

static void destroy(pad_t *p)
{
	for(int i = 0; i < p->xfers; i++) { free(p->xfer[i].buf); free(p->xfer[i].urb); }
	for(int i = 0; i < RINGS; i++) free(p->ring[i].data);
	pthread_cond_destroy(&p->cond);
	pthread_mutex_destroy(&p->lock);
	free(p);
}

/** The interfaces are claimed and switched to their sound settings already. outEp / micEp 0 = without it. */
JNIEXPORT jlong JNICALL FN(start)(JNIEnv *env, jclass cls, jint fd, jint hidEp, jint outEp, jint micEp, jint micSize, jint hapticsMs)
{
	pad_t *p = calloc(1, sizeof(pad_t));
	if(!p) return 0;
	p->fd = fd; p->hid_ep = hidEp; p->out_ep = outEp; p->mic_ep = micEp; p->mic_size = micSize;
	p->mic_on = micEp != 0 && micSize > 0;
	pthread_mutex_init(&p->lock, NULL);
	pthread_condattr_t ca;
	pthread_condattr_init(&ca);
	pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
	pthread_cond_init(&p->cond, &ca);
	pthread_condattr_destroy(&ca);
	ring_init(&p->ring[SPEAKER], 30, 120);
	ring_init(&p->ring[VOICE], 40, 160);
	ring_init(&p->ring[HAPTICS], hapticsMs, hapticsMs + 60);
	add_xfers(p, KIND_HID, HID_URBS, REPORT_SIZE, 0);
	if(outEp) add_xfers(p, KIND_OUT, OUT_URBS, PACKETS * FRAMES_PER_PACKET * OUT_FRAME_BYTES, PACKETS);
	if(p->mic_on) add_xfers(p, KIND_MIC, MIC_URBS, (size_t)micSize * PACKETS, PACKETS);
	atomic_store(&p->running, true);
	if(pthread_create(&p->thread, NULL, run, p) != 0) { destroy(p); return 0; }
	p->threaded = true;
	return (jlong)(intptr_t)p;
}

/** Ends every transfer and wakes the readers. The pad's memory stays until [free]: a reader may still be inside. */
JNIEXPORT void JNICALL FN(stop)(JNIEnv *env, jclass cls, jlong h)
{
	pad_t *p = (pad_t *)(intptr_t)h;
	if(!p || !p->threaded) return;
	atomic_store(&p->running, false);
	// one handed over right as this ran is taken back on the next round
	for(int round = 0; round < 50 && atomic_load(&p->flying) > 0 && !atomic_load(&p->ended); round++)
	{
		for(int i = 0; i < p->xfers; i++) ioctl(p->fd, USBDEVFS_DISCARDURB, p->xfer[i].urb);
		struct timespec t = { 0, 2000000 };
		nanosleep(&t, NULL);
	}
	pthread_join(p->thread, NULL);
	p->threaded = false;
}

JNIEXPORT void JNICALL FN(free)(JNIEnv *env, jclass cls, jlong h)
{
	pad_t *p = (pad_t *)(intptr_t)h;
	if(p && !p->threaded) destroy(p);
}

/** Stereo 16-bit 48 kHz for ring 0 speaker / headphones, 1 party voice (mixed with it), 2 haptics. */
JNIEXPORT void JNICALL FN(play)(JNIEnv *env, jclass cls, jlong h, jint ring, jshortArray pcm, jint frames)
{
	pad_t *p = (pad_t *)(intptr_t)h;
	if(!p || ring < 0 || ring >= RINGS || frames <= 0 || (*env)->GetArrayLength(env, pcm) < frames * 2) return;
	jshort *s = (*env)->GetShortArrayElements(env, pcm, NULL);
	if(!s) return;
	pthread_mutex_lock(&p->lock);
	ring_push(&p->ring[ring], s, frames);
	pthread_mutex_unlock(&p->lock);
	(*env)->ReleaseShortArrayElements(env, pcm, s, JNI_ABORT);
}

static void deadline(struct timespec *t, int ms)
{
	clock_gettime(CLOCK_MONOTONIC, t);
	t->tv_nsec += (long)ms * 1000000L;
	t->tv_sec += t->tv_nsec / 1000000000L;
	t->tv_nsec %= 1000000000L;
}

/** The next input report: 1 filled in, 0 none within [ms], -1 the pad is gone or stopped. */
JNIEXPORT jint JNICALL FN(read)(JNIEnv *env, jclass cls, jlong h, jbyteArray out, jint ms)
{
	pad_t *p = (pad_t *)(intptr_t)h;
	if(!p) return -1;
	uint8_t r[REPORT_SIZE];
	struct timespec t;
	deadline(&t, ms);
	pthread_mutex_lock(&p->lock);
	while(p->report_count == 0 && atomic_load(&p->running))
		if(pthread_cond_timedwait(&p->cond, &p->lock, &t) == ETIMEDOUT) break;
	int got = p->report_count > 0;
	if(got)
	{
		memcpy(r, p->reports[p->report_start], REPORT_SIZE);
		p->report_start = (p->report_start + 1) % REPORTS;
		p->report_count--;
	}
	pthread_mutex_unlock(&p->lock);
	if(got) { (*env)->SetByteArrayRegion(env, out, 0, REPORT_SIZE, (jbyte *)r); return 1; }
	return atomic_load(&p->running) ? 0 : -1;
}

/** Mono 48 kHz from the pad's microphone for [reader] (0 the stream, 1 the party, 2 Debug's playback): waits until [out] is full; the samples
 *  read, 0 on a timeout, -1 gone. A reader more than 50 ms behind goes on from now. */
JNIEXPORT jint JNICALL FN(readMic)(JNIEnv *env, jclass cls, jlong h, jint reader, jshortArray out, jint ms)
{
	pad_t *p = (pad_t *)(intptr_t)h;
	if(!p || !p->mic_on || reader < 0 || reader > 2) return -1;
	int n = (*env)->GetArrayLength(env, out);
	const int cap = (int)(sizeof(p->mic) / sizeof(p->mic[0]));
	if(n > 1920) return -1;
	jshort *s = (*env)->GetShortArrayElements(env, out, NULL);
	if(!s) return -1;
	struct timespec t;
	deadline(&t, ms);
	pthread_mutex_lock(&p->lock);
	if(p->mic_in - p->mic_at[reader] > 2400) p->mic_at[reader] = p->mic_in - (p->mic_in < n ? p->mic_in : n);
	while(p->mic_in - p->mic_at[reader] < n && atomic_load(&p->running))
		if(pthread_cond_timedwait(&p->cond, &p->lock, &t) == ETIMEDOUT) break;
	int got = p->mic_in - p->mic_at[reader] >= n ? n : 0;
	for(int i = 0; i < got; i++) s[i] = p->mic[(p->mic_at[reader] + i) % cap];
	p->mic_at[reader] += got;
	pthread_mutex_unlock(&p->lock);
	(*env)->ReleaseShortArrayElements(env, out, s, 0);
	return got ? got : atomic_load(&p->running) ? 0 : -1;
}

/** Lets go of interface [iface] (it goes back to its silent setting). Every one first, then [giveBack]: Android's sound
 *  driver takes the pad's three sound interfaces in one go. */
JNIEXPORT void JNICALL FN(letGo)(JNIEnv *env, jclass cls, jint fd, jint iface)
{
	unsigned int i = (unsigned int)iface;
	ioctl(fd, USBDEVFS_RELEASEINTERFACE, &i);
}

/** Android's own driver back on interface [iface] (Java only takes it away). 0, or the error. */
JNIEXPORT jint JNICALL FN(giveBack)(JNIEnv *env, jclass cls, jint fd, jint iface)
{
	struct usbdevfs_ioctl c = { .ifno = iface, .ioctl_code = USBDEVFS_CONNECT, .data = NULL };
	return ioctl(fd, USBDEVFS_IOCTL, &c) < 0 ? errno : 0;
}
