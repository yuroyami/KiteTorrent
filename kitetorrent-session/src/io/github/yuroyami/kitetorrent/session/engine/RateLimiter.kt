// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.bandwidth.BandwidthChannel
import io.github.yuroyami.kitetorrent.bandwidth.BandwidthManager
import io.github.yuroyami.kitetorrent.bandwidth.BandwidthSocket
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Session-wide upload/download rate limiting: the live driver for the pure
 * [BandwidthManager]/[BandwidthChannel] port.
 *
 * libtorrent gives `session_impl` one `bandwidth_manager` per direction plus a
 * global `bandwidth_channel` pair, with per-torrent channels layered on top; a
 * `peer_connection` asks for quota before moving payload and is parked in the
 * manager's queue when the buckets are empty. This class is that wiring on
 * coroutines: [acquireUpload]/[acquireDownload] **suspend** until the requested
 * bytes are granted, and a periodic [update] (driven by [start]'s ticker, or by a
 * test directly) refills the buckets and releases parked waiters. This is the
 * `on_tick` → `update_quotas` cadence.
 *
 * A channel whose limit is `0` is unlimited and never participates (libtorrent
 * skips zero-throttle channels when assembling a request's channel list), so with
 * no limits configured every acquire returns immediately.
 *
 * Download limiting works by delaying the receive path *after* the bytes arrived
 * (back-pressure: a reader that stops draining stalls the sender's TCP window),
 * which is also how libtorrent's receive quota throttles a peer.
 *
 * Only payload is limited. Everything else a peer is sent goes out at once, so there is nothing
 * for it to have priority over here. Whoever stops waiting leaves the queue at that moment, and
 * what it had been given goes back.
 *
 * [scope] runs the ticker. When it is cancelled the limiter is closed, as with [close].
 */
internal class RateLimiter(
    private val scope: CoroutineScope,
    private val updateIntervalMs: Long = 250,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val lock = Mutex()
    private val uploadManager = BandwidthManager(UPLOAD_CHANNEL)
    private val downloadManager = BandwidthManager(DOWNLOAD_CHANNEL)

    /** The session-global upload token bucket (`m_upload_channel`). */
    val uploadChannel = BandwidthChannel()

    /** The session-global download token bucket (`m_download_channel`). */
    val downloadChannel = BandwidthChannel()

    private var ticker: Job? = null

    @Volatile
    private var closed = false

    /** Cap session upload at [bytesPerSecond] (0 = unlimited). `upload_rate_limit`. */
    fun setUploadLimit(bytesPerSecond: Int) = uploadChannel.throttle(bytesPerSecond.coerceAtLeast(0))

    /** Cap session download at [bytesPerSecond] (0 = unlimited). `download_rate_limit`. */
    fun setDownloadLimit(bytesPerSecond: Int) = downloadChannel.throttle(bytesPerSecond.coerceAtLeast(0))

    fun uploadLimit(): Int = uploadChannel.throttle()
    fun downloadLimit(): Int = downloadChannel.throttle()

    /** A per-torrent channel pair to layer under the global limit (`peer_class` lite). */
    fun newTorrentChannels(): TorrentBandwidth = TorrentBandwidth()

    /** Start the periodic refill ticker. Idempotent. */
    suspend fun start() {
        lock.withLock {
            if (ticker != null || closed) return
            ticker = scope.launch {
                try {
                    val begin = timeSource.markNow()
                    var credited = 0L
                    while (true) {
                        delay(updateIntervalMs)
                        // Not the interval: a tick that comes late has to make up for it.
                        val now = begin.elapsedNow().inWholeMilliseconds
                        update(now - credited)
                        credited = now
                    }
                } finally {
                    withContext(NonCancellable) { close() }
                }
            }
        }
    }

    /**
     * One scheduling round: refill the buckets with [dtMilliseconds] worth of quota
     * and dispatch satisfied waiters. Exposed for deterministic tests.
     */
    suspend fun update(dtMilliseconds: Long) {
        lock.withLock {
            uploadManager.updateQuotas(dtMilliseconds)
            downloadManager.updateQuotas(dtMilliseconds)
        }
    }

    /** How many wait for the upload limit now, and how many for the download limit. */
    suspend fun waiting(): Pair<Int, Int> = lock.withLock { uploadManager.queueSize() to downloadManager.queueSize() }

    /** Suspend until [bytes] of upload quota are granted. */
    suspend fun acquireUpload(bytes: Int, torrent: TorrentBandwidth? = null) =
        acquire(uploadManager, uploadChannel, torrent?.upload, bytes)

    /** Suspend until [bytes] of download quota are granted. */
    suspend fun acquireDownload(bytes: Int, torrent: TorrentBandwidth? = null) =
        acquire(downloadManager, downloadChannel, torrent?.download, bytes)

    /**
     * Stop limiting, and release everyone who waits (the `bandwidth_manager::close` semantics).
     * When this returns, nobody waits any more. Idempotent.
     */
    suspend fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            uploadManager.close()
            downloadManager.close()
        }
        ticker?.cancel()
    }

    private suspend fun acquire(
        manager: BandwidthManager,
        global: BandwidthChannel,
        torrent: BandwidthChannel?,
        bytes: Int,
    ) {
        var remaining = bytes
        while (remaining > 0 && !closed) {
            val waiter = Waiter()
            val granted = lock.withLock {
                if (closed) return
                // zero-throttle channels are unlimited and excluded, like upstream
                val channels = ArrayList<BandwidthChannel>(2)
                if (global.throttle() > 0) channels.add(global)
                if (torrent != null && torrent.throttle() > 0) channels.add(torrent)
                if (channels.isEmpty()) return // nothing limits this direction
                manager.requestBandwidth(waiter, remaining, priority = 1, chans = channels)
            }
            if (granted > 0) return // banked quota covered it instantly
            val assigned = try {
                waiter.done.await()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { lock.withLock { giveBack(manager, waiter, global, torrent) } }
                throw e
            }
            if (assigned <= 0) return // manager shut down
            remaining -= assigned
        }
    }

    /** Hold [lock]. */
    private fun giveBack(manager: BandwidthManager, waiter: Waiter, global: BandwidthChannel, torrent: BandwidthChannel?) {
        manager.cancel(waiter)
        // It may have been served just now, and not have got around to using it.
        if (waiter.amount > 0) {
            global.returnQuota(waiter.amount)
            torrent?.returnQuota(waiter.amount)
        }
    }

    /** Bridges one suspended acquire to the manager's [BandwidthSocket] callback. */
    private class Waiter : BandwidthSocket {
        val done = CompletableDeferred<Int>()

        /** What it was given in the end. Guarded by [lock]. */
        var amount = 0

        override fun assignBandwidth(channel: Int, amount: Int) {
            this.amount = amount
            done.complete(amount)
        }
        override fun isDisconnecting(): Boolean = false
    }

    companion object {
        /** `peer_connection::upload_channel`. */
        const val UPLOAD_CHANNEL = 0

        /** `peer_connection::download_channel`. */
        const val DOWNLOAD_CHANNEL = 1
    }
}

/**
 * A torrent's upload/download token-bucket pair, layered under the session-global
 * channels the way libtorrent stacks `bandwidth_channel`s (global → torrent) in a
 * peer's request. Limits of 0 = unlimited.
 */
internal class TorrentBandwidth {
    val upload = BandwidthChannel()
    val download = BandwidthChannel()

    fun setUploadLimit(bytesPerSecond: Int) = upload.throttle(bytesPerSecond.coerceAtLeast(0))
    fun setDownloadLimit(bytesPerSecond: Int) = download.throttle(bytesPerSecond.coerceAtLeast(0))
}
