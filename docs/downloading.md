# Downloading Torrents

Add a `.torrent` to the engine, watch pieces land, and control the download. The session runs a full block scheduler: dynamic per-peer request queues, end-game mode, snubbing, and tit-for-tat choking. Each of those terms is explained in [How the scheduler works](#how-the-scheduler-works).

This page covers adding a torrent from a parsed `TorrentInfo`. For magnet links (where the metadata is fetched first), see [Magnet links](magnets.md).

## Adding a torrent

You need three things: a running [`KiteTorrentEngine`](engine-settings.md), a parsed `TorrentInfo`, and a `DiskIo` to store the data.

```kotlin
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.session.engine.HttpsClient
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo

val engine = KiteTorrentEngine(
    scope,
    https = HttpsClient.default(),
    enableDht = true,
)
engine.start()

val torrent = TorrentInfo.parse(bytes)
val disk = FileDiskIo(torrent.storage, "/downloads")
val session = engine.addTorrent(torrent, disk, resume = null)
```

The `https` argument is there for `https://` trackers and web seeds. See [Getting started, Step 2](getting-started.md#step-2-create-the-engine) for the ktor engine it needs.

`addTorrent` returns a `TorrentSession`: the live handle for one torrent. Pass `resume = null` for a fresh download, or a `ResumeSnapshot` to resume an existing one (see [Resuming a download](#resuming-a-download) below).

### Saying more about it

A `TorrentAddSpec` holds everything that can be said about a torrent when it is added. All of it is in force before a tracker, the DHT or a peer hears of the torrent:

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.TorrentAddSpec
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions

val session = engine.addTorrent(
    TorrentAddSpec(
        torrent = torrent,
        storage = { FileDiskIo(it.storage, "/downloads") },
        isPaused = true,                       // wait for session.resume()
        filePriorities = listOf(4, 0, 4),      // the second file is never created
        options = TorrentRuntimeOptions(downloadLimit = 1_000_000, useDht = false),
    ),
)
```

It can also replace the trackers and web seeds, name peers and DHT nodes, give files another name, and say what to do when the engine has the torrent already. The storage is made by a function, and only once the torrent is really added, so there is never one left over to close.

`TorrentRuntimeOptions` has what can also be changed later: the limits on rates, connections and uploads, sequential download, super-seeding, the DHT, peer exchange, the limits on seeding, and whether the torrent takes part in the queue. While the torrent is there, use `updateOptions`:

```kotlin
session.updateOptions { it.copy(uploadLimit = 50_000) }
```

!!! note "Choosing a disk backend"
    `FileDiskIo(storage, basePath, ...)` writes to real files under `basePath`. `InMemoryDiskIo(storage)` keeps everything in RAM and is meant for tests. Both implement the same `DiskIo` interface, so the session does not care which one it gets. See [Resuming a download](#resuming-a-download), and [Disk backends](#disk-backends) for a comparison.

### Finding peers

A fresh session has metadata but no peers yet. If you enabled DHT and the torrent carries trackers, ask the engine to discover some, then hand them to the session:

```kotlin
import io.github.yuroyami.kitetorrent.HostPort

val found = engine.discoverPeers(
    infoHash = torrent.infoHashV1!!,
    trackers = torrent.allTrackers(),
)
session.connect(found.peers)
```

`discoverPeers` combines tracker announces and DHT lookups. `found.failures` says which of them did not work. You can also feed `connect` a peer list you obtained elsewhere (a known seed, a `peers` entry from a magnet, etc.). `HostPort` is just a `host` plus a `port`.

## The session lifecycle

Every torrent moves through a small state machine. The current state is `session.state`, and every change of it comes as an [event](#events):

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.TorrentState

fun show(state: TorrentState) {
    when (state) {
        TorrentState.CHECKING    -> println("hashing on-disk pieces")
        TorrentState.DOWNLOADING -> println("downloading")
        TorrentState.FINISHED    -> println("everything you wanted is here")
        TorrentState.SEEDING     -> println("complete, now seeding")
        TorrentState.PAUSED      -> println("paused")
        TorrentState.CLOSED      -> println("closed")
    }
}

scope.launch {
    session.events.collect { event ->
        if (event is TorrentEvent.StateChanged) show(event.state)
    }
}
```

| State | Meaning |
|---|---|
| `CHECKING` | Adopting resume data, or hashing the files that are there already. |
| `DOWNLOADING` | Actively requesting blocks from peers. |
| `FINISHED` | Every piece you wanted is here and verified, but some files are ignored. What is here is uploaded. |
| `SEEDING` | The whole torrent is here and verified. It is only uploaded now. |
| `PAUSED` | No peers, no announces, no disk access. Also a torrent that waits in the queue because of `activeLimit`. |
| `CLOSED` | The torrent has ended for good, and its storage is closed. |

A session goes to `FINISHED` or `SEEDING` on its own, and back to `DOWNLOADING` if you want more files later. `isFinished()` is true in both of them, and `isSeeding()` only when nothing is missing. See [Seeding](seeding.md) for what happens after that.

## Tracking progress

### Overall progress

`progress()` is `suspend fun progress(): Float`. It is the share of the pieces you want that is here and verified, counted in pieces and not in bytes. Ignored files do not count, so it reaches `1.0` exactly when `isFinished()` becomes true.

```kotlin
println("${(session.progress() * 100).toInt()}% complete")
println("${session.numPeers()} peers connected")
```

### Events

`session.events` is a `Flow<TorrentEvent>`. Any number of observers can collect it, and each gets everything from the moment it begins until it stops, or until the torrent is closed. What was before that is not repeated, so ask `session.state` for where it is now.

```kotlin
import io.github.yuroyami.kitetorrent.session.engine.TorrentEvent
import kotlinx.coroutines.launch

scope.launch {
    session.events.collect { event ->
        when (event) {
            is TorrentEvent.StateChanged -> println("state: ${event.state}")
            is TorrentEvent.PieceVerified -> println("piece ${event.piece}, ${session.progress()}")
            is TorrentEvent.ResumeDataChanged -> save(session.saveResumeData())
            is TorrentEvent.AlertPosted -> println(event.alert.message())
            is TorrentEvent.Missed -> println("too slow, ${event.count} events are lost")
        }
    }
}
```

- **What.** `PieceVerified` comes once per piece, after the data has been written to disk **and** its hash has matched. A piece that fails is requested again, and there is no such event for it.
- **Order.** Changes of the state come in the order in which they happened. `CLOSED` is the last event, and the flow ends after it.
- **Several pieces at once.** Their events come in the order in which they are done, and a `PieceVerified` can come shortly after the state it has led to. Two observers can see such events in a different order.
- **Where.** An observer runs in your coroutine. It can call the torrent, wait, throw or be cancelled, and neither the torrent nor other observers notice. A `StateFlow` such as `session.states` is different: do not collect one on `Dispatchers.Unconfined`, because that would run your code inside the torrent.
- **Too slow.** The torrent does not wait. Each observer has a buffer of 1024 events. When it is full the oldest are lost, and a `Missed` says how many.

A torrent begins as soon as it is added, and `addTorrent` returns after the first round of announces. Much can have happened by then, and a coroutine that you launch begins later still. To miss nothing, add the torrent paused, call `observe()`, and then resume it. `observe()` begins at once, and can have a buffer of another size. Close what it returns when you do not need it any more:

```kotlin
val session = engine.addTorrent(TorrentAddSpec(torrent, { disk }, isPaused = true))
session.observe(capacity = 10_000).use { observer ->
    scope.launch { session.resume() }   // it returns after the first round of announces, so do not wait for it
    observer.events.collect { println(it) }
}
```

!!! tip
    `PieceVerified` is a safe trigger for "this part of the file is now readable". For sequential downloads (below), the pieces arrive roughly in order, so you can begin consuming a file before the whole torrent finishes.

### Alerts

Lower-level events (peer connects, tracker replies, hash failures, errors) are alerts. Those of one torrent are among its events. Those of all torrents and of the engine itself wait in one queue:

```kotlin
import io.github.yuroyami.kitetorrent.alert.HashFailedAlert

// take what is there:
for (alert in engine.popAlerts()) if (alert is HashFailedAlert) println(alert.message())

// or collect them as they come, until the engine is closed. Do one or the other:
scope.launch { engine.alertFlow.collect { println(it.message()) } }
```

An alert goes to one taker of that queue, and only if its category is in `ALERT_MASK`. The engine keeps the last 4096 for you, and `engine.droppedAlerts` counts those that were lost because nobody took them in time. The observers of a torrent do not take anything away from the queue, and get the alerts of every category.

[Alerts](alerts.md) lists all of them, with their categories, their order, and what gets lost when.

## Move and rename files

The torrent can move its files while it goes on, and give single ones another name:

```kotlin
session.moveStorage("/data/finished")
session.renameFile(0, "film/better name.mkv")   // below that directory
```

`renameFile` moves a file only if the torrent has used it. Before that, it only takes the new name.

Some files have another name on the disk from the start, and `renamedFiles()` has those too. On Windows and Android, `aux.c` becomes `_aux.c`, and `Who?.mp3` becomes `Who_.mp3`. If two names differ only in case, the second one gets a number, such as `a.1.txt`.

`moveStorage` is quick on one volume. To another volume it copies every byte, which can take minutes. Nothing stops the copy, so `pause()`, `removeTorrent()` and `engine.close()` wait for it. If the process ends in between, no data is lost.

Neither function replaces a file that is there already. If one of them throws, everything is where it was. `saveResumeData()` has the new directory in `savePath` and the new names in `renamedFiles`. In the next run, open the storage at `savePath`. The names are applied for you. To begin with other names, pass `renamedFiles` in the `TorrentAddSpec`.

## Pause and resume

Pause ends all connections, tells the trackers, and returns when it is over. Resume picks back up:

```kotlin
session.pause()
// ... later ...
session.resume()
```

Pausing a single torrent is independent of the engine. You can also pause and resume the **entire** engine at once with `engine.pauseSession()` / `engine.resumeSession()`, which affects every torrent it holds.

A torrent also pauses itself when its storage fails, for example because the disk is full. It raises a `FileErrorAlert` and a `TorrentErrorAlert`, and `session.storageError` says what went wrong. Call `resume()` once the disk is usable again.

## Priorities

### File priorities

For multi-file torrents, you can choose which files to download. Pass one integer per file, in the torrent's file order. `0` means "do not download this file"; higher values raise its priority.

```kotlin
// download only files 0 and 2; skip file 1
session.setFilePriorities(intArrayOf(1, 0, 1))
```

The integers go from 0 to 7. `DownloadPriority` has names for four of them: `DONT_DOWNLOAD` (0), `LOW_PRIORITY` (1), `DEFAULT_PRIORITY` (4) and `TOP_PRIORITY` (7). A file set to `DONT_DOWNLOAD` is not downloaded, apart from the pieces it shares with a file you want.

The storage follows the priorities. An ignored file is not written: what has to be downloaded of it, because it shares a piece with a file you do want, is kept in a hidden `.parts` file in the save directory. When you want the file after all, that data moves into it. A file that exists already when you ignore it is left as it is.

To have a file ignored from the start, so that it is never created, put `filePriorities` into the [`TorrentAddSpec`](#saying-more-about-it).

### Piece priorities

Priorities can also be set at piece granularity through the session's piece-priority control, which the scheduler reads when it picks the next block. This is what powers selective and ordered downloading; the most common case (in-order delivery) has its own switch, below.

## Sequential download

By default the picker is **rarest-first**: it grabs the least-available pieces first, which is best for swarm health and overall speed. When you would rather stream a file in order (video, a large archive you unpack as it lands), flip the session to sequential:

```kotlin
session.updateOptions { it.copy(sequentialDownload = true) }
```

Pieces then arrive in index order instead of rarest-first. `PieceVerified` reports them in roughly ascending order, so a consumer can start reading the front of the file while the rest is still downloading.

!!! tip
    Sequential download trades a little swarm efficiency for in-order availability. Leave it off for plain "download the whole thing as fast as possible" jobs; turn it on for progressive playback.

## Resuming a download

There are two ways to pick a torrent back up, and they behave differently.

### Fast resume, from saved resume data

Pass a `ResumeSnapshot` as `resume`, and the session takes over the pieces that were there when it was saved. It does not read them again, which is the point of a fast resume.

The resume data remembers the size, the time of the last change and the identity of each file. Pieces of a file where one of these is different now are hashed before anybody hears of them. After a crash, `FileDiskIo` knows which pieces it has written since the last save, and only these are hashed. It keeps a small hidden journal next to the files for that. If somebody else has changed a file, or if the storage is another one, all pieces of that file are hashed.

This finds what happens to files by accident. Resume data that somebody made up on purpose is another matter. If yours comes from a place that others can write to, have everything hashed:

```kotlin
val session = engine.addTorrent(torrent, disk, resume, ResumeCheck.EVERYTHING)
```

The totals and priorities in it are still taken as they are. If they matter, authenticate the bytes yourself before you parse them.

### Rechecking files already on disk

Without resume data, `start()` looks for files that are there already. Every piece whose bytes may be complete, going by the sizes of the files, is hashed, and only the ones that match are claimed. The torrent is in the state `CHECKING` meanwhile, and no peer is told anything before that is over. What is missing or wrong is downloaded.

To check everything again later, for example because another program changed the files, call `recheck`:

```kotlin
session.recheck(full = true)
```

With `full = true` it reads every piece, also the ones of which nothing seems to be there. The connections are closed while it runs.

### Saving and restoring resume data

To persist and restore progress, save the session's resume data and feed it back on the next launch:

```kotlin
// before closing: take the torrent out, and get its progress, priorities and peers of that moment
val removed = engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true))
val resume = (removed as RemoveTorrentResult.Removed).resumeData!!
val bytes = ResumeData.write(resume)   // store these yourself

// next launch: read them and resume
val restored = ResumeData.read(bytes)
val torrent = restored.torrent!!   // the torrent is in there too
val session = engine.addTorrent(torrent, FileDiskIo(torrent.storage, "/downloads"), resume = restored)
```

`session.saveResumeData()` returns the same while the torrent runs, which is good for a copy now and then in case the app crashes. What is written to a file after that looks like a change of the file, and is hashed again. If you pause the torrent before you save, that is saved too, and it waits for a `resume()` in the next run. Pass `isPaused = false` in a `TorrentAddSpec` if you do not want that.

A `ResumeSnapshot` is everything a torrent needs to go on as if it had never stopped: its pieces and the blocks of unfinished ones, priorities, renamed files, trackers, web seeds, DHT nodes, known and banned peers, the options, whether it was paused, and its totals and times. For a v2 magnet link it also has the piece hashes that came from peers. What a `TorrentAddSpec` says itself counts more than what is in its `resume`.

The bytes are in libtorrent's format, and files of libtorrent can be read too. Some things about them:

- libtorrent has features that KiteTorrent has not, such as `seed_mode`, `upload_mode` or a full allocation. If a file asks for one of these, its name is in `unsupported`, and `addTorrent` throws an `UnsupportedResumeException`. To go on without it, pass `resume.copy(unsupported = emptyList())`.
- Files that KiteTorrent has written have a `snapshot_version`. In files of libtorrent, `paused` counts only for a torrent that takes no turns (`auto_managed` is 0), because libtorrent also pauses those that wait for theirs.
- Files of KiteTorrent from before there was a `snapshot_version` have options in them that no version went by: the rate limits, the trackers, the web seeds, `paused`, and the switches for the DHT, peer exchange and the queue. They still do not count. To use the trackers of the torrent, add it from its `.torrent` file, or pass `trackers`.
- A file from a newer version is refused.

`ResumeData.read` throws a `TorrentException` if the progress, priorities or names cannot belong to the torrent, and a `BdecodeException` or `TorrentException` if the bytes are damaged. Both are a `KiteTorrentException`, like every error that comes from data or from the other side. Then add the torrent without resume data, and the files are checked.

## How the scheduler works

You do not call any of the machinery below directly: it runs inside the session. It is documented here because it decides which peer is asked for which block, and that decision drives your download speed.

### Dynamic per-peer request queues

Each peer connection keeps a pipeline of outstanding block requests so the link never goes idle waiting for a round trip. The depth of that pipeline is computed per peer, per tick:

```
depth = request_queue_time × measured_rate / block_size
```

clamped to `[2, max_out_request_queue]`. A new or slow peer starts shallow and **slow-starts**: the depth grows by one block at a time until the peer's measured download rate stops climbing. A fast peer gets a deep queue and a slow peer stays shallow, so one slow peer cannot hold blocks that the swarm needs.

The rate that feeds this formula comes from the `Stat` accounting. `request_queue_time` and `max_out_request_queue` are read from [`SettingsPack`](engine-settings.md), with libtorrent's defaults.

### Tit-for-tat choking

Upload slots are a finite resource, so the session runs periodic **choke rounds**. It unchokes the peers that are giving you the best download rate (reciprocity: you serve the peers who serve you). One of the slots is **optimistic** and rotates, to give a fresh peer a chance to prove itself. Choked peers are not served. The number of slots and the round interval come from `unchoke_slots_limit` and `unchoke_interval` in settings.

### Snubbing

If a peer holds outstanding requests but sends no payload for `piece_timeout`, it is **snubbed**:

- its request queue collapses to a single block, so it can no longer hold a deep pipeline;
- the picker flips to **reverse** order for that peer (most-common-first), so a stalled peer no longer blocks the rare pieces that other peers need;
- its newest blocking request is cancelled, but only **after** a replacement has been requested from someone else, so the picker cannot immediately return the same block to the snubbed peer.

This is exactly how the session recovers from a peer that connects, claims pieces, and then withholds them.

### End-game mode

Near the end of a download, the last few blocks can stall on slow peers. When the swarm has no free block left for an otherwise-idle peer, the session enters **end-game mode**: it requests one already-requested block from a second peer as well.

- The **first delivery wins**: the block is written once.
- Every other peer still holding that request gets a `cancel`, so no bandwidth is wasted finishing a duplicate.

`strict_end_game_mode` (from settings) controls when this starts while untouched pieces remain. The whole mechanism is exercised by an integration test that runs against a scripted peer which deliberately withholds blocks.

### Request timeouts

Snubbing is not the only guard. A maintenance tick looks for blocks that have been outstanding past `request_timeout` on a slow peer. It returns those blocks to the picker, so a silently dead request can never strand a block forever.

## Disk backends

The session talks to storage only through the `DiskIo` interface, so you choose where bytes go.

=== "Real files"

    ```kotlin
    import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
    import io.github.yuroyami.kitetorrent.session.disk.StorageMode

    val disk = FileDiskIo(
        storage = torrent.storage,
        basePath = "/downloads",
        storageMode = StorageMode.SPARSE, // or ALLOCATE
        maxOpenFiles = 40,                // the default
    )
    ```

=== "In-memory (tests)"

    ```kotlin
    import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo

    val disk = InMemoryDiskIo(torrent.storage)
    ```

    It allocates a `ByteArray` of the torrent's full size in advance, so keep it to small fixtures.

`StorageMode.SPARSE` (the default) lets the filesystem allocate space lazily. `ALLOCATE` reserves the full size of a file with the first write to it, so that a full disk shows at the start. Where the system has no call for that, as on a JVM, the file is filled with zeros, which takes a while. `FileDiskIo` does its random access through a tiny `expect`/`actual` (a `RandomAccessFile` on Kotlin/JVM and Android, POSIX on iOS), which is why this backend lives in `:kitetorrent-session` rather than the pure core.

## Closing

When you are done with a torrent, take it out of the engine. Its connections and file handles are released, the trackers are told, and the files stay where they are:

```kotlin
val result = engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true))
if (result is RemoveTorrentResult.Removed) {
    val bytes = ResumeData.write(result.resumeData!!)   // to go on with it another time
    for (failure in result.failures) println("not everything was written: $failure")
}
```

`session.close()` does the same without a result. After that the session never does anything again. Its last numbers can still be read, and everything that would change it throws a `TorrentRemovedException`. The same torrent can be added again right away.

A torrent is known by its `TorrentId`, which has its v1 and v2 info-hashes. `session.id`, `torrent.id` and `alert.torrentId` are the same, and `engine.torrentFor(id)` finds the session. Names are not unique, so do not use them for that.

To end everything and keep the DHT state for next time, close the whole engine. This takes a few seconds at most, because trackers and the router are told. Only a `moveStorage` to another volume is waited for until every byte is copied:

```kotlin
val dhtState: ByteArray? = engine.close()
```

All of these return when nothing is running any more, and calling them twice does no harm. `cancel()` ends either of them at once and without telling anyone, which is also what happens when the scope of the engine ends.

---

For the full type list and signatures, see the [API reference](https://yuroyami.github.io/KiteTorrent/api/).

Next: [Magnet links](magnets.md): start from a magnet URI when you do not have the `.torrent` yet. Or learn what happens once a download completes in [Seeding](seeding.md).
