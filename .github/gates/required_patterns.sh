#!/usr/bin/env bash
# B-2: fails when a required validation call site is deleted. The forbidden-pattern
# gate only catches additions; these checks catch removals of the five guards that
# the fix plan found could be deleted without CI noticing.
set -u
cd "$(dirname "$0")/../.."
fail=0

require() { # $1 description, $2 file, $3 pattern
  if grep -qE "$3" "$2" 2>/dev/null; then
    echo "ok   $1"
  else
    echo "::error::missing required validation: $1 ($2)"
    fail=1
  fi
}

VIEWER=app/src/main/java/com/loomview/app/ui/viewer/ViewerActivity.kt
CONFIG=app/src/main/java/com/loomview/app/util/WebViewConfigurator.kt
SETWP=app/src/main/java/com/loomview/app/ui/viewer/SetWallpaperViewModel.kt
ENGINE=app/src/main/java/com/loomview/app/wallpaper/LoomviewLiveWallpaper.kt

# 1. Viewer entry validation with its exact abort guard (N-7: presence of a
# return/finish nearby is not enough; deleting the return must fail here).
require "viewer entry validates source" "$VIEWER" 'if \(uri != null && !UrlPolicy\.isAllowedSource\(uri\)\)'
if grep -A1 'if (loadedUriString == null) finish()' "$VIEWER" | grep -qE '^\s*return\s*$'; then
  echo "ok   viewer entry aborts after failed validation"
else
  echo "::error::missing required validation: viewer entry aborts after failed validation ($VIEWER)"
  fail=1
fi

# 2. loadLoomviewDocument itself validates (defense in depth behind callers).
require "loadLoomviewDocument validates source" "$CONFIG" 'fun WebView\.loadLoomviewDocument'
require "loadLoomviewDocument guard" "$CONFIG" 'if \(!UrlPolicy\.isAllowedSource\(uri\)\) return'

# 3. Wallpaper setting validates before storing the URI.
require "wallpaper setting validates source" "$SETWP" 'UrlPolicy\.isAllowedSource'

# 4. Wallpaper engine validates the stored URI before loading it.
require "wallpaper engine validates source" "$ENGINE" 'UrlPolicy\.isAllowedSource'

# 5. Navigation filter: shouldOverrideUrlLoading + main-frame intercept (POST).
require "navigation filter present" "$CONFIG" 'override fun shouldOverrideUrlLoading'
require "navigation judged by UrlPolicy" "$CONFIG" 'UrlPolicy\.isAllowedNavigation'
require "navigation result returned" "$CONFIG" 'return !allowed'
require "main-frame requests judged by UrlPolicy" "$CONFIG" 'if \(UrlPolicy\.isAllowedMainFrameRequest\(url, documentUrl\)\) return null'

# 6. Asset origin is always answered locally (tree file or 404), never
# passed through to the network stack.
require "asset origin intercepted locally" "$CONFIG" 'if \(AssetOrigin\.isAssetUrl\(url\)\) return AssetFolderServer\.serve'

if [ "$fail" -ne 0 ]; then
  echo "Required validation patterns missing - see the errors above."
  exit 1
fi
echo "All required validation patterns present."
