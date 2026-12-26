#!/usr/bin/env python3
"""Check that everything agrees on what version this is, and that the version suits what changed.

    release.py                     what repeats the version, and the changelog
    release.py --set VERSION       change it everywhere, and give the changelog its heading
    release.py --tag v0.1.0        the same, for the commit that has that tag
    release.py self-test           whether the rules for versions still hold
    release.py --published FOLDER  also all that `./kotlin do publishKarToMavenLocal` wrote, usually ~/.m2/repository

The version stands in library.module-template.yaml. When an earlier release has a tag, its recorded API
is compared with this one: if something went, the changelog needs a section "Breaking" and the version
has to allow for it. docs/compatibility.md says when it does. That the recorded API is the one of the code
is what api.py checks.
"""
import argparse
import datetime
import io
import lzma
from pathlib import Path
import re
import subprocess
import sys
import zipfile

import api

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "library.module-template.yaml"
RECORD = ROOT / "kitetorrent/api/kitetorrent.api"
VERSION_KT = ROOT / "kitetorrent/src/io/github/yuroyami/kitetorrent/Version.kt"
CHANGELOG = ROOT / "CHANGELOG.md"
UNRELEASED = "## Unreleased"
NUMBER = r"\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?"
# What the pages say as long as there is no release. Somebody has to write these places anew.
UNRELEASED_TEXT = re.compile(r"[Nn]othing (?:has been released|is published)|[Nn]o release yet|not on Maven Central|Maven Central yet|mavenLocal\(\)")
JAVA = 11  # docs/platforms.md promises it
# Where a page says which version to use.
NAMED = re.compile(rf"(io\.github\.yuroyami:kitetorrent(?:-session)?:|The current version is \*\*`)({NUMBER})")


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


def to_use(now, headings):
    """The version that the pages name: [now], or the last release if [now] is a snapshot, which nobody can download."""
    if not now.endswith("-SNAPSHOT"):
        return now
    return next((one[1] for one in (re.match(rf"## ({NUMBER}) - ", heading) for heading in headings) if one), now)


def with_version(text, new):
    return NAMED.sub(rf"\g<1>{new}", text)


def set_version(new):
    if not re.fullmatch(NUMBER, new):
        sys.exit(f"{new} is not a version")
    SOURCE.write_text(re.sub(rf"(?m)^    version: {NUMBER}$", f"    version: {new}", SOURCE.read_text()))
    text, record = VERSION_KT.read_text(), RECORD.read_text()
    text = re.sub(r'(VERSION: String = )"[^"]*"(?!\.)(?=\n})', rf'\1"{new}"', text)
    for name, value in zip(("MAJOR", "MINOR", "TINY"), numbers(new)):
        text = re.sub(rf"({name}: Int = )\d+", rf"\g<1>{value}", text)
        record = re.sub(rf"(?m)( field {name} I = )\d+$", rf"\g<1>{value}", record)
    VERSION_KT.write_text(text)
    # api.py compares this with a build, so a mistake here does not go unnoticed.
    RECORD.write_text(re.sub(r"(?m)( field VERSION Ljava/lang/String; = ).*$", rf"\g<1>{new}", record))
    for page in pages():
        page.write_text(with_version(page.read_text(), to_use(new, [heading for heading, _ in sections()])))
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


def class_versions(archive, inside=""):
    """The oldest Java that can load each class of a jar, or of the jar in an aar."""
    with zipfile.ZipFile(archive) as files:
        for name in files.namelist():
            if name.endswith(".jar"):
                with files.open(name) as jar:
                    yield from class_versions(jar, f"{name}!")
            elif name.endswith(".class") and not name.startswith("META-INF/versions/"):
                yield inside + name, int.from_bytes(files.open(name).read(8)[6:8], "big") - 44


def resources(archive):
    """The license files in a jar, or in the jar of an aar."""
    found = {}
    with zipfile.ZipFile(archive) as files:
        for name in files.namelist():
            if name.endswith(".jar"):
                with files.open(name) as jar:
                    found |= resources(jar)
            elif name.startswith("META-INF/licenses/") and not name.endswith("/"):
                found[name] = files.read(name)
    return found


def platforms(kar):
    """The platforms in a KAR, which is a zip file in an XZ stream."""
    with zipfile.ZipFile(io.BytesIO(lzma.decompress(kar.read_bytes()))) as files:
        return {one[1] for one in (name.split("/") for name in files.namelist()) if one[0] == "platform" and one[2:] == ["default", "manifest"]}


def check_published(folder, now):
    problems = []
    for module, targets in api.MODULES.items():
        kinds = {"": "kar.xz", "-jvm": "jar", "-android": "aar"}
        for suffix, kind in kinds.items():
            name = module + suffix
            base = folder / "io/github/yuroyami" / name / now / f"{name}-{now}"
            files = {end: base.with_name(base.name + end) for end in (f".{kind}", ".pom", ".module", "-sources.jar")}
            missing = [str(one) for one in files.values() if not one.exists()]
            if missing:
                problems += [f"there is no {one}" for one in missing]
                continue
            pom = re.sub(r"(?s)<!--.*?-->", "", files[".pom"].read_text())
            own = pom.split("<dependencies>")[0]
            if f"<artifactId>{name}</artifactId>" not in own or f"<version>{now}</version>" not in own:
                problems.append(f"{files['.pom']} is for something else than {name} {now}")
            for field in ("name", "description", "url", "license", "developer", "scm"):
                if f"<{field}>" not in own:
                    problems.append(f"{files['.pom']} has no {field}")
            for other, its in re.findall(r"<artifactId>(kitetorrent[^<]*)</artifactId>\s*<version>([^<]*)<", pom):
                if its != now:
                    problems.append(f"{files['.pom']} needs {other} {its}")
            if kind == "kar.xz":
                inside = platforms(files[".kar.xz"])
                if inside != set(targets):
                    problems.append(f"{files['.kar.xz'].name} has {', '.join(sorted(inside))}, and not {', '.join(sorted(targets))}")
            else:
                inside = resources(files[f".{kind}"])
                for one in ("LICENSE", "NOTICE"):
                    if inside.get(f"META-INF/licenses/io.github.yuroyami/{module}/{one}") != (ROOT / one).read_bytes():
                        problems.append(f"{files[f'.{kind}'].name} does not have {one}")
                newer = [f"{one} (Java {its})" for one, its in class_versions(files[f".{kind}"]) if its > JAVA]
                if newer:
                    problems.append(f"{files[f'.{kind}'].name} promises Java {JAVA}, but has {len(newer)} newer classes, such as {newer[0]}")
    return problems


def check(tag, published):
    now, problems = version(), []
    text = VERSION_KT.read_text()
    if f'const val VERSION: String = "{now}"' not in text:
        problems.append(f"Version.VERSION is not {now}")
    parts = tuple(int(re.search(rf"{name}: Int = (\d+)", text)[1]) for name in ("MAJOR", "MINOR", "TINY"))
    if parts != numbers(now):
        problems.append(f"Version.MAJOR, MINOR and TINY are {parts}")
    log = sections()
    seen, named = 0, to_use(now, [heading for heading, _ in log])
    for page in pages():
        for _, other in NAMED.findall(page.read_text()):
            seen += 1
            if other != named:
                problems.append(f"{page.relative_to(ROOT)} says {other}")
    if not seen:
        problems.append("no page names the coordinates, so this check does not work any more")
    for module in api.MODULES:
        own = (ROOT / module / "module.yaml").read_text()
        if "library.module-template.yaml" not in own or re.search(r"(?m)^  publishing:\n(?:    .*\n)*?    version:", own):
            problems.append(f"{module}/module.yaml has a version of its own")
        for release in re.findall(r"(?m)^ +release: (\d+)$", own) or ["none"]:
            if release != str(JAVA):
                problems.append(f"{module}/module.yaml compiles for Java {release}, and docs/platforms.md says {JAVA}")

    heading, body = log[0] if log else ("nothing", "")
    if now.endswith("-SNAPSHOT"):
        if heading != UNRELEASED:
            problems.append(f'CHANGELOG.md begins with "{heading}" and not with "{UNRELEASED}"')
    elif not re.fullmatch(rf"## {re.escape(now)} - \d{{4}}-\d\d-\d\d", heading):
        problems.append(f'CHANGELOG.md begins with "{heading}" and not with "## {now} - " and the date')
    if not now.endswith("-SNAPSHOT"):
        for page in [*pages(), CHANGELOG, ROOT / "SECURITY.md"]:
            for number, line in enumerate(page.read_text().splitlines(), 1):
                if UNRELEASED_TEXT.search(line):
                    problems.append(f"{page.relative_to(ROOT)}:{number} still says: {line.strip()[:80]}")
    if tag and tag != f"v{now}":
        problems.append(f"the tag {tag} is not v{now}")
    if tag and git("rev-parse", "--verify", f"{tag}^{{commit}}") != git("rev-parse", "HEAD"):
        problems.append(f"{tag} is not a tag of the commit that is checked out")
    if tag and git("status", "--porcelain"):
        problems.append("there are changes that the tag does not have")
    if tag and now.endswith("-SNAPSHOT"):
        problems.append("a snapshot is not released")

    last = git("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", *(["--exclude", tag] if tag else []))
    if not last:
        print("No version has a tag yet, so there is nothing to compare the API with.")
    else:
        broken, grown = api.since(last)
        if grown and numbers(now)[:2] == numbers(last[1:])[:2]:
            problems.append(f"{', '.join(api.GROWING)} only get new parameters in a new minor version, and {now} is none")
        if broken and "### Breaking" not in body:
            problems.append(f'something of the API of {last} went, and CHANGELOG.md has no "### Breaking" for it')
        if broken and not allows_breaking(last[1:], now):
            problems.append(f"something of the API of {last} went, and {now} may not break anything")

    if published:
        problems += check_published(Path(published).expanduser(), now)
    return problems


def self_test():
    for before, now, expected in (("0.1.0", "0.1.1", False), ("0.1.0", "0.2.0", True), ("0.9.0", "1.0.0", True), ("1.0.0", "1.1.0", False),
                                  ("1.2.3", "2.0.0", True), ("0.1.0", "0.1.1-SNAPSHOT", False), ("0.1.0", "0.2.0-SNAPSHOT", True)):
        if allows_breaking(before, now) != expected:
            sys.exit(f"{before} -> {now}")
    headings = ["## Unreleased", "## 0.2.0 - 2026-01-02", "## 0.1.0 - 2026-01-01"]
    for now, expected in (("0.2.1-SNAPSHOT", "0.2.0"), ("0.2.1", "0.2.1")):
        if to_use(now, headings) != expected:
            sys.exit(f"the pages name {to_use(now, headings)} for {now}")
    before = "io.github.yuroyami:kitetorrent:0.0.1 from 10.0.0.1:80. The current version is **`0.0.1`**. This holds from 0.0.1 on."
    after = "io.github.yuroyami:kitetorrent:0.0.2 from 10.0.0.1:80. The current version is **`0.0.2`**. This holds from 0.0.1 on."
    if with_version(before, "0.0.2") != after:
        sys.exit(with_version(before, "0.0.2"))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", nargs="?", choices=["check", "self-test"], default="check")
    parser.add_argument("--set", metavar="VERSION")
    parser.add_argument("--tag")
    parser.add_argument("--published", metavar="FOLDER")
    args = parser.parse_args()
    if args.what == "self-test":
        return self_test()
    if args.set:
        set_version(args.set)
    problems = check(args.tag, args.published)
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    main()
