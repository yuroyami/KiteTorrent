package io.github.yuroyami.kitetorrent.consumer

import kotlin.test.Test
import kotlin.test.assertEquals

class FromJavaTest {
    @Test
    fun javaCallsThePureParts() {
        val file = "d4:infod6:lengthi1e4:name1:a12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaaee".encodeToByteArray()
        assertEquals("a", FromJava.nameOf(file))
        assertEquals("ab".repeat(20), FromJava.hashIn("magnet:?xt=urn:btih:" + "ab".repeat(20)).toHex())
        assertEquals(7, FromJava.connectionsOf(7))
    }
}
