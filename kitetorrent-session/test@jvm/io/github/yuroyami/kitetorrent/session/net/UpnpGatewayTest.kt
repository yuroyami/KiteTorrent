package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** UPnP against gateways that behave, and others. */
class UpnpGatewayTest {
    private val service = "urn:schemas-upnp-org:service:WANIPConnection:1"

    private fun description(control: String) = HttpOrigin.ok(
        """<?xml version="1.0"?><root><device><serviceList><service><serviceType>$service</serviceType>
           <controlURL>$control</controlURL></service></serviceList></device></root>""".encodeToByteArray(),
    )

    private fun done(action: String) =
        HttpOrigin.ok("<s:Envelope><s:Body><u:${action}Response xmlns:u=\"$service\"/></s:Body></s:Envelope>".encodeToByteArray())

    private fun <T> gateway(answer: (HttpOrigin.Request) -> ByteArray?, block: suspend (HttpOrigin, HttpFetcher) -> T): T = runBlocking {
        val network = NetworkRuntime(Dispatchers.IO)
        try {
            HttpOrigin(answer).use { block(it, HttpFetcher(null, network) { UrlRules(publicOnly = false) }) }
        } finally {
            network.close()
        }
    }

    @Test
    fun aMappingLeadsToTheAddressTheGatewaySees() = gateway({
        if (it.method == "GET") description("/ctl") else done(if ("DeletePort" in it.body) "DeletePortMapping" else "AddPortMapping")
    }) { origin, fetcher ->
        val igd = assertNotNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
        assertEquals("127.0.0.1", igd.localAddress)
        val mapping = Upnp.mapTcpAndUdp(fetcher, igd, 6881, 3600)
        assertTrue(mapping.tcpMapped && mapping.udpMapped)
        val asks = origin.requests.filter { it.method == "POST" }
        assertTrue(asks.all { "<NewInternalClient>127.0.0.1</NewInternalClient>" in it.body && it.path == "/ctl" })
        assertEquals("\"$service#AddPortMapping\"", asks.first().headers["soapaction"])
        assertTrue(Upnp.removeMapping(fetcher, mapping))
    }

    @Test
    fun onlyAConfirmedMappingCounts() {
        val fault = "<s:Envelope><s:Body><s:Fault><errorCode>718</errorCode></s:Fault></s:Body></s:Envelope>".encodeToByteArray()
        for (answer in listOf(
            HttpOrigin.ok(ByteArray(0), "500 Internal Server Error"),
            HttpOrigin.ok(fault, "500 Internal Server Error"),
            HttpOrigin.ok(fault),
            HttpOrigin.ok(ByteArray(0)),
            done("DeletePortMapping"),
            HttpOrigin.ok(ByteArray(0), "302 Found", "Location: /elsewhere"),
            null,
        )) gateway({ if (it.method == "GET") description("/ctl") else answer }) { origin, fetcher ->
            val igd = assertNotNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
            val mapping = Upnp.mapTcpAndUdp(fetcher, igd, 6881, 3600)
            assertFalse(mapping.tcpMapped || mapping.udpMapped)
        }
    }

    @Test
    fun aDescriptionCannotSendUsElsewhereOrGoOnForever() {
        for (answer in listOf(
            description("http://192.168.1.1/ctl"),
            description("http://example.org/ctl"),
            HttpOrigin.ok(ByteArray(0), "302 Found", "Location: http://127.0.0.1:1/"),
            HttpOrigin.ok(ByteArray(300 * 1024)),
            HttpOrigin.ok(ByteArray(0), "404 Not Found"),
        )) gateway({ answer }) { origin, fetcher ->
            assertNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
        }
    }
}
