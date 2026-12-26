package io.github.yuroyami.kitetorrent.session.peer

import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.ServersInMemory
import io.github.yuroyami.kitetorrent.session.net.ServersInMemory.Reply
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Which answers of a web seed are taken for the bytes of a torrent. */
class WebSeedAnswersTest {
    private val piece = 16 * 1024
    private val data = ByteArray(40_000) { (it * 7 / 3).toByte() }
    private val torrent = FileStorage.of("t", piece, listOf(FileEntry("t/a", 10_000, 0), FileEntry("t/b", 30_000, 10_000))).let { storage ->
        val create = CreateTorrent(storage, TorrentFormat.V1)
        for (p in 0 until storage.numPieces) create.setHash(p, Hasher.hash(data, p * piece, storage.pieceSize(p)))
        TorrentInfo.parse(create.generateBuffer())
    }

    private fun seed(servers: ServersInMemory) = WebSeed(servers.fetcher(), "https://seed.test/files", torrent) { 20_000 }

    private fun part(ask: ServersInMemory.Ask, said: (Int, Int, Int) -> String = { from, to, size -> "bytes $from-$to/$size" }): Reply {
        val file = if ("/a" in ask.url) data.copyOf(10_000) else data.copyOfRange(10_000, 40_000)
        val (from, to) = ask.headers.getValue("range").removePrefix("bytes=").split('-').map { it.toInt() }
        return Reply(206, file.copyOfRange(from, to + 1), "Content-Range" to said(from, to, file.size))
    }

    @Test
    fun aPieceIsPutTogetherFromItsFiles(): Unit = runBlocking {
        ServersInMemory { part(it) }.use { servers ->
            val seed = seed(servers)
            assertContentEquals(data.copyOf(piece), seed.downloadPiece(0))
            assertContentEquals(data.copyOfRange(2 * piece, 40_000), seed.downloadPiece(2))
            assertEquals(listOf("https://seed.test/files/t/a", "https://seed.test/files/t/b", "https://seed.test/files/t/b"), servers.asked.map { it.url })
            seed.close()
        }
        ServersInMemory { part(it) { from, to, _ -> "bytes $from-$to/*" } }.use { assertContentEquals(data.copyOfRange(100, 200), seed(it).fetchBlock(0, 100, 100)) }
        ServersInMemory { Reply(200, data.copyOf(10_000)) }.use { assertContentEquals(data.copyOf(10_000), seed(it).fetchBlock(0, 0, 10_000)) }
    }

    @Test
    fun whatIsNotTheRangeIsRefused(): Unit = runBlocking {
        val wrong = listOf<(ServersInMemory.Ask) -> Reply>(
            { part(it) { from, to, size -> "bytes ${from + 1}-${to + 1}/$size" } },
            { part(it) { from, to, _ -> "bytes $from-$to/99" } },
            { part(it) { from, to, size -> "$from-$to/$size" } },
            { Reply(206, ByteArray(100)) },
            { Reply(206, ByteArray(99), "Content-Range" to "bytes 100-199/10000") },
            { Reply(200, ByteArray(100)) },
            { Reply(404) },
        )
        for (answer in wrong) ServersInMemory(answer).use { assertFailsWith<TorrentException> { seed(it).fetchBlock(0, 100, 100) } }
    }

    @Test
    fun whereARedirectLeadsIsRememberedUntilItFails(): Unit = runBlocking {
        var isGone = false
        ServersInMemory { ask ->
            when {
                "seed.test" in ask.url -> Reply(302, ByteArray(0), "Location" to "https://mirror.test/t/a")
                isGone -> Reply(410).also { isGone = false }
                else -> part(ask)
            }
        }.use { servers ->
            val seed = seed(servers)
            repeat(2) { assertContentEquals(data.copyOf(100), seed.fetchBlock(0, 0, 100)) }
            assertEquals(1, servers.asked.count { "seed.test" in it.url })
            isGone = true
            assertContentEquals(data.copyOf(100), seed.fetchBlock(0, 0, 100))
            assertEquals(2, servers.asked.count { "seed.test" in it.url })
        }
    }
}
