#!/usr/bin/env python3
"""Fail when two public types of the library would have the same name, or one that Swift does not allow.

Kotlin tells them apart by package, but the Apple compiler puts all of them into one framework and
appends an underscore to one of each pair. Two wildcard imports do not work in Kotlin either. A nested
type has the names of its outer types in front there, so it only clashes with something that has all of
them. What is nested in what is told by the indentation. In Swift, X.Type and X.Protocol mean something else already,
so a nested type with such a name gets an underscore too.
"""
from collections import defaultdict
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
SOURCES = [f"{module}/{source}" for module in ("kitetorrent", "kitetorrent-session") for source in ("src", "src@ios")]
TYPE = re.compile(r"( *)((?:@\S+ |[a-z]+ )*)(?:class|interface|object|typealias) (\w+)")
NOT_IN_SWIFT = {"Type", "Protocol"}
HIDDEN = {"private", "internal", "actual"}


def types(text):
    """The full names of the public types in [text], such as OuterInner, and the last part of each."""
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
            yield "".join(o[1] for o in outer) + match[3], match[3]
        outer.append((indent, match[3], public))


def main():
    where = defaultdict(list)
    reserved = []
    for source in SOURCES:
        for path in sorted((ROOT / source).rglob("*.kt")):
            for name, last in types(path.read_text()):
                where[name].append(str(path.relative_to(ROOT)))
                if last in NOT_IN_SWIFT and name != last:
                    reserved.append(f"{name}: {path.relative_to(ROOT)}, and Swift does not allow {last} there")
    if len(where) < 100:
        print(f"only {len(where)} types were found, so this check does not work any more")
        return 1
    twice = {name: paths for name, paths in where.items() if len(paths) > 1}
    for name, paths in sorted(twice.items()):
        print(f"{name}: " + ", ".join(paths))
    for one in reserved:
        print(one)
    return 1 if twice or reserved else 0


if __name__ == "__main__":
    sys.exit(main())
