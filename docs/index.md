# KiteTorrent

A BitTorrent engine written entirely in Kotlin. It is a Kotlin reimplementation of [libtorrent](https://github.com/arvidn/libtorrent) (Rasterbar), with no JNI, no cinterop and no bundled native binary. The same `.kt` runs on Android, iOS and Kotlin/JVM. The parts that do not need a socket also run on Kotlin/JS, in the browser and in Node.

```kotlin
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

val engine = KiteTorrentEngine(
    scope,
    // For https:// trackers. The engine speaks http:// and udp:// by itself.
    https = HttpsClient.default(),
    enableDht = true,
)
engine.start()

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

<div class="grid cards" markdown>

- :material-rocket-launch: **New here?** [Get started in a few minutes](getting-started.md)
- :material-book-open-variant: **Browse the guides** below, or jump to the [API reference](https://yuroyami.github.io/KiteTorrent/api/)

</div>

## The module split

BitTorrent is networking, concurrency and disk I/O, and none of those have a stdlib-only equivalent in Kotlin. So KiteTorrent splits along that line:

| Module | Nature | Stack | Targets |
|---|---|---|---|
| **`:kitetorrent`** | Pure computation: bencoding, hashing, parsing, codecs, the piece picker, crypto | `kotlin-stdlib` only | Android, iOS, Kotlin/JVM, Kotlin/JS |
| **`:kitetorrent-session`** | The live session: sockets, timers, disk, trackers, DHT | `+ coroutines, ktor-network, kotlinx-io` | Android, iOS, Kotlin/JVM |

The core never pretends to open a socket. There is no stdlib-only way to do that. Anything that genuinely needs the network lives in the session module, on coroutines and `ktor-network`, and the boundary between the two is explicit. The core gives you everything that is pure: parse a `.torrent`, decode a magnet, hash a piece, pick the next block. The session module wires that into a running download.

## Install

KiteTorrent is published as **`0.0.1-SNAPSHOT`** and consumed via **`mavenLocal`** today. It is not on Maven Central yet.

=== "Pure core only"

    ```kotlin
    kotlin {
        sourceSets {
            commonMain.dependencies {
                implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")
            }
        }
    }
    ```

=== "Core + live engine"

    ```kotlin
    kotlin {
        sourceSets {
            commonMain.dependencies {
                // session brings :kitetorrent in transitively
                implementation("io.github.yuroyami:kitetorrent-session:0.0.1-SNAPSHOT")
            }
        }
    }
    ```

Make sure `mavenLocal()` is in your `repositories { }` block. The core's only dependency is `kotlin-stdlib`. The session module adds `kotlinx.coroutines` 1.12.0-rc01, `ktor-network` 3.6.3, `ktor-client-core` 3.6.3 and `kotlinx-io-core` 0.9.3.

For `https://` trackers and web seeds you also need a ktor client engine: `ktor-client-cio` on Kotlin/JVM and Android, `ktor-client-darwin` on iOS. On Android 5 and 6 it needs [one thing more](mobile.md#android).

!!! warning "No browser engine"
    `:kitetorrent` targets Kotlin/JS, but `:kitetorrent-session` does not. Browsers have no raw TCP/UDP sockets, so the live engine cannot run there. You can still parse torrents, decode magnets and hash data in the browser from Kotlin/JS, with the core module alone.

## What works today

KiteTorrent **downloads, seeds and starts from magnet links, end-to-end.** **[What works](status.md)** lists each capability with the tests that show it. Among them are tests with whole engines over real sockets:

- a TCP download from a seeder
- two engines exchanging a torrent, in plaintext, with MSE forced, and again entirely over µTP
- a `ut_metadata` magnet fetch, and a full magnet download between two engines
- a v2-only torrent
- the proxy suite
- adversarial runs against a scripted peer that withholds blocks

[CI](https://github.com/yuroyami/KiteTorrent/actions/workflows/ci.yml) runs these on every push.

**Pure core (`:kitetorrent`):**

- **Bencoding.** `Bencode` (canonical, byte-sorted keys) and `Bdecode` to a queryable `BdecodeNode`.
- **Crypto.** SHA-1/256/512, ed25519 (RFC 8032 validated), RC4, Diffie-Hellman and MSE. SHA-1 and SHA-256 come from the platform where it has them, and the rest is pure Kotlin. The Ed25519 and Diffie-Hellman arithmetic takes the same steps for every secret, but none of this is a hardened implementation: RC4 indexes a table with secret values, and no compiler promises constant time.
- **Torrents.** `TorrentInfo` and `FileStorage` for v1, v2 and hybrid with correct info-hashes, `CreateTorrent`, `MagnetUri`, merkle trees and resume data.
- **Protocol and algorithms.** The peer wire-protocol codec, the `PiecePicker` with its full option set, the peer list, the IP filter and client-ID parsing.
- **DHT data.** Node IDs (BEP-42), a k-bucket routing table, KRPC messages and mutable/immutable storage (BEP-44).

**Live engine (`:kitetorrent-session`):**

- **`PeerConnection`.** The full BitTorrent handshake and message loop, inbound and outbound.
- **`TorrentSession`.** Download and seed, driven by the `request_blocks` scheduler: dynamic per-peer request queues, end-game mode, snubbing, tit-for-tat choking, verified resume, request timeouts, piece and file priorities, sequential download and pause/resume. [Downloading](downloading.md) explains each of those terms.
- **Magnet links.** `addMagnet` fetches metadata via `ut_metadata` (BEP-9/10), then downloads.
- **Transports.** TCP and µTP (BEP-29, a UDP-based transport), with outgoing dials trying µTP and falling back to TCP. µTP runs LEDBAT congestion control against a 100 ms target delay, an RTO with exponential backoff, go-back-N resend, SACK, duplicate-ACK fast resend and Nagle coalescing.
- **Encryption.** MSE in both directions, with plaintext sniffing on inbound connections, selected by `out_enc_policy` and `in_enc_policy`.
- **Proxies.** SOCKS5 (including UDP ASSOCIATE, so the DHT and µTP are relayed too), SOCKS4/4a and HTTP CONNECT.
- **BitTorrent v2.** `hash_request` / `hashes` / `hash_reject` are served and consumed, so a v2 magnet link gets its piece hashes from peers and checks them against the root of each file.
- **Rate limiting.** Session-wide and per-torrent upload/download caps, enforced on the send path and by how much peers are asked for.
- **Discovery.** HTTP and UDP trackers, a live DHT node, web seeds (BEP-19: plain HTTP servers that host the same files), and UPnP plus NAT-PMP port mapping.

See **[About](about.md)** for the current limits.

## Guides

| | |
|---|---|
| **[Getting started](getting-started.md)** | Stand up an engine and run your first download, step by step. |
| **[Downloading](downloading.md)** | `addTorrent`, progress, piece verification, resume data. |
| **[Magnets](magnets.md)** | Parse a magnet, fetch metadata, then download. |
| **[Seeding](seeding.md)** | Serve a finished torrent and the choking machinery. |
| **[Core toolkit](core-toolkit.md)** | Bencode, hashing, `TorrentInfo`, `CreateTorrent` from the pure core. |
| **[Engine settings](engine-settings.md)** | `SettingsPack`, rate limits, connection caps, proxies. |
| **[Recipes](recipes.md)** | Copy-paste patterns for common tasks. |
| **[What works](status.md)** | Each capability, and the tests that show it. |
| **[Platform support](platforms.md)** | What runs where, and why the session module skips the browser. |

## Status

KiteTorrent is pre-1.0 and actively developed. Downloading, seeding and magnet links all work end-to-end. Correctness is anchored to published reference data: FIPS vectors for hashing, RFC 8032 for ed25519, real torrents whose info-hashes are cross-checked against an independent implementation, and BEP golden bytes. The current limits are listed in **[About](about.md)**.

This is an independent reimplementation, distributed under BSD-3-Clause. It is not affiliated with or endorsed by the libtorrent project.
