#!/usr/bin/env python3
"""Try to compile consumer/refused/*.kt, which uses the API in ways that must not compile.

Each line that has to be refused ends with `// error: ` and a part of what the compiler says about it.
This fails if such a line is accepted, or if the compiler finds an error anywhere else.
Run `./kotlin build -p jvm` first.
"""
from pathlib import Path
import os
import re
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from api import CACHE, MODULES, ROOT, java, task  # noqa: E402

MARK = re.compile(r"// error: (.+)$")


def repository(pattern):
    """The newest jar in the cache of the toolchain that matches."""
    found = sorted((CACHE / ".m2.cache").glob(pattern), key=lambda p: p.stat().st_mtime)
    return found[-1] if found else sys.exit(f"no {pattern} in {CACHE}, run ./kotlin build first")


def main():
    version = re.search(r"kotlin:\n\s+version: (\S+)", (ROOT / "kitetorrent/module.yaml").read_text())[1]
    kotlin = "org/jetbrains/kotlin"
    compiler = [repository(f"{kotlin}/{name}/{version}/{name}-{version}.jar") for name in ("kotlin-compiler-embeddable", "kotlin-stdlib")]
    compiler += [repository(f"{kotlin}/kotlin-reflect/*/kotlin-reflect-*[0-9].jar"),
                 repository("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/*/kotlinx-coroutines-core-jvm-*.jar")]
    library = [task(m, "jarJvm") / f"{m}-jvm.jar" for m in MODULES] + [compiler[1], compiler[3]]
    problems = []
    for file in sorted((ROOT / "consumer/refused").glob("*.kt")):
        with tempfile.TemporaryDirectory() as out:
            said = subprocess.run(
                [str(java()), "-cp", os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                 "-no-stdlib", "-no-reflect", "-cp", os.pathsep.join(map(str, library)), "-d", out, str(file)],
                text=True, capture_output=True).stderr
        errors = {}
        for line, text in re.findall(re.escape(file.name) + r":(\d+):\d+: error: (.*)", said):
            errors.setdefault(int(line), []).append(text)
        if not errors:
            problems.append(f"{file.name} compiles, or the compiler did not run:\n{said[-2000:]}")
            continue
        for number, line in enumerate(file.read_text().splitlines(), 1):
            expected, found = MARK.search(line), errors.get(number, [])
            if expected and not any(expected[1].lower() in one.lower() for one in found):
                problems.append(f"{file.name}:{number}: expected '{expected[1]}', but the compiler says {found or 'nothing'}")
            if found and not expected:
                problems.append(f"{file.name}:{number}: {found}")
    if problems:
        sys.exit("\n".join(problems))


if __name__ == "__main__":
    main()
