#!/usr/bin/env python3
"""Run the benchmarks, and compare the result with an earlier one. See benchmark/README.md.

    benchmark.py run --out new.json [--target jvm] [--target node] [--target android] [--target ios] [--sizes] [--filter picker] [--ms 1000] [--rounds 3]
    benchmark.py compare benchmark/baselines/<file>.json new.json [--partial]
    benchmark.py self-test

The target android needs a device or an emulator that adb sees, or --emulator LEVEL to start one. ios needs a Mac, and runs in
the newest simulator. Both run the benchmarks of the core, and cannot count what is allocated.
"""
import argparse
import contextlib
import copy
import gzip
import json
import os
from pathlib import Path
import platform
import shlex
import shutil
import statistics
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / ".github/scripts/web-tests"))

# How much worse a result may be before the comparison fails.
ALLOCATED = 1.10  # allocation is the same on every machine, but for what other threads do meanwhile
ALLOCATED_SLACK = 32  # bytes
TIME = 1.35  # and only if the samples of both runs do not overlap
# The 99th percentile, for what others have to wait for, and only if no round of the one run is like
# any round of the other. Anywhere else it tells more about the compiler and the garbage collector.
TAIL = 2.0
WAITS = ("session/lock-wait/",)
SIZE = 1.05
PACKAGE = "io.github.yuroyami.kitetorrent.benchmark"
CORE_ONLY = f"{PACKAGE}.CoreOnly"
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
    entries = [p for p in (ROOT / "build/artifacts/CompiledWebArtifact").glob("benchmark-js*/kotlin-output/benchmark-js.mjs")]
    if not entries:
        raise RuntimeError("the linked program is not where it was expected")
    entry = max(entries, key=lambda p: p.stat().st_mtime)
    result = subprocess.run([web.node(), str(entry)], cwd=ROOT, text=True, check=True, stdout=subprocess.PIPE, env=env)
    version = subprocess.run([web.node(), "--version"], text=True, capture_output=True).stdout.strip()
    return {"environment": {"runtime": f"node {version}", "os": platform.system(), "arch": platform.machine(),
                            "cpu": cpu(), "cores": str(os.cpu_count())},
            "results": results(result.stdout)}


def results(said):
    return [json.loads(line) for line in said.splitlines() if line.startswith("{")]


def pack_android(directory):
    """The benchmarks of the core as code for Android, on the device that adb sees."""
    import compiler
    import device
    kotlin("build", "-m", "benchmark-core", "-p", "jvm")
    kotlin("build", "-m", "kitetorrent", "-p", "android")
    compiled = ROOT / "build/artifacts/CompiledJvmArtifact"
    classes = [one for name in ("benchmark-corejvm", "kitetorrentandroiddebug") for one in sorted((compiled / name / "kotlin-output").rglob("*.class"))]
    version = compiler.kotlin_version()
    stdlib = compiler.repository(f"org/jetbrains/kotlin/kotlin-stdlib/{version}/kotlin-stdlib-{version}.jar")
    level = int(device.adb("shell", "getprop", "ro.build.version.sdk"))
    jar = directory / "benchmarks.jar"
    device.r8("D8", device.newest("platforms", "android-*") / "android.jar", jar, os.environ, str(min(level, 35)), [*classes, stdlib], mode="--release")
    device.adb("push", jar, "/data/local/tmp/kitetorrent-benchmarks.jar")


def run_android(env):
    import device
    settings = " ".join(f"{name}={shlex.quote(env[name])}" for name in ("KITE_MS", "KITE_FILTER"))
    said = device.adb("shell", f"{settings} CLASSPATH=/data/local/tmp/kitetorrent-benchmarks.jar app_process /system/bin {CORE_ONLY}; echo ended with $?")
    # adb only says it itself from Android 7 on
    said, _, code = said.rpartition("ended with ")
    if code.strip() != "0":
        sys.exit(f"the benchmarks ended with {code.strip()}:\n{said[-2000:]}")

    def property_(name):
        return device.adb("shell", "getprop", name).strip()
    return {"environment": {"runtime": f"Android {property_('ro.build.version.release')}, API level {property_('ro.build.version.sdk')}", "os": "Android",
                            "arch": property_("ro.product.cpu.abi"), "cpu": f"{property_('ro.product.model')} on {cpu()}",
                            "cores": device.adb("shell", "grep", "-c", "^processor", "/proc/cpuinfo").strip()},
            "results": results(said)}


def link_ios(directory):
    """A program with the benchmarks of the core, optimized as a release is. The toolchain would only make one for the tests, which is not."""
    import apple_frameworks as apple
    kotlin("build", "-m", "benchmark-core", "-p", "iosSimulatorArm64")
    libraries = [arg for klib in apple.dependency_klibs("benchmark-core", "iosSimulatorArm64").values() for arg in ("-library", klib)]
    program = directory / "benchmarks"
    apple.run(apple.konanc(apple.kotlin_version()), "-produce", "program", "-target", "ios_simulator_arm64", "-opt", "-e", f"{PACKAGE}.coreOnly", "-o", program,
              f"-Xinclude={apple.module_klib('benchmark-core', 'iosSimulatorArm64')}", *libraries)
    return program.with_suffix(".kexe")


def run_ios(env, program, phone):
    said = subprocess.run(["xcrun", "simctl", "spawn", phone, str(program)], text=True, check=True, stdout=subprocess.PIPE,
                          env={**env, **{f"SIMCTL_CHILD_{name}": env[name] for name in ("KITE_MS", "KITE_FILTER")}}).stdout
    chip = subprocess.run(["sysctl", "-n", "machdep.cpu.brand_string"], text=True, capture_output=True).stdout.strip()
    runtime = subprocess.run(["xcrun", "simctl", "getenv", phone, "SIMULATOR_RUNTIME_VERSION"], text=True, capture_output=True).stdout.strip()
    return {"environment": {"runtime": f"iOS {runtime} simulator", "os": "iOS", "arch": "arm64", "cpu": chip, "cores": str(os.cpu_count())}, "results": results(said)}


@contextlib.contextmanager
def runner(target, env, directory, emulator):
    """What runs the benchmarks of [target] once."""
    if target == "jvm":
        yield lambda: run_jvm(env, directory)
    elif target == "node":
        yield lambda: run_node(env)
    elif target == "android":
        import device
        with device.emulator(emulator) if emulator else contextlib.nullcontext():
            pack_android(directory)
            yield lambda: run_android(env)
    else:
        import ios_sample
        program, phone = link_ios(directory), ios_sample.device()
        yield lambda: run_ios(env, program, phone)


def cpu():
    try:
        return next(line.split(": ", 1)[1] for line in Path("/proc/cpuinfo").read_text().splitlines() if "model name" in line)
    except (OSError, StopIteration, IndexError):
        return platform.processor() or "unknown"


def link_js():
    """Link the program of today. What an earlier one left behind must not count."""
    for old in (ROOT / "build/artifacts/CompiledWebArtifact").glob("benchmark-js*"):
        shutil.rmtree(old)
    kotlin("task", ":benchmark-js:linkJs")


def merge(rounds):
    """
    One result out of those of several processes. What a runtime makes of the code differs from one
    process to the next, and by more than the samples in one process tell. So the range is the one of
    all rounds.
    """
    names = [r["name"] for r in rounds[0]["results"]]
    for one in rounds[1:]:
        if [r["name"] for r in one["results"]] != names:
            raise RuntimeError("the rounds did not run the same benchmarks")
    results = []
    for same in zip(*(one["results"] for one in rounds)):
        def middle(key):
            values = [r[key] for r in same if r[key] is not None]
            return round(statistics.median(values), 1) if values else None
        tails = [r["p99"] for r in same]
        results.append({**same[0], "median": middle("median"), "low": min(r["low"] for r in same), "high": max(r["high"] for r in same),
                        "p99": middle("p99"), "p99Low": min(tails), "p99High": max(tails), "max": max(r["max"] for r in same),
                        "samples": sum(r["samples"] for r in same), "allocated": middle("allocated")})
    return {"environment": rounds[0]["environment"], "rounds": len(rounds), "results": results}


def sizes():
    """The size of what we publish, for those platforms that can be built here."""
    kotlin("build", "-m", "kitetorrent", "-m", "kitetorrent-session", "-p", "jvm")
    found = {}
    for module in ("kitetorrent", "kitetorrent-session"):
        jars = [p for p in (ROOT / f"build/tasks/_{module}_jarJvm").glob("*.jar")]
        for jar in jars:
            found[f"{module}/jvm.jar"] = jar.stat().st_size
        # from apple_frameworks.py --build-type release
        for framework in (ROOT / module / "build/bin").glob("*/releaseFramework/*.framework"):
            found[f"{module}/{framework.parents[1].name}.framework"] = (framework / framework.stem).stat().st_size
    for program in (ROOT / "build/artifacts/CompiledWebArtifact").glob("benchmark-js*/kotlin-output"):
        # only what an application uses ends up in there, so this is what the benchmarks need of the core
        data = b"".join(p.read_bytes() for p in sorted((program / "kotlin_io_github_yuroyami_kitetorrent").rglob("*.mjs")))
        found["kitetorrent/js"] = len(data)
        found["kitetorrent/js.gz"] = len(gzip.compress(data, 9, mtime=0))
    return found


def do_run(args):
    if args.rounds < 1:
        raise SystemExit("there has to be a round")
    env = {**os.environ, "KITE_MS": str(args.ms), "KITE_FILTER": args.filter}
    report = {"schema": 1, "commit": git("rev-parse", "HEAD"), "changed": bool(git("status", "--porcelain")), "runs": {}, "sizes": {}}
    if report["changed"]:
        print("note: there are changes that are not committed, so this cannot be a baseline")
    targets = args.target or ["jvm"]
    if "node" in targets or args.sizes:
        link_js()
    with tempfile.TemporaryDirectory() as directory:
        for target in targets:
            with runner(target, env, Path(directory), args.emulator) as once:
                rounds = [once() for _ in range(args.rounds)]
            if not rounds[0]["results"]:
                raise RuntimeError(f"no benchmark of {target} ran")
            report["runs"][target] = merge(rounds)
    if args.sizes:
        report["sizes"] = sizes()
    Path(args.out).write_text(json.dumps(report, indent=1) + "\n")
    print(f"wrote {args.out}")


SAME = ("runtime", "os", "arch", "cpu", "cores", "maxHeapMiB")


def compare(old, new, out=print, partial=False):
    """
    Print what changed. The result is the number of regressions. What is missing in the new report is
    one as well, or else a benchmark that no longer runs would never be noticed. [partial] is for a
    report that was made of only some of them.
    """
    bad = 0

    def report(kind, name, before, after, regression):
        nonlocal bad
        bad += regression
        out(f"{'WORSE ' if regression else 'better'} {kind:9} {name:55} {before:>14,.0f} -> {after:>14,.0f}  ({after / before if before else 0:.2f}x)")

    def gone(what):
        nonlocal bad
        if partial:
            return
        bad += 1
        out(f"GONE   {what}")

    if not old["runs"]:
        raise SystemExit("the old report has no results")
    if not old["runs"].keys() & new["runs"].keys():
        raise SystemExit("the two reports have no target in common")
    for which, one in (("old", old), ("new", new)):
        if one.get("changed"):
            out(f"note: the {which} report is of a source tree with changes that were not committed")
    for target in sorted(old["runs"].keys() - new["runs"].keys()):
        gone(f"all of {target}")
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
            if o["allocated"] is not None and r["allocated"] is None:
                gone(f"the allocation of {r['name']}")
            elif o["allocated"] is not None:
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
                if r["name"].startswith(WAITS) and "p99Low" in o and "p99Low" in r:
                    if r["p99"] > o["p99"] * TAIL and r["p99Low"] > o["p99High"]:
                        report("p99", r["name"], o["p99"], r["p99"], True)
                    elif o["p99"] > r["p99"] * TAIL and o["p99Low"] > r["p99High"]:
                        report("p99", r["name"], o["p99"], r["p99"], False)
        for name in sorted(before.keys() - {r["name"] for r in b["results"]}):
            gone(f"{target} {name}")
    for name in sorted(old["sizes"].keys() - new["sizes"].keys()):
        # a framework can only be built on a Mac
        if name.endswith(".framework") and not any(n.endswith(".framework") for n in new["sizes"]):
            out(f"note: {name} was not built")
        else:
            gone(name)
    for name in sorted(old["sizes"].keys() & new["sizes"].keys()):
        if new["sizes"][name] > old["sizes"][name] * SIZE:
            report("size", name, old["sizes"][name], new["sizes"][name], True)
        elif old["sizes"][name] > new["sizes"][name] * SIZE:
            report("size", name, old["sizes"][name], new["sizes"][name], False)
    out(f"{bad} regressions")
    return bad


def self_test():
    """A comparison that never fails is worth nothing, so make things worse on purpose."""
    result = {"name": "x", "median": 100.0, "low": 95.0, "high": 105.0, "p99": 120.0, "p99Low": 110.0, "p99High": 130.0, "max": 200.0,
              "samples": 9, "allocated": 10_000.0}
    result["name"] = WAITS[0] + "x"
    old = {"runs": {"jvm": {"environment": {"cpu": "a"}, "results": [{**result}, {**result, "name": "y"}]},
                    "node": {"environment": {"cpu": "a"}, "results": [{**result}]}}, "sizes": {"a.jar": 1000, "ios/a.framework": 5}}

    def changed(size=1000, cpu="a", **values):
        new = copy.deepcopy(old)
        new["runs"]["jvm"]["results"][0].update(values)
        new["runs"]["jvm"]["environment"]["cpu"] = cpu
        new["sizes"]["a.jar"] = size
        return compare(old, new, out=lambda _: None)

    def without(partial=False, **parts):
        new = copy.deepcopy(old)
        if "target" in parts:
            del new["runs"][parts["target"]]
        if "benchmark" in parts:
            new["runs"]["jvm"]["results"] = [r for r in new["runs"]["jvm"]["results"] if r["name"] != parts["benchmark"]]
        if "size" in parts:
            del new["sizes"][parts["size"]]
        return compare(old, new, out=lambda _: None, partial=partial)

    def refuses(a, b):
        try:
            compare(a, b, out=lambda _: None)
        except SystemExit:
            return True
        return False

    empty = {"runs": {}, "sizes": {}}
    other = {"runs": {"jvm": {"environment": {}, "results": [{**result, "name": "z"}]}}, "sizes": {}}
    rounds = [{"environment": {}, "results": [{**result, "median": m, "low": m - 1, "high": m + 1, "p99": m * 2}]} for m in (100.0, 160.0, 120.0)]
    merged = merge([{**r, "results": [{k: v for k, v in x.items() if k not in ("p99Low", "p99High")} for x in r["results"]]} for r in rounds])["results"][0]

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
        "a small operation allocates more": compare({**old, "runs": {"jvm": {"environment": {}, "results": [{**result, "allocated": 48.0}]}}},
                                                    {**old, "runs": {"jvm": {"environment": {}, "results": [{**result, "allocated": 96.0}]}}},
                                                    out=lambda _: None) == 1,
        "the worst cases are slower": changed(p99=300.0, p99Low=280.0, p99High=320.0) == 1,
        "the worst cases vary": changed(p99=300.0, p99Low=100.0, p99High=500.0) == 0,
        "allocation is not measured any more": changed(allocated=None) == 1,
        "a target is missing": without(target="node") == 1,
        "a benchmark is missing": without(benchmark="y") == 1,
        "an artifact is missing": without(size="a.jar") == 1,
        "a framework is missing where there is no Mac": without(size="ios/a.framework") == 0,
        "only a part was run": without(partial=True, target="node", benchmark="y", size="a.jar") == 0,
        "an empty report": refuses(old, empty) and refuses(empty, old),
        "nothing in common": refuses(old, other),
        "rounds make one result": (merged["median"], merged["low"], merged["high"], merged["p99Low"], merged["p99High"]) == (120.0, 99.0, 161.0, 200.0, 320.0),
    }
    for name, passed in checks.items():
        print(f"{'ok    ' if passed else 'FAILED'} {name}")
    return 0 if all(checks.values()) else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument("--out", required=True)
    run.add_argument("--target", action="append", choices=["jvm", "node", "android", "ios"])
    run.add_argument("--emulator", metavar="LEVEL", help="the API level of the emulator to start for android, such as 37.2")
    run.add_argument("--filter", default="")
    run.add_argument("--ms", type=int, default=1000)
    run.add_argument("--rounds", type=int, default=3, help="how many processes to run one after the other")
    run.add_argument("--sizes", action="store_true")
    both = commands.add_parser("compare")
    both.add_argument("old")
    both.add_argument("new")
    both.add_argument("--partial", action="store_true", help="the new report has only some of the benchmarks")
    commands.add_parser("self-test")
    args = parser.parse_args()
    if args.command == "run":
        do_run(args)
    elif args.command == "compare":
        old, new = (json.loads(Path(p).read_text()) for p in (args.old, args.new))
        sys.exit(1 if compare(old, new, partial=args.partial) else 0)
    else:
        sys.exit(self_test())


if __name__ == "__main__":
    main()
