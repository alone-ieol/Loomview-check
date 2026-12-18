#!/usr/bin/env bash
# Fails when source code reintroduces patterns that the security hardening removed.
# Cheap, dependency-free guard that runs before the (slow) build. Comment lines are ignored.
set -u
cd "$(dirname "$0")/../.."

SRC=app/src/main
MANIFEST=app/src/main/AndroidManifest.xml
fail=0

report() { # $1 description, $2 hits (empty = ok)
  if [ -n "$2" ]; then
    echo "::error::$1"
    echo "$2" | sed 's/^/    /'
    fail=1
  else
    echo "ok   $1"
  fi
}

# grep Kotlin/Java sources for $2, skipping comment-only lines (//, /*, *)
code_hits() {
  grep -rnE --include='*.kt' --include='*.java' -e "$1" "$SRC" 2>/dev/null \
    | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|/\*|\*)' || true
}

report "no JavaScript bridge (addJavascriptInterface)" \
  "$(code_hits 'addJavascriptInterface')"

report "no file:// access opt-in in WebView settings" \
  "$(code_hits '(allowFileAccess|allowFileAccessFromFileURLs|allowUniversalAccessFromFileURLs)[[:space:]]*=[[:space:]]*true|setAllow(FileAccess|FileAccessFromFileURLs|UniversalAccessFromFileURLs)\([[:space:]]*true')"

report "no mixed-content opt-in" \
  "$(code_hits 'MIXED_CONTENT_(ALWAYS_ALLOW|COMPATIBILITY_MODE)')"

report "no unconditional WebView remote debugging" \
  "$(code_hits 'setWebContentsDebuggingEnabled\([[:space:]]*true')"

# Documents must be loaded through loadLoomviewDocument() so that UrlPolicy is always applied.
report "documents are loaded only via loadLoomviewDocument (no direct loadUrl/loadData)" \
  "$(code_hits '\.(loadUrl|loadData|loadDataWithBaseURL|postUrl)\(' | grep -v 'util/WebViewConfigurator.kt' || true)"

manifest_hits() { grep -nE -e "$1" "$MANIFEST" || true; }

report "main manifest does not request INTERNET (debug manifest only)" \
  "$(manifest_hits '<uses-permission[^>]*INTERNET')"
report "main manifest: no cleartext traffic" "$(manifest_hits 'usesCleartextTraffic="true"')"
report "main manifest: backup stays disabled" "$(manifest_hits 'allowBackup="true"')"
report "main manifest: no file:// intent filter" "$(manifest_hits 'android:scheme="file"')"
report "main manifest: no BROWSABLE category" "$(manifest_hits 'android.intent.category.BROWSABLE')"

if [ "$fail" -ne 0 ]; then
  echo "Forbidden patterns found - see the errors above."
  exit 1
fi
echo "No forbidden patterns."
