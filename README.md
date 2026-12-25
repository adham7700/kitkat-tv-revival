# KitKat TV Revival Suite

A lightweight, **zero-dependency** Android app suite — **Browser + Media Player**, **TV Launcher**, and **DLNA/Cast Receiver** — built to revive legacy, low-RAM Android TVs and TV boxes (**512 MB–1 GB RAM**).

Originally built and tested on a real-world reference device: a **55-inch JAC Smart TV** running **Android 4.4.2 KitKat** on a **Realtek RTD298x** SoC with ~512 MB RAM.

---

## Why This Exists

Millions of older smart TVs and Android TV boxes still have great displays, but their software has aged out:
- Outdated system WebView (Chromium 30 era) breaks modern CSS and HTTPS/TLS 1.2 sites
- Tight RAM budgets (~512 MB–1 GB) cause modern launchers and browsers to OOM or thrash
- Ad-heavy web pages overwhelm slow dual-core CPUs
- Built-in casting/Miracast stacks are often broken or abandoned

This suite replaces the core experience with three focused, pure-Java Android apps (`minSdk 19`, `targetSdk 22`, zero third-party runtime dependencies, v1 JAR signing) that communicate over localhost proxies and standard LAN protocols.

---

## Choose What You Need

Each of the three apps is **completely independent** — install just one, or all three together:

| App | Module | Standalone? | What It Does |
| --- | --- | --- | --- |
| **TV Launcher / UI** | [`jac_smart_hub/`](./jac_smart_hub) (`com.jac.smarthub`) | Yes | Replaces a bloated stock home screen with a lightweight tile UI, scene background, volume popup, and on-device RAM manager dialog (`RamManagerDialog`). |
| **Lightweight Browser & Video Player** | [`jac_lite_browser/`](./jac_lite_browser) (`com.jac.litebrowser`) | Yes | Low-memory WebView browser + native video player with ad blocking (`assets/adservers.txt`), TLS 1.2 socket polyfill, Chromium 30 CSS compatibility rewriting, stream sniffing, HLS rewriting, YouTube stream helper, and local media/asset proxies. |
| **Cast / DLNA / Miracast Receiver** | [`jac_cast/`](./jac_cast) (`com.jac.cast`) | Yes | Background DLNA/SSDP receiver (`CastService`), H.264/MJPEG video + AAC-LC audio TCP receiver, and optional Realtek Miracast punch-through surface (`MiracastActivity`). |

### Root Helper Scripts & Native Utilities
- `install.ps1` — Interactive Windows installer that connects via ADB, builds the module(s) you choose, and installs them (with automatic Android 14+ bypass).
- `reconnect_tv_adb.ps1` / `reconnect_tv_adb.bat` — Reconnects ADB to a TV over Wi-Fi.
- `start_tv_miracast.bat` / `win_connect.ps1` — Windows-side helpers for Miracast/WFD connections.
- `jac_wfd_daemon.sh` / `wfd_unblock.c` — Shell daemon and C helper for Realtek Wi-Fi Display (WFD) handling.

---

## Android Version & Hardware Compatibility

All three modules are compiled with `compileSdk 33`, `minSdk 19`, `targetSdk 22`, `v1SigningEnabled true`, and `v2SigningEnabled false`.

| Android Version | API Level | Compatibility | Notes |
| --- | --- | --- | --- |
| **Android 4.4 – 4.4.4 (KitKat)** | 19 | **Primary Target (Full Support)** | Built specifically for this era: includes TLS 1.2 polyfill, Chromium 30 CSS compatibility rewriting, and low-RAM streaming proxies tuned for ~512 MB RAM. |
| **Android 5.0 – 7.1 (Lollipop – Nougat)** | 21 – 25 | **Works Out of the Box** | Good fit for older 512 MB–1 GB RAM smart TVs and budget TV boxes (Amlogic, Rockchip, Realtek). |
| **Android 8.0 – 13 (Oreo – Tiramisu)** | 26 – 33 | **Installs & Runs (Minor Caveats)** | Browser and launcher run normally. `CastService` already calls `startForeground()`, though Android 8+ notification channel requirements and background/boot restrictions may affect automatic startup. |
| **Android 14+** | 34+ | **Blocked by Default (ADB Bypass)** | Android 14+ blocks installing apps with `targetSdk < 23`. Install via `adb install --bypass-low-target-sdk-block app-debug.apk`. |

### Universal vs. Realtek RTD298x-Specific Code

Most of the suite works on **any** Android 4.4+ device. Realtek RTD298x integrations are optional and guarded:

- **Universal (any Android 4.4+ TV, box, tablet, or phone):**
  - `jac_lite_browser`: WebView browser, `Tls12SocketFactory`, `CssCompatEngine`, `AdBlock` (`assets/adservers.txt`), `VideoSniffer`, `FetchVSniffer`, `LocalMediaProxy`, `LocalAssetProxy`, `HlsRewriter`, `YouTubeEngine`, and standard Android `MediaPlayer` playback.
  - `jac_smart_hub`: Launcher UI (`HubTileView`, `SceneView`), `RamManagerDialog`, and `VolumePopup`.
  - `jac_cast`: `CastService`, `DlnaHttpServer`, `SsdpResponder`, `H264StreamPlayer`, `AudioStreamPlayer`, `MjpegReceiver`, `HlsRewriter`, `LocalMediaProxy`, and `Tls12SocketFactory`.

- **Realtek RTD298x-specific (optional / gracefully guarded):**
  - `jac_lite_browser/app/src/main/java/com/jac/litebrowser/VideoActivity.java`: Checks `isRtkPlayerServiceAlive()` (`media.rtkplayer`) and calls `enableRealtekTvAudio()` only when the Realtek service is present; on non-Realtek devices it falls back to standard Android `MediaPlayer`. `MainActivity.java` also exposes an optional shortcut to `com.rtk.mediabrowser`.
  - `jac_cast/app/src/main/java/com/jac/cast/MiracastActivity.java` + root `jac_wfd_daemon.sh` / `wfd_unblock.c`: Punch-through surface for native Realtek Miracast (`TvServer` VO plane), coordinated via `/data/local/tmp/jac_wfd_ready`.
  - `jac_smart_hub/app/src/main/java/com/jac/smarthub/MainActivity.java`: Includes a WFD flag toggle writing to `/data/local/tmp/jac_wfd_enabled` and a media browser shortcut targeting `com.rtk.mediabrowser` / `com.fb.FileBrower`.

---

## Key Engineering Highlights

- **Zero-Dependency, Low-Memory Design:** Pure Android SDK Java with empty `dependencies {}`, minimizing APK size and heap overhead on 512 MB RAM hardware.
- **TLS 1.2 Polyfill (`Tls12SocketFactory.java`):** Enables TLS 1.2 on Android 4.4.2 sockets where it is disabled by default.
- **Chromium 30 CSS Compatibility (`CssCompatEngine.java`):** Rewrites modern CSS constructs for older system WebViews.
- **Local Proxies (`LocalMediaProxy.java`, `LocalAssetProxy.java`):** Proxies media streams and static assets locally to handle headers, CORS, caching, and legacy player quirks.
- **HLS Rewriting & Stream Sniffing (`HlsRewriter.java`, `VideoSniffer.java`, `FetchVSniffer.java`):** Intercepts playable stream URLs and rewrites `.m3u8` playlists for reliable native playback.
- **Built-in Ad Blocking (`AdBlock.java` + `assets/adservers.txt`):** Filters ad and tracker requests before they consume RAM or CPU.
- **YouTube Integration (`YouTubeEngine.java`):** Resolves and hands off YouTube streams cleanly to the native player.
- **On-Device RAM Manager (`RamManagerDialog.java`):** Lets users inspect and free memory directly from the TV launcher using a remote.
- **Low-Latency Casting (`H264StreamPlayer.java`, `AudioStreamPlayer.java`, `MjpegReceiver.java`):** Direct TCP receivers paired with SSDP discovery and an embedded DLNA HTTP server.

---

## Repository Structure

```text
.
├── jac_lite_browser/               # Lightweight browser & media player (com.jac.litebrowser)
│   └── app/src/main/
│       ├── assets/
│       │   └── adservers.txt
│       └── java/com/jac/litebrowser/
│           ├── AdBlock.java
│           ├── CssCompatEngine.java
│           ├── FetchVSniffer.java
│           ├── HlsRewriter.java
│           ├── LocalAssetProxy.java
│           ├── LocalMediaProxy.java
│           ├── MainActivity.java
│           ├── Tls12SocketFactory.java
│           ├── VideoActivity.java
│           ├── VideoSniffer.java
│           └── YouTubeEngine.java
├── jac_smart_hub/                  # Custom TV launcher (com.jac.smarthub)
│   └── app/src/main/java/com/jac/smarthub/
│       ├── HubTileView.java
│       ├── MainActivity.java
│       ├── RamManagerDialog.java
│       ├── SceneView.java
│       └── VolumePopup.java
├── jac_cast/                       # DLNA / H.264 / Audio receiver (com.jac.cast)
│   └── app/src/main/java/com/jac/cast/
│       ├── AudioStreamPlayer.java
│       ├── BootReceiver.java
│       ├── CastService.java
│       ├── DlnaHttpServer.java
│       ├── H264StreamPlayer.java
│       ├── HlsRewriter.java
│       ├── LocalMediaProxy.java
│       ├── MainActivity.java
│       ├── MiracastActivity.java
│       ├── MjpegReceiver.java
│       ├── NetworkUtils.java
│       ├── OsdView.java
│       ├── PlaybackController.java
│       ├── SsdpResponder.java
│       └── Tls12SocketFactory.java
├── install.ps1                     # Interactive ADB build & install script
├── jac_wfd_daemon.sh               # Realtek WFD daemon helper
├── reconnect_tv_adb.ps1            # ADB reconnect helper (PowerShell)
├── reconnect_tv_adb.bat            # ADB reconnect launcher
├── start_tv_miracast.bat           # Miracast test launcher
├── win_connect.ps1                 # Windows WFD connect script
├── wfd_unblock.c                   # Realtek WFD native helper source
├── .gitignore
└── README.md
```

---

## How to Build & Deploy via ADB

### Option A: Easiest — Prebuilt APKs (GitHub Releases)

When prebuilt APKs are attached to **GitHub Releases**:
1. Download only the APK(s) you want (`jac_smart_hub`, `jac_lite_browser`, and/or `jac_cast`).
2. Copy the APK to a USB drive and install it on the TV with a file manager, **or** install over ADB:
   ```bash
   adb connect <TV_IP_ADDRESS>:5555
   adb install -r <downloaded-app>.apk
   # On Android 14+ (API 34+), add --bypass-low-target-sdk-block:
   adb install -r --bypass-low-target-sdk-block <downloaded-app>.apk
   ```

### Option B: Interactive Installer Script (Windows PowerShell)

Run the included [`install.ps1`](./install.ps1) script from the repository root. It checks for `adb` and `java`, connects to your TV (USB or `IP:5555`), lets you choose which module(s) to build and install, and automatically adds `--bypass-low-target-sdk-block` on Android 14+:

```powershell
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

### Manual Build & Install

#### Prerequisites
- JDK 8+ (source/target compatibility is Java 1.8)
- Android SDK with API 33 installed (`ANDROID_HOME` or per-module `local.properties`)
- `adb` (Android Platform Tools)
- USB debugging or ADB over TCP/IP enabled on your TV/box

#### 1. Build the APKs

Each module is a standalone Gradle project.

**Windows (PowerShell):**
```powershell
cd jac_lite_browser
.\gradlew.bat assembleDebug

cd ..\jac_smart_hub
.\gradlew.bat assembleDebug

cd ..\jac_cast
.\gradlew.bat assembleDebug
```

**macOS / Linux:**
```bash
(cd jac_lite_browser && ./gradlew assembleDebug)
(cd jac_smart_hub && ./gradlew assembleDebug)
(cd jac_cast && ./gradlew assembleDebug)
```

### 2. Connect to Your TV / Box over Wi-Fi

```bash
adb connect <TV_IP_ADDRESS>:5555
adb devices
adb shell getprop ro.build.version.release
```

### 3. Install the APKs

**Android 4.4 – 13:**
```bash
adb install -r jac_lite_browser/app/build/outputs/apk/debug/app-debug.apk
adb install -r jac_smart_hub/app/build/outputs/apk/debug/app-debug.apk
adb install -r jac_cast/app/build/outputs/apk/debug/app-debug.apk
```

**Android 14+ (required because `targetSdk` is 22):**
```bash
adb install -r --bypass-low-target-sdk-block jac_lite_browser/app/build/outputs/apk/debug/app-debug.apk
adb install -r --bypass-low-target-sdk-block jac_smart_hub/app/build/outputs/apk/debug/app-debug.apk
adb install -r --bypass-low-target-sdk-block jac_cast/app/build/outputs/apk/debug/app-debug.apk
```

### 4. Tips for Reviving Old TVs
- If you install `jac_smart_hub`, press the **Home** button on your remote and choose **JAC Smart Hub** as the default launcher (always keep a way to revert via ADB if needed).
- Use the built-in RAM manager dialog inside `jac_smart_hub` to clear background apps before streaming video on 512 MB RAM devices.
- On Windows, `.\reconnect_tv_adb.ps1` helps re-establish flaky Wi-Fi ADB sessions.

---

## Privacy & Ignored Local Files

Local secrets (`.env*`, `yt_cookies.txt`, `local.properties`, `tv_adb_state.json`), backups, compiled APKs/binaries, logs, and reverse-engineering dumps are excluded via `.gitignore` and are not committed to this repository. App assets such as `**/assets/*.txt` (e.g., `adservers.txt`) are explicitly kept tracked.
