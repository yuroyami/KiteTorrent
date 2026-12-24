package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.CallbackErrorAlert
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** An engine starts once, ends completely, and holds each torrent once. */
class EngineLifecycleTest {
    private val data = ScriptedPeer.data(100_000)
    private val torrent = testTorrent(data)

    /** Counts what is done to it, and complains about anything that comes after its end. */
    private class SpyDisk(private val inner: DiskIo) : DiskIo by inner {
        constructor(torrent: TorrentInfo) : this(InMemoryDiskIo(torrent.storage))

        val uses = AtomicInteger()
        val closes = AtomicInteger()
        val late = AtomicInteger()

        /** Writes wait for this. */
        @Volatile
        var gate: CompletableDeferred<Unit>? = null
        val writing = CompletableDeferred<Unit>()

        private fun used() {
            uses.incrementAndGet()
            if (closes.get() > 0) late.incrementAndGet()
        }

        override suspend fun read(piece: Int, offset: Int, length: Int) = used().let { inner.read(piece, offset, length) }
        override suspend fun hashPiece(piece: Int) = used().let { inner.hashPiece(piece) }
        override suspend fun checkExistingFiles() = used().let { inner.checkExistingFiles() }
        override suspend fun flush() = used().let { inner.flush() }
        override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
            used()
            writing.complete(Unit)
            gate?.await()
            inner.write(piece, offset, data)
            if (closes.get() > 0) late.incrementAndGet()
        }

        override suspend fun close() {
            closes.incrementAndGet()
            inner.close()
        }
    }

    private fun canBind(port: Int) = runCatching { ServerSocket(port, 1).close() }.isSuccess

    /** Close [engine], and check that nothing of it is left. */
    private suspend fun closesCompletely(engine: KiteTorrentEngine, scope: CoroutineScope, vararg disks: SpyDisk) {
        val port = engine.boundListenPort
        withTimeout(20_000) { engine.close() }
        assertEquals(0, scope.coroutineContext.job.children.count(), "jobs that are still alive")
        assertTrue(canBind(port), "the listen port is still in use")
        assertTrue(engine.torrents().isEmpty())
        for (disk in disks) assertEquals(1, disk.closes.get(), "closes of the disk")
        engine.popAlerts()
        delay(100)
        assertTrue(engine.popAlerts().isEmpty(), "it still reports things")
        for (disk in disks) assertEquals(0, disk.late.get(), "uses of the disk after its end")
        engine.close() // a second time does nothing
    }

    @Test
    fun closingWhileConnectionsAreBeingAccepted() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings())
        engine.start()
        val disk = SpyDisk(torrent)
        engine.addTorrent(torrent, disk)
        val sockets = List(5) { Socket("127.0.0.1", engine.boundListenPort) }
        until("the connections") { engine.inboundGate.size == 5 }
        closesCompletely(engine, scope, disk)
        sockets.forEach { assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1)); it.close() }
        assertEquals(0, engine.inboundGate.size)
    }

    @Test
    fun closingDuringADhtRequestAndATrackerWait() = engineTest { scope ->
        val hang = CountDownLatch(1)
        UdpSink().use { silent ->
            HttpOrigin { hang.await(); null }.use { tracker ->
                val engine = KiteTorrentEngine(
                    scope, listenPort = 0, enableDht = true,
                    settings = localSettings { setInt(IntSetting.STOP_TRACKER_TIMEOUT, 1) },
                )
                engine.start()
                val slow = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
                val disk = SpyDisk(slow)
                val adding = scope.launch { runCatching { engine.addTorrent(slow, disk) } }
                val asking = scope.launch { engine.bootstrapDht(listOf("127.0.0.1" to silent.port)) }
                until("both requests") { silent.received.isNotEmpty() && tracker.requests.isNotEmpty() }
                asking.cancelAndJoin()
                val closing = scope.async { engine.close() }
                assertNotNull(withTimeout(20_000) { closing.await() }, "the state of the DHT")
                withTimeout(5_000) { adding.join() } // whoever waits for it gets to know
                closesCompletely(engine, scope, disk)
                hang.countDown()
            }
        }
    }

    @Test
    fun closingDuringTheSearchForAGateway() = engineTest { scope ->
        UdpSink(port = 5351).use { gateway ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings(), gateway = "127.0.0.1")
            engine.start()
            until("a question to the gateway") { gateway.received.isNotEmpty() }
            closesCompletely(engine, scope)
        }
    }

    @Test
    fun aMappingThatWasAskedForIsTakenBackAlthoughNobodyAnswered() = engineTest { scope ->
        fun isDelete(it: ByteArray) = it.size == 12 && it.copyOfRange(6, 12).all { b -> b == 0.toByte() }
        // The gateway tells us our address, and is slow to say that it has mapped the port.
        UdpSink(port = 5351) { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4) else null
        }.use { gateway ->
            repeat(3) {
                val before = gateway.received.size
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings(), gateway = "127.0.0.1")
                engine.start()
                until("the request for a mapping") { gateway.received.drop(before).any { it.data.size == 12 } }
                val port = engine.boundListenPort
                closesCompletely(engine, scope)
                delay(100)
                val asks = gateway.received.drop(before).map { it.data }.filter { it.size == 12 }
                assertTrue(isDelete(asks.last()), "the last word is to forget it")
                assertTrue(asks.all { ((it[4].toInt() and 255) shl 8 or (it[5].toInt() and 255)) == port })
            }
        }
    }

    @Test
    fun closingDuringAWriteLetsItFinish() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        val full = InMemoryDiskIo(torrent.storage)
        for (p in 0 until torrent.numPieces) {
            val at = p * torrent.pieceLength
            full.write(p, 0, data.copyOfRange(at, at + torrent.storage.pieceSize(p)))
        }
        seeder.addTorrent(torrent, full)

        val own = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        val engine = KiteTorrentEngine(own, listenPort = 0, settings = localSettings())
        engine.start()
        val disk = SpyDisk(torrent).apply { gate = CompletableDeferred() }
        val session = engine.addTorrent(torrent, disk)
        session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
        withTimeout(15_000) { disk.writing.await() }
        val closing = scope.launch { engine.close() }
        delay(200)
        assertTrue(closing.isActive, "it has to wait for the write")
        disk.gate!!.complete(Unit)
        withTimeout(20_000) { closing.join() }
        closesCompletely(engine, own, disk)
        seeder.close()
    }

    @Test
    fun closingWithAlertsNobodyHasTaken() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val disk = SpyDisk(torrent)
        engine.addTorrent(torrent, disk)
        val one = CallbackErrorAlert(torrent.name, "test", "nothing")
        repeat(KiteTorrentEngine.ALERT_QUEUE_SIZE + 10) { engine.postAlert(one) }
        assertEquals(10, engine.droppedAlerts)
        assertEquals(1, scope.coroutineContext.job.children.count(), "an alert is not a job")
        closesCompletely(engine, scope, disk)
    }

    @Test
    fun aScopeThatEndsTakesEverythingWithIt() = engineTest { scope ->
        val own = CoroutineScope(scope.coroutineContext + Job())
        val engine = KiteTorrentEngine(own, listenPort = 0, enableDht = true, enableUtp = true, settings = localSettings())
        engine.start()
        val disk = SpyDisk(torrent)
        val session = engine.addTorrent(torrent, disk)
        val port = engine.boundListenPort
        own.cancel()
        withTimeout(10_000) { own.coroutineContext.job.join() }
        assertTrue(canBind(port))
        assertEquals(1, disk.closes.get())
        assertEquals(TorrentState.CLOSED, session.state)
        assertFailsWith<IllegalStateException> { engine.start() }
        assertFailsWith<IllegalStateException> { session.resume() }
        withTimeout(5_000) { engine.close() }
    }

    @Test
    fun startingTwiceIsStartingOnce() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, enableUtp = true, settings = localSettings())
        coroutineScope { repeat(8) { launch { engine.start() } } }
        val port = engine.boundListenPort
        engine.start()
        assertEquals(port, engine.boundListenPort)
        Socket("127.0.0.1", port).close()
        closesCompletely(engine, scope)
        assertFailsWith<IllegalStateException> { engine.start() }
    }

    @Test
    fun aFailedStartCanBeTriedAgain() = engineTest { scope ->
        val taken = ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))
        val engine = KiteTorrentEngine(scope, listenPort = taken.localPort, enableDht = true, enableUtp = true, settings = localSettings())
        val before = scope.coroutineContext.job.children.single().children.count()
        assertFailsWith<Exception> { engine.start() }
        assertEquals(before, scope.coroutineContext.job.children.single().children.count(), "jobs of the failed start")
        assertFailsWith<IllegalStateException> { engine.addTorrent(torrent, SpyDisk(torrent)) }
        taken.close()
        engine.start()
        assertEquals(taken.localPort, engine.boundListenPort)
        closesCompletely(engine, scope)
    }

    @Test
    fun aTorrentIsThereOnce() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        val disks = List(6) { SpyDisk(torrent) }
        assertFailsWith<IllegalStateException> { engine.addTorrent(torrent, disks[0]) }
        engine.start()
        val results = disks.map { scope.async { runCatching { engine.addTorrent(torrent, it) } } }.awaitAll()
        val session = results.single { it.isSuccess }.getOrThrow()
        for (failed in results.filter { it.isFailure }) {
            assertEquals(LibtorrentError.DUPLICATE_TORRENT, assertFailsWith<TorrentException> { failed.getOrThrow() }.error)
        }
        assertSame(session, engine.torrents().single())
        assertEquals(1, disks.count { it.uses.get() > 0 }, "the disks of the others are not ours")
        assertTrue(disks.all { it.closes.get() == 0 })
        // once it is gone it may come back
        session.close()
        until("its removal") { engine.torrents().isEmpty() }
        val again = SpyDisk(torrent)
        engine.addTorrent(torrent, again)
        closesCompletely(engine, scope, again)
        assertFailsWith<IllegalStateException> { engine.addTorrent(torrent, SpyDisk(torrent)) }
    }

    @Test
    fun aCancelledAddLeavesNothing() = engineTest { scope ->
        val hang = CountDownLatch(1)
        HttpOrigin { if ("event=stopped" !in it.target) hang.await(); HttpOrigin.announce() }.use { tracker ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.STOP_TRACKER_TIMEOUT, 1) })
            engine.start()
            val slow = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
            val disk = SpyDisk(slow)
            val adding = scope.launch { engine.addTorrent(slow, disk) }
            until("the announce") { tracker.requests.isNotEmpty() }
            withTimeout(10_000) { adding.cancelAndJoin() }
            assertTrue(engine.torrents().isEmpty())
            closesCompletely(engine, scope, disk)
            hang.countDown()
        }
    }

    // --- the queue ----------------------------------------------------------------

    @Test
    fun aQueuedTorrentTouchesNothing() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            UdpSink.dhtNode().use { node ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings())
                engine.activeLimit = 0
                engine.start()
                engine.bootstrapDht(listOf("127.0.0.1" to node.port))
                val torrents = List(4) { n ->
                    testTorrent(ScriptedPeer.data(40_000 + n), listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
                }
                val disks = torrents.map { SpyDisk(it) }
                val sessions = torrents.indices.map { scope.async { engine.addTorrent(torrents[it], disks[it]) } }.awaitAll()
                delay(300)
                assertTrue(sessions.all { it.state == TorrentState.PAUSED })
                assertEquals(0, tracker.requests.size)
                assertTrue(disks.all { it.uses.get() == 0 })
                fun looked() = node.received.count { "9:info_hash" in String(it.data, Charsets.ISO_8859_1) }
                assertEquals(0, looked())

                engine.activeLimit = 1
                until("the first one") { sessions.count { it.isActive } == 1 && tracker.requests.isNotEmpty() && looked() > 0 }
                delay(200)
                val first = sessions.single { it.isActive }
                assertSame(engine.torrents().first(), first, "the oldest one comes first")
                assertEquals(1, disks.count { it.uses.get() > 0 })

                // the user pauses it, and the next one comes
                first.pause()
                until("the second one") { engine.torrents()[1].isActive }
                engine.activeLimit = -1
                until("all but the one the user has paused") { sessions.count { it.isActive } == 3 }
                assertEquals(TorrentState.PAUSED, first.state)
                closesCompletely(engine, scope, *disks.toTypedArray())
            }
        }
    }

    // --- one torrent --------------------------------------------------------------

    /** A peer that lets us get to one stage of the connection, and no further. */
    private fun stuckPeer(server: ServerSocket, scope: CoroutineScope, answer: (Socket) -> Unit = {}): List<Socket> {
        val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        kotlin.concurrent.thread(isDaemon = true) {
            while (true) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                sockets += socket
                runCatching { answer(socket) }
            }
        }
        return sockets
    }

    @Test
    fun pausingAndClosingEndConnectionsAtAnyStage() = engineTest { scope ->
        val bytes = ByteArray(200) { it.toByte() }
        val stages = mapOf<String, Pair<Int, (Socket) -> Unit>>(
            "encryption" to (EncPolicy.PE_FORCED to { _ -> }),
            "half of the encryption" to (EncPolicy.PE_FORCED to { s -> s.getOutputStream().write(bytes, 0, 50) }),
            "the handshake" to (EncPolicy.PE_DISABLED to { _ -> }),
        )
        for ((stage, how) in stages) for (close in listOf(false, true)) {
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
                val sockets = stuckPeer(server, scope, how.second)
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.OUT_ENC_POLICY, how.first) })
                engine.start()
                val session = engine.addTorrent(torrent, SpyDisk(torrent))
                session.connect(listOf(PeerEndpoint("127.0.0.1", server.localPort)))
                // and one that has not finished its own handshake with us
                val inbound = object : io.github.yuroyami.kitetorrent.session.peer.ByteStream by FakeDuplex(waitForMore = true) {
                    override suspend fun write(bytes: ByteArray) = kotlinx.coroutines.awaitCancellation()
                }
                var closed = false
                val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(3), Handshake.defaultReserved())
                val accepting = scope.launch { session.acceptInbound(inbound, { closed = true }, hello) }
                until(stage) { sockets.isNotEmpty() }
                delay(50)
                withTimeout(5_000) { if (close) session.close() else session.pause() }
                withTimeout(5_000) { accepting.join() }
                assertTrue(closed, stage)
                assertEquals(0, session.numPeers(), stage)
                for (socket in sockets) {
                    socket.soTimeout = 5_000
                    runCatching { while (socket.getInputStream().read() >= 0) Unit }
                        .onFailure { assertTrue(it !is java.net.SocketTimeoutException, "still connected at $stage") }
                }
                delay(100)
                assertEquals(1, sockets.size, "it dials on after $stage")
                engine.close()
                assertEquals(0, scope.coroutineContext.job.children.count(), stage)
            }
        }
    }

    @Test
    fun pausingEndsAConnectionAttemptThatHangs() = engineTest { scope ->
        // A listener whose queue is full leaves everyone else without an answer.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { full ->
            val filling = List(4) {
                java.nio.channels.SocketChannel.open().apply { configureBlocking(false); connect(full.localSocketAddress) }
            }
            delay(100)
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, SpyDisk(torrent))
            session.connect(listOf(PeerEndpoint("127.0.0.1", full.localPort)))
            delay(200)
            withTimeout(5_000) { session.pause() }
            assertEquals(0, session.numPeers())
            withTimeout(5_000) { engine.close() }
            assertEquals(0, scope.coroutineContext.job.children.count())
            filling.forEach { it.close() }
        }
    }

    @Test
    fun theConnectionsLimitCountsAllTorrentsAndFollowsTheSetting() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.CONNECTIONS_LIMIT, 3) })
        engine.start()
        val torrents = List(2) { testTorrent(ScriptedPeer.data(40_000 + it)) }
        val sessions = torrents.map { engine.addTorrent(it, SpyDisk(it)) }
        val peers = ArrayList<FakeDuplex>()
        fun join(count: Int) = repeat(count) {
            val n = peers.size
            val duplex = FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.${n + 1}:1").also(peers::add)
            val session = sessions[n % 2]
            val hello = Handshake.of(session.torrent.wireInfoHash(), ScriptedPeer.peerId(n + 1), Handshake.defaultReserved())
            scope.launch { session.acceptInbound(duplex, { duplex.end() }, hello) }
        }
        suspend fun total() = sessions.sumOf { it.numPeers() }
        join(6)
        until("three peers") { total() == 3 }
        delay(100)
        assertEquals(3, total())

        engine.setConnectionsLimit(5)
        join(4)
        until("five peers") { total() == 5 }
        delay(100)
        assertEquals(5, total())

        // nobody is thrown out, but nobody gets in either until there is room again
        engine.setConnectionsLimit(2)
        join(2)
        delay(100)
        assertEquals(5, total())
        peers.forEach { it.end() }
        until("all to leave") { total() == 0 }
        join(4)
        until("two peers") { total() == 2 }
        delay(100)
        assertEquals(2, total())
        engine.close()
    }

    @Test
    fun theStateOfTheDhtIsWhatCloseReturns() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings())
            engine.start()
            engine.bootstrapDht(listOf("127.0.0.1" to node.port))
            val state = assertNotNull(engine.close())
            assertContentEquals(state, engine.close())
        }
    }
}
