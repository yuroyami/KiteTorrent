// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.time.Duration

/**
 * A torrent in files that somebody else opens, for places without paths. So it cannot rename, move or
 * look for links, and has no part file: the edges of an unwanted file are written into that file.
 *
 * @param open the file with this index, or null if it is not there and is not to be made for reading.
 * @param fingerprint see [DiskIo.fingerprints].
 */
internal class OpenedFilesDiskIo(
    private val storage: FileStorage,
    private val dispatcher: CoroutineDispatcher,
    private val maxOpenFiles: Int,
    open: (file: Int, forWriting: Boolean) -> FileAccess?,
    private val fingerprint: (file: Int) -> String,
) : DiskIo {
    init {
        require(maxOpenFiles > 0) { "maxOpenFiles must be positive, was $maxOpenFiles" }
    }

    /** Whoever holds one may read and write. Whoever holds all of them may change [closed]. */
    private val leases = Semaphore(maxOpenFiles)
    private var closed = false
    private val closing = Mutex()
    private val pool = FilePool(maxOpenFiles, open)

    private val emptyFilesLock = Mutex()
    private var emptyFilesMade = false

    private suspend fun <T> shared(block: suspend () -> T): T = withContext(dispatcher) {
        leases.withPermit {
            if (closed) throw StorageClosedException()
            block()
        }
    }

    private suspend fun readInto(piece: Int, offset: Int, into: ByteArray, length: Int) {
        into.fill(0, 0, length) // nobody reads the pad files
        storage.forEachSegment(piece, offset, length) { file, fileOffset, at, n ->
            pool.use(file, forWriting = false) { it.readFully(fileOffset, into, at, n) { storage.files[file].path } }
                ?: throw MissingDataException("${storage.files[file].path} is not there")
        }
    }

    override suspend fun read(piece: Int, offset: Int, length: Int): ByteArray {
        storage.requireBlockRange(piece, offset, length)
        return shared { ByteArray(length).also { readInto(piece, offset, it, length) } }
    }

    /** No byte ever arrives for a file without any, so somebody has to make it. */
    private suspend fun makeEmptyFiles() = emptyFilesLock.withLock {
        if (emptyFilesMade) return@withLock
        for ((i, file) in storage.files.withIndex()) {
            if (file.size == 0L && !file.isPadFile && file.symlinkTarget == null) pool.use(i, forWriting = true) {}
        }
        emptyFilesMade = true
    }

    override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
        storage.requireBlockRange(piece, offset, data.size)
        shared {
            makeEmptyFiles()
            storage.forEachSegment(piece, offset, data.size) { file, fileOffset, at, n ->
                pool.use(file, forWriting = true) { it.writeAt(fileOffset, data, at, n) }
            }
        }
    }

    override suspend fun hashPiece(piece: Int): PieceHashes = shared {
        val size = storage.pieceSize(piece)
        val hasher = PieceHasher(storage, piece)
        val buffer = ByteArray(minOf(size, FileDiskIo.HASH_BUFFER_SIZE))
        var at = 0
        while (at < size) {
            val n = minOf(size - at, buffer.size)
            readInto(piece, at, buffer, n)
            hasher.add(buffer, n)
            at += n
        }
        hasher.result()
    }

    override suspend fun checkExistingFiles(): BooleanArray = shared {
        val sizes = LongArray(storage.numFiles) { file ->
            if (storage.files[file].isPadFile) 0L else pool.use(file, forWriting = false) { it.length() } ?: 0L
        }
        BooleanArray(storage.numPieces) { piece ->
            var all = true
            storage.forEachSegment(piece, 0, storage.pieceSize(piece)) { file, fileOffset, _, n ->
                if (sizes[file] < fileOffset + n) all = false
            }
            all
        }
    }

    override suspend fun fingerprints(): List<String> = shared {
        storage.files.mapIndexed { i, file -> if (file.isPadFile) "" else fingerprint(i) }
    }

    override suspend fun openFiles(): Int = pool.size()

    override suspend fun flush(): Unit = shared { pool.flush() }

    override suspend fun closeUnusedFiles(time: Duration): Unit = shared { pool.closeUnused(time) }

    override suspend fun close(): Unit = nonCancellable {
        withContext(dispatcher) {
            closing.withLock {
                if (closed) return@withLock
                repeat(maxOpenFiles) { leases.acquire() }
                closed = true
                repeat(maxOpenFiles) { leases.release() }
                pool.closeAll()
            }
        }
    }

    override suspend fun move(newSavePath: String): Unit = throw UnsupportedOperationException("these files have no paths")

    override suspend fun rename(fileIndex: Int, newName: String): Unit = throw UnsupportedOperationException("these files have no paths")
}
