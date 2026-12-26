# AURA Mirror

**Turn your FineDigital iQ 5 head unit into an AirPlay screen for your iPhone.**

AURA Mirror is a dedicated AirPlay screen-mirroring receiver built for the **iQ 5** car head unit
(Android 6.0, 1024×600) and its test emulators. Start the app, open **Screen Mirroring** in
iPhone Control Center, pick **AURA Mirror** — and your iPhone is on the dashboard. No app is
needed on the iPhone, no ads, no accounts, no telemetry.

![AURA Mirror home screen](screenshots/01-api23-home-ready.png)

> Built as a custom fork of the open-source **[iMirror 1.0.0](https://github.com/prat3ik/iMirror)**
> by prat3ik (GPL-3.0). Upstream project: **https://github.com/prat3ik/iMirror**

## Highlights

- **True fullscreen mirroring** — full-bleed video using the head unit's complete 1024×600 panel,
  with no letterbox bars in landscape and no Android status/navigation bars.
- **AirPlay 2 receiver** — mDNS discovery, RTSP, HomeKit-style pairing, FairPlay `fp-setup`,
  AES-128-CTR video, H.264 decoding through hardware `MediaCodec`.
- **Made for Android 6.0** — core-library desugaring and a decoder fallback chain
  (`low-latency` → `standard` → `minimal`) so the iQ 5's MT8163 handles the stream.
- **Works on normal Wi-Fi** — no PC required on the head unit.
- **Built-in diagnostics page** — `http://<unit-ip>:8080/` shows IPs, RTSP state, connected
  clients, recent logs, and a downloadable diagnostics report.
- **Resilient networking** — binds RTSP on port 7000 (wildcard or the unit's Wi-Fi IP), falls
  back to 7001–7010 / 7100–7110, and advertises the port that actually bound.
- **PC bridge for emulators** — test iPhone → Android emulator mirroring over your LAN.

## Download & install

Get the latest APK from **[GitHub Releases](https://github.com/9de/AuraMirror/releases/latest)**
(`AuraMirror-v1.3.2.apk`, debug-signed sideload build, ~17 MB).

1. Copy the APK to a USB stick or to `/sdcard/Download` on the head unit.
2. On the iQ 5, open **AURA → APK Installer** → tap `AuraMirror-v1.3.2.apk` → **Install**.
   Or with adb: `adb install -r AuraMirror-v1.3.2.apk`.
3. Open **AURA Mirror** and leave it on **Ready to mirror**.
4. Connect the iPhone to the same Wi-Fi as the head unit.
5. iPhone: **Control Center → Screen Mirroring → AURA Mirror**.
6. Stop from Control Center, or press Back in the app.

The APK uses the same debug signing key as v1.0.0–v1.3.1, so it installs over older versions and
keeps your settings.

## Using AURA Mirror

| Step | What to do |
|---|---|
| **Start mirroring** | Open AURA Mirror, wait for **Ready to mirror**, choose it in iPhone Control Center → Screen Mirroring. |
| **Settings** | Open the Settings tab to change the AirPlay device name, audio mirroring, pairing PIN, start-on-boot, debug overlay, or higher resolution (1440p). |
| **Diagnostics** | The home screen shows the test page URL (e.g. `http://172.20.10.6:8080/`). Open it from the iPhone to inspect status and logs, or tap **Download diagnostics & log**. |
| **Stop** | Stop from iPhone Control Center, or press Back in the app. |

### Notes

- **H.264 only.** DRM-protected video (Netflix, Disney+, Apple TV+) stays black — that is Apple
  FairPlay content protection, not an app bug.
- **Audio mirroring** is experimental and off by default (Settings → Mirror audio).
- **Higher resolution (1440p)** is off by default; enable it if you want sharper output and can
  spare the CPU.
- The iQ 5's TCP port 7000 is sometimes held by a system daemon. AURA Mirror handles this
  automatically by binding port 7000 on the unit's Wi-Fi interface or falling back to 7001+.
- If anything goes wrong on the head unit, open the diagnostics page and tap
  **Download diagnostics & log** — the log includes the tail of the previous run for crash
  diagnosis.

## Testing on an emulator (PC bridge)

The Android emulator sits behind QEMU NAT (`10.0.2.x`), so an iPhone cannot reach it directly.
The included Python bridge exposes the emulator receiver on your PC's LAN:

1. Start the emulator (`iQ5_API23` or `iQ5_API30`) with AURA Mirror installed.
2. Double-click **`Start-AURA-Mirror-Bridge.bat`**, or run `python bridge\mirror_bridge.py`.
   It launches AURA Mirror in bridge mode, advertises `AURA Mirror` on the PC's LAN IP, and
   relays RTSP and the negotiated event/video/audio ports.
3. On the iPhone (same Wi-Fi as the PC): **Control Center → Screen Mirroring → AURA Mirror**.
4. Keep the bridge window open; `Ctrl+C` stops it.

Options: `--name "AURA Mirror"`, `--lan-ip 192.168.0.115`, `--serial emulator-5556`,
`--rtsp-port 7000`, `--component <pkg>/<activity>`.

## Project layout

| Path | What it is |
|---|---|
| `source/AuraMirror/` | Complete Android Studio / Gradle project (Kotlin, GPL-3.0) |
| `bridge/mirror_bridge.py` + `bridge/pylibs/` | PC-side LAN bridge (Python 3, bundled zeroconf) |
| `Start-AURA-Mirror-Bridge.bat` | Windows launcher for the bridge |
| `screenshots/` | Verified Android 6 / Android 11 app screens |
| `README.md` | This introduction |
| `AURA-MIRROR-CHANGES.md` | Detailed fork changes, build notes and verification log |
| `agent.md` | Guide for AI/coding agents working on the repo |
| `LICENSE`, `NOTICE.md` | GPL-3.0 license and upstream attribution |

More screenshots: [Settings](screenshots/02-api23-settings.png) ·
[More settings](screenshots/03-api23-settings-more.png) ·
[Android 11 home](screenshots/04-api30-home-ready.png) ·
[Port 7001 fallback](screenshots/05-api23-port-fallback-7001.png).

## Build from source

Requirements: JDK 17+ (JDK 21 used here), Android SDK platform 35. The Gradle wrapper is included
and no NDK/CMake is needed — native `.so` libraries are prebuilt in `app/src/main/jniLibs/`.

```powershell
cd source\AuraMirror
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
java -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --no-daemon assembleDebug
# -> app\build\outputs\apk\debug\app-debug.apk
```

Package `com.iq5.mirror` · versionName `1.3.2` (versionCode 6) · minSdk 23 / targetSdk 35 ·
ABIs `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`.

## Credits & license

AURA Mirror is a modified build of **iMirror 1.0.0** by **prat3ik**:
**https://github.com/prat3ik/iMirror**. Upstream iMirror is forked from PhairPlay and includes
the playfair FairPlay implementation and Apple's ALAC decoder.

This combined work is licensed under **GPL-3.0** — see [LICENSE](LICENSE),
[NOTICE.md](NOTICE.md), and [AURA-MIRROR-CHANGES.md](AURA-MIRROR-CHANGES.md) for the full list
of changes since upstream. No ads, billing, tracking or analytics.

AirPlay, iPhone, iPad, Apple TV and macOS are trademarks of Apple Inc. This project is not
affiliated with or endorsed by Apple.
