package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Proves [FileDiskIo] writes/reads real files and maps a piece across a file boundary. */
class FileDiskIoTest {

    @Test
    fun writesAndReadsRealFilesAcrossFileBoundary() = runBlocking {
        // multi-file torrent: two files, 30000 + 30000 bytes, piece length 16384.
        // Piece 1 (bytes 16384..32767) straddles the boundary at 30000.
        val pieceLength = 16384
        val fileA = ByteArray(30_000) { (it and 0x7f).toByte() }
        val fileB = ByteArray(30_000) { ((it * 3 + 1) and 0x7f).toByte() }
        val whole = fileA + fileB
        val numPieces = (whole.size + pieceLength - 1) / pieceLength

        val pieces = ByteArrayBuilder()
        for (p in 0 until numPieces) {
            val s = p * pieceLength
            pieces.append(Hasher.hash(whole, s, minOf(pieceLength, whole.size - s)).toByteArray())
        }
        val info = Entry.dict().apply {
            this["name"] = Entry.of("data")
            this["piece length"] = Entry.of(pieceLength.toLong())
            this["pieces"] = Entry.of(pieces.toByteArray())
            this["files"] = Entry.list().apply {
                items.add(Entry.dict().apply {
                    this["length"] = Entry.of(30_000L)
                    this["path"] = Entry.list().apply { items.add(Entry.of("a.bin")) }
                })
                items.add(Entry.dict().apply {
                    this["length"] = Entry.of(30_000L)
                    this["path"] = Entry.list().apply { items.add(Entry.of("b.bin")) }
                })
            }
        }
        val torrent = TorrentInfo.parse(Bencode.encode(Entry.dict().apply { this["info"] = info }))

        val dir = File(System.getProperty("java.io.tmpdir"), "kitetorrent-test-${hashCode()}")
        val disk = FileDiskIo(torrent.storage, dir.absolutePath, Dispatchers.IO)
        try {
            // write every piece
            for (p in 0 until numPieces) {
                val s = p * pieceLength
                val len = minOf(pieceLength, whole.size - s)
                disk.write(p, 0, whole.copyOfRange(s, s + len))
            }
            disk.flush()

            // the two real files exist on disk with the right bytes
            assertTrue(File(dir, "data/a.bin").exists())
            assertTrue(File(dir, "data/b.bin").exists())
            assertTrue(File(dir, "data/a.bin").readBytes().contentEquals(fileA))
            assertTrue(File(dir, "data/b.bin").readBytes().contentEquals(fileB))

            // read the boundary-straddling piece 1 back and check it matches + hashes
            val piece1 = disk.read(1, 0, pieceLength)
            assertTrue(piece1.contentEquals(whole.copyOfRange(pieceLength, 2 * pieceLength)))
            assertEquals(torrent.pieceHashV1(1), disk.hashPiece(1).v1)
        } finally {
            disk.close()
            File(dir, "data/a.bin").delete()
            File(dir, "data/b.bin").delete()
            File(dir, "data").delete()
            dir.delete()
        }
    }

    /** Three files of 10000 bytes in 16384 byte pieces; the middle one is as [middle] says. */
    private fun withDisk(middle: FileEntry, priorities: IntArray? = null, body: suspend (File, FileDiskIo) -> Unit) {
        val storage = FileStorage.of(
            "d", 16384,
            listOf(FileEntry("d/a", 10_000, 0), middle, FileEntry("d/c", 10_000, 20_000)),
        )
        val dir = Files.createTempDirectory("kitetorrent-disk").toFile()
        try {
            runBlocking {
                val disk = FileDiskIo(storage, dir.absolutePath).also { d -> priorities?.let { d.setFilePriorities(it) } }
                try { body(dir, disk) } finally { disk.close() }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aReadNeverPadsDataThatIsNotThere() = withDisk(FileEntry("d/b", 10_000, 10_000)) { dir, disk ->
        assertFailsWith<MissingDataException> { disk.read(0, 0, 100) }
        disk.write(0, 0, ByteArray(16384) { 1 })
        assertEquals(16384, disk.read(0, 0, 16384).size)
        disk.flush()
        RandomAccessFile(File(dir, "d/b"), "rw").use { it.setLength(100) }
        disk.read(0, 0, 10_100)
        assertFailsWith<MissingDataException> { disk.read(0, 0, 10_101) }
        assertFailsWith<MissingDataException> { disk.hashPiece(0) }
        for ((offset, length) in listOf(Int.MAX_VALUE - 1024 to 16384, -1 to 1, 1 to 16384)) {
            assertFailsWith<IllegalArgumentException> { disk.read(0, offset, length) }
        }
        Unit
    }

    @Test
    fun excludedDataThatWasNeverWrittenIsMissingToo() =
        withDisk(FileEntry("d/b", 10_000, 10_000), intArrayOf(4, 0, 4)) { dir, disk ->
            disk.write(0, 0, ByteArray(10_000) { 1 })
            assertFailsWith<MissingDataException> { disk.read(0, 0, 16384) }
            disk.write(0, 10_000, ByteArray(6384) { 2 })
            assertEquals(2, disk.read(0, 0, 16384)[16383])
            assertTrue(!File(dir, "d/b").exists())
        }

    @Test
    fun paddingIsZerosWithoutBeingWritten() =
        withDisk(FileEntry("d/.pad", 10_000, 10_000, isPadFile = true)) { dir, disk ->
            disk.write(0, 0, ByteArray(16384) { 1 })
            assertTrue(disk.read(0, 0, 16384).contentEquals(ByteArray(16384) { if (it < 10_000) 1 else 0 }))
            assertEquals(listOf("a"), File(dir, "d").list()!!.toList())
        }

    @Test
    fun aLinkDoesNotLeadOutOfTheDirectory() = withDisk(FileEntry("d/b", 10_000, 10_000)) { dir, disk ->
        val outside = Files.createTempDirectory("kitetorrent-outside").toFile()
        try {
            File(outside, "secret").writeText("secret")
            Files.createSymbolicLink(File(dir, "d").toPath(), outside.toPath()) // a directory
            assertFailsWith<IOException> { disk.write(0, 0, ByteArray(100)) }
            assertFailsWith<IOException> { disk.checkExistingFiles() }
            File(dir, "d").delete()
            File(dir, "d").mkdir()
            Files.createSymbolicLink(File(dir, "d/a").toPath(), File(outside, "secret").toPath()) // a file
            assertFailsWith<IOException> { disk.read(0, 0, 5) }
            Files.createSymbolicLink(File(dir, "d/b").toPath(), File(outside, "new").toPath()) // one that does not exist yet
            assertFailsWith<IOException> { disk.write(0, 10_000, ByteArray(100)) }
            Files.createSymbolicLink(File(dir, "x").toPath(), outside.toPath())
            assertFailsWith<IOException> { disk.rename(2, "x/c") }
            assertEquals(listOf("secret"), outside.list()!!.toList())
            assertEquals("secret", File(outside, "secret").readText())
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun filesThatMayOnlyBeReadCanBeSeeded() = withDisk(FileEntry("d/b", 10_000, 10_000)) { dir, disk ->
        disk.write(0, 0, ByteArray(16384) { 5 })
        disk.close()
        File(dir, "d/a").setWritable(false)
        val storage = FileStorage.of("d", 16384, listOf(FileEntry("d/a", 10_000, 0)))
        val again = FileDiskIo(storage, dir.absolutePath)
        assertEquals(5, again.read(0, 0, 10_000)[9_999])
        again.close()
    }
}
