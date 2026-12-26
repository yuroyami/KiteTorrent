package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UrlRules
import io.github.yuroyami.kitetorrent.session.peer.WebSeed
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Downloads whose only source is an HTTP server. */
class WebSeedDownloadTest {
    private val data = ScriptedPeer.data(100_000)

    @Test
    fun aWholeTorrentComesFromAWebSeedAlone() = engineTest { scope ->
        HttpOrigin { HttpOrigin.range(it, data) }.use { origin ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val torrent = testTorrent(data, webSeeds = listOf("http://127.0.0.1:${origin.port}/dir/"))
            val disk = InMemoryDiskIo(torrent.storage)
            val session = engine.addTorrent(torrent, disk)
            until("the download") { session.isSeeding() }
            assertContentEquals(data, disk.snapshot().copyOf(data.size))
            assertTrue(origin.requests.all { it.path == "/dir/t.bin" })
            engine.close()
        }
    }

    @Test
    fun moreSeedsThanConnectionsShareThemAndKeepTheOrder() = engineTest { scope ->
        val large = ScriptedPeer.data(4 * 1024 * 1024)
        HttpOrigin { request -> Thread.sleep(20); HttpOrigin.range(request, large) }.use { origin ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings {
                setInt(IntSetting.MAX_WEB_SEED_CONNECTIONS, 2)
                setInt(IntSetting.URLSEED_MAX_REQUEST_BYTES, 256 * 1024)
                setInt(IntSetting.URLSEED_PIPELINE_SIZE, 1)
            })
            engine.start()
            val torrent = testTorrent(large, webSeeds = List(6) { "http://127.0.0.1:${origin.port}/$it.bin" }, pieceLength = 64 * 1024)
            val session = engine.addTorrent(TorrentAddSpec(torrent, { InMemoryDiskIo(it.storage) }, options = TorrentRuntimeOptions(sequentialDownload = true)))
            until("the download") { session.isSeeding() }
            val requests = origin.requests.toList()
            val each = requests.groupingBy { it.path }.eachCount()
            assertTrue(each.size == 6 && each.values.max() - each.values.min() <= 3, "$each")
            // Whoever waits holds no block back, so at most the two that ask at the same time are out of order.
            val starts = requests.map { it.headers.getValue("range").substringAfter('=').substringBefore('-').toLong() }
            val run = 4L * 64 * 1024
            for (i in 1 until starts.size) assertTrue(starts[i] >= starts[i - 1] - run, "$starts")
            engine.close()
        }
    }

    @Test
    fun aPausedTorrentAsksNoMore() = engineTest { scope ->
        HttpOrigin { null }.use { origin ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val torrent = testTorrent(data, webSeeds = listOf("http://127.0.0.1:${origin.port}/t.bin"))
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            engine.awaitAlert<UrlSeedAlert>()
            session.pause()
            val asked = origin.requests.size
            delay(300)
            assertEquals(asked, origin.requests.size)
            engine.close()
        }
    }

    /** Fetch 1000 bytes at 500 from a server that answers with [answer]. */
    private fun fetch(rules: UrlRules = UrlRules(publicOnly = false), answer: (HttpOrigin.Request) -> ByteArray?): ByteArray = runBlocking {
        HttpOrigin(answer).use { origin ->
            val network = NetworkRuntime(Dispatchers.IO)
            try {
                val torrent = testTorrent(data)
                WebSeed(HttpFetcher(null, network) { rules }, "http://127.0.0.1:${origin.port}/t.bin", torrent) { 5000 }.fetchBlock(0, 500, 1000)
            } finally {
                network.close()
            }
        }
    }

    @Test
    fun aServerMayBeSlowButNotSilent() = runBlocking {
        val answer = "HTTP/1.1 206 Partial Content\r\nContent-Length: 1000\r\nContent-Range: bytes 500-1499/100000\r\n\r\n".encodeToByteArray()
        for (stalls in listOf(false, true)) ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    val out = server.accept().getOutputStream()
                    out.write(answer)
                    // 1.5 seconds in all, or an end after half of it
                    for (i in 0 until if (stalls) 5 else 10) { out.write(data, 500 + i * 100, 100); Thread.sleep(150) }
                    Thread.sleep(20_000)
                }
            }
            val network = NetworkRuntime(Dispatchers.IO)
            try {
                val seed = WebSeed(HttpFetcher(null, network) { UrlRules(publicOnly = false) }, "http://127.0.0.1:${server.localPort}/t.bin", testTorrent(data)) { 700 }
                val start = System.nanoTime()
                val result = runCatching { seed.fetchBlock(0, 500, 1000) }
                if (!stalls) assertContentEquals(data.copyOfRange(500, 1500), result.getOrThrow())
                else {
                    assertTrue(result.isFailure)
                    assertTrue(System.nanoTime() - start < 5_000_000_000)
                }
            } finally {
                network.close()
            }
        }
    }

    @Test
    fun onlyExactlyTheRangeAskedForIsTaken() {
        val part = data.copyOfRange(500, 1500)
        assertContentEquals(part, fetch { HttpOrigin.range(it, data) })
        fun partial(body: ByteArray, range: String?) =
            HttpOrigin.ok(body, "206 Partial Content", *listOfNotNull(range?.let { "Content-Range: $it" }).toTypedArray())
        assertFails { fetch { HttpOrigin.ok(data) } } // it ignores ranges, and this is not the file's start
        assertFails { fetch { HttpOrigin.ok(part) } }
        assertFails { fetch { partial(part, "bytes 0-999/100000") } }
        assertFails { fetch { partial(part, "bytes 500-1499/99999") } }
        assertFails { fetch { partial(part, null) } }
        assertFails { fetch { partial(part.copyOf(999), "bytes 500-1499/100000") } }
        assertFails { fetch { partial(part.copyOf(1001), "bytes 500-1499/100000") } }
        assertFails { fetch { HttpOrigin.ok(ByteArray(0), "404 Not Found") } }
        assertContentEquals(part, fetch {
            "HTTP/1.1 206 x\r\nContent-Range: bytes 500-1499/100000\r\nTransfer-Encoding: chunked\r\n\r\n3e8\r\n".encodeToByteArray() +
                part + "\r\n0\r\n\r\n".encodeToByteArray()
        })
    }

    @Test
    fun aRedirectIsFollowedUnlessItLeadsToAPrivatePlace() = runBlocking {
        val network = NetworkRuntime(Dispatchers.IO)
        try {
            HttpOrigin { HttpOrigin.range(it, data) }.use { target ->
                HttpOrigin { HttpOrigin.ok(ByteArray(0), "302 Found", "Location: http://127.0.0.1:${target.port}/x") }.use { origin ->
                    val torrent = testTorrent(data)
                    val url = "http://127.0.0.1:${origin.port}/t.bin"
                    WebSeed(HttpFetcher(null, network) { UrlRules(publicOnly = false) }, url, torrent) { 5000 }.fetchBlock(0, 0, 10)
                    assertEquals(1, target.requests.size)

                    // the rules let the first one pass and are strict from then on
                    var asked = 0
                    val rules = { UrlRules(publicOnly = asked++ > 0) }
                    assertFails { WebSeed(HttpFetcher(null, network, rules = rules), url, torrent) { 5000 }.fetchBlock(0, 0, 10) }
                    assertEquals(1, target.requests.size)
                }
            }
            HttpOrigin { HttpOrigin.range(it, data) }.use { origin ->
                assertFails { WebSeed(HttpFetcher(null, network) { UrlRules() }, "http://127.0.0.1:${origin.port}/t.bin", testTorrent(data)) { 5000 }.fetchBlock(0, 0, 10) }
                assertEquals(0, origin.requests.size)
            }
        } finally {
            network.close()
        }
    }

    @Test
    fun padFilesAreFilledInAndNotAskedFor() = engineTest { scope ->
        val a = data.copyOf(20_000)
        val b = data.copyOfRange(20_000, 60_000)
        fun file(name: String, size: Int, attr: String? = null) = Entry.dict().apply {
            if (attr != null) this["attr"] = Entry.of(attr)
            this["length"] = Entry.of(size.toLong())
            this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
        }
        val pad = 32 * 1024 - a.size
        val torrentOf = { url: String ->
            testTorrent(a + ByteArray(pad) + b, webSeeds = listOf(url), files = listOf(file("a", a.size), file("pad", pad, "p"), file("b", b.size)), name = "dir")
        }
        HttpOrigin { HttpOrigin.range(it, if (it.path.endsWith("/a")) a else b) }.use { origin ->
            val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
            engine.start()
            val torrent = torrentOf("http://127.0.0.1:${origin.port}/")
            val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            until("the download") { session.isSeeding() }
            assertEquals(setOf("/dir/a", "/dir/b"), origin.requests.map { it.path }.toSet())
            engine.close()
        }
    }

    @Test
    fun trackerTiersFailOverAndRecover() = engineTest { scope ->
        var up = false
        fun answer() = if (up) HttpOrigin.announce() else null
        HttpOrigin { answer() }.use { one ->
            HttpOrigin { answer() }.use { two ->
                HttpOrigin { HttpOrigin.announce() }.use { other ->
                    fun url(o: HttpOrigin) = "http://127.0.0.1:${o.port}/announce"
                    val torrent = testTorrent(data, listOf(listOf(url(one), url(two)), listOf(url(other))))
                    val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
                    engine.start()
                    val session = engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
                    engine.awaitAlert<TrackerErrorAlert>()
                    // the whole first tier was tried, and the second one as well
                    until("all") { one.requests.size == 1 && two.requests.size == 1 && other.requests.size == 1 }
                    up = true
                    session.pause()
                    session.resume()
                    // one of the tier is enough now, and it hears of the start although the first try failed
                    val events = (one.requests.drop(1) + two.requests.drop(1)).map { it.query("event") }
                    assertEquals(listOf<String?>("started"), events)
                    assertEquals(listOf<String?>("started", "stopped", "started"), other.requests.map { it.query("event") })
                    assertEquals(data.size.toString(), other.requests.last().query("left"))
                    engine.close()
                }
            }
        }
    }
}
