package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.HashFailedAlert
import io.github.yuroyami.kitetorrent.alert.PeerBanAlert
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** Downloads that hit a bad moment and have to go on, with peers that stay connected. */
class SwarmRecoveryTest {

    /** A peer that stays and answers each request with what [answer] makes of it. */
    private class Peer(
        session: TorrentSession,
        address: String,
        scope: CoroutineScope,
        vararg script: PeerMessage,
        val answer: (PeerMessage.Request) -> PeerMessage?,
    ) {
        val duplex = FakeDuplex(waitForMore = true, remoteAddress = address)
        private var answered = 0
        val job: Job

        init {
            for (message in script) duplex.feed(message.encode())
            val id = PeerId.of(Hasher.hash(address.encodeToByteArray()).toByteArray())
            val hello = Handshake.of(session.torrent.wireInfoHash(), id, Handshake.defaultReserved())
            job = scope.launch {
                session.start()
                session.acceptInbound(duplex, { duplex.end() }, hello)
            }
            scope.launch {
                while (true) {
                    val all = requests()
                    for (request in all.drop(answered)) answer(request)?.let { duplex.feed(it.encode()) }
                    answered = all.size
                    delay(2)
                }
            }
        }

        fun requests() = ScriptedPeer.sent(duplex).filterIsInstance<PeerMessage.Request>()
    }

    private fun good(data: ByteArray): (PeerMessage.Request) -> PeerMessage = { r ->
        val at = r.piece * ScriptedPeer.PIECE + r.begin
        PeerMessage.Piece(r.piece, r.begin, data.copyOfRange(at, at + r.length))
    }

    private val seedScript = arrayOf(PeerMessage.HaveAll, PeerMessage.Unchoke)

    /** Run [block] with a session over [pieces] pieces, and a scope for its peers. */
    private fun swarm(
        pieces: Int,
        disk: (ByteArray, InMemoryDiskIo) -> DiskIo = { _, memory -> memory },
        settings: SettingsPack = SettingsPack(),
        block: suspend (TorrentSession, CoroutineScope, ByteArray) -> Unit,
    ) = runBlocking {
        val data = ScriptedPeer.data(pieces * ScriptedPeer.PIECE)
        val torrent = ScriptedPeer.v1(data)
        ScriptedPeer.withSession(torrent, disk(data, InMemoryDiskIo(torrent.storage)), settings) { session ->
            val peers = CoroutineScope(coroutineContext + Job())
            try {
                withTimeout(40_000) { block(session, peers, data) }
            } finally {
                peers.cancel()
                session.cancel()
            }
        }
    }

    private suspend fun until(done: suspend () -> Boolean) {
        while (!done()) delay(10)
    }

    @Test
    fun aSuggestedPieceThatIsBusyDoesNotStopTheOthers() = swarm(40) { session, scope, data ->
        val slow = Peer(session, "10.0.0.1:1", scope, *seedScript) { null }
        until { slow.requests().groupBy { it.piece }.any { it.value.size == 4 } }
        val busy = slow.requests().groupBy { it.piece }.entries.first { it.value.size == 4 }.key
        Peer(session, "10.0.0.2:1", scope, PeerMessage.HaveAll, PeerMessage.Suggest(busy), PeerMessage.Unchoke, answer = good(data))
        // all but what the slow one holds on to
        until { session.numHave() >= 38 }
    }

    @Test
    fun blocksOfAPeerThatLeavesGoToOneThatIsAlreadyConnected() = swarm(2) { session, scope, data ->
        session.start()
        val first = PeerMessage.Bitfield(Bitfield(2).also { it.setBit(0) })
        val a = Peer(session, "10.0.0.1:1", scope, first, PeerMessage.Unchoke) { null }
        until { a.requests().size == 4 }
        Peer(session, "10.0.0.2:1", scope, first, PeerMessage.Unchoke, answer = good(data))
        delay(100)
        a.duplex.end()
        withTimeout(10_000) { until { session.numHave() == 1 } }
    }

    /** A piece that failed is fetched from one peer alone. That one may not keep it for good. */
    @Test
    @Proves(IntSetting.REQUEST_TIMEOUT)
    fun aQuietPeerDoesNotKeepAFailedPieceFromTheOthers() {
        val settings = SettingsPack().also {
            it.setInt(IntSetting.PIECE_TIMEOUT, 1)
            it.setInt(IntSetting.REQUEST_TIMEOUT, 2)
        }
        swarm(4, settings = settings) { session, scope, data ->
            session.start()
            var failed = false
            session.links = EngineLinks(onAlert = { if (it is HashFailedAlert) failed = true })
            val first = PeerMessage.Bitfield(Bitfield(4).also { it.setBit(0) })
            // spoils the piece together with the other one, so that neither is certain to be guilty
            val quiet = Peer(session, "10.6.6.6:1", scope, first, PeerMessage.Unchoke) { r ->
                when {
                    failed || r.begin == 0 -> null
                    else -> PeerMessage.Piece(r.piece, r.begin, ByteArray(r.length) { 1 })
                }
            }
            until { quiet.requests().size >= 4 }
            Peer(session, "10.0.0.1:1", scope, *seedScript) { r -> if (failed || r.piece == 0) good(data)(r) else null }
            withTimeout(20_000) { until { failed } }
            withTimeout(15_000) { until { session.isSeeding() } }
        }
    }

    /** Whoever stops while a block is on its way to the disk leaves the piece checked. */
    @Test
    fun aPieceIsCheckedEvenIfItsPeerIsCancelledInBetween() = runBlocking {
        for (cancelAtWrite in listOf(true, false)) {
            val entered = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            fun slow(memory: InMemoryDiskIo) = object : DiskIo by memory {
                var writes = 0
                private suspend fun stop() { entered.complete(Unit); go.await() }
                override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                    memory.write(piece, offset, data)
                    if (++writes == 4 && cancelAtWrite) stop()
                }
                override suspend fun hashPiece(piece: Int): PieceHashes {
                    if (!cancelAtWrite && writes == 4) stop()
                    return memory.hashPiece(piece)
                }
            }
            swarm(1, { _, memory -> slow(memory) }) { session, scope, data ->
                val peer = Peer(session, "10.0.0.1:1", scope, *seedScript, answer = good(data))
                entered.await()
                peer.job.cancel()
                go.complete(Unit)
                until { session.isSeeding() }
            }
        }
    }

    @Test
    fun aPeerThatRefusesEverythingIsNotAskedInALoop() {
        for (script in listOf(seedScript, arrayOf(PeerMessage.HaveAll, PeerMessage.AllowedFast(3)))) swarm(8) { session, scope, _ ->
            val peer = Peer(session, "10.0.0.1:1", scope, *script) { PeerMessage.RejectRequest(it.piece, it.begin, it.length) }
            until { peer.requests().isNotEmpty() }
            delay(1000)
            assertTrue(peer.requests().size < 100, "asked ${peer.requests().size} times")
        }
    }

    @Test
    fun oneBadPeerDoesNotGetTheGoodOnesBanned() = swarm(32) { session, scope, data ->
        val banned = ArrayList<String>()
        session.links = EngineLinks(onAlert = { if (it is PeerBanAlert) banned += it.message() })
        session.start()
        val spoiled = HashSet<Int>()
        Peer(session, "10.6.6.6:4000", scope, *seedScript) { r ->
            if (spoiled.add(r.piece)) PeerMessage.Piece(r.piece, r.begin, ByteArray(r.length) { 1 })
            else good(data)(r) // so that it is asked for more, and spoils enough to be banned
        }
        for (n in 1..4) Peer(session, "10.0.0.$n:5000", scope, *seedScript, answer = good(data))
        until { "10.6.6.6" in banned.joinToString() }
        until { session.numHave() >= 31 }
        assertEquals(1, banned.size, "$banned")
    }

    @Test
    fun wrongBytesOnDiskAreNotThePeersFault() = swarm(16) { session, scope, data ->
        val alerts = ArrayList<Alert>()
        session.links = EngineLinks(onAlert = { alerts += it })
        // a former run says it has one block of each of four pieces, and what is there is wrong
        for (piece in 0 until 4) session.disk.write(piece, 0, ByteArray(16384))
        val block = { Bitfield(4).also { it.setBit(0) } }
        session.applyResumeData(session.saveResumeData().copy(unfinishedPieces = (0 until 4).associateWith { block() }))
        Peer(session, "10.0.0.1:5000", scope, *seedScript, answer = good(data))
        until { session.isSeeding() }
        assertTrue(alerts.none { it is PeerBanAlert })
    }

    @Test
    fun aPieceThatWasSavedBeforeItsCheckIsCheckedOnResume() = swarm(4) { session, scope, data ->
        ScriptedPeer.fill(session.disk, session.torrent, data)
        val whole = Bitfield(4).also { it.setAll() }
        session.applyResumeData(session.saveResumeData().copy(unfinishedPieces = mapOf(2 to whole)))
        assertEquals(1, session.numHave())
        Peer(session, "10.0.0.1:5000", scope, *seedScript, answer = good(data))
        until { session.isSeeding() }
    }

    @Test
    fun resumeDataThatCannotBeUsedChangesNoPriority() = runBlocking {
        val torrent = ScriptedPeer.v1(ScriptedPeer.data(ScriptedPeer.PIECE))
        val told = ArrayList<List<Int>>()
        val memory = InMemoryDiskIo(torrent.storage)
        val disk = object : DiskIo by memory {
            override suspend fun setFilePriorities(priorities: IntArray) { told += priorities.toList() }
            override suspend fun fingerprints(): List<String> = throw IOException("no")
        }
        ScriptedPeer.withSession(torrent, disk) { session ->
            val saved = ResumeSnapshot(torrent, havePieces = Bitfield(1, true), filePriorities = listOf(0))
            assertFailsWith<IOException> { session.applyResumeData(saved) }
            assertEquals(listOf(listOf(0), listOf(4)), told)
        }
    }

    @Test
    fun aCheckFromBeforeTheStartComesToItsEnd() = runBlocking {
        val torrent = ScriptedPeer.v1(ScriptedPeer.data(ScriptedPeer.PIECE))
        val memory = InMemoryDiskIo(torrent.storage)
        val checks = Channel<Unit>(Channel.UNLIMITED)
        val gate = CompletableDeferred<Unit>()
        val disk = object : DiskIo by memory {
            override suspend fun checkExistingFiles(): BooleanArray? {
                checks.send(Unit)
                gate.await()
                return memory.checkExistingFiles()
            }
        }
        ScriptedPeer.withSession(torrent, disk) { session ->
            coroutineScope {
                session.pause()
                val check = launch { session.recheck() }
                withTimeout(10_000) { checks.receive() }
                session.start() // which ends the check
                gate.complete(Unit)
                withTimeout(10_000) { check.join() }
            }
        }
    }

    @Test
    fun aPieceIsCheckedOnlyWhenItsLastWriteIsDone() = swarm(4, disk = { _, memory ->
        object : DiskIo by memory {
            override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                if (offset == 0) delay(50) // the other blocks overtake this one
                memory.write(piece, offset, data)
            }
        }
    }) { session, scope, data ->
        val alerts = ArrayList<Alert>()
        session.links = EngineLinks(onAlert = { alerts += it })
        for (n in 1..3) Peer(session, "10.0.0.$n:1", scope, *seedScript, answer = good(data))
        until { session.isSeeding() }
        assertTrue(alerts.none { "hash" in it.message().lowercase() }, "${alerts.map { it.message() }}")
    }

    @Test
    fun aSeedWhoseDiskFailsStops() {
        var reads = 0
        swarm(4, disk = { _, memory ->
            object : DiskIo by memory {
                override suspend fun read(piece: Int, offset: Int, length: Int): ByteArray {
                    reads++
                    throw IOException("device gone")
                }
            }
        }) { session, scope, data ->
            ScriptedPeer.fill(session.disk, session.torrent, data)
            session.applyResumeData(session.saveResumeData().copy(havePieces = Bitfield(4).also { it.setAll() }))
            val peer = Peer(session, "10.0.0.1:1", scope, PeerMessage.HaveNone, PeerMessage.Interested) { null }
            until { ScriptedPeer.sent(peer.duplex).any { it is PeerMessage.Unchoke } }
            peer.duplex.feed(PeerMessage.Request(0, 0, 16384).encode())
            until { session.state == TorrentState.PAUSED }
            assertNotNull(session.storageError)
            assertEquals(1, reads)
        }
    }

    /** A disk that is full until told otherwise, and slow to flush. */
    private class FullDisk(private val memory: DiskIo) : DiskIo by memory {
        var full = true
        override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
            if (full) throw IOException("disk full")
            memory.write(piece, offset, data)
        }

        override suspend fun flush() = delay(100)
    }

    @Test
    fun aTorrentResumedByTheErrorItselfStaysResumed() {
        lateinit var disk: FullDisk
        swarm(4, disk = { _, memory -> FullDisk(memory).also { disk = it } }) { session, scope, data ->
            session.links = EngineLinks(onAlert = {
                if (it is TorrentErrorAlert) {
                    disk.full = false
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { session.resume() }
                }
            })
            session.start()
            Peer(session, "10.0.0.1:1", scope, *seedScript, answer = good(data))
            until { session.isSeeding() }
            assertNull(session.storageError)
        }
    }

    @Test
    fun aPeerThatFinishesItsHandshakeAfterThePauseIsNotServed() = swarm(4) { session, scope, data ->
        ScriptedPeer.fill(session.disk, session.torrent, data)
        session.start()
        val duplex = FakeDuplex(waitForMore = true)
        val gate = CompletableDeferred<Unit>()
        val slow = object : ByteStream by duplex {
            override suspend fun write(bytes: ByteArray) {
                gate.await()
                duplex.write(bytes)
            }
        }
        val hello = Handshake.of(session.torrent.wireInfoHash(), ScriptedPeer.peerId(5), Handshake.defaultReserved())
        val job = scope.launch { session.acceptInbound(slow, { duplex.end() }, hello) }
        delay(50)
        session.pause()
        gate.complete(Unit)
        job.join()
        assertEquals(0, session.numPeers())
    }

    // ---- blocks between their arrival and the disk ------------------------------------------

    @Test
    fun noBlockIsAskedForTwiceBecauseTheDiskIsSlow() = swarm(16, disk = { _, memory ->
        object : DiskIo by memory {
            override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                delay(5)
                memory.write(piece, offset, data)
            }
        }
    }) { session, scope, data ->
        val peers = List(4) { Peer(session, "10.0.0.$it:5000", scope, *seedScript, answer = good(data)) }
        until { session.isSeeding() }
        // At the very end a block may be asked for twice, while the first answer is on its way.
        val asked = peers.sumOf { it.requests().size }
        assertTrue(asked <= 64 + 4, "$asked requests for 64 blocks")
        assertTrue(session.bytesDownloaded <= data.size + 4 * 16384L, "${session.bytesDownloaded}")
    }

    @Test
    fun aRefusingPeerDoesNotKeepAPieceFromTheOthers() {
        val settings = SettingsPack().also {
            it.setInt(IntSetting.PIECE_TIMEOUT, 2)
            it.setInt(IntSetting.REQUEST_TIMEOUT, 3)
        }
        swarm(1, settings = settings) { session, scope, data ->
            var failed = false
            session.links = EngineLinks(onAlert = { if (it is HashFailedAlert) failed = true })
            session.start()
            // Two peers spoil the piece together. Then one is slow once and good after that.
            var stalled = false
            val slow = Peer(session, "10.1.1.1:1", scope, *seedScript) { r ->
                when {
                    !failed -> if (r.begin == 0) null else PeerMessage.Piece(r.piece, r.begin, ByteArray(r.length) { 1 })
                    !stalled -> null.also { stalled = true }
                    else -> good(data)(r)
                }
            }
            until { slow.requests().size == 4 }
            Peer(session, "10.2.2.2:1", scope, *seedScript) { r ->
                if (failed) PeerMessage.RejectRequest(r.piece, r.begin, r.length) else good(data)(r).takeIf { r.begin == 0 }
            }
            until { session.isSeeding() }
        }
    }

    @Test
    fun nothingOfABannedPeerIsStoredAfterTheBan() {
        var writes = 0
        swarm(64, disk = { _, memory ->
            object : DiskIo by memory {
                override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                    delay(5)
                    writes++
                    memory.write(piece, offset, data)
                }
            }
        }) { session, scope, _ ->
            var atBan = -1
            session.links = EngineLinks(onAlert = { if (it is PeerBanAlert) atBan = writes })
            Peer(session, "10.6.6.6:1", scope, *seedScript) { r -> PeerMessage.Piece(r.piece, r.begin, ByteArray(r.length)) }
            until { atBan >= 0 }
            until { session.numPeers() == 0 }
            delay(300)
            assertEquals(atBan, writes)
        }
    }

    @Test
    fun whatAPeerSentBeforeItHungUpIsStored() {
        val gate = CompletableDeferred<Unit>()
        swarm(16, disk = { _, memory ->
            object : DiskIo by memory {
                override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                    gate.await()
                    memory.write(piece, offset, data)
                }
            }
        }) { session, scope, data ->
            val peer = Peer(session, "10.0.0.1:1", scope, *seedScript, answer = good(data))
            until { session.bytesDownloaded >= 4 * 16384 }
            delay(100)
            val sent = session.bytesDownloaded
            peer.duplex.end()
            delay(2_500) // the disk takes longer than any farewell
            // It comes back, and may, although its old blocks still wait.
            val again = Peer(session, "10.0.0.1:1", scope, PeerMessage.HaveNone) { null }
            until { ScriptedPeer.sent(again.duplex).isNotEmpty() }
            gate.complete(Unit)
            until { data.size - session.bytesLeft() >= sent || session.numHave() * 4 * 16384L >= sent }
        }
    }

    @Test
    fun aStuckDiskHoldsUpNoOtherMessage() {
        val gate = CompletableDeferred<Unit>()
        swarm(64, disk = { _, memory ->
            object : DiskIo by memory {
                override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
                    gate.await()
                    memory.write(piece, offset, data)
                }
            }
        }) { session, scope, data ->
            val peer = Peer(session, "10.0.0.1:1", scope, *seedScript, answer = good(data))
            until { session.bytesDownloaded > 0 }
            delay(1_500)
            assertTrue(session.bytesDownloaded <= 64 * 16384, "${session.bytesDownloaded}")
            peer.duplex.feed(PeerMessage.Request(0, 0, 16384).encode())
            until { ScriptedPeer.sent(peer.duplex).any { it is PeerMessage.RejectRequest } }
            gate.complete(Unit)
            until { session.isSeeding() }
        }
    }

    @Test
    fun aLimitHoldsForWhatPeersSend() = runBlocking {
        val data = ScriptedPeer.data(16 * ScriptedPeer.PIECE)
        val torrent = ScriptedPeer.v1(data)
        val workers = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val network = NetworkRuntime(workers.coroutineContext)
        val limiter = RateLimiter(workers).also { it.setDownloadLimit(128 * 1024); it.start() }
        try {
            val session = TorrentSession(torrent, InMemoryDiskIo(torrent.storage), network, workers, listenPort = 0, limiter = limiter)
            repeat(3) { Peer(session, "10.0.0.$it:1", workers, *seedScript, answer = good(data)) }
            val begin = TimeSource.Monotonic.markNow()
            var most = 0L
            withTimeout(40_000) {
                until {
                    val allowed = begin.elapsedNow().inWholeMilliseconds * 128 * 1024 / 1000
                    most = maxOf(most, session.bytesDownloaded - allowed)
                    session.isSeeding()
                }
            }
            // the first requests of three peers, and what waits for its share after that
            assertTrue(most <= 512 * 1024, "$most bytes above the limit")
            assertTrue(session.bytesDownloaded <= data.size + 3 * 16384, "${session.bytesDownloaded}")
        } finally {
            workers.cancel()
            network.close()
        }
    }

    @Test
    fun aPeerIsAskedForNoMoreThanItTakes() = swarm(64) { session, scope, data ->
        val hello = PeerMessage.Extended(0, "d1:md11:ut_metadatai1ee4:reqqi3ee".encodeToByteArray())
        var waiting = 0
        var most = 0
        val peer = Peer(session, "10.0.0.1:1", scope, hello, *seedScript) { r ->
            good(data)(r)
        }
        scope.launch {
            while (true) {
                waiting = peer.requests().size - (session.bytesDownloaded / 16384).toInt()
                most = maxOf(most, waiting)
                delay(1)
            }
        }
        until { session.isSeeding() }
        assertTrue(most <= 4, "$most at once") // four go out before its handshake is handled
        val ours = ScriptedPeer.sent(peer.duplex).filterIsInstance<PeerMessage.Extended>().first { it.extId == 0 }
        assertEquals(2000, ExtensionHandshake.parse(ours.payload)?.requestQueue)
    }
}
