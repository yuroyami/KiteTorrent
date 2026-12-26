// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Keeps the connections of [HttpFetcher] for further requests to the same server. Whoever has made one
 * has to [close] it.
 */
internal class HttpKeeper {
    private class Kept(val key: Any, val connection: TcpConnection, val since: TimeMark)

    /** Null once this is closed. */
    private val idle = MutableStateFlow<List<Kept>?>(emptyList())

    /** A connection that leads where [key] says, or null. The server may have closed it meanwhile. */
    fun take(key: Any): TcpConnection? {
        while (true) {
            val all = idle.value ?: return null
            val found = all.lastOrNull { it.key == key } ?: return null
            if (!idle.compareAndSet(all, all - found)) continue
            if (found.since.elapsedNow() < MAX_IDLE) return found.connection
            found.connection.close()
        }
    }

    fun keep(key: Any, connection: TcpConnection) {
        val kept = Kept(key, connection, TimeSource.Monotonic.markNow())
        while (true) {
            val all = idle.value
            if (all == null || all.size >= MAX_KEPT) return connection.close()
            if (idle.compareAndSet(all, all + kept)) return
        }
    }

    /** Close what nobody uses now. */
    fun closeIdle() {
        idle.getAndUpdate { if (it == null) null else emptyList() }?.forEach { it.connection.close() }
    }

    fun close() {
        idle.getAndUpdate { null }?.forEach { it.connection.close() }
    }

    private companion object {
        /** Many servers close a connection after a minute. */
        val MAX_IDLE = 30.seconds
        const val MAX_KEPT = 8
    }
}
