// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The permits for connections that are being set up, over all torrents. Downloads come first, then the
 * torrent that has the fewest permits, and of one torrent the addresses that were not tried before.
 * Torrents that only upload never get more than a part of them.
 */
internal class HalfOpen(private val limit: Int = EngineLinks.MAX_HALF_OPEN) {
    /** One permit, or the wish for one. [owner] is the torrent. */
    inner class Permit(val owner: Any, val isDownload: Boolean, val isRetry: Boolean) {
        internal val turn = CompletableDeferred<Unit>()

        /** Give it back. More than once does no harm. */
        fun release() = change { State(it.held - this, it.waiting - this) }
    }

    private class State(val held: Set<Permit> = emptySet(), val waiting: List<Permit> = emptyList())

    private val state = MutableStateFlow(State())

    /** How many permits are given out. */
    val inUse: Int get() = state.value.held.size

    /** Somebody waits because all permits are given out. */
    val isCrowded: Boolean get() = state.value.let { it.held.size >= limit && it.waiting.isNotEmpty() }

    suspend fun acquire(owner: Any, isDownload: Boolean, isRetry: Boolean): Permit {
        val permit = Permit(owner, isDownload, isRetry)
        change { State(it.held, it.waiting + permit) }
        try {
            permit.turn.await()
        } catch (e: Throwable) {
            permit.release()
            throw e
        }
        return permit
    }

    private fun change(step: (State) -> State) {
        var chosen = emptyList<Permit>()
        state.update { before ->
            var now = step(before)
            chosen = buildList {
                while (true) {
                    val next = next(now) ?: break
                    now = State(now.held + next, now.waiting - next)
                    add(next)
                }
            }
            now
        }
        for (permit in chosen) permit.turn.complete(Unit)
    }

    private fun next(state: State): Permit? {
        if (state.held.size >= limit || state.waiting.isEmpty()) return null
        val each = state.held.groupingBy { it.owner }.eachCount()
        val uploading = state.held.count { !it.isDownload }
        return state.waiting
            .filter { it.isDownload || uploading < maxOf(limit / 4, 1) && (each[it.owner] ?: 0) < maxOf(limit / 16, 1) }
            .minWithOrNull(compareBy({ !it.isDownload }, { each[it.owner] ?: 0 }, { it.isRetry }))
    }
}
