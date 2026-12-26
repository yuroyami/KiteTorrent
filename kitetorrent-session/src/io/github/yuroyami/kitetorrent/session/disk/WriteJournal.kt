// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What a storage writes after its fingerprints were taken, so that a run that was killed does not have
 * to hash every file that has changed. The journal is a small file next to the others.
 *
 * It says beforehand what is going to happen, one line each:
 * - `s`: fingerprints were taken.
 * - `p 12`: piece 12 is going to be written.
 * - `w 3 1700000000000 100 99.5 7`: file 3 has this fingerprint now, and is going to be written until that
 *   time, in milliseconds.
 *
 * So a file whose time of change is outside of these times was changed by somebody else. What anybody
 * does to a file at the same time as we do cannot be told apart, as little as it can without a journal.
 */
internal class WriteJournal(
    numFiles: Int,
    private val open: (path: String, readOnly: Boolean) -> FileAccess,
    private val now: () -> Long,
) {
    private val lock = Mutex()
    private val until = LongArray(numFiles)
    private val announced = HashSet<Int>()
    private var access: FileAccess? = null
    private var end = 0L

    /** Without any fingerprints there is nothing that the journal could be compared with. */
    private var isActive = false

    /** Fingerprints are about to be taken. Those of the open files after [endWindow]. */
    suspend fun mark(path: String) = lock.withLock {
        isActive = true
        announced.clear()
        if (end > MAX_SIZE) discard(path)
        if (access != null) append(path, "s\n")
    }

    /** The next write to [file] has to be announced again. Nobody may be writing to it. */
    suspend fun endWindow(file: Int) = lock.withLock { until[file] = 0L }

    /** [piece] is about to be written to [file]. Nobody else may be writing to the file. */
    suspend fun announce(path: String, file: Int, piece: Int, fingerprint: () -> String?) = lock.withLock {
        if (!isActive) return@withLock
        val time = now()
        val lines = StringBuilder()
        if (announced.add(piece)) lines.append("p $piece\n")
        if (time !in until[file] - WINDOW until until[file] - WINDOW / 2) {
            until[file] = time + WINDOW
            lines.append("w $file ${until[file]} ${fingerprint().orEmpty()}\n")
        }
        if (lines.isNotEmpty()) append(path, lines.toString())
    }

    /** A journal that cannot be written costs a check after a crash, and no download. Hold [lock]. */
    private fun append(path: String, lines: String) {
        try {
            val file = access ?: run {
                createParent(path)
                open(path, false).also {
                    access = it
                    end = it.length()
                    append(path, "\ns\n") // a killed run may have left half a line
                }
            }
            val bytes = lines.encodeToByteArray()
            file.writeAt(end, bytes, 0, bytes.size)
            end += bytes.size
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            isActive = false
            discard(path)
        }
    }

    private fun discard(path: String) {
        val _ = runCatching { access?.close() }
        access = null
        end = 0L
        until.fill(0L)
        announced.clear()
        val _ = runCatching { deleteFile(path) }
    }

    /** The files have ended, or are going somewhere else. */
    suspend fun delete(path: String) = lock.withLock { discard(path) }

    /** See [DiskIo.writtenSince]. [current] is what the files are like now. */
    suspend fun writtenSince(path: String, then: List<String>, current: List<String>): OwnWrites? = lock.withLock {
        isActive = true
        val lines = try {
            read(path)
        } catch (_: Exception) {
            return@withLock null
        }
        val files = HashSet<Int>()
        var from = lines.size
        for (file in current.indices) {
            val before = then.getOrNull(file).orEmpty()
            if (before.isEmpty() || current[file].isEmpty() || before == current[file]) continue
            val windows = lines.withIndex().mapNotNull { (at, line) -> Window.of(line, at)?.takeIf { it.file == file } }.dropWhile { it.before != before }
            // Each state that the file was in has to come from the window before it.
            val states = windows.drop(1).map { it.before } + current[file]
            if (windows.isEmpty() || !windows.zip(states).all { (window, state) -> window.explains(state, before) }) continue
            files += file
            val marked = (windows.first().at downTo 0).firstOrNull { lines[it] == "s" } ?: 0
            from = minOf(from, marked)
        }
        OwnWrites(files, lines.drop(from).filter { it.startsWith("p ") }.mapNotNullTo(HashSet()) { it.drop(2).toIntOrNull() })
    }

    private fun read(path: String): List<String> {
        if (!existsFile(path)) return emptyList()
        val file = open(path, true)
        try {
            // a journal gets hardly longer than this before it starts anew
            val bytes = ByteArray(file.length().coerceAtMost(MAX_SIZE * 2).toInt())
            file.readFully(0, bytes, 0, bytes.size) { path }
            return bytes.decodeToString().substringBeforeLast('\n', "").lines() // the last one may be cut short
        } finally {
            file.close()
        }
    }

    private class Window(val at: Int, val file: Int, val until: Long, val before: String) {
        /** [state] can have come about within this window, and is still the file that it was at [start]. */
        fun explains(state: String, start: String): Boolean {
            val (_, time, id) = state.split(' ', limit = 3).takeIf { it.size == 3 } ?: return false
            return id == start.split(' ', limit = 3).getOrNull(2) && (millisOf(time) ?: return false) <= until
        }

        companion object {
            fun of(line: String, at: Int): Window? {
                val parts = line.split(' ', limit = 4)
                if (parts.size != 4 || parts[0] != "w") return null
                return Window(at, parts[1].toIntOrNull() ?: return null, parts[2].toLongOrNull() ?: return null, parts[3])
            }
        }
    }

    companion object {
        /** How long, in milliseconds, a file may be written before that is announced again. */
        internal const val WINDOW = 10_000L
        private const val MAX_SIZE = 1L shl 20

        /**
         * The milliseconds since 1970 of the time in a fingerprint. The platforms write seconds and
         * nanoseconds, only nanoseconds, or on an old Android milliseconds or seconds.
         */
        internal fun millisOf(time: String): Long? {
            if ('.' in time) return (time.substringBefore('.').toLongOrNull() ?: return null) * 1000 + (time.substringAfter('.').toLongOrNull() ?: return null) / 1_000_000
            val number = time.toLongOrNull() ?: return null
            return if (number > 100_000_000_000_000L) number / 1_000_000 else if (number > 100_000_000_000L) number else number * 1000
        }
    }
}
