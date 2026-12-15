# SmsMail call bridge (ESP32 firmware)

An ESP32 that connects to the SIM phone over Bluetooth as a hands-free unit, like a car kit. It relays the phone's calls to the receiver phone over Wi-Fi:

- ringing, with the caller's number;
- answer, reject and hang up;
- dialling and keypad tones;
- two-way call audio.

The phone itself carries the call, so this works on any Android version, including the GT-I9105. It needs no app permissions, no root and no accessibility tricks on the SIM phone.

Texts still go through the SmsMail app on the SIM phone. The bridge only handles calls.

> **Status:** the firmware runs on the AR-284 board. Calls ring and connect through a real phone (Galaxy A35). Firmware 1.0 carried call audio over TCP, which broke up and dropped calls. 1.1 moved call audio to UDP. 1.3 (installed over Wi-Fi) passes the audio tests with no dropouts in either direction (45 ms of gaps toward the SIM phone in 46 s), but has not carried a real phone call yet.

## Hardware

Use an **original ESP32** board: ESP32-WROOM-32, ESP-32S or ESP32-D0WD, such as the Fortor AR-284 "ESP32 ESP-32S Dual-Mode". Only the original ESP32 has Classic Bluetooth.

These chips **won't work**, because they only have Bluetooth LE: ESP32-C3, C5, C6, S2 and S3.

You also need a micro-USB data cable and a 5 V USB power supply to run the bridge permanently.

## Build

The ESP-IDF v6.1.1 toolkit is installed in `~/esp/esp-idf-v6.1.1`, and its tools in `~/.espressif`.

```bash
. ~/esp/esp-idf-v6.1.1/export.sh
```

```bash
cd ~/Documents/SmsMail/bridge-firmware && idf.py build
```

## Flash

1. Plug the board in. It shows up as `/dev/ttyUSB0`, through its CP2102 or CH340 USB chip.
2. If you get "permission denied", add yourself to the serial group once, then log out and back in:

```bash
sudo usermod -aG uucp $USER
```

3. Flash the board and open its console:

```bash
idf.py -p /dev/ttyUSB0 -b 115200 flash monitor
```

The `-b 115200` matters: this board's USB chip fails at the default faster speed ("Failed to start stub flasher"). A full flash takes about 80 seconds. If flashing stops at "Connecting...", hold the board's **BOOT** button until it starts writing. If it still fails to start the stub flasher, run it again or add `--no-stub` to an `esptool` command. Leave the monitor with `Ctrl+]`.

You only need USB once. Firmware 1.1 and later can be updated over Wi-Fi.

### Updating over Wi-Fi

From 1.1 on, the flash holds two firmware slots (`partitions.csv`). The receiver app sends new firmware to the slot that isn't running, and the bridge restarts into it. The bridge keeps the new firmware once the receiver reconnects, or after 10 minutes. If the new firmware crashes or restarts before then, the bridge goes back to the old one. Settings (Wi-Fi, pairing code, Bluetooth pairing) aren't touched.

1. Build (`idf.py build`), and copy `build/smsmail-bridge.bin` to the receiver phone.
2. In the receiver app: **Settings → Update call bridge firmware**, then choose the file. It takes about 10 seconds. Updates are refused during a call.

With adb and a debug build of the app:

```bash
adb push build/smsmail-bridge.bin /sdcard/Android/data/app.smsmail/files/
```

```bash
adb shell am start -n app.smsmail/.BridgeUpdateActivity --es file smsmail-bridge.bin
```

The first move from 1.0 to the two-slot layout has to be over USB, with `idf.py flash` (it writes the new partition table too).

## Setup

Type these into the console (`idf.py -p /dev/ttyUSB0 monitor`). Settings are kept in flash across power loss.

1. **Wi-Fi.** Save the home network and/or the SIM phone's hotspot. Up to 4 networks are kept, and the bridge joins the strongest one in range.

    ```
    wifi add "Home network" thepassword
    wifi add "Galaxy A35 hotspot" hotspotpassword
    ```

    For the hotspot, set its band to **2.4 GHz** on the phone (*Mobile Hotspot > Configure > Band*); the ESP32 can't use 5 GHz. The receiver phone must join the same hotspot.

    If `status` shows a weak signal (below about -80 dBm), move the bridge closer to the router, or use the hotspot: the SIM phone is always within Bluetooth range of the bridge anyway.

2. **Pairing code.** Use the code shown on the SIM phone in SmsMail under *Pairing code*. It's the same code the receiver phone uses.

    ```
    code ABCD-EFGH-JKMN-PQRS
    ```

3. **Bluetooth.** On first start, pairing is open. On the SIM phone, open *Settings > Bluetooth* and pair **SmsMail Bridge**, then confirm the prompt.
    - Keep **Calls** switched on for it.
    - You can deny contact sharing; the bridge doesn't use it.
    - To pair again later, hold **BOOT** for 3 seconds, or type `pair`. Pairing then stays open for 3 minutes.

4. Type `status` to check the setup. It shows:
    - the Wi-Fi network and IP address;
    - whether the receiver phone is connected;
    - the SIM phone's signal, battery and operator;
    - the call state;
    - free memory.

Other commands:

| Command | What it does |
| --- | --- |
| `wifi list` | Show the saved networks |
| `wifi del "<name>"` | Forget one network |
| `wifi clear` | Forget all networks |
| `code clear` | Remove the pairing code |
| `forget` | Unpair the SIM phone and open pairing |
| `log off` / `log on` | Hide or show the log messages |
| `reboot` | Restart the bridge |
| `help` | List the commands |

## LED (GPIO 2)

| LED | Meaning |
| --- | --- |
| fast blink | Bluetooth pairing is open |
| short blink every 2 s | the SIM phone isn't connected over Bluetooth |
| slow blink | the SIM phone is connected, the receiver isn't |
| steady | ready: both phones connected |

## How calls behave

- **Incoming call:** the receiver rings. If the receiver isn't connected, the bridge keeps the missed call (up to 16) and delivers it when the receiver connects.
- **Answered on the receiver:** the call audio moves to the bridge and is relayed both ways.
- **Answered on the SIM phone:** the bridge hands the audio straight back to the phone, so it doesn't steal calls you take on the phone.
- **Outgoing call from the receiver:** the SIM phone dials it, with ringback and audio relayed. Calls you make on the SIM phone itself stay on the phone.
- **Receiver drops mid-call** (Wi-Fi blip): the bridge holds the call for 15 s and the receiver shows *Reconnecting to the call bridge…*. If the receiver is back in time, the call carries on there; otherwise it continues on the SIM phone.
- **Audio moved to the phone** (the phone's "switch to phone" button): the receiver shows the call as taken on the SIM phone.
- **Call quality:**
    - 16 kHz wideband (mSBC) when the phone supports it, otherwise 8 kHz;
    - about 0.2–0.4 s of extra delay each way (jitter buffers on both sides);
    - Wi-Fi and Bluetooth share the ESP32's single radio, so a strong Wi-Fi signal at the **bridge** matters (the phones' signal doesn't tell you anything about it): aim for better than -75 dBm (`status`, or the audio test). During a call Bluetooth takes much of the radio's time and Wi-Fi has to doze, so packets get lost or arrive in bursts; the audio is built for that (UDP, 40 ms packets, missing ones filled in);
    - the bridge asks the SIM phone for full call volume (AT+VGS=15); the receiver levels the call up with automatic gain.

## Protocol (for the receiver app)

The protocol is the app's `SecureChannel` (`PairLink.kt`), unchanged. It uses the same pairing secret, handshake, keys and AES-256-GCM frames. The bridge takes the SIM phone's "sender" role. Only three things differ, so a receiver can hold one connection to each:

| | SIM phone | Bridge |
| --- | --- | --- |
| Handshake magic | `SMP1` | `SMB1` |
| TCP port | 8766 | **8768** |
| UDP discovery | `SMP1?` / `SMP1!` on 8767 | `SMB1?` / `SMB1!` on **8769** |

Messages from the bridge are the same JSON the SIM phone's app sends:

- `{"t":"call","state":"ringing|active|elsewhere|missed|ended","number","name":"","incoming","since","audio":"hfp"}`
    - `name` is always empty; the receiver looks the number up in its own contacts.
    - A repeated `ringing` updates the number.
- `{"t":"callError","message"}`
- `{"t":"status","bridge":true,"phone":"connected|connecting|disconnected","phoneName","canAnswer","canDial","call","signal","battery","service","operator","version",...}`
- `{"t":"item","q":"bm<n>","kind":"call","number","time","ago",...}`, a missed call. Answer it with `{"t":"ack","q"}`. `time` is 0 if the bridge's clock isn't set (it sets it over the internet when it can); `ago` is always milliseconds since the call.
- `{"t":"pong"}`, in reply to `{"t":"ping"}`. The receiver pings every 10 s; after 35 s of silence the bridge drops the link.

Commands the bridge accepts:

| Command | What it does |
| --- | --- |
| `ping`, `status` | Reply with `pong` / the status message |
| `answer` | Answer the ringing call |
| `decline`, `hangup` | Reject or end the call (AT+CHUP) |
| `dial {number}` | Dial; digits, `+`, `*` and `#` only |
| `dtmf {key}` | Send a keypad tone, sent by the phone (AT+VTS) |
| `audio {on}` | `on: true` takes over a call that is on the SIM phone; `on: false` hands it back |
| `ack {q}` | Clear a delivered missed call |
| `speaker` | Ignored |

| `test {mode}` | Audio test: `echo` sends the receiver's UDP audio straight back; `call` relays audio between the SIM phone and the receiver without a call (the SIM phone's app opens call audio for it); `off` |
| `stats` | Reply `{"t":"stats","rssi","udp","rx","lost","late","tx","txfail","sco","wideband","forwarding","starved","queue","gapms","heap","heapmin","up","reset"}`. `starved` counts the times Wi-Fi left the bridge short of audio for the SIM phone; the Bluetooth queue (`queue`, in ms) usually covers those. `gapms` is the audio the SIM phone really missed, in ms, since call audio started. `heapmin` is the lowest free memory since the bridge started, `up` its running time in seconds, and `reset` why it last started (`power on`, `restart`, `crash`, `watchdog`, `power dip`, ...) |
| `ota {size, sha256}` | Firmware update over the link: the bridge answers `{"t":"ota","state":"ready"}`, the receiver sends the image in type 3 frames, the bridge reports `progress` every 128 KB, then `done` (and restarts into it) or `error` with a `message` |

### Call audio (UDP, port 8769)

16 kHz mono signed 16-bit little-endian PCM, both ways, over UDP to and from the bridge's port 8769 (the discovery port):

- Keys: `ar2s = HMAC(K, "ar2s", nr, ns)` (receiver to bridge), `as2r = HMAC(K, "as2r", nr, ns)`, from the same handshake.
- Packet: `'A'` + seq (4 bytes, big-endian) + AES-256-GCM(kind + stamp (4 bytes) + PCM). The nonce is the seq, as the link's counter. A seq not above the last one is dropped.
- Kinds: 1 = audio (1280 bytes, 40 ms), 2 = hello (no PCM; the bridge answers with one), 3 = echo (test). Stamp: the sender's millisecond clock, returned unchanged in an echo.
- The bridge sends to the address its last valid packet came from, and only accepts packets from the connected receiver's IP. The receiver sends hellos until the bridge answers, then one every 10 s.
- Until UDP works, audio falls back to the TCP link: type 2 frames, 640 bytes per 20 ms.

## Receiver app support

The receiver app (`BridgeHub.kt`, the bridge loop in `PairService.kt`) finds the bridge by itself with the same pairing code and keeps a second connection to it, beside the one to the SIM phone's app.

- While the bridge is connected and has the SIM phone over Bluetooth, calls go through the bridge only. The SIM phone app's copy of the same call is ignored, so nothing rings twice. Texts always go through the SIM phone app.
- Each call stays on the link it started on. If the bridge link drops mid-call, the receiver waits up to 16 s for it to come back (the bridge holds the call 15 s), then leaves the call on the SIM phone.
- Call audio: UDP (`BridgeAudio.kt`), a jitter buffer that fills in missing packets, and automatic gain (`AudioPipe.kt`).
- *Settings → Test call audio* (both phones, `AudioTestActivity.kt`) measures the audio path without a call:
    - *Wi-Fi echo test*: the bridge sends the receiver's audio straight back. Tests Wi-Fi only.
    - *Full call path test*: start it on the receiver, then on the SIM phone. The SIM phone opens call audio to the bridge over Bluetooth, as in a call. Each phone sends a soft chord and counts the gaps in the other's. Only one test runs at a time, and leaving the test screen stops it.
    - Results show on screen and in `adb logcat -s SmsMailAudio`. From adb (debug builds): `am start -n app.smsmail/.AudioTestActivity --es mode echo|call|sco`.
- Keypad presses become real keypad tones sent by the SIM phone.
- *Move call to the SIM phone* hands a bridge call back to the phone. A call taken on the SIM phone shows a *Call on your SIM phone* notification with *Take over*.
- The receiver's status screen and its link notification show the bridge's state.

## Source layout

| File | Role |
| --- | --- |
| `main/main.c` | Startup, LED and BOOT button |
| `main/calls.c` | Bluetooth hands-free link, call state, audio resampling and jitter buffer |
| `main/link.c` | Encrypted receiver link: handshake, frames, discovery, heartbeat |
| `main/crypto.c` | HMAC-SHA256 and AES-256-GCM (PSA Crypto, mbedTLS 4) |
| `main/wifi.c` | Saved networks, strongest first, automatic reconnect |
| `main/config.c` | Settings in flash |
| `main/ota.c` | Firmware updates over Wi-Fi from the receiver app, with rollback |
| `main/console.c` | Serial setup console |
| `main/json.c` | Small JSON reader and writer for the flat messages |
