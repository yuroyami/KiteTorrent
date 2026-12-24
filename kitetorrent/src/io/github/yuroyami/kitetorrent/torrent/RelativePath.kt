package io.github.yuroyami.kitetorrent.torrent

/**
 * The place of a file below some directory, with '/' between its [parts].
 *
 * Names in torrents and resume data come from strangers. This type exists only for names that mean
 * the same file on every system, and one that lies below the directory. So it refuses:
 *  - empty parts, `.` and `..`,
 *  - separators inside a part, and control characters,
 *  - names that Windows reads as something else: a drive such as `C:`, a device such as `NUL` or
 *    `aux.txt`, and a dot at the end, which it drops.
 *
 * It says nothing about links that lie on the disk already. Whoever opens the file has to look for them.
 */
class RelativePath private constructor(private val value: String) {
    val parts: List<String> get() = value.split('/')

    override fun toString(): String = value
    override fun equals(other: Any?): Boolean = other is RelativePath && value == other.value
    override fun hashCode(): Int = value.hashCode()

    companion object {
        /** Throws [IllegalArgumentException] if [path] is not one. */
        fun of(path: String): RelativePath {
            problemOf(path)?.let { throw IllegalArgumentException(it) }
            return RelativePath(path)
        }

        fun ofOrNull(path: String): RelativePath? = if (problemOf(path) == null) RelativePath(path) else null

        /** What is wrong with [path], or null. */
        internal fun problemOf(path: String): String? {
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
            for (c in part) {
                if (c == '/' || c == '\\') return "the name '$part' has a separator in it"
                if (c < ' ' || c == '\u007f') return "a name has a control character in it"
            }
            // Windows drops spaces and dots at the end, so ".. " would be ".." there
            if (part.trimEnd(' ').let { it.isEmpty() || it.endsWith('.') }) return "the name '$part' ends with a dot"
            if (part.length > 1 && part[1] == ':' && part[0].lowercaseChar() in 'a'..'z') return "the name '$part' starts with a drive"
            if (isDevice(part)) return "the name '$part' belongs to a device on Windows"
            return null
        }

        private fun isDevice(part: String): Boolean {
            val end = part.indexOfFirst { it == '.' || it == ':' }.let { if (it < 0) part.length else it }
            if (end !in 3..12) return false // most names, without making a new string
            val name = part.substring(0, end).trimEnd(' ').uppercase()
            return name in DEVICES || name.length == 4 && (name.startsWith("COM") || name.startsWith("LPT")) && name[3] in "0123456789¹²³"
        }

        private val DEVICES = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")
    }
}
