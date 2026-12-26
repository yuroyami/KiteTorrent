// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlin.time.Duration

/** How a tracker is doing. */
public enum class TrackerState {
    /** It was not asked yet. If another tracker of its tier works, it does not have to be. */
    WAITING,
    WORKING,

    /** The last announce has failed, and [TrackerInfo.error] says why. */
    FAILING,
}

/**
 * One tracker of a torrent at one moment, see [TorrentSession.trackers].
 *
 * @property tier trackers are tried tier by tier, and one that works is enough for its tier.
 * @property fails how many announces in a row have failed.
 * @property error why the last one has failed, or empty.
 * @property nextAnnounceIn when it can be asked again. Zero means as soon as it is its turn.
 * @property seeds how many peers have the whole torrent, or null if the tracker has not said so.
 * @property leechers the same for those that do not have all of it.
 */
@ConsistentCopyVisibility
public data class TrackerInfo internal constructor(
    val url: String,
    val tier: Int,
    val state: TrackerState,
    val fails: Int,
    val error: String,
    val nextAnnounceIn: Duration,
    val seeds: Int?,
    val leechers: Int?,
)
