// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.session.net.hostGroup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Limits how many inbound connections may be in their handshakes at a time, over all and for one
 * host, which with IPv6 is a /64. It comes before anything is read or computed for them, because until then they have cost
 * their senders nothing. Whoever finds it full is turned away and does not wait.
 */
internal class InboundGate(private val limit: Int = 64, private val limitPerHost: Int = 8) {
    private val inside = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** How many are in their handshakes now. */
    val size: Int get() = inside.value.values.sum()

    /** Let a connection from [address] in, or return null if there are too many. */
    fun enter(address: String): Ticket? {
        val host = hostGroup(address)
        while (true) {
            val now = inside.value
            val fromHost = now[host] ?: 0
            if (fromHost >= limitPerHost || now.values.sum() >= limit) return null
            if (inside.compareAndSet(now, now + (host to fromHost + 1))) return Ticket(host)
        }
    }

    inner class Ticket(private val host: String) {
        private val used = MutableStateFlow(false)

        /** The handshakes are over. Only the first call counts. */
        fun leave() {
            if (!used.compareAndSet(expect = false, update = true)) return
            inside.update { now ->
                val left = (now[host] ?: 0) - 1
                if (left > 0) now + (host to left) else now - host
            }
        }
    }
}
