// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.RelativePath
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemPathSeparator

/**
 * The directory that a torrent may write to. The names below it come from strangers, so nothing
 * is opened, created or moved before it has gone through here.
 */
internal class StorageRoot(val path: String) {
    init {
        require(path.isNotEmpty()) { "the path to save to is empty" }
    }

    /** The place of [relative], which has to be a [RelativePath]. This looks at the name only. */
    fun resolve(relative: String): String {
        if (RelativePath.ofOrNull(relative) == null) throw IOException("not a path inside the save directory: '$relative'")
        if (diskPath(relative) != relative) throw IOException("this system cannot store the name '$relative'")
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
            existing = existing.above()
        }
        val real = SystemFileSystem.resolve(existing ?: root)
        if (!real.isInside(SystemFileSystem.resolve(root))) throw IOException("a link leads '$relative' out of the save directory")
        return target
    }

    private fun Path.isInside(root: Path): Boolean {
        var at: Path? = this
        while (at != null) {
            if (at == root) return true
            at = at.above()
        }
        return false
    }
}

internal fun existsFile(path: String): Boolean = SystemFileSystem.metadataOrNull(Path(path))?.isRegularFile == true

internal fun createParent(path: String) {
    parentOf(path)?.let(::createDirectories)
}

/**
 * The directory that [path] is in, or null if there is none above it. `Path.parent` of kotlinx-io
 * uses one buffer for all threads on Apple systems, so two at the same time get each other's.
 */
internal fun parentOf(path: String): String? {
    fun isSeparator(c: Char) = c == '/' || c == SystemPathSeparator
    val text = path.trimEnd(::isSeparator)
    val at = text.indexOfLast(::isSeparator)
    return when {
        at < 0 -> null
        // the root itself, also the one of a drive
        at == 0 || text[at - 1] == ':' -> text.substring(0, at + 1)
        else -> text.substring(0, at).trimEnd(::isSeparator).ifEmpty { text.substring(0, 1) }
    }
}

internal fun Path.above(): Path? = parentOf(toString())?.let(::Path)

internal fun deleteFile(path: String) = SystemFileSystem.delete(Path(path), mustExist = false)
