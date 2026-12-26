package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What makes a web seed fast: few connections, long requests, and more than one at a time. */
class WebSeedSpeedTest {
    /** Serves [file] and keeps connections open, for [each] requests at most. `/moved` leads to `/file`. */
    private class Origin(private val file: ByteArray, private val each: Int = Int.MAX_VALUE) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val connections = AtomicInteger()
        val busy = AtomicInteger()
        val mostBusy = AtomicInteger()
        val requests = CopyOnWriteArrayList<Pair<String, Int>>()

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    connections.incrementAndGet()
                    thread(isDaemon = true) { runCatching { socket.use { s -> repeat(each) { serve(DataInputStream(s.getInputStream()), s.getOutputStream()) } } } }
                }
            }
        }

        private fun serve(input: DataInputStream, output: java.io.OutputStream) {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readByte().toInt().toChar())
            val path = head.split(' ')[1]
            val (first, last) = head.lines().first { it.startsWith("Range: bytes=") }.removePrefix("Range: bytes=").split('-').map { it.toInt() }
            requests += path to last - first + 1
            if (path == "/moved") {
                output.write("HTTP/1.1 302 Found\r\nLocation: /file\r\nContent-Length: 0\r\n\r\n".toByteArray())
                return
            }
            mostBusy.accumulateAndGet(busy.incrementAndGet(), ::maxOf)
            Thread.sleep(20)
            busy.decrementAndGet()
            output.write("HTTP/1.1 206 Partial Content\r\nContent-Length: ${last - first + 1}\r\nContent-Range: bytes $first-$last/${file.size}\r\n\r\n".toByteArray())
            output.write(file, first, last - first + 1)
        }

        override fun close() = server.close()
    }

    private val data = ScriptedPeer.data(12 * 1024 * 1024)

    private fun download(origin: Origin, path: String, change: SettingsPack.() -> Unit = {}) = engineTest { scope ->
        val torrent = testTorrent(data, webSeeds = listOf("http://127.0.0.1:${origin.port}$path"))
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings(change)).also { it.start() }
        val disk = InMemoryDiskIo(torrent.storage)
        val session = engine.addTorrent(torrent, disk)
        until("the download") { session.isSeeding() }
        assertContentEquals(data, disk.snapshot().copyOf(data.size))
        engine.close()
    }

    @Test
    fun aFewConnectionsCarryLongRequests() = Origin(data).use { origin ->
        download(origin, "/file")
        assertTrue(origin.connections.get() <= 5, "${origin.connections} connections")
        assertTrue(origin.requests.maxOf { it.second } > 32 * 1024, "none was longer than a piece")
        assertTrue(origin.requests.size < torrentPieces / 4, "${origin.requests.size} requests")
        assertTrue(origin.mostBusy.get() > 1, "one after the other")
    }

    @Test
    fun aRedirectIsRememberedAndAClosedConnectionReplaced() = Origin(data, each = 2).use { origin ->
        download(origin, "/moved")
        val moved = origin.requests.count { it.first == "/moved" }
        assertTrue(moved in 1..5 && moved < origin.requests.size, "asked $moved times")
        assertEquals(setOf("/moved", "/file"), origin.requests.map { it.first }.toSet())
    }

    @Test
    @Proves(IntSetting.URLSEED_PIPELINE_SIZE)
    fun aServerGetsAsManyRequestsAtATimeAsAllowed() = Origin(data).use { origin ->
        download(origin, "/file") { setInt(IntSetting.URLSEED_PIPELINE_SIZE, 1) }
        assertEquals(1, origin.mostBusy.get())
        assertEquals(1, origin.connections.get())
    }

    @Test
    @Proves(IntSetting.URLSEED_MAX_REQUEST_BYTES)
    fun requestsGrowNoLongerThanAllowed() = Origin(data).use { origin ->
        download(origin, "/file") { setInt(IntSetting.URLSEED_MAX_REQUEST_BYTES, 128 * 1024) }
        assertTrue(origin.requests.all { it.second <= 128 * 1024 }, "${origin.requests}")
    }

    private val torrentPieces = data.size / (32 * 1024)
}
