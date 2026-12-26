#!/usr/bin/env python3
"""Run the sample and the tests of both modules on the Android device or emulator that adb sees.

  device.py                       all of it
  device.py --emulator 21         the same on an emulator with this API level, which it installs, starts and stops
  device.py --only UtpStreamTest  only these test classes, and not the sample

It needs ANDROID_HOME. The tests come as an app of their own, which runs in the process of the sample
(samples/android-sample). So they have its permission and its storage, and the library as it is in an app.
The Kotlin Toolchain makes apps that need Android 7, see the module.yaml of the sample. For an older device this
packs the sample itself, with all libraries in sight of each other, as the Android Gradle plugin does.
First the sample begins a download, then its process ends, and the next one has to go on with it.
"""
import argparse
import contextlib
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile

from api import ROOT, java
from compiler import kotlin_version, repository
from repeat import launch

HERE = Path(__file__).resolve().parent / "device"
OUT = ROOT / "build/device"
SAMPLE = "io.github.yuroyami.kitetorrent.sample"
DEVICE = "io.github.yuroyami.kitetorrent.device"
MIN_SDK = "21"
TOOLCHAIN_MIN_SDK = 24
MODULES = ("kitetorrent", "kitetorrent-session")
# Classes of newer Java that ktor's CIO client needs and Android has from API level 24. The Android Gradle plugin adds them
# to an app with isCoreLibraryDesugaringEnabled, and docs/mobile.md asks for that.
DESUGARING = "https://dl.google.com/android/maven2/com/android/tools/{0}/2.1.5/{0}-2.1.5.jar"
DESUGARED = {
    "desugar_jdk_libs": "d8044befae095781b9a80bf1faa92edc30382d75d437476784c1bf991598a976",
    "desugar_jdk_libs_configuration": "7bc9051b3a1ec19806311dcb6aa9b9ba7ef9c22caa6f4810da55bde285fb7770",
}
# What the tests need and the sample does not have. Nothing of it asks which Android this is.
FOR_TESTS = re.compile(r"kotlin-test-\d|junit-jupiter-api|junit-platform-commons|opentest4j|apiguardian")
# What runs the tests there, and stands in for Android
ON_THE_BUILD_MACHINE = re.compile(r"junit|amper|mockable|^android\.jar|^annotations-\d")
# Its descriptors are substitutes for those of the system. OnDevice.kt does the same with the real ones.
NOT_HERE = {"io.github.yuroyami.kitetorrent.session.disk.DocumentDiskIoTest"}


def run(*command, **more):
    done = subprocess.run([str(c) for c in command], text=True, capture_output=True, **more)
    if done.returncode:
        sys.exit(f"{Path(str(command[0])).name} failed:\n{done.stdout[-4000:]}{done.stderr[-4000:]}")
    return done.stdout


def newest(folder, pattern):
    """The newest version of something in the SDK."""
    found = sorted((Path(os.environ["ANDROID_HOME"]) / folder).glob(pattern), key=lambda p: [int(n) for n in re.findall(r"\d+", p.name)])
    return found[-1] if found else sys.exit(f"there is no {folder}/{pattern} in ANDROID_HOME")


def compile_kotlin(source, classpath, out):
    version, kotlin = kotlin_version(), "org/jetbrains/kotlin"
    compiler = [repository(f"{kotlin}/kotlin-compiler-embeddable/{version}/kotlin-compiler-embeddable-{version}.jar"),
                repository(f"{kotlin}/kotlin-stdlib/{version}/kotlin-stdlib-{version}.jar"), repository(f"{kotlin}/kotlin-reflect/*/kotlin-reflect-*[0-9].jar"),
                repository("org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/*/kotlinx-coroutines-core-jvm-*[0-9].jar"),
                repository("org/jetbrains/annotations/*/annotations-*[0-9].jar")]
    run(java(), "-cp", os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jvm-target", "11",
        "-opt-in=io.github.yuroyami.kitetorrent.InternalKiteTorrentApi,io.github.yuroyami.kitetorrent.ExperimentalKiteTorrentApi",
        "-cp", os.pathsep.join(map(str, classpath)), "-d", out, source)


def r8(what, android, out, environment, oldest, inputs, *options, mode="--debug"):
    listed = out.with_suffix(".txt")
    listed.write_text("\n".join(map(str, inputs)))
    run(java(), "-cp", newest("build-tools", "[0-9]*") / "lib/d8.jar", f"com.android.tools.r8.{what}", mode, "--min-api", oldest, "--lib", android,
        *options, "--output", out, f"@{listed}", env=environment)


def dex(out, android, environment, oldest, inputs, *options, classpath=()):
    out.mkdir()
    r8("D8", android, out, environment, oldest, inputs, *options, *(arg for one in classpath for arg in ("--classpath", one)))
    return sorted(out.glob("*.dex"))


def desugared(android, environment, oldest):
    """The newer classes as code for the app, and the options that make other code use them."""
    jars = []
    for name, expected in DESUGARED.items():
        jars.append(OUT / f"{name}.jar")
        with urllib.request.urlopen(DESUGARING.format(name), timeout=60) as answer:
            jars[-1].write_bytes(answer.read())
        if hashlib.sha256(jars[-1].read_bytes()).hexdigest() != expected:
            sys.exit(f"{DESUGARING.format(name)} is not the file that it was")
    configuration = OUT / "desugar.json"
    with zipfile.ZipFile(jars[1]) as jar:
        configuration.write_bytes(jar.read("META-INF/desugar/d8/desugar.json"))
    options = ("--desugared-lib", configuration)
    folder = OUT / "desugared"
    folder.mkdir()
    r8("L8", android, folder, environment, oldest, jars, *options)
    return sorted(folder.glob("*.dex")), options


def services(jars, out):
    """What names the implementations of interfaces in [jars]. ktor finds its client that way."""
    found = {}
    for jar in jars:
        with zipfile.ZipFile(jar) as its:
            for name in its.namelist():
                if re.fullmatch(r"META-INF/services/[\w.$]+", name):
                    found[name] = found.get(name, "") + its.read(name).decode().rstrip() + "\n"
    for name, text in found.items():
        (out / name).parent.mkdir(parents=True, exist_ok=True)
        (out / name).write_text(text)
    return [out / name for name in sorted(found)]


def resources(manifest, android, environment, oldest):
    """The resources of the sample, and the class R with their numbers."""
    aapt, compiled, made = newest("build-tools", "[0-9]*") / "aapt2", OUT / "resources.zip", OUT / "r"
    run(aapt, "compile", "--dir", ROOT / "samples/android-sample/res", "-o", compiled)
    run(aapt, "link", "-I", android, "--manifest", manifest, "--min-sdk-version", oldest, "--target-sdk-version", "37",
        "--java", made, "-o", OUT / "unused.apk", compiled)
    run(java().parent / "javac", "--release", "11", "-d", made, *made.rglob("*.java"), env=environment)
    return compiled, sorted(made.rglob("*.class"))


def app(package, manifest, android, oldest, files, *options):
    """An app out of a manifest and dex files, not signed yet."""
    tools = newest("build-tools", "[0-9]*")
    run(tools / "aapt2", "link", "-I", android, "--manifest", manifest, "--min-sdk-version", oldest, "--target-sdk-version", "37", "-o", package, *options)
    folder = files[0].parent
    run(tools / "aapt", "add", package, *(one.relative_to(folder) for one in files), cwd=folder)
    return package


def pack(old):
    """Two signed apps: the sample, and the one with the tests. [old] is for devices that the toolchain cannot build for."""
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True)
    kotlin = ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")
    run(kotlin, "build", "-m", "android-sample", cwd=ROOT)
    sample = ROOT / "build/tasks/_android-sample_buildAndroidDebug/gradle-project-debug.apk"
    libraries, folders = [], []
    for module in MODULES:
        classpath, its = launch(module, "android")
        folders += [Path(one) for one in its]
        libraries += [Path(one) for one in classpath.split(os.pathsep) if one not in its]
    libraries = list(dict.fromkeys(one for one in libraries if one.suffix == ".jar" and (FOR_TESTS.search(one.name) or not ON_THE_BUILD_MACHINE.search(one.name))))
    android = newest("platforms", "android-*") / "android.jar"
    code = ROOT / "build/artifacts/CompiledJvmArtifact/android-sampleandroiddebug/kotlin-output"
    own = OUT / "own"
    compile_kotlin(HERE / "OnDevice.kt", [android, code, *folders, *libraries], own)

    # The substitutes for classes of Android stay out.
    classes = [file for folder in (own, *folders) for file in sorted(folder.rglob("*.class")) if file.relative_to(folder).parts[0] != "android"]
    names = sorted({".".join(file.relative_to(folder).with_suffix("").parts) for folder in folders for file in folder.rglob("*.class")})
    outer = [name for name in names if "$" not in name and not name.startswith("android.")]
    (OUT / "assets").mkdir()
    (OUT / "assets/test-classes.txt").write_text("\n".join(outer))
    (OUT / "assets/tests.txt").write_text("\n".join(name for name in outer if name.endswith("Test") and name not in NOT_HERE))

    tools = newest("build-tools", "[0-9]*")
    environment = os.environ | {"JAVA_HOME": str(java().parents[1]), "PATH": f"{java().parent}{os.pathsep}{os.environ['PATH']}"}
    in_app = [one for one in libraries if not FOR_TESTS.search(one.name)]
    only_tests = [one for one in libraries if FOR_TESTS.search(one.name)]
    # What was made for another version than what it calls does not fit to it.
    oldest, options = MIN_SDK if old else str(TOOLCHAIN_MIN_SDK), ()
    if old:
        added, options = desugared(android, environment, oldest)
        manifest = OUT / "AndroidManifest.xml"
        manifest.write_text((ROOT / "samples/android-sample/src/AndroidManifest.xml").read_text().replace("<manifest ", f'<manifest package="{SAMPLE}" ', 1))
        compiled, numbers = resources(manifest, android, environment, oldest)
        everything = [*sorted(code.rglob("*.class")), *numbers, *in_app]
        files = dex(OUT / "sample-dex", android, environment, oldest, everything, *options)
        files += [one.rename(files[0].with_name(f"classes{n}.dex")) for n, one in enumerate(added, len(files) + 1)]
        sample = app(OUT / "sample.apk", manifest, android, oldest, files + services(in_app, OUT / "sample-dex"), "--debug-mode", compiled)
    package = app(OUT / "tests.apk", HERE / "AndroidManifest.xml", android, oldest,
                  dex(OUT / "dex", android, environment, oldest, [*classes, *only_tests], *options, classpath=[code, *in_app]),
                  "-A", OUT / "assets")

    # One runs in the process of the other only if both have the same signature.
    key = OUT / "key.jks"
    run(java().parent / "keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=test")
    signed = []
    for apk in (sample, package):
        aligned = OUT / f"signed-{apk.name}"
        run(tools / "zipalign", "-f", "4", apk, aligned)
        run(tools / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:android", "--min-sdk-version", oldest, aligned, env=environment)
        signed.append(aligned)
    return signed


def adb(*args):
    return run(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb", *args)


@contextlib.contextmanager
def emulator(level):
    """A new emulator, for as long as this lasts. It needs KVM on Linux."""
    home, image = Path(os.environ["ANDROID_HOME"]), f"system-images;android-{level};default;x86_64"
    tools = home / "cmdline-tools/latest/bin"
    run(tools / "sdkmanager", "emulator", "platform-tools", image, input="y\n" * 20)
    name = f"kitetorrent-{level}"
    # Without this, avdmanager and the emulator do not agree on the folder if XDG_CONFIG_HOME is set.
    folder = ROOT / "build/avd"
    folder.mkdir(parents=True, exist_ok=True)
    os.environ["ANDROID_AVD_HOME"] = str(folder)
    os.environ["ANDROID_SERIAL"] = "emulator-5584"  # adb takes this one, even if a phone is connected too
    run(tools / "avdmanager", "create", "avd", "--force", "--name", name, "--package", image, input="no\n")
    with (ROOT / "build/emulator.txt").open("w") as log:
        running = subprocess.Popen([home / "emulator/emulator", "-avd", name, "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot", "-wipe-data", "-memory", "3072",
                                    "-gpu", "swiftshader_indirect", "-port", "5584"], stdout=log, stderr=subprocess.STDOUT)
        try:
            end = time.time() + 600
            while "1" not in subprocess.run([home / "platform-tools/adb", "shell", "getprop", "sys.boot_completed"], text=True, capture_output=True).stdout:
                if running.poll() is not None or time.time() > end:
                    sys.exit("the emulator does not start:\n" + (ROOT / "build/emulator.txt").read_text()[-3000:])
                time.sleep(2)
            yield
        finally:
            running.terminate()
            running.wait(60)


def part(name, *more):
    """Run one part in a new process, say what it says, and return whether it ended well."""
    command = [Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb", "shell", "am", "instrument", "-r", "-w", "-e", "part", name, *more, f"{DEVICE}/.OnDevice"]
    code = None
    with subprocess.Popen([str(c) for c in command], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace") as running:
        for line in running.stdout:
            line = line.rstrip()
            if line.startswith("INSTRUMENTATION_CODE:"):
                code = line.split(":")[1].strip()
            elif line and not line.startswith("INSTRUMENTATION_STATUS_CODE:"):
                print(line.removeprefix("INSTRUMENTATION_STATUS: said="), flush=True)
    if code != "-1":
        print(f"the part {name} ended with {code or 'the end of its process'}")
    return code == "-1"


def run_all(only):
    sdk = int(adb("shell", "getprop", "ro.build.version.sdk"))
    apps = pack(old=sdk < TOOLCHAIN_MIN_SDK)
    for name in (DEVICE, SAMPLE):
        subprocess.run([Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb", "uninstall", name], capture_output=True)
    # With all permissions, as if the user had said yes. Before Android 6 nobody asks.
    grant = ["-g"] if sdk >= 23 else []
    for apk in apps:
        adb("install", "-r", *grant, apk)
    adb("logcat", "-c")
    if only:
        good = part("tests", "-e", "only", ",".join(only))
    else:
        good = all([part("begin"), part("goOn"), part("tests")])
    if not good:
        (OUT / "logcat.txt").write_text(adb("logcat", "-d", "-v", "time"))
        sys.exit(f"see {OUT.relative_to(ROOT)}/logcat.txt")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--only", nargs="+", help="names of test classes")
    parser.add_argument("--emulator", metavar="LEVEL", help="the API level of the emulator to start, such as 21 or 37.2")
    parser.add_argument("--pack", action="store_true", help="only build the two apps")
    args = parser.parse_args()
    if args.pack:
        pack(old=True)
        return
    with emulator(args.emulator) if args.emulator else contextlib.nullcontext():
        run_all(args.only)


if __name__ == "__main__":
    main()
