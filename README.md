<div align="center">

# Loomview-check

**A security-hardened fork of [Loomview](https://github.com/arclant/Loomview) — the live wallpaper engine that renders interactive HTML on your Android home screen.**

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-brightgreen.svg)](https://developer.android.com/about/versions/oreo)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9-purple.svg)](https://kotlinlang.org/)
[![Security gates](https://github.com/alone-ieol/Loomview-check/actions/workflows/security-gates.yml/badge.svg)](https://github.com/alone-ieol/Loomview-check/actions/workflows/security-gates.yml)

</div>

---

## About this fork

[Loomview](https://github.com/arclant/Loomview) by arclant lets you set **any HTML file** as your home screen wallpaper — particles, WebGL shaders, canvas animations, touch-reactive scenes. If it runs in a browser, it runs on your wallpaper.

This fork keeps that idea and changes one assumption: **a wallpaper file is untrusted input.** Wallpapers are shared online, and the HTML you set may not be HTML you wrote. The upstream app was built for convenience; this fork is built so that a hostile or broken wallpaper file cannot reach the network, read other files, navigate away, or take the app down with it.

The changes below came out of dynamic verification on emulators (Android 8.0 / 14 / 15, debug and release builds), not just code reading: each hardening measure targets behavior that was actually reproduced, and the verification harness that found it lives in this repository.

## What's different from upstream

### Security

| Area | Upstream | This fork |
|---|---|---|
| Network | `INTERNET` permission declared in release builds | Release builds do not request `INTERNET` at all (debug manifest only), so the OS blocks every socket — including WebSocket / WebRTC |
| What can be loaded | Viewer accepts arbitrary URIs (`https://`, `file://`, `javascript:`, …) via intents | Only local `content://` documents; everything else is refused at the viewer entry and when setting a wallpaper |
| Navigation & sub-resources | Page can navigate and load freely | `UrlPolicy` confines the page to the loaded document; remote and `file://` sub-resources are blocked in the WebView |
| File access | `file://` access enabled in the WebView | Disabled (`allowFileAccess=false`, including from file URLs) |
| Backup | Enabled with default rules | Disabled, with all data-extraction domains (cloud backup and device transfer) excluded |
| Logging | Full URLs and console output logged in release builds | Debug-only; the app's own log lines do not include URLs (page console output is forwarded in debug builds) |

### Stability

- **Renderer crash containment** — if the WebView renderer dies (crash / out of memory), the viewer closes and the wallpaper reloads a bounded number of times instead of crashing the app or looping forever.
- **Unresponsive-page watchdog** — a page stuck in a busy loop is detected by heartbeat; the wallpaper WebView is recreated (giving up after repeated hangs) and the viewer closes, instead of freezing silently.
- **FPS-cap script rewrite** — multiple `requestAnimationFrame` loops are capped fairly and `cancelAnimationFrame` works.
- **Wallpaper surface fixes** — VirtualDisplay release/recreation races that could leave a black wallpaper are handled; choosing a different file recovers after the watchdog has given up.
- **Corruption tolerance** — a damaged settings store or a revoked file permission degrades to defaults / a placeholder instead of crashing.
- **Guaranteed back-press exit** in the viewer.

### Verification & CI

- **Security gates on every push/PR** (plus a weekly run): build, Android Lint, CodeQL, custom Semgrep rules for the WebView/entry-point invariants, forbidden-pattern and required-validation checks, and dependency review. A regression that reintroduces `INTERNET` in release or deletes entry/navigation validation fails CI.
- **Emulator dynamic-verification harness** (`verification/`, `loomview-verify` workflow): runs the app on Android 8.0 / 14 / 15 in debug and release, probes external communication, intent handling, file access, and crash behavior, and records logs and screenshots as artifacts.
- **Supply-chain hardening**: GitHub Actions pinned by commit SHA, Gradle dependency verification metadata, and Gradle distribution checksum verification (explicitly checked in the `build-apk` workflow; `distributionSha256Sum` is also recorded in `gradle-wrapper.properties`).
- **APK build workflow** (`build-apk`) for producing installable builds from CI.

## Features (from upstream)

- 🌐 Renders HTML/CSS/JavaScript via the system WebView (Chromium), including WebGL
- 👆 Touch-reactive wallpapers
- 🎨 Built-in file browser with grid/list view, favorites, and recents
- ⚙️ Render quality settings (Native / Standard / Saver) and FPS cap
- 🔋 Auto-downgrade on low battery
- 🌙 Light / Dark / System theme
- 🌍 Multilingual (English, Traditional Chinese)
- 🖼️ Gradient thumbnail previews in the system wallpaper picker
- 📁 Files are picked via the Storage Access Framework — no storage permission required

## Screenshots

<div align="center">
  <video src="https://github.com/user-attachments/assets/2c8be4f6-bcc0-4c2d-98bf-ebed70d5b130" width="200" autoplay loop muted playsinline></video>
</div>

*Demo video from the upstream project. The wallpaper shown was created with [Bokeh Depth Studio](https://bokehdepthstudio.com), another project by the upstream author.*

## Security model

Loomview runs **HTML/JavaScript that you did not write**, so the app is built around the assumption that a wallpaper file can be hostile.

What this fork enforces:

- **No network in release builds.** The `INTERNET` permission is only declared by the debug manifest, so the OS blocks every socket of a release build (including WebSocket / WebRTC, which `shouldInterceptRequest` cannot see). Remote `http(s)/ws(s)` sub-resources are additionally blocked in the WebView by `UrlPolicy`.
- **Only `content://` documents are loaded.** The viewer activity is exported (it appears in "Open with"), so the incoming URI is re-validated: `https://`, `file://`, `javascript:`, `intent://` and friends are refused, both when opening a file and when setting it as the wallpaper.
- **No navigation away from the loaded file.** A page cannot redirect the viewer or the wallpaper to another site, and cannot load `file://` or other `content://` documents as sub-resources.
- **No native bridge, no device permissions.** There is no `addJavascriptInterface`; camera, microphone and location requests are denied; file access (`file://`) is disabled in the WebView.
- **Renderer crashes and hangs are contained.** The viewer closes and the wallpaper reloads at most a few times before giving up, instead of crashing the app or looping.
- **Debug logging is debug-only**, and the app's own log lines do not include URLs. Backup is disabled, with all data-extraction domains (including `device_*`) excluded.

What it does **not** guarantee:

- A page can still use CPU/GPU and battery. The FPS cap is cooperative (a page can bypass the `requestAnimationFrame` hook); the render-quality scale is enforced by the host.
- Pages may autoplay audio, and a wallpaper receives the touch events that reach it.
- The WebView itself is part of the system; keep *Android System WebView* / Chrome updated.

Found a vulnerability? See [SECURITY.md](SECURITY.md) — please report privately.

## Verification status

Honest scope, so nobody has to guess:

- **Verified in CI**: the app builds, unit tests pass, and the security gates above pass on every push to `main`.
- **Verified on emulators** (loomview-verify run #19, commit `ff2a7c6`, Android 8.0 / 14 / 15, debug and release, plus an api35 verification-only build with cleartext to the test host permitted at OS level as a positive control): the probe server records GET and POST (self-checked each run) and no POST/fetch/beacon from a page reached it in any cell; POST navigation to a remote URL and to another `content://` document is blocked and the loaded document stays displayed; JS dialogs are suppressed and page execution continues; a hung page's viewer is closed by the watchdog with no renderer CPU remaining. Earlier runs additionally showed: release builds hold no `INTERNET` permission; explicit intents with `https://` / `javascript:` / `file://` are refused; SAF-imported HTML displays; `file://` access to app internals and cross-file `content://` reads fail; clipboard/geolocation/getUserMedia are denied. (Picker automation is occasionally flaky, so individual cells can miss probes and now fail the cell; results above are from cells where probes loaded, 84/98 in run #19.)
- **Not yet fully verified**: live-wallpaper behavior on real devices (watchdog recovery, touch forwarding, screen on/off) and wallpaper-mode probes generally. These are tracked as open items, not silently assumed safe.

## Requirements

- Android 8.0 (API 26) or higher
- To build: JDK 17 and Gradle 8.7 (this repository does not ship a Gradle wrapper; CI provisions Gradle directly; the `build-apk` workflow verifies its checksum)

## Building from Source

```bash
git clone https://github.com/alone-ieol/Loomview-check.git
cd Loomview-check
gradle :app:assembleDebug     # or :app:assembleRelease
```

Or open the project in Android Studio and point it at a local Gradle 8.7 distribution.

Notes:

- The release build has **no signing configuration** in this repository; sign it with your own key before distributing. CI's `build-apk` workflow produces a debug APK and a throwaway-test-signed release APK for verification only.
- For development, `gradle :app:assembleDebug -Ploomview.allowRemoteContent=true` allows remote sub-resources in a debug build (for example to load Eruda). Never ship such a build.

## Architecture

| Layer | Technology |
|---|---|
| UI | Jetpack Compose + Material 3 |
| Live Wallpaper Engine | `WallpaperService` + `WebView` + `VirtualDisplay` |
| Data Persistence | Room (file records) + DataStore (settings) |
| Dependency Injection | Hilt |
| Image Loading | Coil |
| File Access | Storage Access Framework (SAF) |

### How the wallpaper engine works

The core challenge is rendering a hardware-accelerated `WebView` (with WebGL support) inside a `WallpaperService`, which normally does not provide a window for hardware acceleration.

Loomview solves this using the **`Presentation` + `VirtualDisplay` pattern**:

1. A `VirtualDisplay` is created mirroring the physical screen dimensions.
2. A `Presentation` window is attached to it, providing a proper hardware-accelerated `Window`.
3. The `WebView` is hosted inside this `Presentation`, enabling full WebGL support.
4. The rendered output flows from the `VirtualDisplay` to the wallpaper surface.

## Contributing

Issues and pull requests about the hardening, verification harness, and CI gates are welcome here. For the core wallpaper engine and app features, please consider contributing to the [upstream project](https://github.com/arclant/Loomview) as well, so improvements reach both.

## License

This repository is a modified fork of [arclant/Loomview](https://github.com/arclant/Loomview). See [NOTICE](NOTICE) for attribution and a summary of changes.

```
Copyright 2026 Loomview Contributors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0
```
