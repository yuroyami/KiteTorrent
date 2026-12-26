// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.FileStorage

/** Whether files cannot have the names that Windows forbids. The shared storage of Android forbids most of them too. */
internal expect val hasStrictNames: Boolean

/** [path] with other names for what a system with [strict] names cannot store. */
internal fun diskPath(path: String, strict: Boolean = hasStrictNames): String =
    if (strict) path.split('/').joinToString("/", transform = ::strictName) else path

private fun strictName(name: String): String {
    var out = name.map { if (it in "?\"<>|*:") '_' else it }.joinToString("")
    if (out.last() == '.' || out.last() == ' ') out = out.dropLast(1) + '_' // Windows would drop it
    return if (isDevice(out)) "_$out" else out
}

private fun isDevice(part: String): Boolean {
    val name = part.substringBefore('.').trimEnd(' ').uppercase()
    return name in DEVICES || name.length == 4 && (name.startsWith("COM") || name.startsWith("LPT")) && name[3] in "0123456789¹²³"
}

private val DEVICES = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")

/** What is equal for two names that are one on a file system that ignores case. */
internal fun foldCase(path: String): String = path.lowercase()

/** Call [use] with each directory in [path], from the inside out. */
internal inline fun forEachDirectory(path: String, use: (String) -> Unit) {
    var above = path.substringBeforeLast('/', "")
    while (above.isNotEmpty()) {
        use(above)
        above = above.substringBeforeLast('/', "")
    }
}

/**
 * The path on the disk for each file of [storage]. That is the one in the torrent, except for names
 * that the system cannot store, and for files that would be one where case does not count. Those get
 * a number, as in libtorrent. No file gets a name in [taken].
 */
internal fun diskPaths(storage: FileStorage, taken: Collection<String> = emptyList(), strict: Boolean = hasStrictNames): Array<String> {
    val paths = Array(storage.numFiles) { diskPath(storage.files[it].path, strict) }
    val used = taken.mapTo(HashSet(), ::foldCase)
    for ((i, path) in paths.withIndex()) if (!storage.files[i].isPadFile) forEachDirectory(path) { used += foldCase(it) }
    val next = HashMap<String, Int>()
    for (i in paths.indices) {
        if (storage.files[i].isPadFile) continue // never on the disk
        val path = paths[i]
        if (used.add(foldCase(path))) continue
        val dot = path.lastIndexOf('.').takeIf { it > path.lastIndexOf('/') + 1 } ?: path.length
        var n = next[foldCase(path)] ?: 1
        do paths[i] = path.substring(0, dot) + ".${n++}" + path.substring(dot) while (!used.add(foldCase(paths[i])))
        next[foldCase(path)] = n
    }
    return paths
}
