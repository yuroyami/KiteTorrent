#!/usr/bin/env python3
"""Compile the Kotlin samples of README.md and docs/. Run `./kotlin build -p jvm` first.

  samples.py                  against what that has left
  samples.py --staged FOLDER  against the artifacts in FOLDER, where stage.py has published them

A sample is the body of a function, and sees the names that `NAMES` has below, so that it can speak of
`engine` or `torrent` without making one. It has to import what it does not leave to the reader: all
packages of the library are imported, but not those of others. These are left out: build scripts, what
follows a line `<!-- not compiled: why -->`, and what names a class of Android or of Apple.
"""
from pathlib import Path
import re
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from api import MODULES, ROOT  # noqa: E402
from compiler import compile_kotlin, staged  # noqa: E402

NAMES = """
@Suppress("unused")
abstract class Names {
    abstract val scope: CoroutineScope
    abstract val engine: KiteTorrentEngine
    abstract val session: TorrentSession
    abstract val torrent: TorrentInfo
    abstract val info: TorrentInfo
    abstract val storage: FileStorage
    abstract val disk: DiskIo
    abstract val magnet: MagnetLink
    abstract val resume: ResumeSnapshot
    abstract val bytes: ByteArray
    abstract val data: ByteArray
    abstract val message: ByteArray
    abstract val pieceHashes: List<Sha1Hash>
    abstract val peers: List<HostPort>
    abstract val pack: SettingsPack
    abstract val userInput: String
    abstract val torrentBytes: ByteArray
    abstract val torrentFileBytes: ByteArray
    abstract val fileBytes: ByteArray
    abstract val datagram: ByteArray
    abstract val block1: ByteArray
    abstract val block2: ByteArray
    abstract val infoHash: Sha1Hash
    abstract val builder: CreateTorrent.Builder
    abstract val dict: Entry
    abstract fun save(resume: ResumeSnapshot)
    abstract fun piece(index: Int): ByteArray
    abstract fun read(path: String): ByteArray
    abstract fun readFile(path: String): ByteArray
    abstract fun writeFile(path: String, bytes: ByteArray)
}
"""
SKIP = re.compile(r"^(kotlin|dependencies|repositories|pluginManagement) \{|^implementation\(|^import (platform|android)\.|contentResolver|\bcontext\.", re.M)
ELSEWHERE = ("import kotlinx.coroutines.*", "import kotlinx.coroutines.flow.*", "import kotlin.time.Duration.Companion.seconds",
             "import kotlin.time.Duration.Companion.minutes")


def packages():
    found = set()
    for module in MODULES:
        for file in (ROOT / module / "src").rglob("*.kt"):
            found.add(re.search(r"(?m)^package (\S+)", file.read_text())[1])
    return sorted(found)


def samples(page):
    """Each sample with the number of its first line."""
    lines, inside, first, skip = page.read_text().splitlines(), None, 0, False
    for number, line in enumerate(lines, 1):
        bare = line.strip()
        if inside is None and bare == "```kotlin":
            inside, first, indent = [], number + 1, len(line) - len(line.lstrip())
        elif inside is not None and bare == "```":
            text = "\n".join(inside)
            if not skip and not SKIP.search(text):
                yield first, inside
            inside, skip = None, False
        elif inside is not None:
            inside.append(line[indent:])
        elif bare:
            skip = bare.startswith("<!-- not compiled:")


def main():
    problems, count = [], 0
    general = [f"import {one}.*" for one in packages()] + list(ELSEWHERE)
    with tempfile.TemporaryDirectory() as folder:
        where = {}
        names = Path(folder) / "Names.kt"
        names.write_text("package samples\n" + "\n".join(general) + NAMES)
        for page in [ROOT / "README.md", *sorted((ROOT / "docs").glob("*.md"))]:
            for first, lines in samples(page):
                count += 1
                head = ["package samples", *general]
                imports = [one if one.startswith("import ") else "" for one in lines]
                body = ["" if one.startswith("import ") else one for one in lines]
                file = Path(folder) / f"Sample{count}.kt"
                # the imports come first, so the body starts at a line that we know
                text = [*head, *imports, f"suspend fun Names.sample{count}() {{", *body, "}"]
                file.write_text("\n".join(text) + "\n")
                where[file.name] = (page, first, len(head), len(lines))
        said = compile_kotlin([names, *(Path(folder) / one for one in where)], "-nowarn", "-opt-in=" + ",".join((
            "io.github.yuroyami.kitetorrent.ExperimentalKiteTorrentApi", "kotlinx.coroutines.ExperimentalCoroutinesApi")), libraries=staged(Path(sys.argv[2]).resolve()) if sys.argv[1:2] == ["--staged"] else None)
    for name, line, text in re.findall(r"(\w+\.kt):(\d+):\d+: error: (.*)", said):
        page, first, head, size = where.get(name, (name, 0, 0, 0))
        at = int(line) - head - 1
        if at >= size:
            at -= size + 1
        problems.append(f"{page.relative_to(ROOT) if isinstance(page, Path) else page}:{first + at}: {text}")
    if count < 50 or ("error:" in said and not problems):
        problems.append(f"only {count} samples, or the compiler did not run:\n{said[-2000:]}")
    if problems:
        sys.exit("\n".join(problems))
    print(f"{count} samples compile")


if __name__ == "__main__":
    main()
