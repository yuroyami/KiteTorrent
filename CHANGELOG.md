# Changelog

What changed for somebody who uses KiteTorrent. Whoever changes something that a user can notice writes
it here, in the same commit and in their words, below *Breaking*, *Added*, *Changed* or *Fixed*. What
stands below *Breaking* says what to write instead. [docs/compatibility.md](docs/compatibility.md) says
what a version may break.

## Unreleased

Nothing has been released yet. If you have built against an earlier snapshot, this is what you will meet.

### Breaking

- `Sha1Hash`, `Sha256Hash` and `PeerId` are types of their own. `Digest32` is gone. Make them with `of(bytes)`, and hashes also with `fromHex(hex)`.
- A torrent is known by its `TorrentId`, which has the v1 and the v2 info-hash.
- `addTorrent` takes a `TorrentAddSpec`, and the short form with a torrent and a `DiskIo` remains. The two classes called `AddTorrentParams` are gone: `TorrentRuntimeOptions` has the limits and switches of a torrent, and `ResumeSnapshot` what resume data holds.
- The hooks of the engine and of a torrent, such as `onStateChanged`, are gone. Collect `events`, `states` and `alertFlow`.
- Calls that failed with `null` or `false` throw: a `TorrentException` with a `LibtorrentError`, an `EngineException` with the failures, or an `UnsupportedResumeException`.
- `HttpsClient` says who closes the ktor client: `owned`, `borrowed` or `default`.
- Alerts that nothing sent are gone, and some names changed, so that no two public types share one. [docs/alerts.md](docs/alerts.md) has them all.
- Sockets, µTP, peer connections, trackers, the DHT node and the rate limiter are internal. Use the engine.
- Torrents that contradict themselves are refused, and so are file names that are not safe on every system, such as `aux.c`, `a:b` and names that end with a dot.
- Resume data without the sizes and times of the files, such as that of earlier snapshots and of libtorrent, leads to a full check.

### Added

- v2 and hybrid torrents exchange their hashes with peers.
- `removeTorrent`, also with the files, `recheck`, `renameFile` and `moveStorage`.
- `status()` and `statusUpdates()` say what each part of the engine does, and why something failed.
- `applySettings` returns the settings that have no effect. [docs/settings.md](docs/settings.md) lists every one.
- Peers, trackers, web seeds, the DHT and name lookups keep to one rule for proxies and private addresses. If a proxy fails, nothing goes around it.
- `ExperimentalKiteTorrentApi` marks what may still change.

### Changed

- Every connection, queue, message and file handle has a limit.
- The session module exports coroutines, `ktor-client-core` and `kotlinx-io-core`, because its API names their types.

### Fixed

- A finished download, a complete torrent and a torrent that shares are told apart.
- Resume data is checked against the torrent and against the files on disk before anybody relies on it.
