package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A torrent that parses is consistent, and one that is not says why. */
class MetainfoRulesTest {
    private val block = FileStorage.DEFAULT_BLOCK_SIZE

    private fun refused(error: LibtorrentError, what: String = "", bytes: () -> ByteArray) {
        val e = assertFailsWith<TorrentException>(what) { TorrentInfo.parse(bytes()) }
        assertEquals(error, e.error, "$what: ${e.message}")
    }

    /** A torrent file around [info]. */
    private fun torrent(info: Entry.Dict, layers: Entry? = null): ByteArray {
        val root = Entry.dict()
        root["info"] = info
        if (layers != null) root["piece layers"] = layers
        return Bencode.encode(root)
    }

    private fun v1Info(length: Long? = null, sizes: List<Long>? = null, pieceLength: Long? = 16384, pieces: Int? = 1): Entry.Dict {
        val info = Entry.dict()
        info["name"] = Entry.of("x")
        pieceLength?.let { info["piece length"] = Entry.of(it) }
        length?.let { info["length"] = Entry.of(it) }
        sizes?.let {
            info["files"] = Entry.ListEntry(it.mapIndexedTo(ArrayList<Entry>()) { i, size ->
                Entry.dict().also { file ->
                    file["length"] = Entry.of(size)
                    file["path"] = Entry.ListEntry(arrayListOf(Entry.of("f$i")))
                }
            })
        }
        pieces?.let { info["pieces"] = Entry.of(ByteArray(it * 20)) }
        return info
    }

    // ---- v1 geometry ------------------------------------------------------------

    @Test
    fun piece_lengths_that_cannot_be_are_refused() {
        for (length in listOf(null, 0L, -1L, 128L * 1024 * 1024 + 1, Int.MAX_VALUE.toLong(), (1L shl 32) + 16384, Long.MAX_VALUE, -Long.MAX_VALUE)) {
            refused(LibtorrentError.TORRENT_MISSING_PIECE_LENGTH, "$length") { torrent(v1Info(length = 4, pieceLength = length)) }
        }
        for (length in listOf(4L, 5L, 128L * 1024 * 1024)) assertEquals(1, TorrentInfo.parse(torrent(v1Info(length = 4, pieceLength = length))).numPieces)
    }

    @Test
    fun sizes_that_cannot_be_are_refused() {
        val limit = 0x200000L * 16384
        for (length in listOf(0L, -1L, -Long.MAX_VALUE)) {
            refused(LibtorrentError.TORRENT_INVALID_LENGTH, "$length") { torrent(v1Info(length = length)) }
        }
        for (length in listOf(limit + 1, Int.MAX_VALUE * 16384L, 1L shl 60, Long.MAX_VALUE)) {
            refused(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT, "$length") { torrent(v1Info(length = length)) }
        }
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { torrent(v1Info(sizes = listOf(4, -1, 4))) }
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { torrent(v1Info(sizes = listOf(0, 0))) }
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { torrent(v1Info(sizes = emptyList())) }
        // together they are more than a Long, or wrap around to something small
        refused(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT) { torrent(v1Info(sizes = listOf(Long.MAX_VALUE, Long.MAX_VALUE, 6))) }
        refused(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT) { torrent(v1Info(sizes = listOf(limit, 1))) }
        assertEquals(listOf(0L, 4L, 4L), TorrentInfo.parse(torrent(v1Info(sizes = listOf(4, 0, 4)))).files.map { it.offset })
    }

    @Test
    fun there_is_a_hash_for_every_piece() {
        refused(LibtorrentError.TORRENT_MISSING_PIECES) { torrent(v1Info(length = 4, pieces = null)) }
        for (pieces in listOf(0, 63, 65)) refused(LibtorrentError.TORRENT_INVALID_HASHES, "$pieces") { torrent(v1Info(length = 1 shl 20, pieces = pieces)) }
        refused(LibtorrentError.TORRENT_INVALID_HASHES) { torrent(v1Info(length = 4).also { it["pieces"] = Entry.of(ByteArray(21)) }) }
        assertNotNull(TorrentInfo.parse(torrent(v1Info(length = 1 shl 20, pieces = 64))).pieceHashV1(63))
    }

    private fun v1Info(length: Int, pieces: Int?): Entry.Dict = v1Info(length = length.toLong(), pieces = pieces)

    @Test
    fun a_torrent_without_files_is_none() {
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { torrent(v1Info(pieces = null)) }
        refused(LibtorrentError.TORRENT_IS_NO_DICT) { Bencode.encode(Entry.list()) }
        refused(LibtorrentError.TORRENT_MISSING_INFO) { Bencode.encode(Entry.dict()) }
        refused(LibtorrentError.TORRENT_INFO_NO_DICT) { Bencode.encode(Entry.dict().also { it["info"] = Entry.of("x") }) }
        assertFailsWith<BdecodeException> { TorrentInfo.parse(ByteArray(0)) }
    }

    @Test
    fun two_files_cannot_have_one_name() {
        val info = v1Info(sizes = listOf(1, 1))
        val files = (info["files"] as Entry.ListEntry).items
        (files[1] as Entry.Dict)["path"] = Entry.ListEntry(arrayListOf(Entry.of("f0")))
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { torrent(info) }
        // but there are torrents with many pad files of one name, and with some that have none
        for (file in files) (file as Entry.Dict)["attr"] = Entry.of("p")
        files += Entry.dict().also { it["length"] = Entry.of(4L); it["path"] = Entry.ListEntry(arrayListOf(Entry.of("f0"))) }
        (files[0] as Entry.Dict).map.remove(BencodeKey.of("path"))
        assertEquals(listOf(true, true, false), TorrentInfo.parse(torrent(info)).files.map { it.isPadFile })
    }

    /** A v1 torrent of files with these names, each with its parts. */
    private fun named(name: Entry, paths: List<List<Entry>>): ByteArray {
        val info = Entry.dict()
        info["name"] = name
        info["piece length"] = Entry.of(16384L)
        info["pieces"] = Entry.of(ByteArray(20 * ((paths.size * 4 + 16383) / 16384)))
        info["files"] = Entry.ListEntry(paths.mapTo(ArrayList()) { path ->
            Entry.dict().also { it["length"] = Entry.of(4L); it["path"] = Entry.ListEntry(ArrayList(path)) }
        })
        return torrent(info)
    }

    private fun paths(vararg paths: String) = named(Entry.of("t"), paths.map { path -> path.split('/').map { Entry.of(it) } })

    @Test
    fun a_file_cannot_be_a_directory_as_well() {
        for (order in listOf(listOf("a", "a/b"), listOf("a/b/c", "x", "a/b"), listOf("a.b", "a/c", "a b", "a"))) {
            refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "$order") { paths(*order.toTypedArray()) }
        }
        val fine = listOf("a/b", "ab", "a.b", "b/a", "a b/c", "a/c/d", "a/cc")
        assertEquals(fine.map { "t/$it" }, TorrentInfo.parse(paths(*fine.toTypedArray())).files.map { it.path })
    }

    @Test
    fun long_names_cannot_use_up_the_memory() {
        val many = List(3_000) { listOf(Entry.of("f$it")) }
        refused(LibtorrentError.TORRENT_INVALID_NAME) { named(Entry.of("n".repeat(100_000)), many) }
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { named(Entry.of("t"), listOf(List(3_000) { Entry.of("d") })) }
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) {
            changed(v2()) { root ->
                var tree = root.info().dict("file tree")["a"]
                repeat(50) { tree = Entry.dict().also { it["d".repeat(100)] = tree } }
                root.info().dict("file tree")["a"] = tree
            }
        }
        // the pad files, which only we add, have a longer path than the others
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { changed(v2()) { it.info()["name"] = Entry.of("n".repeat(4_090)) } }
        assertEquals(3, TorrentInfo.parse(changed(v2()) { it.info()["name"] = Entry.of("n".repeat(4_085)) }).numFiles)
        // each of them is short enough, and all together are not
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { named(Entry.of("n".repeat(4_000)), List(13_000) { listOf(Entry.of("$it")) }) }
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "both parts are fine, but not together") {
            named(Entry.of("n".repeat(3_000)), listOf(listOf(Entry.of("f".repeat(2_000)))))
        }
        // One long directory for many files, which v2 has only once.
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) {
            changed(v2()) { root ->
                val file = root.info().dict("file tree")["a"]
                root.info().dict("file tree")["d".repeat(4_000)] = Entry.dict().also { for (i in 0 until 13_000) it["$i"] = file }
            }
        }
    }

    @Test
    fun names_in_an_unknown_encoding_stay_different() {
        fun old(vararg bytes: Int) = Entry.of(ByteArray(bytes.size) { bytes[it].toByte() })
        val torrent = TorrentInfo.parse(named(old(0xcf, 0xe5), listOf(listOf(old(0xe0, 0xe1)), listOf(old(0xe2, 0xe3)), listOf(Entry.of("é")))))
        assertEquals("Ïå", torrent.name)
        assertEquals(listOf("Ïå/àá", "Ïå/âã", "Ïå/é"), torrent.files.map { it.path })
    }

    @Test
    fun one_root_belongs_to_one_size() {
        refused(LibtorrentError.TORRENT_INCONSISTENT_FILES) {
            changed(v2()) { root ->
                val tree = root.info().dict("file tree")
                tree.dict("b").dict("")["pieces root"] = tree.dict("a").dict("")["pieces root"]
            }
        }
    }

    @Test
    fun ports_of_dht_nodes_that_cannot_be_are_left_out() {
        val root = Entry.dict()
        root["info"] = v1Info(length = 4L)
        root["nodes"] = Entry.ListEntry(listOf(0L, 1L, 65535L, 65536L, -1L, (1L shl 32) + 5).mapTo(ArrayList<Entry>()) { Entry.ListEntry(arrayListOf(Entry.of("h"), Entry.of(it))) })
        assertEquals(listOf(HostPort("h", 1), HostPort("h", 65535)), TorrentInfo.parse(Bencode.encode(root)).dhtNodes)
    }

    @Test
    fun a_storage_that_does_not_fit_cannot_be_built() {
        fun file(size: Long, offset: Long) = FileEntry("t/f", size, offset)
        assertFailsWith<IllegalArgumentException> { file(-1, 0) }
        assertFailsWith<IllegalArgumentException> { file(1, -1) }
        assertFailsWith<IllegalArgumentException> { file(1, Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { FileStorage.of("t", 0, listOf(file(1, 0))) }
        assertFailsWith<IllegalArgumentException> { FileStorage.of("t", FileStorage.MAX_PIECE_LENGTH + 1, listOf(file(1, 0))) }
        assertFailsWith<IllegalArgumentException> { FileStorage.of("t", 1, listOf(file(0x200001, 0))) }
        assertFailsWith<IllegalArgumentException> { FileStorage.of("t", 16, listOf(file(4, 0), file(4, 5))) } // a gap
        assertFailsWith<IllegalArgumentException> { FileStorage.of("t", 16, listOf(file(4, 0), file(4, 3))) } // an overlap
        assertEquals(0x200000, FileStorage.of("t", 1, listOf(file(0x200000, 0))).numPieces)
    }

    // ---- v2 and hybrid ----------------------------------------------------------

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed + it / 251).toByte() }

    private fun leaves(data: ByteArray) = (data.indices step block).map { Hasher256.hash(data, it, minOf(block, data.size - it)) }

    private fun create(format: TorrentFormat, pieceLength: Int, vararg sizes: Pair<String, Int>): CreateTorrent {
        val builder = CreateTorrent.Builder("t", pieceLength)
        for ((name, size) in sizes) builder.addFile(name, size.toLong())
        return fill(builder.build(format))
    }

    /** Hashes data that depends on nothing but the size and the place of the file. */
    private fun fill(creator: CreateTorrent): CreateTorrent {
        val files = creator.files().files.mapIndexed { i, file -> if (file.isPadFile) ByteArray(file.size.toInt()) else bytes(file.size.toInt(), i) }
        if (creator.format.hasV2) files.forEachIndexed { i, data -> if (!creator.files().isPadFile(i)) creator.setFileV2Leaves(i, leaves(data)) }
        if (creator.format.hasV1) {
            val all = files.fold(ByteArray(0)) { a, b -> a + b }
            for (p in 0 until creator.numPieces()) creator.setHash(p, Hasher.hash(all, p * creator.pieceLength(), creator.pieceSize(p)))
        }
        return creator
    }

    private fun Entry.Dict.info() = this["info"] as Entry.Dict
    private fun Entry.Dict.dict(key: String) = this[key] as Entry.Dict

    /** What [change] makes of a good torrent. */
    private fun changed(creator: CreateTorrent, change: (Entry.Dict) -> Unit): ByteArray =
        Bencode.encode((creator.generate() as Entry.Dict).also(change))

    private fun v2() = create(TorrentFormat.V2, 4 * block, "a" to 9 * block + 5, "b" to 3)

    @Test
    fun only_meta_version_2_has_a_file_tree() {
        for (version in listOf(0L, 3L, -1L, (1L shl 32) + 2)) {
            refused(LibtorrentError.TORRENT_UNKNOWN_VERSION, "$version") { changed(v2()) { it.info()["meta version"] = Entry.of(version) } }
        }
        refused(LibtorrentError.TORRENT_MISSING_META_VERSION) { changed(v2()) { it.info()["meta version"] = Entry.of(1L) } }
        refused(LibtorrentError.TORRENT_MISSING_FILE_TREE) { changed(v2()) { it.info().map.remove(BencodeKey.of("file tree")) } }
        assertEquals(1, TorrentInfo.parse(torrent(v1Info(length = 4L).also { it["meta version"] = Entry.of(1L) })).metaVersion)
    }

    @Test
    fun a_v2_piece_is_a_power_of_two_from_16_KiB() {
        for (length in listOf(8192L, 24576L, 16383L, 16385L, 128L * 1024 * 1024 + 1, 256L * 1024 * 1024)) {
            refused(LibtorrentError.TORRENT_MISSING_PIECE_LENGTH, "$length") { changed(v2()) { it.info()["piece length"] = Entry.of(length) } }
        }
        // whatever the size, one piece needs no layer
        val small = create(TorrentFormat.V2, block, "a" to 5)
        for (length in listOf(16384L, 128L * 1024 * 1024)) assertEquals(1, TorrentInfo.parse(changed(small) { it.info()["piece length"] = Entry.of(length) }).numPieces)
    }

    @Test
    fun the_info_dictionary_of_v2_has_one_encoding() {
        val good = create(TorrentFormat.V2, block, "a" to 5).generateBuffer().decodeToString(throwOnInvalidSequence = false)
        assertTrue("12:meta versioni2e" in good)
        val bytes = create(TorrentFormat.V2, block, "a" to 5).generateBuffer()
        fun replaced(from: String, to: String): ByteArray {
            val a = from.encodeToByteArray()
            val at = (0..bytes.size - a.size).first { i -> a.indices.all { bytes[i + it] == a[it] } }
            return bytes.copyOfRange(0, at) + to.encodeToByteArray() + bytes.copyOfRange(at + a.size, bytes.size)
        }
        for (to in listOf("12:meta versioni02e", "12:meta versioni2e12:meta versioni2e", "12:meta versioni2e1:ai1e", "012:meta versioni2e")) {
            assertFailsWith<Exception>(to) { TorrentInfo.parse(replaced("12:meta versioni2e", to)) }
        }
        assertTrue(TorrentInfo.parse(replaced("12:meta versioni2e", "12:meta versioni2e2:mfi1e")).isV2)
    }

    @Test
    fun a_file_in_the_tree_has_a_size_and_a_root() {
        fun leaf(root: Entry.Dict) = root.info().dict("file tree").dict("a").dict("")
        refused(LibtorrentError.TORRENT_MISSING_PIECES_ROOT) { changed(v2()) { leaf(it).map.remove(BencodeKey.of("pieces root")) } }
        refused(LibtorrentError.TORRENT_MISSING_PIECES_ROOT) { changed(v2()) { leaf(it)["pieces root"] = Entry.of(ByteArray(31) { 1 }) } }
        refused(LibtorrentError.TORRENT_MISSING_PIECES_ROOT) { changed(v2()) { leaf(it)["pieces root"] = Entry.of(ByteArray(32)) } }
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { changed(v2()) { leaf(it)["length"] = Entry.of(-1L) } }
        refused(LibtorrentError.TORRENT_INVALID_LENGTH) { changed(v2()) { leaf(it).map.remove(BencodeKey.of("length")) } }
        refused(LibtorrentError.TORRENT_INVALID_PAD_FILE) { changed(v2()) { leaf(it)["attr"] = Entry.of("p") } }
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { changed(v2()) { it.info().dict("file tree")["empty"] = Entry.dict() } }
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { changed(v2()) { it.info().dict("file tree")["c"] = Entry.of(1L) } }
        // a name is a file or a directory
        refused(LibtorrentError.TORRENT_FILE_PARSE_FAILED) { changed(v2()) { it.info().dict("file tree").dict("a")["b"] = it.info().dict("file tree").dict("b") } }
    }

    @Test
    fun a_file_too_large_for_a_merkle_tree_is_refused() {
        // This made the parser go around in a loop for ever.
        for (length in listOf((1L shl 30) * block + block, (1L shl 32) * block, Long.MAX_VALUE)) {
            refused(LibtorrentError.TORRENT_INVALID_LENGTH, "$length") { changed(v2()) { it.info().dict("file tree").dict("a").dict("")["length"] = Entry.of(length) } }
        }
        refused(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT) { changed(v2()) { it.info().dict("file tree").dict("a").dict("")["length"] = Entry.of((1L shl 30) * block) } }
    }

    @Test
    fun every_file_of_a_v2_torrent_starts_with_a_piece() {
        val t = TorrentInfo.parse(create(TorrentFormat.V2, 4 * block, "a" to 1, "b" to 0, "c" to 4 * block, "d" to 5 * block, "e" to 1).generateBuffer())
        val files = t.files.filter { !it.isPadFile }
        assertEquals(listOf("t/a", "t/b", "t/c", "t/d", "t/e"), files.map { it.path })
        assertEquals(listOf(0L, 1L, 4L * block, 8L * block, 16L * block), files.map { it.offset })
        assertEquals(5, t.numPieces)
        // the pad files are not there for peers
        assertEquals(listOf(1, 4 * block, 4 * block, block, 1), (0 until 5).map(t.storage::pieceSize))
        assertTrue(t.storage.isAlignedForV2())
        assertEquals(t.files[0].piecesRoot, t.pieceHashV2(0))
        assertEquals(t.files.last().piecesRoot, t.pieceHashV2(4))
        assertTrue((0 until 5).all { t.pieceHashV2(it) != null })
    }

    @Test
    fun the_last_file_has_to_be_aligned_as_well() {
        val flat = FileStorage.of("t", block, listOf(FileEntry("t/a", 1, 0), FileEntry("t/b", 1, 1)))
        assertFalse(flat.isAlignedForV2())
        val aligned = flat.alignedForV2()
        assertTrue(aligned.isAlignedForV2())
        assertEquals(listOf(1L, block - 1L, 1L), aligned.files.map { it.size })
        for (format in listOf(TorrentFormat.V2, TorrentFormat.HYBRID)) assertFailsWith<IllegalArgumentException> { CreateTorrent(flat, format) }
        CreateTorrent(flat, TorrentFormat.V1)
    }

    @Test
    fun a_hybrid_describes_the_same_files_twice() {
        fun hybrid() = create(TorrentFormat.HYBRID, 4 * block, "a" to 5 * block, "b" to 0, "c" to 3)
        val t = TorrentInfo.parse(hybrid().generateBuffer())
        assertTrue(t.isHybrid)
        assertEquals(3, t.numPieces)
        assertEquals(listOf("t/a", "t/b", "t/c"), t.files.filter { !it.isPadFile }.map { it.path })
        assertTrue((0 until 3).all { t.pieceHashV1(it) != null && t.pieceHashV2(it) != null })
        assertEquals(4 * block, t.storage.pieceSize(1)) // here the pad file is data

        fun different(what: String, change: (files: MutableList<Entry>, tree: Entry.Dict) -> Unit) =
            refused(LibtorrentError.TORRENT_INCONSISTENT_FILES, what) {
                changed(hybrid()) { change((it.info()["files"] as Entry.ListEntry).items, it.info().dict("file tree")) }
            }
        different("another name") { files, _ -> (files[0] as Entry.Dict)["path"] = Entry.ListEntry(arrayListOf(Entry.of("z"))) }
        different("another size") { files, _ -> (files[3] as Entry.Dict)["length"] = Entry.of(4L) }
        different("another order") { files, _ -> files.add(files.removeAt(1)) }
        different("one file less") { files, _ -> files.removeAt(1) }
        different("one file less in v2") { _, tree -> tree.map.remove(BencodeKey.of("c")) }
        different("one file more in v2") { _, tree -> tree["d"] = tree.dict("c") }
        different("another flag") { files, _ -> (files[0] as Entry.Dict)["attr"] = Entry.of("x") }
        different("no pad file") { files, _ -> files.removeAt(2) }
        different("a pad file too short") { files, _ -> (files[2] as Entry.Dict)["length"] = Entry.of(block.toLong()) }
    }

    @Test
    fun a_pad_file_behind_the_last_file_is_fine() {
        val info = (create(TorrentFormat.HYBRID, block, "a" to 5, "c" to 3).generate() as Entry.Dict)
        fun with(size: Long): ByteArray = Bencode.encode(info.also { root ->
            val files = (root.info()["files"] as Entry.ListEntry).items
            if (files.size == 4) files.removeAt(3)
            files += Entry.dict().also { it["attr"] = Entry.of("p"); it["length"] = Entry.of(size); it["path"] = Entry.ListEntry(arrayListOf(Entry.of(".pad"), Entry.of("9"))) }
        })
        assertEquals(2, TorrentInfo.parse(with(block - 3L)).numPieces)
        // but not one that is a piece of its own
        refused(LibtorrentError.TORRENT_INCONSISTENT_FILES) { with(2L * block).also { _ -> info.info()["pieces"] = Entry.of(ByteArray(80)) } }
    }

    // ---- piece layers -----------------------------------------------------------

    @Test
    fun piece_layers_lead_to_the_root_of_their_file() {
        for (format in listOf(TorrentFormat.V2, TorrentFormat.HYBRID)) {
            fun creator() = create(format, 2 * block, "a" to 5 * block + 1, "b" to 4 * block, "c" to block, "d" to 3)
            val t = TorrentInfo.parse(creator().generateBuffer())
            assertTrue(t.hasPieceLayers)
            assertEquals(t.pieceLayer(0), (0 until 3).map { t.pieceHashV2(it)!! })
            assertEquals(3, t.pieceLayer(0)!!.size)
            assertNull(t.pieceLayer(t.files.lastIndex))

            fun refusedLayers(error: LibtorrentError, what: String, change: (layers: Entry.Dict, key: BencodeKey, row: ByteArray) -> Unit) =
                refused(error, "$format, $what") {
                    changed(creator()) {
                        val key = BencodeKey.of(t.files[0].piecesRoot!!.toByteArray())
                        val layers = it.dict("piece layers")
                        change(layers, key, (layers.map[key] as Entry.Str).bytes.copyOf())
                    }.also { bytes ->
                        val info = TorrentInfo.fromInfoDict(infoOf(bytes))
                        assertEquals(t.infoHashV2, info.infoHashV2) // which is why the hash does not help
                    }
                }

            val invalid = LibtorrentError.TORRENT_INVALID_PIECE_LAYER
            refusedLayers(invalid, "another hash") { layers, key, row -> row[40]++; layers.map[key] = Entry.of(row) }
            refusedLayers(invalid, "another order") { layers, key, row -> layers.map[key] = Entry.of(row.copyOfRange(32, 64) + row.copyOfRange(0, 32) + row.copyOfRange(64, 96)) }
            refusedLayers(invalid, "a hash less") { layers, key, row -> layers.map[key] = Entry.of(row.copyOf(64)) }
            refusedLayers(invalid, "a byte less") { layers, key, row -> layers.map[key] = Entry.of(row.copyOf(95)) }
            refusedLayers(invalid, "the padding as well") { layers, key, row -> layers.map[key] = Entry.of(row + Merkle.pad(2, 1).toByteArray()) }
            refusedLayers(invalid, "nothing") { layers, key, _ -> layers.map[key] = Entry.of("") }
            refusedLayers(invalid, "a number") { layers, key, _ -> layers.map[key] = Entry.of(1L) }
            refusedLayers(invalid, "another key") { layers, key, row -> layers.map.remove(key); layers.map[BencodeKey.of(ByteArray(32) { 7 })] = Entry.of(row) }
            refusedLayers(invalid, "a layer of no file") { layers, _, row -> layers.map[BencodeKey.of(ByteArray(32) { 7 })] = Entry.of(row) }
            refusedLayers(invalid, "a layer of a small file") { layers, _, _ -> t.files.last().piecesRoot!!.toByteArray().let { layers.map[BencodeKey.of(it)] = Entry.of(it) } }
            refusedLayers(invalid, "a short key") { layers, _, row -> layers["x"] = Entry.of(row) }
            refusedLayers(LibtorrentError.TORRENT_MISSING_PIECE_LAYER, "none") { layers, key, _ -> layers.map.remove(key) }
            refused(LibtorrentError.TORRENT_MISSING_PIECE_LAYER) { changed(creator()) { it.map.remove(BencodeKey.of("piece layers")) } }
            refused(invalid) { changed(creator()) { it["piece layers"] = Entry.of(1L) } }
        }
    }

    private fun infoOf(torrent: ByteArray): ByteArray =
        io.github.yuroyami.kitetorrent.bencode.Bdecode.decode(torrent).dictFindDict("info").dataSection()

    @Test
    fun an_info_dictionary_alone_has_no_piece_layers() {
        val t = TorrentInfo.fromInfoDict(infoOf(v2().generateBuffer()), listOf(listOf("udp://one:1", "udp://two:2"), listOf("udp://three:3")))
        assertFalse(t.hasPieceLayers)
        assertNull(t.pieceHashV2(0))
        assertEquals(t.files.last().piecesRoot, t.pieceHashV2(3)) // that file has one piece
        assertEquals(listOf(listOf("udp://one:1", "udp://two:2"), listOf("udp://three:3")), t.trackers)
        assertContentEquals(infoOf(v2().generateBuffer()), t.infoBytes)
        assertTrue(TorrentInfo.fromInfoDict(infoOf(create(TorrentFormat.V2, block, "a" to 5).generateBuffer())).hasPieceLayers)
    }

    @Test
    fun two_equal_files_share_a_layer() {
        val creator = CreateTorrent.Builder("t", block).addFile("a", 3L * block).addFile("b", 3L * block).build(TorrentFormat.V2)
        for (file in 0..1) creator.setFileV2Leaves(file, leaves(bytes(3 * block, 1)))
        val t = TorrentInfo.parse(creator.generateBuffer())
        assertEquals(t.pieceHashV2(1), t.pieceHashV2(4))
        assertNotNull(t.pieceHashV2(5))
    }

    // ---- the creator ------------------------------------------------------------

    @Test
    fun the_creator_refuses_pieces_that_v2_cannot_have() {
        for (length in listOf(8192, 24576, 16385, 3 * block)) {
            for (format in listOf(TorrentFormat.V2, TorrentFormat.HYBRID)) {
                assertFailsWith<IllegalArgumentException>("$length") { CreateTorrent.Builder("t", length).addFile("a", 100_000).build(format) }
            }
            // v1 has no such rule
            val t = TorrentInfo.parse(create(TorrentFormat.V1, length, "a" to 100_000, "b" to 1).generateBuffer())
            assertEquals((100_001 + length - 1) / length, t.numPieces)
        }
        assertFailsWith<IllegalArgumentException> { CreateTorrent.Builder("t", 256 shl 20).addFile("a", 100_000).build(TorrentFormat.V2) }
    }

    @Test
    fun created_torrents_come_back_the_same() {
        val files = listOf(
            arrayOf("a" to 1, "b" to 2), arrayOf("c" to 1, "b" to 2, "a" to 3), arrayOf("a" to 5 * block, "b" to 5 * block + 1, "c" to 2 * block - 1),
            arrayOf("t" to 7 * block + 9), arrayOf("t" to 1), arrayOf("dir/z" to 3, "dir.txt" to 4, "dir/a/b" to 5, "\uFF0F" to 6, "\uD83D\uDE00" to 7), arrayOf("one/file" to 3),
        )
        for (sizes in files) for (length in listOf(block, 2 * block, 8 * block)) for (format in TorrentFormat.entries) {
            val creator = create(format, length, *sizes)
            val t = TorrentInfo.parse(creator.generateBuffer())
            val what = "$format, $length, ${sizes.toList()}"
            assertEquals(format.hasV1, t.isV1, what)
            assertEquals(format.hasV2, t.isV2, what)
            assertEquals(creator.files().files.map { Triple(it.path, it.size, it.offset) }, t.files.map { Triple(it.path, it.size, it.offset) }, what)
            assertEquals(creator.numPieces(), t.numPieces, what)
            assertEquals(format != TorrentFormat.V1, t.hasPieceLayers && t.pieceHashV2(t.numPieces - 1) != null, what)
            if (format.hasV2) t.files.forEachIndexed { i, file ->
                if (!file.isPadFile) assertEquals(MerkleTree.fromLeaves(leaves(bytes(file.size.toInt(), i))).root(), file.piecesRoot, what)
            }
        }
    }

    @Test
    fun attributes_come_back_the_same() {
        for (format in TorrentFormat.entries) for (attributes in 0..3) {
            val builder = CreateTorrent.Builder("t", block)
                .addFile("a", 5, isExecutable = attributes and 1 != 0, isHidden = attributes and 2 != 0)
                .addFile("b", 0, symlinkTarget = "dir/a", isExecutable = attributes and 1 != 0, isHidden = attributes and 2 != 0)
                .addFile("c", 7)
            var t = TorrentInfo.parse(fill(builder.build(format)).generateBuffer())
            repeat(2) {
                val (a, b, c) = t.files.filter { !it.isPadFile }
                assertEquals(listOf(attributes, attributes, 0), listOf(a, b, c).map { (if (it.isExecutable) 1 else 0) + if (it.isHidden) 2 else 0 }, "$format")
                assertEquals(listOf(null, "dir/a", null), listOf(a, b, c).map { it.symlinkTarget })
                assertEquals(if (format.hasV2) 1 else 0, t.files.count { it.isPadFile })
                t = TorrentInfo.parse(fill(CreateTorrent(FileStorage.of(t.name, t.pieceLength, t.files), format)).generateBuffer())
            }
        }
        // in this order, as in libtorrent
        val info = CreateTorrent.Builder("t", block).addFile("a", 1).addFile("b", 0, symlinkTarget = "a", isExecutable = true, isHidden = true)
            .build(TorrentFormat.V1).setHash(0, Sha1Hash.MAX).generateBuffer().decodeToString()
        assertTrue("4:attr3:xhl" in info)
    }

    @Test
    fun a_torrent_is_not_written_with_hashes_missing() {
        val both = CreateTorrent.Builder("t", block).addFile("a", 5).build(TorrentFormat.HYBRID)
        assertFailsWith<IllegalStateException> { both.generate() }
        both.setHash(0, Sha1Hash.MAX)
        assertFailsWith<IllegalStateException> { both.generate() } // not a v1 torrent either
        both.setHash2(0, 0, Sha256Hash.of(ByteArray(32) { 1 }))
        assertTrue(TorrentInfo.parse(both.generateBuffer()).isHybrid)
        assertFailsWith<IllegalArgumentException> { CreateTorrent.Builder("t", block).addFile("a", 5).addFile("a", 6).build(TorrentFormat.V1) }
    }
}
