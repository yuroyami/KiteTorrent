package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.EOFException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The HTTP answer parser against servers that lie, ramble and stop. */
class HttpReaderTest {
    private val limit = 1000

    /** Serves [text] a few bytes at a time, and counts how much was taken. */
    private class Source(text: String, private val step: Int = 7) {
        private val bytes = text.encodeToByteArray()
        var taken = 0
        suspend fun read(into: ByteArray): Int {
            if (taken == bytes.size) return -1
            val n = minOf(step, bytes.size - taken, into.size)
            bytes.copyInto(into, 0, taken, taken + n)
            taken += n
            return n
        }
    }

    private fun read(text: String, step: Int = 7) = runBlocking { HttpReader(limit, Source(text, step)::read).read() }

    private fun errorOf(text: String): LibtorrentError = assertFailsWith<TorrentException> { read(text) }.error

    private fun chunked(body: String) = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n$body"

    @Test
    fun readsEveryKindOfBody() {
        for (step in listOf(1, 3, 4096)) {
            assertEquals("hello", read("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhelloXXX", step).body.decodeToString())
            assertEquals("hello", read("HTTP/1.0 200 OK\r\n\r\nhello", step).body.decodeToString())
            assertEquals("hello world", read(chunked("5;x=y\r\nhello\r\n6\r\n world\r\n0\r\nTrailer: 1\r\n\r\n"), step).body.decodeToString())
        }
    }

    @Test
    fun keepsStatusAndHeadersAndSkipsInterimAnswers() {
        val answer = read("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 302 Found\r\nLOCATION: /x\r\nContent-Length: 0\r\n\r\n")
        assertEquals(302, answer.status)
        assertEquals("/x", answer.headers["location"])
    }

    @Test
    fun anOversizedLengthIsRefusedBeforeTheBodyIsRead() {
        val head = "HTTP/1.1 200 OK\r\nContent-Length: 1001\r\n\r\n"
        val source = Source(head + "x".repeat(5000), step = 1)
        val e = assertFailsWith<TorrentException> { runBlocking { HttpReader(limit, source::read).read() } }
        assertEquals(LibtorrentError.PACKET_TOO_LARGE, e.error)
        assertEquals(head.length, source.taken)
        assertEquals(LibtorrentError.PACKET_TOO_LARGE, errorOf("HTTP/1.1 200 OK\r\nContent-Length: 99999999999999999999\r\n\r\n"))
    }

    @Test
    fun anOversizedChunkIsRefusedBeforeItIsRead() {
        assertEquals(LibtorrentError.PACKET_TOO_LARGE, errorOf(chunked("80000000\r\n"))) // 2 GiB
        assertEquals(LibtorrentError.PACKET_TOO_LARGE, errorOf(chunked("ffffffffffffffffff\r\n")))
        // two chunks that only together are too much
        assertEquals(LibtorrentError.PACKET_TOO_LARGE, errorOf(chunked("258\r\n${"x".repeat(600)}\r\n258\r\n")))
    }

    /** Room is made for no more than a part of what is announced, and then the body still fits. */
    @Test
    fun aBodyLargerThanTheRoomMadeForItIsComplete() = runBlocking {
        val body = "0123456789".repeat(250_000)
        val answer = HttpReader(3_000_000, Source("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body", 8192)::read).read()
        assertTrue(answer.body.contentEquals(body.encodeToByteArray()))
    }

    @Test
    fun anEndlessBodyStopsAtTheLimit() {
        var served = 0
        val endless: suspend (ByteArray) -> Int = { into ->
            val head = "HTTP/1.1 200 OK\r\n\r\n".encodeToByteArray()
            if (served == 0) head.copyInto(into) else into.fill(1)
            (if (served == 0) head.size else into.size).also { served += it }
        }
        assertFailsWith<TorrentException> { runBlocking { HttpReader(limit, endless).read() } }
        assertTrue(served < limit + 3 * HttpFetcher.BUFFER, "read $served bytes")
    }

    @Test
    fun endlessLinesHeadersAndTrailersStop() {
        val long = "a".repeat(100_000)
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf("HTTP/1.1 200 $long"))
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf("HTTP/1.1 200 OK\r\nA: $long"))
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf("HTTP/1.1 200 OK\r\n" + "A: b\r\n".repeat(20_000)))
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf(chunked("1;$long")))
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf(chunked("0\r\n" + "A: b\r\n".repeat(20_000))))
        assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf("HTTP/1.1 100 Continue\r\n\r\n".repeat(10)))
    }

    @Test
    fun malformedFramingIsAnError() {
        for (text in listOf(
            "SSH-2.0-x\r\n\r\n",
            "HTTP/1.1 abc\r\n\r\n",
            "HTTP/1.1 200 OK\r\nno colon\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: -5\r\n\r\nhello",
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\nhello!",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\nhello",
            chunked("-5\r\nhello\r\n0\r\n\r\n"),
            chunked("zz\r\n"),
            chunked("5\r\nhelloXX\r\n0\r\n\r\n"),
        )) assertEquals(LibtorrentError.HTTP_PARSE_ERROR, errorOf(text), text)
    }

    @Test
    fun aBodyThatEndsEarlyIsAnError() {
        for (text in listOf(
            "HTTP/1.1 200",
            "HTTP/1.1 200 OK\r\nA: b\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhell",
            chunked("5\r\nhel"),
            chunked("5\r\nhello\r\n"),
            chunked("5\r\nhello\r\n0\r\n"),
        )) assertFailsWith<EOFException>(text) { read(text) }
    }

    @Test
    fun cancellationIsNotTheEndOfTheBody() {
        for (text in listOf(
            "HTTP/1.1 2",
            "HTTP/1.1 200 OK\r\nA:",
            "HTTP/1.1 200 OK\r\n\r\nsome",
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhe",
            chunked("5"),
            chunked("5\r\nhe"),
            chunked("0\r\n"),
        )) runBlocking {
            val source = Source(text)
            val waiting = CompletableDeferred<Unit>()
            var outcome: Result<HttpAnswer>? = null
            val job = launch {
                outcome = runCatching {
                    HttpReader(limit) { into ->
                        val n = source.read(into)
                        if (n < 0) {
                            waiting.complete(Unit)
                            awaitCancellation()
                        }
                        n
                    }.read()
                }
            }
            waiting.await()
            job.cancelAndJoin()
            assertTrue(outcome?.exceptionOrNull() is CancellationException, text)
        }
    }
}
