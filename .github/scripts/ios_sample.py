#!/usr/bin/env python3
"""Build samples/ios-sample and try it in the simulator. It needs a Mac with Xcode.

  ios_sample.py          build it, and let it download, leave the screen, end, and go on
  ios_sample.py --build  only build it, into build/ios-sample

Run `./kotlin build -m ios-sample -p iosSimulatorArm64` first.
The app gets a link as an argument. Everything else is seen from outside: the files in its container, and what
the peer on this machine was asked for.
"""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time

from apple_frameworks import ROOT, konanc, kotlin_version, link
from seeder import BLOCK, Seeder

SAMPLE = ROOT / "samples/ios-sample/app"
OUT = ROOT / "build/ios-sample"
NAME = "KiteTorrentSample"
ID = "io.github.yuroyami.kitetorrent.sample"
FRAMEWORK = {"module": "ios-sample", "folder": "samples/ios-sample", "export": ["kitetorrent", "kitetorrent-session"], "options": ["-Xstatic-framework"]}
PLATFORM = "iosSimulatorArm64"


def run(*command, check=True):
    done = subprocess.run([str(c) for c in command], text=True, capture_output=True)
    if check and done.returncode:
        sys.exit(f"{' '.join(map(str, command[:4]))} failed:\n{done.stdout[-6000:]}{done.stderr[-6000:]}")
    return done.stdout.strip()


def simctl(*args, **more):
    return run("xcrun", "simctl", *args, **more)


def build():
    framework = link("KiteSample", FRAMEWORK, PLATFORM, "debug", konanc(kotlin_version()))
    app = OUT / f"{NAME}.app"
    shutil.rmtree(OUT, ignore_errors=True)
    app.mkdir(parents=True)
    run("xcrun", "--sdk", "iphonesimulator", "swiftc", "-target", "arm64-apple-ios16.0-simulator", "-parse-as-library", "-warnings-as-errors", "-g",
        "-F", framework.parent, "-framework", "KiteSample", "-framework", "Security", "-framework", "CFNetwork", "-lc++",
        "-o", app / NAME, *sorted(SAMPLE.glob("*.swift")))
    for name in ("Info.plist", "PrivacyInfo.xcprivacy"):
        shutil.copyfile(SAMPLE / name, app / name)
        run("plutil", "-lint", app / name)
    run("codesign", "--force", "--sign", "-", app)
    return app


def device():
    """The newest iPhone that is installed, running."""
    known = json.loads(simctl("list", "devices", "available", "-j"))["devices"]
    phones = [(runtime, one) for runtime, its in known.items() for one in its if "iOS" in runtime and one["name"].startswith("iPhone")]
    if not phones:
        sys.exit("there is no iPhone simulator")
    runtime, phone = max(phones, key=lambda p: [int(n) for n in p[0].split("iOS-")[1].split("-")])
    print(f"{phone['name']}, {runtime.rsplit('.', 1)[1]}", flush=True)
    simctl("bootstatus", phone["udid"], "-b")
    return phone["udid"]


def until(what, found, seconds=180):
    end = time.time() + seconds
    while not found():
        if time.time() > end:
            raise AssertionError(f"waited {seconds} s for {what}")
        time.sleep(0.2)


def is_quiet(seeder, seconds):
    """Whether it sends nothing for so long."""
    before = len(seeder.sent)
    time.sleep(seconds)
    return len(seeder.sent) == before


def goes_on(phone, app):
    data = bytes(i * 31 // 7 % 256 for i in range(3_000_000))
    seeder = Seeder(data)
    seeder.most = len(data) // BLOCK * 3 // 4  # however slow the simulator is, it is not done before it is stopped
    simctl("uninstall", phone, ID, check=False)
    simctl("install", phone, app)
    said = [f"--stdout={OUT}/said.txt", f"--stderr={OUT}/errors.txt"]
    simctl("launch", *said, phone, ID, seeder.link)
    home = Path(simctl("get_app_container", phone, ID, "data"))
    file, resume = home / "Documents/downloads/t.bin", home / f"Library/Application Support/resume/{seeder.hash.hex()}.resume"
    until("ten blocks", lambda: len(seeder.sent) >= 10)
    until("the first resume data", resume.exists)
    before = resume.stat().st_mtime_ns

    # Another app comes to the front, so this one has to save and to let go of its sockets.
    simctl("launch", phone, "com.apple.Preferences")
    until("the resume data", lambda: resume.stat().st_mtime_ns != before)
    # What it had asked for before may still be sent. One that goes on gets a block every second until it has all.
    until("a pause of the download in the background", lambda: is_quiet(seeder, 5), seconds=90)
    first = list(seeder.sent)
    assert len(set(first)) * BLOCK < len(data), "it goes on downloading in the background"
    simctl("terminate", phone, ID)
    seeder.most = None

    simctl("launch", *said, phone, ID)
    until("the whole file", lambda: file.exists() and file.read_bytes() == data)
    again = set(first) & set(seeder.sent[len(first):])
    # What was on its way when the app left the screen is asked for again, and nothing else.
    assert len(again) < len(set(first)) / 2 + 8, f"{len(again)} of {len(set(first))} blocks were asked for twice"
    simctl("terminate", phone, ID)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", action="store_true")
    args = parser.parse_args()
    app = build()
    print(f"Wrote {app.relative_to(ROOT)}", flush=True)
    if args.build:
        return
    phone = device()
    print(f"Started {ID}.SampleInSimulator\nStarted itGoesOnAfterItWasInTheBackgroundAndEnded", flush=True)
    try:
        goes_on(phone, app)
    except AssertionError as e:
        print(f"Failed itGoesOnAfterItWasInTheBackgroundAndEnded\n{e}")
        simctl("io", phone, "screenshot", OUT / "screen.png", check=False)
        for name in ("said.txt", "errors.txt"):
            if (OUT / name).exists():
                print((OUT / name).read_text(errors="replace")[-4000:])
        sys.exit(1)
    print(f"Passed itGoesOnAfterItWasInTheBackgroundAndEnded\nCompleted {ID}.SampleInSimulator")


if __name__ == "__main__":
    main()
