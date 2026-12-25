// Derived from libtorrent 2.0.12: src/kademlia/rpc_manager.cpp
// Copyright (c) 2006-2017, 2019-2020, Arvid Norberg
// Copyright (c) 2015, 2017, Steven Siloti
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.dht

import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextBytes
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.canonicalAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Matches outgoing DHT queries to their replies: the port of libtorrent's `rpc_manager`
 * (`src/kademlia/rpc_manager.cpp`). [query] sends one datagram and suspends until
 * [dispatchResponse] is given the reply or the timeout passes.
 *
 * A reply counts only if it echoes the random transaction id **and** comes from the address and
 * port that was asked, so knowing or guessing the id is not enough to answer for another node.
 *
 * It holds no lock. Every call has to come from one thread at a time, which `DhtNode` arranges
 * by running everything on a dispatcher limited to one worker. It owns neither the socket nor
 * the receive loop.
 *
 * libtorrent also shortens the timeout for a slow node and widens the search meanwhile. Here
 * every query has the same [timeoutMillis].
 */
internal class DhtRpc(
    private val socket: DatagramTransport,
    /** Source of transaction ids. A test can pass a deterministic one. */
    private val random: SecureRandom = SystemRandom,
    /** Per-query reply timeout in ms. Default 15 000, libtorrent's `rpc_manager` `timeout`. */
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) {
    /**
     * A query waiting for its reply. [host] is null when the query went to a name that only a
     * proxy can resolve; the reply is then matched on port and transaction id alone.
     */
    private class Pending(val host: String?, val port: Int) {
        val reply = CompletableDeferred<DhtMessage.Response>()
    }

    private val pending = HashMap<List<Byte>, Pending>()

    /**
     * Send the query [build] produces to [host]:[port] and wait for the reply.
     *
     * @param build given a fresh transaction id, returns the query envelope
     *   (e.g. `{ tid -> DhtMessage.buildGetPeersQuery(tid, myId, ih) }`).
     * @return the reply, or null if none came in time.
     * @throws DhtProtocolException if the node answered with a KRPC error.
     */
    suspend fun query(host: String, port: Int, build: (ByteArray) -> Entry): DhtMessage.Response? {
        val address = socket.resolve(host)
        val transactionId = newTransactionId()
        val key = transactionId.asList()
        val waiting = Pending(address, port)
        pending[key] = waiting
        try {
            socket.send(Bencode.encode(build(transactionId)), address ?: host, port)
            return withTimeoutOrNull(timeoutMillis) { waiting.reply.await() }
        } finally {
            pending.remove(key)
        }
    }

    /**
     * Give a parsed message from [host]:[port] to the query it answers. Returns false if it
     * answers none: it is a query itself, it came too late, or it came from somewhere else.
     */
    fun dispatchResponse(message: DhtMessage, host: String, port: Int): Boolean {
        if (message is DhtMessage.Query) return false
        val waiting = pending[message.transactionId.asList()] ?: return false
        if (waiting.port != port) return false
        if (waiting.host != null && waiting.host != canonicalAddress(host)) return false
        return when (message) {
            is DhtMessage.Response -> waiting.reply.complete(message)
            is DhtMessage.ErrorMessage ->
                waiting.reply.completeExceptionally(DhtProtocolException(message.code, message.message))
            is DhtMessage.Query -> false
        }
    }

    /** Number of queries currently waiting for a reply. */
    fun outstanding(): Int = pending.size

    private fun newTransactionId(): ByteArray {
        repeat(MAX_TID_ATTEMPTS) {
            val id = random.nextBytes(TRANSACTION_ID_SIZE)
            if (id.asList() !in pending) return id
        }
        // Only a broken random source gets here.
        throw IllegalStateException("could not draw an unused DHT transaction id")
    }

    companion object {
        /**
         * Transaction id width in bytes. BEP 5 lets the sender choose the length and has the
         * responder echo it. libtorrent uses 2, which is few enough to guess by sending them all.
         */
        const val TRANSACTION_ID_SIZE: Int = 4

        /** Default reply timeout: `rpc_manager`'s `timeout = seconds(15)`. */
        const val DEFAULT_TIMEOUT_MILLIS: Long = 15_000L

        private const val MAX_TID_ATTEMPTS = 64
    }
}

/**
 * Raised when a DHT node answers a query with a KRPC error (`y:"e"`, `e:[code, msg]`),
 * the read side of `incoming_error`. Carries the numeric [code] (201 generic, 203
 * protocol, 204 method-unknown, …) and the human-readable [message].
 */
internal class DhtProtocolException(
    /** KRPC error code from the `e` list. */
    val code: Int,
    message: String,
) : KiteTorrentException("DHT error $code: $message")

/** Thrown by a `DhtNode` operation that was called after, or interrupted by, [DhtNode.close]. */
internal class DhtClosedException : IllegalStateException("the DHT node is closed")
