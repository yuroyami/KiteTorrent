package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.TempDirectory
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The whole way on every platform that has an engine: from real files over real sockets into real files. */
class LiveExchangeTest {
    private val directory = TempDirectory()
    private val data = ScriptedPeer.data(200_000)
    private val torrent = testTorrent(
        data, name = "t",
        files = listOf("a" to 70_000, "b" to 130_000).map { (name, size) ->
            Entry.dict().apply {
                this["length"] = Entry.of(size.toLong())
                this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
            }
        },
    )

    @AfterTest
    fun cleanUp() = directory.close()

    private fun exchange(utp: Boolean) = engineTest { scope ->
        val engines = List(2) { KiteTorrentEngine(scope, listenPort = 0, enableUtp = utp, settings = localSettings()).also { it.start() } }
        val full = FileDiskIo(torrent.storage, directory / "from").also { ScriptedPeer.fill(it, torrent, data) }
        engines[0].addTorrent(torrent, full)
        val session = engines[1].addTorrent(torrent, FileDiskIo(torrent.storage, directory / "to"))
        session.connect(listOf(HostPort("127.0.0.1", engines[0].boundListenPort)))
        if (utp) until("a µTP connection") { engines[0].numUtpStreams() == 1 }
        until("the download", 30_000) { session.isSeeding() }
        engines.forEach { it.close() }
        val files = listOf("a", "b").map { name -> SystemFileSystem.source(Path(directory / "to/t/$name")).buffered().use { it.readByteArray() } }
        assertEquals(listOf(70_000, 130_000), files.map { it.size })
        assertTrue((files[0] + files[1]).contentEquals(data))
    }

    @Test
    fun overTcp() = exchange(utp = false)

    @Test
    fun overUtp() = exchange(utp = true)
}
