// Derived from libtorrent 2.0.12: include/libtorrent/disk_interface.hpp, include/libtorrent/storage_defs.hpp
// Copyright (c) 2006-2007, 2009, 2013-2022, Arvid Norberg
// Copyright (c) 2016, 2018, 2021, Alden Torres
// Copyright (c) 2017-2018, Steven Siloti
// Copyright (c) 2023, Vladimir Golovnev
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlin.time.Duration

/** A block within a piece: [piece] index, byte [offset] into the piece, and [length]. */
public data class BlockRequest(val piece: Int, val offset: Int, val length: Int)

/**
 * The hashes of a piece: its v1 SHA-1, which is null if the torrent is v2 only, and the SHA-256 of each
 * 16 KiB block. The blocks are those of the file that the piece starts in, without the pad file behind
 * it. There are none if that file has no v2 root to compare them with.
 */
public data class PieceHashes(val v1: Sha1Hash?, val v2Leaves: List<Sha256Hash>)

/**
 * The disk subsystem boundary. This is the Kotlin counterpart of libtorrent's
 * `disk_interface` (disk_interface.hpp). libtorrent dispatches each operation to a
 * thread pool and hands back the result through a completion callback; here every
 * operation simply suspends, so the caller writes straight-line coroutine code and
 * the implementation is free to run blocking file I/O on an I/O dispatcher.
 *
 * Implementations live per-platform (a kotlinx-io-backed one for JVM/Android/native);
 * this interface keeps the engine itself storage-agnostic, exactly as libtorrent's
 * does, which is what makes an in-memory test double trivial.
 *
 * A torrent owns its storage from the moment that it is added, and closes it once when it is removed.
 * To move or rename files, ask the torrent and not the storage.
 */
public interface DiskIo {

    /**
     * Read [length] bytes at [offset] within [piece].
     *
     * The result is always exactly [length] bytes. A range outside the piece throws
     * [IllegalArgumentException]. Where the storage ends before the range does, this throws
     * [MissingDataException] and does not make the bytes up. A hole inside a sparse file still
     * reads as zeros, so only read what a hash check has confirmed.
     */
    public suspend fun read(piece: Int, offset: Int, length: Int): ByteArray

    /** Write [data] at [offset] within [piece]. The bytes are owned by the callee after the call. */
    public suspend fun write(piece: Int, offset: Int, data: ByteArray)

    /**
     * Hash a fully-downloaded [piece] for verification against the torrent's hashes.
     * Throws [MissingDataException] if the storage ends before the piece does.
     */
    public suspend fun hashPiece(piece: Int): PieceHashes

    /**
     * The pieces that may be there completely, so that it is worth hashing them. This does not say
     * that they are right.
     */
    public suspend fun checkExistingFiles(): BooleanArray

    /**
     * What tells whether the data of each file is still the same after a restart: one text for each
     * file, which is empty for a file that is not there. It has to change with every write, by whoever.
     * Null means that nothing but this object can change the data, so that there is nothing to compare.
     */
    public suspend fun fingerprints(): List<String>? = null

    /**
     * What this storage has written itself since [then], which is an earlier result of [fingerprints] and
     * can be from a former run. Null if it does not know.
     */
    public suspend fun writtenSince(then: List<String>): OwnWrites? = null

    /** How many files are open now. 0 in backends without files. */
    public suspend fun openFiles(): Int = 0

    /**
     * Return once everything written before this call is on the device. The session calls it before it
     * says in resume data which pieces are there, and when a torrent finishes, pauses or closes. It does
     * not call it for each piece.
     */
    public suspend fun flush()

    /**
     * Write out and close the files that nobody has used for [time]. They are opened again when somebody
     * needs them. Nothing happens in backends without files.
     */
    public suspend fun closeUnusedFiles(time: Duration) {}

    /** Write everything out and release the files. Whatever still runs is waited for. Idempotent. */
    public suspend fun close()

    /**
     * Say which files the user wants: one priority for each, and 0 for the ones that are not to be
     * downloaded. The session calls this whenever that changes, and before it reads or writes
     * anything. If this throws, everything is as it was before.
     *
     * With [FileDiskIo] a file of priority 0 is no longer written. What still arrives of it goes to
     * the part file. A file that is there already stays, and is still read. When the priority goes
     * up again, the part file's bytes move to the real file, and the space they took is used again
     * or given back.
     */
    public suspend fun setFilePriorities(priorities: IntArray) {}

    /**
     * Move everything to the directory [newSavePath]. This waits for what is running, and whatever
     * comes later uses the new place. Either all files are moved or, if this throws, none. A file
     * that is already at the destination is never replaced: that is a [StorageCollisionException].
     * Nothing happens in backends without files.
     */
    public suspend fun move(newSavePath: String) {}

    /**
     * Give the file at [fileIndex] the name [newName], a path below the save directory with '/'
     * between its parts. Like [move], this replaces nothing. The storage does not remember it, so
     * after a restart it has to be told with [restoreNames]. Nothing happens in backends without files.
     */
    public suspend fun rename(fileIndex: Int, newName: String) {}

    /**
     * Take the file names of an earlier run, as [renamedFiles] has returned them. Before the first use
     * this only says where the files are, and moves nothing. After that it renames each of them. It is
     * called before anything else, because the storage does not remember the names. Files that are not
     * in [names] have the name they had. If this throws before the first use, nothing has changed.
     */
    public suspend fun restoreNames(names: Map<Int, String>) {
        for ((file, name) in names) rename(file, name)
    }

    /**
     * The file at [fileIndex] has data of an earlier run, so [rename] may move it. A backend that has not
     * used a file yet cannot tell it from one of somebody else.
     */
    public suspend fun adoptFile(fileIndex: Int) {}

    /** The files that are not called what the torrent calls them. Empty in backends that keep no names. */
    public suspend fun renamedFiles(): Map<Int, String> = emptyMap()
}

/**
 * What a storage has written itself since some earlier moment.
 *
 * @property files the indices of the files that nobody else has changed since then.
 * @property pieces every piece that may have been written since then, wholly or in part.
 */
public class OwnWrites(public val files: Set<Int>, public val pieces: Set<Int>)

/** A read reached data that is not on disk, for example past the end of a file that was cut short. */
public class MissingDataException(message: String) : Exception(message)

/** Throws unless [length] bytes at [offset] lie inside [piece]. Written so that no sum can wrap. */
internal fun FileStorage.requireBlockRange(piece: Int, offset: Int, length: Int) {
    require(piece in 0 until numPieces) { "piece $piece is outside 0 until $numPieces" }
    val size = pieceSize(piece)
    require(offset in 0..size && length in 0..size - offset) {
        "$length bytes at $offset are outside piece $piece of $size bytes"
    }
}

/**
 * Call [action] for each part of a range of the torrent that lies in one file, without the ones
 * in pad files. `at` is where the part begins within the range.
 */
internal inline fun FileStorage.forEachSegment(
    piece: Int, offset: Int, length: Int,
    action: (file: Int, fileOffset: Long, at: Int, length: Int) -> Unit,
) {
    val start = piece.toLong() * pieceLength + offset
    var file = fileAt(start)
    var at = 0
    while (at < length) {
        check(file < numFiles) { "$length bytes at $offset of piece $piece are outside all files" }
        val entry = files[file]
        val fileOffset = start + at - entry.offset
        val n = minOf(entry.size - fileOffset, (length - at).toLong()).toInt()
        if (n > 0) {
            if (!entry.isPadFile) action(file, fileOffset, at, n)
            at += n
        }
        file++
    }
}

/**
 * How files are laid out on disk. This is the port of libtorrent's `storage_mode_t`
 * (storage_defs.hpp).
 */
public enum class StorageMode {
    /**
     * Reserve the whole space of a file with the first write to it, so that a full disk shows then and
     * not in the middle. Android and Apple systems have a call for that. On a JVM, and on filesystems
     * without it, the space is filled with zeros, which takes as long as writing the file.
     */
    ALLOCATE,

    /** Write pieces where they belong and rely on sparse files (the recommended default). */
    SPARSE,
}
