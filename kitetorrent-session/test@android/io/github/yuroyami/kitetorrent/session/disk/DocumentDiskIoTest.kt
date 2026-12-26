package io.github.yuroyami.kitetorrent.session.disk

import android.os.ParcelFileDescriptor
import android.system.Os
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The calls to the system are substitutes, see `android.system.Os` here. */
class DocumentDiskIoTest {
    private val directory = TempDirectory()
    private val storage = FileStorage.of("t", 16 * 1024, listOf(FileEntry("t/a", 20_000, 0), FileEntry("t/b", 30_000, 20_000)))
    private val data = ByteArray(50_000) { (it * 13 / 5).toByte() }

    @AfterTest
    fun cleanUp() = directory.close()

    private fun disk() = DocumentDiskIo(storage, maxOpenFiles = 1) { file, forWriting ->
        val document = File(directory / "$file")
        if (forWriting || document.exists()) ParcelFileDescriptor.openForTest(document) else null
    }

    private fun of(piece: Int) = data.copyOfRange(piece * 16 * 1024, piece * 16 * 1024 + storage.pieceSize(piece))

    @Test
    fun aTorrentIsWrittenAndFoundAgain(): Unit = runBlocking {
        val disk = disk()
        assertFalse(disk.checkExistingFiles().any { it })
        assertFailsWith<MissingDataException> { disk.read(0, 0, 10) }
        for (piece in 0 until storage.numPieces) disk.write(piece, 0, of(piece))
        for (piece in 0 until storage.numPieces) {
            assertContentEquals(of(piece), disk.read(piece, 0, storage.pieceSize(piece)))
            assertEquals(Hasher.hash(of(piece)), disk.hashPiece(piece).v1)
        }
        disk.flush()
        val before = disk.fingerprints()!!
        assertTrue(before.none { it.isEmpty() })
        assertEquals(1, ParcelFileDescriptor.open())
        disk.close()
        assertEquals(0, ParcelFileDescriptor.open(), "every descriptor is closed")
        assertContentEquals(data, File(directory / "0").readBytes() + File(directory / "1").readBytes())

        File(directory / "1").appendText("x")
        val again = disk()
        assertEquals(before[0], again.fingerprints()!![0])
        assertNotEquals(before[1], again.fingerprints()!![1])
        File(directory / "1").delete()
        assertEquals(listOf(true, false, false, false), again.checkExistingFiles().toList())
        again.close()
    }

    @Test
    fun aChangeWithinTheSameSecondIsNoticedFromAndroid81On() {
        val file = File(directory / "same")
        fun fingerprints(nanos: Int, text: String): List<String> {
            file.writeText(text)
            Files.setLastModifiedTime(file.toPath(), FileTime.from(Instant.ofEpochSecond(1_700_000_000, nanos.toLong())))
            return listOf(27, 26).map { version -> Os.stat(file.path).let { it.asFingerprint(version) { "${it.st_mtime}" } } }
        }
        val before = fingerprints(100_000_000, "one")
        val after = fingerprints(700_000_000, "two")
        assertNotEquals(before[0], after[0])
        assertEquals(before[1], after[1], "older versions cannot tell")
    }
}
