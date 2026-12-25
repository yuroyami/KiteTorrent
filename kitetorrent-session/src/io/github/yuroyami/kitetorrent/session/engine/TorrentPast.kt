// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import kotlin.time.Clock

internal fun epochSeconds(): Long = Clock.System.now().epochSeconds

/** The times of a [TorrentHistory] while they still change. Whoever uses it needs the lock of the torrent. */
internal class TorrentPast {
    private var before = TorrentHistory()
    private var addedAt = epochSeconds()
    private var completedAt = 0L
    private var activeMs = 0L
    private var seedingMs = 0L

    /** How long the torrent was running with all that is wanted here. */
    var finishedMs = 0L
        private set
    var lastDownloadAt = 0L
    var lastUploadAt = 0L
    var lastSeenCompleteAt = 0L

    /** Go on from [history]. */
    fun takeOver(history: TorrentHistory) {
        before = history
        if (history.addedAt > 0) addedAt = history.addedAt
        completedAt = history.completedAt
        activeMs = history.activeSeconds * 1000L
        finishedMs = history.finishedSeconds * 1000L
        seedingMs = history.seedingSeconds * 1000L
        lastDownloadAt = history.lastDownloadAt
        lastUploadAt = history.lastUploadAt
        lastSeenCompleteAt = history.lastSeenCompleteAt
    }

    /** The torrent was in [state] for another [ms]. */
    fun tick(ms: Long, state: TorrentState) {
        activeMs += ms
        if (state != TorrentState.SEEDING && state != TorrentState.FINISHED) return
        finishedMs += ms
        if (state == TorrentState.SEEDING) seedingMs += ms
        if (completedAt == 0L) completedAt = epochSeconds()
    }

    /** What trackers have said before counts as long as they say nothing now, which is a negative number. */
    fun toHistory(uploaded: Long, downloaded: Long, seeds: Int, leechers: Int) = TorrentHistory(
        totalUploaded = uploaded,
        totalDownloaded = downloaded,
        activeSeconds = seconds(activeMs),
        finishedSeconds = seconds(finishedMs),
        seedingSeconds = seconds(seedingMs),
        addedAt = addedAt,
        completedAt = completedAt,
        lastDownloadAt = lastDownloadAt,
        lastUploadAt = lastUploadAt,
        lastSeenCompleteAt = lastSeenCompleteAt,
        seeds = if (seeds >= 0) seeds else before.seeds,
        leechers = if (leechers >= 0) leechers else before.leechers,
    )

    private fun seconds(ms: Long): Int = (ms / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
