#!/usr/bin/env python3
"""Publish both modules into a folder, exactly as they would go to Maven Central, and check what is in it.

    stage.py FOLDER            signed with the key in KOTLIN_TOOLCHAIN_SIGNING_KEY, _KEY_ID and _KEY_PASSPHRASE
    stage.py FOLDER --compare OTHER    also that OTHER, from another run, has the same bytes in everything
                                       that somebody runs or compiles against. A klib has the path of the
                                       sources in it, so both runs need the project in the same folder.
    stage.py FOLDER --consumer         also run the tests of consumer/ with it, in the Gradle project there
    stage.py FOLDER --there            publish nothing, FOLDER has it from before
    stage.py FOLDER --manifest FILE    write down the commit, and the hashes of what came out

The toolchain can only publish over HTTP, so this is a small Maven repository on this machine while it runs.
Nothing leaves the machine.
"""
import argparse
import hashlib
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading

import api
import release

ROOT = Path(__file__).resolve().parents[2]
PORT = 8099  # the repository of kar-publish in library.module-template.yaml has it
TIME = re.compile(r"-\d{8}\.\d{6}-\d+(?=[-.])")
KEY = "KOTLIN_TOOLCHAIN_SIGNING_KEY"


def server(folder):
    """A repository in [folder]. When its `is_full` is set, it takes nothing more."""
    class Handler(BaseHTTPRequestHandler):
        def file(self):
            # a remote repository gives each upload of a snapshot a name with the time in it
            path = (folder / TIME.sub("-SNAPSHOT", self.path).lstrip("/")).resolve()
            return path if path.is_relative_to(folder) else None

        def answer(self, code, body=b""):
            self.send_response(code)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def do_GET(self):
            path = self.file()
            self.answer(200, path.read_bytes()) if path and path.is_file() else self.answer(404)

        do_HEAD = do_GET

        def do_PUT(self):
            data, path = self.rfile.read(int(self.headers["Content-Length"])), self.file()
            if not path or self.server.is_full:
                return self.answer(403)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            self.answer(201)

        def log_message(self, *_):
            pass
    made = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    made.is_full = False
    return made


def check(folder):
    """Each file has its checksums, and a signature that belongs to it."""
    problems, signed = [], 0
    for file in sorted(folder.rglob("*")):
        if not file.is_file() or file.name.startswith("maven-metadata") or file.suffix in (".md5", ".sha1", ".sha256", ".sha512", ".asc"):
            continue
        for kind in ("md5", "sha1"):
            sum_ = file.with_name(f"{file.name}.{kind}")
            if not sum_.exists() or sum_.read_text().split()[0] != hashlib.new(kind, file.read_bytes()).hexdigest():
                problems.append(f"{file.name} has no {kind}, or another one")
        signature = file.with_name(file.name + ".asc")
        if not signature.exists():
            problems.append(f"{file.name} is not signed")
        elif shutil.which("gpg"):
            done = subprocess.run(["gpg", "--batch", "--verify", str(signature), str(file)], text=True, capture_output=True)
            if done.returncode:
                problems.append(f"{file.name}: {done.stderr.strip().splitlines()[-1]}")
        if file.suffix == ".pom" and not file.with_name(f"{file.stem}-javadoc.jar").exists():
            problems.append(f"{file.stem} has no -javadoc.jar, which Maven Central wants")
        signed += 1
    if not signed:
        problems.append(f"nothing was published to {folder}")
    print(f"{signed} files" + ("" if shutil.which("gpg") else ", whose signatures were not checked, because there is no gpg"))
    return problems


def payload(folder):
    """The hashes of what somebody runs or compiles against."""
    files = (one for one in folder.rglob("*") if one.suffix in (".jar", ".aar", ".xz", ".module", ".pom"))
    return {one.name: hashlib.sha256(one.read_bytes()).hexdigest() for one in files}


def everything(folder):
    """The hash of each file by its path, without the lists of versions, which Maven Central makes itself."""
    files = (one for one in sorted(folder.rglob("*")) if one.is_file() and not one.name.startswith("maven-metadata"))
    return {one.relative_to(folder).as_posix(): hashlib.sha256(one.read_bytes()).hexdigest() for one in files}


def differences(before, after):
    return [f"{one} is not what was checked" for one in sorted(before.keys() | after.keys()) if before.get(one) != after.get(one)]


def run(folder, *command, env=None):
    done = subprocess.run(command, cwd=folder, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    if done.returncode:
        sys.exit(done.stdout[-50_000:])


def gradle():
    """GRADLE, or the one that the toolchain has downloaded for Android."""
    found = os.environ.get("GRADLE") or next(iter(sorted(map(str, api.CACHE.glob("extract.cache/*gradle-*.d/bin/gradle")))), None) or shutil.which("gradle")
    return found or sys.exit("there is no Gradle, set GRADLE")


def consume(now):
    """Build and test consumer/gradle against what the repository on this machine has, for each target."""
    # Gradle loads code that nobody here has looked at. It must not get the key.
    env = {name: value for name, value in os.environ.items() if not name.startswith(KEY)}
    with tempfile.TemporaryDirectory() as folder:
        shutil.copytree(ROOT / "consumer/gradle", folder, dirs_exist_ok=True)
        given = {"staged": f"http://127.0.0.1:{PORT}", "libraryVersion": now, "tests": ROOT / "consumer"}
        arguments = [f"-P{name}={value}" for name, value in given.items()]
        # The oldest compilers of docs/platforms.md. An older one cannot read a klib of ours at all.
        for compiler, tasks in (("2.4.0", ("jvmTest", "testAndroidHostTest")),
                                ("2.5.0", ("jvmTest", "testAndroidHostTest", "compileTestKotlinJs", "compileTestKotlinIosArm64",
                                           "compileTestKotlinIosSimulatorArm64", "compileTestKotlinIosX64"))):
            run(Path(folder), gradle(), "--no-daemon", "--refresh-dependencies", f"-PkotlinVersion={compiler}", *arguments, *tasks, env=env)


def manifest(folder, now, files):
    commit = release.git("rev-parse", "HEAD")
    if release.git("status", "--porcelain"):
        commit += ", with changes that are not in it"
    return {"version": now, "commit": commit, "sha256": dict(sorted(payload(folder).items())), "files": files}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--compare", type=Path)
    parser.add_argument("--there", action="store_true")
    parser.add_argument("--consumer", action="store_true")
    parser.add_argument("--manifest", type=Path)
    args = parser.parse_args()
    folder = args.folder.resolve()
    if not args.there:
        missing = [one for one in (KEY, "ANDROID_HOME") if not os.environ.get(one)]
        if missing:
            sys.exit(f"{' and '.join(missing)} must be set")
        if folder.exists() and any(folder.iterdir()):
            sys.exit(f"{folder} is not empty")
        folder.mkdir(parents=True, exist_ok=True)
    repository = server(folder)
    threading.Thread(target=repository.serve_forever, daemon=True).start()
    if not args.there:
        run(ROOT, str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")), "do", "publishKarToRepository")
    repository.is_full = True
    files = everything(folder)
    now = release.version()
    problems = check(folder) + release.check_published(folder, now)
    if args.compare:
        here, there = payload(folder), payload(args.compare.resolve())
        problems += [f"{one} is not the same in both" for one in sorted(here.keys() | there.keys()) if here.get(one) != there.get(one)]
    if problems:
        sys.exit("\n".join(problems))
    if args.consumer:
        consume(now)
        print("the tests of consumer/ compile for each target, and pass here")
    if changed := differences(files, everything(folder)):
        sys.exit("\n".join(changed))
    if args.manifest:
        args.manifest.write_text(json.dumps(manifest(folder, now, files), indent=2) + "\n")


if __name__ == "__main__":
    main()
