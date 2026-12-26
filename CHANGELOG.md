# Changelog

What changed for somebody who uses KiteTorrent. Whoever changes something that a user can notice writes
it here, in the same commit and in their words, below *Breaking*, *Added*, *Changed* or *Fixed*. What
stands below *Breaking* says what to write instead. [docs/compatibility.md](docs/compatibility.md) says
what a version may break.

## Unreleased

Nothing yet.

## 0.1.0 - 2026-12-26

The first release. If you have built against an earlier snapshot, this is what you will meet.

### Breaking

- `Sha1Hash`, `Sha256Hash` and `PeerId` are types of their own. `Digest32` is gone. Make them with `of(bytes)`, and hashes also with `fromHex(hex)`.
- A torrent is known by its `TorrentId`, which has the v1 and the v2 info-hash.
- `addTorrent` takes a `TorrentAddSpec`, and the short form with a torrent and a `DiskIo` remains. The two classes called `AddTorrentParams` are gone: `TorrentRuntimeOptions` has the limits and switches of a torrent, and `ResumeSnapshot` what resume data holds.
- The hooks of the engine and of a torrent, such as `onStateChanged`, are gone. Collect `events`, `states` and `alertFlow`.
- Calls that failed with `null` or `false` throw: a `TorrentException` with a `LibtorrentError`, an `EngineException` with the failures, or an `UnsupportedResumeException`.
- `HttpsClient` says who closes the ktor client: `owned`, `borrowed` or `default`.
- The libraries are published as Kotlin Archives (KAR): one file for the common code, iOS and JS instead of one module for each. For iOS and JS you need Kotlin 2.5.0 or the Kotlin Toolchain 0.15.0. The JVM and Android keep their modules.
- `BdecodeNode.Type` and `UtMetadata.Type` are called `Kind`, because a type cannot have that name in Swift.
- Alerts that nothing sent are gone, and some names changed, so that no two public types share one. [docs/alerts.md](docs/alerts.md) has them all.
- `LocalInterfaces` is gone, because nothing used it. The address for port mapping is that of the route to the router.
- Sockets, µTP, peer connections, trackers, the DHT node and the rate limiter are internal. Use the engine.
- Torrents that contradict themselves are refused.
- `MerkleTree.addHashesWithProof` is gone, because it could store hashes at a wrong place. Use `Merkle.verifyProof` to check a proof.
- Resume data without the sizes and times of the files, such as that of earlier snapshots and of libtorrent, leads to a full check.

### Added

- v2 and hybrid torrents exchange their hashes with peers.
- `removeTorrent`, which can return the resume data, `recheck`, `renameFile` and `moveStorage`.
- `status()` and `statusUpdates()` say what each part of the engine does, and why something failed.
- `applySettings` returns the settings that have no effect. [docs/settings.md](docs/settings.md) lists every one.
- Peers, trackers, web seeds, the DHT and name lookups keep to one rule for proxies and private addresses. If a proxy fails, nothing goes around it.
- `ExperimentalKiteTorrentApi` marks what may still change.
- `DocumentDiskIo` for Android writes into a folder that the user has picked. [docs/mobile.md](docs/mobile.md) says what else an app needs.
- Java 11 is enough. It was 21.
- The JVM and Android artifacts have the license and the notices in them, below `META-INF/licenses/`.
- `TorrentSession.peers()` lists the connected peers with their client, progress and speed ([#177](https://github.com/yuroyami/KiteTorrent/issues/177)).
- `TorrentSession` can list, add and replace trackers and announce at once: `trackers()`, `addTracker`, `replaceTrackers` and `announceNow` ([#178](https://github.com/yuroyami/KiteTorrent/issues/178)).
- `EngineStatus.externalPort` is the port that the router has opened ([#179](https://github.com/yuroyami/KiteTorrent/issues/179)).
- Peers in the same local network find each other without a tracker (BEP 14), except on iOS. `enable_lsd` switches it off ([#182](https://github.com/yuroyami/KiteTorrent/issues/182)).

### Changed

- Every connection, queue, message and file handle has a limit.
- The session module exports coroutines, `ktor-client-core` and `kotlinx-io-core`, because its API names their types.
- Other clients and trackers no longer take KiteTorrent for KTorrent: the peer id begins with `-KI` and not with `-KT`.

### Fixed

- A finished download, a complete torrent and a torrent that shares are told apart.
- After a change of the proxy or of anonymous mode, no uTP packet that was ready before goes out any more. One could still go to the new proxy.
- `saveResumeData` on a torrent that has not started yet returns what it was given, and not that it has nothing.
- On iOS an error of a file reaches you. A full disk looked like a good write before, and later like a bad peer.
- Resume data is checked against the torrent and against the files on disk before anybody relies on it.
- A connection that arrives just as the engine closes is closed as well, also after `cancel()`. It stayed open for as long as the process ran.
- On Android, closing the engine could end the whole app with a `ClosedSelectorException`.
- On Android 5 and 6 the network could stop for good when a connection was closed at the wrong moment. `ktor-client-cio` still can, see [docs/mobile.md](docs/mobile.md#android).
- Moving or renaming files before a torrent starts knows the names that files were given in an earlier run, and priorities that are set before the start stay.
- A torrent that was finished in an earlier run could say again that it has finished, once a priority changed.
- `DocumentDiskIo` did not see a change of a document in the second of the save. From Android 8.1 on it does.
- After the end of a uTP stream, a peer could still fill its buffer of 64 KiB.
- Web seeds of one torrent take turns. The first ones could keep the others from ever being asked.
- `saveResumeData` could look at the files of a torrent that had just been closed.
- While a magnet link waits for its metadata, memory is taken only for what has arrived, and a peer that refuses is left at once.
- A long text from a tracker no longer keeps a torrent busy. What a tracker says is cut after 1,000 characters.
- A closed connection ends after three seconds at most, also if the other side does not read.
- An address such as `http://[::1]x80/` from a tracker or a redirect is refused. It was read as port 80, or ended in an exception.
- A long message of a peer takes memory only as it arrives.
- A peer that repeats what it has no longer keeps the torrent busy.
- One peer can no longer fill the list of peers to call through peer exchange. One that sends it too often is disconnected.
- The IP filter also blocks an IPv4 address that is written as IPv6.
- Peers cannot get the metadata of a private torrent from us.
- Metadata and hashes that peers ask for count against the upload limit. Before, only blocks did.
- A peer cannot make us read the same piece again and again to tell it the hashes.
- A peer hears that we are interested only while it has something that we want. Before, a seed said so to everyone, and took upload slots from peers that need them.
- A torrent takes at most three peers with the same address, unless `allow_multiple_connections_per_ip` is on. The setting had no effect before.
- `inactivity_timeout` has an effect: in a full torrent, a peer that neither side has any use for makes room.
- A super-seed offers another piece to a peer that has the first one already, and gives a piece that a peer does not take to others.
- Peers hear about all pieces when super-seeding is turned off. Before, they stopped after their current piece.
- Callers that hang up at once no longer keep other peers from connecting. This was on macOS.
- The trackers of a magnet link are asked a few at a time, and only the first 100. Before, a long list took a socket for each at once.
- A very long magnet link is parsed quickly. Before, one could keep the calling thread busy for a long time.
- A tracker, web seed or proxy with several addresses is reached if one of the first four answers. Before, only the first address was tried.
- The name of a proxy is looked up in the background. Before, an app that runs the engine on the main thread could not use a proxy by name on Android.
- On iOS, names with IPv4 and IPv6 addresses are reached over IPv4. An address that is only IPv6 fails with a clear error, because ktor cannot connect to it yet.
- Datagrams from a SOCKS5 proxy are always checked against its address, also when the proxy is given by name.
- The DHT node answers with at most `dht_upload_rate_limit` bytes per second. Before, that setting had no effect and nothing limited the sum of all answers.
- The DHT node keeps at most 500 peers for a torrent and 20,000 in all, and only a few for each address.
- The DHT node gives out a random choice of the peers that it knows. Before, it always gave out the same 100.
- A DHT node counts as alive only when it has answered. Before, it was enough that others named it twice.
- A v2 torrent whose name is about 4,090 characters long is refused with a `TorrentException`. Before, it was an `IllegalArgumentException`.
- The metadata of a magnet link with a v1 and a v2 hash has to fit both. Before, only the v1 hash was checked.
- A DHT answer with IPv6 peers has a quarter as many as one with IPv4, so that it fits in a packet.
- When a DHT node changes its id, its neighbors in the table are asked soon whether they are there, and keep the failures that they have.
- A piece of a file that nobody wants was downloaded anyway if a pad file came after it.
- A router that is set with `natpmp_gateway` is asked to remove the port mappings when the engine closes.
- `connections_limit` of 0 or less means no limit. Before, nobody could connect.
- A tracker that refuses is left alone for as long as it says, or for half an hour. It was asked again after seconds.
- The text of a UDP tracker that refuses is in `TrackerErrorAlert.failureReason`.
- UPnP copes with a router that has given the port to another device, or that only knows mappings that never end. Peers and trackers are told the port that the router has mapped.
- `http` trackers and web seeds work through an HTTP proxy that allows `CONNECT` only for `https`.
- UDP trackers get the path and query of their URL (BEP 41). Some need it to know who asks.
- An idle engine asks the DHT much less: a part of the routing table is refreshed every 15 minutes, and not every minute.
- With `dht_enforce_node_id`, queries from nodes with a wrong id get an error. They were answered as always.
- `renameFile` refuses a name below another file of the torrent. The torrent could not write after that.
- `PeerList` waits before it offers a peer again also after 18 hours.
- An engine that is cancelled while a torrent looks for peers in the DHT could end the app with a `DhtClosedException`.
- With `activeLimit`, a torrent that was added just when another one paused could wait for ever.
- `recheck` and `applyResumeData` return also when they are called just before a paused torrent starts.
- If `applyResumeData` fails, the storage goes back to the priorities of before. It could hide a wanted file.
- An `http` request that is given up just as its connection opens no longer leaves the socket open.
- Calls from the main thread of Android reach `http` trackers, the router and peers over TCP.
- Torrents with file names that Windows cannot store, such as `aux.c` or `Who?.mp3`, can be downloaded. On Windows and Android those files get another name on the disk.
- Files whose names differ only in case no longer overwrite each other. The second one gets a number.
- `renameFile` before the first use no longer moves a file that the torrent has never used.
- `engine.externalIp` and `ExternalIpAlert` also work without NAT-PMP: the DHT, HTTP trackers and UPnP routers are heard as well.
- A new public address is noticed at once if the router names it, and in minutes otherwise. The old one could stay for a day.
- A proxy that cannot be reached is reported as `FailureKind.PROXY`, also if the system refuses the connection.
- A rate limit of `Int.MAX_VALUE` is no limit, and no longer an `IllegalArgumentException`.
- A hybrid torrent exchanges data with libtorrent 2 over connections that are not encrypted: a peer may use the v2 info-hash in its handshake.
- Trackers are told what was transferred since the torrent was started, and no longer the totals of earlier runs again.
- A silent tracker no longer delays the peers of the others. All tiers of a torrent are asked at the same time, and the peers of each answer are used at once.
- A verified piece no longer syncs its file to the device, which slowed downloads down. The files are synced before resume data is saved, and when a torrent finishes, pauses or closes ([#159](https://github.com/yuroyami/KiteTorrent/issues/159), [#176](https://github.com/yuroyami/KiteTorrent/issues/176)).
- Files that nobody has used for two minutes are closed, and so are those of a paused torrent ([#175](https://github.com/yuroyami/KiteTorrent/issues/175)).
- A torrent stops with a storage error when somebody has deleted one of its files, instead of finishing without it. After `resume` it downloads the file again ([#161](https://github.com/yuroyami/KiteTorrent/issues/161)).
- On Windows the files of a running torrent can be moved and deleted ([#174](https://github.com/yuroyami/KiteTorrent/issues/174)).
- After the app was killed, only the pieces written since the last save are hashed, and not whole files again. `FileDiskIo` keeps a small hidden journal for that ([#165](https://github.com/yuroyami/KiteTorrent/issues/165)).
- A search in the DHT no longer waits for silent nodes. It asks the next node after a second, hands over peers with each answer, and the announce uses the tokens of the search that has just run ([#154](https://github.com/yuroyami/KiteTorrent/issues/154)).
- A torrent that starts before the DHT knows any node is searched for as soon as it does. One with few peers is searched for every five minutes ([#167](https://github.com/yuroyami/KiteTorrent/issues/167)).
- All nodes in a saved DHT state are used after a restart, not only eight of them ([#168](https://github.com/yuroyami/KiteTorrent/issues/168)).
- A uTP connection can carry up to 1 MiB per round trip, and not only 64 KiB. All of them together keep no more than 32 MiB beyond the 64 KiB that each has for itself ([#152](https://github.com/yuroyami/KiteTorrent/issues/152)).
- Peers of finished torrents do not hold up a new download any more. Downloads connect first, torrents take turns, and an address gets less time while others wait. `PeerConnectFailedAlert` tells of a peer that cannot be reached ([#156](https://github.com/yuroyami/KiteTorrent/issues/156)).
- A peer without uTP is called over TCP after half a second, and not after three ([#157](https://github.com/yuroyami/KiteTorrent/issues/157)).
- The metadata of a magnet link also comes over uTP, and from peers that call us ([#169](https://github.com/yuroyami/KiteTorrent/issues/169)).
- Each torrent has a part of `connections_limit`. A busy one ends connections when another one has less than its part ([#170](https://github.com/yuroyami/KiteTorrent/issues/170)).
- SHA-1 and SHA-256 use the implementation of the platform on the JVM, Android and iOS, and a check of the files hashes four pieces at a time ([#166](https://github.com/yuroyami/KiteTorrent/issues/166)).
- Web seeds are much faster. Connections stay open, a request can cover many pieces, several are under way at a time, and a redirect is remembered for five minutes. `urlseed_pipeline_size` and `urlseed_max_request_bytes` have an effect now ([#158](https://github.com/yuroyami/KiteTorrent/issues/158)).
- The engine recovers when the system takes its sockets away. The new `networkChanged()` tells it that the network is another one, so that it connects and announces again at once ([#160](https://github.com/yuroyami/KiteTorrent/issues/160)).
- Port mapping and the encryption of outgoing connections follow `applySettings` while the engine runs ([#180](https://github.com/yuroyami/KiteTorrent/issues/180)).
- `handshake_client_version` names your app to peers and to the router. Without it, `user_agent` does ([#181](https://github.com/yuroyami/KiteTorrent/issues/181)).
