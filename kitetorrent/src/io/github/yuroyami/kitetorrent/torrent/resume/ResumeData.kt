package io.github.yuroyami.kitetorrent.torrent.resume

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.Version
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.picker.DownloadPriority
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.RelativePath
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions

/**
 * Fast-resume (de)serialisation: the pure-Kotlin port of libtorrent's
 * `write_resume_data()` (src/write_resume_data.cpp) and `read_resume_data()`
 * (src/read_resume_data.cpp).
 *
 * Resume data is a bencoded dictionary tagged `"file-format" = "libtorrent resume
 * file"` that captures everything needed to re-add a torrent without re-checking it:
 * the info-hash(es), the embedded `info` dictionary (when metadata is present), the
 * `pieces` bitmask, partially-downloaded pieces, trackers, web seeds, peers,
 * priorities, accumulated stats and the torrent flags. [write] produces those bytes
 * from an [ResumeSnapshot]; [read] parses them back into one.
 *
 * The field names and value encodings are byte-for-byte those libtorrent uses, so a
 * file written here can be loaded by libtorrent and vice versa. For example, the
 * `pieces` string is one byte per piece with bit 0 = "have" and bit 1 = "verified",
 * and a peer list is the concatenation of `address-bytes ++ big-endian-uint16-port`.
 *
 * These keys are our own, and libtorrent ignores them: `complete_sent`, `tracker_key`,
 * `file_fingerprints`, `share_ratio_limit`, `seed_time_limit`, `snapshot_version`, and the `piece layers`
 * of a torrent file. The last one is there in place of the `trees` of libtorrent, which take one
 * character for every node of a merkle tree. They are neither written nor read.
 */
object ResumeData {

    /** The magic value of the `file-format` key. */
    const val FILE_FORMAT: String = "libtorrent resume file"

    /** The `file-version` this writer emits (libtorrent's current value). */
    const val FILE_VERSION: Long = 1

    /**
     * The version of what KiteTorrent puts into a file, in `snapshot_version`. Files without one are
     * from libtorrent, or from KiteTorrent before there was one. In those of libtorrent `paused` only
     * means the user if the torrent takes no turns. In the old ones of KiteTorrent it means nothing, and
     * neither do the limits on the rates, the trackers, the web seeds and the switches for the DHT, for
     * peer exchange and for the queue: nothing went by them.
     */
    const val SNAPSHOT_VERSION: Long = 1

    /** What libtorrent writes for no limit on the number of connections or uploads. */
    private const val UNLIMITED: Int = (1 shl 24) - 1

    /** The most files that params without metadata can speak of. */
    private const val MAX_FILES: Int = 500_000

    // ---- write ---------------------------------------------------------------

    /**
     * Serialise [snapshot] to fast-resume bytes: the port of `write_resume_data_buf`
     * (`bencode(write_resume_data(snapshot))`).
     */
    fun write(snapshot: ResumeSnapshot): ByteArray = Bencode.encode(writeEntry(snapshot))

    /**
     * Build the resume-data [Entry] dictionary for [snapshot]: the port of
     * `write_resume_data(add_torrent_params const&)`. Throws [IllegalArgumentException] for what [read]
     * would refuse, so that it is noticed while the progress is not lost yet.
     */
    fun writeEntry(snapshot: ResumeSnapshot): Entry {
        problemOf(snapshot)?.let { throw IllegalArgumentException(it) }
        val ret = Entry.dict()
        val d = ret.dict()

        d["file-format"] = Entry.of(FILE_FORMAT)
        d["file-version"] = Entry.of(FILE_VERSION)
        d["libtorrent-version"] = Entry.of(Version.LIBTORRENT_VERSION)
        d["snapshot_version"] = Entry.of(SNAPSHOT_VERSION)

        val history = snapshot.history
        d["total_uploaded"] = Entry.of(history.totalUploaded)
        d["total_downloaded"] = Entry.of(history.totalDownloaded)

        d["active_time"] = Entry.of(history.activeSeconds.toLong())
        d["finished_time"] = Entry.of(history.finishedSeconds.toLong())
        d["seeding_time"] = Entry.of(history.seedingSeconds.toLong())
        d["last_seen_complete"] = Entry.of(history.lastSeenCompleteAt)
        d["last_download"] = Entry.of(history.lastDownloadAt)
        d["last_upload"] = Entry.of(history.lastUploadAt)
        d["added_time"] = Entry.of(history.addedAt)
        d["completed_time"] = Entry.of(history.completedAt)

        d["num_complete"] = Entry.of(history.seeds.toLong())
        d["num_incomplete"] = Entry.of(history.leechers.toLong())

        // flags written as 0/1 integers (bencode has no bool; libtorrent's entry(bool)
        // stores an int).
        val options = snapshot.options
        d["paused"] = boolEntry(snapshot.isPaused)
        d["auto_managed"] = boolEntry(options.isAutoManaged)
        d["super_seeding"] = boolEntry(options.superSeeding)
        d["sequential_download"] = boolEntry(options.sequentialDownload)
        d["disable_dht"] = boolEntry(!options.useDht)
        d["disable_pex"] = boolEntry(!options.usePeerExchange)
        if (options.shareRatioLimit != 0) d["share_ratio_limit"] = Entry.of(options.shareRatioLimit.toLong())
        if (options.seedTimeLimitSeconds != 0) d["seed_time_limit"] = Entry.of(options.seedTimeLimitSeconds.toLong())

        // whether a `completed` tracker announce was already sent (per-endpoint
        // complete_sent / torrent::m_complete_sent). Not a libtorrent resume key, but an
        // additive 0/1 flag libtorrent harmlessly ignores; preserved for lossless resume.
        d["complete_sent"] = boolEntry(snapshot.completeSent)
        if (snapshot.trackerKey != 0) d["tracker_key"] = Entry.of(snapshot.trackerKey.toLong())

        d["save_path"] = Entry.of(snapshot.savePath)

        if (snapshot.name.isNotEmpty()) d["name"] = Entry.of(snapshot.name)

        // info-hash(es): the raw 20-/32-byte digests. libtorrent always writes the
        // value-typed v1/v2 hashes; we write whichever we actually know (from the
        // explicit fields or the parsed [ti]) and omit an unknown one rather than
        // emitting an all-zero digest that read() would mistake for a real hash.
        val v1 = snapshot.infoHashV1 ?: snapshot.torrent?.infoHashV1
        val v2 = snapshot.infoHashV2 ?: snapshot.torrent?.infoHashV2
        if (v1 != null) d["info-hash"] = Entry.of(v1.toByteArray())
        if (v2 != null) d["info-hash2"] = Entry.of(v2.toByteArray())

        // embed the info dictionary verbatim when we have its raw bytes.
        val torrent = snapshot.torrent
        if (torrent != null) {
            d["info"] = Entry.Preformatted(torrent.infoBytes)
            torrent.comment?.takeIf { it.isNotEmpty() }?.let { d["comment"] = Entry.of(it) }
            torrent.creationDate?.takeIf { it != 0L }?.let { d["creation date"] = Entry.of(it) }
            torrent.createdBy?.takeIf { it.isNotEmpty() }?.let { d["created by"] = Entry.of(it) }
            // The same key as in a torrent file. Without it a magnet link would have to ask peers again.
            torrent.pieceLayersEntry()?.let { d["piece layers"] = it }
        }

        // unfinished pieces: a list of {piece, bitmask} dicts, in ascending piece order
        // (a std::map is ordered; we sort to match).
        if (snapshot.unfinishedPieces.isNotEmpty()) {
            val up = Entry.list()
            for (pieceIdx in snapshot.unfinishedPieces.keys.sorted()) {
                val bf = snapshot.unfinishedPieces.getValue(pieceIdx)
                val pieceStruct = Entry.dict()
                pieceStruct.dict()["piece"] = Entry.of(pieceIdx.toLong())
                // bitmask is rounded up to whole bytes: (bits + 7) / 8.
                pieceStruct.dict()["bitmask"] = Entry.of(bf.data())
                up.items.add(pieceStruct)
            }
            d["unfinished"] = up
        }

        // Both are only there if they are known. An empty list says that there are none. The metadata does
        // not include them, so those of the torrent would be lost.
        (snapshot.trackers ?: torrent?.trackers)?.let { tiers -> d["trackers"] = Entry.ListEntry(tiers.mapTo(ArrayList(), ::textList)) }
        (snapshot.webSeeds ?: torrent?.webSeeds)?.let { d["url-list"] = textList(it) }

        // DHT bootstrap nodes: a list of [host, port] pairs (the `nodes` key, as in
        // write_torrent_file). Emitted only when present so old/empty data is unaffected.
        if (snapshot.dhtNodes.isNotEmpty()) {
            val nodes = Entry.list()
            for ((host, port) in snapshot.dhtNodes) {
                val node = Entry.list()
                node.items.add(Entry.of(host))
                node.items.add(Entry.of(port.toLong()))
                nodes.items.add(node)
            }
            d["nodes"] = nodes
        }

        // one byte for each piece, in which the first bit says that we have it
        d["pieces"] = Entry.of(ByteArray(snapshot.havePieces.size()) { if (snapshot.havePieces.getBit(it)) 1 else 0 })

        if (snapshot.fileFingerprints.isNotEmpty()) {
            d["file_fingerprints"] = textList(snapshot.fileFingerprints)
        }

        // renamed (mapped) files: a list indexed by file index; gaps are empty strings.
        if (snapshot.renamedFiles.isNotEmpty()) {
            val maxIdx = snapshot.renamedFiles.keys.max()
            val fl = Entry.list()
            for (idx in 0..maxIdx) fl.items.add(Entry.of(snapshot.renamedFiles[idx] ?: ""))
            d["mapped_files"] = fl
        }

        // peers / banned peers, split by address family into the *6 variants.
        encodePeers(snapshot.peers)?.let { (v4, v6) ->
            if (v4 != null) d["peers"] = Entry.of(v4)
            if (v6 != null) d["peers6"] = Entry.of(v6)
        }
        encodePeers(snapshot.bannedPeers)?.let { (v4, v6) ->
            if (v4 != null) d["banned_peers"] = Entry.of(v4)
            if (v6 != null) d["banned_peers6"] = Entry.of(v6)
        }

        // -1 is what libtorrent writes for no limit on a rate, and what we write for a number that is left open
        fun rate(limit: Int) = Entry.of(if (limit == 0) -1L else limit.toLong())
        d["upload_rate_limit"] = rate(options.uploadLimit)
        d["download_rate_limit"] = rate(options.downloadLimit)
        d["max_connections"] = Entry.of(options.maxConnections?.toLong() ?: -1L)
        d["max_uploads"] = Entry.of(options.maxUploads?.let { if (it < 0) UNLIMITED.toLong() else it.toLong() } ?: -1L)

        if (snapshot.filePriorities.isNotEmpty()) {
            val prio = Entry.list()
            for (p in snapshot.filePriorities) prio.items.add(Entry.of(p.toLong()))
            d["file_priority"] = prio
        }

        if (snapshot.piecePriorities.isNotEmpty()) {
            val prio = ByteArray(snapshot.piecePriorities.size) { snapshot.piecePriorities[it].toByte() }
            d["piece_priority"] = Entry.of(prio)
        }

        return ret
    }

    // ---- read ----------------------------------------------------------------

    /**
     * Parse fast-resume [buffer] into an [ResumeSnapshot]: the port of the throwing
     * `read_resume_data(span<char const>, ...)` overload. Throws [TorrentException] on a
     * malformed or non-resume buffer (wrong/absent `file-format` tag, missing info-hash,
     * or a mismatching embedded info dict).
     *
     * It also throws if the progress, the priorities or the names cannot belong to this torrent. Then
     * nothing in it can be relied on, and checking the files again is the way out. A number that is only
     * out of range, such as a time or a limit, is replaced by the nearest one that is not, and an address
     * that cannot be one is left out.
     *
     * That the data is plausible does not make it true. Whoever could have changed it can claim any
     * piece. If it comes from somewhere else, authenticate it first or have all pieces checked.
     */
    fun read(buffer: ByteArray): ResumeSnapshot {
        val rd = Bdecode.decodePrefixOrNull(buffer, BdecodeLimits.RESUME)?.node
            ?: throw TorrentException(LibtorrentError.PARSE_FAILED)
        return readNode(rd)
    }

    /**
     * Parse an already-decoded resume-data node: the port of
     * `read_resume_data(bdecode_node const&, ...)`.
     */
    fun readNode(rd: BdecodeNode): ResumeSnapshot {
        if (rd.type != BdecodeNode.Type.DICT) throw TorrentException(LibtorrentError.NOT_A_DICTIONARY)

        if (rd.dictFindStringValue("file-format") != FILE_FORMAT) {
            throw TorrentException(LibtorrentError.INVALID_FILE_TAG)
        }

        val fileVersion = rd.dictFindIntValue("file-version", 1)
        if (fileVersion != 1L && fileVersion != 2L) {
            throw TorrentException(LibtorrentError.INVALID_FILE_TAG)
        }

        val snapshotVersion = rd.dictFindIntValue("snapshot_version", 0)
        if (snapshotVersion !in 0..SNAPSHOT_VERSION) invalid("this was saved by a newer version of KiteTorrent")

        val infoHashBytes = rd.dictFindStringBytes("info-hash")
        val infoHash2Bytes = rd.dictFindStringBytes("info-hash2")
        val v1Len = infoHashBytes?.size ?: 0
        val v2Len = infoHash2Bytes?.size ?: 0
        if (v1Len != Sha1Hash.SIZE && v2Len != Sha256Hash.SIZE) {
            throw TorrentException(LibtorrentError.MISSING_INFO_HASH)
        }

        val name = rd.dictFindStringValue("name")

        // libtorrent always writes both, and all zeros for the one that the torrent does not have
        var infoHashV1 = if (v1Len == Sha1Hash.SIZE) Sha1Hash.of(infoHashBytes!!).takeIf { it != Sha1Hash.ZERO } else null
        var infoHashV2 = if (v2Len == Sha256Hash.SIZE) Sha256Hash.of(infoHash2Bytes!!).takeIf { it != Sha256Hash.ZERO } else null
        if (infoHashV1 == null && infoHashV2 == null) throw TorrentException(LibtorrentError.MISSING_INFO_HASH)

        // an embedded info dict: verify it matches the declared hash(es) before adopting
        // it, exactly like read_resume_data.
        var ti: TorrentInfo? = null
        val infoNode = rd.dictFindDict("info")
        if (infoNode.isValid) {
            val raw = infoNode.dataSection()
            val parsed = TorrentInfo.build(Bdecode.decodeExact(Bencode.encode(synthRoot(raw, rd)), BdecodeLimits.RESUME).node, needsPieceLayers = false)
            val matchesV1 = infoHashV1 == null || parsed.infoHashV1 == infoHashV1
            val matchesV2 = infoHashV2 == null || parsed.infoHashV2 == infoHashV2
            if (matchesV1 && matchesV2) {
                ti = parsed
                // adopt the hashes the metadata actually carries when we didn't have them.
                if (infoHashV1 == null) infoHashV1 = parsed.infoHashV1
                if (infoHashV2 == null) infoHashV2 = parsed.infoHashV2
            } else {
                throw TorrentException(LibtorrentError.MISMATCHING_INFO_HASH)
            }
        }

        // DHT bootstrap nodes: a list of [host, port] pairs (the `nodes` key).
        val dhtNodes = ArrayList<Pair<String, Int>>()
        val nodesNode = rd.dictFindList("nodes")
        if (nodesNode.isValid) {
            for (i in 0 until nodesNode.listSize()) {
                val node = nodesNode.listAt(i)
                if (node.type != BdecodeNode.Type.LIST || node.listSize() < 2) continue
                val host = node.listStringValueAt(0)
                val port = node.listIntValueAt(1)
                if (host.isNotEmpty() && port in 1..65535) dhtNodes.add(host to port.toInt())
            }
        }

        val completeSent = rd.dictFindIntValue("complete_sent", 0) != 0L
        val trackerKey = rd.dictFindIntValue("tracker_key", 0).let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else 0 }

        val history = TorrentHistory(
            totalUploaded = rd.longFrom0("total_uploaded"),
            totalDownloaded = rd.longFrom0("total_downloaded"),
            activeSeconds = rd.intFrom("active_time", 0),
            finishedSeconds = rd.intFrom("finished_time", 0),
            seedingSeconds = rd.intFrom("seeding_time", 0),
            addedAt = rd.longFrom0("added_time"),
            completedAt = rd.longFrom0("completed_time"),
            lastDownloadAt = rd.longFrom0("last_download"),
            lastUploadAt = rd.longFrom0("last_upload"),
            lastSeenCompleteAt = rd.longFrom0("last_seen_complete"),
            seeds = rd.intFrom("num_complete", TorrentHistory.UNKNOWN),
            leechers = rd.intFrom("num_incomplete", TorrentHistory.UNKNOWN),
        )

        fun isSet(key: String, default: Boolean = false) = rd.dictFindIntValue(key, if (default) 1 else 0) != 0L
        // Before there were versions, KiteTorrent wrote this and libtorrent never did. Those files have
        // options in them that nothing went by at the time, and that must not begin to count now.
        val isOldOwn = snapshotVersion == 0L && rd.dictFind("complete_sent").isValid
        val maxUploads = rd.dictFindIntValue("max_uploads", -1)
        val options = TorrentRuntimeOptions(
            maxConnections = rd.intFrom("max_connections", 0).takeIf { it > 0 },
            maxUploads = when {
                maxUploads < 0 || maxUploads == 0L && snapshotVersion == 0L -> null
                maxUploads >= UNLIMITED -> TorrentRuntimeOptions.NO_LIMIT
                else -> maxUploads.toInt()
            },
            uploadLimit = if (isOldOwn) 0 else rd.intFrom("upload_rate_limit", 0),
            downloadLimit = if (isOldOwn) 0 else rd.intFrom("download_rate_limit", 0),
            sequentialDownload = isSet("sequential_download"),
            superSeeding = isSet("super_seeding"),
            useDht = isOldOwn || !isSet("disable_dht"),
            usePeerExchange = isOldOwn || !isSet("disable_pex"),
            isAutoManaged = isOldOwn || isSet("auto_managed", default = true),
            shareRatioLimit = rd.intFrom("share_ratio_limit", 0),
            seedTimeLimitSeconds = rd.intFrom("seed_time_limit", 0),
        )
        // libtorrent also pauses those that wait for their turn, and the user only one that takes no turns
        val isPaused = isSet("paused") && (snapshotVersion > 0 || !options.isAutoManaged)

        // What would change what the torrent does, and what nobody here would do.
        val unsupported = ArrayList<String>()
        for (key in listOf("seed_mode", "upload_mode", "share_mode", "stop_when_ready", "i2p")) if (isSet(key)) unsupported += key
        if (!isSet("apply_ip_filter", default = true)) unsupported += "apply_ip_filter"
        if (rd.dictFindStringValue("allocation") in listOf("allocate", "full")) unsupported += "allocation"
        if (rd.dictFindList("httpseeds").let { it.isValid && it.listSize() > 0 }) unsupported += "httpseeds"

        val savePath = rd.dictFindStringValue("save_path")

        // mapped (renamed) files
        val renamedFiles = LinkedHashMap<Int, String>()
        val mappedFiles = rd.dictFindList("mapped_files")
        if (mappedFiles.isValid) {
            for (i in 0 until mappedFiles.listSize()) {
                val newName = mappedFiles.listStringValueAt(i)
                if (newName.isEmpty()) continue
                renamedFiles[i] = newName
            }
        }

        val filePriorities = ArrayList<Int>()
        val filePriorityNode = rd.dictFindList("file_priority")
        if (filePriorityNode.isValid) {
            for (i in 0 until filePriorityNode.listSize()) {
                val raw = filePriorityNode.listIntValueAt(i, DownloadPriority.DEFAULT_PRIORITY.toLong())
                filePriorities.add(clampPriority(raw))
            }
        }

        val trackersNode = rd.dictFindList("trackers")
        val trackers = if (!trackersNode.isValid || isOldOwn) null else List(trackersNode.listSize()) { textsOf(trackersNode.listAt(it)) }.filter { it.isNotEmpty() }
        val webSeeds = rd.dictFindList("url-list").takeIf { it.isValid }?.let(::textsOf)?.takeIf { snapshotVersion > 0 || !isOldOwn && it.isNotEmpty() }

        // pieces bitmask
        var havePieces = Bitfield()
        val piecesNode = rd.dictFindString("pieces")
        if (piecesNode.isValid) {
            val bytes = piecesNode.stringBytes()
            if (fileVersion == 1L) {
                val len = bytes.size
                if (len > FileStorage.MAX_PIECES) invalid("a piece map has $len pieces")
                havePieces.resize(len)
                for (i in 0 until len) if ((bytes[i].toInt() and 1) != 0) havePieces.setBit(i)
            } else {
                // file-version 2: a packed have-bitfield, 8 pieces per byte.
                havePieces = bitsOf(bytes, ti?.numPieces) ?: invalid("a piece map has ${bytes.size} bytes")
            }
        }

        // piece priorities
        val piecePriorities = ArrayList<Int>()
        val piecePriorityNode = rd.dictFindString("piece_priority")
        if (piecePriorityNode.isValid) {
            val bytes = piecePriorityNode.stringBytes()
            for (b in bytes) piecePriorities.add(clampPriority(b.toLong() and 0xFF))
        }

        // peers / banned peers
        val peers = ArrayList<Endpoint>()
        decodePeersV4(rd.dictFindString("peers"), peers)
        decodePeersV6(rd.dictFindString("peers6"), peers)
        val bannedPeers = ArrayList<Endpoint>()
        decodePeersV4(rd.dictFindString("banned_peers"), bannedPeers)
        decodePeersV6(rd.dictFindString("banned_peers6"), bannedPeers)

        // unfinished pieces
        val unfinishedPieces = LinkedHashMap<Int, Bitfield>()
        val unfinishedNode = rd.dictFindList("unfinished")
        if (unfinishedNode.isValid) {
            for (i in 0 until unfinishedNode.listSize()) {
                val e = unfinishedNode.listAt(i)
                if (e.type != BdecodeNode.Type.DICT) continue
                val number = e.dictFindIntValue("piece", -1)
                if (number !in 0 until (ti?.numPieces ?: FileStorage.MAX_PIECES)) invalid("there is no piece $number")
                val piece = number.toInt()
                val bitmask = e.dictFindStringBytes("bitmask") ?: continue
                if (bitmask.isEmpty()) continue
                val blocks = ti?.let { (it.storage.pieceSize(piece) + FileStorage.DEFAULT_BLOCK_SIZE - 1) / FileStorage.DEFAULT_BLOCK_SIZE }
                // libtorrent writes as many bits for a last piece that is shorter as for any other
                val usual = ti?.let { bytesFor((it.pieceLength + FileStorage.DEFAULT_BLOCK_SIZE - 1) / FileStorage.DEFAULT_BLOCK_SIZE) }
                val own = if (blocks != null && bitmask.size == usual) bitmask.copyOf(bytesFor(blocks)) else bitmask
                unfinishedPieces[piece] = bitsOf(own, blocks) ?: invalid("piece $piece does not have ${bitmask.size} bytes of blocks")
            }
        }

        val fingerprintNode = rd.dictFindList("file_fingerprints")
        val fileFingerprints = List(if (fingerprintNode.isValid) fingerprintNode.listSize() else 0) { fingerprintNode.listStringValueAt(it) }

        return ResumeSnapshot(
            torrent = ti,
            infoHashV1 = infoHashV1,
            infoHashV2 = infoHashV2,
            name = name,
            savePath = savePath,
            trackers = trackers,
            webSeeds = webSeeds,
            dhtNodes = dhtNodes,
            peers = peers,
            bannedPeers = bannedPeers,
            filePriorities = filePriorities,
            piecePriorities = piecePriorities,
            havePieces = havePieces,
            unfinishedPieces = unfinishedPieces,
            renamedFiles = renamedFiles,
            fileFingerprints = fileFingerprints,
            options = options,
            isPaused = isPaused,
            history = history,
            completeSent = completeSent,
            trackerKey = trackerKey,
            unsupported = unsupported,
        ).also { snapshot -> problemOf(snapshot)?.let(::invalid) }
    }

    // ---- helpers -------------------------------------------------------------

    private fun textList(texts: List<String>): Entry = Entry.ListEntry(texts.mapTo(ArrayList()) { Entry.of(it) })

    /** The texts in a list, without what is empty or something else. */
    private fun textsOf(list: BdecodeNode): List<String> =
        if (list.type != BdecodeNode.Type.LIST) emptyList() else List(list.listSize(), list::listStringValueAt).filter { it.isNotEmpty() }

    private fun boolEntry(b: Boolean): Entry = Entry.of(if (b) 1L else 0L)

    /** The number at [key], or [least] if there is none or a smaller one. A larger one than fits becomes the largest. */
    private fun BdecodeNode.intFrom(key: String, least: Int): Int = dictFindIntValue(key, least.toLong()).coerceIn(least.toLong(), Int.MAX_VALUE.toLong()).toInt()

    private fun BdecodeNode.longFrom0(key: String): Long = dictFindIntValue(key, 0).coerceAtLeast(0)

    /** What in [snapshot] cannot be, or null. Without metadata only the limits of any torrent count. */
    private fun problemOf(snapshot: ResumeSnapshot): String? {
        val storage = snapshot.torrent?.storage
        val pieces = storage?.numPieces
        val maxPieces = pieces ?: FileStorage.MAX_PIECES
        val maxFiles = storage?.numFiles ?: MAX_FILES
        val have = snapshot.havePieces.size()
        if (have > maxPieces || pieces != null && have != 0 && have != pieces) return "a piece map has $have pieces"
        if (snapshot.piecePriorities.size > maxPieces) return "there are priorities for ${snapshot.piecePriorities.size} pieces"
        if (snapshot.filePriorities.size > maxFiles) return "there are priorities for ${snapshot.filePriorities.size} files"
        for (priority in snapshot.filePriorities + snapshot.piecePriorities) {
            if (priority !in DownloadPriority.DONT_DOWNLOAD..DownloadPriority.TOP_PRIORITY) return "a priority cannot be $priority"
        }
        for ((piece, blocks) in snapshot.unfinishedPieces) {
            if (piece !in 0 until maxPieces) return "there is no piece $piece"
            val length = storage?.pieceSize(piece) ?: FileStorage.MAX_PIECE_LENGTH
            val most = bytesFor((length + FileStorage.DEFAULT_BLOCK_SIZE - 1) / FileStorage.DEFAULT_BLOCK_SIZE)
            if (blocks.numBytes() > most || storage != null && blocks.numBytes() != most) return "piece $piece does not have ${blocks.size()} blocks"
        }
        for ((file, name) in snapshot.renamedFiles) {
            if (file !in 0 until maxFiles) return "there is no file $file"
            RelativePath.problemOf(name)?.let { return it }
        }
        val fingerprints = snapshot.fileFingerprints
        if (fingerprints.size > maxFiles || storage != null && fingerprints.isNotEmpty() && fingerprints.size != maxFiles) {
            return "there are fingerprints for ${fingerprints.size} files"
        }
        return null
    }

    private fun bytesFor(bits: Int): Int = (bits + 7) / 8

    /** [bytes] as the bits of [size] things, or of as many as fit if that is not known. Null if it is the wrong number of bytes. */
    private fun bitsOf(bytes: ByteArray, size: Int?): Bitfield? = when {
        size == null -> if (bytes.size > bytesFor(FileStorage.MAX_PIECES)) null else Bitfield.fromBytes(bytes, bytes.size * 8)
        bytes.size != bytesFor(size) -> null
        else -> Bitfield.fromBytes(bytes, size)
    }

    private fun invalid(what: String): Nothing = throw TorrentException(LibtorrentError.PARSE_FAILED, what)

    /** Clamp a raw priority into libtorrent's `[dont_download, top_priority]` range. */
    private fun clampPriority(v: Long): Int =
        v.coerceIn(DownloadPriority.DONT_DOWNLOAD.toLong(), DownloadPriority.TOP_PRIORITY.toLong()).toInt()

    /**
     * Encode a peer list into the (v4, v6) wire blobs. Returns null when [list] is empty
     * (so the keys are omitted entirely, as in C++). Either component may itself be null
     * when no peer of that family is present.
     */
    private fun encodePeers(list: List<Endpoint>): Pair<ByteArray?, ByteArray?>? {
        if (list.isEmpty()) return null
        val v4 = ByteArrayBuilder(32)
        val v6 = ByteArrayBuilder(32)
        var hasV4 = false
        var hasV6 = false
        for (p in list) {
            if (p.isV6) {
                writeEndpoint(v6, p); hasV6 = true
            } else {
                writeEndpoint(v4, p); hasV4 = true
            }
        }
        return (if (hasV4) v4.toByteArray() else null) to (if (hasV6) v6.toByteArray() else null)
    }

    /** `write_endpoint`: address bytes in network order, then the port as big-endian uint16. */
    private fun writeEndpoint(out: ByteArrayBuilder, e: Endpoint) {
        out.append(e.address.bytes)
        out.append(((e.port ushr 8) and 0xFF).toByte())
        out.append((e.port and 0xFF).toByte())
    }

    private fun decodePeersV4(node: BdecodeNode, into: MutableList<Endpoint>) =
        decodePeers(node, 4, into)

    private fun decodePeersV6(node: BdecodeNode, into: MutableList<Endpoint>) =
        decodePeers(node, 16, into)

    /**
     * Read a packed peer blob of fixed-width entries (`addrLen` address bytes + 2 port
     * bytes), the port of the `read_v4_endpoint` / `read_v6_endpoint` loops. Trailing
     * bytes that don't form a whole entry are ignored, matching the C++ stride loop.
     */
    private fun decodePeers(node: BdecodeNode, addrLen: Int, into: MutableList<Endpoint>) {
        if (!node.isValid) return
        val bytes = node.stringBytes()
        val stride = addrLen + 2
        var off = 0
        while (off + stride <= bytes.size) {
            // The address is `addrLen` raw bytes; reformatting them as text and parsing
            // round-trips through [PeerAddress] and always succeeds for a 4- or 16-byte
            // input, but stay defensive and just skip an entry that somehow doesn't.
            val addr = PeerAddress.parseOrNull(addrToString(bytes, off, addrLen))
            if (addr != null) {
                val port = ((bytes[off + addrLen].toInt() and 0xFF) shl 8) or
                    (bytes[off + addrLen + 1].toInt() and 0xFF)
                into.add(Endpoint(addr, port))
            }
            off += stride
        }
    }

    /** Format `len` raw address bytes at [off] as the dotted-quad / colon-hex text PeerAddress parses. */
    private fun addrToString(bytes: ByteArray, off: Int, len: Int): String {
        if (len == 4) {
            return buildString {
                for (i in 0 until 4) {
                    if (i > 0) append('.')
                    append(bytes[off + i].toInt() and 0xFF)
                }
            }
        }
        // IPv6: eight colon-separated 16-bit hex groups (no ::-compression needed; the
        // parser accepts the fully-expanded form).
        return buildString {
            for (g in 0 until 8) {
                if (g > 0) append(':')
                val hi = bytes[off + g * 2].toInt() and 0xFF
                val lo = bytes[off + g * 2 + 1].toInt() and 0xFF
                append(((hi shl 8) or lo).toString(16))
            }
        }
    }

    /**
     * Wrap the raw `info`-dict bytes [infoRaw] in a synthetic root dictionary so it can
     * be handed to [TorrentInfo.parse] (which needs a top-level dict containing `info`).
     * The surrounding `announce` / `announce-list` / `url-list` / `nodes` keys are copied
     * across from the resume node [rd] when present, so the resulting [TorrentInfo] also
     * carries the torrent-file-level trackers, web seeds and DHT nodes (resume-level
     * trackers/web-seeds are applied separately to the snapshot fields).
     */
    private fun synthRoot(infoRaw: ByteArray, rd: BdecodeNode): Entry {
        val root = Entry.dict()
        root.dict()["info"] = Entry.Preformatted(infoRaw)
        for (key in listOf("announce", "announce-list", "url-list", "nodes", "comment", "created by", "creation date", "piece layers")) {
            val n = rd.dictFind(key)
            if (n.isValid) root.dict()[key] = Entry.from(n)
        }
        return root
    }
}
