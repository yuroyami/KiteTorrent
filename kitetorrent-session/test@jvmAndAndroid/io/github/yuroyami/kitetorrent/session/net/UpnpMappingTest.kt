package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.session.net.ServersInMemory.Reply
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is asked of a router, and which of its answers count. `UpnpGatewayTest` does it over a socket. */
class UpnpMappingTest {
    private val service = "urn:schemas-upnp-org:service:WANIPConnection:1"
    private val router = IgdControl("http://192.168.1.1/ctl", service, null, "192.168.1.7")

    private fun done(action: String, inside: String = "") =
        Reply(body = "<s:Envelope><s:Body><u:${action}Response>$inside</u:${action}Response></s:Body></s:Envelope>".encodeToByteArray())

    private fun fault(code: Any) = Reply(500, "<s:Envelope><s:Body><s:Fault><errorCode>$code</errorCode></s:Fault></s:Body></s:Envelope>".encodeToByteArray())

    @Test
    fun aMappingIsMadeRenewedAndRemoved(): Unit = ServersInMemory { done(if ("DeletePort" in it.body) "DeletePortMapping" else "AddPortMapping") }.use {
        runBlocking {
            val mapping = Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 3600, name = "A <b> & c")
            assertEquals(6881 to 6881, mapping.tcpPort to mapping.udpPort)
            assertEquals(listOf("TCP", "UDP"), it.asked.map { one -> one.value("NewProtocol") })
            assertEquals("192.168.1.7", it.asked[0].value("NewInternalClient"))
            assertEquals("A &lt;b&gt; &amp; c", it.asked[0].value("NewPortMappingDescription"))
            assertEquals("\"$service#AddPortMapping\"", it.asked[0].headers["soapaction"])
            assertEquals(mapping, Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 3600, mapping))
            assertTrue(Upnp.removeMapping(it.fetcher(), mapping))
            assertEquals("\"$service#DeletePortMapping\"", it.asked.last().headers["soapaction"])
            assertTrue(Upnp.removeMapping(it.fetcher(), mapping.copy(tcpPort = null, udpPort = null)), "there is nothing to remove")
        }
    }

    @Test
    fun aRouterThatRefusesIsAskedInAnotherWay(): Unit = runBlocking {
        val leases = ServersInMemory { if (it.value("NewLeaseDuration") == "0") done("AddPortMapping") else fault(725) }
        assertEquals(6881, leases.use { Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 3600) }.tcpPort)
        val taken = ServersInMemory { if (it.value("NewExternalPort") == "6881") fault(718) else done("AddPortMapping") }
        assertTrue(assertNotNull(taken.use { Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 3600) }.udpPort) in 40_000..49_999)
        assertEquals(4, taken.asked.size)
        val full = ServersInMemory { fault(501) }
        assertNull(full.use { Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 3600) }.tcpPort)
        assertEquals(8, full.asked.size, "a few ports are tried for each protocol, and then no more")
    }

    @Test
    fun onlyAConfirmedMappingCounts(): Unit = runBlocking {
        val refusals = listOf(fault(402), fault("x"), fault(-1), Reply(), done("DeletePortMapping"), Reply(302), Reply(200, fault(718).body.copyOf(20)))
        for (reply in refusals) ServersInMemory { reply }.use {
            val mapping = Upnp.mapTcpAndUdp(it.fetcher(), router, 6881, 0)
            assertEquals(null to null, mapping.tcpPort to mapping.udpPort)
            assertFalse(reply.body.isEmpty() && Upnp.removeMapping(it.fetcher(), mapping.copy(tcpPort = 6881)))
        }
    }

    @Test
    fun theRouterNamesItsPublicAddress(): Unit = runBlocking {
        val replies = listOf(
            done("GetExternalIPAddress", "<NewExternalIPAddress> 81.2.3.4 </NewExternalIPAddress>") to "81.2.3.4",
            done("GetExternalIPAddress", "<NewExternalIPAddress/>") to null, done("GetExternalIPAddress") to null, fault(501) to null,
        )
        for ((reply, address) in replies) assertEquals(address, ServersInMemory { reply }.use { Upnp.externalAddress(it.fetcher(), router) })
    }
}
