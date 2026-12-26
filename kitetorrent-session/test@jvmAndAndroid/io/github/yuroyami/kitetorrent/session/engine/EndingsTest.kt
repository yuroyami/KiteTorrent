package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.generatePeerId
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What has to end does end, and what has to go on does. */
class EndingsTest {
    private val data = ScriptedPeer.data(400_000)
    private val torrent = testTorrent(data)

    private suspend fun complete() = InMemoryDiskIo(torrent.storage).also { disk ->
        for (p in 0 until torrent.numPieces) {
            val at = p * torrent.pieceLength
            disk.write(p, 0, data.copyOfRange(at, at + torrent.storage.pieceSize(p)))
        }
    }

    private fun hello(n: Int) = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(n), Handshake.defaultReserved()).encode()

    private fun anonymousOver(port: Int) = SettingsPack().apply { proxy(port); setBool(BoolSetting.ANONYMOUS_MODE, true) }

    private fun SettingsPack.proxy(port: Int) {
        setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
        setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
        setInt(IntSetting.PROXY_PORT, port)
    }

    /** Read [this] to its end. Fails if there is none within [limitMs]. */
    private suspend fun Socket.awaitEnd(limitMs: Int = 3_000) = withContext(Dispatchers.IO) {
        soTimeout = limitMs
        val buffer = ByteArray(65536)
        try {
            while (getInputStream().read(buffer) >= 0) { /* what was on its way */ }
        } catch (e: java.net.SocketTimeoutException) {
            throw AssertionError("it is still open", e)
        } catch (_: IOException) {
            // reset
        }
    }

    /** A proxy that takes connections and never says a word. */
    private fun silentProxy() = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    private suspend fun KiteTorrentEngine.closesFast() = assertNotNull(withTimeoutOrNull(4_000) { close(); true }, "closing takes too long")

    @Test
    fun aPeerThatCalledUsCanBeThrownOut() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, complete())
        Socket("127.0.0.1", engine.boundListenPort).use { socket ->
            socket.getOutputStream().write(hello(3))
            until("the peer") { session.numPeers() == 1 }
            socket.getOutputStream().write(PeerMessage.Request(9999, 0, 16384).encode())
            socket.awaitEnd()
            until("its place") { session.numPeers() == 0 && engine.numConnections() == 0 }
        }
        engine.close()
    }

    @Test
    fun aConnectionFromBeforeDoesNotSurviveTheSwitchToAnonymity() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, complete())
            Socket("127.0.0.1", engine.boundListenPort).use { socket ->
                until("the connection") { engine.inboundGate.size == 1 }
                engine.applySettings(anonymousOver(proxy.port))
                assertEquals(0, engine.inboundGate.size)
                runCatching { socket.getOutputStream().write(hello(3)) }
                socket.awaitEnd()
                assertEquals(0, session.numPeers())
            }
            engine.close()
        }
    }

    @Test
    fun peersAreGoneBeforeTheProxyIsEvenAsked() = engineTest { scope ->
        silentProxy().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, complete())
            Socket("127.0.0.1", engine.boundListenPort).use { socket ->
                socket.getOutputStream().write(hello(3))
                until("the peer") { session.numPeers() == 1 }
                val switching = scope.launch { engine.applySettings(anonymousOver(proxy.localPort)) }
                socket.awaitEnd()
                assertTrue(switching.isActive, "the proxy has not answered yet")
                // closing does not wait for it either
                engine.closesFast()
                switching.join()
            }
        }
    }

    @Test
    fun metadataIsNotFetchedDirectlyAfterTheSwitch() = engineTest { scope ->
        silentPeer { peer, calls ->
            FakeSocks5(mapOf("127.0.0.1:${peer.localPort}" to peer.localPort)).use { proxy ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                engine.start()
                val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}")
                val adding = scope.async {
                    engine.addMagnet(magnet, listOf(HostPort("127.0.0.1", peer.localPort))) { InMemoryDiskIo(it.storage) }
                }
                until("the call") { calls.size == 1 }
                engine.applySettings(anonymousOver(proxy.port))
                calls.first().awaitEnd()
                until("a call through the proxy") { calls.size == 2 }
                assertTrue(proxy.connects.isNotEmpty())
                adding.cancel()
                engine.close()
            }
        }
    }

    /** A peer that takes calls, and lists them, and does not answer. */
    private suspend fun silentPeer(block: suspend (ServerSocket, List<Socket>) -> Unit) {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        silentProxy().use { server ->
            kotlin.concurrent.thread(isDaemon = true) { runCatching { while (true) calls += server.accept() } }
            try {
                block(server, calls)
            } finally {
                calls.forEach { it.close() }
            }
        }
    }

    @Test
    fun noTorrentKeepsTheOldIdHoweverItIsAdded() = engineTest { scope ->
        val ours = generatePeerId().toByteArray().take(3)
        repeat(20) {
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val adding = List(20) { n ->
                scope.async { testTorrent(ScriptedPeer.data(1000 + n)).let { engine.addTorrent(it, InMemoryDiskIo(it.storage)) } }
            }
            engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, true) })
            for (session in adding.awaitAll()) assertTrue(session.peerId.toByteArray().take(3) != ours)
            engine.close()
        }
    }

    @Test
    fun aPauseDoesNotLoseThePeers() = engineTest { scope ->
        val seeder = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        seeder.start()
        seeder.addTorrent(torrent, complete())
        val at = listOf(HostPort("127.0.0.1", seeder.boundListenPort))
        for (moment in 0..5) {
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            session.connect(at)
            when (moment) {
                0 -> {}
                5 -> until("the peer") { session.numPeers() == 1 || session.isSeeding() }
                else -> delay(moment.toLong())
            }
            if (moment % 2 == 0) {
                session.pause()
                session.resume()
            } else {
                session.recheck()
            }
            until("the download, interrupted at $moment") { session.isSeeding() }
            engine.close()
        }
        seeder.close()
    }

    @Test
    @Proves(IntSetting.MAX_FAILCOUNT, IntSetting.MIN_RECONNECT_TIME)
    fun aPeerThatHangsUpIsCalledAgainButNotForever() = engineTest { scope ->
        silentPeer { peer, calls ->
            val hangUp = scope.launch { while (true) { calls.forEach { it.close() }; delay(5) } }
            val engine = KiteTorrentEngine(
                scope, listenPort = 0, settings = localSettings { setInt(IntSetting.MIN_RECONNECT_TIME, 1); setInt(IntSetting.MAX_FAILCOUNT, 2) },
            )
            engine.start()
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val at = listOf(HostPort("127.0.0.1", peer.localPort))
            session.connect(at)
            until("three calls") { calls.size == 3 }
            delay(2_500)
            assertEquals(3, calls.size)
            session.connect(at) // the application may ask for it again
            until("one more") { calls.size > 3 }
            hangUp.cancel()
            engine.close()
        }
    }

    /** Its first look at the files takes until [gate] opens. */
    private class GatedDisk(private val inner: DiskIo) : DiskIo by inner {
        val gate = CompletableDeferred<Unit>()
        val flushes = AtomicInteger()
        override suspend fun checkExistingFiles(): BooleanArray {
            gate.await()
            return inner.checkExistingFiles()
        }

        override suspend fun flush() {
            flushes.incrementAndGet()
            inner.flush()
        }
    }

    @Test
    fun whoeverStopsWaitingForAResumeDoesNotStopIt() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val disk = GatedDisk(complete())
        val adding = scope.async { engine.addTorrent(torrent, disk) }
        until("the torrent") { engine.torrents().isNotEmpty() }
        val session = engine.torrents().single()
        // Nobody gets in before we know what we have.
        Socket("127.0.0.1", engine.boundListenPort).use { socket ->
            socket.getOutputStream().write(hello(3))
            socket.awaitEnd()
        }
        session.pause()
        assertEquals(1, disk.flushes.get())
        adding.await()
        assertNull(withTimeoutOrNull(100) { session.resume() })
        disk.gate.complete(Unit)
        until("the end of the check") { session.state == TorrentState.SEEDING }
        engine.close()
    }

    @Test
    fun aCancelledStartLeavesNothing() = engineTest { scope ->
        silentProxy().use { proxy ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableUtp = true, settings = localSettings { proxy(proxy.localPort) })
            fun jobs(of: kotlinx.coroutines.Job): Int = of.children.sumOf { 1 + jobs(it) }
            val before = jobs(scope.coroutineContext.job)
            assertNull(withTimeoutOrNull(300) { engine.start() })
            until("the end of everything") { jobs(scope.coroutineContext.job) <= before }
            // and closing does not wait for a proxy either
            val starting = scope.launch { runCatching { engine.start() } }
            delay(300)
            engine.closesFast()
            starting.join()
        }
    }

    @Test
    fun aPausedTorrentStaysOutOfTheQueue() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val paused = engine.addTorrent(torrent, complete())
        paused.pause()
        val other = testTorrent(ScriptedPeer.data(1000))
        val running = engine.addTorrent(other, InMemoryDiskIo(other.storage))
        val states = java.util.concurrent.CopyOnWriteArrayList<TorrentState>()
        val watch = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            running.events.collect { if (it is TorrentEvent.StateChanged) states += it.state }
        }
        engine.activeLimit = 1
        paused.recheck(full = true)
        delay(300)
        assertEquals(emptyList(), states.toList(), "a check does not take the place of a running torrent")
        assertEquals(TorrentState.PAUSED, paused.state)
        watch.cancel()
        // a free place is not for a torrent that the application has paused
        running.close()
        delay(300)
        assertEquals(TorrentState.PAUSED, paused.state)
        engine.close()
    }

    @Test
    fun aTorrentAddedWhileAnotherOnePausesGetsItsPlace() = engineTest { scope ->
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        engine.activeLimit = 1
        repeat(100) { n ->
            val (one, two) = List(2) { testTorrent(ScriptedPeer.data(1000 + 2 * n + it)) }
            val first = engine.addTorrent(one, InMemoryDiskIo(one.storage))
            until("the first") { first.state == TorrentState.DOWNLOADING }
            val pausing = scope.launch { first.pause() }
            val second = engine.addTorrent(two, InMemoryDiskIo(two.storage))
            pausing.join()
            until("the second") { second.state == TorrentState.DOWNLOADING }
            first.close()
            second.close()
        }
        engine.close()
    }

    @Test
    fun cancellingDuringASearchThrowsNothing() = engineTest { _ ->
        val thrown = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        repeat(50) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> thrown += e })
            val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, settings = localSettings())
            engine.start()
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            engine.cancel()
            scope.coroutineContext.job.children.toList().forEach { it.join() }
        }
        assertEquals(emptyList(), thrown.toList())
    }

    @Test
    fun aNewIdentityHasANewKeyAndStartsAnew() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            FakeSocks5(mapOf("127.0.0.1:${tracker.port}" to tracker.port)).use { proxy ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                engine.start()
                val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
                engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                engine.applySettings(anonymousOver(proxy.port))
                until("the second start") { tracker.requests.count { it.query("event") == "started" } == 2 }
                val (first, second) = tracker.requests.filter { it.query("event") == "started" }
                assertTrue(first.query("key") != second.query("key"))
                assertTrue(first.query("peer_id") != second.query("peer_id"))
                engine.close()
            }
        }
    }

    @Test
    fun aNetworkOfIpv6AddressesIsOneHostAtTheGate() {
        val gate = InboundGate(limit = 64, limitPerHost = 8)
        val tickets = (1..20).mapNotNull { gate.enter("2001:db8:1:2::$it") }
        assertEquals(8, tickets.size)
        assertNotNull(gate.enter("2001:db8:1:3::1"))
        tickets.forEach { it.leave() }
        assertEquals(1, gate.size)
    }
}
