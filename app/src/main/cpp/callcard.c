/*
 * A sound card for Linphone that isn't one: what Linphone plays goes to SmsMail, and what
 * SmsMail gives it is what Linphone records. That joins a Linphone call to the SIM's call
 * without a microphone or speaker in between (LinphoneCard.kt).
 *
 * 16 kHz, mono, 16-bit PCM.
 */
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <mediastreamer2/msfilter.h>
#include <mediastreamer2/mssndcard.h>

#define RATE 16000
#define TICK_BYTES (RATE / 100 * 2)      /* Linphone's clock ticks every 10 ms */
#define RING_BYTES (RATE * 2)            /* 1 s */
#define MAX_WAITING (RATE / 1000 * 2 * 160) /* older audio than this is dropped, to keep the delay low */

struct ring {
	pthread_mutex_t lock;
	pthread_cond_t more;
	unsigned char data[RING_BYTES];
	int start, len;
};

static struct ring to_linphone = {PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, {0}, 0, 0};
static struct ring from_linphone = {PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, {0}, 0, 0};

static void ring_put(struct ring *r, const unsigned char *p, int n) {
	if (n > MAX_WAITING) { p += n - MAX_WAITING; n = MAX_WAITING; }
	pthread_mutex_lock(&r->lock);
	int extra = r->len + n - MAX_WAITING;
	if (extra > 0) { r->start = (r->start + extra) % RING_BYTES; r->len -= extra; }
	int at = (r->start + r->len) % RING_BYTES;
	int first = n < RING_BYTES - at ? n : RING_BYTES - at;
	memcpy(r->data + at, p, first);
	memcpy(r->data, p + first, n - first);
	r->len += n;
	pthread_cond_signal(&r->more);
	pthread_mutex_unlock(&r->lock);
}

/** Takes exactly [n] bytes, waiting up to [wait_ms] for them; 0 if they didn't come. */
static int ring_take(struct ring *r, unsigned char *p, int n, int wait_ms) {
	struct timespec until;
	clock_gettime(CLOCK_REALTIME, &until);
	until.tv_nsec += (wait_ms % 1000) * 1000000L;
	until.tv_sec += wait_ms / 1000 + until.tv_nsec / 1000000000L;
	until.tv_nsec %= 1000000000L;
	pthread_mutex_lock(&r->lock);
	while (r->len < n && wait_ms > 0)
		if (pthread_cond_timedwait(&r->more, &r->lock, &until)) break;
	int ok = r->len >= n;
	if (ok) {
		int first = n < RING_BYTES - r->start ? n : RING_BYTES - r->start;
		memcpy(p, r->data + r->start, first);
		memcpy(p + first, r->data, n - first);
		r->start = (r->start + n) % RING_BYTES;
		r->len -= n;
	}
	pthread_mutex_unlock(&r->lock);
	return ok ? n : 0;
}

static void ring_clear(struct ring *r) {
	pthread_mutex_lock(&r->lock);
	r->start = r->len = 0;
	pthread_mutex_unlock(&r->lock);
}

/* ---- Linphone's side ---- */

static int get_rate(MSFilter *f, void *arg) { (void)f; *(int *)arg = RATE; return 0; }
static int set_rate(MSFilter *f, void *arg) { (void)f; return *(int *)arg == RATE ? 0 : -1; }
static int get_channels(MSFilter *f, void *arg) { (void)f; *(int *)arg = 1; return 0; }
static int set_channels(MSFilter *f, void *arg) { (void)f; return *(int *)arg == 1 ? 0 : -1; }

static MSFilterMethod methods[] = {
	{MS_FILTER_GET_SAMPLE_RATE, get_rate},
	{MS_FILTER_SET_SAMPLE_RATE, set_rate},
	{MS_FILTER_GET_NCHANNELS, get_channels},
	{MS_FILTER_SET_NCHANNELS, set_channels},
	{0, NULL},
};

/* Silence when nothing came, so the other side always gets a steady stream. */
static void read_process(MSFilter *f) {
	mblk_t *m = allocb(TICK_BYTES, 0);
	if (!ring_take(&to_linphone, m->b_wptr, TICK_BYTES, 0)) memset(m->b_wptr, 0, TICK_BYTES);
	m->b_wptr += TICK_BYTES;
	ms_queue_put(f->outputs[0], m);
}

static void write_process(MSFilter *f) {
	mblk_t *m;
	while ((m = ms_queue_get(f->inputs[0])) != NULL) {
		for (mblk_t *b = m; b; b = b->b_cont)
			if (b->b_wptr > b->b_rptr) ring_put(&from_linphone, b->b_rptr, (int)(b->b_wptr - b->b_rptr));
		freemsg(m);
	}
}

static MSFilterDesc read_desc = {
	.id = MS_FILTER_PLUGIN_ID, .name = "SmsMailCallRead", .text = "The caller, from SmsMail",
	.category = MS_FILTER_OTHER, .ninputs = 0, .noutputs = 1, .process = read_process, .methods = methods,
};
static MSFilterDesc write_desc = {
	.id = MS_FILTER_PLUGIN_ID, .name = "SmsMailCallWrite", .text = "To the caller, through SmsMail",
	.category = MS_FILTER_OTHER, .ninputs = 1, .noutputs = 0, .process = write_process, .methods = methods,
};

static MSFilter *create_reader(MSSndCard *c) {
	return ms_factory_create_filter_from_desc(ms_snd_card_get_factory(c), &read_desc);
}
static MSFilter *create_writer(MSSndCard *c) {
	return ms_factory_create_filter_from_desc(ms_snd_card_get_factory(c), &write_desc);
}

static void detect(MSSndCardManager *m);

static MSSndCardDesc card_desc = {
	.driver_type = "SmsMail", .detect = detect, .create_reader = create_reader, .create_writer = create_writer,
};

static void detect(MSSndCardManager *m) {
	MSSndCard *c = ms_snd_card_new_with_name(&card_desc, "SIM call");
	/* "Built-in echo canceller": there's no echo between the two calls to cancel. */
	c->capabilities = MS_SND_CARD_CAP_CAPTURE | MS_SND_CARD_CAP_PLAYBACK | MS_SND_CARD_CAP_BUILTIN_ECHO_CANCELLER;
	c->device_type = MS_SND_CARD_DEVICE_TYPE_TELEPHONY;
	c->preferred_sample_rate = RATE;
	c->latency = 0;
	ms_snd_card_manager_add_card(m, c);
}

/*
 * Linphone's encryption reads /dev/random as soon as it loads. On old kernels (before 5.6)
 * that waits until the phone has gathered new randomness, which with the screen off can
 * take forever. /dev/urandom is the same generator without the wait; Android seeds it at
 * every start. This library is loaded first and brings Linphone's along (LinphoneCard.load),
 * so their calls to fopen come here.
 */
__attribute__((visibility("default"))) FILE *fopen(const char *path, const char *mode) {
	static FILE *(*real)(const char *, const char *);
	if (!real) real = (FILE * (*)(const char *, const char *)) dlsym(RTLD_NEXT, "fopen");
	if (!real) return NULL;
	return real(path && !strcmp(path, "/dev/random") ? "/dev/urandom" : path, mode);
}

/* ---- SmsMail's side ---- */

JNIEXPORT jboolean JNICALL Java_app_smsmail_LinphoneCard_register(JNIEnv *env, jclass cls, jlong factory) {
	(void)env; (void)cls;
	MSSndCardManager *m = ms_factory_get_snd_card_manager((MSFactory *)(intptr_t)factory);
	if (!m) return JNI_FALSE;
	ms_snd_card_manager_register_desc(m, &card_desc);
	return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_app_smsmail_LinphoneCard_put(JNIEnv *env, jclass cls, jbyteArray pcm) {
	(void)cls;
	jsize n = (*env)->GetArrayLength(env, pcm);
	jbyte *p = (*env)->GetByteArrayElements(env, pcm, NULL);
	if (!p) return;
	ring_put(&to_linphone, (unsigned char *)p, n);
	(*env)->ReleaseByteArrayElements(env, pcm, p, JNI_ABORT);
}

JNIEXPORT jboolean JNICALL Java_app_smsmail_LinphoneCard_take(JNIEnv *env, jclass cls, jbyteArray pcm, jint wait_ms) {
	(void)cls;
	unsigned char buf[4096];
	jsize n = (*env)->GetArrayLength(env, pcm);
	if (n > (jsize)sizeof buf || !ring_take(&from_linphone, buf, n, wait_ms)) return JNI_FALSE;
	(*env)->SetByteArrayRegion(env, pcm, 0, n, (jbyte *)buf);
	return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_app_smsmail_LinphoneCard_clear(JNIEnv *env, jclass cls) {
	(void)env; (void)cls;
	ring_clear(&to_linphone);
	ring_clear(&from_linphone);
}
