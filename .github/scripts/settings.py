#!/usr/bin/env python3
"""Keeps docs/settings.md, the KDoc of the settings and EngineSettings.kt true to each other.

    python3 .github/scripts/settings.py          check, and say what is wrong
    python3 .github/scripts/settings.py --write  write the page anew

A setting that the engine supports has to be read somewhere in the session module, and a test with
@Proves has to show that it changes something. Every other one says in its KDoc that it is not used, and
is in the list of those on the page. So a new one cannot be forgotten.
"""
import re
import sys
from pathlib import Path

from alerts import without_comments, without_strings

ROOT = Path(__file__).resolve().parents[2]
SETTINGS = ROOT / "kitetorrent/src/io/github/yuroyami/kitetorrent/settings"
SESSION = ROOT / "kitetorrent-session"
SUPPORT = SESSION / "src/io/github/yuroyami/kitetorrent/session/engine/EngineSettings.kt"
PAGE = ROOT / "docs/settings.md"
BEGIN, END = "<!-- settings.py begins here -->\n", "<!-- settings.py ends here -->\n"
UNUSED = "Not used by the engine. "
WHEN = {"live": "at once", "newTorrents": "for torrents added later", "atStart": "before the engine starts"}


def constants() -> dict[str, str]:
    """Every named setting with its KDoc."""
    found = {}
    for kind in ("String", "Int", "Bool"):
        text = (SETTINGS / f"{kind}Settings.kt").read_text()
        text = text[text.index(f"object {kind}Setting {{"):]
        text = text[:text.index("\n}\n")]
        for line in re.findall(r"\n    (?:public )?const val (\w+)\b", text):
            kdoc = re.search(rf"/\*\*((?:(?!\*/).)*?)\*/\s*(?:public )?const val {line}\b", text, re.S)
            found[f"{kind}Setting.{line}"] = " ".join(re.sub(r"\n\s*\* ?", " ", kdoc[1]).split()) if kdoc else ""
    return found


def support(problems: list[str]) -> tuple[dict[str, str], dict[str, str]]:
    text = SUPPORT.read_text()
    when = {}
    for group in WHEN:
        for name in re.findall(r"\w+Setting\.\w+", re.search(rf"val {group} = setOf\((.*?)\n    \)", text, re.S)[1]):
            if name in when:
                problems.append(f"{name} is in {SUPPORT.name} twice")
            when[name] = group
    instead = dict(re.findall(r"(\w+Setting\.\w+) to ([^,\n]+)", re.search(r"val instead = mapOf\((.*?)\n    \)", text, re.S)[1]))
    return when, instead


def sources(folder: str, *but: Path) -> str:
    return "\n".join(
        without_strings(without_comments(path.read_text()))
        for root in sorted(SESSION.glob(folder)) for path in sorted(root.rglob("*.kt")) if path not in but
    )


def row(name: str, kdoc: str, *more: str) -> str:
    text = re.sub(r"\[(?:\w+\.)?(\w+)\]", r"`\1`", kdoc.removeprefix(UNUSED)).replace("|", "\\|")
    return "| " + " | ".join([f"`{name.split('.')[1].lower()}`", name.split("Setting")[0].lower(), *more, text]) + " |\n"


def table(known: dict[str, str], when: dict[str, str], instead: dict[str, str]) -> str:
    out = "## What works\n\n| Setting | Type | Takes effect | What it does |\n|---|---|---|---|\n"
    out += "".join(row(name, known[name], WHEN[when[name]]) for name in known if name in when)
    out += "\n## What has no effect\n\n*Always* says what the engine does where that is not what the default of libtorrent says.\n\n"
    out += "| Setting | Type | Always | What it does in libtorrent |\n|---|---|---|---|\n"
    return out + "".join(row(name, known[name], instead.get(name, "")) for name in known if name not in when)


def main() -> int:
    known = constants()
    problems = []
    when, instead = support(problems)
    problems += [f"{name} is in {SUPPORT.name}, and there is no such setting" for name in [*when, *instead] if name not in known]
    problems += [f"{name} is supported, so nothing happens instead" for name in instead if name in when]
    # Writing a setting is not a use of it.
    used = set(re.findall(r"(?<!setBool\()(?<!setInt\()(?<!setString\()\b(?:String|Int|Bool)Setting\.[A-Z]\w+", sources("src*", SUPPORT)))
    proofs = []
    for around, names in re.findall(r"((?:@\w+(?:\([^)]*\))?\s+)*?@Proves\(([^)]*)\)\s*(?:@\w+(?:\([^)]*\))?\s+)*)", sources("test*")):
        if "@Test" in around and "@Ignore" not in around:
            proofs.append(names)
        else:
            problems.append(f"@Proves({names}) is not on a test that runs")
    proven = set(re.findall(r"\w+Setting\.\w+", " ".join(proofs)))
    for name, kdoc in known.items():
        says_unused = kdoc.startswith(UNUSED)
        if name in when:
            if name not in used:
                problems.append(f"{name} is said to work, and nothing in the session module reads it")
            if name not in proven:
                problems.append(f"no test has a @Proves({name})")
            if says_unused:
                problems.append(f"the KDoc of {name} says that it is not used, but it is")
        else:
            if name in used or name in proven:
                problems.append(f"{name} is used, and {SUPPORT.name} does not say so")
            if not says_unused:
                problems.append(f'the KDoc of {name} has to begin with "{UNUSED.strip()}", or {SUPPORT.name} has to say when it works')

    page = PAGE.read_text()
    before, rest = page.split(BEGIN)
    after = rest.split(END)[1]
    if not any("no such setting" in problem for problem in problems):
        wanted = before + BEGIN + table(known, when, instead) + END + after
        if "--write" in sys.argv[1:]:
            PAGE.write_text(wanted)
        elif wanted != page:
            problems.append("docs/settings.md is out of date, run this with --write")
    for problem in problems:
        print(problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
