#!/usr/bin/env python3
"""Security gate for the Loomview *release* build.

Fails (exit code 1) when the release APK / merged manifest drifts away from the hardened baseline:

  * requests a permission that is not on the allow-list (above all android.permission.INTERNET)
  * allowBackup / usesCleartextTraffic are not "false", or the build is debuggable / testOnly
  * a component is exported that is not on the allow-list (the viewer is exported on purpose)
  * ViewerActivity accepts BROWSABLE or file:// again, or any data scheme other than content://
  * the wallpaper service is not protected by BIND_WALLPAPER

Usage:
  release_gate.py --permissions <aapt "dump permissions" output> --manifest <merged AndroidManifest.xml>
                  [--package com.loomview.app]

Standard library only. When the gate fails for a *legitimate* change, update the constants below in the
same pull request so that the change is reviewed.
"""
from __future__ import annotations

import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"

# Permissions the release build may request. Permissions in the app's own namespace are always allowed.
ALLOWED_PERMISSIONS = {
    "android.permission.SET_WALLPAPER",
    "android.permission.SET_WALLPAPER_HINTS",
}

# Components of the app that are exported on purpose, relative to the package name.
APP_EXPORTED = {
    "ui.browser.BrowserActivity",  # launcher
    "ui.viewer.ViewerActivity",  # "Open with" / share target -> re-validates its input (UrlPolicy)
    "wallpaper.LoomviewLiveWallpaper",  # live wallpaper service (BIND_WALLPAPER)
}
VIEWER = "ui.viewer.ViewerActivity"
WALLPAPER = "wallpaper.LoomviewLiveWallpaper"

# Exported components that come from libraries: qualified name -> permission that must protect it.
LIBRARY_EXPORTED = {
    "androidx.profileinstaller.ProfileInstallReceiver": "android.permission.DUMP",
}

COMPONENT_TAGS = ("activity", "activity-alias", "service", "receiver", "provider")


def attr(element: ET.Element, name: str) -> str | None:
    return element.get(ANDROID + name)


def qualified(name: str | None, package: str) -> str:
    if not name:
        return ""
    if name.startswith("."):
        return package + name
    if "." not in name:
        return f"{package}.{name}"
    return name


def parse_permissions(path: str) -> list[str]:
    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    return re.findall(r"uses-permission[\w-]*:\s*name='([^']+)'", text)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawTextHelpFormatter)
    parser.add_argument("--permissions", required=True)
    parser.add_argument("--manifest", required=True)
    parser.add_argument("--package", default="com.loomview.app")
    args = parser.parse_args()
    package = args.package

    results: list[tuple[bool, str]] = []

    def check(ok: bool, description: str, detail: str = "") -> None:
        results.append((ok, description + (f" -- {detail}" if detail and not ok else "")))

    # --- 1. permissions of the built APK (ground truth, includes library contributions) -----------------
    permissions = parse_permissions(args.permissions)
    check(bool(permissions), "APK permission dump was parsed", "no uses-permission lines found (format changed?)")
    check(
        "android.permission.INTERNET" not in permissions,
        "release APK does not request INTERNET",
        "android.permission.INTERNET is present",
    )
    unexpected = sorted(p for p in set(permissions) if p not in ALLOWED_PERMISSIONS and not p.startswith(package + "."))
    check(not unexpected, "release APK requests only allow-listed permissions", ", ".join(unexpected))

    # --- 2. merged manifest -------------------------------------------------------------------------------
    root = ET.parse(args.manifest).getroot()
    application = root.find("application")
    if application is None:
        check(False, "merged manifest has an <application> element")
        return report(results)

    merged_permissions = sorted({attr(p, "name") or "" for p in root.findall("uses-permission")})
    check(
        "android.permission.INTERNET" not in merged_permissions,
        "merged manifest does not declare INTERNET",
        "android.permission.INTERNET is declared",
    )
    check(attr(application, "allowBackup") == "false", "allowBackup is false", f"is {attr(application, 'allowBackup')!r}")
    check(
        attr(application, "usesCleartextTraffic") == "false",
        "usesCleartextTraffic is false",
        f"is {attr(application, 'usesCleartextTraffic')!r}",
    )
    check(attr(application, "debuggable") != "true", "release build is not debuggable")
    check(attr(application, "testOnly") != "true", "release build is not testOnly")

    # --- 3. exported components ---------------------------------------------------------------------------
    components: dict[str, ET.Element] = {}
    for tag in COMPONENT_TAGS:
        for element in application.findall(tag):
            components[qualified(attr(element, "name"), package)] = element

    exported = {name for name, el in components.items() if attr(el, "exported") == "true"}
    expected_app = {f"{package}.{name}" for name in APP_EXPORTED}
    missing = sorted(expected_app - set(components))
    check(not missing, "expected app components exist (renamed? update the gate)", ", ".join(missing))

    unexpected_exports = sorted(exported - expected_app - set(LIBRARY_EXPORTED))
    check(not unexpected_exports, "no unexpected exported components", ", ".join(unexpected_exports))

    for name, required_permission in LIBRARY_EXPORTED.items():
        element = components.get(name)
        if element is not None and attr(element, "exported") == "true":
            check(
                attr(element, "permission") == required_permission,
                f"library component {name} is protected by {required_permission}",
                f"permission is {attr(element, 'permission')!r}",
            )

    # --- 4. ViewerActivity intent filters (exported!) ----------------------------------------------------
    viewer = components.get(f"{package}.{VIEWER}")
    if viewer is not None:
        categories: set[str] = set()
        schemes: set[str] = set()
        for intent_filter in viewer.findall("intent-filter"):
            categories |= {attr(c, "name") or "" for c in intent_filter.findall("category")}
            schemes |= {attr(d, "scheme") for d in intent_filter.findall("data") if attr(d, "scheme")}
        check(
            "android.intent.category.BROWSABLE" not in categories,
            "ViewerActivity is not BROWSABLE (web content cannot launch it)",
        )
        check(
            schemes <= {"content"},
            "ViewerActivity filters accept only content:// (no file://, http://, ...)",
            "schemes: " + ", ".join(sorted(schemes)),
        )

    # --- 5. wallpaper service -----------------------------------------------------------------------------
    wallpaper = components.get(f"{package}.{WALLPAPER}")
    if wallpaper is not None:
        check(
            attr(wallpaper, "permission") == "android.permission.BIND_WALLPAPER",
            "wallpaper service requires BIND_WALLPAPER (only the system can bind it)",
            f"permission is {attr(wallpaper, 'permission')!r}",
        )

    return report(results)


def report(results: list[tuple[bool, str]]) -> int:
    failed = [description for ok, description in results if not ok]
    for ok, description in results:
        print(("ok   " if ok else "FAIL ") + description)
        if not ok:
            print(f"::error::{description}")

    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("### Release gate\n\n| | check |\n|---|---|\n")
            for ok, description in results:
                handle.write(f"| {'✅' if ok else '❌'} | {description} |\n")
            handle.write("\n")

    if failed:
        print(f"\n{len(failed)} check(s) failed.")
        return 1
    print("\nAll release gates passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
