#!/usr/bin/env python3
"""Run a command, and keep what it proved.

  evidence.py NAME -- COMMAND...     run it, and write build/evidence/NAME
  evidence.py self-test

The folder gets what the command said, the reports that it wrote, and manifest.json with the commit, the command, the machine,
the times, how it ended, what each test class did, and the hash of each report. CI keeps the folder as an artifact
of the run, and a release keeps it for good. build/reports is written over by the next run and proves nothing.
"""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as XML

ROOT = Path(__file__).resolve().parents[2]
REPORTS = ROOT / "build/reports"


def git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, text=True, capture_output=True).stdout.strip()


def classes(files):
    """For each test class in the JUnit reports, how many tests ran, failed and were left out."""
    found = {}
    for file in files:
        if file.suffix != ".xml":
            continue
        for case in XML.parse(file).getroot().iter("testcase"):
            one = found.setdefault(case.get("classname"), {"tests": 0, "failed": 0, "skipped": 0})
            one["tests"] += 1
            one["failed"] += case.find("failure") is not None or case.find("error") is not None
            one["skipped"] += case.find("skipped") is not None
    return dict(sorted(found.items()))


def said(text):
    """The same from the output of tests that write no report: those for iOS name each one, those for JS only count."""
    found, now = {}, None
    for line in text.splitlines():
        line = re.sub(r"\x1b\[[\d;]*m", "", line).strip()
        if one := re.fullmatch(r"(Started|Completed) ((?:[a-z]\w*\.)+[A-Z]\w*)", line):
            now = one[2] if one[1] == "Started" else None
        elif now and (one := re.fullmatch(r"(Passed|Failed|Ignored|Skipped) \S.*", line)):
            its = found.setdefault(now, {"tests": 0, "failed": 0, "skipped": 0})
            its["tests"] += 1
            its["failed"] += one[1] == "Failed"
            its["skipped"] += one[1] in ("Ignored", "Skipped")
        elif one := re.fullmatch(r"(\d+) passed, (\d+) failed, (\d+) ignored", line):
            its = found.setdefault("all", {"tests": 0, "failed": 0, "skipped": 0})
            passed, failed, skipped = map(int, one.groups())
            its["tests"] += passed + failed + skipped
            its["failed"] += failed
            its["skipped"] += skipped
    return dict(sorted(found.items()))


def without_environment(text):
    """A JUnit report has every property of the machine in it, down to its paths and proxies. Nobody needs those."""
    return re.sub(r"<properties>.*?</properties>\s*", "", text, flags=re.S)


def collect(reports, since, out):
    """Copy what was written to [reports] since then, and return the copies."""
    copies = []
    for file in sorted(p for p in reports.rglob("*") if p.is_file() and p.stat().st_mtime >= since) if reports.is_dir() else []:
        copy = out / "reports" / file.relative_to(reports)
        copy.parent.mkdir(parents=True, exist_ok=True)
        if file.suffix == ".xml":
            copy.write_text(without_environment(file.read_text()))
        else:
            shutil.copyfile(file, copy)
        copies.append(copy)
    return copies


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def record(name, command):
    out = ROOT / "build/evidence" / name
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    began, since = now(), time.time() - 1
    with subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as running, (out / "log.txt").open("wb") as log:
        for line in running.stdout:
            sys.stdout.buffer.write(line)
            sys.stdout.flush()
            log.write(line)
    code = running.returncode
    copies = collect(REPORTS, since, out)
    tests = classes(copies) or said((out / "log.txt").read_text(errors="replace"))
    if code == 0 and not tests:
        code = 1
        print("it says that all is well, but not that any test has run")
    env = os.environ
    run = f"{env['GITHUB_SERVER_URL']}/{env['GITHUB_REPOSITORY']}/actions/runs/{env['GITHUB_RUN_ID']}/attempts/{env['GITHUB_RUN_ATTEMPT']}" if "GITHUB_RUN_ID" in env else None
    manifest = {
        "name": name, "commit": git("rev-parse", "HEAD"), "changed_files": len(git("status", "--porcelain").splitlines()), "command": command,
        "began": began, "ended": now(), "exit_code": code, "run": run,
        "machine": {
            "system": platform.platform(), "processor": platform.machine(), "processors": os.cpu_count(), "image": env.get("ImageVersion"),
            "toolchain": re.search(r"^kotlin_cli_version=(\S+)", (ROOT / "kotlin").read_text(), re.M)[1],
        },
        "tests": {what: sum(one[what] for one in tests.values()) for what in ("tests", "failed", "skipped")}, "classes": tests,
        "sha256": {copy.relative_to(out).as_posix(): hashlib.sha256(copy.read_bytes()).hexdigest() for copy in [out / "log.txt", *copies]},
    }
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"{name}: exit code {code}, {manifest['tests']}, see {out.relative_to(ROOT)}")
    if "GITHUB_STEP_SUMMARY" in env:
        with open(env["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write(f"`{' '.join(command)}` at {manifest['commit']}: exit code {code}, {manifest['tests']}\n")
    return code


def self_test():
    with tempfile.TemporaryDirectory() as folder:
        reports, out = Path(folder, "reports"), Path(folder, "out")
        (reports / "m").mkdir(parents=True)
        old, new = reports / "m/old.xml", reports / "m/new.xml"
        old.write_text("<testsuite><testcase classname='Old'/></testsuite>")
        os.utime(old, (1, 1))
        new.write_text("<testsuite><properties>\n<property name='x' value='secret'/></properties>"
                       "<testcase classname='A'/><testcase classname='A'><failure/></testcase><testcase classname='B'><skipped/></testcase></testsuite>")
        copies = collect(reports, 100, out)
        assert copies == [out / "reports/m/new.xml"] and "secret" not in copies[0].read_text()
        assert classes(copies) == {"A": {"tests": 2, "failed": 1, "skipped": 0}, "B": {"tests": 1, "failed": 0, "skipped": 1}}
        assert collect(Path(folder, "none"), 0, out) == []
        ios = "Started a.b.CTest\nStarted x\nPassed x\nStarted y\nFailed y\nCompleted a.b.CTest\nPassed nobody\n"
        assert said(ios) == {"a.b.CTest": {"tests": 2, "failed": 1, "skipped": 0}}
        assert said("\x1b[32m3 passed, 0 failed, 1 ignored\x1b[0m\n") == {"all": {"tests": 4, "failed": 0, "skipped": 1}}
        assert said("BUILD SUCCESSFUL") == {}


if __name__ == "__main__":
    if sys.argv[1:] == ["self-test"]:
        self_test()
    elif len(sys.argv) > 3 and sys.argv[2] == "--" and re.fullmatch(r"\w[\w.-]*", sys.argv[1]):
        sys.exit(record(sys.argv[1], sys.argv[3:]))
    else:
        sys.exit(__doc__)
