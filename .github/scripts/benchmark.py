#!/usr/bin/env python3
"""Run the benchmarks, and compare the result with an earlier one. See benchmark/README.md.

    benchmark.py run --out new.json [--target jvm] [--target node] [--sizes] [--filter picker] [--ms 1000]
    benchmark.py compare benchmark/baselines/<file>.json new.json
    benchmark.py self-test
"""
import argparse
import copy
import gzip
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / ".github/scripts/web-tests"))

# How much worse a result may be before the comparison fails.
ALLOCATED = 1.10  # allocation is the same on every machine, but for what other threads do meanwhile
ALLOCATED_SLACK = 256  # bytes
TIME = 1.35  # and only if the samples of both runs do not overlap
SIZE = 1.05
# These run on many threads, and what they allocate depends on who gets to run when.
LOOSE = ("swarm/", "transport/", "session/download/", "http/")
LOOSE_ALLOCATED = 1.5


def kotlin(*args, env=None):
    subprocess.run([str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), *args], cwd=ROOT, check=True, env=env,
                   stdin=subprocess.DEVNULL)


def git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, text=True, capture_output=True).stdout.strip()


def run_jvm(env, directory):
    out = directory / "jvm.json"
    kotlin("run", "-m", "benchmark-jvm", env={**env, "KITE_OUT": str(out)})
    return json.loads(out.read_text())


def run_node(env):
    import run as web
    kotlin("task", ":benchmark-js:linkJs")
    entries = [p for p in (ROOT / "build/artifacts/CompiledWebArtifact").glob("benchmark-js*/kotlin-output/benchmark-js.mjs")]
    if not entries:
        raise RuntimeError("the linked program is not where it was expected")
    entry = max(entries, key=lambda p: p.stat().st_mtime)
    result = subprocess.run([web.node(), str(entry)], cwd=ROOT, text=True, check=True, stdout=subprocess.PIPE, env=env)
    lines = [line for line in result.stdout.splitlines() if line.startswith("{")]
    version = subprocess.run([web.node(), "--version"], text=True, capture_output=True).stdout.strip()
    return {"environment": {"runtime": f"node {version}", "os": platform.system(), "arch": platform.machine()},
            "results": [json.loads(line) for line in lines]}


def sizes():
    """The size of what we publish, for those platforms that can be built here."""
    kotlin("build", "-m", "kitetorrent", "-m", "kitetorrent-session", "-p", "jvm")
    found = {}
    for module in ("kitetorrent", "kitetorrent-session"):
        jars = [p for p in (ROOT / f"build/tasks/_{module}_jarJvm").glob("*.jar")]
        for jar in jars:
            found[f"{module}/jvm.jar"] = jar.stat().st_size
        for framework in ROOT.glob(f"build/apple/**/{module}*.framework"):
            binary = framework / framework.stem
            if binary.exists():
                found[f"{module}/{framework.parent.name}.framework"] = binary.stat().st_size
    for program in (ROOT / "build/artifacts/CompiledWebArtifact").glob("benchmark-js*/kotlin-output"):
        # only what an application uses ends up in there, so this is what the benchmarks need of the core
        data = b"".join(p.read_bytes() for p in sorted((program / "kotlin_io_github_yuroyami_kitetorrent").rglob("*.mjs")))
        found["kitetorrent/js"] = len(data)
        found["kitetorrent/js.gz"] = len(gzip.compress(data, 9, mtime=0))
    return found


def do_run(args):
    env = {**os.environ, "KITE_MS": str(args.ms), "KITE_FILTER": args.filter}
    report = {"schema": 1, "commit": git("rev-parse", "HEAD"), "changed": bool(git("status", "--porcelain")), "runs": {}, "sizes": {}}
    with tempfile.TemporaryDirectory() as directory:
        for target in args.target or ["jvm"]:
            one = run_jvm(env, Path(directory)) if target == "jvm" else run_node(env)
            one.pop("schema", None)
            if not one["results"]:
                raise RuntimeError(f"no benchmark of {target} ran")
            report["runs"][target] = one
    if args.sizes:
        report["sizes"] = sizes()
    Path(args.out).write_text(json.dumps(report, indent=1) + "\n")
    print(f"wrote {args.out}")


SAME = ("runtime", "os", "arch", "cpu", "cores", "maxHeapMiB")


def compare(old, new, out=print):
    """Print what changed. The result is the number of regressions."""
    bad = 0

    def report(kind, name, before, after, regression):
        nonlocal bad
        bad += regression
        out(f"{'WORSE ' if regression else 'better'} {kind:9} {name:55} {before:>14,.0f} -> {after:>14,.0f}  ({after / before if before else 0:.2f}x)")

    for target in sorted(old["runs"].keys() & new["runs"].keys()):
        a, b = old["runs"][target], new["runs"][target]
        different = [k for k in SAME if a["environment"].get(k) != b["environment"].get(k)]
        if different:
            out(f"note: {target} ran in another environment ({', '.join(different)}), so times are not compared")
        before = {r["name"]: r for r in a["results"]}
        if not before.keys() & {r["name"] for r in b["results"]}:
            raise SystemExit(f"{target}: the two reports have nothing in common")
        for r in b["results"]:
            o = before.get(r["name"])
            if o is None:
                continue
            if o["allocated"] is not None and r["allocated"] is not None:
                limit = LOOSE_ALLOCATED if r["name"].startswith(LOOSE) else ALLOCATED
                if r["allocated"] > o["allocated"] * limit + ALLOCATED_SLACK:
                    report("allocated", r["name"], o["allocated"], r["allocated"], True)
                elif o["allocated"] > r["allocated"] * limit + ALLOCATED_SLACK:
                    report("allocated", r["name"], o["allocated"], r["allocated"], False)
            if not different:
                if r["median"] > o["median"] * TIME and r["low"] > o["high"]:
                    report("time", r["name"], o["median"], r["median"], True)
                elif o["median"] > r["median"] * TIME and o["low"] > r["high"]:
                    report("time", r["name"], o["median"], r["median"], False)
        missing = before.keys() - {r["name"] for r in b["results"]}
        if missing:
            out(f"note: {len(missing)} benchmarks of {target} did not run")
    for name in sorted(old["sizes"].keys() & new["sizes"].keys()):
        if new["sizes"][name] > old["sizes"][name] * SIZE:
            report("size", name, old["sizes"][name], new["sizes"][name], True)
        elif old["sizes"][name] > new["sizes"][name] * SIZE:
            report("size", name, old["sizes"][name], new["sizes"][name], False)
    out(f"{bad} regressions")
    return bad


def self_test():
    """A comparison that never fails is worth nothing, so make things worse on purpose."""
    result = {"name": "x", "median": 100.0, "low": 95.0, "high": 105.0, "p99": 120.0, "max": 200.0, "samples": 9, "allocated": 10_000.0}
    old = {"runs": {"jvm": {"environment": {"cpu": "a"}, "results": [result]}}, "sizes": {"a.jar": 1000}}

    def changed(size=1000, cpu="a", **values):
        new = copy.deepcopy(old)
        new["runs"]["jvm"]["results"][0].update(values)
        new["runs"]["jvm"]["environment"]["cpu"] = cpu
        new["sizes"]["a.jar"] = size
        return compare(old, new, out=lambda _: None)

    slow = dict(median=200.0, low=190.0, high=210.0)
    checks = {
        "nothing changed": changed() == 0,
        "twice as slow": changed(**slow) == 1,
        "slow, but it may be noise": changed(median=200.0, low=100.0, high=300.0) == 0,
        "slow on another machine": changed(cpu="b", **slow) == 0,
        "allocates more": changed(allocated=12_000.0) == 1,
        "allocates more on another machine": changed(cpu="b", allocated=12_000.0) == 1,
        "faster and smaller": changed(size=500, median=50.0, low=45.0, high=55.0, allocated=1.0) == 0,
        "larger": changed(size=1100) == 1,
    }
    for name, passed in checks.items():
        print(f"{'ok    ' if passed else 'FAILED'} {name}")
    return 0 if all(checks.values()) else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument("--out", required=True)
    run.add_argument("--target", action="append", choices=["jvm", "node"])
    run.add_argument("--filter", default="")
    run.add_argument("--ms", type=int, default=1000)
    run.add_argument("--sizes", action="store_true")
    both = commands.add_parser("compare")
    both.add_argument("old")
    both.add_argument("new")
    commands.add_parser("self-test")
    args = parser.parse_args()
    if args.command == "run":
        do_run(args)
    elif args.command == "compare":
        sys.exit(1 if compare(json.loads(Path(args.old).read_text()), json.loads(Path(args.new).read_text())) else 0)
    else:
        sys.exit(self_test())


if __name__ == "__main__":
    main()
