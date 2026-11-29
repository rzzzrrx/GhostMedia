# GhostMedia Downloader (1DM / Ghost-Downloader-3 Inspired + Built-in FFmpeg)

An Android Kotlin + Jetpack Compose download manager with built-in offline **FFmpeg** video-to-audio extraction, **1DM / Ghost-Downloader-3** multi-connection segmented downloading, and native **Mega.nz** & **GoFile.io** resolvers.

## Core Features

- **1DM / Ghost-Downloader-3 Segmented Engine** (`SegmentedDownloadEngine`):
  - **Zero-merge pre-allocation**: Workers write directly to exact byte offsets via `RandomAccessFile`, eliminating slow post-download file concatenation.
  - **Dynamic work-stealing**: When a thread finishes early, it splits the largest remaining chunk in half so slow CDN tail connections never stall at 99%.
  - **Per-chunk retry & checkpoint resume**: Saves segment cursors in Room (`chunksJson`) for pause/resume across app restarts, plus a real-time multi-segment chunk visualizer bar.
- **Mega.nz & GoFile.io Resolvers** (`LinkResolver`, `MegaCrypto`):
  - **Mega.nz**: Resolves `mega.nz/file/<id>#<key>` and legacy links, decrypts file metadata, and applies **streaming AES-128-CTR decryption at arbitrary chunk offsets** so even Mega files download multi-threaded.
  - **GoFile.io**: Acquires guest tokens, resolves single files or folders (including password-protected links), and attaches the required `accountToken` cookie to segmented HTTP requests.
- **In-App Browser Sniffer & Share Grabber** (`BrowserSnifferScreen`, `MainActivity`):
  - Sniffs downloadable media URLs & browser `DownloadListener` triggers with cookies/referer headers, and intercepts Android `ACTION_SEND` / `ACTION_VIEW` links.
  - Opens a 1DM-style **Add Download Grabber** dialog to configure filename, thread count (1–16), and auto-convert settings before starting or queuing.
- **Built-in Offline FFmpeg Studio** (`FfmpegAudioConverter`):
  - Powered by `dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9` (SDK 35 & 16 KB page size compatible).
  - Auto-converts finished video downloads or manually converts any local storage video into **MP3**, **M4A (AAC)**, **OPUS**, **FLAC**, **WAV**, or lossless **Copy Audio Stream**, and publishes outputs to `Music/GhostMedia` via `MediaStore`.

## Build & CI

- **GitHub Actions**: Pushing to `main`/`master` triggers [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml), which runs `./gradlew testDebugUnitTest` (via `gradle/actions/setup-gradle`) and uploads Debug & Release APKs as workflow artifacts.
- **Android Studio**: Open this directory in Android Studio Ladybug / Meerkat+ (JDK 17, Android SDK 35) and run `assembleDebug` or `testDebugUnitTest`.
