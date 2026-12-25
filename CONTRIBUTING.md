# Contributing to KiteTorrent

Open work lives in [GitHub Issues](https://github.com/yuroyami/KiteTorrent/issues).
Every issue says how to reproduce the problem and how to prove it is fixed.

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

Everything links for Apple targets. The toolchain builds klibs only, so a script links frameworks from
them. They are for this check, and nobody gets them, see [Swift](docs/platforms.md#from-java-javascript-and-swift):

```bash
./kotlin build -p iosArm64 -p iosSimulatorArm64 -p iosX64
```

```bash
python3 .github/scripts/apple_frameworks.py --build-type release
```

Publication metadata. This command writes both modules, with their POM and Gradle module files, to
`~/.m2`:

```bash
./kotlin publish mavenLocal -m kitetorrent-session --transitive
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

[consumer/](consumer) uses both libraries like an app does, on every target but Android, and on the JVM from Java too. Its tests run with the others. For Android there is
[samples/android-sample](samples/android-sample). What must not compile is in `consumer/refused/`:

```bash
python3 .github/scripts/refused.py
```

The Kotlin samples in the documentation compile. Run `./kotlin build -p jvm` before this and the one above:

```bash
python3 .github/scripts/samples.py
```

The scripts that judge versions test their own rules:

```bash
python3 .github/scripts/api.py self-test
```

```bash
python3 .github/scripts/release.py self-test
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

To release, see that `api.py` finds nothing, and set the version. The script then names the places that still say
that there is no release. Commit, publish to `~/.m2`, add the tag, and check all of it:

```bash
python3 .github/scripts/release.py --set 0.1.0
```

```bash
./kotlin publish mavenLocal -m kitetorrent-session --transitive
```

```bash
python3 .github/scripts/release.py --tag v0.1.0 --published ~/.m2/repository
```

Then `--set 0.1.1-SNAPSHOT` begins the next one.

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
mkdocs build --strict
```

## Running the suites cleanly

- The x64 simulator tests cannot run on an Apple silicon host. Only the x64
  frameworks link there.

- A test that needs sockets goes to `test@jvmAndAndroid` of the engine module. If it needs nothing from Java, put
  it into `test`, and then it runs for iOS too.
- A test function returns nothing. JUnit leaves out one that does, so the suite fails if there is one, see
  `testResources`. Write `fun name(): Unit = runBlocking {` if the last line has a value.

## Reporting a defect

Include the reproduction, not the symptom: the input, the exact commands, and
what you expected against what happened. Never paste a personal file path or the
name of a real torrent. Build a synthetic fixture instead, or describe the class
of file.
