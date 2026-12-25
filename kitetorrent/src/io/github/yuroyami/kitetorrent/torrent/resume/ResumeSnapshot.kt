package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions

/**
 * The state of a torrent at one moment, to go on with it later. A session makes these, [ResumeData]
 * turns them into bytes and back, and an engine takes them when the torrent is added again.
 *
 * All of it is taken over then. The three exceptions are for the application, and the engine only
 * keeps them: [savePath], the [name], and what is in [unsupported].
 *
 * @property torrent the metadata, if it is known.
 * @property infoHashV1 with [infoHashV2], says which torrent this is when there is no [torrent].
 * @property savePath where the application has put the files. It is what the application says when it
 *   saves.
 * @property trackers the announce URLs by tier, or null for those of the torrent.
 * @property webSeeds the addresses of web seeds (BEP 19), or null for those of the torrent.
 * @property dhtNodes DHT nodes to begin with, as host and port.
 * @property peers peers to connect to at once.
 * @property bannedPeers hosts that sent too much corrupt data. The port does not matter.
 * @property filePriorities one for each file, from 0 to 7. Files beyond the end have the usual one.
 * @property piecePriorities one for each piece, from 0 to 7. They count more than those of the files.
 * @property havePieces the pieces that are complete.
 * @property unfinishedPieces for each piece that is not, its blocks that are on disk.
 * @property renamedFiles the new path of each file that is not called what the torrent calls it.
 * @property fileFingerprints what identifies the data of each file at the time of saving, or an empty
 *   string for a file whose pieces have to be hashed again. [havePieces] is only believed for files
 *   that still have the same one. The storage makes these up.
 * @property isPaused whether the user has paused it. One that waits for its turn is not paused.
 * @property completeSent whether the trackers know that the download is complete.
 * @property trackerKey what tells a tracker that we are the same as before, although our address has
 *   changed. 0 is none.
 * @property unsupported what the file asks for that KiteTorrent cannot do, by the names in the file.
 *   An engine refuses such a snapshot, unless it is told to go on without that. It is not written.
 */
data class ResumeSnapshot(
    val torrent: TorrentInfo? = null,
    val infoHashV1: Sha1Hash? = torrent?.infoHashV1,
    val infoHashV2: Sha256Hash? = torrent?.infoHashV2,
    val name: String = torrent?.name.orEmpty(),
    val savePath: String = "",
    val trackers: List<List<String>>? = null,
    val webSeeds: List<String>? = null,
    val dhtNodes: List<HostPort> = emptyList(),
    val peers: List<Endpoint> = emptyList(),
    val bannedPeers: List<Endpoint> = emptyList(),
    val filePriorities: List<Int> = emptyList(),
    val piecePriorities: List<Int> = emptyList(),
    val havePieces: Bitfield = Bitfield(),
    val unfinishedPieces: Map<Int, Bitfield> = emptyMap(),
    val renamedFiles: Map<Int, String> = emptyMap(),
    val fileFingerprints: List<String> = emptyList(),
    val options: TorrentRuntimeOptions = TorrentRuntimeOptions(),
    val isPaused: Boolean = false,
    val history: TorrentHistory = TorrentHistory(),
    val completeSent: Boolean = false,
    val trackerKey: Int = 0,
    val unsupported: List<String> = emptyList(),
)

/**
 * What a torrent has been through, over all runs. Times are in seconds, and points in time are in
 * seconds since 1970, with 0 for never.
 *
 * @property activeSeconds how long it was not paused.
 * @property finishedSeconds how much of that it had everything that is wanted. The limit on the time
 *   of seeding is about this.
 * @property seedingSeconds how much of that it had every piece.
 * @property lastSeenCompleteAt when somebody had all of it for the last time.
 * @property seeds how many the trackers said have all of it, or [UNKNOWN].
 * @property leechers how many the trackers said are still downloading, or [UNKNOWN].
 */
data class TorrentHistory(
    val totalUploaded: Long = 0,
    val totalDownloaded: Long = 0,
    val activeSeconds: Int = 0,
    val finishedSeconds: Int = 0,
    val seedingSeconds: Int = 0,
    val addedAt: Long = 0,
    val completedAt: Long = 0,
    val lastDownloadAt: Long = 0,
    val lastUploadAt: Long = 0,
    val lastSeenCompleteAt: Long = 0,
    val seeds: Int = UNKNOWN,
    val leechers: Int = UNKNOWN,
) {
    companion object {
        const val UNKNOWN: Int = -1
    }
}
