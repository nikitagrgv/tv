# TV ADB Unlock

A tiny single-activity Android app that enables ADB on cheap Android projectors / TV boxes
(tested target: Allwinner **H713M_F11max**, Android 11) whose firmware hides or breaks the
Developer options page so ADB cannot be turned on from the menus.

## How it works

The app requests one permission, `WRITE_SECURE_SETTINGS`, and on launch writes:

| Store              | Key                            | Why |
|--------------------|--------------------------------|-----|
| `Settings.Global`  | `adb_enabled`                  | classic ADB master switch |
| `Settings.Global`  | `adb_wifi_enabled`             | Android 11 wireless-debugging trigger (TLS ADB on a random port, announced via mDNS) |
| `Settings.Global`  | `development_settings_enabled` | makes the Developer options page usable |
| `Settings.Global`  | `device_provisioned`           | already 1 on a set-up device; idempotent |
| `Settings.Secure`  | `adb_enabled`                  | same switch, Secure store |
| `Settings.Secure`  | `user_setup_complete`          | idempotent |

`WRITE_SECURE_SETTINGS` is a `signature|privileged|development` permission. On a locked **user**
build Android refuses to grant it to a sideloaded app, every write throws `SecurityException`,
and **nothing changes** — the app says so on screen. On an **eng/userdebug** build (common on
these clones) it is pre-granted, so the writes succeed and ADB comes up. The app has **no
INTERNET permission** and only ever writes the value `1` to the keys above.

## Build

Needs the Android SDK build-tools and a JDK (no Gradle):

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

Output: `TV-ADB-Unlock.apk` (debug-signed). Intermediates go in `build/` (git-ignored).

## Use

1. Copy `TV-ADB-Unlock.apk` to a FAT32 USB stick, open it in the projector's file manager,
   install (allow unknown sources).
2. Launch **TV ADB Unlock**. Read the on-screen result.
3. If it says SUCCESS, from the PC:
   ```
   adb mdns services        # find the _adb-tls-connect._tcp port
   adb connect <ip>:<port>
   ```
   On a userdebug build no pairing code is needed.
4. If it says DENIED, the firmware blocks the permission and a software-only unlock is not
   possible on this build.
