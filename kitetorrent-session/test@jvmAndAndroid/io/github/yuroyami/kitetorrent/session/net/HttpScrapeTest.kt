package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.liveTest
import io.github.yuroyami.kitetorrent.session.tracker.HttpTracker
import io.github.yuroyami.kitetorrent.session.tracker.HttpTrackerCodec
import io.github.yuroyami.kitetorrent.session.tracker.ScrapeResponse
import io.github.yuroyami.kitetorrent.session.tracker.TrackerFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Many torrents in one scrape over HTTP (BEP 48). */
class HttpScrapeTest {
    private fun hash(n: Int): Sha1Hash = Sha1Hash.of(ByteArray(20) { if (it < 2) (n shr (8 * it)).toByte() else 0xEE.toByte() })

    /** A tracker's reply about the torrents [numbers], in this order. The torrent n has n seeders. */
    private fun reply(numbers: Iterable<Int>): ByteArray {
        val files = Entry.dict()
        for (n in numbers) files.map[BencodeKey.of(hash(n).toByteArray())] = Entry.dict().also {
            it["complete"] = Entry.of(n.toLong())
            it["downloaded"] = Entry.of(2L * n)
        }
        return Bencode.encode(Entry.dict().also { it["files"] = files })
    }

    @Test
    fun theReplySaysWhatItKnows() {
        val bytes = reply(listOf(1, 2, 300))
        val asked = listOf(hash(300), hash(1), hash(1), hash(7))
        assertEquals(
            mapOf(hash(1) to ScrapeResponse(1, 2, -1), hash(300) to ScrapeResponse(300, 600, -1)),
            HttpTrackerCodec.parseScrapeResponse(bytes, asked),
        )
        assertEquals(emptyMap(), HttpTrackerCodec.parseScrapeResponse(bytes, emptyList()))
    }

    @Test
    fun nonsenseInTheReplyIsPassedOver() {
        val key = String(hash(5).toByteArray(), Charsets.ISO_8859_1)
        fun parse(text: String) = HttpTrackerCodec.parseScrapeResponse(text.toByteArray(Charsets.ISO_8859_1), listOf(hash(5)))
        assertEquals(emptyMap(), parse("d5:filesd20:${key}i5e3:abcdeee"))
        assertEquals(mapOf(hash(5) to ScrapeResponse(-1, -1, -1)), parse("d5:filesd2:xyde20:${key}d8:completei-4eeee"))
        assertEquals(LibtorrentError.INVALID_FILES_ENTRY, assertFailsWith<TorrentException> { parse("d5:filesi1ee") }.error)
        assertEquals("go away", assertFailsWith<TrackerFailure> { parse("d14:failure reason7:go awaye") }.reason)
    }

    /** Trackers and what is in front of them refuse long URLs, so there are several requests, and no more than needed. */
    @Test
    fun aTrackerThatTalksTooMuchIsCutShort() {
        val long = "a".repeat(2_000_000)
        val body = "d14:failure reason${long.length}:${long}e".encodeToByteArray()
        assertEquals(1_000, assertFailsWith<TrackerFailure> { HttpTrackerCodec.parseAnnounceResponse(body) }.reason.length)
        val warned = "d8:intervali60e5:peers0:15:warning message${long.length}:${long}e".encodeToByteArray()
        assertEquals(1_000, HttpTrackerCodec.parseAnnounceResponse(warned).warning.length)
    }

    @Test
    fun manyHashesTakeAFewRequests() = liveTest { network, _ ->
        HttpOrigin { HttpOrigin.ok(reply(1..1000)) }.use { server ->
            val tracker = HttpTracker(network = network, allowPrivateAddresses = true)
            for ((count, requests) in listOf(0 to 0, 1 to 1, 64 to 1, 65 to 2, 1000 to 16)) {
                server.requests.clear()
                val asked = (1..count).map(::hash)
                val got = tracker.scrape("http://127.0.0.1:${server.port}/announce", asked + asked)
                assertEquals(asked.toSet(), got.keys)
                assertEquals(count, got[hash(count)]?.seeders ?: 0)
                assertEquals(requests, server.requests.size)
                assertTrue(server.requests.all { it.target.length < 5_000 })
            }
        }
    }
}
