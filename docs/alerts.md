# Alerts

An alert says that something has happened: a peer came, a tracker answered, a disk is full. This page lists every alert there is. Each of them is really sent, on every platform that the session module runs on, and a test forces it.

## Where to take them

| | What you get | Filtered |
|---|---|---|
| `engine.popAlerts()` | What has come since the last call. | by `ALERT_MASK` |
| `engine.alertFlow` | The same, one after the other as they come. | by `ALERT_MASK` |
| `session.events` | The alerts of one torrent, each in a `TorrentEvent.AlertPosted`. | no |

The first two take from the same queue, so use one of them, and in one place. Observers of a torrent take nothing away from it. [Downloading](downloading.md#events) has examples of both.

- **The mask.** `IntSetting.ALERT_MASK` is a sum of `AlertCategory` values. An alert goes to the queue if one of its categories is in it. The default is only `error`, so set it to `AlertCategory.all` to see everything. With 0 there is nothing in the queue.
- **Losing some.** Nothing ever waits for you. The queue holds 4096 alerts. When it is full the oldest are lost, whatever they are about, and `engine.droppedAlerts` counts them. Some alerts can be caused by anybody: `IncomingConnectionAlert`, `PeerConnectAlert`, `PeerDisconnectedAlert`, `PeerBlockedAlert`, `DhtGetPeersAlert` and `DhtAnnounceAlert`. Of each of these the queue takes 300 at once and then 5 in a second, and the rest counts as lost. Leave the categories `peer`, `ipBlock` and `dht` out of the mask if you do not need them. Do not build something on an alert that must not be missed. What you have to know is also in `session.state`, `engine.status()` or the result of the call.
- **Which torrent.** `torrentId` says so, also after the torrent is gone. It is null for a connection that was refused before anyone knew what it wants, for a peer that we did not ask for metadata because it is blocked, and for a `scrape()` of a torrent that the engine does not have.
- **Too early.** You can only observe a torrent that `addTorrent` has returned. What happens before that is just in the queue: `AddTorrentAlert`, and `FastresumeRejectedAlert` if the resume data came with the torrent. Add it with `isPaused = true` and resume it later, and an observer misses nothing else.
- **Before there is a torrent.** While the engine looks for the metadata of a magnet link, or runs `discoverPeers()`, there are no alerts about trackers and the DHT. What went wrong is in the exception or the result.

## Order

These come in a fixed order:

- An announce: `TrackerAnnounceAlert`, then `TrackerErrorAlert`, or `TrackerWarningAlert` if there is a warning and `TrackerReplyAlert`.
- The last piece of a download: `PieceFinishedAlert`, `FileCompletedAlert`, `TorrentFinishedAlert`, `StateChangedAlert`. Several pieces can be done at the same time, and then their alerts are mixed.
- A disk that fails: `FileErrorAlert`, `TorrentErrorAlert`, `TorrentPausedAlert`.
- `TorrentRemovedAlert` is the last one about a torrent.

## All alerts

The numbers are those of `alert_type` in libtorrent. *About* says which properties there are: those of a peer or a tracker have a torrent as well.

<!-- alerts.py begins here -->
| Alert | Number | Categories | About | When |
|---|---|---|---|---|
| `AddTorrentAlert` | 67 | `status` | torrent | Posted when a torrent was added, and when adding one has failed. |
| `DhtAnnounceAlert` | 55 | `dht` | engine | Posted when another node announces a peer to our DHT node, and has the token for it. |
| `DhtBootstrapAlert` | 62 | `dht` | engine | Posted when we have joined the DHT, because one of the routers has answered. |
| `DhtErrorAlert` | 73 | `dht`, `error` | engine | Posted when the DHT did not do what it was asked to: no router has answered, no node has answered a lookup, or none has accepted an announce. |
| `DhtGetPeersAlert` | 56 | `dht` | engine | Posted when another node asks our DHT node for the peers of a torrent. |
| `DhtReplyAlert` | 16 | `dht`, `tracker` | tracker | Posted when the DHT has answered a lookup of a torrent, also if it knows no peer of it. |
| `ExternalIpAlert` | 47 | `status` | engine | Posted when we learn which address others see us under, and again when they see another one. |
| `FastresumeRejectedAlert` | 53 | `status`, `error` | torrent | Posted when resume data could not be believed as it is. |
| `FileCompletedAlert` | 6 | `fileProgress` | torrent | Posted when the last piece of a file was downloaded. |
| `FileErrorAlert` | 43 | `status`, `error`, `storage` | torrent | Posted when the storage fails to read or write. |
| `FileRenameFailedAlert` | 8 | `storage` | torrent | Posted when `renameFile()` has failed, and the file has the name that it had. |
| `FileRenamedAlert` | 7 | `storage` | torrent | Posted when `renameFile()` has given a file another name. |
| `HashFailedAlert` | 18 | `status` | torrent | Posted when a piece that was just downloaded does not match its hash. |
| `IncomingConnectionAlert` | 66 | `peer` | engine | Posted when somebody connects to us, before it is known which torrent it is for, if any. |
| `ListenFailedAlert` | 48 | `status`, `error` | engine | Posted when the port could not be opened. |
| `ListenSucceededAlert` | 49 | `status` | engine | Posted when a port is open and others can reach us on it, once for TCP and once for UDP. |
| `MetadataFailedAlert` | 44 | `error` | torrent | Posted when a magnet link comes to nothing, because no peer had the metadata or because what they sent makes no torrent. |
| `MetadataReceivedAlert` | 45 | `status` | torrent | Posted when a peer has sent us the metadata for a magnet link. |
| `PeerBanAlert` | 19 | `peer` | peer | Posted when a peer is banned because it has provably sent wrong data too often. |
| `PeerBlockedAlert` | 54 | `ipBlock` | peer | Posted when we do not talk to an address, because of the IP filter or because no peer can be there. |
| `PeerConnectAlert` | 23 | `connect` | peer | Posted when a peer has shown who it is and is one of ours from now on, whoever has called whom. |
| `PeerConnectFailedAlert` | 200 | `connect` | peer | Posted when a peer that we called cannot be reached. |
| `PeerDisconnectedAlert` | 24 | `connect` | peer | Posted when a peer that had a `PeerConnectAlert` is gone, whatever the reason. |
| `PeerErrorAlert` | 22 | `peer` | peer | Posted when a peer asks for something that it may not ask for, and is disconnected. |
| `PeerSnubbedAlert` | 21 | `peer` | peer | Posted when a peer has not sent what we asked it for in a long time, which is `piece_timeout`. |
| `PeerUnsnubbedAlert` | 20 | `peer` | peer | Posted when a peer that had a `PeerSnubbedAlert` sends something again. |
| `PieceFinishedAlert` | 27 | `pieceProgress` | torrent | Posted when a piece was downloaded, written and matches its hash. |
| `PortmapAlert` | 51 | `portMapping` | engine | Posted when a router has mapped a port for the first time, or another one than before. |
| `PortmapErrorAlert` | 50 | `portMapping`, `error` | engine | Posted when a router did not map a port. |
| `ScrapeFailedAlert` | 14 | `tracker`, `error` | tracker | Posted when a tracker has not answered a `scrape()`. |
| `ScrapeReplyAlert` | 13 | `tracker` | tracker | Posted when a tracker has answered a `scrape()`. |
| `StateChangedAlert` | 10 | `status` | torrent | Posted when a torrent goes from one state to another. |
| `StorageMovedAlert` | 33 | `storage` | torrent | Posted when `moveStorage()` has moved all files. |
| `StorageMovedFailedAlert` | 34 | `storage` | torrent | Posted when `moveStorage()` has failed, and all files are where they were. |
| `TorrentCheckedAlert` | 41 | `status` | torrent | Posted when a check of the files has come to its end, also if resume data has left nothing to look at. |
| `TorrentErrorAlert` | 64 | `error`, `status` | torrent | Posted when a torrent stops because of an error, which `resume()` can end. |
| `TorrentFinishedAlert` | 26 | `status` | torrent | Posted when the last piece that was still wanted is here. |
| `TorrentPausedAlert` | 39 | `status` | torrent | Posted when a torrent has paused, whoever wanted it, and all connections, writes and announces are over. |
| `TorrentRemovedAlert` | 4 | `status` | torrent | Posted when a torrent is gone, whoever has removed or closed it, and after everything of it is over. |
| `TorrentResumedAlert` | 40 | `status` | torrent | Posted when a paused torrent goes on. |
| `TrackerAnnounceAlert` | 17 | `tracker` | tracker | Posted when an announce is about to be sent to a tracker. |
| `TrackerErrorAlert` | 11 | `tracker`, `error` | tracker | Posted when an announce of a torrent has failed, whatever the cause. |
| `TrackerReplyAlert` | 15 | `tracker` | tracker | Posted when a tracker has accepted an announce. |
| `TrackerWarningAlert` | 12 | `tracker`, `error` | tracker | Posted when an HTTP tracker has accepted an announce and has a warning for us. |
| `UdpErrorAlert` | 46 | `error` | engine | Posted when UDP cannot go through the proxy. |
| `UrlSeedAlert` | 42 | `peer`, `error` | torrent | Posted when a request to a web seed has failed. |
<!-- alerts.py ends here -->

libtorrent has more than these. What an application asks for there and gets as an alert, such as resume data, statistics or the contents of a piece, a function returns here.
