package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.TorrentSession
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A torrent opens a UDP socket for each announce round, and closes it however the round ends. */
class TrackerSocketTest {

    /** A tracker on loopback that remembers which ports it was asked from. */
    private class Tracker(private val answers: Boolean) : AutoCloseable {
        private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val clientPorts: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val url = "udp://127.0.0.1:${socket.localPort}/announce"

        init {
            thread(isDaemon = true) {
                val packet = DatagramPacket(ByteArray(2048), 2048)
                while (true) {
                    try { socket.receive(packet) } catch (_: Exception) { break }
                    clientPorts += packet.port
                    if (!answers) continue
                    val ask = ByteBuffer.wrap(packet.data)
                    val action = ask.getInt(8)
                    val reply = ByteBuffer.allocate(20).putInt(action).putInt(ask.getInt(12)).putInt(if (action == 0) 7 else 1800)
                    socket.send(DatagramPacket(reply.array(), if (action == 0) 16 else 20, packet.socketAddress))
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun torrent(url: String): TorrentInfo {
        val info = Entry.dict().apply {
            this["name"] = Entry.of("t")
            this["piece length"] = Entry.of(16384L)
            this["length"] = Entry.of(5L)
            this["pieces"] = Entry.of(Hasher.hash(ByteArray(5)).toByteArray())
        }
        return TorrentInfo.parse(Bencode.encode(Entry.dict().apply {
            this["announce"] = Entry.of(url)
            this["info"] = info
        }))
    }

    private fun isFree(port: Int) = try {
        DatagramSocket(InetSocketAddress("0.0.0.0", port)).close()
        true
    } catch (_: BindException) {
        false
    }

    /**
     * A selector with nothing to do keeps a closed socket until something else happens. It has to end
     * first, and that does not close a socket which nobody has closed.
     */
    private suspend fun assertAllClosed(tracker: Tracker, network: NetworkRuntime, atLeast: Int) = withTimeout(20_000) {
        network.close()
        val left = tracker.clientPorts.toMutableSet()
        assertTrue(left.size >= atLeast, "only ${left.size} sockets seen")
        while (true) {
            left.removeAll(::isFree) // once is enough, since another program may take the port after that
            if (left.isEmpty()) break
            delay(20)
        }
    }

    private fun session(tracker: Tracker, network: NetworkRuntime, scope: CoroutineScope): TorrentSession {
        val torrent = torrent(tracker.url)
        return TorrentSession(
            torrent, InMemoryDiskIo(torrent.storage), network, scope,
            settings = SettingsPack().apply { setBool(BoolSetting.SSRF_MITIGATION, false) }, // a tracker on loopback
        )
    }

    @Test
    fun answered_rounds_close_their_socket() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        Tracker(answers = true).use { tracker ->
            val network = NetworkRuntime(scope.coroutineContext)
            val session = session(tracker, network, scope)
            session.start()
            repeat(5) { session.pause(); session.resume() }
            session.close()
            assertAllClosed(tracker, network, atLeast = 5)
        }
        scope.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun a_cancelled_round_closes_its_socket() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        Tracker(answers = false).use { tracker ->
            val network = NetworkRuntime(scope.coroutineContext)
            val session = session(tracker, network, scope)
            val start = scope.launch { session.start() }
            while (tracker.clientPorts.isEmpty()) delay(10)
            session.cancel()
            start.join()
            assertAllClosed(tracker, network, atLeast = 1)
        }
        scope.coroutineContext.job.cancelAndJoin()
    }
}
