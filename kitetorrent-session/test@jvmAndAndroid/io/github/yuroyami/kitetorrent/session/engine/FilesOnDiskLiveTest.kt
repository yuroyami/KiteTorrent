package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.temporaryFolder
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What happens to the files of a torrent while engines work with them. */
class FilesOnDiskLiveTest {
    private val dir = temporaryFolder()
    private val made = ThreeFiles()
    private val piece = made.piece
    private val data = made.data
    private val torrent = made.torrent

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** Downloads [data] into [dir] at a rate that leaves time to look, and hands both ends to [body]. */
    private suspend fun whileDownloading(scope: CoroutineScope, dir: File, wrap: (DiskIo) -> DiskIo = { it }, body: suspend (KiteTorrentEngine, TorrentSession) -> Unit) {
        val payload = Random(7).nextBytes(400_000)
        val torrent = testTorrent(payload)
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, payload) })
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, 150_000) })
        engine.start()
        val session = engine.addTorrent(torrent, wrap(FileDiskIo(torrent.storage, dir.path)))
        session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        body(engine, session)
        engine.close()
        seeder.close()
    }

    @Test
    fun aPieceIsSyncedBeforeResumeDataNamesItAndNotBefore() = engineTest { scope ->
        val dir = temporaryFolder()
        val flushes = AtomicInteger()
        whileDownloading(scope, dir, { files ->
            object : DiskIo by files {
                override suspend fun flush() = files.flush().also { flushes.incrementAndGet() }
            }
        }) { engine, session ->
            until("some pieces") { session.numHave() > 3 }
            assertEquals(0, flushes.get())
            assertTrue(session.saveResumeData().havePieces.count() > 3)
            assertTrue(flushes.get() > 0)
            engine.setDownloadRateLimit(0)
            until("the end") { session.isSeeding() }
        }
        dir.deleteRecursively()
    }

    @Test
    fun aFileThatIsDeletedDuringTheDownloadStopsIt() = engineTest { scope ->
        // Windows does not take the name away before the last handle is closed
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return@engineTest
        val dir = temporaryFolder()
        whileDownloading(scope, dir) { engine, session ->
            until("some pieces") { session.numHave() > 3 }
            dir.walkBottomUp().filter { it != dir }.forEach { it.delete() }
            engine.setDownloadRateLimit(0)
            until("the error") { session.storageError != null && session.state == TorrentState.PAUSED }
            assertFalse(session.isSeeding(), "it says that it has a file that is not there")
            assertTrue("not there" in session.storageError.orEmpty(), session.storageError)
            session.resume()
            until("the second download") { session.isSeeding() }
            assertEquals(400_000L, dir.walk().filter { it.isFile && it.extension != "journal" }.sumOf { it.length() })
        }
        dir.deleteRecursively()
    }

    @Test
    fun aDriveThatComesBackIsNotDownloadedAgain() = engineTest { scope ->
        val files = FileDiskIo(torrent.storage, dir.path).also { ScriptedPeer.fill(it, torrent, data) }
        var isGone = false
        val disk = object : DiskIo by files {
            override suspend fun fingerprints() = files.fingerprints().let { all -> if (isGone) all.map { "" } else all }
        }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, disk)
        assertTrue(session.isSeeding())
        isGone = true
        val _ = session.saveResumeData()
        until("the error") { session.state == TorrentState.PAUSED }
        val saved = session.saveResumeData()
        isGone = false
        session.resume()
        until("all of it") { session.isSeeding() && session.state == TorrentState.SEEDING }
        engine.close()
        // and the same if the app was closed meanwhile
        val next = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        val again = next.addTorrent(torrent, FileDiskIo(torrent.storage, dir.path), resume = saved.copy(isPaused = false))
        until("all of it once more") { again.isSeeding() }
        next.close()
    }

    @Test
    fun afterAKillOnlyTheNewPiecesAreHashed() = engineTest { scope ->
        val killed = FileDiskIo(torrent.storage, dir.path)
        val have = Bitfield(torrent.numPieces)
        for (p in 0 until 5) killed.write(p, 0, data.copyOfRange(p * piece, (p + 1) * piece)).also { have.setBit(p) }
        val saved = ResumeSnapshot(torrent, havePieces = have, fileFingerprints = killed.fingerprints())
        for (p in 5 until 7) killed.write(p, 0, data.copyOfRange(p * piece, (p + 1) * piece))

        val hashed = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val files = FileDiskIo(torrent.storage, dir.path)
        val disk = object : DiskIo by files {
            override suspend fun hashPiece(piece: Int) = files.hashPiece(piece).also { hashed += piece }
        }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, disk, resume = saved)
        assertEquals(7, session.numHave())
        assertEquals(setOf(5, 6), hashed.toSet())
        engine.close()
    }
}
