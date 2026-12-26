"""Compile single Kotlin files against the libraries as `./kotlin build -p jvm` has left them."""
import os
import re
import subprocess
import sys
import tempfile

from api import CACHE, MODULES, ROOT, java, task


def repository(pattern):
    """The newest jar in the cache of the toolchain that matches."""
    found = sorted((CACHE / ".m2.cache").glob(pattern), key=lambda p: p.stat().st_mtime)
    return found[-1] if found else sys.exit(f"no {pattern} in {CACHE}, run ./kotlin build first")


def catalog(name):
    return re.search(rf'(?m)^{name} = "(.*)"', (ROOT / "libs.versions.toml").read_text())[1]


def kotlin_version():
    return re.search(r"kotlin:\n\s+version: (\S+)", (ROOT / "kitetorrent/module.yaml").read_text())[1]


def staged(folder):
    """The jars of the libraries in a repository that stage.py has filled."""
    found = [sorted((folder / "io/github/yuroyami" / f"{m}-jvm").glob(f"*/{m}-jvm-*[0-9T].jar")) for m in MODULES]
    return [jars[-1] for jars in found if jars] if all(found) else sys.exit(f"{folder} does not have the libraries")


def classpath(libraries=None):
    """The libraries, the standard library, coroutines, and then the rest of what the libraries need."""
    version, ktor, coroutines = kotlin_version(), catalog("ktor"), catalog("coroutines")
    jars = libraries or [task(m, "jarJvm") / f"{m}-jvm.jar" for m in MODULES]
    jars.append(repository(f"org/jetbrains/kotlin/kotlin-stdlib/{version}/kotlin-stdlib-{version}.jar"))
    jars.append(repository(f"org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/{coroutines}/kotlinx-coroutines-core-jvm-{coroutines}.jar"))
    for name in ("client-core", "client-cio", "http", "utils", "io", "network-tls", "network"):
        jars.append(repository(f"io/ktor/ktor-{name}-jvm/{ktor}/ktor-{name}-jvm-{ktor}.jar"))
    for name in ("core", "bytestring"):
        jars.append(repository(f"org/jetbrains/kotlinx/kotlinx-io-{name}-jvm/{catalog('kotlinxIo')}/*[0-9].jar"))
    return jars


def compile_kotlin(files, *options, libraries=None):
    """What the compiler says about [files]. It sees what an app sees: the libraries and what they export."""
    version, library = kotlin_version(), classpath(libraries)
    kotlin, stdlib, coroutines = "org/jetbrains/kotlin", library[2], library[3]
    compiler = [repository(f"{kotlin}/kotlin-compiler-embeddable/{version}/kotlin-compiler-embeddable-{version}.jar"), stdlib,
                repository(f"{kotlin}/kotlin-reflect/*/kotlin-reflect-*[0-9].jar"), coroutines,
                repository("org/jetbrains/annotations/*/annotations-*[0-9].jar")]
    with tempfile.TemporaryDirectory() as out:
        done = subprocess.run(
            [str(java()), "-cp", os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
             "-no-stdlib", "-no-reflect", "-cp", os.pathsep.join(map(str, library)), "-d", out, *options, *map(str, files)],
            text=True, capture_output=True)
    # It ends with 0, or with 1 and what is wrong. Without that it has not looked at the files, and its silence says nothing.
    if done.returncode not in (0, 1) or (done.returncode and ": error: " not in done.stderr):
        sys.exit(f"the compiler ended with {done.returncode}:\n{done.stderr[-2000:]}")
    return done.stderr
