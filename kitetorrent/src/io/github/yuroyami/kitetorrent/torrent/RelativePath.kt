// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.torrent

/**
 * The place of a file below some directory, with '/' between its [parts].
 *
 * Names in torrents and resume data come from strangers. This type exists only for names that
 * lie below the directory. So it refuses:
 *  - empty parts, `.` and `..`, and parts that have only dots and spaces,
 *  - separators inside a part, and control characters,
 *  - anything longer than [MAX_LENGTH].
 *
 * Not every system can store every such name. Windows reads `aux.txt` as a device and `a:b` as a
 * part of the file `a`. Whoever opens the file has to give it another name there. It also has to
 * look for links that lie on the disk already.
 */
public class RelativePath private constructor(private val value: String) {
    public val parts: List<String> get() = value.split('/')

    override fun toString(): String = value
    override fun equals(other: Any?): Boolean = other is RelativePath && value == other.value
    override fun hashCode(): Int = value.hashCode()

    public companion object {
        /** Throws [IllegalArgumentException] if [path] is not one. */
        public fun of(path: String): RelativePath {
            problemOf(path)?.let { throw IllegalArgumentException(it) }
            return RelativePath(path)
        }

        public fun ofOrNull(path: String): RelativePath? = if (problemOf(path) == null) RelativePath(path) else null

        /** No system has longer paths, and a torrent repeats the name of a directory for every file in it. */
        public const val MAX_LENGTH: Int = 4096

        /** What is wrong with [path], or null. */
        internal fun problemOf(path: String): String? {
            if (path.length > MAX_LENGTH) return "a path has ${path.length} characters"
            var start = 0
            while (true) {
                val end = path.indexOf('/', start).let { if (it < 0) path.length else it }
                problemOfPart(path.substring(start, end))?.let { return it }
                if (end == path.length) return null
                start = end + 1
            }
        }

        /** What is wrong with [part] as the name of one file or directory, or null. */
        internal fun problemOfPart(part: String): String? {
            if (part.isEmpty()) return "a name in the path is empty"
            if (part.length > MAX_LENGTH) return "a name has ${part.length} characters"
            for (c in part) {
                if (c == '/' || c == '\\') return "the name '$part' has a separator in it"
                if (c < ' ' || c == '\u007f') return "a name has a control character in it"
            }
            // Windows drops spaces and dots at the end, so ".. " would be ".." there
            if (part.all { it == ' ' || it == '.' }) return "the name '$part' has only dots and spaces"
            return null
        }
    }
}
