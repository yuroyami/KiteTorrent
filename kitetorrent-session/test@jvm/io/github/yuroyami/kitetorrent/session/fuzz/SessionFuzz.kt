package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.crypto.DhKeyExchange
import io.github.yuroyami.kitetorrent.crypto.MseCrypto
import io.github.yuroyami.kitetorrent.crypto.SecureRandom
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.protocol.PeerWireException
import io.github.yuroyami.kitetorrent.session.net.HttpProxyConfig
import io.github.yuroyami.kitetorrent.session.net.HttpReader
import io.github.yuroyami.kitetorrent.session.net.HttpUrl
import io.github.yuroyami.kitetorrent.session.net.NatPmpCodec
import io.github.yuroyami.kitetorrent.session.net.ProxyException
import io.github.yuroyami.kitetorrent.session.net.Socks4Config
import io.github.yuroyami.kitetorrent.session.net.Socks5Config
import io.github.yuroyami.kitetorrent.session.net.Upnp
import io.github.yuroyami.kitetorrent.session.net.UtpHeader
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
import kotlinx.coroutines.runBlocking
import kotlinx.io.EOFException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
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
            "d8:intervali90e5:peersld2:ip9:127.0.0.17:peer id20:${"p".repeat(20)}4:porti80eee15:warning message2:hoe",
            "d8:completei3e10:incompletei4e5:peers12:\u0001\u0002\u0003\u0004\u0005\u0006\u0007\u0008\u0009\u000a\u0000\u0000e",
            "d5:filesd20:" + ByteArray(20) { it.toByte() }.decodeToString() + "d8:completei1e10:downloadedi2e10:incompletei3eeee",
        ),
        refused = text("d14:failure reason4:gonee"),
    ) { data ->
        fun <T> read(parse: () -> T): T? = try {
            parse()
        } catch (_: TrackerFailure) {
            null
        } catch (_: TorrentException) {
            null
        }
        val answer = read { HttpTrackerCodec.parseAnnounceResponse(data) }
        val scrape = read { HttpTrackerCodec.parseScrapeResponse(data, listOf(hash)) }
        if (answer == null && scrape == null) return@FuzzTarget false
        val node = Bdecode.decodePrefix(data, BdecodeLimits.TRACKER).node
        fun count(of: BdecodeNode, key: String) = of.dictFindIntValue(key, -1).coerceIn(-1L, Int.MAX_VALUE.toLong()).toInt()
        if (answer != null) {
            assertEquals(node.dictFindIntValue("interval", 1800).coerceIn(60, 86400).toInt(), answer.interval)
            assertEquals(listOf(count(node, "complete"), count(node, "incomplete")), listOf(answer.seeders, answer.leechers))
            assertEquals(listOf(node.dictFindStringValue("tracker id"), node.dictFindStringValue("warning message")), listOf(answer.trackerId, answer.warning))
            assertTrue(answer.peers.all { it.port in 1..0xFFFF })
            val peers = compactPeers(node.dictFindStringBytes("peers"), 4) + compactPeers(node.dictFindStringBytes("peers6"), 16)
            assertEquals(peers, answer.peers.takeLast(peers.size).map(::plain), "the peers")
            if (node.dictFind("peers").type != BdecodeNode.Kind.LIST) assertEquals(peers.size, answer.peers.size)
        }
        for ((of, counts) in scrape.orEmpty()) {
            assertEquals(hash, of)
            val file = node.dictFindDict("files").dictFind(hash.toByteArray())
            assertEquals(listOf("complete", "downloaded", "incomplete").map { count(file, it) }, listOf(counts.seeders, counts.completed, counts.leechers))
        }
        true
    }

    /** The peers in [bytes], which are an address of [length] bytes and a port each. Nobody is at port 0. */
    private fun compactPeers(bytes: ByteArray?, length: Int): List<List<Any>> = (bytes ?: ByteArray(0)).toList().chunked(length + 2)
        .filter { it.size == length + 2 }.take(1000).map { listOf(it.take(length), (it[length].toInt() and 0xFF) * 256 + (it[length + 1].toInt() and 0xFF)) }
        .filter { it[1] != 0 }

    private fun plain(peer: HostPort): List<Any> {
        val address = if (':' in peer.host) peer.host.split(':').flatMap { group -> group.toInt(16).let { listOf((it shr 8).toByte(), it.toByte()) } } else peer.host.split('.').map { it.toInt().toByte() }
        return listOf(address, peer.port)
    }

    val udpTracker = FuzzTarget(
        "udp-tracker",
        listOf(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7, 8, 0, 0, 0, 1, 0, 0, 0, 2, 1, 2, 3, 4, 5, 6), ByteArray(20).also { it[3] = 2 }, ByteArray(12).also { it[3] = 3 }),
    ) { data ->
        fun number(at: Int) = ByteBuffer.wrap(data).getInt(at)
        val isOurs = data.size >= 8 && number(4) == 0
        for (length in listOf(4, 16)) {
            val answer = UdpTrackerCodec.parseAnnounceResponse(data, 0, ipv6 = length == 16)
            assertEquals(isOurs && data.size >= 20 && number(0) == 1 && (data.size - 20) % (length + 2) == 0, answer != null)
            if (answer == null) continue
            assertEquals(listOf(number(8).coerceIn(60, 86400), number(12), number(16)), listOf(answer.interval, answer.leechers, answer.seeders))
            assertEquals(data.drop(20).chunked(20 * 1000).flatMap { compactPeers(data.copyOfRange(20, data.size), length) }.take(answer.peers.size), answer.peers.map(::plain))
        }
        val scrape = UdpTrackerCodec.parseScrapeResponse(data, 0)
        assertEquals(isOurs && data.size >= 20 && number(0) == 2, scrape != null)
        if (scrape != null) assertEquals(listOf(number(8), number(12), number(16)), listOf(scrape.seeders, scrape.completed, scrape.leechers))
        UdpTrackerCodec.parseErrorMessage(data, 0)
        isOurs && UdpTrackerCodec.peekAction(data) == number(0)
    }

    val utpPacket = FuzzTarget(
        "utp-packet",
        listOf(
            buildUtpPacket(header(UtpType.ST_DATA, 1, 2, 3), ByteArray(5)),
            buildUtpPacket(header(UtpType.ST_STATE, 1, 2, 3), sack = ByteArray(4) { 5 }),
            buildUtpPacket(header(UtpType.ST_DATA, 1, 2, 3), ByteArray(5), padding = 9),
        ),
    ) { data ->
        val packet = parseUtpPacket(data) ?: return@FuzzTarget false
        val again = assertNotNull(parseUtpPacket(buildUtpPacket(packet.header.copy(extension = 0), packet.payload, packet.sack)))
        assertContentEquals(packet.payload, again.payload)
        assertContentEquals(packet.sack, again.sack)
        assertEquals(packet.header.copy(extension = 0), again.header.copy(extension = 0))
        val numbers = ByteBuffer.wrap(data)
        val header = packet.header
        assertEquals(listOf(numbers.getShort(2), numbers.getShort(16), numbers.getShort(18)), listOf(header.connectionId, header.seqNr, header.ackNr).map { it.toShort() })
        assertEquals(listOf(4, 8, 12).map { numbers.getInt(it) }, listOf(header.timestampMicros, header.timestampDiffMicros, header.wndSize).map { it.toInt() })
        true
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
        val whole = runBlocking { read(Int.MAX_VALUE).also { assertEquals(read(1), it) } }
        whole is Triple<*, *, *>
    }

    val url = FuzzTarget(
        "url",
        text("http://a.b:80/c?d#e", "https://[::1]:8443/x/../y", "HTTP://EXAMPLE.com", "//other/x", "../up?x=http://y"),
        refused = text("http://user@host/", "http://a:99999/", "http://[::1]x80/"),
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
        base.resolve(text) != null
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
        val location = Upnp.parseLocation(text)
        assertTrue(location == null || location in text)
        val control = Upnp.findControlUrl(text)
        if (control != null) {
            if ('&' !in text && "CDATA" !in text) assertTrue(control.controlUrl in text)
            assertTrue(Upnp.resolveControlUrl("http://192.168.0.1:5000/root.xml", control).startsWith("http", ignoreCase = true))
        }
        fun short(at: Int) = ByteBuffer.wrap(data).getShort(at).toInt() and 0xFFFF
        val address = NatPmpCodec.parseExternalAddressResponse(data)
        assertEquals(data.size == 12 && short(0) == 128, address != null)
        if (address != null) assertEquals(listOf(short(2), data.drop(8).joinToString(".") { "${it.toInt() and 0xFF}" }), listOf(address.resultCode, address.address))
        val map = NatPmpCodec.parseMapResponse(data)
        assertEquals(data.size == 16 && short(0) in 129..130, map != null)
        if (map != null) {
            assertEquals(listOf(short(2), short(8), short(10)), listOf(map.resultCode, map.internalPort, map.externalPort))
            assertEquals((short(0) == 130) to short(12) * 65536L + short(14), map.tcp to map.lifetimeSeconds)
        }
        location != null || control != null || address != null || map != null
    }

    val proxy = FuzzTarget(
        "proxy",
        listOf(
            byteArrayOf(0, 5, 0, 5, 0, 0, 1, 1, 2, 3, 4, 5, 6), byteArrayOf(0, 5, 2, 1, 0, 5, 0, 0, 3, 2, 65, 66, 5, 6),
            byteArrayOf(1, 0, 0x5A, 0, 0, 0, 0, 0, 0), byteArrayOf(2) + "HTTP/1.1 200 OK\r\nX: y\r\n\r\n".encodeToByteArray(),
        ),
    ) { data ->
        if (data.isEmpty()) return@FuzzTarget false
        val answer = data.copyOfRange(1, data.size)
        val conn = FakeDuplex(answer)
        val kind = data[0].toInt()
        val isOpen = runBlocking {
            try {
                when (kind) {
                    0 -> socks5Connect(conn, "example.com", 80, Socks5Config("proxy", 1080, "me", "secret"))
                    1 -> socks4Connect(conn, "example.com", 80, Socks4Config("proxy", 1080))
                    else -> httpConnect(conn, "example.com", 80, HttpProxyConfig("proxy", 1080, "me", "secret"))
                }
                true
            } catch (_: ProxyException) {
                false
            } catch (_: EndOfStream) {
                false
            }
        }
        val used = when (kind) {
            0 -> socks5Length(answer)
            1 -> 8.takeIf { answer.size >= 8 && answer[1].toInt() == 0x5A }
            else -> {
                val text = String(answer, Charsets.ISO_8859_1)
                (text.indexOf("\r\n\r\n") + 4).takeIf { it in 4..16384 && text.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull() == 200 }
            }
        }
        assertEquals(used != null, isOpen, "whether the proxy has let us through")
        // What follows is from the peer already.
        if (used != null && used < answer.size) assertEquals(answer[used], runBlocking { conn.readExactly(1) }[0])
        isOpen
    }

    /** How many bytes of [answer] are what a SOCKS5 proxy says before the tunnel is open, or null if it never is. */
    private fun socks5Length(answer: ByteArray): Int? {
        fun at(i: Int) = answer.getOrNull(i)?.let { it.toInt() and 0xFF } ?: -1
        if (at(0) != 5) return null
        val reply = when (at(1)) {
            0 -> 2
            2 -> if (at(3) == 0) 4 else return null
            else -> return null
        }
        if (at(reply + 1) != 0) return null
        val end = reply + 6 + when (at(reply + 3)) {
            1 -> 4
            4 -> 16
            3 -> 1 + at(reply + 4)
            else -> return null
        }
        return end.takeIf { it <= answer.size }
    }

    /** A peer that knows the torrent and does the key exchange right, and then encrypts [data]. */
    private class EncryptingPeer(private val data: ByteArray) : ByteStream {
        private val keys = DhKeyExchange.random(numbers())

        /** What it has sent instead of [data]. */
        var encrypted = ByteArray(0)
            private set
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
                MseCrypto.rc4(shared, hash, outgoing = true).encrypt(data.copyOf()).also { encrypted = it }
        }
    }

    val encryption = FuzzTarget(
        "encryption",
        listOf(
            byteArrayOf(0) + ByteArray(8) + byteArrayOf(0, 0, 0, 3, 0, 1, 9, 0, 2, 7, 8, 1, 2),
            byteArrayOf(0) + ByteArray(8) + byteArrayOf(0, 0, 0, 2, 0, 0, 0, 2, 7, 8, 1, 2), byteArrayOf(0) + ByteArray(8) + byteArrayOf(0, 0, 0, 2, 0, 0, 0, 0, 1, 2),
        ),
        // A public key may be any number, and one that gives the secret away is refused.
        refused = listOf(byteArrayOf(1) + ByteArray(200) { 3 }, byteArrayOf(2) + ByteArray(200) { 3 }, byteArrayOf(1) + ByteArray(200), byteArrayOf(2) + ByteArray(200)),
    ) { data ->
        if (data.isEmpty()) return@FuzzTarget false
        val rest = data.copyOfRange(1, data.size)
        val peer = EncryptingPeer(rest)
        val read = ByteArrayOutputStream()
        val isAgreed = runBlocking {
            var stream: ByteStream? = null
            try {
                stream = when (data[0].toInt()) {
                    0 -> Mse.accept(peer, listOf(hash), numbers()).also { assertEquals(hash, it.second) }.first
                    1 -> Mse.accept(FakeDuplex(rest), listOf(hash), numbers()).first
                    else -> Mse.initiate(FakeDuplex(rest), hash, numbers())
                }
                while (true) read.write(stream.readExactly(1))
            } catch (_: MseException) {
            } catch (_: EndOfStream) {
            }
            stream != null
        }
        if (data[0].toInt() == 0) {
            val expected = afterAgreement(rest, peer)
            assertEquals(expected != null, isAgreed, "whether we agree")
            if (expected != null) assertContentEquals(expected, read.toByteArray())
        }
        isAgreed
    }

    /** What comes out after the agreement that [sent] begins with, or null if that is none: eight zeros, what the peer can do, padding, first bytes. */
    private fun afterAgreement(sent: ByteArray, peer: EncryptingPeer): ByteArray? {
        fun short(at: Int) = ByteBuffer.wrap(sent).getShort(at).toInt() and 0xFFFF
        if (sent.size < 14 || sent.take(8).any { it.toInt() != 0 }) return null
        val kinds = sent[11].toInt() and 3
        val padded = 14 + short(12)
        if (kinds == 0 || sent.size < padded + 2) return null
        val first = padded + 2
        val then = first + short(padded)
        if (sent.size < then) return null
        // The first bytes are encrypted always, and the others only if the peer cannot do without.
        return sent.copyOfRange(first, then) + (if (kinds and 1 != 0) peer.encrypted else sent).let { it.copyOfRange(then, it.size) }
    }

    val peerConnection = FuzzTarget(
        "peer-connection",
        listOf(
            listOf(PeerMessage.Bitfield(Bitfield(PIECES).also { it.setBit(2) }), PeerMessage.Have(3), PeerMessage.Unchoke, PeerMessage.Interested),
            listOf(PeerMessage.HaveAll, PeerMessage.AllowedFast(2), PeerMessage.Piece(0, 0, ByteArray(5)), PeerMessage.KeepAlive, PeerMessage.Choke),
        ).map { all -> all.map { it.encode() }.reduce(ByteArray::plus) },
    ) { data ->
        val conn = PeerConnection(FakeDuplex(data), hash, PeerId.of(ByteArray(20)), PIECES)
        val got = ArrayList<PeerMessage>()
        val isRefused = runBlocking {
            try {
                conn.receiveLoop(maxMessageLength = 20_000) { got += it }
                false
            } catch (_: PeerWireException) {
                true
            } catch (_: EndOfStream) {
                false
            }
        }
        // One after the other they are what was sent, and the state is what they say.
        var at = 0
        val has = BooleanArray(PIECES)
        var hasSaid = false
        var choking = true
        var interested = false
        for (message in got) {
            val written = message.encode()
            assertContentEquals(written, data.copyOfRange(at, minOf(at + written.size, data.size)), "$message")
            at += written.size
            when (message) {
                PeerMessage.Choke -> choking = true
                PeerMessage.Unchoke -> choking = false
                PeerMessage.Interested -> interested = true
                PeerMessage.NotInterested -> interested = false
                is PeerMessage.Have -> if (message.piece < PIECES) has[message.piece] = true
                is PeerMessage.Bitfield, PeerMessage.HaveAll, PeerMessage.HaveNone -> if (!hasSaid) {
                    hasSaid = true
                    for (i in 0 until PIECES) has[i] = message == PeerMessage.HaveAll || message is PeerMessage.Bitfield && message.bitfield.getBit(i)
                }
                else -> {}
            }
        }
        val state = conn.state
        assertEquals(listOf(choking, interested, hasSaid), listOf(state.theirChoking, state.theirInterested, state.bitfieldReceived))
        assertEquals(has.toList(), List(PIECES, state.theirBitfield::getBit))
        // It only stops at the end, or where something is wrong.
        val next = if (data.size - at < 4) null else ByteBuffer.wrap(data).getInt(at)
        assertTrue(isRefused || next == null || next > data.size - at - 4, "it stopped at $at of ${data.size}")
        !isRefused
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
            byteArrayOf(0, 0, 0, 4, 100, 0, 1, 1, 3, 1, 5, 7, 1, 0, 0, 0, 0, 0, 0, 0, 0, 4, 100, 0, 1, 0, 0),
            byteArrayOf(1, 0, 0, 1, 0, 129.toByte(), 4, 100, 0, 3, 0, 0, 1, 0, 0),
            byteArrayOf(0, 2, 0, 2, 3, 0, 0, 1, 0, 0, 4, 0, 0, 0, 0, 5, 9, 0, 6, 77, 0),
            // So much without the first that not all of it is kept, and then the first.
            (1..255).flatMap { listOf(0, it.toByte(), 0) }.toByteArray() + ByteArray(3),
            ByteArray(90) { (it % 5).toByte() },
        ),
    ) { data ->
        runBlocking { UtpModel.play(data) }
        true
    }

    private const val PIECES = 13

    val all: List<FuzzTarget> = listOf(httpTracker, udpTracker, utpPacket, httpAnswer, url, gateway, proxy, encryption, peerConnection, utpStream)
}
