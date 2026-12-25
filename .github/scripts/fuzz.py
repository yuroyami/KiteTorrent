#!/usr/bin/env python3
"""Throw inputs at the parsers and state machines, guided by the code that each input reaches.

  fuzz.py                            every target, 20000 inputs each, always the same ones
  fuzz.py bdecode gzip               only these
  fuzz.py --seconds 600 --write      each for ten minutes, and keep the inputs that reached something new

The targets are in kitetorrent-session/test@jvm/.../fuzz, with what has to be true for each. An input that breaks
one is made as small as it gets, and printed as a line for testResources/fuzz/<target>.txt. Add it there with the
fix: the normal tests run all of those lines. Everything else that a run leaves behind is in build/fuzz.
"""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

from api import ROOT, java, library
from repeat import launch

MODULE = "kitetorrent-session"
CORPUS = ROOT / MODULE / "testResources/fuzz"
WORK = ROOT / "build/fuzz"
JAZZER = {
    "com/code-intelligence/jazzer/0.30.0/jazzer-0.30.0.jar": "8bdeac017bcd3d9473c9772fac62111c4df830188571def1d001a1b743a62b2f",
    "com/code-intelligence/jazzer-api/0.30.0/jazzer-api-0.30.0.jar": "d36a725cfedcb7f3590206866cc2836f84d12afccf7c98912f5c720e4d2208d7",
}
HEAP_MB = 512
MAX_BYTES = 4096  # of an input. What a parser does with more of the same is for the tests of its limits.
MAX_SECONDS = 10  # for one input
KEPT_BYTES = 30_000  # of each corpus file, so that nobody has to download megabytes of it
ENTRY = "io.github.yuroyami.kitetorrent.session.fuzz.Fuzzer"


def jazzer(classpath, target, folder, *options):
    """Run the fuzzer, and return its exit code and what it said."""
    env = {name: value for name, value in os.environ.items() if name not in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
    done = subprocess.run([
        str(java()), f"-Xmx{HEAP_MB}m", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED", "-XX:+EnableDynamicAgentLoading",
        f"-Dkitetorrent.fuzz={target}", "-cp", classpath, "com.code_intelligence.jazzer.Jazzer", f"--target_class={ENTRY}",
        "--instrumentation_includes=io.github.yuroyami.kitetorrent.**", "--custom_hook_includes=io.github.yuroyami.kitetorrent.**",
        "--instrumentation_excludes=io.github.yuroyami.kitetorrent.crypto.**",  # arithmetic that does the same for each input
        f"--reproducer_path={folder}", f"-artifact_prefix={folder}/", f"-max_len={MAX_BYTES}", f"-timeout={MAX_SECONDS}",
        f"-rss_limit_mb={HEAP_MB * 4}", *options], cwd=folder, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return done.returncode, done.stdout.decode(errors="replace")


def crashes(folder):
    return sorted(p for kind in ("crash-*", "timeout-*", "oom-*") for p in folder.glob(kind))


def fuzz(classpath, target, args):
    """Run one target, and return what came of it."""
    folder, seeds, corpus = WORK / target, WORK / "seeds" / target, WORK / target / "corpus"
    shutil.rmtree(folder, ignore_errors=True)
    corpus.mkdir(parents=True)
    budget = [f"-max_total_time={args.seconds}"] if args.seconds else [f"-runs={args.runs}", "-seed=1"]
    code, said = jazzer(classpath, target, folder, *budget, str(corpus), str(seeds))
    (folder / "log.txt").write_text(said)
    numbers = [(int(m[1]), int(m[2]), int(m[3])) for m in re.finditer(r"^#(\d+)\s.*?cov: (\d+).*? corp: (\d+)/", said, re.M)]
    result = {
        "target": target, "runs": numbers[-1][0] if numbers else 0, "covered_before": numbers[0][1] if numbers else 0,
        "covered": numbers[-1][1] if numbers else 0, "seeds": len(list(seeds.iterdir())), "corpus": numbers[-1][2] if numbers else 0, "failures": [],
    }
    for found in crashes(folder):
        small = folder / "small"
        small.mkdir(exist_ok=True)
        if found.name.startswith("crash"):
            jazzer(classpath, target, small, "-minimize_crash=1", "-runs=20000", "-max_total_time=60", str(found))
        best = min([found, *crashes(small)], key=lambda p: p.stat().st_size)
        result["failures"].append(base64.b64encode(best.read_bytes()).decode())
    if code and not result["failures"]:
        result["failures"].append("it ended without an input, see its log")
    if args.write and not result["failures"]:
        least = folder / "least"
        least.mkdir()
        code, said = jazzer(classpath, target, folder, "-merge=1", str(least), str(seeds), str(corpus))
        if code:
            result["failures"].append("cannot merge the corpus:\n" + said[-2000:])
        else:
            result["kept"] = keep(target, [p.read_bytes() for p in least.iterdir()], [p.read_bytes() for p in seeds.iterdir()])
    return result


def keep(target, inputs, seeds):
    """Add the smallest of [inputs] to the file of [target]. What is there stays: it may be there for a reason."""
    file = CORPUS / f"{target}.txt"
    text = file.read_text() if file.exists() else ""
    known, count = {base64.b64encode(one).decode() for one in seeds}, 0
    for one in sorted({base64.b64encode(one).decode() for one in inputs if one} - known, key=lambda line: (len(line), line)):
        if len(text) + len(one) >= KEPT_BYTES:
            break
        text, count = f"{text}{one}\n", count + 1
    CORPUS.mkdir(exist_ok=True)
    file.write_text(text)
    return count


def table(results):
    rows = ["| Target | Inputs run | Code points reached, by the seeds and at the end | Inputs in the corpus, before and after | Result |", "|---|---|---|---|---|"]
    for one in results:
        rows.append(f"| {one['target']} | {one['runs']} | {one['covered_before']} → {one['covered']} | {one['seeds']} → {one['corpus']} | "
                    f"{'**fails**' if one['failures'] else 'fine'} |")
    return "\n".join(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("targets", nargs="*")
    budget = parser.add_mutually_exclusive_group()
    budget.add_argument("--runs", type=int, default=20_000)
    budget.add_argument("--seconds", type=int, help="for each target, with other inputs each time")
    parser.add_argument("--jobs", type=int, default=max(1, (os.cpu_count() or 2) // 2))
    parser.add_argument("--write", action="store_true", help="keep what reached something new in testResources/fuzz")
    args = parser.parse_args()
    classpath, _ = launch(MODULE)
    shutil.rmtree(WORK / "seeds", ignore_errors=True)
    subprocess.run([str(java()), "-cp", classpath, ENTRY, str(WORK / "seeds")], check=True)
    known = sorted(p.name for p in (WORK / "seeds").iterdir())
    if set(args.targets) - set(known):
        sys.exit(f"the targets are {', '.join(known)}")
    classpath = os.pathsep.join([*(str(library(*one)) for one in JAZZER.items()), classpath])
    with ThreadPoolExecutor(args.jobs) as pool:
        results = list(pool.map(lambda target: fuzz(classpath, target, args), args.targets or known))
    (WORK / "results.json").write_text(json.dumps(results, indent=2) + "\n")
    print(table(results))
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write(table(results) + "\n")
    bad = [one for one in results if one["failures"]]
    for one in bad:
        log = WORK / one["target"] / "log.txt"
        reason = re.search(r"^== Java Exception: (?:.*\n){1,12}", log.read_text(), re.M)
        print(f"\n{one['target']} fails with\n  " + "\n  ".join(one["failures"]) + "\n" + (reason[0] if reason else log.read_text()[-2000:]))
    sys.exit(bool(bad))


if __name__ == "__main__":
    main()
