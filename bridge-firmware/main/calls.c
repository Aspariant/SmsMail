// The Bluetooth side: the bridge pairs with the SIM phone as a hands-free unit
// (like a car kit), so the phone itself reports its calls and lets the bridge
// answer, reject, dial and carry the call audio. That works on any Android
// version, with no app permissions on the SIM phone.
//
// Call state goes to the receiver phone in the same JSON the SIM phone's app
// sends ({"t":"call","state":"ringing"|"active"|"elsewhere"|"missed"|"ended"}),
// and commands come back the same way ("answer", "decline", "hangup", "dial"),
// plus "dtmf" {key} and "audio" {on} to pull the call to/from the receiver.
//
// Audio: the phone sends 8 kHz CVSD or 16 kHz mSBC over SCO; the stack decodes
// it to PCM here. The receiver link always carries 16 kHz, so 8 kHz calls are
// up/down-sampled by 2.
#include "bridge.h"
#include "json.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "esp_bt.h"
#include "esp_bt_main.h"
#include "esp_gap_bt_api.h"
#include "esp_hf_client_api.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"

static const char *TAG = "calls";

typedef enum { CS_IDLE, CS_RINGING, CS_OUTGOING, CS_ACTIVE } cs_t;
static const char *const CS_NAME[] = { "no call", "ringing", "dialling", "in a call" };

#define MAX_MISSED  16
#define NUM_LEN     40
#define DIAL_MS     20000   // a dial request explains an outgoing call this long after
#define BACKOFF_MIN 5000
#define BACKOFF_MAX 60000
#define GRACE_MS    15000   // the receiver dropped off mid-call: hold the call for it this long

typedef struct {
    uint32_t id;
    char number[NUM_LEN];
    int64_t epoch, mono;
} missed_t;

static struct {
    // Bluetooth
    phone_state_t phone;
    esp_bd_addr_t peer;
    bool have_peer;
    char peer_name[64];
    int64_t connect_started, next_try, backoff, pair_until;
    int signal, battery, service;
    char op[24];
    // call, from the phone's indicators
    int ind_call, ind_setup;
    cs_t cs;
    bool incoming;
    char number[NUM_LEN];
    int64_t since;
    bool owned;             // the receiver answered or dialled it: it carries the audio
    bool answer_req;
    char dial[NUM_LEN];
    int64_t dial_at;
    int64_t grace_until;    // receiver gone mid-call: its call waits until then
    // audio
    bool audio_up, releasing, audio_lost;
    // missed calls waiting for the receiver
    missed_t missed[MAX_MISSED];
    int nmissed;
    uint32_t mseq;
} S;

static SemaphoreHandle_t s_mx;
static esp_timer_handle_t s_audio_timer;

// Read from the audio callbacks without the lock.
static volatile bool s_fwd;     // call audio flows between the phone and the receiver
static volatile bool s_msbc;    // 16 kHz wideband (else 8 kHz)
static volatile bool s_primed;
// Test mode "call": the receiver's audio test. The SIM phone opens call audio
// to the bridge without a real call (its app does that for the test), and it
// flows both ways as in a call, without call messages to the receiver.
static volatile bool s_test_call;
static volatile uint32_t s_starved;  // the phone wanted audio and none had come from the receiver

// How far the audio handed to Bluetooth runs ahead of the clock. The stack
// queues what we hand it, so running dry above is usually covered by that
// queue; when the queue itself empties, the SIM phone hears a gap and the
// lead drops for good by the gap's length. So the drop from the lead's peak
// is the total gap the phone heard (send_cb only; stats read it).
static int64_t s_lead_t0;             // us when forwarding (re)started, 0 = not yet
static int64_t s_supplied16;          // 16 kHz samples handed over since
static volatile int32_t s_lead_peak;  // ms
static volatile int32_t s_lead_recent = INT32_MIN;  // ms, highest since the last stats
static volatile int32_t s_gap_ms;     // total gap so far, ms

#define LOCK()   xSemaphoreTakeRecursive(s_mx, portMAX_DELAY)
#define UNLOCK() xSemaphoreGiveRecursive(s_mx)

static void copy(char *dst, size_t cap, const char *src)
{
    snprintf(dst, cap, "%s", src ? src : "");
}

static const char *bda_str(const uint8_t *b, char out[18])
{
    snprintf(out, 18, "%02x:%02x:%02x:%02x:%02x:%02x", b[0], b[1], b[2], b[3], b[4], b[5]);
    return out;
}

// ---- messages to the receiver ----

static void send_call(const char *state)
{
    if (!link_connected() || s_test_call) return;
    char buf[256];
    jw_t w;
    jw_begin(&w, buf, sizeof(buf));
    jw_str(&w, "t", "call");
    jw_str(&w, "state", state);
    jw_str(&w, "number", S.number[0] ? S.number : "Unknown");
    jw_str(&w, "name", "");  // the receiver looks the number up in its own contacts
    jw_bool(&w, "incoming", S.incoming);
    jw_int(&w, "since", S.since);
    jw_str(&w, "audio", "hfp");
    if (jw_end(&w)) link_send_json(buf);
}

static void call_error(const char *text)
{
    ESP_LOGW(TAG, "%s", text);
    if (!link_connected()) return;
    char buf[200];
    jw_t w;
    jw_begin(&w, buf, sizeof(buf));
    jw_str(&w, "t", "callError");
    jw_str(&w, "message", text);
    if (jw_end(&w)) link_send_json(buf);
}

static void send_status(void)
{
    if (!link_connected()) return;
    bool ok = S.phone == PHONE_CONNECTED;
    char buf[400];
    jw_t w;
    jw_begin(&w, buf, sizeof(buf));
    jw_str(&w, "t", "status");
    jw_bool(&w, "bridge", true);
    jw_str(&w, "version", BRIDGE_VERSION);
    jw_str(&w, "audio", ok ? "hfp" : "none");
    jw_bool(&w, "canAnswer", ok);
    jw_bool(&w, "canDial", ok);
    jw_bool(&w, "canReadSms", false);
    jw_bool(&w, "canSendSms", false);
    jw_str(&w, "phone", ok ? "connected" : S.phone == PHONE_CONNECTING ? "connecting" : "disconnected");
    jw_str(&w, "phoneName", S.peer_name);
    jw_str(&w, "call", S.cs == CS_IDLE ? "idle" : S.cs == CS_RINGING ? "ringing" : "offhook");
    jw_int(&w, "signal", S.signal);
    jw_int(&w, "battery", S.battery);
    jw_bool(&w, "service", S.service != 0);
    jw_str(&w, "operator", S.op);
    if (jw_end(&w)) link_send_json(buf);
}

static void queue_missed(void)
{
    if (S.nmissed == MAX_MISSED) {
        memmove(&S.missed[0], &S.missed[1], (MAX_MISSED - 1) * sizeof(missed_t));
        S.nmissed--;
    }
    missed_t *m = &S.missed[S.nmissed++];
    m->id = ++S.mseq;
    copy(m->number, sizeof(m->number), S.number[0] ? S.number : "Unknown");
    m->epoch = epoch_ms();
    m->mono = now_ms();
    ESP_LOGI(TAG, "missed call from %s kept for the receiver", m->number);
}

// Same "item" message as the SIM phone's queue; the receiver answers {"t":"ack","q":...}.
static void push_missed(void)
{
    int64_t now = now_ms(), wall = epoch_ms();
    for (int i = 0; i < S.nmissed; i++) {
        missed_t *m = &S.missed[i];
        int64_t ago = now - m->mono;
        int64_t time = m->epoch ? m->epoch : (wall ? wall - ago : 0);
        char q[16], buf[256];
        snprintf(q, sizeof(q), "bm%lu", (unsigned long)m->id);
        jw_t w;
        jw_begin(&w, buf, sizeof(buf));
        jw_str(&w, "t", "item");
        jw_str(&w, "q", q);
        jw_str(&w, "kind", "call");
        jw_str(&w, "number", m->number);
        jw_str(&w, "name", "");
        jw_int(&w, "time", time);
        jw_int(&w, "ago", ago);
        jw_str(&w, "text", "");
        jw_int(&w, "thread", -1);
        if (jw_end(&w)) link_send_json(buf);
    }
}

static void ack_missed(const char *q)
{
    unsigned long id;
    if (sscanf(q, "bm%lu", &id) != 1) return;
    for (int i = 0; i < S.nmissed; i++) {
        if (S.missed[i].id == id) {
            memmove(&S.missed[i], &S.missed[i + 1], (S.nmissed - i - 1) * sizeof(missed_t));
            S.nmissed--;
            return;
        }
    }
}

// ---- audio routing ----

static bool live_call(void)
{
    if (s_test_call) return S.cs != CS_RINGING;
    return S.owned && (S.cs == CS_ACTIVE || S.cs == CS_OUTGOING);
}

static void update_fwd(void)
{
    s_fwd = live_call() && S.audio_up && link_connected();
}

static void release_audio(void)
{
    if (!S.audio_up || S.phone != PHONE_CONNECTED) return;
    S.releasing = true;
    esp_hf_client_disconnect_audio(S.peer);
}

static void check_audio_later(int ms)
{
    esp_timer_stop(s_audio_timer);
    esp_timer_start_once(s_audio_timer, (uint64_t)ms * 1000);
}

// A moment after the receiver took a call: make sure the audio came over, or
// notice that someone moved it back to the SIM phone.
static void audio_check(void *arg)
{
    LOCK();
    if (live_call() && !S.audio_up && S.phone == PHONE_CONNECTED) {
        if (S.audio_lost) {
            ESP_LOGI(TAG, "call audio moved to the SIM phone");
            S.owned = false;
            S.audio_lost = false;
            send_call("elsewhere");
        } else {
            ESP_LOGI(TAG, "asking the SIM phone for the call audio");
            esp_hf_client_connect_audio(S.peer);
        }
    }
    update_fwd();
    UNLOCK();
}

// ---- call state ----

static cs_t derive(void)
{
    if (S.ind_call) return CS_ACTIVE;  // a waiting second call isn't relayed
    if (S.ind_setup == ESP_HF_CALL_SETUP_STATUS_INCOMING) return CS_RINGING;
    if (S.ind_setup >= ESP_HF_CALL_SETUP_STATUS_OUTGOING_DIALING) return CS_OUTGOING;
    return CS_IDLE;
}

static void end_call(cs_t was)
{
    if (was == CS_RINGING) {
        if (link_connected()) send_call("missed");
        else queue_missed();
    } else if (was != CS_IDLE) {
        send_call("ended");
    }
    ESP_LOGI(TAG, "call over");
    S.cs = CS_IDLE;
    S.owned = false;
    S.grace_until = 0;
    S.answer_req = false;
    S.audio_lost = false;
    S.number[0] = 0;
}

static void transition(void)
{
    cs_t n = derive(), o = S.cs;
    if (n == o) return;
    if ((n == CS_RINGING || n == CS_OUTGOING) && o != CS_IDLE) {
        end_call(o);
        o = CS_IDLE;
    }
    bool link = link_connected();
    switch (n) {
    case CS_IDLE:
        end_call(o);
        break;
    case CS_RINGING:
        S.cs = n;
        S.incoming = true;
        S.owned = false;
        S.answer_req = false;
        S.since = epoch_ms();
        S.number[0] = 0;
        ESP_LOGI(TAG, "incoming call");
        esp_hf_client_query_current_calls();  // the number, if no +CLIP comes
        send_call("ringing");
        break;
    case CS_OUTGOING:
        S.cs = n;
        S.incoming = false;
        S.since = epoch_ms();
        S.owned = S.dial[0] && now_ms() - S.dial_at < DIAL_MS && link;
        if (S.owned) {
            copy(S.number, sizeof(S.number), S.dial);
        } else {
            S.number[0] = 0;
            esp_hf_client_query_current_calls();
        }
        S.dial[0] = 0;
        ESP_LOGI(TAG, "outgoing call%s", S.owned ? " from the receiver" : " made on the SIM phone");
        if (S.owned) {
            // Like the SIM phone's app: "active" once it's dialling, so the
            // receiver hears the ringback tone.
            send_call("active");
            if (!S.audio_up) check_audio_later(1500);
        } else if (!s_test_call) {
            release_audio();
        }
        break;
    case CS_ACTIVE:
        if (o == CS_RINGING) {
            S.owned = S.answer_req && link;
            S.answer_req = false;
            S.since = epoch_ms();
            ESP_LOGI(TAG, "answered %s", S.owned ? "on the receiver" : "on the SIM phone");
            if (S.owned) {
                send_call("active");
                if (!S.audio_up) check_audio_later(1500);
            } else {
                send_call("elsewhere");
                release_audio();  // keep the audio on the SIM phone
            }
        } else if (o == CS_IDLE) {
            // Already in a call when Bluetooth connected: leave it on the phone.
            S.incoming = false;
            S.owned = false;
            S.since = epoch_ms();
            esp_hf_client_query_current_calls();
            if (!s_test_call) release_audio();
        }
        S.cs = n;
        break;
    }
    update_fwd();
}

// ---- commands from the receiver ----

static void cmd_answer(void)
{
    if (S.cs != CS_RINGING) return;
    if (S.phone != PHONE_CONNECTED) {
        call_error("The bridge lost its Bluetooth connection to the SIM phone");
        return;
    }
    S.answer_req = true;
    if (esp_hf_client_answer_call() != ESP_OK) {
        S.answer_req = false;
        call_error("The SIM phone didn't answer");
    }
}

static void cmd_hangup(void)
{
    if (S.cs == CS_IDLE) {
        S.dial[0] = 0;  // cancel a dial that hasn't started
        return;
    }
    if (S.phone == PHONE_CONNECTED) esp_hf_client_reject_call();  // AT+CHUP: rejects or ends
}

static void cmd_dial(const char *raw)
{
    char num[NUM_LEN];
    size_t n = 0;
    for (const char *p = raw; *p && n < sizeof(num) - 1; p++) {
        if ((*p >= '0' && *p <= '9') || *p == '+' || *p == '*' || *p == '#') num[n++] = *p;
    }
    num[n] = 0;
    if (!n) {
        call_error("That isn't a phone number");
        return;
    }
    if (S.phone != PHONE_CONNECTED) {
        call_error("The bridge isn't connected to the SIM phone over Bluetooth");
        return;
    }
    if (S.cs != CS_IDLE) {
        call_error("The SIM phone is already in a call");
        return;
    }
    copy(S.dial, sizeof(S.dial), num);
    S.dial_at = now_ms();
    ESP_LOGI(TAG, "dialling %s", num);
    if (esp_hf_client_dial(num) != ESP_OK) {
        S.dial[0] = 0;
        call_error("Couldn't send the number to the SIM phone");
    }
}

static void cmd_dtmf(char c)
{
    bool ok = (c >= '0' && c <= '9') || c == '*' || c == '#' || (c >= 'A' && c <= 'D');
    if (ok && S.phone == PHONE_CONNECTED && (S.cs == CS_ACTIVE || S.cs == CS_OUTGOING)) {
        esp_hf_client_send_dtmf(c);
    }
}

static void cmd_audio(bool on)
{
    if (S.cs != CS_ACTIVE && S.cs != CS_OUTGOING) return;
    if (on && !S.owned) {
        ESP_LOGI(TAG, "receiver takes over the call");
        S.owned = true;
        S.audio_lost = false;
        if (!S.audio_up) esp_hf_client_connect_audio(S.peer);
        send_call("active");
    } else if (!on && S.owned) {
        ESP_LOGI(TAG, "call handed back to the SIM phone");
        S.owned = false;
        release_audio();
        send_call("elsewhere");
    }
    update_fwd();
}

// "echo": the bridge sends the receiver's audio straight back (Wi-Fi only).
// "call": audio flows between the SIM phone and the receiver as in a call.
static void set_test(const char *mode)
{
    bool call = strcmp(mode, "call") == 0;
    link_set_echo(strcmp(mode, "echo") == 0);
    if (call != s_test_call) ESP_LOGI(TAG, "call audio test %s", call ? "on" : "off");
    s_test_call = call;
    if (!call && S.audio_up && !live_call() && S.cs != CS_RINGING) release_audio();
    // The SIM phone's side started first: its audio went back to it, ask for it again.
    if (call && !S.audio_up && S.cs != CS_IDLE && S.phone == PHONE_CONNECTED) esp_hf_client_connect_audio(S.peer);
    update_fwd();
}

static const char *reset_word(void)
{
    switch (esp_reset_reason()) {
    case ESP_RST_POWERON: return "power on";
    case ESP_RST_SW: return "restart";  // after an update, or the restart command
    case ESP_RST_PANIC: return "crash";
    case ESP_RST_INT_WDT:
    case ESP_RST_TASK_WDT:
    case ESP_RST_WDT: return "watchdog";
    case ESP_RST_BROWNOUT: return "power dip";
    case ESP_RST_EXT: return "reset button";
    default: return "other";
    }
}

static void send_stats(void)
{
    link_stats_t st;
    link_stats(&st);
    char buf[400];
    jw_t w;
    jw_begin(&w, buf, sizeof(buf));
    jw_str(&w, "t", "stats");
    jw_int(&w, "rssi", wifi_rssi());
    jw_bool(&w, "udp", st.udp);
    jw_int(&w, "rx", st.rx);
    jw_int(&w, "lost", st.lost);
    jw_int(&w, "late", st.late);
    jw_int(&w, "tx", st.tx);
    jw_int(&w, "txfail", st.txfail);
    jw_bool(&w, "sco", S.audio_up);
    jw_bool(&w, "wideband", s_msbc);
    jw_bool(&w, "forwarding", s_fwd);
    jw_int(&w, "starved", s_starved);
    int32_t recent = s_lead_recent;
    s_lead_recent = INT32_MIN;
    if (recent != INT32_MIN) {
        int32_t gap = s_lead_peak - recent;
        if (gap > s_gap_ms) s_gap_ms = gap;
        jw_int(&w, "queue", recent);
    }
    jw_int(&w, "gapms", s_gap_ms);
    jw_int(&w, "heap", (long long)esp_get_free_heap_size());
    jw_int(&w, "heapmin", (long long)esp_get_minimum_free_heap_size());  // lowest since starting
    jw_int(&w, "up", now_ms() / 1000);
    jw_str(&w, "reset", reset_word());
    if (jw_end(&w)) link_send_json(buf);
}

void calls_on_json(const char *js, size_t len)
{
    char t[16];
    if (!js_str(js, len, "t", t, sizeof(t))) return;
    if (strcmp(t, "ping") == 0) {
        link_send_json("{\"t\":\"pong\"}");
        return;
    }
    LOCK();
    if (strcmp(t, "status") == 0) {
        send_status();
    } else if (strcmp(t, "answer") == 0) {
        cmd_answer();
    } else if (strcmp(t, "decline") == 0 || strcmp(t, "hangup") == 0) {
        cmd_hangup();
    } else if (strcmp(t, "dial") == 0) {
        char num[64];
        if (js_str(js, len, "number", num, sizeof(num))) cmd_dial(num);
    } else if (strcmp(t, "dtmf") == 0) {
        char k[8];
        if (js_str(js, len, "key", k, sizeof(k)) && k[0]) cmd_dtmf(k[0]);
    } else if (strcmp(t, "audio") == 0) {
        bool on;
        if (js_bool(js, len, "on", &on)) cmd_audio(on);
    } else if (strcmp(t, "test") == 0) {
        char mode[8];
        if (js_str(js, len, "mode", mode, sizeof(mode))) set_test(mode);
    } else if (strcmp(t, "stats") == 0) {
        send_stats();
    } else if (strcmp(t, "ota") == 0) {
        ota_start(js, len);
    } else if (strcmp(t, "ack") == 0) {
        char q[24];
        if (js_str(js, len, "q", q, sizeof(q))) ack_missed(q);
    } else if (strcmp(t, "speaker") == 0 || strcmp(t, "pong") == 0) {
        // The receiver's own speaker / our pings: nothing to do here.
    } else {
        long long id;
        if (js_int(js, len, "id", &id)) {
            // Text messages go to the SIM phone, not to the bridge.
            char buf[160];
            jw_t w;
            jw_begin(&w, buf, sizeof(buf));
            jw_str(&w, "t", "reply");
            jw_int(&w, "id", id);
            jw_bool(&w, "ok", false);
            jw_str(&w, "error", "The call bridge doesn't handle that");
            if (jw_end(&w)) link_send_json(buf);
        }
    }
    UNLOCK();
}

void calls_on_link_up(void)
{
    LOCK();
    if (S.grace_until) {
        S.grace_until = 0;
        if (live_call()) ESP_LOGI(TAG, "receiver back: the call carries on");
    }
    send_status();
    // A call already in progress, as SimCalls.resend does.
    if (S.cs == CS_RINGING) send_call("ringing");
    else if (S.cs != CS_IDLE) send_call(S.owned ? "active" : "elsewhere");
    push_missed();
    update_fwd();
    UNLOCK();
}

void calls_on_link_down(void)
{
    LOCK();
    if (s_test_call) {
        s_test_call = false;
        if (S.audio_up && !live_call() && S.cs != CS_RINGING) release_audio();
    } else if (live_call()) {
        // Usually a Wi-Fi blip: hold the call a moment for the receiver to come
        // back (bt_task hands it to the SIM phone if it doesn't).
        ESP_LOGI(TAG, "receiver gone: holding the call for it for %d s", GRACE_MS / 1000);
        S.grace_until = now_ms() + GRACE_MS;
    }
    update_fwd();
    UNLOCK();
}

// ---- Bluetooth callbacks ----

static void hf_cb(esp_hf_client_cb_event_t event, esp_hf_client_cb_param_t *p)
{
    char addr[18];
    LOCK();
    switch (event) {
    case ESP_HF_CLIENT_CONNECTION_STATE_EVT:
        switch (p->conn_stat.state) {
        case ESP_HF_CLIENT_CONNECTION_STATE_CONNECTING:
        case ESP_HF_CLIENT_CONNECTION_STATE_CONNECTED:
            if (S.phone == PHONE_NONE) S.connect_started = now_ms();
            S.phone = PHONE_CONNECTING;
            break;
        case ESP_HF_CLIENT_CONNECTION_STATE_SLC_CONNECTED:
            S.phone = PHONE_CONNECTED;
            memcpy(S.peer, p->conn_stat.remote_bda, sizeof(S.peer));
            S.have_peer = true;
            cfg_set_phone(S.peer);
            S.backoff = BACKOFF_MIN;
            ESP_LOGI(TAG, "connected to the SIM phone %s", bda_str(S.peer, addr));
            esp_hf_client_send_nrec();  // the bridge has no speaker: no echo to cancel
            // Full call volume: the receiver plays the call at its own volume.
            // (Left at its default, the SIM phone turns the call audio down.)
            esp_hf_client_volume_update(ESP_HF_VOLUME_CONTROL_TARGET_SPK, 15);
            esp_hf_client_volume_update(ESP_HF_VOLUME_CONTROL_TARGET_MIC, 15);
            esp_hf_client_query_current_operator_name();
            esp_bt_gap_read_remote_name(S.peer);
            send_status();
            break;
        case ESP_HF_CLIENT_CONNECTION_STATE_DISCONNECTED:
            if (S.phone == PHONE_CONNECTED) ESP_LOGW(TAG, "SIM phone disconnected");
            S.phone = PHONE_NONE;
            S.audio_up = false;
            if (S.cs != CS_IDLE && live_call()) call_error("Lost the Bluetooth connection to the SIM phone");
            S.ind_call = S.ind_setup = 0;
            transition();
            S.next_try = now_ms() + S.backoff;
            send_status();
            break;
        default:
            break;
        }
        break;

    case ESP_HF_CLIENT_AUDIO_STATE_EVT: {
        int st = p->audio_stat.state;
        if (st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED || st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED_MSBC) {
            S.audio_up = true;
            S.releasing = false;
            S.audio_lost = false;
            s_msbc = st == ESP_HF_CLIENT_AUDIO_STATE_CONNECTED_MSBC;
            s_primed = false;
            s_lead_t0 = 0;
            ESP_LOGI(TAG, "call audio connected (%s)", s_msbc ? "wideband, 16 kHz" : "narrowband, 8 kHz");
            // Ringing may come with the ringtone over Bluetooth; otherwise the
            // audio only stays if the receiver has the call.
            if (!live_call() && S.cs != CS_RINGING) release_audio();
        } else if (st == ESP_HF_CLIENT_AUDIO_STATE_DISCONNECTED) {
            bool was = S.audio_up;
            S.audio_up = false;
            if (was && live_call() && !S.releasing) {
                // The phone took the audio back, or it's about to end the call.
                S.audio_lost = true;
                check_audio_later(2000);
            }
            S.releasing = false;
            ESP_LOGI(TAG, "call audio disconnected");
        }
        update_fwd();
        break;
    }

    case ESP_HF_CLIENT_CIND_CALL_EVT:
        S.ind_call = p->call.status;
        transition();
        break;
    case ESP_HF_CLIENT_CIND_CALL_SETUP_EVT:
        S.ind_setup = p->call_setup.status;
        transition();
        break;

    case ESP_HF_CLIENT_CLIP_EVT:
        if (S.cs == CS_RINGING && p->clip.number && strcmp(S.number, p->clip.number) != 0) {
            copy(S.number, sizeof(S.number), p->clip.number);
            send_call("ringing");  // the receiver updates the ringing screen
        }
        break;
    case ESP_HF_CLIENT_CLCC_EVT:
        if (p->clcc.number && p->clcc.number[0] && !S.number[0]) {
            bool in = p->clcc.dir == ESP_HF_CURRENT_CALL_DIRECTION_INCOMING;
            if ((S.cs == CS_RINGING && in) || (S.cs == CS_OUTGOING && !in) || S.cs == CS_ACTIVE) {
                copy(S.number, sizeof(S.number), p->clcc.number);
                if (S.cs == CS_RINGING) send_call("ringing");
            }
        }
        break;

    case ESP_HF_CLIENT_AT_RESPONSE_EVT:
        if (p->at_response.code != ESP_HF_AT_RESPONSE_CODE_OK) {
            if (S.dial[0] && S.cs == CS_IDLE && now_ms() - S.dial_at < 10000) {
                S.dial[0] = 0;
                call_error("The SIM phone couldn't place the call");
            } else if (S.answer_req && S.cs == CS_RINGING) {
                S.answer_req = false;
                call_error("The SIM phone couldn't answer");
            }
        }
        break;

    case ESP_HF_CLIENT_VOLUME_CONTROL_EVT:
        if (p->volume_control.type == ESP_HF_VOLUME_CONTROL_TARGET_SPK && p->volume_control.volume < 15) {
            ESP_LOGI(TAG, "SIM phone set the call volume to %d of 15: asking for full volume", p->volume_control.volume);
            esp_hf_client_volume_update(ESP_HF_VOLUME_CONTROL_TARGET_SPK, 15);
        }
        break;

    case ESP_HF_CLIENT_CIND_SIGNAL_STRENGTH_EVT:
        S.signal = p->signal_strength.value;
        break;
    case ESP_HF_CLIENT_CIND_BATTERY_LEVEL_EVT:
        S.battery = p->battery_level.value;
        break;
    case ESP_HF_CLIENT_CIND_SERVICE_AVAILABILITY_EVT:
        S.service = p->service_availability.status;
        break;
    case ESP_HF_CLIENT_COPS_CURRENT_OPERATOR_EVT:
        copy(S.op, sizeof(S.op), p->cops.name);
        break;
    case ESP_HF_CLIENT_PROF_STATE_EVT:
        ESP_LOGI(TAG, "hands-free profile %s", p->prof_stat.state == ESP_HF_INIT_SUCCESS ? "ready" : "state changed");
        break;
    default:
        break;
    }
    UNLOCK();
}

static void gap_cb(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *p)
{
    char addr[18];
    switch (event) {
    case ESP_BT_GAP_AUTH_CMPL_EVT:
        if (p->auth_cmpl.stat != ESP_BT_STATUS_SUCCESS) {
            ESP_LOGW(TAG, "pairing with %s failed (%d)", bda_str(p->auth_cmpl.bda, addr), p->auth_cmpl.stat);
            break;
        }
        LOCK();
        if (calls_pairing_open() || !S.have_peer) {
            ESP_LOGI(TAG, "paired with \"%s\" (%s)", (char *)p->auth_cmpl.device_name, bda_str(p->auth_cmpl.bda, addr));
            memcpy(S.peer, p->auth_cmpl.bda, sizeof(S.peer));
            S.have_peer = true;
            cfg_set_phone(S.peer);
            copy(S.peer_name, sizeof(S.peer_name), (char *)p->auth_cmpl.device_name);
            S.next_try = now_ms() + 3000;  // it usually connects by itself first
            S.pair_until = 0;
            esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
        }
        UNLOCK();
        break;
    case ESP_BT_GAP_CFM_REQ_EVT:
        // Only while pairing is open (BOOT button or 'pair').
        esp_bt_gap_ssp_confirm_reply(p->cfm_req.bda, calls_pairing_open());
        break;
    case ESP_BT_GAP_PIN_REQ_EVT: {
        esp_bt_pin_code_t pin = { '0', '0', '0', '0' };
        esp_bt_gap_pin_reply(p->pin_req.bda, calls_pairing_open(), 4, pin);
        break;
    }
    case ESP_BT_GAP_READ_REMOTE_NAME_EVT:
        if (p->read_rmt_name.stat == ESP_BT_STATUS_SUCCESS) {
            LOCK();
            copy(S.peer_name, sizeof(S.peer_name), (char *)p->read_rmt_name.rmt_name);
            UNLOCK();
        }
        break;
    default:
        break;
    }
}

// Called by the stack for each block of call audio from the phone (8 kHz
// samples for CVSD, 16 kHz for mSBC), which also paces our audio back.
static void recv_cb(const uint8_t *buf, uint32_t len)
{
    if (s_fwd) {
        static int16_t in[240], up[480];
        static int16_t prev;
        size_t total = len / 2, off = 0;
        while (off < total) {
            size_t k = total - off < 240 ? total - off : 240;
            memcpy(in, buf + off * 2, k * 2);
            if (s_msbc) {
                link_audio_down(in, k);
            } else {
                for (size_t i = 0; i < k; i++) {
                    up[2 * i] = (int16_t)(((int32_t)prev + in[i]) / 2);
                    up[2 * i + 1] = in[i];
                    prev = in[i];
                }
                link_audio_down(up, 2 * k);
            }
            off += k;
        }
    }
    esp_hf_client_outgoing_data_ready();
}

// The receiver's audio arrives in 40 ms packets, and in bursts: with Bluetooth
// on, Wi-Fi has to doze, so the router holds packets for the bridge until it
// wakes (every 100-300 ms).
#define PRIME_16K (16 * 120)   // start sending once 120 ms from the receiver are in
#define MAX_16K   (16 * 450)   // more than 450 ms waiting: the clocks drifted, catch up
#define KEEP_16K  (16 * 200)

// The stack asks for sz bytes of audio for the phone. Returning 0 means none
// yet; it asks again on the next block from the phone.
static uint32_t send_cb(uint8_t *buf, uint32_t sz)
{
    static int16_t in[480], out[240];
    size_t need = sz / 2;
    if (need == 0 || need > 240) return 0;
    if (!s_fwd) {
        size_t a = link_audio_up_avail();
        if (a) link_audio_up_skip(a);
        s_primed = false;
        s_lead_t0 = 0;
        return 0;
    }
    size_t n16 = s_msbc ? need : need * 2;
    size_t avail = link_audio_up_avail();
    if (!s_primed) {
        if (avail < PRIME_16K) return 0;
        s_primed = true;
    }
    if (avail > MAX_16K) {
        link_audio_up_skip(avail - KEEP_16K);
        avail = KEEP_16K;
    }
    if (avail < n16) {
        s_primed = false;  // ran dry (Wi-Fi hiccup): build up a little again
        s_starved++;
        return 0;
    }
    link_audio_up_read(in, n16);
    int64_t now = esp_timer_get_time();
    if (!s_lead_t0) {
        s_lead_t0 = now;
        s_supplied16 = 0;
        s_lead_peak = INT32_MIN;
        s_gap_ms = 0;
    }
    s_supplied16 += n16;
    int32_t lead = (int32_t)(s_supplied16 / 16 - (now - s_lead_t0) / 1000);
    if (lead > s_lead_peak) s_lead_peak = lead;
    if (lead > s_lead_recent) s_lead_recent = lead;
    if (s_msbc) {
        memcpy(buf, in, need * 2);
    } else {
        for (size_t i = 0; i < need; i++) out[i] = (int16_t)(((int32_t)in[2 * i] + in[2 * i + 1]) / 2);
        memcpy(buf, out, need * 2);
    }
    return sz;
}

// ---- reconnecting, pairing window ----

static void bt_task(void *arg)
{
    char addr[18];
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(500));
        LOCK();
        int64_t now = now_ms();
        if (S.pair_until && now > S.pair_until) {
            S.pair_until = 0;
            esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
            ESP_LOGI(TAG, "pairing closed");
        }
        if (S.grace_until && now > S.grace_until) {
            S.grace_until = 0;
            if (!link_connected() && live_call()) {
                ESP_LOGI(TAG, "receiver didn't come back: the call stays on the SIM phone");
                S.owned = false;
                release_audio();
                update_fwd();
            }
        }
        if (S.phone == PHONE_CONNECTING && now - S.connect_started > 30000) {
            S.phone = PHONE_NONE;  // no answer: try again later
            S.next_try = now + S.backoff;
        }
        if (S.phone == PHONE_NONE && S.have_peer && now >= S.next_try) {
            ESP_LOGI(TAG, "connecting to the SIM phone %s", bda_str(S.peer, addr));
            S.phone = PHONE_CONNECTING;
            S.connect_started = now;
            S.next_try = now + S.backoff;
            S.backoff = S.backoff * 2 > BACKOFF_MAX ? BACKOFF_MAX : S.backoff * 2;
            esp_hf_client_connect(S.peer);
        }
        UNLOCK();
    }
}

void calls_pairing(int seconds)
{
    LOCK();
    S.pair_until = seconds > 0 ? now_ms() + seconds * 1000LL : INT64_MAX;
    esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_GENERAL_DISCOVERABLE);
    if (seconds > 0) ESP_LOGI(TAG, "pairing open for %d s: pair \"%s\" in the SIM phone's Bluetooth settings", seconds, BT_NAME);
    else ESP_LOGI(TAG, "pairing open: pair \"%s\" in the SIM phone's Bluetooth settings", BT_NAME);
    UNLOCK();
}

bool calls_pairing_open(void)
{
    return S.pair_until != 0;
}

void calls_forget(void)
{
    LOCK();
    if (S.phone != PHONE_NONE) esp_hf_client_disconnect(S.peer);
    int n = esp_bt_gap_get_bond_device_num();
    if (n > 0) {
        esp_bd_addr_t *list = calloc(n, sizeof(esp_bd_addr_t));
        if (list && esp_bt_gap_get_bond_device_list(&n, list) == ESP_OK) {
            for (int i = 0; i < n; i++) esp_bt_gap_remove_bond_device(list[i]);
        }
        free(list);
    }
    cfg_clear_phone();
    S.have_peer = false;
    S.peer_name[0] = 0;
    UNLOCK();
    calls_pairing(0);
}

bool calls_busy(void)
{
    return S.cs != CS_IDLE || s_test_call;
}

phone_state_t calls_phone(void)
{
    return S.phone;
}

void calls_describe(char *buf, size_t cap)
{
    char addr[18];
    LOCK();
    if (!S.have_peer) {
        snprintf(buf, cap, "no SIM phone paired%s", calls_pairing_open() ? " (pairing open)" : "");
    } else if (S.phone != PHONE_CONNECTED) {
        snprintf(buf, cap, "%s %s (%s)%s", S.phone == PHONE_CONNECTING ? "connecting to" : "not connected to",
                 S.peer_name[0] ? S.peer_name : "the SIM phone", bda_str(S.peer, addr),
                 calls_pairing_open() ? ", pairing open" : "");
    } else {
        snprintf(buf, cap, "connected to %s (%s), %s, signal %d/5, battery %d/5%s%s; %s%s%s, audio %s",
                 S.peer_name[0] ? S.peer_name : "the SIM phone", bda_str(S.peer, addr),
                 S.service ? "network ok" : "no network", S.signal, S.battery, S.op[0] ? ", " : "", S.op,
                 CS_NAME[S.cs], S.number[0] ? " " : "", S.number,
                 S.audio_up ? (s_fwd ? "relayed" : "on the bridge, not relayed") : "on the phone");
    }
    UNLOCK();
}

void calls_start(void)
{
    s_mx = xSemaphoreCreateRecursiveMutex();
    S.backoff = BACKOFF_MIN;
    S.service = 1;
    esp_timer_create_args_t ta = { .callback = audio_check, .name = "audio_check" };
    ESP_ERROR_CHECK(esp_timer_create(&ta, &s_audio_timer));

    ESP_ERROR_CHECK(esp_bt_controller_mem_release(ESP_BT_MODE_BLE));
    esp_bt_controller_config_t bt_cfg = BT_CONTROLLER_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_bt_controller_init(&bt_cfg));
    ESP_ERROR_CHECK(esp_bt_controller_enable(ESP_BT_MODE_CLASSIC_BT));
    esp_bluedroid_config_t bd_cfg = BT_BLUEDROID_INIT_CONFIG_DEFAULT();
    bd_cfg.ssp_en = true;
    ESP_ERROR_CHECK(esp_bluedroid_init_with_cfg(&bd_cfg));
    ESP_ERROR_CHECK(esp_bluedroid_enable());

    esp_bt_gap_set_device_name(BT_NAME);
    esp_bt_gap_register_callback(gap_cb);
    // No screen or keys: "just works" pairing, confirmed on the phone.
    esp_bt_io_cap_t io = ESP_BT_IO_CAP_NONE;
    esp_bt_gap_set_security_param(ESP_BT_SP_IOCAP_MODE, &io, sizeof(io));
    esp_bt_pin_code_t pin = { 0 };
    esp_bt_gap_set_pin(ESP_BT_PIN_TYPE_VARIABLE, 0, pin);

    esp_hf_client_register_callback(hf_cb);
    esp_hf_client_init();
    esp_hf_client_register_data_callback(recv_cb, send_cb);

    // Look like a hands-free kit, so the phone offers "calls" for it.
    esp_bt_cod_t cod = { 0 };
    cod.major = ESP_BT_COD_MAJOR_DEV_AV;
    cod.minor = 0x02;  // hands-free device
    cod.service = ESP_BT_COD_SRVC_AUDIO | ESP_BT_COD_SRVC_TELEPHONY;
    esp_bt_gap_set_cod(cod, ESP_BT_INIT_COD);

    S.have_peer = cfg_phone(S.peer);
    if (!S.have_peer) {
        int n = 1;
        esp_bd_addr_t first;
        if (esp_bt_gap_get_bond_device_num() > 0 && esp_bt_gap_get_bond_device_list(&n, &first) == ESP_OK && n > 0) {
            memcpy(S.peer, first, sizeof(S.peer));
            S.have_peer = true;
        }
    }
    S.next_try = now_ms() + 1000;
    if (S.have_peer) esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
    else calls_pairing(0);
    xTaskCreate(bt_task, "bt_mgr", 3072, NULL, 5, NULL);
}
