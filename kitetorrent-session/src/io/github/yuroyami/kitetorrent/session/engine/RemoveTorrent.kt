// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot

/**
 * How to take a torrent out of the engine, see [KiteTorrentEngine.removeTorrent].
 *
 * @property tellTrackers send `event=stopped`, for which the trackers get as long as
 *   `stop_tracker_timeout` says. Without it they list us until they notice.
 * @property saveResumeData return what is needed to go on with it later. This is the best moment for
 *   that, because nothing is written any more.
 */
public data class RemoveTorrentOptions(
    val tellTrackers: Boolean = true,
    val saveResumeData: Boolean = false,
)

/** What became of a [KiteTorrentEngine.removeTorrent]. Either way the torrent [id] is not there any more. */
public sealed interface RemoveTorrentResult {
    public val id: TorrentId

    /**
     * This call has removed it.
     *
     * @property resumeData for the next time, if [RemoveTorrentOptions.saveResumeData] asked for it.
     * @property failures what went wrong when its files were written out and closed. If there is
     *   something here, some of the data may be missing on disk.
     */
    public data class Removed(
        override val id: TorrentId,
        val resumeData: ResumeSnapshot?,
        val failures: List<Failure>,
    ) : RemoveTorrentResult

    /** It was not there. Somebody else has removed or closed it, or it was never added. */
    public data class NotFound(override val id: TorrentId) : RemoveTorrentResult
}

/** The torrent was removed or closed, so nothing can be done with it any more. */
public class TorrentRemovedException(public val id: TorrentId) : IllegalStateException("the torrent was removed")
