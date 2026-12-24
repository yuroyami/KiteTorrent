package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * The directory that a torrent may write to. The names below it come from strangers, so nothing
 * is opened, created or moved before it has gone through here.
 */
internal class StorageRoot(val path: String) {
    init {
        require(path.isNotEmpty()) { "the path to save to is empty" }
    }

    /** The place of [relative], which has '/' between its parts. This looks at the name only. */
    fun resolve(relative: String): String {
        val parts = relative.split('/')
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == ".." || part.any { it == '\\' || it < ' ' }) {
                throw IOException("not a path inside the save directory: '$relative'")
            }
        }
        return if (path.endsWith("/")) path + relative else "$path/$relative"
    }

    /** Like [resolve], and throws if a link on the way leads out of the directory. */
    fun locate(relative: String): String {
        val target = resolve(relative)
        val root = Path(path)
        if (!SystemFileSystem.exists(root)) return target // so there is no link in it either
        var existing: Path? = Path(target)
        while (existing != null && !SystemFileSystem.exists(existing)) {
            // creating the file would create what it leads to
            if (isLink(existing.toString())) throw IOException("a link stands in the way of '$relative'")
            existing = existing.parent
        }
        val real = SystemFileSystem.resolve(existing ?: root)
        if (!real.isInside(SystemFileSystem.resolve(root))) throw IOException("a link leads '$relative' out of the save directory")
        return target
    }

    private fun Path.isInside(root: Path): Boolean {
        var at: Path? = this
        while (at != null) {
            if (at == root) return true
            at = at.parent
        }
        return false
    }
}

internal fun existsFile(path: String): Boolean = SystemFileSystem.metadataOrNull(Path(path))?.isRegularFile == true

internal fun createParent(path: String) {
    Path(path).parent?.let { SystemFileSystem.createDirectories(it, mustCreate = false) }
}

internal fun deleteFile(path: String) = SystemFileSystem.delete(Path(path), mustExist = false)
