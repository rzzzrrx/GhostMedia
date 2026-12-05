# vert-dl

[![Build Android APK](https://github.com/rzzzrrx/vert-dl/actions/workflows/build-apk.yml/badge.svg)](https://github.com/rzzzrrx/vert-dl/actions/workflows/build-apk.yml)
[![Latest Release](https://img.shields.io/github/v/release/rzzzrrx/vert-dl?label=release)](https://github.com/rzzzrrx/vert-dl/releases/latest)
![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026–35)-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)

A native Android multi-threaded download manager and offline **FFmpeg** audio studio built with Kotlin and Jetpack Compose. Inspired by **1DM** and **Ghost-Downloader-3**, **vert-dl** combines a work-stealing segmented HTTP engine with `yt-dlp` extraction, HLS/DASH stream capture, native **Mega.nz** / **GoFile.io** resolvers, offline media conversion, and calm Day/Night themes.

---

## Features

### Multi-Connection Segmented Engine
- **Zero-merge pre-allocation**: Workers write directly to exact byte offsets via `RandomAccessFile`, avoiding slow post-download file concatenation.
- **Dynamic work-stealing**: Idle workers split the largest remaining chunk in half so slow CDN tail connections do not stall near 99%.
- **Adaptive HTTP range workers**: Uses HTTP/1.1 range connections with HTTP/2 fallback, sliding-window speed smoothing, per-host rate-limit tracking, and configurable global speed caps.
- **Resilient checkpointing**: Segment cursors are persisted in Room (`chunksJson`) for pause/resume across restarts, paired with a real-time multi-segment chunk visualizer.

### Multi-Protocol & Cloud Host Resolvers
| Source | Capabilities |
| :--- | :--- |
| **Direct HTTP / HTTPS** | Multi-threaded range downloads (1–16 or Auto threads), batch enqueue, expired-link refresh |
| **yt-dlp** | YouTube, Bilibili (with short-link expansion), and 1000+ sites via `youtubedl-android`, with a `yt-dlp` JSON → `SegmentedDownloadEngine` + `FFmpegKit` fast-path remux and in-app nightly updater |
| **HLS (`.m3u8`) & DASH (`.mpd`)** | Quality selection, segmented download, AES-128 stream decryption, and live HLS recording |
| **Mega.nz** | Resolves `mega.nz/file/<id>#<key>` & legacy links with **streaming AES-128-CTR decryption at arbitrary chunk offsets** for multi-threaded downloads |
| **GoFile.io** | Automatic guest token acquisition, single-file and folder resolution, password-protected links, and `accountToken` cookie handling |
| **FTP** | Direct FTP downloads with size probing |

### Built-in Offline FFmpeg Audio Studio
- Powered by `ffmpeg-kit-full` 8.1.9 (Android 15 / SDK 35 & 16 KB page-size compatible) with `FFprobe` media inspection.
- Optionally auto-converts finished video downloads (off by default) or converts any local media file to **M4A (AAC, default)**, **MP3 (LAME)**, **OPUS**, **FLAC (Lossless)**, or **WAV (PCM 16-bit)** with configurable bitrates and optional source cleanup.
- Exports organized outputs via `MediaStore` into `Download/vert-dl/` (`Videos`, `Musics`, `Compressed`, `Others`, and `Converted`).

### Browser Sniffer, Grabber & Utilities
- **In-App Browser Sniffer & AdBlocker**: Detects downloadable media URLs and `DownloadListener` triggers with cookies/referer headers while filtering ad/tracker hosts.
- **System Integration**: Intercepts Android `ACTION_SEND` / `ACTION_VIEW` intents, offers clipboard link detection, and opens a 1DM-style **Add Download Grabber** dialog before starting or queuing.
- **Proxy & Integrity Verification**: Global or per-task proxy routing (`Auto-Detect`, `HTTP`, `HTTPS/TLS`, `SOCKS5` with auth) and post-download checksum verification (**MD5**, **SHA-1**, **SHA-256**).

---

## Download

Pre-built signed release APKs are published on the [GitHub Releases](https://github.com/rzzzrrx/vert-dl/releases/latest) page:

1. Download `vert-dl-release.apk` from the latest release.
2. Install it on an Android 8.0+ (API 26+) device (`arm64-v8a`, `armeabi-v7a`, or `x86_64`).

---

## Tech Stack

- **UI**: Kotlin 2.1, Jetpack Compose, Material 3, Navigation Compose
- **Storage & State**: Room (KSP), DataStore Preferences, Kotlin Coroutines & Flow
- **Networking**: OkHttp 4.12, custom SOCKS5 / HTTPS-TLS proxy sockets, `kotlinx.serialization`
- **Media Engines**: `dev.ffmpegkit-maintained:ffmpeg-kit-full` 8.1.9, `io.github.junkfood02.youtubedl-android` 0.18.1
- **Testing**: JUnit 4, `kotlinx-coroutines-test`, OkHttp MockWebServer, MockK

---

## Building from Source

**Requirements:** JDK 17, Android SDK 35, Gradle 8.11.1+ (or Android Studio Ladybug / Meerkat+)

```bash
git clone https://github.com/rzzzrrx/vert-dl.git
cd vert-dl

# Run unit tests
./gradlew testDebugUnitTest

# Build debug / release APKs
./gradlew assembleDebug
./gradlew assembleRelease
```

### CI & Releases

Pushing to `main` or creating a `v*` tag triggers [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml), which runs `gradle testDebugUnitTest`, builds Debug and Release APKs, signs the release build using repository secrets (`RELEASE_KEY_PEM`, `RELEASE_CERT_PEM`), uploads build artifacts, and publishes them to GitHub Releases.

---

## License

Licensed under the [GNU General Public License v3.0](LICENSE).
