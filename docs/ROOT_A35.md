# Rooting the Galaxy A35 (SIM phone) for SmsMail "system" call audio

This guide uses only open-source tools:

- **Magisk**: https://github.com/topjohnwu/Magisk
- **samloader**: https://github.com/topjohnwu/samloader-rs. It is Magisk's author's tool, built from Heimdall. It downloads Samsung firmware and flashes it from Linux.

It follows Magisk's official Samsung instructions
(https://topjohnwu.github.io/Magisk/install.html#samsung-devices), with the
A35-specific checks added. Written for model **SM-A356E** on One UI 7 / Android 15.

## Check this before you root

Rooting can't be undone completely, and **nobody has shown yet that call audio can be relayed this way on the A35**, in either direction. It needs support in the phone's audio driver, and at least one other Samsung (the Galaxy S10e) has none. These two checks need no root and change nothing:

```bash
adb shell "grep -il telephony /vendor/etc/audio_policy_configuration*.xml /vendor/etc/audio/*.xml"
```

```bash
adb shell "grep -l g_call_forwarding_enable /vendor/lib64/hw/audio.primary*.so /vendor/lib/hw/audio.primary*.so"
```

- **The first lists a file:** good sign. The audio setup mentions a telephony device, which SmsMail can use.
- **Only the second lists a file:** SmsMail can try Samsung's call forwarding setting. It's experimental.
- **Neither lists a file:** don't root the A35 for this. Use the ESP32 bridge, or another phone as the SIM phone.
- **"Permission denied":** the check couldn't tell you anything.

## Read this first: what you lose (permanent)

- **Knox is tripped (0x1) the moment you unlock the bootloader.** Nothing undoes it, not even reflashing stock firmware or relocking.
- After that, these stop working for good:
  - Samsung Wallet/Pay, Samsung Pass, Secure Folder (anything inside it is lost).
  - Google Wallet tap-to-pay.
  - Some banking apps.
- **Your data is erased twice**: once when unlocking, and again on the first Magisk flash. Neither erase can be skipped: Samsung's bootloader forces the first, and Magisk's official instructions require the second.
  - Do steps 3 to 6 back to back without setting the phone up properly in between. The phone is empty at that point, so the second erase loses nothing. Restore your data once, at the end.
  - Back up first, including your **SMS history**, since that is what SmsMail reads. Use Google backup (Settings → Accounts and backup → Back up data) or Samsung Smart Switch to a PC. Check that the backup finished before step 3.
  - eSIM profiles are kept on a separate chip and normally survive the erase. If the A35 uses an eSIM, still keep your carrier's eSIM QR code or transfer option handy.
- No more over-the-air updates. Each update has to be patched and flashed by hand (see "Updating later").

## Rules that prevent bricking

1. **Do not install One UI 8.** Samsung removed bootloader unlocking in One UI 8. Turn off auto-update now: Settings → Software update → Auto download over Wi-Fi → off. Unlock while you are still on One UI 7.
2. **Never flash firmware older than what is installed.** The bootloader version (the digit after `A356E…U`) is anti-rollback protected, so flashing an older one fails or bricks.
3. **Patch only on this phone, from this phone's exact firmware.** Never use a patched file from someone else or the internet.
4. **Never flash a stock `boot`, `init_boot`, `recovery` or `vbmeta` image on its own.** It bricks the phone. To undo anything, flash the full stock firmware (BL + AP + CP + CSC).
5. **Don't copy big files with MTP** (the phone's file manager over USB). It corrupts them. Use `adb push` / `adb pull`.
6. Use a good USB-C data cable, plug straight into the PC (no hub), and charge the phone above 60%.

As long as you can reach Download mode, the phone can always be recovered by flashing full stock firmware with samloader. That's why the firmware download (step 2) happens before anything risky.

## 0. Check the phone can be unlocked

1. Settings → About phone → Software information → tap **Build number** 7 times.
2. Settings → Developer options. **OEM unlocking** must be there and switchable.
   - If it's missing, stay connected to the internet for a while. Samsung can hide it for the first 7 days ("KnoxGuard prenormal").
   - If it never appears, stop: this phone can't be unlocked.
3. Settings → Device care → Maintenance mode → turn it on, then power off. Hold **Volume Up + Volume Down** and plug in the USB cable to open Download mode. Read the screen:
   - `OEM LOCK: ON (U)` is what you want (locked, unlocking allowed).
     - `ON (L)` means unlocking isn't enabled yet.
     - No OEM LOCK line means the phone isn't unlockable.
   - `KG STATE`:
     - `Checking`, `Completed` or `Broken`: OK.
     - `Prenormal`: wait until the phone has been on for 168 hours.
     - `Active` or `Locked`: stop. The carrier or insurer has locked the phone.
   - Write down the full build number, e.g. `A356EXXU5BYxx`.

## 1. Install samloader on the PC

```bash
cargo install samloader
```

You can also use the prebuilt binary from https://github.com/topjohnwu/samloader-rs/releases.

Then let your user reach the phone over USB:

```bash
sudo samloader fix-usb
```

## 2. Download the exact stock firmware (your recovery kit)

Find the region (CSC) code: `adb shell getprop ro.csc.sales_code` (e.g. `TUR`).
Then check which firmware versions Samsung offers:

```bash
samloader check-update -m SM-A356E -r TUR
```

Download the build that is installed now, not a newer one:

```bash
samloader download -m SM-A356E -r TUR -o ~/a35-firmware
```

Keep this folder. It contains the files you need to put the phone back to stock (BL, AP, CP, CSC, HOME_CSC) if anything goes wrong. Verify it:

```bash
samloader verify-md5 ~/a35-firmware/*.tar.md5
```

## 3. Unlock the bootloader (erases data, trips Knox)

1. Developer options → turn **OEM unlocking** on.
2. Power off. Hold Volume Up + Volume Down and plug in USB.
3. On the warning screen, **long-press Volume Up** to choose "Unlock bootloader", then confirm with Volume Up. The phone erases itself and reboots.
4. Go through setup quickly, but **connect to Wi-Fi during setup**.
5. Turn on Developer options again. **OEM unlocking must now be there and greyed out (on).** That means KnoxGuard didn't re-lock the phone. If it's missing, stay online and wait before going on.
6. Turn on USB debugging.

## 4. Patch the firmware with Magisk (on the phone)

```bash
adb install Magisk-v*.apk          # from github.com/topjohnwu/Magisk/releases
adb push ~/a35-firmware/AP_*.tar.md5 /sdcard/Download/
```

In Magisk:

1. Tap **Install** → **Patch firmware / image** → **Select from storage**, and pick the AP file.
   - The A35 has a boot ramdisk, so leave "Recovery Mode" off. If Magisk's home screen shows `Ramdisk: No`, turn it on.
   - Magisk picks the right partition (`init_boot` on the A35) and fixes `vbmeta` inside the tar for you.
2. Copy the patched file back to the PC:

```bash
adb pull /sdcard/Download/magisk_patched-*.tar ~/a35-firmware/
```

## 5. Flash

Boot into Download mode (Volume Up + Volume Down + USB). Check that samloader sees the phone:

```bash
samloader detect
```

Then flash the patched AP with the original BL, CP and **CSC**. Use CSC, not HOME_CSC: the first Magisk install needs a data wipe.

```bash
cd ~/a35-firmware
samloader flash --bl BL_*.tar.md5 --ap magisk_patched-*.tar --cp CP_*.tar.md5 --csc CSC_*.tar.md5
```

(Run `samloader flash --help` first to confirm the option names in your version.)

The phone reboots. Agree to a factory reset if it asks. The first boot can take 5–10 minutes.

## 6. Finish

1. Set up the phone, then install the Magisk app again. It asks for "additional setup". Accept, and it reboots.
2. Magisk shows an installed version: you have root.
3. Install SmsMail again, then use **Settings → Call audio with root → Install** and restart. See [PAIRED_ANDROID.md → Call audio with root](PAIRED_ANDROID.md#call-audio-with-root).
4. Pair the phones again, then check call audio with `adb logcat -s SmsMailAudio`.
   - Caller's voice: should work.
   - Your voice into the call: only works if the A35's audio driver has a way in. The log names the method (`route ... open`).

## If something goes wrong

| Symptom | Fix |
| --- | --- |
| samloader `FAIL`, or "Only official released binaries are allowed" | KnoxGuard isn't cleared yet (step 3.5), or the firmware doesn't match. Re-check KG STATE in Download mode. |
| Boot loop, or stuck on the logo for more than 10 min | Hold Volume Down + Power to force a restart, then Volume Up + Volume Down + USB for Download mode. Flash the full stock firmware from step 2: `samloader flash --bl BL… --ap AP… --cp CP… --csc CSC…`. |
| "An unauthorized action has been attempted" | The patched AP came from a different build than the one installed. Re-flash full stock, then re-patch the matching AP. |
| Want to remove root | Magisk → Uninstall. Or flash full stock firmware (use HOME_CSC to keep your data). Knox stays tripped either way. |

## Updating later

Download the new firmware, patch its AP in Magisk the same way, and flash BL + patched AP + CP + **HOME_CSC** (HOME_CSC keeps your data). Never apply an update over the air.
