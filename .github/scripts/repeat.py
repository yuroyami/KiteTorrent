#!/usr/bin/env python3
"""Run tests many times while the machine is busy, to find the ones that only pass most of the time.

  repeat.py Pattern...                          the test classes with that in their name, 200 times
  repeat.py --test aName Pattern                only the tests in them with that in their name
  repeat.py --times 20 --load 8 --cpus 1 .      all of them, with eight threads that compete for one processor

It fails if a test failed once, or if files, sockets or threads are left. A test that fails here has a cause.
Find it: a retry or a longer time only hides it.
"""
import argparse
import os
import subprocess
import sys
import tempfile
import time

from api import MODULES, ROOT, java


def launch(module):
    """The classpath that the toolchain runs the tests of [module] with, and the folders that have the tests."""
    folder = ROOT / "build/temp"
    known = set(folder.glob("java-args-*.txt"))
    command = [str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), "test", "-p", "jvm", "-m", module, "--include-classes=no.such.Test"]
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
    return classpath, [one for one in classpath.split(os.pathsep) if f"{module}jvmTest" in one]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("patterns", nargs="+")
    parser.add_argument("-m", "--module", choices=list(MODULES), default="kitetorrent-session")
    parser.add_argument("--test", default="")
    parser.add_argument("--times", type=int, default=200)
    parser.add_argument("--load", type=int, default=os.cpu_count(), help="threads that do nothing but compute")
    parser.add_argument("--cpus", type=int, default=os.cpu_count(), help="processors that Java may think it has")
    args = parser.parse_args()
    classpath, folders = launch(args.module)
    env = {name: value for name, value in os.environ.items() if name not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    source = ROOT / ".github/scripts/tests/Repeat.java"
    done = subprocess.run([
        str(java()), "-ea", f"-XX:ActiveProcessorCount={args.cpus}", "-cp", classpath, str(source),
        str(args.times), str(args.load), os.pathsep.join(folders), args.test, *args.patterns], cwd=ROOT / args.module, env=env)
    sys.exit(done.returncode)


if __name__ == "__main__":
    main()
