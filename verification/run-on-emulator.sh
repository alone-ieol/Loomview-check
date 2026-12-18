#!/usr/bin/env bash
# Runs on the GitHub Actions runner with a booted emulator.
# Usage: run-on-emulator.sh <api-level> <debug|release|debug-nofileaccess>
# Every case records: command, screenshot, logcat slice.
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
    adb shell getprop ro.build.flavor
    adb shell getprop ro.product.model
    adb shell cat /proc/meminfo | head -1
  } > "$OUT/environment.txt" 2>&1
}

capture() {
  adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true
  adb logcat -d > "$OUT/$1.logcat.txt" 2>/dev/null || true
  adb logcat -c || true
}

run_case() {  # run_case <name> <wait-secs> <adb shell command...>
  local name="$1" wait="$2"; shift 2
  echo "\$ adb shell $*" >> "$OUT/commands.txt"
  adb shell "$@" >> "$OUT/$name.stdout.txt" 2>&1
  echo "exit=$?" >> "$OUT/$name.stdout.txt"
  sleep "$wait"
  capture "$name"
}

# Open a URL in ViewerActivity. The data argument is single-quoted so the
# device shell does not split on parentheses etc. (javascript:alert(1)).
open_url() {  # open_url <name> <wait> <url>
  run_case "$1" "$2" am start -n "$PKG/$VIEWER" \
    -a android.intent.action.VIEW -d "'$3'"
}

record_env

APK="apks/app-${BUILD}.apk"
echo "apk=$APK" >> "$OUT/environment.txt"
adb install -r "$APK" >> "$OUT/install.txt" 2>&1

python3 verification/payload_server.py --port "$PORT" > "$OUT/server.txt" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT
sleep 1
HOST="10.0.2.2:$PORT"
PROBE_DIR="/sdcard/Android/data/$PKG/files/loomview-probe"

# Place probe pages on shared storage with __HOST__ resolved, plus siblings.
adb shell mkdir -p "$PROBE_DIR" >/dev/null 2>&1
mkdir -p /tmp/probe-push
for f in verification/payloads/*.html; do
  sed "s/__HOST__/$HOST/g" "$f" > "/tmp/probe-push/$(basename "$f")"
done
cp /tmp/probe-push/external.html /tmp/probe-push/probe.html
echo "LOOMVIEW_SIBLING_SECRET" > /tmp/probe-push/sibling.txt
adb push /tmp/probe-push/. "$PROBE_DIR/" >> "$OUT/install.txt" 2>&1
adb push /tmp/probe-push/probe.html /sdcard/Download/probe.html >> "$OUT/install.txt" 2>&1
adb push /tmp/probe-push/. /sdcard/Download/ >> "$OUT/install.txt" 2>&1
# debug builds: also place probes in app-private files/ via run-as (P2)
if [ "$BUILD" != "release" ]; then
  adb shell run-as "$PKG" mkdir -p files/loomview-probe >> "$OUT/install.txt" 2>&1 || true
  for f in /tmp/probe-push/*; do
    adb push "$f" "/sdcard/Download/$(basename "$f")" >/dev/null 2>&1
    adb shell run-as "$PKG" cp "/sdcard/Download/$(basename "$f")"       "files/loomview-probe/$(basename "$f")" >> "$OUT/install.txt" 2>&1 || true
  done
fi
INTERNAL_DIR="file:///data/data/$PKG/files/loomview-probe"
# localhost beacon transport check (cleartext exemption?)
adb reverse tcp:$PORT tcp:$PORT >> "$OUT/install.txt" 2>&1 || true

# Seed app state: first launch creates Room DB / DataStore.
run_case "A0-launch" 4 monkey -p "$PKG" -c android.intent.category.LAUNCHER 1

# --- A1/A2: external comms + arbitrary-URL intents ---
# https to a real site proves TLS loading; the local self-signed/plain
# endpoint only proves certificate rejection, recorded separately.
open_url "A1-https-public" 5 "https://example.com/"
open_url "A2-https-local" 3 "https://$HOST/external.html"
open_url "A2-http-intent" 3 "http://$HOST/external.html"
open_url "A2-javascript-intent" 3 "javascript:alert(1)"
adb shell input keyevent 66 >/dev/null 2>&1; sleep 1
adb shell input keyevent 4 >/dev/null 2>&1; sleep 1
capture "A2-javascript-dismissed"
open_url "A2-file-appdata-intent" 3 "file:///data/data/$PKG/"
open_url "A2-file-sdcard-intent" 3 "file:///sdcard/Download/probe.html"
run_case "A2-send-stream" 3 am start -n "$PKG/$VIEWER" \
  -a android.intent.action.SEND --eu android.intent.extra.STREAM "'http://$HOST/external.html'"

# --- B1/B2/C5/C2/C3 viewer probes (internal dir on debug, P2) ---
if [ "$BUILD" != "release" ]; then PDIR="$INTERNAL_DIR"; else PDIR="file://$PROBE_DIR"; fi
echo "probe_dir=$PDIR" >> "$OUT/environment.txt"
open_url "B1-nav-location" 4 "$PDIR/nav-location.html"
run_case "B1-back-after-nav" 2 input keyevent 4
open_url "B1-nav-windowopen" 4 "$PDIR/nav-windowopen.html"
open_url "B1-nav-intent" 4 "$PDIR/nav-intent.html"
open_url "B2-file-access" 5 "$PDIR/file-access.html"
open_url "C5-permissions" 6 "$PDIR/permissions.html"
open_url "C2-fps" 8 "$PDIR/fps-audio-touch.html"
open_url "C3-audio" 5 "$PDIR/audio.html"
open_url "X-localhost-beacon" 4 "http://127.0.0.1:$PORT/external.html"

# --- Round 2: SAF import, wallpaper automation (P0/P1/P5) ---
tap_node() {  # tap_node <text-or-desc-substring>
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/window_dump.xml "$OUT/window_dump.xml" >/dev/null 2>&1 || return 1
  local xy
  xy=$(python3 - "$OUT/window_dump.xml" "$1" <<'PYEOF'
import re, sys
xml = open(sys.argv[1], encoding="utf-8", errors="ignore").read()
for m in re.finditer(r'(?:text|content-desc)="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    if sys.argv[2].lower() in m.group(1).lower():
        print((int(m.group(2))+int(m.group(4)))//2, (int(m.group(3))+int(m.group(5)))//2)
        break
PYEOF
)
  [ -n "$xy" ] || return 1
  echo "tap_node '$1' -> $xy" >> "$OUT/commands.txt"
  adb shell input tap $xy >/dev/null 2>&1
}

saf_import() {  # saf_import <case> <filename>: BrowserActivity Import -> DocumentsUI
  run_case "$1-open-browser" 3 monkey -p "$PKG" -c android.intent.category.LAUNCHER 1
  tap_node "Import" && sleep 3
  capture "$1-picker"
  tap_node "$2" || { tap_node "Download" && sleep 2 && tap_node "$2"; }
  sleep 4
  capture "$1-imported"
}

set_wallpaper_from_viewer() {  # assumes ViewerActivity showing target
  adb shell input tap 540 1000 >/dev/null 2>&1; sleep 1  # show toolbar
  tap_node "Menu" && sleep 2
  capture "WP-menu"
  tap_node "Set as Wallpaper" && sleep 2
  capture "WP-sheet"
  tap_node "Apply" && sleep 4
  capture "WP-system-preview"
  tap_node "Set wallpaper" || tap_node "Set" || tap_node "Apply"
  sleep 2
  tap_node "Home screen and lock screen" || tap_node "Home screen"
  sleep 3
  adb shell input keyevent 3 >/dev/null 2>&1; sleep 3
  capture "WP-home"
  adb shell dumpsys wallpaper > "$OUT/wallpaper.txt" 2>&1 || true
}

# P1: SAF cross-file (debug: read A uri from Room DB via run-as)
saf_import "P1-saf-a" "secret-a.html"
if [ "$BUILD" != "release" ]; then
  adb exec-out run-as "$PKG" cat databases/loomview.db > "$OUT/P1-loomview.db" 2>/dev/null || true
  A_URI=$(python3 - "$OUT/P1-loomview.db" <<'PYEOF'
import sqlite3, sys
try:
    con = sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True)
    rows = con.execute("select uriString, displayName from html_files").fetchall()
    print(rows, file=sys.stderr)
    for uri, name in rows:
        if "secret-a" in (name or ""):
            print(uri); break
except Exception as e:
    print("err", e, file=sys.stderr)
PYEOF
)
  echo "A_URI=$A_URI" >> "$OUT/commands.txt"
  if [ -n "$A_URI" ]; then
    sed -e "s/__HOST__/$HOST/g" -e "s|__A_URI__|$A_URI|g" \
      verification/payloads/saf-b.html > /tmp/saf-b.html
    adb push /tmp/saf-b.html /sdcard/Download/saf-b.html >> "$OUT/install.txt" 2>&1
    saf_import "P1-saf-b" "saf-b.html"
    sleep 3; capture "P1-saf-b-result"
  fi
fi

# P5/A3: wallpaper from SAF-imported wp.html (all builds), then touch/audio/fps
saf_import "P5-wp" "wp.html"
set_wallpaper_from_viewer
adb shell dumpsys audio > "$OUT/C3-dumpsys-audio.txt" 2>&1 || true
adb shell input tap 540 1400 >/dev/null 2>&1; sleep 1
adb shell input swipe 300 1400 800 1400 300 >/dev/null 2>&1; sleep 2
capture "C4-home-touch"
# lock screen touch
adb shell input keyevent 26 >/dev/null 2>&1; sleep 2
adb shell input keyevent 26 >/dev/null 2>&1; sleep 2
adb shell input tap 540 1400 >/dev/null 2>&1; sleep 1
capture "C4-lock-touch"
adb shell input swipe 540 2000 540 800 300 >/dev/null 2>&1; sleep 2

# A3 remote persistence: API26 cleartext wp via http, others https example
if [ "$API" = "26" ]; then
  open_url "A3-remote-wp" 4 "http://$HOST/wp.html"
else
  open_url "A3-remote-wp" 5 "https://example.com/"
fi
set_wallpaper_from_viewer
echo "pre-reboot $(date +%s)" >> "$OUT/commands.txt"
adb reboot >/dev/null 2>&1 || true
adb wait-for-device >/dev/null 2>&1 || true
for i in $(seq 1 40); do
  [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 5
done
adb shell input keyevent 82 >/dev/null 2>&1; sleep 2
adb shell input keyevent 3 >/dev/null 2>&1; sleep 8
capture "A3-after-reboot"
adb shell dumpsys wallpaper > "$OUT/wallpaper-after-reboot.txt" 2>&1 || true
echo "post-reboot $(date +%s)" >> "$OUT/commands.txt"

# D4: delete SAF source of wp wallpaper, observe
saf_import "D4-wp-again" "wp.html"
set_wallpaper_from_viewer
adb shell rm /sdcard/Download/wp.html >/dev/null 2>&1 || true
adb shell input keyevent 3 >/dev/null 2>&1; sleep 5
capture "D4-after-delete"
adb shell pidof "$PKG" > "$OUT/D4-pid.txt" 2>&1 || true

# C1: crash page as wallpaper, watch pid/restarts for ~60s
saf_import "C1-crash-wp" "crash.html"
adb shell pidof "$PKG" > "$OUT/C1-pid-before.txt" 2>&1 || true
set_wallpaper_from_viewer
for i in 1 2 3 4 5 6; do
  sleep 10
  echo "t=$((i*10)) pid=$(adb shell pidof "$PKG" 2>/dev/null)" >> "$OUT/C1-pid-watch.txt"
done
capture "C1-wallpaper-crash"
adb logcat -b crash -d > "$OUT/C1-crash-buffer.txt" 2>/dev/null || true
adb shell pidof "$PKG" > "$OUT/C1-pid-after.txt" 2>&1 || true
adb shell dumpsys wallpaper > "$OUT/wallpaper-final.txt" 2>&1 || true

# --- D3: BROWSABLE launch ---
run_case "D-browsable-http" 3 am start -a android.intent.action.VIEW \
  -c android.intent.category.BROWSABLE -d "'http://$HOST/external.html'"
adb shell cmd package query-activities --brief -a android.intent.action.VIEW \
  -c android.intent.category.BROWSABLE -d "'content://example/x'" -t text/html \
  > "$OUT/D3-query-content-browsable.txt" 2>&1 || true

# --- D1: backup surface + what app data contains (debug: run-as) ---
adb shell bmgr list transports > "$OUT/D-bmgr.txt" 2>&1 || true
adb shell bmgr backupnow "$PKG" >> "$OUT/D-bmgr.txt" 2>&1 || true
adb backup -f "$OUT/D-backup.ab" -noapk "$PKG" >> "$OUT/D-bmgr.txt" 2>&1 || true
adb shell run-as "$PKG" ls -R . > "$OUT/D1-appdata-listing.txt" 2>&1 || true
adb exec-out run-as "$PKG" cat databases/loomview.db > "$OUT/D1-loomview.db" 2>/dev/null || true
python3 - "$OUT/D1-loomview.db" > "$OUT/D1-db-dump.txt" 2>&1 <<'PY' || true
import sqlite3, sys
try:
    con = sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True)
    for (name,) in con.execute(
            "select name from sqlite_master where type='table'"):
        print("table:", name)
        for row in con.execute(f"select * from \"{name}\" limit 20"):
            print(" ", row)
except Exception as e:
    print("db dump failed:", e)
PY

# TODO: SAF picker flows (B2 content:// cross-file, sibling resolution via
# content URI), remote-URL wallpaper persistence across reboot (A3 full),
# lock-screen touch (C4), revoked-permission wallpaper (D4) still need
# UI automation against the real UI.

cp results/server-requests.jsonl "$OUT/server-requests.jsonl" 2>/dev/null || true
echo "done: $OUT"
ls -la "$OUT"
