#!/usr/bin/env python3
"""Check that what the build has downloaded is what somebody has looked at.

    dependencies.py            each file in the caches is in dependencies.sha256, with these bytes
    dependencies.py --write    record what is in the caches in place of other versions of the same thing

The toolchain has no lock file and no verification of its own. It compares a download with the checksum that
the same server names, so a server that lies is believed. Run this after a build and before anything of it is
published. It finds a file that was swapped, and one that came in without a change to a version in the project.
If two versions of something are asked for, only the newer one is used. With an empty cache the toolchain sometimes
reads the .pom or .module of the other one too. Those are only mentioned: they have no code, and whatever they
bring in is a file that has to be in the list itself.
If you have changed a version, delete the caches and build before you write, or the old one is recorded with it.
What a machine has not needed is not missed: a Mac downloads other compilers than Linux. The Gradle that
the toolchain starts for Android has a cache that all projects share, so its three jars are not looked at.
"""
import argparse
import hashlib
from pathlib import Path
import sys

import api

ROOT = Path(__file__).resolve().parents[2]
LOCK = ROOT / "dependencies.sha256"
HEAD = "# What the build downloads. `dependencies.py --write` writes this, see CONTRIBUTING.md.\n"
ENDS = (".jar", ".aar", ".klib", ".pom", ".module", ".kar.xz")


def sha256(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def downloads():
    """Every downloaded file as group/artifact/version/file, or as tool/file for the compilers and the JDK."""
    found = {}

    def add(name, path):
        if "io/github/yuroyami/" not in name:
            found.setdefault(name, set()).add(sha256(path))

    maven = api.CACHE / ".m2.cache"
    for path in maven.rglob("*"):
        if path.name.endswith(ENDS) and path.is_file():
            add(path.relative_to(maven).as_posix(), path)
    for path in (api.CACHE / "download.cache").glob("*"):
        if path.name.endswith((".zip", ".tar.gz", ".jar")):
            add("tool/" + path.name.split("-", 1)[1], path)
    return found


def read():
    lines = LOCK.read_text().splitlines() if LOCK.exists() else []
    return {name: digest for digest, name in (one.split("  ", 1) for one in lines if one and not one.startswith("#"))}


def artifact(name):
    """Something in all its versions."""
    return name.rsplit("/", 2)[0] if name.count("/") > 2 else name


def is_only_read(name, locked):
    """Whether this describes another version of something that is in the list."""
    return name.endswith((".pom", ".module")) and name.count("/") > 2 and artifact(name) in {artifact(one) for one in locked}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--write", action="store_true")
    args = parser.parse_args()
    found, locked = downloads(), read()
    if not found:
        sys.exit("there is nothing in the caches, run a build first")
    problems = [f"there are two different {name}" for name, its in found.items() if len(its) > 1]
    if args.write:
        if problems:
            sys.exit("\n".join(problems))
        here = {artifact(name) for name in found}
        kept = {name: digest for name, digest in locked.items() if artifact(name) not in here}
        kept |= {name: next(iter(its)) for name, its in found.items()}
        LOCK.write_text(HEAD + "".join(f"{digest}  {name}\n" for name, digest in sorted(kept.items())))
        return
    for name, its in sorted(found.items()):
        if name not in locked and is_only_read(name, locked):
            print(f"{name} was read, and is of a version that is not in the list")
        elif name not in locked:
            problems.append(f"{name} is new")
        elif its != {locked[name]}:
            problems.append(f"{name} is another file than the one in {LOCK.name}")
    if problems:
        sys.exit("\n".join(problems))
    print(f"{len(found.keys() & locked.keys())} files are the ones in {LOCK.name}")


if __name__ == "__main__":
    main()
