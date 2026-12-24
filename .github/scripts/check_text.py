#!/usr/bin/env python3
"""Fail when a tracked text file holds a control byte other than tab, newline or carriage return.

One NUL byte makes search tools, diffs and scanners treat the whole file as binary and skip it.
Write such a character as an escape sequence instead.
"""
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
BINARY = {".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp", ".woff", ".woff2", ".ttf", ".pdf", ".jar", ".torrent"}
ALLOWED = {0x09, 0x0A, 0x0D}


def main():
    names = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, check=True, stdout=subprocess.PIPE).stdout
    found = 0
    for name in filter(None, names.decode().split("\0")):
        path = ROOT / name
        if path.suffix.lower() in BINARY or not path.is_file():
            continue
        for number, line in enumerate(path.read_bytes().split(b"\n"), 1):
            bad = sorted({b for b in line if (b < 0x20 or b == 0x7F) and b not in ALLOWED})
            if bad:
                found += 1
                print(f"{name}:{number}: control byte " + ", ".join(f"0x{b:02x}" for b in bad))
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
