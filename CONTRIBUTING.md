# Contributing to KiteTorrent

Open work lives in [GitHub Issues](https://github.com/yuroyami/KiteTorrent/issues).
Every issue says how to reproduce the problem and how to prove it is fixed.

[MAINTAINERS.md](MAINTAINERS.md) says who decides, and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) how we treat each
other. A vulnerability goes to [SECURITY.md](SECURITY.md) and never into an issue.

## Your first change

1. Fork and clone the repository. You need nothing else for the JVM: `./kotlin` downloads the compiler and the JDK.
2. Run the core tests, which take a minute or two:

    ```bash
    ./kotlin test -m kitetorrent -p jvm
    ```

3. Pick an issue. Those with the label `good first issue` need no knowledge of the rest. Say in it that you work on
   it. For something that has no issue yet and changes how the library behaves, open one first.
4. Make the change with a test, run [the gate](#the-gate), and open a pull request. The template asks for what a
   reviewer needs. CI runs the rest, and the maintainer reviews it.

A review looks at whether the change does what the issue asks, what happens with hostile input, whether a test
would notice if it broke, and whether the documentation still says what is true. If you used an AI tool, say so,
and only send what you understand and have run.

## Ground rules

- One change, one issue. Reference it in the commit as `Fixes #123`.
- A defect fix ships with the regression test named in its issue. That test must
  fail before the fix and pass after it.
- Do not change generated output under `build/`. It is ignored and rebuilt.
- Do not treat a passing suite as proof against hostile input. Most of the
  current tests use valid fixtures.

## Build requirements

KiteTorrent builds with the Kotlin Toolchain (`./kotlin`). The toolchain downloads its own JDK.

- Xcode, for the Apple targets
- The Android SDK in `ANDROID_HOME`, for the Android targets

## The gate

Run at least the JVM suite before every commit. Run the rest when you touch the
code they cover.

Core and session on the JVM, the widest live coverage there is:

```bash
./kotlin test -p jvm
```

Both modules on Android, as far as this machine can. The tests run on the JVM against the Android code,
and `kitetorrent-session/test@android/android/system` stands in for the system calls:

```bash
./kotlin test -p android
```

The common tests on the Apple simulator. In the engine module these include two engines that exchange
a torrent and tests of real files:

```bash
./kotlin test -p iosSimulatorArm64
```

Core on Node and in a headless Chrome. `./kotlin test` cannot run the JS tests, so this script links
them and runs them. A test that takes longer than two seconds fails:

```bash
python3 .github/scripts/web-tests/run.py --target node --target browser
```

Android artifacts and the sample app:

```bash
./kotlin build -p android
```

Three tests of the session need more loopback addresses than `127.0.0.1`. Linux has them and macOS does not, so there
they do nothing and print `skipped`. CI runs them on Linux.

The tests of both modules on a device or an emulator, in the process of the sample app, which also has to go on
with a download after its process has ended. It takes the device that `adb` sees, or starts an emulator:

```bash
python3 .github/scripts/device.py --emulator 21
```

The iOS sample in the simulator, on a Mac:

```bash
./kotlin build -m ios-sample -p iosSimulatorArm64
```

```bash
python3 .github/scripts/ios_sample.py
```

Everything links for Apple targets. The toolchain builds klibs only, so a script links frameworks from
them. They are for this check, and nobody gets them, see [Swift](docs/platforms.md#from-java-javascript-and-swift):

```bash
./kotlin build -p iosArm64 -p iosSimulatorArm64 -p iosX64
```

```bash
python3 .github/scripts/apple_frameworks.py --build-type release
```

Both modules as they are published, for tests in another project. The Javadoc archives have only a notice in
them, because Maven Central wants one and the toolchain cannot fill it. The API reference is on the site. This
writes to `~/.m2`. [kar-publish](https://github.com/yuroyami/kar-publish), of which `build-plugins/kar-publish` is an
unchanged copy, makes one Kotlin Archive (KAR) of the common code, iOS and JS:

```bash
./kotlin do publishKarToMavenLocal
```

```bash
./kotlin check
```

That last command is the whole verification lifecycle. It runs the tests in debug and release on
every platform this machine can run, plus the plugin checks. It does not run the JS tests.

Source files stay plain text. A stray control byte makes search tools skip the whole file:

```bash
python3 .github/scripts/check_text.py
```

No two public types have the same name, because the Apple compiler would rename one of them:

```bash
python3 .github/scripts/check_names.py
```

Every alert is really sent, `AlertsTest` forces it, and [docs/alerts.md](docs/alerts.md) lists it. With
`--write` this writes that list anew:

```bash
python3 .github/scripts/alerts.py
```

Every setting is either said to work in `EngineSettings.kt`, is read by the engine, and has a test with
`@Proves` that shows what it changes, or its KDoc says that it is not used.
[docs/settings.md](docs/settings.md) lists both kinds. With `--write` this writes that list anew:

```bash
python3 .github/scripts/settings.py
```

The public API is what `kitetorrent/api/` and `kitetorrent-session/api/` record: one file for the JVM and
Android, with the names of the parameters, and one for the other targets. This fails if the build says
something else. If you mean the change, `--write` records it, and it is reviewed with the rest. It
compares the Android artifact if `ANDROID_HOME` is set, and needs no Mac for the Apple targets:

```bash
python3 .github/scripts/api.py
```

`@ExperimentalKiteTorrentApi` is for parts that may still change without notice. What is public only
because another module of ours needs it gets `@InternalKiteTorrentApi`, and is not recorded.

[consumer/](consumer) uses both libraries like an app does, on every target but Android, and on the JVM from Java too. Its tests run with the others.
[samples/android-sample](samples/android-sample) and [samples/ios-sample](samples/ios-sample) are whole apps. `consumer/gradle` runs the same tests against the published
artifacts, with the oldest versions that the documentation names, see [RELEASING.md](RELEASING.md). What must not compile is in `consumer/refused/`:

```bash
python3 .github/scripts/refused.py
```

The Kotlin samples in the documentation compile. Run `./kotlin build -p jvm` before this and the one above:

```bash
python3 .github/scripts/samples.py
```

A warning of the compiler fails the build, but not in code for iOS, where the toolchain causes some itself. `val _ = ` in front of a call says that its result is not needed.
Some mistakes compile without one. detekt finds those that `.github/scripts/lint/detekt.yml` names, once
`./kotlin build -p jvm` has run:

```bash
python3 .github/scripts/lint.py code
```

`lint/baseline.txt` next to that has what is all right, and why. It fails if there is less than that too, and
`--write` records it, so the list only grows if somebody agrees to it in a review. It also fails if a module
depends on something that it does not use, or exports something that its API does not name.

Android lint looks at the libraries and the sample as an app for Android 5 would have them. It needs
`ANDROID_HOME` with the command line tools, and `./kotlin build -m android-sample` before it:

```bash
python3 .github/scripts/lint.py android
```

The format is that of `.editorconfig`, and `--fix` corrects most of it:

```bash
python3 .github/scripts/lint.py style
```

There are three kinds of tests. Unit tests open no socket and wait for no clock, and what depends on time gets a
clock of its own there. Loopback tests, which are the classes that use `liveTest`, `engineTest` or
sockets of their own, talk to this machine only. The
long ones are the two below, and `long.yml` runs them twice a week. No test is tried again when it fails, and none
is switched off for failing now and then.

A test that uses sockets or time has to pass always, not mostly. This runs it 200 times in one process while
every core is busy, and says how often it failed, how long it took, and which files, sockets and threads it left:

```bash
python3 .github/scripts/repeat.py --load 4 TcpServerTest
```

`--loopback` runs all of that kind. The list with the times is in `build/repeat/results.txt`.

This throws made-up inputs at each parser and state machine, guided by the code that they reach. The targets are
in `kitetorrent-session/test@jvm`, each with what has to be true whatever comes in. If you write a parser for
what a stranger sends, add a target:

```bash
python3 .github/scripts/fuzz.py bdecode
```

If it finds something, it prints the input. Fix the cause, and add the line to
`kitetorrent-session/testResources/fuzz/<target>.txt`. The normal tests run everything in there. With
`--seconds 600 --write` it looks for longer and adds the inputs that reached something new.

This measures which lines and branches the tests reach, with unit tests on their own and together with the loopback
tests. It fails if a package loses more than a little, or if less than 80 % of the lines that are new since a
commit are reached:

```bash
python3 .github/scripts/coverage.py --since origin/main
```

`build/coverage/all/index.html` shows each line. If the tests reach more than `coverage.txt` says, record it with
`--write`. Never record less without a reason in the commit message. Code that only Android or iOS has is not
measured. Look at the numbers before a release: they say what was never run, and not whether the rest is right.

The scripts that judge versions test their own rules:

```bash
python3 .github/scripts/api.py self-test
```

```bash
python3 .github/scripts/release.py self-test
```

## What the documentation claims

`docs/status.md` lists what works and which tests show it. A script writes it from `.github/scripts/status.txt`. A
new capability gets a line there. Without a test, the page says *Untested*:

```bash
python3 .github/scripts/status.py
```

Do not write numbers of tests or results into the documentation. This runs a command and keeps its reports in
`build/evidence/`, with the commit, the machine, the times and the hashes. CI runs the tests that way:

```bash
python3 .github/scripts/evidence.py jvm -- ./kotlin test -p jvm
```

## Changelog and releases

A change that a user can notice adds a line to [CHANGELOG.md](CHANGELOG.md) in the same commit. If a line
goes from the recorded API, it belongs under *Breaking*, with what to write instead.
[docs/compatibility.md](docs/compatibility.md) has the rules.

The version stands in `library.module-template.yaml`. This checks that everything that repeats it agrees,
and that the version suits what changed since the last tag:

```bash
python3 .github/scripts/release.py
```

[RELEASING.md](RELEASING.md) is how a version gets out.

## Licenses and dependencies

A source file begins with who has written it. If it follows a file of libtorrent, it names that file, see
[PROVENANCE.md](PROVENANCE.md). This checks the headers and the copies of the license in the artifacts:

```bash
python3 .github/scripts/licenses.py
```

The toolchain has no lock file, so `dependencies.sha256` has the hash of each file that a build downloads,
and this compares the caches with it after a build. If you change a version, look at what else came with it,
and record it with `--write`. A `.pom` or `.module` of another version of something in the list is only
mentioned, because it has no code. A Mac needs other compilers than Linux, and they are added the same way:

```bash
python3 .github/scripts/dependencies.py
```

This asks a public database whether a vulnerability is known in any of them:

```bash
python3 .github/scripts/vulnerabilities.py
```

`docs/requirements.txt` is made from `requirements.in`, which says how. The `kotlin` script has the version and
the hash of the toolchain, and `./kotlin update` changes both. Workflows name an action by its commit.

## Taking something from libtorrent

[PROVENANCE.md](PROVENANCE.md) names the one version that we follow. When libtorrent releases another one, the
maintainer reads its changelog and opens an issue for each fix that matters here, above all for what a stranger can
trigger. Nothing is taken over just because it is newer.

Read the C++ code for the behavior, and write Kotlin. Name the file and its authors in the first lines, take over its
tests or their cases, and say in a comment where we do something else and why. The review compares both.

## Speed

A change that is about speed needs numbers from before and after it. The benchmarks, how to compare
two runs and the recorded baselines are in [benchmark/](benchmark/README.md). They are not part of
the gate, but this checks that the comparison notices a regression:

```bash
python3 .github/scripts/benchmark.py self-test
```

## Documentation

The guide site and the API reference both build locally:

```bash
./kotlin do dokka
```

```bash
./kotlin do dokkaSite
```

```bash
pip install --require-hashes -r docs/requirements.txt && mkdocs build --strict
```

Copy `build/dokka/html` to `site/api`, and this finds links that lead nowhere:

```bash
python3 .github/scripts/site.py site
```

## Running the suites cleanly

- The x64 simulator tests cannot run on an Apple silicon host. Only the x64
  frameworks link there.

- A test that needs sockets goes to `test@jvmAndAndroid` of the engine module. If it needs nothing from Java, put
  it into `test`, and then it runs for iOS too.
- Such a test runs in `liveTest { network, scope -> }`, which closes both whatever happens. It ends the test
  after a minute. Do not raise a limit to make a test pass. Find out what it waits for.
- A test function returns nothing. JUnit leaves out one that does, so the suite fails if there is one, see
  `testResources`. Write `fun name(): Unit = runBlocking {` if the last line has a value.

## Reporting a defect

A vulnerability goes to [SECURITY.md](SECURITY.md) instead.

Include the reproduction, not the symptom: the input, the exact commands, and
what you expected against what happened. Never paste a personal file path or the
name of a real torrent. Build a synthetic fixture instead, or describe the class
of file.
