package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

// Servers on loopback that write down who contacted them and for what.

private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

/** An HTTP server. [answer] gives the raw answer, or null to hang up without one. */
class HttpOrigin(private val answer: (Request) -> ByteArray?) : AutoCloseable {
    class Request(val method: String, val target: String, val headers: Map<String, String>, val body: String) {
        val path get() = target.substringBefore('?')

        fun query(name: String): String? =
            target.substringAfter('?', "").split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')
    }

    private val server = ServerSocket(0, 50, loopback)
    val port: Int get() = server.localPort
    val requests = CopyOnWriteArrayList<Request>()

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toInt().toChar())
        val lines = head.lines()
        val headers = lines.drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also(input::readFully)
        val (method, target) = lines.first().split(' ')
        val request = Request(method, target, headers, body.decodeToString())
        requests += request
        answer(request)?.let { socket.getOutputStream().apply { write(it); flush() } }
    }

    override fun close() = server.close()

    companion object {
        fun ok(body: ByteArray, status: String = "200 OK", vararg headers: String): ByteArray =
            ("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n")
                .encodeToByteArray() + body

        /** What a tracker says that knows [peers], each four address bytes and two of the port. */
        fun announce(vararg peers: ByteArray, interval: Int = 1800): ByteArray = ok(
            Bencode.encode(Entry.dict().apply {
                this["interval"] = Entry.of(interval.toLong())
                this["min interval"] = Entry.of(1L)
                this["peers"] = Entry.of(peers.fold(ByteArray(0)) { all, one -> all + one })
            }),
        )

        /** [file] as a server that knows ranges sends it. */
        fun range(request: Request, file: ByteArray): ByteArray {
            val (first, last) = request.headers.getValue("range").removePrefix("bytes=").split('-').map { it.toInt() }
            return ok(file.copyOfRange(first, last + 1), "206 Partial Content", "Content-Range: bytes $first-$last/${file.size}")
        }
    }
}

/** A UDP socket that remembers what it got, and from which port. [answer] may reply. */
class UdpSink(port: Int = 0, private val answer: (ByteArray) -> ByteArray? = { null }) : AutoCloseable {
    class Datagram(val data: ByteArray, val fromPort: Int)

    private val socket = DatagramSocket(port, loopback)
    val port: Int get() = socket.localPort
    val received = CopyOnWriteArrayList<Datagram>()

    init {
        thread(isDaemon = true) {
            while (true) {
                val packet = DatagramPacket(ByteArray(4096), 4096)
                try { socket.receive(packet) } catch (_: Exception) { break }
                val data = packet.data.copyOf(packet.length)
                received += Datagram(data, packet.port)
                answer(data)?.let { runCatching { socket.send(DatagramPacket(it, it.size, packet.socketAddress)) } }
            }
        }
    }

    fun send(data: ByteArray, port: Int) = socket.send(DatagramPacket(data, data.size, loopback, port))

    override fun close() = socket.close()

    companion object {
        /** A DHT node that answers everything with its id, and with [peers] in the form that trackers use. */
        fun dhtNode(vararg peers: ByteArray): UdpSink = UdpSink { query ->
            val message = Bdecode.decodeExact(query).node
            Bencode.encode(Entry.dict().apply {
                this["r"] = Entry.dict().apply {
                    this["id"] = Entry.of(ByteArray(20) { 5 })
                    this["token"] = Entry.of(byteArrayOf(1, 2, 3))
                    if (peers.isNotEmpty() && message.dictFindStringBytes("q")?.decodeToString() == "get_peers") {
                        this["values"] = Entry.list().apply { for (peer in peers) items.add(Entry.of(peer)) }
                    }
                }
                this["t"] = Entry.of(message.dictFindStringBytes("t")!!)
                this["y"] = Entry.of("r")
            })
        }
    }
}

/**
 * A SOCKS5 proxy that connects a target such as `tracker.example:80` to the loopback port that
 * [routes] has for it, and refuses all others. Names in [routes] exist nowhere else, so only
 * someone who asks this proxy can reach them.
 */
class FakeSocks5(private val routes: Map<String, Int> = emptyMap()) : AutoCloseable {
    private val server = ServerSocket(0, 50, loopback)
    val port: Int get() = server.localPort

    /** Targets of CONNECT, reached or not. */
    val connects = CopyOnWriteArrayList<String>()

    /** Targets of datagrams. */
    val datagrams = CopyOnWriteArrayList<String>()

    /** User names and passwords. They are asked for when [wantsLogin] is set. */
    val logins = CopyOnWriteArrayList<Pair<String, String>>()

    @Volatile
    var wantsLogin = false

    @Volatile
    var carriesUdp = true

    /** Where it says that its relay is. */
    @Volatile
    var relayAddress = byteArrayOf(127, 0, 0, 1)
    private val relays = CopyOnWriteArrayList<Socket>()
    val openRelays: Int get() = relays.count { !it.isClosed }

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    private fun DataInputStream.target(): String {
        val host = when (readUnsignedByte()) {
            1 -> InetAddress.getByAddress(ByteArray(4).also(::readFully)).hostAddress
            3 -> ByteArray(readUnsignedByte()).also(::readFully).decodeToString()
            else -> InetAddress.getByAddress(ByteArray(16).also(::readFully)).hostAddress
        }
        return "$host:${readUnsignedShort()}"
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        fun reply(code: Int, port: Int = 0) =
            output.write(byteArrayOf(5, code.toByte(), 0, 1) + relayAddress + byteArrayOf((port shr 8).toByte(), port.toByte()))
        input.readByte()
        input.skipBytes(input.readUnsignedByte())
        if (wantsLogin) {
            fun text() = ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
            output.write(byteArrayOf(5, 2))
            input.readByte()
            logins += text() to text()
            output.write(byteArrayOf(1, 0))
        } else {
            output.write(byteArrayOf(5, 0))
        }
        input.readByte()
        val command = input.readUnsignedByte()
        input.readByte()
        val target = input.target()
        when (command) {
            1 -> {
                connects += target
                val to = routes[target] ?: return reply(5)
                Socket(loopback, to).use { origin ->
                    reply(0)
                    val back = thread(isDaemon = true) {
                        runCatching { origin.getInputStream().copyTo(output) }
                        runCatching { socket.close() }
                    }
                    runCatching { input.copyTo(origin.getOutputStream()) }
                    back.join(1000)
                }
            }
            3 -> {
                if (!carriesUdp) return reply(7)
                DatagramSocket(0, loopback).use { relay ->
                    relays += socket
                    thread(isDaemon = true) { runCatching { relay(relay) } }
                    reply(0, relay.localPort)
                    runCatching { input.read() }
                    socket.close()
                }
            }
        }
    }

    private fun relay(relay: DatagramSocket) {
        var client: InetSocketAddress? = null
        val headers = HashMap<Int, ByteArray>() // of the targets, by the port they are on here
        while (true) {
            val packet = DatagramPacket(ByteArray(4096), 4096)
            relay.receive(packet)
            val data = packet.data.copyOf(packet.length)
            val header = headers[packet.port]
            if (header != null) {
                val wrapped = header + data
                relay.send(DatagramPacket(wrapped, wrapped.size, client))
                continue
            }
            client = packet.socketAddress as InetSocketAddress
            val input = DataInputStream(data.inputStream()).apply { skipBytes(3) }
            val target = input.target()
            datagrams += target
            val payload = input.readBytes()
            val to = routes[target] ?: continue
            headers[to] = data.copyOf(data.size - payload.size)
            relay.send(DatagramPacket(payload, payload.size, loopback, to))
        }
    }

    /** End all relays, as a proxy that restarts does. */
    fun dropRelays() = relays.forEach { it.close() }

    override fun close() {
        server.close()
        dropRelays()
    }
}
