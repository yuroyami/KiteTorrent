package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.alert.AddTorrentAlert
import io.github.yuroyami.kitetorrent.alert.Alert
import io.github.yuroyami.kitetorrent.alert.AlertCategory
import io.github.yuroyami.kitetorrent.alert.AlertTorrentState
import io.github.yuroyami.kitetorrent.alert.DhtAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.DhtBootstrapAlert
import io.github.yuroyami.kitetorrent.alert.DhtErrorAlert
import io.github.yuroyami.kitetorrent.alert.DhtGetPeersAlert
import io.github.yuroyami.kitetorrent.alert.DhtReplyAlert
import io.github.yuroyami.kitetorrent.alert.ExternalIpAlert
import io.github.yuroyami.kitetorrent.alert.FastresumeRejectedAlert
import io.github.yuroyami.kitetorrent.alert.FileCompletedAlert
import io.github.yuroyami.kitetorrent.alert.FileErrorAlert
import io.github.yuroyami.kitetorrent.alert.FileRenameFailedAlert
import io.github.yuroyami.kitetorrent.alert.FileRenamedAlert
import io.github.yuroyami.kitetorrent.alert.HashFailedAlert
import io.github.yuroyami.kitetorrent.alert.IncomingConnectionAlert
import io.github.yuroyami.kitetorrent.alert.ListenFailedAlert
import io.github.yuroyami.kitetorrent.alert.ListenSucceededAlert
import io.github.yuroyami.kitetorrent.alert.MetadataFailedAlert
import io.github.yuroyami.kitetorrent.alert.MetadataReceivedAlert
import io.github.yuroyami.kitetorrent.alert.PeerBanAlert
import io.github.yuroyami.kitetorrent.alert.PeerBlockReason
import io.github.yuroyami.kitetorrent.alert.PeerBlockedAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectAlert
import io.github.yuroyami.kitetorrent.alert.PeerConnectDirection
import io.github.yuroyami.kitetorrent.alert.PeerConnectFailedAlert
import io.github.yuroyami.kitetorrent.alert.PeerDisconnectedAlert
import io.github.yuroyami.kitetorrent.alert.PeerErrorAlert
import io.github.yuroyami.kitetorrent.alert.PeerSnubbedAlert
import io.github.yuroyami.kitetorrent.alert.PeerUnsnubbedAlert
import io.github.yuroyami.kitetorrent.alert.PieceFinishedAlert
import io.github.yuroyami.kitetorrent.alert.PortmapAlert
import io.github.yuroyami.kitetorrent.alert.PortmapErrorAlert
import io.github.yuroyami.kitetorrent.alert.PortmapTransport
import io.github.yuroyami.kitetorrent.alert.ScrapeFailedAlert
import io.github.yuroyami.kitetorrent.alert.ScrapeReplyAlert
import io.github.yuroyami.kitetorrent.alert.StateChangedAlert
import io.github.yuroyami.kitetorrent.alert.StorageMovedAlert
import io.github.yuroyami.kitetorrent.alert.StorageMovedFailedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentAlert
import io.github.yuroyami.kitetorrent.alert.TorrentCheckedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentErrorAlert
import io.github.yuroyami.kitetorrent.alert.TorrentFinishedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentPausedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentRemovedAlert
import io.github.yuroyami.kitetorrent.alert.TorrentResumedAlert
import io.github.yuroyami.kitetorrent.alert.TrackerAnnounceAlert
import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.TrackerEvent
import io.github.yuroyami.kitetorrent.alert.TrackerReplyAlert
import io.github.yuroyami.kitetorrent.alert.TrackerWarningAlert
import io.github.yuroyami.kitetorrent.alert.UdpErrorAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.BencodeKey
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.peer.IpFilter
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.session.temporaryFolder
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.ProxyType
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting
import io.github.yuroyami.kitetorrent.torrent.MagnetLink
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import java.io.File
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Forces every alert that there is, and looks for it wherever the docs say that it can be taken. The
 * script `.github/scripts/alerts.py` fails if one is missing here.
 */
class AlertsTest {
    private val data = ScriptedPeer.data(100_000)
    private val torrent = testTorrent(data)

    /** Takes the alerts of an engine as they come, and those of the torrents that it is told of. */
    private class Inbox(val scope: CoroutineScope, private val byFlow: Boolean) {
        private val queues = HashMap<KiteTorrentEngine, MutableList<Alert>>()
        private val observed = HashMap<TorrentSession, MutableList<Alert>>()

        fun engine(settings: SettingsPack.() -> Unit = {}, port: Int = 0, dht: Boolean = false, utp: Boolean = false, gateway: String? = null): KiteTorrentEngine {
            val pack = localSettings { setInt(IntSetting.ALERT_MASK, AlertCategory.all); settings() }
            val engine = KiteTorrentEngine(scope, listenPort = port, enableDht = dht, enableUtp = utp, settings = pack, gateway = gateway)
            val taken = CopyOnWriteArrayList<Alert>()
            queues[engine] = taken
            scope.launch {
                if (byFlow) engine.alertFlow.collect { taken += it }
                else while (true) { taken += engine.popAlerts(); delay(5) }
            }
            return engine
        }

        /** Add [torrent], and miss nothing of what happens to it after that. */
        suspend fun add(engine: KiteTorrentEngine, torrent: TorrentInfo, disk: DiskIo = InMemoryDiskIo(torrent.storage), spec: (TorrentAddSpec) -> TorrentAddSpec = { it }): TorrentSession {
            val session = engine.addTorrent(spec(TorrentAddSpec(torrent, { disk })).copy(isPaused = true))
            val seen = CopyOnWriteArrayList<Alert>()
            observed[session] = seen
            val observer = session.observe()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { observer.events.collect { if (it is TorrentEvent.AlertPosted) seen += it.alert } }
            return session
        }

        fun of(engine: KiteTorrentEngine): List<Alert> = queues.getValue(engine)

        /** The first alert of type [T] from [engine]. If [session] is given, whoever observes that has to get it as well. */
        suspend inline fun <reified T : Alert> await(engine: KiteTorrentEngine, session: TorrentSession? = null, crossinline matches: (T) -> Boolean = { true }): T {
            var found: T? = null
            until("${T::class.simpleName}") { (if (session == null) of(engine) else seenBy(session)).filterIsInstance<T>().firstOrNull { matches(it) }?.also { found = it } != null }
            val alert = found!!
            if (session != null) {
                until("${T::class.simpleName} in the queue") { of(engine).any { it === alert } }
                assertEquals(session.id, if (alert is TorrentAlert) alert.torrentId else session.id)
            }
            return alert
        }

        fun seenBy(session: TorrentSession): List<Alert> = observed.getValue(session)
    }

    /** Run [block] once for each way to take the alerts of an engine. */
    private fun alerts(block: suspend Inbox.() -> Unit) {
        for (byFlow in listOf(false, true)) engineTest { scope -> Inbox(scope, byFlow).block() }
    }

    private suspend fun full(): DiskIo = InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }

    private fun answer(r: PeerMessage.Request): ByteArray = (r.piece * torrent.pieceLength + r.begin).let { data.copyOfRange(it, it + r.length) }

    private fun local(port: Int) = HostPort("127.0.0.1", port)

    // --- the engine ---------------------------------------------------------------

    @Test
    fun listening() = alerts {
        val engine = engine(utp = true)
        engine.start()
        await<ListenSucceededAlert>(engine) { it.socketType == "UDP" }
        val both = of(engine).filterIsInstance<ListenSucceededAlert>()
        assertEquals(listOf("TCP", "UDP"), both.map { it.socketType })
        assertEquals(setOf(engine.boundListenPort), both.map { it.port }.toSet())
        engine.close()
    }

    @Test
    fun aPortThatIsTaken() = alerts {
        ServerSocket(0).use { taken ->
            val engine = engine(port = taken.localPort)
            assertFailsWith<Exception> { engine.start() }
            val alert = await<ListenFailedAlert>(engine)
            assertEquals("TCP" to taken.localPort, alert.socketType to alert.port)
            assertTrue(of(engine).none { it is ListenSucceededAlert })
        }
        DatagramSocket(portFreeForBoth()).use { taken ->
            val engine = engine(port = taken.localPort, utp = true)
            assertFailsWith<Exception> { engine.start() }
            val alert = await<ListenFailedAlert>(engine)
            assertEquals("UDP" to taken.localPort, alert.socketType to alert.port)
            assertTrue(of(engine).none { it is ListenSucceededAlert }, "TCP was only open for a moment")
        }
    }

    /** TCP and UDP have ports of their own, and the engine wants the same number for both. */
    private fun portFreeForBoth(): Int = generateSequence { ServerSocket(0).use { it.localPort } }
        .first { port -> runCatching { DatagramSocket(port).close() }.isSuccess }

    @Test
    fun theDht() = alerts {
        val knows = engine(dht = true).also { it.start() }
        val engine = engine(dht = true).also { it.start() }
        assertEquals(1, engine.bootstrapDht(listOf(local(knows.boundListenPort))))
        await<DhtBootstrapAlert>(engine)

        val session = add(engine, torrent)
        session.resume()
        assertEquals(0, await<DhtReplyAlert>(engine, session).numPeers)
        val infoHash = torrent.infoHashV1!!
        assertEquals(infoHash, await<DhtGetPeersAlert>(knows).infoHash)
        val told = await<DhtAnnounceAlert>(knows)
        assertEquals(DhtAnnounceAlert("127.0.0.1", engine.boundListenPort, infoHash), told)
        assertTrue(of(engine).none { it is DhtErrorAlert })
        engine.close()
        knows.close()
    }

    @Test
    fun aDhtThatDoesNotAnswer() = alerts {
        val engine = engine(dht = true).also { it.start() }
        assertEquals(0, engine.bootstrapDht(listOf(HostPort("no-such-host.invalid", 6881))))
        assertEquals("bootstrap", await<DhtErrorAlert>(engine).operation)
        val session = add(engine, torrent)
        session.resume()
        await<DhtErrorAlert>(engine, session) { it.operation == "get_peers" && it.torrentId == session.id }
        assertTrue(of(engine).none { it is DhtBootstrapAlert || it is DhtReplyAlert })
        engine.close()
    }

    @Test
    fun anAnnounceThatTheDhtRefuses() = alerts {
        // It gives everyone a token, and then does not want it.
        UdpSink { query -> dhtAnswer(query) }.use { node ->
            val engine = engine(dht = true).also { it.start() }
            engine.bootstrapDht(listOf(local(node.port)))
            val session = add(engine, torrent)
            session.resume()
            await<DhtErrorAlert>(engine, session) { it.operation == "announce" }
            engine.close()
        }
    }

    private fun dhtAnswer(query: ByteArray): ByteArray {
        val message = Bdecode.decodeExact(query).node
        val refuses = message.dictFindStringBytes("q")?.decodeToString() == "announce_peer"
        return Bencode.encode(Entry.dict().apply {
            if (refuses) this["e"] = Entry.list().apply { items.add(Entry.of(203L)); items.add(Entry.of("no")) }
            else this["r"] = Entry.dict().apply {
                this["id"] = Entry.of(ByteArray(20) { 5 })
                this["token"] = Entry.of(byteArrayOf(1, 2, 3))
            }
            this["t"] = Entry.of(message.dictFindStringBytes("t")!!)
            this["y"] = Entry.of(if (refuses) "e" else "r")
        })
    }

    @Test
    fun ourAddress() = alerts {
        val engine = engine()
        val (first, second) = List(2) { byteArrayOf(81, 2, 3, (5 + it).toByte()) }
        repeat(2) { engine.voteExternalIp { router(first) } }
        engine.voteExternalIp { router(second) }
        await<ExternalIpAlert>(engine) { it.externalAddress == "81.2.3.6" }
        assertEquals(listOf("81.2.3.5", "81.2.3.6"), of(engine).map { (it as ExternalIpAlert).externalAddress })
        engine.close()
    }

    @Test
    fun aProxyThatIsNotThere() = alerts {
        val nobody = ServerSocket(0).use { it.localPort }
        val engine = engine(utp = true, settings = {
            setInt(IntSetting.PROXY_TYPE, ProxyType.SOCKS5)
            setString(StringSetting.PROXY_HOSTNAME, "127.0.0.1")
            setInt(IntSetting.PROXY_PORT, nobody)
        })
        engine.start()
        assertEquals("127.0.0.1:$nobody", await<UdpErrorAlert>(engine).address)
        engine.close()
    }

    @Test
    fun aRouter() = alerts {
        // It maps TCP, and says that UDP is not authorized.
        UdpSink { ask ->
            if (ask[1].toInt() == 0) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 81, 2, 3, 4)
            else ByteArray(16).also {
                it[1] = (ask[1] + 128).toByte()
                it[3] = if (ask[1].toInt() == 1) 2 else 0
                ask.copyInto(it, 8, 4, 6)
                it[10] = 27; it[11] = 1
                it[14] = 14
            }
        }.use {
            val engine = engine(gateway = "127.0.0.1", utp = true)
            engine.natPmpPort = it.port
            engine.start()
            assertEquals(PortmapTransport.NATPMP, await<PortmapErrorAlert>(engine).transport)
            assertEquals(PortmapAlert(PortmapTransport.NATPMP, 27 * 256 + 1, isTcp = true), await<PortmapAlert>(engine))
            assertEquals("81.2.3.4", await<ExternalIpAlert>(engine).externalAddress)
            engine.close()
        }
    }

    // --- the life of a torrent ------------------------------------------------------

    @Test
    fun aSeedFromItsFirstToItsLastMoment() = alerts {
        val engine = engine().also { it.start() }
        val session = add(engine, torrent, full())
        session.resume()
        session.pause()
        session.pause() // changes nothing
        session.resume()
        engine.removeTorrent(session)
        await<TorrentResumedAlert>(engine, session)
        await<TorrentRemovedAlert>(engine, session)
        val name = torrent.name
        val id = torrent.id
        val expected = listOf(
            TorrentResumedAlert(name, id),
            StateChangedAlert(name, id, AlertTorrentState.SEEDING, AlertTorrentState.CHECKING_FILES),
            TorrentCheckedAlert(name, id),
            TorrentPausedAlert(name, id),
            TorrentResumedAlert(name, id),
            TorrentRemovedAlert(name, id),
        )
        assertEquals(expected, seenBy(session))
        assertEquals(listOf(AddTorrentAlert(name, id)) + expected, of(engine).filter { it is TorrentAlert })
        engine.close()
    }

    @Test
    fun aTorrentThatCannotBeAdded() = alerts {
        val engine = engine()
        val spec = TorrentAddSpec(torrent, { InMemoryDiskIo(it.storage) })
        assertFailsWith<IllegalStateException> { engine.addTorrent(spec) }
        await<AddTorrentAlert>(engine) { it.errorMessage == "the engine is not running" }
        engine.start()
        assertFailsWith<IOException> { engine.addTorrent(spec.copy(storage = { throw IOException("no such directory") })) }
        await<AddTorrentAlert>(engine) { it.errorMessage == "no such directory" }

        // This one gets into the engine, and then cannot start.
        val stubborn = object : DiskIo by InMemoryDiskIo(torrent.storage) {
            override suspend fun restoreNames(names: Map<Int, String>): Unit = throw IOException("no other names")
        }
        val renamed = ResumeSnapshot(torrent, renamedFiles = mapOf(0 to "x"))
        assertFailsWith<IOException> { engine.addTorrent(torrent, stubborn, renamed) }
        await<TorrentRemovedAlert>(engine)
        val told = of(engine).filterIsInstance<TorrentAlert>().dropWhile { it !is AddTorrentAlert || it.errorMessage != null }
        assertEquals(listOf(null, "no other names"), told.filterIsInstance<AddTorrentAlert>().map { it.errorMessage })
        assertTrue(told.last() is TorrentRemovedAlert)
        engine.addTorrent(spec)
        engine.addTorrent(spec.copy(ifPresent = IfPresent.RETURN_EXISTING)) // which is no news
        assertFailsWith<TorrentException> { engine.addTorrent(spec) }
        until("all of them") { of(engine).count { it is AddTorrentAlert } == 6 }
        assertEquals(listOf(true, true, false, true, false, true), of(engine).filterIsInstance<AddTorrentAlert>().map { it.errorMessage != null })
        engine.close()
    }

    @Test
    fun aFileThatIsNotWanted() = alerts {
        val names = listOf("ignored" to 10_000, "wanted" to data.size - 10_000)
        val two = testTorrent(data, files = names.map { (name, size) ->
            Entry.dict().apply {
                this["length"] = Entry.of(size.toLong())
                this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
            }
        })
        val engine = engine().also { it.start() }
        val session = add(engine, two) { it.copy(filePriorities = listOf(0, 4)) }
        session.resume()
        ScriptedPeer.seed(session, "10.0.0.1:1", done = { session.isFinished() }, answer = ::answer)
        await<TorrentFinishedAlert>(engine, session)
        // All of it was in the first piece, and it is still not there under its name.
        assertEquals(listOf(1), of(engine).filterIsInstance<FileCompletedAlert>().map { it.index })
        engine.close()
    }

    @Test
    fun aDownloadOfTwoFiles() = alerts {
        fun file(name: String, size: Int) = Entry.dict().apply {
            this["length"] = Entry.of(size.toLong())
            this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
        }
        val two = testTorrent(data, files = listOf(file("a", 40_000), file("empty", 0), file("b", data.size - 40_000)), name = "t")
        val seeder = engine().also { it.start() }
        seeder.addTorrent(two, InMemoryDiskIo(two.storage).also { ScriptedPeer.fill(it, two, data) })
        val engine = engine().also { it.start() }
        val session = add(engine, two)
        session.resume()
        session.connect(listOf(local(seeder.boundListenPort)))
        await<StateChangedAlert>(engine, session) { it.state == AlertTorrentState.SEEDING && it.prevState == AlertTorrentState.DOWNLOADING }
        assertEquals((0 until two.numPieces).toList(), of(engine).filterIsInstance<PieceFinishedAlert>().map { it.pieceIndex }.sorted())
        val files = of(engine).filterIsInstance<FileCompletedAlert>()
        assertEquals(listOf(0, 2), files.map { it.index }.sorted(), "an empty file needs no download")
        val seen = seenBy(session)
        val file = seen.indexOfFirst { it is FileCompletedAlert }
        assertTrue(seen.take(file).any { it is PieceFinishedAlert })
        val end = seen.filter { it is FileCompletedAlert || it is TorrentFinishedAlert || it is StateChangedAlert }.takeLast(3)
        assertEquals(listOf(FileCompletedAlert.ALERT_TYPE, TorrentFinishedAlert.ALERT_TYPE, StateChangedAlert.ALERT_TYPE), end.map { it.type })
        await<PieceFinishedAlert>(engine, session)
        await<TorrentFinishedAlert>(engine, session)
        assertEquals(1, of(engine).count { it is TorrentFinishedAlert })

        val connect = await<PeerConnectAlert>(engine, session)
        assertEquals(PeerConnectDirection.OUT to "TCP", connect.direction to connect.socketType)
        assertEquals("127.0.0.1:${seeder.boundListenPort}", connect.endpoint)
        val incoming = await<IncomingConnectionAlert>(seeder)
        assertEquals(incoming.endpoint, await<PeerConnectAlert>(seeder) { it.direction == PeerConnectDirection.IN }.endpoint)
        seeder.close()
        assertEquals(connect.endpoint, await<PeerDisconnectedAlert>(engine, session).endpoint)
        engine.close()
    }

    @Test
    fun aPeerOverUtp() = alerts {
        val seeder = engine(utp = true).also { it.start() }
        seeder.addTorrent(torrent, full())
        val engine = engine(utp = true).also { it.start() }
        val session = add(engine, torrent)
        session.resume()
        session.connect(listOf(local(seeder.boundListenPort)))
        assertEquals("uTP", await<PeerConnectAlert>(engine, session).socketType)
        assertEquals("uTP", await<IncomingConnectionAlert>(seeder).socketType)
        assertEquals("uTP", await<PeerConnectAlert>(seeder).socketType)
        engine.close()
        assertEquals("uTP", await<PeerDisconnectedAlert>(seeder).socketType)
        seeder.close()
    }

    /** Says that the first piece is wrong while [isBroken]. */
    private class BrokenDisk(private val memory: DiskIo) : DiskIo by memory {
        var isBroken = false
        override suspend fun hashPiece(piece: Int): PieceHashes =
            memory.hashPiece(piece).let { if (isBroken && piece == 0) it.copy(v1 = Sha1Hash.of(ByteArray(20))) else it }
    }

    @Test
    fun aPeerThatIsNotThere() = alerts {
        val gone = local(ServerSocket(0).use { it.localPort })
        val engine = engine().also { it.start() }
        val session = add(engine, torrent)
        session.resume()
        session.connect(listOf(gone))
        assertEquals("127.0.0.1:${gone.port}", await<PeerConnectFailedAlert>(engine, session).endpoint)
        engine.close()
    }

    @Test
    fun aFileThatIsLostAndComesBackIsCompleteTwice() = alerts {
        val engine = engine().also { it.start() }
        val disk = BrokenDisk(InMemoryDiskIo(torrent.storage))
        val session = add(engine, torrent, disk)
        session.resume()
        ScriptedPeer.seed(session, "10.0.0.1:1", done = { session.isSeeding() }, answer = ::answer)
        await<FileCompletedAlert>(engine, session)
        disk.isBroken = true
        session.recheck()
        disk.isBroken = false
        assertEquals(TorrentState.DOWNLOADING, session.state)
        ScriptedPeer.seed(session, "10.0.0.2:1", done = { session.isSeeding() }, answer = ::answer)
        until("the second time") { of(engine).count { it is FileCompletedAlert } == 2 && of(engine).count { it is TorrentFinishedAlert } == 2 }
        engine.close()
    }

    // --- magnet links ---------------------------------------------------------------

    private fun magnet(infoHash: Sha1Hash) =
        MagnetLink(infoHash, null, "the name", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)

    @Test
    fun aMagnetLink() = alerts {
        val seeder = engine().also { it.start() }
        seeder.addTorrent(torrent, full())
        val engine = engine().also { it.start() }
        engine.addMagnet(magnet(torrent.infoHashV1!!), listOf(local(seeder.boundListenPort))) { InMemoryDiskIo(it.storage) }
        assertEquals(torrent.id, await<MetadataReceivedAlert>(engine).torrentId)
        await<AddTorrentAlert>(engine)
        assertTrue(of(engine).indexOfFirst { it is MetadataReceivedAlert } < of(engine).indexOfFirst { it is AddTorrentAlert })

        val nobody = Sha1Hash.of(ByteArray(20) { 9 })
        assertFailsWith<EngineException> { engine.addMagnet(magnet(nobody), listOf(local(seeder.boundListenPort))) { error("there is none") } }
        engine.ipFilter = IpFilter().apply { addRule("127.0.0.1", "127.0.0.1", IpFilter.BLOCKED) }
        val blocked = assertFailsWith<EngineException> { engine.addMagnet(magnet(nobody), listOf(local(seeder.boundListenPort))) { error("there is none") } }
        assertTrue("IP filter" in blocked.failures.single().message)
        assertEquals("127.0.0.1:${seeder.boundListenPort}", await<PeerBlockedAlert>(engine).endpoint)
        val alert = await<MetadataFailedAlert>(engine)
        assertEquals("the name" to TorrentId(nobody, null), alert.torrentName to alert.torrentId)
        engine.close()
        seeder.close()
    }

    // --- files ----------------------------------------------------------------------

    private suspend fun inDirectory(block: suspend (File) -> Unit) {
        val dir = temporaryFolder()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filesThatMove() = alerts {
        inDirectory { dir ->
            dir.resolve("one").apply { mkdir() }.resolve("t.bin").writeBytes(data)
            val engine = engine().also { it.start() }
            val session = add(engine, torrent, FileDiskIo(torrent.storage, "$dir/one"))
            session.resume()
            session.moveStorage("$dir/two")
            assertEquals("$dir/two", await<StorageMovedAlert>(engine, session).newPath)
            dir.resolve("three").apply { mkdir() }.resolve("t.bin").writeText("mine")
            assertFailsWith<IOException> { session.moveStorage("$dir/three") }
            assertEquals("$dir/three/t.bin", await<StorageMovedFailedAlert>(engine, session).filePath)

            session.renameFile(0, "u.bin")
            assertEquals(FileRenamedAlert(torrent.name, torrent.id, 0, "u.bin", "t.bin"), await<FileRenamedAlert>(engine, session))
            session.renameFile(0, "v.bin")
            await<FileRenamedAlert>(engine, session) { it.newName == "v.bin" && it.oldName == "u.bin" }
            dir.resolve("two/w.bin").writeText("mine")
            assertFailsWith<IOException> { session.renameFile(0, "w.bin") }
            assertEquals(0, await<FileRenameFailedAlert>(engine, session).index)
            assertTrue(dir.resolve("two/v.bin").exists())
            engine.close()
        }
    }

    @Test
    fun resumeDataForFilesThatHaveChanged() = alerts {
        inDirectory { dir ->
            val file = dir.resolve("t.bin").also { it.writeBytes(data) }
            val engine = engine().also { it.start() }
            suspend fun add(resume: ResumeSnapshot?, check: ResumeCheck = ResumeCheck.CHANGED_FILES) =
                add(engine, torrent, FileDiskIo(torrent.storage, "$dir")) { it.copy(resume = resume, resumeCheck = check) }
            val first = add(null)
            first.resume()
            val saved = first.saveResumeData()
            first.close()
            val same = add(saved)
            same.resume()
            await<TorrentCheckedAlert>(engine, same)
            same.close()
            val asked = add(saved, ResumeCheck.EVERYTHING)
            asked.resume()
            await<TorrentCheckedAlert>(engine, asked)
            asked.close()
            assertTrue(of(engine).none { it is FastresumeRejectedAlert }, "nothing has changed")

            file.writeBytes(file.readBytes().also { it[0] = 77 })
            assertTrue(file.setLastModified(1_000_000_000))
            val changed = add(saved)
            // Nobody can observe the torrent as early as that.
            val alert = await<FastresumeRejectedAlert>(engine)
            assertEquals("check" to "t.bin", alert.operation to alert.filePath)
            // Someone else has written this one. It says nothing about the files, which are as they were.
            changed.close()
            add(saved.copy(fileFingerprints = emptyList())).close()
            await<FastresumeRejectedAlert>(engine) { it.errorMessage.startsWith("it does not say") }

            val again = add(saved)
            again.applyResumeData(saved)
            until("another one") { seenBy(again).any { it is FastresumeRejectedAlert } }
            again.close()

            val stubborn = object : DiskIo by InMemoryDiskIo(torrent.storage) {
                override suspend fun restoreNames(names: Map<Int, String>): Unit = throw IOException("no")
            }
            assertFailsWith<IOException> { add(engine, torrent, stubborn) { it.copy(resume = saved.copy(renamedFiles = mapOf(0 to "u.bin"))) } }
            await<FastresumeRejectedAlert>(engine) { it.operation == "adopt" }
            engine.close()
        }
    }

    private class FullDisk(private val inner: DiskIo) : DiskIo by inner {
        override suspend fun write(piece: Int, offset: Int, data: ByteArray): Unit = throw IOException("no space left")
    }

    @Test
    fun aDiskThatIsFull() = alerts {
        val engine = engine().also { it.start() }
        val session = add(engine, torrent, FullDisk(InMemoryDiskIo(torrent.storage)))
        session.resume()
        ScriptedPeer.seed(session, "10.0.0.1:1", done = { session.state == TorrentState.PAUSED }, answer = ::answer)
        await<TorrentPausedAlert>(engine, session)
        val file = await<FileErrorAlert>(engine, session)
        assertEquals("file_write" to "t.bin", file.operation to file.filename)
        assertTrue("no space left" in await<TorrentErrorAlert>(engine, session).errorMessage!!)
        val order = of(engine).filter { it is FileErrorAlert || it is TorrentErrorAlert || it is TorrentPausedAlert }
        assertEquals(listOf(FileErrorAlert.ALERT_TYPE, TorrentErrorAlert.ALERT_TYPE, TorrentPausedAlert.ALERT_TYPE), order.map { it.type })
        engine.close()
    }

    // --- trackers and web seeds -------------------------------------------------------

    private fun bencoded(fill: Entry.() -> Unit) = HttpOrigin.ok(Bencode.encode(Entry.dict().apply(fill)))

    @Test
    fun aTracker() = alerts {
        HttpOrigin {
            bencoded {
                this["interval"] = Entry.of(1800L)
                this["peers"] = Entry.of(byteArrayOf(127, 0, 0, 1, 0, 9))
                this["warning message"] = Entry.of("be nice")
            }
        }.use { tracker ->
            val url = "http://127.0.0.1:${tracker.port}/announce"
            val tracked = testTorrent(data, listOf(listOf(url)))
            val engine = engine().also { it.start() }
            val session = add(engine, tracked)
            session.resume()
            assertEquals("be nice", await<TrackerWarningAlert>(engine, session).warningMessage)
            assertEquals(1, await<TrackerReplyAlert>(engine, session).numPeers)
            session.pause()
            await<TrackerAnnounceAlert>(engine, session) { it.event == TrackerEvent.STOPPED }
            await<TorrentPausedAlert>(engine, session)
            val round = listOf(TrackerAnnounceAlert.ALERT_TYPE, TrackerWarningAlert.ALERT_TYPE, TrackerReplyAlert.ALERT_TYPE)
            val told = seenBy(session).filter { it.type in round || it is TorrentPausedAlert }.map { it.type }
            assertEquals(round + round + TorrentPausedAlert.ALERT_TYPE, told)
            engine.close()
        }
    }

    @Test
    fun aTrackerThatNamesOurAddress() = alerts {
        HttpOrigin {
            bencoded {
                this["interval"] = Entry.of(1800L)
                this["external ip"] = Entry.of(byteArrayOf(81, 2, 3, 4))
            }
        }.use { tracker ->
            val engine = engine().also { it.start() }
            add(engine, testTorrent(data, listOf(listOf("http://127.0.0.1:${tracker.port}/announce")))).resume()
            assertEquals("81.2.3.4", await<ExternalIpAlert>(engine).externalAddress)
            assertEquals("81.2.3.4", engine.externalIp)
            engine.close()
        }
    }

    @Test
    fun aTrackerThatIsNotThere() = alerts {
        val nobody = ServerSocket(0).use { it.localPort }
        val url = "http://127.0.0.1:$nobody/announce"
        val engine = engine().also { it.start() }
        val session = add(engine, testTorrent(data, listOf(listOf(url))))
        session.resume()
        assertEquals(url, await<TrackerErrorAlert>(engine, session).trackerUrl)
        assertFailsWith<EngineException> { engine.scrape(torrent.infoHashV1!!, listOf(url)) }
        assertEquals(url, await<ScrapeFailedAlert>(engine, session).trackerUrl)
        engine.close()
    }

    @Test
    fun aScrape() = alerts {
        HttpOrigin { request ->
            val stats = Entry.dict().apply {
                this["complete"] = Entry.of(3L)
                this["incomplete"] = Entry.of(5L)
                this["downloaded"] = Entry.of(7L)
            }
            val files = Entry.dict().also { it.map[BencodeKey.of(torrent.infoHashV1!!.toByteArray())] = stats }
            bencoded { this["files"] = files }.takeIf { request.path == "/scrape" }
        }.use { tracker ->
            val url = "http://127.0.0.1:${tracker.port}/announce"
            val engine = engine().also { it.start() }
            engine.scrape(torrent.infoHashV1!!, listOf("http://127.0.0.1:${tracker.port}/x", url))
            assertEquals(ScrapeReplyAlert(null, null, url, "", incomplete = 5, complete = 3), await<ScrapeReplyAlert>(engine), "there is no such torrent")
            await<ScrapeFailedAlert>(engine) { it.trackerUrl.endsWith("/x") }
            val session = add(engine, torrent)
            engine.scrape(torrent.infoHashV1!!, listOf(url))
            await<ScrapeReplyAlert>(engine, session) { it.torrentId != null }
            engine.close()
        }
    }

    @Test
    fun aWebSeedThatFails() = alerts {
        HttpOrigin { HttpOrigin.ok(ByteArray(0), "404 Not Found") }.use { server ->
            val url = "http://127.0.0.1:${server.port}/t.bin"
            val engine = engine().also { it.start() }
            val session = add(engine, testTorrent(data, webSeeds = listOf(url)))
            session.resume()
            assertEquals(url, await<UrlSeedAlert>(engine, session).serverUrl)
            engine.close()
        }
    }

    // --- peers ----------------------------------------------------------------------

    @Test
    fun peersThatAreBlocked() = alerts {
        val engine = engine({ setBool(BoolSetting.SSRF_MITIGATION, true) }).also { it.start() }
        engine.ipFilter = IpFilter().apply { addRule("127.0.0.1", "127.0.0.1", IpFilter.BLOCKED) }
        val session = add(engine, torrent)
        session.resume()
        session.connect(listOf(local(9)))
        assertEquals("127.0.0.1:9", await<PeerBlockedAlert>(engine, session) { it.reason == PeerBlockReason.IP_FILTER }.endpoint)
        // by its address, and by its name
        session.connectDiscovered(listOf(HostPort("127.0.0.2", 1), HostPort("localhost", 7)))
        await<PeerBlockedAlert>(engine, session) { it.reason == PeerBlockReason.SSRF_MITIGATION && it.endpoint == "127.0.0.2:1" }
        await<PeerBlockedAlert>(engine, session) { it.reason == PeerBlockReason.SSRF_MITIGATION && it.endpoint == "localhost:7" }
        // There is a limit for both reasons together, and nobody calls again what is blocked.
        session.connect(List(200) { HostPort("127.0.0.1", 1000 + it) })
        delay(2_500)
        session.connectDiscovered(List(1000) { HostPort("127.0.0.2", 1000 + it) })
        delay(2_500) // a second call would come after two
        val blocked = of(engine).filterIsInstance<PeerBlockedAlert>()
        assertTrue(blocked.size <= 115, "one tracker must not drown out everything else")
        assertEquals(blocked.size, blocked.map { it.endpoint }.distinct().size)

        Socket("127.0.0.1", engine.boundListenPort).use { socket ->
            await<PeerBlockedAlert>(engine) { it.torrentId == null && it.endpoint == "127.0.0.1:${socket.localPort}" }
        }
        assertTrue(of(engine).none { it is IncomingConnectionAlert })
        engine.close()
    }

    @Test
    fun aPeerThatStopsSending() = alerts {
        val engine = engine({ setInt(IntSetting.PIECE_TIMEOUT, 1) }).also { it.start() }
        val session = add(engine, torrent)
        session.resume()
        val duplex = FakeDuplex(waitForMore = true, remoteAddress = "10.0.0.1:1")
        val peer = scope.launch { session.acceptInbound(duplex, { duplex.end() }, Handshake.of(torrent.wireInfoHash(), ScriptedPeer.peerId(1))) }
        duplex.feed(PeerMessage.HaveAll.encode())
        duplex.feed(PeerMessage.Unchoke.encode())
        await<PeerSnubbedAlert>(engine, session)
        delay(1_500) // it still does not send anything, which is no news
        val asked = ScriptedPeer.sent(duplex).filterIsInstance<PeerMessage.Request>().last()
        duplex.feed(PeerMessage.Piece(asked.piece, asked.begin, answer(asked)).encode())
        await<PeerUnsnubbedAlert>(engine, session)
        duplex.end()
        peer.join()
        val snubbed = await<PeerSnubbedAlert>(engine, session)
        assertEquals("10.0.0.1:1", snubbed.endpoint)
        assertEquals(snubbed.endpoint, await<PeerUnsnubbedAlert>(engine, session).endpoint)
        assertEquals(1, of(engine).takeWhile { it !is PeerUnsnubbedAlert }.count { it is PeerSnubbedAlert })
        engine.close()
    }

    @Test
    fun peersThatDoWrong() = alerts {
        val engine = engine().also { it.start() }
        val session = add(engine, torrent)
        session.resume()
        ScriptedPeer.run(session, PeerMessage.Request(99, 0, 16 * 1024), reserved = Handshake.defaultReserved())
        assertEquals("invalid request", await<PeerErrorAlert>(engine, session).errorMessage)

        // Every block of it is wrong, so nobody else can have been it.
        ScriptedPeer.seed(session, "10.0.0.1:1", done = { of(engine).any { it is PeerBanAlert } }) { ByteArray(it.length) { 1 } }
        await<HashFailedAlert>(engine, session)
        assertEquals("10.0.0.1:1", await<PeerBanAlert>(engine, session).endpoint)
        engine.close()
    }

    // --- the mask ---------------------------------------------------------------------

    @Test
    @Proves(IntSetting.ALERT_MASK)
    fun onlyWhatTheMaskSaysGoesToTheQueue() = alerts {
        for ((mask, isError, isStatus) in listOf(
            Triple(AlertCategory.error, true, false),
            Triple(AlertCategory.status, true, true), // an error of a torrent is both
            Triple(AlertCategory.tracker, false, false),
            Triple(0, false, false),
        )) {
            val engine = engine({ setInt(IntSetting.ALERT_MASK, mask) }).also { it.start() }
            val session = add(engine, torrent)
            session.alert(TorrentErrorAlert(torrent.name, torrent.id, errorMessage = "nothing"))
            session.alert(TorrentFinishedAlert(torrent.name, torrent.id))
            until("both, whatever the mask") { seenBy(session).size == 2 }
            session.close()
            engine.close()
            delay(50)
            assertEquals(isError, of(engine).any { it is TorrentErrorAlert }, "$mask")
            assertEquals(isStatus, of(engine).any { it is TorrentFinishedAlert }, "$mask")
        }
    }
}
