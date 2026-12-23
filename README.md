# Dmaster Mobile (Android) + Seal / yt-dlp Engine

An Android video downloader combining **Dmaster's floating overlay workflow** with Seal-inspired features and the **yt-dlp Android engine** (with FFmpeg and aria2c support).

## Key Features

- **Hovering Dmaster Logo (`OverlayService`)** — Draggable floating bubble that snaps to screen edges with a drag-to-close target at the bottom.
- **Optional Auto-Show Over Instagram (`AppVisibilityService`)** — Privacy-safe `AccessibilityService` (`canRetrieveWindowContent="false"`) that checks the foreground package name so the logo appears over Instagram and hides outside it.
- **Instant Quick Download Sheet (`ShareReceiverActivity`)** — Tap **Share → Dmaster** for a bottom sheet with quality selection and file sizes.
- **One-Tap Highest Quality Download** — Toggle ON in Settings for an amber lightning badge; one tap immediately downloads the highest available quality (`Video + Audio`).
- **Native MP4 / DASH / HLS Engine** — Concurrent segment downloads, `AES-128` decryption for non-DRM streams, live stream recording with **Stop & Save**, and lossless `MediaExtractor` + `MediaMuxer` muxing.
- **Seal-Inspired Features** — Audio-only M4A extraction, multi-connection parallel chunks, batch download queue, search & filters in Videos screen, thumbnail & subtitle saving, filename templates, and Material You dynamic color toggle.
- **Seal / yt-dlp Fallback Engine (`SealDownloaderEngine`)** — Uses `io.github.junkfood02.youtubedl-android` (`library`, `ffmpeg`, `aria2c` v0.17.3) as a fallback when Dmaster's native resolver cannot inspect a link, then saves the final video to `Movies/<subfolder>/` via `MediaStore` so it appears immediately in your Gallery and Videos screen.

## How to Build the APK (GitHub Actions — Recommended)

This repository includes `.github/workflows/build-apk.yml`:

1. Push to `main` (or trigger **Actions → Build Dmaster Android APK → Run workflow** manually).
2. Wait for the build job to finish (green checkmark).
3. Open the completed workflow run and download the **`Dmaster-Mobile-APK`** artifact under **Artifacts**.
4. Unzip and install `app-debug.apk` on your Android phone (`arm64-v8a` / `armeabi-v7a`).

### Build Locally (Android Studio)

1. Open **Android Studio** and select this project folder.
2. Let Gradle sync (downloads AndroidX, Material 3, Coroutines, and `youtubedl-android` dependencies).
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install `app/build/outputs/apk/debug/app-debug.apk`.

## First-Time Setup on Phone

1. Open **Dmaster** and tap **Start Floating Logo** → allow **Display over other apps** and **Notifications**.
2. *(Optional)* Tap **Auto-Show IG** → enable **Dmaster** in Accessibility Settings so the hovering logo appears only when Instagram is open.
3. Toggle **One-Tap Highest Quality** ON in Settings whenever you want a single tap on the hovering logo to download the best available quality.

## License

This project integrates the `yt-dlp` Android engine components used by Seal (GPL-3.0). See [SEAL-LICENSE](SEAL-LICENSE) for the GNU GPL v3 license text. If you distribute binaries containing these components, comply with GPL-3.0 including providing the corresponding source and license notices.
