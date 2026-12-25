#!/usr/bin/env python3
"""Fail when two public types of the library would have the same name.

Kotlin tells them apart by package, but the Apple compiler puts all of them into one framework and
appends an underscore to one of each pair. Two wildcard imports do not work in Kotlin either. A nested
type has the names of its outer types in front there, so it only clashes with something that has all of
them. What is nested in what is told by the indentation.
"""
from collections import defaultdict
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
SOURCES = [f"{module}/{source}" for module in ("kitetorrent", "kitetorrent-session") for source in ("src", "src@ios")]
TYPE = re.compile(r"( *)((?:@\S+ |[a-z]+ )*)(?:class|interface|object|typealias) (\w+)")
HIDDEN = {"private", "internal", "actual"}


def types(text):
    """The full names of the public types in [text], such as OuterInner."""
    outer = []  # indentation, name, and whether it is public
    for line in text.splitlines():
        match = TYPE.match(line)
        if not match:
            continue
        indent = len(match[1])
        while outer and outer[-1][0] >= indent:
            outer.pop()
        public = not HIDDEN & set(match[2].split()) and all(o[2] for o in outer)
        if public:
            yield "".join(o[1] for o in outer) + match[3]
        outer.append((indent, match[3], public))


def main():
    where = defaultdict(list)
    for source in SOURCES:
        for path in sorted((ROOT / source).rglob("*.kt")):
            for name in types(path.read_text()):
                where[name].append(str(path.relative_to(ROOT)))
    if len(where) < 100:
        print(f"only {len(where)} types were found, so this check does not work any more")
        return 1
    twice = {name: paths for name, paths in where.items() if len(paths) > 1}
    for name, paths in sorted(twice.items()):
        print(f"{name}: " + ", ".join(paths))
    return 1 if twice else 0


if __name__ == "__main__":
    sys.exit(main())
