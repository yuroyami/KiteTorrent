package io.github.yuroyami.kitetorrent.torrent

import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.TorrentException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Names from strangers must stay below the directory of the torrent, whichever way they come in. */
class RelativePathTest {
    /** None of these may be the name of a file or a directory. */
    private val badNames = listOf(
        "", ".", "..", "...", ".. ", " . .", "   ", "a/b", "/a", "a/", "../outside", "a\\b", "\\\\server\\share", "a\u0000b", "a\nb", "\u007f",
        "x".repeat(5_000),
    )

    private val goodNames = listOf(
        "a", ".hidden", "..hidden", "a..b", "a b", " a", "ends with a space ", "console", "nullable.txt", "com10", "com", "lpt", "at 12:30", "日本語", "\uD83D\uDE00.txt",
        // Windows cannot store these, so the storage gives them other names there
        "C:", "c:evil.txt", "NUL", "nul", "con.txt", "Aux.tar.gz", "COM1", "lpt9.log", "COM¹", "CONIN$", "NUL .txt", "CON${" ".repeat(20)}.txt", "nul:stream", "name.", "name. ", "Who is it?.mp3",
        // these only look like a dot or a slash, so they are names like any other
        "\u2024\u2024", "\uFF0E\uFF0E", "a\u2215b", "\uFF0F", "\u29F5",
    )

    @Test
    fun a_path_is_made_of_names_that_stay_in_their_directory() {
        for (name in badNames) {
            if ('/' in name && name != "../outside" && name != "/a" && name != "a/") continue // that is a path
            assertNull(RelativePath.ofOrNull(name), "'$name'")
            assertNull(RelativePath.ofOrNull("dir/$name"), "'dir/$name'")
            assertNull(RelativePath.ofOrNull("$name/file"), "'$name/file'")
            assertFailsWith<IllegalArgumentException> { RelativePath.of(name) }
        }
        for (name in goodNames) {
            assertNotNull(RelativePath.ofOrNull(name), "'$name'")
            assertEquals(listOf("dir", name, "file"), RelativePath.of("dir/$name/file").parts)
        }
        assertEquals("a/b", RelativePath.of("a/b").toString())
        assertEquals(RelativePath.of("a/b"), RelativePath.of("a/b"))
    }

    private fun strings(parts: List<String>) = Entry.ListEntry(parts.mapTo(ArrayList()) { Entry.of(it) })

    private fun parse(info: Entry.Dict): TorrentInfo = TorrentInfo.fromInfoDict(Bencode.encode(info))

    private fun v1(name: String = "t", path: List<String>? = null, link: List<String>? = null): TorrentInfo {
        val info = Entry.dict()
        info["name"] = Entry.of(name)
        info["piece length"] = Entry.of(16384L)
        info["pieces"] = Entry.of(ByteArray(20))
        if (path == null && link == null) {
            info["length"] = Entry.of(4L)
        } else {
            val file = Entry.dict()
            file["length"] = Entry.of(4L)
            file["path"] = strings(path ?: listOf("a"))
            val files = arrayListOf<Entry>(file)
            if (link != null) {
                val entry = Entry.dict()
                entry["attr"] = Entry.of("l")
                entry["length"] = Entry.of(0L)
                entry["path"] = strings(listOf("link"))
                entry["symlink path"] = strings(link)
                files += entry
            }
            info["files"] = Entry.ListEntry(files)
        }
        return parse(info)
    }

    private fun v2(names: List<String>): TorrentInfo {
        val file = Entry.dict()
        file["length"] = Entry.of(4L)
        file["pieces root"] = Entry.of(ByteArray(Sha256Hash.SIZE) { 1 })
        var node = Entry.dict().also { it[""] = file }
        for (name in names.asReversed()) node = Entry.dict().also { it[name] = node }
        val info = Entry.dict()
        info["file tree"] = node
        info["meta version"] = Entry.of(2L)
        info["name"] = Entry.of("t")
        info["piece length"] = Entry.of(16384L)
        return parse(info)
    }

    @Test
    fun a_torrent_with_a_bad_name_anywhere_is_refused() {
        for (name in badNames) {
            assertFailsWith<TorrentException>("name '$name'") { v1(name = name) }
            assertFailsWith<TorrentException>("path '$name'") { v1(path = listOf(name)) }
            assertFailsWith<TorrentException>("path 'a', '$name'") { v1(path = listOf("a", name)) }
            assertFailsWith<TorrentException>("path '$name', 'a'") { v1(path = listOf(name, "a")) }
            assertFailsWith<TorrentException>("link to '$name'") { v1(link = listOf("a", name)) }
            assertFailsWith<TorrentException>("tree '$name'") { v2(listOf(name)) }
            assertFailsWith<TorrentException>("tree 'a', '$name'") { v2(listOf("a", name)) }
            assertFailsWith<TorrentException>("tree '$name', 'a'") { v2(listOf(name, "a")) }
        }
        assertFailsWith<TorrentException> { v1(path = emptyList()) }
        assertFailsWith<TorrentException> { v1(link = emptyList()) }
    }

    @Test
    fun other_names_are_kept_as_they_are() {
        for (name in goodNames) {
            assertEquals(name, v1(name = name).name)
            assertEquals("t/a/$name", v1(path = listOf("a", name)).files[0].path)
            assertEquals("a/$name", v1(link = listOf("a", name)).files[1].symlinkTarget)
            assertEquals("t/a/$name", v2(listOf("a", name)).files[0].path)
        }
    }

    @Test
    fun nobody_can_build_a_file_with_a_bad_path() {
        for (path in listOf("../outside", "/etc/passwd", "a//b", "a/../../b", "a\\b", "..")) {
            assertFailsWith<IllegalArgumentException>(path) { FileEntry(path, 1, 0) }
            assertFailsWith<IllegalArgumentException>(path) { FileEntry("a", 0, 0, symlinkTarget = path) }
            assertFailsWith<IllegalArgumentException>(path) { CreateTorrent.Builder("t", 16384).addFile(path, 1) }
        }
        assertFailsWith<IllegalArgumentException> { FileStorage.of("..", 16384, listOf(FileEntry("a", 1, 0))) }
        assertFailsWith<IllegalArgumentException> { CreateTorrent.Builder("a/b", 16384).addFile("", 1).build(TorrentFormat.V1) }
    }
}
