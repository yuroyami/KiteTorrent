// Derived from libtorrent 2.0.12: include/libtorrent/add_torrent_params.hpp
// Copyright (c) 2009-2020, Arvid Norberg
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2017-2018, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.frozen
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
 * It never changes. What it is made of is copied, and what it returns can only be read.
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
public class ResumeSnapshot(
    public val torrent: TorrentInfo? = null,
    public val infoHashV1: Sha1Hash? = torrent?.infoHashV1,
    public val infoHashV2: Sha256Hash? = torrent?.infoHashV2,
    public val name: String = torrent?.name.orEmpty(),
    public val savePath: String = "",
    trackers: List<List<String>>? = null,
    webSeeds: List<String>? = null,
    dhtNodes: List<HostPort> = emptyList(),
    peers: List<Endpoint> = emptyList(),
    bannedPeers: List<Endpoint> = emptyList(),
    filePriorities: List<Int> = emptyList(),
    piecePriorities: List<Int> = emptyList(),
    havePieces: Bitfield = Bitfield(),
    unfinishedPieces: Map<Int, Bitfield> = emptyMap(),
    renamedFiles: Map<Int, String> = emptyMap(),
    fileFingerprints: List<String> = emptyList(),
    public val options: TorrentRuntimeOptions = TorrentRuntimeOptions(),
    public val isPaused: Boolean = false,
    public val history: TorrentHistory = TorrentHistory(),
    public val completeSent: Boolean = false,
    public val trackerKey: Int = 0,
    unsupported: List<String> = emptyList(),
) {
    public val trackers: List<List<String>>? = trackers?.map { it.frozen() }?.frozen()
    public val webSeeds: List<String>? = webSeeds?.frozen()
    public val dhtNodes: List<HostPort> = dhtNodes.frozen()
    public val peers: List<Endpoint> = peers.frozen()
    public val bannedPeers: List<Endpoint> = bannedPeers.frozen()
    public val filePriorities: List<Int> = filePriorities.frozen()
    public val piecePriorities: List<Int> = piecePriorities.frozen()
    public val havePieces: Bitfield = havePieces.frozen()
    public val unfinishedPieces: Map<Int, Bitfield> = unfinishedPieces.mapValues { it.value.frozen() }.frozen()
    public val renamedFiles: Map<Int, String> = renamedFiles.frozen()
    public val fileFingerprints: List<String> = fileFingerprints.frozen()
    public val unsupported: List<String> = unsupported.frozen()

    /** The same with some of it replaced. */
    public fun copy(
        torrent: TorrentInfo? = this.torrent,
        infoHashV1: Sha1Hash? = this.infoHashV1,
        infoHashV2: Sha256Hash? = this.infoHashV2,
        name: String = this.name,
        savePath: String = this.savePath,
        trackers: List<List<String>>? = this.trackers,
        webSeeds: List<String>? = this.webSeeds,
        dhtNodes: List<HostPort> = this.dhtNodes,
        peers: List<Endpoint> = this.peers,
        bannedPeers: List<Endpoint> = this.bannedPeers,
        filePriorities: List<Int> = this.filePriorities,
        piecePriorities: List<Int> = this.piecePriorities,
        havePieces: Bitfield = this.havePieces,
        unfinishedPieces: Map<Int, Bitfield> = this.unfinishedPieces,
        renamedFiles: Map<Int, String> = this.renamedFiles,
        fileFingerprints: List<String> = this.fileFingerprints,
        options: TorrentRuntimeOptions = this.options,
        isPaused: Boolean = this.isPaused,
        history: TorrentHistory = this.history,
        completeSent: Boolean = this.completeSent,
        trackerKey: Int = this.trackerKey,
        unsupported: List<String> = this.unsupported,
    ): ResumeSnapshot = ResumeSnapshot(
        torrent, infoHashV1, infoHashV2, name, savePath, trackers, webSeeds, dhtNodes, peers, bannedPeers,
        filePriorities, piecePriorities, havePieces, unfinishedPieces, renamedFiles, fileFingerprints, options,
        isPaused, history, completeSent, trackerKey, unsupported,
    )

    /** All of it, for the comparison. A [torrent] is the same as another with the same info-hashes. */
    private fun parts(): List<Any?> = listOf(
        torrent?.id, infoHashV1, infoHashV2, name, savePath, trackers, webSeeds, dhtNodes, peers, bannedPeers,
        filePriorities, piecePriorities, havePieces, unfinishedPieces, renamedFiles, fileFingerprints, options,
        isPaused, history, completeSent, trackerKey, unsupported,
    )

    override fun equals(other: Any?): Boolean = this === other || other is ResumeSnapshot && parts() == other.parts()

    override fun hashCode(): Int = parts().hashCode()

    override fun toString(): String = "ResumeSnapshot($name, ${havePieces.count()} of ${havePieces.size()} pieces, isPaused=$isPaused)"
}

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
public data class TorrentHistory(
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
    public companion object {
        public const val UNKNOWN: Int = -1
    }
}
