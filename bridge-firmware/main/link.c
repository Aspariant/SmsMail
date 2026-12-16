// The encrypted connection to the receiver phone, byte-compatible with the
// app's SecureChannel (PairLink.kt), with the bridge as the "sender" side:
//
//   receiver -> bridge  : "SMB1" + nonceR(32)
//   bridge   -> receiver: nonceS(32) + HMAC(K, "S", nonceR, nonceS)
//   receiver -> bridge  : HMAC(K, "R", nonceR, nonceS)
//   keys: r2s = HMAC(K, "r2s", nr, ns), s2r = HMAC(K, "s2r", nr, ns)
//   frames: 4-byte big-endian length, AES-256-GCM(type + payload), nonce =
//   per-direction counter. Type 1 = JSON, type 2 = 16 kHz mono PCM, 20 ms.
//
// K comes from the same pairing code as the SIM phone. Only the magic ("SMB1"
// instead of "SMP1") and the ports differ, so the receiver can keep one
// connection to the SIM phone (texts) and one to the bridge (calls).
//
// Discovery: UDP "SMB1?" + challenge(16) -> "SMB1!" + TCP port (2, BE) +
// first 16 bytes of HMAC(K, "beacon", challenge).
//
// Call audio goes over UDP (port 8769), not the TCP link: the bridge's radio
// is shared with Bluetooth, so during a call Wi-Fi drops packets, and TCP
// turns each loss into a stall of a second or more. Over UDP a lost packet is
// just 40 ms of missing sound.
//   keys: ar2s = HMAC(K, "ar2s", nr, ns), as2r = HMAC(K, "as2r", nr, ns)
//   packet: 'A' + seq(4, BE) + AES-256-GCM(kind + stamp(4, BE) + pcm), the
//   nonce being seq as the per-direction counter. A seq not above the last one
//   is dropped (replays, stragglers). kind 1 = audio (40 ms, 16 kHz), 2 =
//   hello (no pcm, answered with a hello: tells the bridge where to send and
//   the receiver that UDP works), 3 = echo of the receiver's own audio (test).
//   stamp: the sender's millisecond clock, echoed back unchanged in kind 3.
// Until the receiver's first packet arrives, audio falls back to the TCP link.
#include "bridge.h"
#include "crypto.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/stream_buffer.h"
#include "freertos/task.h"
#include "lwip/inet.h"
#include "lwip/sockets.h"

static const char *TAG = "link";

static const uint8_t MAGIC[4] = { 'S', 'M', 'B', '1' };
static const uint8_t ASK[5] = { 'S', 'M', 'B', '1', '?' };
static const uint8_t ANSWER[5] = { 'S', 'M', 'B', '1', '!' };

#define TYPE_JSON    1
#define TYPE_AUDIO   2
#define TYPE_FIRMWARE 3             // a piece of a firmware update (ota.c)
#define FRAME_BYTES  640            // 20 ms of 16 kHz mono 16-bit
#define MAX_IN       (16 * 1024)    // the receiver only sends commands and audio
#define SILENCE_MS   35000          // the receiver pings every 10 s
// How long one send may wait. During a call Bluetooth takes much of the shared
// radio's time, and with a weak signal Wi-Fi can stall for several seconds:
// ride that out (audio is dropped meanwhile) rather than dropping the link.
#define SEND_WAIT_MS 25000
#define HANDSHAKE_MS 5000

#define KIND_AUDIO   1
#define KIND_HELLO   2
#define KIND_ECHO    3
#define UDP_PCM      1280           // 40 ms of 16 kHz mono 16-bit
#define UDP_HDR      5              // 'A' + seq
#define UDP_PLAIN    (1 + 4 + UDP_PCM)
#define UDP_MAX      (UDP_HDR + UDP_PLAIN + 16)

typedef struct {
    int fd;
    gcm_key_t tx, rx;
    uint64_t txc, rxc;
    char peer[16];
    struct in_addr ip;
    // UDP call audio
    gcm_key_t utx, urx;
    uint32_t utxc, urx_last;
    bool urx_any;
} chan_t;

static chan_t s_ch = { .fd = -1 };
static SemaphoreHandle_t s_umx;     // guards the UDP keys, counter and address
static int s_ufd = -1;
static struct sockaddr_in s_uaddr;  // where the receiver gets its audio
static volatile bool s_uaddr_ok, s_echo;
static volatile uint32_t s_urx, s_ulost, s_ulate, s_utx, s_utxfail;
static TaskHandle_t s_atx;
static SemaphoreHandle_t s_txmx;    // guards s_ch.fd, tx key and counter for senders
static volatile bool s_up, s_broken, s_drop;
static int64_t s_last_rx;
static QueueHandle_t s_jq;          // char* JSON messages waiting to go out
static TaskHandle_t s_txt;
static StreamBufferHandle_t s_down; // call audio towards the receiver (writer: Bluetooth)
static StreamBufferHandle_t s_upb;  // call audio from the receiver (reader: Bluetooth)

static void set_timeouts(int fd, int ms)
{
    struct timeval tv = { .tv_sec = ms / 1000, .tv_usec = (ms % 1000) * 1000 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}

static bool recv_all(int fd, void *buf, size_t n)
{
    uint8_t *p = buf;
    while (n) {
        int r = recv(fd, p, n, 0);
        if (r <= 0) return false;
        p += r;
        n -= r;
    }
    return true;
}

static bool send_all(int fd, const void *buf, size_t n)
{
    const uint8_t *p = buf;
    while (n) {
        int r = send(fd, p, n, 0);
        if (r <= 0) return false;
        p += r;
        n -= r;
    }
    return true;
}

static bool handshake(int fd, chan_t *c)
{
    uint8_t k[32];
    if (!cfg_secret(k)) {
        ESP_LOGW(TAG, "a phone tried to connect, but no pairing code is set (use 'code')");
        return false;
    }
    bool ok = false;
    uint8_t hello[36], ns[32], msg[64], mac_r[32], want[32], r2s[32], s2r[32], ar2s[32], as2r[32];
    if (!recv_all(fd, hello, sizeof(hello))) goto out;
    if (memcmp(hello, MAGIC, 4) != 0) {
        ESP_LOGW(TAG, "rejected a connection that isn't an SmsMail receiver");
        goto out;
    }
    const uint8_t *nr = hello + 4;
    random_bytes(ns, sizeof(ns));
    part_t ps[3] = { PART_STR("S"), PART(nr, 32), PART(ns, 32) };
    memcpy(msg, ns, 32);
    sm_hmac(k, 32, ps, 3, msg + 32);
    if (!send_all(fd, msg, sizeof(msg))) goto out;
    if (!recv_all(fd, mac_r, sizeof(mac_r))) goto out;
    ps[0] = PART_STR("R");
    sm_hmac(k, 32, ps, 3, want);
    if (!same_bytes(mac_r, want, 32)) {
        ESP_LOGW(TAG, "rejected a receiver with a different pairing code");
        goto out;
    }
    ps[0] = PART_STR("r2s");
    sm_hmac(k, 32, ps, 3, r2s);
    ps[0] = PART_STR("s2r");
    sm_hmac(k, 32, ps, 3, s2r);
    ps[0] = PART_STR("ar2s");
    sm_hmac(k, 32, ps, 3, ar2s);
    ps[0] = PART_STR("as2r");
    sm_hmac(k, 32, ps, 3, as2r);
    ok = gcm_key_set(&c->tx, s2r) && gcm_key_set(&c->rx, r2s) &&
         gcm_key_set(&c->utx, as2r) && gcm_key_set(&c->urx, ar2s);
    c->txc = c->rxc = 0;
out:
    memset(k, 0, sizeof(k));
    memset(r2s, 0, sizeof(r2s));
    memset(s2r, 0, sizeof(s2r));
    memset(ar2s, 0, sizeof(ar2s));
    memset(as2r, 0, sizeof(as2r));
    return ok;
}

static bool chan_send(uint8_t type, const uint8_t *data, size_t len)
{
    static uint8_t plain_s[1 + FRAME_BYTES], wire_s[4 + 1 + FRAME_BYTES + 16];
    bool small = len <= FRAME_BYTES;
    uint8_t *plain = small ? plain_s : malloc(len + 1);
    uint8_t *wire = small ? wire_s : malloc(len + 21);
    bool ok = plain && wire;
    if (ok) {
        plain[0] = type;
        memcpy(plain + 1, data, len);
        uint32_t sealed = len + 1 + 16;
        wire[0] = sealed >> 24;
        wire[1] = sealed >> 16;
        wire[2] = sealed >> 8;
        wire[3] = sealed;
        xSemaphoreTake(s_txmx, portMAX_DELAY);
        ok = s_ch.fd >= 0 && gcm_seal(&s_ch.tx, s_ch.txc++, plain, len + 1, wire + 4) &&
             send_all(s_ch.fd, wire, 4 + sealed);
        xSemaphoreGive(s_txmx);
    }
    if (!small) {
        free(plain);
        free(wire);
    }
    if (!ok) s_broken = true;
    return ok;
}

static const char *s_drop_why;      // why the receiver link last closed, for 'status'
static int64_t s_drop_at;
static int s_drops;

static void close_link(const char *why)
{
    if (s_ch.fd < 0) return;
    s_drop_why = why;
    s_drop_at = now_ms();
    s_drops++;
    bool was_up = s_up;
    s_up = false;
    xSemaphoreTake(s_txmx, portMAX_DELAY);
    shutdown(s_ch.fd, SHUT_RDWR);
    close(s_ch.fd);
    s_ch.fd = -1;
    gcm_key_clear(&s_ch.tx);
    gcm_key_clear(&s_ch.rx);
    xSemaphoreGive(s_txmx);
    xSemaphoreTake(s_umx, portMAX_DELAY);
    gcm_key_clear(&s_ch.utx);
    gcm_key_clear(&s_ch.urx);
    s_uaddr_ok = false;
    s_echo = false;
    xSemaphoreGive(s_umx);
    ESP_LOGI(TAG, "receiver %s disconnected (%s)", s_ch.peer, why);
    ota_link_down();
    if (was_up) calls_on_link_down();
}

static bool read_frame(void)
{
    static uint8_t in_s[1024], out_s[1024];
    uint8_t hdr[4];
    if (!recv_all(s_ch.fd, hdr, 4)) return false;
    uint32_t n = ((uint32_t)hdr[0] << 24) | (hdr[1] << 16) | (hdr[2] << 8) | hdr[3];
    if (n < 17 || n > MAX_IN) return false;
    uint8_t *in = n <= sizeof(in_s) ? in_s : malloc(n);
    uint8_t *out = n <= sizeof(out_s) ? out_s : malloc(n);
    bool ok = in && out && recv_all(s_ch.fd, in, n) && gcm_open(&s_ch.rx, s_ch.rxc++, in, n, out);
    if (ok) {
        s_last_rx = now_ms();
        const uint8_t *payload = out + 1;
        size_t plen = n - 17;
        if (out[0] == TYPE_JSON) {
            calls_on_json((const char *)payload, plen);
        } else if (out[0] == TYPE_FIRMWARE) {
            ota_chunk(payload, plen);
        } else if (out[0] == TYPE_AUDIO && plen % 2 == 0) {
            // More than the buffer holds means the call side is behind: drop.
            if (xStreamBufferSpacesAvailable(s_upb) >= plen) xStreamBufferSend(s_upb, payload, plen, 0);
        }
    }
    if (in != in_s) free(in);
    if (out != out_s) free(out);
    return ok;
}

static void on_accept(int lfd)
{
    struct sockaddr_in a;
    socklen_t al = sizeof(a);
    int fd = accept(lfd, (struct sockaddr *)&a, &al);
    if (fd < 0) return;
    set_timeouts(fd, HANDSHAKE_MS);
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    chan_t c = { .fd = fd, .ip = a.sin_addr };
    inet_ntoa_r(a.sin_addr, c.peer, sizeof(c.peer));
    if (!handshake(fd, &c)) {
        gcm_key_clear(&c.tx);
        gcm_key_clear(&c.rx);
        gcm_key_clear(&c.utx);
        gcm_key_clear(&c.urx);
        close(fd);
        return;
    }
    // Authenticated: the newest connection wins (the old one is usually dead).
    set_timeouts(fd, SEND_WAIT_MS);
    close_link("replaced by a new connection");
    char *stale;
    while (xQueueReceive(s_jq, &stale, 0) == pdTRUE) free(stale);
    xSemaphoreTake(s_txmx, portMAX_DELAY);
    xSemaphoreTake(s_umx, portMAX_DELAY);
    s_ch = c;
    s_uaddr_ok = false;
    s_urx = s_ulost = s_ulate = s_utx = s_utxfail = 0;
    xSemaphoreGive(s_umx);
    xSemaphoreGive(s_txmx);
    s_last_rx = now_ms();
    s_broken = false;
    s_up = true;
    ESP_LOGI(TAG, "receiver %s connected", c.peer);
    ota_confirm();
    calls_on_link_up();
}

// Seals and sends one audio packet to the receiver. Caller holds s_umx.
static bool udp_send_locked(uint8_t kind, uint32_t stamp, const uint8_t *pcm, size_t n)
{
    static uint8_t plain[UDP_PLAIN], pkt[UDP_MAX];
    if (s_ufd < 0 || !s_uaddr_ok || !s_ch.utx.set || n > UDP_PCM) return false;
    uint32_t seq = ++s_ch.utxc;
    plain[0] = kind;
    plain[1] = stamp >> 24;
    plain[2] = stamp >> 16;
    plain[3] = stamp >> 8;
    plain[4] = stamp;
    if (n) memcpy(plain + 5, pcm, n);
    pkt[0] = 'A';
    pkt[1] = seq >> 24;
    pkt[2] = seq >> 16;
    pkt[3] = seq >> 8;
    pkt[4] = seq;
    if (!gcm_seal(&s_ch.utx, seq, plain, 5 + n, pkt + UDP_HDR)) return false;
    int r = sendto(s_ufd, pkt, UDP_HDR + 5 + n + 16, 0, (struct sockaddr *)&s_uaddr, sizeof(s_uaddr));
    if (r < 0) {
        s_utxfail++;  // Wi-Fi queue full: this packet is lost, the next one may go
        return false;
    }
    s_utx++;
    return true;
}

static void on_audio_packet(const uint8_t *buf, int n, const struct sockaddr_in *from)
{
    static uint8_t plain[UDP_PLAIN];
    if (n < UDP_HDR + 5 + 16 || n > UDP_MAX || !s_up) return;
    if (from->sin_addr.s_addr != s_ch.ip.s_addr) return;  // only the connected receiver
    uint32_t seq = ((uint32_t)buf[1] << 24) | (buf[2] << 16) | (buf[3] << 8) | buf[4];
    size_t plen = n - UDP_HDR - 16;
    xSemaphoreTake(s_umx, portMAX_DELAY);
    bool ok = s_ch.urx.set && gcm_open(&s_ch.urx, seq, buf + UDP_HDR, n - UDP_HDR, plain);
    if (ok && s_ch.urx_any && seq <= s_ch.urx_last) {
        s_ulate++;
        ok = false;
    }
    if (ok) {
        if (s_ch.urx_any) s_ulost += seq - s_ch.urx_last - 1;
        s_ch.urx_last = seq;
        s_ch.urx_any = true;
        s_urx++;
        if (!s_uaddr_ok || s_uaddr.sin_port != from->sin_port) {
            s_uaddr = *from;
            s_uaddr_ok = true;
            ESP_LOGI(TAG, "call audio goes over UDP to %s:%d", s_ch.peer, ntohs(from->sin_port));
        }
    }
    uint8_t kind = plain[0];
    uint32_t stamp = ((uint32_t)plain[1] << 24) | (plain[2] << 16) | (plain[3] << 8) | plain[4];
    if (ok && kind == KIND_HELLO) udp_send_locked(KIND_HELLO, stamp, NULL, 0);
    if (ok && kind == KIND_AUDIO && s_echo) udp_send_locked(KIND_ECHO, stamp, plain + 5, plen - 5);
    xSemaphoreGive(s_umx);
    if (!ok || kind != KIND_AUDIO || s_echo || (plen - 5) % 2) return;
    s_last_rx = now_ms();
    size_t pcm = plen - 5;
    // More than the buffer holds means the call side is behind: drop.
    if (xStreamBufferSpacesAvailable(s_upb) >= pcm) xStreamBufferSend(s_upb, plain + 5, pcm, 0);
}

static void on_udp(int ufd)
{
    static uint8_t buf[UDP_MAX + 8];
    struct sockaddr_in from;
    socklen_t fl = sizeof(from);
    int n = recvfrom(ufd, buf, sizeof(buf), 0, (struct sockaddr *)&from, &fl);
    if (n > 0 && buf[0] == 'A') {
        on_audio_packet(buf, n, &from);
        return;
    }
    if (n != (int)sizeof(ASK) + 16 || memcmp(buf, ASK, sizeof(ASK)) != 0) return;
    uint8_t k[32], mac[32], reply[5 + 2 + 16];
    if (!cfg_secret(k)) return;
    part_t ps[2] = { PART_STR("beacon"), PART(buf + sizeof(ASK), 16) };
    sm_hmac(k, 32, ps, 2, mac);
    memset(k, 0, sizeof(k));
    memcpy(reply, ANSWER, 5);
    reply[5] = BRIDGE_TCP_PORT >> 8;
    reply[6] = BRIDGE_TCP_PORT & 0xFF;
    memcpy(reply + 7, mac, 16);
    sendto(ufd, reply, sizeof(reply), 0, (struct sockaddr *)&from, fl);
}

static int open_socket(int type, int port)
{
    int fd = socket(AF_INET, type, type == SOCK_STREAM ? IPPROTO_TCP : IPPROTO_UDP);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in a = {
        .sin_family = AF_INET,
        .sin_port = htons(port),
        .sin_addr.s_addr = htonl(INADDR_ANY),
    };
    if (bind(fd, (struct sockaddr *)&a, sizeof(a)) < 0 || (type == SOCK_STREAM && listen(fd, 2) < 0)) {
        close(fd);
        return -1;
    }
    return fd;
}

static void net_task(void *arg)
{
    int lfd = -1, ufd = -1;
    for (;;) {
        if (lfd < 0) lfd = open_socket(SOCK_STREAM, BRIDGE_TCP_PORT);
        if (ufd < 0) ufd = s_ufd = open_socket(SOCK_DGRAM, BRIDGE_UDP_PORT);
        if (lfd < 0 || ufd < 0) {
            vTaskDelay(pdMS_TO_TICKS(1000));
            continue;
        }
        fd_set r;
        FD_ZERO(&r);
        FD_SET(lfd, &r);
        FD_SET(ufd, &r);
        int mx = lfd > ufd ? lfd : ufd;
        int cfd = s_ch.fd;
        if (cfd >= 0) {
            FD_SET(cfd, &r);
            if (cfd > mx) mx = cfd;
        }
        struct timeval tv = { .tv_sec = 0, .tv_usec = 200000 };
        int n = select(mx + 1, &r, NULL, NULL, &tv);
        if (n < 0) {
            vTaskDelay(pdMS_TO_TICKS(100));
            continue;
        }
        if (n > 0) {
            if (FD_ISSET(ufd, &r)) on_udp(ufd);
            if (cfd >= 0 && cfd == s_ch.fd && FD_ISSET(cfd, &r) && !read_frame()) {
                close_link("connection closed");
            }
            if (FD_ISSET(lfd, &r)) on_accept(lfd);
        }
        if (s_ch.fd >= 0) {
            if (s_broken) close_link("send failed");
            else if (now_ms() - s_last_rx > SILENCE_MS) close_link("no heartbeat");
        }
        if (s_drop) {
            s_drop = false;
            close_link("reset");
        }
    }
}

// Messages to the receiver. A stalled TCP send can block here for a while;
// call audio has its own task so it keeps flowing meanwhile.
static void tx_task(void *arg)
{
    for (;;) {
        char *js;
        if (xQueueReceive(s_jq, &js, portMAX_DELAY) != pdTRUE) continue;
        if (s_up) chan_send(TYPE_JSON, (const uint8_t *)js, strlen(js));
        free(js);
    }
}

// Call audio to the receiver: UDP once the receiver has said where, else TCP.
static void audio_task(void *arg)
{
    static uint8_t frame[UDP_PCM];
    for (;;) {
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(20));
        if (!s_up) {
            while (xStreamBufferReceive(s_down, frame, sizeof(frame), 0) > 0) { }
            continue;
        }
        if (s_uaddr_ok) {
            while (xStreamBufferBytesAvailable(s_down) >= UDP_PCM) {
                xStreamBufferReceive(s_down, frame, UDP_PCM, 0);
                xSemaphoreTake(s_umx, portMAX_DELAY);
                udp_send_locked(KIND_AUDIO, (uint32_t)now_ms(), frame, UDP_PCM);
                xSemaphoreGive(s_umx);
            }
        } else {
            while (xStreamBufferBytesAvailable(s_down) >= FRAME_BYTES) {
                xStreamBufferReceive(s_down, frame, FRAME_BYTES, 0);
                chan_send(TYPE_AUDIO, frame, FRAME_BYTES);
            }
        }
    }
}

void link_start(void)
{
    s_txmx = xSemaphoreCreateMutex();
    s_umx = xSemaphoreCreateMutex();
    s_jq = xQueueCreate(24, sizeof(char *));
    s_down = xStreamBufferCreate(FRAME_BYTES * 8, 1);  // 160 ms
    s_upb = xStreamBufferCreate(FRAME_BYTES * 30, 1);  // 600 ms
    xTaskCreate(tx_task, "link_tx", 6144, NULL, 7, &s_txt);
    xTaskCreate(audio_task, "link_audio", 6144, NULL, 8, &s_atx);
    xTaskCreate(net_task, "link_net", 6144, NULL, 6, NULL);
}

bool link_connected(void)
{
    return s_up;
}

bool link_send_json(const char *json)
{
    if (!s_up) return false;
    char *c = strdup(json);
    if (!c) return false;
    if (xQueueSend(s_jq, &c, pdMS_TO_TICKS(50)) != pdTRUE) {
        free(c);
        return false;
    }
    return true;
}

void link_audio_down(const int16_t *pcm, size_t n)
{
    size_t bytes = n * 2;
    if (!s_up || xStreamBufferSpacesAvailable(s_down) < bytes) return;
    xStreamBufferSend(s_down, pcm, bytes, 0);
    if (xStreamBufferBytesAvailable(s_down) >= FRAME_BYTES) xTaskNotifyGive(s_atx);
}

size_t link_audio_up_avail(void)
{
    return xStreamBufferBytesAvailable(s_upb) / 2;
}

size_t link_audio_up_read(int16_t *out, size_t n)
{
    return xStreamBufferReceive(s_upb, out, n * 2, 0) / 2;
}

void link_audio_up_skip(size_t n)
{
    int16_t scratch[160];
    while (n) {
        size_t k = n < 160 ? n : 160;
        size_t got = link_audio_up_read(scratch, k);
        if (got == 0) break;
        n -= got;
    }
}

void link_drop(void)
{
    s_drop = true;
}

void link_set_echo(bool on)
{
    if (on != s_echo) ESP_LOGI(TAG, "audio echo test %s", on ? "on" : "off");
    s_echo = on;
}

void link_stats(link_stats_t *st)
{
    st->udp = s_uaddr_ok;
    st->rx = s_urx;
    st->lost = s_ulost;
    st->late = s_ulate;
    st->tx = s_utx;
    st->txfail = s_utxfail;
}

void link_describe(char *buf, size_t cap)
{
    if (s_up) snprintf(buf, cap, "connected to %s", s_ch.peer);
    else if (!cfg_has_code()) snprintf(buf, cap, "no pairing code set (use 'code')");
    else snprintf(buf, cap, "waiting for the receiver phone (TCP %d, UDP %d)", BRIDGE_TCP_PORT, BRIDGE_UDP_PORT);
    size_t n = strlen(buf);
    if (s_up && n < cap) {
        if (s_uaddr_ok) {
            snprintf(buf + n, cap - n, "\n                  call audio over UDP: in %lu (lost %lu), out %lu (failed %lu)",
                     (unsigned long)s_urx, (unsigned long)s_ulost, (unsigned long)s_utx, (unsigned long)s_utxfail);
        } else {
            snprintf(buf + n, cap - n, "\n                  call audio over TCP (the receiver app has no UDP audio)");
        }
        n = strlen(buf);
    }
    if (s_drop_why && n < cap) {
        snprintf(buf + n, cap - n, "\n                  last drop: %s, %lld s ago (%d since start)",
                 s_drop_why, (long long)((now_ms() - s_drop_at) / 1000), s_drops);
    }
}
