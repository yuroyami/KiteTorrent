package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.TorrentFinishedAlert
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.replaceFile
import io.github.yuroyami.kitetorrent.session.temporaryFolder
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A torrent over real files, which may have been there before it. */
class FilesOnDiskTest {
    private val dir = temporaryFolder()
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

    private fun put(file: Int, bytes: ByteArray = bytesOf(file)) = File(dir, "t/$file").also { it.parentFile!!.mkdirs() }.writeBytes(bytes)
    private fun got(file: Int) = File(dir, "t/$file").takeIf { it.exists() }?.readBytes()

    private fun session(disk: DiskIo = FileDiskIo(torrent.storage, dir.path), body: suspend CoroutineScope.(TorrentSession) -> Unit) = runBlocking {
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
        var resume = ResumeSnapshot()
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
            session.links = EngineLinks(onState = { states += it }, onAlert = { synchronized(alerts) { alerts += it } })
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
        var saved = ResumeSnapshot()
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
        var resume = ResumeSnapshot()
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
            session.updateOptions { it.copy(seedTimeLimitSeconds = 1) }
            session.setFilePriorities(intArrayOf(0, 0, 0))
            session.start()
            assertEquals(TorrentState.FINISHED, session.state)
            withTimeout(10_000) { while (session.state != TorrentState.PAUSED) delay(20) }
        }
    }

    // ---- files that changed after the resume data was saved (#139) ------------------------------

    /** The resume data of a complete torrent, after a trip through its bytes. */
    private fun savedComplete(): ResumeSnapshot {
        for (i in sizes.indices) put(i)
        var saved = ResumeSnapshot()
        session { session ->
            session.start()
            assertTrue(session.isSeeding())
            saved = session.saveResumeData()
        }
        return ResumeData.read(ResumeData.write(saved))
    }

    /** Which pieces are hashed on the way to be restored from [saved], and which are had in the end. */
    private fun restore(saved: ResumeSnapshot, check: ResumeCheck = ResumeCheck.CHANGED_FILES): Pair<Set<Int>, Set<Int>> {
        val hashed = HashSet<Int>()
        val files = FileDiskIo(torrent.storage, dir.path)
        val disk = object : DiskIo by files {
            override suspend fun hashPiece(piece: Int) = files.hashPiece(piece.also { hashed += it })
        }
        var had = emptySet<Int>()
        session(disk) { session ->
            session.applyResumeData(saved, check)
            session.start()
            had = (0 until torrent.numPieces).filter { session.have[it] }.toSet()
        }
        return hashed to had
    }

    /** Android 5 knows only the second in which a file was changed, so two changes in the same one look like one. */
    private fun awaitNextTime() {
        val clock = File.createTempFile("clock", null)
        fun now() = clock.writeText("x").let { clock.lastModified() }
        val before = now()
        while (now() == before) Thread.sleep(5)
        clock.delete()
    }

    @Test
    fun onlyPiecesOfChangedFilesAreHashedAgain() {
        val all = (0 until torrent.numPieces).toSet()
        val ofTheFirst = setOf(0, 1) // the second one is shared
        val saved = savedComplete()
        awaitNextTime()
        assertEquals(emptySet<Int>() to all, restore(saved))
        assertEquals(all to all, restore(saved, ResumeCheck.EVERYTHING))
        assertEquals(all to all, restore(saved.copy(fileFingerprints = emptyList())))
        assertEquals(ofTheFirst to all, restore(saved.copy(fileFingerprints = listOf("") + saved.fileFingerprints.drop(1))))

        val file = File(dir, "t/0")
        val time = file.lastModified()
        fun changed(what: String, right: Set<Int>, change: () -> Unit) {
            change()
            assertEquals(ofTheFirst to right, restore(saved), what)
        }
        changed("only the time", all) { file.setLastModified(time - 60_000) }
        changed("extended", all) { file.appendBytes(ByteArray(5)) }
        changed("the middle is something else", all - 0) { put(0, bytesOf(0).also { it[100]++ }) }
        changed("replaced, with the same size and time", all - 0) {
            File(dir, "other").writeBytes(bytesOf(0).also { it[100]++ })
            File(dir, "other").setLastModified(time)
            replaceFile(File(dir, "other").path, file.path)
        }
        changed("cut in half", all - ofTheFirst) { put(0, bytesOf(0).copyOf(50_000)) }
        changed("a link to something else in there", all - ofTheFirst) {
            file.delete()
            Files.createSymbolicLink(file.toPath(), File(dir, "t/2").toPath())
        }
        changed("gone", all - ofTheFirst) { file.delete() }
        changed("back again", all) { put(0) }
    }

    @Test
    fun whatWasSavedWhileWritingIsHashedAgain() {
        for (i in 0..1) put(i)
        var saved = ResumeSnapshot()
        session { session ->
            session.start()
            saved = session.saveResumeData()
            awaitNextTime()
            session.download { session.isSeeding() } // and then the process dies
        }
        val (hashed, had) = restore(saved)
        assertEquals((1..5).toSet(), hashed) // the missing piece also has the end of the second file
        assertEquals(saved.havePieces.count(), had.size)
    }

    @Test
    fun bytesOfUnwantedFilesAreWatchedToo() {
        var saved = ResumeSnapshot()
        session { session ->
            session.setFilePriorities(intArrayOf(4, 0, 0))
            session.start()
            session.download { session.isFinished() }
            saved = session.saveResumeData()
        }
        assertEquals(emptySet<Int>() to setOf(0, 1), restore(saved))
        awaitNextTime()
        val part = dir.listFiles()!!.single { it.name.endsWith(".parts") }
        RandomAccessFile(part, "rw").use {
            it.seek(part.length() - 10)
            it.write(1)
        }
        assertEquals(setOf(1) to setOf(0), restore(saved))
    }

    @Test
    fun aDoubtfulPieceIsNotSavedAsCertain() {
        val saved = savedComplete()
        awaitNextTime()
        put(0, bytesOf(0).also { it[5]++ })
        var again = ResumeSnapshot()
        val disk = FileDiskIo(torrent.storage, dir.path)
        val begun = CompletableDeferred<Unit>()
        val blocked = object : DiskIo by disk {
            override suspend fun hashPiece(piece: Int) = begun.complete(Unit).let { awaitCancellation() }
        }
        session(blocked) { session ->
            val applying = launch { session.applyResumeData(saved) }
            begun.await()
            assertEquals(torrent.numPieces - 2, session.numHave())
            again = session.saveResumeData()
            applying.cancelAndJoin()
        }
        assertEquals(torrent.numPieces, again.havePieces.count())
        assertEquals(setOf(0, 1) to (1 until torrent.numPieces).toSet(), restore(again))
    }

    @Test
    fun resumeDataOfAnotherTorrentIsRefused() {
        val saved = savedComplete()
        session { session ->
            assertFailsWith<IllegalArgumentException> { session.applyResumeData(saved.copy(infoHashV1 = Sha1Hash.ZERO)) }
            assertFailsWith<IllegalArgumentException> { session.applyResumeData(saved.copy(havePieces = Bitfield(3, true))) }
            assertEquals(0, session.numHave())
        }
    }

    /** The storage has given the files their names, and then the application does not want to go on. */
    @Test
    fun whoeverGivesUpKeepsTheOldNames() {
        val saved = savedComplete()
        val disk = FileDiskIo(torrent.storage, dir.path)
        val givesUp = object : DiskIo by disk {
            override suspend fun restoreNames(names: Map<Int, String>) {
                disk.restoreNames(names)
                if (names[0] == "new") throw CancellationException("enough")
            }
        }
        session(givesUp) { session ->
            assertFailsWith<CancellationException> { session.applyResumeData(saved.copy(renamedFiles = mapOf(0 to "new"))) }
            assertEquals(emptyMap(), session.renamedFiles())
        }
        assertFalse(File(dir, "new").exists())
    }

    // ---- syncing and missing files (#159, #161) ----------------------------------------------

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
