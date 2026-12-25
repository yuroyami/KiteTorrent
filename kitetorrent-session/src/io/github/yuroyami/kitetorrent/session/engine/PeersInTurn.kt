// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Peers to ask for something, from several sources. The sources take turns, so one that knows a thousand
 * useless peers does not keep those of the others waiting.
 */
internal class PeersInTurn {
    /** What is left of one source: [peers] from [at] on. */
    private class Rest(val peers: List<HostPort>, val at: Int = 0)

    private data class State(val sources: List<Rest> = emptyList(), val isEnded: Boolean = false)

    private val state = MutableStateFlow(State())

    fun add(peers: Collection<HostPort>) {
        if (peers.isNotEmpty()) state.update { it.copy(sources = it.sources + Rest(peers.toList())) }
    }

    /** No more come. Those that are left can still be taken. */
    fun end() = state.update { it.copy(isEnded = true) }

    /** The next one, or null at the end. */
    suspend fun next(): HostPort? {
        while (true) {
            val now = state.first { it.sources.isNotEmpty() || it.isEnded }
            val source = now.sources.firstOrNull() ?: return null
            val others = now.sources.drop(1)
            val rest = if (source.at + 1 < source.peers.size) others + Rest(source.peers, source.at + 1) else others
            if (state.compareAndSet(now, now.copy(sources = rest))) return source.peers[source.at]
        }
    }
}
