package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Round-trip tests for [ResumeData], the port of libtorrent's
 * write_resume_data / read_resume_data. We build an [ResumeSnapshot], serialise it,
 * parse it back, and assert the key fields survive; we also assert the on-disk
 * `file-format` magic string and check the resume-data conventions (the `pieces`
 * piece map, the v4/v6 peer split, and what old files have in them).
 */
class ResumeDataTest {

    // The four 20-byte v1 piece hashes of libtorrent's test1_single.torrent: a single
    // 51200-byte file "a" with 16 KiB pieces (reused from CreateTorrentTest).
    private val piece0 = Sha1Hash.fromHex("c8c4d47d84c77f5f4d4ca429d8af1e796d241c1a")
    private val piece1 = Sha1Hash.fromHex("84b60ade9fcf6b7d4019fb88d18db962c68faeb8")
    private val piece2 = Sha1Hash.fromHex("dff2fc9ddd20873de51de6e2767f77898daf5114")
    private val piece3 = Sha1Hash.fromHex("1aa6285221af2b4f30155e2b1b0e77f7490795c7")

    private fun singleFileTorrentBuffer(): ByteArray =
        CreateTorrent.Builder(name = "a", pieceLength = 16384)
            .addFile("a", 51200)
            .build(TorrentFormat.V1)
            .setHash(0, piece0)
            .setHash(1, piece1)
            .setHash(2, piece2)
            .setHash(3, piece3)
            .setComment("hello world")
            .setCreator("KiteTorrent test")
            .generateBuffer()

    /** Pull the raw `info`-dict bytes out of a generated .torrent buffer. */
    private fun infoSectionOf(torrentBuffer: ByteArray): ByteArray {
        val root = Bdecode.decode(torrentBuffer)
        return root.dictFindDict("info").dataSection()
    }

    private fun ep(host: String, port: Int) = Endpoint(PeerAddress.parseOrNull(host)!!, port)

    // ---- magic string --------------------------------------------------------

    @Test
    fun file_format_magic_string_is_present() {
        val atp = ResumeSnapshot(savePath = "/downloads", infoHashV1 = Sha1Hash.ZERO)
        val bytes = ResumeData.write(atp)

        // present as a decoded field...
        val rd = Bdecode.decode(bytes)
        assertEquals("libtorrent resume file", rd.dictFindStringValue("file-format"))
        assertEquals(1L, rd.dictFindIntValue("file-version"))

        // ...and literally present in the byte stream.
        val text = bytes.decodeToString()
        assertTrue(text.contains("libtorrent resume file"), "magic string missing from raw bytes")
    }

    // ---- headline round-trip -------------------------------------------------

    private val full = ResumeSnapshot(
        infoHashV1 = Sha1Hash.fromHex("0123456789abcdef0123456789abcdef01234567"),
        infoHashV2 = Sha256Hash.fromHex("0123456789abcdef".repeat(4)),
        name = "my torrent",
        savePath = "/home/user/Downloads",
        trackers = listOf(listOf("udp://tracker.one:80", "http://tracker.two/announce"), listOf("udp://backup:69")),
        webSeeds = listOf("https://seed.example/data/"),
        dhtNodes = listOf("router.example" to 6881),
        peers = listOf(ep("1.2.3.4", 6881), ep("255.0.0.1", 51413), ep("::1", 1)),
        bannedPeers = listOf(ep("9.9.9.9", 1234)),
        filePriorities = listOf(4, 0, 7, 1),
        piecePriorities = listOf(1, 4, 7, 0),
        havePieces = Bitfield(4).apply { setBit(0); setBit(2) },
        unfinishedPieces = mapOf(1 to Bitfield(8).apply { setBit(3) }),
        renamedFiles = mapOf(1 to "x/y"),
        fileFingerprints = listOf("1", "", "3"),
        options = TorrentRuntimeOptions(
            maxConnections = 200, maxUploads = 8, uploadLimit = 12_345, downloadLimit = 67_890, sequentialDownload = true, superSeeding = true,
            useDht = false, usePeerExchange = false, isAutoManaged = false, shareRatioLimit = 1500, seedTimeLimitSeconds = 3600,
        ),
        isPaused = true,
        history = TorrentHistory(
            totalUploaded = 9_000_000_000L, totalDownloaded = 4_000_000_000L, activeSeconds = 3600, finishedSeconds = 1800, seedingSeconds = 900,
            addedAt = 1, completedAt = 2, lastDownloadAt = 3, lastUploadAt = 4, lastSeenCompleteAt = 5, seeds = 12, leechers = 34,
        ),
        completeSent = true,
        trackerKey = -7,
    )

    @Test
    fun everything_in_a_snapshot_comes_back() {
        assertEquals(full, ResumeData.read(ResumeData.write(full)))
        val nothing = ResumeSnapshot(infoHashV1 = Sha1Hash.ZERO)
        assertEquals(nothing, ResumeData.read(ResumeData.write(nothing)))
        // none is something else than not known
        val none = nothing.copy(trackers = emptyList(), webSeeds = emptyList())
        assertEquals(none, ResumeData.read(ResumeData.write(none)))
        val many = nothing.copy(options = TorrentRuntimeOptions(maxUploads = TorrentRuntimeOptions.NO_LIMIT))
        assertEquals(many, ResumeData.read(ResumeData.write(many)))
    }

    private fun changed(from: ResumeSnapshot, change: Entry.() -> Unit) =
        ResumeData.read(Bencode.encode(ResumeData.writeEntry(from).also(change)))

    @Test
    fun what_cannot_be_done_is_named_and_not_written_again() {
        val keys = listOf("seed_mode", "upload_mode", "share_mode", "stop_when_ready", "i2p")
        for (key in keys) {
            assertEquals(listOf(key), changed(full) { this[key] = Entry.of(1L) }.unsupported)
            assertEquals(full, changed(full) { this[key] = Entry.of(0L) })
        }
        assertEquals(listOf("apply_ip_filter"), changed(full) { this["apply_ip_filter"] = Entry.of(0L) }.unsupported)
        assertEquals(listOf("allocation"), changed(full) { this["allocation"] = Entry.of("allocate") }.unsupported)
        assertEquals(full, changed(full) { this["allocation"] = Entry.of("sparse"); this["apply_ip_filter"] = Entry.of(1L); this["httpseeds"] = Entry.list() })
        assertEquals(listOf("httpseeds"), changed(full) { this["httpseeds"] = Entry.ListEntry(arrayListOf(Entry.of("http://a/"))) }.unsupported)
        val all = changed(full) { for (key in keys) this[key] = Entry.of(1L) }
        assertEquals(keys, all.unsupported)
        assertEquals(full, ResumeData.read(ResumeData.write(all)))
    }

    /** What the old KiteTorrent and libtorrent have written, with everything that has no meaning in there. */
    @Test
    fun old_files_do_not_switch_anything_on() {
        val old = changed(full) {
            dict().remove(BencodeKey.of("snapshot_version"))
            this["url-list"] = Entry.list()
        }
        assertEquals(full.copy(isPaused = false, webSeeds = null), old)
        assertFailsWith<TorrentException> { changed(full) { this["snapshot_version"] = Entry.of(ResumeData.SNAPSHOT_VERSION + 1) } }
        // Word for word what version 0.1.0 wrote for a new torrent.
        val fixture = "d11:active_timei0e10:added_timei0e10:allocation6:sparse15:apply_ip_filteri1e12:auto_managedi1e13:complete_senti0e14:completed_timei0e" +
            "11:disable_dhti0e11:disable_lsdi0e11:disable_pexi0e19:download_rate_limiti-1e11:file-format22:libtorrent resume file12:file-versioni1e" +
            "13:finished_timei0e9:httpseedsle9:info-hash20:aaaaaaaaaaaaaaaaaaaa13:last_downloadi0e18:last_seen_completei0e11:last_uploadi0e" +
            "15:max_connectionsi50e11:max_uploadsi8e12:num_completei-1e14:num_downloadedi-1e14:num_incompletei-1e6:pausedi1e6:pieces2:\u0003\u0000" +
            "9:save_path2:/d9:seed_modei0e12:seeding_timei0e19:sequential_downloadi0e10:share_modei0e15:stop_when_readyi0e13:super_seedingi0e" +
            "16:total_downloadedi9e14:total_uploadedi5e8:trackersll8:http://aee11:upload_modei0e17:upload_rate_limiti-1e8:url-listlee"
        assertEquals(
            ResumeSnapshot(
                infoHashV1 = Sha1Hash.of(ByteArray(20) { 'a'.code.toByte() }), savePath = "/d", trackers = listOf(listOf("http://a")),
                havePieces = Bitfield(2).apply { setBit(0) }, options = TorrentRuntimeOptions(maxConnections = 50, maxUploads = 8),
                history = TorrentHistory(totalUploaded = 5, totalDownloaded = 9),
            ),
            ResumeData.read(fixture.encodeToByteArray()),
        )
    }

    @Test
    fun the_runtime_options_have_limits() {
        for (bad in listOf<() -> TorrentRuntimeOptions>(
            { TorrentRuntimeOptions(maxConnections = 0) }, { TorrentRuntimeOptions(maxUploads = -2) }, { TorrentRuntimeOptions(uploadLimit = -1) },
            { TorrentRuntimeOptions(downloadLimit = -1) }, { TorrentRuntimeOptions(shareRatioLimit = -1) }, { TorrentRuntimeOptions(seedTimeLimitSeconds = -1) },
        )) assertFailsWith<IllegalArgumentException> { bad() }
    }

    // ---- peer wire format ----------------------------------------------------

    @Test
    fun peers_split_into_v4_and_v6_blobs() {
        val atp = ResumeSnapshot(
            infoHashV1 = Sha1Hash.ZERO,
            peers = listOf(ep("10.0.0.5", 6881), ep("::1", 6882), ep("192.168.1.1", 6883)),
        )
        val rd = Bdecode.decode(ResumeData.write(atp))

        val v4 = rd.dictFindStringBytes("peers")!!
        val v6 = rd.dictFindStringBytes("peers6")!!
        assertEquals(2 * 6, v4.size) // two IPv4 endpoints, 6 bytes each
        assertEquals(1 * 18, v6.size) // one IPv6 endpoint, 18 bytes

        // first v4 peer is 10.0.0.5:6881
        assertContentEquals(byteArrayOf(10, 0, 0, 5), v4.copyOfRange(0, 4))
        assertEquals(6881, ((v4[4].toInt() and 0xFF) shl 8) or (v4[5].toInt() and 0xFF))

        // and it all comes back
        val back = ResumeData.read(ResumeData.write(atp))
        assertEquals(atp.peers.toSet(), back.peers.toSet())
    }

    // ---- embedded info dict --------------------------------------------------

    @Test
    fun embeds_and_recovers_info_dictionary() {
        val torrentBuffer = singleFileTorrentBuffer()
        val info = infoSectionOf(torrentBuffer)
        val ti = TorrentInfo.parse(torrentBuffer)

        val atp = ResumeSnapshot(
            torrent = ti,
            savePath = "/data",
        )

        val rd = Bdecode.decode(ResumeData.write(atp))
        // the info dict is embedded verbatim
        assertContentEquals(info, rd.dictFindDict("info").dataSection())
        // metadata extras came along
        assertEquals("hello world", rd.dictFindStringValue("comment"))
        assertEquals("KiteTorrent test", rd.dictFindStringValue("created by"))

        val back = ResumeData.read(ResumeData.write(atp))
        assertNotNull(back.torrent, "info dict should have been parsed back into a TorrentInfo")
        assertEquals(ti.infoHashV1, back.torrent!!.infoHashV1)
        assertEquals("a", back.torrent!!.name)
        assertEquals(51200L, back.torrent!!.totalSize)
        assertContentEquals(info, back.torrent!!.infoBytes)
        assertEquals("/data", back.savePath)
    }

    @Test
    fun mismatching_embedded_info_hash_is_rejected() {
        val torrentBuffer = singleFileTorrentBuffer()

        // claim a v1 hash that does NOT match the embedded info dict.
        val atp = ResumeSnapshot(
            torrent = TorrentInfo.parse(torrentBuffer),
            infoHashV1 = Sha1Hash.fromHex("ffffffffffffffffffffffffffffffffffffffff"),
            savePath = "/data",
        )
        // write() emits the bogus hash next to the real info dict; read() must reject it.
        val ex = assertFailsWith<TorrentException> { ResumeData.read(ResumeData.write(atp)) }
        assertEquals(LibtorrentError.MISMATCHING_INFO_HASH, ex.error)
    }

    // ---- error handling ------------------------------------------------------

    @Test
    fun rejects_non_dictionary() {
        val notADict = Bencode.encode(Entry.of(42L))
        val ex = assertFailsWith<TorrentException> { ResumeData.read(notADict) }
        assertEquals(LibtorrentError.NOT_A_DICTIONARY, ex.error)
    }

    @Test
    fun rejects_wrong_file_format_tag() {
        val d = Entry.dict()
        d.dict()["file-format"] = Entry.of("something else")
        d.dict()["info-hash"] = Entry.of(Sha1Hash.ZERO.toByteArray())
        val ex = assertFailsWith<TorrentException> { ResumeData.read(Bencode.encode(d)) }
        assertEquals(LibtorrentError.INVALID_FILE_TAG, ex.error)
    }

    @Test
    fun rejects_missing_info_hash() {
        val d = Entry.dict()
        d.dict()["file-format"] = Entry.of("libtorrent resume file")
        // no info-hash / info-hash2 at all
        val ex = assertFailsWith<TorrentException> { ResumeData.read(Bencode.encode(d)) }
        assertEquals(LibtorrentError.MISSING_INFO_HASH, ex.error)
    }

    @Test
    fun renamed_files_and_unfinished_pieces_round_trip() {
        val unfinished = mapOf(
            2 to Bitfield(8).apply { setBit(0); setBit(3) },
            5 to Bitfield(4).apply { setBit(1) },
        )
        val atp = ResumeSnapshot(
            infoHashV1 = Sha1Hash.ZERO,
            renamedFiles = mapOf(0 to "renamed-a.txt", 2 to "renamed-c.txt"),
            unfinishedPieces = unfinished,
        )
        val back = ResumeData.read(ResumeData.write(atp))

        assertEquals("renamed-a.txt", back.renamedFiles[0])
        assertEquals("renamed-c.txt", back.renamedFiles[2])
        assertNull(back.renamedFiles[1]) // the gap is an empty string ⇒ dropped on read

        assertEquals(setOf(2, 5), back.unfinishedPieces.keys)
        // bitmask survives at byte granularity: piece 2 has blocks 0 and 3 set
        assertTrue(back.unfinishedPieces.getValue(2).getBit(0))
        assertTrue(back.unfinishedPieces.getValue(2).getBit(3))
        assertFalse(back.unfinishedPieces.getValue(2).getBit(1))
    }

    @Test
    fun info_hash_v2_round_trips() {
        val v2 = Sha256Hash.fromHex(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        )
        val atp = ResumeSnapshot(infoHashV2 = v2, savePath = "/v2")
        val rd = Bdecode.decode(ResumeData.write(atp))
        assertEquals(32, rd.dictFindStringBytes("info-hash2")!!.size)

        val back = ResumeData.read(ResumeData.write(atp))
        assertEquals(v2, back.infoHashV2)
        assertNull(back.infoHashV1)
    }
}
