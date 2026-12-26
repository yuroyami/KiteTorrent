package io.github.yuroyami.kitetorrent.session.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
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
        assertEquals(6881 to 6881, mapping.tcpPort to mapping.udpPort)
        val asks = origin.requests.filter { it.method == "POST" }
        assertTrue(asks.all { "<NewInternalClient>127.0.0.1</NewInternalClient>" in it.body && it.path == "/ctl" })
        assertEquals("\"$service#AddPortMapping\"", asks.first().headers["soapaction"])
        assertTrue(Upnp.removeMapping(fetcher, mapping))
    }

    @Test
    fun theGatewayNamesItsPublicAddress() {
        val answers = mapOf("<NewExternalIPAddress>81.2.3.4</NewExternalIPAddress>" to "81.2.3.4", "<NewExternalIPAddress/>" to null, "" to null)
        for ((inside, address) in answers) gateway({
            if (it.method == "GET") description("/ctl")
            else HttpOrigin.ok("<s:Envelope><s:Body><u:GetExternalIPAddressResponse>$inside</u:GetExternalIPAddressResponse></s:Body></s:Envelope>".encodeToByteArray())
        }) { origin, fetcher ->
            val igd = assertNotNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
            assertEquals(address, Upnp.externalAddress(fetcher, igd))
            assertEquals("\"$service#GetExternalIPAddress\"", origin.requests.last().headers["soapaction"])
        }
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
            assertEquals(null to null, mapping.tcpPort to mapping.udpPort)
        }
    }

    private fun fault(code: Int) = HttpOrigin.ok(
        "<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>$code</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>".encodeToByteArray(),
        "500 Internal Server Error",
    )

    private fun HttpOrigin.Request.value(name: String) = body.substringAfter("<$name>").substringBefore("</$name>")

    @Test
    fun aGatewayWithoutLeasesIsAskedForAMappingThatNeverEnds() = gateway({
        when {
            it.method == "GET" -> description("/ctl")
            it.value("NewLeaseDuration") != "0" -> fault(725)
            else -> done("AddPortMapping")
        }
    }) { origin, fetcher ->
        val igd = assertNotNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
        val mapping = Upnp.mapTcpAndUdp(fetcher, igd, 6881, 3600)
        assertEquals(6881 to 6881, mapping.tcpPort to mapping.udpPort)
    }

    @Test
    fun ifThePortIsTakenAnotherOneIsMapped() = gateway({
        when {
            it.method == "GET" -> description("/ctl")
            "DeletePort" in it.body -> done("DeletePortMapping")
            it.value("NewExternalPort") == "6881" && it.value("NewProtocol") == "TCP" -> fault(718)
            else -> done("AddPortMapping")
        }
    }) { origin, fetcher ->
        val igd = assertNotNull(Upnp.describe(fetcher, "http://127.0.0.1:${origin.port}/desc.xml"))
        val asked = ArrayList<Pair<Boolean, Int>>()
        val mapping = Upnp.mapTcpAndUdp(fetcher, igd, 6881, 3600) { tcp, port -> asked += tcp to port }
        val other = assertNotNull(mapping.tcpPort)
        assertTrue(other in 40_000..49_999)
        assertEquals(6881, mapping.udpPort)
        assertEquals(listOf(true to 6881, true to other, false to 6881), asked)
        assertTrue(origin.requests.filter { it.method == "POST" }.all { it.value("NewInternalPort") == "6881" })
        // a renewal keeps it, and it is the one to remove
        assertEquals(other, Upnp.mapTcpAndUdp(fetcher, igd, 6881, 3600, mapping).tcpPort)
        assertTrue(Upnp.removeMapping(fetcher, mapping))
        assertEquals(listOf("$other", "6881"), origin.requests.takeLast(2).map { it.value("NewExternalPort") })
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
