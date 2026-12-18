#!/usr/bin/env python3
"""Fails when Android Lint reports an issue in the Security category (or one of the extra ids below).

Usage: lint_gate.py <lint-results-release.xml>

Only security findings gate the build; other lint findings are counted and printed for information.
`@SuppressLint` / `tools:ignore` are honoured by lint itself (suppressed issues are not in the report),
so a deliberate, documented exception stays possible: e.g. WebViewConfigurator suppresses
SetJavaScriptEnabled because running JavaScript is the product.

A missing report is a failure, so a crashed lint run can never turn the gate green.
"""
from __future__ import annotations

import collections
import os
import sys
import xml.etree.ElementTree as ET

# Findings that gate the build regardless of their category.
EXTRA_IDS = {
    "AddJavascriptInterface",
    "JavascriptInterface",
    "ExportedContentProvider",
    "ExportedReceiver",
    "ExportedService",
    "HardcodedDebugMode",
    "AllowBackup",
    "UsesCleartextTraffic",
    "InsecureBaseConfiguration",
    "TrustAllX509TrustManager",
    "BadHostnameVerifier",
    "SetWorldReadable",
    "SetWorldWritable",
    "WorldReadableFiles",
    "WorldWriteableFiles",
    "GrantAllUris",
    "UnsafeIntentLaunch",
    "UnsafeImplicitIntentLaunch",
}

# Findings that were reviewed and accepted. Keep this empty unless a finding cannot be suppressed in code.
ALLOWED_IDS: set[str] = set()

GATING_SEVERITIES = {"Fatal", "Error", "Warning"}


def main(path: str) -> int:
    if not os.path.isfile(path):
        print(f"::error::lint report not found: {path}")
        return 1

    root = ET.parse(path).getroot()
    gating = []
    others: collections.Counter[str] = collections.Counter()

    for issue in root.iter("issue"):
        issue_id = issue.get("id", "")
        severity = issue.get("severity", "")
        is_security = issue.get("category", "") == "Security" or issue_id in EXTRA_IDS
        if is_security and severity in GATING_SEVERITIES and issue_id not in ALLOWED_IDS:
            location = issue.find("location")
            where = ""
            if location is not None:
                where = f"{location.get('file', '?')}:{location.get('line', '?')}"
            gating.append((issue_id, severity, where, issue.get("message", "")))
        else:
            others[severity or "?"] += 1

    print("Other lint findings (not gating): " + (", ".join(f"{k}={v}" for k, v in sorted(others.items())) or "none"))
    for issue_id, severity, where, message in gating:
        print(f"FAIL [{severity}] {issue_id} {where}: {message}")
        print(f"::error file={where.rsplit(':', 1)[0]}::{issue_id}: {message}")

    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("### Lint security gate\n\n")
            if gating:
                handle.write("| severity | id | where |\n|---|---|---|\n")
                for issue_id, severity, where, _ in gating:
                    handle.write(f"| {severity} | {issue_id} | `{where}` |\n")
            else:
                handle.write("✅ no security findings\n")
            handle.write("\n")

    if gating:
        print(f"\n{len(gating)} security lint finding(s).")
        return 1
    print("No security lint findings.")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print(__doc__)
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
