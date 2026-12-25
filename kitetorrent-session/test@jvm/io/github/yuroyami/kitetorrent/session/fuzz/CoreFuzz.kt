package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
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
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.PiecePicker
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.MalformedMessageException
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.RelativePath
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import io.github.yuroyami.kitetorrent.util.Base32
import io.github.yuroyami.kitetorrent.util.UrlEscape
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

object CoreFuzz {
    private fun text(vararg s: String) = s.map { it.encodeToByteArray() }

    private fun torrent(extra: String = "") =
        "d8:announce9:udp://a:14:infod${extra}6:lengthi20000e4:name1:a12:piece lengthi16384e6:pieces40:${"x".repeat(40)}ee"

    private fun gzip(data: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }.toByteArray()

    val bdecode = FuzzTarget("bdecode", text("i-7e", "d1:a1:b2:cdli1eee", "d1:ali0e4:abcdee", "li1ei2ed0:0:ee", "i007e", "d1:bi1e1:ai2ee")) { data ->
        val prefix = decode(data) ?: return@FuzzTarget
        val exact = Bdecode.decodeExact(data)
        assertEquals(prefix.consumed, exact.consumed)
        val entry = Entry.from(prefix.node)
        val written = Bencode.encode(entry)
        val again = Bdecode.decodeExact(written)
        assertEquals(entry, Entry.from(again.node))
        assertTrue(again.isCanonical, "what we write is not in the form that the standard asks for: ${again.softErrors}")
        // One value has one form. So if nothing is wrong with the input, it is that form.
        if (prefix.isCanonical) assertContentEquals(data.copyOf(prefix.consumed), written)
    }

    private fun decode(data: ByteArray, limits: BdecodeLimits = BdecodeLimits()): BdecodeResult? =
        try { Bdecode.decodePrefix(data, limits) } catch (_: BdecodeException) { null }

    val torrent = FuzzTarget(
        "torrent",
        text(torrent(), torrent("5:filesld6:lengthi3e4:pathl1:beed4:attr1:p6:lengthi4e4:pathl4:.pad1:4eee"), v2Torrent()),
    ) { data ->
        val info = try {
            TorrentInfo.parse(data)
        } catch (_: TorrentException) {
            return@FuzzTarget
        } catch (_: BdecodeException) {
            return@FuzzTarget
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
    }

    val resume = FuzzTarget(
        "resume",
        text(
            "d11:file-format22:libtorrent resume file12:file-versioni1e9:info-hash20:${"h".repeat(20)}4:name1:a6:pieces2:\u0001\u0000" +
                "9:save_path2:/a14:total_uploadedi5e8:trackersll8:http://aeee",
            "d11:file-format22:libtorrent resume file12:file-versioni2e4:infod6:lengthi20000e4:name1:a12:piece lengthi16384e6:pieces40:${"x".repeat(40)}e" +
                "6:pausedi1e5:peers6:abcdef10:unfinishedld7:bitmask1:\u00015:piecei0eeee",
        ),
    ) { data ->
        val snapshot = try { ResumeData.read(data) } catch (_: TorrentException) { return@FuzzTarget }
        // Whatever was in it, what we write from it says the same.
        val written = ResumeData.write(snapshot)
        assertContentEquals(written, ResumeData.write(ResumeData.read(written)))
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
        val node = decode(data, BdecodeLimits.DATAGRAM)?.node ?: return@FuzzTarget
        DhtMessage.parse(node).toString()
    }

    val peerMessage = FuzzTarget(
        "peer-message",
        listOf(
            PeerMessage.Have(3), PeerMessage.Request(1, 16384, 16384), PeerMessage.Piece(1, 0, ByteArray(9)),
            PeerMessage.Bitfield(Bitfield(12).also { it.setBit(5) }), PeerMessage.HashRequest(ByteArray(32), 0, 0, 2, 1),
            PeerMessage.Hashes(ByteArray(32), 0, 0, 2, 0, List(2) { Sha256Hash.ZERO }.map { it.toByteArray() }),
            PeerMessage.Extended(1, ByteArray(4)), PeerMessage.HaveAll,
        ).map { it.encode().drop(4).toByteArray() },
    ) { data ->
        val message = try { PeerMessage.decode(data) } catch (_: MalformedMessageException) { return@FuzzTarget }
        // The spare bits of a bitfield may be anything, and come back as zero.
        if (message !is PeerMessage.Bitfield) {
            val written = message.encode()
            assertContentEquals(data, written.copyOfRange(4, written.size), "$message")
        }
    }

    val extension = FuzzTarget(
        "extension",
        text(
            "d1:md11:ut_metadatai2e6:ut_pexi1ee13:metadata_sizei20000e1:pi6881e4:reqqi250e1:v1:a6:yourip4:abcde",
            "d8:msg_typei1e5:piecei0e10:total_sizei3eeabc",
            "d5:added12:abcdefghijkl7:added.f2:\u0001\u00026:added618:${"6".repeat(18)}8:added6.f1:\u00007:dropped6:abcdefe",
        ),
    ) { data ->
        ExtensionHandshake.parse(data).toString()
        UtMetadata.parse(data).toString()
        val pex = UtPex.parse(data) ?: return@FuzzTarget
        assertEquals(pex, UtPex.parse(UtPex.encode(pex.added, pex.dropped, maxAdded = Int.MAX_VALUE)))
    }

    val gzip = FuzzTarget("gzip", listOf(gzip(ByteArray(0)), gzip(ByteArray(3000) { (it % 7).toByte() }), gzip(ByteArray(300) { (it * it).toByte() }))) { data ->
        val limit = 1 shl 20
        val ours = try { Gzip.decompress(data, limit) } catch (_: InflateException) { null }
        // Without a wrapper of its own zlib can be asked about the same data. It has to come to the same end.
        if (data.size < 10 || data[0] != 0x1f.toByte() || data[1] != 0x8b.toByte() || data[2].toInt() != 8 || data[3].toInt() != 0) return@FuzzTarget
        val inflater = Inflater(true)
        val out = ByteArray(limit + 1)
        val theirs = try {
            inflater.setInput(data, 10, data.size - 10)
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
    }

    val texts = FuzzTarget("text", text("1.2.3.4", "2001:db8::1", "::ffff:1.2.3.4", "MZXW6===", "a%20b%zz", "a/b/../c", "con.txt", "fe80::1%eth0")) { data ->
        assertContentEquals(data, Base32.decodeOrNull(Base32.encode(data)))
        assertContentEquals(data.decodeToString().encodeToByteArray(), UrlEscape.unescape(UrlEscape.escape(data.decodeToString())).bytes)
        val text = data.decodeToString()
        Base32.decodeOrNull(text)
        UrlEscape.unescape(text)
        PeerAddress.parseOrNull(text)?.let { assertEquals(it, PeerAddress.parseOrNull(it.toString()), "$text reads as $it") }
        val path = RelativePath.ofOrNull(text) ?: return@FuzzTarget
        val parts = "$path".split('/')
        assertTrue(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it }, "not safe: $path")
    }

    val handshake = FuzzTarget("handshake", listOf(Handshake.encode(Sha1Hash.of(ByteArray(20)), PeerId.of(ByteArray(20))))) { data ->
        val handshake = Handshake.decode(data) ?: return@FuzzTarget
        assertContentEquals(data.copyOf(Handshake.LENGTH), handshake.encode())
    }

    /** Each pair of bytes is something that happens to a picker. The counts next to it are worked out the simple way. */
    val picker = FuzzTarget("picker", listOf(ByteArray(64) { (it * 37).toByte() }, byteArrayOf(0, 1, 3, 1, 4, 1, 5, 1, 6, 1, 7, 1))) { data ->
        val pieces = 5
        val blocks = 3
        val picker = PiecePicker(pieces, blocks)
        val available = IntArray(pieces)
        val have = BooleanArray(pieces)
        var seeds = 0
        for (i in 0 until data.size / 2) {
            val number = data[2 * i + 1].toInt() and 0xff
            val piece = number % pieces
            val block = PieceBlock(piece, number / pieces % blocks)
            val peer = "peer ${number / 64}"
            when (data[2 * i].toInt() and 0xff) {
                0 -> { picker.incRefcount(piece); available[piece]++ }
                1 -> if (available[piece] > 0) { picker.decRefcount(piece); available[piece]-- }
                2 -> { picker.incRefcountAll(); seeds++ }
                3 -> if (seeds > 0) { picker.decRefcountAll(); seeds-- }
                4 -> if (!have[piece]) picker.markAsDownloading(block, peer)
                5 -> if (!have[piece] && picker.isRequested(block)) picker.markAsWriting(block, peer)
                6 -> if (!have[piece] && picker.isDownloaded(block)) picker.markAsFinished(block, peer)
                7 -> if (!have[piece] && (0 until blocks).all { picker.isFinished(PieceBlock(piece, it)) }) {
                    picker.piecePassed(piece)
                    have[piece] = true
                }
                8 -> if (have[piece]) { picker.weDontHave(piece); have[piece] = false }
                9 -> picker.setPiecePriority(piece, number % 8)
                10 -> picker.clearPeer(peer)
                11 -> if (!have[piece]) picker.abortDownload(block, peer)
                12 -> if (!have[piece] && picker.isRequested(block)) picker.markAsCanceled(block)
                else -> continue
            }
            assertContentEquals(IntArray(pieces) { available[it] + seeds }, picker.availability())
            assertContentEquals(have.toList(), (0 until pieces).map(picker::havePiece))
            assertEquals(have.count { it }, picker.numHave())
            assertEquals((0 until pieces).count { have[it] || picker.piecePriority(it) == 0 }, pieces - picker.numWantLeft())
            assertTrue(picker.isFinished() == (0 until pieces).all { have[it] || picker.piecePriority(it) == 0 })
        }
    }

    val all: List<FuzzTarget> = listOf(bdecode, torrent, magnet, resume, dht, peerMessage, extension, gzip, texts, handshake, picker)
}
