<p>
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
  <img src="art/readme/hero-light.svg" width="100%" alt="KiteTorrent. A dandelion as large as a planet rises behind the hills. Its seeds drift away, and a small person flies one of them like a kite.">
</picture>
</p>

KiteTorrent is a BitTorrent engine for Kotlin Multiplatform. Your shared code downloads and seeds torrents
on Android, iOS and the JVM. It does not wrap a C++ library: it is
[libtorrent](https://github.com/arvidn/libtorrent) 2.0.12, implemented again in Kotlin.

[![Maven Central](https://img.shields.io/maven-central/v/io.github.yuroyami/kitetorrent-session?style=flat-square&label=Maven%20Central&color=17935B)](https://central.sonatype.com/artifact/io.github.yuroyami/kitetorrent-session)
[![CI](https://img.shields.io/github/actions/workflow/status/yuroyami/KiteTorrent/ci.yml?branch=main&style=flat-square&label=CI&color=17935B)](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-BSD--3--Clause-17935B?style=flat-square)](LICENSE)

**[Documentation](https://yuroyami.github.io/KiteTorrent/)** ·
[Getting started](docs/getting-started.md) ·
[What works](docs/status.md) ·
[Changelog](CHANGELOG.md)

```kotlin
val engine = KiteTorrentEngine(scope, https = HttpsClient.default(), enableDht = true)
engine.start()
engine.bootstrapDht(listOf(HostPort("router.bittorrent.com", 6881)))

val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:0496aa38...")
val session = engine.addMagnet(magnet) { info -> FileDiskIo(info.storage, "/downloads") }

session.events.collect { event ->
    if (event is TorrentEvent.PieceVerified) println("piece ${event.piece} is here")
}
```

When the last piece is there, the same session goes on as a seed.
[Getting started](docs/getting-started.md) has this step by step, with the imports.

## Two libraries

<table>
<tr>
<td width="50%" valign="top">
<img src="art/readme/bud.svg" height="150" alt="">

**`kitetorrent`**

Everything that needs no network. It reads and creates `.torrent` files, parses magnet links,
hashes data, and has the wire protocol and the data structures of the DHT. It depends on the
Kotlin standard library alone, and also runs in the browser.

</td>
<td width="50%" valign="top">
<img src="art/kitetorrent-logo.svg" height="150" alt="">

**`kitetorrent-session`**

The engine that runs. It adds the sockets, the disk, the trackers and a DHT node, on top of
coroutines, ktor and kotlinx-io. Take this one to download or seed. It brings the first one along.

</td>
</tr>
</table>

## Install

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.yuroyami:kitetorrent-session:0.1.0")
            // or only the part without a network:
            // implementation("io.github.yuroyami:kitetorrent:0.1.0")
        }
        // HttpsClient.default() needs a ktor engine for https:// trackers and web seeds.
        androidMain.dependencies { implementation("io.ktor:ktor-client-cio:3.6.3") }
        jvmMain.dependencies { implementation("io.ktor:ktor-client-cio:3.6.3") }
        iosMain.dependencies { implementation("io.ktor:ktor-client-darwin:3.6.3") }
    }
}
```

| | `kitetorrent` | `kitetorrent-session` |
| --- | :-: | :-: |
| Android 5.0 or later | yes | yes |
| iOS, devices and simulators | yes | yes |
| JVM, Java 11 or later | yes | yes |
| Kotlin/JS, browser and Node | yes | no, a browser has no TCP or UDP sockets |

For iOS and JS your project needs Kotlin 2.5.0 or the Kotlin Toolchain 0.15.0, because the libraries are
[Kotlin Archives](docs/platforms.md#what-your-build-needs). Kotlin 2.4 is enough for the JVM and Android.
Android 5 and 6 need [core library desugaring](docs/mobile.md#android).

An Android app declares `android.permission.INTERNET` itself.
[Android and iOS apps](docs/mobile.md) has the other permissions, the folders you may write to and what happens
in the background. There is a small app for [Android](samples/android-sample) and one for [iOS](samples/ios-sample).

## What it does

- **[Downloads](docs/downloading.md)** v1, v2 and hybrid torrents over TCP and µTP. You can choose files,
  set priorities, download in order, and resume after a restart.
- **[Magnet links](docs/magnets.md)** get their metadata from peers, which come from the DHT and the trackers in the link.
- **[Seeding](docs/seeding.md)** gives the upload slots to the fastest peers, and lets the others take turns with one of them. It stops at
  the ratio or the time that you set.
- **[Finding peers](docs/engine-settings.md#dht)** works with HTTP and UDP trackers, the DHT, and peer exchange. On Android and the JVM
  it also finds peers in the local network. Web seeds are used as well.
- **[Encryption](docs/engine-settings.md#encryption-mse)** of peer connections is preferred by default. You can force it or switch it off.
- **[Proxies](docs/engine-settings.md#proxies)** can be SOCKS4, SOCKS5 or HTTP. The engine never connects around a proxy that you have set.
  Only SOCKS5 carries UDP, so with the other two the DHT, µTP and UDP trackers stop.
- **[Limits](docs/engine-settings.md#rate-limiting)** exist for speed, connections and upload slots, for the engine and for each torrent.
- **[Port mapping](docs/engine-settings.md#port-mapping)** opens the port of the router with UPnP or NAT-PMP.

The library without the network is useful alone, for example to look into a torrent:

```kotlin
val info = TorrentInfo.parse(bytes)
println("${info.name}: ${info.numFiles} files, ${info.totalSize} bytes")
println(info.infoHashHex())
```

## Before you build on it

- Nothing has run on a real phone yet. The tests use emulators, an iOS simulator and the JVM, and
  [Platform support](docs/platforms.md#how-each-target-is-tested) says which test runs where.
- No test talks to the public network. Whole engines exchange torrents over real sockets on one machine.
- On iOS a session cannot connect over IPv6 ([#225](https://github.com/yuroyami/KiteTorrent/issues/225)).
- Writes go straight to the file. There is no disk cache.
- `progress()` counts pieces and not bytes, over the files you want.
- There is no layer for Java, JavaScript or Swift. Code in these languages needs
  [one in Kotlin that you write](docs/platforms.md#from-java-javascript-and-swift).

[What works](docs/status.md) lists each capability with the tests that show it, and
[docs/compatibility.md](docs/compatibility.md) says what a later version may break.

## Build it yourself

The Kotlin Toolchain brings its own JDK. The steps for Android need the Android SDK in `ANDROID_HOME`.

```bash
./kotlin test -m kitetorrent -p jvm            # the part without a network
./kotlin test -m kitetorrent-session -p jvm    # whole engines over real sockets
```

The results are checked against published data: FIPS vectors for the SHA hashes, RFC 8032 for Ed25519, real `.torrent`
files, and the examples in the BitTorrent specifications. [CONTRIBUTING.md](CONTRIBUTING.md#the-gate) has the rest.

## License and credits

[BSD-3-Clause](LICENSE). KiteTorrent is a derivative work of **libtorrent** by Arvid Norberg and contributors. It is
independent, and the original project neither made nor endorses it. Each source file names the files that it follows and their
authors, and [PROVENANCE.md](PROVENANCE.md) lists them all.

AI tools wrote much of the code, tests and documentation in this project, under the direction and review of its author.

Other libraries of the family: [KiteCore](https://github.com/yuroyami/KiteCore) and [KitePDF](https://github.com/yuroyami/KitePDF).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="art/readme/footer-dark.svg">
  <img src="art/readme/footer-light.svg" width="100%" alt="The seeds have landed. From left to right they grow into dandelions, and the person sits below the largest one.">
</picture>
