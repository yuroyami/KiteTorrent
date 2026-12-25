package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [DocumentDiskIo] on Android is this with document descriptors. The files here are found by number only. */
class OpenedFilesDiskIoTest {
    private val directory = TempDirectory()
    private val piece = 32 * 1024
    private val sizes = listOf(piece + 5_000, 0, 7, 3 * piece)
    private val storage = FileStorage.of(
        "t", piece, sizes.mapIndexed { i, size -> FileEntry("t/$i", size.toLong(), sizes.take(i).sum().toLong()) },
    )
    private val data = ByteArray(sizes.sum()) { (it * 31 / 7).toByte() }

    @AfterTest
    fun cleanUp() = directory.close()

    private fun disk(maxOpenFiles: Int = 2) = OpenedFilesDiskIo(
        storage, blockingCalls, maxOpenFiles,
        open = { file, forWriting ->
            if (!forWriting && !SystemFileSystem.exists(Path(directory / "$file"))) null else openFile(directory / "$file", false)
        },
        fingerprint = { fingerprintOf(directory / "$it").orEmpty() },
    )

    private fun of(p: Int) = data.copyOfRange(p * piece, p * piece + storage.pieceSize(p))

    @Test
    fun aTorrentIsWrittenAndFoundAgain() = runBlocking {
        val disk = disk()
        assertFalse(disk.checkExistingFiles().any { it })
        assertFailsWith<MissingDataException> { disk.read(0, 0, 10) }
        assertEquals(List(4) { "" }, disk.fingerprints())
        (0 until storage.numPieces).map { p -> async(blockingCalls) { disk.write(p, 0, of(p)) } }.awaitAll()
        for (p in 0 until storage.numPieces) {
            assertContentEquals(of(p), disk.read(p, 0, storage.pieceSize(p)))
            assertEquals(Hasher.hash(of(p)), disk.hashPiece(p).v1)
        }
        disk.flush()
        assertTrue(disk.openFiles() <= 2)
        val before = disk.fingerprints()
        disk.close()
        disk.close()
        assertFailsWith<IllegalStateException> { disk.read(0, 0, 1) }

        val again = disk()
        assertTrue(again.checkExistingFiles().all { it })
        assertEquals(before, again.fingerprints())
        assertTrue(SystemFileSystem.exists(Path(directory / "1")), "a file without bytes is made too")
        openFile(directory / "3", false).let { it.truncate(piece.toLong()); it.close() }
        assertEquals(listOf(true, true, false, false, false), again.checkExistingFiles().toList())
        assertNotEquals(before, again.fingerprints())
        again.close()
    }

    @Test
    fun whatNeedsAPathIsRefused() = runBlocking {
        val disk = disk()
        assertFailsWith<UnsupportedOperationException> { disk.move("elsewhere") }
        assertFailsWith<UnsupportedOperationException> { disk.rename(0, "b") }
        assertEquals(emptyMap(), disk.renamedFiles())
        disk.close()
    }
}
