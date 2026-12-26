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
 * A peer takes a slot when its handshake is complete, in either direction, and is turned away when there is
 * none for it, which is libtorrent's `too_many_connections` disconnect. The slot is returned on disconnect.
 *
 * Each active torrent has a part of the limit, and a download a larger one. As long as there are free slots
 * nobody is held to that. When there are none, a torrent with less than its part still gets one, and the
 * torrent that is furthest above its own has to end a connection.
 *
 * @param limit the cap, or 0 or less for none. It can change at any time. When it goes below what is in use, nobody is
 *   disconnected, but no slot is given out until enough peers have left.
 */
internal class ConnectionBudget(@Volatile var limit: Int) {
    private val lock = Mutex()
    private val parts = LinkedHashSet<Part>()

    /**
     * What one torrent has.
     *
     * @param isDownload whether it still wants data.
     * @param giveBack called when [owed] has grown. It must not wait.
     */
    inner class Part(private val isDownload: () -> Boolean, private val giveBack: () -> Unit) {
        internal var inUse = 0
        internal var due = 0
        internal val weight get() = if (isDownload()) DOWNLOAD_WEIGHT else 1

        /** The torrent wants connections from now on, and counts when the limit is divided. */
        suspend fun join() = lock.withLock { val _ = parts.add(this) }

        /** It wants none any more. Those that it has still count. */
        suspend fun leave() = lock.withLock { if (inUse == 0) { val _ = parts.remove(this) } }

        /** Take a connection slot; false (and no slot) when there is none for this torrent. */
        suspend fun tryAcquire(): Boolean = lock.withLock {
            val _ = parts.add(this)
            val from = if (isFullLocked()) whoGivesTo(this) ?: return false else null
            inUse++
            from?.let { it.due++; it.giveBack() }
            true
        }

        /** Return a slot taken by [tryAcquire]. */
        suspend fun release() = lock.withLock {
            if (inUse > 0) inUse--
            if (due > 0) due--
        }

        /** Whether [tryAcquire] would give a slot now. */
        suspend fun hasRoom(): Boolean = lock.withLock { !isFullLocked() || whoGivesTo(this) != null }

        /** How many connections this torrent has to end, because others got their slots. */
        suspend fun owed(): Int = lock.withLock { due }
    }

    private fun isFullLocked() = limit in 1..parts.sumOf { it.inUse - it.due }

    /** The one that is furthest above its part, if [asking] is below its own. Hold [lock]. */
    private fun whoGivesTo(asking: Part): Part? {
        val all = if (asking in parts) parts.toList() else parts + asking
        val sum = all.sumOf { it.weight }
        fun fair(part: Part) = maxOf(limit * part.weight / sum, 1)
        if (asking.inUse - asking.due >= fair(asking)) return null
        return parts.filter { it !== asking }.maxByOrNull { it.inUse - it.due - fair(it) }?.takeIf { it.inUse - it.due > fair(it) }
    }

    /** Currently held slots. */
    suspend fun inUse(): Int = lock.withLock { parts.sumOf { it.inUse } }

    /** True when every slot is taken. */
    internal suspend fun isFull(): Boolean = lock.withLock { isFullLocked() }

    private companion object {
        /** How much more a download gets than a torrent that only uploads. */
        private const val DOWNLOAD_WEIGHT = 3
    }
}
