// Derived from libtorrent 2.0.12: src/torrent_info.cpp
// Copyright (c) 2003-2022, Arvid Norberg
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2016, 2019, Andrei Kurushin
// Copyright (c) 2016-2017, Pavel Pimenov
// Copyright (c) 2016-2019, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.frozen

/**
 * A parsed `.torrent` file. This is the pure-Kotlin counterpart of libtorrent's
 * `torrent_info` (torrent_info.cpp). Built from the bencoded bytes of a torrent, it
 * exposes the metadata a client needs: the name, the file list, piece geometry, the
 * trackers, and the info-hash or hashes.
 *
 * The **info-hash** is `SHA-1(info-dict)` for v1 (BEP 3) and `SHA-256(info-dict)`
 * for v2 (BEP 52); a hybrid torrent has both. Because [BdecodeNode.dataSection]
 * returns the exact bytes the `info` dictionary was parsed from, the hash is computed
 * over the original bytes and is byte-for-byte identical to every other client's.
 *
 * A torrent file can come from anyone, so one that parses is also consistent. The paths stay below
 * the directory of the torrent ([RelativePath]), the sizes and the number of pieces fit together,
 * and there is a hash for every piece. For v2, the `piece layers` are not part of what the info-hash
 * covers. They are only accepted if they lead to the root of their file, which is. A hybrid torrent
 * describes the same files twice, and both have to agree. Everything else throws a
 * [TorrentException] or a [io.github.yuroyami.kitetorrent.bencode.BdecodeException].
 */
public class TorrentInfo private constructor(
    /** The files and piece geometry. */
    public val storage: FileStorage,
    /** v1 info-hash (SHA-1 of the info dict), or null for a pure-v2 torrent. */
    public val infoHashV1: Sha1Hash?,
    /** v2 info-hash (SHA-256 of the info dict), or null for a v1-only torrent. */
    public val infoHashV2: Sha256Hash?,
    /** Concatenated 20-byte v1 piece hashes, or null if absent (pure v2). */
    private val piecesBlob: ByteArray?,
    /** Bencode `meta version` (2 for v2/hybrid, 1 for classic v1). */
    public val metaVersion: Int,
    /** True if the torrent is marked private (no DHT/PEX). */
    public val isPrivate: Boolean,
    /** Tracker tiers (BEP 12 announce-list); each inner list is a tier. */
    public val trackers: List<List<String>>,
    /** BEP 19 web seeds (`url-list`). */
    public val webSeeds: List<String>,
    /** DHT bootstrap nodes (`nodes`): host/port pairs. */
    public val dhtNodes: List<HostPort>,
    public val comment: String?,
    public val createdBy: String?,
    /** Creation time as a Unix timestamp (seconds), or null. */
    public val creationDate: Long?,
    /**
     * The `ssl-cert` of an SSL torrent (PEM), or null for any other. The peers of such a torrent only talk
     * to each other over TLS, with certificates that this one has signed. The engine cannot do that and
     * refuses the torrent.
     */
    public val sslCertificate: String?,
    /** The exact bytes of the `info` dictionary, see [infoBytes]. */
    private val info: ByteArray,
    /** The `piece layers` of BEP 52: for the root of a file the hashes of its pieces, one after the other. All are checked. */
    private val pieceLayers: Map<Sha256Hash, ByteArray>,
) {
    /**
     * The exact bytes of the `info` dictionary. This is the info-hash preimage, and what `ut_metadata`
     * serves to magnet peers. It is a copy, and can be large.
     */
    public val infoBytes: ByteArray get() = info.copyOf()

    /** The size of [infoBytes]. */
    public val infoSize: Int get() = info.size

    /** A copy of [length] of the [infoBytes], beginning at [offset]. */
    public fun infoBytes(offset: Int, length: Int): ByteArray {
        if (offset < 0 || length < 0 || length > info.size - offset) throw IndexOutOfBoundsException("$length bytes at $offset of ${info.size}")
        return info.copyOfRange(offset, offset + length)
    }

    public val name: String get() = storage.name
    public val pieceLength: Int get() = storage.pieceLength
    public val numPieces: Int get() = storage.numPieces
    public val totalSize: Long get() = storage.totalSize
    public val files: List<FileEntry> get() = storage.files
    public val numFiles: Int get() = storage.numFiles

    /** Which torrent this is. */
    public val id: TorrentId = TorrentId(infoHashV1, infoHashV2)

    public val isV1: Boolean get() = infoHashV1 != null
    public val isV2: Boolean get() = infoHashV2 != null
    public val isHybrid: Boolean get() = isV1 && isV2

    /** The v1 SHA-1 hash for piece [index], sliced from the `pieces` blob. */
    public fun pieceHashV1(index: Int): Sha1Hash? {
        val blob = piecesBlob ?: return null
        return if (index in 0 until numPieces) Sha1Hash.of(blob, index * Sha1Hash.SIZE) else null
    }

    /**
     * The v2 hash of piece [index]: the merkle root over its 16 KiB blocks. It comes from the
     * `piece layers`, or it is the root of the file if that has only one piece. Null if this is not a
     * v2 torrent, for a pad file, and if the piece layers are missing (see [hasPieceLayers]).
     */
    public fun pieceHashV2(index: Int): Sha256Hash? {
        if (!isV2 || index !in 0 until numPieces) return null
        val file = storage.fileForPiece(index)
        val root = files[file].piecesRoot ?: return null
        if (storage.fileNumPieces(file) == 1) return root
        val layer = pieceLayers[root] ?: return null
        return Sha256Hash.of(layer, (index - storage.firstPieceOf(file)) * Sha256Hash.SIZE)
    }

    /** The v2 hashes of all pieces of file [index], or null if it has only one piece or they are missing. */
    public fun pieceLayer(index: Int): List<Sha256Hash>? {
        val layer = pieceLayers[files[index].piecesRoot ?: return null] ?: return null
        return List(layer.size / Sha256Hash.SIZE) { Sha256Hash.of(layer, it * Sha256Hash.SIZE) }
    }

    /**
     * True if all v2 piece hashes are here, which is always so for a torrent file. Peers send only the
     * info dictionary for a magnet link, and it does not have them.
     */
    public val hasPieceLayers: Boolean = files.indices.all { !needsLayer(storage, it) || files[it].piecesRoot in pieceLayers }

    /**
     * The same torrent with the piece hashes [layers], which has the index of a file as the key. They
     * may come from anywhere: those that do not lead to the root of their file throw an
     * [IllegalArgumentException].
     */
    public fun withPieceLayers(layers: Map<Int, List<Sha256Hash>>): TorrentInfo {
        val all = HashMap(pieceLayers)
        for ((file, layer) in layers) {
            require(file in files.indices && needsLayer(storage, file)) { "file $file has no piece layer" }
            val root = files[file].piecesRoot!!
            require(layer.size == storage.fileNumPieces(file) && rootOf(layer, storage) == root) { "these are not the hashes of file $file" }
            all[root] = ByteArray(layer.size * Sha256Hash.SIZE).also { for ((i, hash) in layer.withIndex()) hash.toByteArray().copyInto(it, i * Sha256Hash.SIZE) }
        }
        return TorrentInfo(
            storage, infoHashV1, infoHashV2, piecesBlob, metaVersion, isPrivate, trackers, webSeeds, dhtNodes, comment, createdBy, creationDate, sslCertificate,
            info, all,
        )
    }

    /** The `piece layers` of a torrent file, with as many as there are, or null if there are none. */
    internal fun pieceLayersEntry(): Entry? {
        if (pieceLayers.isEmpty()) return null
        val entry = Entry.dict()
        for ((root, layer) in pieceLayers) entry.dict()[BencodeKey.of(root.toByteArray())] = Entry.of(layer.copyOf())
        return entry
    }

    /**
     * The 20-byte info-hash used on the wire (the BitTorrent handshake / peer routing): the
     * v1 hash when present, otherwise the v2 SHA-256 truncated to 20 bytes, exactly as
     * libtorrent forms the handshake hash for a v2-only torrent.
     */
    public fun wireInfoHash(): Sha1Hash = id.wire

    /**
     * The canonical info-hash hex for display/lookups: the v2 hash when present
     * (it's the stronger identity), otherwise the v1 hash.
     */
    public fun infoHashHex(): String = (infoHashV2 ?: infoHashV1)?.toHex() ?: ""

    /**
     * The announce tiers (BEP-12), preserved: each inner list is one tier, tried in order.
     * This is the same backing data as [trackers]; exposed under the libtorrent-aligned name
     * to make the tier structure explicit and to discourage flattening at parse time.
     */
    public val announceTiers: List<List<String>> get() = trackers

    /** A flat list of every tracker URL across all tiers (back-compat convenience). */
    public fun allTrackers(): List<String> = trackers.flatten()

    override fun toString(): String =
        "TorrentInfo(name=$name, files=$numFiles, size=$totalSize, pieces=$numPieces, " +
            "v1=${infoHashV1?.toHex()}, v2=${infoHashV2?.toHex()})"

    public companion object {
        /** Parse a `.torrent` file from its raw bencoded bytes. */
        public fun parse(torrentFileBytes: ByteArray): TorrentInfo =
            fromRoot(Bdecode.decodePrefix(torrentFileBytes, BdecodeLimits.METAINFO).node)

        /** Build from an already-decoded root torrent dictionary. */
        public fun fromRoot(root: BdecodeNode): TorrentInfo = build(root, needsPieceLayers = true)

        /**
         * Build from nothing but the bencoded info dictionary, as peers send it for a magnet link. For a
         * v2 torrent the piece layers may be missing then, see [hasPieceLayers].
         */
        public fun fromInfoDict(infoBytes: ByteArray, trackers: List<List<String>> = emptyList()): TorrentInfo {
            val root = Entry.dict()
            root["info"] = Entry.Preformatted(infoBytes)
            if (trackers.isNotEmpty()) {
                root["announce-list"] = Entry.ListEntry(trackers.mapTo(ArrayList()) { tier -> Entry.ListEntry(tier.mapTo(ArrayList()) { Entry.of(it) }) })
            }
            return build(Bdecode.decodeExact(Bencode.encode(root), BdecodeLimits.METAINFO).node, needsPieceLayers = false)
        }

        internal fun build(root: BdecodeNode, needsPieceLayers: Boolean): TorrentInfo {
            if (root.type != BdecodeNode.Kind.DICT) fail(LibtorrentError.TORRENT_IS_NO_DICT)
            val info = root.dictFindDict("info")
            if (!info.isValid) fail(if (root.dictFind("info").isValid) LibtorrentError.TORRENT_INFO_NO_DICT else LibtorrentError.TORRENT_MISSING_INFO)

            val version = info.dictFind("meta version").let { if (!it.isValid) 1L else if (it.type == BdecodeNode.Kind.INT) it.intValue() else -1L }
            if (version != 1L && version != 2L) fail(LibtorrentError.TORRENT_UNKNOWN_VERSION, "$version")
            val fileTree = info.dictFind("file tree")
            if (version == 1L && fileTree.isValid) fail(LibtorrentError.TORRENT_MISSING_META_VERSION)
            if (version == 2L && fileTree.type != BdecodeNode.Kind.DICT) fail(LibtorrentError.TORRENT_MISSING_FILE_TREE)
            val hasV2 = version == 2L
            val hasV1 = !hasV2 || listOf("pieces", "files", "length").any { info.dictFind(it).isValid }

            val pieceLength = info.dictFindIntValue("piece length", -1L)
            if (pieceLength !in 1..FileStorage.MAX_PIECE_LENGTH) fail(LibtorrentError.TORRENT_MISSING_PIECE_LENGTH, "$pieceLength")
            if (hasV2 && (pieceLength < FileStorage.DEFAULT_BLOCK_SIZE || pieceLength.countOneBits() != 1)) {
                fail(LibtorrentError.TORRENT_MISSING_PIECE_LENGTH, "$pieceLength is not a power of two from 16 KiB")
            }

            val name = listOf("name.utf-8", "name").firstNotNullOfOrNull { key -> info.dictFindStringBytes(key)?.takeIf { it.isNotEmpty() } }
                ?.let(TorrentFiles::nameOf).orEmpty()
            if (name.isEmpty()) fail(LibtorrentError.TORRENT_MISSING_NAME)
            RelativePath.problemOfPart(name)?.let { fail(LibtorrentError.TORRENT_INVALID_NAME, it) }

            val infoBytes = info.dataSection()
            // Two clients that read a sloppy encoding in two ways would take it for two torrents.
            if (hasV2 && !Bdecode.decodeExact(infoBytes, BdecodeLimits.METAINFO).isCanonical) {
                fail(LibtorrentError.INVALID_BENCODING, "the info dictionary of a v2 torrent has to be canonical")
            }

            val v2Files = if (hasV2) TorrentFiles.fromTree(fileTree, name) else null
            val storage = if (hasV1) {
                val v1Files = TorrentFiles.fromList(info, name)
                val files = if (v2Files == null) v1Files else TorrentFiles.joined(v1Files, v2Files, pieceLength.toInt())
                TorrentFiles.storage(name, pieceLength.toInt(), files, isSingle = !info.dictFindList("files").isValid, isV2Only = false)
            } else {
                val isSingle = v2Files!!.size == 1 && v2Files[0].path == name
                TorrentFiles.storage(name, pieceLength.toInt(), v2Files, isSingle, isV2Only = true)
            }

            val pieces = info.dictFindStringBytes("pieces")
            if (hasV1) {
                if (pieces == null) fail(LibtorrentError.TORRENT_MISSING_PIECES)
                if (pieces.size != storage.numPieces * Sha1Hash.SIZE) {
                    fail(LibtorrentError.TORRENT_INVALID_HASHES, "${pieces.size} bytes of hashes for ${storage.numPieces} pieces")
                }
            }

            return TorrentInfo(
                storage = storage,
                infoHashV1 = if (hasV1) Hasher.hash(infoBytes) else null,
                infoHashV2 = if (hasV2) Hasher256.hash(infoBytes) else null,
                piecesBlob = if (hasV1) pieces else null,
                metaVersion = version.toInt(),
                isPrivate = info.dictFindIntValue("private", 0L) != 0L,
                trackers = parseTrackers(root),
                webSeeds = parseStringOrList(root.dictFind("url-list")),
                dhtNodes = parseNodes(root.dictFindList("nodes")),
                comment = root.dictFindString("comment").takeIf { it.isValid }?.stringValue(),
                createdBy = root.dictFindString("created by").takeIf { it.isValid }?.stringValue(),
                creationDate = root.dictFindInt("creation date").takeIf { it.isValid }?.intValue(),
                sslCertificate = info.dictFindStringBytes("ssl-cert")?.takeIf { it.isNotEmpty() }?.decodeToString(),
                info = infoBytes,
                pieceLayers = if (hasV2) parsePieceLayers(root, storage, needsPieceLayers) else emptyMap(),
            )
        }

        private fun fail(error: LibtorrentError, detail: String? = null): Nothing = throw TorrentException(error, detail)

        /** A file with only one piece needs no layer, because its root is the hash of that. */
        private fun needsLayer(storage: FileStorage, file: Int): Boolean =
            storage.files[file].piecesRoot != null && storage.fileNumPieces(file) > 1

        private fun rootOf(layer: List<Sha256Hash>, storage: FileStorage): Sha256Hash = Merkle.merkleRoot(layer, Merkle.pad(storage.blocksPerPiece, 1))

        /**
         * The `piece layers`: a dictionary with the root of a file as the key, and the hashes of all its
         * pieces as the value. They are not covered by the info-hash, so each one has to lead to its root.
         */
        private fun parsePieceLayers(root: BdecodeNode, storage: FileStorage, needed: Boolean): Map<Sha256Hash, ByteArray> {
            val files = storage.files.indices.filter { needsLayer(storage, it) }.groupBy { storage.files[it].piecesRoot!! }
            val node = root.dictFind("piece layers")
            if (node.isValid && node.type != BdecodeNode.Kind.DICT) fail(LibtorrentError.TORRENT_INVALID_PIECE_LAYER)
            val out = HashMap<Sha256Hash, ByteArray>()
            for (i in 0 until if (node.isValid) node.dictSize() else 0) {
                val (key, value) = node.dictAt(i)
                val layer = if (value.type == BdecodeNode.Kind.STRING) value.stringBytes() else null
                val file = if (key.size == Sha256Hash.SIZE) Sha256Hash.of(key) else null
                val owners = files[file]
                if (file == null || layer == null || owners == null) fail(LibtorrentError.TORRENT_INVALID_PIECE_LAYER, "it belongs to no file")
                if (owners.any { storage.fileNumPieces(it).toLong() * Sha256Hash.SIZE != layer.size.toLong() }) {
                    fail(LibtorrentError.TORRENT_INVALID_PIECE_LAYER, "it does not have one hash for each piece")
                }
                val hashes = List(layer.size / Sha256Hash.SIZE) { Sha256Hash.of(layer, it * Sha256Hash.SIZE) }
                if (rootOf(hashes, storage) != file) {
                    fail(LibtorrentError.TORRENT_INVALID_PIECE_LAYER, "it does not lead to the root of the file")
                }
                if (out.put(file, layer) != null) fail(LibtorrentError.TORRENT_INVALID_PIECE_LAYER, "there are two for one file")
            }
            if (needed && out.size != files.size) fail(LibtorrentError.TORRENT_MISSING_PIECE_LAYER)
            return out
        }

        private fun parseTrackers(root: BdecodeNode): List<List<String>> {
            val tiers = ArrayList<List<String>>()
            val announceList = root.dictFindList("announce-list")
            if (announceList.isValid) {
                for (i in 0 until announceList.listSize()) {
                    val tierNode = announceList.listAt(i)
                    if (tierNode.type != BdecodeNode.Kind.LIST) continue
                    val tier = ArrayList<String>()
                    for (j in 0 until tierNode.listSize()) {
                        tierNode.listStringValueAt(j).takeIf { it.isNotEmpty() }?.let { tier.add(it) }
                    }
                    if (tier.isNotEmpty()) tiers.add(tier)
                }
            }
            if (tiers.isEmpty()) {
                root.dictFindStringValue("announce").takeIf { it.isNotEmpty() }?.let { tiers.add(listOf(it)) }
            }
            return tiers.map { it.frozen() }.frozen()
        }

        // url-list / web seeds may be a single string or a list of strings
        private fun parseStringOrList(node: BdecodeNode): List<String> = when (node.type) {
            BdecodeNode.Kind.STRING -> listOf(node.stringValue()).frozen()
            BdecodeNode.Kind.LIST -> (0 until node.listSize()).map { node.listStringValueAt(it) }
                .filter { it.isNotEmpty() }.frozen()
            else -> emptyList()
        }

        private fun parseNodes(node: BdecodeNode): List<HostPort> {
            if (!node.isValid) return emptyList()
            val out = ArrayList<HostPort>()
            for (i in 0 until node.listSize()) {
                val pair = node.listAt(i)
                if (pair.type == BdecodeNode.Kind.LIST && pair.listSize() >= 2) {
                    val host = pair.listStringValueAt(0)
                    val port = pair.listIntValueAt(1)
                    if (host.isNotEmpty() && port in 1..65535) out.add(HostPort(host, port.toInt()))
                }
            }
            return out.frozen()
        }
    }
}
