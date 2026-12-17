# Quest Keepalive

A small open-source Android app for Meta Quest headsets (Quest 3, 3S and other Horizon OS devices). After every
restart it turns **adb over Wi-Fi** back on (`adb tcpip 5555`) and keeps the headset **awake**, with no cable and
no command from a computer. It is a free replacement for paid "automatic ADB over Wi-Fi" features.

**One tap per restart.** Horizon OS asks "Allow wireless debugging on this network?" after every restart, even when
"Always allow" was ticked before (see [Limits](#limits-on-horizon-os)). The app waits for that answer and does the
rest by itself; the headset only needs someone to press **Allow** once after it starts. To skip that tap too, turn on
the optional [prompt answerer](#optional-answer-the-prompt-automatically).

## Why

Two things you set up over USB are lost every time a Quest restarts:

- **adb over TCP.** `adb tcpip 5555` puts adbd in TCP mode until the next restart. Without root, nothing on the
  computer side can make it stick (`persist.adb.tcp.port` is refused), so after every restart you need the cable.
- **The proximity override.** `am broadcast -a com.oculus.vrpowermanager.prox_close` makes the headset act as
  worn, so it never sleeps when you take it off. Horizon OS clears it on restart.

Quest Keepalive restores both at boot, from the headset itself.

## What survives a restart

| Setting | After a restart | Who restores it |
| --- | --- | --- |
| adb over TCP (`adb tcpip 5555`) | lost | this app, at boot |
| Proximity override (`prox_close`) | lost | this app, at boot |
| `svc power stayon true` (global `stay_on_while_plugged_in`) | kept | this app re-asserts it anyway |
| `settings put system screen_off_timeout 2147483647` | kept | this app re-asserts it anyway |
| `WRITE_SECURE_SETTINGS` granted to the app | kept | (one-time setup) |
| The app's adb key ("Always allow") | kept | (one-time setup) |
| "Always allow wireless debugging on this network" | **lost** (Horizon OS forgets it) | the wearer, one tap after each restart |

## One-time setup

You need a computer with [platform-tools](https://developer.android.com/tools/releases/platform-tools) (`adb`), a USB
cable, and [developer mode](https://developers.meta.com/horizon/documentation/native/android/mobile-device-setup/)
on the headset.

1. Download `quest-keepalive-<version>.apk` from the [latest release](https://github.com/leonsilicon/quest-keepalive/releases/latest).
2. Plug the headset in and allow USB debugging in the headset if it asks. Then:

   ```sh
   adb install quest-keepalive-<version>.apk
   adb shell pm grant io.github.leonsilicon.questkeepalive android.permission.WRITE_SECURE_SETTINGS
   adb tcpip 5555
   ```

   The grant survives restarts. `adb tcpip 5555` lets the app reach adbd for its first connection.
3. In the headset, open **Quest Keepalive** (Library → Unknown sources) and press **Run now**. Answer the prompts in
   the headset:
   - **"Allow USB debugging?"** for the app's own key: tick **Always allow from this computer**, then **Allow**.
   - **"Allow wireless debugging on this network?"** (appears after every restart, and may appear now): tick
     **Always allow on this network** and press **Allow**. Horizon OS still asks again after the next restart.

   While one of these prompts is open, Horizon OS does not launch other apps.
   Opening the app once matters: Android does not send `BOOT_COMPLETED` to an app that has never been opened, or
   that was force-stopped, until it is opened again.
4. The status screen should show the key as allowed, adb over Wi-Fi listening, and the awake override on. Unplug the
   cable. From now on, after each restart, press **Allow** on the network prompt in the headset; a few seconds later
   `adb connect <headset-ip>:5555` works. No cable or computer is needed.

## Optional: answer the prompt automatically

**Answer the wireless debugging prompt after a restart** (on the status screen, off by default) turns on a small
accessibility service. While a run is waiting for "Allow wireless debugging on this network?", it ticks **Always allow
on this network** and presses **Allow**, so a restart needs nobody at all.

- It only receives events from Horizon's prompt app (`com.oculus.os.vrusb`), does nothing unless a run is waiting,
  and acts only on a window with that prompt's exact title, checkbox and Allow button. It reads those texts from
  `com.oculus.os.vrusb` itself, so it matches in any language and never answers "Allow USB debugging?" or any other
  dialog.
- **The trade-off:** wireless debugging then turns on in every Wi-Fi network the headset joins, public ones
  included, with nobody asked. adbd still accepts only keys you allowed before, over TLS, and port 5555 still answers
  only allowed keys, but anyone on that network can reach the port. Leave it off if the headset goes on networks you
  do not trust.
- The switch writes `enabled_accessibility_services` itself (`WRITE_SECURE_SETTINGS`). From a computer, the same is:

  ```sh
  adb shell settings put secure enabled_accessibility_services io.github.leonsilicon.questkeepalive/.PromptAnswerer
  adb shell settings put secure accessibility_enabled 1
  ```

  (this replaces any other enabled accessibility service; the switch keeps them).

## How it works

The app talks adb to its own headset, the same trick [LADB](https://github.com/tytydraco/LADB) and
[Shizuku](https://github.com/RikkaApps/Shizuku) use:

1. **Its own adb key.** On first run it generates a 2048-bit RSA key in its private storage and connects to adbd on
   `127.0.0.1:5555` (adbd is in TCP mode thanks to the setup's `adb tcpip 5555`). adbd shows the usual "Allow USB
   debugging?" prompt for that key, and "Always allow" stores it in `/data/misc/adb/adb_keys`.
2. **At boot** (`BOOT_COMPLETED`), a foreground service:
   1. sets `adb_wifi_enabled=1` (Android 11+ wireless debugging), which `WRITE_SECURE_SETTINGS` allows;
   2. finds adbd's TLS port through mDNS (`_adb-tls-connect._tcp`, only the service at the headset's own address);
   3. connects to it with the same key. adbd's TLS server accepts any key in `adb_keys`, so no pairing code is
      needed;
   4. sends the `tcpip:5555` service request (exactly what `adb tcpip 5555` sends), which restarts adbd in TCP mode;
   5. reconnects on `127.0.0.1:5555` and runs the shell commands: the `prox_close` broadcast,
      `svc power stayon true` and the screen timeout. It also sets `adb_allowed_connection_time=0` ("Disable adb
      authorization timeout"), so Android never forgets the key between restarts.
3. With **Re-apply when the headset wakes** on, the service stays running (with a notification) and re-sends the
   awake commands whenever the display turns back on.

The adb client side is [`adb_client`](https://crates.io/crates/adb_client), a maintained Rust crate with TCP and TLS
transports, called from a small Rust library (`core/`) through JNI. Kotlin is used only for Android APIs: settings,
mDNS (`NsdManager`), the boot receiver, the service and the status screen. Pairing (`adb pair`) is not needed, which
is why `adb_client`'s lack of on-device pairing does not matter.

Every step is logged under one tag, and to the app's `files/run.log` (shown on the status screen), because Horizon
OS logs so much that logcat keeps only about a minute:

```sh
adb logcat -s QuestKeepalive
```

From a computer, you can also start a run, as "Run now" does (`--ez force_tls true` goes through wireless debugging
even when adbd already listens on TCP; `--ei authorize_seconds 120` waits for the wearer to allow the key). Only the
shell may start the service this way (it requires the `DUMP` permission):

```sh
adb shell am start-foreground-service -n io.github.leonsilicon.questkeepalive/.KeepaliveService --es reason adb
```

## Security

Read this before installing.

- **The app holds shell-level adb access to your headset.** Its key is as powerful as a computer you allowed for USB
  debugging: it can install apps, read app-shared storage, capture the screen and run any shell command. The key
  lives in the app's private storage.
- **adb over TCP has no encryption and accepts any allowed key from anywhere on the network.** While port 5555 is
  open, anyone who can reach the headset can try to connect; an unknown computer still has to be allowed in the
  headset, but a computer you allowed before needs nothing more. Use it on networks you trust, or reach the headset
  over a private network such as [Tailscale](https://tailscale.com) instead of an open LAN.
- **Wireless debugging stays on** after a run (it only accepts allowed keys, over TLS).
- "Never expire adb authorizations" turns off Android's 7-day expiry for every allowed key, not only this app's.
  Turn the toggle off if you do not want that; then the app's key expires if the headset is not restarted for 7 days.

## Uninstalling

Turn off the prompt answerer first if you turned it on (or `adb shell settings delete secure
enabled_accessibility_services` if it was the only accessibility service).

```sh
adb uninstall io.github.leonsilicon.questkeepalive
```

Then, to undo what it changed:

```sh
adb shell am broadcast -a com.oculus.vrpowermanager.automation_disable   # end the proximity override
adb shell settings put global adb_wifi_enabled 0                         # wireless debugging off
adb shell settings delete global adb_allowed_connection_time             # back to the 7-day expiry
adb usb                                                                  # adbd back to USB only
```

The app's key stays in the headset's allowed list until you use **Revoke USB debugging authorizations** in the
developer settings (on Quest: from the Meta Horizon phone app's developer mode settings, or a factory reset).

## Limits on Horizon OS

Found on a Quest 3 (Horizon OS, Android 14):

- **Wireless debugging works without a settings screen.** Horizon OS has no Wireless debugging page, but it honors
  `adb_wifi_enabled=1` written with `WRITE_SECURE_SETTINGS`, and its adbd serves the TLS port and advertises it over
  mDNS.
- **No pairing needed.** A key allowed once through "Allow USB debugging?" (over USB or TCP) is accepted on the
  wireless debugging TLS port. Horizon OS has no pairing-code screen, so this is the only way in.
- **The network prompt comes back after every restart.** When wireless debugging turns on, Horizon OS shows "Allow
  wireless debugging on this network?" (`com.oculus.os.vrusb/.WifiDebuggingAlertActivity`) and keeps it off until
  the wearer answers. On stock Android, "Always allow on this network" stores the network (`dumpsys adb` lists it as
  a `wifiAP`). Horizon OS stores it too, but after a restart the list is empty, so the prompt is shown again. Tested
  on a Quest 3 on Horizon OS (Android 14): allowed at 15:52 and stored, restarted at 15:56, asked again. Nothing an
  app may do without root keeps it, so a restart needs one tap in the headset. The boot run waits up to 2 hours for
  it (with a notification), then the next display wake tries again, or the optional prompt answerer presses Allow
  itself. While the prompt is open, other apps do not launch.
- **Wireless debugging cannot be turned on without that prompt** other than by answering it in the headset. If a
  computer runs `adb tcpip 5555` over USB while the run waits, the run uses that instead.
- **Captive portals.** Wireless debugging only needs the headset to be associated with the Wi-Fi network, so the
  app works on a network with a sign-in page. But anything that needs the internet, such as Tailscale, stays offline
  until someone signs in again after the restart, so you cannot reach port 5555 over the tailnet until then.
- **Wi-Fi only.** Wireless debugging needs a Wi-Fi connection: no Wi-Fi at boot means no adb over TCP until one
  appears (the run waits 3 minutes for it).
- **Android 14 limits when the app may start its service:** at boot, after an update, from the status screen or from
  `adb shell am start-foreground-service`. A broadcast from `adb shell` cannot start it.
- **`BOOT_COMPLETED` timing:** it arrived 19 seconds after the headset started in recent tests (once about 90
  seconds), so the network prompt shows within half a minute or so of a restart.
- **Open the app once after installing it, and after any Force stop.** Until then Android keeps it in the "stopped"
  state and delivers no `BOOT_COMPLETED`, so nothing runs at boot (`adb shell dumpsys package
  io.github.leonsilicon.questkeepalive | grep stopped=` shows it).
- **Guardian blocks app launches.** While Horizon OS shows a Guardian dialog (headset off the head, dark room, lost
  tracking), it does not open apps, the status screen included. The boot run is a service and is not affected.

## Building

Requirements: JDK 17, the Android SDK with NDK 28.2.13676358, Rust with the `aarch64-linux-android` target and
[`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk) 4.1.2.

```sh
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
```

Releases: pushing a tag `v<major>.<minor>.<patch>` runs `.github/workflows/release.yml`, which builds the release APK
signed with the keystore from the repository secrets (`QK_KEYSTORE_BASE64`, `QK_KEYSTORE_PASSWORD`, `QK_KEY_ALIAS`,
`QK_KEY_PASSWORD`) and attaches it to a GitHub Release.

## License

[MIT](LICENSE)
