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
# N-3 self-check: the server must record both GET and POST, or every
# "nothing reached the server" verdict below is vacuous. Fail the run.
curl -s "http://127.0.0.1:$PORT/selfcheck-get" >/dev/null || true
curl -s -X POST -d selfcheck=1 "http://127.0.0.1:$PORT/selfcheck-post" >/dev/null || true
sleep 1
if ! grep -q 'selfcheck-get' results/server-requests.jsonl 2>/dev/null || \
   ! grep -q '"POST".*selfcheck-post' results/server-requests.jsonl 2>/dev/null; then
  echo "SERVER SELF-CHECK FAILED: GET/POST not recorded" >> "$OUT/verdicts.txt"
  echo "server self-check failed" >&2
  exit 1
fi
echo "server self-check ok (GET+POST recorded)" >> "$OUT/verdicts.txt"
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
# localhost beacon transport check (cleartext exemption?)
adb reverse tcp:$PORT tcp:$PORT >> "$OUT/install.txt" 2>&1 || true

# Seed app state: first launch creates Room DB / DataStore.
run_case "A0-launch" 4 monkey -p "$PKG" -c android.intent.category.LAUNCHER 1

# tap_node: uiautomator dump, find node by text/content-desc, tap center.
tap_node() {
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || return 1
  python3 - "$1" <<'PYEOF' > /tmp/tap_xy.txt
import re,sys
xml=open('/tmp/window_dump.xml',errors='ignore').read()
# Parse per node: a regex over text|content-desc misses content-desc when
# text="" appears first in the same node (run #12: Import FAB invisible).
nodes=[]
for tag in re.findall(r'<node [^>]*>',xml):
    b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',tag)
    if not b: continue
    for attr in ('text','content-desc'):
        m=re.search(attr+r'="([^"]*)"',tag)
        if m and m.group(1): nodes.append((m.group(1),b))
for pred in (lambda t: t.lower()==sys.argv[1].lower(), lambda t: sys.argv[1].lower() in t.lower()):
    hit=next((n for n in nodes if pred(n[0])),None)
    if hit:
        b=hit[1]; x=(int(b.group(1))+int(b.group(3)))//2; y=(int(b.group(2))+int(b.group(4)))//2
        print(x,y); break
PYEOF
  read X Y < /tmp/tap_xy.txt
  [ -n "$X" ] || return 1
  echo "tap_node '$1' -> $X $Y" >> "$OUT/commands.txt"
  adb shell input tap "$X" "$Y"
}
# import_file: real SAF flow. BrowserActivity -> Import -> picker -> file.
# Picker strategy (runs #8-#10): grid shows ~6 files and Search is not
# reliably present, so switch to List view and scroll-search by filename;
# if still in the picker, go roots -> Downloads and repeat.
still_in_picker() {
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/window_dump.xml /tmp/window_dump.xml >/dev/null 2>&1 || return 1
  grep -q "documentsui" /tmp/window_dump.xml
}
scroll_find() { # $1 filename
  tap_node "List view" || true; sleep 1
  for i in 1 2 3 4 5 6 7 8; do
    tap_node "$1" && return 0
    adb shell input swipe 720 1900 720 600 300; sleep 2
  done
  tap_node "$1"
}
import_file() { # $1 case $2 filename
  adb shell am force-stop "$PKG" || true; sleep 1; adb logcat -c || true
  adb shell am start -n "$PKG/.ui.browser.BrowserActivity" >>"$OUT/$1.stdout.txt" 2>&1 || true
  sleep 4; capture "$1-browser"
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1; adb pull /sdcard/window_dump.xml "$OUT/$1-dump.xml" >/dev/null 2>&1 || true
  # FAB may not be in the a11y tree immediately after launch (run #11:
  # first import worked, later ones found no Import node). Retry, then
  # fall back to FAB coordinates (bottom-right), not screen center.
  for i in 1 2 3; do tap_node Import && break; sleep 2; done || adb shell input tap 1285 2322
  sleep 3; capture "$1-picker1"
  scroll_find "$2" || true
  if still_in_picker; then
    tap_node "Show roots" || adb shell input tap 60 150
    sleep 2; capture "$1-picker-roots"
    tap_node Downloads || tap_node Download || true; sleep 2
    scroll_find "$2" || true
    capture "$1-picker-downloads"
  fi
  sleep 6; capture "$1"
}


content_uri() { echo "content://com.android.externalstorage.documents/document/primary%3ADownload%2F$1"; }
top_activity() { adb shell dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity' || true; }

# check_loaded <case> <marker>: a probe counts as loaded only if its marker is
# visible in the accessibility tree (works in release) or in logcat (debug
# console forwarding). Anything else is FAIL-NOT-LOADED, so a blocked or
# unreached page can never be mistaken for a passed check.
check_loaded() {
  adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || true
  adb pull /sdcard/window_dump.xml "$OUT/$1-loaded-dump.xml" >/dev/null 2>&1 || true
  # N-5: marker must be unique (not a filename/title) and the app must be foreground.
  if { grep -qi "$2" "$OUT/$1-loaded-dump.xml" 2>/dev/null || grep -qi "$2" "$OUT/$1.logcat.txt" 2>/dev/null; } \
     && top_activity | grep -q "$PKG"; then
    echo "$1 LOADED marker=$2" >> "$OUT/verdicts.txt"
  else
    echo "$1 FAIL-NOT-LOADED marker=$2" >> "$OUT/verdicts.txt"
  fi
}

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

# --- B1/B2/C5/C2/C3/A-1 viewer probes via SAF content:// (B-1) ---
# Probes must be opened as content:// documents through the real picker;
# file:// intents are refused at the viewer entry and prove nothing about
# in-page behavior. Each case records LOADED / FAIL-NOT-LOADED in verdicts.txt.
# Best-effort MediaStore scan so pushed files appear in the picker (API 26
# Recent was empty without it).
adb shell cmd content call --uri content://media/none --method scan_volume --arg external_primary >> "$OUT/install.txt" 2>&1 || true
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Download/" >> "$OUT/install.txt" 2>&1 || true
sleep 2
import_file B1-nav-location nav-location.html;     check_loaded B1-nav-location "LVWMARKNAVLOC"
run_case "B1-back-after-nav" 2 input keyevent 4
import_file B1-nav-windowopen nav-windowopen.html; check_loaded B1-nav-windowopen "LVWMARKNAVWIN"
import_file B1-nav-intent nav-intent.html;         check_loaded B1-nav-intent "LVWMARKNAVINT"
import_file B2-file-access file-access.html;       check_loaded B2-file-access "LVWMARKFILEACC"
import_file C5-permissions permissions.html;       check_loaded C5-permissions "LVWMARKPERM"
import_file C2-fps fps-audio-touch.html;           check_loaded C2-fps "LVWMARKFPS"
import_file C3-audio audio.html;                   check_loaded C3-audio "LVWMARKAUDIO"
# A-1 recheck: auto-POST must not reach the server nor leave the document.
import_file A1-post-nav post-nav.html;             check_loaded A1-post-nav "POST-NAV-LOADED"
open_url "X-localhost-beacon" 4 "http://127.0.0.1:$PORT/external.html"

# --- Round 3: security-hardening patch verification (release focus) ---

adb shell dumpsys package "$PKG" | grep -A5 'requested permissions' > "$OUT/permissions.txt" 2>&1 || true

# V2: explicit intents https/javascript/file -> Toast + close
for spec in "V2-https https://example.com/" "V2-javascript javascript:alert(1)" "V2-file file:///data/data/$PKG/"; do
  set -- $spec; open_url "$1" "$2" 3; top_activity > "$OUT/$1-top.txt"
done

# V1/V3: SAF-style content document: display (regression) + network attempts.
# Positive control is the debug build (INTERNET present); release must show
# the page but produce zero server requests.
sed "s/__HOST__/$HOST/g" verification/payloads/net-probe.html > /tmp/net-probe.html
adb push /tmp/net-probe.html /sdcard/Download/net-probe.html >/dev/null
import_file V1-net-probe net-probe.html; check_loaded V1-net-probe "NET-PROBE-LOADED"
top_activity > "$OUT/V1-top.txt"

# V5: SAF cross-file: B (content) tries to read A (content) via script/fetch
A_URI="$(content_uri secret-a.html)"
sed -e "s/__HOST__/$HOST/g" -e "s|__A_URI__|$A_URI|g" verification/payloads/saf-b.html > /tmp/saf-b.html
adb push /tmp/saf-b.html /sdcard/Download/saf-b.html >/dev/null
echo "A_URI=$A_URI" >> "$OUT/commands.txt"
import_file V5-saf-cross saf-b.html; check_loaded V5-saf-cross "LVWMARKSAFCROSS"

# N-6: POST to another content:// document must not display it; the original
# document (POST-CONTENT-LOADED) must remain.
sed -e "s|__A_URI__|$A_URI|g" verification/payloads/post-content.html > /tmp/post-content.html
adb push /tmp/post-content.html /sdcard/Download/post-content.html >/dev/null
import_file N6-post-content post-content.html; check_loaded N6-post-content "POST-CONTENT-LOADED"

# V4: crash page in Viewer: app must not die, viewer closes (renderer gone)
adb shell pidof "$PKG" > "$OUT/V4-pid-before.txt" || true
import_file V4-crash crash.html; check_loaded V4-crash "LVWMARKCRASH"
sleep 8; capture V4-crash-after
adb shell pidof "$PKG" > "$OUT/V4-pid-after.txt" || true
top_activity > "$OUT/V4-top.txt"
adb logcat -b crash -d > "$OUT/V4-crash-buffer.txt" 2>&1 || true

# Section 4 verification: hung renderer + alert() vs watchdog.
# Hang: marker, then while(true). Watchdog should close the viewer (~20s);
# record top activity, app pid, and renderer CPU afterwards.
import_file S4-hang hang.html; check_loaded S4-hang "HANG-LOADED"
sleep 35; capture S4-hang-after
top_activity > "$OUT/S4-hang-top.txt"
adb shell pidof "$PKG" > "$OUT/S4-hang-pid.txt" || true
adb shell top -b -n 1 -o PID,%CPU,CMDLINE > "$OUT/S4-hang-top-cpu.txt" 2>&1 || true
# Alert: dialog left alone 35s; does the watchdog close the viewer?
import_file S4-alert alert.html; check_loaded S4-alert "alert dismissed"
sleep 35; capture S4-alert-after
top_activity > "$OUT/S4-alert-top.txt"

# V3b: wallpaper regression attempt: explicit BrowserActivity, Import, pick
# wp.html, then Menu (top-right) -> Set as Wallpaper -> Apply -> system UI.
adb shell am force-stop "$PKG" || true; sleep 1
adb shell am start -n "$PKG/.ui.browser.BrowserActivity" >>"$OUT/V3b-open.stdout.txt" 2>&1 || true
sleep 4; capture V3b-browser
tap_node Import && sleep 3 && capture V3b-picker
tap_node wp.html && sleep 5 && capture V3b-viewer
SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | head -1); W=${SIZE%x*}; H=${SIZE#*x}
echo "wm size $SIZE" >> "$OUT/commands.txt"
tap_node Menu || adb shell input tap $((W-60)) 150
sleep 2; capture V3b-menu
tap_node "Set as Wallpaper" && sleep 2 && capture V3b-sheet
tap_node Apply && sleep 4 && capture V3b-preview
tap_node "Set wallpaper" || tap_node Set || tap_node Apply
sleep 2; tap_node "Home screen and lock screen" || tap_node "Home screen" || true
sleep 3; adb shell input keyevent 3; sleep 3; capture V3b-home
adb shell dumpsys wallpaper > "$OUT/wallpaper.txt" 2>&1 || true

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
# N-5: separate "loaded" from "blocked". POST/net probes must not reach the
# server (self-check entries excluded); if they did, that is a FAIL.
for probe_path in post-target beacon; do
  if grep -v selfcheck results/server-requests.jsonl 2>/dev/null | grep -q "$probe_path"; then
    echo "BLOCK-CHECK $probe_path FAIL-REACHED-SERVER" >> "$OUT/verdicts.txt"
  else
    echo "BLOCK-CHECK $probe_path BLOCKED" >> "$OUT/verdicts.txt"
  fi
done
echo "done: $OUT"
ls -la "$OUT"
# Any FAIL makes the cell fail; never report a flaky picker as a pass.
if grep -q 'FAIL' "$OUT/verdicts.txt"; then
  echo "verdict: FAIL present" >&2
  exit 1
fi
