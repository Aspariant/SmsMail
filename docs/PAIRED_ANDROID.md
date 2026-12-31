# Two Android phones: SIM phone + the phone you carry

Install SmsMail on both phones. The phone with the SIM card (the **SIM phone**) relays everything to the phone you carry (the **receiver**):

- **Texts:** the receiver has a Messages screen with all of the SIM phone's conversations. You can read them, get a notification for each new text, and reply or start a new text. It goes out through the SIM.
- **Calls:** when the SIM phone rings, the receiver rings too, full-screen and on the lock screen. Answer or decline it there. You can also call out from the receiver, from its keypad or from the receiver's own contacts. The SIM phone places the call. On Android 8+ the receiver treats it as a VoIP call (like WhatsApp calls), so Bluetooth headsets and car kits work.
- **Missed calls** made while the phones were apart arrive as notifications once they reconnect. **Texts are never lost:** each one stays encrypted on the SIM phone until the receiver confirms it got it.

## Network

The phones talk directly over the local network. Nothing goes through the internet.

- Both phones on the **same Wi-Fi**, or
- the receiver joined to the **SIM phone's hotspot**.

The receiver finds the SIM phone again by itself whenever Wi-Fi changes, the hotspot restarts or the address changes. It uses a broadcast on the network, the hotspot gateway, and the last address that worked. Ports: TCP 8766 (the link), UDP 8767 (finding each other). Some guest or office Wi-Fi networks block phones from reaching each other. Use the hotspot there.

**Security:** the pairing code is a 16-character secret (about 79 bits). It never crosses the network. Each connection proves both phones know it, then encrypts everything with fresh AES-256-GCM keys, call audio included. **New pairing code** on the SIM phone unpairs the old receiver.

## Setup

### On the SIM phone
1. **Settings → This phone → Has the SIM card**, then **Delivery method → Paired Android phone**.
2. Tap each **Grant** button: text messages, phone, microphone.
3. Optional but needed for talking from the receiver: **Call audio with root** or **Call audio without root** (see below), or an ESP32 call bridge.
4. Allow the **battery optimization exemption**, then **Save settings**. Note the pairing code.

### On the receiver
1. **Settings → This phone → Is the phone I carry**.
2. Type the pairing code and tap **Pair**. Allow the microphone, contacts and notifications.
3. Allow the **battery optimization exemption**. From now on the app opens on **Messages**. ⚙ leads to the status screen and Settings.

Android 13+ blocks SMS, call-log and accessibility permissions for apps installed from an APK. If a button does nothing or a switch is greyed out, open **App info → ⋮ → Allow restricted settings** and try again.

## Call audio: please read

Android doesn't let normal apps hear or speak into a phone call. This is a platform rule, not a SmsMail setting. So how you **talk** on a relayed call depends on what the SIM phone allows. Settings on the SIM phone shows which mode it is in.

| Mode | How | Quality |
|---|---|---|
| **off** (default) | Nothing extra | Calls ring on the receiver, and you can answer, decline, hang up and dial from it. The conversation happens **on the SIM phone**. |
| **speaker** | SIM phone: **Accessibility → SmsMail call audio** on | The SIM phone switches the call to speakerphone. Its microphone hears the caller and its speaker plays your voice. Works on most phones, but it sounds like a speakerphone with some echo. The SIM phone must not be muffled in a closed bag. On Android 11+ some phones still mute the microphone for background apps. If the caller can't be heard, this mode won't work on that phone. |
| **system** | SIM phone: rooted, **Call audio with root** on | The caller's voice is read straight from the call and yours is played straight into it, without speaker or microphone. The clearest option, but it depends on the phone's audio hardware (see the table below). |

There is also the **ESP32 call bridge**, a small board that joins the SIM phone over Bluetooth like a car kit. It needs no root. See [bridge-firmware/README.md](../bridge-firmware/README.md).

### Root or ESP32 bridge?

| | Root | ESP32 bridge |
|---|---|---|
| Extra hardware | None | An ESP32 board near the SIM phone |
| SIM phone | Must be rooted, which usually erases it and can break banking apps | Any phone with Bluetooth, unchanged |
| Works on | Phones whose audio driver has a way into the call | Any phone that works with a car kit |
| Answering from the receiver | Android 5+ | Any Android version |

You can have both. While a bridge is connected, calls go through it. To use root instead, turn off **Settings → Call bridge → Take calls through the call bridge** on the receiver, and unplug the bridge: a SIM phone that is still connected to it over Bluetooth may send the call's sound there.

### Call audio with root

On the SIM phone, which must already be rooted with Magisk, KernelSU or APatch:

1. **Settings → Call audio with root → Install**. Allow SmsMail when the root app asks.
2. Restart the phone.
3. The **Call audio** line in Settings should now say **root: direct call audio** and name the method.

This adds a module called "SmsMail call audio". It makes SmsMail a system app with three permissions: hearing call audio (`CAPTURE_AUDIO_OUTPUT`, `CALL_AUDIO_INTERCEPTION`) and playing into a call (`MODIFY_PHONE_STATE`). The system partition is not changed. If the phone doesn't finish starting with the module on, the module turns itself off at the next start. SmsMail can be updated as usual afterwards. To undo everything, tap the same row again or remove the module in the root app.

Hearing the caller works on many phones. Speaking into the call depends more on the phone:

| Method shown | Phones | State |
|---|---|---|
| **Broadcom** | Broadcom "capri" chips: Galaxy S II Plus (GT‑I9105), Galaxy Grand (GT‑I9082) | Needs root access only: the row says **Turn on** instead of **Install**, and there is no module and no restart. Works in a real call on a GT‑I9105 with LineageOS 14.1 (Android 7.1.2). Not yet tried on a GT‑I9082. |
| **MediaTek** | MT6735, MT6737, MT6753, MT6765. Other MediaTek chips are tried too. | gsm2sip reports two-way calls on an MT6753 and an MT6765 phone. Not yet tried in a real call with SmsMail. |
| **Android call audio** / **telephony output** | Phones whose audio setup has a "telephony" output, such as many with Qualcomm chips | Uses Android's own way in. Not yet tried with SmsMail. |
| **Samsung call forwarding** | Samsung phones whose audio driver knows this setting | Experimental. gsm2sip reports it working on one Galaxy A10 firmware. |
| *(you hear the caller only)* | Everything else | Use the speakerphone mode or the ESP32 bridge. If the accessibility service is on, SmsMail switches to speakerphone by itself. |

With the MediaTek method, the SIM phone's own microphone and earpiece are off during a relayed call. With the others they may stay on, so the caller might hear the room around the SIM phone.

To see what happens in a call: `adb logcat -s SmsMailAudio`. It lists the methods tried and, every two seconds, how loud each side is.

For rooting a Galaxy A35, see [ROOT_A35.md](ROOT_A35.md). Do the check at the top first.

## Limits
- Answering from the receiver needs **Android 8+** on the SIM phone, or Android 5+ with root call audio. Hanging up needs Android 9+, or works on older phones through a hidden method most of them still have.
- One call at a time. A second incoming call during a call ("call waiting") only rings on the SIM phone.
- For outgoing calls, Android doesn't tell apps when the other side picks up. The receiver shows the call as connected as soon as the SIM phone starts dialling.
- Keypad tones in a call ("press 1…") are sent as sound in the call audio, so they need a mode other than **off**.
- Picture messages (MMS) are not shown. Read state can't be changed on the SIM phone unless SmsMail is its default SMS app, so the receiver tracks "unread" itself.
