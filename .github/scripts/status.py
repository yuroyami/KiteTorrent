#!/usr/bin/env python3
"""Make docs/status.md from status.txt, and check that what it says is there.

  status.py                       the page fits to the list, and every class, target and file in it exists
  status.py --write               write the page
  status.py --evidence DIR...     each class in it has also passed at this commit, says a manifest that evidence.py wrote

Which tests are "alone" and which are "together" is worked out from what they use, see loopback() in repeat.py. A line
without a test says on the page that it is untested, and a class that is renamed or deleted fails the check.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys

from repeat import loopback

ROOT = Path(__file__).resolve().parents[2]
LIST, PAGE = ROOT / ".github/scripts/status.txt", ROOT / "docs/status.md"
MODULES = ("kitetorrent", "kitetorrent-session")
FOLDER = "io/github/yuroyami/kitetorrent"
HEAD = """# What works, and how that is known

<!-- .github/scripts/status.py writes this page from status.txt. Change that one. -->

Each line names the tests that show it. A check in CI fails if one of them is gone or does not pass.

- **Alone** has tests without the network. Those for files do use real files.
- **Together** has tests in which it works over real sockets on one machine, most of them with whole engines.
- **Hostile input** has tests with wrong and malicious input. *Fuzzed* means that a program also makes up such input, guided by the code that it reaches.

These tests run on Kotlin/JVM, except for `FullDiskTest`, which is for iOS, and `DocumentDiskIoTest`, which is for Android. [Platform support](platforms.md#how-each-target-is-tested) says what has been run on the other targets. No test talks to the public network.
"""
TAIL = """
## Where the results are

Results are not written down here, because they would be old tomorrow. Each run of [ci.yml](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml) keeps its reports for 90 days, with a `manifest.json` that names the commit, the command, the machine and every test class. A release keeps those files for good.

To make the same on your machine:

```bash
python3 .github/scripts/evidence.py jvm -- ./kotlin test -p jvm
```
"""


def tests():
    """The names of all test classes."""
    files = [file for module in MODULES for folder in (ROOT / module).glob("test*") for file in folder.rglob("*.kt")]
    return {name for file in files for name in re.findall(r"^class (\w+Test)\b", file.read_text(), re.M)}


def fuzz_targets():
    folder = ROOT / "kitetorrent-session/test@jvm"
    return {name for file in folder.rglob("*Fuzz.kt") for name in re.findall(r'FuzzTarget\(\s*"([\w-]+)"', file.read_text())}


def names(cell):
    return [one.strip() for one in cell.split(",") if one.strip()]


def read(text):
    """The sections, each with its rows of five cells."""
    sections, problems = [], []
    for line in text.splitlines():
        if line.startswith("## "):
            sections.append((line[3:], []))
        elif line.strip() and not line.startswith("#"):
            cells = [cell.strip() for cell in line.split("|")]
            if len(cells) != 5 or not sections or not cells[0]:
                problems.append(f"this is not a line with five cells below a title: {line}")
            else:
                sections[-1][1].append(cells)
    return sections, problems


def check(rows, known, targets, live):
    """What the rows name that does not exist, and the level of each."""
    problems, levels = [], {}
    for what, code, shown, hostile, _ in rows:
        if not any((ROOT / m / s / FOLDER / code).is_file() for m in MODULES for s in ("src", "src@android")):
            problems.append(f"{what}: there is no {code}")
        for one in names(shown) + names(hostile):
            if one.removeprefix("fuzz:") not in targets if one.startswith("fuzz:") else one not in known:
                problems.append(f"{what}: there is no {one}")
        fuzzed = any(one.startswith("fuzz:") for one in names(hostile))
        levels[what] = (
            [one for one in names(shown) if one not in live], [one for one in names(shown) if one in live],
            [one for one in names(hostile) if not one.startswith("fuzz:")], fuzzed)
    return problems, levels


def page(sections, levels):
    out = [HEAD]
    for title, rows in sections:
        out.append(f"\n## {title}\n\n| | Alone | Together | Hostile input | What is missing |\n|---|---|---|---|---|\n")
        for what, _, _, _, missing in rows:
            alone, together, hostile, fuzzed = levels[what]
            if not alone and not together and not hostile and not fuzzed:
                missing = f"**Untested.** {missing}".strip()
            cells = [", ".join(f"`{one}`" for one in its) or "no" for its in (alone, together, hostile)]
            if fuzzed:
                cells[2] = "fuzzed" if not hostile else "fuzzed, " + cells[2]
            out.append(f"| {what} | {' | '.join(cells)} | {missing} |\n")
    return "".join(out) + TAIL


def unproven(rows, manifests):
    """The classes of the rows that no manifest says passed."""
    passed = set()
    for one in manifests:
        if one["exit_code"] == 0:
            passed |= {name.split(".")[-1] for name, its in one["classes"].items() if its["tests"] > its["skipped"] and not its["failed"]}
    wanted = {name for _, _, shown, hostile, _ in rows for name in names(shown) + names(hostile) if not name.startswith("fuzz:")}
    if any(name.startswith("fuzz:") for row in rows for name in names(row[3])):
        wanted.add("FuzzCorpusTest")
    return sorted(wanted - passed)


def counts_in_prose():
    """Numbers of tests in the documentation. They are wrong as soon as somebody adds a test."""
    problems = []
    for file in (ROOT / "README.md", *(ROOT / "docs").glob("*.md")):
        for number, line in enumerate(file.read_text().splitlines(), 1):
            if re.search(r"\b\d[\d,.]*\+?(?: of \d+)? (?:\w+ )?tests\b", line):
                problems.append(f"{file.relative_to(ROOT)}:{number}: a number of tests, which goes out of date")
    return problems


def self_test():
    text = "# x\n## A\nOne | bencode/Bdecode.kt | T, L | fuzz:f, H | gone\nTwo | bencode/Bdecode.kt | | |\n"
    sections, problems = read(text)
    assert not problems
    rows = sections[0][1]
    problems, levels = check(rows, {"T", "L", "H"}, {"f"}, {"L"})
    assert not problems and levels["One"] == (["T"], ["L"], ["H"], True)
    made = page(sections, levels)
    assert "| One | `T` | `L` | fuzzed, `H` | gone |" in made and "| Two | no | no | no | **Untested.** |" in made
    assert len(check(rows, {"T"}, set(), set())[0]) == 3 and read("## A\nOne | two\n")[1]
    good = {"exit_code": 0, "classes": {f"a.{n}": {"tests": 1, "failed": 0, "skipped": 0} for n in ("T", "L", "H", "FuzzCorpusTest")}}
    assert not unproven(rows, [good]) and unproven(rows, [good | {"exit_code": 1}]) == ["FuzzCorpusTest", "H", "L", "T"]
    good["classes"]["a.T"]["skipped"] = 1
    good["classes"]["a.H"]["failed"] = 1
    assert unproven(rows, [good]) == ["H", "T"]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", nargs="?", choices=["self-test"])
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--evidence", nargs="+", type=Path, metavar="DIR")
    args = parser.parse_args()
    if args.what:
        return self_test()
    sections, problems = read(LIST.read_text())
    rows = [row for _, its in sections for row in its]
    live = {name.split(".")[-1] for module in MODULES for name in loopback(module)}
    wrong, levels = check(rows, tests(), fuzz_targets(), live)
    problems += wrong + counts_in_prose()
    if args.write and not wrong:
        PAGE.write_text(page(sections, levels))
    elif not PAGE.exists() or PAGE.read_text() != page(sections, levels):
        problems.append("docs/status.md is not what status.txt says, run status.py --write")
    if args.evidence:
        manifests = [json.loads((one / "manifest.json").read_text()) for one in args.evidence]
        head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True, capture_output=True, check=True).stdout.strip()
        problems += [f"{one['name']} is about {one['commit']} and not about {head}" for one in manifests if one["commit"] != head]
        problems += [f"nothing says that {name} has passed" for name in unproven(rows, manifests)]
    sys.exit("\n".join(problems) or 0)


if __name__ == "__main__":
    main()
