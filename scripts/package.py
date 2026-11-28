#!/usr/bin/env python3
"""Builds dist/mc-bridge-<version>.zip from an already built mod jar.

Run after `gradlew build`. The version comes from mod_version in gradle.properties.
"""
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def find(path: str, pattern: str) -> str:
    match = re.search(pattern, (ROOT / path).read_text(encoding="utf-8"), re.MULTILINE)
    if not match:
        sys.exit(f"version not found in {path}")
    return match.group(1)


def main() -> None:
    version = find("gradle.properties", r"^mod_version=(\S+)")
    others = {
        "McBridge.java": find("src/main/java/dev/mcbridge/McBridge.java", r'VERSION = "([^"]+)"'),
        "mcbridge_mcp.py": find("bridge/mcbridge_mcp.py", r'"version": "([^"]+)"'),
    }
    wrong = {name: v for name, v in others.items() if v != version}
    if wrong:
        sys.exit(f"gradle.properties says {version}, but these differ: {wrong}")

    jar = ROOT / "build" / "libs" / f"mcbridge-{version}.jar"
    if not jar.is_file():
        sys.exit(f"{jar} not found: build the mod first")

    top = f"mc-bridge-{version}"
    out = ROOT / "dist" / f"{top}.zip"
    out.parent.mkdir(exist_ok=True)
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.write(jar, f"{top}/mod/{jar.name}")
        for name in ("mcbridge_mcp.py", "filetools.py"):
            z.write(ROOT / "bridge" / name, f"{top}/bridge/{name}")
        for source in sorted((ROOT / "installer").iterdir()):
            text = source.read_text(encoding="utf-8").replace("{{VERSION}}", version)
            # Windows line endings, whatever the build machine uses.
            z.writestr(f"{top}/{source.name}", text.replace("\r\n", "\n").replace("\n", "\r\n"),
                       compress_type=zipfile.ZIP_DEFLATED)
    print(out.relative_to(ROOT).as_posix())


if __name__ == "__main__":
    main()
