package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.ServersInMemory.Reply
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What is asked of an `HttpClient`, and which of its answers count. */
class HttpFetcherTest {
    private fun HttpFetcher.get(url: String, maxBytes: Int = 1000, headers: Map<String, String> = emptyMap(), body: ByteArray? = null, redirects: Int = 5) =
        runBlocking { fetch(url, Traffic.TRACKER, maxBytes, 20_000, headers, body, redirects) }

    private fun HttpFetcher.failure(url: String, maxBytes: Int = 1000, redirects: Int = 5) =
        assertFailsWith<TorrentException> { get(url, maxBytes, redirects = redirects) }.error

    @Test
    fun aRequestSaysWhatItWasGiven(): Unit = ServersInMemory { Reply(404, "gone".encodeToByteArray(), "X-Some" to "thing") }.use {
        val answer = it.fetcher().get("https://a.test/x?y=1", headers = mapOf("Range" to "bytes=0-3"))
        assertEquals("404 gone thing https://a.test/x?y=1", "${answer.status} ${answer.body.decodeToString()} ${answer.headers["x-some"]} ${answer.url}")
        it.fetcher().get("https://a.test/", body = "ping".encodeToByteArray())
        assertEquals(listOf("GET", "POST"), it.asked.map { one -> one.method })
        assertEquals("bytes=0-3" to "Test/1", it.asked[0].headers["range"] to it.asked[0].headers["user-agent"])
        assertEquals("ping", it.asked[1].body)
        val _ = assertFailsWith<IllegalArgumentException> { it.fetcher(agent = "a\r\nb: c").get("https://a.test/") }
    }

    @Test
    fun redirectsAreFollowedAsFarAsTheyMayGo(): Unit = ServersInMemory {
        when (it.url.substringAfterLast('/')) {
            "1" -> Reply(302, ByteArray(0), "Location" to "/2")
            "2" -> Reply(307, ByteArray(0), "Location" to "https://b.test/3")
            "open" -> Reply(301, ByteArray(0), "Location" to "http://a.test/3")
            "nowhere" -> Reply(302)
            "nonsense" -> Reply(302, ByteArray(0), "Location" to "ftp://a.test/")
            else -> Reply(body = "there".encodeToByteArray())
        }
    }.use {
        val fetcher = it.fetcher()
        assertEquals("https://b.test/3", fetcher.get("https://a.test/1").url)
        assertEquals(LibtorrentError.INVALID_REDIRECTION, fetcher.failure("https://a.test/1", redirects = 1))
        assertEquals(LibtorrentError.INVALID_REDIRECTION, fetcher.failure("https://a.test/open"))
        assertEquals(LibtorrentError.HTTP_MISSING_LOCATION, fetcher.failure("https://a.test/nowhere"))
        assertEquals(LibtorrentError.INVALID_REDIRECTION, fetcher.failure("https://a.test/nonsense"))
        val before = it.asked.size
        assertFailsWith<OutboundBlockedException> { it.fetcher(UrlRules()).get("https://127.0.0.1/home") }
        assertEquals(before, it.asked.size)
    }

    @Test
    fun anAnswerTakesNoMoreRoomThanItMay(): Unit = ServersInMemory {
        if (it.url.endsWith("/said")) Reply(200, ByteArray(10), "Content-Length" to "5000") else Reply(body = ByteArray(1001))
    }.use {
        assertFailsWith<TorrentException> { it.fetcher().get("https://a.test/said") }
        assertFailsWith<TorrentException> { it.fetcher().get("https://a.test/silent") }
        assertEquals(1001, it.fetcher().get("https://a.test/silent", maxBytes = 1001).body.size)
    }

    @Test
    fun onlyUrlsThatCanBeOpenedAreTried(): Unit = ServersInMemory { Reply() }.use {
        assertEquals(LibtorrentError.UNSUPPORTED_URL_PROTOCOL, it.fetcher().failure("ftp://a.test/"))
        assertEquals(LibtorrentError.URL_PARSE_ERROR, it.fetcher().failure("https://"))
        assertFailsWith<OutboundBlockedException> { it.fetcher(UrlRules(publicOnly = false)).get("https://xn--a.test/") }
        assertFailsWith<OutboundBlockedException> { HttpFetcher(null, network = null) { UrlRules(publicOnly = false) }.get("https://a.test/") }
        assertEquals(0, it.asked.size)
    }
}
