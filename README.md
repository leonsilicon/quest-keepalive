# Quest Keepalive

A small open-source Android app for Meta Quest headsets (Quest 3, 3S and other Horizon OS devices). After every
restart it turns **adb over Wi-Fi** back on (`adb tcpip 5555`) and keeps the headset **awake**, with no cable and
no command from a computer. It is a free replacement for paid "automatic ADB over Wi-Fi" features.

**Hands-off restarts need the optional prompt tapper.** Horizon OS asks "Allow wireless debugging on this network?"
after every restart, even when "Always allow" was ticked before (see [Limits](#limits-on-horizon-os)). With
**[Press Allow on the wireless debugging prompt](#optional-press-allow-on-the-prompt)** on, the app presses Allow
itself, so a restart needs nobody. With it off, someone presses **Allow** once in the headset after each restart and
the app does the rest.

## Why

Two things you set up over USB are lost every time a Quest restarts:

- **adb over TCP.** `adb tcpip 5555` puts adbd in TCP mode until the next restart. Without root, nothing on the
  computer side can make it stick (`persist.adb.tcp.port` is refused), so after every restart you need the cable.
- **The proximity override.** `am broadcast -a com.oculus.vrpowermanager.prox_close` makes the headset act as
  worn, so it never sleeps when you take it off. Horizon OS clears it on restart.

Quest Keepalive restores both at boot, from the headset itself, and starts Tailscale if it is installed.

## What survives a restart

| Setting | After a restart | Who restores it |
| --- | --- | --- |
| adb over TCP (`adb tcpip 5555`) | lost | this app, at boot |
| Proximity override (`prox_close`) | lost | this app, at boot (it sends the broadcast itself, before adb is back) |
| `svc power stayon true` (global `stay_on_while_plugged_in`) | kept | this app re-asserts it anyway |
| `settings put system screen_off_timeout 2147483647` | kept | this app re-asserts it anyway |
| `WRITE_SECURE_SETTINGS` granted to the app | kept | (one-time setup) |
| The app's adb key ("Always allow") | kept | (one-time setup) |
| "Always allow wireless debugging on this network" | **lost** (Horizon OS forgets it) | the prompt tapper, or the wearer with one tap |
| Tailscale connected | not started by itself | `always_on_vpn_app`, and this app asks it to connect at boot |

## One-time setup

You need a computer with [platform-tools](https://developer.android.com/tools/releases/platform-tools) (`adb`), a USB
cable, and [developer mode](https://developers.meta.com/horizon/documentation/native/android/mobile-device-setup/)
on the headset.

1. Download `quest-keepalive-<version>.apk` from the [latest release](https://github.com/leonsilicon/quest-keepalive/releases/latest).
2. Plug the headset in and allow USB debugging in the headset if it asks. Then:

   ```sh
   adb install quest-keepalive-<version>.apk
   adb shell pm grant io.github.leonsilicon.questkeepalive android.permission.WRITE_SECURE_SETTINGS
   adb shell appops set io.github.leonsilicon.questkeepalive WRITE_SETTINGS allow     # screen timeout
   adb shell appops set io.github.leonsilicon.questkeepalive GET_USAGE_STATS allow    # only for the prompt tapper
   adb tcpip 5555
   ```

   These survive restarts. `adb tcpip 5555` lets the app reach adbd for its first connection.
3. In the headset, open **Quest Keepalive** (Library → Unknown sources) and press **Run now**. Answer the prompts in
   the headset:
   - **"Allow USB debugging?"** for the app's own key: tick **Always allow from this computer**, then **Allow**.
   - **"Allow wireless debugging on this network?"** (appears after every restart, and may appear now): tick
     **Always allow on this network** and press **Allow**. Horizon OS still asks again after the next restart.

   While one of these prompts is open, Horizon OS does not launch other apps.
   Opening the app once matters: Android does not send `BOOT_COMPLETED` to an app that has never been opened, or
   that was force-stopped, until it is opened again.
4. The status screen should show the key as allowed, adb over Wi-Fi listening, and the awake override on. For
   hands-off restarts, turn on **Press Allow on the wireless debugging prompt** there (read the
   [trade-off](#optional-press-allow-on-the-prompt) first). Unplug the cable. From now on, about a minute after each
   restart, `adb connect <headset-ip>:5555` works; without the tapper, press **Allow** on the network prompt first.
5. Optional, to have the headset on your tailnet after a restart: install Tailscale, sign in, and make it the
   always-on VPN, so Android starts it at boot (the app also asks it to connect):

   ```sh
   adb shell settings put secure always_on_vpn_app com.tailscale.ipn
   ```

## Optional: press Allow on the prompt

**Press Allow on the wireless debugging prompt after a restart** (status screen, off by default) turns on a small
accessibility service, `PromptTapper`. Horizon OS does not show that prompt's contents to accessibility services (its
window has no root node), so the service cannot read it; it moves the focus to **Allow** with arrow keys and presses it. It does so only when:

- a run is waiting for wireless debugging, which the run turned on itself;
- the prompt app's (`com.oculus.os.vrusb`) latest resumed activity is `WifiDebuggingAlertActivity`, read from usage
  stats (this is why it needs `GET_USAGE_STATS`); it never answers "Allow USB debugging?", which lives in the same
  app;
- that app's window has the focus. At boot nobody wears the headset and nothing is on screen, so the run sends the
  proximity override first; the prompt then shows and takes the keys.

It presses **Allow** (this time), not "Always allow on this network": Horizon OS forgets that anyway.

**The trade-off:** with the tapper on, wireless debugging turns on in every Wi-Fi network the headset joins, public
ones included, and nobody is asked. adbd still accepts only keys you allowed before, over TLS, and port 5555 still
needs an allowed key, but anyone on that network can reach those ports. Leave it off if the headset goes on networks
you do not trust.

**It never uses gestures.** Up to 0.2.0 it tapped the button. For a service that can perform gestures, Android sends all
input through its accessibility input filter (`dumpsys input` says `InputFilterEnabled: true`) for as long as the
service is on, and Horizon OS's clicks, such as the volume button's, stopped working everywhere. The keys need no such
capability, and the release workflow refuses a build that declares it.

The keys rely on Allow being the topmost of the prompt's three stacked buttons (Horizon OS on Android 14).

## How it works

The app talks adb to its own headset, the same trick [LADB](https://github.com/tytydraco/LADB) and
[Shizuku](https://github.com/RikkaApps/Shizuku) use:

1. **Its own adb key.** On first run it generates a 2048-bit RSA key in its private storage and connects to adbd on
   `127.0.0.1:5555` (adbd is in TCP mode thanks to the setup's `adb tcpip 5555`). adbd shows the usual "Allow USB
   debugging?" prompt for that key, and "Always allow" stores it in `/data/misc/adb/adb_keys`.
2. **At boot** (`BOOT_COMPLETED`), a foreground service:
   1. does what needs no adb: sends the `prox_close` broadcast itself (Horizon OS takes it from any app), sets
      `stay_on_while_plugged_in` and the screen timeout, and asks Tailscale to connect
      (`com.tailscale.ipn.CONNECT_VPN` to its `IPNReceiver`);
   2. sets `adb_wifi_enabled=1` (Android 11+ wireless debugging), which `WRITE_SECURE_SETTINGS` allows;
   3. if Horizon OS shows the network prompt, waits for it to be answered (by the wearer or the prompt tapper);
   4. finds adbd's TLS port through mDNS (`_adb-tls-connect._tcp`, only the service at the headset's own address);
   5. connects to it with the same key. adbd's TLS server accepts any key in `adb_keys`, so no pairing code is
      needed;
   6. sends the `tcpip:5555` service request (exactly what `adb tcpip 5555` sends), which restarts adbd in TCP mode;
   7. reconnects on `127.0.0.1:5555` and runs the shell commands: the `prox_close` broadcast,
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
even when adbd already listens on TCP; `--ei authorize_seconds 120` waits for the wearer to allow the key;
`--ez without_adb true` does only the part that needs no adb). Only the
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
- **The optional prompt tapper** approves wireless debugging on any Wi-Fi network without asking; see
  [its trade-off](#optional-press-allow-on-the-prompt).
- "Never expire adb authorizations" turns off Android's 7-day expiry for every allowed key, not only this app's.
  Turn the toggle off if you do not want that; then the app's key expires if the headset is not restarted for 7 days.

## Uninstalling

```sh
adb uninstall io.github.leonsilicon.questkeepalive
```

Then, to undo what it changed (turn the prompt tapper off first, if it was on):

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
  on a Quest 3 on Horizon OS (Android 14): allowed at 15:52 and stored, restarted at 15:56, asked again. The whole
  `adb_temp_keys.xml` is empty after a restart (Android rebuilds the key entries from `adb_keys`, all with the boot
  time), so it is not about the access point: a home network with one access point is asked again too. Horizon's
  `AdbDebuggingManager` is stock AOSP, so the file is cleared outside it. The boot run waits up to 2 hours for the
  answer (with a notification), then the next display wake tries again. While the prompt is open, other apps do not
  launch.
- **The prompt hides its contents from accessibility services** (its window has no root node; `uiautomator dump`
  fails the same way), and sends them no events. Hence the tapper uses arrow keys and identifies the prompt
  through usage stats. Calling adb's own "allow" API instead needs `MANAGE_DEBUGGING`, which only system apps hold.
- **Nothing else turns adbd's TCP mode on at boot:** the shell may not set `persist.adb.tcp.port`, `cmd adb` has only
  status commands, and there is no Horizon setting for it. If a computer runs `adb tcpip 5555` over USB while the run
  waits, the run uses that instead.
- **adbd's wireless debugging port is not ready at once.** Right after wireless debugging turns on at boot, its TLS
  port resets connections for a few seconds even for an allowed key, so the run tries again for up to a minute.
- **Off the head, nothing is on screen.** At boot the headset is not worn, the display sleeps and accessibility lists
  no windows. The app's own `prox_close` broadcast wakes it within seconds, with no adb.
- **Captive portals.** Wireless debugging only needs the headset to be associated with the Wi-Fi network, so the
  app works on a network with a sign-in page. But anything that needs the internet, such as Tailscale, stays offline
  until someone signs in again after the restart, so you cannot reach port 5555 over the tailnet until then.
- **Wi-Fi only.** Wireless debugging needs a Wi-Fi connection: no Wi-Fi at boot means no adb over TCP until one
  appears (the run waits 3 minutes for it).
- **Android 14 limits when the app may start its service:** at boot, after an update, from the status screen or from
  `adb shell am start-foreground-service`. A broadcast from `adb shell` cannot start it.
- **`BOOT_COMPLETED` timing:** it arrived 17 to 19 seconds after the headset started in recent tests (once about 90
  seconds), so the network prompt shows within half a minute or so of a restart.
- **Tailscale does not start by itself after a restart** unless it is the always-on VPN (`always_on_vpn_app`); the
  app also sends it `CONNECT_VPN` at boot.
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
