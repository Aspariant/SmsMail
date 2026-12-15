// Firmware updates over Wi-Fi, sent by the receiver app over the encrypted
// link, so only a phone that knows the pairing code can update the bridge:
//
//   receiver: {"t":"ota","size":N,"sha256":"<64 hex digits>"}
//   bridge:   {"t":"ota","state":"ready"}
//   receiver: the image in type 3 frames, in order
//   bridge:   {"t":"ota","state":"progress","got":N} every 128 KB, then
//             {"t":"ota","state":"done"} and a restart into the new firmware,
//             or {"t":"ota","state":"error","message":"..."} at any point.
//
// The new firmware is on trial until the receiver reconnects to it (or it has
// run for 10 minutes): if it crashes or restarts before that, the bootloader
// goes back to the previous one.
#include "bridge.h"
#include "json.h"

#include <stdio.h>
#include <string.h>
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "psa/crypto.h"

static const char *TAG = "ota";

#define REPORT_EVERY (128 * 1024)
#define TRIAL_MS     (10 * 60 * 1000)

static bool s_active, s_trial;
static esp_ota_handle_t s_h;
static const esp_partition_t *s_part;
static size_t s_size, s_got, s_next_report;
static uint8_t s_want[32];
static psa_hash_operation_t s_hash;
static esp_timer_handle_t s_restart, s_trial_timer;

static void reply(const char *state, const char *message)
{
    char buf[200];
    jw_t w;
    jw_begin(&w, buf, sizeof(buf));
    jw_str(&w, "t", "ota");
    jw_str(&w, "state", state);
    if (message) jw_str(&w, "message", message);
    if (!strcmp(state, "progress")) jw_int(&w, "got", (long long)s_got);
    if (jw_end(&w)) link_send_json(buf);
}

static void stop(void)
{
    if (!s_active) return;
    s_active = false;
    esp_ota_abort(s_h);
    psa_hash_abort(&s_hash);
}

static void fail(const char *message)
{
    ESP_LOGW(TAG, "update failed: %s", message);
    stop();
    reply("error", message);
}

static int hexval(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static void do_restart(void *arg)
{
    esp_restart();
}

void ota_start(const char *js, size_t len)
{
    stop();
    long long size;
    char hex[72];
    if (!js_int(js, len, "size", &size) || !js_str(js, len, "sha256", hex, sizeof(hex)) || strlen(hex) != 64) {
        fail("The update request is incomplete");
        return;
    }
    for (int i = 0; i < 32; i++) {
        int a = hexval(hex[2 * i]), b = hexval(hex[2 * i + 1]);
        if (a < 0 || b < 0) {
            fail("The update request is incomplete");
            return;
        }
        s_want[i] = (uint8_t)(a << 4 | b);
    }
    if (calls_busy()) {
        fail("The bridge is carrying a call: update it after the call");
        return;
    }
    s_part = esp_ota_get_next_update_partition(NULL);
    if (!s_part) {
        fail("This bridge can't update over Wi-Fi yet: flash it over USB once");
        return;
    }
    if (size < 1024 || (size_t)size > s_part->size) {
        fail("That file is the wrong size for bridge firmware");
        return;
    }
    if (esp_ota_begin(s_part, OTA_WITH_SEQUENTIAL_WRITES, &s_h) != ESP_OK) {
        reply("error", "Couldn't prepare the flash for the update");
        return;
    }
    s_hash = psa_hash_operation_init();
    if (psa_hash_setup(&s_hash, PSA_ALG_SHA_256) != PSA_SUCCESS) {
        esp_ota_abort(s_h);
        reply("error", "Couldn't start checking the update");
        return;
    }
    s_active = true;
    s_size = size;
    s_got = 0;
    s_next_report = REPORT_EVERY;
    ESP_LOGI(TAG, "receiving new firmware (%u bytes) into %s", (unsigned)s_size, s_part->label);
    reply("ready", NULL);
}

void ota_chunk(const uint8_t *p, size_t n)
{
    if (!s_active) return;
    if (s_got + n > s_size) {
        fail("More data came than announced");
        return;
    }
    if (esp_ota_write(s_h, p, n) != ESP_OK) {
        fail("Writing the update to flash failed");
        return;
    }
    psa_hash_update(&s_hash, p, n);
    s_got += n;
    if (s_got >= s_next_report && s_got < s_size) {
        s_next_report += REPORT_EVERY;
        reply("progress", NULL);
    }
    if (s_got < s_size) return;

    uint8_t got[32];
    size_t glen = 0;
    bool same = psa_hash_finish(&s_hash, got, sizeof(got), &glen) == PSA_SUCCESS && glen == 32 &&
                memcmp(got, s_want, 32) == 0;
    s_active = false;
    if (!same) {
        esp_ota_abort(s_h);
        reply("error", "The update arrived damaged (checksum mismatch)");
        return;
    }
    if (esp_ota_end(s_h) != ESP_OK) {  // also checks it's a valid ESP32 image
        reply("error", "That file isn't firmware for this bridge");
        return;
    }
    if (esp_ota_set_boot_partition(s_part) != ESP_OK) {
        reply("error", "Couldn't switch to the new firmware");
        return;
    }
    ESP_LOGI(TAG, "new firmware written: restarting into it");
    reply("done", NULL);
    esp_timer_start_once(s_restart, 1500 * 1000);  // let the reply go out first
}

void ota_link_down(void)
{
    if (s_active) {
        ESP_LOGW(TAG, "update interrupted: the receiver disconnected");
        stop();
    }
}

static void confirm(void *arg)
{
    if (!s_trial) return;
    s_trial = false;
    esp_ota_mark_app_valid_cancel_rollback();
    ESP_LOGI(TAG, "new firmware kept");
}

void ota_confirm(void)
{
    if (s_trial) confirm(NULL);
}

void ota_init(void)
{
    esp_timer_create_args_t ra = { .callback = do_restart, .name = "ota_restart" };
    esp_timer_create(&ra, &s_restart);
    const esp_partition_t *run = esp_ota_get_running_partition();
    esp_ota_img_states_t st;
    if (run && esp_ota_get_state_partition(run, &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
        s_trial = true;
        ESP_LOGI(TAG, "new firmware on trial: it's kept once the receiver connects");
        esp_timer_create_args_t ta = { .callback = confirm, .name = "ota_trial" };
        esp_timer_create(&ta, &s_trial_timer);
        esp_timer_start_once(s_trial_timer, (uint64_t)TRIAL_MS * 1000);
    }
    ESP_LOGI(TAG, "firmware %s running from %s", BRIDGE_VERSION, run ? run->label : "?");
}
