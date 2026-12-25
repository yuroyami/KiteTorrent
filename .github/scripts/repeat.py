#!/usr/bin/env python3
"""Run tests many times while the machine is busy, to find the ones that only pass most of the time.

  repeat.py Pattern...                          the test classes with that in their name, 200 times
  repeat.py --test aName Pattern                only the tests in them with that in their name
  repeat.py --times 20 --load 8 --cpus 1 .      all of them, with eight threads that compete for one processor
  repeat.py --loopback --part 1/4               a quarter of the classes that open sockets

It fails if a test failed once, if a coroutine or a thread has failed that nobody waits for, or if files, sockets or
threads are left. A test that fails here has a cause.
Find it: a retry or a longer time only hides it.
The same list is in build/repeat/results.txt afterwards.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

from api import MODULES, ROOT, java


def launch(module, platform="jvm"):
    """The classpath that the toolchain runs the tests of [module] with, and the folders that have the tests."""
    folder = ROOT / "build/temp"
    known = set(folder.glob("java-args-*.txt"))
    command = [str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), "test", "-p", platform, "-m", module, "--include-classes=no.such.Test"]
    said = tempfile.TemporaryFile("w+")
    build = subprocess.Popen(command, cwd=ROOT, stdin=subprocess.DEVNULL, stdout=said, stderr=subprocess.STDOUT)
    found = None
    # the toolchain has no way to ask for it, and deletes the file with it after the run
    while build.poll() is None and not found:
        for one in set(folder.glob("java-args-*.txt")) - known:
            try:
                lines = one.read_text().splitlines()
            except OSError:
                continue
            if "org.junit.platform.console.ConsoleLauncher" in lines:
                found = lines
        time.sleep(0.002)
    build.wait()
    if not found:
        said.seek(0)
        sys.exit(f"cannot see how the tests of {module} are run:\n{said.read()}")
    classpath = found[found.index("-cp") + 1]
    classpath = os.pathsep.join(one for one in classpath.split(os.pathsep) if "amper-junit" not in one)  # it writes what the toolchain reads
    return classpath, [one for one in classpath.split(os.pathsep) if f"/{module}{platform}Test" in Path(one).as_posix()]


SOCKETS = re.compile(r"liveTest|engineTest|NetworkRuntime\(|import java\.net\.")


def loopback(module):
    """The test classes of [module] that open sockets. All others are unit tests."""
    found = set()
    for folder in (ROOT / module).glob("test*"):
        for file in folder.rglob("*Test.kt"):
            text = file.read_text()
            if SOCKETS.search(text):
                package = re.search(r"^package (\S+)", text, re.M)[1]
                found |= {f"{package}.{name}" for name in re.findall(r"^(?:\w+ )*class (\w+Test)\b", text, re.M)}
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("patterns", nargs="*")
    parser.add_argument("--loopback", action="store_true", help="all test classes that open sockets")
    parser.add_argument("--part", default="1/1", help="with --loopback: 2/3 is the second of three parts")
    parser.add_argument("-m", "--module", choices=list(MODULES), default="kitetorrent-session")
    parser.add_argument("--test", default="")
    parser.add_argument("--times", type=int, default=200)
    parser.add_argument("--load", type=int, default=os.cpu_count(), help="threads that do nothing but compute")
    parser.add_argument("--cpus", type=int, default=os.cpu_count(), help="processors that Java may think it has")
    args = parser.parse_args()
    if bool(args.patterns) == args.loopback:
        parser.error("say which tests, or --loopback")
    if args.loopback:
        part, parts = map(int, args.part.split("/"))
        args.patterns = [re.escape(one) + "$" for one in sorted(loopback(args.module))[part - 1::parts]]
    classpath, folders = launch(args.module)
    env = {name: value for name, value in os.environ.items() if name not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    source = ROOT / ".github/scripts/tests/Repeat.java"
    results = ROOT / "build/repeat/results.txt"
    results.parent.mkdir(parents=True, exist_ok=True)
    env["REPEAT_RESULTS"] = str(results)
    done = subprocess.run([
        str(java()), "-ea", f"-XX:ActiveProcessorCount={args.cpus}", "-cp", classpath, str(source),
        str(args.times), str(args.load), os.pathsep.join(folders), args.test, *args.patterns], cwd=ROOT / args.module, env=env)
    if "GITHUB_STEP_SUMMARY" in os.environ and results.exists():
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write(f"How often each failed, its median time and its longest:\n```\n{results.read_text()}```\n")
    sys.exit(done.returncode)


if __name__ == "__main__":
    main()
