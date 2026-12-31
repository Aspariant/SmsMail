# Calls on the iPhone

> **For calls that ring on a locked iPhone, use [Linphone](IPHONE_LINPHONE.md) instead.** Once it is set up, calls go there and not to the page described here.

In iPhone mode, the iPhone can answer, decline and make calls through the Android phone's SIM, with two-way audio. It works in Safari: there is no iOS app to install.

The Android phone serves a page called **SIM Phone** over HTTPS on the local network. While that page is open on the iPhone, calls to the SIM ring on it. You can answer, decline, mute, use the keypad during a call, or dial out. Audio travels between the two phones over Wi‑Fi (or the Android phone's hotspot).

Bark (see [IPHONE_BARK.md](IPHONE_BARK.md)) rings for each call, even with the iPhone locked, and tapping that notification opens SIM Phone. Without Bark, the Shortcut still sends a notification for each call.

## Set it up (once)

1. On the Android phone: **SmsMail → Settings → iPhone**. Grant **phone** and **microphone** and, for call audio, turn on **SmsMail call audio** in Accessibility (see [Call audio](#call-audio)).
2. Scan the **QR code** with the iPhone camera. On the setup page, go to **2. Calls on this iPhone**.
3. Tap **Install certificate** and allow the download.
4. On the iPhone: **Settings → Profile Downloaded** (or **General → VPN & Device Management**), choose the SmsMail certificate and tap **Install**.
5. **Settings → General → About → Certificate Trust Settings**: turn on the SmsMail certificate.
6. Back on the setup page, tap **Open SIM Phone**. Allow the microphone when Safari asks, and keep that tab open.

You can compare the certificate's SHA‑256 fingerprint, printed on the setup page, with the one iOS shows under the profile's **More Details**.

## Using it

- **Incoming calls** ring on the page with a ringtone, and the tab title flashes. Tap the green button to answer or the red one to decline. The first time, tap anywhere on the page so Safari lets it play sound.
- **Outgoing calls**: type a number on the keypad and tap the green button. The call goes out from the Android phone's SIM.
- **During a call**: mute, keypad (the tones go into the call) and end.
- **Keep the screen on** (checkbox under the keypad) stops the iPhone locking while you wait for a call.
- If the Wi‑Fi drops during a call, the page reconnects by itself. After about 10 seconds without the Android phone it gives up, and the call carries on on the Android phone.

## Limits (iOS rules, not SmsMail's)

- **The page has to be open.** iOS doesn't let a web page ring while Safari is closed, in the background, or the iPhone is locked. When the page can't ring, Bark's call notification (or the Shortcut's) still tells you about the call; tap it, or open SIM Phone, to answer while it is still ringing.
- **Use a Safari tab** rather than a Home Screen web app. Home Screen web apps lose the microphone more easily when they go to the background ([WebKit bug 252465](https://bugs.webkit.org/show_bug.cgi?id=252465), [WebKit bug 185448](https://bugs.webkit.org/show_bug.cgi?id=185448)).
- **One screen talks at a time.** If SIM Phone is open on two devices, the one that answered or dialled gets the audio. The other shows "Connected on another screen".
- Answering from the iPhone needs Android 8 or newer on the SIM phone (or root on Android 5–7). Ending calls needs Android 9 or newer, or a phone that still allows the older hidden method.

## Call audio

Android only lets apps reach phone-call audio in limited ways, so how the call sounds depends on the Android phone. The page tells you which mode it is in:

| Mode | What happens |
|---|---|
| **System** (rooted phones, **Call audio with root** on) | Call audio is captured and played directly. The clearest, on phones that support it. See [PAIRED_ANDROID.md](PAIRED_ANDROID.md#call-audio-with-root). |
| **Speaker** (Accessibility → SmsMail call audio on) | The call goes on the Android phone's speaker. Its microphone picks up the caller, and its speaker plays your voice. Keep the phone out of a closed bag. |
| **Off** | Calls ring on the iPhone and you can answer and hang up there, but you talk on the Android phone. |

This is the same audio path the paired-Android mode uses. [PAIRED_ANDROID.md](PAIRED_ANDROID.md) explains the trade-offs.

## Why a web page and not an iPhone app

A native iOS app could ring while the iPhone is locked, through CallKit, but only if something can wake it. On iOS that means one of:

- **PushKit VoIP pushes through Apple's push service (APNs).** This needs a paid Apple Developer account, a Mac with Xcode, and a server on the internet with APNs credentials. It also stops working on a local network without internet, such as a phone hotspot without data.
- **Local Push Connectivity** (`NEAppPushProvider`). This keeps a connection to a server on the local network, which fits SmsMail exactly. It needs the restricted `com.apple.developer.networking.networkextension` "app-push-provider" entitlement, which Apple grants on request ([Apple: Local Push Connectivity](https://developer.apple.com/documentation/networkextension/local-push-connectivity), [Apple developer forums](https://developer.apple.com/forums/thread/738844)). It also needs a Mac, Xcode and a paid account.

Either way the app has to be built, signed and installed from a Mac, and re-signed every 7 days without a paid account.

A web page needs none of that. Safari supports what a phone needs: the microphone (`getUserMedia`), low-latency audio processing (AudioWorklet), a live connection to the Android phone (WebSocket), and keeping the screen awake (Screen Wake Lock). The catch is that Safari only allows the microphone on a **secure** (HTTPS) page. That's why the Android phone makes its own certificate authority and the iPhone trusts it once.

Web Push could, in theory, wake a Home Screen web app. But iOS delivers web pushes through Apple's push service, which needs internet access and a public push endpoint ([Apple: Web Push](https://developer.apple.com/documentation/usernotifications/sending-web-push-notifications-in-web-apps-and-browsers)). It doesn't fit a local-only setup, and the notification alone can't ring the way a call does.

**In short:** the web page gives you calls today with nothing to build or sign. A native app is only worth it if ringing on a locked iPhone matters enough to pay for a developer account and build on a Mac.

## How it works

```
iPhone (Safari)                                Android phone (SmsMail)
SIM Phone page  ── HTTPS :8443 ──────────────▶ PhoneServer (TLS, LocalCa certificate)
                ◀─ WebSocket /ws ───────────▶  WebHub ─▶ SimCalls ─▶ answer / dial / hang up the SIM call
  mic  ─ 16 kHz PCM, 20 ms frames ─────────▶                       ─▶ CallBridge (call audio)
  speaker ◀─ 16 kHz PCM, 20 ms frames ──────
```

- **Name, not IP address:** the Android phone answers multicast DNS (mDNS) for `smsmail-xxxx.local`, so the iPhone finds it after its IP address changes. Both the Shortcut URL and the SIM Phone page use that name.
- **Certificate:** on first use the Android phone creates a CA ("SmsMail local CA") and a server certificate for `smsmail-xxxx.local` and its private IP addresses. The CA is limited by X.509 name constraints to names ending in `.local` and to the private address ranges (10/8, 172.16/12, 192.168/16, 169.254/16). So even if someone copied it off the phone, it couldn't vouch for a real website. The server certificate follows Apple's rules (RSA 2048, SHA‑256, at most 825 days) and is renewed by itself.
- **Messages:** call events are JSON text frames (`status`, `call` with `state` ringing/active/elsewhere/missed/ended, `callError`). The page sends `answer`, `decline`, `hangup`, `dial`, `ping`. These are the same messages the paired-Android mode uses.
- **Audio:** binary WebSocket frames of 16 kHz mono 16‑bit PCM, 320 samples (20 ms) each, in both directions. The page resamples to and from Safari's audio rate in an AudioWorklet. When the network falls behind, audio is dropped rather than delayed.

### Endpoints (port 8443, HTTPS)

| Endpoint | |
|---|---|
| `GET /phone?key=K` | the SIM Phone page |
| `GET /ws?key=K` | WebSocket for call events and audio |
| `GET /ping?key=K` | `{"ok":true,"pages":N}` |
| `GET /worklet.js`, `/icon.png` | the page's audio code and icon (no key, nothing secret) |

The certificate itself is served by the LAN server on port 8765: `GET /ca.crt?key=K`.

## Troubleshooting

- **Safari says the connection is not private** (or the page doesn't load): the certificate isn't trusted yet. Check step 5 (Certificate Trust Settings). Installing the profile alone is not enough.
- **"Microphone blocked"**: iPhone **Settings → Apps → Safari → Microphone → Allow**, or tap **aA** in the address bar → **Website Settings → Microphone**.
- **The setup page says the iPhone can't find `smsmail-xxxx.local`**: the network blocks multicast between devices (some mesh and guest networks do). The setup page then falls back to the IP address. You can also open `https://<phone-ip>:8443/phone?key=K`, since the certificate covers the private IP addresses too.
- **No ringtone**: tap the page once after opening it (iOS needs a tap before a page can play sound), and check the ring/silent switch.
- **Calls don't ring on the page**: is the tab open and the screen on? The dot at the top should be green ("Connected to your SIM phone").
