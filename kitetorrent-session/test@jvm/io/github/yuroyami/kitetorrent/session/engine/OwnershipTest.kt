package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.cookies.CookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Cookie
import io.ktor.http.Url
import io.ktor.utils.io.InternalAPI
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job

/** What the engine owns is closed once, and what it has borrowed never. */
class OwnershipTest {
    private val data = ScriptedPeer.data(100_000)
    private val torrent = testTorrent(data, listOf(listOf("https://127.0.0.1:1/announce"))) // so that the client is used

    /** A ktor engine that only counts. */
    private class Counting : HttpClientEngineFactory<HttpClientEngineConfig> {
        val made = AtomicInteger()
        val closed = AtomicInteger()

        override fun create(block: HttpClientEngineConfig.() -> Unit) = object : HttpClientEngineBase("counting") {
            override val config = HttpClientEngineConfig()

            init {
                made.incrementAndGet()
            }

            @InternalAPI
            override suspend fun execute(data: HttpRequestData): HttpResponseData = throw IOException("this one cannot do anything")

            override fun close() {
                closed.incrementAndGet()
                super.close()
            }
        }
    }

    private suspend fun lifeOf(scope: CoroutineScope, https: HttpsClient, disk: SpyDisk) {
        val engine = KiteTorrentEngine(scope, listenPort = 0, https = https, settings = localSettings())
        engine.start()
        engine.addTorrent(torrent, disk)
        engine.close()
        engine.close()
    }

    @Test
    fun anOwnedClientIsClosedOnce() = engineTest { scope ->
        val factory = Counting()
        val disk = SpyDisk(torrent)
        val https = HttpsClient.owned(HttpClient(factory))
        lifeOf(scope, https, disk)
        assertEquals(1 to 1, factory.made.get() to factory.closed.get())
        assertEquals(1, disk.closes.get())
        assertFailsWith<IllegalStateException>("it has one owner") { KiteTorrentEngine(scope, https = https) }

        // an engine that was never started, and one whose scope ends
        KiteTorrentEngine(scope, https = HttpsClient.owned(HttpClient(factory)), settings = localSettings()).close()
        assertEquals(2, factory.closed.get())
        val own = CoroutineScope(scope.coroutineContext + Job())
        KiteTorrentEngine(own, listenPort = 0, https = HttpsClient.owned(HttpClient(factory)), settings = localSettings()).start()
        own.cancel()
        own.coroutineContext.job.join()
        assertEquals(3, factory.closed.get())
    }

    @Test
    fun aBorrowedClientStaysOpen() = engineTest { scope ->
        val factory = Counting()
        HttpClient(factory).use { client ->
            repeat(2) { lifeOf(scope, HttpsClient.borrowed(client), SpyDisk(torrent)) }
            // two at the same time, and the same object for both
            val shared = HttpsClient.borrowed(client)
            val engines = List(2) { KiteTorrentEngine(scope, listenPort = 0, https = shared, settings = localSettings()).also { it.start() } }
            for (engine in engines) engine.close()
            assertEquals(1 to 0, factory.made.get() to factory.closed.get())
        }
        assertEquals(1, factory.closed.get())
    }

    /** Our requests share its connections. The last one that is over must not keep them from being closed. */
    @Test
    fun aBorrowedClientCanBeClosedDuringARequest() = engineTest { scope ->
        val closed = AtomicInteger()
        val asked = CompletableDeferred<Unit>()
        val factory = object : HttpClientEngineFactory<HttpClientEngineConfig> {
            override fun create(block: HttpClientEngineConfig.() -> Unit) = object : HttpClientEngineBase("waits") {
                override val config = HttpClientEngineConfig()

                @InternalAPI
                override suspend fun execute(data: HttpRequestData): HttpResponseData {
                    asked.complete(Unit)
                    awaitCancellation()
                }

                override fun close() {
                    closed.incrementAndGet()
                    super.close()
                }
            }
        }
        val client = HttpClient(factory)
        val engine = KiteTorrentEngine(scope, listenPort = 0, https = HttpsClient.borrowed(client), settings = localSettings())
        engine.start()
        val secure = testTorrent(data, listOf(listOf("https://127.0.0.1:1/announce")))
        engine.addTorrent(secure, SpyDisk(secure))
        asked.await()
        client.close()
        engine.close()
        until("the end of the client") { closed.get() == 1 }
    }

    /** As often as an app starts and stops: nothing may be left of an engine that is closed. */
    @Test
    fun manyLivesLeaveNothing() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker -> HttpClient(CIO).use { shared ->
            val announced = testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))
            suspend fun round(n: Int) {
                val https = if (n % 2 == 0) HttpsClient.default() else HttpsClient.borrowed(shared)
                val engine = KiteTorrentEngine(scope, listenPort = 0, enableDht = true, enableUtp = true, https = https, settings = localSettings())
                engine.start()
                val session = engine.addTorrent(announced, SpyDisk(announced))
                assertFailsWith<Exception> { engine.addTorrent(announced, SpyDisk(announced)) }
                if (n % 3 == 0) engine.removeTorrent(session)
                engine.close()
            }
            fun files() = File("/proc/self/fd").list()?.size ?: 0
            repeat(10) { round(it) } // all pools have what they need after this
            delay(500)
            val threads = Thread.activeCount()
            val files = files()
            repeat(30) { round(it) }
            until("the end of the clients") { Thread.activeCount() <= threads + 8 && files() <= files + 8 }
            assertEquals(0, scope.coroutineContext.job.children.count { it.isActive })
        } }
    }

    @Test
    fun theTorrentMovesItsFilesItself() = engineTest { scope ->
        val dir = Files.createTempDirectory("kite").toFile()
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val disk = FileDiskIo(torrent.storage, "$dir/one").also { ScriptedPeer.fill(it, torrent, data) }
        val session = engine.addTorrent(torrent, disk)
        session.renameFile(0, "other/name")
        session.moveStorage("$dir/two")
        assertEquals(mapOf(0 to "other/name"), session.renamedFiles())
        assertTrue(File(dir, "two/other/name").exists())
        val saved = session.saveResumeData()
        assertEquals("$dir/two" to mapOf(0 to "other/name"), saved.savePath to saved.renamedFiles)
        assertFailsWith<IllegalArgumentException> { session.renameFile(1, "x") }
        engine.removeTorrent(session)
        assertFailsWith<TorrentRemovedException> { session.renameFile(0, "x") }
        assertFailsWith<TorrentRemovedException> { session.moveStorage("$dir/three") }
        assertTrue(engine.addTorrent(torrent, FileDiskIo(torrent.storage, saved.savePath), saved).isSeeding())
        engine.close()
        dir.deleteRecursively()
    }

    /** Its plugins are its owner's as well. */
    @Test
    fun whatABorrowedClientUsesStaysOpenToo() = engineTest { scope ->
        val closed = AtomicInteger()
        val cookies = object : CookiesStorage {
            override suspend fun get(requestUrl: Url): List<Cookie> = emptyList()
            override suspend fun addCookie(requestUrl: Url, cookie: Cookie) = Unit
            override fun close() {
                closed.incrementAndGet()
            }
        }
        val factory = Counting()
        val client = HttpClient(factory) { install(HttpCookies) { storage = cookies } }
        lifeOf(scope, HttpsClient.borrowed(client), SpyDisk(torrent))
        assertEquals(0, closed.get())
        client.close()
        assertEquals(1 to 1, closed.get() to factory.closed.get())
    }

    /** This looks to us like a cancellation, which would have ended all announces. */
    @Test
    fun aBorrowedClientThatIsClosedTooEarlyFailsOnlyWhatNeedsIt() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { tracker ->
            val client = HttpClient(CIO)
            val engine = KiteTorrentEngine(scope, listenPort = 0, https = HttpsClient.borrowed(client), settings = localSettings())
            engine.start()
            client.close()
            val url = "https://127.0.0.1:1/announce"
            val both = testTorrent(data, listOf(listOf(url), listOf("http://127.0.0.1:${tracker.port}/announce")))
            engine.addTorrent(both, SpyDisk(both))
            assertEquals(url, engine.awaitAlert<TrackerErrorAlert>().trackerUrl)
            assertEquals(1, tracker.requests.size)
            engine.close()
        }
    }

    @Test
    fun anEngineThatCannotBeMadeLeavesNothing() = engineTest { scope ->
        HttpsClient.owned(HttpClient(Counting())).let { https ->
            val engine = KiteTorrentEngine(scope, https = https, settings = localSettings())
            repeat(5) { assertFailsWith<IllegalStateException> { KiteTorrentEngine(scope, https = https) } }
            engine.close()
        }
        assertEquals(0, scope.coroutineContext.job.children.count { it.isActive })
    }

    @Test
    fun olderResumeDataDoesNotUndoAMove() = engineTest { scope ->
        val dir = Files.createTempDirectory("kite").toFile()
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings())
        engine.start()
        val session = engine.addTorrent(torrent, FileDiskIo(torrent.storage, "$dir/one").also { ScriptedPeer.fill(it, torrent, data) })
        val saved = session.saveResumeData("$dir/one")
        session.moveStorage("$dir/two")
        session.applyResumeData(saved)
        assertEquals("$dir/two", session.saveResumeData().savePath)
        engine.close()
        dir.deleteRecursively()
    }
}
