# KiteTorrent

A BitTorrent engine written entirely in Kotlin. Use it to download or seed torrents
from shared Kotlin Multiplatform code. It is a Kotlin reimplementation of
[libtorrent](https://github.com/arvidn/libtorrent) 2.0.12, and it covers downloads,
seeding, magnet links, a DHT node, µTP, encryption and proxies.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the
direction and review of its author.</sub>

[![Docs](https://img.shields.io/badge/docs-yuroyami.github.io-1f6feb)](https://yuroyami.github.io/KiteTorrent/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Targets](https://img.shields.io/badge/targets-Android%20|%20iOS%20|%20Kotlin%2FJVM%20|%20Kotlin%2FJS-success)](#targets)
[![License](https://img.shields.io/badge/license-BSD--3--Clause-lightgrey)](#license-and-credits)

**[Documentation](https://yuroyami.github.io/KiteTorrent/)** · a guide per task, plus
the generated API reference.

## What you get

There is no JNI, no cinterop and no bundled native binary. The protocol stack, the
piece picker, the DHT, the trackers and the session loop are all `.kt` files. They
compile for Android, iOS and Kotlin/JVM. The parts that do not need a socket also compile
for Kotlin/JS.

KiteTorrent ships as two artifacts. `kitetorrent` is everything that is pure
computation: bencoding, hashing, `.torrent` and magnet parsing, the wire-protocol
codec, the piece picker, the DHT data structures. Its only dependency is
`kotlin-stdlib`. `kitetorrent-session` is the live engine: sockets, disk, trackers and
a DHT node. It adds coroutines, `ktor-network`, `ktor-client-core` and `kotlinx-io`. There is no
stdlib-only way to open a socket, so the core does not have one.

Downloads, seeding and magnet links work end to end between two engines over real
sockets. [What works](docs/status.md) lists every capability with the tests that show it,
and [Limits](#limits) has what you should know before you build against it.

```kotlin
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

val engine = KiteTorrentEngine(
    scope,
    // For https:// trackers. The engine speaks http:// and udp:// by itself.
    https = HttpsClient.default(),
    enableDht = true,
    enableUtp = true,
)
engine.start()
// The DHT needs somebody to begin with. Without this it finds nobody.
engine.bootstrapDht(listOf(HostPort("router.bittorrent.com", 6881), HostPort("dht.libtorrent.org", 25401)))

val torrent = TorrentInfo.parse(bytes)
val session = engine.addTorrent(
    torrent,
    FileDiskIo(torrent.storage, "/downloads"),
)

// Everything that happens to the torrent comes as an event.
scope.launch {
    session.events.collect { event ->
        if (event is TorrentEvent.PieceVerified) println("piece ${event.piece} verified")
    }
}

scope.launch {
    while (!session.isFinished()) {
        println("${(session.progress() * 100).toInt()}%")
        delay(1_000)
    }
}
```

## Install

KiteTorrent is not on Maven Central. It is versioned `0.0.1-SNAPSHOT` and consumed
through `mavenLocal()`, so publish it yourself first:

```bash
./kotlin do publishKarToMavenLocal
```

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            // Pure core: bencode, crypto, torrents, protocol, DHT data structures.
            implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")

            // Live engine: sessions, peers, trackers, transports, disk.
            implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
        }
        // HttpsClient.default() needs a ktor engine for https:// trackers and web seeds.
        androidMain.dependencies { implementation("io.ktor:ktor-client-cio:3.6.3") }
        jvmMain.dependencies { implementation("io.ktor:ktor-client-cio:3.6.3") }
        iosMain.dependencies { implementation("io.ktor:ktor-client-darwin:3.6.3") }
    }
}
```

For Kotlin/JS and iOS you need Kotlin 2.5.0, or the Kotlin Toolchain 0.15.0, because both libraries are
[Kotlin Archives](docs/platforms.md#what-your-build-needs). The JVM and Android are fine with Kotlin 2.4.

Before the first release anything can change. [CHANGELOG.md](CHANGELOG.md) says what did, and
[docs/compatibility.md](docs/compatibility.md) what later versions may break.

`mavenLocal()` has to be in your `repositories { }` block. KiteTorrent builds with
the Kotlin Toolchain (`./kotlin`), which downloads its own JDK. Android steps need
the Android SDK in `ANDROID_HOME`.

## What it does

### In an app for Android or iOS

An Android app has to declare `android.permission.INTERNET` itself, and neither system lets an app
write to a path like `/downloads`. [Android and iOS apps](docs/mobile.md) has the permissions, the
places for files and what to do in the background. [samples/android-sample](samples/android-sample)
and [samples/ios-sample](samples/ios-sample) are small apps.

### Download from a magnet link

`addMagnet` pools peers from the DHT and the magnet's trackers. It fetches the metadata
over `ut_metadata` (BEP-9/10), then starts a normal download. It throws an `EngineException`
that says why when no peer will supply the metadata.

```kotlin
val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:0496aa38...")
val session = engine.addMagnet(magnet) { info ->
    FileDiskIo(info.storage, "/downloads")
}
```

There is a second overload, `addMagnet(magnet, peers, diskFactory)`. It skips peer
discovery and fetches the metadata from the `List<HostPort>` you pass.

### Seed a torrent you already have

Add the torrent with a disk pointed at the existing files. They are hashed, and what matches
is seeded.

```kotlin
val session = engine.addTorrent(torrent, FileDiskIo(torrent.storage, "/srv/data"))
println(session.state)   // SEEDING if nothing is missing
```

Uploads run on periodic choke rounds. Each round ranks the interested peers by transfer
rate and fills the upload slots with the fastest ones. One of the slots rotates between the
remaining peers, so a new peer can show what speed it offers.

### Encrypt peer connections

Message Stream Encryption works in both directions. Two settings drive it. The engine
inspects each inbound connection first. A connection that opens with a plaintext
BitTorrent handshake stays unencrypted, unless the policy forbids plaintext. Every
other inbound connection goes through the encrypted handshake.

```kotlin
val settings = SettingsPack().apply {
    setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_FORCED)
    setInt(IntSetting.IN_ENC_POLICY, EncPolicy.PE_FORCED)
}
val engine = KiteTorrentEngine(scope, settings = settings)
```

`PE_ENABLED` (the default) prefers encryption and accepts plaintext when the peer
cannot encrypt. `PE_FORCED` refuses plaintext. `PE_DISABLED` refuses encryption.

### Go through a proxy

SOCKS5, SOCKS4/4a and HTTP CONNECT are all implemented. Configure them through
`SettingsPack`, or with `engine.setSocks5Proxy(...)` and the like. With SOCKS5, the DHT,
µTP and UDP trackers go through the proxy as well. The other two cannot carry UDP, so
these stop. Nothing ever goes around a proxy that is set.

```kotlin
val settings = SettingsPack().apply {
    setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
    setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
    setInt(IntSetting.PROXY_PORT, 1080)
}
val engine = KiteTorrentEngine(scope, settings = settings, enableDht = true, enableUtp = true)
```

`https://` trackers and web seeds use your ktor client. With a proxy set they are refused,
unless the client has the same proxy and you pass `HttpsClient.owned(client, goesThroughProxy = true)`.

### Read and build torrents without an engine

The core artifact alone parses `.torrent` files and magnet URIs, hashes data and
produces v1, v2 and hybrid torrents. This is the part that runs in the browser.

```kotlin
val info = TorrentInfo.parse(bytes)
println("${info.name}: ${info.numFiles} files, ${info.totalSize} bytes")
println(info.infoHashHex())

val creator = CreateTorrent(storage, TorrentFormat.V1).addTracker("udp://tracker.example:6969")
pieceHashes.forEachIndexed { i, h -> creator.setHash(i, h) }
val torrentBytes = creator.generateBuffer()
```

## Targets

| Target | `kitetorrent` | `kitetorrent-session` |
| --- | :-: | :-: |
| Android (5.0 or later, API level 21) | yes | yes |
| iOS arm64 | yes | yes |
| iOS simulator arm64 | yes | yes |
| iOS x64 | yes | yes |
| Kotlin/JVM (Java 11 or later) | yes | yes |
| Kotlin/JS (IR, browser and Node) | yes | no |

For Android 5 and 6 your app needs core library desugaring, see [docs/mobile.md](docs/mobile.md#android).

The session module has no Kotlin/JS target. Browsers expose no raw TCP or UDP socket, so
a BitTorrent session cannot run there. The core still compiles for it, so parsing,
hashing and torrent creation work in the browser.

KiteTorrent is a library for Kotlin. There is no facade for Java and no npm package, so
code in Java, JavaScript, TypeScript or Swift needs a layer in Kotlin that you write. See
[Platform support](docs/platforms.md#from-java-javascript-and-swift).

## Limits

- `progress()` counts pieces and not bytes, over the files you want.
- There is no threaded disk cache. Writes go straight through to the file handle
  under a per-file mutex. There is no batching either.
- There are fewer alerts than in libtorrent. [All of them](docs/alerts.md) are really sent.
- Nothing has been run on a real phone. [Platform support](docs/platforms.md#how-each-target-is-tested)
  says what is tested where.
- Nothing is published to Maven Central yet.

## Testing

The tests of both modules run on the JVM, and for Android on a build machine and on emulators. On an
iOS simulator run all but those that need Java, and on Kotlin/JS those of the core. [What works](docs/status.md) names the tests for each capability.

The suites check their results against published reference data: FIPS vectors for
SHA-1/256/512, RFC 8032 for ed25519, real `.torrent` files whose info-hashes are
cross-checked against an independent implementation, and BEP golden bytes for the DHT,
ut_pex and the UDP tracker.

```bash
./kotlin test -m kitetorrent -p jvm            # pure-core suite
./kotlin test -m kitetorrent-session -p jvm    # engine suite incl. the loopback runs
```

The second suite has the tests in which whole engines exchange torrents over real sockets on this
machine: over TCP and µTP, encrypted, through proxies, from magnet links and with peers that misbehave.
Parsers and state machines are fuzzed as well. [CONTRIBUTING.md](CONTRIBUTING.md#the-gate) has the rest.

[ci.yml](.github/workflows/ci.yml) runs these and all other tests on push, and keeps the
[results](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml).

## License and credits

KiteTorrent is a derivative work of **libtorrent** by Arvid Norberg and contributors,
distributed under the **BSD-3-Clause** license. Each source file names the files of libtorrent
that it follows and their authors, and [PROVENANCE.md](PROVENANCE.md)
lists them all. The Kotlin code and the architecture around it use the same terms. This is an independent reimplementation. It is not
affiliated with or endorsed by the original project.

Part of the Kite family: [KiteCore](https://github.com/yuroyami/KiteCore),
[KitePDF](https://github.com/yuroyami/KitePDF).
