package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.PortmapAlert
import io.github.yuroyami.kitetorrent.alert.PortmapErrorAlert
import io.github.yuroyami.kitetorrent.alert.PortmapTransport
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetLink
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Breaks one thing at a time, and looks at what the application is told. */
class FailureReportsTest {
    private val data = ScriptedPeer.data(40_000)

    private fun engine(scope: CoroutineScope, dht: Boolean = false, client: HttpClient? = null, change: SettingsPack.() -> Unit = {}) =
        KiteTorrentEngine(
            scope, listenPort = 0, enableDht = dht, https = client?.let { HttpsClient.borrowed(it) },
            settings = localSettings(change),
        )

    /** Fails unless exactly one thing went wrong. */
    private fun KiteTorrentEngine.onlyFailure(area: Area, kind: FailureKind): Failure {
        val all = failures.value
        assertEquals(setOf(area), all.keys, "$all")
        val record = all.getValue(area)
        assertEquals(1, record.count, "$record")
        assertEquals(kind, record.last.kind, "$record")
        saysNoSecret(record.last)
        return record.last
    }

    private fun saysNoSecret(vararg said: Any?) {
        for (it in said) assertFalse(SECRET in it.toString(), it.toString())
    }

    private suspend fun trackerFails(scope: CoroutineScope, url: String, kind: FailureKind, client: HttpClient? = null) {
        val engine = engine(scope, client = client)
        engine.start()
        val torrent = testTorrent(data, listOf(listOf(url)))
        engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val alert = engine.awaitAlert<TrackerErrorAlert>()
        assertEquals(url, alert.trackerUrl)
        saysNoSecret(alert, alert.message(), alert.errorMessage)
        engine.onlyFailure(Area.TRACKER, kind)
        assertTrue(engine.popAlerts().none { it is TrackerErrorAlert })
        engine.close()
    }

    @Test
    fun aTrackerWhoseNameDoesNotResolve() = engineTest { scope ->
        trackerFails(scope, "http://no-such-host.invalid/$SECRET/announce", FailureKind.NAME_LOOKUP)
    }

    @Test
    fun aTrackerThatIsNotThere() = engineTest { scope ->
        val free = ServerSocket(0).use { it.localPort }
        trackerFails(scope, "http://127.0.0.1:$free/$SECRET/announce", FailureKind.NETWORK)
    }

    @Test
    fun aTrackerThatRefuses() = engineTest { scope ->
        HttpOrigin { HttpOrigin.ok("d14:failure reason20:no user ${SECRET}e".encodeToByteArray()) }.use {
            trackerFails(scope, "http://127.0.0.1:${it.port}/announce?passkey=$SECRET", FailureKind.REFUSED)
        }
    }

    @Test
    fun aUdpTrackerThatRefuses() = engineTest { scope ->
        UdpSink { ask ->
            val transaction = ask.copyOfRange(12, 16)
            if (ask.size == 16) ByteArray(4) + transaction + ByteArray(8) { 1 }
            else byteArrayOf(0, 0, 0, 3) + transaction + "not registered".encodeToByteArray()
        }.use { tracker ->
            val engine = engine(scope)
            engine.start()
            val torrent = testTorrent(data, listOf(listOf("udp://127.0.0.1:${tracker.port}/announce")))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            assertEquals("not registered", engine.awaitAlert<TrackerErrorAlert>().failureReason)
            engine.onlyFailure(Area.TRACKER, FailureKind.REFUSED)
            engine.close()
        }
    }

    @Test
    fun aTrackerWithoutTls() = engineTest { scope ->
        HttpClient(CIO).use { client ->
            NotTls().use { server -> trackerFails(scope, "https://127.0.0.1:${server.port}/$SECRET/announce", FailureKind.TLS, client) }
        }
    }

    /** It answers the greeting of TLS with something else. */
    private class NotTls : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (true) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    socket.use {
                        it.getInputStream().read()
                        it.getOutputStream().write(ByteArray(64) { 'x'.code.toByte() })
                        it.shutdownOutput()
                        runCatching { it.getInputStream().readBytes() } // closing with something unread would break the connection off
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    @Test
    fun httpsWithoutAClient() = engineTest { scope ->
        trackerFails(scope, "https://127.0.0.1:1/$SECRET/announce", FailureKind.BLOCKED)
    }

    @Test
    fun aWebSeedThatIsNotThere() = engineTest { scope ->
        HttpOrigin { HttpOrigin.ok(ByteArray(0), "404 Not Found") }.use { origin ->
            val engine = engine(scope)
            engine.start()
            val torrent = testTorrent(data, webSeeds = listOf("http://127.0.0.1:${origin.port}/$SECRET/t.bin"))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val alert = engine.awaitAlert<UrlSeedAlert>()
            saysNoSecret(alert, alert.message(), alert.errorMessage)
            assertEquals("http://127.0.0.1:${origin.port}/...", engine.onlyFailure(Area.WEB_SEED, FailureKind.REFUSED).endpoint)
            engine.close()
        }
    }

    @Test
    fun aListenPortThatIsTaken() = engineTest { scope ->
        ServerSocket(0).use { taken ->
            val engine = KiteTorrentEngine(scope, listenPort = taken.localPort, settings = localSettings())
            assertFailsWith<IOException> { engine.start() }
            engine.onlyFailure(Area.LISTEN, FailureKind.NETWORK)
            assertEquals(EnginePhase.NEW, engine.status().phase)
            engine.close()
        }
    }

    @Test
    fun aProxyThatCannotCarryUdp() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            proxy.carriesUdp = false
            val engine = engine(scope, dht = true) {
                setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5_PW)
                setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
                setInt(IntSetting.PROXY_PORT, proxy.port)
                setString(StringSetting.PROXY_USERNAME, SECRET)
                setString(StringSetting.PROXY_PASSWORD, SECRET)
            }
            engine.start()
            saysNoSecret(engine.awaitAlert<UdpErrorAlert>(), engine.proxyError)
            val failure = engine.onlyFailure(Area.PROXY, FailureKind.PROXY)
            assertEquals("socks5://127.0.0.1:${proxy.port}", failure.endpoint)
            val status = engine.status()
            assertEquals(PartStatus(PartState.FAILED, failure), status.udp)
            assertEquals(PartState.FAILED, status.dht.state)
            assertEquals(Route.PROXY, status.peerRoute)
            engine.close()
        }
    }

    @Test
    fun aRouterThatDoesNotMapPorts() = engineTest { scope ->
        UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
            else ByteArray(16).also {
                it[1] = (ask[1] + 128).toByte()
                it[3] = if (ask[1].toInt() == 1) 2 else 0 // UDP is not authorized
                ask.copyInto(it, 8, 4, 6)
                it[10] = 27; it[11] = 1
                it[14] = 14
            }
        }.use {
            val settings = localSettings { setInt(IntSetting.ALERT_MASK, AlertCategory.all) }
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings, gateway = "127.0.0.1")
            engine.natPmpPort = it.port
            engine.start()
            val told = ArrayList<Alert>()
            until("both") { told += engine.popAlerts(); told.any { it is PortmapErrorAlert } }
            assertEquals(PortmapAlert(PortmapTransport.NATPMP, 27 * 256 + 1, isTcp = true), told.filterIsInstance<PortmapAlert>().single())
            val failure = engine.onlyFailure(Area.PORT_MAPPING, FailureKind.REFUSED)
            assertTrue("UDP" in failure.message, failure.message)
            assertEquals(failure.message, told.filterIsInstance<PortmapErrorAlert>().single().errorMessage)
            until("the status") { engine.status().natPmp == PartStatus(PartState.FAILED, failure) }
            engine.close()
        }
    }

    @Test
    fun aDhtWithoutNodes() = engineTest { scope ->
        val engine = engine(scope, dht = true)
        engine.start()
        assertEquals(PartState.WAITING, engine.status().dht.state)
        assertEquals(0, engine.bootstrapDht(listOf(HostPort("no-such-host.invalid", 6881))))
        engine.onlyFailure(Area.DHT, FailureKind.NAME_LOOKUP)
        UdpSink.dhtNode().use { node ->
            assertEquals(1, engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port))))
            val status = engine.status()
            assertEquals(PartState.WORKING, status.dht.state)
            assertEquals(1, status.dhtStats!!.nodes)
            assertEquals(0, status.dhtStats.pendingQueries)
        }
        engine.close()
        assertEquals(0, engine.bootstrapDht(listOf(HostPort("127.0.0.1", 1))), "a closed engine has no DHT")
    }

    private class FullDisk(private val inner: DiskIo) : DiskIo by inner {
        override suspend fun write(piece: Int, offset: Int, data: ByteArray): Unit = throw IOException("/home/$SECRET/t.bin (No space left on device)")
    }

    @Test
    fun aDiskThatIsFull() = engineTest { scope ->
        val torrent = testTorrent(data)
        val seeder = engine(scope).also { it.start() }
        val full = InMemoryDiskIo(torrent.storage)
        for (piece in 0 until torrent.storage.numPieces) {
            full.write(piece, 0, data.copyOfRange(piece * 32 * 1024, minOf(data.size, (piece + 1) * 32 * 1024)))
        }
        seeder.addTorrent(torrent, full)
        val engine = engine(scope)
        engine.start()
        val session = engine.addTorrent(torrent, FullDisk(InMemoryDiskIo(torrent.storage)))
        session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        val alert = engine.awaitAlert<TorrentErrorAlert>()
        assertTrue("No space left" in alert.errorMessage!!, "the user has to know why")
        assertEquals(alert.errorMessage, session.storageError)
        until("the torrent to pause") { session.state == TorrentState.PAUSED }
        // Blocks that were on their way may fail as well, but nothing else does.
        assertEquals(setOf(Area.STORAGE), engine.failures.value.keys)
        assertEquals(FailureKind.STORAGE, engine.failures.value.getValue(Area.STORAGE).last.kind)
        saysNoSecret(engine.failures.value)
        engine.close()
        seeder.close()
    }

    @Test
    fun aPeerThatIsNotThere() = engineTest { scope ->
        val free = ServerSocket(0).use { it.localPort }
        val engine = engine(scope)
        engine.start()
        val torrent = testTorrent(data)
        engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(listOf(HostPort("127.0.0.1", free)))
        until("the failure") { engine.failures.value.isNotEmpty() }
        val failure = engine.onlyFailure(Area.PEER_CONNECT, FailureKind.NETWORK)
        assertFalse("127.0.0.1" in "$failure", "a peer is not named: $failure")
        engine.close()
    }

    @Test
    fun someoneWhoCallsAndDoesNotSpeakBitTorrent() = engineTest { scope ->
        val engine = engine(scope)
        engine.start()
        java.net.Socket("127.0.0.1", engine.boundListenPort).use { socket ->
            socket.getOutputStream().write(ByteArray(10))
            until("someone in the door") { engine.status().inboundHandshakes == 1 }
            assertTrue(engine.status().openSockets >= 2)
        }
        until("the failure") { engine.failures.value.isNotEmpty() }
        assertEquals(setOf(Area.INBOUND), engine.failures.value.keys)
        assertEquals(1, engine.failures.value.getValue(Area.INBOUND).count)
        engine.close()
    }

    @Test
    fun alertsNobodyTakes() = engineTest { scope ->
        val engine = engine(scope)
        val one = TorrentErrorAlert("t", null, errorMessage = "nothing")
        val each = KiteTorrentEngine.ALERT_QUEUE_SIZE
        List(8) { scope.launch { repeat(each) { engine.postAlert(one) } } }.forEach { it.join() }
        assertEquals(7L * each, engine.droppedAlerts)
        val status = engine.status()
        assertEquals(each to 7L * each, status.alertsWaiting to status.alertsDropped)
        assertEquals(each, engine.popAlerts().size)
        assertEquals(0, engine.status().alertsWaiting)
        assertTrue(engine.failures.value.isEmpty(), "that is counted, and nothing has failed")
        engine.close()
    }

    @Test
    fun theFlowOfAlertsEndsWithTheEngine() = engineTest { scope ->
        val engine = engine(scope)
        engine.start()
        val one = TorrentErrorAlert("t", null, errorMessage = "nothing")
        repeat(3) { engine.postAlert(one) }
        val taken = scope.async { engine.alertFlow.toList() }
        until("the first three") { engine.status().alertsWaiting == 0 }
        engine.postAlert(one)
        engine.close()
        assertEquals(List(4) { one }, withTimeout(5_000) { taken.await() })
        engine.postAlert(one)
        assertEquals(0, engine.status().alertsWaiting, "nobody can take it any more")
    }

    private fun magnet(infoHash: Sha1Hash?, trackers: List<String> = emptyList()) = MagnetLink(
        infoHash, null, null, trackers, trackers.indices.toList(), emptyList(), emptyList(), emptyList(), null,
    )

    @Test
    fun aMagnetThatNobodyKnows() = engineTest { scope ->
        val torrent = testTorrent(data)
        val free = ServerSocket(0).use { it.localPort }
        HttpOrigin { HttpOrigin.announce() }.use { origin ->
            val engine = engine(scope)
            engine.start()
            val bad = magnet(torrent.infoHashV1, listOf("https://127.0.0.1:1/$SECRET"))
            val none = assertFailsWith<EngineException> { engine.addMagnet(bad) { error("no") } }
            assertEquals(EngineException.Reason.NO_PEERS, none.reason)
            assertEquals(FailureKind.BLOCKED, none.failures.single().kind)
            saysNoSecret(none)

            val empty = magnet(torrent.infoHashV1, listOf("http://127.0.0.1:${origin.port}/announce"))
            val nobody = assertFailsWith<EngineException> { engine.addMagnet(empty) { error("no") } }
            assertEquals(EngineException.Reason.NO_PEERS, nobody.reason)
            assertEquals(emptyList(), nobody.failures, "the tracker has answered, and knows nobody")

            val alone = assertFailsWith<EngineException> { engine.addMagnet(empty, listOf(HostPort("127.0.0.1", free))) { error("no") } }
            assertEquals(EngineException.Reason.NO_METADATA, alone.reason)
            assertEquals(Area.METADATA to FailureKind.NETWORK, alone.failures.single().let { it.area to it.kind })

            assertFailsWith<IllegalArgumentException> { engine.addMagnet(magnet(null)) { error("no") } }
            engine.close()
        }
    }

    @Test
    fun aScrapeThatNobodyAnswers() = engineTest { scope ->
        HttpOrigin { HttpOrigin.ok("d5:filesdee".encodeToByteArray()) }.use { origin ->
            val engine = engine(scope)
            engine.start()
            val urls = listOf("https://127.0.0.1:1/$SECRET/announce", "http://127.0.0.1:${origin.port}/announce", "ftp://127.0.0.1/announce")
            val e = assertFailsWith<EngineException> { engine.scrape(testTorrent(data).infoHashV1!!, urls) }
            assertEquals(EngineException.Reason.NO_TRACKER, e.reason)
            assertEquals(listOf(FailureKind.BLOCKED, FailureKind.REFUSED, FailureKind.INVALID), e.failures.map { it.kind })
            assertEquals(3, engine.failures.value.getValue(Area.SCRAPE).count)
            saysNoSecret(e)
            engine.close()
        }
    }

    @Test
    fun aCallerWhoGivesUpHasNotFailed() = engineTest { scope ->
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { silent ->
            val engine = engine(scope)
            engine.start()
            val magnet = magnet(testTorrent(data).infoHashV1)
            val asking = scope.async { engine.addMagnet(magnet, listOf(HostPort("127.0.0.1", silent.localPort))) { error("no") } }
            delay(300)
            asking.cancel()
            assertIs<CancellationException>(runCatching { asking.await() }.exceptionOrNull())
            delay(100)
            assertTrue(engine.failures.value.isEmpty(), "${engine.failures.value}")
            until("the socket to close") { engine.status().openSockets == 1 }
            engine.close()
        }
    }

    @Test
    fun theStatusFollowsTheEngineToItsEnd() = engineTest { scope ->
        val engine = engine(scope, dht = true)
        val before = engine.status()
        assertEquals(EnginePhase.NEW, before.phase)
        assertEquals(setOf(PartState.OFF), listOf(before.tcp, before.udp, before.dht, before.upnp, before.natPmp, before.https).map { it.state }.toSet())
        engine.start()
        val torrent = testTorrent(data)
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val running = engine.status()
        assertEquals(EnginePhase.RUNNING, running.phase)
        assertEquals(PartState.WORKING, running.tcp.state)
        assertEquals(PartState.WORKING, running.udp.state)
        assertEquals(PartState.OFF, running.https.state, "there is no client")
        assertEquals(1, running.torrents)
        assertEquals(2, running.openSockets)
        assertEquals(Route.DIRECT, running.trackerRoute)
        val all = scope.async { engine.statusUpdates().toList() }
        val states = scope.async { session.states.first { it == TorrentState.CLOSED } }
        delay(100)
        engine.close()
        val last = withTimeout(5_000) { all.await() }.last()
        assertEquals(EnginePhase.CLOSED, last.phase)
        assertEquals(0, last.torrents + last.openSockets + last.connections + last.openFiles + last.dialing)
        assertEquals(PartState.OFF, last.tcp.state)
        assertNull(last.dhtStats)
        assertEquals(last, engine.status())
        assertEquals(TorrentState.CLOSED, withTimeout(5_000) { states.await() })
    }

    private companion object {
        const val SECRET = "5ecre75ecre7"
    }
}
