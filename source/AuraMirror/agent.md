# agent.md — AURA Mirror agent guide

This file tells AI/coding agents how to work in this repository.

## Project overview

**AURA Mirror** (`com.iq5.mirror`) is a dedicated AirPlay screen-mirroring receiver for the
FineDigital **iQ 5** car head unit (Android 6.0 / API 23, 1024×600 @ 240 dpi, MT8163,
arm64-v8a) and its test emulators. It is a modified build of the open-source **iMirror 1.0.0**
receiver by **prat3ik**:

- **Upstream source:** https://github.com/prat3ik/iMirror
- **License:** GPL-3.0 (see `LICENSE`, `NOTICE.md`, and `AURA-MIRROR-CHANGES.md`)
- **Current version:** `1.3.2` (versionCode 6), `minSdk 23`, `targetSdk 35`
- **Artifact:** `AuraMirror.apk` (debug-signed sideload APK, installs over older versions)

AURA Mirror adds iQ 5-specific fixes and features on top of iMirror: core-library desugaring
for Android 6, decoder fallback, bridge mode, diagnostics HTTP page, RTSP port fallback,
crash-tail logging, full-bleed video, and immersive fullscreen with hidden system bars.

## Repository layout

| Path | Purpose |
|---|---|
| `source/AuraMirror/` | Complete Android Studio / Gradle project (Kotlin, GPL-3.0) |
| `README.md` | Project introduction, screenshots, usage and build guide |
| `AURA-MIRROR-CHANGES.md` | Detailed fork changes vs upstream iMirror 1.0.0 |
| `NOTICE.md`, `LICENSE` | Attribution and GPL-3.0 license |
| `bridge/mirror_bridge.py` | PC-side LAN bridge for emulator testing (Python 3, bundled `pylibs`) |
| `Start-AURA-Mirror-Bridge.bat` | Windows launcher for the PC bridge |
| `screenshots/` | App UI screenshots |
| `agent.md` | This guide |

APKs are **not committed** to the repository. They are attached to GitHub Releases
(`https://github.com/9de/AuraMirror/releases`). Create a new tag/release and upload the built
APK as a release asset (e.g. `AuraMirror-v1.3.2.apk`) instead of adding it to git.

The Android source lives directly in `source/AuraMirror/`. Key source files:

- `app/src/main/kotlin/dev/imirror/receiver/MainActivity.kt` — single activity, overlay state,
  immersive-sticky fullscreen (`applyImmersiveFullscreen()`).
- `app/src/main/kotlin/dev/imirror/receiver/ui/StreamingScreen.kt` — `SurfaceView` video
  output. The `SurfaceView` is always `MATCH_PARENT` so video fills the whole panel
  (no aspect-fit letterboxing).
- `app/src/main/kotlin/dev/imirror/receiver/airplay/VideoDecoder.kt` — MediaCodec H.264
  decoder with three configure fallbacks (`low-latency` → `standard` → `minimal`). Do not
  add `KEY_MAX_WIDTH/HEIGHT` (the MT8163/MStar decoder rejects adaptive playback).
- `app/src/main/kotlin/dev/imirror/receiver/service/MirrorService.kt` — foreground service
  hosting the AirPlay receiver and diagnostics server.
- `app/src/main/kotlin/dev/imirror/receiver/airplay/RtspHandler.kt`,
  `handshake/MirrorStreamServer.kt`, `handshake/FairPlay.kt` — AirPlay/RTSP handshake,
  video stream, FairPlay.
- `app/src/main/kotlin/dev/imirror/receiver/service/DiagHttpServer.kt`,
  `util/DiagLog.kt`, `util/DiagState.kt` — diagnostics page at `http://<unit-ip>:8080/`.
- `app/build.gradle.kts` — package id, version, min/target SDK, core library desugaring.
- `app/src/main/AndroidManifest.xml` — permissions, activity/service declarations.

## Build

Requirements: JDK 17+ (JDK 21 is used here), Android SDK platform 35, Gradle wrapper included
in the source zip. No NDK/CMake is needed (native `.so` files are prebuilt in `jniLibs/`).

```powershell
# from the repository root
cd source\AuraMirror
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
java -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --no-daemon assembleDebug
# output: app\build\outputs\apk\debug\app-debug.apk
```

Unit tests:

```powershell
java -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --no-daemon testDebugUnitTest
```

Before publishing a new APK, check that the signer certificate matches the previous release
APK (`apksigner verify --print-certs AuraMirror-v1.3.2.apk`); all releases must use the
same debug key (SHA-256 `a7d4d61534d8fe1759def4815de81f4341c6536ac33afb35bb05e2adb62b5388`)
so updates install in place and keep settings.

## Android 6.0 (API 23) constraints

The physical iQ 5 runs Android 6.0. Keep these rules:

- **Core library desugaring must stay enabled** (`isCoreLibraryDesugaringEnabled = true`,
  `coreLibraryDesugaring(libs.desugar.jdk.libs)`). Without it, `dd-plist`'s Java 8 lambdas
  fail on API 23 with `NoClassDefFoundError: BinaryPropertyListParser$$ExternalSyntheticLambda0`
  when parsing the AirPlay mirroring `SETUP` plist.
- Avoid unguarded API 24+ framework calls; check `Build.VERSION.SDK_INT` or use AndroidX
  compat APIs.
- Keep `applicationId = "com.iq5.mirror"` and the launch component
  `com.iq5.mirror/dev.imirror.receiver.MainActivity` stable — the bridge script and existing
  installs depend on it.
- Do not add dangerous permissions; the app only needs local-network permissions (see
  `AndroidManifest.xml`).
- Native libraries for `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` are prebuilt; do not
  re-enable `externalNativeBuild`.

## Display / fullscreen behavior (v1.3.2)

- **Full-bleed video:** `StreamingScreen` adds its `SurfaceView` with `MATCH_PARENT` width
  and height and no longer runs aspect-fit sizing, so the decoded stream stretches to the
  full display resolution with no black letterbox/pillarbox bars. The layout is edge-to-edge.
- **Hidden system bars:** `MainActivity.applyImmersiveFullscreen()` calls
  `WindowCompat.setDecorFitsSystemWindows(window, false)`, sets
  `WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`, and hides
  `WindowInsetsCompat.Type.systemBars()` (status + navigation bars). It is re-applied in
  `onCreate`, `onResume`, `onWindowFocusChanged(true)` and `onConfigurationChanged`.
  On API 23–29 this maps to immersive-sticky (`SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
  HIDE_NAVIGATION | FULLSCREEN | LAYOUT_*`); on API 30+ it uses `WindowInsetsController`.
- Do not re-introduce aspect-ratio sizing in `StreamingScreen` or remove the immersive calls
  unless the user explicitly asks for letterboxing or visible system bars.

## Testing and verification

- There are JVM unit tests under `app/src/test/kotlin` (Robolectric/MockK/JUnit) covering
  handshake parsing, RTSP, decoder SPS parsing, settings, and services. Run
  `testDebugUnitTest` after logic changes.
- Emulator testing: install `AuraMirror.apk` on the `iQ5_API23` / `iQ5_API30` AVDs. For
  iPhone-to-emulator mirroring through the PC bridge, run `python bridge\mirror_bridge.py`
  (or `Start-AURA-Mirror-Bridge.bat`). It launches the app with `--ez bridge_mode true`,
  advertises mDNS on the PC LAN, and relays RTSP/video ports.
- Diagnostics page: `http://<unit-ip>:8080/` (or first free port 8080–8099) provides live
  state, recent log, `/diagnostics.txt`, and `/download` (full log attachment).
- Physical iQ 5 has no adb in normal use; use the diagnostics page and its download button
  for field logs.

## Conventions / gotchas

- Keep `AURA-MIRROR-CHANGES.md` and `README.md` updated when behavior or version changes.
- Commit source changes directly under `source/AuraMirror/`; do not commit APKs — publish them
  as GitHub Release assets instead.
- The upstream iMirror project is GPL-3.0; retain `LICENSE`, `NOTICE.md`, and attribution to
  https://github.com/prat3ik/iMirror in derived distributions.
- Avoid committing secrets/keystores (the built-in debug keystore is the standard Android
  debug key and is expected for sideload builds).
