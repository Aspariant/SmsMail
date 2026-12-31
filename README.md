# SmsMail

**SmsMail** is a tool that allows you to receive your phone calls and SMS on your primary phone if your SIM is on a secondary Android phone. Why? Some countries block foreign IMEIs after a certain period of time, and it can be a hassle managing calls and SMS on a different phone.

---

## Two Android phones

If the phone you carry is also an Android, install SmsMail on both. The phone you carry then gets a **Messages** screen (read and reply to the SIM phone's texts) and a **Phone** screen: calls to the SIM ring on it, and you can answer, decline or dial out through the SIM. They work over the same Wi-Fi or the SIM phone's hotspot, and reconnect by themselves when the network changes. Android limits how apps reach call audio, so read the **Call audio** section first: [docs/PAIRED_ANDROID.md](docs/PAIRED_ANDROID.md). To talk from the phone you carry, use root on the SIM phone, an [ESP32 call bridge](bridge-firmware/README.md) (no root), or the SIM phone's speakerphone.

## Two ways to forward to an iPhone or a mailbox

| | **iPhone** (Recommended) | **Email** |
|---|---|---|
| Speed | Instant: real calls and chats (Linphone), or push notifications (Bark) | Depends on the mail server |
| Accounts / passwords | None for Bark; two free linphone.org accounts for Linphone | Gmail or iCloud app-specific password |
| Where it works | Anywhere both phones have internet. The one-time setup needs the same Wi‑Fi or the Android phone's hotspot | Anywhere with internet |
| Receiver | iPhone (the free [Bark](https://apps.apple.com/app/id1403753865) app; an iPhone Shortcut as backup) | Any mailbox |

Pick the method in **Settings → Delivery method**. You can switch at any time; messages waiting in the queue go out through whichever method is selected.

---

## Requirements

- **Android:** Minimum API 16 (Android 4.1+)
- **Permissions:** SMS and phone/call permissions granted in the app, plus battery optimization exemption for reliable background delivery (Android 6+; on Android 4.1–5.1 permissions are granted at install and there is no battery optimization to turn off)
- **iPhone mode:** the free Bark app on the iPhone (or the Shortcuts app, as a backup), and internet on both phones for Bark. The setup needs both phones on the same Wi‑Fi, or the iPhone on the Android phone's hotspot
- **Older phones (Android 4.1–5.1):** saved data is still encrypted, but the key is a private app file instead of living in the Android Keystore (which can't hold it on these versions). Email works over TLS 1.2; SmsMail bundles a few public root certificates that these old phones are missing, so iCloud and Gmail can still be verified. For Bark, Android 4.x lacks the TLS features Apple requires, so SmsMail brings its own TLS library (Conscrypt) for those connections.
- **Email mode:** A Gmail or iCloud (`@icloud.com`) account with **2-Step Verification / Two-Factor Authentication** enabled and an **App-Specific Password** (your regular account password will not work)

---

## iPhone (Recommended)

There are two ways to use it, and they work together:

- **Linphone: calls and texts in one app.** The free [Linphone](https://apps.apple.com/app/linphone/id360065638) app rings for calls to your SIM like any other call, even with the iPhone locked, and gives every contact a chat you can answer in. Needs Android 6+ on the SIM phone and two free linphone.org accounts. Set it up with **[docs/IPHONE_LINPHONE.md](docs/IPHONE_LINPHONE.md)**.
- **Bark: notifications only**, described below. No accounts, works from Android 4.1, and takes over when Linphone isn't connected.

Texts and call alerts appear on the iPhone as notifications from **[Bark](https://github.com/Finb/Bark)**, a free, open-source notification app on the App Store. SmsMail acts as Bark's server: Bark registers the iPhone with the Android phone over Wi‑Fi once, and after that SmsMail sends each text or call straight to Apple's push service. Notifications arrive like any app's: on the lock screen, while the iPhone is on another network, and without anything left running. Their content is end-to-end encrypted (AES-256-GCM) with a key only SmsMail and Bark know.

Calls ring with Bark's 30-second call sound. If the call is answered, the ring notification is withdrawn; if not, it turns into a missed call. With **SIM Phone** set up, tapping the ring opens a Safari page that answers, declines and makes calls through the SIM, with two-way audio. No iOS app of our own is needed. SIM Phone takes a one-time certificate install; see [docs/IPHONE_CALLS.md](docs/IPHONE_CALLS.md), which also explains why it's a web page and not an app.

The **iPhone Shortcut** still works as a backup. It fetches texts over Wi‑Fi from a small server on the Android phone (port `8765`), so it needs neither Bark nor internet. Bark gets the first try at every message; anything it can't push waits for the Shortcut.

### On the Android phone

1. Open **SmsMail → Settings** and choose **iPhone (Recommended)**.
2. Grant **SMS** (and **Call**, if you want call alerts) permission and turn on the **battery optimization exemption**.
3. Tap **Save**. A persistent notification shows the address the server listens on.

### On the iPhone

Put both phones on the same Wi‑Fi (or join the Android phone's hotspot), then in **Settings** on the Android phone scan the **QR code** with the iPhone camera. A setup page opens in Safari:

1. **Get Bark** from the App Store.
2. Tap **Add SmsMail to Bark**. Allow notifications, and local network access if iOS asks.
3. Tap **Copy key**. In Bark, open **Encryption Settings**, choose **AES256** and **GCM**, paste the key and tap **Done**.
4. Tap **Send test notification**.
5. Optional, for calls: section **2. Calls on this iPhone** on the same page.
6. Optional backup: section **3. iPhone Shortcut**.

More detail is in [docs/IPHONE_LINPHONE.md](docs/IPHONE_LINPHONE.md), [docs/IPHONE_BARK.md](docs/IPHONE_BARK.md), [docs/IPHONE_CALLS.md](docs/IPHONE_CALLS.md) and [docs/IPHONE_SHORTCUT.md](docs/IPHONE_SHORTCUT.md).

### Good to know

- **Internet:** Bark pushes go through Apple, so both phones need internet (mobile data is fine). Without it, messages wait on the Android phone; the Shortcut can still fetch them over Wi‑Fi, and Bark retries as soon as the internet is back.
- **Offline iPhone:** while the iPhone is switched off or has no connection, Apple keeps only the latest notification for it, so earlier ones can be missed. The Android phone deletes a message once Apple accepts it.
- **Nothing gets lost on the Android side.** Messages stay encrypted on the Android phone until Apple accepts the push or the Shortcut confirms it received them. The worst case is a duplicate notification.
- **IP changes:** the Shortcut URL uses the phone's `.local` name, so a new IP address doesn't break it. If your network blocks that name lookup, the setup page falls back to the IP address. A DHCP reservation in the router then keeps the IP fixed.
- **Security:** Bark notifications are encrypted before they leave the Android phone; Apple only sees ciphertext. SmsMail signs pushes with Bark's own push key, which Bark's developer publishes for self-hosted Bark servers (if it is ever replaced, pushes fail until SmsMail is updated, and the Shortcut keeps working). Shortcut traffic is plain HTTP, protected by a random key in the URL. SIM Phone (calls) uses HTTPS with a certificate the Android phone makes, and that certificate can only vouch for `.local` names and local addresses. Only use it on a network you trust. Tap **New access key** in Settings if the URL ever leaks.
- SmsMail forwards SMS and normal phone calls to the SIM. WhatsApp and other internet calls are not detected.
- Test from any browser on the same network: `http://smsmail-xxxx.local:8765/ping?key=<your key>` (or the phone's IP address) should return `{"ok":true,...}`.

---

## Email

### How to Get an App-Specific Password

#### 1. Gmail (Android / Gmail Forwarding)

Google requires **2-Step Verification** to be active on your Google Account before you can generate an App Password.

1. Sign in to your [Google Account](https://myaccount.google.com/) and open **Security**.
2. Under **How you sign in to Google**, make sure **2-Step Verification** is turned **On**.
3. Go to **App passwords** (or open `https://myaccount.google.com/apppasswords` directly) and verify your identity if prompted.
4. Enter a label name (such as `SmsMail`) and select **Create**.
5. Copy the **16-character app password** shown on screen—Google only displays it once.

> Note: Changing your main Google Account password revokes existing app passwords, so you will need to generate a new one if your main password changes.

---

#### 2. iCloud (iPhone / iCloud Forwarding)

Apple requires **Two-Factor Authentication** to be enabled on your Apple Account before App-Specific Passwords appear.

1. Sign in to [account.apple.com](https://account.apple.com/) with your Apple Account.
2. Open the **Sign-In and Security** section and select **App-Specific Passwords**.
3. Select **Generate an app-specific password** (or **+**), enter a label such as `SmsMail`, and confirm with your Apple Account password if prompted.
4. Copy the generated app-specific password immediately—Apple only shows it once when created.

> Note: Resetting or changing your Apple Account password revokes all active app-specific passwords.

---

### Email setup

1. In **Settings**, choose **Email** as the delivery method.
2. Enter your sender/recipient email details and paste the **16-character app-specific password** (not your normal account password).
3. Select your **Receiver** (**iPhone (iCloud)** or **Android (Gmail)**).

---

## Setup & Usage

1. Install `smsmail.apk` (from [**Releases**](https://github.com/Aspariant/SmsMail/releases/) or build with `./gradlew :app:assembleDebug`) and open **SmsMail**.
2. Open **Settings**, pick a **Delivery method** (LAN is recommended), choose your **Theme**, and toggle **Receive incoming call notifications** if desired.
3. Grant **SMS** and **Call** permissions, configure battery optimization exemption, and tap **SAVE SETTINGS**.
4. Tap **SEND TEST MESSAGE** and **REFRESH STATUS** to verify delivery and confirm the queue returns to `0`.

> Android 13+ may block SMS and call-log permissions for sideloaded apps. If the permission buttons do nothing, open **App info → ⋮ → Allow restricted settings**, then try again.
