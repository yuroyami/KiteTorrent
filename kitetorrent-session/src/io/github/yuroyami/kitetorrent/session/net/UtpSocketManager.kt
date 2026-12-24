package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.crypto.SystemRandom
import io.github.yuroyami.kitetorrent.crypto.nextInt
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * How much strangers can make a [UtpSocketManager] keep. A SYN costs its sender nothing, and the
 * address in it may be made up, so what it creates is small, short-lived and counted.
 *
 * @property halfOpen accepted streams whose peer has not answered yet. One more pushes out the oldest.
 * @property halfOpenPerHost the same for one address. One more is ignored.
 * @property halfOpenMillis how long a peer may take to answer.
 * @property accepted all accepted streams, those above included.
 * @property acceptedPerHost the same for one address.
 */
class UtpLimits(
    val halfOpen: Int = 128,
    val halfOpenPerHost: Int = 8,
    val halfOpenMillis: Long = 5_000,
    val accepted: Int = 1024,
    val acceptedPerHost: Int = 64,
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
 *    it gets our answer, and within [limits].
 *
 * About the ids: whoever connects sends on `I` and receives on `I-1`, which its SYN names. The
 * other side then sends on `I-1` and receives on `I`.
 */
class UtpSocketManager(
    private val socket: DatagramTransport,
    scope: CoroutineScope,
    private val limits: UtpLimits = UtpLimits(),
) {
    private data class Route(val host: String, val port: Int, val connectionId: Int)

    private class Accepted(val group: String, val stream: UtpStream, val sinceMicros: Long)

    /** Everything that runs here. It ends with the caller's scope or with [close]. */
    private val jobs = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + jobs)

    private val lock = Mutex()
    private val streams = HashMap<Route, UtpStream>()

    /** The accepted streams, with those in [halfOpen]. */
    private val accepted = HashMap<Route, Accepted>()

    /** The accepted streams that are not confirmed, oldest first. */
    private val halfOpen = LinkedHashMap<Route, Accepted>()

    /** One clock for all streams. */
    private val clock = MonotonicMicros()

    /** Datagrams that are not uTP. Bounded, since nothing says that somebody keeps up with them. */
    private val otherInbox = Channel<UdpPacket>(OTHER_INBOX_SIZE, BufferOverflow.DROP_OLDEST)

    @Volatile private var hasOtherReader = false

    /**
     * Called in a coroutine of its own for each accepted connection, when its peer has answered.
     * The engine then reads the BitTorrent handshake and finds the torrent, as for TCP.
     */
    var onIncomingConnection: (suspend (UtpStream) -> Unit)? = null

    /** The local UDP port. */
    val localPort: Int get() = socket.localPort

    /** The number of streams, those that are being opened or closed included. */
    suspend fun numStreams(): Int = lock.withLock { streams.size }

    /** Start to receive. */
    fun start(): Job {
        work.launch {
            while (isActive) {
                delay(SWEEP_INTERVAL_MS)
                sweep()
            }
        }
        return work.launch {
            try {
                while (true) {
                    val packet = socket.receive()
                    if (isUtp(packet.data)) dispatch(packet) else if (hasOtherReader) otherInbox.trySend(packet)
                }
            } catch (e: Exception) {
                ensureActive() // otherwise the socket was closed
            } finally {
                otherInbox.close()
            }
        }
    }

    /** Open a uTP connection to [host]:[port], and wait until the peer has answered. */
    suspend fun connect(host: String, port: Int): UtpStream {
        // The answer carries an address, and that is what it is matched by.
        val address = socket.resolve(host) ?: throw OutboundBlockedException("uTP needs the address of the peer, not its name")
        var stream: UtpStream? = null
        var route: Route? = null
        try {
            lock.withLock {
                var id: Int
                do {
                    id = SystemRandom.nextInt(0x10000)
                    route = Route(address, port, (id - 1) and 0xFFFF)
                } while (route in streams)
                stream = UtpStream(socket, address, port, work, nowMicros = clock, connectionId = id)
                streams[route!!] = stream!!
            }
            stream!!.connect()
            return stream!!
        } catch (e: Throwable) {
            // also when the caller has given up waiting
            stream?.abort(e)
            withContext(NonCancellable) { route?.let { forget(it, stream) } }
            throw e
        }
    }

    /**
     * Close [stream]. It stays reachable for its peer until that has acknowledged the end, or does
     * not answer. This does not wait for it.
     */
    suspend fun disconnect(stream: UtpStream) {
        if (work.isActive) work.launch { closeAndForget(stream, UtpStream.CLOSE_LINGER_MS) } else closeAndForget(stream, 0)
    }

    private suspend fun closeAndForget(stream: UtpStream, lingerMs: Long) = withContext(NonCancellable) {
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
    fun dhtTransport(): DatagramTransport {
        hasOtherReader = true
        return object : DatagramTransport {
            override val localPort: Int get() = socket.localPort
            override suspend fun send(data: ByteArray, host: String, port: Int) = socket.send(data, host, port)
            override suspend fun receive(): UdpPacket = otherInbox.receive()
            override suspend fun resolve(host: String): String? = socket.resolve(host)
            override fun close() {}
        }
    }

    /** Close all streams, wait up to [lingerMs] for their peers, end everything here and close the socket. */
    suspend fun close(lingerMs: Long = UtpStream.CLOSE_LINGER_MS) = withContext(NonCancellable) {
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
    fun cancel() {
        jobs.cancel()
        socket.close()
    }

    // --- internal routing ----------------------------------------------------

    private suspend fun dispatch(packet: UdpPacket) {
        val header = UtpHeader.decode(packet.data) ?: return
        if (header.type == UtpType.ST_SYN) return accept(packet, header)
        val route = Route(packet.host, packet.port, header.connectionId)
        val stream = lock.withLock { streams[route] } ?: return
        stream.onDatagram(packet.data, packet.host, packet.port)
        if (stream.isConfirmed && lock.withLock { halfOpen.remove(route) } != null) {
            onIncomingConnection?.let { handler -> work.launch { handler(stream) } }
        }
    }

    private suspend fun accept(packet: UdpPacket, header: UtpHeader) {
        if (onIncomingConnection == null) return
        val route = Route(packet.host, packet.port, (header.connectionId + 1) and 0xFFFF)
        val stream = lock.withLock {
            streams[route]?.let { return@withLock it } // the same SYN once more: our answer got lost
            val group = groupOf(packet.host)
            if (accepted.size >= limits.accepted || accepted.values.count { it.group == group } >= limits.acceptedPerHost) return
            if (halfOpen.values.count { it.group == group } >= limits.halfOpenPerHost) return
            if (halfOpen.size >= limits.halfOpen) dropLocked(halfOpen.keys.first(), "too many connection attempts")
            UtpStream(socket, packet.host, packet.port, work, nowMicros = clock).also {
                streams[route] = it
                accepted[route] = Accepted(group, it, clock())
                halfOpen[route] = accepted.getValue(route)
            }
        }
        stream.onDatagram(packet.data, packet.host, packet.port)
    }

    /** Drop what has ended by itself, and the peers that never answered. */
    private suspend fun sweep() = lock.withLock {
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

    companion object {
        private const val OTHER_INBOX_SIZE = 512
        private const val SWEEP_INTERVAL_MS = 1_000L

        /** What counts as one host: an IPv4 address, or the /64 that one IPv6 customer gets. */
        private fun groupOf(host: String): String {
            val address = PeerAddress.parseOrNull(host) ?: return host
            return if (address.isV6) address.bytes.take(8).toString() else host
        }

        /**
         * True if [data] looks like a uTP packet: 20-byte header, version nibble 1,
         * known type nibble. A DHT/bencode datagram starts with `'d'` (0x64 →
         * version 4) and always fails this check. `session_impl` sniffs the same way.
         */
        fun isUtp(data: ByteArray): Boolean {
            if (data.size < UTP_HEADER_SIZE) return false
            val b0 = data[0].toInt() and 0xFF
            return (b0 and 0x0F) == UTP_VERSION && (b0 ushr 4) <= 4
        }
    }
}
