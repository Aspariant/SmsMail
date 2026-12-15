# iPhone notifications with Bark

In iPhone mode, SmsMail delivers texts and call alerts as push notifications through **[Bark](https://github.com/Finb/Bark)**, a free, open-source (MIT) notification app on the [App Store](https://apps.apple.com/app/id1403753865). There is no SmsMail iOS app and no shortcut that must keep running.

Bark normally gets its notifications from a Bark server on the internet. Here the Android phone is that server:

1. Once, over Wi‑Fi, the Bark app registers the iPhone with SmsMail. It sends Apple's device token, the address Apple's push service delivers to.
2. For each text or call, SmsMail encrypts the content and sends it to Apple's push service (APNs). Apple delivers it to Bark, which decrypts it on the iPhone and shows it.

After the setup, the phones don't need to share a network. Both need internet: mobile data, or a Wi‑Fi with internet. A hotspot works if the Android phone's mobile data is on.

## Set it up

On the Android phone: **SmsMail → Settings → iPhone (Recommended) → Save**. Put the iPhone on the same Wi‑Fi (or the Android phone's hotspot) and scan the **QR code** in Settings with the iPhone camera. On the setup page that opens in Safari:

1. **Get Bark** from the App Store.
2. Tap **Add SmsMail to Bark**. Bark opens and adds the Android phone as a server. Allow notifications, and access to the local network if iOS asks (Bark needs it to reach the Android phone during setup).
3. Tap **Copy key**. In Bark, open **Encryption Settings**, choose Algorithm **AES256** and Mode **GCM**, paste the key and tap **Done**.
4. Tap **Send test notification**. The page and **SmsMail → Settings → Bark notifications** show whether it went out.

If Bark asks for a server address, the setup page shows it: `http://smsmail-xxxx.local:8765/bark/<key>`. If the iPhone can't find the `.local` name, the page switches to the IP address.

Settings on the Android phone:

- **Calls ring in silent mode:** uses Bark's critical alerts, which sound even with the iPhone on silent or in a Focus. Bark asks for permission the first time one arrives. Off by default; then calls use time-sensitive alerts, which get through most Focus modes.
- **Send test notification.**
- **Disconnect Bark:** forgets the iPhone and makes a new encryption key.

## What arrives

- **Texts:** the contact name (or number) as the title and the text as the body, grouped per sender. If a text contains a verification code ("Your code is 482913", also Arabic texts and Arabic-Indic digits), the subtitle shows it and long-pressing the notification offers **Copy** for just the code.
- **Calls:** "Incoming call" with the caller, Bark's 30-second call sound, and time-sensitive delivery.
  - Answered (on either phone): the notification is withdrawn.
  - Not answered: it turns into a quiet "Missed call".
  - With SIM Phone set up ([IPHONE_CALLS.md](IPHONE_CALLS.md)), tapping it opens SIM Phone to answer.
- A message that went out late, after the internet came back, says when it was received.

## Privacy

- Everything shown in a notification is encrypted with AES-256-GCM before it leaves the Android phone. The key exists only in SmsMail and in Bark's settings on the iPhone. Apple sees the iPhone's device token, the time, and ciphertext, but no numbers, names or texts.
- The key is created on the Android phone and stored encrypted there, like SmsMail's other secrets.
- Pushes are signed with Bark's push key. Bark's developer publishes it in the open-source Bark server so that anyone can run their own server, and SmsMail does the same thing that server does.

## Limits

- **Both phones need internet.** On a hotspot without mobile data, or a Wi‑Fi without internet, pushes can't reach Apple. Messages then wait on the Android phone; the iPhone Shortcut ([IPHONE_SHORTCUT.md](IPHONE_SHORTCUT.md)) can still fetch them over Wi‑Fi, and Bark tries again when the internet is back.
- **Offline iPhone:** while the iPhone is off or has no connection, Apple keeps only its most recent notification and delivers that one when it reconnects. Earlier ones are dropped. SmsMail can't tell, because it deletes a message once Apple accepts it.
- **Withdrawing an answered call** uses a silent background push, which iOS may hold back in Low Power Mode or if Bark was force-quit. The ring then stays on screen until it ends by itself.
- **Bark's push key:** if Bark's developer ever replaces it, Apple refuses SmsMail's pushes ("Apple refused Bark's push key" in Settings) until SmsMail is updated. The Shortcut keeps working meanwhile.
- **Android 4.1–4.4:** the built-in TLS of these versions can't connect to Apple: it lacks the AES-GCM cipher suites and the ALPN step that HTTP/2 needs. For Bark, SmsMail brings its own TLS, Google's Conscrypt (version 2.5.2, the last for Android 4.x), and goes straight to Apple as on newer phones. This was tested on Android 4.1.2. If Conscrypt can't load, or HTTP/2 doesn't come up, SmsMail falls back to Bark's public server (`api.day.app`), which forwards the push to Apple and sees only the device token and ciphertext.
- **Up to four iPhones** (or iPads) can register. Each gets every notification.

## Troubleshooting

- **"Decryption Failed" / "No encryption key set" on the iPhone:** the key in Bark's Encryption Settings is missing or wrong, or the algorithm and mode aren't AES256 and GCM. Copy the key again from the setup page or **Settings → Bark notifications**.
- **"Apple no longer accepts the iPhone's Bark registration":** Bark was deleted or reinstalled. Do the Bark steps on the setup page again.
- **"Couldn't reach Apple's push service. Is there internet?":** the Android phone can't reach Apple. Messages wait and go out when it can.
- **"Couldn't set up a secure connection…" (SSLHandshakeException):** the phone reached the server but TLS failed. Check the phone's date and time; a VPN or network that inspects traffic can cause it too. On Android 4.x, the message also says if Conscrypt didn't load.
- **Add SmsMail to Bark does nothing:** install Bark first. If Bark shows a server error, check that both phones are on the same network and that Bark has local network access (**iPhone Settings → Bark → Local Network**).

## How it works (for developers)

`LanServer` answers Bark's server API under `/bark/<access key>/…`:

| Path | |
|---|---|
| `GET /register?devicetoken=…&device_type=ios[&key=…]` | Stores the token (encrypted) and returns Bark's `{"code":200,"data":{"key","device_key","device_token"}}` |
| `GET /ping` | `{"code":200,"message":"pong"}` |
| `GET /status`, `GET /test` | For the setup page |
| `GET /<device key>/[title/[subtitle/]]body` | A notification, in Bark's URL format |

`BarkPush` takes each new queue file before the Shortcut can see it (through `LanHub`, so a message is only ever on its way through one of the two). It sends the push and deletes the file when Apple answers 200. On failure it releases the file for the Shortcut and retries with back-off, when the network changes, and when the next message arrives. `Bark` builds the payload as Bark's own server does: an alert with `mutable-content` and the encrypted fields in `ciphertext` and `iv`, so Bark's notification extension decrypts it and applies `call`, `level`, `group`, `copy` and `url`. It sends the payload over HTTP/2 with an ES256 provider token to `api.push.apple.com` (through Conscrypt on Android 4.x, see `ModernTls`). A ring that is answered is withdrawn with a background push carrying `delete=1` and the ring's `id`, which is also its `apns-collapse-id`.

Tests: `BarkTest` covers signing, the encryption format, payload size and code detection. `BarkWireTest` checks the requests against a local HTTP/2 server. A live check against Apple, which sends to a made-up device token and expects `BadDeviceToken`, runs with:

```
./gradlew :app:testDebugUnitTest -Dsmsmail.liveApns=1 --tests '*BarkTest*'
```
