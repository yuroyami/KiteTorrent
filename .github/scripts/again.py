#!/usr/bin/env python3
"""Run a command, and run it again if a server did not give it a file.

    again.py COMMAND...     the shell of all steps in the workflows
    again.py self-test

Maven Central answers "too many requests" now and then, because many projects share the machines of GitHub. That
says nothing about this project. It waits longer each time, and gives up after the fifth try.
A failed test, a mistake in the code or a file that does not exist ends it at once. Never use it for a command
that must not run twice, like the upload in release.yml.
"""
import os
import re
import subprocess
import sys
import tempfile
import time

WAITS = [float(one) for one in os.environ.get("AGAIN_WAITS", "30 60 120 240").split()]  # seconds
REFUSED = re.compile("|".join((
    r"Unexpected response code for \S+ Expected: \d+, actual: (?:429|5\d\d)",  # the toolchain
    r"Unable to reach URL \S+ \(reason: (?!.*Unexpected response code)",  # the same, without any answer
    r"Received status code (?:429|5\d\d) from server",  # Gradle
    r"Could not (?:GET|HEAD) '[^']+'\.? *(?:$|.*(?:timed out|reset|refused))",
    r"HTTP Error (?:429|5\d\d)",  # Python
    r"<urlopen error",
)))


def attempt(command):
    """Its exit code, and the first line that says that a download was refused."""
    refused = None
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as running:
        for line in running.stdout:
            sys.stdout.buffer.write(line)
            sys.stdout.flush()
            text = line.decode(errors="replace").rstrip()
            if refused is None and REFUSED.search(text):
                refused = text.strip()
    return running.returncode, refused


def again(command):
    for number, pause in enumerate([*WAITS, None], 1):
        code, refused = attempt(command)
        if code == 0 or refused is None or pause is None:
            return code
        print(f"::warning::Try {number} of {len(WAITS) + 1} failed at a download, the next one is in {pause:g} seconds: {refused[:300]}", flush=True)
        time.sleep(pause)


def self_test():
    url = "https://repo1.maven.org/maven2/a/1/a-1.pom"
    for line, expected in {
        f"Unable to reach URL {url} (reason: java.io.IOException: Unexpected response code for {url} Expected: 200, actual: 429)": True,
        f"Unable to reach URL {url} (reason: java.io.IOException: Unexpected response code for {url} Expected: 200, actual: 404)": False,
        f"Unable to reach URL {url} (reason: java.net.http.HttpTimeoutException: request timed out)": True,
        "Received status code 429 from server: Too Many Requests": True,
        "Received status code 403 from server: Forbidden": False,
        f"> Could not GET '{url}'.": True,
        "Could not find a:a:1.": False,
        "https://repo1.maven.org/maven2: HTTP Error 503: Service Unavailable": True,
        "HTTP Error 404: Not Found": False,
        "=> java.lang.AssertionError: expected 200, but the tracker said 429": False,
    }.items():
        assert bool(REFUSED.search(line)) == expected, line
    WAITS[:] = [0, 0]
    with tempfile.TemporaryDirectory() as folder:
        def tries(says, code, good_after=9):
            """How often a command runs that says and returns this, and what comes out in the end."""
            log = os.path.join(folder, "log")
            open(log, "w").close()
            script = f"import sys; f = open({log!r}, 'a+'); f.write('x'); f.seek(0); n = len(f.read()); print({says!r}); sys.exit({code} if n < {good_after} else 0)"
            result = again([sys.executable, "-c", script])
            return os.path.getsize(log), result
        assert tries("HTTP Error 429", 1) == (3, 1)
        assert tries("HTTP Error 429", 1, good_after=2) == (2, 0)
        assert tries("a test failed", 1) == (1, 1)
        assert tries("HTTP Error 429", 0) == (1, 0)
    print("again.py does what it says")


if __name__ == "__main__":
    if sys.argv[1:] == ["self-test"]:
        self_test()
    elif len(sys.argv) > 1:
        sys.exit(again(sys.argv[1:]))
    else:
        sys.exit(__doc__)
