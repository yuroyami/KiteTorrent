// Derived from libtorrent 2.0.12: src/udp_tracker_connection.cpp
// Copyright (c) 2004-2020, Arvid Norberg
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2016-2018, 2020, Alden Torres
// Copyright (c) 2016, Pavel Pimenov
// Copyright (c) 2016-2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.tracker

import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextInt
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.net.DatagramTransport
import io.github.yuroyami.kitetorrent.session.net.Destinations
import io.github.yuroyami.kitetorrent.session.net.MAX_ADDRESSES
import io.github.yuroyami.kitetorrent.session.net.UdpPacket
import io.github.yuroyami.kitetorrent.session.net.canonicalAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A BEP-15 UDP tracker client: the live half of libtorrent's
 * `udp_tracker_connection` (`src/udp_tracker_connection.cpp`), driven over the
 * [DatagramTransport]. The fixed-layout packet build/parse lives in
 * [UdpTrackerCodec]; this class owns the *transaction*: the mandatory two-step
 * connect→announce handshake, the random transaction ids, connection-id caching,
 * and the "ignore datagrams that aren't ours" filtering.
 *
 * A request is sent up to [maxAttempts] times. Each wait is twice as long as the one before,
 * starting at [baseTimeoutMs], which is BEP-15's `15 * 2^n`. Connect and announce both have to
 * fit in [operationTimeoutMs], so an announce ends in that time however the tracker behaves.
 *
 * The tracker's name is resolved once per operation. A reply counts only if it echoes the random
 * transaction id **and** comes from the address and port that was asked. When only a proxy can
 * resolve the name, there is no address to compare and the port and the id have to do.
 *
 * BEP-15 lets a client use a `connection_id` for a minute. The ids are cached per tracker address
 * in this object, reused by [announce] and [scrape], and dropped when a request using one fails.
 *
 * Several operations may run at the same time. They share the socket, and each answer goes to the one that waits for it.
 *
 * @property udp the bound UDP socket to send from and receive on. Ownership stays
 *   with the caller. This class never closes it.
 * @property random the source of transaction ids (and so, indirectly, of the
 *   anti-spoofing guarantee). A test can pass a deterministic one.
 * @property timeSource measures the age of cached connection ids.
 * @property allow decides whether a tracker's address, as 4 or 16 bytes, may be contacted. Null allows any.
 */
internal class UdpTracker(
    private val udp: DatagramTransport,
    private val random: SecureRandom = SystemRandom,
    private val maxAttempts: Int = 4,
    private val baseTimeoutMs: Long = 15_000L,
    private val connectionIdTtlMs: Long = 60_000L,
    private val operationTimeoutMs: Long = DEFAULT_OPERATION_TIMEOUT_MS,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val allow: ((ByteArray) -> Boolean)? = null,
) {

    /** A tracker as it is reached: [address] is null when only a proxy can resolve [host]. */
    private class Target(val host: String, val address: String?, val port: Int) {
        val sendHost: String get() = address ?: host
        val key: String get() = "$sendHost:$port"
    }

    private class CachedConnection(val connectionId: Long, val obtained: TimeMark)

    private val connectionCache = MutableStateFlow(emptyMap<String, CachedConnection>())

    /** The address of each tracker that has answered last. It is asked first the next time. */
    private val lastAnswer = MutableStateFlow(emptyMap<String, String?>())

    /** An operation that waits for an [action] with [transactionId] from one of [targets]. */
    private class Waiter(val targets: List<Target>, val transactionId: Int, val action: Int) {
        val answer = CompletableDeferred<Pair<UdpPacket, Target>>()
    }

    private val waiters = MutableStateFlow(emptyList<Waiter>())

    /** Held by the one that receives, for all [waiters]. */
    private val receiving = Mutex()

    /**
     * Announce to the UDP tracker at [host]:[port], performing the BEP-15
     * connect→announce two-step (reusing a cached connection id when one is still
     * valid), and return the parsed [AnnounceResponse].
     *
     * Mirrors `udp_tracker_connection::start_announce` → `send_udp_announce` →
     * `on_announce_response`.
     *
     * @param path path and query of the tracker's URL.
     *
     * @throws TrackerFailure if the tracker returns a BEP-15 error packet.
     * @throws TorrentException if it answers with a malformed packet, or does not answer in time.
     */
    suspend fun announce(host: String, port: Int, req: AnnounceRequest, path: String = ""): AnnounceResponse =
        request(host, port, UdpTrackerCodec.ACTION_ANNOUNCE, { connectionId, transactionId ->
            UdpTrackerCodec.buildAnnounceRequest(connectionId, transactionId, req, path)
        }) { packet, transactionId ->
            // The peers are of the family the tracker was reached over. Its URL does not say which.
            val source = canonicalAddress(packet.host)
            UdpTrackerCodec.parseAnnounceResponse(packet.data, transactionId, ipv6 = source?.contains(':') == true)
        }

    /**
     * Scrape the swarm statistics for [req]'s info-hash from the UDP tracker at
     * [host]:[port]. Mirrors `send_udp_scrape` → `on_scrape_response`.
     *
     * @throws TrackerFailure and [TorrentException] under the same conditions as [announce].
     */
    suspend fun scrape(host: String, port: Int, req: AnnounceRequest): ScrapeResponse =
        request(host, port, UdpTrackerCodec.ACTION_SCRAPE, { connectionId, transactionId ->
            UdpTrackerCodec.buildScrapeRequest(connectionId, transactionId, req.infoHash.toByteArray())
        }) { packet, transactionId ->
            UdpTrackerCodec.parseScrapeResponse(packet.data, transactionId)
        }

    /** One whole operation: resolve, connect if there is no usable connection id, then ask. */
    private suspend fun <T : Any> request(
        host: String,
        port: Int,
        action: Int,
        build: (connectionId: Long, transactionId: Int) -> ByteArray,
        parse: (UdpPacket, transactionId: Int) -> T?,
    ): T {
        require(port in 1..0xffff) { "tracker port out of range: $port" }
        val result = withTimeoutOrNull(operationTimeoutMs) {
            val targets = targetsOf(host, port)
            try {
                var answer: T? = null
                while (answer == null) {
                    val (target, connection) = obtainConnection(targets)
                    val transactionId = newTransactionId()
                    val request = build(connection.connectionId, transactionId)
                    // No packet means that the id ran out between two attempts: connect again.
                    val (packet, _) = transact(listOf(target), request, transactionId, action, connection) ?: continue
                    answer = parse(packet, transactionId)
                        ?: throw TorrentException(LibtorrentError.INVALID_TRACKER_RESPONSE_LENGTH)
                }
                answer
            } catch (e: Throwable) {
                // The tracker may have forgotten the id, so do not count on it again.
                connectionCache.update { all -> all - targets.map { it.key }.toSet() }
                throw e
            }
        }
        return result ?: throw TorrentException(LibtorrentError.TIMED_OUT)
    }

    /** What can be asked for this tracker. Its name is looked up once, and the addresses that may not be asked are left out. */
    private suspend fun targetsOf(host: String, port: Int): List<Target> {
        val addresses = udp.resolveAll(host)
        if (addresses == null) {
            if (allow != null) Destinations.requireAllowedName(host, allow)
            return listOf(Target(host, null, port))
        }
        return addresses.filter { allow == null || PeerAddress.parseOrNull(it)?.let { address -> allow(address.bytes) } == true }
            .ifEmpty { throw Destinations.blocked(host) }
            .map { Target(host, it, port) }
            .sortedBy { it.address != lastAnswer.value["$host:$port"] }
            .take(MAX_ADDRESSES)
    }

    /**
     * A connection to one of [targets], from the cache while it is fresh, otherwise from a new
     * BEP-15 connect exchange. Ports the cache lookup at the top of `start_announce` plus
     * `send_udp_connect` / `on_connect_response`.
     */
    private suspend fun obtainConnection(targets: List<Target>): Pair<Target, CachedConnection> {
        for (target in targets) connectionCache.value[target.key]?.let { if (it.isFresh()) return target to it }
        val transactionId = newTransactionId()
        val request = UdpTrackerCodec.buildConnectRequest(transactionId)
        val (packet, target) = checkNotNull(transact(targets, request, transactionId, UdpTrackerCodec.ACTION_CONNECT))
        val result = UdpTrackerCodec.parseConnectResponse(packet.data, transactionId)
            ?: throw TorrentException(LibtorrentError.INVALID_TRACKER_RESPONSE_LENGTH)

        lastAnswer.update { it + ("${target.host}:${target.port}" to target.address) }
        return target to CachedConnection(result.connectionId, timeSource.markNow()).also { new -> connectionCache.update { it + (target.key to new) } }
    }

    private fun CachedConnection.isFresh() = obtained.elapsedNow().inWholeMilliseconds < connectionIdTtlMs

    /**
     * Send [request] and return the tracker's reply to it, retransmitting when an attempt's
     * share of the time is over. If there are several [targets], each is asked once before that, a few
     * seconds apart, and the first one that answers counts. Null if [connection] is given and became too
     * old to send again.
     *
     * @throws TrackerFailure if the tracker replied with an error packet.
     * @throws TorrentException if it did not reply at all.
     */
    private suspend fun transact(
        targets: List<Target>,
        request: ByteArray,
        transactionId: Int,
        expectedAction: Int,
        connection: CachedConnection? = null,
    ): Pair<UdpPacket, Target>? {
        var timeout = baseTimeoutMs
        repeat(targets.size - 1 + maxAttempts) { attempt ->
            if (connection?.isFresh() == false) return null
            val target = targets[attempt % targets.size]
            val hasNext = attempt < targets.size - 1
            try {
                udp.send(request, target.sendHost, target.port)
            } catch (e: IOException) {
                if (hasNext) return@repeat // no way to that one, for example without IPv6
                throw e
            }
            withTimeoutOrNull(if (hasNext) minOf(timeout, NEXT_ADDRESS_MS) else timeout) { awaitReply(targets, transactionId, expectedAction) }
                ?.let { return it }
            if (!hasNext) timeout *= 2
        }
        throw TorrentException(LibtorrentError.TIMED_OUT) // errors::timed_out, as in on_timeout
    }

    /**
     * Wait for the datagram that answers [transactionId]. Of those that wait, one receives for all.
     */
    private suspend fun awaitReply(targets: List<Target>, transactionId: Int, expectedAction: Int): Pair<UdpPacket, Target> {
        val waiter = Waiter(targets, transactionId, expectedAction)
        waiters.update { it + waiter }
        try {
            return coroutineScope {
                val receiver = launch {
                    // It stops with the answer to this one, so that it takes no packet along that is for another.
                    receiving.withLock { while (!waiter.answer.isCompleted) handOver(udp.receive()) }
                }
                waiter.answer.await().also { receiver.cancel() }
            }
        } finally {
            waiters.update { it - waiter }
        }
    }

    /**
     * Give [packet] to the operation that waits for it. Anything late, stray or forged is
     * skipped, like in the loop of `udp_tracker_connection::on_receive`.
     */
    private fun handOver(packet: UdpPacket) {
        val host = canonicalAddress(packet.host)
        val id = UdpTrackerCodec.peekTransaction(packet.data)
        for (waiter in waiters.value) if (waiter.transactionId == id) {
            val target = waiter.targets.firstOrNull { it.port == packet.port && (it.address == null || it.address == host) } ?: continue
            when (UdpTrackerCodec.peekAction(packet.data)) {
                waiter.action -> waiter.answer.complete(packet to target)
                UdpTrackerCodec.ACTION_ERROR -> waiter.answer.completeExceptionally(
                    TrackerFailure(UdpTrackerCodec.parseErrorMessage(packet.data, id).orEmpty().take(HttpTrackerCodec.MAX_TEXT)),
                )
            }
        }
    }

    /**
     * Draw a non-zero random transaction id, porting
     * `udp_tracker_connection::update_transaction_id` (which avoids 0 because the
     * protocol treats 0 as "uninitialised").
     */
    private fun newTransactionId(): Int {
        var id = random.nextInt()
        if (id == 0) id = 1
        return id
    }

    companion object {
        /** Time for one announce or scrape, connect included: room for two retransmissions. */
        const val DEFAULT_OPERATION_TIMEOUT_MS: Long = 60_000L

        /** How long to wait before the next address of a tracker is asked as well. */
        private const val NEXT_ADDRESS_MS = 5_000L
    }
}
