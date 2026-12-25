package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What goes wrong with a proxy that is silent, and with peers, is told as what it is. */
class FailureKindsTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val data = ScriptedPeer.data(40_000)

    private fun engine(scope: CoroutineScope, dht: Boolean = false, change: SettingsPack.() -> Unit = {}) =
        KiteTorrentEngine(
            scope, listenPort = 0, enableDht = dht,
            settings = localSettings { change() },
        )

    /** A port on which nobody answers a SYN, because its queue is full. */
    private class BlackHole : AutoCloseable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val server = ServerSocket(0, 1, loopback)
        private val held = ArrayList<Socket>()
        val port: Int get() = server.localPort

        init {
            for (i in 0 until 8) {
                val socket = Socket().also { held += it }
                if (runCatching { socket.connect(InetSocketAddress(loopback, port), 300) }.isFailure) break
            }
        }

        override fun close() {
            held.forEach { it.close() }
            server.close()
        }
    }

    private fun SettingsPack.proxy(port: Int) {
        setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
        setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
        setInt(IntSetting.PROXY_PORT, port)
    }

    @Test
    fun aProxyThatDoesNotEvenAnswerTheCall() = engineTest { scope ->
        BlackHole().use { hole ->
            val engine = engine(scope, dht = true) { proxy(hole.port) }
            engine.start()
            assertEquals(PartState.FAILED, engine.status().udp.state)
            assertEquals(FailureKind.PROXY, engine.failures.value.getValue(Area.PROXY).last.kind)
            assertNotNull(engine.proxyError)
            // Everybody who needs the proxy gets an exception, and none that ends the own coroutine.
            val torrent = testTorrent(data, listOf(listOf("udp://127.0.0.1:9/announce"), listOf("https://127.0.0.1:1/announce")))
            assertFailsWith<EngineException> { engine.scrape(torrent.infoHashV1!!, listOf("udp://127.0.0.1:9/announce")) }
            // The second tier has its turn, although the first one cannot be asked.
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            until("both trackers", 30_000) { (engine.failures.value[Area.TRACKER]?.count ?: 0) >= 3 }
            assertTrue(engine.failures.value.getValue(Area.PROXY).count >= 2, "the proxy is asked again")
            engine.close()
        }
    }

    @Test
    fun aProxyThatIsStillBeingAsked() = engineTest { scope ->
        ServerSocket(0, 50, loopback).use { silent ->
            val engine = engine(scope, dht = true)
            engine.start()
            assertEquals(PartState.WORKING, engine.status().udp.state)
            val change = scope.launch { engine.applySettings(SettingsPack().apply { proxy(silent.localPort) }) }
            until("the change") { engine.status().udp.state == PartState.WAITING }
            assertFalse(change.isCompleted)
            engine.close()
        }
    }

    /** Leaves in the middle of being sent blocks. */
    private fun leaving(reset: Boolean) = engineTest { scope ->
        val piece = 256 * 1024
        val data = ScriptedPeer.data(16 * 1024 * 1024)
        val torrent = testTorrent(data, pieceLength = piece)
        val engine = engine(scope)
        engine.start()
        val disk = InMemoryDiskIo(torrent.storage)
        for (p in 0 until torrent.storage.numPieces) disk.write(p, 0, data.copyOfRange(p * piece, (p + 1) * piece))
        val session = engine.addTorrent(torrent, disk)
        until("seeding") { session.state == TorrentState.SEEDING }
        repeat(5) { n ->
            Socket().use { socket ->
                socket.receiveBufferSize = 8 * 1024
                socket.connect(InetSocketAddress(loopback, engine.boundListenPort))
                if (reset) socket.setSoLinger(true, 0)
                val out = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                out.write(Handshake.encode(torrent.infoHashV1!!, PeerId.of(ByteArray(20) { (n + 1).toByte() }), Handshake.defaultReserved()))
                input.readFully(ByteArray(68))
                out.write(PeerMessage.HaveNone.encode() + PeerMessage.Interested.encode())
                while (true) {
                    val message = ByteArray(input.readInt()).also(input::readFully)
                    if (message.isNotEmpty() && message[0].toInt() == 1) break // unchoked
                }
                for (p in 0 until 60) for (b in 0 until 16) out.write(PeerMessage.Request(p, b * 16384, 16384).encode())
                input.readFully(ByteArray(20_000))
                delay(200) // until everything in between is full
            }
        }
        until("the last one to go") { session.numPeers() == 0 }
        assertTrue(engine.failures.value.isEmpty(), "${engine.failures.value}")
        engine.close()
    }

    @Test
    fun aPeerThatHangsUpHasBrokenNoRule() = leaving(reset = false)

    @Test
    fun aPeerThatIsGoneAllOfASuddenHasBrokenNoRule() = leaving(reset = true)

    private fun KiteTorrentEngine.only(area: Area, kind: FailureKind, vararg secrets: String) {
        val said = failures.value
        assertEquals(setOf(area), said.keys, "$said")
        assertEquals(kind, said.getValue(area).last.kind, "$said")
        for (secret in secrets) assertFalse(secret in "$said", "$said")
    }

    @Test
    fun aPeerWithAnotherTorrent() = engineTest { scope ->
        val torrent = testTorrent(data)
        val other = Hasher.hash(byteArrayOf(1))
        ServerSocket(0, 50, loopback).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use {
                        DataInputStream(it.getInputStream()).readFully(ByteArray(68))
                        it.getOutputStream().write(Handshake.encode(other, PeerId.of(ByteArray(20) { 7 }), Handshake.defaultReserved()))
                        it.getInputStream().read()
                    }
                }
            }
            val engine = engine(scope) { setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_DISABLED) }
            engine.start()
            val at = listOf(HostPort("127.0.0.1", server.localPort))
            engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).connect(at)
            until("the failure") { engine.failures.value.isNotEmpty() }
            engine.only(Area.PEER_HANDSHAKE, FailureKind.PROTOCOL, other.toHex(), torrent.infoHashV1!!.toHex(), "127.0.0.1")
            engine.close()
        }
    }

    @Test
    @Proves(IntSetting.PEER_TIMEOUT)
    fun aPeerThatSaysNothingAnyMore() = engineTest { scope ->
        val torrent = testTorrent(data)
        val engine = engine(scope) { setInt(IntSetting.PEER_TIMEOUT, 1) }
        engine.start()
        val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        until("downloading") { session.state == TorrentState.DOWNLOADING }
        call(engine, torrent.infoHashV1!!).use {
            until("the failure") { engine.failures.value.isNotEmpty() }
            engine.only(Area.PEER, FailureKind.PROTOCOL, "127.0.0.1", "${it.localPort}")
        }
        engine.close()
    }

    private fun call(engine: KiteTorrentEngine, infoHash: Sha1Hash) = Socket(loopback, engine.boundListenPort).also {
        it.getOutputStream().write(Handshake.encode(infoHash, PeerId.of(ByteArray(20) { 7 }), Handshake.defaultReserved()))
    }

    @Test
    fun aCallForATorrentThatIsNotHere() = engineTest { scope ->
        val engine = engine(scope)
        engine.start()
        val hash = Hasher.hash(byteArrayOf(1))
        call(engine, hash).use {
            until("the failure") { engine.failures.value.isNotEmpty() }
            engine.only(Area.INBOUND, FailureKind.REFUSED, hash.toHex())
        }
        engine.close()
    }

    @Test
    @Proves(IntSetting.UPNP_LEASE_DURATION, BoolSetting.ENABLE_UPNP)
    fun aRouterThatIsSilentIsAskedAgainWithinTheLease() = engineTest { scope ->
        val settings = localSettings { setInt(IntSetting.UPNP_LEASE_DURATION, 2); setBool(BoolSetting.ENABLE_UPNP, true) }
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = settings)
        engine.minLeaseRefreshMs = 100
        engine.start()
        until("two failures", 20_000) { (engine.failures.value[Area.PORT_MAPPING]?.count ?: 0) >= 2 }
        assertTrue(engine.status().upnp.state != PartState.OFF)
        engine.close()
        val without = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings { setBool(BoolSetting.ENABLE_UPNP, false) })
        without.start()
        delay(3_000)
        assertEquals(PartState.OFF to null, without.status().upnp.state to without.failures.value[Area.PORT_MAPPING])
        without.close()
    }
}
