package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Peers from several sources, asked in turns. */
class PeersInTurnTest {
    @Test
    fun theSourcesTakeTurns() = runBlocking {
        fun peers(host: String, count: Int) = List(count) { HostPort(host, it + 1) }
        val all = PeersInTurn()
        all.add(peers("a", 3))
        all.add(emptyList())
        all.add(peers("b", 1))
        assertEquals("a1 b1".split(' '), List(2) { all.next() }.map { it!!.host + it.port })
        all.add(peers("c", 2))
        all.end()
        assertEquals("a2 c1 a3 c2".split(' '), List(4) { all.next() }.map { it!!.host + it.port })
        assertEquals(null, all.next())
    }
}
