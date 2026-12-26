package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.tracker.TrackerKey
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a torrent tells its peers and its trackers about itself. */
class DiscoveryRulesTest {
    private val data = ScriptedPeer.data(4 * ScriptedPeer.PIECE + 1000)
    private val public = ScriptedPeer.v1(data)

    private val private: TorrentInfo = run {
        val info = Entry.dict()
        info["length"] = Entry.of(data.size.toLong())
        info["name"] = Entry.of("t.bin")
        info["piece length"] = Entry.of(ScriptedPeer.PIECE.toLong())
        info["pieces"] = Entry.of((0 until public.numPieces).fold(ByteArray(0)) { all, p -> all + public.pieceHashV1(p)!!.toByteArray() })
        info["private"] = Entry.of(1L)
        TorrentInfo.parse(Bencode.encode(Entry.dict().also { it["info"] = info }))
    }

    private fun withSession(torrent: TorrentInfo, settings: SettingsPack = SettingsPack(), block: suspend (TorrentSession) -> Unit) = runBlocking {
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), settings, block = block)
    }

    /** What a session with a DHT node sends to a peer that supports everything. */
    private fun greeting(torrent: TorrentInfo, settings: SettingsPack = SettingsPack()): List<PeerMessage> {
        var sent = emptyList<PeerMessage>()
        withSession(torrent, settings) { session ->
            session.links = EngineLinks(advertisedPort = { 7001 }, dhtPort = { 7002 })
            val reserved = ByteArray(8).also { it[5] = 0x10; it[7] = 0x05 }
            sent = ScriptedPeer.run(session, PeerMessage.HaveNone, reserved = reserved)
        }
        return sent
    }

    private fun List<PeerMessage>.handshake() = ExtensionHandshake.parse(filterIsInstance<PeerMessage.Extended>().first().payload)!!

    @Test
    fun aPrivateTorrentDoesNotOfferPeerExchangeOrTheDht() {
        assertTrue(private.isPrivate)
        val open = greeting(public)
        assertEquals(7002, open.filterIsInstance<PeerMessage.Port>().single().port)
        assertTrue(ExtensionHandshake.UT_PEX in open.handshake().named)

        val closed = greeting(private)
        assertTrue(closed.none { it is PeerMessage.Port })
        assertTrue(ExtensionHandshake.UT_PEX !in closed.handshake().named)
    }

    /** Whoever has it from a tracker that knows its members has the torrent file. */
    @Test
    fun aPrivateTorrentDoesNotHandOutItsMetadata() {
        val hello = PeerMessage.Extended(0, "d1:md11:ut_metadatai7eee".encodeToByteArray())
        val ask = PeerMessage.Extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeRequest(0))
        fun answers(torrent: TorrentInfo): List<PeerMessage.Extended> {
            var sent = emptyList<PeerMessage>()
            withSession(torrent) { sent = ScriptedPeer.run(it, hello, ask) }
            return sent.filterIsInstance<PeerMessage.Extended>()
        }
        val open = answers(public)
        assertEquals(listOf(0, 7), open.map { it.extId })
        assertEquals(public.infoSize.toLong(), open.handshake().metadataSize)
        val closed = answers(private)
        assertEquals(listOf(0), closed.map { it.extId })
        assertNull(closed.handshake().metadataSize)
        assertTrue(ExtensionHandshake.UT_METADATA !in closed.handshake().named)
    }

    @Test
    fun anAnonymousPeerDoesNotSayWhatItIs() {
        val anonymous = greeting(public, SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, true) }).handshake()
        assertNull(anonymous.clientVersion)
        assertTrue(!greeting(public).handshake().clientVersion.isNullOrEmpty())
    }

    @Test
    fun peerExchangeCarriesBothFamiliesEachWithItsOwnLimit() {
        val v4 = (1..70).map { HostPort("10.0.0.$it", 1000 + it) }
        val v6 = (1..60).map { HostPort("2001:db8::$it", 2000 + it) }
        val entries = TorrentSession.pexEntries((v6 + HostPort("by.name", 1) + v4).toSet())
        assertEquals((v4.take(50) + v6.take(50)).toSet(), entries.keys)
        val message = UtPex.parse(UtPex.encode(entries.values.toList(), includeEmpty = false))!!
        assertEquals(50, message.added.count { it.isV4 })
        assertEquals(50, message.added.count { !it.isV4 })
    }

    @Test
    fun leftCountsOnlyWhatIsWantedAndNotThere() = withSession(public) { session ->
        val size = data.size.toLong()
        assertEquals(size, session.bytesLeft())

        // traffic is not possession: a piece that arrives corrupt leaves it as it was
        var failed = false
        session.links = EngineLinks(onAlert = { if ("hash" in it.message().lowercase()) failed = true })
        ScriptedPeer.seed(session, "10.0.0.1:1", done = { failed }) { ByteArray(it.length) { 1 } }
        assertTrue(session.bytesDownloaded >= 1000) // the last piece, which has only that much, may come first
        delay(20)
        assertTrue(session.bytesLeft() in size - 3 * 16384..size, "${session.bytesLeft()}")
    }

    @Test
    fun leftIsRightAfterARestart() = withSession(public) { session ->
        val piece = ScriptedPeer.PIECE.toLong()
        session.applyResumeData(
            session.saveResumeData().copy(
                havePieces = Bitfield(5).also { it.setBit(0) },
                unfinishedPieces = mapOf(1 to Bitfield(4).also { it.setBit(2) }),
                history = TorrentHistory(totalDownloaded = 100L * data.size),
            ),
        )
        assertEquals(3 * piece - 16384 + 1000, session.bytesLeft())
        session.setPiecePriority(2, 0)
        assertEquals(2 * piece - 16384 + 1000, session.bytesLeft())
        for (p in 0 until 5) session.setPiecePriority(p, 0)
        assertEquals(0, session.bytesLeft())
    }

    @Test
    fun theTrackerKeyIsKeptInTheResumeDataUnlessWeAreAnonymous() {
        var key = 0
        withSession(public) { session ->
            key = session.saveResumeData().trackerKey
            assertNotEquals(0, key)
            assertEquals(key, session.saveResumeData().trackerKey)
        }
        withSession(public) { session ->
            val fresh = session.saveResumeData()
            session.applyResumeData(fresh.copy(trackerKey = key))
            assertEquals(key, session.saveResumeData().trackerKey)
        }
        withSession(public, SettingsPack().apply { setBool(BoolSetting.ANONYMOUS_MODE, true) }) { session ->
            assertEquals(0, session.saveResumeData().trackerKey)
        }
    }

    @Test
    fun derivedKeysDifferByTorrentAndBySecret() {
        val keys = listOf(1, 2).flatMap { secret -> listOf(public, private).map { TrackerKey.derive(ByteArray(20) { secret.toByte() }, it.infoHashV1!!) } }
        assertEquals(4, keys.toSet().size)
        assertTrue(0 !in keys)
        assertEquals(keys[0], TrackerKey.derive(ByteArray(20) { 1 }, public.infoHashV1!!))
    }
}
