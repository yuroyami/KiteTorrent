# Getting Started

Learn how to add the dependency, create the engine, and run your first download with KiteTorrent: a pure-Kotlin BitTorrent stack for Kotlin Multiplatform.

This walkthrough goes from an empty project to a working download from both a `.torrent` file and a magnet link. A script compiles every snippet on these pages against the library, except for build files and what only Android or iOS has. A snippet may use a name from the step before it, such as `engine`, `torrent` or `scope`.

## Step 1: Add the dependencies

KiteTorrent ships as two artifacts:

| Artifact | What it is | Targets |
|---|---|---|
| `io.github.yuroyami:kitetorrent` | The pure core: bencoding, hashing, `.torrent` and magnet parsing, the wire codec, the piece picker. One dependency: `kotlin-stdlib`. | Android, iOS, Kotlin/JVM, Kotlin/JS |
| `io.github.yuroyami:kitetorrent-session` | The live engine: sockets, disk, trackers, DHT, the download/seed loop. Built on coroutines + ktor-network + kotlinx-io. | Android, iOS, Kotlin/JVM |

The session artifact depends on the core, so adding it pulls in both. Add it to `commonMain`:

=== "Kotlin (KMP)"

    ```kotlin
    kotlin {
        sourceSets {
            commonMain.dependencies {
                implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
                implementation("io.ktor:ktor-client-core:3.6.3")
            }
            androidMain.dependencies {
                implementation("io.ktor:ktor-client-cio:3.6.3")
            }
            jvmMain.dependencies {
                implementation("io.ktor:ktor-client-cio:3.6.3")
            }
            iosMain.dependencies {
                implementation("io.ktor:ktor-client-darwin:3.6.3")
            }
        }
    }
    ```

=== "Android or Kotlin/JVM"

    ```kotlin
    dependencies {
        implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
        implementation("io.ktor:ktor-client-core:3.6.3")
        implementation("io.ktor:ktor-client-cio:3.6.3")
    }
    ```

The ktor lines are there for `https://` trackers and web seeds, because the library has no TLS of its own. `ktor-client-cio` is the engine for Kotlin/JVM and Android, and `ktor-client-darwin` the one for iOS. `HttpsClient.default()` finds it. You need `ktor-client-core` only to configure an `HttpClient` yourself. An app for Android 5 or 6 also needs [core library desugaring](mobile.md#android), or it crashes at the first `https://` address.

!!! note "Published to mavenLocal, not Maven Central"

    KiteTorrent is pre-release. The artifacts are currently published only as `0.0.1-SNAPSHOT` to your local Maven repository, so consume them via `mavenLocal()`. Add it to your repositories block, and to the `pluginManagement` and `dependencyResolutionManagement` blocks in `settings.gradle.kts` as needed:

    ```kotlin
    repositories {
        mavenLocal()
        mavenCentral()
    }
    ```

!!! tip "Only need parsing?"

    If you just want to read `.torrent` files or magnet links and never open a socket, depend on `io.github.yuroyami:kitetorrent` alone. It is stdlib-only and also runs on Kotlin/JS. See [The core toolkit](core-toolkit.md).

To build, you need the **Android SDK** in `ANDROID_HOME`. The Kotlin Toolchain (`./kotlin`) downloads its own JDK. The library itself runs on Java 11 or later, and on Android 5.0 or later. See [Platform support](platforms.md#what-your-build-needs).

!!! warning "In an Android app"

    Declare `<uses-permission android:name="android.permission.INTERNET" />` in the manifest of your app. The library cannot bring it along, and every connection fails without it. The path `/downloads` in the examples is not writable on Android or iOS. [Android and iOS apps](mobile.md) says what to use.

## Step 2: Create the engine

`KiteTorrentEngine` is the session manager. It owns the listen socket, the optional DHT node, the rate limiter, and every torrent you add. It takes a `CoroutineScope` that it uses for all of its background work, so pass one tied to your app or test lifecycle.

```kotlin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent

val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

val engine = KiteTorrentEngine(
    scope,
    https = HttpsClient.default(),
    enableDht = true,
)
engine.start()
engine.bootstrapDht(listOf(HostPort("router.bittorrent.com", 6881), HostPort("dht.libtorrent.org", 25401)))
```

`enableDht = true` brings up a live DHT node so you can find peers without a tracker. A new node knows nobody, so `bootstrapDht` introduces it to one of the well-known routers. Without that call it finds no peers. Leave the DHT off (the default) if you only ever talk to trackers. `start()` is a `suspend` function: it binds the listen socket and starts the engine loop, so call it from a coroutine. It throws if another program has the port. Pass `listenPort = 0` to take any free port.

!!! note "What the ktor client is for"

    The engine speaks `udp://` and `http://` by itself. `https://` trackers and web seeds need `https`, because the library has no TLS of its own. Without one, each `https://` announce raises a `TrackerErrorAlert` that says so.

!!! note "The scope is the engine's lifetime"

    Everything the engine does runs in the scope you pass. `engine.close()` ends it: it says goodbye to the trackers and the router, closes the torrents and their storage, and returns when nothing is running any more. Cancelling the scope closes the sockets and the storage too, but without the goodbyes. Both close a client from `HttpsClient.default()` or `HttpsClient.owned(...)`, and neither closes a borrowed one or the scope itself. There is no hidden global state.

The constructor has more knobs (`listenPort`, `enableUtp`, a `SettingsPack`, proxies). The arguments above are all you need to start. See [Engine settings](engine-settings.md) for the rest.

## Step 3: Download from a `.torrent` file

A download is three steps: parse the metadata, hand the engine a place to store the data, and observe the session as pieces land.

```kotlin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo

// 1. Parse the .torrent bytes (get them from a file, the network, resources...).
val torrent = TorrentInfo.parse(bytes)

// 2. Add it, telling the engine where the files go.
val session = engine.addTorrent(
    torrent,
    FileDiskIo(torrent.storage, "/downloads"),
)

// 3. Everything that happens to the torrent comes as an event.
scope.launch {
    session.events.collect { event ->
        if (event is TorrentEvent.PieceVerified) println("piece ${event.piece} verified")
    }
}

// 4. Ask how far it is.
scope.launch {
    while (!session.isFinished()) {
        println("${(session.progress() * 100).toInt()}%")
        delay(1_000)
    }
}
```

`TorrentInfo.parse(ByteArray)` decodes the bencoded `.torrent` and computes its info-hash. The resulting `torrent.storage` is a `FileStorage` describing every file and piece, which is exactly what `FileDiskIo` needs to lay the data out on disk under `/downloads`.

`addTorrent` registers the torrent, starts announcing to its trackers (and the DHT, if enabled), and begins the rarest-first download pipeline. It returns a `TorrentSession` you use to observe and control that one torrent.

`session.events` is a flow of everything that happens to the torrent. `PieceVerified` comes once per piece, after the piece has been downloaded **and** its hash checked against the torrent. `progress()` returns a `Float` from `0f` to `1f`. See [Downloading](downloading.md#events) for the other events.

!!! tip "Disk back-ends"

    `FileDiskIo` writes real files. For tests or in-memory pipelines, use `InMemoryDiskIo(torrent.storage)` instead, which implements the same `DiskIo` interface with no filesystem. See [Downloading](downloading.md) for file priorities, sequential mode, and resume data.

## Step 4: Download from a magnet link

A magnet link carries no metadata, only an info-hash and some hints. The engine fetches the metadata from peers (via BEP-9 `ut_metadata`), then downloads normally. There is no `TorrentInfo` at the start, so you give `addMagnet` a factory. It builds the disk back-end once the metadata arrives.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo

val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:0496aa38...")

val session = engine.addMagnet(magnet) { torrent ->
    FileDiskIo(torrent.storage, "/downloads")
}
```

`MagnetUri.parseMagnetUri(String)` returns a `MagnetLink` holding the info-hash, display name, trackers, and any embedded peers. The single-argument-plus-factory overload of `addMagnet` lets the engine discover peers itself from the magnet's trackers and the DHT, then fetch the metadata and start the download. It throws an `EngineException` if no peer could supply the metadata.

Once it returns, the same `TorrentSession` API applies: collect `events`, and ask for `progress()`, exactly as in Step 3.

!!! note "Supplying your own peers"

    If you already have peer endpoints (for example from your own discovery), there is a second overload: `addMagnet(magnet, peers, diskFactory)`, where `peers` is a `List<HostPort>`. The engine fetches the metadata from those peers directly. See [Magnet links](magnets.md).

## Step 5: Where files land, and running the tests

The data goes wherever you pointed `FileDiskIo`. With `FileDiskIo(torrent.storage, "/downloads")`, a single-file torrent named `ubuntu.iso` lands at `/downloads/ubuntu.iso`; a multi-file torrent lands under `/downloads/<torrent-name>/...`, following the layout in `torrent.storage`. Files are sparse by default, so an unfinished download does not reserve its full size in advance.

To verify the library on your machine, run the test suites. They include tests that download between two engines over real sockets. [What works](status.md) names the tests for each capability.

```bash
./kotlin test -m kitetorrent -p jvm          # pure-core suite (parsing, hashing, picker, DHT data)
./kotlin test -m kitetorrent-session -p jvm  # engine suite incl. the loopback download + magnet fetch
```

The `kitetorrent-session` run covers the networked paths: a TCP download from a seeder, two engines exchanging a torrent (and again over µTP), a `ut_metadata` magnet fetch, and a full magnet download between two engines.

## Where to next?

<div class="grid cards" markdown>

- :material-download: **[Downloading](downloading.md)**: file priorities, sequential mode, pause/resume, and saving resume data.
- :material-magnet: **[Magnet links](magnets.md)**: discovery, the peer-supplying overload, and v1/v2 magnets.
- :material-upload: **[Seeding](seeding.md)**: serve a torrent you already have, choking, and upload limits.
- :material-toolbox: **[The core toolkit](core-toolkit.md)**: parse, hash, and build torrents with the stdlib-only core.
- :material-tune: **[Engine settings](engine-settings.md)**: ports, µTP, rate limits, proxies, and `SettingsPack`.
- :material-book-open-variant: **[API reference](https://yuroyami.github.io/KiteTorrent/api/)**: every public type and signature.

</div>
