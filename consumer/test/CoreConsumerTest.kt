package io.github.yuroyami.kitetorrent.consumer

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/** What an app does with the core, with the public API alone. */
class CoreConsumerTest {
    private fun torrent(): TorrentInfo {
        val data = ByteArray(40_000) { it.toByte() }
        val made = CreateTorrent.Builder(name = "a.bin", pieceLength = 32 * 1024)
            .addFile(relPath = "a.bin", size = data.size.toLong())
            .build(TorrentFormat.V1)
            .addTracker(url = "http://tracker.example/announce", tier = 0)
        val storage = made.files()
        for (piece in 0 until storage.numPieces) {
            made.setHash(piece, Hasher.hash(data, piece * storage.pieceLength, storage.pieceSize(piece)))
        }
        return TorrentInfo.parse(made.generateBuffer())
    }

    @Test
    fun aTorrentIsMadeAndRead() {
        val torrent = torrent()
        assertEquals("a.bin", torrent.name)
        assertEquals(listOf(listOf("http://tracker.example/announce")), torrent.trackers)
        assertEquals(TorrentId(torrent.infoHashV1, null), torrent.id)
    }

    @Test
    fun aMagnetLinkNamesTheSameTorrent() {
        val torrent = torrent()
        val magnet = MagnetUri.parseMagnetUri(MagnetUri.makeMagnetUri(torrent))
        assertEquals(torrent.infoHashV1, magnet.infoHashV1)
    }

    @Test
    fun hashesAreValues() {
        val hash = Sha1Hash.fromHex("00".repeat(19) + "ff")
        assertEquals(hash, Sha1Hash.of(hash.toByteArray()))
        assertEquals(hash.hashCode(), Sha1Hash.fromHex(hash.toHex()).hashCode())
        assertEquals(1, setOf(hash, Sha1Hash.of(hash.toByteArray())).size)
    }

    @Test
    fun settingsAndAddresses() {
        val settings = SettingsPack().apply { setInt(IntSetting.CONNECTIONS_LIMIT, 50) }
        assertEquals(50, settings.getInt(IntSetting.CONNECTIONS_LIMIT))
        assertEquals(6881, HostPort("10.0.0.1", 6881).port)
    }
}
