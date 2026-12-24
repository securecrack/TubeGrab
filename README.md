# TubeGrab

TubeGrab is an Android video/audio downloader built on [yt-dlp](https://github.com/yt-dlp/yt-dlp), [youtubedl-android](https://github.com/yausername/youtubedl-android), and FFmpeg. Paste a link and download from YouTube and the many other sites yt-dlp supports.

TubeGrab is a fork of [Seal](https://github.com/JunkFood02/Seal) by JunkFood02, renamed and adapted, and is distributed under the GNU General Public License v3.0 (see [LICENSE](LICENSE)).

## Download

Grab the latest APK from the [Releases](https://github.com/securecrack/TubeGrab/releases) page.

- `TubeGrab-<version>-generic-arm64-v8a-release.apk` — 64-bit ARM (most phones)
- `TubeGrab-<version>-generic-armeabi-v7a-release.apk` — 32-bit ARM (older phones)
- `TubeGrab-<version>-generic-x86_64-release.apk` — x86_64 emulators/devices
- `TubeGrab-<version>-generic-universal-release.apk` — all ABIs

APKs are signed for this project; verify the source before installing. Android 7.0 (API 24) or newer is required.

## Features

- Download videos, audio, playlists, subtitles, and thumbnails via yt-dlp.
- Choose format, quality, codec, container, and audio-only extraction (FFmpeg).
- Built-in cookie management and network options for sites that need a login.
- Custom yt-dlp command templates for advanced use.
- SponsorBlock integration, download scheduling/queues, and per-task control.
- In-app yt-dlp and app update checks (GitHub releases).

## Build

Requirements: JDK 21 and the Android SDK (compile SDK 35).

```bash
./gradlew assembleGenericDebug
```

The debug APK is written to `app/build/outputs/apk/generic/debug/`.

Release builds expect `keystore.properties` in the repository root (see `app/build.gradle.kts`):

```properties
storeFile=release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

GitHub Actions builds the debug APK on every push and publishes signed release APKs when a `v*` tag is pushed (keystore supplied through repository secrets).

`settings.gradle.kts` resolves the FFmpeg dependency from the [`deps-ffmpeg-0.18.1-16kb`](https://github.com/securecrack/TubeGrab/releases/tag/deps-ffmpeg-0.18.1-16kb) release asset: the five 4 KB-aligned libwebp libraries bundled in youtubedl-android 0.18.1 are swapped for the 16 KB-aligned Termux libwebp 1.6.0 builds so downloads work on 16 KB-page Android 15+ devices and emulators. See `tools/patch_ffmpeg_16kb.py`.

## Credits and license

TubeGrab would not exist without the work of others:

- [Seal](https://github.com/JunkFood02/Seal) — the upstream project this app is forked from (GPL-3.0).
- [yt-dlp](https://github.com/yt-dlp/yt-dlp) — the download engine (Unlicense).
- [youtubedl-android](https://github.com/yausername/youtubedl-android) and [dvd](https://github.com/yausername/dvd) (GPL-3.0).
- [FFmpeg](https://ffmpeg.org/) (GPL/LGPL) and [aria2](https://github.com/aria2/aria2) (GPL-2.0).
- [QuickJS-ng](https://github.com/quickjs-ng/quickjs) (MIT) — bundled JavaScript runtime used by yt-dlp to solve YouTube's JS challenges; prebuilt binaries come from [Termux](https://github.com/termux/termux-packages) packages (16 KB-page aligned on 64-bit ABIs) and are extracted at runtime on arm64-v8a, armeabi-v7a, x86_64 and x86 devices.
- Android Jetpack, Kotlin, Material 3, OkHttp, Coil, Room, Koin, and the other libraries listed in the app's Credits screen.

See [NOTICE](NOTICE) for attribution details. TubeGrab's changes relative to Seal are also available under GPL-3.0 at this repository.

## Disclaimer

TubeGrab is not affiliated with YouTube, Google, or any site it can download from. You are responsible for complying with the terms of service and copyright laws that apply to the content you download. TubeGrab does not bypass DRM or access restrictions.
