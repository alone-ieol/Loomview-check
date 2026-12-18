# Security Policy

## Reporting a vulnerability

Please report security issues **privately** through GitHub: open the repository's **Security** tab and choose **Report a vulnerability** (private vulnerability reporting). Please do not open a public issue for an unpatched vulnerability.

Helpful details: affected version / commit, Android version and WebView version, and a minimal HTML file or `adb` command that reproduces the problem.

## Scope

Loomview renders HTML/JavaScript supplied by the user. In scope:

- A wallpaper/HTML file reaching the network, other apps' data, or the app's private files.
- Other apps making Loomview load content it should not (the viewer activity is exported).
- Loading a source other than a local `content://` document, or navigating away from it.
- Crashing the app or the wallpaper service from page content (denial of service).

Out of scope: vulnerabilities in the system WebView / Chromium itself (report those to the Chromium project), and resource use by a page that stays inside the sandbox (CPU/GPU/battery), which is a known limitation (see the README, *Security model*).
