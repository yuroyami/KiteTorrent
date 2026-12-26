// Derived from libtorrent 2.0.12: src/utp_socket_manager.cpp
// Copyright (c) 2010-2021, Arvid Norberg
// Copyright (c) 2016-2019, Alden Torres
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextInt
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlin.concurrent.Volatile

/**
 * How much strangers can make a [UtpSocketManager] keep. A SYN costs its sender nothing, and the
 * address in it may be made up, so what it creates is small, short-lived and counted.
 *
 * @property halfOpen accepted streams whose peer has not answered yet. Beyond that, a SYN is
 *   answered without keeping anything, and the stream is made when the peer answers.
 * @property halfOpenPerHost the same for one address. Its SYNs may well come from someone else.
 * @property halfOpenMillis how long a peer may take to answer.
 * @property accepted all accepted streams, those above included.
 * @property acceptedPerHost the same for one address.
 */
@InternalKiteTorrentApi
public class UtpLimits(
    public val halfOpen: Int = 128,
    public val halfOpenPerHost: Int = 8,
    public val halfOpenMillis: Long = 5_000,
    public val accepted: Int = 1024,
    public val acceptedPerHost: Int = 64,
)

/**
 * What a [UtpSocketManager] is doing.
 *
 * @property streams the streams, those that are being opened or closed included.
 * @property halfOpen accepted streams whose peer has not answered yet.
 * @property smallestPacket the most payload that one packet carries (`mss`), on the stream where
 *   that is least. 0 without streams.
 * @property largestPacket the same where it is most.
 * @property bufferedBytes what has arrived and nobody has read yet, over all streams.
 * @property reorderedBytes what has arrived too early, and waits for a packet that is missing.
 */
@ConsistentCopyVisibility
public data class UtpStats internal constructor(
    val streams: Int,
    val halfOpen: Int,
    val smallestPacket: Int,
    val largestPacket: Int,
    val bufferedBytes: Long,
    val reorderedBytes: Long,
)

/**
 * Shares one UDP socket between many [UtpStream]s and the DHT: the port of libtorrent's
 * `utp_socket_manager` (src/utp_socket_manager.cpp) and of the part of `session_impl` that sorts
 * datagrams.
 *
 *  - A datagram is uTP if its first byte is version 1 with a known packet type. A DHT message
 *    starts with `'d'` = 0x64, which is not. Everything else goes to [dhtTransport], if somebody
 *    has asked for that, and is dropped otherwise.
 *  - A uTP datagram belongs to the stream with its address, port and connection id. All three
 *    count, because a stranger can choose the last two.
 *  - A SYN creates a stream. It is handed to [onIncomingConnection] when the peer has shown that
 *    it gets our answer, and within `limits`.
 *  - What belongs to no stream is answered with a RESET, so that the peer does not wait for one
 *    that is gone. There is a limit to that too.
 *
 * About the ids: whoever connects sends on `I` and receives on `I-1`, which its SYN names. The
 * other side then sends on `I-1` and receives on `I`.
 */
@InternalKiteTorrentApi
public class UtpSocketManager(
    private val socket: DatagramTransport,
    scope: CoroutineScope,
    private val limits: UtpLimits = UtpLimits(),
) {
    private data class Route(val host: String, val port: Int, val connectionId: Int)

    /**
     * What sends for the streams until the way out of [socket] changes, and nothing after that. A packet can be
     * ready and wait for its turn all the while. If it went the new way, its connection id would tell that the two are one.
     */
    private class Way(private val socket: DatagramTransport) : DatagramTransport by socket {
        @Volatile var isOpen = true
        override suspend fun send(data: ByteArray, host: String, port: Int) = socket.sendIf({ isOpen }, data, host, port)
    }

    private class Accepted(val group: String, val stream: UtpStream, val sinceMicros: Long)

    /** Everything that runs here. It ends with the caller's scope or with [close]. */
    private val jobs = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + jobs)

    private val lock = Mutex()
    private val streams = HashMap<Route, UtpStream>()

    /** Changes with [lock] held. */
    @Volatile private var way = Way(socket)

    /** The accepted streams, with those in [halfOpen]. */
    private val accepted = HashMap<Route, Accepted>()

    /** The accepted streams that are not confirmed, oldest first. */
    private val halfOpen = LinkedHashMap<Route, Accepted>()

    /** What the streams share. */
    private val memory = UtpMemory()

    /** One clock for all streams. */
    private val clock = MonotonicMicros()

    /** Datagrams that are not uTP. Bounded, since nothing says that somebody keeps up with them. */
    private val otherInbox = Channel<UdpPacket>(OTHER_INBOX_SIZE, BufferOverflow.DROP_OLDEST) { onOverflow?.invoke() }

    /** Called for each datagram for [dhtTransport] that is dropped because there are too many. */
    @Volatile public var onOverflow: (() -> Unit)? = null

    @Volatile private var hasOtherReader = false

    /**
     * Called in a coroutine of its own for each accepted connection, when its peer has answered.
     * The engine then reads the BitTorrent handshake and finds the torrent, as for TCP.
     */
    public var onIncomingConnection: (suspend (UtpStream) -> Unit)? = null

    /** Says whether new peers may call us now. If not, they hear nothing, as if there were no µTP here. */
    internal var acceptsIncoming: () -> Boolean = { true }

    /** The local UDP port. */
    public val localPort: Int get() = socket.localPort

    /** The number of streams, those that are being opened or closed included. */
    public suspend fun numStreams(): Int = lock.withLock { streams.size }

    public suspend fun stats(): UtpStats {
        val (all, open) = lock.withLock { streams.values.toList() to halfOpen.size }
        val sizes = all.map { it.currentMss() }
        val held = all.map { it.heldBytes() }
        return UtpStats(
            all.size, open, sizes.minOrNull() ?: 0, sizes.maxOrNull() ?: 0,
            bufferedBytes = held.sumOf { it.first.toLong() }, reorderedBytes = held.sumOf { it.second.toLong() },
        )
    }

    /** Start to receive. */
    public fun start(): Job {
        work.launch {
            while (isActive) {
                delay(SWEEP_INTERVAL_MS)
                sweep()
            }
        }
        return work.launch {
            try {
                while (true) {
                    val (packet, cameBy) = try {
                        socket.receiveWith { way }
                    } catch (_: ClosedReceiveChannelException) {
                        break
                    } catch (_: Exception) {
                        ensureActive()
                        delay(RECEIVE_RETRY_MS)
                        continue
                    }
                    if (isUtp(packet.data)) {
                        dispatch(packet, cameBy)
                    } else if (hasOtherReader) {
                        // with the lock, so that abortAll() either finds it there or keeps it out
                        lock.withLock { if (cameBy.isOpen) { val _ = otherInbox.trySend(packet) } }
                    }
                }
            } finally {
                otherInbox.close()
            }
        }
    }

    /** Open a uTP connection to [host]:[port], and wait until the peer has answered. */
    public suspend fun connect(host: String, port: Int): UtpStream {
        // The answer carries an address, and that is what it is matched by.
        val address = socket.resolve(host) ?: throw OutboundBlockedException("uTP needs the address of the peer, not its name")
        if (!reachesIpv6 && ':' in address) throw IOException("IPv6 addresses cannot be reached on this platform yet")
        var stream: UtpStream? = null
        var route: Route? = null
        try {
            val new = lock.withLock {
                var id: Int
                var free: Route
                do {
                    id = SystemRandom.nextInt(0x10000)
                    free = Route(address, port, (id - 1) and 0xFFFF)
                } while (free in streams)
                UtpStream(way, address, port, work, nowMicros = clock, connectionId = id, memory = memory).also {
                    stream = it
                    route = free
                    streams[free] = it
                }
            }
            new.connect()
            return new
        } catch (e: Throwable) {
            // also when the caller has given up waiting
            stream?.abort(e)
            nonCancellable { route?.let { forget(it, stream) } }
            throw e
        }
    }

    /**
     * Close [stream]. It stays reachable for its peer until that has acknowledged the end, or does
     * not answer. This does not wait for it.
     */
    public suspend fun disconnect(stream: UtpStream) {
        if (work.isActive) work.launch { closeAndForget(stream, UtpStream.CLOSE_LINGER_MS) } else closeAndForget(stream, 0)
    }

    /**
     * Close all streams that there are, and wait up to [lingerMs] for their peers. None of them
     * sends anything after this. Other than with [close], new ones can come.
     */
    internal suspend fun closeAll(lingerMs: Long) = coroutineScope {
        for (stream in lock.withLock { streams.values.toList() }) launch { closeAndForget(stream, lingerMs) }
    }

    /**
     * End all streams at once, because the way out changes. Nothing goes out any more that is about them or about
     * what came the old way, not even a goodbye. Call this while the socket is blocked.
     */
    internal suspend fun abortAll() = lock.withLock {
        way.isOpen = false
        way = Way(socket)
        while (otherInbox.tryReceive().isSuccess) { // came the old way too
        }
        for (stream in streams.values) stream.abort(UtpEofException("the way out has changed"))
        streams.clear()
        accepted.clear()
        halfOpen.clear()
    }

    private suspend fun closeAndForget(stream: UtpStream, lingerMs: Long) = nonCancellable {
        stream.close(lingerMs)
        lock.withLock {
            val routes = streams.filterValues { it === stream }.keys.toList()
            for (route in routes) forgetLocked(route)
        }
    }

    /**
     * A [DatagramTransport] with everything on the socket that is not uTP, for the DHT. Closing it
     * does nothing, because the socket is shared.
     */
    public fun dhtTransport(): DatagramTransport {
        hasOtherReader = true
        return object : DatagramTransport {
            override val localPort: Int get() = socket.localPort
            override suspend fun send(data: ByteArray, host: String, port: Int) = socket.send(data, host, port)
            override suspend fun receive(): UdpPacket = otherInbox.receive()
            override suspend fun resolve(host: String): String? = socket.resolve(host)
            override suspend fun resolveAll(host: String): List<String>? = socket.resolveAll(host)
            override fun close() {}
        }
    }

    /** Close all streams, wait up to [lingerMs] for their peers, end everything here and close the socket. */
    public suspend fun close(lingerMs: Long = UtpStream.CLOSE_LINGER_MS): Unit = nonCancellable {
        val open = lock.withLock { streams.values.toList() }
        coroutineScope { for (stream in open) launch { stream.close(lingerMs) } }
        jobs.cancelAndJoin()
        lock.withLock {
            streams.clear()
            accepted.clear()
            halfOpen.clear()
        }
        socket.close()
    }

    /** End everything at once, without telling the peers, and close the socket. */
    public fun cancel() {
        jobs.cancel()
        socket.close()
    }

    // --- internal routing ----------------------------------------------------

    private suspend fun dispatch(packet: UdpPacket, way: Way) {
        val header = UtpHeader.decode(packet.data) ?: return
        if (header.type == UtpType.ST_SYN) return accept(packet, header, way)
        val route = Route(packet.host, packet.port, header.connectionId)
        val stream = lock.withLock { streams[route] ?: resetTargetLocked(route, header) }
            ?: acceptLate(packet, header, route, way)
            ?: return resetUnknown(packet, header, way)
        stream.onDatagram(packet.data, packet.host, packet.port)
        if (stream.isConfirmed && lock.withLock { halfOpen.remove(route) } != null) {
            onIncomingConnection?.let { handler -> work.launch { handler(stream) } }
        }
    }

    /** The stream that a RESET ends if it carries our `send_id`, see [UtpStream.onDatagram]. */
    private fun resetTargetLocked(route: Route, header: UtpHeader): UtpStream? {
        if (header.type != UtpType.ST_RESET) return null
        val id = header.connectionId
        return accepted[route.copy(connectionId = (id + 1) and 0xFFFF)]?.stream // we accepted it
            ?: route.copy(connectionId = (id - 1) and 0xFFFF).takeIf { it !in accepted }?.let(streams::get) // or opened it
    }

    private suspend fun resetUnknown(packet: UdpPacket, header: UtpHeader, way: Way) {
        if (header.type == UtpType.ST_RESET || resetsLeft <= 0) return
        resetsLeft--
        reply(packet, header, UtpType.ST_RESET, seqNr = 0, way)
    }

    /** Answer [header] on behalf of no stream. */
    private suspend fun reply(packet: UdpPacket, header: UtpHeader, type: UtpType, seqNr: Int, way: Way) {
        val now = clock()
        val answer = UtpHeader(
            type = type,
            connectionId = header.connectionId,
            timestampMicros = now and 0xFFFFFFFFL,
            timestampDiffMicros = (now - header.timestampMicros) and 0xFFFFFFFFL,
            wndSize = UtpStream.DEFAULT_SEND_WINDOW.toLong(),
            seqNr = seqNr,
            ackNr = header.seqNr,
        )
        try {
            way.send(buildUtpPacket(answer), packet.host, packet.port)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // it is lost, like any packet
        }
    }

    // When too many SYNs are waiting for an answer, we do not remember any more of them. Our first
    // number is then made from the SYN and a secret, so that the peer's answer shows both that it
    // got ours and what its SYN was (the idea of SYN cookies in TCP).

    private val cookieSecret = ByteArray(20).also(SystemRandom::nextBytes)
    private var lastCookieMicros: Long? = null

    private fun cookie(host: String, port: Int, synId: Int, synSeq: Int, period: Long): Int {
        val hash = Hasher.hash(cookieSecret + "$host $port $synId $synSeq $period".encodeToByteArray()).toByteArray()
        return ((hash[0].toInt() and 0xFF) shl 8) or (hash[1].toInt() and 0xFF)
    }

    /** The stream for a peer that answers a cookie with this [packet], or null if it does not. */
    private suspend fun acceptLate(packet: UdpPacket, header: UtpHeader, route: Route, way: Way): UtpStream? {
        val now = clock()
        if (header.type == UtpType.ST_RESET || onIncomingConnection == null || !acceptsIncoming()) return null
        if (now - (lastCookieMicros ?: return null) > 2 * COOKIE_PERIOD_MICROS) return null
        val first = (header.ackNr + 1) and 0xFFFF
        val synId = (header.connectionId - 1) and 0xFFFF
        // It has sent little since its SYN. The first packet after that may have been lost.
        for (behind in 1..MAX_COOKIE_LAG) for (period in listOf(now / COOKIE_PERIOD_MICROS, now / COOKIE_PERIOD_MICROS - 1)) {
            val synSeq = (header.seqNr - behind) and 0xFFFF
            if (cookie(packet.host, packet.port, synId, synSeq, period) != first) continue
            val stream = lock.withLock {
                if (!way.isOpen || !hasRoomLocked(hostGroup(packet.host))) return null
                UtpStream(way, packet.host, packet.port, work, nowMicros = clock, firstSeqNr = first, memory = memory).also {
                    streams[route] = it
                    accepted[route] = Accepted(hostGroup(packet.host), it, now)
                    // It is confirmed as soon as it has this packet. That takes it out of here again.
                    halfOpen[route] = accepted.getValue(route)
                }
            }
            val syn = header.copy(type = UtpType.ST_SYN, connectionId = synId, seqNr = synSeq, extension = UtpExtension.NONE)
            stream.onDatagram(syn.encode(), packet.host, packet.port)
            return stream
        }
        return null
    }

    private fun hasRoomLocked(group: String): Boolean =
        accepted.size < limits.accepted && accepted.values.count { it.group == group } < limits.acceptedPerHost

    private suspend fun accept(packet: UdpPacket, header: UtpHeader, way: Way) {
        if (onIncomingConnection == null || !acceptsIncoming()) return
        val route = Route(packet.host, packet.port, (header.connectionId + 1) and 0xFFFF)
        val stream = lock.withLock {
            streams[route]?.let { return@withLock it } // the same SYN once more: our answer got lost
            val group = hostGroup(packet.host)
            if (!way.isOpen || !hasRoomLocked(group)) return
            if (halfOpen.size >= limits.halfOpen || halfOpen.values.count { it.group == group } >= limits.halfOpenPerHost) return@withLock null
            UtpStream(way, packet.host, packet.port, work, nowMicros = clock, memory = memory).also {
                streams[route] = it
                accepted[route] = Accepted(group, it, clock())
                halfOpen[route] = accepted.getValue(route)
            }
        }
        if (stream != null) return stream.onDatagram(packet.data, packet.host, packet.port)
        val now = clock()
        lastCookieMicros = now
        val first = cookie(packet.host, packet.port, header.connectionId, header.seqNr, now / COOKIE_PERIOD_MICROS)
        reply(packet, header, UtpType.ST_STATE, seqNr = first, way)
    }

    /** How many more [resetUnknown] sends until the next [sweep]. */
    @Volatile private var resetsLeft = MAX_RESETS_PER_SWEEP

    /** Drop what has ended by itself, and the peers that never answered. */
    private suspend fun sweep() = lock.withLock {
        resetsLeft = MAX_RESETS_PER_SWEEP
        val now = clock()
        for (route in halfOpen.filterValues { now - it.sinceMicros >= limits.halfOpenMillis * 1000 }.keys.toList()) {
            dropLocked(route, "no answer")
        }
        for (route in streams.filterValues { it.isClosed }.keys.toList()) forgetLocked(route)
    }

    private fun dropLocked(route: Route, reason: String) {
        streams[route]?.abort(UtpEofException(reason))
        forgetLocked(route)
    }

    private fun forgetLocked(route: Route) {
        streams.remove(route)
        accepted.remove(route)
        halfOpen.remove(route)
    }

    private suspend fun forget(route: Route, stream: UtpStream?) = lock.withLock {
        if (streams[route] === stream) forgetLocked(route)
    }

    public companion object {
        private const val OTHER_INBOX_SIZE = 512
        private const val SWEEP_INTERVAL_MS = 1_000L
        private const val MAX_RESETS_PER_SWEEP = 200
        private const val COOKIE_PERIOD_MICROS = 10_000_000L
        private const val MAX_COOKIE_LAG = 4

        /**
         * True if [data] looks like a uTP packet: 20-byte header, version nibble 1,
         * known type nibble. A DHT/bencode datagram starts with `'d'` (0x64 →
         * version 4) and always fails this check. `session_impl` sniffs the same way.
         */
        public fun isUtp(data: ByteArray): Boolean {
            if (data.size < UTP_HEADER_SIZE) return false
            val b0 = data[0].toInt() and 0xFF
            return (b0 and 0x0F) == UTP_VERSION && (b0 ushr 4) <= 4
        }
    }
}

/** What counts as one host: an IPv4 address, or the /64 that one IPv6 customer gets. */
internal fun hostGroup(host: String): String {
    val address = PeerAddress.parseOrNull(host) ?: return host
    return if (address.isV6) address.bytes.take(8).toString() else host
}
