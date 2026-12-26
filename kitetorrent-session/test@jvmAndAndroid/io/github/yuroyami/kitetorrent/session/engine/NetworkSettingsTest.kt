package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.alert.PortmapTransport
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.peer.Mse
import io.github.yuroyami.kitetorrent.session.peer.MseByteStream
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Each of these runs an engine with one value of a setting and with another, and it does not do the same. */
class NetworkSettingsTest {
    private val data = ScriptedPeer.data(100_000)

    private fun engine(scope: CoroutineScope, dht: Boolean = false, utp: Boolean = false, change: SettingsPack.() -> Unit = {}) =
        KiteTorrentEngine(scope, listenPort = 0, enableDht = dht, enableUtp = utp, settings = localSettings(change))

    @Test
    @Proves(StringSetting.USER_AGENT, IntSetting.NUM_WANT, IntSetting.STOP_TRACKER_TIMEOUT)
    fun whatATrackerHears() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
            val engine = engine(scope) {
                setString(StringSetting.USER_AGENT, "me/1")
                setInt(IntSetting.NUM_WANT, 7)
                setInt(IntSetting.STOP_TRACKER_TIMEOUT, 0)
            }
            engine.start()
            suspend fun visit() {
                val before = tracker.requests.size
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                until("the announce") { tracker.requests.size > before }
                delay(200) // until we know that it has heard us
                session.close()
            }
            visit()
            assertEquals(listOf("started"), tracker.requests.map { it.query("event") }, "0 says that nobody is told that we stop")
            assertEquals("me/1" to "7", tracker.requests[0].headers["user-agent"] to tracker.requests[0].query("numwant"))
            engine.applySettings(SettingsPack().apply { setInt(IntSetting.STOP_TRACKER_TIMEOUT, 3); setString(StringSetting.USER_AGENT, "me/2") })
            visit()
            assertEquals(listOf("started", "started", "stopped"), tracker.requests.map { it.query("event") })
            assertEquals("me/2", tracker.requests.last().headers["user-agent"])
            engine.discoverPeers(torrent.infoHashV1!!, listOf("http://127.0.0.1:${tracker.port}/announce"))
            assertEquals("7", tracker.requests.last().query("numwant"))
            engine.close()
        }
    }

    @Test
    @Proves(IntSetting.URLSEED_TIMEOUT)
    fun aSilentWebSeedIsGivenUp() = engineTest { scope ->
        HttpOrigin { Thread.sleep(30_000); null }.use { silent ->
            suspend fun isGivenUp(seconds: Int): Boolean {
                val engine = engine(scope) { setInt(IntSetting.URLSEED_TIMEOUT, seconds) }
                engine.start()
                val torrent = testTorrent(data, webSeeds = listOf("http://127.0.0.1:${silent.port}/t.bin"))
                engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                delay(2_500)
                return engine.popAlerts().any { it is UrlSeedAlert }.also { engine.close() }
            }
            assertTrue(isGivenUp(1))
            assertTrue(!isGivenUp(20))
        }
    }

    @Test
    @Proves(IntSetting.MAX_WEB_SEED_CONNECTIONS)
    fun soManyWebSeedsAreUsedAtTheSameTime() = engineTest { scope ->
        suspend fun most(limit: Int): Int {
            val now = AtomicInteger()
            val most = AtomicInteger()
            HttpOrigin { request ->
                most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                Thread.sleep(300)
                now.decrementAndGet()
                HttpOrigin.range(request, data)
            }.use { origin ->
                // short requests, or the first server may be asked for all of it before the others are
                val engine = engine(scope) { setInt(IntSetting.MAX_WEB_SEED_CONNECTIONS, limit); setInt(IntSetting.URLSEED_MAX_REQUEST_BYTES, 16 * 1024) }
                engine.start()
                val torrent = testTorrent(data, webSeeds = List(3) { "http://127.0.0.1:${origin.port}/$it.bin" })
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                until("the download") { session.isSeeding() }
                engine.close()
            }
            return most.get()
        }
        assertEquals(1, most(1))
        assertTrue(most(3) > 1)
    }

    @Test
    fun bothChangesReachAWebSeedThatIsInUse() = engineTest { scope ->
        val isStuck = AtomicBoolean(true)
        val now = AtomicInteger()
        val most = AtomicInteger()
        HttpOrigin { request ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            Thread.sleep(if (isStuck.get()) 8_000 else 300)
            now.decrementAndGet()
            HttpOrigin.range(request, data)
        }.use { origin ->
            val engine = engine(scope) { setInt(IntSetting.MAX_WEB_SEED_CONNECTIONS, 1); setInt(IntSetting.URLSEED_TIMEOUT, 2); setInt(IntSetting.URLSEED_WAIT_RETRY, 1) }
            engine.start()
            val torrent = testTorrent(data, webSeeds = List(3) { "http://127.0.0.1:${origin.port}/$it.bin" })
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            until("the first try") { now.get() == 1 }
            engine.applySettings(SettingsPack().apply { setInt(IntSetting.URLSEED_TIMEOUT, 20); setInt(IntSetting.MAX_WEB_SEED_CONNECTIONS, 3) })
            until("a second one next to it", 15_000) { most.get() > 1 }
            isStuck.set(false)
            until("the download", 20_000) { session.isSeeding() }
            engine.close()
        }
    }

    @Test
    @Proves(StringSetting.LISTEN_INTERFACES)
    fun itListensOnlyWhereItIsToldTo() = engineTest { scope ->
        if (!hasManyLoopbacks()) return@engineTest
        val engine = engine(scope) { setString(StringSetting.LISTEN_INTERFACES, "127.0.0.2:0") }
        engine.start()
        Socket("127.0.0.2", engine.boundListenPort).close()
        // From another address than the one it calls. Otherwise the system may pick that same port for the caller, and then it calls itself.
        assertFails { Socket("127.0.0.1", engine.boundListenPort, InetAddress.getByName("127.0.0.2"), 0).close() }
        engine.close()
    }

    @Test
    @Proves(BoolSetting.ENABLE_NATPMP, StringSetting.NATPMP_GATEWAY)
    fun theRouterThatIsAskedForAPort() = engineTest { scope ->
        UdpSink().use { router ->
            for (isOn in listOf(false, true)) {
                val engine = engine(scope) { setString(StringSetting.NATPMP_GATEWAY, "127.0.0.1"); setBool(BoolSetting.ENABLE_NATPMP, isOn) }
                engine.natPmpPort = router.port
                engine.start()
                if (isOn) until("the question") { router.received.isNotEmpty() } else delay(500)
                assertEquals(isOn, router.received.isNotEmpty())
                engine.close()
            }
        }
    }

    @Test
    @Proves(StringSetting.NATPMP_GATEWAY)
    fun theRouterFromTheSettingsAlsoTakesThePortBack() = engineTest { scope ->
        UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
            else ByteArray(16).also {
                it[1] = (ask[1] + 128).toByte()
                ask.copyInto(it, 8, 4, 8)
                it[14] = 14
            }
        }.use { router ->
            val engine = engine(scope) { setString(StringSetting.NATPMP_GATEWAY, "127.0.0.1") }
            engine.natPmpPort = router.port
            engine.start()
            until("both mappings") { router.received.count { it.data.size == 12 } == 2 }
            engine.close()
            assertEquals(2, router.received.count { it.data.size == 12 && it.data.copyOfRange(6, 12).all { b -> b == 0.toByte() } })
        }
    }

    @Test
    @Proves(BoolSetting.ENABLE_NATPMP)
    fun thePortMappingCanBeSwitchedWhileItRuns() = engineTest { scope ->
        UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
            else ByteArray(16).also {
                it[1] = (ask[1] + 128).toByte()
                ask.copyInto(it, 8, 4, 6)
                it[10] = 0x30 // port 12345
                it[11] = 0x39
                it[14] = 14
            }
        }.use { router ->
            val engine = engine(scope) { setString(StringSetting.NATPMP_GATEWAY, "127.0.0.1"); setBool(BoolSetting.ENABLE_NATPMP, false) }
            engine.natPmpPort = router.port
            engine.start()
            assertEquals(null, engine.status().externalPort)
            engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ENABLE_NATPMP, true) })
            until("the mapping") { engine.status().externalPort == ExternalPort(12345, PortmapTransport.NATPMP) }
            until("both mappings") { router.received.count { it.data.size == 12 } == 2 }
            engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ENABLE_NATPMP, false) })
            assertEquals(null, engine.status().externalPort)
            assertEquals(2, router.received.count { it.data.size == 12 && it.data.copyOfRange(6, 12).all { b -> b == 0.toByte() } })
            engine.close()
        }
    }

    @Test
    @Proves(BoolSetting.ENABLE_DHT, BoolSetting.DHT_READ_ONLY)
    fun theDhtCanBeSilentOrOff() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            suspend fun asked(change: SettingsPack.() -> Unit): List<String> {
                node.received.clear()
                val engine = engine(scope, dht = true, change = change)
                engine.start()
                engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
                return node.received.map { it.data.decodeToString() }.also { engine.close() }
            }
            assertTrue(asked { setBool(BoolSetting.ENABLE_DHT, false) }.isEmpty())
            assertTrue(asked {}.let { it.isNotEmpty() && it.none { query -> "2:roi1e" in query } })
            assertTrue(asked { setBool(BoolSetting.DHT_READ_ONLY, true) }.let { it.isNotEmpty() && it.all { query -> "2:roi1e" in query } })
        }
    }

    @Test
    @Proves(IntSetting.DHT_UPLOAD_RATE_LIMIT)
    fun howMuchTheDhtAnswers() = engineTest { scope ->
        val engine = engine(scope, dht = true)
        engine.start()
        UdpSink().use { asker ->
            val ping = "d1:ad2:id20:abcdefghij0123456789e1:q4:ping1:t2:aa1:y1:qe".encodeToByteArray()
            fun answers() = asker.received.count { "1:y1:r" in it.data.decodeToString() }
            asker.send(ping, engine.boundListenPort)
            until("an answer") { answers() == 1 }
            engine.settings.setInt(IntSetting.DHT_UPLOAD_RATE_LIMIT, 0)
            delay(100)
            asker.send(ping, engine.boundListenPort)
            delay(500)
            assertEquals(1, answers())
        }
        engine.close()
    }

    /** What the rules do is in the tests of the routing table itself. */
    @Test
    @Proves(
        BoolSetting.DHT_ENFORCE_NODE_ID, BoolSetting.DHT_PREFER_VERIFIED_NODE_IDS, BoolSetting.DHT_RESTRICT_ROUTING_IPS,
        BoolSetting.DHT_EXTENDED_ROUTING_TABLE, IntSetting.DHT_MAX_FAIL_COUNT,
    )
    fun theRulesOfTheRoutingTable() = engineTest { scope ->
        val flags = listOf(BoolSetting.DHT_ENFORCE_NODE_ID, BoolSetting.DHT_PREFER_VERIFIED_NODE_IDS, BoolSetting.DHT_RESTRICT_ROUTING_IPS, BoolSetting.DHT_EXTENDED_ROUTING_TABLE)
        for (flag in flags + null) for (value in listOf(true, false)) {
            val engine = engine(scope, dht = true) { if (flag != null) setBool(flag, value); setInt(IntSetting.DHT_MAX_FAIL_COUNT, 3) }
            engine.start()
            val rules = assertNotNull(engine.dht).routingTable.settings
            val is_ = listOf(rules.enforceNodeId, rules.preferVerifiedNodeIds, rules.restrictRoutingIps, rules.extendedRoutingTable)
            assertEquals(flags.map { if (it == flag) value else engine.settings.getBool(it) }, is_)
            assertEquals(3, rules.maxFailCount)
            engine.close()
        }
    }

    /** How two engines are connected: over how many TCP and how many µTP connections, seen by the one that is called. */
    private suspend fun connections(scope: CoroutineScope, called: SettingsPack.() -> Unit = {}, caller: SettingsPack.() -> Unit = {}): Pair<Int, Int> {
        val torrent = testTorrent(data)
        val seeder = engine(scope, utp = true, change = called)
        seeder.start()
        seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val leecher = engine(scope, utp = true, change = caller)
        leecher.start()
        val session = leecher.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        var seen = 0 to 0
        val end = System.nanoTime() + 5_000_000_000
        while (seen == 0 to 0 && System.nanoTime() < end) {
            delay(50)
            if (seeder.numConnections() > 0) seen = seeder.numConnections() - seeder.numUtpStreams() to seeder.numUtpStreams()
        }
        leecher.close()
        seeder.close()
        return seen
    }

    @Test
    @Proves(BoolSetting.ENABLE_OUTGOING_TCP, BoolSetting.ENABLE_OUTGOING_UTP, BoolSetting.ENABLE_INCOMING_TCP, BoolSetting.ENABLE_INCOMING_UTP)
    fun theTransportsCanBeSwitchedOff() = engineTest { scope ->
        fun off(vararg names: Int): SettingsPack.() -> Unit = { for (name in names) setBool(name, false) }
        assertEquals(0 to 1, connections(scope))
        assertEquals(0 to 1, connections(scope, off(BoolSetting.ENABLE_INCOMING_TCP), off(BoolSetting.ENABLE_OUTGOING_TCP)))
        assertEquals(1 to 0, connections(scope, caller = off(BoolSetting.ENABLE_OUTGOING_UTP)))
        assertEquals(1 to 0, connections(scope, called = off(BoolSetting.ENABLE_INCOMING_UTP)))
        assertEquals(0 to 0, connections(scope, off(BoolSetting.ENABLE_INCOMING_UTP), off(BoolSetting.ENABLE_OUTGOING_TCP)))
        assertEquals(0 to 0, connections(scope, off(BoolSetting.ENABLE_INCOMING_TCP), off(BoolSetting.ENABLE_OUTGOING_UTP)))
    }

    @Test
    fun utpCanBeSwitchedOnLater() = engineTest { scope ->
        val off: SettingsPack.() -> Unit = { setBool(BoolSetting.ENABLE_OUTGOING_UTP, false); setBool(BoolSetting.ENABLE_INCOMING_UTP, false) }
        val torrent = testTorrent(data)
        val engines = List(2) { engine(scope, utp = true, change = off).also { it.start() } }
        val sessions = engines.map { it.addTorrent(torrent, InMemoryDiskIo(torrent.storage)) }
        engines[0].applySettings(SettingsPack().apply { setBool(BoolSetting.ENABLE_INCOMING_UTP, true) })
        engines[1].applySettings(SettingsPack().apply { setBool(BoolSetting.ENABLE_OUTGOING_UTP, true) })
        sessions[1].connect(listOf(HostPort("127.0.0.1", engines[0].boundListenPort)))
        until("a connection over uTP") { engines[0].numUtpStreams() == 1 }
        engines.forEach { it.close() }
    }

    @Test
    @Proves(BoolSetting.PROXY_TRACKER_CONNECTIONS, BoolSetting.PROXY_HOSTNAMES)
    fun whatGoesThroughTheProxy() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            val url = "http://localhost:${tracker.port}/announce"
            FakeSocks5(listOf("localhost", "127.0.0.1").associate { "$it:${tracker.port}" to tracker.port }).use { proxy ->
                suspend fun targets(change: SettingsPack.() -> Unit): List<String> {
                    proxy.connects.clear()
                    val engine = engine(scope) {
                        setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
                        setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
                        setInt(IntSetting.PROXY_PORT, proxy.port)
                        change()
                    }
                    engine.start()
                    engine.discoverPeers(testTorrent(data).infoHashV1!!, listOf(url))
                    engine.close()
                    return proxy.connects.toList()
                }
                assertEquals(listOf("localhost:${tracker.port}"), targets {})
                assertEquals(listOf("127.0.0.1:${tracker.port}"), targets { setBool(BoolSetting.PROXY_HOSTNAMES, false) })
                assertEquals(emptyList(), targets { setBool(BoolSetting.PROXY_TRACKER_CONNECTIONS, false) })
                assertEquals(3, tracker.requests.size)
            }
        }
    }

    @Test
    @Proves(IntSetting.PEER_CONNECT_TIMEOUT)
    fun aPeerThatDoesNotAnswerTheCall() = engineTest { scope ->
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { full ->
            // Nobody takes these, so the next one gets no answer. The Linux of Android 5 needs a few new ones at all times for that.
            val waiting = ConcurrentLinkedQueue<SocketChannel>()
            val filling = scope.launch(Dispatchers.IO) {
                while (true) {
                    repeat(4) { waiting += SocketChannel.open().apply { configureBlocking(false).also { connect(full.localSocketAddress) } } }
                    delay(200)
                }
            }
            delay(500)
            suspend fun isGivenUp(seconds: Int): Boolean {
                val engine = engine(scope) { setInt(IntSetting.PEER_CONNECT_TIMEOUT, seconds) }
                engine.start()
                val torrent = testTorrent(data)
                engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(listOf(HostPort("127.0.0.1", full.localPort)))
                delay(2_500)
                return (engine.failures.value[Area.PEER_CONNECT]?.last?.kind == FailureKind.TIMEOUT).also { engine.close() }
            }
            assertTrue(isGivenUp(1))
            assertTrue(!isGivenUp(15))
            filling.cancelAndJoin()
            waiting.forEach { it.close() }
        }
    }

    @Test
    @Proves(BoolSetting.PREFER_RC4)
    fun theEncryptionThatIsChosenIfBothWillDo() = engineTest { scope ->
        val torrent = testTorrent(data)
        for (prefers in listOf(false, true)) {
            val engine = engine(scope) { setBool(BoolSetting.PREFER_RC4, prefers) }
            engine.start()
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val network = NetworkRuntime(scope.coroutineContext)
            val conn = network.connectTcp("127.0.0.1", engine.boundListenPort, 2_000)
            val stream = Mse.initiate(conn.asByteStream(), torrent.wireInfoHash())
            assertEquals(prefers, stream is MseByteStream)
            conn.close()
            network.close()
            engine.close()
        }
    }

    @Test
    @Proves(StringSetting.PROXY_USERNAME, StringSetting.PROXY_PASSWORD)
    fun theLoginOfTheProxy() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            FakeSocks5(mapOf("t.example:80" to tracker.port)).use { proxy ->
                proxy.wantsLogin = true
                val engine = engine(scope) {
                    setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5_PW)
                    setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
                    setInt(IntSetting.PROXY_PORT, proxy.port)
                    setString(StringSetting.PROXY_USERNAME, "me")
                    setString(StringSetting.PROXY_PASSWORD, "secret")
                }
                engine.start()
                engine.discoverPeers(testTorrent(data).infoHashV1!!, listOf("http://t.example/announce"))
                assertEquals(1, tracker.requests.size)
                assertEquals(setOf("me" to "secret"), proxy.logins.toSet())
                engine.close()
            }
        }
    }

    @Test
    @Proves(IntSetting.UPLOAD_RATE_LIMIT, IntSetting.DOWNLOAD_RATE_LIMIT)
    fun aRateLimitSlowsATransferDown() = engineTest { scope ->
        val data = ScriptedPeer.data(1_000_000)
        val torrent = testTorrent(data)
        val source = InMemoryDiskIo(torrent.storage).also { disk ->
            for (piece in 0 until torrent.numPieces) {
                disk.write(piece, 0, data.copyOfRange(piece * torrent.pieceLength, piece * torrent.pieceLength + torrent.storage.pieceSize(piece)))
            }
        }
        suspend fun seconds(up: Int, down: Int): Double {
            val seeder = engine(scope) { setInt(IntSetting.UPLOAD_RATE_LIMIT, up) }
            val leecher = engine(scope) { setInt(IntSetting.DOWNLOAD_RATE_LIMIT, down) }
            seeder.start()
            leecher.start()
            seeder.addTorrent(torrent, source).recheck()
            val session = leecher.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val start = System.nanoTime()
            session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
            until("the download", 20_000) { session.isSeeding() }
            return ((System.nanoTime() - start) / 1e9).also { leecher.close(); seeder.close() }
        }
        val fast = seconds(0, 0)
        val slowUp = seconds(250_000, 0)
        val slowDown = seconds(0, 250_000)
        // A second's worth may go at once in the beginning.
        assertTrue(slowUp > fast && slowUp > 1.5, "$slowUp and $fast")
        assertTrue(slowDown > fast && slowDown > 1.5, "$slowDown and $fast")
    }
}
