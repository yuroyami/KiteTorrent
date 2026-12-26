#!/usr/bin/env python3
"""Ask OSV (https://osv.dev) for known vulnerabilities in what dependencies.sha256 and docs/requirements.txt name.

It fails on each one, unless ACCEPTED has a reason why it does not matter here. Only names and versions are sent.
"""
import json
from pathlib import Path
import re
import sys
import urllib.request

import dependencies

ROOT = Path(__file__).resolve().parents[2]
ACCEPTED = {  # "GHSA-...": "why it does not matter here"
    "GHSA-6fmv-xxpf-w3cw": "plexus-utils unpacks archives into other folders. Only kar-publish has it, for the XML of Maven, and nothing there unpacks with it.",
}


def versions():
    for name in dependencies.read():
        parts = name.split("/")
        if len(parts) > 3:
            yield "Maven", f"{'.'.join(parts[:-3])}:{parts[-3]}", parts[-2]
    for name, version in re.findall(r"(?m)^([\w.-]+)==([\w.]+)", (ROOT / "docs/requirements.txt").read_text()):
        yield "PyPI", name, version


def main():
    asked = sorted(set(versions()))
    body = json.dumps({"queries": [{"package": {"ecosystem": kind, "name": name}, "version": version} for kind, name, version in asked]})
    request = urllib.request.Request("https://api.osv.dev/v1/querybatch", body.encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as answer:
        results = json.load(answer)["results"]
    if len(results) != len(asked):
        sys.exit(f"asked for {len(asked)} and got {len(results)} answers")
    problems = [f"{name} {version}: https://osv.dev/{one['id']}" for (_, name, version), its in zip(asked, results)
                for one in its.get("vulns", []) if one["id"] not in ACCEPTED]
    if problems:
        sys.exit("\n".join(problems))
    print(f"nothing is known about {len(asked)} packages")


if __name__ == "__main__":
    main()
