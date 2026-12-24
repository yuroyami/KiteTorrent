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
        return List(list.listSize()) { i ->
            val file = list.listAt(i)
            if (file.type != BdecodeNode.Type.DICT) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "file $i is no dictionary")
            val names = file.dictFindList("path.utf-8").takeIf { it.isValid } ?: file.dictFindList("path")
            val path = joined(names)
            val problem = if (path == null) "file $i has no path" else RelativePath.problemOf(path)
            when {
                problem == null -> itemOf(path!!, file)
                // Nobody writes those, and there are torrents in which they have no path.
                isPad(file) -> itemOf(".pad/$i", file)
                else -> fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, problem)
            }
        }
    }

    /** The parts of a path as one string. A separator inside a part must not get away as one between two. */
    private fun joined(names: BdecodeNode): String? {
        if (!names.isValid || names.listSize() == 0) return null
        val parts = List(names.listSize()) { names.listStringValueAt(it) }
        parts.firstNotNullOfOrNull(RelativePath::problemOfPart)?.let { return "" } // which is not a path either
        return parts.joinToString("/")
    }

    private fun isPad(file: BdecodeNode): Boolean = 'p' in file.dictFindStringValue("attr")

    private fun itemOf(path: String, file: BdecodeNode, piecesRoot: Sha256Hash? = null): Item {
        val attributes = file.dictFindStringValue("attr")
        val target = file.dictFindList("symlink path")
        val symlink = if (!target.isValid) null else joined(target)?.ifEmpty { null } ?: fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "a link leads to nowhere")
        // a link has no data of its own, whatever the length says
        val size = if (symlink != null) 0L else file.dictFindIntValue("length", -1L)
        if (size < 0) fail(LibtorrentError.TORRENT_INVALID_LENGTH)
        return Item(path, size, 'p' in attributes, symlink, 'x' in attributes, 'h' in attributes, piecesRoot)
    }

    /** The v2 files: a dictionary for each directory, and one with an empty key for each file. */
    fun fromTree(tree: BdecodeNode): List<Item> = ArrayList<Item>().also { collect(tree, "", it) }

    private fun collect(directory: BdecodeNode, path: String, out: ArrayList<Item>) {
        if (directory.dictSize() == 0) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "a directory is empty")
        for (i in 0 until directory.dictSize()) {
            val (key, child) = directory.dictAt(i)
            if (child.type != BdecodeNode.Type.DICT) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "an entry of the file tree is no dictionary")
            if (key.isEmpty()) {
                if (path.isEmpty() || directory.dictSize() > 1) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "'$path' is a file and a directory")
                out += leaf(path, child)
            } else {
                val name = key.decodeToString()
                RelativePath.problemOfPart(name)?.let { fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, it) }
                collect(child, if (path.isEmpty()) name else "$path/$name", out)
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

    /** Puts the files one after the other, and checks what must hold for all together. */
    fun storage(name: String, pieceLength: Int, files: List<Item>, isSingle: Boolean, isV2Only: Boolean): FileStorage {
        if (files.none { !it.isPad && it.size > 0 }) fail(LibtorrentError.TORRENT_INVALID_LENGTH, "there is no data")
        // what the pieces can hold at most, which is far from an overflow
        val most = FileStorage.MAX_PIECES.toLong() * pieceLength
        val paths = HashSet<String>()
        var end = 0L
        val entries = files.map { file ->
            if (!file.isPad && !paths.add(file.path)) fail(LibtorrentError.TORRENT_FILE_PARSE_FAILED, "two files are called '${file.path}'")
            if (file.size > most - end) fail(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT)
            val path = if (isSingle) name else "$name/${file.path}"
            FileEntry(path, file.size, end, file.piecesRoot, file.isPad, file.symlink, file.isExecutable, file.isHidden).also { end += file.size }
        }
        if (!isV2Only) return FileStorage(name, pieceLength, entries)
        val padded = FileStorage.padded(name, pieceLength, entries)
        if (padded.last().end > most) fail(LibtorrentError.TOO_MANY_PIECES_IN_TORRENT)
        return FileStorage(name, pieceLength, padded, piecesEndWithFiles = true)
    }
}
