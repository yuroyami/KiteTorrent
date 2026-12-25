// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.torrent.RelativePath
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot

/**
 * Which torrent to add to an engine, and how, see [KiteTorrentEngine.addTorrent]. All of it is in force
 * before the torrent talks to anyone.
 *
 * What is null here comes from [resume], and what is not there either comes from the [torrent] or has
 * its usual value. So this has the last word.
 *
 * @property storage makes the storage. It is called once, and only if the torrent is really added. From
 *   then on the torrent owns the result, and closes it. No other torrent can be added or removed
 *   meanwhile, so do nothing slow in there.
 * @property resume the state of an earlier run.
 * @property resumeCheck how much of [resume] to believe.
 * @property options what can also be changed later, with [TorrentSession.updateOptions].
 * @property isPaused add it without starting it. It waits for [TorrentSession.resume].
 * @property trackers the announce URLs by tier, in place of those of the torrent.
 * @property webSeeds the addresses of web seeds, in place of those of the torrent.
 * @property dhtNodes DHT nodes to begin with, as host and port, next to those of the torrent. A private
 *   torrent does not use them.
 * @property peers peers to connect to, next to those in [resume].
 * @property filePriorities one for each file, from 0 for not at all to 7. A file that is not wanted is
 *   never created. With these, the priorities in [resume] do not count, those of the pieces included.
 * @property renamedFiles the path of each file that is to have another one than in the torrent, below the
 *   directory of the storage. The storage only looks for the files there, it does not move them.
 * @property ifPresent what to do if the engine has this torrent already.
 */
public data class TorrentAddSpec(
    val torrent: TorrentInfo,
    val storage: (TorrentInfo) -> DiskIo,
    val resume: ResumeSnapshot? = null,
    val resumeCheck: ResumeCheck = ResumeCheck.CHANGED_FILES,
    val options: TorrentRuntimeOptions? = null,
    val isPaused: Boolean? = null,
    val trackers: List<List<String>>? = null,
    val webSeeds: List<String>? = null,
    val dhtNodes: List<HostPort> = emptyList(),
    val peers: List<HostPort> = emptyList(),
    val filePriorities: List<Int>? = null,
    val renamedFiles: Map<Int, String>? = null,
    val ifPresent: IfPresent = IfPresent.FAIL,
) {
    init {
        if (filePriorities != null) {
            require(filePriorities.size == torrent.numFiles) { "${filePriorities.size} priorities for ${torrent.numFiles} files" }
            for (priority in filePriorities) require(priority in 0..7) { "priority $priority is outside 0..7" }
        }
        for (index in renamedFiles.orEmpty().keys) require(index in 0 until torrent.numFiles) { "there is no file $index" }
        for (name in renamedFiles.orEmpty().values) require(RelativePath.ofOrNull(name) != null) { "'$name' is not a path below the directory of the storage" }
    }

    /** All that a session begins with, in one place. */
    internal fun snapshot(): ResumeSnapshot {
        val base = resume ?: ResumeSnapshot(torrent)
        return base.copy(
            trackers = trackers ?: base.trackers,
            webSeeds = webSeeds ?: base.webSeeds,
            dhtNodes = dhtNodes + base.dhtNodes,
            filePriorities = filePriorities ?: base.filePriorities,
            piecePriorities = if (filePriorities != null) emptyList() else base.piecePriorities,
            renamedFiles = renamedFiles ?: base.renamedFiles,
            options = options ?: base.options,
            isPaused = isPaused ?: base.isPaused,
        )
    }
}

/** What to do with a torrent that the engine has already. */
public enum class IfPresent {
    /** Throw. */
    FAIL,

    /** Return the one that is there, and leave it as it is. */
    RETURN_EXISTING,
}

/**
 * A [ResumeSnapshot] asks for something that KiteTorrent cannot do. To go on without that, pass a copy
 * whose [ResumeSnapshot.unsupported] is empty.
 *
 * @property features what it is, by the names in the file.
 */
public class UnsupportedResumeException(public val features: List<String>) :
    IllegalArgumentException("the resume data asks for what is not supported: ${features.joinToString()}")

/** Throws an [IllegalArgumentException] unless a session of [torrent] can go on from [snapshot]. */
internal fun requireOurs(torrent: TorrentInfo, snapshot: ResumeSnapshot) {
    val v1 = snapshot.infoHashV1 ?: snapshot.torrent?.infoHashV1
    val v2 = snapshot.infoHashV2 ?: snapshot.torrent?.infoHashV2
    // it may have been saved while only one of the two was known
    require((v1 == null || torrent.infoHashV1 == null || v1 == torrent.infoHashV1) && (v2 == null || torrent.infoHashV2 == null || v2 == torrent.infoHashV2)) {
        "the resume data belongs to another torrent"
    }
    val have = snapshot.havePieces
    require(have.isEmpty() || have.size() == torrent.numPieces || have.isPaddedTo(torrent.numPieces)) {
        "the resume data knows ${have.size()} pieces, and the torrent has ${torrent.numPieces}"
    }
    if (snapshot.unsupported.isNotEmpty()) throw UnsupportedResumeException(snapshot.unsupported)
}

/**
 * Whether this can be a map of [pieces] with some zeros after it. Without the metadata nobody can tell
 * how many of the bits in the last byte count.
 */
private fun Bitfield.isPaddedTo(pieces: Int): Boolean =
    size() == (pieces + 7) / 8 * 8 && (pieces until size()).none { getBit(it) }
