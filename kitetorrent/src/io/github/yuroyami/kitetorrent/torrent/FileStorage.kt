// Derived from libtorrent 2.0.12: include/libtorrent/file_storage.hpp
// Copyright (c) 2008-2010, 2012-2021, Arvid Norberg
// Copyright (c) 2016, 2020, Alden Torres
// Copyright (c) 2017, 2019, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.frozen

/**
 * One file within a torrent: port of the per-file data libtorrent keeps in
 * `file_storage` (file_storage.hpp). [offset] is the file's start within the
 * torrent's single concatenated byte stream, which is what maps pieces to files.
 *
 * It throws [IllegalArgumentException] for a path that is not a [RelativePath], and for a size
 * or an offset that cannot be.
 */
public class FileEntry(
    /** Full path, '/'-separated, including the torrent's root directory for multi-file torrents. */
    public val path: String,
    /** Size of the file in bytes. */
    public val size: Long,
    /** Byte offset of this file within the concatenated torrent data. */
    public val offset: Long,
    /** v2 per-file merkle root ("pieces root"), or null for v1 torrents. */
    public val piecesRoot: Sha256Hash? = null,
    /** True if this is a BEP-47 padding file (`attr` contains 'p'). */
    public val isPadFile: Boolean = false,
    /** Symlink target path if this entry is a symlink (`attr` contains 'l'), else null. It is relative to the torrent's root directory. */
    public val symlinkTarget: String? = null,
    /** True if BEP-47 marks the file executable (`attr` contains 'x'). */
    public val isExecutable: Boolean = false,
    /** True if BEP-47 marks the file hidden (`attr` contains 'h'). */
    public val isHidden: Boolean = false,
) {
    init {
        RelativePath.problemOf(path)?.let { throw IllegalArgumentException(it) }
        symlinkTarget?.let(RelativePath::problemOf)?.let { throw IllegalArgumentException(it) }
        require(size >= 0 && offset >= 0 && offset <= Long.MAX_VALUE - size) { "a file cannot have $size bytes at $offset" }
    }

    /** Just the file name, without directories. */
    public val name: String get() = path.substringAfterLast('/')

    /** Where the file ends in the data of the torrent. */
    internal val end: Long get() = offset + size

    internal fun copy(offset: Long = this.offset, piecesRoot: Sha256Hash? = this.piecesRoot): FileEntry =
        FileEntry(path, size, offset, piecesRoot, isPadFile, symlinkTarget, isExecutable, isHidden)

    override fun toString(): String = "FileEntry($path, $size bytes @ $offset)"
}

/**
 * The set of files in a torrent and the geometry that ties them to pieces: port of
 * libtorrent's `file_storage`. For a single-file torrent there is exactly one entry
 * whose path is the torrent name.
 *
 * One that exists is consistent: each file starts where the one before it ends, and the number of
 * pieces is at most [MAX_PIECES]. Otherwise the constructor throws [IllegalArgumentException].
 */
public class FileStorage internal constructor(
    /** The torrent name: the file name for single-file, the root directory for multi-file. */
    public val name: String,
    /** Piece size in bytes, at most [MAX_PIECE_LENGTH]. */
    public val pieceLength: Int,
    files: List<FileEntry>,
    /**
     * True for a torrent that is v2 only. There a piece never goes past the end of its file, so the
     * last piece of every file can be short. The rest of it is a pad file in `files`, and no peer
     * sends or asks for any of that. In v1 and hybrid torrents pad files are data like all others.
     */
    public val piecesEndWithFiles: Boolean = false,
) {
    /** Files in their canonical order. */
    public val files: List<FileEntry> = files.frozen()

    init {
        RelativePath.problemOfPart(name)?.let { throw IllegalArgumentException(it) }
        require(pieceLength in 1..MAX_PIECE_LENGTH) { "a piece cannot have $pieceLength bytes" }
        var end = 0L
        for (file in files) {
            require(file.offset == end) { "'${file.path}' starts at ${file.offset} and not at $end, where the file before it ends" }
            end = file.end
        }
        require(end <= MAX_PIECES.toLong() * pieceLength) { "$end bytes are more than $MAX_PIECES pieces" }
    }

    /** Sum of all file sizes. */
    public val totalSize: Long = files.lastOrNull()?.end ?: 0L

    public val numFiles: Int get() = files.size

    /** Number of pieces covering the concatenated data. */
    public val numPieces: Int = ((totalSize + pieceLength - 1) / pieceLength).toInt()

    /** True for a single-file torrent. */
    public val isSingleFile: Boolean get() = files.size == 1 && files[0].path == name

    // --- per-file piece mapping (BEP-52 / hybrid alignment view) -------------
    //
    // In a v2 / hybrid torrent every (non-pad) file begins on a piece boundary, so all of a piece
    // belongs to one file, except for the pad file behind it. In a v1 torrent files can start
    // anywhere, and then these functions tell where the first byte of a piece or file is.

    /**
     * The file that holds the first byte of [piece]: port of `file_storage::file_index_at_piece`.
     * Returns -1 for an out-of-range piece. It can be a pad file.
     */
    public fun fileForPiece(piece: Int): Int {
        if (piece !in 0 until numPieces) return -1
        val start = piece.toLong() * pieceLength
        // The last file that starts there or before. It is not an empty one, since then the next one starts there as well.
        var low = 0
        var high = files.size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (files[middle].offset <= start) low = middle else high = middle - 1
        }
        return low
    }

    /** Alias matching libtorrent's `file_index_at_piece`. */
    public fun fileIndexAtPiece(piece: Int): Int = fileForPiece(piece)

    private fun fileAt(index: Int): FileEntry {
        require(index in files.indices) { "file index $index out of range [0,${files.size})" }
        return files[index]
    }

    /** The piece index this file starts on (`file_offset / piece_length`). */
    public fun firstPieceOf(fileIndex: Int): Int = (fileAt(fileIndex).offset / pieceLength).toInt()

    /**
     * The piece range covering file [fileIndex], inclusive at both ends. The range runs
     * from the piece holding the file's first byte to the piece holding its last byte.
     * This is analogous to `file_storage::file_piece_range`. A zero-length file returns
     * [IntRange.EMPTY].
     */
    public fun pieceRangeForFile(fileIndex: Int): IntRange {
        val file = fileAt(fileIndex)
        if (file.size == 0L) return IntRange.EMPTY
        return firstPieceOf(fileIndex)..((file.end - 1) / pieceLength).toInt()
    }

    /** Number of pieces (partial pieces counted) that file [fileIndex] spans. */
    public fun numPiecesInFile(fileIndex: Int): Int {
        val r = pieceRangeForFile(fileIndex)
        return if (r.isEmpty()) 0 else r.last - r.first + 1
    }

    /**
     * Number of 16 KiB merkle leaf blocks in file [fileIndex]: port of
     * `file_storage::file_num_blocks`. Rounds the file size up to whole blocks.
     */
    public fun numBlocksInFile(fileIndex: Int): Int {
        val blocks = blocksIn(fileAt(fileIndex).size)
        check(blocks <= Merkle.MAX_LEAFS) { "the file has too many blocks for a merkle tree" }
        return blocks.toInt()
    }

    /**
     * Number of v2 pieces in file [fileIndex]: port of `file_storage::file_num_pieces`.
     * Equivalent to [numPiecesInFile] but computed from the file size alone (independent of
     * the concatenated-stream offset), matching how v2 per-file trees are laid out.
     */
    public fun fileNumPieces(fileIndex: Int): Int = ((fileAt(fileIndex).size + pieceLength - 1) / pieceLength).toInt()

    /** Blocks per piece for the v2 merkle layout (`pieceLength / 16KiB`, at least 1). */
    public val blocksPerPiece: Int get() = if (pieceLength >= DEFAULT_BLOCK_SIZE) pieceLength / DEFAULT_BLOCK_SIZE else 1

    /** True if file [fileIndex] is a BEP-47 padding file (not downloadable content). */
    public fun isPadFile(fileIndex: Int): Boolean = fileAt(fileIndex).isPadFile

    /** The piece-layer offset of file [fileIndex]'s piece [pieceInFile] within that file's tree. */
    public fun pieceInFileToFilePiece(fileIndex: Int, pieceInFile: Int): Int = firstPieceOf(fileIndex) + pieceInFile

    /**
     * Size of piece [index], as peers see it. The final piece is usually shorter than [pieceLength].
     * With [piecesEndWithFiles] that goes for the final piece of each file.
     */
    public fun pieceSize(index: Int): Int {
        require(index in 0 until numPieces) { "piece index $index out of range [0,$numPieces)" }
        if (piecesEndWithFiles) return pieceSizeInFile(index)
        return minOf(totalSize - index.toLong() * pieceLength, pieceLength.toLong()).toInt()
    }

    /**
     * How much of piece [index] belongs to the file that it starts in. The v2 hash of a piece covers
     * only that, and not the pad file behind it.
     */
    public fun pieceSizeInFile(index: Int): Int {
        require(index in 0 until numPieces) { "piece index $index out of range [0,$numPieces)" }
        return minOf(files[fileForPiece(index)].end - index.toLong() * pieceLength, pieceLength.toLong()).toInt()
    }

    // --- the layout that v2 needs --------------------------------------------

    /**
     * True if the files lie as v2 and hybrid torrents need it: in the order of the file tree, and each
     * one that is not empty at the start of a piece.
     */
    public fun isAlignedForV2(): Boolean {
        var previous: FileEntry? = null
        for (file in files) {
            if (file.isPadFile) continue
            if (file.size > 0 && file.offset % pieceLength != 0L) return false
            if (previous != null && compareInTree(previous.path, file.path) >= 0) return false
            previous = file
        }
        return true
    }

    /**
     * The same files as v2 and hybrid torrents need them: sorted, and with pad files so that each one
     * starts with a piece. Pad files that are here already are left out. Hash the data only after
     * this, because the pieces are not the same.
     */
    public fun alignedForV2(): FileStorage {
        val sorted = files.filter { !it.isPadFile }.sortedWith { a, b -> compareInTree(a.path, b.path) }
        return FileStorage(name, pieceLength, padded(name, pieceLength, sorted))
    }

    public companion object {
        /** v2 merkle leaf size (16 KiB), called `default_block_size` in libtorrent. */
        public const val DEFAULT_BLOCK_SIZE: Int = 16 * 1024

        /** The largest piece. BEP 52 puts this limit on v2 torrents, and no v1 torrent comes near it. */
        public const val MAX_PIECE_LENGTH: Int = 128 * 1024 * 1024

        /** The most pieces, as in libtorrent. */
        public const val MAX_PIECES: Int = 0x200000

        /**
         * Build a storage layout from an explicit file list. This is the public entry
         * point for creating a torrent with [CreateTorrent]. The constructor is internal
         * to keep parse-time construction in one place, so this factory is the supported
         * builder.
         */
        public fun of(name: String, pieceLength: Int, files: List<FileEntry>): FileStorage =
            FileStorage(name, pieceLength, files)

        internal fun blocksIn(size: Long): Long = if (size == 0L) 0 else (size - 1) / DEFAULT_BLOCK_SIZE + 1

        internal fun padPath(name: String, size: Int): String = "$name/.pad/$size"

        /** [files] one after the other, with a pad file before each one that would not start with a piece. */
        internal fun padded(name: String, pieceLength: Int, files: List<FileEntry>): List<FileEntry> {
            val out = ArrayList<FileEntry>(files.size)
            var end = 0L
            for (file in files) {
                val over = (end % pieceLength).toInt()
                if (over > 0 && file.size > 0) {
                    val size = pieceLength - over
                    out += FileEntry(padPath(name, size), size.toLong(), end, isPadFile = true)
                    end += size
                }
                out += file.copy(offset = end)
                end = out.last().end
            }
            return out
        }

        /**
         * The order of a v2 file tree, which has a dictionary for each directory: by the bytes of the
         * names, one part of the path after the other.
         */
        internal fun compareInTree(a: String, b: String): Int {
            for (i in 0 until minOf(a.length, b.length)) if (a[i] != b[i]) return rank(a[i]) - rank(b[i])
            return a.length - b.length
        }

        /** The end of a part comes first. In UTF-8 what takes two chars comes last, unlike in a String. */
        private fun rank(c: Char): Int = if (c == '/') -1 else if (c.isSurrogate()) c.code + 0x10000 else c.code
    }
}
