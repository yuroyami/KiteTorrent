# Platform support

KiteTorrent ships as two artifacts. The pure core (`kitetorrent`) is computation only and also compiles for Kotlin/JS, so it runs in the browser. The live session engine (`kitetorrent-session`) does real networking and disk I/O, so it runs everywhere a raw socket exists: Android, iOS and Kotlin/JVM, but not Kotlin/JS.

## Target matrix

The split follows one hard line: anything that is pure computation lives in the core; anything that needs a socket, a timer, or a file lives in the session. That line decides where each artifact can run.

| Platform | Core (`kitetorrent`) | Session (`kitetorrent-session`) |
|---|:-:|:-:|
| **Android** | yes | yes |
| **iOS arm64** | yes | yes |
| **iOS Simulator** (arm64) | yes | yes |
| **iOS x64** (Simulator) | yes | yes |
| **Kotlin/JVM** | yes | yes |
| **Kotlin/JS** (IR, browser and Node) | yes | no |

## What your build needs

| | At least |
|---|---|
| Java, to run it on Kotlin/JVM | 11 |
| Android, on the device | 5.0 (API level 21). Below 7.0 (24) your build has to do more, and the Kotlin Toolchain cannot, see [Android](mobile.md#android). |
| Android, `compileSdk` | nothing, the artifacts do not set one. Tested with 35. |
| Gradle and the Android Gradle plugin | nothing by themselves. Tested with Gradle 9.8 and the plugin 9.0. |
| Kotlin compiler, for Kotlin/Native and Kotlin/JS | 2.5, which is the first that reads a Kotlin Archive. The Kotlin Toolchain does from 0.15 on. |
| Kotlin compiler, for Kotlin/JVM and Android | 2.4, which can read what 2.5 writes |
| iOS, on the device | 15.0, which is what Kotlin/Native 2.5 supports |
| Node, for Kotlin/JS | 20 |

Both libraries are Kotlin Archives (KAR). `kitetorrent` and `kitetorrent-session` each have one file with the common code, iOS and, for the core, JS. The JVM and Android have modules of their own, `kitetorrent-jvm` and `kitetorrent-android`, and Gradle finds them by itself. Any build tool that reads Gradle module metadata or Maven POMs can use those two. For a build without Gradle metadata, such as Maven, name the `-jvm` module.

The Kotlin Toolchain 0.15.0 does not notice that an archive has changed under the same version. If you publish a snapshot to your machine again, give it another version. Before a release, scripts check that no class in them needs a newer Java than the one in this table, and that a Gradle project with these compilers can use them. A higher number here is a change that [Versions and compatibility](compatibility.md) describes.

## How each target is tested

A target in the first table compiles and is published. That is not the same as proven, so this is what runs on each one:

| | Shared tests | Tests with real sockets and files | An app that uses the library |
|---|---|---|---|
| **Kotlin/JVM** | all | all | the tests in `consumer/`, also from Java |
| **Android** | all, on the build machine and on emulators with the oldest and the newest Android | the same. On the build machine there are substitutes for a few calls to the system. Below Android 8 the few tests that need `java.nio.file` are left out. | the sample app on both emulators: it downloads, its process ends, and it goes on |
| **iOS** | all, on an arm64 simulator | two engines that exchange a torrent, files, a full disk, on an arm64 simulator. Most of the tests with sockets need Java. | `consumer/`, and the sample app: it downloads, leaves the screen, ends, and goes on. Both on an arm64 simulator |
| **Kotlin/JS** | all of the core, in Node and Chrome | none, there are none | the tests in `consumer/`, in Node |

So Kotlin/JVM is where most is known. If something does not work on a device, please [open an issue](https://github.com/yuroyami/KiteTorrent/issues). There is no device lab, so no phone has run it. [CI](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml) runs all of this on every push.

[Android and iOS apps](mobile.md) says what an app has to bring: permissions, places for files, and what happens in the background.

## Dependencies

The core depends on `kotlin-stdlib` and nothing else. The session adds `kotlinx.coroutines`, `ktor-network`, `ktor-client-core` and `kotlinx-io`. It brings no ktor engine, so your app picks one for `https://`. See [Getting started](getting-started.md).

## From Java, JavaScript and Swift

KiteTorrent is a library for Kotlin code, and the target names say so.

**Java.** The bytecode is ordinary, and pure parts such as `TorrentInfo.Companion.parse(bytes)` can be called from Java as they are. The engine cannot be used that way with any comfort: it is made of `suspend` functions, flows and default arguments. There is no Java facade, and none is planned. If your application is in Java, write the part that talks to the engine in Kotlin, and give it the interface that you want.

**JavaScript and TypeScript.** The Kotlin/JS artifact is for Kotlin/JS projects. It exports nothing to plain JavaScript, has no TypeScript definitions and is not on npm. For those, export what you need from a Kotlin/JS module of your own with `@JsExport`.

**Swift.** The Apple targets are Kotlin libraries as well, and the project publishes no frameworks. Put both artifacts into *one* framework of your own shared module, with a small class that Swift calls, as [samples/ios-sample](https://github.com/yuroyami/KiteTorrent/tree/main/samples/ios-sample) does. With a framework for each, `TorrentInfo` would exist twice, and Swift could not pass one to the other.

## Why the boundary exists

BitTorrent is a networking protocol. Running a session means opening TCP and UDP sockets, driving timers, and reading and writing files concurrently, and the Kotlin standard library has no API for any of those. There is no stdlib-only way to open a socket.

The two artifacts draw the line there:

`kitetorrent` (the core)
: Bencoding, hashing, `.torrent` and magnet parsing, the wire-protocol codec, the piece picker, DHT data structures, settings, alerts, and crypto. All pure computation. No sockets, no files, no coroutines. This is why it can target Kotlin/JS: the browser has no raw TCP or UDP, but it does not need any.

`kitetorrent-session` (the engine)
: The live session loop, peer connections, trackers, the DHT node, µTP, port mapping, and disk I/O. Built on coroutines for concurrency, `ktor-network` for sockets, and `kotlinx-io` for buffers. None of that maps onto a browser, so the session has no Kotlin/JS target.

!!! note "No Kotlin/JS or Kotlin/Wasm for the session"
    Browsers do not expose raw TCP or UDP sockets, so a BitTorrent session cannot run there. The core compiles for Kotlin/JS so you can parse `.torrent` files, decode magnet links, hash data, and build torrents in the browser. The engine that talks to peers stays on Android, iOS and Kotlin/JVM. Neither module has a Kotlin/Wasm target.

## What each artifact gives you

### `kitetorrent`: the pure core

No external runtime dependencies beyond `kotlin-stdlib`. The only platform code is the call to the system's random generator. On JavaScript that is `globalThis.crypto`, which every current browser and Node 20 or later provide; without it the core throws instead of falling back to a weak source. Use it when you need to read or produce torrent metadata without connecting to anything:

```kotlin
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.MagnetUri

val info = TorrentInfo.parse(bytes)
println("${info.name}: ${info.numFiles} files, ${info.totalSize} bytes")

val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:0496aa38...")
println(magnet.infoHashHex())
```

Bencoding, SHA-1/256/512, ed25519, the piece picker, DHT routing tables, the wire codec, and settings all live here. This artifact runs on every target in the matrix, the browser included.

### `kitetorrent-session`: the live engine

Add this when you actually want to download or seed. It depends on the core (transitively, via `api`) plus coroutines, `ktor-network`, `ktor-client-core` and `kotlinx-io`. You drive it from a `CoroutineScope`:

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

val engine = KiteTorrentEngine(
    scope,
    https = HttpsClient.default(),
    enableDht = true,
)
engine.start()

val torrent = TorrentInfo.parse(bytes)
val session = engine.addTorrent(
    torrent,
    FileDiskIo(torrent.storage, "/downloads"),
    resume = null,
)

// Everything that happens to the torrent comes as an event.
scope.launch {
    session.events.collect { event ->
        if (event is TorrentEvent.PieceVerified) println("piece ${event.piece} verified")
    }
}
```

The session module covers the engine, the per-torrent session, peer connections, HTTP and UDP trackers, a live DHT node, µTP (BEP-29), UPnP, and NAT-PMP. It targets Android, iOS and Kotlin/JVM.

`https://` trackers and web seeds need a ktor client engine in your build. See [Getting started](getting-started.md) for the dependency set.

## What libtorrent has and KiteTorrent does not

None of these is planned. If you need one of them, please [open an issue](https://github.com/yuroyami/KiteTorrent/issues). Where you can still ask for one, you hear that it does not work.

| Feature | What happens if you ask for it |
|---|---|
| Local service discovery (LSD) on iOS | `enable_lsd` does nothing there, because iOS lets an app use multicast only with an entitlement from Apple. Use `connect` for peers that you know of. |
| I2P | `ProxyType.I2P_PROXY` throws an `IllegalArgumentException`, and the proxy stays as it was. The other I2P settings are returned as without effect. Resume data of an I2P torrent throws an `UnsupportedResumeException`. |
| Hole punching (BEP 55) | There is no setting. The engine does not offer it to peers. The core reads and writes the flag in peer exchange messages, because it is part of their format. |
| SSL torrents, and TLS between peers | `addTorrent` and `addMagnet` throw a `TorrentException` with `REQUIRES_SSL_CONNECTION`. The core can create such a torrent, and `TorrentInfo.sslCertificate` shows the certificate. |
| Port Control Protocol (PCP) | There is no setting. Ports are mapped with UPnP and NAT-PMP. |
| Plugins | There is no interface for them. The extensions are `ut_metadata` and `ut_pex`. |
| Peer classes | There is no interface for them. Limits are for the engine and for each torrent. |
| Disk cache, `mmap` and settings for disk threads | The settings are returned as without effect. A `DiskIo` of your own can do what you want. |

[Every setting](settings.md) has all the settings without an effect.

## Disk I/O

The session reads and writes piece data through the `DiskIo` interface. It is a suspending contract: `read`, `write`, `hashPiece`, `flush`, `close`, and friends. Two implementations ship in the session module, and a third for Android.

`InMemoryDiskIo`
: Keeps everything in memory. No files touched. Useful for tests and for transient transfers where you never want to persist data.

`FileDiskIo`
: The real backend, writing to actual files on disk. Construct it with the torrent's `FileStorage` and a base path. It picks the platform's dispatcher for blocking calls itself:

```kotlin
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo

val disk = FileDiskIo(
    storage = torrent.storage,
    basePath = "/downloads",
)
```

Random-access file I/O is the one place the session reaches for a platform syscall, and it does so through a tiny `expect`/`actual`: `RandomAccessFile` on Kotlin/JVM and Android, POSIX file calls on iOS. An error of any of these calls reaches you, so a full disk stops the torrent and does not look like a bad peer. Everything above that line, including the hashing and the piece bookkeeping, stays in common code.

`DocumentDiskIo`
: For Android only. It writes into documents that your app opens, for example in a folder that the user has picked. See [Android and iOS apps](mobile.md#where-the-files-go).

!!! tip "Pick the disk per torrent for magnets"
    `addMagnet` does not know the file layout until metadata arrives, so it takes a factory instead of a ready disk: `addMagnet(magnet) { info -> FileDiskIo(info.storage, "/downloads") }`. The engine calls your factory once the `TorrentInfo` is fetched.

## Build requirements

KiteTorrent builds with the Kotlin Toolchain (`./kotlin`). The toolchain downloads its own JDK.
Android steps need the **Android SDK** in `ANDROID_HOME`.

Common commands:

=== "Test the core"

    ```bash
    ./kotlin test -m kitetorrent -p jvm
    ```

=== "Test the engine"

    ```bash
    ./kotlin test -m kitetorrent-session -p jvm
    ```

=== "Build everything"

    ```bash
    ./kotlin build
    ```

The engine tests include loopback integration runs over real sockets: a TCP download from a seeder, two engines exchanging a torrent (and again entirely over µTP), a `ut_metadata` magnet fetch, and a full magnet download between two engines.

## Installation

KiteTorrent is published as `0.0.1-SNAPSHOT` and is consumed today through `mavenLocal`. It is not on Maven Central yet. Publish the snapshot to your local repository, then depend on it:

```bash
./kotlin do publishKarToMavenLocal
```

=== "Kotlin (KMP)"

    Make sure `mavenLocal()` is in your repositories, then add the artifacts to `commonMain`:

    ```kotlin
    kotlin {
        sourceSets {
            commonMain.dependencies {
                // The pure core (Android, iOS, Kotlin/JVM, Kotlin/JS)
                implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")

                // The live engine (Android, iOS, Kotlin/JVM; not Kotlin/JS)
                implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
            }
        }
    }
    ```

=== "Android or Kotlin/JVM only"

    Add to your regular `dependencies { }` block:

    ```kotlin
    implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")
    implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
    ```

If you only parse torrents or build them (no peers), depend on `kitetorrent` alone and skip the session entirely. That is also the only way to use KiteTorrent in the browser.

## Related

- [Getting started](getting-started.md): wire up an engine and start a download
- [Downloading](downloading.md): the full download flow, piece by piece
- [Magnets](magnets.md): fetch metadata from a magnet link, then download
- [Core toolkit](core-toolkit.md): parsing, hashing, and bencoding without the engine
- [Android and iOS apps](mobile.md): permissions, storage and the background
- [What works](status.md): each capability, and the tests that show it
- [About](about.md): the current limits
- [API reference](https://yuroyami.github.io/KiteTorrent/api/)
