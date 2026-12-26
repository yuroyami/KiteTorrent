// Derived from libtorrent 2.0.12: src/storage_utils.cpp
// Copyright (c) 2016-2022, Arvid Norberg
// Copyright (c) 2017-2018, Alden Torres
// Copyright (c) 2017-2018, Steven Siloti
// Copyright (c) 2018, Pavel Pimenov
// Copyright (c) 2019, Mike Tzou
// Copyright (c) 2023, Vladimir Golovnev
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * A [DiskIo] with real files below a directory. It does the piece to file mapping of libtorrent's
 * `default_storage` (storage_utils.cpp): the torrent is one stream of bytes, and a read or write
 * goes to whichever files its range overlaps.
 *
 * ## Which files are written
 *
 * Files are created when the first of their bytes arrives. The bytes of a BEP 47 pad file are
 * zeros by definition, so there is no file for them. Files of priority 0 are not touched either:
 * what has to be downloaded of them, because it shares a piece with another file, goes to a part
 * file named `.<id>.parts` in the save directory, and stays there over a restart. See
 * [setFilePriorities] for what a change does. A file name that would lead out of the save
 * directory, by itself or through a link, is refused.
 *
 * ## Concurrency
 *
 * All methods can be called from anywhere. Reads and writes run side by side, at most `maxOpenFiles`
 * of them, and no more files than that are open at once. [move], [rename], [setFilePriorities] and
 * [close] wait until nothing else runs. After [close] everything else throws an
 * [IllegalStateException].
 *
 * The locks are taken in this order: `exclusive`, `leases`, `partLock`, and in the end those of the
 * `FilePool`. The pool is not used while holding `partLock`, except by who has all `leases`.
 */
public class FileDiskIo internal constructor(
    private val storage: FileStorage,
    basePath: String,
    private val dispatcher: CoroutineDispatcher,
    private val storageMode: StorageMode,
    private val maxOpenFiles: Int,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val open: (path: String, readOnly: Boolean) -> FileAccess,
) : DiskIo {

    /**
     * @param dispatcher where the blocking calls run. The default is the one for I/O of the platform.
     * @param storageMode sparse files, or all of their space reserved with the first write.
     * @param maxOpenFiles how many files may be open at once. Every torrent has its own.
     */
    public constructor(
        storage: FileStorage,
        basePath: String,
        dispatcher: CoroutineDispatcher = blockingCalls,
        storageMode: StorageMode = StorageMode.SPARSE,
        maxOpenFiles: Int = DEFAULT_MAX_OPEN_FILES,
    ) : this(storage, basePath, dispatcher, storageMode, maxOpenFiles, open = ::openFile)

    init {
        require(maxOpenFiles > 0) { "maxOpenFiles must be positive, was $maxOpenFiles" }
    }

    /** Whoever holds one may read and write. Whoever holds all of them may change the fields below. */
    private val leases = Semaphore(maxOpenFiles)
    private val exclusive = Mutex()

    private var root = StorageRoot(basePath)

    /** Files of priority 0. Pad files are not among them. */
    private var excluded = BooleanArray(storage.numFiles)

    /** What an earlier run has left behind is known. */
    private var loaded = false

    /** Also, what the part file has of files that are wanted is where it belongs. */
    private var ready = false
    private var closed = false

    private val pool = FilePool(maxOpenFiles, ::openPooled)

    /** Files whose space is reserved. Only the holder of the file's lock looks at its entry. */
    private val reserved = BooleanArray(storage.numFiles)

    private val partLock = Mutex()
    private val part = PartFile(storage, open)

    /** Where each file is, below [root]. */
    private val paths = diskPaths(storage, listOf(part.name, part.indexName))

    /** Files that this storage has opened, or that are from an earlier run. Others can belong to anybody. */
    private val ours = BooleanArray(storage.numFiles)

    /** Always through the real files, so that it does not count as one of the [maxOpenFiles]. */
    private val journal = WriteJournal(storage.numFiles, ::openFile, now)
    private val journalPath: String get() = root.locate("${part.name}.journal")

    private val emptyFilesLock = Mutex()
    private var emptyFilesMade = false

    // --- who may run -------------------------------------------------------------------------

    /** Run [block] together with others like it. */
    private suspend fun <T> shared(block: suspend () -> T): T = withContext(dispatcher) {
        while (true) {
            leases.withPermit {
                if (closed) throw StorageClosedException()
                if (ready) return@withContext block()
            }
            exclusively { prepare() }
        }
        error("the loop only ends by returning")
    }

    /** Run [block] while nothing else runs. Once begun it goes on to the end. */
    private suspend fun <T> exclusively(block: suspend () -> T): T = withContext(dispatcher) {
        exclusive.withLock {
            var held = 0
            try {
                repeat(maxOpenFiles) {
                    leases.acquire()
                    held++
                }
                nonCancellable { block() }
            } finally {
                repeat(held) { leases.release() }
            }
        }
    }

    /** Look at what an earlier run left behind. This is not in the constructor, because that must not block. */
    private fun load() {
        if (loaded) return
        mover(root).recover()
        part.load(root)
        loaded = true
    }

    /** This is for when bytes are read or written, so by now we have been told what is wanted. */
    private suspend fun prepare() {
        if (ready || closed) return
        load()
        takeFromPartFile(excluded)
        ready = true
    }

    // --- files -------------------------------------------------------------------------------

    private fun openPooled(file: Int, forWriting: Boolean): FileAccess? {
        val path = root.locate(paths[file])
        if (forWriting) createParent(path) else if (!existsFile(path)) return null
        val access = try {
            open(path, false)
        } catch (e: Exception) {
            if (forWriting) throw e
            open(path, true) // it can still be seeded
        }
        ours[file] = true
        return access
    }

    private suspend fun readFile(file: Int, offset: Long, into: ByteArray, intoOffset: Int, length: Int) {
        pool.use(file, forWriting = false) { it.readFully(offset, into, intoOffset, length) { paths[file] } }
            ?: throw MissingDataException("${paths[file]} is not there")
    }

    private suspend fun writeFile(piece: Int, file: Int, offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
        pool.use(file, forWriting = true) {
            journal.announce(journalPath, file, piece) { fingerprintOf(root.locate(paths[file])) }
            if (storageMode == StorageMode.ALLOCATE && !reserved[file]) {
                val before = it.length()
                try {
                    it.reserve(storage.files[file].size)
                } catch (e: Exception) {
                    val _ = runCatching { it.truncate(before) } // or the device would stay full
                    throw e
                }
                reserved[file] = true
            }
            it.writeAt(offset, from, fromOffset, length)
        }
    }

    /** No byte ever arrives for a file without any, so somebody has to make it. */
    private suspend fun makeEmptyFiles() = emptyFilesLock.withLock {
        if (emptyFilesMade) return@withLock
        for ((i, file) in storage.files.withIndex()) {
            if (file.size == 0L && !file.isPadFile && file.symlinkTarget == null && !excluded[i]) {
                pool.use(i, forWriting = true) {}
            }
        }
        emptyFilesMade = true
    }

    // --- pieces ------------------------------------------------------------------------------

    private suspend fun readInto(piece: Int, offset: Int, into: ByteArray, intoOffset: Int, length: Int) {
        // the buffer may have been used before, and nobody reads the pad files
        into.fill(0, intoOffset, intoOffset + length)
        storage.forEachSegment(piece, offset, length) { file, fileOffset, at, n ->
            if (excluded[file]) readExcluded(piece, offset + at, file, fileOffset, into, intoOffset + at, n)
            else readFile(file, fileOffset, into, intoOffset + at, n)
        }
    }

    /** The newest bytes of an excluded file are in the part file. Others may be from before it was excluded. */
    private suspend fun readExcluded(
        piece: Int, offset: Int, file: Int, fileOffset: Long, into: ByteArray, intoOffset: Int, length: Int,
    ) {
        var at = 0
        while (at < length) {
            val run = partLock.withLock {
                part.runAt(piece, offset + at, length - at).also {
                    if (it > 0) part.read(root, piece, offset + at, into, intoOffset + at, it)
                }
            }
            if (run < 0) readFile(file, fileOffset + at, into, intoOffset + at, -run)
            at += if (run < 0) -run else run
        }
    }

    override suspend fun read(piece: Int, offset: Int, length: Int): ByteArray {
        storage.requireBlockRange(piece, offset, length)
        return shared { ByteArray(length).also { readInto(piece, offset, it, 0, length) } }
    }

    override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
        storage.requireBlockRange(piece, offset, data.size)
        shared {
            if (!emptyFilesMade) makeEmptyFiles()
            storage.forEachSegment(piece, offset, data.size) { file, fileOffset, at, n ->
                if (excluded[file]) partLock.withLock { part.write(root, piece, offset + at, data, at, n) }
                else writeFile(piece, file, fileOffset, data, at, n)
            }
        }
    }

    override suspend fun hashPiece(piece: Int): PieceHashes {
        val size = storage.pieceSize(piece)
        return shared {
            val hasher = PieceHasher(storage, piece)
            val buffer = ByteArray(minOf(size, HASH_BUFFER_SIZE))
            var at = 0
            while (at < size) {
                val n = minOf(size - at, buffer.size)
                readInto(piece, at, buffer, 0, n)
                hasher.add(buffer, n)
                at += n
            }
            hasher.result()
        }
    }

    /**
     * The pieces whose bytes may all be there, going by the sizes of the files. Whether they are the
     * right ones only [hashPiece] can tell.
     */
    override suspend fun checkExistingFiles(): BooleanArray = shared {
        val sizes = LongArray(storage.numFiles) { file ->
            if (storage.files[file].isPadFile) 0L
            else SystemFileSystem.metadataOrNull(Path(root.locate(paths[file])))?.takeIf { it.isRegularFile }?.size ?: 0L
        }
        partLock.withLock {
            BooleanArray(storage.numPieces) { piece ->
                var all = true
                storage.forEachSegment(piece, 0, storage.pieceSize(piece)) { file, fileOffset, at, n ->
                    if (sizes[file] < fileOffset + n && !(excluded[file] && part.runAt(piece, at, n) == n)) all = false
                }
                all
            }
        }
    }

    override suspend fun fingerprints(): List<String> = shared {
        journal.mark(journalPath)
        currentFingerprints(endWindows = true)
    }

    override suspend fun writtenSince(then: List<String>): OwnWrites? = shared {
        journal.writtenSince(journalPath, then, currentFingerprints(endWindows = false))
    }

    private suspend fun currentFingerprints(endWindows: Boolean): List<String> {
        // The part file's own index would be written later, and look like a change.
        val ofPart = partLock.withLock {
            if (excluded.any { it }) part.flush(root)
            fingerprintOf(root.locate(part.name)).orEmpty()
        }
        return storage.files.mapIndexed { i, file ->
            val own = if (file.isPadFile) "" else pool.undisturbed(i) {
                if (endWindows) journal.endWindow(i)
                fingerprintOf(root.locate(paths[i])).orEmpty()
            }
            // the bytes of such a file can be in either place
            if (excluded[i] && ofPart.isNotEmpty()) "$own + $ofPart" else own
        }
    }

    override suspend fun openFiles(): Int = pool.size()

    override suspend fun flush(): Unit = shared {
        pool.flush()
        partLock.withLock { part.flush(root) }
    }

    override suspend fun closeUnusedFiles(time: Duration): Unit = shared { pool.closeUnused(time) }

    // --- changes that need everything to stand still ------------------------------------------

    override suspend fun close(): Unit = exclusively {
        if (closed) return@exclusively
        closed = true
        val files = runCatching { pool.closeAll() }
        val rest = runCatching { if (loaded) part.flush(root) }
        part.close()
        journal.delete(journalPath)
        files.getOrThrow()
        rest.getOrThrow()
    }

    override suspend fun setFilePriorities(priorities: IntArray) {
        require(priorities.size == storage.numFiles) { "${priorities.size} priorities for ${storage.numFiles} files" }
        val excludedNow = BooleanArray(storage.numFiles) { priorities[it] == 0 && !storage.files[it].isPadFile }
        exclusively {
            if (closed) throw StorageClosedException()
            if (ready) takeFromPartFile(excludedNow)
            val hasNewEmptyOnes = storage.files.indices.any { storage.files[it].size == 0L && excluded[it] && !excludedNow[it] }
            excluded = excludedNow
            if (emptyFilesMade || hasNewEmptyOnes) {
                emptyFilesMade = false
                makeEmptyFiles() // there may be no more writes that would do it
            }
        }
    }

    /**
     * Copy what the part file has of the files that are not in [excludedNow] to where it belongs.
     * If that fails, everything is still in the part file.
     */
    private suspend fun takeFromPartFile(excludedNow: BooleanArray) {
        val taken = HashMap<Int, ArrayList<IntRange>>()
        val buffer = ByteArray(HASH_BUFFER_SIZE)
        for (piece in part.pieces) {
            storage.forEachSegment(piece, 0, storage.pieceSize(piece)) { file, fileOffset, start, length ->
                if (!excludedNow[file]) {
                    var at = 0
                    while (at < length) {
                        val run = part.runAt(piece, start + at, minOf(length - at, buffer.size))
                        if (run > 0) {
                            part.read(root, piece, start + at, buffer, 0, run)
                            writeFile(piece, file, fileOffset + at, buffer, 0, run)
                            taken.getOrPut(piece) { ArrayList() } += start + at until start + at + run
                        }
                        at += if (run < 0) -run else run
                    }
                }
            }
        }
        if (taken.isEmpty()) return
        pool.flush()
        part.remove(root, taken)
    }

    override suspend fun move(newSavePath: String): Unit = exclusively {
        if (closed) throw StorageClosedException()
        load()
        if (newSavePath == root.path) return@exclusively
        val target = StorageRoot(newSavePath)
        closeFiles()
        if (isSameDirectory(newSavePath, root.path)) {
            root = target
            return@exclusively
        }
        val names = storage.files.indices.filter { !storage.files[it].isPadFile }.map { paths[it] } + part.name + part.indexName
        val all = names.distinct().map { root.locate(it) to target.locate(it) }
        // Also where a file is still to be downloaded to there must be nothing of anybody else's.
        for ((_, to) in all) mover(root).checkFree(to)
        createDirectories(newSavePath)
        mover(root).run(all.filter { (from, _) -> existsFile(from) })
        val old = root
        root = target
        removeEmptyDirectories(old, names)
    }

    override suspend fun rename(fileIndex: Int, newName: String): Unit = exclusively {
        require(fileIndex in storage.files.indices) { "file index $fileIndex out of range" }
        if (closed) throw StorageClosedException()
        load()
        val old = paths[fileIndex]
        if (old == newName) return@exclusively
        val to = root.locate(newName)
        checkNames(paths.copyOf().also { it[fileIndex] = newName })
        pool.close(fileIndex)
        val from = root.locate(old)
        if (ours[fileIndex] && existsFile(from)) mover(root).run(listOf(from to to))
        // Before the first use this only tells us about a name from an earlier run, and that file is ours.
        else if (ready) mover(root).checkFree(to)
        paths[fileIndex] = newName
        removeEmptyDirectories(root, listOf(old))
    }

    override suspend fun adoptFile(fileIndex: Int): Unit = exclusively { ours[fileIndex] = true }

    override suspend fun restoreNames(names: Map<Int, String>) {
        for (file in names.keys) require(file in storage.files.indices) { "file index $file out of range" }
        exclusively {
            if (closed) throw StorageClosedException()
            load()
            val new = paths.copyOf()
            for ((file, name) in names) {
                val _ = root.locate(name) // throws if it leads out of the save directory
                new[file] = name
            }
            checkNames(new)
            if (ready) moveToNames(new)
            new.copyInto(paths)
            for (file in names.keys) ours[file] = true
        }
    }

    /** Throw if two of our files would have the same one of [names], or if one would be a directory of another. */
    private fun checkNames(names: Array<String>) {
        val onDisk = names.filterIndexed { i, _ -> !storage.files[i].isPadFile }
        val taken = hashSetOf(foldCase(part.name), foldCase(part.indexName))
        for (name in onDisk) if (!taken.add(foldCase(name))) throw StorageCollisionException(root.locate(name))
        for (name in onDisk) forEachDirectory(name) { if (foldCase(it) in taken) throw StorageCollisionException(root.locate(it)) }
    }

    /** Move what is there to the names in [new], all or nothing. */
    private suspend fun moveToNames(new: Array<String>) {
        val changed = paths.indices.filter { paths[it] != new[it] && !storage.files[it].isPadFile }
        val moves = ArrayList<Pair<String, String>>()
        for (file in changed) {
            val from = root.locate(paths[file])
            val to = root.locate(new[file])
            // If only the new one is there, it is ours from an earlier run.
            if (existsFile(from)) moves += from to to else if (!existsFile(to)) mover(root).checkFree(to)
        }
        for ((_, to) in moves) mover(root).checkFree(to)
        for (file in changed) pool.close(file)
        mover(root).run(moves)
        removeEmptyDirectories(root, changed.map { paths[it] })
    }

    override suspend fun renamedFiles(): Map<Int, String> = exclusively {
        paths.indices.filter { paths[it] != storage.files[it].path }.associateWith { paths[it] }
    }

    private fun isSameDirectory(one: String, other: String): Boolean {
        val paths = listOf(Path(one), Path(other))
        return paths.all(SystemFileSystem::exists) && SystemFileSystem.resolve(paths[0]) == SystemFileSystem.resolve(paths[1])
    }

    private suspend fun closeFiles() {
        pool.closeAll()
        part.flush(root)
        part.close()
        journal.delete(journalPath)
        reserved.fill(false)
    }

    private fun mover(from: StorageRoot) = StorageMove(from.locate("${part.name}.move"), open)

    /** Delete the directories of [names] below [from] that have nothing in them any more. */
    private fun removeEmptyDirectories(from: StorageRoot, names: List<String>) {
        val directories = HashSet<String>()
        for (name in names) {
            var above = name.substringBeforeLast('/', "")
            while (above.isNotEmpty() && directories.add(above)) above = above.substringBeforeLast('/', "")
        }
        for (directory in directories.sortedByDescending { it.length }) {
            val _ = runCatching {
                val path = Path(from.locate(directory))
                if (SystemFileSystem.list(path).isEmpty()) SystemFileSystem.delete(path)
            }
        }
    }

    public companion object {
        /** The `file_pool_size` of libtorrent. */
        internal const val DEFAULT_MAX_OPEN_FILES = 40

        /** A multiple of the block size, so that no block is split. */
        internal const val HASH_BUFFER_SIZE = 256 * 1024
    }
}

/** The index of the file that has the byte at [position] of the torrent. Files without any bytes have none. */
internal fun FileStorage.fileAt(position: Long): Int {
    var low = 0
    var high = numFiles
    while (low < high) {
        val middle = (low + high) ushr 1
        if (files[middle].offset + files[middle].size > position) high = middle else low = middle + 1
    }
    return low
}

/** Hashes [piece], which comes in chunks. Every chunk but the last is a multiple of 16 KiB long. */
internal class PieceHasher(storage: FileStorage, piece: Int) {
    private val v1 = if (storage.piecesEndWithFiles) null else Hasher()
    private val leaves = ArrayList<Sha256Hash>()

    /** How much of what is still to come has v2 hashes. A pad file behind the file does not. */
    private var inFile = if (storage.files[storage.fileForPiece(piece)].piecesRoot != null) storage.pieceSizeInFile(piece) else 0

    fun add(bytes: ByteArray, length: Int, offset: Int = 0) {
        v1?.update(bytes, offset, length)
        val n = minOf(length, inFile)
        for (at in 0 until n step BLOCK_SIZE) leaves += Hasher256.hash(bytes, offset + at, minOf(BLOCK_SIZE, n - at))
        inFile -= n
    }

    fun result() = PieceHashes(v1?.final(), leaves)

    private companion object {
        internal const val BLOCK_SIZE = 16 * 1024
    }
}
