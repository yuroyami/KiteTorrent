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


def compile_kotlin(files, *options):
    """What the compiler says about [files]. It sees what an app sees: the libraries and what they export."""
    version = re.search(r"kotlin:\n\s+version: (\S+)", (ROOT / "kitetorrent/module.yaml").read_text())[1]
    kotlin, ktor = "org/jetbrains/kotlin", catalog("ktor")
    stdlib = repository(f"{kotlin}/kotlin-stdlib/{version}/kotlin-stdlib-{version}.jar")
    coroutines = catalog("coroutines")
    coroutines = repository(f"org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/{coroutines}/kotlinx-coroutines-core-jvm-{coroutines}.jar")
    compiler = [repository(f"{kotlin}/kotlin-compiler-embeddable/{version}/kotlin-compiler-embeddable-{version}.jar"), stdlib,
                repository(f"{kotlin}/kotlin-reflect/*/kotlin-reflect-*[0-9].jar"), coroutines]
    library = [task(m, "jarJvm") / f"{m}-jvm.jar" for m in MODULES] + [stdlib, coroutines]
    for name in ("client-core", "client-cio", "http", "utils", "io", "network-tls", "network"):
        library.append(repository(f"io/ktor/ktor-{name}-jvm/{ktor}/ktor-{name}-jvm-{ktor}.jar"))
    for name in ("core", "bytestring"):
        library.append(repository(f"org/jetbrains/kotlinx/kotlinx-io-{name}-jvm/{catalog('kotlinxIo')}/*[0-9].jar"))
    with tempfile.TemporaryDirectory() as out:
        return subprocess.run(
            [str(java()), "-cp", os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
             "-no-stdlib", "-no-reflect", "-cp", os.pathsep.join(map(str, library)), "-d", out, *options, *map(str, files)],
            text=True, capture_output=True).stderr
