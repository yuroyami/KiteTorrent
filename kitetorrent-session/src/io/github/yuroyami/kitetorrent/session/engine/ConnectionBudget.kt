// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * The session-wide connection cap, the enforcement half of libtorrent's
 * `connections_limit` setting (`session_impl::m_settings`, default 200).
 *
 * Every torrent shares one budget. A peer takes a slot ([tryAcquire]) when its handshake is
 * complete, in either direction, and is turned away when none is free, which is libtorrent's
 * `too_many_connections` disconnect. The slot is returned on disconnect ([release]).
 *
 * @param limit the cap, or 0 or less for none. It can change at any time. When it goes below what is in use, nobody is
 *   disconnected, but no slot is given out until enough peers have left.
 */
internal class ConnectionBudget(@Volatile var limit: Int) {
    private val lock = Mutex()
    private var inUse = 0

    /** Take a connection slot; false (and no slot) when the session is full. */
    suspend fun tryAcquire(): Boolean = lock.withLock {
        if (limit in 1..inUse) return false
        inUse += 1
        true
    }

    /** Return a slot taken by [tryAcquire]. */
    suspend fun release() {
        lock.withLock { if (inUse > 0) inUse -= 1 }
    }

    /** Currently held slots. */
    suspend fun inUse(): Int = lock.withLock { inUse }

    /** True when there is no point in connecting to anyone. */
    internal suspend fun isFull(): Boolean = lock.withLock { limit in 1..inUse }
}
