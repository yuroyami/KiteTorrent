// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

class AddressVotesTest {
    private val time = TestTimeSource()
    private val votes = AddressVotes(time)
    private val one = byteArrayOf(81, 2, 3, 4)
    private val two = byteArrayOf(81, 2, 3, 5)

    @Test
    fun oneSourceHasOneVote() {
        repeat(10) { assertFalse(votes.node(one, "9.9.9.$it")) }
        assertFalse(votes.node(one, "9.9.8.1"))
        assertTrue(votes.node(one, "9.9.7.1"))
        assertEquals("81.2.3.4", votes.current)
    }

    @Test
    fun anAddressThatNobodyCanReachIsNotOurs() {
        for (address in listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(127, 0, 0, 1), byteArrayOf(100, 64, 0, 1), ByteArray(16) { 0x20 }, ByteArray(0))) {
            assertFalse(votes.router(address))
            assertFalse(votes.tracker(address, "t.example"))
        }
        assertNull(votes.current)
    }

    @Test
    fun aNewAnswerOfTheRouterCountsAtOnce() {
        repeat(10) { votes.router(one) }
        assertEquals("81.2.3.4", votes.current)
        assertTrue(votes.router(two))
        assertEquals("81.2.3.5", votes.current)
        // if the others see something else, the router does not take it back with each renewal
        for (n in 1..3) votes.node(one, "9.9.$n.1")
        assertFalse(votes.router(two))
        assertEquals("81.2.3.4", votes.current)
    }

    @Test
    fun aTrackerIsEnoughWhenNothingIsKnown() {
        assertTrue(votes.tracker(one, "t.example"))
        assertFalse(votes.tracker(two, "u.example"))
        assertEquals("81.2.3.4", votes.current)
    }

    @Test
    fun oldVotesDoNotKeepAnOldAddress() {
        for (n in 1..40) votes.node(one, "9.9.$n.1")
        for (n in 1..3) assertFalse(votes.node(two, "9.8.$n.1"))
        time += 5.minutes
        assertFalse(votes.node(two, "9.7.1.1"))
        assertFalse(votes.node(two, "9.7.2.1"))
        assertTrue(votes.node(two, "9.7.3.1"))
        votes.clear()
        assertNull(votes.current)
    }
}
