#!/usr/bin/env bash
# Runs on the GitHub Actions runner with a booted emulator.
# Usage: run-on-emulator.sh <api-level> <debug|release>
# Every case records: command, screenshot, logcat slice, server log slice.
set -u
API="$1"; BUILD="$2"
PKG="com.loomview.app"
VIEWER=".ui.viewer.ViewerActivity"
PORT=8765
OUT="results/api${API}-${BUILD}"
mkdir -p "$OUT"

record_env() {
  {
    echo "api=$API build=$BUILD"
    adb shell getprop ro.build.version.release
    adb shell getprop ro.build.version.sdk
    adb shell dumpsys package com.google.android.webview | grep -m1 versionName
    adb shell dumpsys package com.android.webview | grep -m1 versionName
  } > "$OUT/environment.txt" 2>&1
}

capture() {  # capture <case-name>
  adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true
  adb logcat -d > "$OUT/$1.logcat.txt" 2>/dev/null || true
  adb logcat -c || true
}

run_case() {  # run_case <case-name> <adb shell command...>
  local name="$1"; shift
  echo "\$ adb shell $*" >> "$OUT/commands.txt"
  adb shell "$@" >> "$OUT/$name.stdout.txt" 2>&1
  echo "exit=$?" >> "$OUT/$name.stdout.txt"
  sleep 3
  capture "$name"
}

record_env

APK="apks/app-${BUILD}.apk"
echo "apk=$APK" >> "$OUT/environment.txt"
adb install -r "$APK" >> "$OUT/install.txt" 2>&1

# Payload server on the runner host; emulator sees it as 10.0.2.2.
python3 verification/payload_server.py --port "$PORT" > "$OUT/server.txt" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT
sleep 1

HOST="10.0.2.2:$PORT"

# A2: arbitrary-URL intents into ViewerActivity
for spec in \
  "https-intent|https://$HOST/external.html" \
  "http-intent|http://$HOST/external.html" \
  "javascript-intent|javascript:alert(1)" \
  "file-appdata-intent|file:///data/data/$PKG/" \
  "file-sdcard-intent|file:///sdcard/Download/probe.html" ; do
  name="${spec%%|*}"; data="${spec#*|}"
  run_case "A2-$name" am start -n "$PKG/$VIEWER" -a android.intent.action.VIEW -d "$data"
done

# A2b: SEND intent with EXTRA_STREAM (same data set, one representative)
run_case "A2-send-stream" am start -n "$PKG/$VIEWER" \
  -a android.intent.action.SEND --eu android.intent.extra.STREAM "http://$HOST/external.html"

# D: BROWSABLE launch
run_case "D-browsable" am start -a android.intent.action.VIEW \
  -c android.intent.category.BROWSABLE -d "http://$HOST/external.html"

# D: backup surface
adb shell bmgr backupnow "$PKG" > "$OUT/D-bmgr.txt" 2>&1 || true
adb backup -f "$OUT/D-backup.ab" -noapk "$PKG" >> "$OUT/D-bmgr.txt" 2>&1 || true

# Process / wallpaper service state snapshot
adb shell dumpsys activity processes > "$OUT/processes.txt" 2>&1 || true
adb shell dumpsys wallpaper > "$OUT/wallpaper.txt" 2>&1 || true

# TODO_REPO: wallpaper set + reboot persistence (A3), SAF picker flows (B2),
# renderer crash (C1), FPS cap (C2), audio (C3), touch (C4) need UI
# automation against the real UI; payloads for them live in payloads/.

cp results/server-requests.jsonl "$OUT/server-requests.jsonl" 2>/dev/null || true
echo "done: $OUT"
ls -la "$OUT"
