package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.peer.IpFilter
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostIdentityTest {
    @Test
    fun anAddressIsBlockedInEverySpelling() {
        val filter = IpFilter().apply {
            addRule("1.2.3.0", "1.2.3.255", IpFilter.BLOCKED)
            addRule("2001:db8::", "2001:db8::ffff", IpFilter.BLOCKED)
        }
        for (host in listOf("1.2.3.4", "::ffff:1.2.3.4", "::ffff:102:304", "[::ffff:1.2.3.4]", "2001:db8::1", "2001:DB8:0::1%eth0")) {
            assertTrue(filter.blocks(host), host)
        }
        for (host in listOf("1.2.4.4", "::ffff:1.2.4.4", "2001:db9::1", "a.name")) assertFalse(filter.blocks(host), host)
    }
}
