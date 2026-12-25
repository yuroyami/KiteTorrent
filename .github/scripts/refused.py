#!/usr/bin/env python3
"""Try to compile consumer/refused/*.kt, which uses the API in ways that must not compile.

Each line that has to be refused ends with `// error: ` and a part of what the compiler says about it.
This fails if such a line is accepted, or if the compiler finds an error anywhere else.
Run `./kotlin build -p jvm` first.
"""
from pathlib import Path
import re
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from api import ROOT  # noqa: E402
from compiler import compile_kotlin  # noqa: E402

MARK = re.compile(r"// error: (.+)$")


def main():
    problems = []
    for file in sorted((ROOT / "consumer/refused").glob("*.kt")):
        said = compile_kotlin([file])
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
