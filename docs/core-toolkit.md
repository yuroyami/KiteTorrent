# The core toolkit

The `:kitetorrent` module is a usable BitTorrent toolkit on its own. It depends on `kotlin-stdlib` and nothing else, so everything on this page runs unchanged on Android, iOS, Kotlin/JVM and Kotlin/JS, in the browser and in Node. No sockets, no disk, no coroutines: just the pure computation that BitTorrent is built from.

This page covers what the core gives you: bencoding, hashing and crypto, `.torrent` and magnet parsing, the piece picker and wire codec, and the DHT primitives. When you want a live download, the [session engine](getting-started.md) builds on top of all of this.

!!! note "Two modules, one boundary"
    `:kitetorrent` is pure and portable. The networking session lives in a separate artifact, `:kitetorrent-session`, because there is no stdlib-only way to open a socket. The split is deliberate: the core never pretends to do I/O. See [Platform support](platforms.md) for what runs where.

## Threads

Everything in this module that can change has one owner at a time. `PiecePicker`, `MerkleTree`, `RoutingTable`, `Bitfield` and the like take no lock, so calls from two coroutines must not overlap. You choose the owner: one coroutine, or a lock that you hold around each call. The KDoc of each such class has a section *Ownership* that says so. Where `kitetorrent-session` keeps such an object for long, it names the owner there too.

What describes something never changes: `TorrentInfo`, `MagnetLink`, `ResumeSnapshot`, `PeerAddress`, `DhtItem`, the hashes. They copy the arrays and lists that they are made of, and return copies or lists that can only be read. `TorrentInfo.infoBytes` can be large, so ask for it once. To change a `MutableItem`, sign a new one. `Entry` is the other way round: it is a builder, and you can change all of it. The messages on the wire, `PeerMessage` and `DhtMessage`, do not copy their arrays, so leave those alone.

What cannot change can be shared freely: `TorrentInfo`, `Sha1Hash` and the other hashes, `BdecodeNode`, the messages, and all functions of objects such as `Bdecode` and `Merkle`. `SettingsPack` is special. Any number of threads can read it and write to it at the same time.

The classes of `kitetorrent-session` that you use directly, `KiteTorrentEngine` and `TorrentSession`, can be called from any thread.

## Bencoding

BitTorrent's serialization format is bencode. KiteTorrent gives you three layers: `Entry` (an in-memory tree you build and mutate), `Bencode` (the canonical encoder), and `Bdecode` (a parser that produces a queryable `BdecodeNode`).

### Building and encoding

`Entry` is a sealed class with one case per bencode type. Build a tree, then encode it to bytes:

```kotlin
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.bencode.Bencode

val dict = Entry.Dict()
dict["announce"] = Entry.Str("http://tracker.example/announce".encodeToByteArray())
dict["creation date"] = Entry.Int(1700000000L)

val bytes: ByteArray = Bencode.encode(dict)
```

`Bencode.encode` is canonical: dictionary keys are emitted byte-sorted, the way the spec and every interoperable client expect. That property is what makes an info-dictionary hash to the same value everywhere, so you never have to think about key order yourself.

The `Entry` cases are:

| Case | Holds | Accessor |
|---|---|---|
| `Entry.Int` | `val value: Long` | `integer()` |
| `Entry.Str` | `val bytes: ByteArray` | `string()` / `stringBytes()` / `text` |
| `Entry.ListEntry` | `val items: MutableList<Entry>` | `list()` |
| `Entry.Dict` | `val map: BencodeMap` | `dict()` |
| `Entry.Preformatted` | `val bytes: ByteArray` (raw, emitted verbatim) | |
| `Entry.Undefined` | nothing (absent value) | |

Convenience accessors read typed values without a manual cast, and `get` / `set` / `findKey` work on dictionaries:

```kotlin
val name: String = dict["info"].dict()["name"]?.string() ?: "unknown"
val announce = dict.findKey("announce")?.string()
```

Dictionary keys are bytes, not text. `BencodeMap` takes a `String` for the usual case, and a `BencodeKey` when the key is binary, such as the 20-byte info-hash in a scrape reply: `map[BencodeKey.of(infoHashBytes)]`.

!!! tip "Preformatted is for round-tripping"
    `Entry.Preformatted` holds bytes that are written through untouched. Use it when you need a sub-section (for example a raw `info` dictionary) to survive a re-encode bit-for-bit, instead of decoding and re-encoding it.

### Decoding

`Bdecode.decode` parses bytes into a `BdecodeNode`, a read-only tree you query in place:

```kotlin
import io.github.yuroyami.kitetorrent.bencode.Bdecode

val root = Bdecode.decode(bytes)
```

The decoder is bounded against hostile input. `depthLimit` (default 100) caps nesting and `tokenLimit` (default 2,000,000) caps the number of tokens, so a malformed or adversarial blob cannot exhaust memory:

```kotlin
val root = Bdecode.decode(bytes, depthLimit = 50, tokenLimit = 100_000)
```

When you would rather branch than catch, use the nullable variant:

```kotlin
val root = Bdecode.decodeOrNull(bytes) ?: return  // not valid bencode
```

Two more entry points tell you about the encoding itself. `decodeExact` is for a buffer that should hold one value and nothing else, `decodePrefix` for a value with raw bytes behind it. Both return a `BdecodeResult`, whose `isCanonical` says whether encoding the value again gives the same bytes, and both take a `BdecodeLimits`. There is a preset for each place input comes from: `METAINFO`, `RESUME`, `TRACKER`, `PEER_MESSAGE` and `DATAGRAM`.

```kotlin
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits

val result = Bdecode.decodeExact(datagram, BdecodeLimits.DATAGRAM)
if (!result.isCanonical) return  // result.softErrors says why
val root = result.node
```

### dataSection() and info-hashing

The reason `BdecodeNode` matters for torrents is `dataSection()`. It hands you the exact byte range a node occupies in the original buffer, with no re-encoding. That is precisely what an info-hash needs: the v1 info-hash is the SHA-1 of the raw `info` dictionary bytes exactly as they appeared on disk, not of a re-serialized copy.

```kotlin
import io.github.yuroyami.kitetorrent.crypto.Hasher

val root = Bdecode.decode(torrentFileBytes)
val info = root.dictFind("info")
val infoBytes = info.dataSection()           // the original bytes, verbatim
val infoHash = Hasher.hash(infoBytes)        // SHA-1 → the v1 info-hash
```

!!! note
    Re-encoding the `info` dictionary and hashing that would silently change the hash whenever a producer used non-canonical key order. `dataSection()` avoids the problem by hashing what was actually there. In practice you rarely call it by hand: [`TorrentInfo`](#torrent-metadata) does the info-hashing for you.

## Hashing and crypto

The core adds no crypto library. `Hasher` and `Hasher256` use what the platform has: `MessageDigest` on the JVM and Android, and CommonCrypto on iOS. Everything else is pure Kotlin, and so are `Sha1` and `Sha256`, which JavaScript uses. The algorithms are validated against published vectors (FIPS for the hashes, RFC 8032 for ed25519). Randomness comes from the platform too, through `SystemRandom`.

### Digests

There are three types of fixed size. `Sha1Hash` has 20 bytes, `Sha256Hash` has 32, and `PeerId` has 20 but is not a hash. They share the superclass `Digest`, and the compiler does not take one for another: a v2 info-hash where a v1 one belongs is a compile error.

```kotlin
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash

val v1 = Sha1Hash.fromHex("0123456789abcdef0123456789abcdef01234567")
val v2 = Sha256Hash.of(ByteArray(32))    // exactly 32 bytes, or it throws

println(v1.toHex())                      // lowercase hex
println((v1 xor v1).isAllZeros())        // true
println(v2.truncated())                  // the first 20 bytes, a Sha1Hash
```

- All three: `size`, `get(i)`, `toByteArray()`, `toHex()`, `isAllZeros()`, and `of(bytes)` or `of(bytes, offset)` to make one.
- Both hashes: `fromHex(hex)`, `ZERO` and comparison.
- `Sha1Hash`: `xor`, `and`, `or`, `inv()`, `shl(bits)`, `shr(bits)`, `countLeadingZeroes()` and `MAX`. The [DHT routing table](#dht-primitives) measures distance with them.
- `Sha256Hash`: `truncated()`, the form that handshakes, trackers and the DHT use for a v2 torrent.

### Hashers

For one-shot hashing, the companion `hash` is the shortest path. For streaming (hashing a piece as data arrives, without buffering it whole) build up a `Hasher` and call `final()`:

```kotlin
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256

// one-shot
val sha1: Sha1Hash = Hasher.hash(data)
val sha256: Sha256Hash = Hasher256.hash(data)

// streaming
val h = Hasher()
h.update(block1, 0, block1.size)
h.update(block2, 0, block2.size)
val pieceHash = h.final()
```

`Hasher` produces SHA-1 (v1 pieces and info-hashes); `Hasher256` produces SHA-256 (v2 merkle leaves and info-hashes).

### The wider crypto set

Beyond the digests, the `crypto` package holds the primitives the Message Stream Encryption (MSE) and DHT layers need, each implemented in pure Kotlin. They are not hardened against timing attacks, so do not reuse them for secrets outside BitTorrent:

| Type | What it is |
|---|---|
| `Sha1`, `Sha256`, `Sha512` | the raw hash cores |
| `Ed25519` | RFC 8032 signing and verification (BEP-44 mutable items) |
| `Rc4` | the stream cipher MSE encrypts the wire with |
| `DiffieHellman` | the MSE key exchange |
| `MseCrypto` | the MSE handshake glue |

```kotlin
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextBytes

val (publicKey, privateKey) = Ed25519.createKeypair(SystemRandom.nextBytes(32))
val signature = Ed25519.sign(message, publicKey, privateKey)
val ok = Ed25519.verify(signature, message, publicKey)
```

!!! note "These primitives drive the live wire"
    The session module runs the MSE handshake in both directions on top of these types. The first bytes of an inbound connection decide whether it is encrypted. Whether encryption is forced, preferred, or refused comes from the `OUT_ENC_POLICY` and `IN_ENC_POLICY` settings. See [Engine settings](engine-settings.md).

## Torrent metadata

`TorrentInfo` is the parsed form of a `.torrent` file. It understands BitTorrent v1, v2, and hybrid torrents, and computes the correct info-hashes for each.

### Parsing a .torrent

```kotlin
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

val torrent = TorrentInfo.parse(torrentFileBytes)

println(torrent.name)                  // display name
println("${torrent.numPieces} pieces of ${torrent.pieceLength} bytes")
println("total ${torrent.totalSize} bytes across ${torrent.numFiles} files")
println("info-hash ${torrent.infoHashHex()}")
```

`TorrentInfo.parse` takes the whole file. If you already hold a decoded tree, `TorrentInfo.fromRoot(root)` takes a `BdecodeNode` instead.

### Format detection and info-hashes

A torrent can be v1, v2, or both at once. The flags tell you which, and the hashes are nullable accordingly:

```kotlin
when {
    torrent.isHybrid -> println("v1 + v2 hybrid")
    torrent.isV2     -> println("v2 only")
    torrent.isV1     -> println("v1 only")
}

val v1: Sha1Hash?   = torrent.infoHashV1   // present on v1 and hybrid
val v2: Sha256Hash? = torrent.infoHashV2   // present on v2 and hybrid
println("meta version ${torrent.metaVersion}")
```

`wireInfoHash()` returns the hash to put on the wire (the v1 hash for v1/hybrid, otherwise the truncated v2 hash).

A torrent that parses is consistent. The paths stay below the torrent's own directory, the sizes and the number of pieces fit together, and there is a hash for every piece. The `piece layers` of a v2 torrent lead to the root of their file, and both halves of a hybrid describe the same files. Everything else throws a `TorrentException` or a `BdecodeException`. Names that only Windows cannot store, such as `aux.txt`, are kept. `FileDiskIo` gives such files another name on the disk. If you write files yourself, do the same.

`TorrentInfo.fromInfoDict(bytes)` takes just the info dictionary, which is what peers send for a magnet link. It has no `piece layers`, so `hasPieceLayers` can be false for v2, and then `pieceHashV2()` is null for files of more than one piece. The engine gets those hashes from peers.

### Trackers, web seeds, and the rest

`TorrentInfo` surfaces everything the file carries:

```kotlin
torrent.trackers          // List<List<String>>, tiered announce lists
torrent.announceTiers     // same, named per the BEP-12 model
torrent.webSeeds          // List<String>, BEP-19 URL seeds
torrent.dhtNodes          // List<HostPort>, bootstrap nodes
torrent.isPrivate         // BEP-27 private flag
torrent.comment           // String?
torrent.createdBy         // String?
torrent.creationDate      // Long? (unix seconds)
torrent.allTrackers()     // flattened List<String> across all tiers
```

### Files and per-piece hashes

The `storage` is a `FileStorage` and the `files` list is `FileEntry` records:

```kotlin
import io.github.yuroyami.kitetorrent.torrent.FileStorage

for (file in torrent.files) {
    println("${file.path}  ${file.size} bytes @ offset ${file.offset}")
    if (file.isPadFile) println("  (padding)")
    file.symlinkTarget?.let { println("  -> $it") }
}

// per-piece hashes (nullable: a v2-only torrent has no v1 piece hashes)
val pieceV1: Sha1Hash?   = torrent.pieceHashV1(0)
val pieceV2: Sha256Hash? = torrent.pieceHashV2(0)
```

In v2 and hybrid torrents every file starts with a piece, so `files` has pad files in between, also for a v2 torrent that does not name any. `FileEntry` carries `path`, `size`, `offset`, `name`, `piecesRoot` (the v2 per-file merkle root), `isPadFile`, `symlinkTarget`, `isExecutable`, and `isHidden`.

`FileStorage` is the geometry of the torrent, independent of any download. It maps between files and pieces:

```kotlin
val storage: FileStorage = torrent.storage
storage.fileForPiece(piece = 5)   // which file index a piece lands in
storage.firstPieceOf(fileIndex = 0)
storage.fileNumPieces(fileIndex = 0)
storage.isSingleFile              // single-file vs multi-file layout
```

The same `FileStorage` is what the session's `FileDiskIo` uses to lay files out on disk, so the geometry you read here is exactly the geometry that gets written.

### Creating a torrent

`CreateTorrent` builds a `.torrent` from a file layout. libtorrent loads the result, and finds the same files, hashes and info hash in it. The bytes of a hybrid can differ from what libtorrent itself would write. See [Seeding](seeding.md) for the end-to-end flow.

## Magnet links

`MagnetUri` parses and builds `magnet:` URIs. A parsed link is a `MagnetLink`, which may carry a v1 hash, a v2 hash, or both.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.MagnetUri

val link = MagnetUri.parseMagnetUri(
    "magnet:?xt=urn:btih:0496aa38a8...&dn=example&tr=http://tracker.example/announce"
)

println(link.displayName)        // "example", from dn=
println(link.infoHashHex())
link.infoHashV1                  // Sha1Hash?  (from btih)
link.infoHashV2                  // Sha256Hash? (from btmh)
link.trackers                    // List<String>, from tr=
link.webSeeds                    // from ws=
link.peers                       // from x.pe=
link.dhtNodes                    // from dht= entries
link.selectOnly                  // Set<Int>? selected file indices (so=)
```

When the input might be malformed and you want a reason rather than an exception, use the result-typed overload:

```kotlin
val result = MagnetUri.parseMagnetUriOrNull(userInput)
if (result.isSuccess) {
    val link = result.link!!
} else {
    println("bad magnet: ${result.error}")
}
```

Going the other way, build a magnet from a parsed torrent or from raw parts:

```kotlin
val uri = MagnetUri.makeMagnetUri(torrent)

val custom = MagnetUri.makeMagnetUri(
    infoHashV1 = torrent.infoHashV1,
    infoHashV2 = null,
    displayName = torrent.name,
    trackers = torrent.allTrackers(),
    webSeeds = emptyList(),
    dhtNodes = emptyList(),
    peers = emptyList(),
)
```

`MagnetUri.isValidTrackerUrl(url)` validates a tracker URL before you put it in a link. To hand a parsed `MagnetLink` to the engine and actually download it, see [Magnet links](magnets.md).

## Piece picking and algorithms

The piece picker decides which block to ask which peer for. It is the part of BitTorrent that most affects swarm health. `PiecePicker` is a pure component with the full option set, and you can drive it yourself.

`PiecePicker` supports rarest-first, reverse (most-common-first, for snubbed peers), sequential, prioritize-partials, and the end-game busy tail. A request is a `PieceBlock`:

```kotlin
import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.DownloadPriority
import io.github.yuroyami.kitetorrent.picker.PiecePicker

// the third 16 KiB block of piece 12
val block = PieceBlock(pieceIndex = 12, blockIndex = 2)

val picker = PiecePicker(torrent.numPieces, storage.blocksPerPiece)
picker.setPiecePriority(12, DownloadPriority.TOP_PRIORITY)
```

`DownloadPriority` is the per-piece (or per-file) priority knob: a number from `DONT_DOWNLOAD` (0) to `TOP_PRIORITY` (7), with `DEFAULT_PRIORITY` (4) in the middle. `DONT_DOWNLOAD` means "do not download this", which is how file selection works. `BlockState` says how far a block is: `NONE`, `REQUESTED`, `WRITING` or `FINISHED`.

!!! tip
    You rarely instantiate `PiecePicker` directly: the [`TorrentSession`](getting-started.md) owns one and feeds it peer bitfields, request timeouts, and choke state. The types here are useful when you want to reason about (or test) picking in isolation.

The `Bitfield` type backs all of this: an efficient bit vector that tracks which pieces a peer (or you) has. It is what a `have` message and a peer's initial bitfield decode into.

## Protocol and wire

The peer wire protocol is fully codified in the core, separate from any socket. You can build and parse every message without a connection, which is what makes it testable.

`Handshake` is the BitTorrent handshake codec: the 68-byte exchange that opens every peer connection, carrying the protocol string, reserved-extension bits, info-hash, and peer ID. `PeerMessage` is a sealed class covering the post-handshake message stream (choke, unchoke, interested, have, bitfield, request, piece, cancel, and the extension messages).

```kotlin
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
```

Both treat their input as hostile. `Handshake.of` checks every width and copies the reserved bytes. `PeerMessage.decode` throws `MalformedMessageException` when a known message has the wrong size, and `PeerMessage.tryReadMessage` throws `BadFrameLengthException` when a peer announces a message above the limit (1 MiB unless you pass your own). Both are `PeerWireException`: close the connection when you see one. An id that the codec does not know is not an error and arrives as `PeerMessage.Unknown`.

Because these are pure encode/decode types, the session module ([`PeerConnection`](getting-started.md)) is a thin loop on top: read bytes, decode a `PeerMessage`, act, encode a reply. Round-tripping every message type is covered by the core test suite.

### Peer management and IP filtering

The core also holds the bookkeeping side of peers, independent of live sockets:

- `TorrentPeer`: one peer's record (`host`, `port`, `address`), with the trust counters that decide who to dial and who to drop (`connectable`, `failcount` which saturates at 31, `trust_points`, `source`).
- `PeerList`: a sorted repository of peers for a torrent. It is experimental, like `ExternalIp`, which it uses to rank peers.
- `PeerAddress`: an IPv4 or IPv6 address representation.
- `IpFilter`: range-based access control.

```kotlin
import io.github.yuroyami.kitetorrent.peer.IpFilter

val filter = IpFilter()
filter.addRule("10.0.0.0", "10.255.255.255", flags = 1)  // block a range
val verdict = filter.access("10.1.2.3")                  // nonzero = blocked
```

### Identifying clients

`identifyClient(peerId)` turns a peer ID into the name and version of a client. It is experimental, because new clients come and names change. `Hex` and `util.Base32` handle the encodings BitTorrent uses (hex info-hashes, base32 magnet hashes), and `util.UrlEscape` handles tracker query encoding.

## DHT primitives

The distributed hash table lets clients find peers without a tracker. The core holds the pure half of the DHT: the data structures and message codecs, with the live node living in the session module.

A `NodeId` is a 160-bit identifier (a type alias of `Sha1Hash`, because node IDs and info-hashes lie in one space), and BEP-42 ties a node's ID to its external IP so the table resists poisoning. `RoutingTable` is the k-bucket structure that organizes known nodes by XOR distance from your own ID, the same distance metric `Sha1Hash.xor` and `countLeadingZeroes()` compute.

```kotlin
val distance = infoHash xor torrent.infoHashV1!!
val sameBits = distance.countLeadingZeroes()   // the more, the closer
```

`DhtMessage` is a sealed class over the KRPC message types (`ping`, `find_node`, `get_peers`, `announce_peer`, and the BEP-44 `get`/`put`). `DhtStorage` holds what a node serves to others: immutable items (keyed by their own hash) and mutable items (signed with ed25519, BEP-44).

!!! note "Primitives, not a running node"
    Everything here is data and codecs. Bootstrapping, traversal, and token management need UDP and timers, so the live node is part of `:kitetorrent-session`. The core gives you the pieces to build, parse, and reason about DHT traffic offline.

## Where to go next

<div class="grid cards" markdown>

- :material-rocket-launch: **Want a real download?** [Get started with the engine](getting-started.md)
- :material-book-open-variant: **Every symbol** is in the [API reference](https://yuroyami.github.io/KiteTorrent/api/)

</div>

| | |
|---|---|
| **[Getting started](getting-started.md)** | Add a torrent and watch it complete. |
| **[Downloading](downloading.md)** | The session engine, peers, and progress. |
| **[Magnet links](magnets.md)** | Fetch metadata from a magnet and download. |
| **[Seeding](seeding.md)** | Create a torrent and serve it. |
| **[Engine settings](engine-settings.md)** | `SettingsPack`, rate limits, the connection cap. |
| **[Platform support](platforms.md)** | What runs where, and why. |
| **[About and status](about.md)** | What works today, and the known defects. |

## Install

The core is one dependency with no transitive runtime deps beyond `kotlin-stdlib`. Today it is published as `0.0.1-SNAPSHOT` and consumed from your local Maven repository (`mavenLocal()`); it is not on Maven Central yet.

=== "Kotlin (KMP)"

    ```kotlin
    repositories {
        mavenLocal()
        mavenCentral()
    }

    kotlin {
        sourceSets {
            commonMain.dependencies {
                implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")
            }
        }
    }
    ```

=== "Android or Kotlin/JVM"

    ```kotlin
    repositories {
        mavenLocal()
        mavenCentral()
    }

    dependencies {
        implementation("io.github.yuroyami:kitetorrent:0.0.1-SNAPSHOT")
    }
    ```

The core targets Android, iOS (arm64, simulator-arm64, x64), Kotlin/JVM and Kotlin/JS. The live engine (`:kitetorrent-session`) has no Kotlin/JS target, because browsers have no raw sockets. See [Platform support](platforms.md).
