package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.FakeSocks5
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.tracker.PeerEndpoint
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import java.net.ConnectException
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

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
            engine.shutdownGraceful()
        }
    }

    @Test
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
                        assertTrue("KT" !in tracker.requests.first().query("peer_id")!!)
                        // nobody can connect to us
                        assertFailsWith<ConnectException> { Socket("127.0.0.1", engine.boundListenPort).close() }
                        engine.shutdown()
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
                engine.bootstrapDht(listOf("127.0.0.1" to udp.port))
                session.connect(listOf(PeerEndpoint("127.0.0.1", origin.port)))
                engine.discoverPeers(torrent.infoHashV1!!, listOf("http://$at/announce", "udp://127.0.0.1:${udp.port}/announce"))
                delay(500)
                assertEquals(0, origin.requests.size)
                assertEquals(0, udp.received.size)
                engine.shutdown()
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
            engine.bootstrapDht(listOf("127.0.0.1" to udp.port))
            assertEquals(0, udp.received.size)
            engine.shutdown()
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
            engine.shutdown()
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
            engine.shutdown()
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
                    suspend fun ask() = withTimeoutOrNull(1000) { engine.bootstrapDht(listOf("127.0.0.1" to node.port)) }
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
                    engine.shutdown()
                }
            }
        }
    }

    @Test
    fun aPrivateTorrentStaysOutOfTheDht() = engineTest { scope ->
        UdpSink.dhtNode().use { node ->
            val engine = engine(scope, dht = true)
            engine.start()
            engine.bootstrapDht(listOf("127.0.0.1" to node.port))
            fun mentions(hash: ByteArray) = node.received.any { String(hash, Charsets.ISO_8859_1) in String(it.data, Charsets.ISO_8859_1) }

            val secret = testTorrent(data, private = true)
            val public = testTorrent(data)
            engine.addTorrent(secret, InMemoryDiskIo(secret.storage))
            engine.addTorrent(public, InMemoryDiskIo(public.storage))
            until("the public torrent in the DHT") { mentions(public.infoHashV1!!.toByteArray()) }
            delay(300)
            assertTrue(!mentions(secret.infoHashV1!!.toByteArray()))
            engine.shutdown()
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
            engine.shutdownGraceful()
        }
    }

    @Test
    fun theGatewaysPortIsTheOneAnnounced() = engineTest { scope ->
        var external = 7001
        val gateway = UdpSink(port = 5351) { ask ->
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
                engine.shutdownGraceful()
                // both mappings are taken back
                assertEquals(2, gateway.received.count { it.data.size == 12 && it.data.copyOfRange(6, 12).all { b -> b == 0.toByte() } })
            }
        }
    }
}
