package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What leaves the machine, and which way, under a proxy, in anonymous mode and for private torrents. */
class PrivacyTest {
    private val data = ScriptedPeer.data(100_000)

    private fun SettingsPack.proxy(type: Int, port: Int) {
        setInt(IntSetting.PROXY_TYPE, type)
        setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
        setInt(IntSetting.PROXY_PORT, port)
    }

    private fun engine(scope: CoroutineScope, dht: Boolean = false, utp: Boolean = false, change: SettingsPack.() -> Unit = {}) =
        KiteTorrentEngine(scope, listenPort = 0, enableDht = dht, enableUtp = utp, settings = localSettings(change))

    @Test
    fun plainHttpWorksWithoutAClientAndHttpsSaysWhatIsMissing() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { origin ->
            val engine = engine(scope)
            engine.start()
            val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${origin.port}/announce"), listOf("https://127.0.0.1:1/announce")))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val error = engine.awaitAlert<TrackerErrorAlert>()
            assertTrue("HttpClient" in error.errorMessage, error.errorMessage)
            val request = origin.requests.single()
            assertEquals("started", request.query("event"))
            assertEquals(engine.boundListenPort.toString(), request.query("port"))
            assertEquals("KiteTorrent", request.headers["user-agent"])
            engine.close()
        }
    }

    @Test
    @Proves(BoolSetting.ANONYMOUS_MODE, IntSetting.PROXY_TYPE, StringSetting.PROXY_HOSTNAME, IntSetting.PROXY_PORT)
    fun anonymousModeSendsEverythingThroughTheProxyAndSaysNothingAboutUs() = engineTest { scope ->
        val peer = byteArrayOf(5, 6, 7, 8, 0, 99)
        // it answers every datagram with an error, so nobody waits for it
        UdpSink { byteArrayOf(0, 0, 0, 3) + it.copyOfRange(12, 16) }.use { udpTracker ->
            HttpOrigin { HttpOrigin.announce(peer) }.use { tracker ->
                HttpOrigin { HttpOrigin.range(it, data) }.use { seed ->
                    val routes = mapOf("t.example:80" to tracker.port, "s.example:80" to seed.port, "u.example:70" to udpTracker.port)
                    FakeSocks5(routes).use { proxy ->
                        val engine = engine(scope, utp = true) {
                            setBool(BoolSetting.ANONYMOUS_MODE, true)
                            proxy(ProxyType.SOCKS5, proxy.port)
                        }
                        engine.start()
                        assertNull(engine.proxyError)
                        val torrent = testTorrent(
                            data, listOf(listOf("http://t.example/announce"), listOf("udp://u.example:70/announce")), listOf("http://s.example/t.bin"),
                        )
                        val disk = InMemoryDiskIo(torrent.storage)
                        val session = engine.addTorrent(torrent, disk)
                        until("the web seed to deliver") { session.isSeeding() }
                        assertContentEquals(data, disk.snapshot().copyOf(data.size))
                        until("the UDP tracker") { udpTracker.received.isNotEmpty() }
                        until("the peer") { "5.6.7.8:99" in proxy.connects }

                        assertTrue("t.example:80" in proxy.connects && "s.example:80" in proxy.connects)
                        assertTrue("u.example:70" in proxy.datagrams)
                        for (request in tracker.requests + seed.requests) assertTrue(request.headers["user-agent"].isNullOrEmpty())
                        assertEquals("1", tracker.requests.first().query("port"))
                        assertTrue("KI" !in tracker.requests.first().query("peer_id")!!)
                        // nobody can connect to us
                        assertFailsWith<ConnectException> { Socket("127.0.0.1", engine.boundListenPort).close() }
                        engine.close()
                    }
                }
            }
        }
    }

    @Test
    fun anonymousModeWithoutAProxyContactsNobody() = engineTest { scope ->
        UdpSink().use { udp ->
            HttpOrigin { HttpOrigin.announce() }.use { origin ->
                val engine = engine(scope, dht = true, utp = true) { setBool(BoolSetting.ANONYMOUS_MODE, true) }
                engine.start()
                assertNotNull(engine.proxyError)
                engine.awaitAlert<UdpErrorAlert>()
                val at = "127.0.0.1:${origin.port}"
                val torrent = testTorrent(data, listOf(listOf("http://$at/announce", "udp://127.0.0.1:${udp.port}/announce")), listOf("http://$at/t.bin"))
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                engine.awaitAlert<UrlSeedAlert>()
                engine.bootstrapDht(listOf(HostPort("127.0.0.1", udp.port)))
                session.connect(listOf(HostPort("127.0.0.1", origin.port)))
                engine.discoverPeers(torrent.infoHashV1!!, listOf("http://$at/announce", "udp://127.0.0.1:${udp.port}/announce"))
                delay(500)
                assertEquals(0, origin.requests.size)
                assertEquals(0, udp.received.size)
                engine.close()
            }
        }
    }

    @Test
    fun aProxyThatCannotCarryUdpIsNotGoneAround() = engineTest { scope ->
        UdpSink().use { udp ->
            val engine = engine(scope, dht = true) { proxy(ProxyType.HTTP, 1) }
            engine.start()
            assertNotNull(engine.proxyError)
            val torrent = testTorrent(data, listOf(listOf("udp://127.0.0.1:${udp.port}/announce")))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            engine.awaitAlert<TrackerErrorAlert>()
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", udp.port)))
            assertEquals(0, udp.received.size)
            engine.close()
        }
    }

    @Test
    fun aProxyTypeWithoutAHostIsRefusedAndTheOldProxyStays() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = engine(scope) { proxy(ProxyType.SOCKS5, proxy.port) }
            engine.start()
            val before = engine.network.proxy
            assertFailsWith<IllegalArgumentException> {
                engine.applySettings(SettingsPack().apply { setString(StringSetting.PROXY_HOSTNAME, "") })
            }
            assertNotNull(before)
            assertEquals(before, engine.network.proxy)
            engine.close()
        }
    }

    @Test
    fun aProxySetByHandSurvivesTheStartAndOtherSettings() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = engine(scope)
            engine.setSocks5Proxy("127.0.0.1", proxy.port)
            engine.start()
            engine.applySettings(SettingsPack().apply { setInt(IntSetting.ACTIVE_LIMIT, 7) })
            assertEquals(proxy.port, engine.network.proxy?.port)
            engine.close()
        }
    }

    @Test
    fun theSharedUdpSocketFollowsTheProxy() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val routes = mapOf("127.0.0.1:${node.port}" to node.port)
            FakeSocks5(routes).use { a ->
                FakeSocks5(routes).use { b ->
                    val engine = engine(scope, dht = true, utp = true)
                    engine.start()
                    // where nothing gets out, no answer is waited for
                    suspend fun ask() = withTimeoutOrNull(1000) { engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port))) }
                    fun direct() = node.received.count { it.fromPort == engine.boundListenPort }

                    ask()
                    val before = direct()
                    assertTrue(before > 0)

                    engine.setSocks5Proxy("127.0.0.1", a.port)
                    assertNull(engine.proxyError)
                    ask()
                    assertTrue(a.datagrams.isNotEmpty())

                    // A to B: the old relay is given up
                    engine.setSocks5Proxy("127.0.0.1", b.port)
                    ask()
                    assertTrue(b.datagrams.isNotEmpty())
                    until("the first relay to close") { a.openRelays == 0 }
                    assertEquals(1, b.openRelays)

                    // B restarts: the relay comes back by itself
                    b.dropRelays()
                    engine.awaitAlert<UdpErrorAlert>()
                    until("a new relay") { engine.proxyError == null && b.openRelays == 1 }

                    // a proxy that refuses UDP, and one that is not there
                    a.carriesUdp = false
                    engine.setSocks5Proxy("127.0.0.1", a.port)
                    assertNotNull(engine.proxyError)
                    until("the second relay to close") { b.openRelays == 0 }
                    val refused = a.datagrams.size
                    ask()
                    engine.setSocks5Proxy("127.0.0.1", 1)
                    assertNotNull(engine.proxyError)
                    ask()
                    assertEquals(refused, a.datagrams.size)
                    assertEquals(before, direct(), "nothing may go around a proxy")

                    engine.setSocks5Proxy(null)
                    assertNull(engine.proxyError)
                    ask()
                    assertTrue(direct() > before)
                    engine.close()
                }
            }
        }
    }

    @Test
    fun aPrivateTorrentStaysOutOfTheDht() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val engine = engine(scope, dht = true)
            engine.start()
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            fun mentions(hash: ByteArray) = node.received.any { String(hash, Charsets.ISO_8859_1) in String(it.data, Charsets.ISO_8859_1) }

            val secret = testTorrent(data, private = true)
            val public = testTorrent(data)
            engine.addTorrent(secret, InMemoryDiskIo(secret.storage))
            engine.addTorrent(public, InMemoryDiskIo(public.storage))
            until("the public torrent in the DHT") { mentions(public.infoHashV1!!.toByteArray()) }
            delay(300)
            assertTrue(!mentions(secret.infoHashV1!!.toByteArray()))
            engine.close()
        }
    }

    @Test
    fun theAnnounceKeyIsStableForATorrentAndDiffersBetweenTorrents() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { origin ->
            val engine = engine(scope)
            engine.start()
            val url = "http://127.0.0.1:${origin.port}/announce"
            val one = testTorrent(data, listOf(listOf(url)))
            val two = testTorrent(ScriptedPeer.data(5000), listOf(listOf(url)))
            engine.discoverPeers(one.infoHashV1!!, listOf(url))
            val session = engine.addTorrent(one, InMemoryDiskIo(one.storage))
            session.pause()
            engine.addTorrent(two, InMemoryDiskIo(two.storage))
            until("all announces") { origin.requests.size >= 4 }
            val keys = origin.requests.groupBy { it.query("info_hash") }.values.map { all -> all.map { it.query("key") }.toSet() }
            assertEquals(listOf(1, 1), keys.map { it.size })
            assertNotEquals(keys[0], keys[1])
            assertTrue(keys.flatten().none { it.isNullOrEmpty() || it.trimStart('0').isEmpty() })
            engine.close()
        }
    }

    @Test
    fun theGatewaysPortIsTheOneAnnounced() = engineTest { scope ->
        var external = 7001
        val gateway = UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
            else ByteArray(16).also {
                it[1] = (ask[1] + 128).toByte()
                ask.copyInto(it, 8, 4, 6)
                it[10] = (external shr 8).toByte(); it[11] = external.toByte()
                it[15] = 1 // the lease in seconds
            }
        }
        gateway.use {
            HttpOrigin { HttpOrigin.announce() }.use { origin ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings(), gateway = "127.0.0.1")
                engine.natPmpPort = gateway.port
                engine.minLeaseRefreshMs = 100
                engine.start()
                val torrent = testTorrent(data, listOf(listOf("http://127.0.0.1:${origin.port}/announce")))
                until("the mapping") { gateway.received.size >= 3 }
                delay(200)
                engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                assertEquals("7001", origin.requests.first().query("port"))
                // the gateway restarts and hands out another port
                external = 7002
                until("the new port") { origin.requests.last().query("port") == "7002" }
                engine.close()
                // both mappings are taken back
                assertEquals(2, gateway.received.count { it.data.size == 12 && it.data.copyOfRange(6, 12).all { b -> b == 0.toByte() } })
            }
        }
    }

    @Test
    fun aRefusedChangeLeavesEverythingAsItWas() = engineTest { scope ->
        val engine = engine(scope)
        engine.start()
        assertFailsWith<IllegalArgumentException> {
            engine.applySettings(SettingsPack().apply {
                setBool(BoolSetting.ANONYMOUS_MODE, true)
                setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
            })
        }
        // We do not claim to be anonymous either.
        assertTrue(!engine.settings.getBool(BoolSetting.ANONYMOUS_MODE))
        assertTrue(!engine.network.requireProxy)
        Socket("127.0.0.1", engine.boundListenPort).close()
        engine.close()
    }

    @Test
    fun nothingGoesOutDirectlyBeforeTheStartEither() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { origin ->
            for (change in listOf<SettingsPack.() -> Unit>({ setBool(BoolSetting.ANONYMOUS_MODE, true) }, { proxy(ProxyType.SOCKS5, 1) })) {
                val engine = engine(scope, change = change)
                engine.discoverPeers(testTorrent(data).infoHashV1!!, listOf("http://127.0.0.1:${origin.port}/announce"))
                assertFailsWith<Exception> { engine.network.connectTcp("127.0.0.1", origin.port) }
                assertEquals(0, origin.requests.size)
                engine.close()
            }
        }
    }

    @Test
    @Proves(BoolSetting.PROXY_PEER_CONNECTIONS)
    fun becomingAnonymousDropsPeersAndTheListenerAndGoingBackBringsItBack() = engineTest { scope ->
        val other = engine(scope)
        other.start()
        FakeSocks5().use { proxy ->
            UdpSink.dhtNode().use { node ->
                for (dht in listOf(false, true)) {
                    val torrent = testTorrent(data)
                    val engine = engine(scope, dht = dht, utp = dht) { proxy(ProxyType.SOCKS5, proxy.port); setBool(BoolSetting.PROXY_PEER_CONNECTIONS, false) }
                    engine.start()
                    val port = engine.boundListenPort
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    val there = other.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    session.connect(listOf(HostPort("127.0.0.1", other.boundListenPort)))
                    until("a direct peer") { session.numPeers() == 1 }
                    val before = session.peerId

                    engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, true) })
                    assertEquals(0, session.numPeers())
                    assertNotEquals(before, session.peerId)
                    assertFailsWith<ConnectException> { Socket("127.0.0.1", port).close() }
                    until("the other side to notice") { there.numPeers() == 0 }

                    engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, false) })
                    assertEquals(before, session.peerId)
                    if (dht) assertEquals(port, engine.boundListenPort, "TCP and UDP share one port")
                    there.connect(listOf(HostPort("127.0.0.1", engine.boundListenPort)))
                    until("a peer that connects to us") { session.numPeers() == 1 }
                    engine.close()
                    there.close()
                    until("room for the next round") { other.torrents().isEmpty() }
                }
            }
        }
        other.close()
    }

    @Test
    fun anAnonymousEngineAcceptsNobodyOverUtp() = engineTest { scope ->
        val engine = engine(scope, utp = true)
        engine.start()
        val torrent = testTorrent(data)
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val network = NetworkRuntime(scope.coroutineContext)
        val client = UtpSocketManager(network.bindUdp(0), scope).also { it.start() }
        val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(3), Handshake.defaultReserved()).encode()
        suspend fun answered() = withTimeoutOrNull(2_000) {
            runCatching {
                val stream = client.connect("127.0.0.1", engine.boundListenPort)
                stream.write(hello)
                stream.readExactly(Handshake.LENGTH)
            }.isSuccess
        } == true
        assertTrue(answered())
        // Going through applySettings would also block UDP, and hide whether this rule holds.
        engine.settings.setBool(BoolSetting.ANONYMOUS_MODE, true)
        assertTrue(!answered())
        client.close()
        network.close()
        engine.close()
    }

    @Test
    @Proves(BoolSetting.SSRF_MITIGATION)
    fun aTrackerOnThisMachineMayBeAllowed() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce(byteArrayOf(5, 6, 7, 1, 0, 99)) }.use { tracker ->
            for (isStrict in listOf(true, false)) {
                val engine = engine(scope) { setBool(BoolSetting.SSRF_MITIGATION, isStrict) }
                engine.start()
                val found = engine.discoverPeers(testTorrent(data).infoHashV1!!, listOf("http://127.0.0.1:${tracker.port}/scrape-me/other"))
                assertEquals(if (isStrict) 0 else 1, found.peers.size)
                engine.close()
            }
        }
    }

    @Test
    fun peersFromStrangersAreNotOnThisMachine() = engineTest { scope ->
        val bad = byteArrayOf(127, 0, 0, 1, 0, 99)
        val badToo = byteArrayOf(169.toByte(), 254.toByte(), 1, 1, 0, 99)
        HttpOrigin { HttpOrigin.announce(bad, badToo, byteArrayOf(5, 6, 7, 1, 0, 99)) }.use { tracker ->
            UdpSink.dhtNode(bad, badToo, byteArrayOf(5, 6, 7, 2, 0, 99)).use { node ->
                FakeSocks5(mapOf("t.example:80" to tracker.port, "9.9.9.9:7" to node.port)).use { proxy ->
                    val engine = engine(scope, dht = true) {
                        setBool(BoolSetting.SSRF_MITIGATION, true)
                        proxy(ProxyType.SOCKS5, proxy.port)
                    }
                    engine.start()
                    engine.bootstrapDht(listOf(HostPort("9.9.9.9", 7)))
                    val torrent = testTorrent(data, listOf(listOf("http://t.example/announce")))
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    until("the good peer of the tracker") { "5.6.7.1:99" in proxy.connects }
                    until("the good peer of the DHT") { "5.6.7.2:99" in proxy.connects }

                    val gossip = FakeDuplex(waitForMore = true, remoteAddress = "9.9.9.8:1")
                    val pex = UtPex.encode(listOf("127.0.0.1", "169.254.1.1", "5.6.7.3").map { UtPex.peerFromIpv4(it, 99)!! })
                    gossip.feed(PeerMessage.Extended(ExtensionHandshake.UT_PEX_ID, pex).encode())
                    val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(3), Handshake.defaultReserved())
                    val peer = scope.launch { session.acceptInbound(gossip, { gossip.end() }, hello) }
                    until("the good peer of the gossip") { "5.6.7.3:99" in proxy.connects }
                    peer.cancel()

                    val found = engine.discoverPeers(torrent.infoHashV1!!, listOf("http://t.example/announce")).peers
                    assertEquals(setOf("5.6.7.1", "5.6.7.2"), found.map { it.host }.toSet())
                    assertTrue(proxy.connects.none { it.startsWith("127.") || it.startsWith("169.") }, "${proxy.connects}")
                    engine.close()
                }
            }
        }
    }

    @Test
    fun aPrivateTorrentIgnoresGossip() = engineTest { scope ->
        FakeSocks5().use { proxy ->
            val engine = engine(scope) { proxy(ProxyType.SOCKS5, proxy.port) }
            engine.start()
            for (private in listOf(false, true)) {
                val torrent = testTorrent(data, private = private)
                val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                val address = if (private) "5.6.7.2" else "5.6.7.1"
                val gossip = FakeDuplex(waitForMore = true, remoteAddress = "9.9.9.8:1")
                gossip.feed(PeerMessage.Extended(ExtensionHandshake.UT_PEX_ID, UtPex.encode(listOf(UtPex.peerFromIpv4(address, 99)!!))).encode())
                val hello = Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(3), Handshake.defaultReserved())
                val peer = scope.launch { session.acceptInbound(gossip, { gossip.end() }, hello) }
                if (!private) until("the public one to connect") { "$address:99" in proxy.connects } else delay(300)
                peer.cancel()
            }
            assertTrue("5.6.7.2:99" !in proxy.connects)
            engine.close()
        }
    }

    @Test
    fun aUdpTrackerHasToBeWhereATrackerCanBe() = engineTest { scope ->
        UdpSink().use { udp ->
            val engine = engine(scope) { setBool(BoolSetting.SSRF_MITIGATION, true) }
            engine.start()
            // as an address, and as a name that leads there
            val trackers = listOf("127.0.0.1", "localhost", "[::1]").map { listOf("udp://$it:${udp.port}/announce") }
            val torrent = testTorrent(data, trackers)
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            val errors = ArrayList<TrackerErrorAlert>()
            until("three errors") { errors += engine.popAlerts().filterIsInstance<TrackerErrorAlert>(); errors.size >= 3 }
            engine.discoverPeers(torrent.infoHashV1!!, trackers.flatten())
            assertEquals(0, udp.received.size)
            engine.close()
        }
    }

    @Test
    fun aPrivateTorrentStaysOutOfTheDhtForGood() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val engine = engine(scope, dht = true)
            engine.dhtMaintainIntervalMs = 5
            engine.start()
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            val secret = testTorrent(data, private = true)
            val public = testTorrent(data)
            engine.addTorrent(secret, InMemoryDiskIo(secret.storage))
            engine.addTorrent(public, InMemoryDiskIo(public.storage))
            fun announces(hash: ByteArray) = node.received.map { String(it.data, Charsets.ISO_8859_1) }
                .count { "announce_peer" in it && String(hash, Charsets.ISO_8859_1) in it }
            until("several rounds of announces") { announces(public.infoHashV1!!.toByteArray()) >= 3 }
            assertTrue(node.received.none { String(secret.infoHashV1!!.toByteArray(), Charsets.ISO_8859_1) in String(it.data, Charsets.ISO_8859_1) })
            engine.close()
        }
    }

    @Test
    fun aTorrentThatWasThereBeforeTheDhtIsSearchedForOnceItKnowsANode() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val engine = engine(scope, dht = true) // one tick takes a minute
            engine.start()
            val torrent = testTorrent(data)
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            fun asked() = node.received.any { "get_peers" in String(it.data, Charsets.ISO_8859_1) }
            assertTrue(!asked())
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            until("a search") { asked() }
            engine.close()
        }
    }

    @Test
    fun aPrivateTorrentFromAMagnetLinkUsesOnlyThePeersOfItsTrackers() = engineTest { scope ->
        val torrent = testTorrent(data, private = true)
        MetadataPeer(torrent).use { peer ->
            val address = byteArrayOf(127, 0, 0, 1, (peer.port shr 8).toByte(), peer.port.toByte())
            val node = UdpSink.dhtNode(address)
            for (tracked in listOf(false, true)) {
                HttpOrigin { if (tracked) HttpOrigin.announce(address) else HttpOrigin.announce() }.use { tracker ->
                    val engine = engine(scope, dht = true)
                    engine.start()
                    engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
                    val link = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}&tr=http://127.0.0.1:${tracker.port}/announce")
                    val session = assertNotNull(engine.addMagnet(link) { InMemoryDiskIo(it.storage) })
                    if (tracked) until("the peer") { session.numPeers() == 1 }
                    else {
                        val calls = peer.calls.size
                        delay(500)
                        assertEquals(0, session.numPeers())
                        assertEquals(calls, peer.calls.size)
                    }
                    engine.close()
                }
            }
            node.close()
        }
    }

    /** Sends the metadata of a private torrent, which our own sessions do not. */
    private class MetadataPeer(private val torrent: TorrentInfo) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val calls = CopyOnWriteArrayList<Socket>()
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val call = server.accept().also { calls += it }
                        thread(isDaemon = true) { runCatching { answer(call) }.onFailure { call.close() } }
                    }
                }
            }
        }

        private fun answer(call: Socket) {
            val input = DataInputStream(call.getInputStream())
            val hello = ByteArray(Handshake.LENGTH).also(input::readFully)
            check(hello[0].toInt() == 19) { "it wants encryption" }
            val out = call.getOutputStream()
            out.write(Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(7), Handshake.defaultReserved()).encode())
            out.write(PeerMessage.Extended(0, "d1:md11:ut_metadatai7ee13:metadata_sizei${torrent.infoSize}ee".encodeToByteArray()).encode())
            while (true) {
                val message = ByteArray(input.readInt()).also(input::readFully)
                if (message.size < 2 || message[0].toInt() != 20 || message[1].toInt() != 7) continue
                out.write(PeerMessage.Extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeData(0, torrent.infoSize.toLong(), torrent.infoBytes(0, torrent.infoSize))).encode())
            }
        }

        override fun close() {
            server.close()
            calls.forEach { it.close() }
        }
    }

    @Test
    fun aGatewayThatMissesOneRequestDoesNotTakeThePort() = engineTest { scope ->
        var answering = true
        val gateway = UdpSink { ask ->
            when {
                !answering -> null
                ask[1].toInt() == 0 -> byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
                else -> ByteArray(16).also {
                    it[1] = (ask[1] + 128).toByte()
                    ask.copyInto(it, 8, 4, 6)
                    it[10] = (7001 shr 8).toByte(); it[11] = 7001.toByte()
                    it[14] = 1 // 256 seconds
                }
            }
        }
        gateway.use {
            HttpOrigin { HttpOrigin.announce() }.use { origin ->
                val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings(), gateway = "127.0.0.1")
                engine.natPmpPort = gateway.port
                engine.minLeaseRefreshMs = 100
                engine.start()
                val url = "http://127.0.0.1:${origin.port}/announce"
                suspend fun port(): String? {
                    engine.discoverPeers(testTorrent(data).infoHashV1!!, listOf(url))
                    return origin.requests.last().query("port")
                }
                until("the mapping") { port() == "7001" }
                answering = false
                val asked = gateway.received.size
                delay(1500)
                assertEquals("7001", port(), "the lease has minutes left")
                answering = true
                // The router hears about it before we stop talking to it.
                engine.applySettings(SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, true) })
                assertTrue(gateway.received.drop(asked).count { it.data.size == 12 && it.data.copyOfRange(6, 12).all { b -> b == 0.toByte() } } >= 2)
                engine.close()
            }
        }
    }
}
