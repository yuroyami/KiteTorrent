package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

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
