#!/usr/bin/env python3
"""Check that every source file says who has written it, and that the artifacts have the license in them.

    licenses.py                    the headers, the copies of LICENSE and NOTICE, and PROVENANCE.md
    licenses.py --write            write the copies, and the list in PROVENANCE.md
    licenses.py --upstream FILE    also that the files of libtorrent that the headers name are in its archive,
                                   and that it is the one that PROVENANCE.md names

A source file begins with `// Copyright` lines and `// SPDX-License-Identifier:`. If it follows files of
libtorrent, the line before those is `// Derived from libtorrent 2.0.12:` with their paths.
"""
import argparse
import hashlib
from pathlib import Path
import re
import sys
import tarfile

ROOT = Path(__file__).resolve().parents[2]
MODULES = ("kitetorrent", "kitetorrent-session")
PROVENANCE = ROOT / "PROVENANCE.md"
BEGIN = "<!-- licenses.py --write writes what follows -->\n"
LICENSES = {"BSD-3-Clause", "BSD-3-Clause AND Zlib"}
HEADER = re.compile(r"((?:// .*\n)+)\n(?:@file|package|/\*)")
DERIVED = re.compile(r"// Derived from libtorrent 2\.0\.12:((?: .*\n)(?://   .*\n)*)")


def header(path):
    """The files that [path] is derived from, and what is wrong with its header."""
    text = path.read_text()
    found = HEADER.match(text)
    if not found:
        return [], "has no header"
    lines = found[1]
    license_ = re.search(r"(?m)^// SPDX-License-Identifier: (.*)$", lines)
    if not license_ or license_[1] not in LICENSES:
        return [], "names no license that we know"
    if not re.search(r"(?m)^// Copyright \(c\) [\d, -]+, .+$", lines):
        return [], "names no author"
    derived = DERIVED.match(lines)
    return (re.findall(r"[\w./-]+\.[ch]pp", derived[1]) if derived else []), None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--upstream", metavar="FILE")
    args = parser.parse_args()
    problems, rows, upstream = [], [], {}
    for module in MODULES:
        for path in sorted(ROOT.glob(f"{module}/src*/**/*.kt")):
            sources, problem = header(path)
            name = path.relative_to(ROOT)
            if problem:
                problems.append(f"{name} {problem}")
            for one in sources:
                upstream.setdefault(one, name)
            if sources:
                rows.append(f"| `{str(name).replace('io/github/yuroyami/kitetorrent/', '…/')}` | " + ", ".join(f"`{one}`" for one in sources) + " |")
        for file in ("LICENSE", "NOTICE"):
            copy = ROOT / module / "resources/META-INF/licenses/io.github.yuroyami" / module / file
            if args.write:
                copy.parent.mkdir(parents=True, exist_ok=True)
                copy.write_text((ROOT / file).read_text())
            elif not copy.exists() or copy.read_text() != (ROOT / file).read_text():
                problems.append(f"{copy.relative_to(ROOT)} is not {file}, run licenses.py --write")
    text = PROVENANCE.read_text()
    now = text.split(BEGIN)[0] + BEGIN + "\n| Here | In libtorrent |\n|---|---|\n" + "\n".join(rows) + "\n"
    if args.write:
        PROVENANCE.write_text(now)
    elif now != text:
        problems.append("the list in PROVENANCE.md is not what the headers say, run licenses.py --write")
    if args.upstream:
        digest = hashlib.sha256(Path(args.upstream).read_bytes()).hexdigest()
        if digest not in text:
            problems.append(f"{args.upstream} is another archive, its SHA-256 is {digest}")
        with tarfile.open(args.upstream) as archive:
            there = {one.split("/", 1)[-1] for one in archive.getnames()}
        problems += [f"{name} names {one}, which libtorrent does not have" for one, name in sorted(upstream.items()) if one not in there]
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    main()
