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
3. Optional but needed for talking from the receiver: **Turn on call audio** (see below).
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
| **system** | SmsMail installed as a privileged system app (root) | Reads the call's audio directly and, where the phone's audio hardware supports it, speaks straight into the call. Best quality, but it depends on the device. |

### System mode (rooted SIM phone, advanced)
For rooting a Galaxy A35 with open-source tools (Magisk + samloader), see [ROOT_A35.md](ROOT_A35.md).

Make a Magisk module containing:

```
system/priv-app/SmsMail/SmsMail.apk
system/etc/permissions/privapp-permissions-smsmail.xml
```

with this XML:

```xml
<permissions>
    <privapp-permissions package="app.smsmail">
        <permission name="android.permission.CAPTURE_AUDIO_OUTPUT"/>
        <permission name="android.permission.CALL_AUDIO_INTERCEPTION"/>
    </privapp-permissions>
</permissions>
```

Reboot. Settings should show **Call audio: system app**. If the caller is silent, that phone's audio hardware doesn't expose call audio, and speaker mode is the fallback.

## Limits
- Answering from the receiver needs **Android 8+** on the SIM phone. Hanging up needs Android 9+, or works on older phones through a hidden method most of them still have.
- One call at a time. A second incoming call during a call ("call waiting") only rings on the SIM phone.
- For outgoing calls, Android doesn't tell apps when the other side picks up. The receiver shows the call as connected as soon as the SIM phone starts dialling.
- Keypad tones in a call ("press 1…") are sent as sound in the call audio, so they need a mode other than **off**.
- Picture messages (MMS) are not shown. Read state can't be changed on the SIM phone unless SmsMail is its default SMS app, so the receiver tracks "unread" itself.
