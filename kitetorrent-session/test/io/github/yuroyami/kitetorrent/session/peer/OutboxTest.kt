package io.github.yuroyami.kitetorrent.session.peer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What may overtake what on the way to a peer, and what happens when the peer does not read (#92). */
class OutboxTest {
    /** Takes nothing until [open]. */
    private class Wire(isOpen: Boolean = false) : ByteStream {
        val open = CompletableDeferred<Unit>().also { if (isOpen) it.complete(Unit) }
        val frames = ArrayList<Int>()
        override val remoteAddress = "fake:0"
        override suspend fun readExactly(n: Int): ByteArray = awaitCancellation()
        override suspend fun write(bytes: ByteArray) {
            open.await()
            frames += bytes.single().toInt()
        }
    }

    private fun frame(n: Int) = byteArrayOf(n.toByte())

    @Test
    fun controlMessagesOvertakeBlocks() = runBlocking {
        val wire = Wire()
        val outbox = Outbox(wire)
        outbox.running {
            val blocks = (1..3).map { n -> launch { outbox.sendBulk(frame(n)) }.also { delay(20) } }
            outbox.send(frame(10)) // does not wait, although nothing gets through
            outbox.send(frame(11))
            wire.open.complete(Unit)
            blocks.forEach { it.join() }
        }
        assertEquals(listOf(1, 10, 11, 2, 3), wire.frames)
    }

    @Test
    fun aBlockNobodyWantsAnyMoreIsNotSent() = runBlocking {
        val wire = Wire()
        val outbox = Outbox(wire)
        outbox.running {
            var wanted = true
            launch { outbox.sendBulk(frame(1)) }
            delay(20)
            val second = async { outbox.sendBulk(frame(2)) { wanted } }
            val third = launch { outbox.sendBulk(frame(3)) }
            delay(20)
            wanted = false
            third.cancel()
            wire.open.complete(Unit)
            assertFalse(second.await())
            outbox.flush()
        }
        assertEquals(listOf(1), wire.frames)
    }

    @Test
    fun flushWaitsForEverythingBeforeIt() = runBlocking {
        val wire = Wire()
        val outbox = Outbox(wire)
        outbox.running {
            for (n in 1..5) outbox.send(frame(n))
            launch { delay(50); wire.open.complete(Unit) }
            outbox.flush()
            assertEquals(listOf(1, 2, 3, 4, 5), wire.frames)
        }
    }

    @Test
    fun aPeerThatNeverReadsIsGivenUp() = runBlocking {
        val outbox = Outbox(Wire(), writeTimeoutMs = 100)
        withTimeout(5_000) {
            assertFailsWith<ProtocolException> {
                outbox.running {
                    outbox.send(frame(1))
                    awaitCancellation()
                }
            }
            // and nobody can use it afterwards
            assertFailsWith<ProtocolException> { outbox.send(frame(2)) }
            assertFailsWith<ProtocolException> { outbox.sendBulk(frame(2)) }
        }
        Unit
    }

    @Test
    fun theQueueOfControlMessagesIsLimited() = runBlocking {
        val outbox = Outbox(Wire())
        var sent = 0
        withTimeout(5_000) {
            assertFailsWith<ProtocolException> {
                outbox.running {
                    while (true) outbox.send(ByteArray(1024)).also { sent++ }
                }
            }
        }
        assertTrue(sent in 200..Outbox.MAX_CONTROL_BYTES / 1024 + 2, "$sent")
    }

    @Test
    fun aFrameThatWasCutShortEndsTheStream() = runBlocking {
        val outbox = Outbox(Wire())
        // without a writer of its own, the caller writes, and leaves in the middle
        withTimeoutOrNull(50) { outbox.send(frame(1)) }
        assertNotNull(assertFailsWith<ProtocolException> { outbox.send(frame(2)) }.message)
        Unit
    }
}
