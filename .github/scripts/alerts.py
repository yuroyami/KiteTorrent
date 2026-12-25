#!/usr/bin/env python3
"""Keeps docs/alerts.md true to the source.

    python3 .github/scripts/alerts.py          check, and say what is wrong
    python3 .github/scripts/alerts.py --write  write the table anew

Every alert in the core module has to be made somewhere in the session module, and a test has to force
it. Otherwise an application could wait for something that never comes.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MODELS = ROOT / "kitetorrent/src/io/github/yuroyami/kitetorrent/alert"
SESSION = ROOT / "kitetorrent-session"
TEST = SESSION / "test@jvmAndAndroid/io/github/yuroyami/kitetorrent/session/engine/AlertsTest.kt"
PAGE = ROOT / "docs/alerts.md"
BEGIN, END = "<!-- alerts.py begins here -->\n", "<!-- alerts.py ends here -->\n"

ALERT = re.compile(r"/\*\*((?:(?!\*/).)*?)\*/\n(?:public )?(?:data )?class (\w+Alert)\b(.*?)\n\}\n", re.S)


def without_comments(text: str) -> str:
    return re.sub(r"/\*.*?\*/|//[^\n]*", "", text, flags=re.S)


def without_strings(text: str) -> str:
    return re.sub(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"', '""', text)


def declared() -> set[str]:
    """Every class or object that is an alert, however it is written, and also if it has another as its base."""
    source = "\n".join(without_strings(without_comments(path.read_text())) for path in MODELS.glob("*.kt"))
    kinds = re.findall(r"(\babstract |\bsealed )?\b(?:class|object)\s+(\w+)((?:(?!\b(?:class|object)\s+\w).)*?)(?=\n\}|\n\n|\Z)", source, re.S)
    alerts, bases = set(), {"Alert"}
    while True:
        more = {
            (name, bool(is_abstract)) for is_abstract, name, body in kinds
            if (above := re.search(r"(?:^|\))\s*:\s*([^{]*)", body)) and bases & set(re.findall(r"(\w+)\(", above[1]))
        }
        if {name for name, _ in more} <= bases:
            return {name for name, is_abstract in more if not is_abstract}
        bases |= {name for name, _ in more}


def first_sentence(kdoc: str) -> str:
    text = " ".join(line.strip().removeprefix("*").strip() for line in kdoc.split("\n")).strip()
    text = re.sub(r"\[(\w+)\]", r"`\1`", text)
    return re.match(r".*?\.(?= |$)", text)[0]


def models() -> list[dict]:
    found = []
    for path in sorted(MODELS.glob("*.kt")):
        for kdoc, name, body in ALERT.findall(path.read_text()):
            category = re.search(r"val category: Int\s*get\(\) = ([^\n]+)", body)[1]
            base = re.search(r"\) : (\w+)\(\) \{|Alert : (\w+)\(\) \{", "class " + name + body)
            found.append({
                "name": name,
                "number": int(re.search(r"ALERT_TYPE: Int = (\d+)", body)[1]),
                "categories": re.findall(r"AlertCategory\.(\w+)", category),
                "about": (base[1] or base[2]).removesuffix("Alert").lower() or "engine",
                "when": first_sentence(kdoc),
            })
    return sorted(found, key=lambda alert: alert["name"])


def table(alerts: list[dict]) -> str:
    rows = ["| Alert | Number | Categories | About | When |", "|---|---|---|---|---|"]
    for alert in alerts:
        categories = ", ".join(f"`{name}`" for name in alert["categories"])
        rows.append(f"| `{alert['name']}` | {alert['number']} | {categories} | {alert['about']} | {alert['when']} |")
    return "\n".join(rows) + "\n"


def main() -> int:
    alerts = models()
    problems = []
    production = "".join(
        without_strings(without_comments(path.read_text()))
        for folder in SESSION.glob("src*") for path in sorted(folder.rglob("*.kt"))
    )
    for name in sorted(declared() ^ {alert["name"] for alert in alerts}):
        problems.append(f"{name} is not declared like the other alerts, so this script does not understand it")
    test = without_strings(without_comments(TEST.read_text()))
    for alert in alerts:
        name = alert["name"]
        if not re.search(rf"\b{name}\(", production):
            problems.append(f"nothing in the session module ever makes a {name}")
        if not re.search(rf"await<{name}>\(", test):
            problems.append(f"AlertsTest does not wait for a {name}")
        if not alert["when"].startswith("Posted when "):
            problems.append(f"the KDoc of {name} does not begin with when it is posted")
    if len({alert["number"] for alert in alerts}) != len(alerts):
        problems.append("two alerts have the same number")

    page = PAGE.read_text()
    before, rest = page.split(BEGIN)
    after = rest.split(END)[1]
    wanted = before + BEGIN + table(alerts) + END + after
    if "--write" in sys.argv[1:]:
        PAGE.write_text(wanted)
    elif wanted != page:
        problems.append("docs/alerts.md is out of date, run this with --write")
    for problem in problems:
        print(problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
