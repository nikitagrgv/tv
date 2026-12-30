# TV ADB Unlock

A tiny single-activity Android app for cheap Android projectors / TV boxes (tested target:
Allwinner **H713M_F11max**, Android 11). It does two things on launch:

1. **Scans for BadBox malware** — checks whether the known dropper/backdoor packages
   (`com.android.umanalytics.yiyou`, `com.android.sysapp`, `com.cloudmedia.testapk`,
   `com.google.adtest`/`com.fotas.wanapp`, …) are installed and **ACTIVE / disabled / absent**,
   and flags the fake Google `ADT-3` model spoof. Detection only — removal is done from the PC
   over adb (`pm disable-user --user 0 <pkg>` + `pm clear <pkg>`), which a sandboxed app can't do.
2. **Enables ADB** when the firmware's Developer options are hidden or broken, by writing the
   secure-settings keys below.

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

First time (no adb yet): copy `TV-ADB-Unlock.apk` to a FAT32 USB stick, open it in the
projector's file manager, install (allow unknown sources). Once adb is up you can skip the stick
and reinstall over the network: `adb install -r TV-ADB-Unlock.apk`.

1. Install the APK (USB stick first time, or `adb install -r` afterwards).
2. Launch **TV ADB Unlock**. Read the on-screen result (BadBox scan + ADB status).
3. If it says SUCCESS, from the PC:
   ```
   adb mdns services        # find the _adb-tls-connect._tcp port
   adb connect <ip>:<port>
   ```
   On a userdebug build no pairing code is needed.
4. If it says DENIED, the firmware blocks the permission and a software-only unlock is not
   possible on this build.
