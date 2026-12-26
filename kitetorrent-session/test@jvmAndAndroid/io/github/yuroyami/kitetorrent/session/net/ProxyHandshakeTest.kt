package io.github.yuroyami.kitetorrent.session.net

import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.microseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlinx.coroutines.withTimeoutOrNull

/** What may be put into a proxy handshake: a length has one byte, and a line is one line. */
class ProxyHandshakeTest {
    private val badTargets = listOf(
        "a\r\nX-Injected: 1" to 80, "a\nb" to 80, "a b" to 80, "a\u0000" to 80, "a".repeat(256) to 80, "\u00e9".repeat(128) to 80,
        "a.example" to 0, "a.example" to 65536, "a.example" to -1,
    )

    private fun network(block: suspend (NetworkRuntime) -> Unit) = runBlocking {
        val network = NetworkRuntime(Dispatchers.IO)
        try {
            withTimeout(30_000) { block(network) }
        } finally {
            network.close()
        }
    }

    @Test
    fun aHostCannotInjectAnythingIntoAConnectRequest() = network { network ->
        HttpOrigin { HttpOrigin.ok(ByteArray(0)) }.use { proxy ->
            network.proxy = HttpProxyConfig("127.0.0.1", proxy.port)
            for ((host, port) in badTargets) assertFails(host) { network.connectTcp(host, port) }
            assertEquals(0, proxy.requests.size)
            network.connectTcp("2001:db8::1", 443).close()
            val request = proxy.requests.single()
            assertEquals("CONNECT", request.method)
            assertEquals("[2001:db8::1]:443", request.target)
            assertEquals("[2001:db8::1]:443", request.headers["host"])
        }
    }

    @Test
    fun anHttpProxyIsAskedForThePageItself() = network { network ->
        var status = "200 OK"
        HttpOrigin { HttpOrigin.ok("page".encodeToByteArray(), status) }.use { proxy ->
            network.proxy = HttpProxyConfig("127.0.0.1", proxy.port, "me", "secret")
            val fetcher = HttpFetcher(null, network) { UrlRules(publicOnly = true) }
            suspend fun get(url: String) = fetcher.fetch(url, Traffic.TRACKER, 1000, 10_000)
            assertEquals("page", get("http://tracker.example:8080/announce?x=1").body.decodeToString())
            val request = proxy.requests.single()
            assertEquals("GET", request.method)
            assertEquals("http://tracker.example:8080/announce?x=1", request.target)
            assertEquals("tracker.example:8080", request.headers["host"])
            assertEquals("Basic bWU6c2VjcmV0", request.headers["proxy-authorization"])
            assertFails { get("http://192.168.1.1/") }
            assertEquals(1, proxy.requests.size)
            status = "407 Proxy Authentication Required"
            assertFailsWith<ProxyException> { get("http://tracker.example/") }
        }
    }

    @Test
    fun aRequestThatIsGivenUpLeavesNoSocketOpen() = network { network ->
        HttpOrigin { null }.use { origin ->
            val fetcher = HttpFetcher(null, network) { UrlRules(publicOnly = false) }
            repeat(300) { n ->
                withTimeoutOrNull((n * 20).microseconds) { runCatching { fetcher.fetch("http://127.0.0.1:${origin.port}/", Traffic.TRACKER, 10, 1000) } }
            }
            while (network.openSockets > 0) delay(10)
        }
    }

    @Test
    fun socksLengthsCountBytesAndStopAt255() = network { network ->
        HttpOrigin { null }.use { origin ->
            val names = listOf("a".repeat(255), "\u00e9".repeat(127)) // 255 and 254 bytes
            FakeSocks5(names.associate { "$it:80" to origin.port }).use { proxy ->
                proxy.wantsLogin = true
                for (name in names) {
                    network.proxy = Socks5Config("127.0.0.1", proxy.port, username = name, password = name)
                    network.connectTcp(name, 80).close()
                }
                assertEquals(names.map { "$it:80" }, proxy.connects.toList())
                assertEquals(names.map { it to it }, proxy.logins.toList())

                for ((host, port) in badTargets) assertFails(host) { network.connectTcp(host, port) }
                for (name in listOf("a".repeat(256), "\u00e9".repeat(128))) {
                    network.proxy = Socks5Config("127.0.0.1", proxy.port, username = name, password = "x")
                    assertFails { network.connectTcp("a.example", 80) }
                    network.proxy = Socks5Config("127.0.0.1", proxy.port, username = "x", password = name)
                    assertFails { network.connectTcp("a.example", 80) }
                }
                assertEquals(2, proxy.connects.size)
                assertEquals(2, proxy.logins.size)
            }
        }
    }
}
