// Shared declarations for the SmsMail call bridge firmware.
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define BRIDGE_VERSION  "1.3"
#define BRIDGE_TCP_PORT 8768   // the SIM phone uses 8766/8767; the bridge gets its own pair
#define BRIDGE_UDP_PORT 8769
#define BT_NAME         "SmsMail Bridge"

// ---- main.c ----
int64_t now_ms(void);     // monotonic, since boot
int64_t epoch_ms(void);   // wall clock, 0 until it has been set over the network

// ---- config.c: settings kept in flash ----
#define MAX_NETS 4
typedef struct {
    char ssid[33];
    char pass[65];
} wifi_net_t;

void cfg_init(void);
int  cfg_nets(wifi_net_t *out, int max);
bool cfg_add_net(const char *ssid, const char *pass);
bool cfg_del_net(const char *ssid);
void cfg_clear_nets(void);
bool cfg_set_code(const char *input);  // false if it isn't a valid pairing code
void cfg_clear_code(void);
bool cfg_has_code(void);
bool cfg_secret(uint8_t out[32]);      // false if no pairing code is set
bool cfg_phone(uint8_t bda[6]);
void cfg_set_phone(const uint8_t bda[6]);
void cfg_clear_phone(void);

// ---- wifi.c ----
void wifi_start(void);
bool wifi_up(void);
void wifi_kick(void);                  // forget the current network and pick again
void wifi_describe(char *buf, size_t cap);
int  wifi_rssi(void);                  // dBm, 0 when not connected

// ---- link.c: the encrypted connection to the receiver phone ----
void   link_start(void);
bool   link_connected(void);
bool   link_send_json(const char *json);             // copies; false if not connected
void   link_audio_down(const int16_t *pcm, size_t n); // 16 kHz samples towards the receiver
size_t link_audio_up_avail(void);                    // 16 kHz samples waiting from the receiver
size_t link_audio_up_read(int16_t *out, size_t n);
void   link_audio_up_skip(size_t n);
void   link_drop(void);                              // close the current connection
void   link_describe(char *buf, size_t cap);
void   link_set_echo(bool on);                       // test: send the receiver's audio straight back
typedef struct {
    bool udp;                                        // the receiver's UDP address is known
    uint32_t rx, lost, late, tx, txfail;             // audio packets
} link_stats_t;
void   link_stats(link_stats_t *st);

// ---- calls.c: Bluetooth hands-free link to the SIM phone ----
typedef enum { PHONE_NONE, PHONE_CONNECTING, PHONE_CONNECTED } phone_state_t;

void calls_start(void);
void calls_on_link_up(void);
void calls_on_link_down(void);
void calls_on_json(const char *js, size_t len);
void calls_pairing(int seconds);       // discoverable for this long
bool calls_pairing_open(void);
void calls_forget(void);               // drop every paired phone
phone_state_t calls_phone(void);
bool calls_busy(void);                 // a call is going on
void calls_describe(char *buf, size_t cap);

// ---- ota.c: firmware updates over Wi-Fi from the receiver app ----
void ota_init(void);
void ota_start(const char *js, size_t len);  // {"t":"ota",...}
void ota_chunk(const uint8_t *p, size_t n);  // type 3 frames
void ota_link_down(void);
void ota_confirm(void);                      // the receiver connected: keep this firmware

// ---- console.c ----
void console_start(void);
