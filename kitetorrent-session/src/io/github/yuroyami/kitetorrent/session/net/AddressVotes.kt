// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * Finds out the public IPv4 address of this machine from what others say (libtorrent's `ip_voter`).
 * Anybody can lie, so each source has one vote, and it takes [NEEDED] of them. The router is ours, so
 * a new answer of it counts at once. Not safe to use from two threads at a time.
 */
internal class AddressVotes(private val timeSource: TimeSource = TimeSource.Monotonic) {
    /** The address, or null if it is not known. */
    var current: String? = null
        private set

    private val votes = HashMap<String, Int>()
    private val sources = HashSet<String>()
    private var since = timeSource.markNow()
    private var fromRouter: String? = null

    /** The router says that we have [address]. True if [current] has changed. */
    fun router(address: ByteArray): Boolean {
        val name = nameOf(address) ?: return false
        if (name == fromRouter) return false // it has had its say, and the others may know better
        fromRouter = name
        startAgain()
        return adopt(name)
    }

    /** The tracker at [host] says it. Without a DHT there may be no other source, so the first one counts at once. */
    fun tracker(address: ByteArray, host: String): Boolean = vote(address, host, if (current == null) NEEDED else 1)

    /** The DHT node at [host] says it. */
    fun node(address: ByteArray, host: String): Boolean = vote(address, host, 1)

    private fun vote(address: ByteArray, host: String, weight: Int): Boolean {
        val name = nameOf(address) ?: return false
        // Votes from long ago would keep an address that we no longer have.
        if (sources.size >= MAX_SOURCES || since.elapsedNow() >= ROUND) startAgain()
        if (!sources.add(networkOf(host))) return false
        val count = (votes[name] ?: 0) + weight
        votes[name] = count
        return count >= NEEDED && count > (votes[current] ?: 0) && adopt(name)
    }

    /** Forget everything. */
    fun clear() {
        startAgain()
        fromRouter = null
        current = null
    }

    private fun startAgain() {
        votes.clear()
        sources.clear()
        since = timeSource.markNow()
    }

    private fun adopt(name: String): Boolean = (name != current).also { current = name }

    private fun nameOf(address: ByteArray): String? = if (address.size == 4 && Destinations.isPublic(address)) addressLiteral(address) else null

    /** Who has one address often has its neighbors as well. */
    private fun networkOf(host: String): String {
        val address = canonicalAddress(host) ?: return host
        return if (':' in address) address.split(':').take(3).joinToString(":") else address.substringBeforeLast('.')
    }

    private companion object {
        const val NEEDED = 3
        const val MAX_SOURCES = 50
        val ROUND = 5.minutes
    }
}
