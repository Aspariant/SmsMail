// SmsMail call bridge: an ESP32 that pairs with the SIM phone over Bluetooth
// as a hands-free unit and relays its calls (ringing, answer, reject, dial,
// two-way audio) to the receiver phone over Wi-Fi, encrypted with the same
// pairing code the two phones use.
//
// LED (GPIO 2): fast blink = pairing open; short blink every 2 s = SIM phone
// not connected; slow blink = SIM phone connected, receiver not; steady = ready.
// Hold BOOT (GPIO 0) for 3 s to open Bluetooth pairing for 3 minutes.
#include "bridge.h"
#include "crypto.h"

#include <sys/time.h>
#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"

#define LED_GPIO    GPIO_NUM_2
#define BUTTON_GPIO GPIO_NUM_0

int64_t now_ms(void)
{
    return esp_timer_get_time() / 1000;
}

int64_t epoch_ms(void)
{
    struct timeval tv;
    gettimeofday(&tv, NULL);
    if (tv.tv_sec < 1700000000) return 0;  // not set yet
    return (int64_t)tv.tv_sec * 1000 + tv.tv_usec / 1000;
}

static void led_task(void *arg)
{
    gpio_reset_pin(LED_GPIO);
    gpio_set_direction(LED_GPIO, GPIO_MODE_OUTPUT);
    gpio_reset_pin(BUTTON_GPIO);
    gpio_set_direction(BUTTON_GPIO, GPIO_MODE_INPUT);
    gpio_set_pull_mode(BUTTON_GPIO, GPIO_PULLUP_ONLY);

    unsigned t = 0;
    int64_t down_since = 0;
    bool fired = false;
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(50));
        t++;
        if (gpio_get_level(BUTTON_GPIO) == 0) {
            if (!down_since) down_since = now_ms();
            if (!fired && now_ms() - down_since > 3000) {
                fired = true;
                calls_pairing(180);
            }
        } else {
            down_since = 0;
            fired = false;
        }
        bool on;
        if (calls_pairing_open()) on = (t / 2) % 2;
        else if (calls_phone() != PHONE_CONNECTED) on = t % 40 == 0;
        else if (!link_connected()) on = (t / 10) % 2;
        else on = true;
        gpio_set_level(LED_GPIO, on);
    }
}

void app_main(void)
{
    esp_err_t e = nvs_flash_init();
    if (e == ESP_ERR_NVS_NO_FREE_PAGES || e == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        e = nvs_flash_init();
    }
    ESP_ERROR_CHECK(e);
    crypto_init();
    ota_init();
    cfg_init();
    wifi_start();
    calls_start();
    link_start();
    xTaskCreate(led_task, "led", 2048, NULL, 3, NULL);
    console_start();
}
