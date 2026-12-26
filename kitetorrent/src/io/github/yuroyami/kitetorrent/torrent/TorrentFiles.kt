// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException

/**
 * Reads the files out of an info dictionary. There are two forms: the list of v1, which can also be a
 * single `length`, and the tree of v2. Paths here are relative to the directory of the torrent.
 */
internal object TorrentFiles {
    class Item(
        val path: String,
        val size: Long,
        val isPad: Boolean = false,
        val symlink: String? = null,
        val isExecutable: Boolean = false,
        val isHidden: Boolean = false,
        val piecesRoot: Sha256Hash? = null,
    ) {
        /** Whether both describe the same file. */
        fun matches(o: Item): Boolean =
            path == o.path && size == o.size && symlink == o.symlink && isExecutable == o.isExecutable && isHidden == o.isHidden
    }

    private fun fail(error: LibtorrentError, detail: String? = null): Nothing = throw TorrentException(error, detail)

    /** The v1 files. The only one of a torrent without a list is called [name], like the torrent. */
    fun fromList(info: BdecodeNode, name: String): List<Item> {
        val list = info.dictFindList("files")
        if (!list.isValid) return listOf(itemOf(name, info))
        val room = Room(name)
        return List(list.listSize()) { i ->
            val file = list.listAt(i)
            if (file.type != BdecodeNode.Kind.DICT) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "file $i is no dictionary")
            val names = file.dictFindList("path.utf-8").takeIf { it.isValid } ?: file.dictFindList("path")
            val parts = partsOf(names)
            val problem = if (parts.isEmpty()) "file $i has no path" else problemOf(parts)
            when {
                problem == null -> itemOf(parts.joinToString("/").also(room::take), file)
                // Nobody writes those, and there are torrents in which they have no path.
                isPad(file) -> itemOf(".pad/$i", file)
                else -> fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, problem)
            }
        }
    }

    private fun partsOf(names: BdecodeNode): List<String> =
        if (!names.isValid) emptyList() else List(names.listSize()) { nameOf(names.listAt(it)) }

    /** What is wrong with a path of these [parts], or null. A separator inside a part must not get away as one between two. */
    private fun problemOf(parts: List<String>): String? {
        parts.firstNotNullOfOrNull(RelativePath::problemOfPart)?.let { return it }
        val length = parts.sumOf { it.length + 1 } - 1
        return if (length > RelativePath.MAX_LENGTH) "a path has $length characters" else null
    }

    private fun nameOf(node: BdecodeNode): String = if (node.type == BdecodeNode.Kind.STRING) nameOf(node.stringBytes()) else ""

    /**
     * A name as text. Old torrents have names in some other encoding, and nothing says in which. They
     * are read as Latin-1 then, so that different names stay different.
     */
    fun nameOf(bytes: ByteArray): String = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        CharArray(bytes.size) { (bytes[it].toInt() and 0xff).toChar() }.concatToString()
    }

    private fun isPad(file: BdecodeNode): Boolean = 'p' in file.dictFindStringValue("attr")

    private fun itemOf(path: String, file: BdecodeNode, piecesRoot: Sha256Hash? = null): Item {
        val attributes = file.dictFindStringValue("attr")
        val target = file.dictFindList("symlink path")
        val symlink = if (!target.isValid) null else partsOf(target).let { parts ->
            if (parts.isEmpty() || problemOf(parts) != null) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "a link leads to nowhere")
            parts.joinToString("/")
        }
        // a link has no data of its own, whatever the length says
        val size = if (symlink != null) 0L else file.dictFindIntValue("length", -1L)
        if (size < 0) fail(LibtorrentError.TORRENT_INVALID_LENGTH)
        return Item(path, size, 'p' in attributes, symlink, 'x' in attributes, 'h' in attributes, piecesRoot)
    }

    /**
     * Each file has its whole path with the name of the torrent in front, so a long name costs much
     * more memory than it takes in the torrent. This is counted before there are too many.
     */
    private class Room(private val name: String) {
        private var left = MAX_CHARACTERS

        fun take(path: String) {
            left -= name.length + path.length
            if (left < 0) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "the paths are too long")
        }
    }

    /**
     * The v2 files of the torrent [name]: a dictionary for each directory, and one with an empty key
     * for each file.
     */
    fun fromTree(tree: BdecodeNode, name: String): List<Item> {
        val out = ArrayList<Item>()
        collect(tree, "", out, Room(name))
        // the length of what a root belongs to is part of it, so there cannot be two
        val sizes = HashMap<Sha256Hash, Long>()
        for (file in out) if (file.piecesRoot != null && (sizes.getOrPut(file.piecesRoot) { file.size }) != file.size) {
            fail(LibtorrentError.TORRENT_INCONSISTENT_FILES, "'${file.path}' has the root of a file of another size")
        }
        return out
    }

    private fun collect(directory: BdecodeNode, path: String, out: ArrayList<Item>, room: Room) {
        if (directory.dictSize() == 0) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "a directory is empty")
        for (i in 0 until directory.dictSize()) {
            val (key, child) = directory.dictAt(i)
            if (child.type != BdecodeNode.Kind.DICT) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "an entry of the file tree is no dictionary")
            if (key.isEmpty()) {
                if (path.isEmpty() || directory.dictSize() > 1) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "'$path' is a file and a directory")
                out += leaf(path, child)
            } else {
                val name = nameOf(key)
                val below = if (path.isEmpty()) name else "$path/$name"
                (RelativePath.problemOfPart(name) ?: if (below.length > RelativePath.MAX_LENGTH) "a path has ${below.length} characters" else null)
                    ?.let { fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, it) }
                room.take(below)
                collect(child, below, out, room)
            }
        }
    }

    private fun leaf(path: String, file: BdecodeNode): Item {
        if (isPad(file)) fail(LibtorrentError.TORRENT_INVALID_PAD_FILE)
        val item = itemOf(path, file)
        if (item.size == 0L) return item
        if (FileStorage.blocksIn(item.size) > Merkle.MAX_LEAFS) fail(LibtorrentError.TORRENT_INVALID_LENGTH, "'$path' is too large for v2")
        val root = file.dictFindStringBytes("pieces root")
        if (root == null || root.size != Sha256Hash.SIZE || root.all { it == 0.toByte() }) fail(LibtorrentError.TORRENT_MISSING_PIECES_ROOT, path)
        return itemOf(path, file, Sha256Hash.of(root))
    }

    /** The v1 files of a hybrid torrent with the roots from the v2 files, if both describe the same data. */
    fun joined(v1: List<Item>, v2: List<Item>, pieceLength: Int): List<Item> {
        fun differ(detail: String): Nothing = fail(LibtorrentError.TORRENT_INCONSISTENT_FILES, detail)
        var next = 0
        var offset = 0L // where v2 has the next file
        var end = 0L // of the files so far in v1
        val out = v1.map { file ->
            val joined = if (file.isPad) file else {
                val other = v2.getOrNull(next++) ?: differ("v1 has more files")
                if (!file.matches(other)) differ("'${file.path}' and '${other.path}'")
                if (file.size > 0) {
                    if (end != offset) differ("'${file.path}' is at different places")
                    offset = ceilTo(offset + file.size, pieceLength)
                    if (offset > FileStorage.MAX_PIECES.toLong() * pieceLength) fail(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT)
                }
                Item(file.path, file.size, isPad = false, file.symlink, file.isExecutable, file.isHidden, other.piecesRoot)
            }
            if (file.size > Long.MAX_VALUE / 2 - end) fail(LibtorrentError.TORRENT_INVALID_LENGTH)
            end += file.size
            joined
        }
        if (next != v2.size) differ("v2 has more files")
        if (end > offset) differ("v1 has more data")
        return out
    }

    private fun ceilTo(size: Long, step: Int): Long = (size + step - 1) / step * step

    /** Enough for half a million files with paths of 100 characters. */
    private const val MAX_CHARACTERS = 50_000_000L

    /** No two files may have the same path, and none may be where another one needs a directory. */
    private fun checkPlaces(files: List<Item>) {
        var paths = files.mapNotNull { if (it.isPad) null else it.path }
        // Then the files below a path come right after it. Most torrents have them in that order.
        if ((1 until paths.size).any { compareByPart(paths[it - 1], paths[it]) >= 0 }) paths = paths.sortedWith(::compareByPart)
        for (i in 1 until paths.size) {
            val before = paths[i - 1]
            val path = paths[i]
            if (path == before) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "two files are called '$path'")
            if (path.length > before.length && path[before.length] == '/' && path.startsWith(before)) {
                fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "'$before' is a file and a directory")
            }
        }
    }

    /** The order of the characters, but with '/' before all others. */
    private fun compareByPart(a: String, b: String): Int {
        for (i in 0 until minOf(a.length, b.length)) {
            if (a[i] == b[i]) continue
            return if (a[i] == '/') -1 else if (b[i] == '/') 1 else a[i].compareTo(b[i])
        }
        return a.length - b.length
    }

    /** Puts the files one after the other, and checks what must hold for all together. */
    fun storage(name: String, pieceLength: Int, files: List<Item>, isSingle: Boolean, isV2Only: Boolean): FileStorage {
        if (files.none { !it.isPad && it.size > 0 }) fail(LibtorrentError.TORRENT_INVALID_LENGTH, "there is no data")
        // what the pieces can hold at most, which is far from an overflow
        val most = FileStorage.MAX_PIECES.toLong() * pieceLength
        checkPlaces(files)
        var end = 0L
        val entries = files.map { file ->
            if (file.size > most - end) fail(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT)
            val path = if (isSingle) name else "$name/${file.path}"
            if (path.length > RelativePath.MAX_LENGTH) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "a path has ${path.length} characters")
            FileEntry(path, file.size, end, file.piecesRoot, file.isPad, file.symlink, file.isExecutable, file.isHidden).also { end += file.size }
        }
        if (!isV2Only) return FileStorage(name, pieceLength, entries)
        if (entries.size > 1 && FileStorage.padPath(name, pieceLength).length > RelativePath.MAX_LENGTH) {
            fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "the name has ${name.length} characters")
        }
        val padded = FileStorage.padded(name, pieceLength, entries)
        if (padded.last().end > most) fail(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT)
        return FileStorage(name, pieceLength, padded, piecesEndWithFiles = true)
    }
}
