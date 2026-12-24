package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.alert.AddTorrentAlert
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.TorrentAlert
import io.github.yuroyami.kitetorrent.alert.TorrentRemovedAlert
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.AddTorrentParams
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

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
            engine.bootstrapDht(listOf("127.0.0.1" to node.port))
            engine.activeLimit = 1
            val before = engine.status()

            repeat(3) { round ->
                engine.setDownloadRateLimit(200_000)
                val disk = SpyDisk(torrent)
                val session = engine.addTorrent(torrent, disk)
                val other = engine.addTorrent(testTorrent(data, name = "$round"), InMemoryDiskIo(testTorrent(data, name = "$round").storage))
                assertTrue(other.isQueued)
                session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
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
        refused("connect") { session.connect(listOf(PeerEndpoint("127.0.0.1", 1))) }
        refused("piece priority") { session.setPiecePriority(0, 1) }
        refused("file priority") { session.setFilePriority(0, 1) }
        refused("saveResumeData") { session.saveResumeData() }
        refused("applyResumeData") { session.applyResumeData(AddTorrentParams()) }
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
        val dir = Files.createTempDirectory("kite").toFile()
        try {
            val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            seeder.start()
            seeder.addTorrent(torrent, full(torrent))
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, 300_000) })
            engine.start()
            val session = engine.addTorrent(torrent, FileDiskIo(torrent.storage, dir.path))
            val peer = PeerEndpoint("127.0.0.1", seeder.boundListenPort)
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
        engine.close()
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
            session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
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
