# Recipes

Short, working solutions to common KiteTorrent tasks. A script compiles each snippet against the library. They are pieces and not whole programs: `engine`, `scope` and `torrent` are yours, as [Getting started](getting-started.md) makes them.

!!! note "Two modules"
    Parsing a `.torrent`, reading metadata, and bencoding live in the pure-core `:kitetorrent` artifact. Anything that touches the network or disk (the engine, sessions, `FileDiskIo`) lives in `:kitetorrent-session`. The recipes below say which one they need. See [Engine & settings](engine-settings.md) for the split.

## Download a .torrent to a folder with progress

```kotlin
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val engine = KiteTorrentEngine(
    scope,
    https = HttpsClient.default(),
    enableDht = true,
)
engine.start()

val torrent = TorrentInfo.parse(torrentBytes)
val disk = FileDiskIo(torrent.storage, "/downloads")

val session = engine.addTorrent(torrent, disk, resume = null)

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

`PieceVerified` comes after a piece passes its hash check and lands on disk. `events` ends when the torrent is closed. `progress()` returns a `Float` from `0f` to `1f`, counting verified pieces over the torrent's total piece count.

The `https` argument is there for `https://` trackers and web seeds. [Getting started, Step 2](getting-started.md#step-2-create-the-engine) lists the ktor engine it needs.

## Magnet to a folder

A magnet link has no metadata, so you supply a `diskFactory` that builds the `DiskIo` once the engine has fetched the `.torrent` over `ut_metadata` (BEP-9). The single-argument overload auto-discovers peers via DHT and trackers.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.MagnetUri

val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:0496aa38…")

val session = engine.addMagnet(magnet) { ti ->
    FileDiskIo(ti.storage, "/downloads")
}

// Everything that happens to the torrent comes as an event.
scope.launch {
    session.events.collect { event ->
        if (event is TorrentEvent.PieceVerified) println("piece ${event.piece} verified")
    }
}
```

!!! tip "Already know some peers?"
    Pass them explicitly with the three-argument overload: `engine.addMagnet(magnet, peers, diskFactory)`, where `peers` is a `List<HostPort>`. The engine fetches the metadata from those peers instead of discovering peers itself. Once the download starts, the session still announces to the torrent's trackers and asks the DHT for more peers.

`addMagnet` throws an `EngineException` when no peer is found, or when none supplies the metadata. Its `failures` say why.

## Create a torrent, then seed it

`CreateTorrent` produces the `.torrent` bytes from a `FileStorage`. Parse those bytes back into a `TorrentInfo`, then add it to the engine pointing at the source folder and force a full recheck so the existing files are claimed.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat

// 1. Build the .torrent. The core has no disk access, so you supply one
//    Sha1Hash per piece yourself (compute them from the file bytes).
val creator = CreateTorrent(storage, TorrentFormat.V1).addTracker("udp://tracker.example:6969")
pieceHashes.forEachIndexed { i, h -> creator.setHash(i, h) }
val torrentBytes = creator.generateBuffer()   // generate() returns the bencode tree

// 2. Parse it back and seed
val torrent = TorrentInfo.parse(torrentBytes)
val disk = FileDiskIo(torrent.storage, "/path/to/source")
val session = engine.addTorrent(torrent, disk, resume = null)

println("state: ${session.state}")   // SEEDING if nothing is missing
```

`addTorrent` finds the files, hashes every piece and claims the ones that match, after which the session moves to `TorrentState.SEEDING`. This is a full read of the source folder, so it takes a while for a large torrent. Save `torrentBytes` to a file or hand them to peers.

## Cap the download rate

Rate limits are set on the engine in bytes per second and apply session-wide. They take effect immediately on running torrents.

```kotlin
engine.setDownloadRateLimit(2 * 1024 * 1024)  // 2 MiB/s down
engine.setUploadRateLimit(512 * 1024)         // 512 KiB/s up
```

Pass `0` to remove a limit. The same caps are also reachable through `SettingsPack` (`download_rate_limit` / `upload_rate_limit`) if you configure the engine declaratively. See [Engine & settings](engine-settings.md).

## Parse a .torrent and list its files

This is pure core. No engine, no coroutines, no `:kitetorrent-session`. Just the `:kitetorrent` artifact.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

val torrent = TorrentInfo.parse(torrentBytes)

println("name:    ${torrent.name}")
println("hash:    ${torrent.infoHashHex()}")
println("size:    ${torrent.totalSize} bytes")
println("pieces:  ${torrent.numPieces} × ${torrent.pieceLength}")

for (file in torrent.files) {
    println("  ${file.path}  (${file.size} bytes)")
}
```

`TorrentInfo` exposes `trackers`, `webSeeds`, `comment`, `createdBy`, `creationDate`, and the v1/v2 flags (`isV1`, `isV2`, `isHybrid`) too. See the [Core toolkit](core-toolkit.md) for the full surface.

!!! tip "Inspect a magnet without metadata"
    A magnet link carries no file list, only an info-hash. Use `MagnetUri.parseMagnetUri(uri)` to read its `infoHashHex()`, `displayName`, and `trackers`. The file list is only known once the engine fetches metadata over the wire.

## Resume an interrupted download

Before you close the engine, remove the torrent, ask for its resume data while doing so, and persist the bytes. Nothing is written after that, so the next start does not have to hash anything. Next launch, read them back into a `ResumeSnapshot` and pass it as the `resume` argument. The session continues from there.

=== "Save before closing"

    ```kotlin
    import io.github.yuroyami.kitetorrent.session.engine.RemoveTorrentOptions
    import io.github.yuroyami.kitetorrent.session.engine.RemoveTorrentResult
    import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData

    val removed = engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true))
    if (removed is RemoveTorrentResult.Removed) writeFile("download.resume", ResumeData.write(removed.resumeData!!))
    ```

=== "Restore on next launch"

    ```kotlin
    val torrent = TorrentInfo.parse(torrentBytes)
    val resumeBytes = readFile("download.resume")
    val resume = ResumeData.read(resumeBytes)

    val disk = FileDiskIo(torrent.storage, "/downloads")
    val session = engine.addTorrent(torrent, disk, resume = resume)
    ```

`saveResumeData()` captures verified pieces, the partial-block progress of unfinished pieces, byte counters, and file priorities. On restore the session believes it for every file that did not change since, and hashes the pieces of the others. See [Downloading](downloading.md#resuming-a-download).

!!! note "Save the DHT table too"
    The DHT routing table is engine-wide, not per-torrent. Persist it with `engine.saveDhtState()` and feed it back via `engine.restoreDhtState(bytes)` so the next session bootstraps faster.

## Where to go next

<div class="grid cards" markdown>

- :material-download: **[Downloading](downloading.md)**: the full add-torrent flow, alerts, and lifecycle.
- :material-magnet: **[Magnets](magnets.md)**: metadata fetch, peer discovery, and magnet construction.
- :material-upload: **[Seeding](seeding.md)**: creating torrents and serving pieces.
- :material-wrench: **[Core toolkit](core-toolkit.md)**: bencode, hashing, and parsing without the engine.
- :material-cog: **[Engine & settings](engine-settings.md)**: `SettingsPack`, rate limits, DHT, and µTP.
- :material-api: **[API reference](https://yuroyami.github.io/KiteTorrent/api/)**: every public symbol.

</div>
