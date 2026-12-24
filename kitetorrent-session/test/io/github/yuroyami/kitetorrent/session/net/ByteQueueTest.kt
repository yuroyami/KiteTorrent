package io.github.yuroyami.kitetorrent.session.net

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class ByteQueueTest {
    @Test
    fun whatGoesInComesOutInOrder() {
        val random = Random(7)
        val queue = ByteQueue()
        val model = ArrayDeque<Byte>()
        repeat(2_000) {
            if (random.nextInt(5) < 3) {
                val bytes = random.nextBytes(random.nextInt(300))
                queue.add(bytes)
                model.addAll(bytes.asList())
            } else {
                val n = random.nextInt(600)
                val expected = ByteArray(minOf(n, model.size)) { model.removeFirst() }
                assertContentEquals(expected, queue.take(n))
            }
            assertEquals(model.size, queue.size)
        }
    }

    @Test
    fun takeWritesOnlyWhereItWasTold() {
        val queue = ByteQueue()
        queue.add(byteArrayOf(1, 2, 3))
        val dest = ByteArray(5)
        assertEquals(2, queue.take(dest, 1, 2))
        assertContentEquals(byteArrayOf(0, 1, 2, 0, 0), dest)
        assertEquals(1, queue.take(dest, 0, 99))
        assertEquals(0, queue.take(dest, 0, 99))
    }
}
