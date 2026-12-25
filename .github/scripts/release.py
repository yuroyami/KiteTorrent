#!/usr/bin/env python3
"""Check that everything agrees on what version this is, and that the version suits what changed.

    release.py                     what repeats the version, and the changelog
    release.py --set VERSION       change it everywhere, and give the changelog its heading
    release.py --tag v0.1.0        the same, for the commit that has that tag
    release.py --published FOLDER  also what `./kotlin publish mavenLocal` wrote, usually ~/.m2/repository

The version stands in library.module-template.yaml. When an earlier release has a tag, its recorded API
is compared with this one: if something went, the changelog needs a section "Breaking" and the version
has to allow for it. docs/compatibility.md says when it does.
"""
import argparse
import datetime
from pathlib import Path
import re
import subprocess
import sys

import api

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "library.module-template.yaml"
VERSION_KT = ROOT / "kitetorrent/src/io/github/yuroyami/kitetorrent/Version.kt"
CHANGELOG = ROOT / "CHANGELOG.md"
UNRELEASED = "## Unreleased"
NUMBER = r"\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?"
COORDINATE = re.compile(rf"(io\.github\.yuroyami:kitetorrent(?:-session)?:)({NUMBER})")


def pages():
    return [ROOT / "README.md", *sorted((ROOT / "docs").glob("*.md"))]


def version():
    return re.search(rf"(?m)^    version: ({NUMBER})$", SOURCE.read_text())[1]


def numbers(text):
    return tuple(int(one) for one in text.split("-")[0].split("."))


def sections():
    """The headings of the changelog with what is below them, the newest one first."""
    parts = re.split(r"(?m)^(## .*)$", CHANGELOG.read_text())
    return list(zip(parts[1::2], parts[2::2]))


def set_version(new):
    if not re.fullmatch(NUMBER, new):
        sys.exit(f"{new} is not a version")
    SOURCE.write_text(re.sub(rf"(?m)^    version: {NUMBER}$", f"    version: {new}", SOURCE.read_text()))
    text = VERSION_KT.read_text()
    text = re.sub(r'(VERSION: String = )"[^"]*"(?!\.)(?=\n})', rf'\1"{new}"', text)
    for name, value in zip(("MAJOR", "MINOR", "TINY"), numbers(new)):
        text = re.sub(rf"({name}: Int = )\d+", rf"\g<1>{value}", text)
    VERSION_KT.write_text(text)
    for page in pages():
        page.write_text(COORDINATE.sub(rf"\g<1>{new}", page.read_text()))
    log = CHANGELOG.read_text()
    if new.endswith("-SNAPSHOT"):
        if UNRELEASED not in log:
            CHANGELOG.write_text(re.sub(r"(?m)^## ", f"{UNRELEASED}\n\nNothing yet.\n\n## ", log, count=1))
    else:
        CHANGELOG.write_text(log.replace(UNRELEASED, f"## {new} - {datetime.date.today().isoformat()}"))


def git(*args):
    done = subprocess.run(["git", *args], cwd=ROOT, text=True, capture_output=True)
    return done.stdout.strip() if done.returncode == 0 else None


def allows_breaking(before, now):
    """From 1.0 on only a new major version may break something, and before that a new minor one."""
    old, new = numbers(before), numbers(now)
    return new[0] > old[0] if old[0] > 0 else new[:2] > old[:2]


def check(tag, published):
    now, problems = version(), []
    text = VERSION_KT.read_text()
    if f'const val VERSION: String = "{now}"' not in text:
        problems.append(f"Version.VERSION is not {now}")
    parts = tuple(int(re.search(rf"{name}: Int = (\d+)", text)[1]) for name in ("MAJOR", "MINOR", "TINY"))
    if parts != numbers(now):
        problems.append(f"Version.MAJOR, MINOR and TINY are {parts}")
    seen = 0
    for page in pages():
        for _, other in COORDINATE.findall(page.read_text()):
            seen += 1
            if other != now:
                problems.append(f"{page.relative_to(ROOT)} says {other}")
    if not seen:
        problems.append("no page names the coordinates, so this check does not work any more")
    for module in api.MODULES:
        own = (ROOT / module / "module.yaml").read_text()
        if "library.module-template.yaml" not in own or re.search(rf"(?m)^    version: {NUMBER}-SNAPSHOT", own):
            problems.append(f"{module}/module.yaml has a version of its own")

    log = sections()
    heading, body = log[0] if log else ("nothing", "")
    if now.endswith("-SNAPSHOT"):
        if heading != UNRELEASED:
            problems.append(f'CHANGELOG.md begins with "{heading}" and not with "{UNRELEASED}"')
    elif not re.fullmatch(rf"## {re.escape(now)} - \d{{4}}-\d\d-\d\d", heading):
        problems.append(f'CHANGELOG.md begins with "{heading}" and not with "## {now} - " and the date')
    if tag and tag != f"v{now}":
        problems.append(f"the tag {tag} is not v{now}")
    if tag and now.endswith("-SNAPSHOT"):
        problems.append("a snapshot is not released")

    last = git("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", *(["--exclude", tag] if tag else []))
    if last and api.since(last):
        if "### Breaking" not in body:
            problems.append(f'something of the API of {last} went, and CHANGELOG.md has no "### Breaking" for it')
        if not allows_breaking(last[1:], now):
            problems.append(f"something of the API of {last} went, and {now} may not break anything")

    if published:
        for module in api.MODULES:
            for name in (module, f"{module}-jvm", f"{module}-android"):
                folder = Path(published).expanduser() / "io/github/yuroyami" / name / now
                pom = folder / f"{name}-{now}.pom"
                if not pom.exists():
                    problems.append(f"there is no {pom}")
                elif f"<version>{now}</version>" not in pom.read_text():
                    problems.append(f"{pom} names another version")
    return problems


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--set", metavar="VERSION")
    parser.add_argument("--tag")
    parser.add_argument("--published", metavar="FOLDER")
    args = parser.parse_args()
    if args.set:
        set_version(args.set)
    problems = check(args.tag, args.published)
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    main()
