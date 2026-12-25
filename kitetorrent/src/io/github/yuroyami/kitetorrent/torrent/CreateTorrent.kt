// Derived from libtorrent 2.0.12: include/libtorrent/create_torrent.hpp, src/create_torrent.cpp
// Copyright (c) 2008-2022, Arvid Norberg
// Copyright (c) 2016-2017, 2019-2020, Alden Torres
// Copyright (c) 2016, Markus
// Copyright (c) 2016, Pavel Pimenov
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2018, Mike Tzou
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.BencodeMap
import io.github.yuroyami.kitetorrent.bencode.Entry

/**
 * Builds a `.torrent` file from a set of files, piece geometry and pre-computed
 * piece hashes -- pure-Kotlin port of libtorrent's `create_torrent`
 * (`src/create_torrent.cpp`, `include/libtorrent/create_torrent.hpp`).
 *
 * In libtorrent a torrent is created in four steps:
 *  1. determine the files that will be part of the torrent,
 *  2. set torrent properties (trackers, web seeds, DHT nodes ...),
 *  3. read all file data, SHA-1/SHA-256 it and set the piece hashes,
 *  4. bencode the result into a buffer or file.
 *
 * Step 3 (reading and hashing bytes off disk) is intentionally **out of scope** of
 * the KiteTorrent core, which has no filesystem access in `commonMain`. Instead the
 * caller supplies the already-computed hashes:
 *  - v1: one [Sha1Hash] per piece via [setHash] (BEP 3), and
 *  - v2: one [Sha256Hash] per 16 KiB block via [setHash2] (BEP 52),
 *
 * exactly as libtorrent's `set_piece_hashes()` helper would feed them in. Once the
 * hashes are set, [generate] produces the bencode tree and [generateBuffer] the
 * encoded bytes.
 *
 * ### v1 / v2 / hybrid
 * The [TorrentFormat] is chosen first, because the files lie differently in each: v2 and hybrid
 * torrents need every file to start with a piece. So the `storage` has to fit the format already
 * when the data is hashed. [Builder.build] and [FileStorage.alignedForV2] take care of that.
 *
 * All hashes of the format have to be set before [generate]. A SHA-1/SHA-256 hash of all zeros is
 * the "unset" sentinel (mirrors `validate_v1_hashes` / `validate_v2_hashes`).
 *
 * ### Files
 * Files are added through the constructor's [FileStorage] (build it directly) or,
 * more conveniently, through a [CreateTorrent.Builder]. For a single-file torrent
 * the one file's path is the torrent name. For a multi-file torrent every file's
 * path begins with the torrent's root-directory name; in the generated `files[]`
 * list the leading (root) component is deliberately dropped, exactly like
 * libtorrent.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap.
 *
 * @param storage the files and piece geometry to encode. Must contain at least one
 *   file and a non-zero total size.
 * @param format which hashes the torrent has. For v2 and hybrid torrents the piece length must be a
 *   power of two from 16 KiB, and the `storage` must be [aligned][FileStorage.isAlignedForV2]. A v1
 *   torrent can have any piece length up to [FileStorage.MAX_PIECE_LENGTH], also an odd one.
 */
public class CreateTorrent(
    private val storage: FileStorage,
    public val format: TorrentFormat,
) {
    init {
        require(storage.totalSize > 0) { "the total size of the file storage is 0 bytes" }
        if (format.hasV2) {
            require(storage.pieceLength >= DEFAULT_BLOCK_SIZE && storage.pieceLength.countOneBits() == 1) {
                "a piece of a v2 torrent must have a power of two from 16 KiB, but has ${storage.pieceLength} bytes"
            }
            require(storage.isAlignedForV2()) {
                "in a v2 torrent the files are sorted and each one starts with a piece, see FileStorage.alignedForV2()"
            }
        }
        val paths = HashSet<String>()
        for (file in storage.files) {
            require(storage.isSingleFile || file.path.startsWith(storage.name + "/")) { "'${file.path}' is not in '${storage.name}'" }
            require(file.symlinkTarget == null || file.size == 0L) { "the link '${file.path}' cannot have data" }
            require(file.isPadFile || paths.add(file.path)) { "two files are called '${file.path}'" }
        }
        require(storage.files.any { !it.isPadFile && it.size > 0 }) { "there are only pad files" }
    }

    // ---- torrent properties (step 2) ----------------------------------------

    private val trackers = ArrayList<Pair<String, Int>>()
    private val urlSeeds = ArrayList<String>()
    private val httpSeeds = ArrayList<String>()
    private val nodes = ArrayList<HostPort>()
    private val collections = ArrayList<String>()
    private val similar = ArrayList<Sha1Hash>()

    private var comment: String? = null
    private var createdBy: String? = null
    private var rootCert: String? = null
    private var isPrivate: Boolean = false

    /**
     * The "creation date" field, a POSIX timestamp in seconds. `null` (the default)
     * omits the field; libtorrent instead defaults to the wall clock at construction
     * time, but core code has no clock, so omission is the honest default. Set it
     * explicitly via [creationDate] / [setCreationDate].
     */
    public var creationDate: Long? = null

    // ---- piece hashes (step 3, supplied by the caller) ----------------------

    /** One SHA-1 per v1 piece; all-zero entries are "unset". Lazily sized. */
    private var pieceHash: Array<Sha1Hash>? = null

    /** Per-file SHA-256 block-leaf hashes; all-zero entries "unset". Lazily sized. */
    private var filePieceHash: Array<Array<Sha256Hash>?>? = null

    /** Resolved per-file v2 roots, filled by [generate] from [filePieceHash]. */
    private var fileRoots: Array<Sha256Hash>? = null

    /** The files and piece geometry used to build the torrent. */
    public fun files(): FileStorage = storage

    /** Number of pieces in the associated [FileStorage]. */
    public fun numPieces(): Int = storage.numPieces

    /** Piece size of all pieces but the last. Forwards to the [FileStorage]. */
    public fun pieceLength(): Int = storage.pieceLength

    /** Size of piece [index]; the last piece is usually shorter. */
    public fun pieceSize(index: Int): Int = storage.pieceSize(index)

    /** Total number of bytes across all files. */
    public fun totalSize(): Long = storage.totalSize

    // ---- property setters (mirroring create_torrent member functions) -------

    /** Sets the (optional) UTF-8 comment. Passing `null` clears it. */
    public fun setComment(str: String?): CreateTorrent { comment = str; return this }

    /** Sets the (optional) UTF-8 creator string, e.g. the software name. */
    public fun setCreator(str: String?): CreateTorrent { createdBy = str; return this }

    /** Sets the "creation date" field (POSIX seconds); 0 or `null` omits it. */
    public fun setCreationDate(timestamp: Long?): CreateTorrent {
        creationDate = if (timestamp == 0L) null else timestamp
        return this
    }

    /**
     * Sets the private flag (BEP 27). Private torrents ask clients to use only the
     * tracker -- no DHT, no PEX, no other peer sources.
     */
    public fun setPrivate(p: Boolean): CreateTorrent { isPrivate = p; return this }

    /** Whether the private flag is set. */
    public fun priv(): Boolean = isPrivate

    /**
     * Adds a tracker. Duplicate URLs are ignored. The [tier] is the fallback
     * priority (all tier-0 trackers are tried first, then tier-1, ...); the URL list
     * is kept sorted by tier, matching `create_torrent::add_tracker`.
     */
    public fun addTracker(url: String, tier: Int = 0): CreateTorrent {
        if (url.isEmpty()) return this
        if (trackers.any { it.first == url }) return this
        trackers.add(url to tier)
        // stable sort by tier, preserving insertion order within a tier
        trackers.sortBy { it.second }
        return this
    }

    /** Adds a BEP 19 web seed (`url-list`). */
    public fun addUrlSeed(url: String): CreateTorrent { urlSeeds.add(url); return this }

    /** Adds an HTTP seed (`httpseeds`). */
    public fun addHttpSeed(url: String): CreateTorrent { httpSeeds.add(url); return this }

    /** Adds a DHT bootstrap node as a host/port pair (`nodes`). */
    public fun addNode(host: String, port: Int): CreateTorrent { nodes.add(HostPort(host, port)); return this }

    /** Adds a BEP 38 "similar torrent" by info-hash. */
    public fun addSimilarTorrent(ih: Sha1Hash): CreateTorrent { similar.add(ih); return this }

    /** Adds a BEP 38 collection name. */
    public fun addCollection(c: String): CreateTorrent { collections.add(c); return this }

    /**
     * Sets the X.509 root certificate (PEM) for an SSL torrent. The string is the
     * certificate content, not a path. The engine of KiteTorrent cannot share such a torrent.
     */
    public fun setRootCert(cert: String): CreateTorrent { rootCert = cert; return this }

    // ---- piece-hash setters (step 3) ----------------------------------------

    /**
     * Sets the SHA-1 hash for piece [index] (v1, BEP 3). You must set every piece
     * before [generate]. An all-zero hash is treated as "unset".
     *
     * @throws IllegalStateException if the [format] has no v1 hashes.
     */
    public fun setHash(index: Int, h: Sha1Hash): CreateTorrent {
        check(format.hasV1) { "setHash() called on a v2-only torrent" }
        require(index in 0 until storage.numPieces) {
            "piece index $index out of range [0,${storage.numPieces})"
        }
        val arr = pieceHash ?: Array(storage.numPieces) { ZERO_SHA1 }.also { pieceHash = it }
        arr[index] = h
        return this
    }

    /**
     * Sets the BitTorrent v2 hash for the merkle leaf at [block] of file [file]
     * (BEP 52). [block] is the **block index within the file**, starting at 0; `h` is
     * the SHA-256 of that 16 KiB block. An all-zero hash is treated as "unset".
     *
     * Note: libtorrent's `set_hash2` takes the per-*piece* merkle root, because its
     * disk hasher folds each piece's block tree internally. KiteTorrent's core has no
     * disk hasher, so this method takes the raw block leaves and [generate] folds each
     * file's merkle tree itself (per-piece roots, file root, and the `piece layers`).
     *
     * @throws IllegalStateException if the [format] has no v2 hashes.
     */
    public fun setHash2(file: Int, block: Int, h: Sha256Hash): CreateTorrent {
        check(format.hasV2) { "setHash2() called on a v1-only torrent" }
        require(file in 0 until storage.numFiles) {
            "file index $file out of range [0,${storage.numFiles})"
        }
        val entry = storage.files[file]
        require(!entry.isPadFile) { "cannot set a v2 hash on a pad file" }

        val outer = filePieceHash ?: arrayOfNulls<Array<Sha256Hash>?>(storage.numFiles)
            .also { filePieceHash = it }
        val blocks = storage.numBlocksInFile(file)
        val inner = outer[file] ?: Array(blocks) { ZERO_SHA256 }.also { outer[file] = it }
        require(block in inner.indices) {
            "block index $block out of range [0,${inner.size}) for file $file"
        }
        inner[block] = h
        return this
    }

    /**
     * Convenience for the common v2 case where the caller already holds a file's
     * 16 KiB block hashes in order. Equivalent to calling [setHash2] for each block.
     *
     * @throws IllegalStateException if the [format] has no v2 hashes.
     */
    public fun setFileV2Leaves(file: Int, leaves: List<Sha256Hash>): CreateTorrent {
        leaves.forEachIndexed { i, h -> setHash2(file, i, h) }
        return this
    }

    // ---- generation (step 4) -------------------------------------------------

    /** Bencodes [generate] into a fresh byte array (= `Bencode.encode(generate())`). */
    public fun generateBuffer(): ByteArray = Bencode.encode(generate())

    /**
     * Builds the `.torrent` as a bencode [Entry] tree, ready for [Bencode.encode] or
     * for adding custom keys before encoding. Mirrors `create_torrent::generate`.
     *
     * @throws IllegalStateException if a hash of the [format] is missing, or a v2 file-tree path conflict is found.
     */
    public fun generate(): Entry {
        val makeV1 = format.hasV1
        val makeV2 = format.hasV2
        check(!makeV1 || validateV1Hashes()) { "not every piece has a v1 hash yet, see setHash()" }
        check(!makeV2 || validateV2Hashes()) { "not every block has a v2 hash yet, see setHash2()" }

        val dict = Entry.dict()
        val root = dict.map

        // announce (first tracker) + announce-list (BEP 12)
        if (trackers.isNotEmpty()) {
            root["announce"] = Entry.of(trackers.first().first)
        }

        if (nodes.isNotEmpty()) {
            val nodesList = Entry.list()
            for ((host, port) in nodes) {
                val node = Entry.list()
                node.items.add(Entry.of(host))
                node.items.add(Entry.of(port.toLong()))
                nodesList.items.add(node)
            }
            root["nodes"] = nodesList
        }

        if (trackers.size > 1) {
            val tiers = Entry.list()
            var currentTier = trackers.first().second
            var tier = Entry.list()
            for ((url, t) in trackers) {
                if (t != currentTier) {
                    currentTier = t
                    tiers.items.add(tier)
                    tier = Entry.list()
                }
                tier.items.add(Entry.of(url))
            }
            tiers.items.add(tier)
            root["announce-list"] = tiers
        }

        comment?.takeIf { it.isNotEmpty() }?.let { root["comment"] = Entry.of(it) }
        creationDate?.takeIf { it != 0L }?.let { root["creation date"] = Entry.of(it) }
        createdBy?.takeIf { it.isNotEmpty() }?.let { root["created by"] = Entry.of(it) }

        if (urlSeeds.isNotEmpty()) root["url-list"] = stringOrList(urlSeeds)
        if (httpSeeds.isNotEmpty()) root["httpseeds"] = stringOrList(httpSeeds)

        // piece layers (top-level, BEP 52) -- computed before the info dict so the
        // per-file roots are available when writing the file tree.
        if (makeV2) {
            root["piece layers"] = buildPieceLayers()
        }

        // ---- the info dictionary ----
        val info = Entry.dict()
        val infoMap = info.map

        if (collections.isNotEmpty()) {
            val list = Entry.list()
            for (c in collections) list.items.add(Entry.of(c))
            infoMap["collections"] = list
        }
        if (similar.isNotEmpty()) {
            val list = Entry.list()
            for (ih in similar) list.items.add(Entry.of(ih.toByteArray()))
            infoMap["similar"] = list
        }

        infoMap["name"] = Entry.of(storage.name)
        rootCert?.takeIf { it.isNotEmpty() }?.let { infoMap["ssl-cert"] = Entry.of(it) }
        if (isPrivate) infoMap["private"] = Entry.of(1L)

        if (makeV1) writeV1Files(infoMap)
        if (makeV2) writeV2FileTree(infoMap)

        infoMap["piece length"] = Entry.of(storage.pieceLength.toLong())

        if (makeV1) {
            // concatenated 20-byte piece hashes
            val blob = ByteArray(storage.numPieces * Sha1Hash.SIZE)
            val hashes = pieceHash!!
            for (i in 0 until storage.numPieces) {
                hashes[i].toByteArray().copyInto(blob, i * Sha1Hash.SIZE)
            }
            infoMap["pieces"] = Entry.of(blob)
        }

        dict.map["info"] = info
        return dict
    }

    // ---- v1 info-dict assembly ----------------------------------------------

    private fun writeV1Files(infoMap: BencodeMap) {
        if (!isMultiFile()) {
            val f = storage.files[0]
            infoMap["length"] = Entry.of(f.size)
            addFileAttrs(infoMap, f)
            addSymlinkPath(infoMap, f)
        } else {
            val filesList = Entry.list()
            for (f in storage.files) {
                val fileE = Entry.dict()
                val fileMap = fileE.map
                fileMap["length"] = Entry.of(f.size)

                // path components, deliberately skipping the first (the torrent name)
                val pathE = Entry.list()
                for (part in pathComponentsWithoutRoot(f.path)) pathE.items.add(Entry.of(part))
                fileMap["path"] = pathE

                addFileAttrs(fileMap, f)
                addSymlinkPath(fileMap, f)
                filesList.items.add(fileE)
            }
            infoMap["files"] = filesList
        }
    }

    // ---- v2 info-dict assembly ----------------------------------------------

    private fun writeV2FileTree(infoMap: BencodeMap) {
        val roots = fileRoots ?: error("file roots not computed")
        val tree = Entry.dict()

        for ((i, f) in storage.files.withIndex()) {
            if (f.isPadFile) continue

            // Walk/create the nested dict down to this file's leaf node.
            var node = tree
            val comps = v2TreeComponents(f.path)
            check(comps.isNotEmpty()) { "v2 file tree path is empty for ${f.path}" }
            for (comp in comps) {
                val child = node.map[comp]
                node = when (child) {
                    null -> Entry.dict().also { node.map[comp] = it }
                    is Entry.Dict -> child
                    else -> throw IllegalStateException("inconsistent files: path conflict at '$comp'")
                }
                // a file already terminates here if the "" key exists
                if ("" in node.map) {
                    throw IllegalStateException("inconsistent files: a file already exists at '$comp'")
                }
            }
            if (node.map.isNotEmpty()) {
                throw IllegalStateException("inconsistent files: a directory already exists at ${f.path}")
            }

            val fileE = Entry.dict()
            addFileAttrs(fileE.map, f)
            if (f.symlinkTarget != null) {
                addSymlinkPath(fileE.map, f)
            } else {
                if (f.size > 0) fileE.map["pieces root"] = Entry.of(roots[i].toByteArray())
                fileE.map["length"] = Entry.of(f.size)
            }
            node.map[""] = fileE
        }

        infoMap["file tree"] = tree
        infoMap["meta version"] = Entry.of(2L)
    }

    /**
     * Computes each non-pad file's v2 root from its block leaves and assembles the
     * top-level `piece layers` dict (BEP 52): for every file with more than one
     * piece, a key of the raw 32-byte file root mapping to the concatenation of that
     * file's per-piece roots. Files with a single piece store only the root (in the
     * file tree) and get no piece-layers entry. Mirrors the `make_v2` block of
     * `create_torrent::generate`.
     *
     * The computed per-file roots are stored in [fileRoots] for the file tree.
     */
    private fun buildPieceLayers(): Entry {
        val outer = filePieceHash ?: error("v2 hashes not set")
        val roots = Array(storage.numFiles) { ZERO_SHA256 }
        val blocksPerPiece = storage.blocksPerPiece

        // keyed by the raw 32-byte file root, for files with >= 2 pieces.
        val layers = Entry.dict()

        for ((i, f) in storage.files.withIndex()) {
            if (f.isPadFile || f.size == 0L) continue
            val leaves = outer[i]!!.toList()

            // per-piece roots (each piece is a complete sub-tree of `blocksPerPiece`
            // block leaves, padded with the all-zero block hash).
            val pieceRoots = perPieceRoots(leaves, blocksPerPiece)

            // file root = merkle root over the per-piece roots, right-padded with the
            // piece-layer pad hash (merkle_pad(blocksPerPiece, 1)).
            roots[i] = if (pieceRoots.size == 1) {
                pieceRoots[0]
            } else {
                val padHash = Merkle.pad(blocksPerPiece, 1)
                Merkle.merkleRoot(pieceRoots, padHash)
            }

            // files with a single piece need no piece-layers entry.
            if (pieceRoots.size < 2) continue

            val blob = ByteArray(pieceRoots.size * Sha256Hash.SIZE)
            for (p in pieceRoots.indices) {
                pieceRoots[p].toByteArray().copyInto(blob, p * Sha256Hash.SIZE)
            }
            layers.map[BencodeKey.of(roots[i].toByteArray())] = Entry.of(blob)
        }

        fileRoots = roots
        return layers
    }

    /**
     * Splits a file's ordered block leaves into pieces of [blocksPerPiece] blocks and
     * folds each piece into its merkle root (padding the final, partial piece's leaves
     * up to [blocksPerPiece] with the all-zero block hash). For files no larger than
     * one piece the single "piece" is the whole (sub-power-of-two) block set, padded
     * up to the next power of two -- this is the per-file root.
     */
    private fun perPieceRoots(leaves: List<Sha256Hash>, blocksPerPiece: Int): List<Sha256Hash> {
        // sub-piece file: a single per-file root over all its blocks
        if (leaves.size <= blocksPerPiece) {
            return listOf(Merkle.merkleRoot(leaves, ZERO_SHA256))
        }
        val out = ArrayList<Sha256Hash>((leaves.size + blocksPerPiece - 1) / blocksPerPiece)
        var i = 0
        while (i < leaves.size) {
            val end = minOf(i + blocksPerPiece, leaves.size)
            val pieceLeaves = leaves.subList(i, end)
            // each full piece has exactly blocksPerPiece leaves (a power of two); the
            // trailing partial piece is padded to blocksPerPiece with the zero hash.
            out.add(Merkle.rootScratch(pieceLeaves, blocksPerPiece, ZERO_SHA256))
            i = end
        }
        return out
    }

    // ---- validation (mirrors validate_v1_hashes / validate_v2_hashes) -------

    private fun validateV1Hashes(): Boolean {
        val hashes = pieceHash ?: return false
        if (hashes.size != storage.numPieces) return false
        return hashes.none { it.isAllZeros() }
    }

    private fun validateV2Hashes(): Boolean {
        val outer = filePieceHash ?: return false
        if (outer.size != storage.numFiles) return false
        var anyReal = false
        for ((i, f) in storage.files.withIndex()) {
            val inner = outer[i]
            if (f.isPadFile) {
                if (inner != null && inner.isNotEmpty()) return false
                continue
            }
            if (f.size == 0L) {
                // empty files carry no hashes
                if (inner != null && inner.isNotEmpty()) return false
                continue
            }
            val expected = storage.numBlocksInFile(i)
            if (inner == null || inner.size != expected) return false
            if (inner.any { it.isAllZeros() }) return false
            anyReal = true
        }
        // need at least one real (non-pad, non-empty) file with hashes
        return anyReal
    }

    // ---- shared entry helpers (mirror add_file_attrs / add_symlink_path) ----

    private fun addFileAttrs(map: BencodeMap, f: FileEntry) {
        val sb = StringBuilder()
        if (f.isPadFile) sb.append('p')
        if (f.isExecutable) sb.append('x')
        if (f.isHidden) sb.append('h')
        if (f.symlinkTarget != null) sb.append('l')
        if (sb.isNotEmpty()) map["attr"] = Entry.of(sb.toString())
    }

    private fun addSymlinkPath(map: BencodeMap, f: FileEntry) {
        val target = f.symlinkTarget ?: return
        val list = Entry.list()
        for (part in target.split('/')) list.items.add(Entry.of(part))
        map["symlink path"] = list
    }

    private fun stringOrList(values: List<String>): Entry =
        if (values.size == 1) {
            Entry.of(values[0])
        } else {
            Entry.list().also { l -> for (v in values) l.items.add(Entry.of(v)) }
        }

    // ---- geometry helpers ----------------------------------------------------

    /**
     * A torrent is multi-file when it has more than one file, or its single file has
     * a parent directory in its path (`test/test` style). Mirrors libtorrent's
     * `m_multifile` initialisation.
     */
    private fun isMultiFile(): Boolean {
        if (storage.numFiles > 1) return true
        val only = storage.files[0]
        // a leading "name/" prefix means the (single) file sits in a directory
        return only.path.contains('/')
    }

    /** Path split into components, dropping the leading root (== torrent name). */
    private fun pathComponentsWithoutRoot(path: String): List<String> {
        val parts = path.split('/')
        return parts.drop(1)
    }

    /**
     * Path components for the v2 `file tree`. For a multi-file torrent the leading
     * root (== torrent name) is dropped, just like the v1 `files[].path`. For a
     * single-file torrent the full path (which is just the name) is kept, so the file
     * is keyed by its name directly under the tree root -- matching libtorrent's
     * `m_multifile ? lsplit_path(file_path) : pair(file_path, file_path)` split, both
     * of which then iterate over the *second* element.
     */
    private fun v2TreeComponents(path: String): List<String> {
        val parts = path.split('/')
        return if (isMultiFile()) parts.drop(1) else parts
    }

    /**
     * Fluent builder that collects files (path + size) and the torrent name, then
     * produces a [CreateTorrent]. This is the convenience layer over constructing a
     * [FileStorage] directly, analogous to libtorrent's `add_files` + `file_storage`
     * feeding `create_torrent`.
     *
     * [build] puts the files one after the other. For v2 and hybrid torrents it sorts them first, and adds
     * pad files. So take the files to hash from [CreateTorrent.files], and count a pad file as zeros. For a multi-file
     * torrent, file paths are stored as `name/<relative path>` so they round-trip
     * through [TorrentInfo].
     */
    public class Builder(private val name: String, private val pieceLength: Int) {
        /** The files with their path below the torrent. */
        private val specs = ArrayList<FileEntry>()

        /**
         * Adds a file. [relPath] is a [RelativePath] below the torrent root (no leading name);
         * for a single-file torrent add exactly one file whose [relPath] equals the
         * torrent `name` (or empty, treated as the name). A link has a [symlinkTarget], which is
         * below the torrent root as well, and no [size].
         */
        public fun addFile(
            relPath: String,
            size: Long,
            isPadFile: Boolean = false,
            symlinkTarget: String? = null,
            isExecutable: Boolean = false,
            isHidden: Boolean = false,
        ): Builder {
            specs.add(
                FileEntry(
                    relPath.ifEmpty { name }, size, offset = 0, isPadFile = isPadFile, symlinkTarget = symlinkTarget,
                    isExecutable = isExecutable, isHidden = isHidden,
                ),
            )
            return this
        }

        /** The files one after the other in the order they were added, which is only right for v1. */
        public fun buildStorage(): FileStorage {
            require(specs.isNotEmpty()) { "no files added" }
            val singleFile = specs.size == 1 && !specs[0].isPadFile && specs[0].path == name
            var offset = 0L
            return FileStorage(
                name, pieceLength,
                specs.map {
                    val path = if (singleFile) name else "$name/${it.path}"
                    FileEntry(
                        path, it.size, offset, isPadFile = it.isPadFile, symlinkTarget = it.symlinkTarget,
                        isExecutable = it.isExecutable, isHidden = it.isHidden,
                    ).also { file -> offset = file.end }
                },
            )
        }

        /** Builds the [CreateTorrent] from the collected files. */
        public fun build(format: TorrentFormat): CreateTorrent {
            val storage = buildStorage()
            return CreateTorrent(if (format.hasV2) storage.alignedForV2() else storage, format)
        }
    }

    public companion object {
        /** v2 block size (BEP 52): 16 KiB. */
        public const val DEFAULT_BLOCK_SIZE: Int = 16 * 1024

        private val ZERO_SHA1: Sha1Hash = Sha1Hash.ZERO
        private val ZERO_SHA256: Sha256Hash = Sha256Hash.ZERO
    }
}

/** Which hashes a torrent has. */
public enum class TorrentFormat(public val hasV1: Boolean, public val hasV2: Boolean) {
    /** SHA-1 over pieces that can span files (BEP 3). Every client reads it. */
    V1(true, false),

    /** SHA-256 over the blocks of each file (BEP 52). */
    V2(false, true),

    /** Both in one torrent, for clients of either kind. */
    HYBRID(true, true),
}
