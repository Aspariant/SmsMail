idf_component_register(
    SRCS "main.c" "config.c" "crypto.c" "json.c" "wifi.c" "link.c" "calls.c" "console.c" "ota.c"
    INCLUDE_DIRS "."
    PRIV_REQUIRES nvs_flash esp_wifi esp_netif esp_event bt mbedtls console esp_timer
                  esp_driver_gpio lwip esp_hw_support app_update)
