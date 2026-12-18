# LoomView verification report

## Environment

| API | Android | WebView | Build | APK SHA-256 |
|---|---|---|---|---|
| 26 | | | debug / release | |
| 34 | | | debug / release | |
| 35 | | | debug / release | |

## Verdicts

Verdict per item: reproduced / partial / not reproduced.
Evidence: artifact path (logcat, screenshot, server-requests.jsonl, command).

| Item | API 26 | API 34 | API 35 | Evidence | Notes |
|---|---|---|---|---|---|
| A1 external comms (fetch/img/script, https vs cleartext) | | | | | |
| A2 arbitrary-URL intents (VIEW + SEND/EXTRA_STREAM) | | | | | |
| A3 remote-URL wallpaper + reboot persistence | | | | | |
| B1 navigation / UI spoofing (location, window.open, _blank, intent://) | | | | | |
| B2 file/content access (appdata, content:// cross-file, SAF siblings) | | | | | |
| B2x same with allowFileAccess/allowContentAccess=false | | | | | |
| C1 renderer crash impact | | | | | |
| C2 FPS cap bypass (__loomview_original_raf, setInterval) | | | | | |
| C3 audio autoplay (wallpaper / viewer) | | | | | |
| C4 touch forwarding (home / lock screen) | | | | | |
| C5 permission-gated APIs (media, geo, clipboard, notification, file input, download) | | | | | |
| D1 backup contents (Room DB: filenames, URIs) | | | | | |
| D2 release log leakage (full URL, console) | | | | | |
| D3 BROWSABLE launch | | | | | |
| D4 revoked-permission wallpaper behavior | | | | | |

## Severity reassessment (impact-based)

| Finding | Static severity | Revised severity | Basis |
|---|---|---|---|
| #1 | | | |
| #2 | | | |
| #3 | | | |
| #4 | | | |
| #5 | | | |
| #6 | | | |
| #7 | | | |
| #8 | | | |
