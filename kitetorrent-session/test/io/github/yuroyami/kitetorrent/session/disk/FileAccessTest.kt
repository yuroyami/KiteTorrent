package io.github.yuroyami.kitetorrent.session.disk

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory

/** A directory of its own for one test, on any platform. */
internal class TempDirectory : AutoCloseable {
    val path: String = Path(SystemTemporaryDirectory, "kitetorrent-${Random.nextLong().toULong()}").toString()

    init {
        SystemFileSystem.createDirectories(Path(path))
    }

    operator fun div(name: String): String = "$path/$name"

    override fun close() = delete(Path(path))

    private fun delete(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) SystemFileSystem.list(path).forEach(::delete)
        SystemFileSystem.delete(path, mustExist = false)
    }
}

/** What each platform has to do with a real file. */
class FileAccessTest {
    private val directory = TempDirectory()
    private val data = ByteArray(10_000) { (it * 7).toByte() }

    @AfterTest
    fun cleanUp() = directory.close()

    private fun <T> file(name: String = "f", readOnly: Boolean = false, use: (FileAccess) -> T): T {
        val file = openFile(directory / name, readOnly)
        try {
            return use(file)
        } finally {
            file.close()
        }
    }

    @Test
    fun whatIsWrittenCanBeRead() {
        file {
            it.writeAt(5_000, data, 100, 9_000)
            it.writeAt(0, data, 0, 0)
            it.flush()
            assertEquals(14_000, it.length())
        }
        file(readOnly = true) {
            val back = ByteArray(9_002)
            assertEquals(9_000, it.readAt(5_000, back, 1, 9_001))
            assertContentEquals(data.copyOfRange(100, 9_100), back.copyOfRange(1, 9_001))
            assertEquals(0, it.readAt(14_000, back, 0, 10), "at the end")
            assertEquals(0, it.readAt(99_000, back, 0, 10), "after the end")
            assertEquals(4_000, ByteArray(5_000).let { hole -> hole.fill(1); it.readAt(1_000, hole, 0, 4_000).also { n -> assertEquals(0, hole.take(n).max()) } })
            assertFailsWith<MissingDataException> { it.readFully(13_000, back, 0, 1_001) { "f" } }
        }
    }

    @Test
    fun farBeyondFourGigabytes() = file {
        it.writeAt(5_000_000_000, data, 0, 10)
        val back = ByteArray(10)
        assertEquals(10, it.readAt(5_000_000_000, back, 0, 10))
        assertContentEquals(data.copyOf(10), back)
        assertEquals(5_000_000_010, it.length())
    }

    @Test
    fun whatTheSystemRefusesIsAnError() {
        assertFailsWith<IOException> { openFile(directory / "none", readOnly = true) }
        assertFailsWith<IOException> { openFile(directory / "none/f", readOnly = false) }
        assertFailsWith<IOException> { openFile(directory.path, readOnly = false) }
        file { it.writeAt(0, data, 0, 10) }
        file(readOnly = true) {
            assertFailsWith<IOException> { it.writeAt(0, data, 0, 10) }
            assertFails { it.truncate(1) }
            assertEquals(10, it.length())
        }
        file { assertFails { it.readAt(-1, ByteArray(1), 0, 1) }; assertFails { it.writeAt(-1, data, 0, 1) } }
    }

    /** The system gives the number of a closed file to the next one, which must not be closed or written by mistake. */
    @Test
    fun aClosedFileStaysClosed() {
        val first = openFile(directory / "a", readOnly = false)
        first.close()
        file("b") { second ->
            first.close()
            assertFailsWith<IOException> { first.writeAt(0, data, 0, 10) }
            assertFailsWith<IOException> { first.readAt(0, ByteArray(10), 0, 10) }
            second.writeAt(0, data, 0, 5)
            assertEquals(5, second.length())
        }
    }

    @Test
    fun spaceIsReservedAndGivenBack() = file {
        it.writeAt(0, data, 0, 100)
        it.reserve(3_000_000)
        assertEquals(3_000_000, it.length())
        it.reserve(10)
        assertEquals(3_000_000, it.length(), "it only grows")
        val back = ByteArray(200)
        assertEquals(200, it.readAt(0, back, 0, 200))
        assertContentEquals(data.copyOf(100) + ByteArray(100), back)
        it.truncate(50)
        assertEquals(50, it.length())
    }

    @Test
    fun directoriesAreMadeWithThoseAbove() {
        createDirectories(directory / "x/y/z")
        createDirectories(directory / "x/y/z")
        file("x/y/z/f") { it.writeAt(0, data, 0, 1) }
        assertFailsWith<IOException> { createDirectories(directory / "x/y/z/f") }
        assertFailsWith<IOException> { createDirectories(directory / "x/y/z/f/g") }
    }

    @Test
    fun aFileTakesThePlaceOfAnother() {
        file("a") { it.writeAt(0, data, 0, 10) }
        file("b") { it.writeAt(0, data, 0, 20) }
        val before = fingerprintOf(directory / "b")
        replaceFile(directory / "a", directory / "b")
        assertNotEquals(before, fingerprintOf(directory / "b"))
        assertNull(fingerprintOf(directory / "a"))
        assertNull(fingerprintOf(directory.path), "a directory is no file")
        assertEquals(10, file("b") { it.length() })
        assertFailsWith<IOException> { replaceFile(directory / "a", directory / "c") }
        assertEquals(listOf(false, false, false), listOf("b", "none", "").map { isLink(directory / it) })
    }
}
