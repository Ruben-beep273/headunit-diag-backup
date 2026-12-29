# HeadUnit Diag & Backup

A lightweight Android diagnostic and local Wi-Fi backup utility built in Kotlin for aftermarket Android car head units (Android 10 / API 29, 2 GB RAM, wide-bar `1280x452` landscape displays).

## Features

- **Compact Landscape UI**: Slim top bar with two large touch-friendly buttons (`Create Backup ZIP` and `Start Wi-Fi Transfer`), paired with a horizontal split layout displaying a scannable QR code + local URL on the left and a scrollable monospace diagnostic log on the right.
- **One-Tap Diagnostic & APK Backup (`headunit_backup.zip`)**:
  - `device_info.txt`: Local/UTC date, time, timezone, `DisplayMetrics` (resources & real display), and `android.os.Build` properties.
  - `getprop.txt`: Full output of `getprop`.
  - `packages.txt`: Complete list of installed packages and `sourceDir` paths.
  - **Priority APK + `oat/` Backup** (capped at 150 MB): Copies `.apk` files and readable sibling `oat/` (`.vdex` / `.odex`) files for `com.android.settings` and packages matching `setting`, `carset`, `factory`, `engineer`, `zlink`, or `tlink`, prioritizing `com.android.settings` and car/factory settings packages first.
- **Embedded Local Wi-Fi Transfer**:
  - Lightweight `java.net.ServerSocket` HTTP server on port `8080` serving an HTML download page at `/` and streaming `headunit_backup.zip` at `/headunit_backup.zip`.
  - Automatically detects the active Wi-Fi/hotspot IPv4 address (skipping loopback) and generates a scannable QR code via `com.google.zxing:core`.

## Build

```bash
./gradlew assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
