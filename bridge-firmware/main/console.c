// Setup over the USB cable (115200 baud): Wi-Fi networks, the pairing code,
// Bluetooth pairing, status. Type 'help' for the list.
#include "bridge.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "esp_console.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_system.h"

static int cmd_status(int argc, char **argv)
{
    char buf[256];
    printf("SmsMail call bridge %s\n", BRIDGE_VERSION);
    wifi_describe(buf, sizeof(buf));
    printf("  Wi-Fi:          %s\n", buf);
    link_describe(buf, sizeof(buf));
    printf("  Receiver phone: %s\n", buf);
    calls_describe(buf, sizeof(buf));
    printf("  SIM phone:      %s\n", buf);
    printf("  Pairing code:   %s\n", cfg_has_code() ? "set" : "NOT set (use 'code')");
    printf("  Free memory:    %u bytes\n", (unsigned)heap_caps_get_free_size(MALLOC_CAP_8BIT));
    return 0;
}

static int cmd_wifi(int argc, char **argv)
{
    const char *sub = argc > 1 ? argv[1] : "list";
    if (strcmp(sub, "add") == 0 && (argc == 3 || argc == 4)) {
        const char *pass = argc == 4 ? argv[3] : "";
        if (!cfg_add_net(argv[2], pass)) {
            printf("Not saved: the name must be 1-32 characters and the password 8-64 (or none).\n");
            return 1;
        }
        printf("Saved \"%s\". Joining the best saved network...\n", argv[2]);
        wifi_kick();
        return 0;
    }
    if (strcmp(sub, "del") == 0 && argc == 3) {
        printf(cfg_del_net(argv[2]) ? "Removed \"%s\".\n" : "No saved network \"%s\".\n", argv[2]);
        return 0;
    }
    if (strcmp(sub, "clear") == 0) {
        cfg_clear_nets();
        printf("All saved networks removed.\n");
        return 0;
    }
    if (strcmp(sub, "list") == 0) {
        wifi_net_t nets[MAX_NETS];
        int n = cfg_nets(nets, MAX_NETS);
        if (!n) printf("No networks saved. Add one: wifi add \"Network name\" password\n");
        for (int i = 0; i < n; i++) printf("  %s%s\n", nets[i].ssid, nets[i].pass[0] ? "" : " (open)");
        char buf[256];
        wifi_describe(buf, sizeof(buf));
        printf("Now: %s\n", buf);
        return 0;
    }
    printf("Usage:\n"
           "  wifi add \"<name>\" [password]   save a network (home Wi-Fi or the SIM phone's hotspot)\n"
           "  wifi del \"<name>\"              forget one\n"
           "  wifi list | wifi clear\n");
    return 1;
}

static int cmd_code(int argc, char **argv)
{
    if (argc == 1) {
        printf("Pairing code is %s.\n", cfg_has_code() ? "set" : "not set");
        printf("Enter the code shown on the SIM phone (SmsMail > pairing): code ABCD-EFGH-JKMN-PQRS\n");
        return 0;
    }
    if (argc == 2 && strcmp(argv[1], "clear") == 0) {
        cfg_clear_code();
        link_drop();
        printf("Pairing code removed.\n");
        return 0;
    }
    // Accept it split over several words too.
    char joined[64] = "";
    for (int i = 1; i < argc; i++) strlcat(joined, argv[i], sizeof(joined));
    if (!cfg_set_code(joined)) {
        printf("That isn't a valid code: it's 16 letters and digits, like ABCD-EFGH-JKMN-PQRS.\n");
        return 1;
    }
    link_drop();  // a connection made with the old code goes
    printf("Pairing code saved.\n");
    return 0;
}

static int cmd_pair(int argc, char **argv)
{
    int s = argc > 1 ? atoi(argv[1]) : 180;
    if (s <= 0) s = 180;
    calls_pairing(s);
    printf("For the next %d seconds, open Bluetooth on the SIM phone and pair \"%s\".\n", s, BT_NAME);
    return 0;
}

static int cmd_forget(int argc, char **argv)
{
    calls_forget();
    printf("Forgot every paired phone. Pairing is open until a phone pairs.\n");
    return 0;
}

static int cmd_reboot(int argc, char **argv)
{
    esp_restart();
    return 0;
}

static int cmd_log(int argc, char **argv)
{
    bool quiet = argc > 1 && strcmp(argv[1], "off") == 0;
    esp_log_level_set("*", quiet ? ESP_LOG_WARN : ESP_LOG_INFO);
    printf("Logging %s.\n", quiet ? "warnings only" : "on");
    return 0;
}

static void reg(const char *name, const char *help, esp_console_cmd_func_t fn)
{
    const esp_console_cmd_t c = { .command = name, .help = help, .func = fn };
    ESP_ERROR_CHECK(esp_console_cmd_register(&c));
}

void console_start(void)
{
    esp_console_repl_t *repl = NULL;
    esp_console_repl_config_t rc = ESP_CONSOLE_REPL_CONFIG_DEFAULT();
    rc.prompt = "bridge>";
    rc.max_cmdline_length = 256;
    esp_console_dev_uart_config_t uc = ESP_CONSOLE_DEV_UART_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_console_new_repl_uart(&uc, &rc, &repl));

    esp_console_register_help_command();
    reg("status", "Show Wi-Fi, receiver phone, SIM phone and call state", cmd_status);
    reg("wifi", "Saved networks: wifi add \"<name>\" [password] | del \"<name>\" | list | clear", cmd_wifi);
    reg("code", "Set the pairing code shown on the SIM phone: code ABCD-EFGH-JKMN-PQRS | code clear", cmd_code);
    reg("pair", "Let a phone pair over Bluetooth for a while: pair [seconds] (default 180)", cmd_pair);
    reg("forget", "Forget the paired SIM phone and open pairing", cmd_forget);
    reg("log", "log on | log off (warnings only)", cmd_log);
    reg("reboot", "Restart the bridge", cmd_reboot);

    printf("\nSmsMail call bridge %s. Type 'help' for commands, 'status' for the state.\n", BRIDGE_VERSION);
    wifi_net_t nets[MAX_NETS];
    if (!cfg_nets(nets, MAX_NETS)) printf("  -> No Wi-Fi saved yet: wifi add \"<name>\" <password>\n");
    if (!cfg_has_code()) printf("  -> No pairing code yet: code <the code shown on the SIM phone>\n");
    if (calls_pairing_open()) printf("  -> Pair \"%s\" in the SIM phone's Bluetooth settings.\n", BT_NAME);
    ESP_ERROR_CHECK(esp_console_start_repl(repl));
}
