package io.github.yuroyami.kitetorrent.session.disk

import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryAndRangesTest {
    private fun storage(size: Long, piece: Int = 65536) = FileStorage.of("t", piece, listOf(FileEntry("t", size, 0)))

    @Test
    fun rangesAreTheSameAsASetOfPositions() {
        val random = Random(1)
        repeat(300) {
            val plain = BooleanArray(60)
            val ranges = ByteRanges()
            repeat(40) {
                val from = random.nextInt(60)
                val to = random.nextInt(from, 61)
                val put = random.nextInt(3) > 0
                if (put) ranges.add(from, to) else ranges.remove(from, to)
                plain.fill(put, from, to)
                assertEquals(plain.indexOfLast { it } + 1, ranges.end)
                assertEquals(plain.none { it }, ranges.isEmpty)
                for (at in 0 until 60) {
                    val run = plain.drop(at).takeWhile { it == plain[at] }.size
                    assertEquals(if (plain[at]) run else -run, ranges.runAt(at, 60 - at))
                }
                val list = ranges.toList()
                assertEquals(list.sorted().distinct(), list, "in order, and none touch")
            }
        }
    }

    @Test
    fun aTorrentThatIsTooLargeIsRefused() {
        for (size in listOf(InMemoryDiskIo.MAX_SIZE + 1, 3L shl 30, 1L shl 40)) {
            assertFailsWith<IllegalArgumentException> { InMemoryDiskIo(storage(size, 1 shl 24)) }
        }
    }

    @Test
    fun aPieceIsThereWhenAllOfItWasWritten() = runBlocking {
        val disk = InMemoryDiskIo(storage(100_000))
        suspend fun has() = disk.checkExistingFiles().toList()
        disk.write(0, 49152, ByteArray(16384) { 4 })
        assertEquals(listOf(false, false), has())
        assertFailsWith<MissingDataException> { disk.read(0, 0, 65536) }
        assertFailsWith<MissingDataException> { disk.hashPiece(0) }
        assertEquals(16384, disk.read(0, 49152, 16384).size)
        disk.write(0, 0, ByteArray(30_000) { 1 })
        disk.write(0, 20_000, ByteArray(29_151) { 2 })
        assertFalse(has()[0], "one byte is missing")
        disk.write(0, 49_151, ByteArray(1) { 3 })
        assertEquals(listOf(true, false), has())
        assertContentEquals(byteArrayOf(2, 3, 4), disk.read(0, 49_150, 3))
        disk.write(1, 0, ByteArray(34_464))
        assertEquals(listOf(true, true), has())
        for ((offset, length) in listOf(-1 to 1, 65536 to 1, Int.MAX_VALUE to 1)) {
            assertFailsWith<IllegalArgumentException> { disk.write(0, offset, ByteArray(length)) }
        }
    }

    @Test
    fun manyMayUseItAtOnce() = runBlocking {
        val disk = InMemoryDiskIo(storage(64 * 65536L))
        List(64) { p ->
            async(Dispatchers.Default) {
                for (at in (0 until 65536 step 16384).shuffled()) disk.write(p, at, ByteArray(16384) { (p + at / 16384).toByte() })
                assertTrue(disk.checkExistingFiles()[p])
                assertEquals((p + 3).toByte(), disk.read(p, 65535, 1)[0])
            }
        }.awaitAll()
        assertTrue(disk.checkExistingFiles().all { it })
    }
}
