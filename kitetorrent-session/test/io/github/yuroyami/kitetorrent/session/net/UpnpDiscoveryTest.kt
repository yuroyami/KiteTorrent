package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.ScriptedTransport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whose answers to the discovery broadcast count. */
class UpnpDiscoveryTest {
    private fun answer(location: String) = "HTTP/1.1 200 OK\r\nLOCATION: $location\r\n\r\n".encodeToByteArray()

    private fun discover(vararg answers: Pair<String, String>): List<String> = runBlocking {
        val udp = ScriptedTransport()
        for ((host, location) in answers) udp.deliver(answer(location), host, 1900)
        withTimeout(5_000) { Upnp.discover(udp, timeoutMs = 100) } // it ends although nobody says more
    }

    @Test
    fun aRouterIsFound() {
        val url = "http://192.168.1.1:5000/desc.xml"
        assertEquals(listOf(url), discover("192.168.1.1" to url, "192.168.1.1" to url))
    }

    @Test
    fun anAnswerCannotPointElsewhere() {
        assertEquals(
            emptyList(),
            discover(
                "192.168.1.66" to "http://192.168.1.1/desc.xml", // another host on the network
                "192.168.1.66" to "http://example.org/desc.xml",
                "8.8.8.8" to "http://8.8.8.8/desc.xml", // not on this network
                "127.0.0.1" to "http://127.0.0.1:631/desc.xml", // this machine
                "169.254.169.254" to "http://169.254.169.254/latest", // cloud metadata
                "192.168.1.1" to "file:///etc/passwd",
                "192.168.1.1" to "http://x@192.168.1.1/",
            ),
        )
    }

    @Test
    fun aFloodOfAnswersIsBounded() {
        val answers = Array(1000) { "192.168.1.1" to "http://192.168.1.1/$it" }
        assertEquals(8, discover(*answers).size)
    }
}
