package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.BdecodeResult
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.compression.Gzip
import io.github.yuroyami.kitetorrent.compression.InflateException
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.MalformedMessageException
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.settings.SettingType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.RelativePath
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import io.github.yuroyami.kitetorrent.util.Base32
import io.github.yuroyami.kitetorrent.util.UrlEscape
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.zip.DataFormatException
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

object CoreFuzz {
    private fun text(vararg s: String) = s.map { it.encodeToByteArray() }

    private fun torrent() = "d8:announce9:udp://a:14:infod6:lengthi20000e4:name1:a12:piece lengthi16384e6:pieces40:${"x".repeat(40)}ee"

    /** Two files, and between them one that only fills up the piece. */
    private fun folder() = "d4:infod5:filesld6:lengthi16000e4:pathl1:beed4:attr1:p6:lengthi384e4:pathl4:.pad3:384eed6:lengthi5e4:pathl1:c1:deee" +
        "4:name1:a12:piece lengthi16384e6:pieces40:${"x".repeat(40)}ee"

    private fun gzip(data: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()

    val bdecode = FuzzTarget(
        "bdecode",
        text("i-7e", "d1:a1:b2:cdli1eee", "d1:ali0e4:abcdee", "li1ei2ed0:0:ee", "i007e", "d1:bi1e1:ai2ee", "i9223372036854775807e"),
        refused = text("i9223372036854775808e", "i92233720368547758070e", "ie", "i1-e", "2:a", "l", "d1:a"),
    ) { data ->
        val prefix = decode(data) ?: return@FuzzTarget false
        val exact = Bdecode.decodeExact(data)
        assertEquals(prefix.consumed, exact.consumed)
        val entry = Entry.from(prefix.node)
        val written = Bencode.encode(entry)
        val again = Bdecode.decodeExact(written)
        assertEquals(entry, Entry.from(again.node))
        assertTrue(again.isCanonical, "what we write is not in the form that the standard asks for: ${again.softErrors}")
        // One value has one form. So if nothing is wrong with the input, it is that form.
        if (prefix.isCanonical) assertContentEquals(data.copyOf(prefix.consumed), written)
        true
    }

    private fun decode(data: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult? =
        try { Bdecode.decodePrefix(data, limits) } catch (_: BdecodeException) { null }

    val torrent = FuzzTarget(
        "torrent",
        text(torrent(), folder(), v2Torrent()),
    ) { data ->
        val info = try {
            TorrentInfo.parse(data)
        } catch (_: TorrentException) {
            return@FuzzTarget false
        } catch (_: BdecodeException) {
            return@FuzzTarget false
        }
        assertTrue(info.infoHashV1 != null || info.infoHashV2 != null)
        for (file in info.files) assertNotNull(RelativePath.ofOrNull(file.path), "a path that is not safe: ${file.path}")
        assertEquals(info.totalSize, info.files.sumOf { it.size })
        val storage = info.storage
        for (piece in setOf(0, 1, info.numPieces / 2, info.numPieces - 1)) if (piece in 0 until info.numPieces) {
            assertTrue(storage.pieceSize(piece) in 1..info.pieceLength)
            assertTrue(piece in storage.pieceRangeForFile(storage.fileForPiece(piece)), "piece $piece is not in the file that it begins in")
            val begin = piece.toLong() * info.pieceLength
            val end = begin + storage.pieceSize(piece)
            val bytes = info.files.sumOf { (minOf(end, it.offset + it.size) - maxOf(begin, it.offset)).coerceAtLeast(0) }
            assertEquals(end - begin, bytes, "the files do not cover piece $piece once")
        }
        val link = MagnetUri.parseMagnetUri(MagnetUri.makeMagnetUri(info))
        assertEquals(info.infoHashV1, link.infoHashV1)
        assertEquals(info.infoHashV2, link.infoHashV2)
        true
    }

    /** One file of one block. Its root in the tree is all there is to say about it. */
    private fun v2Torrent(): String {
        val root = "r".repeat(32)
        return "d4:infod9:file treed1:ad0:d6:lengthi9e11:pieces root32:${root}eee12:meta versioni2e4:name1:a12:piece lengthi16384eee"
    }

    private val hash = "0123456789abcdef0123456789abcdef01234567"

    val magnet = FuzzTarget(
        "magnet",
        text(
            "magnet:?xt=urn:btih:$hash&dn=a%20b&tr=http%3A%2F%2Fa%2Fannounce&tr.1=udp://b:1&ws=http://c/&x.pe=1.2.3.4:5&so=0,2-4",
            "magnet:?xt=urn:btmh:1220$hash${hash.take(24)}&xt=urn:btih:${"A".repeat(32)}&dht=a:1&x.pe=[::1]:80",
        ),
    ) { data ->
        val uri = data.decodeToString()
        val result = MagnetUri.parseMagnetUriOrNull(uri)
        val link = result.link
        assertTrue((link == null) != (result.error == null), "either a link or an error")
        if (link != null) {
            assertTrue(link.hasV1 || link.hasV2, "a link to nothing")
            assertEquals(link.trackers.size, link.trackerTiers.size)
        }
        link != null
    }

    val resume = FuzzTarget(
        "resume",
        text(
            "d11:file-format22:libtorrent resume file12:file-versioni1e9:info-hash20:${"h".repeat(20)}4:name1:a6:pieces2:\u0001\u0000" +
                "9:save_path2:/a14:total_uploadedi5e8:trackersll8:http://aeee",
        ) + ofLibtorrent() + ResumeData.write(everything()),
    ) { data ->
        val snapshot = try { ResumeData.read(data) } catch (_: TorrentException) { return@FuzzTarget false }
        val node = Bdecode.decodePrefix(data, BdecodeLimits.RESUME).node
        fun number(key: String) = node.dictFindIntValue(key, 0).coerceAtLeast(0)
        fun seconds(key: String) = number(key).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val history = snapshot.history
        assertEquals(
            listOf("total_uploaded", "total_downloaded", "added_time", "completed_time", "last_download", "last_upload", "last_seen_complete").map(::number),
            listOf(
                history.totalUploaded, history.totalDownloaded, history.addedAt, history.completedAt, history.lastDownloadAt, history.lastUploadAt,
                history.lastSeenCompleteAt,
            ),
        )
        assertEquals(listOf("active_time", "finished_time", "seeding_time").map(::seconds), listOf(history.activeSeconds, history.finishedSeconds, history.seedingSeconds))
        assertEquals(node.dictFindStringValue("name"), snapshot.name)
        assertEquals(node.dictFindStringValue("save_path"), snapshot.savePath)
        val pieces = node.dictFindStringBytes("pieces")
        if (pieces != null && node.dictFindIntValue("file-version", 1) == 1L) assertEquals(pieces.map { it.toInt() and 1 != 0 }, List(snapshot.havePieces.size(), snapshot.havePieces::getBit))
        if (node.dictFindIntValue("snapshot_version", 0) > 0) {
            assertEquals(node.dictFindIntValue("paused", 0) != 0L, snapshot.isPaused)
            val tiers = node.dictFindList("trackers")
            val urls = if (!tiers.isValid) null else (0 until tiers.listSize()).map(tiers::listAt).filter { it.type == BdecodeNode.Type.LIST }
                .flatMap { tier -> (0 until tier.listSize()).map { tier.listStringValueAt(it) } }.filter { it.isNotEmpty() }
            assertEquals(urls, snapshot.trackers?.flatten())
        }
        // Whatever was in it, what we write from it says the same. What the torrent file says is written out.
        val torrent = snapshot.torrent
        val filled = snapshot.copy(trackers = snapshot.trackers ?: torrent?.trackers, webSeeds = snapshot.webSeeds ?: torrent?.webSeeds)
        assertEquals(filled, ResumeData.read(ResumeData.write(snapshot)))
        true
    }

    /** With the metadata in it, and a have map of the second version, which has eight pieces in a byte. */
    private fun ofLibtorrent(): ByteArray {
        val info = "d6:lengthi20000e4:name1:a12:piece lengthi16384e6:pieces40:${"x".repeat(40)}e".encodeToByteArray()
        return "d11:file-format22:libtorrent resume file12:file-versioni2e4:info".encodeToByteArray() + info + "9:info-hash20:".encodeToByteArray() +
            Hasher.hash(info).toByteArray() + "6:pausedi1e5:peers6:abcdef10:unfinishedld7:bitmask1:\u00015:piecei0eeee".encodeToByteArray()
    }

    /** No part of it is what it would be if it were left out, and no two numbers are the same. */
    private fun everything(): ResumeSnapshot {
        fun bits(vararg set: Int) = Bitfield(9).also { set.forEach(it::setBit) }
        return ResumeSnapshot(
            infoHashV1 = Sha1Hash.of(ByteArray(20) { 1 }), infoHashV2 = Sha256Hash.of(ByteArray(32) { 2 }), name = "name", savePath = "/path",
            trackers = listOf(listOf("http://a", "http://b"), listOf("udp://c:1")), webSeeds = listOf("http://d/"), dhtNodes = listOf(HostPort("e", 2)),
            peers = listOf(Endpoint.decodeV4(ByteArray(6) { 3 }, 0), Endpoint.decodeV6(ByteArray(18) { 4 }, 0)), bannedPeers = listOf(Endpoint.decodeV4(ByteArray(6) { 5 }, 0)),
            filePriorities = listOf(1, 0, 7), piecePriorities = List(9) { it % 8 }, havePieces = bits(0, 8), unfinishedPieces = mapOf(3 to Bitfield(8).also { it.setBit(1) }),
            renamedFiles = mapOf(1 to "other"), fileFingerprints = listOf("f", "g", "h"),
            options = TorrentRuntimeOptions(
                maxConnections = 6, maxUploads = 7, uploadLimit = 8, downloadLimit = 9, sequentialDownload = true, superSeeding = true, useDht = false,
                usePeerExchange = false, isAutoManaged = false, shareRatioLimit = 10, seedTimeLimitSeconds = 11,
            ),
            isPaused = true, history = TorrentHistory(12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23), completeSent = true, trackerKey = 24,
        )
    }

    val dht = FuzzTarget(
        "dht",
        text(
            "d1:ad2:id20:${"i".repeat(20)}6:target20:${"t".repeat(20)}e1:q9:find_node1:t2:aa1:y1:qe",
            "d1:ad2:id20:${"i".repeat(20)}9:info_hash20:${"t".repeat(20)}4:porti1e5:token2:xxe1:q13:announce_peer1:t2:aa1:y1:qe",
            "d1:rd2:id20:${"i".repeat(20)}5:nodes26:${"n".repeat(26)}5:token1:x6:valuesl6:abcdefee1:t2:aa1:y1:re",
            "d1:eli201e5:ohnoee1:t2:aa1:y1:ee",
            "d1:ad2:id20:${"i".repeat(20)}1:k32:${"k".repeat(32)}3:seqi1e3:sig64:${"s".repeat(64)}5:token1:x1:v1:ae1:q3:put1:t1:a1:y1:qe",
        ),
    ) { data ->
        val node = decode(data, BdecodeLimits.DATAGRAM)?.node ?: return@FuzzTarget false
        val message = DhtMessage.parse(node) ?: return@FuzzTarget false
        message.toString()
        assertContentEquals(node.dictFindStringBytes("t"), message.transactionId)
        val parts = node.dictFindDict(if (message is DhtMessage.Query) "a" else "r")
        fun bytes(key: String) = parts.dictFindStringBytes(key)
        when (message) {
            is DhtMessage.Query -> {
                assertContentEquals(bytes("id"), message.nodeId.toByteArray())
                assertEquals(node.dictFindIntValue("ro", 0) != 0L, message.readOnly)
                when (val args = message.args) {
                    is DhtMessage.Args.FindNode -> assertContentEquals(bytes("target"), args.target.toByteArray())
                    is DhtMessage.Args.GetPeers -> assertContentEquals(bytes("info_hash"), args.infoHash.toByteArray())
                    is DhtMessage.Args.AnnouncePeer -> {
                        assertContentEquals(bytes("info_hash"), args.infoHash.toByteArray())
                        assertContentEquals(bytes("token"), args.token)
                        assertEquals(parts.dictFindIntValue("port", -1), args.port.toLong())
                    }
                    is DhtMessage.Args.Get -> assertContentEquals(bytes("target"), args.target.toByteArray())
                    is DhtMessage.Args.Put -> assertContentEquals(bytes("token"), args.token)
                    is DhtMessage.Args.SampleInfohashes -> assertContentEquals(bytes("target"), args.target.toByteArray())
                    is DhtMessage.Args.Invalid, DhtMessage.Args.Ping -> {}
                }
            }
            is DhtMessage.Response -> {
                assertContentEquals(bytes("id"), message.nodeId.toByteArray())
                when (val reply = message.reply) {
                    is DhtMessage.Reply.Peers -> {
                        assertContentEquals(bytes("token"), reply.token)
                        val values = parts.dictFindList("values")
                        val texts = (0 until values.listSize()).map(values::listAt).filter { it.type == BdecodeNode.Type.STRING }.map { it.stringBytes() }
                        val whole = when {
                            texts.size == 1 && values.listSize() == 1 && texts[0].size != 18 -> texts[0].copyOf(texts[0].size / 6 * 6)
                            else -> texts.filter { it.size == 6 || it.size == 18 }.fold(ByteArray(0), ByteArray::plus)
                        }
                        assertContentEquals(whole, reply.values.map { bytesOf(it) }.fold(ByteArray(0), ByteArray::plus))
                    }
                    is DhtMessage.Reply.Samples -> {
                        val samples = bytes("samples")!!
                        assertContentEquals(samples.copyOf(samples.size / 20 * 20), reply.infoHashes.map { it.toByteArray() }.fold(ByteArray(0), ByteArray::plus))
                    }
                    is DhtMessage.Reply.Item -> assertContentEquals(bytes("token"), reply.token)
                    is DhtMessage.Reply.Nodes, DhtMessage.Reply.Pong -> {}
                }
            }
            is DhtMessage.ErrorMessage -> assertEquals(node.dictFindList("e").listAt(0).intValue(), message.code.toLong())
        }
        true
    }

    /** The address and then the port, as they are sent. */
    private fun bytesOf(peer: Endpoint) =
        peer.address.bytes + byteArrayOf((peer.port shr 8).toByte(), peer.port.toByte())

    val peerMessage = FuzzTarget(
        "peer-message",
        listOf(
            PeerMessage.Have(3), PeerMessage.Request(1, 32768, 16384), PeerMessage.Piece(1, 0, ByteArray(9)),
            PeerMessage.Bitfield(Bitfield(12).also { it.setBit(5) }), PeerMessage.HashRequest(ByteArray(32), 0, 0, 2, 1),
            PeerMessage.Hashes(ByteArray(32), 0, 0, 2, 0, List(2) { Sha256Hash.ZERO }.map { it.toByteArray() }),
            PeerMessage.Extended(1, ByteArray(4)), PeerMessage.HaveAll,
        ).map { it.encode().drop(4).toByteArray() },
    ) { data ->
        val message = try { PeerMessage.decode(data) } catch (_: MalformedMessageException) { return@FuzzTarget false }
        val written = message.encode()
        assertContentEquals(data, written.copyOfRange(4, written.size), "$message")
        if (data.isEmpty()) return@FuzzTarget message == PeerMessage.KeepAlive
        val numbers = ByteBuffer.wrap(data, 1, data.size - 1)
        fun check(vararg read: Int) = read.forEach { assertEquals(numbers.getInt(), it, "$message") }
        when (message) {
            is PeerMessage.Have -> check(message.piece)
            is PeerMessage.Request -> check(message.piece, message.begin, message.length)
            is PeerMessage.Cancel -> check(message.piece, message.begin, message.length)
            is PeerMessage.RejectRequest -> check(message.piece, message.begin, message.length)
            is PeerMessage.Piece -> check(message.piece, message.begin)
            is PeerMessage.Bitfield -> assertEquals(BooleanArray((data.size - 1) * 8) { data[1 + it / 8].toInt() shl it % 8 and 0x80 != 0 }.toList(), message.bitfield.let { b -> List(b.size(), b::getBit) })
            else -> {}
        }
        if (message is PeerMessage.Have || message is PeerMessage.Request || message is PeerMessage.Piece) assertTrue(data[1] >= 0, "a negative piece: $message")
        true
    }

    val extension = FuzzTarget(
        "extension",
        text(
            "d1:md11:ut_metadatai2e6:ut_pexi1ee13:metadata_sizei20000e1:pi6881e4:reqqi250e1:v1:a6:yourip4:abcde",
            "d8:msg_typei1e5:piecei0e10:total_sizei3eeabc",
            "d5:added12:abcdefghijkl7:added.f2:\u0001\u00026:added618:${"6".repeat(18)}8:added6.f1:\u00007:dropped6:abcdefe",
        ),
    ) { data ->
        val shake = ExtensionHandshake.parse(data).also { it.toString() }
        val metadata = UtMetadata.parse(data).also { it.toString() }
        val pex = UtPex.parse(data) ?: return@FuzzTarget shake != null || metadata != null
        assertEquals(pex, UtPex.parse(UtPex.encode(pex.added, pex.dropped, maxAdded = Int.MAX_VALUE)))
        true
    }

    /** Where the data begins that a header of gzip or zlib is around, or null if there is no such header. */
    private fun deflated(data: ByteArray): Int? {
        fun at(i: Int) = data[i].toInt() and 0xff
        if (data.size >= 10 && at(0) == 0x1f && at(1) == 0x8b && at(2) == 8 && at(3) < 0x20) {
            var at = 10
            if (at(3) and 4 != 0) at += 2 + if (at + 2 > data.size) data.size else at(at) + 256 * at(at + 1)
            for (text in listOf(8, 16)) if (at(3) and text != 0) {
                while (at < data.size && at(at) != 0) at++
                at++
            }
            if (at(3) and 2 != 0) at += 2
            return at.takeIf { it <= data.size }
        }
        return 2.takeIf { data.size >= 2 && at(0) and 0x8f == 8 && at(1) and 0x20 == 0 && (at(0) * 256 + at(1)) % 31 == 0 }
    }

    private fun gzipWithAllFields(): ByteArray {
        val plain = gzip(ByteArray(40) { 7 })
        return plain.copyOf(10).also { it[3] = 0x1f } + byteArrayOf(2, 0, 1, 1) + "name".encodeToByteArray() + 0 + "comment".encodeToByteArray() + 0 + byteArrayOf(9, 9) +
            plain.copyOfRange(10, plain.size)
    }

    /** A length that is not the complement of the one next to it, and three codes for distances with one bit each, of which nothing else is wrong. */
    private val brokenBlocks = listOf(
        byteArrayOf(1, 3, 0, 0, 0, 1, 2, 3),
        byteArrayOf(5, -62, -127, 0, 0, 0, 0, 0, 16, -1, -43, 32) + byteArrayOf(-115, -17, 2, -46, 1, 0, 0, 0),
    )

    val gzip = FuzzTarget(
        "gzip",
        listOf(
            gzip(ByteArray(0)), gzip(ByteArray(3000) { (it % 7).toByte() }), gzip(ByteArray(300) { (it * it).toByte() }), gzip(Random(1).nextBytes(500)), gzipWithAllFields(),
            ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(ByteArray(600)) } }.toByteArray(),
        ),
        refused = brokenBlocks.map { gzip(ByteArray(0)).copyOf(10) + it },
    ) { data ->
        val limit = 1 shl 20
        val ours = try { Gzip.decompress(data, limit) } catch (_: InflateException) { null }
        // Without a wrapper of its own zlib can be asked about the same data. It has to come to the same end.
        val begin = deflated(data)
        if (begin == null) {
            assertTrue(ours == null, "there is no header, and yet it was read")
            return@FuzzTarget false
        }
        val inflater = Inflater(true)
        val out = ByteArray(limit + 1)
        val theirs = try {
            inflater.setInput(data, begin, data.size - begin)
            var n = 0
            while (!inflater.finished() && n < out.size) {
                val more = inflater.inflate(out, n, out.size - n)
                if (more == 0 && !inflater.finished()) break // it ends early, or needs a dictionary
                n += more
            }
            if (inflater.finished() && n <= limit) out.copyOf(n) else null
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
        assertEquals(theirs == null, ours == null, "only one of them can read it")
        if (ours != null) assertContentEquals(theirs, ours)
        if (ours != null && ours.isNotEmpty()) assertContentEquals(ours, Gzip.decompress(data, ours.size))
        if (ours != null && ours.size > 1) assertFailsWith<InflateException>("a byte more than allowed") { Gzip.decompress(data, ours.size - 1) }
        ours != null
    }

    val texts = FuzzTarget("text", text("1.2.3.4", "2001:db8::1", "::ffff:1.2.3.4", "MZXW6===", "a%20b%zz", "a/b/../c", "con.txt", "fe80::1%eth0")) { data ->
        assertContentEquals(data, Base32.decodeOrNull(Base32.encode(data)))
        assertContentEquals(data.decodeToString().encodeToByteArray(), UrlEscape.unescape(UrlEscape.escape(data.decodeToString())).bytes)
        val text = data.decodeToString()
        Base32.decodeOrNull(text)
        UrlEscape.unescape(text)
        PeerAddress.parseOrNull(text)?.let { assertEquals(it, PeerAddress.parseOrNull(it.toString()), "$text reads as $it") }
        val path = RelativePath.ofOrNull(text) ?: return@FuzzTarget true
        val parts = "$path".split('/')
        assertTrue(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }, "not safe: $path")
        true
    }

    val handshake = FuzzTarget("handshake", listOf(Handshake.encode(Sha1Hash.of(ByteArray(20)), PeerId.of(ByteArray(20))))) { data ->
        val handshake = Handshake.decode(data) ?: return@FuzzTarget false
        assertContentEquals(data.copyOf(Handshake.LENGTH), handshake.encode())
        true
    }

    /** Every way a block can go, and pieces that are finished, with something picked in between. */
    private val pickerSeeds = listOf(
        ByteArray(64) { (it * 37).toByte() },
        byteArrayOf(0, 1, 3, 1, 4, 1, 5, 1, 6, 1, 7, 1),
        byteArrayOf(2, 0, 4, 0, 4, 64, 17, 9, 5, 5, 6, 5, 13, 10, 17, 0, 14, 0, 16, 1, 8, 1, 16, 0, 16, 2, 16, 3, 16, 4, 8, 2, 17, 31),
        byteArrayOf(0, 0, 0, 0, 0, 1, 0, 2, 9, 7, 9, 13, 4, 2, 17, 1, 17, 34, 9, 3, 4, 0, 4, 5, 4, 10, 17, 1, 10, 0, 17, 1, 11, 0, 8, 0),
        byteArrayOf(2, 0, 16, 1, 9, 1, 9, 6, 9, 5, 8, 1, 5, 0, 15, 0, 17, 0, 12, 0, 18, 5, 18, 5, 17, 3),
        byteArrayOf(2, 0, 16, 0, 8, 0, 16, 0, 9, 40, 9, 1, 9, 0, 8, 0, 9, 40, 16, 4, 8, 4),
    )

    /** Each pair of bytes is something that happens to a picker, which has to do what [PickerModel] does. */
    val picker = FuzzTarget("picker", pickerSeeds) { data ->
        val model = PickerModel()
        for (i in 0 until data.size / 2) if (model.does(data[2 * i].toInt() and 0xff, data[2 * i + 1].toInt() and 0xff)) model.check()
        true
    }

    /** Each four bytes set the number of a setting and its value, or take it out again. */
    val settings = FuzzTarget("settings", listOf(byteArrayOf(0, 0, 0, 65, 64, 1, 1, 0, -128, 3, 1, 1, 64, 1, 0, 0), ByteArray(80) { (it * 53).toByte() })) { data ->
        val pack = SettingsPack()
        val set = TreeMap<Int, Any>()
        for (i in 0 until data.size / 4) {
            fun at(n: Int) = data[4 * i + n].toInt() and 0xff
            val name = at(0) * 256 + at(1)
            val value: Any? = when {
                at(2) == 0 -> null
                SettingType.isString(name) -> "${Char(at(2))}=${Char(at(3))}".also { pack.setString(name, it) }
                SettingType.isInt(name) -> (at(2) shl 24 or at(3)).also { pack.setInt(name, it) }
                SettingType.isBool(name) -> (at(3) and 1 == 1).also { pack.setBool(name, it) }
                else -> null.also { pack.setInt(name, at(3)) }
            }
            if (value != null) set[name] = value else if (at(2) == 0) { pack.clear(name); set.remove(name) }
        }
        fun all(from: SettingsPack) = buildList { from.forEach { name, value -> add(name to value) } }
        assertEquals(set.toList(), all(pack))
        assertEquals(set.size, pack.size)
        // An app keeps the names and values. Whatever has a name comes back from them.
        val again = SettingsPack()
        val named = set.filterKeys { SettingsPack.nameForSetting(it).isNotEmpty() }
        for ((number, value) in named) {
            assertTrue(pack.hasVal(number))
            val name = SettingsPack.settingByName(SettingsPack.nameForSetting(number))
            assertEquals(number, name)
            when (value) {
                is String -> again.setString(name, pack.getString(number))
                is Int -> again.setInt(name, pack.getInt(number))
                is Boolean -> again.setBool(name, pack.getBool(number))
            }
        }
        assertEquals(named.toList(), all(again))
        true
    }

    val all: List<FuzzTarget> = listOf(bdecode, torrent, magnet, resume, dht, peerMessage, extension, gzip, texts, handshake, picker, settings)
}
