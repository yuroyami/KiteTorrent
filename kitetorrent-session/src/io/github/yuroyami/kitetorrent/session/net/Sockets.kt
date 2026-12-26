// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ASocket
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * The socket runtime. One [SelectorManager] drives all non-blocking I/O, the way a
 * single Boost.Asio `io_context` does in libtorrent. ktor-network's selector is
 * coroutine-native, so there are no callbacks: a read simply suspends.
 *
 * Waiting for sockets blocks a thread for up to half a second at a time, so that happens on the
 * dispatcher for blocking calls. The one in [context] may well be the main thread of an app.
 */
@InternalKiteTorrentApi
public class NetworkRuntime(context: CoroutineContext) {
    public val selector: SelectorManager = newSelector(context + blockingCalls)

    /** Each open socket, with how to close it. */
    private val open = MutableStateFlow(emptyMap<ASocket, () -> Unit>())

    @Volatile
    private var isClosed = false

    /** How many sockets there are that this has opened and nobody has closed yet. */
    public val openSockets: Int get() = open.value.size

    internal fun <S : ASocket> counted(socket: S): S = socket.also { onClose(it) { closeSoon(it) } }

    /** The waits of [closeSoon]. They end by themselves, so they do not end with whoever has made this. */
    private val closing = CoroutineScope(context.minusKey(Job) + SupervisorJob())
    private val lingering = MutableStateFlow(emptySet<ASocket>())

    /**
     * Close [socket], which first sends what is queued. ktor waits for that without a limit, and a peer that
     * does not read would keep the socket and the data. So it gets [LINGER_MS], or nothing if there are
     * [MAX_LINGERING] of its kind already.
     */
    internal fun closeSoon(socket: ASocket) {
        socket.close()
        if (socket.socketContext.isCompleted) return
        if (socket in lingering.getAndUpdate { it + socket }) return // it was closed before
        if (lingering.value.size > MAX_LINGERING) socket.socketContext.cancel()
        val wait = closing.launch {
            delay(LINGER_MS)
            socket.socketContext.cancel()
        }
        val _ = socket.socketContext.invokeOnCompletion {
            lingering.update { it - socket }
            wait.cancel()
        }
    }

    /** From now on [close] is how [socket] has to be closed. */
    internal fun onClose(socket: ASocket, close: () -> Unit) {
        open.update { it + (socket to close) }
        val _ = socket.socketContext.invokeOnCompletion { open.update { it - socket } }
        if (isClosed) close() // [NetworkRuntime.close] may have missed it
    }

    /** When set, outbound connections are tunnelled through this proxy, as [proxyFor] decides. */
    @Volatile
    public var proxy: ProxyConfig? = null

    /**
     * Refuse anything that cannot go through [proxy], and everything when there is none. This is
     * what anonymous mode turns on. Without it, traffic that has no proxy setting goes direct.
     */
    @Volatile
    public var requireProxy: Boolean = false

    /** Send peer and DHT traffic through [proxy]. */
    @Volatile
    public var proxyPeers: Boolean = true

    /** Send tracker and web seed traffic through [proxy]. */
    @Volatile
    public var proxyTrackers: Boolean = true

    /** Let the proxy look names up. Otherwise they are looked up here first. */
    @Volatile
    public var proxyHostnames: Boolean = true

    /**
     * The proxy [traffic] has to go through, or null when it goes direct.
     *
     * @throws kotlinx.io.IOException when it may do neither.
     */
    public fun proxyFor(traffic: Traffic): ProxyConfig? {
        val throughProxy = when (traffic) {
            Traffic.PROXY -> return null
            Traffic.GATEWAY -> {
                if (requireProxy) throw OutboundBlockedException("the gateway cannot be reached through a proxy")
                return null
            }
            Traffic.PEER -> proxyPeers
            Traffic.TRACKER, Traffic.WEB_SEED -> proxyTrackers
        }
        val current = proxy
        if (requireProxy && current == null) throw OutboundBlockedException("a proxy is required and none is configured")
        return current.takeIf { throughProxy || requireProxy }
    }

    /** Close every socket that this has opened, and the selector. */
    public fun close() {
        isClosed = true
        open.value.values.forEach { it() }
        selector.close()
    }
}

/**
 * A TCP connection to a peer (or HTTP tracker). Thin coroutine wrapper over a
 * ktor [Socket] exposing the two operations the wire protocol needs: read exactly N
 * bytes, and write a frame. Replaces the bespoke async read/write buffers in
 * libtorrent's peer_connection.
 */
@InternalKiteTorrentApi
public class TcpConnection internal constructor(private val socket: Socket, private val network: NetworkRuntime) {
    private val readCh = socket.openReadChannel()
    private val writeCh = socket.openWriteChannel(autoFlush = false)

    /** `host:port`, with an IPv6 host in brackets. */
    public val remoteAddress: String = when (val address = socket.remoteAddress) {
        is InetSocketAddress -> {
            // Built by hand, because the text form of a socket address differs between platforms.
            val host = address.resolveAddress()?.let(::addressLiteral) ?: address.hostname
            if (':' in host) "[$host]:${address.port}" else "$host:${address.port}"
        }
        else -> address.toString()
    }

    /** Our side of the connection: the address of the interface that leads to the other side. */
    internal val localAddress: String?
        get() = (socket.localAddress as? InetSocketAddress)?.resolveAddress()?.let { canonicalAddress(addressLiteral(it)) }

    /** Suspends until exactly [n] bytes have been read, then returns them. */
    public suspend fun readExactly(n: Int): ByteArray {
        val buf = ByteArray(n)
        readCh.readFully(buf, 0, n)
        return buf
    }

    /** Read whatever is there into [into], waiting for at least one byte. Returns -1 at the end. */
    public suspend fun readSome(into: ByteArray): Int = readCh.readAvailable(into, 0, into.size)

    /** Write [bytes] and flush. */
    public suspend fun write(bytes: ByteArray) {
        writeCh.writeFully(bytes, 0, bytes.size)
        writeCh.flush()
    }

    /** What was written still goes out, if the other side takes it soon. */
    public fun close() {
        network.closeSoon(socket)
    }
}

/**
 * Open a connection to [proxy] itself, for a request that it carries out for us. It gets to know [host] by
 * name, but [allow] judges it like in [connectTcp].
 */
internal suspend fun NetworkRuntime.connectToHttpProxy(proxy: HttpProxyConfig, host: String, allow: ((ByteArray) -> Boolean)?): TcpConnection {
    requireHost(host)
    if (allow != null) {
        Destinations.requireAllowedName(host, allow)
        if (!proxyHostnames && !requireProxy) lookUp(host, allow)
    }
    return connectToProxy(proxy.host, proxy.port)
}

private suspend fun NetworkRuntime.connectToProxy(host: String, port: Int, connectTimeoutMs: Long = 0L): TcpConnection {
    val addresses = lookUpAll(host)
    return try {
        connectToOneOf(addresses, port, connectTimeoutMs)
    } catch (e: IOException) {
        throw ProxyException("cannot connect to the proxy: ${e.message}", e)
    }
}

/**
 * Open a TCP connection to [host]:[port], through the proxy if [traffic] has to use one.
 *
 * [connectTimeoutMs], when positive, caps the time spent establishing the connection, including
 * the proxy negotiation. Otherwise it waits for as long as the system does. On expiry a
 * [kotlinx.coroutines.TimeoutCancellationException] is thrown.
 *
 * [allow] decides whether an address may be connected to. A direct connection resolves the name
 * once and connects to one of those very addresses, so a name cannot pass the check and then point
 * somewhere else. If one does not answer, the next one is tried. Through a proxy only [host] itself can be judged.
 *
 * @throws kotlinx.io.IOException if the proxy settings or [allow] forbid it.
 */
@InternalKiteTorrentApi
public suspend fun NetworkRuntime.connectTcp(
    host: String,
    port: Int,
    connectTimeoutMs: Long = 0L,
    traffic: Traffic = Traffic.PEER,
    allow: ((ByteArray) -> Boolean)? = null,
): TcpConnection {
    requireHost(host)
    requirePort(port)
    val proxy = proxyFor(traffic)

    suspend fun dial(): TcpConnection {
        if (proxy == null) {
            val usable = lookUpAll(host).filter { allow == null || allow(it) }.ifEmpty { throw Destinations.blocked(host) }
            return connectToOneOf(usable, port, connectTimeoutMs)
        }
        var target = host
        if (allow != null) Destinations.requireAllowedName(host, allow)
        if (!proxyHostnames && !requireProxy && canonicalAddress(host) == null) {
            target = addressLiteral(lookUp(host, allow))
        }
        val conn = connectToProxy(proxy.host, proxy.port, connectTimeoutMs)
        try {
            when (proxy) {
                is Socks5Config -> socks5Connect(conn.asByteStream(), target, port, proxy)
                is Socks4Config -> socks4Connect(conn.asByteStream(), target, port, proxy)
                is HttpProxyConfig -> httpConnect(conn.asByteStream(), target, port, proxy)
            }
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
        return conn
    }

    if (connectTimeoutMs <= 0L) return dial()
    var opened: TcpConnection? = null
    try {
        return withTimeout(connectTimeoutMs) { dial().also { opened = it } }
    } catch (e: Throwable) { // out of time, or the caller has gone
        opened?.close()
        throw e
    }
}

/**
 * Connect to the first of [addresses] that answers. None may use up more than its share of [connectTimeoutMs],
 * if that is positive. The names in torrents belong to others, so only a few addresses are tried.
 */
internal suspend fun NetworkRuntime.connectToOneOf(addresses: List<ByteArray>, port: Int, connectTimeoutMs: Long = 0L): TcpConnection {
    val few = addresses.take(MAX_ADDRESSES)
    var problem: Exception? = null
    for ((i, address) in few.withIndex()) {
        val isLast = i == few.lastIndex
        var socket: Socket? = null
        try {
            // ktor connects on the thread of the caller, and Android forbids that on the main thread.
            val dial = suspend {
                withContext(blockingCalls) { aSocket(selector).tcp().connect(InetSocketAddress(addressLiteral(address), port)).also { socket = it } }
            }
            val _ = if (isLast || connectTimeoutMs <= 0L) dial() else withTimeoutOrNull(connectTimeoutMs / few.size) { dial() }
            return TcpConnection(counted(socket ?: continue), this)
        } catch (e: Throwable) {
            socket?.close()
            if (e !is Exception || e is CancellationException) throw e
            problem = problem ?: e
        }
    }
    throw problem ?: IOException("none of the addresses answers")
}

/** How many addresses of one name are tried. */
internal const val MAX_ADDRESSES = 4

/**
 * A listening TCP socket. It accepts inbound peer connections (libtorrent's
 * `listen_socket_t`). Used by the engine to receive connections and by tests to
 * stand up a loopback seeder.
 */
@InternalKiteTorrentApi
public class TcpServer internal constructor(private val serverSocket: ServerSocket, private val network: NetworkRuntime) {
    /** The actually-bound port (useful when binding to port 0 for an ephemeral port). */
    public val localPort: Int = (serverSocket.localAddress as InetSocketAddress).port

    /** The address it is bound to. */
    internal val localHost: String? = (serverSocket.localAddress as InetSocketAddress).resolveAddress()?.let { canonicalAddress(addressLiteral(it)) }

    /**
     * This and every call of [accept] that has not returned. The last of them closes the socket: ktor
     * loses the connection that it is just accepting if the socket is closed under it, and that one
     * would stay open for as long as the process lives.
     */
    private val users = MutableStateFlow(1)
    private val stop = Job()

    init {
        network.onClose(serverSocket, ::close)
    }

    /** Suspend until a peer connects, then return the connection. */
    public suspend fun accept(): TcpConnection {
        do {
            val now = users.value
            if (now == 0) throw IOException("the server is closed")
        } while (!users.compareAndSet(now, now + 1))
        var accepted: Socket? = null
        try {
            coroutineScope {
                val onStop = stop.invokeOnCompletion { cancel() }
                try {
                    accepted = serverSocket.accept()
                } finally {
                    onStop.dispose()
                }
            }
            return TcpConnection(network.counted(accepted!!), network)
        } catch (e: Throwable) {
            accepted?.close()
            currentCoroutineContext().ensureActive()
            if (stop.isCompleted) throw IOException("the server is closed", e)
            throw e
        } finally {
            leave()
        }
    }

    public fun close() {
        if (stop.complete()) leave()
    }

    private fun leave() {
        if (users.updateAndGet { it - 1 } == 0) serverSocket.close()
    }
}

/**
 * Return when nobody can connect to [server] any more, which is closed already. On the JVM a socket
 * that somebody waits for stays open until its selector has been round once more. Calling it wakes
 * the selector, and tells whether it is over. If somebody still answers after some calls, it is
 * another program that has taken the port, so this gives up soon.
 */
internal suspend fun NetworkRuntime.awaitClosed(server: TcpServer) {
    val port = server.localPort
    val host = when (val bound = server.localHost) {
        null, "0.0.0.0" -> "127.0.0.1"
        "::" -> "::1"
        else -> bound
    }
    val _ = withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
        var pause = 1L
        while (pause <= MAX_CLOSE_PAUSE_MS) {
            try {
                withContext(blockingCalls) { TcpConnection(aSocket(selector).tcp().connect(InetSocketAddress(host, port)), this@awaitClosed).close() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                break
            }
            delay(pause)
            pause *= 2
        }
    }
}

/** How long a socket that was closed may still send, and how many may do so at a time. */
private const val LINGER_MS = 3_000L
private const val MAX_LINGERING = 32

/** Longer than a selector waits. */
private const val CLOSE_TIMEOUT_MS = 2_000L
private const val MAX_CLOSE_PAUSE_MS = 128L

/** Bind a listening TCP socket on [host]:[port] (port 0 = an ephemeral free port). */
@InternalKiteTorrentApi
public suspend fun NetworkRuntime.bindTcp(port: Int, host: String = "0.0.0.0"): TcpServer =
    TcpServer(aSocket(selector).tcp().bind(InetSocketAddress(bindable(host), port)), this)

/** @throws IOException for one IPv6 address where ktor would listen on all of them. */
private fun bindable(host: String): String =
    if (reachesIpv6 || ':' !in host || canonicalAddress(host) == "::") host else throw IOException("cannot listen on $host alone on this platform")

/**
 * A datagram (host, port) source and sink. This is the seam consumers (DHT, UDP
 * trackers, uTP) program against. [UdpSocket] is the real implementation; a demultiplexer (see
 * `UtpSocketManager`) hands out *virtual* transports over one shared socket, the way
 * libtorrent's `session_impl` routes one listen socket to uTP, DHT and trackers.
 */
@InternalKiteTorrentApi
public interface DatagramTransport {
    /** The actually-bound local port (useful when bound to port 0). */
    public val localPort: Int

    /** Send [data] to [host]:[port]. */
    public suspend fun send(data: ByteArray, host: String, port: Int)

    /**
     * The same if [isCurrent] says so. The packet then goes the way that was in use before that was asked, and
     * not one that is opened later, however long it takes.
     */
    public suspend fun sendIf(isCurrent: () -> Boolean, data: ByteArray, host: String, port: Int) {
        if (isCurrent()) send(data, host, port)
    }

    /** All addresses of [host] that can be tried, see [resolve]. */
    public suspend fun resolveAll(host: String): List<String>? = resolve(host)?.let(::listOf)

    /**
     * Suspend until a datagram arrives; return its bytes and sender host/port.
     *
     * @throws ClosedReceiveChannelException after [close]. Any other failure can pass, so ask again after it.
     */
    public suspend fun receive(): UdpPacket

    /** The same, and what [tag] said when it came. That is about the way it took, also if that has changed since. */
    public suspend fun <T> receiveWith(tag: () -> T): Pair<UdpPacket, T> = receive().let { it to tag() }

    /**
     * The address [host] stands for, as a literal, so that a reply can be matched to the host
     * that was asked. Null when only the far end of a proxy can look the name up: asking the
     * local resolver would tell it where the proxied traffic is going.
     *
     * @throws IOException if the name does not resolve.
     */
    public suspend fun resolve(host: String): String? = canonicalAddress(host)

    public fun close()
}

/**
 * A real UDP socket, for UDP trackers, the DHT, and uTP.
 *
 * It sends and receives directly, unless a SOCKS5 relay is put in between (RFC 1928 §7). Then
 * outbound datagrams are wrapped and sent to the relay, inbound ones are unwrapped, and callers
 * keep seeing the true origin. Its users never notice, so the proxy can be changed under them.
 *
 * The system can take the socket away, for example while a device sleeps. With [bindAgain] this gets
 * another one on the same port then, and its users do not notice that either.
 */
@InternalKiteTorrentApi
public class UdpSocket internal constructor(
    @Volatile private var socket: BoundDatagramSocket,
    private val bindAgain: (suspend (port: Int) -> BoundDatagramSocket)? = null,
) : DatagramTransport {
    @Volatile
    private var isClosed = false
    private val reopening = Mutex()

    /** Called with the reason when there is no socket and none can be had for now, and with null when there is one again. */
    @Volatile
    internal var onOutage: (Exception?) -> Unit = {}

    /** Replace the socket by a new one on the same port. It takes as long as it takes, unless this is closed. */
    internal suspend fun reopen() = replace(socket)

    /** The same if it still is [old]. */
    private suspend fun replace(old: BoundDatagramSocket) = reopening.withLock {
        val bind = bindAgain
        if (bind == null || socket !== old) return@withLock
        old.close()
        var fails = 0
        while (!isClosed) {
            try {
                socket = bind(localPort)
                if (isClosed) socket.close() // [close] may have missed it
                if (fails >= OUTAGE_FAILS) onOutage(null)
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // On the JVM the port is only free when the selector has been round once more.
                if (++fails == OUTAGE_FAILS) onOutage(e)
                delay(minOf(MAX_REOPEN_PAUSE_MS, 10L shl minOf(fails, 10)))
            }
        }
    }

    private sealed interface Route {
        data object Direct : Route
        data object Blocked : Route
        class Relay(val association: Socks5UdpAssociation) : Route {
            val address = canonicalAddress(association.relayHost)
        }
    }

    @Volatile
    private var route: Route = Route.Direct

    /** Send and receive without a proxy. */
    internal fun goDirect() = switchTo(Route.Direct)

    /** Send and receive through [association], which this socket now owns and closes. */
    internal fun goThrough(association: Socks5UdpAssociation) = switchTo(Route.Relay(association))

    /** Drop everything, in both directions, until there is a way to send it that is allowed. */
    internal fun block() = switchTo(Route.Blocked)

    private fun switchTo(next: Route) {
        val old = route
        route = next
        if (old is Route.Relay) old.association.close()
    }

    // Kept, because a socket that is gone does not tell.
    override val localPort: Int = (socket.localAddress as InetSocketAddress).port

    override suspend fun send(data: ByteArray, host: String, port: Int): Unit = sendOver(route, data, host, port)

    override suspend fun sendIf(isCurrent: () -> Boolean, data: ByteArray, host: String, port: Int) {
        val route = route
        if (isCurrent()) sendOver(route, data, host, port)
    }

    private suspend fun sendOver(route: Route, data: ByteArray, host: String, port: Int) {
        when (route) {
            Route.Direct -> sendRaw(data, host, port)
            is Route.Relay -> sendRaw(route.association.wrap(host, port, data), route.association.relayHost, route.association.relayPort)
            Route.Blocked -> {}
        }
    }

    override suspend fun receive(): UdpPacket = receiveWith { }.first

    override suspend fun <T> receiveWith(tag: () -> T): Pair<UdpPacket, T> {
        while (true) {
            val raw = receiveRaw()
            val tagged = tag() // before the route: what has come the old way does not get past the new one
            when (val r = route) {
                Route.Direct -> return raw to tagged
                is Route.Relay -> {
                    // Anything that did not come from the relay itself is forged.
                    if (raw.port != r.association.relayPort || raw.host != r.address) continue
                    val inner = r.association.unwrap(raw.data) ?: continue
                    return UdpPacket(inner.payload, inner.host, inner.port) to tagged
                }
                Route.Blocked -> continue
            }
        }
    }

    override suspend fun resolve(host: String): String? = canonicalAddress(host) ?: resolveAll(host)?.first()

    override suspend fun resolveAll(host: String): List<String>? =
        if (route == Route.Direct) lookUpAll(host).map(::addressLiteral) else canonicalAddress(host)?.let(::listOf)

    private suspend fun sendRaw(data: ByteArray, host: String, port: Int) {
        if (!reachesIpv6 && ':' in host) return // see [reachesIpv6]
        socket.send(Datagram(Buffer().apply { write(data) }, InetSocketAddress(host, port)))
    }

    private suspend fun receiveRaw(): UdpPacket {
        val dg = nextDatagram()
        val from = dg.address as InetSocketAddress
        val sender = lastSender?.takeIf { it.first == from } ?: Pair(from, hostOf(from)).also { lastSender = it }
        return UdpPacket(dg.packet.readByteArray(), sender.second, from.port)
    }

    private suspend fun nextDatagram(): Datagram {
        var fails = 0
        while (true) {
            val current = socket
            try {
                return current.receive()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (isClosed) throw ClosedReceiveChannelException("the socket is closed")
                if (bindAgain == null) throw e
            }
            if (fails++ > 0) delay(RECEIVE_RETRY_MS) // the new one is no better
            replace(current)
        }
    }

    /** Many datagrams in a row come from the same sender, and writing out its address takes a while. */
    @Volatile
    private var lastSender: Pair<InetSocketAddress, String>? = null

    /** The raw address, not the hostname: on the JVM that asks reverse DNS who the sender is. */
    private fun hostOf(from: InetSocketAddress): String =
        from.resolveAddress()?.let { addressLiteral(it) } ?: canonicalAddress(from.hostname) ?: from.hostname

    /** Close the socket, and the relay it goes through. */
    override fun close() {
        isClosed = true
        block()
        socket.close()
    }
}

/** A received datagram: payload [data] and the sender's [host]:[port]. The host is an address, not a name. */
@InternalKiteTorrentApi
public class UdpPacket(public val data: ByteArray, public val host: String, public val port: Int)

/**
 * Bind a UDP socket on [host]:[port] (port 0 = any free port). [host] defaults to the IPv4 wildcard
 * `0.0.0.0`; pass `"::"` to bind the IPv6 wildcard, the way libtorrent's `udp_socket::bind` honours the listen
 * interface's address family. In Java such a socket reaches IPv4 addresses as well. Elsewhere it reaches
 * nobody, see [reachesIpv6], so it becomes an IPv4 socket.
 */
@InternalKiteTorrentApi
public suspend fun NetworkRuntime.bindUdp(port: Int = 0, host: String = "0.0.0.0"): UdpSocket = UdpSocket(bindDatagrams(port, host))

/** [bindUdp] for a socket that comes back when the system takes it away, see [UdpSocket]. */
internal suspend fun NetworkRuntime.bindLastingUdp(port: Int, host: String): UdpSocket =
    UdpSocket(bindDatagrams(port, host)) { bindDatagrams(it, host) }

private suspend fun NetworkRuntime.bindDatagrams(port: Int, host: String): BoundDatagramSocket {
    val address = bindable(host).let { if (reachesIpv6 || ':' !in it) it else "0.0.0.0" }
    return counted(aSocket(selector).udp().bind(InetSocketAddress(address, port)) { receiveBufferSize = UDP_BUFFER })
}

/** How often a port may be taken in a row before that counts as an outage, and the longest wait between two tries. */
private const val OUTAGE_FAILS = 5
private const val MAX_REOPEN_PAUSE_MS = 5_000L

/** How long to wait after a datagram could not be received. */
internal const val RECEIVE_RETRY_MS = 100L

/** Room for a window of uTP that arrives at once. The system may give less. */
private const val UDP_BUFFER = 1024 * 1024

/**
 * Bind a UDP socket for [traffic], routed through the proxy if it has to be.
 *
 * @throws kotlinx.io.IOException if the proxy cannot carry UDP.
 * @throws ProxyException if the proxy cannot be reached, or refuses the relay.
 */
internal suspend fun NetworkRuntime.openUdp(traffic: Traffic, port: Int = 0, host: String = "0.0.0.0"): UdpSocket {
    val proxy = proxyFor(traffic)
    val socket = bindUdp(port, host)
    try {
        if (proxy != null) socket.goThrough(openUdpRelay(proxy))
    } catch (e: Throwable) {
        socket.close()
        throw e
    }
    return socket
}

/** Ask [proxy] for a UDP relay. Only SOCKS5 has them. */
internal suspend fun NetworkRuntime.openUdpRelay(proxy: ProxyConfig): Socks5UdpAssociation {
    if (proxy !is Socks5Config) throw OutboundBlockedException("only a SOCKS5 proxy can carry UDP")
    val control = try {
        connectTcp(proxy.host, proxy.port, PROXY_TIMEOUT_MS, Traffic.PROXY)
    } catch (_: TimeoutCancellationException) {
        // Whoever called this would take it for the end of its own coroutine.
        currentCoroutineContext().ensureActive()
        throw ProxyException("SOCKS5: the proxy does not answer")
    } catch (e: OutboundBlockedException) {
        throw e
    } catch (e: IOException) {
        throw ProxyException("cannot connect to the proxy: ${e.message}", e)
    }
    try {
        return withTimeoutOrNull(PROXY_TIMEOUT_MS) { socks5UdpAssociate(control, proxy) }
            ?: throw ProxyException("SOCKS5: no answer to UDP ASSOCIATE")
    } catch (e: Throwable) {
        control.close()
        throw e
    }
}

/** How long a proxy may take to answer, as in libtorrent. */
private const val PROXY_TIMEOUT_MS = 10_000L
