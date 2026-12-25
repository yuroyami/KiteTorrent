// Derived from libtorrent 2.0.12: include/libtorrent/add_torrent_params.hpp
// Copyright (c) 2009-2020, Arvid Norberg
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2017-2018, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

/**
 * What can be changed about a torrent at any time, also while it is running. Each of these has an
 * effect, and is saved with the resume data.
 *
 * @property maxConnections the most peers at a time. Null leaves it to the engine.
 * @property maxUploads the most peers to upload to at a time, or [NO_LIMIT]. Null takes the setting
 *   `unchoke_slots_limit`. It counts from the next round of choosing on.
 * @property uploadLimit the most bytes to send in a second, or 0 for no limit. The limits of the
 *   engine count too.
 * @property downloadLimit the most bytes to receive in a second, or 0 for no limit.
 * @property sequentialDownload take the pieces in their order, and not the rarest first.
 * @property superSeeding while seeding, show each peer one piece at a time, and the next one when it
 *   has passed that on. This spreads the first copy of a torrent with the least upload.
 * @property useDht look for peers in the DHT, and be found there. A private torrent never does.
 * @property usePeerExchange tell peers about other peers, and listen when they do. A private torrent
 *   never does.
 * @property isAutoManaged whether the engine may keep it waiting when there are more torrents than
 *   its `activeLimit`. One that is not neither waits nor counts.
 * @property shareRatioLimit pause the finished torrent when it has uploaded this many thousandths of
 *   its size. 0 is no limit.
 * @property seedTimeLimitSeconds pause the finished torrent after this time. 0 is no limit. The time
 *   in earlier runs counts, if there is resume data of them.
 */
public data class TorrentRuntimeOptions(
    val maxConnections: Int? = null,
    val maxUploads: Int? = null,
    val uploadLimit: Int = 0,
    val downloadLimit: Int = 0,
    val sequentialDownload: Boolean = false,
    val superSeeding: Boolean = false,
    val useDht: Boolean = true,
    val usePeerExchange: Boolean = true,
    val isAutoManaged: Boolean = true,
    val shareRatioLimit: Int = 0,
    val seedTimeLimitSeconds: Int = 0,
) {
    init {
        require(maxConnections == null || maxConnections > 0) { "a torrent cannot have $maxConnections connections" }
        require(maxUploads == null || maxUploads >= NO_LIMIT) { "a torrent cannot have $maxUploads uploads" }
        require(uploadLimit >= 0 && downloadLimit >= 0) { "a rate cannot be negative" }
        require(shareRatioLimit >= 0 && seedTimeLimitSeconds >= 0) { "a limit for seeding cannot be negative" }
    }

    public companion object {
        public const val NO_LIMIT: Int = -1
    }
}
