#!/usr/bin/env python3
"""N-7 mutation self-check: each destructive change below must make
required_patterns.sh fail. If a future edit weakens the gate so a mutation
passes, this script fails CI. Run from the repository root."""
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
V = "app/src/main/java/com/loomview/app/ui/viewer/ViewerActivity.kt"
C = "app/src/main/java/com/loomview/app/util/WebViewConfigurator.kt"
S = "app/src/main/java/com/loomview/app/ui/viewer/SetWallpaperViewModel.kt"
E = "app/src/main/java/com/loomview/app/wallpaper/LoomviewLiveWallpaper.kt"

MUTATIONS = [
    ("viewer return deleted", V, lambda t: re.sub(
        r"(if \(loadedUriString == null\) finish\(\)\n)\s*return\n", r"\1", t, count=1)),
    ("shouldOverride always allows", C, lambda t: t.replace("return !allowed", "return false")),
    ("POST main-frame judgement disabled", C, lambda t: t.replace(
        "if (UrlPolicy.isAllowedMainFrameRequest(url, documentUrl)) return null",
        "if (true) return null // UrlPolicy.isAllowedMainFrameRequest")),
    ("loadLoomviewDocument validation deleted", C, lambda t: t.replace(
        "if (!UrlPolicy.isAllowedSource(uri)) return", "// removed")),
    ("wallpaper setting validation deleted", S, lambda t: t.replace(
        "UrlPolicy.isAllowedSource", "true /*removed*/")),
    ("wallpaper engine validation deleted", E, lambda t: t.replace(
        "UrlPolicy.isAllowedSource", "true /*removed*/")),
    ("asset origin local intercept deleted", C, lambda t: t.replace(
        "if (AssetOrigin.isAssetUrl(url)) return AssetFolderServer.serve",
        "if (false) return AssetFolderServer.serve")),
]


def gate_rc(tree: pathlib.Path) -> int:
    r = subprocess.run(["bash", ".github/gates/required_patterns.sh"],
                       cwd=tree, capture_output=True, text=True)
    return r.returncode


def fresh(tmp: pathlib.Path) -> pathlib.Path:
    tree = tmp / "tree"
    if tree.exists():
        shutil.rmtree(tree)
    shutil.copytree(ROOT, tree, ignore=shutil.ignore_patterns(".git", "build", ".gradle"))
    return tree


def main() -> int:
    failures = []
    with tempfile.TemporaryDirectory() as td:
        tmp = pathlib.Path(td)
        tree = fresh(tmp)
        if gate_rc(tree) != 0:
            print("::error::baseline tree fails required_patterns.sh")
            return 1
        print("ok   baseline passes")
        for name, rel, fn in MUTATIONS:
            tree = fresh(tmp)
            p = tree / rel
            original = p.read_text()
            mutated = fn(original)
            if mutated == original:
                print(f"::error::mutation did not apply: {name}")
                failures.append(name)
                continue
            p.write_text(mutated)
            if gate_rc(tree) == 0:
                print(f"::error::mutation NOT caught by gate: {name}")
                failures.append(name)
            else:
                print(f"ok   mutation caught: {name}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
