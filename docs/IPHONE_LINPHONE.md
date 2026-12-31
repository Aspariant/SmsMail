# Calls and texts in Linphone (iPhone)

[Linphone](https://apps.apple.com/app/linphone/id360065638) is a free, open-source calling and messaging app. With it, the iPhone treats your SIM phone's calls and texts like those of any other calling app:

- **Calls ring full screen, even when the iPhone is locked**, with the caller's name. Answering on the iPhone answers the SIM's call.
- **Every contact has a chat.** Their texts arrive there, and what you write there goes out as a text from your SIM.
- **It works anywhere** both phones have internet. They don't need the same Wi‑Fi.

The SIM phone needs Android 6 or newer and an ARM processor (almost every phone has one).

## Set it up (once)

You need two free accounts: one for the iPhone, and one that only SmsMail uses. Create them in the Linphone app or at [subscribe.linphone.org](https://subscribe.linphone.org).

**On the iPhone**

1. Install Linphone and sign in with the iPhone's account. Allow notifications and the microphone.

**On the SIM phone**

2. Open **SmsMail → Settings**, choose **iPhone**, and find **Calls and texts in Linphone**.
3. Enter SmsMail's username and password and the iPhone's username, then tap **Connect**. The status should say *Connected*, and a chat called **SmsMail** appears on the iPhone.
4. Tap **Allow text messages** and **Allow phone**.
5. Set up [call audio](#call-audio).
6. Tap **Test call**. The iPhone rings; answer it and you should hear a soft chord for ten seconds.
7. Under **Background**, let SmsMail ignore battery optimization, and keep the phone on its charger. It stays awake to receive your replies.

Two things to avoid:

- **Don't sign in to SmsMail's account anywhere else**, including the Linphone app on the SIM phone. Both would get your replies.
- **Don't save SmsMail's account as a contact on the iPhone.** Linphone would show that name for every caller.

## Using it

| To | Do this |
|---|---|
| Reply to a text | Write in the contact's chat. If it couldn't be sent, you get a message saying why. |
| Call a contact | Send `call` in their chat. The iPhone rings; when you answer, the SIM dials. |
| Reach someone new | In the **SmsMail** chat, send a number or a name from the SIM phone's contacts. A chat with them opens. |
| Call someone new | In the **SmsMail** chat, send `call` and the number or name, for example `call 0123456789`. |
| Decline a call | Decline it on the iPhone. That declines the SIM's call too. |
| Use a phone menu | Use Linphone's keypad during the call. |

To send the word "call" itself as a text, write it with a full stop: `call.`

If you answer a call on the SIM phone itself, the iPhone stops ringing. Only text can be sent: no pictures or voice messages.

## Call audio

Joining the two calls needs a way into the SIM call's sound, which depends on the phone:

- **Rooted phones with a Broadcom "capri" chip** (Galaxy S II Plus GT‑I9105, Galaxy Grand GT‑I9082): tap **Call audio with root**. It needs root access only, with no module and no restart. The same access answers calls, which Android 5–7 doesn't otherwise allow.
- **Other rooted phones:** **Call audio with root** installs a module. See [PAIRED_ANDROID.md](PAIRED_ANDROID.md#call-audio-with-root).
- **Without root:** **Call audio without root** puts the call on the SIM phone's speaker. Answering from the iPhone needs Android 8 or newer.

## If Linphone isn't connected

With [Bark](IPHONE_BARK.md) also set up, texts and call alerts go there until Linphone is back. Bark also takes over when a message can't be delivered to Linphone within a minute (you may then see it twice), or when the iPhone can't be called. Without Bark, texts wait on the SIM phone.

## Privacy

- With linphone.org accounts, chats are end-to-end encrypted: Linphone's server can't read your texts. Calls are encrypted between each phone and the other, with keys that pass through the server.
- Linphone's server does see which accounts talk, when, and the caller's name shown for each call.
- SmsMail only obeys the iPhone account you entered. Messages and calls from any other address are ignored.
- On the SIM phone, the account's password and Linphone's chat files are stored encrypted. **Disconnect Linphone** deletes them.
- linphone.org is a free service run by Belledonne Communications for personal use. Its terms restrict building other telecom services on it, so ask them before offering this to other people.

## Troubleshooting

- **"Sign-in refused"**: check SmsMail's username and password. If the account is new, confirm it first from the email or text Linphone sent.
- **The iPhone doesn't ring when locked:** open Linphone on the iPhone once, and check that it is signed in and may show notifications.
- **No SmsMail chat, or "Not delivered":** check the iPhone's username in Settings, and open Linphone on the iPhone once so it can set up its encryption keys.
- **You deleted a chat on the iPhone:** the next text from that contact makes a new one.
- **The call connects but is silent:** see [Call audio](#call-audio). `adb logcat -s SmsMailAudio SmsMailLinphone` shows what happened and whether voice flows each way.

## How it works

```
iPhone (Linphone app)            sip.linphone.org            SIM phone (SmsMail)
   rings, via Apple push  ◀──────── call ◀──────── LinphoneHub ◀── SimCalls ◀── the SIM rings
   answers                ────────▶      ────────▶ SimCalls.answer()
   voice  ◀────────── encrypted, direct if possible ──────────▶ LinphoneCard ◀─▶ CallBridge ◀─▶ SIM call
   chats  ◀──────── end-to-end encrypted ────────▶ LinphoneHub ◀─▶ Queue / SmsDb
```

- `LinphoneHub` runs [Linphone's own library](https://gitlab.linphone.org/BC/public/linphone-sdk) with SmsMail's account.
- `LinphoneCard` is a sound card without a microphone or speaker (`src/main/cpp/callcard.c`): it hands the voices to and from the SIM's call.
- `RootPipe` and `src/main/cpp/callpipe.c` open the Broadcom audio driver's call streams as root, for the length of a call. When the call ends, or if SmsMail stops, the driver's settings are put back.

`LinphoneCheck` tests the call path on a phone without accounts or a SIM; see the comment at the top of that file.
