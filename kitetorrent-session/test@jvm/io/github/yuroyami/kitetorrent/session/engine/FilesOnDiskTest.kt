package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.TorrentFinishedAlert
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.AddTorrentParams
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A torrent over real files, which may have been there before it. */
class FilesOnDiskTest {
    private val dir = Files.createTempDirectory("kitetorrent-files").toFile()
    private val piece = ScriptedPeer.PIECE

    /** Three files. The one in the middle shares its first and its last piece with the others. */
    private val sizes = listOf(100_000, 300_000, 100_000)
    private val data = ScriptedPeer.data(sizes.sum()).also { bytes -> for (i in bytes.indices) bytes[i] = (bytes[i] + i / 7919).toByte() }
    private val torrent = run {
        var at = 0L
        val storage = FileStorage.of("t", piece, sizes.mapIndexed { i, size -> FileEntry("t/$i", size.toLong(), at).also { at += size } })
        val create = CreateTorrent(storage, TorrentFormat.V1)
        for (p in 0 until storage.numPieces) create.setHash(p, Hasher.hash(data, p * piece, storage.pieceSize(p)))
        TorrentInfo.parse(create.generateBuffer())
    }

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun bytesOf(file: Int): ByteArray {
        val start = sizes.take(file).sum()
        return data.copyOfRange(start, start + sizes[file])
    }

    private fun put(file: Int, bytes: ByteArray = bytesOf(file)) = File(dir, "t/$file").also { it.parentFile.mkdirs() }.writeBytes(bytes)
    private fun got(file: Int) = File(dir, "t/$file").takeIf { it.exists() }?.readBytes()

    private fun session(disk: DiskIo = FileDiskIo(torrent.storage, dir.path), body: suspend (TorrentSession) -> Unit) = runBlocking {
        ScriptedPeer.withSession(torrent, disk) { session ->
            try {
                withTimeout(20_000) { body(session) }
            } finally {
                session.close()
            }
        }
    }

    private suspend fun TorrentSession.download(done: suspend () -> Boolean): Set<Int> {
        val asked = HashSet<Int>()
        ScriptedPeer.seed(this, done = done) { r ->
            asked += r.piece
            val at = r.piece * piece + r.begin
            data.copyOfRange(at, at + r.length)
        }
        return asked
    }

    // ---- files that were there before (#105) ---------------------------------------------------

    @Test
    fun aCompleteDownloadIsRecognised() {
        for (i in 0..2) put(i)
        session { session ->
            session.start()
            assertTrue(session.isSeeding())
            assertEquals(TorrentState.SEEDING, session.state)
        }
        for (i in 0..2) assertContentEquals(bytesOf(i), got(i))
    }

    @Test
    fun onlyWhatIsWrongIsDownloadedAgain() {
        put(0)
        put(1, bytesOf(1).also { it[150_000] = (it[150_000] + 1).toByte() }) // changed in piece 3
        RandomAccessFile(File(dir, "t/2").also { it.createNewFile() }, "rw").use { it.setLength(100_000) } // nothing but a hole
        session { session ->
            session.start()
            assertEquals(setOf(0, 1, 2, 4, 5), (0 until 8).filter { session.have[it] }.toSet())
            // nobody was told more than that
            assertEquals(setOf(3, 6, 7), session.download { session.isSeeding() })
        }
        for (i in 0..2) assertContentEquals(bytesOf(i), got(i))
    }

    @Test
    fun filesOfTheWrongSizeAreCheckedAsFarAsTheyGo() {
        put(0, bytesOf(0) + ByteArray(500))
        put(1, bytesOf(1).copyOf(100_000))
        session { session ->
            session.start()
            assertEquals(setOf(0, 1, 2), (0 until 8).filter { session.have[it] }.toSet())
        }
    }

    // ---- files that are not wanted (#107) ------------------------------------------------------

    @Test
    fun aFileThatIsNotWantedIsNotWrittenUntilItIs() {
        session { session ->
            session.setFilePriority(1, 0)
            session.start()
            val shared = session.download { listOf(0, 1, 6, 7).all { session.have[it] } }
            assertEquals(setOf(0, 1, 6, 7), shared)
            assertEquals(null, got(1))
            assertContentEquals(bytesOf(0), got(0))
            // wanted after all, with a part of it here already
            session.setFilePriorities(intArrayOf(4, 4, 4))
            assertEquals(setOf(2, 3, 4, 5), session.download { session.isSeeding() })
        }
        for (i in 0..2) assertContentEquals(bytesOf(i), got(i))
        assertEquals(listOf("t"), dir.list()!!.toList())
    }

    @Test
    fun theChoiceSurvivesARestartWithItsData() {
        var resume = AddTorrentParams()
        session { session ->
            session.setFilePriorities(intArrayOf(4, 0, 4))
            session.start()
            session.download { listOf(0, 1, 6, 7).all { session.have[it] } }
            resume = session.saveResumeData()
        }
        session { session ->
            session.applyResumeData(resume)
            session.start()
            assertEquals(4, session.numHave())
            session.recheck(full = true)
            assertEquals(4, session.numHave(), "what is in the part file is right as well")
            assertEquals(null, got(1))
        }
    }

    @Test
    fun aPriorityThatCannotBeAppliedChangesNothing() {
        val real = FileDiskIo(torrent.storage, dir.path)
        var broken = false
        val disk = object : DiskIo by real {
            override suspend fun setFilePriorities(priorities: IntArray) {
                if (broken) throw IOException("the disk is full")
                real.setFilePriorities(priorities)
            }
        }
        session(disk) { session ->
            session.setFilePriority(1, 0)
            val before = session.saveResumeData()
            broken = true
            assertFailsWith<IOException> { session.setFilePriorities(intArrayOf(4, 4, 4)) }
            broken = false
            for (bad in listOf(-1, 8, Int.MAX_VALUE)) {
                assertFailsWith<IllegalArgumentException> { session.setFilePriority(1, bad) }
                assertFailsWith<IllegalArgumentException> { session.setFilePriorities(intArrayOf(1, 1, bad)) }
            }
            for (index in listOf(-1, 3)) assertFailsWith<IllegalArgumentException> { session.setFilePriority(index, 4) }
            assertFailsWith<IllegalArgumentException> { session.setFilePriorities(intArrayOf(4, 4)) }
            val after = session.saveResumeData()
            assertEquals(before.filePriorities, after.filePriorities)
            assertEquals(before.piecePriorities, after.piecePriorities)
            delay(1)
        }
    }

    // ---- finished is not the same as complete (#108) ---------------------------------------------

    @Test
    fun aDownloadWithoutAllFilesIsFinishedButDoesNotSeedAll() {
        val states = ArrayList<TorrentState>()
        val alerts = ArrayList<Alert>()
        session { session ->
            session.onStateChanged = { states += it }
            session.onAlert = { synchronized(alerts) { alerts += it } }
            session.setFilePriorities(intArrayOf(4, 0, 0))
            session.start()
            assertEquals(0f, session.progress())
            assertEquals(setOf(0, 1), session.download { session.isFinished() })
            withTimeout(5_000) { while (session.state != TorrentState.FINISHED) delay(5) }
            assertEquals(1f, session.progress())
            assertEquals(false, session.isSeeding())
            assertEquals(0L, session.bytesLeft())

            // more is wanted
            session.setFilePriority(1, 4)
            assertEquals(TorrentState.DOWNLOADING, session.state)
            assertEquals(2 / 7f, session.progress())
            // and less again
            session.setFilePriority(1, 0)
            assertEquals(TorrentState.FINISHED, session.state)
            // a piece that is not wanted, but here, changes nothing
            session.setPiecePriority(0, 0)
            assertEquals(1f, session.progress())
            session.setFilePriorities(intArrayOf(4, 4, 4))
            assertEquals(TorrentState.DOWNLOADING, session.state)
            session.download { session.isSeeding() }
            withTimeout(5_000) { while (session.state != TorrentState.SEEDING) delay(5) }
        }
        assertEquals(
            listOf(
                TorrentState.DOWNLOADING, TorrentState.FINISHED, TorrentState.DOWNLOADING, TorrentState.FINISHED,
                TorrentState.DOWNLOADING, TorrentState.SEEDING, TorrentState.CLOSED,
            ),
            states.dropWhile { it == TorrentState.CHECKING },
        )
        assertEquals(3, alerts.count { it is TorrentFinishedAlert })
    }

    @Test
    fun paramsThatDoNotKnowThePiecesLetTheFilesBeChecked() {
        for (i in 0..1) put(i)
        var saved = AddTorrentParams()
        // it never started, for example because it waited in the queue
        session { session -> saved = session.saveResumeData() }
        assertEquals(0, saved.havePieces.size())
        for (params in listOf(saved, saved.copy(filePriorities = listOf(4, 4, 0)))) session { session ->
            session.applyResumeData(params)
            session.start()
            assertEquals(6, session.numHave())
        }
    }

    @Test
    fun aFinishedTorrentIsFinishedAfterARestart() {
        var resume = AddTorrentParams()
        session { session ->
            session.setFilePriorities(intArrayOf(0, 0, 4))
            session.start()
            session.download { session.isFinished() }
            resume = session.saveResumeData()
        }
        session { session ->
            session.applyResumeData(resume)
            session.start()
            assertEquals(TorrentState.FINISHED, session.state)
            assertEquals(1f, session.progress())
            session.setFilePriority(0, 4)
            assertEquals(TorrentState.DOWNLOADING, session.state)
        }
    }

    @Test
    fun aPeerThatWaitsGetsRequestsAsSoonAsMoreIsWanted() {
        session { session ->
            session.setFilePriorities(intArrayOf(4, 0, 0))
            session.start()
            var more = false
            session.download {
                if (!more && session.isFinished()) {
                    more = true
                    session.setFilePriorities(intArrayOf(4, 4, 4))
                }
                session.isSeeding()
            }
        }
    }

    @Test
    fun aFinishedTorrentStopsAtItsLimitToo() {
        session { session ->
            session.seedTimeLimitSeconds = 1
            session.setFilePriorities(intArrayOf(0, 0, 0))
            session.start()
            assertEquals(TorrentState.FINISHED, session.state)
            withTimeout(10_000) { while (session.state != TorrentState.PAUSED) delay(20) }
        }
    }
}
