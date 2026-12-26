// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlin.test.Test
import kotlin.test.assertEquals

class DiskNamesTest {
    private fun paths(vararg names: String, strict: Boolean = false, pads: Set<Int> = emptySet(), taken: List<String> = emptyList()): List<String> {
        var at = 0L
        val files = names.mapIndexed { i, name -> FileEntry(name, 10, at, isPadFile = i in pads).also { at += 10 } }
        return diskPaths(FileStorage.of("t", 16384, files), taken, strict).toList()
    }

    @Test
    fun aNameThatWindowsCannotStoreGetsAnotherOne() {
        val names = mapOf(
            "t/aux.c" to "t/_aux.c", "NUL" to "_NUL", "com1" to "_com1", "NUL .txt" to "_NUL .txt", "Who is it?.mp3" to "Who is it_.mp3",
            "C:/x" to "C_/x", "a:b.txt" to "a_b.txt", "nul:s" to "nul_s", "name." to "name_", "dir /x" to "dir_/x", "\"<>|*" to "_____",
            "t/a.b" to "t/a.b", "console" to "console", ".hidden" to ".hidden",
        )
        for ((name, onDisk) in names) {
            assertEquals(onDisk, diskPath(name, strict = true))
            assertEquals(onDisk, diskPath(onDisk, strict = true))
            assertEquals(name, diskPath(name, strict = false))
        }
    }

    @Test
    fun noTwoFilesAreOneWhereCaseDoesNotCount() {
        assertEquals(listOf("t/A.txt", "t/a.1.txt", "t/a.2.TXT"), paths("t/A.txt", "t/a.txt", "t/a.TXT"))
        assertEquals(listOf("t/a.txt", "t/A.1.txt", "t/a.1.1.txt"), paths("t/a.txt", "t/A.txt", "t/a.1.txt"))
        assertEquals(listOf("t/x.1", "t/X/y"), paths("t/x", "t/X/y"), "a file and a directory")
        assertEquals(listOf("a_", "a_.1"), paths("a?", "a*", strict = true))
        assertEquals(listOf("p", "p", "p"), paths("p", "p", "p", pads = setOf(1, 2)))
        assertEquals(listOf(".x.1"), paths(".x", taken = listOf(".x")))
    }
}
