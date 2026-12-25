#!/usr/bin/env python3
"""Compare the public API of both modules with what `<module>/api/` records, so that no change goes unnoticed.

  api.py              fail if the API of the current build differs, and say which lines went and which came
  api.py --write      record the API as it is now, to be reviewed as part of the change
  api.py since REV    what the recorded API lost and gained since a revision, a tag for example

`<module>.api` is the JVM artifact, and the Android one has to be the same. `<module>.klib.api` is the
library for the other targets. The Apple targets can only be built on a Mac: elsewhere this compares the
rest and says so. A line that went, or that changed, breaks somebody: see docs/compatibility.md.
"""
import argparse
import difflib
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
SOURCE = Path(__file__).resolve().parent / "api/Api.java"
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")
LIBRARIES = ROOT / "build/api-tools"
MODULES = {"kitetorrent": ["js"], "kitetorrent-session": []}
APPLE = ["iosArm64", "iosSimulatorArm64", "iosX64"]
MARKER = "io.github.yuroyami.kitetorrent.InternalKiteTorrentApi"
MAVEN = ("https://repo1.maven.org/maven2", "https://maven-central.storage-download.googleapis.com/maven2")
KOTLIN = "org/jetbrains/kotlin"
TOOLS = {
    f"{KOTLIN}/abi-tools/2.5.0/abi-tools-2.5.0.jar": "e889a027e8dc62fbdddc335d72e67d45329903e99b572316bbfacc4ceba5b2e3",
    f"{KOTLIN}/abi-tools-api/2.5.0/abi-tools-api-2.5.0.jar": "a08b218e554e89400ab34c89ce622550de3103e1df2f4a185742a7cfd9b74174",
    f"{KOTLIN}/kotlin-klib-abi-reader/2.5.0/kotlin-klib-abi-reader-2.5.0.jar": "67b2b8c4e5d10116da5523d9d936d2b71ac6b0778159b6bfd681e87ed7a029b5",
    f"{KOTLIN}/kotlin-metadata-jvm/2.5.0/kotlin-metadata-jvm-2.5.0.jar": "b0facf48ad2049a2f15af56a65be3f33ba7f1a3574ce5401e54a46ab22f99eb2",
    f"{KOTLIN}/kotlin-stdlib/2.5.0/kotlin-stdlib-2.5.0.jar": "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7",
    "io/github/java-diff-utils/java-diff-utils/4.12/java-diff-utils-4.12.jar": "9990a2039778f6b4cc94790141c2868864eacee0620c6c459451121a901cd5b5",
}


def library(path, sha256):
    """A pinned jar from Maven Central or its mirror. It is only used if it is the one we know."""
    file = LIBRARIES / path.rsplit("/", 1)[1]
    if not file.exists() or hashlib.sha256(file.read_bytes()).hexdigest() != sha256:
        LIBRARIES.mkdir(parents=True, exist_ok=True)
        problems = []
        for host in MAVEN:
            try:
                data = urllib.request.urlopen(f"{host}/{path}", timeout=60).read()
            except OSError as e:
                problems.append(f"{host}: {e}")
                continue
            if hashlib.sha256(data).hexdigest() == sha256:
                file.write_bytes(data)
                return file
            problems.append(f"{host}: another file than expected")
        raise SystemExit(f"cannot get {path}\n  " + "\n  ".join(problems))
    return file


def java():
    """The JDK that the toolchain downloaded, else the one on the PATH."""
    found = sorted(p for p in CACHE.glob("extract.cache/*") if "OpenJDK25" in p.name and p.is_dir())
    for folder in reversed(found):
        for binary in folder.rglob("bin/java"):
            return binary
    return shutil.which("java") or sys.exit("no Java found, run ./kotlin once")


def tool(*args):
    classpath = os.pathsep.join(str(library(*one)) for one in TOOLS.items())
    done = subprocess.run([str(java()), "-cp", classpath, str(SOURCE), *map(str, args)], text=True, capture_output=True)
    if done.returncode:
        sys.exit(done.stderr)


def build(platforms, modules):
    command = [str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), "build"]
    for module in modules:
        command += ["-m", module]
    for platform in platforms:
        command += ["-p", platform]
    print("Building " + ", ".join(modules) + " for " + ", ".join(platforms), flush=True)
    done = subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    if done.returncode:
        sys.exit(done.stdout)


def task(module, name):
    return ROOT / f"build/tasks/_{module}_{name}"


def klib(module, target, given):
    if target in given:
        return Path(given[target]) / f"{module}.klib"
    name = f"compile{target[0].upper()}{target[1:]}"
    return task(module, name if target == "js" else name + "Debug") / f"{module}.klib"


def dumps(module, targets, out, android, given):
    """Write the dumps of what was built to [out], and return them with the names of the recorded ones."""
    jars = {m: task(m, "jarJvm") / f"{m}-jvm.jar" for m in MODULES}
    order = [jars[module]] + [j for m, j in jars.items() if m != module]
    made = [(f"{module}.api", out / f"{module}.api")]
    tool("jvm", made[0][1], MARKER, *order)
    if android:
        jar = next(task(module, "jarAndroidDebug").glob("*.jar"))
        made.append((f"{module}.api", out / f"{module}.android.api"))
        tool("jvm", made[1][1], MARKER, jar, *order)
    if targets:
        made.append((f"{module}.klib.api", out / f"{module}.klib.api"))
        tool("klib", made[-1][1], MARKER, *(f"{t}={klib(module, t, given)}" for t in targets))
    return made


def changes(before, after):
    """The lines that went and the ones that came, each with the declaration that it is in."""
    def named(text):
        inside, out = [], []
        for line in text.splitlines():
            depth = len(line) - len(line.lstrip("\t "))
            bare = line.strip()
            if not bare or bare.startswith("//") or bare == "}":
                continue
            inside = [one for one in inside if one[0] < depth]
            out.append(" > ".join([one[1] for one in inside] + [bare]))
            if bare.endswith("{") or "{ //" in bare:
                inside.append((depth, re.sub(r"\s*\{.*", "", bare)))
        return out
    old, new = named(before), named(after)
    known, now = set(old), set(new)
    return [one for one in old if one not in now], [one for one in new if one not in known]


def report(title, went, came):
    print(title)
    for sign, lines in (("-", went), ("+", came)):
        for one in lines:
            print(f"  {sign} {one}")


def since(revision):
    broken = False
    for module in MODULES:
        for name in (f"{module}.api", f"{module}.klib.api"):
            path = f"{module}/api/{name}"
            old = subprocess.run(["git", "show", f"{revision}:{path}"], cwd=ROOT, text=True, capture_output=True)
            if old.returncode:
                sys.exit(f"{revision} has no {path}")
            went, came = changes(old.stdout, (ROOT / path).read_text())
            if went or came:
                report(path, went, came)
            broken = broken or bool(went)
    print("This breaks compatibility." if broken else "Nothing went, so what used it still works.")
    return broken


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", nargs="?", choices=["check", "since"], default="check")
    parser.add_argument("revision", nargs="?")
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--no-build", action="store_true", help="use what is in build/ already")
    parser.add_argument("--klib", action="append", default=[], metavar="TARGET=FOLDER",
                        help="take the libraries for an Apple target from a folder, where they were made by other means")
    args = parser.parse_args()
    if args.what == "since":
        if not args.revision:
            parser.error("since needs a revision")
        since(args.revision)
        return
    given = dict(one.split("=", 1) for one in args.klib)
    apple = APPLE if sys.platform == "darwin" else [t for t in APPLE if t in given]
    android = bool(os.environ.get("ANDROID_HOME"))
    if not args.no_build:
        build(["jvm"] + (["android"] if android else []) + [t for t in apple if t not in given], list(MODULES))
        build(["js"], [m for m, t in MODULES.items() if "js" in t])
    failed = False
    with tempfile.TemporaryDirectory() as folder:
        for module, others in MODULES.items():
            recorded = ROOT / module / "api"
            targets = others + apple
            for name, file in dumps(module, targets, Path(folder), android, given):
                record = recorded / name
                complete = not name.endswith(".klib.api") or len(targets) == len(others + APPLE)
                if args.write and "android" not in file.name:
                    if not complete:
                        print(f"left {record.relative_to(ROOT)} alone: it needs the Apple targets, so write it on a Mac")
                        continue
                    recorded.mkdir(exist_ok=True)
                    record.write_text(file.read_text())
                    continue
                if not record.exists():
                    sys.exit(f"{record.relative_to(ROOT)} is missing")
                before = record.read_text()
                if not complete:
                    part = Path(folder) / "part.api"
                    tool("retain", part, record, *targets)
                    before = part.read_text()
                after = file.read_text()
                went, came = changes(before, after)
                if before != after:
                    failed = True
                    report(f"{record.relative_to(ROOT)} is not what {file.name} says", went, came)
                    if not went and not came:
                        print("".join(difflib.unified_diff(before.splitlines(True), after.splitlines(True), "recorded", "now")))
                    if went:
                        print("What went or changed breaks code that uses it.")
        if not apple:
            print("The Apple targets were not compared. That needs a Mac.")
        if not android:
            print("The Android artifact was not compared. That needs ANDROID_HOME.")
    if failed:
        sys.exit("The public API changed. If you mean it, run .github/scripts/api.py --write and add it to CHANGELOG.md.")


if __name__ == "__main__":
    main()
