package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import kotlin.io.encoding.Base64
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

    private val aHash = Sha1Hash.of(ByteArray(20) { 9 })

    @Test
    fun file_format_magic_string_is_present() {
        val atp = ResumeSnapshot(savePath = "/downloads", infoHashV1 = aHash)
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
        dhtNodes = listOf(HostPort("router.example", 6881)),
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
        val nothing = ResumeSnapshot(infoHashV1 = aHash)
        assertEquals(nothing, ResumeData.read(ResumeData.write(nothing)))
        // none is something else than not known
        val none = nothing.copy(trackers = emptyList(), webSeeds = emptyList())
        assertEquals(none, ResumeData.read(ResumeData.write(none)))
        val many = nothing.copy(options = TorrentRuntimeOptions(maxUploads = TorrentRuntimeOptions.NO_LIMIT))
        assertEquals(many, ResumeData.read(ResumeData.write(many)))
        val mute = nothing.copy(options = TorrentRuntimeOptions(maxUploads = 0))
        assertEquals(mute, ResumeData.read(ResumeData.write(mute)))
        // the metadata in the file does not have these
        val torrent = TorrentInfo.parse(singleFileTorrentBuffer())
        assertEquals(torrent.trackers to torrent.webSeeds, ResumeData.read(ResumeData.write(ResumeSnapshot(torrent))).let { it.trackers to it.webSeeds })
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
        // what nobody went by at the time: the switches, the limits on the rates, the trackers and the web seeds
        val ignored = TorrentRuntimeOptions(
            maxConnections = full.options.maxConnections, maxUploads = full.options.maxUploads,
            sequentialDownload = full.options.sequentialDownload, superSeeding = full.options.superSeeding,
            shareRatioLimit = full.options.shareRatioLimit, seedTimeLimitSeconds = full.options.seedTimeLimitSeconds,
        )
        assertEquals(full.copy(isPaused = false, trackers = null, webSeeds = null, options = ignored), old)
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
                infoHashV1 = Sha1Hash.of(ByteArray(20) { 'a'.code.toByte() }), savePath = "/d",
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
            infoHashV1 = aHash,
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
        d.dict()["info-hash"] = Entry.of(aHash.toByteArray())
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
            infoHashV1 = aHash,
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

    /**
     * Files that libtorrent 2.1.3 has written, with a shorter save path. It always writes both hashes, and zeros for the one that the
     * torrent does not have.
     */
    @Test
    fun what_libtorrent_writes_can_be_read() {
        val v1 = ResumeData.read(Base64.decode(LIBTORRENT_V1))
        assertEquals(null, v1.infoHashV2)
        assertEquals(v1.torrent!!.infoHashV1, v1.infoHashV1)
        assertEquals(v1.torrent.numPieces, v1.havePieces.count())
        assertFalse(v1.isPaused)
        assertTrue(v1.options.isAutoManaged)
        assertEquals(listOf(listOf("http://127.0.0.1:1/a"), listOf("udp://127.0.0.1:2")), v1.trackers)
        val v2 = ResumeData.read(Base64.decode(LIBTORRENT_V2))
        assertEquals(null, v2.infoHashV1)
        assertEquals(v2.torrent!!.infoHashV2, v2.infoHashV2)
        assertEquals(v2.torrent.numPieces, v2.havePieces.count())
        // the user has paused this one, and it takes no turns
        val paused = ResumeData.read(Base64.decode(LIBTORRENT_PAUSED))
        assertTrue(paused.isPaused)
        assertFalse(paused.options.isAutoManaged)
        val limited = ResumeData.read(Base64.decode(LIBTORRENT_LIMITS)).options
        assertEquals(listOf(5000, 6000, 33, 4), listOf(limited.uploadLimit, limited.downloadLimit, limited.maxConnections, limited.maxUploads))
    }

    private companion object {
        const val LIBTORRENT_V1 =
            "ZDExOmFjdGl2ZV90aW1laTJlMTA6YWRkZWRfdGltZWkxNzk4MTU2NDM5ZTEwOmFsbG9jYXRpb242OnNwYXJzZTE1OmFwcGx5X2lwX2ZpbHRlcmkxZTEyOmF1dG9fbWFuYWdlZGkxZTE0OmNvbXBsZX" +
            "RlZF90aW1laTE3OTgxNTY0MzllMTM6Y3JlYXRpb24gZGF0ZWkxNzk4MTU2NDM5ZTExOmRpc2FibGVfZGh0aTBlMTE6ZGlzYWJsZV9sc2RpMGUxMTpkaXNhYmxlX3BleGkwZTE3OmRpc2FibGVfdjFf" +
            "aGFzaGVzaTBlMTk6ZG93bmxvYWRfcmF0ZV9saW1pdGktMWUxMTpmaWxlLWZvcm1hdDIyOmxpYnRvcnJlbnQgcmVzdW1lIGZpbGUxMjpmaWxlLXZlcnNpb25pMmUxMzpmaW5pc2hlZF90aW1laTJlMz" +
            "ppMnBpMGU0OmluZm9kNTpmaWxlc2xkNjpsZW5ndGhpNzAwMDBlNDpwYXRobDE6YmVlZDY6bGVuZ3RoaTEwZTQ6cGF0aGwxOmNlZWQ2Omxlbmd0aGk0MDAwMGU0OnBhdGhsMTphZWVlNDpuYW1lNTpw" +
            "bGFpbjEyOnBpZWNlIGxlbmd0aGkzMjc2OGU2OnBpZWNlczgwOgk9RMuIybXAZ+molWKorR87yfQFAe1ywVxDZiPUdOF+pQ+u3uJZT4z+g2df/ydVSvX8APrG585oUObyxFiEnd1wJZdfwrM4bVYMB+" +
            "RhtADJZTk6aW5mby1oYXNoMjA6PQoj5OTISNstlEmJx2NqdSMOxn4xMDppbmZvLWhhc2gyMzI6AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAxMzpsYXN0X2Rvd25sb2FkaTBlMTg6bGFz" +
            "dF9zZWVuX2NvbXBsZXRlaTBlMTE6bGFzdF91cGxvYWRpMGUxODpsaWJ0b3JyZW50LXZlcnNpb243OjIuMS4zLjAxNTptYXhfY29ubmVjdGlvbnNpMTY3NzcyMTVlMTE6bWF4X3VwbG9hZHNpMTY3Nz" +
            "cyMTVlNDpuYW1lNTpwbGFpbjEyOm51bV9jb21wbGV0ZWktMWUxNDpudW1fZG93bmxvYWRlZGktMWUxNDpudW1faW5jb21wbGV0ZWktMWUxMzpwYXJ0X2ZpbGVfZGlyMDo2OnBhdXNlZGkwZTY6cGll" +
            "Y2VzMTrwMTY6cm9vdF9jZXJ0aWZpY2F0ZTA6OTpzYXZlX3BhdGgxMDovZG93bmxvYWRzOTpzZWVkX21vZGVpMGUxMjpzZWVkaW5nX3RpbWVpMmUxOTpzZXF1ZW50aWFsX2Rvd25sb2FkaTBlMTA6c2" +
            "hhcmVfbW9kZWkwZTE1OnN0b3Bfd2hlbl9yZWFkeWkwZTEzOnN1cGVyX3NlZWRpbmdpMGUxNjp0b3RhbF9kb3dubG9hZGVkaTBlMTQ6dG90YWxfdXBsb2FkZWRpMGU4OnRyYWNrZXJzbGwyMDpodHRw" +
            "Oi8vMTI3LjAuMC4xOjEvYWVsMTc6dWRwOi8vMTI3LjAuMC4xOjJlZTExOnVwbG9hZF9tb2RlaTBlMTc6dXBsb2FkX3JhdGVfbGltaXRpLTFlODp1cmwtbGlzdGxlZQ=="
        const val LIBTORRENT_V2 =
            "ZDExOmFjdGl2ZV90aW1laTFlMTA6YWRkZWRfdGltZWkxNzk4MTU2NDQ0ZTEwOmFsbG9jYXRpb242OnNwYXJzZTE1OmFwcGx5X2lwX2ZpbHRlcmkxZTEyOmF1dG9fbWFuYWdlZGkxZTE0OmNvbXBsZX" +
            "RlZF90aW1laTE3OTgxNTY0NDRlMTM6Y3JlYXRpb24gZGF0ZWkxNzk4MTU2NDQ0ZTExOmRpc2FibGVfZGh0aTBlMTE6ZGlzYWJsZV9sc2RpMGUxMTpkaXNhYmxlX3BleGkwZTE3OmRpc2FibGVfdjFf" +
            "aGFzaGVzaTBlMTk6ZG93bmxvYWRfcmF0ZV9saW1pdGktMWUxMTpmaWxlLWZvcm1hdDIyOmxpYnRvcnJlbnQgcmVzdW1lIGZpbGUxMjpmaWxlLXZlcnNpb25pMmUxMzpmaW5pc2hlZF90aW1laTFlMz" +
            "ppMnBpMGU0OmluZm9kOTpmaWxlIHRyZWVkMTphZDA6ZDY6bGVuZ3RoaTQwMDAwZTExOnBpZWNlcyByb290MzI66hZHg9pX4+WkfwxnIlDfqHRV1W01TIwcOKUXVQdU2JhlZTE6YmQwOmQ2Omxlbmd0" +
            "aGk3MDAwMGUxMTpwaWVjZXMgcm9vdDMyOuLJauK3EwzhjniI1I3J9Shiw/b8ukrh7TI7sM/x4SRcZWUxOmNkMDpkNjpsZW5ndGhpMTBlMTE6cGllY2VzIHJvb3QzMjrr7QUbIRywpX1xjA/WFfJsT0" +
            "wQeVBloK9PLLvCbtAYaGVlZTEyOm1ldGEgdmVyc2lvbmkyZTQ6bmFtZTI6djIxMjpwaWVjZSBsZW5ndGhpMzI3NjhlZTk6aW5mby1oYXNoMjA6AAAAAAAAAAAAAAAAAAAAAAAAAAAxMDppbmZvLWhh" +
            "c2gyMzI6RRpDd3kwPRaMFL0Z+sndRM7syTgRrVhVThhccYOVkoQxMzpsYXN0X2Rvd25sb2FkaTBlMTg6bGFzdF9zZWVuX2NvbXBsZXRlaTBlMTE6bGFzdF91cGxvYWRpMGUxODpsaWJ0b3JyZW50LX" +
            "ZlcnNpb243OjIuMS4zLjAxNTptYXhfY29ubmVjdGlvbnNpMTY3NzcyMTVlMTE6bWF4X3VwbG9hZHNpMTY3NzcyMTVlNDpuYW1lMjp2MjEyOm51bV9jb21wbGV0ZWktMWUxNDpudW1fZG93bmxvYWRl" +
            "ZGktMWUxNDpudW1faW5jb21wbGV0ZWktMWUxMzpwYXJ0X2ZpbGVfZGlyMDo2OnBhdXNlZGkwZTY6cGllY2VzMTr8MTY6cm9vdF9jZXJ0aWZpY2F0ZTA6OTpzYXZlX3BhdGgxMDovZG93bmxvYWRzOT" +
            "pzZWVkX21vZGVpMGUxMjpzZWVkaW5nX3RpbWVpMWUxOTpzZXF1ZW50aWFsX2Rvd25sb2FkaTBlMTA6c2hhcmVfbW9kZWkwZTE1OnN0b3Bfd2hlbl9yZWFkeWkwZTEzOnN1cGVyX3NlZWRpbmdpMGUx" +
            "Njp0b3RhbF9kb3dubG9hZGVkaTBlMTQ6dG90YWxfdXBsb2FkZWRpMGU4OnRyYWNrZXJzbGwyMDpodHRwOi8vMTI3LjAuMC4xOjEvYWVsMTc6dWRwOi8vMTI3LjAuMC4xOjJlZTU6dHJlZXNsZDY6aG" +
            "FzaGVzOTY6am1UryDxL481fHLl321KOLTCxrwHI1A3+tyD8BfNrSMcDgtKW8tGb2z91Q1f53UBjhruLsXGrqaU05EyiBbtJa1K+rKGxkder9NcRfi2lm7sCDhn87uHEnXH4fka6bLLNDptYXNrMToc" +
            "ODp2ZXJpZmllZDE64GVkNjpoYXNoZXMwOmVkNjpoYXNoZXMxNjA6+PYNH5ub8eGyvrJdMnW71W5Azfx95ZLbdgeVmycCphLwTz+dXHeKXUygruEbVggQEqIHDVhJY13YEx6rvQERWGrXSsZGbGd02C" +
            "CuAPHX8eH1FMGBFEDXPVmuiJceW3eFbJjpndeYFixcrMTbn9XRdXF5r1lT/di5bMW5O7XyF69a/oYLTaE12Kx1ZQeJaJiv8B829g1LSGIUec55lmCUcTQ6bWFzazI6AfA4OnZlcmlmaWVkMTr4ZWQ2" +
            "Omhhc2hlczA6ZWQ2Omhhc2hlczA6NDptYXNrMToAODp2ZXJpZmllZDE6gGVkNjpoYXNoZXMwOmVlMTE6dXBsb2FkX21vZGVpMGUxNzp1cGxvYWRfcmF0ZV9saW1pdGktMWU4OnVybC1saXN0bGVl"
        const val LIBTORRENT_PAUSED =
            "ZDExOmFjdGl2ZV90aW1laTFlMTA6YWRkZWRfdGltZWkxNzk4MTU2NDQyZTEwOmFsbG9jYXRpb242OnNwYXJzZTE1OmFwcGx5X2lwX2ZpbHRlcmkxZTEyOmF1dG9fbWFuYWdlZGkwZTE0OmNvbXBsZX" +
            "RlZF90aW1laTE3OTgxNTY0NDJlMTM6Y3JlYXRpb24gZGF0ZWkxNzk4MTU2NDQyZTExOmRpc2FibGVfZGh0aTBlMTE6ZGlzYWJsZV9sc2RpMGUxMTpkaXNhYmxlX3BleGkwZTE3OmRpc2FibGVfdjFf" +
            "aGFzaGVzaTBlMTk6ZG93bmxvYWRfcmF0ZV9saW1pdGktMWUxMTpmaWxlLWZvcm1hdDIyOmxpYnRvcnJlbnQgcmVzdW1lIGZpbGUxMjpmaWxlLXZlcnNpb25pMmUxMzpmaW5pc2hlZF90aW1laTFlMz" +
            "ppMnBpMGU0OmluZm9kNTpmaWxlc2xkNjpsZW5ndGhpNzAwMDBlNDpwYXRobDE6YmVlZDY6bGVuZ3RoaTEwZTQ6cGF0aGwxOmNlZWQ2Omxlbmd0aGk0MDAwMGU0OnBhdGhsMTphZWVlNDpuYW1lMTA6" +
            "dXNlcnBhdXNlZDEyOnBpZWNlIGxlbmd0aGkzMjc2OGU2OnBpZWNlczgwOgk9RMuIybXAZ+molWKorR87yfQFAe1ywVxDZiPUdOF+pQ+u3uJZT4z+g2df/ydVSvX8APrG585oUObyxFiEnd1wJZdfwr" +
            "M4bVYMB+RhtADJZTk6aW5mby1oYXNoMjA6zh2Iu3zVzcF934D6U+r5uvKSsx8xMDppbmZvLWhhc2gyMzI6AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAxMzpsYXN0X2Rvd25sb2FkaTBl" +
            "MTg6bGFzdF9zZWVuX2NvbXBsZXRlaTBlMTE6bGFzdF91cGxvYWRpMGUxODpsaWJ0b3JyZW50LXZlcnNpb243OjIuMS4zLjAxNTptYXhfY29ubmVjdGlvbnNpMTY3NzcyMTVlMTE6bWF4X3VwbG9hZH" +
            "NpMTY3NzcyMTVlNDpuYW1lMTA6dXNlcnBhdXNlZDEyOm51bV9jb21wbGV0ZWktMWUxNDpudW1fZG93bmxvYWRlZGktMWUxNDpudW1faW5jb21wbGV0ZWktMWUxMzpwYXJ0X2ZpbGVfZGlyMDo2OnBh" +
            "dXNlZGkxZTY6cGllY2VzMTrwMTY6cm9vdF9jZXJ0aWZpY2F0ZTA6OTpzYXZlX3BhdGgxMDovZG93bmxvYWRzOTpzZWVkX21vZGVpMGUxMjpzZWVkaW5nX3RpbWVpMWUxOTpzZXF1ZW50aWFsX2Rvd2" +
            "5sb2FkaTBlMTA6c2hhcmVfbW9kZWkwZTE1OnN0b3Bfd2hlbl9yZWFkeWkwZTEzOnN1cGVyX3NlZWRpbmdpMGUxNjp0b3RhbF9kb3dubG9hZGVkaTBlMTQ6dG90YWxfdXBsb2FkZWRpMGU4OnRyYWNr" +
            "ZXJzbGwyMDpodHRwOi8vMTI3LjAuMC4xOjEvYWVsMTc6dWRwOi8vMTI3LjAuMC4xOjJlZTExOnVwbG9hZF9tb2RlaTBlMTc6dXBsb2FkX3JhdGVfbGltaXRpLTFlODp1cmwtbGlzdGxlZQ=="
        const val LIBTORRENT_LIMITS =
            "ZDExOmFjdGl2ZV90aW1laTFlMTA6YWRkZWRfdGltZWkxNzk4MTU2NDQ5ZTEwOmFsbG9jYXRpb242OnNwYXJzZTE1OmFwcGx5X2lwX2ZpbHRlcmkxZTEyOmF1dG9fbWFuYWdlZGkxZTE0OmNvbXBsZX" +
            "RlZF90aW1laTE3OTgxNTY0NDllMTM6Y3JlYXRpb24gZGF0ZWkxNzk4MTU2NDQ5ZTExOmRpc2FibGVfZGh0aTBlMTE6ZGlzYWJsZV9sc2RpMGUxMTpkaXNhYmxlX3BleGkwZTE3OmRpc2FibGVfdjFf" +
            "aGFzaGVzaTBlMTk6ZG93bmxvYWRfcmF0ZV9saW1pdGk2MDAwZTExOmZpbGUtZm9ybWF0MjI6bGlidG9ycmVudCByZXN1bWUgZmlsZTEyOmZpbGUtdmVyc2lvbmkyZTEzOmZpbmlzaGVkX3RpbWVpMW" +
            "UzOmkycGkwZTQ6aW5mb2Q1OmZpbGVzbGQ2Omxlbmd0aGk3MDAwMGU0OnBhdGhsMTpiZWVkNjpsZW5ndGhpMTBlNDpwYXRobDE6Y2VlZDY6bGVuZ3RoaTQwMDAwZTQ6cGF0aGwxOmFlZWU0Om5hbWU2" +
            "OmxpbWl0czEyOnBpZWNlIGxlbmd0aGkzMjc2OGU2OnBpZWNlczgwOgk9RMuIybXAZ+molWKorR87yfQFAe1ywVxDZiPUdOF+pQ+u3uJZT4z+g2df/ydVSvX8APrG585oUObyxFiEnd1wJZdfwrM4bV" +
            "YMB+RhtADJZTk6aW5mby1oYXNoMjA64i4m/uOTTTiu+6BUaOAiylZkmeIxMDppbmZvLWhhc2gyMzI6AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAxMzpsYXN0X2Rvd25sb2FkaTBlMTg6" +
            "bGFzdF9zZWVuX2NvbXBsZXRlaTBlMTE6bGFzdF91cGxvYWRpMGUxODpsaWJ0b3JyZW50LXZlcnNpb243OjIuMS4zLjAxNTptYXhfY29ubmVjdGlvbnNpMzNlMTE6bWF4X3VwbG9hZHNpNGU0Om5hbW" +
            "U2OmxpbWl0czEyOm51bV9jb21wbGV0ZWktMWUxNDpudW1fZG93bmxvYWRlZGktMWUxNDpudW1faW5jb21wbGV0ZWktMWUxMzpwYXJ0X2ZpbGVfZGlyMDo2OnBhdXNlZGkwZTY6cGllY2VzMTrwMTY6" +
            "cm9vdF9jZXJ0aWZpY2F0ZTA6OTpzYXZlX3BhdGgxMDovZG93bmxvYWRzOTpzZWVkX21vZGVpMGUxMjpzZWVkaW5nX3RpbWVpMWUxOTpzZXF1ZW50aWFsX2Rvd25sb2FkaTBlMTA6c2hhcmVfbW9kZW" +
            "kwZTE1OnN0b3Bfd2hlbl9yZWFkeWkwZTEzOnN1cGVyX3NlZWRpbmdpMGUxNjp0b3RhbF9kb3dubG9hZGVkaTBlMTQ6dG90YWxfdXBsb2FkZWRpMGU4OnRyYWNrZXJzbGwyMDpodHRwOi8vMTI3LjAu" +
            "MC4xOjEvYWVsMTc6dWRwOi8vMTI3LjAuMC4xOjJlZTExOnVwbG9hZF9tb2RlaTBlMTc6dXBsb2FkX3JhdGVfbGltaXRpNTAwMGU4OnVybC1saXN0bGVl"
    }
}
