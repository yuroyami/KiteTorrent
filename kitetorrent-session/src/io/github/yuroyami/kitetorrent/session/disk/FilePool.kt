// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.nonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The open files of one torrent, at most [maxOpen] of them. When another one is needed, the one
 * that nobody has used for the longest time is closed. libtorrent does the same (file_pool).
 *
 * A file that is closed to make room is not synced then, because the others would wait for that. The pool
 * remembers it, and the next [flush] opens it again.
 *
 * There are two kinds of locks. [lock] is for the table, and each entry has one for its file,
 * which makes a seek and the transfer after it one step. [lock] is never taken while holding
 * the other.
 */
internal class FilePool(private val maxOpen: Int, private val open: (file: Int, forWriting: Boolean) -> FileAccess?) {
    private class Entry(val access: FileAccess) {
        val lock = Mutex()

        /** Held during a sync, so that whoever wants another one at that time waits for the data too. */
        val syncing = Mutex()
        var users = 0
        var lastUse = 0L
        var usedAt = TimeSource.Monotonic.markNow()

        /** It has data that may not be on the device. Only the holder of the entry's lock changes it. */
        var dirty = false
    }

    private val lock = Mutex()
    private val entries = HashMap<Int, Entry>()
    private var uses = 0L

    /** Files that are closed, and have data that may not be on the device. */
    private val unsynced = HashSet<Int>()

    /** How many files are open now. */
    suspend fun size(): Int = lock.withLock { entries.size }

    /** Run [block] with [file], and nobody else has it meanwhile. Null if there is no such file to read. */
    suspend fun <T : Any> use(file: Int, forWriting: Boolean, block: suspend (FileAccess) -> T): T? {
        val entry = enter(file, forWriting) ?: return null
        return with(entry) {
            if (forWriting) dirty = true
            block(access)
        }
    }

    /** Run [block] while nobody reads or writes [file]. This does not open it. */
    suspend fun <T> undisturbed(file: Int, block: suspend () -> T): T {
        val entry = lock.withLock { entries[file]?.also { it.users++ } } ?: return block()
        return with(entry) { block() }
    }

    /** The entry of [file], which stays open until [leave]. */
    private suspend fun enter(file: Int, forWriting: Boolean): Entry? = lock.withLock {
        val entry = entries[file] ?: run {
            makeRoomLocked()
            val access = open(file, forWriting)
            val isUnsynced = unsynced.remove(file)
            if (access == null) return@withLock null
            Entry(access).also {
                it.dirty = isUnsynced
                entries[file] = it
            }
        }
        entry.users++
        entry.lastUse = ++uses
        entry.usedAt = TimeSource.Monotonic.markNow()
        entry
    }

    private suspend fun leave(entry: Entry) = nonCancellable { lock.withLock { entry.users-- } }

    private suspend fun <T> with(entry: Entry, block: suspend Entry.() -> T): T = try {
        entry.lock.withLock { entry.block() }
    } finally {
        leave(entry)
    }

    private fun makeRoomLocked() {
        while (entries.size >= maxOpen) {
            // The owner lets no more than maxOpen operations in, so there is one.
            val idle = entries.entries.filter { it.value.users == 0 }.minByOrNull { it.value.lastUse } ?: return
            closeLocked(idle.key, idle.value)
        }
    }

    private fun closeLocked(file: Int, entry: Entry) {
        entries.remove(file)
        if (entry.dirty) unsynced += file
        entry.access.close()
    }

    /** Sync the file of [entry]. Others can go on writing to it, and then it needs another one. */
    private suspend fun sync(entry: Entry) {
        entry.syncing.withLock {
            val isDue = entry.lock.withLock { entry.dirty.also { entry.dirty = false } }
            if (isDue) try {
                entry.access.flush()
            } catch (e: Exception) {
                nonCancellable { entry.lock.withLock { entry.dirty = true } }
                throw e
            }
        }
    }

    /** Return once everything written to any of the files is on the device. */
    suspend fun flush() {
        var failure: Throwable? = null
        // One after the other, so that there is always one that can be closed to make room.
        for (file in lock.withLock { entries.keys + unsynced }) {
            try {
                // One that is gone has nothing to sync any more.
                val entry = enter(file, forWriting = false) ?: continue
                try {
                    sync(entry)
                } finally {
                    leave(entry)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = failure ?: e
            }
        }
        failure?.let { throw it }
    }

    /** Sync and close the files that nobody has used for [time]. */
    suspend fun closeUnused(time: Duration) {
        for (file in lock.withLock { entries.filterValues { it.isUnusedFor(time) }.keys.toList() }) {
            val entry = lock.withLock { entries[file]?.takeIf { it.isUnusedFor(time) }?.also { it.users++ } } ?: continue
            try {
                sync(entry)
            } finally {
                leave(entry)
            }
            lock.withLock { if (entries[file] === entry && entry.isUnusedFor(time)) closeLocked(file, entry) }
        }
    }

    private fun Entry.isUnusedFor(time: Duration) = users == 0 && usedAt.elapsedNow() >= time

    /** Close [file] if it is open. Nobody may be using it. The next [flush] finds it at its new place. */
    suspend fun close(file: Int): Unit = lock.withLock { entries[file]?.let { closeLocked(file, it) } }

    /** Sync and close every file, also when one of them fails. Nobody may be using any. */
    suspend fun closeAll() {
        val synced = runCatching { flush() }
        val closed = lock.withLock { entries.toList().map { (file, entry) -> runCatching { closeLocked(file, entry) } } }
        synced.getOrThrow()
        for (result in closed) result.getOrThrow()
    }
}
