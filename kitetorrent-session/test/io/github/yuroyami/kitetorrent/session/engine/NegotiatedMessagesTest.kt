package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Availability accounting (#14), the fast extension (#17) and optional messages (#16). */
class NegotiatedMessagesTest {

    private val pieces = 8
    private val data = ScriptedPeer.data(pieces * ScriptedPeer.PIECE)
    private val torrent = ScriptedPeer.v1(data)
    private val block = 16 * 1024

    private fun bits(vararg set: Int) = Bitfield(pieces).apply { set.forEach { setBit(it) } }

    private suspend fun empty(settings: SettingsPack = SettingsPack(), body: suspend (TorrentSession) -> Unit) =
        ScriptedPeer.withSession(torrent, InMemoryDiskIo(torrent.storage), settings, block = body)

    private suspend fun seeding(body: suspend (TorrentSession) -> Unit) = empty { session ->
        ScriptedPeer.fill(session.disk, torrent, data)
        session.start()
        assertTrue(session.isSeeding())
        body(session)
    }

    // --- availability (#14) ---------------------------------------------------

    /** Reads the counts while the peer is still connected: right after its script ran out. */
    private suspend fun countsDuring(session: TorrentSession, vararg script: PeerMessage): List<Int> {
        val counts = CompletableDeferred<List<Int>>()
        val duplex = object : FakeStream(script.toList()) {
            override suspend fun atEnd() { counts.complete(session.pieceAvailability().toList()) }
        }
        session.start()
        session.acceptInbound(duplex, {}, Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(9)))
        return counts.await()
    }

    private abstract class FakeStream(script: List<PeerMessage>) : io.github.yuroyami.kitetorrent.session.peer.ByteStream {
        private val inner = FakeDuplex().apply { script.forEach { feed(it.encode()) } }
        override val remoteAddress get() = inner.remoteAddress
        override suspend fun write(bytes: ByteArray) = inner.write(bytes)
        override suspend fun readExactly(n: Int): ByteArray = try {
            inner.readExactly(n)
        } catch (e: RuntimeException) {
            atEnd()
            throw e
        }
        abstract suspend fun atEnd()
    }

    @Test
    fun aPeerCountsOncePerPieceAndLeavesNothingBehind() = runBlocking {
        val some = PeerMessage.Bitfield(bits(1, 3))
        val all = PeerMessage.Bitfield(bits(0, 1, 2, 3, 4, 5, 6, 7))
        val ones = List(pieces) { 1 }
        val zeros = List(pieces) { 0 }
        val someCounts = List(pieces) { if (it == 1 || it == 3) 1 else 0 }
        val cases = listOf(
            listOf(some, some, some) to someCounts,
            listOf(all, all) to ones,
            listOf(PeerMessage.Have(3), PeerMessage.Have(1), PeerMessage.Have(3), PeerMessage.Have(3)) to someCounts,
            listOf(some, PeerMessage.Have(1), PeerMessage.Have(3)) to someCounts,
            // the first statement stands, later ones are ignored
            listOf(PeerMessage.HaveAll, PeerMessage.HaveNone) to ones,
            listOf(PeerMessage.HaveAll, PeerMessage.HaveAll, PeerMessage.Have(2)) to ones,
            listOf(PeerMessage.HaveNone, all) to zeros,
            listOf(some, all) to someCounts,
            listOf(PeerMessage.Have(0), some) to someCounts,
        )
        empty { session ->
            for ((script, expected) in cases) {
                assertEquals(expected, countsDuring(session, *script.toTypedArray()), "$script")
                assertEquals(zeros, session.pieceAvailability().toList(), "after $script")
            }
        }
    }

    @Test
    fun aHaveOutsideTheTorrentEndsTheConnection() = runBlocking {
        empty { session ->
            val answer = ScriptedPeer.run(session, PeerMessage.Have(pieces), PeerMessage.Interested)
            assertTrue(PeerMessage.Unchoke !in answer)
        }
    }

    // --- fast extension (#17) -------------------------------------------------

    /** One block of pipeline, so that the first request shows the first choice. */
    private fun oneAtATime() = SettingsPack().apply { setInt(IntSetting.MAX_OUT_REQUEST_QUEUE, 1) }

    private fun List<PeerMessage>.requests() = filterIsInstance<PeerMessage.Request>()

    @Test
    @Proves(IntSetting.MAX_OUT_REQUEST_QUEUE)
    fun soManyRequestsWaitAtAPeer() = runBlocking {
        for (most in 1..3) empty(SettingsPack().apply { setInt(IntSetting.MAX_OUT_REQUEST_QUEUE, most) }) { session ->
            assertEquals(most, ScriptedPeer.run(session, PeerMessage.HaveAll, PeerMessage.Unchoke).requests().size)
        }
    }

    @Test
    fun aSuggestedPieceIsRequestedFirst() = runBlocking {
        for (wanted in 0 until pieces) empty(oneAtATime()) { session ->
            val answer = ScriptedPeer.run(session, PeerMessage.HaveAll, PeerMessage.Suggest(wanted), PeerMessage.Unchoke)
            assertEquals(wanted, answer.requests().first().piece)
        }
    }

    @Test
    fun suggestionsNobodyCanUseAreIgnored() = runBlocking {
        empty { session ->
            val answer = ScriptedPeer.run(
                session, PeerMessage.Bitfield(bits(2)),
                PeerMessage.Suggest(Int.MAX_VALUE), PeerMessage.Suggest(pieces), PeerMessage.Suggest(5), PeerMessage.Unchoke,
            )
            assertEquals(setOf(2), answer.requests().map { it.piece }.toSet())
        }
    }

    @Test
    fun allowedFastPiecesAreRequestedWhileChoked() = runBlocking {
        empty { session ->
            val answer = ScriptedPeer.run(session, PeerMessage.HaveAll, PeerMessage.AllowedFast(6))
            assertEquals(4, answer.requests().size)
            assertTrue(answer.requests().all { it.piece == 6 })
        }
    }

    @Test
    fun haveNoneMeansThereIsNothingToRequest() = runBlocking {
        empty { session ->
            val answer = ScriptedPeer.run(session, PeerMessage.HaveNone, PeerMessage.Unchoke)
            assertEquals(emptyList(), answer.requests())
        }
    }

    @Test
    fun weSayThatWeAreInterestedOnlyWhileAPeerHasSomethingForUs() = runBlocking {
        fun List<PeerMessage>.interest() = filter { it == PeerMessage.Interested || it == PeerMessage.NotInterested }
        empty { session ->
            assertEquals(emptyList(), ScriptedPeer.run(session, PeerMessage.HaveNone).interest())
            assertEquals(listOf<PeerMessage>(PeerMessage.Interested), ScriptedPeer.run(session, PeerMessage.HaveNone, PeerMessage.Have(2), PeerMessage.Have(3)).interest())
            assertEquals(listOf<PeerMessage>(PeerMessage.Interested), ScriptedPeer.run(session, PeerMessage.Bitfield(bits(1))).interest())
        }
        seeding { session -> assertEquals(emptyList(), ScriptedPeer.run(session, PeerMessage.HaveAll).interest()) }
        empty { session ->
            session.start()
            var toldSo = false
            val peer = FakeDuplex(waitForMore = true)
            coroutineScope {
                launch { session.acceptInbound(peer, { peer.end() }, Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(5))) }
                peer.feed(PeerMessage.Bitfield(bits(1)).encode())
                withTimeout(10_000) { while (PeerMessage.Interested !in ScriptedPeer.sent(peer)) delay(5) }
                session.setPiecePriority(1, 0)
                withTimeout(10_000) { while (PeerMessage.NotInterested !in ScriptedPeer.sent(peer)) delay(5) }
                toldSo = true
                peer.end()
            }
            assertTrue(toldSo)
        }
    }

    /** Each of them would otherwise go through all pieces under the lock of the torrent. */
    @Test
    fun aRepeatedBitfieldCostsNothing() = runBlocking {
        val torrent = FileStorage.of("big", 16 * 1024, listOf(FileEntry("big", 200_000L * 16 * 1024, 0L)))
            .let { storage -> TorrentInfo.parse(CreateTorrent(storage, TorrentFormat.V1).also { t -> repeat(storage.numPieces) { t.setHash(it, Sha1Hash.of(ByteArray(20) { 1 })) } }.generateBuffer()) }
        val nothing = object : DiskIo by InMemoryDiskIo(ScriptedPeer.v1(ScriptedPeer.data(1)).storage) {
            override suspend fun checkExistingFiles() = BooleanArray(torrent.numPieces)
        }
        ScriptedPeer.withSession(torrent, nothing) { session ->
            session.start()
            val most = Bitfield(torrent.numPieces, true).also { it.clearBit(0) }
            val script = Array<PeerMessage>(5_000) { PeerMessage.HaveNone }
            withTimeout(8_000) { ScriptedPeer.run(session, PeerMessage.Bitfield(most), *script) }
        }
    }

    @Test
    fun ourAvailabilityUsesTheShortFormWhenThePeerKnowsIt() = runBlocking {
        val plain = ByteArray(8)
        empty { session ->
            assertEquals(PeerMessage.HaveNone, ScriptedPeer.run(session).first())
            assertEquals(emptyList(), ScriptedPeer.run(session, reserved = plain))
        }
        seeding { session ->
            assertEquals(PeerMessage.HaveAll, ScriptedPeer.run(session).first())
            assertEquals(PeerMessage.Bitfield(bits(0, 1, 2, 3, 4, 5, 6, 7)), ScriptedPeer.run(session, reserved = plain).first())
            session.updateOptions { it.copy(superSeeding = true) }
            val answer = ScriptedPeer.run(session)
            assertEquals(PeerMessage.HaveNone, answer.first())
            assertEquals(1, answer.count { it is PeerMessage.Have })
        }
    }

    // --- nothing that was not negotiated (#16) --------------------------------

    @Test
    fun aPlainPeerGetsOnlyTheOriginalMessages() = runBlocking {
        val request = PeerMessage.Request(0, 0, block)
        seeding { session ->
            val plain = ScriptedPeer.run(session, request, PeerMessage.Interested, reserved = ByteArray(8))
            assertTrue(plain.all { it.id in 0..8 }, "$plain")
            val full = ScriptedPeer.run(session, request, PeerMessage.Interested)
            assertTrue(PeerMessage.RejectRequest(0, 0, block) in full)
            assertTrue(full.any { it is PeerMessage.Extended })
        }
    }

    @Test
    fun usingAnExtensionWithoutNegotiatingItEndsTheConnection() = runBlocking {
        empty { session ->
            for (msg in listOf(
                PeerMessage.HaveAll, PeerMessage.HaveNone, PeerMessage.Suggest(1), PeerMessage.AllowedFast(1),
                PeerMessage.RejectRequest(0, 0, block), PeerMessage.Extended(0, ExtensionHandshake.build()),
            )) {
                val answer = ScriptedPeer.run(session, msg, PeerMessage.Interested, reserved = ByteArray(8))
                assertTrue(PeerMessage.Unchoke !in answer, "$msg")
            }
        }
    }

    @Test
    fun metadataIsAnsweredOnlyUnderAnIdThePeerChose() = runBlocking {
        val ask = PeerMessage.Extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeRequest(0))
        fun hello(m: String) = PeerMessage.Extended(0, "d1:md${m}ee".encodeToByteArray())
        suspend fun ids(session: TorrentSession, vararg script: PeerMessage) =
            ScriptedPeer.run(session, *script).filterIsInstance<PeerMessage.Extended>().map { it.extId }.drop(1)
        empty { session ->
            assertEquals(emptyList(), ids(session, ask))
            assertEquals(listOf(9), ids(session, hello("11:ut_metadatai9e"), ask))
            for (id in listOf(-1, 0, 256)) assertEquals(emptyList(), ids(session, hello("11:ut_metadatai${id}e"), ask))
            assertEquals(emptyList(), ids(session, hello("1:xi9e11:ut_metadatai9e"), ask), "one id for two extensions")
            // a second handshake that names nothing keeps the id, one with id 0 withdraws it
            assertEquals(listOf(9), ids(session, hello("11:ut_metadatai9e"), hello(""), ask))
            assertEquals(emptyList(), ids(session, hello("11:ut_metadatai9e"), hello("11:ut_metadatai0e"), ask))
        }
    }
}
