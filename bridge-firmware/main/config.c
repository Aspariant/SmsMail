// Settings kept in flash (NVS namespace "bridge"): known Wi-Fi networks, the
// pairing code shared with the receiver phone, and the SIM phone's Bluetooth
// address. Bluetooth link keys are kept by the Bluetooth stack itself.
#include "bridge.h"
#include "crypto.h"

#include <ctype.h>
#include <string.h>
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "nvs.h"

static const char *TAG = "config";
static const char *NS = "bridge";
static const char *ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
#define CODE_LEN 16

static SemaphoreHandle_t s_mx;
static wifi_net_t s_nets[MAX_NETS];
static int s_nnets;
static char s_code[CODE_LEN + 1];
static uint8_t s_secret[32];
static bool s_has_secret;
static uint8_t s_phone[6];
static bool s_has_phone;

#define LOCK()   xSemaphoreTake(s_mx, portMAX_DELAY)
#define UNLOCK() xSemaphoreGive(s_mx)

// secret = HMAC-SHA256(key = "smsmail-pair-v1", code), as PairCrypto.secretFromCode.
static void derive(void)
{
    static const char label[] = "smsmail-pair-v1";
    part_t p = PART(s_code, strlen(s_code));
    sm_hmac(label, sizeof(label) - 1, &p, 1, s_secret);
    s_has_secret = true;
}

static bool normalize(const char *in, char out[CODE_LEN + 1])
{
    size_t n = 0;
    for (const char *p = in; *p; p++) {
        if (!isalnum((unsigned char)*p)) continue;  // spaces, dashes
        if (n == CODE_LEN) return false;
        char c = (char)toupper((unsigned char)*p);
        if (!strchr(ALPHABET, c)) return false;
        out[n++] = c;
    }
    out[n] = 0;
    return n == CODE_LEN;
}

static void save_nets(void)
{
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READWRITE, &h) != ESP_OK) return;
    if (s_nnets) nvs_set_blob(h, "nets", s_nets, s_nnets * sizeof(wifi_net_t));
    else nvs_erase_key(h, "nets");
    nvs_commit(h);
    nvs_close(h);
}

void cfg_init(void)
{
    s_mx = xSemaphoreCreateMutex();
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READONLY, &h) != ESP_OK) {
        ESP_LOGI(TAG, "no settings yet");
        return;
    }
    size_t sz = sizeof(s_nets);
    if (nvs_get_blob(h, "nets", s_nets, &sz) == ESP_OK) s_nnets = sz / sizeof(wifi_net_t);
    sz = sizeof(s_code);
    if (nvs_get_str(h, "code", s_code, &sz) == ESP_OK && strlen(s_code) == CODE_LEN) derive();
    sz = sizeof(s_phone);
    if (nvs_get_blob(h, "phone", s_phone, &sz) == ESP_OK && sz == 6) s_has_phone = true;
    nvs_close(h);
    ESP_LOGI(TAG, "%d Wi-Fi network(s), pairing code %s, phone %s", s_nnets,
             s_has_secret ? "set" : "NOT set", s_has_phone ? "known" : "not paired");
}

int cfg_nets(wifi_net_t *out, int max)
{
    LOCK();
    int n = s_nnets < max ? s_nnets : max;
    memcpy(out, s_nets, n * sizeof(wifi_net_t));
    UNLOCK();
    return n;
}

bool cfg_add_net(const char *ssid, const char *pass)
{
    size_t sl = strlen(ssid), pl = strlen(pass);
    if (sl == 0 || sl > 32 || pl > 64 || (pl > 0 && pl < 8)) return false;
    LOCK();
    int i;
    for (i = 0; i < s_nnets; i++) {
        if (strcmp(s_nets[i].ssid, ssid) == 0) break;
    }
    if (i == s_nnets) {
        if (s_nnets == MAX_NETS) {
            // Full: drop the oldest.
            memmove(&s_nets[0], &s_nets[1], (MAX_NETS - 1) * sizeof(wifi_net_t));
            i = MAX_NETS - 1;
        } else {
            s_nnets++;
        }
    }
    memset(&s_nets[i], 0, sizeof(wifi_net_t));
    memcpy(s_nets[i].ssid, ssid, sl);
    memcpy(s_nets[i].pass, pass, pl);
    save_nets();
    UNLOCK();
    return true;
}

bool cfg_del_net(const char *ssid)
{
    bool found = false;
    LOCK();
    for (int i = 0; i < s_nnets; i++) {
        if (strcmp(s_nets[i].ssid, ssid) == 0) {
            memmove(&s_nets[i], &s_nets[i + 1], (s_nnets - i - 1) * sizeof(wifi_net_t));
            s_nnets--;
            found = true;
            break;
        }
    }
    if (found) save_nets();
    UNLOCK();
    return found;
}

void cfg_clear_nets(void)
{
    LOCK();
    s_nnets = 0;
    save_nets();
    UNLOCK();
}

bool cfg_set_code(const char *input)
{
    char code[CODE_LEN + 1];
    if (!normalize(input, code)) return false;
    LOCK();
    strcpy(s_code, code);
    derive();
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, "code", s_code);
        nvs_commit(h);
        nvs_close(h);
    }
    UNLOCK();
    return true;
}

void cfg_clear_code(void)
{
    LOCK();
    s_code[0] = 0;
    memset(s_secret, 0, sizeof(s_secret));
    s_has_secret = false;
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_erase_key(h, "code");
        nvs_commit(h);
        nvs_close(h);
    }
    UNLOCK();
}

bool cfg_has_code(void)
{
    return s_has_secret;
}

bool cfg_secret(uint8_t out[32])
{
    LOCK();
    bool ok = s_has_secret;
    if (ok) memcpy(out, s_secret, 32);
    UNLOCK();
    return ok;
}

bool cfg_phone(uint8_t bda[6])
{
    LOCK();
    bool ok = s_has_phone;
    if (ok) memcpy(bda, s_phone, 6);
    UNLOCK();
    return ok;
}

void cfg_set_phone(const uint8_t bda[6])
{
    LOCK();
    if (!s_has_phone || memcmp(s_phone, bda, 6) != 0) {
        memcpy(s_phone, bda, 6);
        s_has_phone = true;
        nvs_handle_t h;
        if (nvs_open(NS, NVS_READWRITE, &h) == ESP_OK) {
            nvs_set_blob(h, "phone", s_phone, 6);
            nvs_commit(h);
            nvs_close(h);
        }
    }
    UNLOCK();
}

void cfg_clear_phone(void)
{
    LOCK();
    s_has_phone = false;
    nvs_handle_t h;
    if (nvs_open(NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_erase_key(h, "phone");
        nvs_commit(h);
        nvs_close(h);
    }
    UNLOCK();
}
