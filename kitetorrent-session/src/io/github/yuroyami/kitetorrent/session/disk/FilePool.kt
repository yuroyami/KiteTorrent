// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The open files of one torrent, at most [maxOpen] of them. When another one is needed, the one
 * that nobody has used for the longest time is closed. libtorrent does the same (file_pool).
 *
 * There are two kinds of locks. [lock] is for the table, and each entry has one for its file,
 * which makes a seek and the transfer after it one step. [lock] is never taken while holding
 * the other.
 */
internal class FilePool(private val maxOpen: Int, private val open: (file: Int, forWriting: Boolean) -> FileAccess?) {
    private class Entry(val access: FileAccess) {
        val lock = Mutex()
        var users = 0
        var lastUse = 0L
        var dirty = false
    }

    private val lock = Mutex()
    private val entries = HashMap<Int, Entry>()
    private var uses = 0L

    /** How many files are open now. */
    suspend fun size(): Int = lock.withLock { entries.size }

    /** Run [block] with [file], and nobody else has it meanwhile. Null if there is no such file to read. */
    suspend fun <T : Any> use(file: Int, forWriting: Boolean, block: (FileAccess) -> T): T? {
        val entry = lock.withLock {
            val entry = entries[file] ?: run {
                makeRoomLocked()
                Entry(open(file, forWriting) ?: return null).also { entries[file] = it }
            }
            entry.users++
            entry.lastUse = ++uses
            entry
        }
        return with(entry) {
            if (forWriting) dirty = true
            block(access)
        }
    }

    private suspend fun <T> with(entry: Entry, block: Entry.() -> T): T = try {
        entry.lock.withLock { entry.block() }
    } finally {
        withContext(NonCancellable) { lock.withLock { entry.users-- } }
    }

    private fun makeRoomLocked() {
        while (entries.size >= maxOpen) {
            // The owner lets no more than maxOpen operations in, so there is one.
            val idle = entries.entries.filter { it.value.users == 0 }.minByOrNull { it.value.lastUse } ?: return
            val entry = idle.value
            entries.remove(idle.key)
            entry.end()
        }
    }

    private fun Entry.end() {
        try {
            if (dirty) access.flush()
        } finally {
            access.close()
        }
    }

    /** Return once everything written to any of the files is on the device. */
    suspend fun flush() {
        var failure: Throwable? = null
        // One after the other, so that there is always one that can be closed to make room. That is
        // flushed too then.
        for (file in lock.withLock { entries.keys.toList() }) {
            val entry = lock.withLock { entries[file]?.also { it.users++ } } ?: continue
            try {
                with(entry) {
                    if (dirty) access.flush()
                    dirty = false
                }
            } catch (e: Exception) {
                failure = failure ?: e
            }
        }
        failure?.let { throw it }
    }

    /** Close [file] if it is open. Nobody may be using it. */
    suspend fun close(file: Int) {
        lock.withLock { entries.remove(file) }?.end()
    }

    /** Close every file, also when one of them fails. Nobody may be using any. */
    suspend fun closeAll() {
        val all = lock.withLock { entries.values.toList().also { entries.clear() } }
        var failure: Throwable? = null
        for (entry in all) runCatching { entry.end() }.onFailure { failure = failure ?: it }
        failure?.let { throw it }
    }
}
