package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.EngineException
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The complete magnet workflow through the public API: a seeder engine has the torrent;
 * a leecher engine, given ONLY a `magnet:?xt=urn:btih:…` link, fetches the metadata via
 * `ut_metadata`, builds the [TorrentInfo], and then downloads and verifies the data. It
 * does all of that by talking to the seeder. This exercises
 * [KiteTorrentEngine.addMagnet] end to end.
 */
class MagnetEndToEndTest {

    private val pieceLength = 32 * 1024

    private fun buildTorrent(name: String, data: ByteArray): TorrentInfo {
        val numPieces = (data.size + pieceLength - 1) / pieceLength
        val pieces = ByteArrayBuilder()
        for (p in 0 until numPieces) {
            val s = p * pieceLength
            pieces.append(Hasher.hash(data, s, minOf(pieceLength, data.size - s)).toByteArray())
        }
        val info = Entry.dict().apply {
            this["name"] = Entry.of(name)
            this["piece length"] = Entry.of(pieceLength.toLong())
            this["length"] = Entry.of(data.size.toLong())
            this["pieces"] = Entry.of(pieces.toByteArray())
        }
        return TorrentInfo.parse(Bencode.encode(Entry.dict().apply { this["info"] = info }))
    }

    private fun peerId(tag: String): PeerId {
        val b = ByteArray(20)
        tag.encodeToByteArray().copyInto(b, 0, 0, minOf(tag.length, 20))
        return PeerId.of(b)
    }

    @Test
    fun magnetDownloadBetweenTwoEngines() = liveTest { _, workers ->
        val data = ByteArray(90_000) { ((it * 53 + 7) and 0xff).toByte() }
        val torrent = buildTorrent("payload.bin", data)
        val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}&dn=payload")

        // seeder: has everything, serves both metadata (ut_metadata) and data
        val seederDisk = InMemoryDiskIo(torrent.storage)
        var off = 0
        for (p in 0 until torrent.numPieces) {
            val len = torrent.storage.pieceSize(p)
            seederDisk.write(p, 0, data.copyOfRange(off, off + len)); off += len
        }
        val seeder = KiteTorrentEngine(workers, peerId = peerId("KT-seed"), listenPort = 0)
        seeder.start()
        seeder.addTorrent(torrent, seederDisk)

        // leecher: starts from the magnet link, with no .torrent
        val leecher = KiteTorrentEngine(workers, peerId = peerId("KT-magnet"), listenPort = 0)
        leecher.start()
        var leecherDisk: InMemoryDiskIo? = null
        val session = leecher.addMagnet(
            magnet = magnet,
            peers = listOf(HostPort("127.0.0.1", seeder.boundListenPort)),
            diskFactory = { t -> InMemoryDiskIo(t.storage).also { leecherDisk = it } },
        )

        assertNotNull(session, "addMagnet should have fetched metadata and started a session")
        withTimeout(30_000) { while (!session.isSeeding()) delay(25) }

        seeder.close()
        leecher.close()

        assertTrue(
            leecherDisk!!.snapshot().copyOf(data.size).contentEquals(data),
            "data downloaded via magnet must match the seeder",
        )
    }

    /**
     * A v2 magnet link gives the info dictionary and with it the root of each file, but the hashes of the
     * pieces have to come from peers. The third engine gets them from the second one, which never
     * saw the torrent file.
     */
    @Test
    fun aV2MagnetGetsItsHashesFromPeers(): Unit = liveTest { _, workers ->
        val block = 16 * 1024
        val creator = CreateTorrent.Builder("files", pieceLength).addFile("a", 70_000).addFile("b", 5).addFile("c", 40_000).build(TorrentFormat.V2)
        val storage = creator.files()
        val data = ByteArray(storage.totalSize.toInt()) { ((it * 53 + 7) and 0xff).toByte() }
        storage.files.forEachIndexed { i, file ->
            val end = (file.offset + file.size).toInt()
            if (!file.isPadFile) creator.setFileV2Leaves(i, (file.offset.toInt() until end step block).map { Hasher256.hash(data, it, minOf(block, end - it)) })
        }
        val torrent = TorrentInfo.parse(creator.generateBuffer())
        val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btmh:1220${torrent.infoHashV2!!.toHex()}")
        val engines = List(3) { KiteTorrentEngine(workers, peerId = peerId("KT-$it"), listenPort = 0).also { engine -> engine.start() } }
        fun range(p: Int) = p * pieceLength until p * pieceLength + torrent.storage.pieceSize(p)

        val first = InMemoryDiskIo(torrent.storage)
        for (p in 0 until torrent.numPieces) first.write(p, 0, data.sliceArray(range(p)))
        engines[0].addTorrent(torrent, first)
        for (i in 1..2) {
            lateinit var disk: InMemoryDiskIo
            val session = engines[i].addMagnet(magnet, listOf(HostPort("127.0.0.1", engines[i - 1].boundListenPort)), diskFactory = { t -> InMemoryDiskIo(t.storage).also { disk = it } })
            assertNotNull(session, "engine $i got no metadata")
            assertFalse(session.torrent.hasPieceLayers)
            withTimeout(30_000) { while (!session.isSeeding()) delay(25) }
            for (p in 0 until torrent.numPieces) assertContentEquals(data.sliceArray(range(p)), disk.read(p, 0, torrent.storage.pieceSize(p)))
            engines[i - 1].close()
        }
        engines[2].close()
    }

    @Test
    fun metadataFitsEveryHashOfTheLink(): Unit = liveTest { _, workers ->
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val creator = CreateTorrent.Builder("one", pieceLength).addFile("a", data.size.toLong()).build(TorrentFormat.HYBRID)
        creator.setFileV2Leaves(0, listOf(Hasher256.hash(data, 0, data.size)))
        creator.setHash(0, Hasher.hash(data, 0, data.size))
        val torrent = TorrentInfo.parse(creator.generateBuffer())
        val seeder = KiteTorrentEngine(workers, listenPort = 0).also { it.start() }
        seeder.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
        val engine = KiteTorrentEngine(workers, listenPort = 0).also { it.start() }
        val v2 = torrent.infoHashV2!!.toHex()
        suspend fun add(hash: String) = engine.addMagnet(
            MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}&xt=urn:btmh:1220$hash"),
            listOf(HostPort("127.0.0.1", seeder.boundListenPort)),
            configure = { it.copy(isPaused = true) },
            diskFactory = { InMemoryDiskIo(it.storage) },
        )
        val other = (if (v2[0] == '0') "1" else "0") + v2.drop(1)
        assertEquals(EngineException.Reason.NO_METADATA, assertFailsWith<EngineException> { add(other) }.reason)
        assertEquals(torrent.id, add(v2).id)
        engine.close()
        seeder.close()
    }
}
