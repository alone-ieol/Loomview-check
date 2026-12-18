# Security gates

Automatic regression checks for the security hardening (`UrlPolicy`, no `INTERNET` in release, ...).
They run from `.github/workflows/security-gates.yml` on every push / pull request to `main`, weekly, and on demand.
The slow emulator verification (`loomview-verify.yml`) stays manual.

| Gate | What fails the build |
|---|---|
| `forbidden_patterns.sh` | `addJavascriptInterface`; `allowFileAccess*` set to true; mixed-content opt-in; direct `loadUrl`/`loadData` outside `WebViewConfigurator.kt`; `INTERNET`, cleartext, `allowBackup="true"`, `file://` filter or `BROWSABLE` back in the main manifest |
| `release_gate.py` | The **release APK** requests a permission outside the allow-list (above all `INTERNET`); `allowBackup` / `usesCleartextTraffic` not `false`; debuggable/testOnly; an unexpected exported component; the viewer accepts anything but `content://` or becomes `BROWSABLE`; the wallpaper service loses `BIND_WALLPAPER` |
| `lint_gate.py` | Android Lint reports an issue in the **Security** category (or an extra id such as `AddJavascriptInterface`). A missing lint report is also a failure |
| CodeQL (`java-kotlin`) | Findings are uploaded to the *Security* tab (code scanning) |
| dependency graph / review | *Experimental.* Submits the resolved Gradle dependencies and reviews pull requests for known-vulnerable additions (`continue-on-error`) |

## When a gate fails for a legitimate change

The gates are meant to be loud: a new permission, a new exported component or a new data scheme should be a
conscious decision. Update the constants at the top of `release_gate.py` (`ALLOWED_PERMISSIONS`,
`APP_EXPORTED`, `LIBRARY_EXPORTED`) or `lint_gate.py` (`ALLOWED_IDS`) **in the same pull request**, so the change is reviewed.

The first run on a real build may flag an exported component contributed by a library that is not on the
allow-list yet. Review it, then add it to `LIBRARY_EXPORTED` together with the permission that protects it.

## Prerequisites

* Enable **Dependency graph** (and, for private repositories, GitHub Advanced Security) in *Settings → Code security*
  for CodeQL results and the dependency review to work.
* Scheduled workflows are disabled on forks until Actions is enabled for the repository.

## Running locally

```bash
bash .github/gates/forbidden_patterns.sh
python3 -I .github/gates/release_gate.py --permissions perms.txt --manifest merged/AndroidManifest.xml
python3 -I .github/gates/lint_gate.py app/build/reports/lint-results-release.xml
```
