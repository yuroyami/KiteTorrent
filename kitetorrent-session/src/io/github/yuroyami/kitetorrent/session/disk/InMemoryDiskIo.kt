// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [DiskIo] that keeps the whole torrent in one array, for tests and small torrents. There are no
 * files, so it only remembers what [move] and [rename] say, and priorities make no difference.
 * Nothing that was never written can be read, just as with files.
 *
 * @throws IllegalArgumentException if the torrent has more than `MAX_SIZE` bytes.
 */
public class InMemoryDiskIo(private val storage: FileStorage) : DiskIo {

    init {
        require(storage.totalSize <= MAX_SIZE) { "${storage.totalSize} bytes are too many to keep in memory" }
    }

    private val lock = Mutex()
    private val data = ByteArray(storage.totalSize.toInt())

    /** What was written of the pieces that are not [complete]. */
    private val written = HashMap<Int, ByteRanges>()
    private val complete = BooleanArray(storage.numPieces)

    /** The piece is within [data], so this fits. */
    private fun startOf(piece: Int): Int = (piece.toLong() * storage.pieceLength).toInt()

    override suspend fun read(piece: Int, offset: Int, length: Int): ByteArray {
        storage.requireBlockRange(piece, offset, length)
        return lock.withLock {
            requireWritten(piece, offset, length)
            val start = startOf(piece) + offset
            data.copyOfRange(start, start + length)
        }
    }

    override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
        storage.requireBlockRange(piece, offset, data.size)
        lock.withLock {
            data.copyInto(this.data, startOf(piece) + offset)
            if (complete[piece]) return
            val ranges = written.getOrPut(piece) { ByteRanges() }
            ranges.add(offset, offset + data.size)
            if (ranges.runAt(0, storage.pieceSize(piece)) == storage.pieceSize(piece)) {
                complete[piece] = true
                written.remove(piece)
            }
        }
    }

    /** Hold [lock]. */
    private fun requireWritten(piece: Int, offset: Int, length: Int) {
        if (length == 0 || complete[piece]) return
        if (written[piece]?.runAt(offset, length) != length) throw MissingDataException("piece $piece was not written yet")
    }

    override suspend fun hashPiece(piece: Int): PieceHashes = lock.withLock {
        val size = storage.pieceSize(piece)
        requireWritten(piece, 0, size)
        PieceHasher(storage, piece).also { it.add(data, size, startOf(piece)) }.result()
    }

    /** The pieces of which every byte was written. */
    override suspend fun checkExistingFiles(): BooleanArray = lock.withLock { complete.copyOf() }

    override suspend fun flush() {}

    override suspend fun close() {}

    override suspend fun move(newSavePath: String) {
        savePath = newSavePath
    }

    override suspend fun rename(fileIndex: Int, newName: String): Unit = lock.withLock {
        require(fileIndex in storage.files.indices) { "file index $fileIndex out of range" }
        renamed[fileIndex] = newName
    }

    /** What [move] was called with last. */
    public var savePath: String = ""
        private set

    private val renamed = HashMap<Int, String>()

    override suspend fun renamedFiles(): Map<Int, String> = lock.withLock { renamed.toMap() }

    /** The name of [fileIndex] after any [rename]. */
    public suspend fun fileName(fileIndex: Int): String = lock.withLock { renamed[fileIndex] } ?: storage.files[fileIndex].path

    /** A copy of all bytes. What was not written is zeros. */
    public suspend fun snapshot(): ByteArray = lock.withLock { data.copyOf() }

    public companion object {
        /** An array cannot be much longer on any platform. */
        internal const val MAX_SIZE = Int.MAX_VALUE - 8L
    }
}
