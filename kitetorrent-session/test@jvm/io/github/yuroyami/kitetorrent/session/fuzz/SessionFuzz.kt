package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.crypto.DhKeyExchange
import io.github.yuroyami.kitetorrent.crypto.MseCrypto
import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.protocol.PeerWireException
import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import io.github.yuroyami.kitetorrent.session.net.HttpProxyConfig
import io.github.yuroyami.kitetorrent.session.net.HttpReader
import io.github.yuroyami.kitetorrent.session.net.HttpUrl
import io.github.yuroyami.kitetorrent.session.net.NatPmpCodec
import io.github.yuroyami.kitetorrent.session.net.ProxyException
import io.github.yuroyami.kitetorrent.session.net.Socks4Config
import io.github.yuroyami.kitetorrent.session.net.Socks5Config
import io.github.yuroyami.kitetorrent.session.net.Upnp
import io.github.yuroyami.kitetorrent.session.net.UtpEofException
import io.github.yuroyami.kitetorrent.session.net.UtpHeader
import io.github.yuroyami.kitetorrent.session.net.UtpResetException
import io.github.yuroyami.kitetorrent.session.net.UtpStream
import io.github.yuroyami.kitetorrent.session.net.UtpType
import io.github.yuroyami.kitetorrent.session.net.buildUtpPacket
import io.github.yuroyami.kitetorrent.session.net.httpConnect
import io.github.yuroyami.kitetorrent.session.net.parseUtpPacket
import io.github.yuroyami.kitetorrent.session.net.socks4Connect
import io.github.yuroyami.kitetorrent.session.net.socks5Connect
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.EndOfStream
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.MseException
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.tracker.HttpTrackerCodec
import io.github.yuroyami.kitetorrent.session.tracker.TrackerFailure
import io.github.yuroyami.kitetorrent.session.tracker.UdpTrackerCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.EOFException
import java.io.ByteArrayOutputStream
import java.util.TreeMap
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

object SessionFuzz {
    private fun text(vararg s: String) = s.map { it.encodeToByteArray() }

    /** The same numbers each time, so that an input always does the same. */
    private fun numbers(): SecureRandom {
        val random = Random(1)
        return object : SecureRandom {
            override fun nextBytes(dest: ByteArray) {
                random.nextBytes(dest)
            }
        }
    }

    private val hash = Sha1Hash.of(ByteArray(20) { it.toByte() })

    val httpTracker = FuzzTarget(
        "http-tracker",
        text(
            "d8:completei3e10:incompletei4e8:intervali1800e12:min intervali60e5:peers12:abcdefghijkl6:peers618:${"6".repeat(18)}10:tracker id2:id11:external ip4:abcde",
            "d8:intervali0e5:peersld2:ip9:127.0.0.17:peer id20:${"p".repeat(20)}4:porti80eee15:warning message2:hoe",
            "d14:failure reason4:gonee",
            "d5:filesd20:" + ByteArray(20) { it.toByte() }.decodeToString() + "d8:completei1e10:downloadedi2e10:incompletei3eeee",
        ),
    ) { data ->
        for (parse in listOf({ HttpTrackerCodec.parseAnnounceResponse(data) }, { HttpTrackerCodec.parseScrapeResponse(data, listOf(hash)) })) {
            try {
                val _ = parse()
            } catch (_: TrackerFailure) {
            } catch (_: TorrentException) {
            }
        }
    }

    val udpTracker = FuzzTarget(
        "udp-tracker",
        listOf(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7, 8, 0, 0, 0, 1, 0, 0, 0, 2, 1, 2, 3, 4, 5, 6), ByteArray(20).also { it[3] = 2 }, ByteArray(12).also { it[3] = 3 }),
    ) { data ->
        val peers = UdpTrackerCodec.parseAnnounceResponse(data, 0)?.peers?.size ?: 0
        assertTrue(peers <= data.size / 6)
        UdpTrackerCodec.parseAnnounceResponse(data, 0, ipv6 = true)
        UdpTrackerCodec.parseScrapeResponse(data, 0)
        UdpTrackerCodec.parseErrorMessage(data, 0)
        UdpTrackerCodec.peekAction(data)
    }

    val utpPacket = FuzzTarget(
        "utp-packet",
        listOf(
            buildUtpPacket(header(UtpType.ST_DATA, 1, 2, 3), ByteArray(5)),
            buildUtpPacket(header(UtpType.ST_STATE, 1, 2, 3), sack = ByteArray(4) { 5 }),
            buildUtpPacket(header(UtpType.ST_DATA, 1, 2, 3), ByteArray(5), padding = 9),
        ),
    ) { data ->
        val packet = parseUtpPacket(data) ?: return@FuzzTarget
        val again = assertNotNull(parseUtpPacket(buildUtpPacket(packet.header.copy(extension = 0), packet.payload, packet.sack)))
        assertContentEquals(packet.payload, again.payload)
        assertContentEquals(packet.sack, again.sack)
        assertEquals(packet.header.copy(extension = 0), again.header.copy(extension = 0))
    }

    private fun header(type: UtpType, id: Int, seq: Int, ack: Int, window: Long = 100_000, time: Long = 0) = UtpHeader(
        type = type, connectionId = id, timestampMicros = time, timestampDiffMicros = 1, wndSize = window, seqNr = seq and 0xFFFF, ackNr = ack and 0xFFFF,
    )

    val httpAnswer = FuzzTarget(
        "http-answer",
        text(
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\nX: y\r\n\r\nabcd",
            "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3;x=y\r\nabc\r\nA\r\n0123456789\r\n0\r\nTrailer: 1\r\n\r\n",
            "HTTP/1.0 302 Found\nLocation: /b\n\n", "HTTP/1.1 200 OK\r\n\r\nuntil the end",
        ),
    ) { data ->
        val limit = 1000
        suspend fun read(step: Int): Any {
            var at = 0
            val reader = HttpReader(limit) { into ->
                if (at == data.size) return@HttpReader -1
                val n = minOf(step, into.size, data.size - at)
                data.copyInto(into, 0, at, at + n)
                at += n
                n
            }
            return try {
                val answer = reader.read()
                assertTrue(answer.body.size <= limit)
                Triple(answer.status, answer.headers, answer.body.toList())
            } catch (e: TorrentException) {
                e.error
            } catch (_: EOFException) {
                "it ends"
            }
        }
        // How the bytes are split over the reads makes no difference.
        runBlocking { assertEquals(read(1), read(Int.MAX_VALUE)) }
    }

    val url = FuzzTarget(
        "url",
        text("http://a.b:80/c?d#e", "https://[::1]:8443/x/../y", "http://user@host/", "HTTP://EXAMPLE.com", "//other/x", "../up?x=http://y", "http://a:99999/"),
    ) { data ->
        val text = data.decodeToString()
        val base = HttpUrl.parse("https://example.com:81/a/b?c")!!
        for (one in listOfNotNull(HttpUrl.parse(text), base.resolve(text))) {
            assertTrue(one.port in 1..0xFFFF && one.host.isNotEmpty() && one.target.startsWith("/"))
            assertTrue((one.host + one.target).none { it <= ' ' || it == '\u007F' }, "it would end the line of the request")
            val whole = "${if (one.secure) "https" else "http"}://${one.authority}${one.target}"
            val again = assertNotNull(HttpUrl.parse(whole), whole)
            assertEquals(listOf(one.secure, one.host, one.port, one.target), listOf(again.secure, again.host, again.port, again.target))
        }
    }

    val gateway = FuzzTarget(
        "gateway",
        text(
            "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.0.1:5000/root.xml\r\n\r\n",
            "<?xml version=\"1.0\"?><root><URLBase>http://192.168.0.1:80/</URLBase><device><modelName>x &amp; y</modelName><service>" +
                "<serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl</controlURL></service></device></root>",
        ) + listOf(byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 1, 2, 3, 4), byteArrayOf(0, 130.toByte(), 0, 0, 0, 0, 0, 1, 26, 1, 26, 1, 0, 0, 14, 16)),
    ) { data ->
        val text = data.decodeToString()
        Upnp.parseLocation(text)
        Upnp.findControlUrl(text)?.let { Upnp.resolveControlUrl("http://192.168.0.1:5000/root.xml", it) }
        NatPmpCodec.parseExternalAddressResponse(data)
        NatPmpCodec.parseMapResponse(data)
    }

    val proxy = FuzzTarget(
        "proxy",
        listOf(
            byteArrayOf(0, 5, 0, 5, 0, 0, 1, 1, 2, 3, 4, 5, 6), byteArrayOf(0, 5, 2, 1, 0, 5, 0, 0, 3, 2, 65, 66, 5, 6),
            byteArrayOf(1, 0, 0x5A, 0, 0, 0, 0, 0, 0), byteArrayOf(2) + "HTTP/1.1 200 OK\r\nX: y\r\n\r\n".encodeToByteArray(),
        ),
    ) { data ->
        if (data.isEmpty()) return@FuzzTarget
        val conn = FakeDuplex(data.copyOfRange(1, data.size))
        runBlocking {
            try {
                when (data[0].toInt()) {
                    0 -> socks5Connect(conn, "example.com", 80, Socks5Config("proxy", 1080, "me", "secret"))
                    1 -> socks4Connect(conn, "example.com", 80, Socks4Config("proxy", 1080))
                    else -> httpConnect(conn, "example.com", 80, HttpProxyConfig("proxy", 1080, "me", "secret"))
                }
            } catch (_: ProxyException) {
            } catch (_: EndOfStream) {
            }
        }
    }

    /** A peer that knows the torrent and does the key exchange right, and then encrypts [data]. */
    private class EncryptingPeer(private val data: ByteArray) : ByteStream {
        private val keys = DhKeyExchange.random(numbers())
        private var inbound = keys.publicKey
        private var at = 0
        private var secret: ByteArray? = null
        override val remoteAddress = "fake:0"

        override suspend fun readExactly(n: Int): ByteArray {
            if (at + n > inbound.size) throw EndOfStream
            return inbound.copyOfRange(at, at + n).also { at += n }
        }

        override suspend fun write(bytes: ByteArray) {
            if (secret != null) return
            val shared = keys.computeSecret(bytes.copyOf(DhKeyExchange.KEY_LEN)).also { secret = it }
            inbound += MseCrypto.reqSyncHash(shared).toByteArray() + MseCrypto.obfuscatedStreamKeyHash(shared, hash).toByteArray() +
                MseCrypto.rc4(shared, hash, outgoing = true).encrypt(data)
        }
    }

    val encryption = FuzzTarget(
        "encryption",
        listOf(byteArrayOf(0) + ByteArray(8) + byteArrayOf(0, 0, 0, 3, 0, 1, 9, 0, 2, 7, 8, 1, 2), byteArrayOf(1) + ByteArray(200) { 3 }, byteArrayOf(2) + ByteArray(200) { 3 }),
    ) { data ->
        if (data.isEmpty()) return@FuzzTarget
        val rest = data.copyOfRange(1, data.size)
        runBlocking {
            try {
                val stream = when (data[0].toInt()) {
                    0 -> Mse.accept(EncryptingPeer(rest), listOf(hash), numbers()).also { assertEquals(hash, it.second) }.first
                    1 -> Mse.accept(FakeDuplex(rest), listOf(hash), numbers()).first
                    else -> Mse.initiate(FakeDuplex(rest), hash, numbers())
                }
                while (true) stream.readExactly(1)
            } catch (_: MseException) {
            } catch (_: EndOfStream) {
            }
        }
    }

    val peerConnection = FuzzTarget(
        "peer-connection",
        listOf(
            listOf(PeerMessage.Bitfield(Bitfield(PIECES)), PeerMessage.Have(3), PeerMessage.Unchoke, PeerMessage.Interested),
            listOf(PeerMessage.HaveAll, PeerMessage.AllowedFast(2), PeerMessage.Piece(0, 0, ByteArray(5)), PeerMessage.KeepAlive, PeerMessage.Choke),
        ).map { all -> all.map { it.encode() }.reduce(ByteArray::plus) },
    ) { data ->
        val conn = PeerConnection(FakeDuplex(data), hash, PeerId.of(ByteArray(20)), PIECES)
        runBlocking {
            try {
                conn.receiveLoop(maxMessageLength = 20_000) { }
            } catch (_: PeerWireException) {
            } catch (_: EndOfStream) {
            }
        }
        assertEquals(PIECES, conn.state.numPieces)
    }

    /**
     * Each three bytes are something that a peer sends, or that we or the clock do. What the peer sends under a
     * number is always the same, so we know what has to come out, whatever the order in which it arrives.
     */
    val utpStream = FuzzTarget(
        "utp-stream",
        listOf(
            byteArrayOf(0, 1, 0, 0, 2, 0, 4, 9, 0, 1, 2, 0, 0, 3, 0, 5, 50, 0, 2, 4, 0),
            byteArrayOf(0, 1, 0, 0, 3, 0, 0, 5, 0, 0, 2, 0, 0, 4, 0, 4, 40, 0, 1, 1, 1, 5, 90, 0, 5, 90, 0, 1, 1, 0, 3, 0, 0),
            ByteArray(90) { (it % 5).toByte() },
        ),
    ) { data -> runBlocking { playUtp(data) } }

    private fun peerPayload(number: Int) = ByteArray(1 + number * 7 % 90) { (number * 31 + it).toByte() }

    private suspend fun playUtp(data: ByteArray) = coroutineScope {
        var now = 1_000_000L
        val socket = ScriptedTransport()
        val stream = UtpStream(socket, HOST, 1, this, nowMicros = { now }, selfTick = false, firstSeqNr = FIRST)
        stream.onDatagram(buildUtpPacket(header(UtpType.ST_SYN, ID, PEER_FIRST, 0)))
        val read = ByteArrayOutputStream()
        var ended = false
        launch(Dispatchers.Unconfined) {
            try {
                while (true) read.write(stream.readExactly(1))
            } catch (_: UtpEofException) {
            } catch (_: UtpResetException) {
            }
            ended = true
        }
        val written = ByteArrayOutputStream()
        var seen = 0
        val ours = TreeMap<Int, ByteArray>()
        fun look() {
            while (seen < socket.sent.size) {
                val packet = assertNotNull(parseUtpPacket(socket.sent[seen++].data), "we sent something that is no packet")
                if (packet.header.type != UtpType.ST_DATA) continue
                val number = (packet.header.seqNr - FIRST) and 0xFFFF
                assertContentEquals(ours.getOrPut(number) { packet.payload }, packet.payload, "packet $number was sent with other bytes")
            }
        }
        for (i in 0 until data.size / 3) {
            val a = data[3 * i + 1].toInt() and 0xFF
            val b = data[3 * i + 2].toInt() and 0xFF
            val number = 1 + a // of the packets after its SYN
            val ack = FIRST + (ours.lastEntry()?.key ?: -1) - b % 8
            val window = if (b >= 128) b % 8 * 200L else 100_000
            now += 1000
            when (data[3 * i].toInt() and 0xFF) {
                0 -> stream.onDatagram(buildUtpPacket(header(UtpType.ST_DATA, (ID + 1) and 0xFFFF, PEER_FIRST + number, ack, window, now), peerPayload(number)))
                1 -> stream.onDatagram(buildUtpPacket(header(UtpType.ST_STATE, (ID + 1) and 0xFFFF, PEER_FIRST + 1, ack, window, now), sack = ByteArray(4) { a.toByte() }))
                2 -> stream.onDatagram(buildUtpPacket(header(UtpType.ST_FIN, (ID + 1) and 0xFFFF, PEER_FIRST + number, ack, window, now)))
                3 -> stream.tick()
                4 -> {
                    val bytes = ByteArray(a * 40) { (written.size() + it).toByte() }
                    launch(Dispatchers.Unconfined) {
                        try {
                            stream.write(bytes)
                        } catch (_: UtpEofException) {
                        } catch (_: UtpResetException) {
                        }
                    }
                    written.write(bytes)
                }
                5 -> now += a * 20_000L
                6 -> if (a == 77) stream.onDatagram(buildUtpPacket(header(UtpType.ST_RESET, (ID + 1) and 0xFFFF, 0, ack)))
                7 -> stream.onDatagram(data.copyOfRange(3 * i, data.size))
                else -> continue
            }
            look()
            val (inbound, waiting) = stream.heldBytes()
            assertTrue(inbound >= 0 && waiting >= 0 && inbound + waiting <= WINDOW, "it holds $inbound and $waiting bytes")
        }
        // The peer's bytes come out in order, each once.
        var expected = ByteArray(0)
        var number = 1
        while (expected.size < read.size()) expected += peerPayload(number++)
        assertContentEquals(expected.copyOf(read.size()), read.toByteArray())
        // What we have told it that we have is not lost.
        val last = socket.sent.lastOrNull()?.let { parseUtpPacket(it.data)!!.header }
        if (last != null && !ended) {
            val acknowledged = (last.ackNr - PEER_FIRST) and 0xFFFF
            assertEquals((1..acknowledged).sumOf { peerPayload(it).size }, read.size() + stream.heldBytes().first, "not all until $acknowledged came out")
        }
        // Ours go out in order too, and each packet that is sent again is the same.
        var sent = ByteArray(0)
        for ((index, entry) in ours.entries.withIndex()) {
            assertEquals(index, entry.key, "a number was left out")
            sent += entry.value
        }
        assertTrue(sent.size <= written.size())
        assertContentEquals(written.toByteArray().copyOf(sent.size), sent)
        stream.abort(UtpEofException("over"))
        coroutineContext.cancelChildren()
    }

    private const val PIECES = 13
    private const val HOST = "10.0.0.1"
    private const val ID = 0xFFFF // the numbers wrap early on
    private const val FIRST = 0xFFFE
    private const val PEER_FIRST = 0xFFF0
    private const val WINDOW = 1 shl 20

    val all: List<FuzzTarget> = listOf(httpTracker, udpTracker, utpPacket, httpAnswer, url, gateway, proxy, encryption, peerConnection, utpStream)
}
