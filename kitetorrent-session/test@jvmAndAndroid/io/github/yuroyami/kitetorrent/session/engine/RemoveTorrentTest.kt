package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.alert.AddTorrentAlert
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.TorrentAlert
import io.github.yuroyami.kitetorrent.alert.TorrentFinishedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentRemovedAlert
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.temporaryFolder
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** One torrent leaves, and nothing of it stays behind. */
class RemoveTorrentTest {
    private val data = ScriptedPeer.data(400_000)

    private fun create(format: TorrentFormat, tracker: Int, data: ByteArray = this.data): TorrentInfo {
        val pieceLength = 32 * 1024
        val creator = CreateTorrent.Builder("t", pieceLength).addFile("t", data.size.toLong()).build(format)
        fun cut(size: Int) = data.indices.step(size).map { data.copyOfRange(it, minOf(data.size, it + size)) }
        if (format.hasV1) cut(pieceLength).forEachIndexed { i, piece -> creator.setHash(i, Hasher.hash(piece)) }
        if (format.hasV2) creator.setFileV2Leaves(0, cut(FileStorage.DEFAULT_BLOCK_SIZE).map { Hasher256.hash(it) })
        creator.addTracker("http://127.0.0.1:$tracker/announce")
        return TorrentInfo.parse(creator.generateBuffer())
    }

    private suspend fun full(torrent: TorrentInfo, data: ByteArray = this.data) =
        InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }

    private fun UdpSink.asksFor(torrent: TorrentInfo): Int {
        val hash = String(torrent.wireInfoHash().toByteArray(), Charsets.ISO_8859_1)
        return received.count { hash in String(it.data, Charsets.ISO_8859_1) }
    }

    @Test
    fun nothingOfARemovedTorrentIsLeft() = engineTest { scope ->
        for (format in TorrentFormat.entries) HttpOrigin { HttpOrigin.announce() }.use { tracker -> UdpSink.dhtNode().use { node ->
            val torrent = create(format, tracker.port)
            val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            seeder.start()
            val seeding = seeder.addTorrent(torrent, full(torrent))
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings())
            engine.dhtMaintainIntervalMs = 5
            engine.start()
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            engine.activeLimit = 1
            val before = engine.status()

            repeat(3) { round ->
                engine.setDownloadRateLimit(200_000)
                val disk = SpyDisk(torrent)
                val session = engine.addTorrent(torrent, disk)
                val other = engine.addTorrent(testTorrent(data, name = "$round"), InMemoryDiskIo(testTorrent(data, name = "$round").storage))
                assertTrue(other.isQueued)
                session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
                until("the first pieces") { session.numHave() > 1 }
                until("a look at the DHT") { node.asksFor(torrent) > 0 }

                val result = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(session))
                assertEquals(torrent.id, result.id)
                assertEquals(emptyList(), result.failures)
                assertEquals(TorrentState.CLOSED, session.state)
                assertEquals(0, session.numPeers())
                assertEquals(listOf(other), engine.torrents())
                assertNull(engine.torrentFor(torrent.id))
                assertEquals(1, disk.closes.get())
                assertEquals("stopped", tracker.requests.last { it.query("port") == engine.boundListenPort.toString() }.query("event"))
                until("the place in the queue") { other.isActive }
                until("the seeder") { seeding.numPeers() == 0 }

                val asked = tracker.requests.size
                val looked = node.asksFor(torrent)
                Socket("127.0.0.1", engine.boundListenPort).use { socket ->
                    socket.getOutputStream().write(Handshake.encode(torrent.wireInfoHash(), ScriptedPeer.peerId(1), Handshake.defaultReserved()))
                    assertEquals(-1, socket.getInputStream().read(), "it still answers")
                }
                delay(300) // the DHT is announced to every 75 ms
                assertEquals(asked, tracker.requests.size)
                assertEquals(looked, node.asksFor(torrent))
                assertEquals(0, disk.late.get())
                engine.removeTorrent(other)
                engine.popAlerts()
            }
            until("the numbers from before") {
                val now = engine.status()
                now.connections == before.connections && now.openSockets == before.openSockets && now.torrents == before.torrents
            }
            engine.close()
            seeder.close()
            assertEquals(0, scope.coroutineContext.job.children.count())
        } }
    }

    @Test
    fun aRemovedTorrentSaysSo() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, full(torrent))
        engine.removeTorrent(torrent.id)
        suspend fun refused(what: String, call: suspend () -> Unit) =
            assertEquals(torrent.id, assertFailsWith<TorrentRemovedException>(what) { call() }.id)
        refused("start") { session.start() }
        refused("resume") { session.resume() }
        refused("recheck") { session.recheck() }
        refused("connect") { session.connect(listOf(HostPort("127.0.0.1", 1))) }
        refused("piece priority") { session.setPiecePriority(0, 1) }
        refused("file priority") { session.setFilePriority(0, 1) }
        refused("saveResumeData") { session.saveResumeData() }
        refused("applyResumeData") { session.applyResumeData(ResumeSnapshot()) }
        session.pause()
        session.close()
        assertEquals(torrent.numPieces, session.numHave()) // what it was
        assertEquals(RemoveTorrentResult.NotFound(torrent.id), engine.removeTorrent(session))
        assertEquals(RemoveTorrentResult.NotFound(torrent.id), engine.removeTorrent(torrent.id))
        engine.close()
    }

    @Test
    fun torrentsAreFoundByEitherHash() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val torrents = TorrentFormat.entries.associateWith { create(it, 1) }
        val sessions = torrents.mapValues { (_, torrent) -> engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)) }
        for ((format, torrent) in torrents) {
            val session = sessions.getValue(format)
            assertSame(session, engine.torrentFor(torrent.id))
            torrent.infoHashV1?.let { assertSame(session, engine.torrentFor(it)) }
            torrent.infoHashV2?.let { assertSame(session, engine.torrentFor(it)) }
        }
        // the short form of a v2 hash is not a v1 hash
        assertNull(engine.torrentFor(torrents.getValue(TorrentFormat.V2).infoHashV2!!.truncated()))
        assertNull(engine.torrentFor(TorrentId(torrents.getValue(TorrentFormat.HYBRID).infoHashV1, null)))
        assertNull(engine.torrentFor(Sha1Hash.ZERO))
        engine.close()
    }

    @Test
    fun alertsTellTorrentsOfTheSameNameApart() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        engine.start()
        val torrents = listOf(data, ScriptedPeer.data(300_000)).map { testTorrent(it) to it }
        val sessions = torrents.map { (torrent, data) -> engine.addTorrent(torrent, full(torrent, data)) }
        assertFailsWith<TorrentException> { engine.addTorrent(torrents[0].first, InMemoryDiskIo(torrents[0].first.storage)) }
        for (session in sessions) engine.removeTorrent(session)
        val alerts = ArrayList<Alert>()
        until("the end of both") { alerts += engine.popAlerts(); alerts.count { it is TorrentRemovedAlert } == 2 }
        assertTrue(alerts.filterIsInstance<TorrentAlert>().all { it.torrentId != null })
        for ((torrent, _) in torrents) {
            val own = alerts.filterIsInstance<TorrentAlert>().filter { it.torrentId == torrent.id }
            assertEquals(AddTorrentAlert("t.bin", torrent.id), own.first())
            assertEquals(TorrentRemovedAlert("t.bin", torrent.id), own.last())
        }
        assertEquals(listOf(torrents[0].first.id), alerts.filterIsInstance<AddTorrentAlert>().filter { it.errorMessage != null }.map { it.torrentId })
        engine.close()
    }

    @Test
    fun theResumeDataOfTheLastMomentIsExact() = engineTest { scope ->
        val torrent = testTorrent(data)
        val dir = temporaryFolder()
        try {
            val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            seeder.start()
            seeder.addTorrent(torrent, full(torrent))
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, 300_000) })
            engine.start()
            val session = engine.addTorrent(torrent, FileDiskIo(torrent.storage, dir.path))
            val peer = HostPort("127.0.0.1", seeder.boundListenPort)
            session.connect(listOf(peer))
            until("some pieces") { session.numHave() > 3 }
            val result = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)))
            val saved = result.resumeData!!
            assertEquals(session.numHave(), saved.havePieces.count())
            assertEquals(listOf(peer.port), saved.peers.map { it.port })

            val hashed = ConcurrentHashMap.newKeySet<Int>()
            val files = FileDiskIo(torrent.storage, dir.path)
            val disk = object : DiskIo by files {
                override suspend fun hashPiece(piece: Int) = files.hashPiece(piece.also { hashed += it })
            }
            engine.setDownloadRateLimit(1) // so that nothing new comes in
            val again = engine.addTorrent(torrent, disk, resume = saved)
            assertTrue(hashed.none { saved.havePieces.getBit(it) }, "$hashed is hashed again")
            assertTrue(again.numHave() >= saved.havePieces.count())
            engine.close()
            seeder.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aDiskThatFailsAtTheEndIsReported() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val disk = object : DiskIo by InMemoryDiskIo(torrent.storage) {
            override suspend fun flush() = throw IOException("the disk is full")
        }
        val result = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(engine.addTorrent(torrent, disk)))
        assertEquals(Area.STORAGE, result.failures.single().area)
        assertTrue(engine.torrents().isEmpty())

        // then the resume data must not say that the files are as they should be
        val dir = temporaryFolder()
        val files = FileDiskIo(torrent.storage, dir.path).also { ScriptedPeer.fill(it, torrent, data) }
        val session = engine.addTorrent(torrent, object : DiskIo by files {
            override suspend fun flush() = throw IOException("the disk is full")
        })
        val saved = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true))).resumeData!!
        assertTrue(saved.havePieces.isEmpty()) // which means that nobody knows
        val hashed = ConcurrentHashMap.newKeySet<Int>()
        val again = FileDiskIo(torrent.storage, dir.path)
        engine.addTorrent(torrent, object : DiskIo by again {
            override suspend fun hashPiece(piece: Int) = again.hashPiece(piece.also { hashed += it })
        }, saved)
        assertEquals(torrent.numPieces, hashed.size)
        engine.close()
        dir.deleteRecursively()
    }

    private suspend fun removeSlowly(scope: CoroutineScope, body: suspend (KiteTorrentEngine, TorrentInfo, SpyDisk, Deferred<RemoveTorrentResult>, goOn: () -> Unit) -> Unit) {
        val hang = CountDownLatch(1)
        HttpOrigin { if ("event=stopped" in it.target) hang.await(); HttpOrigin.announce() }.use { tracker ->
            val torrent = create(TorrentFormat.V1, tracker.port)
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val disk = SpyDisk(torrent)
            val session = engine.addTorrent(torrent, disk)
            val removing = scope.async(Dispatchers.Default) { engine.removeTorrent(session) }
            until("the goodbye") { tracker.requests.any { "event=stopped" in it.target } }
            try {
                body(engine, torrent, disk, removing) { hang.countDown() }
            } finally {
                hang.countDown()
                engine.close()
            }
        }
    }

    @Test
    fun onlyOneOfThoseWhoWaitForTheRemovalCanAddIt() = engineTest { scope ->
        repeat(20) { removeSlowly(scope) { engine, torrent, _, removing, goOn ->
            val adding = List(2) { scope.async(Dispatchers.Default) { runCatching { engine.addTorrent(torrent, SpyDisk(torrent)) } } }
            delay(20)
            goOn()
            removing.await()
            val (added, refused) = adding.awaitAll().partition { it.isSuccess }
            assertSame(added.single().getOrThrow(), engine.torrents().single())
            assertEquals(LibtorrentError.DUPLICATE_TORRENT, assertIs<TorrentException>(refused.single().exceptionOrNull()).error)
        } }
    }

    @Test
    fun aSecondRemovalWaitsForTheFirst() = engineTest { scope ->
        removeSlowly(scope) { engine, torrent, disk, removing, goOn ->
            val second = scope.async { engine.removeTorrent(torrent.id) }
            delay(200)
            assertTrue(second.isActive && disk.closes.get() == 0)
            goOn()
            assertEquals(RemoveTorrentResult.NotFound(torrent.id), second.await())
            assertEquals(1, disk.closes.get())
            assertIs<RemoveTorrentResult.Removed>(removing.await())
        }
    }

    @Test
    fun aChangeOfPrioritiesIsOverBeforeTheTorrentIsGone() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        engine.start()
        val inside = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val spy = SpyDisk(torrent)
        val session = engine.addTorrent(torrent, object : DiskIo by spy {
            override suspend fun setFilePriorities(priorities: IntArray) {
                inside.complete(Unit)
                gate.await()
                spy.setFilePriorities(priorities)
            }
        })
        val change = scope.async { session.setFilePriority(0, 0) }
        inside.await()
        val removing = scope.async { engine.removeTorrent(session) }
        delay(200)
        val waits = removing.isActive
        gate.complete(Unit)
        assertTrue(waits)
        change.await()
        removing.await()
        assertEquals(0, spy.late.get())
        assertIs<TorrentRemovedAlert>(engine.popAlerts().last())
        engine.close()
    }

    @Test
    fun thePeersWeWereConnectedToAreSavedBeforeTheOthers() = engineTest { scope ->
        val torrent = testTorrent(data)
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, full(torrent))
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, 50_000) })
        engine.start()
        val session = engine.addTorrent(TorrentAddSpec(torrent, ::SpyDisk, options = TorrentRuntimeOptions(maxConnections = 1)))
        session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        until("the peer") { session.numPeers() == 1 }
        session.connect((1..300).map { HostPort("127.0.1.${it % 250 + 1}", 1000 + it) })
        session.pause()
        assertEquals(seeder.boundListenPort, session.saveResumeData().peers.first().port)
        val removed = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)))
        assertEquals(seeder.boundListenPort, removed.resumeData!!.peers.first().port)
        engine.close()
        seeder.close()
    }

    @Test
    fun whatATorrentWasGivenIsNotLostIfItNeverStarts() = engineTest { scope ->
        val torrent = testTorrent(data)
        val saved = ResumeSnapshot(
            torrent, havePieces = Bitfield(torrent.numPieces, true), filePriorities = listOf(2), completeSent = true, history = TorrentHistory(totalUploaded = 12_345),
        )
        val network = NetworkRuntime(Dispatchers.IO)
        val session = TorrentSession(torrent, full(torrent), network, scope, listenPort = 0, resumeData = saved)
        // the engine shows it before it starts, so somebody can ask then
        assertEquals(saved.copy(savePath = "/there"), session.saveResumeData("/there"))
        val data = session.end(RemoveTorrentOptions(saveResumeData = true))!!.resumeData!!
        assertEquals(torrent.numPieces, data.havePieces.count())
        assertEquals(listOf(2), data.filePriorities)
        assertEquals(12_345, data.history.totalUploaded)
        assertTrue(data.completeSent)
        network.close()
    }

    @Test
    fun whatCouldNotBeTakenOverIsReturnedAsItWas() = engineTest { scope ->
        val torrent = testTorrent(data)
        val saved = ResumeSnapshot(torrent, havePieces = Bitfield(torrent.numPieces, true), renamedFiles = mapOf(0 to "elsewhere"), filePriorities = listOf(2))
        val inner = full(torrent)
        val network = NetworkRuntime(Dispatchers.IO)
        val session = TorrentSession(torrent, object : DiskIo by inner {
            override suspend fun restoreNames(names: Map<Int, String>) = throw IOException("not now")
        }, network, scope, listenPort = 0, resumeData = saved)
        val removed = session.end(RemoveTorrentOptions(saveResumeData = true))!!
        assertEquals(saved, removed.resumeData)
        assertEquals(1, removed.failures.size)
        network.close()
    }

    @Test
    fun whatChangesBeforeTheStartIsSavedToo() = engineTest { scope ->
        val torrent = testTorrent(data)
        val saved = ResumeSnapshot(torrent, havePieces = Bitfield(torrent.numPieces, true), savePath = "/old")
        val network = NetworkRuntime(Dispatchers.IO)
        val session = TorrentSession(torrent, full(torrent), network, scope, listenPort = 0, resumeData = saved)
        session.renameFile(0, "other")
        session.moveStorage("/new")
        val now = session.saveResumeData()
        assertEquals("/new" to mapOf(0 to "other"), now.savePath to now.renamedFiles)
        assertEquals(torrent.numPieces, now.havePieces.count())
        val atTheEnd = session.end(RemoveTorrentOptions(saveResumeData = true))!!.resumeData!!
        assertEquals("/new" to mapOf(0 to "other"), atTheEnd.savePath to atTheEnd.renamedFiles)
        network.close()
    }

    @Test
    fun prioritiesThatAreSetBeforeTheStartStay() = engineTest { scope ->
        val torrent = testTorrent(data)
        val network = NetworkRuntime(Dispatchers.IO)
        val last = torrent.numPieces - 1
        val given = ResumeSnapshot(torrent, havePieces = Bitfield(torrent.numPieces), filePriorities = listOf(6), piecePriorities = List(last) { 6 } + 5)
        var heard = emptyList<Int>()
        val disk = object : DiskIo by InMemoryDiskIo(torrent.storage) {
            override suspend fun setFilePriorities(priorities: IntArray) { heard = priorities.toList() }
        }
        val same = TorrentSession(torrent, disk, network, scope, listenPort = 0, resumeData = given)
        same.start()
        assertEquals(listOf(6) to given.piecePriorities, same.saveResumeData().run { filePriorities to piecePriorities })
        assertEquals(listOf(6), heard)
        same.end(RemoveTorrentOptions())

        val session = TorrentSession(torrent, disk, network, scope, listenPort = 0, resumeData = given)
        session.setPiecePriority(0, 7)
        val wanted = listOf(6) to listOf(7) + given.piecePriorities.drop(1)
        assertEquals(wanted, session.saveResumeData().run { filePriorities to piecePriorities })
        session.start()
        assertEquals(wanted, session.saveResumeData().run { filePriorities to piecePriorities }, "after the start")
        session.end(RemoveTorrentOptions())

        val none = TorrentSession(torrent, disk, network, scope, listenPort = 0, resumeData = given)
        none.setFilePriority(0, 0)
        assertEquals(listOf(0), none.saveResumeData().filePriorities, "before the start")
        none.start()
        assertEquals(listOf(0) to List(torrent.numPieces) { 0 }, none.saveResumeData().run { filePriorities to piecePriorities })
        assertEquals(listOf(0), heard)
        none.end(RemoveTorrentOptions())
        network.close()
    }

    @Test
    fun otherResumeDataBringsItsOwnPriorities() = engineTest { scope ->
        val torrent = testTorrent(data)
        val network = NetworkRuntime(Dispatchers.IO)
        val given = ResumeSnapshot(torrent, havePieces = Bitfield(torrent.numPieces), filePriorities = listOf(6), renamedFiles = mapOf(0 to "other"))
        val calls = ArrayList<String>()
        val disk = object : DiskIo by InMemoryDiskIo(torrent.storage) {
            override suspend fun setFilePriorities(priorities: IntArray) { calls += "priorities" }
            override suspend fun restoreNames(names: Map<Int, String>) { calls += "names" }
        }
        val session = TorrentSession(torrent, disk, network, scope, listenPort = 0, resumeData = given)
        session.setFilePriority(0, 3)
        assertEquals(listOf("names", "priorities"), calls, "the storage has to know which file that is")
        session.applyResumeData(given.copy(filePriorities = listOf(2)))
        assertEquals(listOf(2), session.saveResumeData().filePriorities, "before the start")
        session.start()
        session.setFilePriority(0, 7)
        session.applyResumeData(given)
        assertEquals(listOf(6), session.saveResumeData().filePriorities, "what it was given counts again if somebody asks for it")
        session.end(RemoveTorrentOptions())
        network.close()
    }

    @Test
    fun aTorrentOfTheLastRunDoesNotFinishAgain() = engineTest { scope ->
        val torrent = testTorrent(data)
        val network = NetworkRuntime(Dispatchers.IO)
        val all = Bitfield(torrent.numPieces).apply { setAll() }
        val alerts = ConcurrentLinkedQueue<Alert>()
        val session = TorrentSession(torrent, InMemoryDiskIo(torrent.storage), network, scope, listenPort = 0, resumeData = ResumeSnapshot(torrent, havePieces = all, isPaused = true))
        session.links = EngineLinks(onAlert = alerts::add)
        session.start()
        session.setFilePriority(0, 6)
        assertEquals(emptyList(), alerts.filter { it is TorrentFinishedAlert })
        session.end(RemoveTorrentOptions())
        network.close()
    }

    @Test
    fun aFileThatWasRenamedInTheLastRunCanBeMovedBeforeTheStart() = engineTest { scope ->
        val torrent = testTorrent(data)
        val network = NetworkRuntime(Dispatchers.IO)
        val changes = listOf<suspend (TorrentSession, String) -> Unit>(
            { _, _ -> },
            { session, _ -> session.renameFile(0, "third") },
            { session, _ -> session.renameFile(0, torrent.files[0].path) },
            { session, new -> session.moveStorage(new) },
        )
        for ((n, change) in changes.withIndex()) {
            val folder = temporaryFolder()
            val old = File(folder, "old").path
            val before = FileDiskIo(torrent.storage, old)
            ScriptedPeer.fill(before, torrent, data)
            before.rename(0, "other")
            val given = ResumeSnapshot(
                torrent, havePieces = Bitfield(torrent.numPieces, true), renamedFiles = mapOf(0 to "other"), savePath = old, fileFingerprints = before.fingerprints(),
            )
            before.close()

            val session = TorrentSession(torrent, FileDiskIo(torrent.storage, old), network, scope, listenPort = 0, resumeData = given)
            change(session, File(folder, "new").path)
            val saved = session.saveResumeData()
            val names = session.renamedFiles()
            session.start()
            assertEquals(names, session.renamedFiles(), "the start has undone change $n")
            session.end(RemoveTorrentOptions())
            assertEquals(names, saved.renamedFiles)

            // the next run finds the files
            val next = TorrentSession(torrent, FileDiskIo(torrent.storage, saved.savePath), network, scope, listenPort = 0, resumeData = saved)
            next.start()
            while (next.numHave() < torrent.numPieces) delay(10)
            next.end(RemoveTorrentOptions())
            folder.deleteRecursively()
        }
        network.close()
    }

    @Test
    fun whatCouldNotBeTakenOverIsReturnedWithTheTorrentAndThePause() = engineTest { scope ->
        val torrent = testTorrent(data)
        val saved = ResumeSnapshot(null, infoHashV1 = torrent.infoHashV1, havePieces = Bitfield(torrent.numPieces, true), renamedFiles = mapOf(0 to "elsewhere"))
        val inner = full(torrent)
        val network = NetworkRuntime(Dispatchers.IO)
        val session = TorrentSession(torrent, object : DiskIo by inner {
            override suspend fun restoreNames(names: Map<Int, String>) = throw IOException("not now")
        }, network, scope, listenPort = 0, resumeData = saved)
        session.pause()
        assertEquals(saved.copy(torrent = torrent, isPaused = true), session.end(RemoveTorrentOptions(saveResumeData = true))!!.resumeData)
        network.close()
    }

    @Test
    fun aStorageThatDoesNotKnowItsNamesIsClosedAllTheSame() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val spy = SpyDisk(torrent)
        val session = engine.addTorrent(torrent, object : DiskIo by spy {
            override suspend fun renamedFiles(): Map<Int, String> = throw IOException("gone")
        })
        val removed = assertIs<RemoveTorrentResult.Removed>(engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)))
        assertTrue(removed.resumeData!!.havePieces.isEmpty())
        assertEquals(1, spy.closes.get())
        assertEquals(TorrentState.CLOSED, session.state)
        engine.close()
    }

    @Test
    fun theAlertOfTheEndComesBeforeTheNextBeginning() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.ALERT_MASK, AlertCategory.all) })
        engine.start()
        val session = engine.addTorrent(torrent, SpyDisk(torrent))
        val links = session.links
        session.links = links.copy(onState = { links.onState(it); if (it == TorrentState.CLOSED) Thread.sleep(200) })
        val again = scope.async(Dispatchers.Default) {
            session.states.first { it == TorrentState.CLOSED }
            engine.addTorrent(torrent, SpyDisk(torrent))
        }
        engine.removeTorrent(session)
        again.await()
        val order = engine.popAlerts().filter { it is AddTorrentAlert || it is TorrentRemovedAlert }.map { it.what }
        assertEquals(listOf("add_torrent", "torrent_removed", "add_torrent"), order)
        engine.close()
    }

    /** The router gives us another port, the torrent is announced to the DHT anew, and it is removed just then. */
    @Test
    fun aNewPortDoesNotAnnounceATorrentThatIsGone() = engineTest { scope ->
        val torrent = testTorrent(data)
        val hash = String(torrent.wireInfoHash().toByteArray(), Charsets.ISO_8859_1)
        val asked = AtomicInteger()
        val router = UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4) else {
                val port = if (asked.incrementAndGet() > 2) 40_001 else 40_000
                byteArrayOf(0, (128 + ask[1]).toByte(), 0, 0, 0, 0, 0, 1, ask[4], ask[5], (port shr 8).toByte(), port.toByte(), 0, 0, 0, 2)
            }
        }
        val node = UdpSink { query ->
            val message = Bdecode.decodeExact(query).node
            if (message.dictFindStringValue("q") == "get_peers" && asked.get() > 2) Thread.sleep(400)
            Bencode.encode(Entry.dict().apply {
                this["r"] = Entry.dict().apply { this["id"] = Entry.of(ByteArray(20) { 5 }); this["token"] = Entry.of(byteArrayOf(1, 2, 3)) }
                this["t"] = Entry.of(message.dictFindStringBytes("t")!!)
                this["y"] = Entry.of("r")
            })
        }
        router.use { node.use {
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings(), gateway = "127.0.0.1")
            engine.natPmpPort = router.port
            engine.minLeaseRefreshMs = 500
            engine.start()
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            val session = engine.addTorrent(torrent, SpyDisk(torrent))
            fun asks(what: String) = node.received.count { val text = String(it.data, Charsets.ISO_8859_1); hash in text && what in text }
            until("the first announce") { asks("announce_peer") > 0 }
            val before = asks("get_peers")
            until("the lookup for the new port") { asked.get() > 3 && asks("get_peers") > before }
            engine.removeTorrent(session)
            val then = asks("")
            delay(1_500)
            assertEquals(then, asks(""))
            engine.close()
        } }
    }

    @Test
    fun theSameTorrentWaitsForTheOldOneToEnd() = engineTest { scope ->
        val hang = CountDownLatch(1)
        HttpOrigin { if ("event=stopped" in it.target) hang.await(); HttpOrigin.announce() }.use { tracker ->
            val torrent = create(TorrentFormat.V1, tracker.port)
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val disk = SpyDisk(torrent)
            val session = engine.addTorrent(torrent, disk)
            val removing = scope.async { engine.removeTorrent(session) }
            until("the goodbye") { tracker.requests.any { "event=stopped" in it.target } }
            assertTrue(engine.torrents().isEmpty())
            val adding = scope.async { engine.addTorrent(torrent, SpyDisk(torrent)) }
            delay(200)
            assertTrue(adding.isActive && disk.closes.get() == 0)
            hang.countDown()
            assertIs<RemoveTorrentResult.Removed>(removing.await())
            assertSame(adding.await(), engine.torrents().single())
            assertEquals(1, disk.closes.get())
            engine.close()
        }
    }

    @Test
    fun theStorageIsNotClosedWhileItsFilesAreLookedAtForTheResumeData() = engineTest { scope ->
        val torrent = testTorrent(data)
        val looking = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val isClosed = AtomicBoolean()
        val wasClosed = CompletableDeferred<Boolean>()
        val memory = InMemoryDiskIo(torrent.storage)
        val disk = object : DiskIo by memory {
            override suspend fun fingerprints(): List<String>? {
                looking.complete(Unit)
                goOn.await()
                wasClosed.complete(isClosed.get())
                return memory.fingerprints()
            }

            override suspend fun close() {
                isClosed.set(true)
                memory.close()
            }
        }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(TorrentAddSpec(torrent, { disk }, isPaused = true))
        val saving = scope.launch { assertFailsWith<TorrentRemovedException> { session.saveResumeData() } }
        looking.await()
        val closing = scope.launch { session.close() }
        delay(200) // enough for the end to come to the storage if nothing stops it
        goOn.complete(Unit)
        assertFalse(wasClosed.await())
        joinAll(saving, closing)
        assertTrue(isClosed.get())
        engine.close()
    }

    @Test
    fun oneRemovalWinsWhateverElseHappens() = engineTest { scope ->
        val torrent = testTorrent(data)
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, full(torrent))
        repeat(60) { round ->
            val random = Random(round)
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val disk = SpyDisk(torrent)
            val session = engine.addTorrent(torrent, disk)
            val port = engine.boundListenPort
            session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
            /** Whatever the others do, all that may go wrong for them is that the torrent or the engine is gone. */
            suspend fun other(call: suspend () -> Unit) {
                delay(random.nextLong(4))
                try { call() } catch (e: IllegalStateException) { } catch (e: TorrentException) { }
            }
            val spares = List(2) { SpyDisk(torrent) }
            val results = coroutineScope {
                launch(Dispatchers.IO) {
                    delay(random.nextLong(4))
                    runCatching { Socket("127.0.0.1", port).use { it.getOutputStream().write(Handshake.encode(torrent.wireInfoHash(), ScriptedPeer.peerId(1), Handshake.defaultReserved())) } }
                }
                for (spare in spares) launch(Dispatchers.Default) { other { engine.addTorrent(torrent, spare) } }
                launch(Dispatchers.Default) { other { session.saveResumeData() } }
                launch(Dispatchers.Default) { other { session.pause(); session.resume() } }
                launch(Dispatchers.Default) { other { engine.applySettings(localSettings { setInt(IntSetting.CONNECTIONS_LIMIT, 10) }) } }
                if (round % 3 == 0) launch(Dispatchers.Default) { other { engine.close() } }
                List(3) { async(Dispatchers.Default) { delay(random.nextLong(4)); engine.removeTorrent(session) } }.awaitAll()
            }
            val won = results.count { it is RemoveTorrentResult.Removed }
            assertTrue(if (round % 3 == 0) won <= 1 else won == 1, "round $round: $results")
            assertEquals(TorrentState.CLOSED, session.state)
            engine.close()
            for (used in spares + disk) {
                assertTrue(used.closes.get() <= 1)
                assertEquals(used.uses.get() > 0, used.closes.get() == 1, "round $round: a disk that is not closed")
                assertEquals(0, used.late.get())
            }
        }
        seeder.close()
    }
}
