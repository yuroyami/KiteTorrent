// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlin.math.max

/**
 * The pure "stop seeding?" decision. This is the port of libtorrent's share-ratio and
 * seed-time limit checks (`session_impl::recalculate_auto_managed_torrents`,
 * `torrent::seed_ratio` / `is_seed_limit_reached`). Kept side-effect-free so the policy is
 * exhaustively unit-testable; [io.github.yuroyami.kitetorrent.session.engine.TorrentSession]
 * consults it on its maintenance tick and pauses when it returns true.
 */
internal object SeedingLimits {

    /** Sentinel for "no limit" in both the per-mille ratio and the seconds-valued time limit. */
    const val UNLIMITED = 0

    /**
     * @param uploaded total bytes uploaded for this torrent.
     * @param downloaded total bytes downloaded (0 for a torrent added as a finished seed).
     * @param totalSize the size of what is here to be uploaded. It is the floor for the ratio denominator, so a
     *   never-downloaded seed still has a meaningful ratio ("upload N× the torrent size").
     * @param seedingSeconds seconds since the torrent finished, while it was running.
     * @param ratioLimitPerMille share-ratio cap in per-mille (2000 = 2.0×); [UNLIMITED] = off.
     * @param seedTimeLimitSeconds seed-time cap in seconds; [UNLIMITED] = off.
     * @return true once either active limit is met.
     */
    fun shouldStopSeeding(
        uploaded: Long,
        downloaded: Long,
        totalSize: Long,
        seedingSeconds: Long,
        ratioLimitPerMille: Int,
        seedTimeLimitSeconds: Int,
    ): Boolean {
        if (ratioLimitPerMille > UNLIMITED) {
            val denom = max(max(downloaded, totalSize), 1L)
            // uploaded/denom >= ratio/1000  ⇔  uploaded*1000 >= denom*ratio
            if (compareProducts(max(uploaded, 0L), 1000, denom, ratioLimitPerMille) >= 0) return true
        }
        if (seedTimeLimitSeconds > UNLIMITED && seedingSeconds >= seedTimeLimitSeconds) return true
        return false
    }

    /** Compares `a * m` with `b * n` for non-negative numbers, whose products may need 94 bits. */
    private fun compareProducts(a: Long, m: Int, b: Long, n: Int): Int {
        fun low(x: Long, y: Int) = (x and 0xFFFFFFFFL) * y
        fun high(x: Long, y: Int) = (x ushr 32) * y + (low(x, y) ushr 32)
        val byHigh = high(a, m).compareTo(high(b, n))
        return if (byHigh != 0) byHigh else (low(a, m) and 0xFFFFFFFFL).compareTo(low(b, n) and 0xFFFFFFFFL)
    }
}
