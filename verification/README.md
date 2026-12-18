# LoomView dynamic verification (GitHub Actions emulator)

Purpose: verify static-analysis findings #1-#8 for `com.loomview.app`
on Google APIs emulator images, API 26 / 34 / 35, debug and release builds.

## Confirmed from the repository (2026-12-18)

- Single module `:app`, JDK 17, compileSdk/targetSdk 35, minSdk 26,
  AGP 8.5.2, Kotlin 1.9.24, Gradle 8.7 (wrapper properties only;
  no `gradlew`/wrapper jar, so CI provisions Gradle 8.7 directly).
- `ViewerActivity` is `com.loomview.app.ui.viewer.ViewerActivity`,
  exported, `singleTask`; it loadUrl()s `intent.data` (VIEW) or
  `EXTRA_STREAM` (SEND) without scheme validation.
- `WebViewConfigurator.kt` sets `allowFileAccess=true`,
  `allowContentAccess=true`, `mediaPlaybackRequiresUserGesture=false`,
  `MIXED_CONTENT_COMPATIBILITY_MODE`, and logs full URLs plus console
  messages via `Log.d` (also in release; no BuildConfig gate).
- Manifest declares `INTERNET` (commented as temporary, for Eruda)
  and `allowBackup=true`. BROWSABLE filters cover only
  `content`/`file` + `text/html`.
- Release has no signingConfig: CI signs the unsigned release APK
  with a throwaway key so the emulator can install it.
- The comparison build flips both allow*Access flags to false in CI
  only (sed + rebuild); the committed source is untouched.

## Layout

- `.github/workflows/loomview-verify.yml` — build job (debug+release,
  `aapt dump permissions`) and emulator matrix job
  (API 26/34/35 x debug/release) uploading artifacts per cell.
- `verification/run-on-emulator.sh` — runs on the runner against the
  booted emulator: records Android/WebView versions, installs the APK,
  starts the payload server, fires the intent matrix, and captures
  screenshot + logcat + server request log per case.
- `verification/payload_server.py` — host-side HTTP server; the emulator
  reaches it at `10.0.2.2`. Every request is appended as JSONL so
  fetch/img/script beacons are evidence, not impressions.
  HTTPS uses a self-signed certificate: expect certificate rejection in
  WebView unless the CA is installed, so record TLS results separately
  from cleartext results.
- `verification/payloads/*.html` — probe pages (external beacons,
  navigation, file/content access, permission-gated APIs, FPS, audio,
  touch). `__HOST__` is substituted by the server.
- `verification/REPORT_TEMPLATE.md` — per-item verdict table
  (reproduced / partial / not reproduced), evidence links, and
  impact-based severity reassessment for #1-#8.

## Known CI limitations (guess, to confirm on first run)

- Setting a live wallpaper, reboot persistence, lock-screen touch, and
  audible autoplay are hard to observe headlessly; the script records
  process/service state and screenshots, but some items may end as
  "partial" and need one local-device pass.
- SAF picker flows (file A -> persist permission -> file B reading A's
  `content://` URI, sibling relative paths) need UI automation written
  against the real UI; placeholders are marked `TODO_REPO`.
- `adb backup` is deprecated and may return empty on newer APIs;
  `bmgr` output is captured either way.

## Running

Actions tab -> `loomview-verify` -> Run workflow. Artifacts:
`apks` (3 APKs + permissions + SHA256SUMS) and one
`results-api<level>-<build>` per matrix cell.
