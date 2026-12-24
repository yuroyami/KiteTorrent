package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Pauses, checks and new settings that come at a bad moment. */
class SwitchesTest {
    private val data = ScriptedPeer.data(400_000)
    private val torrent = testTorrent(data)

    private suspend fun complete(torrent: TorrentInfo = this.torrent, data: ByteArray = this.data) = InMemoryDiskIo(torrent.storage).also { disk ->
        for (p in 0 until torrent.numPieces) {
            val at = p * torrent.pieceLength
            disk.write(p, 0, data.copyOfRange(at, at + torrent.storage.pieceSize(p)))
        }
    }

    private fun anonymousOver(port: Int) = SettingsPack().apply {
        setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
        setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
        setInt(IntSetting.PROXY_PORT, port)
        setBool(BoolSetting.ANONYMOUS_MODE, true)
    }

    private fun openAgain() = SettingsPack().apply {
        setInt(IntSetting.PROXY_TYPE, ProxyType.NONE)
        setBool(BoolSetting.ANONYMOUS_MODE, false)
    }

    // --- what others see of a switch -------------------------------------------------------------

    /** Passes datagrams on between one client and [target], and notes the connection ids of uTP. */
    private class Relay(private val target: Int) : AutoCloseable {
        private val local = InetAddress.getLoopbackAddress()
        private val front = DatagramSocket(0, local)
        private val back = DatagramSocket(0, local)
        val ids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val port get() = front.localPort

        @Volatile
        private var client: SocketAddress? = null

        init {
            pass(front) { packet ->
                client = packet.socketAddress
                ids += idOf(packet.data)
                back.send(DatagramPacket(packet.data, packet.length, local, target))
            }
            pass(back) { packet -> front.send(DatagramPacket(packet.data, packet.length, client)) }
        }

        private fun pass(from: DatagramSocket, block: (DatagramPacket) -> Unit) = thread(isDaemon = true) {
            runCatching { while (true) block(DatagramPacket(ByteArray(4096), 4096).also(from::receive)) }
        }

        override fun close() {
            front.close()
            back.close()
        }
    }

    @Test
    fun noOldStreamGoesOnThroughTheProxy() = engineTest { scope ->
        val data = ScriptedPeer.data(20_000_000)
        val torrent = testTorrent(data)
        val seeder = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, complete(torrent, data))
        for (paused in listOf(false, true)) {
            Relay(seeder.boundListenPort).use { relay -> UdpSink().use { sink ->
                FakeSocks5(mapOf("127.0.0.1:${relay.port}" to sink.port)).use { proxy ->
                    val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings())
                    engine.start()
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    session.connect(listOf(PeerEndpoint("127.0.0.1", relay.port)))
                    until("the download") { session.numHave() > 3 }
                    if (paused) session.pause()
                    val before = relay.ids.toSet()
                    engine.applySettings(anonymousOver(proxy.port))
                    delay(2_500) // a lost packet is sent again after one second at most
                    val old = sink.received.map { idOf(it.data) }.filter { it in before }
                    assertEquals(emptyList(), old, "paused before: $paused")
                    engine.close()
                }
            } }
        }
        seeder.close()
    }

    @Test
    fun theDhtDoesNotRecogniseUsBehindTheProxy() = engineTest { scope ->
        UdpSink.dhtNode().use { node -> FakeSocks5(mapOf("127.0.0.1:${node.port}" to node.port)).use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings())
            engine.start()
            fun ids(from: Int) = node.received.drop(from).mapNotNull { packet ->
                runCatching { Bdecode.decodeExact(packet.data).node.dictFindDict("a").dictFindStringBytes("id")!!.toList() }.getOrNull()
            }.toSet()
            engine.bootstrapDht(listOf("127.0.0.1" to node.port))
            until("a query") { ids(0).isNotEmpty() }
            engine.applySettings(anonymousOver(proxy.port))
            val direct = node.received.size
            engine.bootstrapDht(listOf("127.0.0.1" to node.port))
            until("a query through the proxy") { ids(direct).isNotEmpty() }
            assertEquals(emptySet(), ids(direct) intersect ids(0).minus(ids(direct)))
            assertEquals(2, ids(0).size)
            engine.close()
        } }
    }

    @Test
    fun aTakenPortIsTriedAgain() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            // Not one that the system gives out by itself. Some connection could have it before we do.
            val port = (20_000..32_000).shuffled().first { runCatching { ServerSocket(it).close() }.isSuccess }
            val engine = KiteTorrentEngine(scope, listenPort = port, settings = localSettings())
            engine.start()
            engine.applySettings(anonymousOver(proxy.port))
            val other = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress("0.0.0.0", port)) }
            val change = openAgain().apply { setInt(IntSetting.UPLOAD_RATE_LIMIT, 12_345) }
            assertTrue(runCatching { engine.applySettings(change) }.isFailure)
            assertEquals(12_345, engine.rateLimiter.uploadLimit())
            other.close()
            engine.applySettings(SettingsPack())
            Socket("127.0.0.1", port).close()
            engine.close()
        }
    }

    @Test
    fun aRateLimitDoesNotUndoTheProxy() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        repeat(1_500) { round ->
            coroutineScope {
                launch(Dispatchers.Default) {
                    engine.applySettings(anonymousOver(1_000 + round).apply { clear(BoolSetting.ANONYMOUS_MODE) })
                }
                launch(Dispatchers.Default) { repeat(20) { engine.setUploadRateLimit(1_000 + it) } }
            }
            assertEquals(ProxyType.SOCKS5, engine.settings.getInt(IntSetting.PROXY_TYPE))
            assertEquals(1_000 + round, engine.settings.getInt(IntSetting.PROXY_PORT))
            engine.applySettings(openAgain())
        }
        engine.close()
    }

    // --- peers -----------------------------------------------------------------------------------

    @Test
    fun aPauseRightAfterConnectLosesNobody() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, complete())
        val peers = listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort))
        suspend fun download(on: CoroutineDispatcher, stop: suspend (TorrentSession) -> Unit) = withContext(on) {
            val own = CoroutineScope(SupervisorJob() + on)
            val engine = KiteTorrentEngine(own, listenPort = 0, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            delay(100) // by now the dispatcher waits for somebody to call
            session.connect(peers)
            stop(session)
            until("the download") { session.isSeeding() }
            engine.close()
            own.cancel()
        }
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { single ->
            // not more at once than the seeder lets in from one address
            for (on in listOf(single, Dispatchers.IO)) coroutineScope {
                repeat(4) {
                    launch { download(on) { it.pause(); it.resume() } }
                    launch { download(on) { it.recheck() } }
                }
            }
        }
        seeder.close()
    }

    @Test
    fun aSilentPeerIsGivenUp() = engineTest { scope ->
        val calls = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) { runCatching { while (true) { server.accept(); calls.incrementAndGet() } } }
            val settings = localSettings {
                setInt(IntSetting.MIN_RECONNECT_TIME, 1)
                setInt(IntSetting.MAX_FAILCOUNT, 1)
                setInt(IntSetting.HANDSHAKE_TIMEOUT, 1)
            }
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings)
            engine.start()
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(listOf(PeerEndpoint("127.0.0.1", server.localPort)))
            until("the second call") { calls.get() == 2 }
            delay(5_000)
            assertEquals(2, calls.get())
            engine.close()
        }
    }

    @Test
    fun whoWantsMoreLaterCallsItsPeersAgain() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        val seeding = seeder.addTorrent(torrent, complete())
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.MIN_RECONNECT_TIME, 1) })
        engine.start()
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        for (p in 5 until torrent.numPieces) session.setPiecePriority(p, 0)
        session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
        until("the first pieces") { session.isFinished() }
        seeding.pause()
        delay(3_000) // it is not called again meanwhile
        seeding.resume()
        for (p in 5 until torrent.numPieces) session.setPiecePriority(p, 4)
        until("the rest") { session.isSeeding() }
        engine.close()
        seeder.close()
    }

    // --- checks and pauses -----------------------------------------------------------------------

    @Test
    fun aRecheckGoesOnWhenNobodyWaitsForIt() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val callback = CountDownLatch(1)
        session.onStateChanged = { callback.await() }
        val other = scope.launch { session.setFilePriority(0, 0) } // now there is nothing to do any more
        until("the callback") { session.state == TorrentState.FINISHED }
        val recheck = scope.launch { session.recheck() }
        delay(100)
        recheck.cancel()
        callback.countDown()
        other.join()
        until("the end of the check") { session.state == TorrentState.FINISHED && session.isActive }
        session.setFilePriority(0, 4)
        assertEquals(TorrentState.DOWNLOADING, session.state)
        engine.close()
    }

    @Test
    fun aPausedTorrentNeverSeemsToBeChecked() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, complete())
        repeat(1_000) { round ->
            coroutineScope {
                launch(Dispatchers.Default) { session.recheck() }
                launch(Dispatchers.Default) { repeat(round % 50) { Thread.onSpinWait() }; session.pause() }
            }
            session.pause()
            until("the pause, round $round", timeoutMs = 2_000) { session.state == TorrentState.PAUSED }
            session.resume()
        }
        engine.close()
    }

    @Test
    fun theCheckOfAPausedTorrentGoesOnAfterASwitch() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val inner = complete()
            var slow = false
            val disk = object : DiskIo by inner {
                override suspend fun hashPiece(piece: Int) = inner.hashPiece(piece).also { if (slow) delay(50) }
            }
            val session = engine.addTorrent(torrent, disk)
            session.pause()
            slow = true
            val check = scope.async { session.recheck(full = true) }
            until("the check") { session.state == TorrentState.CHECKING }
            engine.applySettings(anonymousOver(proxy.port))
            check.await()
            assertEquals(TorrentState.PAUSED, session.state)
            assertEquals(torrent.numPieces, session.saveResumeData().havePieces.count())
            engine.close()
        }
    }

    @Test
    fun aNewPortDuringAnAnnounceIsToldAfterIt() = engineTest { scope ->
        HttpOrigin { Thread.sleep(500); HttpOrigin.announce() }.use { tracker ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
            scope.launch { engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)) }
            until("the announce") { tracker.requests.size == 1 }
            engine.torrents().single().announceAgain()
            until("another one") { tracker.requests.size == 2 }
            engine.close()
        }
    }

    @Test
    fun aCheckThatHasBarelyBegunSurvivesASwitch() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, complete())
            session.pause()
            repeat(200) { round ->
                val check = scope.launch { session.recheck() }
                repeat(round * 20) { Thread.onSpinWait() }
                engine.applySettings(if (round % 2 == 0) anonymousOver(proxy.port) else openAgain())
                assertNotNull(withTimeoutOrNull(5_000) { check.join() }, "round $round")
            }
            engine.close()
        }
    }

    @Test
    fun aFullCheckIsNotForgottenForAQuickOne() = engineTest { scope ->
        val inner = complete()
        val asked = CompletableDeferred<Unit>()
        val disk = object : DiskIo by inner {
            override suspend fun checkExistingFiles() = BooleanArray(torrent.numPieces)
            override suspend fun hashPiece(piece: Int): PieceHashes {
                if (asked.complete(Unit)) awaitCancellation()
                return inner.hashPiece(piece)
            }
        }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, disk)
        val full = scope.launch { session.recheck(full = true) }
        asked.await()
        session.recheck()
        full.join()
        assertTrue(session.isSeeding())
        engine.close()
    }

    @Test
    fun aCheckBeforeTheStartIsTheOnlyOne() = engineTest { scope ->
        val network = NetworkRuntime(Dispatchers.IO)
        val inner = complete()
        val hashing = AtomicInteger()
        val atOnce = AtomicInteger()
        val disk = object : DiskIo by inner {
            override suspend fun hashPiece(piece: Int): PieceHashes {
                atOnce.accumulateAndGet(hashing.incrementAndGet(), ::maxOf)
                try {
                    delay(20)
                    return inner.hashPiece(piece)
                } finally {
                    hashing.decrementAndGet()
                }
            }
        }
        val session = TorrentSession(torrent, disk, network, scope, listenPort = 0)
        val check = scope.launch { session.recheck() }
        until("the check") { hashing.get() == 1 }
        session.start()
        check.join()
        assertEquals(1, atOnce.get())
        assertTrue(session.isSeeding())
        session.close()

        val other = TorrentSession(torrent, disk, network, scope, listenPort = 0)
        other.pause()
        val paused = scope.launch { other.recheck() }
        until("the other check") { hashing.get() == 1 }
        other.resume()
        assertNotNull(withTimeoutOrNull(5_000) { paused.join() }, "it never ends")
        other.close()
        network.close()
    }

    // --- ports, routes and calls -----------------------------------------------------------------

    @Test
    fun aClosedPortIsClosed() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            repeat(20) { round ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                engine.start()
                val port = engine.boundListenPort
                delay(50) // by now it waits for somebody to connect
                if (round % 2 == 0) engine.applySettings(anonymousOver(proxy.port)) else engine.close()
                assertFailsWith<ConnectException>("round $round") { Socket("127.0.0.1", port).close() }
                engine.close()
            }
        }
    }

    @Test
    fun theTrackersLearnThePortAfterAnonymousMode() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker -> FakeSocks5().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            repeat(5) {
                engine.applySettings(anonymousOver(proxy.port))
                engine.applySettings(openAgain())
                until("the new port") { tracker.requests.last().query("port") == engine.boundListenPort.toString() }
            }
            engine.close()
        } }
    }

    @Test
    fun peersThatCallEachOtherAtOnceStayConnected() = engineTest { scope ->
        val once = localSettings { setInt(IntSetting.MAX_FAILCOUNT, 0) }
        val engines = List(2) { KiteTorrentEngine(scope, listenPort = 0, settings = once).also { it.start() } }
        repeat(100) { round ->
            val torrent = testTorrent(data, name = "t$round")
            val seeding = engines[0].addTorrent(torrent, complete(torrent, data))
            val session = engines[1].addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            coroutineScope {
                launch { seeding.connect(listOf(PeerEndpoint("127.0.0.1", engines[1].boundListenPort))) }
                launch { session.connect(listOf(PeerEndpoint("127.0.0.1", engines[0].boundListenPort))) }
            }
            until("the download, round $round") { session.isSeeding() }
            seeding.close()
            session.close()
        }
        engines.forEach { it.close() }
    }

    @Test
    fun aNewProxyDoesNotLeaveDeadConnectionsBehind() = engineTest { scope ->
        val data = ScriptedPeer.data(4_000_000)
        val torrent = testTorrent(data)
        val seeder = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, complete(torrent, data))
        val target = "127.0.0.1:${seeder.boundListenPort}"
        FakeSocks5(mapOf(target to seeder.boundListenPort)).use { proxy ->
            val slow = localSettings { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, 400_000) }
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = slow)
            engine.start()
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
            until("the first pieces") { session.numHave() > 3 }
            engine.applySettings(anonymousOver(proxy.port).apply { clear(BoolSetting.ANONYMOUS_MODE) })
            engine.setDownloadRateLimit(0)
            until("the rest") { session.isSeeding() }
            engine.close()
        }
        seeder.close()
    }

    @Test
    fun aPeerIsCalledAgainWhenPiecesTurnOutToBeGone() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        val seeding = seeder.addTorrent(torrent, complete())
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setInt(IntSetting.MIN_RECONNECT_TIME, 1) })
        engine.start()
        val disk = InMemoryDiskIo(torrent.storage)
        val session = engine.addTorrent(torrent, disk)
        session.connect(listOf(PeerEndpoint("127.0.0.1", seeder.boundListenPort)))
        until("the download") { session.isSeeding() }
        seeding.pause()
        delay(3_000) // now it is one of those that are left alone
        seeding.resume()
        disk.write(3, 0, ByteArray(16 * 1024))
        session.recheck(full = true)
        until("the lost piece") { session.isSeeding() }
        engine.close()
        seeder.close()
    }

    private companion object {
        fun idOf(datagram: ByteArray) = ((datagram[2].toInt() and 0xff) shl 8) or (datagram[3].toInt() and 0xff)
    }
}
