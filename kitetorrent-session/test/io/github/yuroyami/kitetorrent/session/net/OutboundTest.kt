package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.engine.Proves
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which places untrusted URLs, names and addresses may lead to. */
class OutboundTest {
    private fun bytes(address: String) = PeerAddress.parseOrNull(address)!!.bytes

    @Test
    fun onlyPublicAddressesArePublic() {
        for (a in listOf("1.1.1.1", "9.255.255.255", "100.63.0.1", "172.32.0.1", "169.253.1.1", "2606:4700::1111", "::ffff:8.8.8.8", "64:ff9b::808:808"))
            assertTrue(Destinations.isPublic(bytes(a)), a)
        for (a in listOf(
            "0.0.0.0", "0.1.2.3", "10.1.2.3", "100.64.0.1", "127.0.0.1", "127.9.9.9", "169.254.169.254", "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "192.0.0.1", "198.18.0.1", "224.0.0.1", "239.255.255.250", "240.0.0.1", "255.255.255.255",
            "::", "::1", "fe80::1", "fd00::1", "ff02::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::7f00:1", "64:ff9b:1::1", "2002:7f00:1::",
            "::127.0.0.1",
        )) assertFalse(Destinations.isPublic(bytes(a)), a)
    }

    @Test
    fun peersMayBeOnThisNetworkButNotOnThisMachine() {
        for (a in listOf("1.1.1.1", "192.168.1.5", "10.0.0.1", "fd00::1", "2001:db8::1")) assertTrue(Destinations.isPeer(bytes(a)), a)
        for (a in listOf("0.0.0.0", "0.0.0.1", "127.0.0.1", "169.254.169.254", "224.0.0.1", "255.255.255.255", "::", "::1", "fe80::1", "ff02::1", "::ffff:127.0.0.1"))
            assertFalse(Destinations.isPeer(bytes(a)), a)
    }

    @Test
    fun namesThatAreLocalOrReallyAddressesAreRefused() {
        val rules = UrlRules()
        rules.check("tracker.example.org")
        rules.check("1.1.1.1")
        rules.check("tracker.example.org.")
        for (host in listOf(
            "localhost", "LOCALHOST", "a.localhost", "localhost.", "printer.local", "metadata.google.internal", "127.0.0.1", "127.1",
            "2130706433", "0x7f000001", "0177.0.0.1", "10.0.0.1", "::1", "xn--80ak6aa92e.com", "a.XN--p1ai", "b\u00fccher.example",
        )) assertFailsWith<OutboundBlockedException>(host) { rules.check(host) }
        UrlRules(publicOnly = false).check("127.0.0.1")
        UrlRules(allowIdna = true).check("a.xn--p1ai")
    }

    @Test
    @Proves(BoolSetting.ALLOW_IDNA)
    fun theSettingsDecide() {
        assertEquals(UrlRules(publicOnly = true, allowIdna = false), SettingsPack().urlRules())
        val open = SettingsPack().apply { setBool(BoolSetting.SSRF_MITIGATION, false); setBool(BoolSetting.ALLOW_IDNA, true) }
        assertEquals(UrlRules(publicOnly = false, allowIdna = true), open.urlRules())
    }

    @Test
    fun aHostCannotCarryAnythingElse() {
        requireHost("a".repeat(255))
        for (host in listOf("", "a\r\nX: 1", "a\nb", "a b", "a\u0000b", "a\tb", "a\u0085b", "a\u00a0b", "a/b", "a@b", "a:1", "a%b", "[a]", "a".repeat(256), "\u00e9".repeat(128)))
            assertFailsWith<IOException>(host) { requireHost(host) }
        requireHost("\u00e9".repeat(127)) // 254 bytes
    }

    @Test
    fun urlsAreTakenApart() {
        fun parts(url: String) = HttpUrl.parse(url)?.let { listOf(it.secure, it.host, it.port, it.target, it.authority) }
        assertEquals(listOf(false, "a.example", 80, "/", "a.example"), parts("http://a.example"))
        assertEquals(listOf(true, "a.example", 443, "/x?y=z", "a.example"), parts("HTTPS://a.example/x?y=z#f"))
        assertEquals(listOf(false, "a.example", 8080, "/?q", "a.example:8080"), parts("http://a.example:8080?q"))
        assertEquals(listOf(false, "::1", 81, "/a", "[::1]:81"), parts("http://[::1]:81/a"))
        for (url in listOf(
            "ftp://a/", "file:///etc/passwd", "a.example", "http://", "http:///x", "http://a:0/", "http://a:65536/", "http://a:-1/", "http://a:x/",
            "http://user@a/", "http://a@b/", "http://a/\r\nX: 1", "http://a\u0000b/", "http://a b/", "http://[::1", "http://[a]/", "http://[1.2.3.4]/",
        )) assertNull(HttpUrl.parse(url), url)
    }

    @Test
    fun redirectsAreResolved() {
        val base = HttpUrl.parse("http://a.example:81/x/y?z")!!
        assertEquals("http://a.example:81/q", base.resolve("/q").toString())
        assertEquals("http://a.example:81/x/q?r=http://b/", base.resolve("q?r=http://b/").toString())
        assertEquals("http://b.example/q", base.resolve("//b.example/q").toString())
        assertEquals("https://b.example/", base.resolve("https://b.example").toString())
        assertNull(base.resolve("ftp://b.example/"))
    }

    @Test
    fun udpTrackerUrlsNeedAPort() {
        assertEquals("a.example" to 80, parseUdpTrackerUrl("udp://a.example:80/announce"))
        assertEquals("a.example" to 80, parseUdpTrackerUrl("udp://a.example:80?x"))
        assertEquals("::1" to 80, parseUdpTrackerUrl("udp://[::1]:80"))
        for (url in listOf("udp://a.example/announce", "udp://a:0/", "udp://a:65536", "udp://:80", "udp://u@a:80")) assertNull(parseUdpTrackerUrl(url), url)
    }
}
