# AURA Mirror — changes vs upstream iMirror 1.0.0

AURA Mirror **1.3.2** is a custom iQ 5 build of **prat3ik/iMirror 1.0.0** (GPL-3.0),
prepared for the FineDigital iQ 5 head unit (Android 6.0 / API 23, 1024×600 @ 240 dpi,
MT8163, arm64-v8a) and for the `iQ5_API30` / `iQ5_API23` test AVDs.

Upstream: <https://github.com/prat3ik/iMirror> (cloned 2026-12-24).
The complete modified source tree is in `source/AuraMirror-source.zip`.

Version history of this fork: **1.0.0** (build/video fix/bridge mode) → **1.1.0**
(diagnostics page, RTSP port fallback, bind-before-advertise) → **1.2.0** (crash-tail
persistence, TCP-7000 owner report, bind 7000 on the unit's specific IP, step logs) →
**1.3.0** (diagnostics download button) → **1.3.1** (core library desugaring: fixes
`NoClassDefFoundError: BinaryPropertyListParser$$ExternalSyntheticLambda0` crash on
Android 6.0 when the iPhone's mirror SETUP plist is parsed) → **1.3.2** (true fullscreen:
full-bleed video without letterboxing + hidden Android navigation/status bars).

## 1. Build / manifest

| Item | Upstream | AURA Mirror |
|---|---|---|
| `applicationId` | `dev.imirror.receiver` | `com.iq5.mirror` |
| `minSdk` | 25 | **23** (Android 6.0 for the iQ 5) |
| `targetSdk` / `compileSdk` | 35 / 35 | 35 / 35 |
| `versionName` / `versionCode` | 1.0.0 / 1 | **1.3.2 / 6** |
| Native libraries | built with NDK 28.2 + CMake | prebuilt `libplayfair.so`, `libalac.so`, `libdatastore_shared_counter.so` for `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` in `app/src/main/jniLibs`; `externalNativeBuild` / `ndkVersion` / ABI splits removed from `app/build.gradle.kts` |
| Signing | release keystore in CI | debug-signed sideload APK (`AuraMirror.apk`); same key for all versions so updates install in place |

`AndroidManifest.xml` adds `BridgeModeReceiver` (§4). Kotlin namespace stays
`dev.imirror.receiver`; launch component `com.iq5.mirror/dev.imirror.receiver.MainActivity`.

## 2. Branding & iQ 5 UI

- `res/values/strings.xml`: app label **AURA Mirror**, home title "Ready to mirror",
  iPhone instructions, notification text, settings subtitles.
- `res/values/colors.xml`, `res/drawable/nav_item_selector.xml`: AURA red accent
  (`#E50914`) replaces Google TV blue.
- New launcher icons (`res/mipmap-*/ic_launcher.png`) and TV banner
  (`res/drawable-nodpi/app_banner.png`); `ic_chevron_right.xml` is now a real vector chevron.
- `res/layout/activity_main.xml`: narrower 132 dp rail, compact header/nav items.
- `res/layout/fragment_home.xml`: compact vertical layout (title, "Visible as", diagnostic
  status line, iPhone instructions, AirPlay card, Start/Stop/Restart) fitting 683×400 dp
  without scrolling; API-23-safe padding attributes.
- `res/layout/card_protocol_status.xml`: compact horizontal AirPlay card.
- `HomeFragment.kt`: shows the configured display name (the one mDNS advertises);
  `startDiagUpdates()` refreshes the status line every 1.5 s (unit IPv4, RTSP state/port,
  diagnostics URL).
- `AppSettings.kt`, `SettingsRepository.kt`, `NetworkUtils.kt`: default AirPlay name
  **"AURA Mirror"**; new `getIPv4Addresses()`, `getWifiSsid(context)`, `describeTcpPortOwner()`.

## 3. Video decoder fix (v1.0.0)

Upstream `VideoDecoder.initialize()` always set `KEY_LOW_LATENCY=1` (API 30+),
`KEY_PRIORITY=0`, `KEY_OPERATING_RATE=60`. The Android 11 emulator's
`OMX.android.goldfish.h264.decoder` rejects `KEY_LOW_LATENCY=1`
(`UnsupportedIndex 0x8000101a`, MediaCodec `0xfffffc0e`), so configure failed and a
connected iPhone showed no picture.

`VideoDecoder.kt` now builds the format via `buildFormat(lowLatency, tuning)` and tries
three attempts with a fresh `MediaCodec` each:

1. `low-latency` — `KEY_LOW_LATENCY=1` + `KEY_PRIORITY=0` + `KEY_OPERATING_RATE=60`
2. `standard` — `KEY_PRIORITY=0` + `KEY_OPERATING_RATE=60`
3. `minimal` — SPS/PPS only

First successful mode is logged. API 30 emulator initialises in `standard` mode.

## 4. Bridge mode (v1.0.0)

`BridgeModeReceiver.kt` stores a flag (`aura_mirror_bridge` SharedPreferences).
`MainActivity` sets it from launch extra `--ez bridge_mode true` before starting
`MirrorService` (normal launcher launches clear it; `onNewIntent` restarts on change).
`MdnsService.start()` skips the `NsdManager` registrations when the flag is set and
reports `ADVERTISING`. Reason: the emulator's NsdManager mDNS leaks onto the host LAN with
unreachable 10.0.2.x addresses and collides with the PC bridge. On physical devices the
flag is off and NsdManager advertises normally.

## 5. Audio default (v1.0.0)

`mirrorAudioEnabled` defaults to `false` (Settings → Mirror audio remains available,
experimental).

## 6. v1.1.0 — diagnostics page, RTSP port fallback, bind-before-advertise

- `util/DiagLog.kt`: in-memory ring buffer; `util/Logger.kt` funnels every message into
  it before Timber. `util/DiagState.kt`: live fields (mDNS state/name/port, RTSP
  listening/port/bind host/error, clients, last client/request, errors, diagnostics port,
  port-7000 owner).
- `service/DiagHttpServer.kt`: tiny HTTP server started in `MirrorService.onCreate()` and
  stopped in `onDestroy()`; first free TCP port in **8080–8099**, all interfaces.
  `GET /` = phone-friendly HTML (auto-refresh 4 s) with device info, IPv4 addresses,
  Wi-Fi SSID, receiver state, RTSP status, client counters, hints, text summary and the
  last 250 log lines; `GET /diagnostics.txt` or `/status` = plain text. Every request is
  logged with the client IP.
- `RtspHandler.kt`: new `portCandidates` (default `listOf(7000)`), `onListening(port)`,
  `onBindFailed(e)`. `runServer()` reports the actual bound port, owns `DiagState`
  updates, counts clients/requests. `BIND_MAX_ATTEMPTS = 3`.
- `AirPlayReceiver.kt`: `start()` now binds RTSP first, then starts `MdnsService` from
  `onListening(port)` with the real port; candidates `7000, 7001–7010, 7100–7110`; bind
  failure emits `ERROR` and does not advertise.
- `MdnsService.kt`: `start(displayName, port = AIRPLAY_PORT)` stores `rtspPort`, both SRV
  records use it; `restart()` preserves it; DiagState updates.
- Home status line + tests: port 7000 occupied via `adb reverse tcp:7000 tcp:7000` (API 23)
  → fell back to 7001, both services registered on 7001, `OPTIONS` 200 on 7001, diag text
  confirms; after freeing 7000 → 7000 again.

## 7. v1.2.0 — crash-tail persistence, port-7000 owner, specific-IP bind, step logs

Field feedback on the physical iQ 5 (v1.1.0): connected to an iPhone Personal Hotspot
("Turki ai"), the iPhone could load the diagnostics page (unit `172.20.10.6`, iPhone
`172.20.10.1`) and saw **TCP 7000 EADDRINUSE** at startup; the app fell back to 7001 and
advertised both services on 7001. The captured page (19:28:51) showed 0 clients and did
not refresh afterwards; the user reported a crash when connecting. v1.2.0 gathers what is
needed to pinpoint that.

### 7.1 Persistent log with previous-run tail (`DiagLog.kt`, `MirrorApp.kt`)

- `DiagLog.initPersistence(filesDir)` (called first in `MirrorApp.onCreate()`): rotates
  `diag_ring.log` → `diag_prev.log`, preloads the previous run's last **160 lines** into
  the in-memory ring between `=== previous run tail (N lines, before this launch) ===`
  and `=== current run ===`, then opens a fresh `diag_ring.log` (`BufferedWriter`,
  flushed after every line).
- Every `DiagLog.add` writes through to `diag_ring.log`, so a native crash (SIGSEGV in
  JNI) still leaves the lines up to the failing call on disk. On the next app launch the
  diagnostics page shows that tail.
- `MirrorApp.kt` logs `AURA Mirror <version> (versionCode N) process started, pid=…` at
  startup and installs a default uncaught-exception handler that logs
  `UNCAUGHT EXCEPTION in thread '<name>'` (Java/Kotlin crashes) via `Logger.e` before
  delegating to the previous handler.

### 7.2 TCP-7000 owner report (`NetworkUtils.describeTcpPortOwner`, `MirrorService`)

- `MirrorService.onCreate()` calls `NetworkUtils.describeTcpPortOwner(context, 7000)`
  *before* RTSP starts. The helper parses `/proc/net/tcp` + `/proc/net/tcp6` (LISTEN
  sockets, local port 7000), reads the owning socket UID and maps it to package names via
  `PackageManager.getPackagesForUid` (special-cases UID 0 root and 1000 system; reports
  "unknown (/proc/net/tcp not readable)" on newer Android where /proc is restricted).
- Stored in `DiagState.port7000Owner`, logged at startup and shown on the diagnostics page
  as `TCP 7000 listener at startup: …`.

### 7.3 Bind 7000 on the unit's own IPv4 when the wildcard is busy (`RtspHandler.kt`)

- `bindRtspSocket()` now, for each candidate port: tries wildcard `0.0.0.0/::` first
  (candidate 0 gets 3 retries); if that fails, tries binding **each local IPv4 address
  specifically** (e.g. `172.20.10.6:7000`) before moving to the next candidate port.
  If another process holds only loopback or another interface on 7000, AURA Mirror gets
  the standard port 7000 on Wi-Fi; if 7000 is held on all addresses, it falls back to
  7001–7010 / 7100–7110 as in v1.1.0.
- `DiagState.rtspBindHost` records the bound host; wildcard IPv6 `::`/`0:0:0:0:0:0:0:0`
  is normalised to `0.0.0.0` for display/logs. Log examples:
  `RTSP port 7000 was busy on 0.0.0.0 - bound specifically on 10.0.2.15:7000` /
  `RTSP server listening on port 7000 (address 10.0.2.15)`.

### 7.4 Handshake step logs (`RtspHandler.kt`, `FairPlay.kt`)

- `handleFpSetup()` logs `fp-setup request (16B|164B v=… mode=…) - entering FairPlay`
  before calling `FairPlay.setup/handshake`.
- `FairPlay.setup` / `handshake` log the pure-Kotlin phase.
- `FairPlay.decrypt()` logs `loading libplayfair`, `libplayfair loaded - calling
  nativePlayfairDecrypt JNI`, and `native JNI returned NB` so a native crash inside
  `libplayfair.so` is visible as the last line of the previous-run tail.
- Existing logs (`New client connected`, `RTSP POST /pair-setup`, `GET /info`, …) are
  now persisted via DiagLog/DiagLog ring + shown on the page.

### 7.5 Diagnostics page/status updates

- Diagnostics text/HTML now show `TCP 7000 listener at startup: …`, `rtsp listening: YES
  on <bindHost>:<port>` and a hint that, after a self-closing app, the log starts with
  the `previous run tail` (the last step reached before it died).

### 7.6 v1.2.0 verification

- **API 23 emulator (Android 6.0, x86), normal NsdManager mode:**
  - Occupied port 7000 via `adb reverse tcp:7000 tcp:7000` (socket UID 0): startup log
    `TCP 7000 listener at startup: UID 0 (root)`; wildcard 7000 unavailable ×3 →
    `RTSP port 7000 was busy on 0.0.0.0 - bound specifically on 10.0.2.15:7000` →
    `RTSP server listening on port 7000 (address 10.0.2.15)` → both `_raop._tcp` and
    `_airplay._tcp` registered on **port 7000**; diagnostics `rtsp listening: YES on
    10.0.2.15:7000`, clients 0. (v1.1.0 in the same situation fell back to 7001.)
  - After freeing 7000: normal wildcard bind, diagnostics `rtsp listening: YES on
    0.0.0.0:7000`, mDNS port 7000.
  - Persistence: `am force-stop` + relaunch → diagnostics log begins with
    `=== previous run tail (26 lines, before this launch) ===` (previous
    `process started … pid=18507` / service lines) then `=== current run ===`.
- **API 30 emulator (Android 11) via PC bridge:** updated in place; bridge launches with
  bridge mode, RTSP probe OK, LAN RTSP `OPTIONS` 200, mDNS `AURA Mirror` +
  `AABBCCDDEEFF@AURA Mirror._raop._tcp` at `192.168.0.115:7000`; diagnostics `AURA Mirror
  v1.2.0`, bridge mode, `TCP 7000 listener at startup: unknown (/proc/net/tcp not
  readable)`, `rtsp listening: YES on 0.0.0.0:7000`; previous-run tail tested across a
  force-stop/relaunch as well.
- **Physical iQ 5:** v1.1.0 diagnostics confirmed iPhone→unit TCP works (Safari page
  loaded from `172.20.10.1` to `172.20.10.6` on iPhone hotspot "Turki ai") and that TCP
  7000 is occupied on the unit; v1.2.0 not yet tested there.

### 7.7 Rebuild

```powershell
# JDK 17+ (JDK 21 used here), Android SDK platform 35, no NDK/CMake needed
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
java -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --no-daemon assembleDebug
# -> app\build\outputs\apk\debug\app-debug.apk
```

Gradle 8.7 wrapper, AGP 8.6.1, Kotlin 1.9.23. `local.properties` is not included (create
one or set `ANDROID_HOME`).

## 8. v1.3.0 — download diagnostics & log button (`DiagHttpServer.kt`)

- New endpoint `GET /download` (and `GET /diagnostics.txt?download=1`): returns the full
  diagnostics report as a single UTF-8 text attachment with
  `Content-Disposition: attachment; filename="aura-mirror-diagnostics-YYYYMMDD-HHMMSS.txt"`
  (plus `Content-Type: text/plain; charset=utf-8`, `Content-Length`, `Cache-Control:
  no-store`, `Connection: close`).
- `buildText(requestedBy, maxLogLines = 250, download = false)`: the download variant uses
  `maxLogLines = 500` — the complete in-memory ring, including any preloaded
  `=== previous run tail ===` (crash trace) — and marks the log header
  `== RECENT LOG (last 500 lines; downloaded diagnostics + log) ==`.
- `respond(...)` gained an optional `extraHeaders` parameter (used for the attachment
  disposition).
- HTML page: red **“⬇ Download diagnostics & log”** button (`.btn`, AURA red `#e50914`)
  at the top under the app/device line and again at the bottom after the log; the
  “Live summary” heading links to both `view plain text` (`/diagnostics.txt`) and
  `download .txt` (`/download`). Plain `/diagnostics.txt` still serves the 250-line
  inline text; `/status` unchanged.
- Version bump `1.3.0` (versionCode 4).

### 8.1 v1.3.0 verification

- API 30 emulator via bridge (`emulator-5554`): HTML contains `class="btn"
  href="/download"` (top + bottom); `curl -D - /download` → `HTTP/1.1 200 OK`,
  `Content-Type: text/plain; charset=utf-8`,
  `Content-Disposition: attachment; filename="aura-mirror-diagnostics-20261224-194911.txt"`,
  `Content-Length: 4538`; downloaded body starts `AURA Mirror v1.3.0 - device
  diagnostics`, includes `rtsp listening: YES on 0.0.0.0:7000` and
  `== RECENT LOG (last 500 lines; downloaded diagnostics + log) ==`; 84 log lines
  (including the previous-run tail). `/diagnostics.txt?download=1` returns the same
  attachment header; `/diagnostics.txt` returns inline (no `Content-Disposition`).
  Bridge mDNS/RTSP still OK after update.
- Physical iQ 5: not yet tested with v1.3.0.

## 9. v1.3.1 — core library desugaring (Android 6 crash fix)

### 9.1 Evidence from the physical iQ 5 (`aura-mirror-diagnostics-20261224-195843.txt`)

With v1.3.0 on the iQ 5 (Android 6.0, API 23, arm64-v8a, iPhone hotspot "Turki ai",
unit `172.20.10.6`, iPhone `172.20.10.1`), the iPhone's connection **reached the app**
on fallback port 7001:

```
19:58:20.025 I New client connected: fe80::245e:48ff:fef8:164%wlan0
19:58:20.035 D RTSP GET /info
19:58:20.571 D RTSP POST /pair-verify   → 19:58:20.624 I pair-verify M1 OK (96 bytes)
19:58:21.132 D RTSP POST /pair-verify   → 19:58:21.167 I pair-verify M2 OK (0 bytes)
19:58:21.703 D RTSP POST /fp-setup      → 142B out OK (v3 mode 0)
19:58:21.716 D RTSP POST /fp-setup      → 32B out OK (v3 mode 26)
19:58:22.279 D RTSP SETUP rtsp://fe80::dae5:6dff:fe69:109f/9462347015722323339
19:58:22.460 E UNCAUGHT EXCEPTION in thread 'DefaultDispatcher-worker-4'
              [NoClassDefFoundError: com.dd.plist.BinaryPropertyListParser$$ExternalSyntheticLambda0]
```

`TCP 7000 listener at startup: UID 1021` (Android 6 `AID_GPS` / system daemon) explains
why the app used 7001; that was not the blocker.

### 9.2 Root cause

`PlistCodec.decode()` uses dd-plist's `BinaryPropertyListParser` for the mirror SETUP
binary plist. dd-plist 1.28 contains Java 8 lambdas compiled to synthetic classes that
implement `java.util.function.BiFunction`. `java.util.function` was added in **API 24**;
the iQ 5 runs **API 23**. Loading `BinaryPropertyListParser$$ExternalSyntheticLambda0`
therefore failed with `NoClassDefFoundError`. Upstream iMirror has `minSdk 25` so it never
needed a backport. (The API 30 emulator has `java.util.function` natively, and the x86
API 23 emulator image also turned out to provide it, which is why earlier emulator tests
passed.)

### 9.3 Fix

`app/build.gradle.kts`:

```kotlin
compileOptions {
    isCoreLibraryDesugaringEnabled = true
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)   // desugar_jdk_libs 2.0.4
    ...
}
```

This makes L8/D8 bundle the desugared library (`classes8.dex` in the new APK now
**defines** the emulated `java.util.function.*` interfaces — `BiFunction`, `Function`,
`Consumer`, `Predicate`, `Supplier`, … — plus `j$.*` backports), so on Android 6 the
synthetic lambda class resolves its `BiFunction` interface from the APK; on Android 7+
the real framework classes take precedence. APK size 16.3 → 17.5 MB (versionCode 5,
versionName 1.3.1).

### 9.4 Verification

- Dex inspection: v1.3.0's dexes had only the reference to `Ljava/util/function/BiFunction;`
  (in the lambda class); v1.3.1's `classes8.dex` defines
  `Class descriptor: 'Ljava/util/function/BiFunction;'` (PUBLIC INTERFACE ABSTRACT) and
  the other functional interfaces used.
- API 23 emulator: installed v1.3.1, launched normally; sent a crafted
  `SETUP rtsp://10.0.2.15/1 RTSP/1.0` with a binary plist body
  (`{"streams":[{"type":110,"streamConnectionID":123456789}],"timingPort":50000}`) to
  RTSP 7000 → `RTSP/1.0 200 OK` with a valid binary-plist reply; log:
  `mirror SETUP plist: streams=list[1], timingPort=50000`; no `NoClassDefFoundError`.
  (Note: the x86 API 23 emulator did not reproduce the v1.3.0 crash because its framework
  already provides `java.util.function`; the unit's crash log is the direct evidence and
  the dex change is the structural fix.)
- API 30 emulator via bridge: v1.3.1 starts in bridge mode, RTSP 7000 OK, diagnostics
  shows `AURA Mirror v1.3.1`, `/download` still returns the attachment header and file.
- Physical iQ 5 with v1.3.1: not yet tested at the time of writing.

## 10. v1.3.2 - true fullscreen: full-bleed video + hidden Android navigation bar

### 10.1 Full-bleed video (no letterboxing) - `ui/StreamingScreen.kt`

The previous `applyAspectFit()` sized the `SurfaceView` to the decoded video aspect ratio
inside the container, which produced black bars at the top and bottom when the iPhone
switched to landscape (16:9 video in a 1024x600 panel). `StreamingScreen` now adds the
`SurfaceView` with `MATCH_PARENT` width and height and never resizes it to the video aspect
ratio. The decoded frames are scaled across the full streaming container, which fills the
panel edge-to-edge in every orientation; the periodic tick now only updates the optional
debug HUD.

### 10.2 Hidden status + navigation bars (immersive sticky) - `MainActivity.kt`

`MainActivity` gained `applyImmersiveFullscreen()`:
`WindowCompat.setDecorFitsSystemWindows(window, false)`, then
`WindowInsetsControllerCompat` with `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` and
`hide(WindowInsetsCompat.Type.systemBars())`. It is called in `onCreate`, `onResume`,
`onWindowFocusChanged(true)` and `onConfigurationChanged`. On Android 6.0 (API 23) the
compat layer maps this to `SYSTEM_UI_FLAG_IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN |
LAYOUT_STABLE | LAYOUT_HIDE_NAVIGATION | LAYOUT_FULLSCREEN`; on API 28+ display-cutout mode
is `SHORT_EDGES`; on API 30+ it uses `WindowInsetsController`. The default Android
navigation buttons and status bar are therefore hidden while AURA Mirror is on screen and
only appear transiently if the user swipes from an edge.

### 10.3 Version bump

`versionName 1.3.2`, `versionCode 6`; rebuilt debug APK with the same debug signing key
(SHA-256 `a7d4d61534d8fe1759def4815de81f4341c6536ac33afb35bb05e2adb62b5388`), so it
installs in place over v1.3.1.

### 10.4 Verification

- `assembleDebug` builds successfully (2026-12-26, JDK 21, compileSdk 35).
- Physical iQ 5 display behavior not yet tested at the time of writing.

## 11. v1.0.0 verification log highlights (iPhone → emulator)

- API 30 emulator + iPhone via PC bridge: complete AirPlay 2 mirroring session
  (`OPTIONS`, `GET /info`, `pair-setup`, `pair-verify` ×2, `fp-setup` ×2, `SETUP` ×2,
  `RECORD`, `/feedback` every 2 s); decoder fallback
  `configure failed (low-latency mode): Error 0xfffffc0e` → `H.264 decoder initialized
  successfully (standard mode)` → iPhone screen visible.
- API 23 emulator: installs, foreground service, NsdManager registers both services on
  port 7000, RTSP `OPTIONS *` returns `200 OK` (`AirTunes/220.68`), 1024×600 UI fits, no
  crash-buffer entries.
