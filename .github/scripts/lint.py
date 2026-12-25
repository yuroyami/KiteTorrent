#!/usr/bin/env python3
"""Look for mistakes and for untidy code. The three say different things, so they are three commands.

  lint.py code        mistakes in the Kotlin code of the libraries, with detekt and lint/detekt.yml
  lint.py android     what goes wrong on Android, at the oldest version that we support, with Android lint
  lint.py style       the format of all Kotlin files, with ktlint and .editorconfig
  lint.py style --fix     correct the format as far as ktlint can
  lint.py self-test   whether each of them still fails when somebody makes a mistake

`code` needs `./kotlin build -p jvm` first, and `android` needs `./kotlin build -m android-sample` and the Android SDK.

`code` also fails if a module depends on something that it does not use, or exports what its API does not name.

lint/baseline.txt has what `code` found and somebody has looked at, by function. It must be exact: more than that fails,
and so does less, so that it can only shrink. `code --write` records it, to be reviewed with the change.
"""
import argparse
from collections import Counter
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from xml.sax.saxutils import quoteattr
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parent))
from api import MODULES, ROOT, java, library, task  # noqa: E402
from compiler import classpath  # noqa: E402

DETEKT = "dev/detekt/detekt-cli/2.0.0-alpha.8/detekt-cli-2.0.0-alpha.8-all.jar", \
    "ccd64e300167dea08270c51b67d5aee0cf1d5f89b1be9f03da8a9dfd4f7dcc4c"
KTLINT = "com/pinterest/ktlint/ktlint-cli/1.8.0/ktlint-cli-1.8.0-all.jar", \
    "369ad2b789f95a011f807e1fcb690ccef80bd7cd014fd139e73ae82dcc0baeab"
HERE = Path(__file__).resolve().parent / "lint"
BASELINE = HERE / "baseline.txt"
# The command line tools of Android, whose lint is used. Another version may find other things.
ANDROID_LINT = "24.0"
# The packages of what the modules depend on, and what no code names because it is found while it runs.
PACKAGES = {"//kitetorrent": "io.github.yuroyami.kitetorrent", "kotlinx.coroutines.core": "kotlinx.coroutines",
            "kotlinx.io.core": "kotlinx.io", "ktor.network": "io.ktor.network", "ktor.client.core": "io.ktor.client"}
FOUND_LATER = {"ktor.client.cio"}
# Random numbers that can be guessed, without an import that detekt would see
GUESSED = re.compile(r"\bkotlin\.random\.|\bjava\.util\.Random\b|\bThreadLocalRandom\.|\bMath\.random\b|\.(random|shuffled|shuffle)\(\)")
MARKERS = ["InternalKiteTorrentApi", "ExperimentalKiteTorrentApi"]
# The sample has no texts to translate, no icon and no version, because nobody installs it from a store.
NOT_FOR_SAMPLE = ["MissingApplicationIcon", "MissingVersion", "SetTextI18n"]


def run(jar, *arguments):
    return subprocess.run([str(java()), "-jar", str(library(*jar)), *map(str, arguments)],
                          cwd=ROOT, text=True, capture_output=True)


def detekt(*folders):
    """What detekt finds in [folders]: the rule, the file, the line and the text of each."""
    with tempfile.TemporaryDirectory() as temp:
        report = Path(temp) / "report.xml"
        done = run(DETEKT, "--analysis-mode=full", "--config", HERE / "detekt.yml",
                   *[a for f in folders for a in ("--input", f)],
                   "--classpath", os.pathsep.join(map(str, classpath())), "--jdk-home", java().parents[1],
                   "--jvm-target", "11", "--report", f"checkstyle:{report}", "--", "-Xmulti-platform",
                   "-opt-in=" + ",".join(f"io.github.yuroyami.kitetorrent.{m}" for m in MARKERS))
        if not report.exists():
            sys.exit(f"detekt did not run:\n{done.stdout[-3000:]}{done.stderr[-3000:]}")
        return [(e.get("source").split(".")[-1], ROOT / f.get("name"), int(e.get("line")), e.get("message"))
                for f in ET.parse(report).getroot() for e in f]


def guessed(*folders):
    """Where [folders] use random numbers that can be guessed, without an import that detekt would see."""
    return [("GuessableRandom", file, n, "It can be guessed. Keys, ids and tokens come from SystemRandom.")
            for folder in folders for file in sorted(folder.rglob("*.kt"))
            for n, line in enumerate(file.read_text().splitlines(), 1)
            if line.startswith("import java.util.*") or GUESSED.search(line) and not re.match(r"\s*(import|\*|//|/\*)", line)]


def function(file, line):
    """The name of the function that [line] is in, or the last one before it."""
    names = re.findall(r"^\s*(?:[\w@()]+ )*fun (?:<[^>]*> )?(?:[\w<>, ]+\.)?(\w+)\(", "\n".join(file.read_text().splitlines()[:line]), re.M)
    return names[-1] if names else "-"


def unneeded(module, text, sources, api):
    """What the module.yaml in [text] depends on for nothing. [sources] has the code by platform, "" for common."""
    problems, platform = [], None
    for line in text.splitlines():
        if not line.startswith(" "):
            block = re.match(r"dependencies(?:@(\w+))?:", line)
            platform = (block[1] or "") if block else None
        elif platform is not None and (item := re.match(r"\s+- (?:\$libs\.)?([\w./-]+)(: exported)?", line)):
            name, exported = item[1], item[2]
            if name in FOUND_LATER:
                continue
            package = PACKAGES.get(name)
            if not package:
                problems.append(f"{module}: lint.py does not know the package of {name}")
            elif not re.search(rf"^import {re.escape(package)}\.", sources.get(platform, ""), re.M):
                problems.append(f"{module}: depends on {name} and does not use it")
            elif exported and not re.search(re.escape(package).replace(r"\.", "[./]") + "[./]", api):
                problems.append(f"{module}: exports {name}, and its API does not name it")
    return problems


def dependencies():
    problems = []
    for module in MODULES:
        folder, sources = ROOT / module, {}
        for part in folder.glob("src*"):
            if part.name == "src" or "@" in part.name:
                sources[part.name.partition("@")[2]] = "\n".join(f.read_text() for f in part.rglob("*.kt"))
        # What is for all platforms may be used by one of them only.
        sources[""] = "\n".join(sources.values())
        api = "\n".join(f.read_text() for f in (folder / "api").glob("*.api"))
        problems += unneeded(module, (folder / "module.yaml").read_text(), sources, api)
    return problems


def code(write=False):
    found = []
    for module in MODULES:
        # Not the platform folders with it: detekt would take expect and actual for the same thing twice.
        found += detekt(ROOT / module / "src")
        found += detekt(*sorted((ROOT / module).glob("src@*")))
        found += guessed(*sorted((ROOT / module).glob("src*")))
    found = [(f"{rule} {file.relative_to(ROOT)} {function(file, line)}", line, text) for rule, file, line, text in found]
    count = Counter(key for key, _, _ in found)
    if write:
        head = "".join(line + "\n" for line in BASELINE.read_text().splitlines() if line.startswith("#")) if BASELINE.exists() else ""
        BASELINE.write_text(head + "".join(f"{n} {key}\n" for key, n in sorted(count.items())))
        return
    known = Counter()
    for line in BASELINE.read_text().splitlines():
        if line and not line.startswith("#"):
            n, key = line.split(" ", 1)
            known[key] = int(n)
    problems = dependencies()
    for key in sorted(count.keys() | known.keys()):
        if count[key] > known[key]:
            problems.append(f"{key}: {count[key]}, and {known[key]} of them have been looked at")
            problems += [f"  line {line}: {text}" for at, line, text in found if at == key]
        elif count[key] < known[key]:
            problems.append(f"{key}: only {count[key]} are left of {known[key]}. Run lint.py code --write, so that it stays so")
    if problems:
        sys.exit("\n".join(problems))


def style(fix=False, files=None):
    files = files or subprocess.run(["git", "ls-files", "-co", "--exclude-standard", "*.kt"], cwd=ROOT, text=True, capture_output=True, check=True).stdout.split()
    done = run(KTLINT, "--relative", *["--format"] * fix, *[f for f in files if (ROOT / f).exists()])
    if done.returncode:
        said = [line for line in done.stdout.splitlines() + done.stderr.splitlines() if re.search(r"\.kt:\d+:\d+: ", line)]
        sys.exit("\n".join(said) or f"ktlint did not run:\n{done.stdout[-2000:]}{done.stderr[-2000:]}")


def android(extra=()):
    sdk = os.environ.get("ANDROID_HOME") or sys.exit("ANDROID_HOME says where the Android SDK is")
    tools = [p.parent / "bin/lint" for p in Path(sdk).glob("cmdline-tools/*/source.properties")
             if f"Pkg.Revision={ANDROID_LINT}" in p.read_text().split()] \
        or sys.exit(f"no command line tools {ANDROID_LINT} in {sdk}. sdkmanager 'cmdline-tools;{ANDROID_LINT}' installs them")
    merged = sorted((ROOT / "build/tasks").glob("_android-sample_buildAndroidDebug/**/merged_manifest/debug/*/AndroidManifest.xml")) \
        or sys.exit("run ./kotlin build -m android-sample first")
    level = re.search(r"apiLevel: (\d+)", (ROOT / "samples/android-sample/module.yaml").read_text())[1]
    jars = [*classpath(), task("android-sample", "jarAndroidDebug") / "android-sample-jvm.jar"]
    # The library has no manifest of its own, so it gets that of the sample, but with the oldest version that the library
    # supports. device.py runs the sample there as well.
    oldest = re.search(r"minSdk: (\d+)", (ROOT / "kitetorrent-session/module.yaml").read_text())[1]
    held, replaced = re.subn(r'(android:minSdkVersion=")\d+', rf"\g<1>{oldest}", merged[-1].read_text())
    if replaced != 1:
        sys.exit(f"{merged[-1]} does not say what its oldest version is")
    parts = {"kitetorrent": "true", "kitetorrent-session": "true", "samples/android-sample": "false"}
    modules = ""
    for name, is_library in parts.items():
        files = [f for folder in ("src", "src@android") for f in sorted((ROOT / name / folder).rglob("*.kt"))]
        if is_library == "false":
            files += extra
        modules += f'<module name="{Path(name).name}" android="true" library="{is_library}" compile-sdk-version="{level}">' \
            + "<manifest file=\"AndroidManifest.xml\"/>" \
            + "".join(f"<src file={quoteattr(str(f))}/>" for f in files) \
            + "".join(f"<classpath jar={quoteattr(str(j))}/>" for j in jars) + "</module>"
    with tempfile.TemporaryDirectory() as temp:
        project, report = Path(temp) / "project.xml", Path(temp) / "report.xml"
        (Path(temp) / "AndroidManifest.xml").write_text(held)
        project.write_text(f'<project client="kitetorrent"><sdk dir={quoteattr(sdk)}/>{modules}</project>')
        done = subprocess.run([str(tools[-1]), "--project", str(project), "--xml", str(report), "--disable", ",".join(NOT_FOR_SAMPLE)],
                              cwd=ROOT, text=True, capture_output=True, env={**os.environ, "JAVA_HOME": str(java().parents[1])})
        if not report.exists():
            sys.exit(f"lint did not run:\n{done.stdout[-3000:]}{done.stderr[-3000:]}")
        issues = []
        for issue in ET.parse(report).getroot():
            place = issue.find("location")
            file = Path(os.path.normpath(Path(temp).resolve() / place.get("file")))
            if Path(temp).resolve() in file.parents:
                continue  # the manifest that the build has made
            issues.append(f"{os.path.relpath(file, ROOT)}:{place.get('line')}: {issue.get('id')}: {issue.get('message')}")
    return issues


BAD_CODE = """package io.github.yuroyami.kitetorrent.session

import kotlin.random.Random
import kotlinx.coroutines.delay

internal suspend fun token(unused: Int): Int {
    try {
        delay(1)
    } catch (e: Exception) {
        println("lost")
    }
    return Random.nextInt()
}
"""
BAD_ANDROID = """package io.github.yuroyami.kitetorrent.sample

internal fun channel(context: android.content.Context) =
    context.getSystemService(android.app.NotificationManager::class.java)
"""


def self_test():
    """One mistake for each, which has to be found."""
    missing = []
    with tempfile.TemporaryDirectory(dir=ROOT / "build") as temp:
        file = Path(temp) / "Bad.kt"
        file.write_text(BAD_CODE)
        rules = {rule for rule, *_ in detekt(Path(temp))}
        for rule in ("ForbiddenImport", "ForbiddenMethodCall", "SuspendFunSwallowedCancellation", "UnusedParameter"):
            if rule not in rules:
                missing.append(f"code: {rule} is not found, only {sorted(rules)}")
        file.write_text("package a\n\n// kotlin.random.Random\nfun <T> id(): Int = kotlin.random.Random.nextInt()\n")
        if [(line, function(at, line)) for _, at, line, _ in guessed(Path(temp))] != [(4, "id")]:
            missing.append("code: a random number without an import is not found")
        file.write_text("package a\n\nimport java.util.*\n")
        if not guessed(Path(temp)):
            missing.append("code: an import of all of java.util is not found")
        module = "dependencies:\n  - $libs.ktor.network\n  - $libs.kotlinx.io.core: exported\n  - $libs.other\n"
        if len(unneeded("a", module, {"": "import kotlinx.io.Buffer\n"}, "")) != 3:
            missing.append("code: a dependency that nobody needs is not found")
        file.write_text("package a\nimport b.C\nimport a.B\nclass  X:Y( )\n")
        try:
            style(files=[file])
            missing.append("style: accepts anything")
        except SystemExit as e:
            if "standard:" not in str(e):
                missing.append(f"style: {e}")
        if os.environ.get("ANDROID_HOME"):
            file.write_text(BAD_ANDROID)
            if not any("NewApi" in issue for issue in android([file])):
                missing.append("android: a call that Android 5 does not have is not found")
        else:
            print("android: not looked at, because there is no ANDROID_HOME")
    if missing:
        sys.exit("\n".join(missing))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["code", "android", "style", "self-test"])
    parser.add_argument("--write", action="store_true", help="with code: record what is left")
    parser.add_argument("--fix", action="store_true", help="with style: correct the files")
    options = parser.parse_args()
    if options.command == "code":
        code(options.write)
    elif options.command == "style":
        style(options.fix)
    elif options.command == "android":
        if issues := android():
            sys.exit("\n".join(issues))
    else:
        self_test()


if __name__ == "__main__":
    main()
