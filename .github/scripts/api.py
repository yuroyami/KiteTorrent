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


TYPE = re.compile(r"\b(?:class|interface|object) (?:<.*?> )?([\w.$]+(?:/[\w.$]+)*)(?:<.*?>)?(?: : (.*?))?(?= \{| @|$)")
MODIFIERS = re.compile(r"^((?:(?:public|protected|final|open|abstract|sealed|static|synthetic|bridge) )*)")
# docs/compatibility.md: these get parameters with defaults in minor versions
GROWING = ("TorrentAddSpec", "TorrentRuntimeOptions", "ResumeSnapshot")


def is_type(last):
    return bool(OPENS.search(last) and TYPE.search(last))


def full_name(chain):
    """The name of the innermost of the types in [chain]. A klib dump gives a nested one only its own name."""
    name = ""
    for each in chain:
        found = TYPE.search(each)
        if found:
            name = found[1] if "/" in found[1] else f"{name}.{found[1]}"
    return name


def plain(one):
    """What stays the same about a line when it changes in a way that breaks nobody, and what somebody can do with it."""
    *outer, last = one.split(" > ")
    marks = set(re.findall(r" @(\w+(?:\(\w+\))?)", last))
    last = re.sub(r" @\w+(\(\w+\))?", "", last)
    words = MODIFIERS.match(last)[1].split()
    last = MODIFIERS.sub("", last)
    can = {"extend"} if "final" not in words and "sealed" not in words and "Sealed" not in marks else set()
    can |= {"reach"} if "protected" not in words else set()
    can |= {"rely"} if "Experimental" not in marks else set()
    can |= {"use"} if not marks & {"Deprecated(ERROR)", "Deprecated(HIDDEN)"} else set()
    can |= marks & {"Operator", "Infix"}
    outer = tuple(TYPE.search(each)[1] if TYPE.search(each) else each for each in outer)
    kind = "static " if "static" in words else ""
    if is_type(last):
        found = TYPE.search(last)
        return (outer, last[:found.start()] + found[0].split(" : ")[0]), can | {f": {each}" for each in (found[2] or "").split(", ") if each}
    if re.match(r"(const )?var ", last):
        last, can = last.replace("var ", "val ", 1), can | {"write"}
    if " // " in last and "(" in last:
        head, names = last.split(" // ", 1)
        if "|" not in names:  # the names of the parameters in a JVM dump
            can |= {f"leave out {i}" for i, name in enumerate(names.split(", ")) if name.endswith("?")}
            return (outer, kind + head + " // " + names.replace("?", "")), can
    parts = last.split(" = ...")
    for i in range(len(parts) - 1):
        can.add(f"leave out {''.join(parts[:i + 1]).count(',')}")
    return (outer, kind + "".join(parts)), can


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


def parameters(one):
    """The parameters of a constructor or `copy`, each with whether it has a default, or None for something else."""
    last = one.split(" > ")[-1]
    jvm = re.search(r" fun (?:<init>|copy) \((.*?)\)\S+ // ([^@]*)", last)
    if jvm:
        types = re.findall(r"\[*(?:L[^;]+;|[A-Z])", jvm[1])
        names = jvm[2].strip().split(", ")
        return [(f"{type_} {name.rstrip('?')}", name.endswith("?")) for type_, name in zip(types, names)]
    klib = re.search(r"(?:constructor <init>|fun copy)\((.*?)\)", last)
    if klib:
        found = re.split(r", (?![^<]*>)", klib[1])
        return [(each.replace(" = ...", ""), each.endswith(" = ...")) for each in found]
    return None


def has_grown(one, after):
    """Whether a constructor or `copy` that went is there again, with more parameters that all have a default."""
    holder = one.split(" > ")[0]
    type_ = TYPE.search(holder)
    if " > " not in one or not type_ or type_[1].split("/")[-1] not in GROWING:
        return False
    if re.search(r"DefaultConstructorMarker;\)|copy\$default", one):
        return True  # the constructor and `copy` themselves are looked at
    old = parameters(one)
    for other, _ in after:
        if old and other.split(" > ")[0].split(" {")[0].split(" : ")[0] == holder.split(" : ")[0]:
            new = parameters(other)
            if new and len(new) > len(old) and [o[0] for o in old] == [n[0] for n in new[:len(old)]] \
                    and all(n[1] for n in new[len(old):]) and all(n[1] or not o[1] for o, n in zip(old, new)):
                return True
    return False


def without_own_version(dump):
    """[dump] without the values of the constants that say which version this is. They are others in each version."""
    return re.sub(r"(?ms)^public final class io/github/yuroyami/kitetorrent/Version \{.*?^\}",
                  lambda own: re.sub(r"(?m)( field (?:MAJOR|MINOR|TINY|VERSION) \S+) = .*$", r"\1", own[0]), dump)


def breaking(before, after, free=frozenset(), grown=None):
    """What of [changes] can stop somebody's code from working. [free] are the names of experimental parts.

    What the types in GROWING may do in a minor version goes to [grown], if it is a list.
    """
    before, after = without_own_version(before), without_own_version(after)
    old, new = declarations(before), declarations(after)
    went = set(changes(before, after)[0])
    now = {}
    for one, targets in new:
        key, can = plain(one)
        now.setdefault(key, []).append((can, targets))

    def is_free(one):
        if " @Experimental" in one:
            return True
        name = re.search(r"// ([\w.]+/[^|\s{]+)\|", one)  # a klib dump
        if name:
            full = name[1]
        else:
            type_ = TYPE.search(one.split(" > ")[0])
            package, _, inner = (type_[1] if type_ else "").rpartition("/")
            full = f"{package.replace('/', '.')}/{inner.replace('$', '.')}"
            if inner.endswith("Kt") and " > " not in one:
                return True  # the class that a file becomes, which no code names
        return any(full == each or full.startswith(each + ".") for each in free)

    broken = []
    for one, targets in old:
        key, can = plain(one)
        if is_free(one) or any(can <= more and targets <= there for more, there in now.get(key, [])):
            continue
        if has_grown(one, new):
            if grown is not None:
                grown.append(one)
            continue
        broken.append(one if one in went else f"{one} [on fewer targets]")

    # Whoever implements a type has to have what is abstract in it, or in what it extends.
    def types(all_):
        out = {}
        for one, _ in all_:
            if is_type(one.split(" > ")[-1]):
                _, can = plain(one)
                out[full_name(one.split(" > "))] = (one, {each[2:] for each in can if each.startswith(": ")}, "extend" in can)
        return out

    def members(all_):
        out = {}
        for one, _ in all_:
            *outer, last = one.split(" > ")
            if outer and not is_type(last):
                (_, line), _ = plain(one)
                out.setdefault(full_name(outer), {})[re.sub(r" // .*", "", line)] = "abstract" in MODIFIERS.match(last)[1]
        return out
    old_types, new_types, old_members, new_members = types(old), types(new), members(old), members(new)

    def missing(name, seen):
        """What is abstract in [name] and above it, or None for a type that is not in the dump."""
        if name in seen:
            return {}
        seen.add(name)
        bare = name.split("<")[0]
        if bare not in new_types:
            return {} if bare in ("kotlin/Any", "java/lang/Object", "kotlin/Enum", "java/lang/Enum") else {f"whatever {bare} wants": True}
        out = {}
        for above in new_types[bare][1]:
            out |= missing(above, seen)
        return out | new_members.get(bare, {})

    for name, (one, supertypes, can_extend) in old_types.items():
        if not can_extend or name not in new_types or is_free(one):
            continue
        had = old_members.get(name, {})
        wanted = {}
        for above in new_types[name][1] - supertypes:
            wanted |= missing(above, {each for each in old_types if each in supertypes})
        wanted |= new_members.get(name, {})
        for line, is_abstract in wanted.items():
            if is_abstract and line not in had and not any(is_free(each) and each.endswith(line) for each, _ in new):
                broken.append(f"{one} [whoever implements it now needs {line}]")
    return broken


def report(title, went, came):
    print(title)
    for sign, lines in (("-", went), ("+", came)):
        for one in lines:
            print(f"  {sign} {one}")


def since(revision):
    """Say what changed, and return what breaks somebody, and what only a new minor version may do."""
    broken, grown = [], []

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
            if "android" in name:
                # what the JVM has got too since then is there as well
                jvm = f"{module}.api"
                old, new = old + "\n\n" + then(module, jvm), new + "\n\n" + (ROOT / module / "api" / jvm).read_text()
            broken += [one for one in breaking(old, new, free, grown) if one not in broken]
    if grown:
        report("Fine in a new minor version, but whoever compiled against it has to compile again:", grown, [])
    if broken:
        report("This breaks compatibility:", broken, [])
    else:
        print("What used it still works.")
    return broken, grown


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
        (jvm, "// x, y", "// x, y @Experimental", True),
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
    own = """public final class io/github/yuroyami/kitetorrent/Version {
	public static final field LIBTORRENT_VERSION Ljava/lang/String; = 2.0
	public static final field TINY I = 0
	public static final field VERSION Ljava/lang/String; = 0.1.0
}
"""
    cases += [
        (own, "= 0.1.0", "= 0.1.1-SNAPSHOT", False),
        (own, "TINY I = 0", "TINY I = 1", False),
        (own, "= 2.0", "= 2.1", True),
        (own, "\tpublic static final field TINY I = 0\n", "", True),
        (own.replace("Version {", "Other {"), "TINY I = 0", "TINY I = 1", True),
    ]
    jvm2 = """public abstract interface class a/Disk {
	public abstract fun read (I)V // x
}

public abstract class a/Event { @Sealed
	public abstract fun name ()Ljava/lang/String;
}

public final class a/ResumeSnapshot {
	public fun <init> (ILjava/lang/String;)V // x, y?
	public synthetic fun <init> (ILjava/lang/String;ILkotlin/jvm/internal/DefaultConstructorMarker;)V
	public final fun copy (ILjava/lang/String;)La/ResumeSnapshot; // x?, y?
	public static synthetic fun copy$default (La/ResumeSnapshot;ILjava/lang/String;ILjava/lang/Object;)La/ResumeSnapshot;
}

public final class a/Bits {
	public final fun get (I)Z // x @Operator
	protected final fun low ()V
}

public final class a/Bits$Companion {
	public final fun of ()V
}

public final class a/Try { @Experimental
}

public final class a/Try$Companion {
	public final fun of ()V
}

public final class a/FileKt {
	public static final fun top ()V @Experimental
}
"""
    klib2 = """// Klib ABI Dump
// Targets: [js]
final enum class a/Area : kotlin/Enum<a/Area> { // a/Area|null[0]
    final fun values(): kotlin/Array<a/Area> // a/Area.values|values(){}[0]
}
final class a/ResumeSnapshot { // a/ResumeSnapshot|null[0]
    constructor <init>(kotlin/Int, kotlin.collections/Map<kotlin/Int, kotlin/Int> = ...) // a/ResumeSnapshot.<init>|<init>(kotlin.Int){}[0]
    final val x // a/ResumeSnapshot.x|{}x[0]
}
final class a/Outer { // a/Outer|null[0]
    abstract interface Inner { // a/Outer.Inner|null[0]
        abstract fun one() // a/Outer.Inner.one|one(){}[0]
    }
}
"""
    init = "\tpublic fun <init> (ILjava/lang/String;)V // x, y?\n"
    cases += [
        (jvm, "// x, y", "// x, y @Deprecated(WARNING)", False),
        (jvm, "// x, y", "// x, y @Deprecated(ERROR)", True),
        (jvm2, "class a/Disk {", "class a/Disk : a/More {", True),
        (jvm2, "public abstract interface class a/Disk {", "public abstract interface class a/More {\n\tpublic abstract fun more ()V\n}\n\npublic abstract interface class a/Disk : a/More {", True),
        (jvm2, "public abstract interface class a/Disk {", "public abstract interface class a/More {\n\tpublic fun more ()V\n}\n\npublic abstract interface class a/Disk : a/More {", False),
        (jvm2, "\tpublic abstract fun name", "\tpublic abstract fun more ()V\n\tpublic abstract fun name", False),
        (jvm2, "public abstract fun read", "public fun read", False),
        (jvm2, "public final class a/Bits {", "public class a/Bits {", False),
        (jvm2, "public abstract class a/Event { @Sealed", "public abstract class a/Event {", False),
        (jvm2, "public abstract interface class a/Disk {", "public abstract interface class a/Disk { @Sealed", True),
        (jvm2, "public final fun get", "public fun get", False),
        (jvm2, "protected final fun low", "public final fun low", False),
        (jvm2, "public final fun get", "protected final fun get", True),
        (jvm2, " @Operator", "", True),
        (jvm2, "public final class a/Bits$Companion {\n\tpublic final fun of ()V\n}\n", "", True),
        (jvm2, "public final class a/Try { @Experimental\n}\n\npublic final class a/Try$Companion {\n\tpublic final fun of ()V\n}\n", "", False),
        (jvm2, "public final class a/FileKt {\n\tpublic static final fun top ()V @Experimental\n}\n", "", False),
        (jvm2, init, init.replace(";)V", ";Z)V").replace("y?", "y?, z?"), False),
        (jvm2, init, init.replace(";)V", ";Z)V").replace("y?", "y?, z"), True),
        (jvm2, init, init.replace("(I", "(ZI").replace("x,", "z?, x,"), True),
        (jvm2, init, "", True),
        (klib2, "kotlin/Enum<a/Area> {", "kotlin/Enum<a/Area>, a/Named {", False),
        (klib2, "kotlin/Int> = ...)", "kotlin/Int> = ..., kotlin/Boolean = ...)", False),
        (klib2, "kotlin/Int> = ...)", "kotlin/Int> = ..., kotlin/Boolean)", True),
        (klib2, "final val x", "final var x", False),
        (klib2, "        abstract fun one()", "        abstract fun two() // a/Outer.Inner.two|two(){}[0]\n        abstract fun one()", True),
        (klib2, "        abstract fun one()", "        open fun two() // a/Outer.Inner.two|two(){}[0]\n        abstract fun one()", False),
    ]
    wrong = []
    for dump, old, new, expected in cases:
        assert not old or dump.count(old) == 1, old
        after = dump.replace(old, new) if old else dump
        for package in ("", "io/github/"):  # real names have more than one slash on the JVM, and dots in a klib
            def real(text):
                return re.sub(r"(?<![\w/])(L?)a/", rf"\1{package if dump in (jvm, jvm2) else package.replace('/', '.')}a/", text)
            found = breaking(real(dump), real(after), experimental(re.sub(r"\ba/", f"{package}a/", jvm + "\n" + jvm2)))
            if bool(found) != expected:
                wrong.append(f"{old!r} -> {new!r}: {'breaks' if expected else 'does not break'}, but it found {found}")
    # What is recorded has more forms than the cases above.
    for module in MODULES:
        for record in sorted((ROOT / module / "api").glob("*.api")):
            text = record.read_text()
            unknown = [one for one, _ in declarations(text) if one.endswith(("{", "|null[0]")) and "{" in one and not is_type(one.split(" > ")[-1])]
            if unknown or not declarations(text) or "class" not in text:
                wrong.append(f"{record.name}: not known as types: {unknown[:3]}")
    # And what is added there has to be found there.
    grown = []
    disk = "public abstract interface class io/github/yuroyami/kitetorrent/session/disk/DiskIo {\n"
    real = (ROOT / "kitetorrent-session/api/kitetorrent-session.api").read_text()
    assert real.count(disk) == 1
    if not breaking(real, real.replace(disk, disk + "\tpublic abstract fun more ()V\n")):
        wrong.append("a new abstract member of DiskIo is not found")
    if breaking(real, real, grown=grown) or grown:
        wrong.append("the recorded API breaks itself")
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
