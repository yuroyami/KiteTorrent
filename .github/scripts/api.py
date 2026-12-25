#!/usr/bin/env python3
"""Compare the public API of both modules with what `<module>/api/` records, so that no change goes unnoticed.

  api.py              fail if the API of the current build differs, and say which lines went and which came
  api.py --write      record the API as it is now, to be reviewed as part of the change
  api.py since REV    what the recorded API lost and gained since a revision, a tag for example
  api.py self-test    whether `since` still tells what breaks somebody from what does not

`<module>.api` is the JVM artifact. The Android one has all of that, and `<module>.android.api` is what else
it has. `<module>.klib.api` is the library for the other targets. docs/compatibility.md says what a version
may change.
"""
import argparse
import difflib
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
SOURCE = Path(__file__).resolve().parent / "api/Api.java"
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")
LIBRARIES = ROOT / "build/api-tools"
APPLE = ["iosArm64", "iosSimulatorArm64", "iosX64"]
MODULES = {"kitetorrent": ["js", *APPLE], "kitetorrent-session": APPLE}
MARKER = "io.github.yuroyami.kitetorrent.InternalKiteTorrentApi"
MAVEN = ("https://repo1.maven.org/maven2", "https://maven-central.storage-download.googleapis.com/maven2")
KOTLIN = "org/jetbrains/kotlin"
TOOLS = {
    f"{KOTLIN}/abi-tools/2.5.0/abi-tools-2.5.0.jar": "e889a027e8dc62fbdddc335d72e67d45329903e99b572316bbfacc4ceba5b2e3",
    f"{KOTLIN}/abi-tools-api/2.5.0/abi-tools-api-2.5.0.jar": "a08b218e554e89400ab34c89ce622550de3103e1df2f4a185742a7cfd9b74174",
    f"{KOTLIN}/kotlin-klib-abi-reader/2.5.0/kotlin-klib-abi-reader-2.5.0.jar": "67b2b8c4e5d10116da5523d9d936d2b71ac6b0778159b6bfd681e87ed7a029b5",
    f"{KOTLIN}/kotlin-metadata-jvm/2.5.0/kotlin-metadata-jvm-2.5.0.jar": "b0facf48ad2049a2f15af56a65be3f33ba7f1a3574ce5401e54a46ab22f99eb2",
    f"{KOTLIN}/kotlin-stdlib/2.5.0/kotlin-stdlib-2.5.0.jar": "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7",
    "io/github/java-diff-utils/java-diff-utils/4.12/java-diff-utils-4.12.jar": "9990a2039778f6b4cc94790141c2868864eacee0620c6c459451121a901cd5b5",
}


def library(path, sha256):
    """A pinned jar from Maven Central or its mirror. It is only used if it is the one we know."""
    file = LIBRARIES / path.rsplit("/", 1)[1]
    if not file.exists() or hashlib.sha256(file.read_bytes()).hexdigest() != sha256:
        LIBRARIES.mkdir(parents=True, exist_ok=True)
        problems = []
        for host in MAVEN:
            try:
                data = urllib.request.urlopen(f"{host}/{path}", timeout=60).read()
            except OSError as e:
                problems.append(f"{host}: {e}")
                continue
            if hashlib.sha256(data).hexdigest() == sha256:
                file.write_bytes(data)
                return file
            problems.append(f"{host}: another file than expected")
        raise SystemExit(f"cannot get {path}\n  " + "\n  ".join(problems))
    return file


def java():
    """The JDK that the toolchain downloaded, else the one on the PATH."""
    found = sorted(p for p in CACHE.glob("extract.cache/*") if "OpenJDK25" in p.name and p.is_dir())
    for folder in reversed(found):
        for binary in folder.rglob("bin/java"):
            return binary
    return shutil.which("java") or sys.exit("no Java found, run ./kotlin once")


def tool(*args):
    classpath = os.pathsep.join(str(library(*one)) for one in TOOLS.items())
    done = subprocess.run([str(java()), "-cp", classpath, str(SOURCE), *map(str, args)], text=True, capture_output=True)
    if done.returncode:
        sys.exit(done.stderr)


def build(jobs, arguments):
    command = [str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), *arguments]
    print("Building for " + jobs, flush=True)
    done = subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    if done.returncode:
        sys.exit(done.stdout)


def task(module, name):
    return ROOT / f"build/tasks/_{module}_{name}"


def compile_task(target):
    return f"compile{target[0].upper()}{target[1:]}" + ("" if target == "js" else "Debug")


def blocks(dump):
    """The classes of a JVM dump, each with all its lines."""
    return [one for one in dump.split("\n\n") if one.strip()]


def dumps(module, targets, out, android):
    """Write the dumps of what was built to [out], and return the names of the recorded ones with their text."""
    jars = {m: task(m, "jarJvm") / f"{m}-jvm.jar" for m in MODULES}
    order = [jars[module]] + [j for m, j in jars.items() if m != module]
    file = out / "dump"
    tool("jvm", file, MARKER, *order)
    made = {f"{module}.api": file.read_text()}
    if android:
        tool("jvm", file, MARKER, next(task(module, "jarAndroidDebug").glob("*.jar")), *order)
        own = blocks(file.read_text())
        missing = set(blocks(made[f"{module}.api"])) - set(own)
        if missing:
            sys.exit(f"The Android artifact of {module} differs from the JVM one in\n\n" + "\n\n".join(sorted(missing)))
        more = [one for one in own if one not in set(blocks(made[f"{module}.api"]))]
        made[f"{module}.android.api"] = "\n\n".join(more) + "\n" if more else ""
    tool("klib", file, MARKER, *(f"{t}={task(module, compile_task(t)) / f'{module}.klib'}" for t in targets))
    made[f"{module}.klib.api"] = file.read_text()
    return made


OPENS = re.compile(r"\s*\{(?: //[^@]*?)?((?: @\S+)*)$")


def declarations(text):
    """Each line of a dump with the declarations that it is in, and the targets that have it, if the dump says so."""
    inside, everywhere, here, out = [], frozenset(), None, []
    for line in text.splitlines():
        depth = len(line) - len(line.lstrip("\t "))
        bare = line.strip()
        targets = re.match(r"// Targets: \[(.*)\]", bare)
        if targets:
            here = frozenset(targets[1].split(", "))
            everywhere = everywhere or here
        if not bare or bare.startswith("//") or bare == "}":
            continue
        inside = [one for one in inside if one[0] < depth]
        out.append((" > ".join([one[1] for one in inside] + [bare]), here or (inside[-1][2] if inside else everywhere)))
        if OPENS.search(bare):
            inside.append((depth, OPENS.sub(r"\1", bare), here or (inside[-1][2] if inside else everywhere)))
        here = None
    return out


def changes(before, after):
    """The lines that went, or are on fewer targets, and the ones that came."""
    old, new = declarations(before), declarations(after)
    known, now = dict(old), dict(new)

    def less(one, targets, there):
        rest = sorted(targets - there.get(one, frozenset()))
        return one not in there or bool(rest), one + (f" [{', '.join(rest)}]" if one in there else "")
    went = [text for gone, text in (less(one, targets, now) for one, targets in old) if gone]
    came = [text for new_, text in (less(one, targets, known) for one, targets in new) if new_]
    return went, came


CLASS = re.compile(r"\b(?:class|interface|object) (?!class )(\S+)(?: : (.*?))? \{")
HEAD = re.compile(r"\b(?:class|interface|object) (?!class )(\S+)")


def plain(one):
    """What stays the same about a line when it changes in a way that breaks nobody, and what it had besides."""
    path, _, last = one.rpartition(" > ")
    last = re.sub(r" @(Experimental|Deprecated\(\w+\))", "", last)
    path = re.sub(r" : [^>]*?(?= > |$)", "", re.sub(r" @\w+(\(\w+\))?", "", path))
    if OPENS.search(last):
        types = CLASS.search(last)
        supertypes = set((types[2] or "").split(", ")) if types else set()
        return (path, re.sub(r" : .*", "", re.sub(r"\s*\{.*", "", last)).replace(" final ", " ").removeprefix("final ")), supertypes - {""}
    defaults = set()
    if " fun " in last and " // " in last and "(" in last:
        head, names = last.split(" // ", 1)
        if "|" not in names:  # the names of the parameters in a JVM dump
            defaults = {i for i, name in enumerate(names.split(", ")) if name.endswith("?")}
            return (path, head + " // " + names.replace("?", "")), defaults
    parts = last.split(" = ...")
    for i in range(len(parts) - 1):
        defaults.add("".join(parts[:i + 1]).count(","))
    return (path, "".join(parts)), defaults


def experimental(dump):
    """What a JVM dump calls experimental, by the names that a klib dump uses for it."""
    names, holder, whole = set(), "", False
    for line in dump.splitlines():
        if line.startswith("\t"):
            if whole or " @Experimental" not in line:
                continue
            word = re.search(r" fun (\S+) |field (\S+) ", line)
            name = word[1] or word[2]
            names.add(f"{holder}.{name}")
            if name.startswith(("get", "set")):
                names.add(f"{holder}.{name[3].lower()}{name[4:]}")
        elif line.endswith("{") or "{ @" in line:
            holder = re.search(r"(?:class|interface) (\S+)", line)[1]
            holder = holder.replace("$", ".")
            package, _, name = holder.rpartition("/")
            holder = f"{package.replace('/', '.')}/{name}"
            whole = " @Experimental" in line
            if whole:
                names.add(holder)
    # a function outside of a class has the file as its class on the JVM, and none in a klib
    return names | {re.sub(r"/\w+Kt\.", "/", one) for one in names}


def breaking(before, after, free=frozenset()):
    """What of [changes] can stop somebody's code from working. [free] are the names of experimental parts."""
    went, came = changes(before, after)
    now = {}
    for one, targets in declarations(after):
        key, extra = plain(one)
        now.setdefault(key, []).append((extra, targets))

    def is_free(one):
        name = re.search(r"// ([\w.]+/[^|\s{]+)\|?", one)
        full = name[1] if name else ""
        return " @Experimental" in one or any(full == each or full.startswith(each + ".") for each in free)

    broken = []
    for one, targets in declarations(before):
        key, extra = plain(one)
        if not is_free(one) and not any(extra <= more and targets <= there for more, there in now.get(key, [])):
            broken.append(one if one in went else f"{one} [on fewer targets]")
    # whoever implements the type has to add it
    old = {plain(one)[0] for one, _ in declarations(before)}
    types = {plain(one)[0] for one, _ in declarations(before) if CLASS.search(one.rpartition(" > ")[2])}
    for one, _ in declarations(after):
        (path, line), _ = plain(one)
        outer, _, holder = path.rpartition(" > ")
        holder = HEAD.search(holder)
        if "abstract" not in line.split(" fun ")[0].split(" val ")[0] or CLASS.search(one.rpartition(" > ")[2]) or (path, line) in old or is_free(one):
            continue
        if holder and any(o == outer and HEAD.search(l)[1] == holder[1] for o, l in types) and "sealed" not in path.rpartition(" > ")[2]:
            broken.append(f"{one} [new, and abstract]")
    return broken


def report(title, went, came):
    print(title)
    for sign, lines in (("-", went), ("+", came)):
        for one in lines:
            print(f"  {sign} {one}")


def since(revision):
    """Say what changed, and return whether some of it breaks somebody."""
    broken = []

    def then(module, name):
        done = subprocess.run(["git", "show", f"{revision}:{module}/api/{name}"], cwd=ROOT, text=True, capture_output=True)
        return done.stdout if done.returncode == 0 else ""
    free = frozenset().union(*(experimental(then(m, f"{m}.api")) for m in MODULES))
    for module in MODULES:
        for name in (f"{module}.api", f"{module}.android.api", f"{module}.klib.api"):
            old, record = then(module, name), ROOT / module / "api" / name
            if not old and "android" not in name:
                sys.exit(f"{revision} has no {module}/api/{name}")
            new = record.read_text() if record.exists() else ""
            went, came = changes(old, new)
            if went or came:
                report(f"{module}/api/{name}", went, came)
            broken += breaking(old, new, free)
    if broken:
        report("This breaks compatibility:", broken, [])
    else:
        print("What used it still works.")
    return bool(broken)


def self_test():
    jvm = """public abstract interface class a/I {
	public abstract fun f (I)V // x
}

public final class a/C : a/I { @Experimental
	public fun f (I)V // x
}

public final class a/D : a/I {
	public static final field N I = 5
	public final fun g (II)V // x, y
	public final fun h ()V @Experimental
}
"""
    klib = """// Klib ABI Dump
// Targets: [iosArm64, js]
final class a/D : a/I { // a/D|null[0]
    final fun g(kotlin/Int, kotlin/Int) // a/D.g|g(kotlin.Int;kotlin.Int){}[0]
    // Targets: [js]
    final fun h() // a/D.h|h(){}[0]
}
"""
    cases = [  # dump, what is replaced, by what, whether it breaks somebody
        (jvm, "", "", False),
        (jvm, "= 5", "= 6", True),
        (jvm, "// x, y", "// x, y?", False),
        (jvm, "// x, y", "// x, z", True),
        (jvm, "// x, y", "// x, y @Experimental", False),
        (jvm, "a/D : a/I {", "a/D : a/I, a/J {", False),
        (jvm, "a/D : a/I {", "a/D {", True),
        (jvm, "\tpublic final fun g (II)V // x, y\n", "", True),
        (jvm, "\tpublic final fun h ()V @Experimental\n", "", False),
        (jvm, "public final class a/C : a/I { @Experimental\n\tpublic fun f (I)V // x\n}\n", "", False),
        (jvm, "public abstract fun f (I)V // x\n", "public abstract fun f (I)V // x\n\tpublic abstract fun k ()V\n", True),
        (jvm, "public abstract fun f (I)V // x\n", "public abstract fun f (I)V // x\n\tpublic fun k ()V\n", False),
        (jvm, "public final class a/D", "public abstract interface class a/N {\n\tpublic abstract fun k ()V\n}\n\npublic final class a/D", False),
        (klib, "", "", False),
        (klib, "// Targets: [iosArm64, js]", "// Targets: [js]", True),
        (klib, "    // Targets: [js]\n", "", False),
        (klib, "    final fun g", "    // Targets: [js]\n    final fun g", True),
        (klib, "kotlin/Int)", "kotlin/Int = ...)", False),
        (klib, "    // Targets: [js]\n    final fun h() // a/D.h|h(){}[0]\n", "", False),
        (klib, "    final fun g(kotlin/Int, kotlin/Int) // a/D.g|g(kotlin.Int;kotlin.Int){}[0]\n", "", True),
    ]
    wrong = []
    for dump, old, new, expected in cases:
        assert not old or dump.count(old) == 1, old
        found = breaking(dump, dump.replace(old, new) if old else dump, experimental(jvm))
        if bool(found) != expected:
            wrong.append(f"{old!r} -> {new!r}: {'breaks' if expected else 'does not break'}, but it found {found}")
    sys.exit("\n".join(wrong) or 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", nargs="?", choices=["check", "since", "self-test"], default="check")
    parser.add_argument("revision", nargs="?")
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--no-build", action="store_true", help="use what is in build/ already")
    args = parser.parse_args()
    if args.what == "since":
        if not args.revision:
            parser.error("since needs a revision")
        since(args.revision)
        return
    if args.what == "self-test":
        self_test()
    android = bool(os.environ.get("ANDROID_HOME"))
    if not args.no_build:
        build("the JVM" + (" and Android" if android else ""), [
            "build", *(one for m in MODULES for one in ("-m", m)), "-p", "jvm", *(["-p", "android"] if android else [])])
        # `build` would ask for Xcode, but only linking needs that
        for module, targets in MODULES.items():
            for target in targets:
                build(f"{target}, {module}", ["task", f":{module}:{compile_task(target)}"])
    failed = False
    with tempfile.TemporaryDirectory() as folder:
        for module, targets in MODULES.items():
            for name, now in dumps(module, targets, Path(folder), android).items():
                record = ROOT / module / "api" / name
                if args.write:
                    record.parent.mkdir(exist_ok=True)
                    record.write_text(now) if now else record.unlink(missing_ok=True)
                    continue
                before = record.read_text() if record.exists() else ""
                if before != now:
                    failed = True
                    went, came = changes(before, now)
                    report(f"{record.relative_to(ROOT)} is not what the build says", went, came)
                    if not went and not came:
                        print("".join(difflib.unified_diff(before.splitlines(True), now.splitlines(True), "recorded", "now")))
        if not android:
            print("The Android artifact was not compared. That needs ANDROID_HOME.")
    if failed:
        sys.exit("The public API changed. If you mean it, run .github/scripts/api.py --write and add it to CHANGELOG.md.")


if __name__ == "__main__":
    main()
