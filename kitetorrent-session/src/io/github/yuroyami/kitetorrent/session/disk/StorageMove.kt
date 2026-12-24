package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Moves files as one step: either all of them arrive or all of them are where they were. Nothing
 * that is at the destination already is touched.
 *
 * The plan is written to [journal] first. If the process dies in the middle, [recover] puts the
 * files back at the next start.
 */
internal class StorageMove(
    private val journal: String,
    private val open: (path: String, readOnly: Boolean) -> FileAccess,
) {
    /** Move each first path to the second one. They are files that exist, and no two are the same. */
    fun run(moves: List<Pair<String, String>>) {
        for ((_, to) in moves) checkFree(to)
        writeJournal(moves)
        val done = ArrayList<Pair<String, String>>()
        val copied = ArrayList<String>()
        try {
            for ((from, to) in moves) {
                createParent(to)
                done += from to to
                if (!rename(from, to)) {
                    copy(from, to)
                    copied += from
                }
            }
        } catch (e: Exception) {
            // Whatever cannot be put back now is put back by [recover].
            if (done.all { (from, to) -> runCatching { putBack(from, to) }.isSuccess }) runCatching { deleteFile(journal) }
            throw e
        }
        deleteFile(journal) // from here on the new place is the right one
        for (path in copied) runCatching { deleteFile(path) }
    }

    /** Undo a move that a crash cut short. */
    fun recover() {
        if (!existsFile(journal)) return
        for ((from, to) in readJournal()) putBack(from, to)
        deleteFile(journal)
    }

    private fun checkFree(path: String) {
        if (SystemFileSystem.exists(Path(path))) throw StorageCollisionException(path)
        var above = Path(path).parent
        while (above != null) {
            val there = SystemFileSystem.metadataOrNull(above)
            if (there != null) {
                if (!there.isDirectory) throw StorageCollisionException(above.toString())
                return
            }
            above = above.parent
        }
    }

    /** False if it is not possible, as between two devices. */
    private fun rename(from: String, to: String): Boolean = try {
        SystemFileSystem.atomicMove(Path(from), Path(to))
        true
    } catch (e: Exception) {
        if (!existsFile(from)) throw e
        false
    }

    private fun copy(from: String, to: String) {
        val source = open(from, true)
        try {
            val target = open(to, false)
            try {
                val size = source.length()
                val buffer = ByteArray(1 shl 20)
                var at = 0L
                while (at < size) {
                    val n = minOf(size - at, buffer.size.toLong()).toInt()
                    source.readFully(at, buffer, 0, n) { from }
                    target.writeAt(at, buffer, 0, n)
                    at += n
                }
                target.flush()
            } finally {
                target.close()
            }
        } finally {
            source.close()
        }
    }

    private fun putBack(from: String, to: String) {
        if (!existsFile(to)) return
        // With both there, the one at the destination is a copy, and maybe only a part of one.
        if (existsFile(from)) return deleteFile(to)
        createParent(from)
        if (!rename(to, from)) {
            copy(to, from)
            deleteFile(to)
        }
    }

    /** The paths, each ended by a NUL, which no path contains, and an empty one to show that it is whole. */
    private fun writeJournal(moves: List<Pair<String, String>>) {
        val text = moves.joinToString("") { (from, to) -> "$from\u0000$to\u0000" } + "\u0000"
        createParent(journal)
        deleteFile(journal)
        val file = open(journal, false)
        try {
            val bytes = text.encodeToByteArray()
            file.writeAt(0, bytes, 0, bytes.size)
            file.flush()
        } catch (e: IOException) {
            runCatching { deleteFile(journal) }
            throw e
        } finally {
            file.close()
        }
    }

    private fun readJournal(): List<Pair<String, String>> {
        val file = open(journal, true)
        val text = try {
            ByteArray(file.length().toInt()).also { file.readFully(0, it, 0, it.size) { "the journal" } }.decodeToString()
        } finally {
            file.close()
        }
        // cut short, so nothing had been moved yet
        if (!text.endsWith("\u0000\u0000")) return emptyList()
        return text.dropLast(2).split('\u0000').chunked(2).filter { it.size == 2 }.map { (from, to) -> from to to }
    }
}
