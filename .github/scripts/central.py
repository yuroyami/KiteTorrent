#!/usr/bin/env python3
"""Send what stage.py has published into a folder to Maven Central, as one deployment.

    central.py FOLDER --zip FILE  only make the file that would be sent
    central.py FOLDER --manifest FILE   send it, if it is what stage.py wrote into FILE, and wait until it is accepted

Maven Central publishes it as soon as its checks have passed. What is out cannot be taken back.
MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD are the two parts of a token from the portal.
"""
import argparse
import base64
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

import release
import stage

API = os.environ.get("MAVEN_CENTRAL_API", "https://central.sonatype.com/api/v1/publisher")
PORTAL = "https://central.sonatype.com/publishing/deployments"
BOUNDARY = "kitetorrent-bundle"


def pack(folder, target):
    """Everything but the lists of versions, which Maven Central makes itself."""
    files = [one for one in sorted(folder.rglob("*")) if one.is_file() and not one.name.startswith("maven-metadata")]
    if not files:
        sys.exit(f"there is nothing in {folder}")
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as out:
        for one in files:
            out.write(one, one.relative_to(folder).as_posix())
    print(f"{len(files)} files, {target.stat().st_size} bytes")


def ask(path, token, body=None, kind=None):
    request = urllib.request.Request(f"{API}/{path}", data=body or b"", method="POST", headers={"Authorization": f"Bearer {token}"})
    if kind:
        request.add_header("Content-Type", kind)
    with urllib.request.urlopen(request, timeout=300) as answer:
        return answer.read().decode()


def send(bundle, name, token):
    """Never twice: if only the answer was lost, there would be two deployments."""
    head = f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="bundle"; filename="bundle.zip"\r\nContent-Type: application/octet-stream\r\n\r\n'
    body = head.encode() + bundle.read_bytes() + f"\r\n--{BOUNDARY}--\r\n".encode()
    query = urllib.parse.urlencode({"name": name, "publishingType": "AUTOMATIC"})
    try:
        return ask(f"upload?{query}", token, body, f"multipart/form-data; boundary={BOUNDARY}").strip()
    except urllib.error.HTTPError as e:
        sys.exit(f"Maven Central refused the upload with {e.code}: {e.read().decode(errors='replace')}")
    except OSError as e:
        sys.exit(f"the upload failed: {e}. Look at {PORTAL} before you try again, it may have arrived.")


def wait(deployment, token, pause):
    failures = 0
    while True:
        time.sleep(pause)
        try:
            answer = json.loads(ask(f"status?id={urllib.parse.quote(deployment)}", token))
            failures = 0
        except (OSError, ValueError) as e:
            failures += 1
            if failures == 6:
                sys.exit(f"nobody says how {deployment} is doing: {e}. See {PORTAL}")
            continue
        if answer.get("deploymentState") == "FAILED":
            sys.exit(f"Maven Central refused {deployment}, and nothing was published:\n{json.dumps(answer.get('errors'), indent=2)}")
        if answer.get("deploymentState") in ("PUBLISHING", "PUBLISHED"):
            return


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--zip", type=Path)
    parser.add_argument("--manifest", type=Path)
    args = parser.parse_args()
    if args.zip:
        return pack(args.folder, args.zip)
    now = release.version()
    if now.endswith("-SNAPSHOT"):
        sys.exit("a snapshot is not released")
    if not args.manifest:
        sys.exit("--manifest is missing, stage.py writes it")
    checked = json.loads(args.manifest.read_text())
    if checked["version"] != now:
        sys.exit(f"{args.manifest} is about {checked['version']}, and this is {now}")
    if changed := stage.differences(checked["files"], stage.everything(args.folder)):
        sys.exit("\n".join(changed))
    user, password = os.environ.get("MAVEN_CENTRAL_USERNAME"), os.environ.get("MAVEN_CENTRAL_PASSWORD")
    if not user or not password:
        sys.exit("MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD must be set")
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    if os.environ.get("GITHUB_ACTIONS"):
        print(f"::add-mask::{token}", flush=True)  # GitHub hides the two secrets in the log, but not this form of them
    bundle = args.folder.with_name(args.folder.name + ".zip")
    pack(args.folder, bundle)
    deployment = send(bundle, f"KiteTorrent {now}", token)
    print(f"{deployment} is uploaded", flush=True)
    wait(deployment, token, float(os.environ.get("MAVEN_CENTRAL_PAUSE", "10")))
    print(f"Maven Central has checked it and is publishing it, see {PORTAL}")


if __name__ == "__main__":
    main()
