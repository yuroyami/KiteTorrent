#!/usr/bin/env python3
"""Measure which lines and branches of the library the tests on the JVM reach.

  coverage.py                 run the tests, write the reports, and compare them with coverage.txt
  coverage.py --since REV     also ask for tests of the lines that are new since REV
  coverage.py --report-only   judge the last run once more
  coverage.py --write         record what is reached now
  coverage.py self-test

A test is a loopback test if its class opens sockets, and a unit test if not. Those are measured apart, because
a loopback test reaches much and checks little of it. The reports are in build/coverage, open index.html there.
The code for Android and iOS alone is not measured: the tool only knows Java, and Android's own runs on a device.
"""
import argparse
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as XML

from api import MODULES, ROOT, java, library
from repeat import launch, loopback

WORK = ROOT / "build/coverage"
RECORD = ROOT / ".github/scripts/coverage.txt"
AGENT = ("org/jacoco/org.jacoco.agent/0.8.16/org.jacoco.agent-0.8.16-runtime.jar", "37ae2f374ad77e85c59c6e5b46565226c3ac3cb460ac19de0bcb844ac2f43e33")
CLI = ("org/jacoco/org.jacoco.cli/0.8.16/org.jacoco.cli-0.8.16-nodeps.jar", "1f2a806225623fbd9f53d1ee0e42a6975323de0adebe01c12fc464ed147d756a")
PACKAGE = "io/github/yuroyami/kitetorrent"
SLACK = {"unit": 1, "all": 3}  # what may go in percent. Which thread is first decides over some lines of the live tests.
NEW_CODE = 80  # percent of the lines that a change adds
HEAD = """\
# How much the tests reach, in percent: `coverage.py --write` writes this, see CONTRIBUTING.md.
# A number may go down by {unit} for the unit tests and by {all} for all of them, and not further. Parsers and state
# machines, which are what strangers talk to, are held to their branches as well.
# package | unit: lines, branches | all: lines, branches
"""


def run(module, classpath, folders, kind, record):
    """Run the tests of one kind with the agent, and leave what they reached in [record]."""
    live = sorted(loopback(module))
    names = f"^(?:{'|'.join(map(re.escape, live))})$" if live else "^$"
    command = [
        str(java()), "-ea", f"-javaagent:{library(*AGENT)}=destfile={record},includes={PACKAGE.replace('/', '.')}.*", "-cp", classpath,
        "org.junit.platform.console.ConsoleLauncher", "execute", "--details=none", "--disable-banner", f"--scan-classpath={os.pathsep.join(folders)}",
        "--include-classname=.*", "--fail-if-no-tests", f"--{'include' if kind == 'loopback' else 'exclude'}-classname={names}"]
    if kind == "loopback":
        command.remove("--include-classname=.*")
    env = {name: value for name, value in os.environ.items() if name not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    if subprocess.run(command, cwd=ROOT / module, env=env).returncode:
        sys.exit(f"the {kind} tests of {module} fail")


def measure():
    shutil.rmtree(WORK, ignore_errors=True)
    WORK.mkdir(parents=True)
    records = {"unit": [], "loopback": []}
    jars = []
    for module in MODULES:
        classpath, folders = launch(module)
        jars += [one for one in classpath.split(os.pathsep) if Path(one).name == f"{module}-jvm.jar"]
        for kind in ("unit", "loopback") if loopback(module) else ("unit",):
            record = WORK / f"{module}-{kind}.exec"
            run(module, classpath, folders, kind, record)
            records[kind].append(record)
    sources = [f"--sourcefiles={ROOT / m / s}" for m in MODULES for s in ("src", "src@jvm", "src@jvmAndAndroid") if (ROOT / m / s).is_dir()]
    for kind, of in (("unit", records["unit"]), ("loopback", records["loopback"]), ("all", records["unit"] + records["loopback"])):
        subprocess.run([
            str(java()), "-jar", str(library(*CLI)), "report", *map(str, of), *(f"--classfiles={one}" for one in sorted(set(jars))), *sources,
            f"--xml={WORK / kind}.xml", f"--html={WORK / kind}", f"--name=KiteTorrent, {kind}"], check=True, stdout=subprocess.DEVNULL)


def percent(element):
    """The percentage of lines and of branches in it that are reached. Without any, all are."""
    found = {one.get("type"): (int(one.get("covered")), int(one.get("missed"))) for one in element.findall("counter")}
    return tuple(100 * c / (c + m) if c + m else 100.0 for c, m in (found.get("LINE", (0, 0)), found.get("BRANCH", (0, 0))))


def packages(kind):
    report = XML.parse(WORK / f"{kind}.xml").getroot()
    return {one.get("name").removeprefix(PACKAGE).lstrip("/") or ".": percent(one) for one in report.findall("package")} | {"total": percent(report)}


def lines(kind):
    """For each source file, by package and name, which lines have code, and whether all, some or none of it ran."""
    report = XML.parse(WORK / f"{kind}.xml").getroot()
    return {f"{package.get('name')}/{file.get('name')}": {int(one.get("nr")): int(one.get("ci")) > 0 for one in file.findall("line")}
            for package in report.findall("package") for file in package.findall("sourcefile")}


def added(diff):
    """The lines that a diff without context adds, for each file."""
    out, file = {}, None
    for line in diff.splitlines():
        if line.startswith("+++ "):
            file = line[6:] if line.startswith("+++ b/") else None
        hunk = re.match(r"@@ -\S+ \+(\d+)(?:,(\d+))? @@", line)
        if hunk and file:
            begin, count = int(hunk[1]), int(hunk[2] or 1)
            out.setdefault(file, set()).update(range(begin, begin + count))
    return {file: its for file, its in out.items() if its}


def untested(diff, reached):
    """Which of the added lines have code that no test ran, and how many of them have code at all."""
    missed, count = {}, 0
    for file, its in added(diff).items():
        known = next((of for name, of in reached.items() if re.search(rf"/src(@\w+)?/{re.escape(name)}$", file)), {})
        code = its & known.keys()
        count += len(code)
        if any(not known[one] for one in code):
            missed[file] = sorted(one for one in code if not known[one])
    return missed, count


def judge(recorded, now):
    """What is reached less than [recorded] says, both as {package: [unit lines, unit branches, all lines, all branches]}."""
    problems = []
    for package, least in recorded.items():
        for what, before, after, slack in zip(("lines, unit tests", "branches, unit tests", "lines", "branches"), least, now.get(package, least), (SLACK["unit"],) * 2 + (SLACK["all"],) * 2):
            if after < before - slack:
                problems.append(f"{package}: {after:.1f} % of the {what}, and it was {before} %")
    problems += [f"{package} is not in {RECORD.name}, add it with --write" for package in now.keys() - recorded.keys()]
    problems += [f"{package} is gone, take it out of {RECORD.name} with --write" for package in recorded.keys() - now.keys()]
    return problems


def read():
    rows = [line.split("|") for line in RECORD.read_text().splitlines() if line.strip() and not line.startswith("#")]
    return {row[0].strip(): [int(n) for cell in row[1:] for n in cell.split(",")] for row in rows}


def self_test():
    now = {"a": [80.0, 70.0, 90.0, 85.0]}
    assert not judge({"a": [80, 70, 90, 85]}, now)
    assert not judge({"a": [81, 71, 93, 88]}, now)
    assert len(judge({"a": [82, 70, 90, 85]}, now)) == 1 and len(judge({"a": [80, 70, 90, 89]}, now)) == 1
    assert len(judge({}, now)) == 1 and len(judge({"a": [80, 70, 90, 85], "b": [1, 1, 1, 1]}, now)) == 1
    diff = "\n".join((
        "+++ b/m/src/io/A.kt", "@@ -3,0 +4,3 @@", "+x", "+y", "+z", "@@ -9 +12 @@", "+w", "+++ b/m/test/io/A.kt", "@@ -0,0 +1,9 @@",
        "+++ /dev/null", "@@ -1,2 +0,0 @@"))
    assert added(diff) == {"m/src/io/A.kt": {4, 5, 6, 12}, "m/test/io/A.kt": set(range(1, 10))}
    assert untested(diff, {"io/A.kt": {4: True, 5: False, 12: False, 20: False}}) == ({"m/src/io/A.kt": [5, 12]}, 3)
    assert untested("", {}) == ({}, 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", nargs="?", choices=["self-test"])
    parser.add_argument("--since", metavar="REV")
    parser.add_argument("--report-only", action="store_true")
    parser.add_argument("--write", action="store_true")
    args = parser.parse_args()
    if args.what:
        return self_test()
    if not args.report_only:
        measure()
    unit, whole = packages("unit"), packages("all")
    now = {package: [*unit[package], *whole[package]] for package in sorted(whole, key=lambda name: (name == "total", name))}
    table = ["| Package | Unit: lines | branches | All: lines | branches |", "|---|---|---|---|---|"]
    table += [f"| {package} | " + " | ".join(f"{one:.1f} %" for one in its) + " |" for package, its in now.items()]
    print("\n".join(table))
    problems = []
    if args.write:
        rows = [f"{package} | {', '.join(str(math.floor(n)) for n in its[:2])} | {', '.join(str(math.floor(n)) for n in its[2:])}\n" for package, its in now.items()]
        RECORD.write_text(HEAD.format(**SLACK) + "".join(rows))
    else:
        problems += judge(read(), now)
    if args.since:
        diff = subprocess.run(["git", "diff", "-U0", "--no-ext-diff", args.since, "--", *MODULES], cwd=ROOT, text=True, capture_output=True, check=True).stdout
        missed, count = untested(diff, lines("all"))
        bad = sum(map(len, missed.values()))
        print(f"\nOf {count} new lines with code, {bad} are not reached:" if bad else f"\nAll {count} new lines with code are reached.")
        for file, its in missed.items():
            print(f"  {file}: {', '.join(map(str, its))}")
        if count and 100 * (count - bad) < NEW_CODE * count:
            problems.append(f"{100 * (count - bad) / count:.0f} % of the new lines are reached, and {NEW_CODE} % have to be")
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write("\n".join([*table, "", *problems]) + "\n")
    sys.exit("\n" + "\n".join(problems) if problems else 0)


if __name__ == "__main__":
    main()
