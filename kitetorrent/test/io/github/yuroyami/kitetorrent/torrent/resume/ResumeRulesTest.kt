package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Resume data can be damaged or made up. What cannot belong to the torrent is refused, both ways. */
class ResumeRulesTest {
    private val block = FileStorage.DEFAULT_BLOCK_SIZE

    private fun torrent(format: TorrentFormat): ByteArray {
        // pieces of 10 blocks do not exist in v2, so take 16
        val creator = CreateTorrent.Builder("t", 16 * block).addFile("a", 33L * block + 1).addFile("b", 5).build(format)
        val storage = creator.files()
        if (format.hasV1) for (i in 0 until creator.numPieces()) creator.setHash(i, Sha1Hash.of(ByteArray(20) { (i + 1).toByte() }))
        if (format.hasV2) storage.files.forEachIndexed { i, file ->
            if (!file.isPadFile) creator.setFileV2Leaves(i, List(FileStorage.blocksIn(file.size).toInt()) { n -> Sha256Hash.of(ByteArray(32) { (n + i + 1).toByte() }) })
        }
        return creator.generateBuffer()
    }

    private val v1 = TorrentInfo.parse(torrent(TorrentFormat.V1))
    private val params = AddTorrentParams(ti = v1, infoSection = v1.infoBytes, infoHashV1 = v1.infoHashV1)
    private val withoutInfo = AddTorrentParams(infoHashV1 = v1.infoHashV1)

    /** The resume data of [from] with [value] at [key]. */
    private fun edited(key: String, value: Entry, from: AddTorrentParams = params): ByteArray =
        Bencode.encode(ResumeData.writeEntry(from).also { it.dict()[key] = value })

    private fun list(vararg items: Entry) = Entry.ListEntry(items.toMutableList())
    private fun dict(vararg items: Pair<String, Entry>) = Entry.dict().also { d -> for ((k, v) in items) d.dict()[k] = v }

    private fun assertRefused(key: String, value: Entry, from: AddTorrentParams = params) {
        val e = assertFailsWith<TorrentException>("$key $value") { ResumeData.read(edited(key, value, from)) }
        assertEquals(LibtorrentError.PARSE_FAILED, e.error)
    }

    @Test
    fun a_rename_with_a_huge_index_does_not_make_a_huge_list() {
        for (index in listOf(-1, Int.MAX_VALUE, Int.MIN_VALUE)) {
            for (from in listOf(params, withoutInfo)) assertFailsWith<IllegalArgumentException> { ResumeData.write(from.copy(renamedFiles = mapOf(index to "x"))) }
        }
        assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(renamedFiles = mapOf(2 to "x"))) }
        assertEquals(mapOf(1 to "x/y"), ResumeData.read(ResumeData.write(params.copy(renamedFiles = mapOf(1 to "x/y")))).renamedFiles)
        assertRefused("mapped_files", list(Entry.of(""), Entry.of(""), Entry.of("x")))
    }

    @Test
    fun a_rename_cannot_lead_out_of_the_directory() {
        for (name in listOf("../outside", "a/../../b", "/etc/x", "a\\b", "C:x", "C:/x", "\\\\host\\x", "a//b", "a/", ".", "a\u0000", "NUL", "a/com1.txt", "x.")) {
            for (from in listOf(params, withoutInfo)) {
                assertRefused("mapped_files", list(Entry.of(name)), from)
                assertFailsWith<IllegalArgumentException>(name) { ResumeData.write(from.copy(renamedFiles = mapOf(0 to name))) }
            }
        }
    }

    @Test
    fun piece_maps_have_to_be_as_long_as_the_torrent() {
        assertEquals(3, v1.numPieces)
        for (size in listOf(1, 2, 4, 1000)) {
            assertRefused("pieces", Entry.of(ByteArray(size)))
            assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(havePieces = Bitfield(size))) }
            assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(verifiedPieces = Bitfield(size))) }
            if (size > 1) assertRefused("verified", Entry.of(ByteArray(size)))
        }
        assertRefused("pieces", Entry.of(ByteArray(FileStorage.MAX_PIECES + 1)), withoutInfo)
        assertEquals(3, ResumeData.read(edited("pieces", Entry.of(ByteArray(3) { 3 }))).havePieces.count())
        assertEquals(0, ResumeData.read(edited("pieces", Entry.of(ByteArray(0)))).havePieces.size())
        // in version 2 it is one bit for each piece, and what the last byte has more of means nothing
        val packed = ResumeData.writeEntry(params).also { it.dict()["file-version"] = Entry.of(2L); it.dict()["pieces"] = Entry.of(byteArrayOf(-1)) }
        ResumeData.read(Bencode.encode(packed)).havePieces.let { assertEquals(3 to 3, it.size() to it.count()) }
        packed.dict()["pieces"] = Entry.of(byteArrayOf(-1, 0))
        assertFailsWith<TorrentException> { ResumeData.read(Bencode.encode(packed)) }
    }

    @Test
    fun unfinished_pieces_have_to_be_there_and_have_the_right_blocks() {
        fun unfinished(piece: Long, bytes: Int) = list(dict("piece" to Entry.of(piece), "bitmask" to Entry.of(ByteArray(bytes) { -1 })))
        for (piece in listOf(-1L, 3L, Int.MAX_VALUE.toLong(), 1L shl 32, Long.MAX_VALUE)) assertRefused("unfinished", unfinished(piece, 2))
        for (bytes in listOf(1, 3, 100)) assertRefused("unfinished", unfinished(0, bytes))
        assertRefused("unfinished", unfinished(2, 3)) // the last piece has two blocks
        assertRefused("unfinished", unfinished(1L shl 32, 2), withoutInfo)
        assertRefused("unfinished", unfinished(0, 1025), withoutInfo)
        assertEquals(16, ResumeData.read(edited("unfinished", unfinished(1, 2))).unfinishedPieces.getValue(1).size())
        // libtorrent writes as many bits for the last piece as for any other
        for (bytes in 1..2) assertEquals(Bitfield(2, true), ResumeData.read(edited("unfinished", unfinished(2, bytes))).unfinishedPieces.getValue(2))
        assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(unfinishedPieces = mapOf(3 to Bitfield(2)))) }
        assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(unfinishedPieces = mapOf(0 to Bitfield(2)))) }
    }

    @Test
    fun numbers_do_not_wrap() {
        val edges = listOf(Long.MAX_VALUE, -Long.MAX_VALUE, 1L shl 31, (1L shl 32) + 5, -(1L shl 31) - 1, -(1L shl 32) + 5)
        for (n in edges) {
            val most = if (n > 0) Int.MAX_VALUE else 0
            fun read(key: String) = ResumeData.read(edited(key, Entry.of(n)))
            assertEquals(most, read("active_time").activeTime)
            assertEquals(most, read("finished_time").finishedTime)
            assertEquals(most, read("seeding_time").seedingTime)
            val limit = if (n > 0) Int.MAX_VALUE else -1
            assertEquals(limit, read("max_uploads").maxUploads)
            assertEquals(limit, read("max_connections").maxConnections)
            assertEquals(limit, read("upload_rate_limit").uploadLimit)
            assertEquals(limit, read("download_rate_limit").downloadLimit)
            assertEquals(limit, read("num_complete").numComplete)
            assertEquals(limit, read("num_incomplete").numIncomplete)
            assertEquals(limit, read("num_downloaded").numDownloaded)
            assertEquals(0, read("tracker_key").trackerKey)
            for (total in listOf(read("total_uploaded").totalUploaded, read("total_downloaded").totalDownloaded, read("added_time").addedTime)) {
                assertEquals(n.coerceAtLeast(0), total)
            }
            val priority = if (n > 0) 7 else 0
            assertEquals(listOf(priority), ResumeData.read(edited("file_priority", list(Entry.of(n)))).filePriorities)
        }
        assertEquals(-5, ResumeData.read(edited("tracker_key", Entry.of(-5L))).trackerKey)
    }

    @Test
    fun priorities_and_ports_have_limits() {
        assertRefused("file_priority", list(Entry.of(1L), Entry.of(1L), Entry.of(1L)))
        assertRefused("piece_priority", Entry.of(ByteArray(4)))
        assertRefused("file_fingerprints", list(Entry.of("x")))
        for (p in listOf(-1, 8, 260)) {
            assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(filePriorities = listOf(p))) }
            assertFailsWith<IllegalArgumentException> { ResumeData.write(params.copy(piecePriorities = listOf(p))) }
        }
        for (port in listOf(-1, 65_536, Int.MAX_VALUE)) assertFailsWith<IllegalArgumentException> { Endpoint(PeerAddress.parseOrNull("1.2.3.4")!!, port) }
        val nodes = listOf(0L, 65_536L, 65_535L, 1L, -1L, (1L shl 32) + 80).map { list(Entry.of("h"), Entry.of(it)) }
        assertEquals(listOf("h" to 65_535, "h" to 1), ResumeData.read(edited("nodes", list(*nodes.toTypedArray()))).dhtNodes)
    }

    @Test
    fun the_piece_hashes_of_a_magnet_are_kept() {
        for (format in listOf(TorrentFormat.V2, TorrentFormat.HYBRID)) {
            val full = TorrentInfo.parse(torrent(format))
            val bare = TorrentInfo.fromInfoDict(full.infoBytes)
            fun saved(ti: TorrentInfo) = AddTorrentParams(ti = ti, infoSection = ti.infoBytes, infoHashV2 = ti.infoHashV2)
            assertFalse(ResumeData.read(ResumeData.write(saved(bare))).ti!!.hasPieceLayers)

            val layer = assertNotNull(full.pieceLayer(0))
            val complete = bare.withPieceLayers(mapOf(0 to layer))
            assertFalse(bare.hasPieceLayers)
            assertTrue(complete.hasPieceLayers)
            val back = ResumeData.read(ResumeData.write(saved(complete))).ti!!
            assertEquals(layer, back.pieceLayer(0))
            assertEquals(List(full.numPieces, full::pieceHashV2), List(back.numPieces, back::pieceHashV2))

            assertFailsWith<IllegalArgumentException> { bare.withPieceLayers(mapOf(0 to layer.reversed())) }
            assertFailsWith<IllegalArgumentException> { bare.withPieceLayers(mapOf(0 to layer.drop(1))) }
            assertFailsWith<IllegalArgumentException> { bare.withPieceLayers(mapOf(1 to layer)) }
            val changed = ResumeData.writeEntry(saved(complete))
            val key = BencodeKey.of(full.files[0].piecesRoot!!.toByteArray())
            changed.dict()["piece layers"] = Entry.dict().also { it.dict()[key] = Entry.of(ByteArray(96)) }
            assertFailsWith<TorrentException> { ResumeData.read(Bencode.encode(changed)) }
        }
    }

    @Test
    fun whatever_bytes_change_reading_ends_well() {
        val hybrid = TorrentInfo.parse(torrent(TorrentFormat.HYBRID))
        val good = ResumeData.write(
            AddTorrentParams(
                ti = hybrid, infoSection = hybrid.infoBytes, havePieces = Bitfield(hybrid.numPieces, true), filePriorities = List(hybrid.numFiles) { 4 },
                renamedFiles = mapOf(0 to "z"), unfinishedPieces = mapOf(1 to Bitfield(16, true)), peers = listOf(Endpoint(PeerAddress.parseOrNull("::1")!!, 1)),
            ),
        )
        val random = Random(4)
        repeat(400) {
            val bytes = good.copyOf()
            repeat(1 + random.nextInt(3)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
            try {
                val back = ResumeData.read(if (it % 4 == 0) bytes.copyOf(random.nextInt(bytes.size)) else bytes)
                ResumeData.read(ResumeData.write(back)) // what was let in can also be saved again
            } catch (_: TorrentException) {
            } catch (_: BdecodeException) {
            }
        }
        assertNotNull(Bdecode.decode(good))
    }
}
