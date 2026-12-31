/*
 * callpipe: carries a phone call's audio on Broadcom "capri" phones (Galaxy S II Plus,
 * Grand and relatives). Run as root by SmsMail (RootPipe.kt) for the length of one call.
 *
 * Android's own recorder can't hear a call on these phones, but the audio driver (CAPH)
 * has streams that lead straight into and out of the call:
 *   capture stream C2 with C2-MIX = 2   the caller's voice
 *   playback stream P2 with P2-MIX = 2  plays towards the caller
 * This phone's own microphone and earpiece are taken out of the call by selecting the
 * wired headset, which isn't plugged in (VC-SEL = 2 1).
 *
 * stdin:  16 kHz mono 16-bit PCM to play into the call.
 * stdout: "CALLPIPE", then packets of a 4-byte little-endian count of the 20 ms frames
 *         taken from stdin so far, followed by 20 ms (640 bytes) of the caller's voice.
 * Everything is put back when stdin closes, the call ends or a signal arrives.
 *
 * This is an executable. It is named lib*.so only because Android installs nothing else.
 */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <sound/asound.h>

#define RATE 16000
#define FRAME_BYTES 640          /* 20 ms */
#define CAPTURE_PERIOD 1280      /* the driver takes 1280 or 2560 */
#define CAPTURE_PERIODS 4
#define PLAY_PERIOD 2560         /* the DSP fetches 80 ms at a time */
#define PLAY_PERIODS 2           /* the driver takes exactly 2 */

static int ctl = -1;
static volatile sig_atomic_t stopping;
static volatile unsigned taken;  /* 20 ms frames read from stdin */

static void on_signal(int s) { (void)s; stopping = 1; }

/* ---- mixer controls, by name ---- */

static int ctl_io(const char *name, long *v, int n, int write_it) {
	struct snd_ctl_elem_value e;
	memset(&e, 0, sizeof e);
	e.id.iface = SNDRV_CTL_ELEM_IFACE_MIXER;
	strncpy((char *)e.id.name, name, sizeof e.id.name - 1);
	if (ioctl(ctl, SNDRV_CTL_IOCTL_ELEM_READ, &e)) return -1;
	if (!write_it) {
		for (int i = 0; i < n; i++) v[i] = e.value.integer.value[i];
		return 0;
	}
	for (int i = 0; i < n; i++) e.value.integer.value[i] = v[i];
	return ioctl(ctl, SNDRV_CTL_IOCTL_ELEM_WRITE, &e) < 0 ? -1 : 0;
}

static struct setting {
	const char *name;
	int n;
	long want[2], saved[2];
	int changed;
} settings[] = {
	{"C2-MIX", 1, {2, 0}, {3, 0}, 0},
	{"P2-MIX", 1, {2, 0}, {1, 0}, 0},
	{"VC-SEL", 2, {2, 1}, {1, 0}, 0},
};
#define NSETTINGS (int)(sizeof settings / sizeof settings[0])

static int is(const long *a, const long *b, int n) { return a[0] == b[0] && (n < 2 || a[1] == b[1]); }

/* Android sets the call's devices up again now and then, so this is repeated during the call. */
static int apply_settings(void) {
	int ok = 1;
	for (int i = 0; i < NSETTINGS; i++) {
		struct setting *s = &settings[i];
		long now[2] = {0, 0};
		if (ctl_io(s->name, now, s->n, 0)) { ok = 0; continue; }
		if (is(now, s->want, s->n)) continue;
		s->saved[0] = now[0]; s->saved[1] = now[1];
		s->changed = 1;
		if (ctl_io(s->name, s->want, s->n, 1)) ok = 0;
	}
	return ok;
}

static void restore_settings(void) {
	for (int i = NSETTINGS - 1; i >= 0; i--) {
		struct setting *s = &settings[i];
		long now[2] = {0, 0};
		/* Only undo our own value: Android may have picked another device since. */
		if (s->changed && !ctl_io(s->name, now, s->n, 0) && is(now, s->want, s->n))
			ctl_io(s->name, s->saved, s->n, 1);
	}
}

static int in_call(void) {
	long v = 0;
	return !ctl_io("CALL-MODE", &v, 1, 0) && v == 1;
}

/* ---- PCM streams ---- */

static void set_int(struct snd_pcm_hw_params *p, int n, unsigned v) {
	struct snd_interval *i = &p->intervals[n - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
	memset(i, 0, sizeof *i);
	i->min = i->max = v;
	i->integer = 1;
}

static void set_mask(struct snd_pcm_hw_params *p, int n, unsigned bit) {
	struct snd_mask *m = &p->masks[n - SNDRV_PCM_HW_PARAM_FIRST_MASK];
	memset(m, 0, sizeof *m);
	m->bits[bit >> 5] = 1u << (bit & 31);
}

static int open_stream(int capture, int sub, unsigned period, unsigned periods) {
	const char *path = capture ? "/dev/snd/pcmC0D0c" : "/dev/snd/pcmC0D0p";
	ioctl(ctl, SNDRV_CTL_IOCTL_PCM_PREFER_SUBDEVICE, &sub);
	int fd = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC);
	if (fd < 0) { fprintf(stderr, "open %s: %s\n", path, strerror(errno)); return -1; }
	struct snd_pcm_info info;
	memset(&info, 0, sizeof info);
	if (ioctl(fd, SNDRV_PCM_IOCTL_INFO, &info) || (int)info.subdevice != sub) {
		fprintf(stderr, "%s: stream %d is in use\n", path, sub);
		close(fd);
		return -1;
	}
	fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) & ~O_NONBLOCK);

	struct snd_pcm_hw_params hw;
	memset(&hw, 0, sizeof hw);
	for (int i = 0; i <= SNDRV_PCM_HW_PARAM_LAST_MASK - SNDRV_PCM_HW_PARAM_FIRST_MASK; i++)
		memset(&hw.masks[i], 0xff, sizeof hw.masks[i]);
	for (int i = 0; i <= SNDRV_PCM_HW_PARAM_LAST_INTERVAL - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL; i++)
		hw.intervals[i].max = ~0u;
	hw.rmask = ~0u;
	hw.info = ~0u;
	set_mask(&hw, SNDRV_PCM_HW_PARAM_ACCESS, SNDRV_PCM_ACCESS_RW_INTERLEAVED);
	set_mask(&hw, SNDRV_PCM_HW_PARAM_FORMAT, SNDRV_PCM_FORMAT_S16_LE);
	set_mask(&hw, SNDRV_PCM_HW_PARAM_SUBFORMAT, SNDRV_PCM_SUBFORMAT_STD);
	set_int(&hw, SNDRV_PCM_HW_PARAM_CHANNELS, 1);
	set_int(&hw, SNDRV_PCM_HW_PARAM_RATE, RATE);
	set_int(&hw, SNDRV_PCM_HW_PARAM_PERIOD_BYTES, period);
	set_int(&hw, SNDRV_PCM_HW_PARAM_PERIODS, periods);

	unsigned frames = period * periods / 2;
	struct snd_pcm_sw_params sw;
	memset(&sw, 0, sizeof sw);
	sw.period_step = 1;
	sw.avail_min = period / 2;
	sw.start_threshold = capture ? 1 : frames;
	sw.stop_threshold = frames;
	sw.boundary = frames;
	while (sw.boundary * 2 <= 0x7fffffffu - frames) sw.boundary *= 2;

	if (ioctl(fd, SNDRV_PCM_IOCTL_HW_PARAMS, &hw) || ioctl(fd, SNDRV_PCM_IOCTL_SW_PARAMS, &sw) ||
	    ioctl(fd, SNDRV_PCM_IOCTL_PREPARE)) {
		fprintf(stderr, "%s: %s\n", path, strerror(errno));
		close(fd);
		return -1;
	}
	return fd;
}

/* ---- the two directions ---- */

static int write_all(int fd, const void *data, size_t n) {
	const char *p = data;
	while (n) {
		ssize_t r = write(fd, p, n);
		if (r < 0 && errno == EINTR && !stopping) continue;
		if (r <= 0) return -1;
		p += r;
		n -= r;
	}
	return 0;
}

static long now_ms(void) {
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000L + t.tv_nsec / 1000000L;
}

/** Reads one frame from stdin until [deadline]; 1 = got it, 0 = it didn't come in time, -1 = closed. */
static int read_frame(char *buf, long deadline) {
	size_t got = 0;
	while (got < FRAME_BYTES) {
		long left = deadline - now_ms();
		struct pollfd p = {0, POLLIN, 0};
		/* A frame that has started is always finished, or the next one would be out of step. */
		int r = poll(&p, 1, got ? 200 : left > 0 ? (int)left : 0);
		if (stopping) return -1;
		if (r < 0 && errno == EINTR) continue;
		if (r == 0) {
			if (!got) return 0;
			continue;
		}
		ssize_t n = read(0, buf + got, FRAME_BYTES - got);
		if (n < 0 && errno == EINTR) continue;
		if (n <= 0) return -1;
		got += n;
	}
	return 1;
}

/* Always whole periods: with smaller writes the driver stops after its first buffer. */
static void *play_loop(void *arg) {
	int fd = *(int *)arg;
	char buf[PLAY_PERIOD];
	while (!stopping) {
		/* One period is still playing, so the next has to be ready within 80 ms. */
		long deadline = now_ms() + 55;
		for (int at = 0; at < PLAY_PERIOD; at += FRAME_BYTES) {
			int r = read_frame(buf + at, deadline);
			if (r < 0) { stopping = 1; return NULL; }
			if (r == 0) memset(buf + at, 0, FRAME_BYTES);
			else taken++;
		}
		struct snd_xferi x = {0, buf, PLAY_PERIOD / 2};
		while (!stopping && ioctl(fd, SNDRV_PCM_IOCTL_WRITEI_FRAMES, &x)) {
			if (errno == EINTR || stopping) continue;
			/* Ran dry: start over. The driver fills its buffer again before it plays. */
			if (errno != EPIPE || ioctl(fd, SNDRV_PCM_IOCTL_PREPARE)) {
				fprintf(stderr, "play: %s\n", strerror(errno));
				stopping = 1;
			}
		}
	}
	return NULL;
}

static void *watch_loop(void *arg) {
	int need_call = *(int *)arg, away = 0;
	for (int i = 1; !stopping; i++) {
		usleep(100 * 1000);
		if (i % 5) continue;
		apply_settings();
		away = in_call() ? 0 : away + 1;
		if (need_call && away >= 4) { /* the call has been over for 2 s */
			fprintf(stderr, "call ended\n");
			stopping = 1;
		}
	}
	return NULL;
}

static void capture_loop(int fd) {
	struct { unsigned taken; char pcm[FRAME_BYTES]; } packet;
	char buf[CAPTURE_PERIOD];
	int quiet = 0;
	ioctl(fd, SNDRV_PCM_IOCTL_START);
	while (!stopping) {
		struct pollfd p = {fd, POLLIN, 0};
		int r = poll(&p, 1, 500);
		if (stopping) break;
		if (r < 0 && errno == EINTR) continue;
		if (r == 0 && ++quiet == 6) { fprintf(stderr, "no audio from the call\n"); break; }
		if (r <= 0) continue;
		quiet = 0;
		struct snd_xferi x = {0, buf, CAPTURE_PERIOD / 2};
		if (ioctl(fd, SNDRV_PCM_IOCTL_READI_FRAMES, &x)) {
			if (errno == EINTR) continue;
			if (errno == EPIPE && !ioctl(fd, SNDRV_PCM_IOCTL_PREPARE)) {
				ioctl(fd, SNDRV_PCM_IOCTL_START);
				continue;
			}
			fprintf(stderr, "record: %s\n", strerror(errno));
			break;
		}
		for (int i = 0; i < CAPTURE_PERIOD; i += FRAME_BYTES) {
			packet.taken = taken;
			memcpy(packet.pcm, buf + i, FRAME_BYTES);
			if (write_all(1, &packet, sizeof packet)) { stopping = 1; break; }
		}
	}
	stopping = 1;
}

int main(int argc, char **argv) {
	/* "loop": a test without a call. Plays into the phone's own side, so it comes back on stdout. */
	int need_call = !(argc > 1 && !strcmp(argv[1], "loop"));
	if (!need_call) settings[1].want[0] = 1;

	struct sigaction sa;
	memset(&sa, 0, sizeof sa);
	sa.sa_handler = on_signal; /* no SA_RESTART: a signal must end blocking calls */
	sigaction(SIGTERM, &sa, NULL);
	sigaction(SIGINT, &sa, NULL);
	sigaction(SIGHUP, &sa, NULL);
	signal(SIGPIPE, SIG_IGN);

	ctl = open("/dev/snd/controlC0", O_RDWR | O_CLOEXEC);
	if (ctl < 0) { fprintf(stderr, "open mixer: %s\n", strerror(errno)); return 2; }
	for (int i = 0; i < 30 && !in_call() && !stopping; i++) usleep(100 * 1000);
	if (need_call && !in_call()) { fprintf(stderr, "no call\n"); return 3; }

	if (!apply_settings()) {
		fprintf(stderr, "this phone's audio driver has no call streams\n");
		restore_settings();
		return 4;
	}
	int rc = 5;
	int cap = open_stream(1, 1, CAPTURE_PERIOD, CAPTURE_PERIODS);
	int play = cap < 0 ? -1 : open_stream(0, 1, PLAY_PERIOD, PLAY_PERIODS);
	if (cap >= 0 && play >= 0 && !write_all(1, "CALLPIPE", 8)) {
		pthread_t player, watcher;
		pthread_create(&player, NULL, play_loop, &play);
		pthread_create(&watcher, NULL, watch_loop, &need_call);
		capture_loop(cap);
		ioctl(play, SNDRV_PCM_IOCTL_DROP); /* ends a blocked write */
		pthread_join(player, NULL);
		pthread_join(watcher, NULL);
		ioctl(cap, SNDRV_PCM_IOCTL_DROP);
		rc = 0;
	}
	if (cap >= 0) close(cap);
	if (play >= 0) close(play);
	restore_settings();
	return rc;
}
