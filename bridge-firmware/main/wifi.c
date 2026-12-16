// Joins whichever saved network is in range (the home Wi-Fi or the SIM phone's
// hotspot), strongest first, and keeps trying when it drops.
#include "bridge.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_netif_sntp.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"

static const char *TAG = "wifi";

#define GOT_IP BIT0
#define LOST   BIT1
#define KICK   BIT2   // a network was added: try again now

static EventGroupHandle_t s_ev;
static esp_netif_t *s_netif;
static char s_ssid[33];
static bool s_sntp;
static volatile uint8_t s_reason;   // why the last join failed, 0 if it didn't
static volatile int s_fails;
static volatile int s_seen;         // signal of the network being tried in the last scan, 0 if not seen        // failed joins in a row, for the retry delay

// The last join failure in plain words, for 'status' and the log.
static const char *reason_text(int r)
{
    switch (r) {
    case WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_AUTH_FAIL:
        return "the password was rejected: check it with 'wifi add' again";
    case WIFI_REASON_AUTH_EXPIRE:
    case WIFI_REASON_BEACON_TIMEOUT:
        return "the router stopped answering: the signal is probably too weak, move the bridge closer";
    case WIFI_REASON_NO_AP_FOUND:
    case WIFI_REASON_NO_AP_FOUND_W_COMPATIBLE_SECURITY:
    case WIFI_REASON_NO_AP_FOUND_IN_AUTHMODE_THRESHOLD:
    case WIFI_REASON_NO_AP_FOUND_IN_RSSI_THRESHOLD:
        return "network not found: check the name (exact spelling and capitals) and that it is 2.4 GHz";
    default:
        return NULL;
    }
}

static void on_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        wifi_event_sta_disconnected_t *d = data;
        // Our own esp_wifi_disconnect() reports ASSOC_LEAVE or STA_LEAVING: keep the real reason.
        if (d->reason != WIFI_REASON_ASSOC_LEAVE && d->reason != WIFI_REASON_STA_LEAVING) s_reason = d->reason;
        xEventGroupClearBits(s_ev, GOT_IP);
        xEventGroupSetBits(s_ev, LOST);
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *e = data;
        ESP_LOGI(TAG, "on \"%s\" as " IPSTR, s_ssid, IP2STR(&e->ip_info.ip));
        s_reason = 0;
        s_fails = 0;
        xEventGroupClearBits(s_ev, LOST);
        xEventGroupSetBits(s_ev, GOT_IP);
        if (!s_sntp) {
            // Only so missed-call times are right; everything works without it.
            s_sntp = true;
            esp_sntp_config_t c = ESP_NETIF_SNTP_DEFAULT_CONFIG("pool.ntp.org");
            esp_netif_sntp_init(&c);
        }
    }
}

// The saved network to try next: the strongest one in range, otherwise (it may
// be hidden) the next one in turn.
static bool pick(wifi_net_t *out)
{
    static int rr;
    wifi_net_t nets[MAX_NETS];
    int n = cfg_nets(nets, MAX_NETS);
    if (n == 0) return false;

    int best = -1, best_rssi = -1000;
    wifi_scan_config_t sc = { .show_hidden = false };
    if (esp_wifi_scan_start(&sc, true) == ESP_OK) {
        uint16_t count = 24;
        wifi_ap_record_t *aps = calloc(count, sizeof(wifi_ap_record_t));
        if (aps && esp_wifi_scan_get_ap_records(&count, aps) == ESP_OK) {
            for (int i = 0; i < count; i++) {
                for (int j = 0; j < n; j++) {
                    if (strcmp((const char *)aps[i].ssid, nets[j].ssid) == 0 && aps[i].rssi > best_rssi) {
                        best = j;
                        best_rssi = aps[i].rssi;
                    }
                }
            }
        } else {
            esp_wifi_clear_ap_list();
        }
        free(aps);
    }
    s_seen = best >= 0 ? best_rssi : 0;
    if (best < 0) best = rr++ % n;
    *out = nets[best];
    return true;
}

static void wifi_task(void *arg)
{
    for (;;) {
        if (xEventGroupGetBits(s_ev) & GOT_IP) {
            xEventGroupWaitBits(s_ev, LOST, pdTRUE, pdFALSE, portMAX_DELAY);
            ESP_LOGW(TAG, "disconnected from \"%s\"", s_ssid);
            continue;
        }
        wifi_net_t net;
        if (!pick(&net)) {
            // Nothing saved yet: the console says how to add one.
            vTaskDelay(pdMS_TO_TICKS(5000));
            continue;
        }
        wifi_config_t wc = { 0 };
        memcpy(wc.sta.ssid, net.ssid, sizeof(wc.sta.ssid));
        memcpy(wc.sta.password, net.pass, sizeof(wc.sta.password));
        wc.sta.threshold.authmode = net.pass[0] ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
        wc.sta.pmf_cfg.capable = true;
        strcpy(s_ssid, net.ssid);
        ESP_LOGI(TAG, "joining \"%s\"", s_ssid);
        esp_wifi_disconnect();
        s_reason = 0;
        xEventGroupClearBits(s_ev, LOST);
        esp_wifi_set_config(WIFI_IF_STA, &wc);
        esp_wifi_connect();
        EventBits_t b = xEventGroupWaitBits(s_ev, GOT_IP, pdFALSE, pdFALSE, pdMS_TO_TICKS(20000));
        if (!(b & GOT_IP)) {
            const char *why = reason_text(s_reason);
            if (why) ESP_LOGW(TAG, "couldn't join \"%s\": %s", s_ssid, why);
            else ESP_LOGW(TAG, "couldn't join \"%s\" (reason %d)", s_ssid, s_reason);
            esp_wifi_disconnect();
            // Each try scans every channel, which also stalls Bluetooth (they
            // share the radio), so back off: 3 s, 6 s, 12 s, ... up to a minute.
            int wait = 3000 << (s_fails < 5 ? s_fails : 5);
            if (wait > 60000) wait = 60000;
            if (s_fails < 100) s_fails++;
            xEventGroupWaitBits(s_ev, KICK, pdTRUE, pdFALSE, pdMS_TO_TICKS(wait));
        }
    }
}

void wifi_start(void)
{
    s_ev = xEventGroupCreate();
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    s_netif = esp_netif_create_default_wifi_sta();
    esp_netif_set_hostname(s_netif, "smsmail-bridge");

    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));
    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, on_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, on_event, NULL));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    ESP_ERROR_CHECK(esp_wifi_start());
    // Bluetooth shares the radio, which needs Wi-Fi modem sleep.
    esp_wifi_set_ps(WIFI_PS_MIN_MODEM);
    xTaskCreate(wifi_task, "wifi", 4096, NULL, 5, NULL);
}

int wifi_rssi(void)
{
    wifi_ap_record_t ap;
    if (wifi_up() && esp_wifi_sta_get_ap_info(&ap) == ESP_OK) return ap.rssi;
    return 0;
}

bool wifi_up(void)
{
    return s_ev && (xEventGroupGetBits(s_ev) & GOT_IP);
}

void wifi_kick(void)
{
    // Disconnecting makes the task pick a network again.
    s_fails = 0;
    if (s_ev) xEventGroupSetBits(s_ev, KICK);
    esp_wifi_disconnect();
}

void wifi_describe(char *buf, size_t cap)
{
    if (!wifi_up()) {
        wifi_net_t nets[MAX_NETS];
        int r = s_reason;
        const char *why = reason_text(r);
        if (!cfg_nets(nets, MAX_NETS)) snprintf(buf, cap, "not connected (no network saved: use 'wifi add')");
        else if (why) snprintf(buf, cap, "not connected to \"%s\": %s", s_ssid, why);
        else if (r) snprintf(buf, cap, "not connected to \"%s\" (reason %d)", s_ssid, r);
        else snprintf(buf, cap, "not connected (trying \"%s\")", s_ssid);
        size_t len = strlen(buf);
        int seen = s_seen;
        if (len < cap) {
            if (!seen) snprintf(buf + len, cap - len, "\n                  last scan: not seen at all (too far, wrong name, or 5 GHz only)");
            else snprintf(buf + len, cap - len, "\n                  last scan: signal %d dBm%s", seen,
                          seen < -85 ? " (too weak: move the bridge closer)" : seen < -75 ? " (weak)" : "");
        }
        return;
    }
    esp_netif_ip_info_t ip = { 0 };
    esp_netif_get_ip_info(s_netif, &ip);
    wifi_ap_record_t ap = { 0 };
    int rssi = esp_wifi_sta_get_ap_info(&ap) == ESP_OK ? ap.rssi : 0;
    snprintf(buf, cap, "\"%s\", " IPSTR ", signal %d dBm%s", s_ssid, IP2STR(&ip.ip), rssi,
             rssi < -80 ? " (weak: calls may break up)" : "");
}
