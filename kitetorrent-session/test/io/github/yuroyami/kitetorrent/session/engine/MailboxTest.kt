package io.github.yuroyami.kitetorrent.session.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class MailboxTest {
    @Test
    fun nothingIsLostWhenWhoeverWaitsGivesUp() = runBlocking {
        val lost = MutableStateFlow(0)
        val box = Mailbox<Int>(8) { lost.update { it + 1 } }
        val sending = launch(Dispatchers.Default) {
            repeat(5_000) { box.post(it); if (it % 10 == 0) delay(1) }
        }
        val taken = ArrayList<Int>()
        while (sending.isActive) withTimeoutOrNull(1) { while (true) taken += box.next() ?: break }
        while (true) taken += box.poll() ?: break
        assertEquals(5_000, taken.size + lost.value)
        assertEquals(taken.distinct().sorted(), taken)
    }

    @Test
    fun itEndsWhenItIsClosedAndEmpty() = runBlocking {
        val box = Mailbox<Int>(8) {}
        box.post(1)
        assertEquals(1, box.next())
        val waiting = async { box.next() }
        delay(20)
        box.post(2)
        box.close()
        assertEquals(false, box.post(3))
        assertEquals(2, waiting.await())
        assertNull(box.next())
        val another = Mailbox<Int>(8) {}
        val end = async { another.next() }
        delay(20)
        another.close()
        assertNull(withContext(Dispatchers.Default) { end.await() })
    }
}
