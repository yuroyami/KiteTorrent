#!/usr/bin/env python3
"""Run the JS tests in Node and in a headless browser.

`./kotlin test` cannot run the JS tests. This script links the tests with the toolchain, then runs them
in Node through runner.mjs, or in Chrome through a page that this script serves. A test that takes
longer than two seconds fails in both. The wasmJs and wasmWasi paths stay for a module that adds those platforms.
"""
import argparse
import glob
import http.server
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading

ROOT = Path(__file__).resolve().parents[3]
HERE = Path(__file__).resolve().parent
MODULES = ("kitetorrent", "consumer")
PLATFORMS = ("js",)
ARTIFACTS = ROOT / "build/artifacts/CompiledWebArtifact"
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")


def node():
    """Node from PATH, else the one the Kotlin Toolchain downloaded."""
    found = shutil.which("node")
    if found:
        return found
    downloaded = sorted(glob.glob(str(CACHE / "extract.cache/*node-v*/bin/node")))
    if downloaded:
        return downloaded[-1]
    raise RuntimeError(f"No node executable on PATH or in {CACHE}")


def run(*args, capture=False, env=None):
    print("Running " + " ".join(str(a) for a in args[:3]) + (" ..." if len(args) > 3 else ""), flush=True)
    result = subprocess.run([str(a) for a in args], cwd=ROOT, text=True, check=not capture, env=env,
                            stdout=subprocess.PIPE if capture else None, stderr=subprocess.STDOUT if capture else None)
    return result


def kotlin(*args):
    run(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin"), *args)


def browser():
    """Chrome or Chromium: $CHROME_BIN, else the first one found."""
    names = ("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "chrome")
    candidates = [os.environ.get("CHROME_BIN"), *(shutil.which(n) for n in names),
                  "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/opt/pw-browsers/chromium"]
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return candidate
    raise RuntimeError("No Chrome or Chromium found. Set CHROME_BIN to its executable.")


def js_tests(module, executable, targets):
    kotlin("task", f":{module}:linkJsTest")
    entry = ARTIFACTS / f"{module}jsTestrelease/kotlin-output/{module}_test.mjs"
    if "node" in targets:
        run(executable, HERE / "runner.mjs", entry)
    if "browser" in targets:
        browser_tests(module, entry)


PAGE = """<!DOCTYPE html><meta charset="utf-8"><script type="module">
const lines = [];
let counts = null;
try {
  const { runTests } = await import("/harness.mjs");
  counts = await runTests("/tests/ENTRY", (line) => lines.push(line));
} catch (error) {
  lines.push(String(error?.stack ?? error));
}
await fetch("/result", { method: "POST", body: JSON.stringify({ counts, lines }) });
</script>"""


def browser_tests(module, entry):
    """Serve the linked tests on loopback and let a headless Chrome run them and post the result."""
    result = {}
    done = threading.Event()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            path = self.path.split("?")[0]
            if path == "/":
                self.reply("text/html", PAGE.replace("ENTRY", entry.name).encode())
            elif path == "/harness.mjs":
                self.reply("text/javascript", (HERE / "harness.mjs").read_bytes())
            elif path.startswith("/tests/") and (entry.parent / path[7:]).resolve().is_relative_to(entry.parent) \
                    and (entry.parent / path[7:]).is_file():
                self.reply("text/javascript", (entry.parent / path[7:]).read_bytes())
            else:
                self.send_error(404)

        def do_POST(self):
            result.update(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
            self.reply("text/plain", b"")
            done.set()

        def reply(self, kind, body):
            self.send_response(200)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as profile:
        print("Running the tests in a headless browser", flush=True)
        chrome = subprocess.Popen(
            [browser(), "--headless=new", "--no-sandbox", "--disable-gpu", "--no-first-run", "--no-proxy-server",
             f"--user-data-dir={profile}", f"http://127.0.0.1:{server.server_port}/"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            finished = done.wait(timeout=600)
        finally:
            chrome.terminate()
            chrome.wait(timeout=30)
            server.shutdown()
    for line in result.get("lines", []):
        print(line, flush=True)
    counts = result.get("counts")
    if not finished or not counts or counts["failed"] or not counts["passed"]:
        raise RuntimeError(f"browser tests of {module} failed" + ("" if finished else ": no result after 600 s"))


def wasm_tests(module, platform, executable):
    task = platform[0].upper() + platform[1:]
    kotlin("task", f":{module}:link{task}TestDebug")
    entry = ARTIFACTS / f"{module}{platform}Testdebug/kotlin-output/{module}_test.mjs"
    script = f"const tests = await import({entry.as_uri()!r}); tests.startUnitTests();"
    result = run(executable, "--input-type=module", "-e", script, capture=True)
    # kotlin-test for Wasm reports in the TeamCity service message format.
    output = result.stdout
    finished = len(re.findall(r"##teamcity\[testFinished ", output))
    failed = re.findall(r"##teamcity\[testFailed name='([^']*)' message='([^']*)'", output)
    ignored = len(re.findall(r"##teamcity\[testIgnored ", output))
    for name, message in failed:
        print(f"Failed {name}: {message}", flush=True)
    print(f"{module} {platform}: {finished - len(failed)} passed, {len(failed)} failed, {ignored} ignored", flush=True)
    if result.returncode != 0 or finished == 0:
        print(output[-4000:], flush=True)
    if result.returncode != 0 or failed or finished == 0:
        raise RuntimeError(f"{platform} tests of {module} failed")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--platform", choices=PLATFORMS, action="append",
                        help="run one platform; repeat it for more (default: all three)")
    parser.add_argument("--target", choices=("node", "browser"), action="append",
                        help="where to run the JS tests; repeat it for more (default: node)")
    args = parser.parse_args()
    platforms = args.platform or PLATFORMS
    executable = node()
    for module in MODULES:
        for platform in platforms:
            if platform == "js":
                js_tests(module, executable, args.target or ["node"])
            else:
                wasm_tests(module, platform, executable)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
