package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.peer.Endpoint
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.StorageCollisionException
import io.github.yuroyami.kitetorrent.session.net.HttpOrigin
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UdpSink
import io.github.yuroyami.kitetorrent.session.net.bindTcp
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import io.github.yuroyami.kitetorrent.session.temporaryFolder
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.TorrentRuntimeOptions
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeSnapshot
import io.github.yuroyami.kitetorrent.torrent.resume.TorrentHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Everything that can be said about a torrent when it is added has an effect, or is refused. */
class AddSpecTest {
    private val dir = temporaryFolder()
    private val data = ScriptedPeer.data(200_000)

    /** Two files. The second one begins with the third piece of 32 KiB. */
    private fun torrent(trackers: List<String> = emptyList(), webSeeds: List<String> = emptyList(), private: Boolean = false): TorrentInfo {
        fun file(name: String, size: Int) = Entry.dict().apply {
            this["length"] = Entry.of(size.toLong())
            this["path"] = Entry.list().apply { items.add(Entry.of(name)) }
        }
        return testTorrent(data, trackers.map(::listOf), webSeeds, private, listOf(file("a", 65536), file("b", data.size - 65536)), name = "t")
    }

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private suspend fun engine(scope: CoroutineScope, dht: Boolean = false) =
        KiteTorrentEngine(scope, listenPort = 0, enableDht = dht, settings = localSettings()).also { it.start() }

    private fun HttpOrigin.url() = "http://127.0.0.1:$port/announce"
    private fun memory(torrent: TorrentInfo) = InMemoryDiskIo(torrent.storage)

    /** The names of the properties in which [one] and [other] are the same. */
    private fun <T : Any> sameIn(one: T, other: T): Set<String> =
        one.javaClass.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }.filter { it.get(one) == it.get(other) }.map { it.name }.toSet()

    // Every property has another value here than usual. sameIn makes sure of that when one is added.
    private val options = TorrentRuntimeOptions(
        maxConnections = 7, maxUploads = 3, uploadLimit = 11_000, downloadLimit = 12_000, sequentialDownload = true, superSeeding = true,
        useDht = false, usePeerExchange = false, isAutoManaged = false, shareRatioLimit = 1500, seedTimeLimitSeconds = 3600,
    )
    private val history = TorrentHistory(
        totalUploaded = 1, totalDownloaded = 2, activeSeconds = 3, finishedSeconds = 4, seedingSeconds = 5, addedAt = 6, completedAt = 7,
        lastDownloadAt = 8, lastUploadAt = 9, lastSeenCompleteAt = 10, seeds = 11, leechers = 12,
    )

    @Test
    fun everythingInASnapshotIsTakenOver() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        fun storage(t: TorrentInfo) = FileDiskIo(t.storage, dir.path)
        val first = engine.addTorrent(TorrentAddSpec(torrent, ::storage, isPaused = true, renamedFiles = mapOf(1 to "other/name")))
        for (piece in listOf(0, 3)) first.disk.write(piece, 0, data.copyOfRange(piece * 32768, (piece + 1) * 32768))
        first.recheck()
        val saved = first.saveResumeData()
        engine.removeTorrent(first)
        assertTrue(File(dir, "other/name").exists())

        val full = saved.copy(
            name = "mine", savePath = "/somewhere", trackers = listOf(listOf("http://127.0.0.1:1/a", "http://127.0.0.1:1/b"), listOf("http://127.0.0.1:1/c")),
            webSeeds = listOf("http://127.0.0.1:1/seed"), dhtNodes = listOf(HostPort("127.0.0.1", 1)), peers = listOf(Endpoint(PeerAddress.parseOrNull("127.0.0.1")!!, 1)),
            bannedPeers = listOf(Endpoint(PeerAddress.parseOrNull("9.9.9.9")!!, 0)), filePriorities = listOf(4, 1), piecePriorities = listOf(4, 7, 0, 1, 1, 1, 1),
            unfinishedPieces = mapOf(4 to Bitfield(2).also { it.setBit(1) }), options = options, isPaused = true, history = history, completeSent = true, trackerKey = -5,
        )
        // the v2 hash is not there in this torrent, and what is not supported cannot be taken over
        assertEquals(setOf("torrent", "infoHashV1", "infoHashV2", "unsupported"), sameIn(full, ResumeSnapshot(torrent)))
        assertEquals(emptySet(), sameIn(options, TorrentRuntimeOptions()))
        assertEquals(emptySet(), sameIn(history, TorrentHistory()))
        assertEquals(2, full.havePieces.count())

        val read = ResumeData.read(ResumeData.write(full))
        val session = engine.addTorrent(torrent, storage(torrent), read)
        assertEquals(TorrentState.PAUSED, session.state)
        val again = session.saveResumeData()
        assertSame(torrent, again.torrent)
        assertEquals(full, again)
        assertEquals("/else", session.saveResumeData("/else").savePath)

        // and also while it is there already
        engine.removeTorrent(session)
        val other = engine.addTorrent(TorrentAddSpec(torrent, ::storage, isPaused = true, renamedFiles = full.renamedFiles))
        assertNotEquals(full, other.saveResumeData())
        other.applyResumeData(read)
        assertEquals(full, other.saveResumeData())
        engine.close()
    }

    @Test
    fun nothingHappensBeforeAllOfItIsInForce() = engineTest { scope ->
        HttpOrigin { HttpOrigin.announce() }.use { theirs -> HttpOrigin { HttpOrigin.announce() }.use { ours -> UdpSink.dhtNode().use { node ->
            HttpOrigin { HttpOrigin.range(it, data) }.use { seed ->
                val torrent = torrent(listOf(theirs.url()), listOf("http://127.0.0.1:${seed.port}/"))
                val engine = engine(scope, dht = true)
                engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
                val hash = String(torrent.wireInfoHash().toByteArray(), Charsets.ISO_8859_1)
                fun lookups() = node.received.count { hash in String(it.data, Charsets.ISO_8859_1) }

                val spec = TorrentAddSpec(
                    torrent, ::memory, isPaused = true, trackers = listOf(listOf(ours.url())), webSeeds = emptyList(), filePriorities = listOf(0, 4),
                    options = TorrentRuntimeOptions(useDht = false, maxConnections = 3),
                )
                val session = engine.addTorrent(spec)
                delay(300)
                assertEquals(0, ours.requests.size + theirs.requests.size + seed.requests.size + lookups())

                session.resume()
                val first = ours.requests.first()
                assertEquals("started", first.query("event"))
                assertEquals("${data.size - 65536}", first.query("left"))
                assertEquals("3", first.query("numwant"))
                delay(300)
                assertEquals(0, theirs.requests.size + seed.requests.size + lookups())
                session.updateOptions { it.copy(useDht = true) }
                until("a look at the DHT") { lookups() > 0 }

                // The same without the pause. The torrent is private to nobody, so all is on unless it is switched off.
                engine.removeTorrent(session)
                node.received.clear()
                val running = engine.addTorrent(spec.copy(isPaused = false))
                delay(300)
                assertEquals(TorrentState.DOWNLOADING, running.state)
                assertEquals(0, theirs.requests.size + seed.requests.size + lookups())
                engine.close()
            }
        } } }
    }

    @Test
    fun theDhtNodesOfATorrentAreAsked() = engineTest { scope ->
        for (private in listOf(false, true)) UdpSink.dhtNode().use { node ->
            val engine = engine(scope, dht = true)
            val torrent = torrent(private = private)
            engine.addTorrent(TorrentAddSpec(torrent, ::memory, dhtNodes = listOf(HostPort("127.0.0.1", node.port))))
            if (private) delay(500) else until("the node") { node.received.isNotEmpty() }
            assertEquals(private, node.received.isEmpty())
            engine.close()
        }
    }

    @Test
    fun peersOfEitherKindAreCalledUnlessTheyAreBanned() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val address = PeerAddress.parseOrNull("127.0.0.1")!!
        val saved = ResumeSnapshot(torrent, peers = listOf(Endpoint(address, seeder.boundListenPort)))
        val given = TorrentAddSpec(torrent, ::memory, peers = listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        for (spec in listOf(given, given.copy(peers = emptyList(), resume = saved))) {
            val engine = engine(scope)
            val session = engine.addTorrent(spec)
            until("all of it") { session.isSeeding() }
            engine.close()

            val other = engine(scope)
            val banned = other.addTorrent(spec.copy(resume = (spec.resume ?: ResumeSnapshot(torrent)).copy(bannedPeers = listOf(Endpoint(address, 0)))))
            delay(500)
            assertEquals(0, banned.numHave())
            other.close()
        }
        seeder.close()
    }

    @Test
    fun theRateLimitOfATorrentHolds() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        val seeding = seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val peers = listOf(HostPort("127.0.0.1", seeder.boundListenPort))
        val engine = engine(scope)
        suspend fun download(options: TorrentRuntimeOptions): Long {
            val start = System.nanoTime()
            val session = engine.addTorrent(TorrentAddSpec(torrent, ::memory, peers = peers, options = options))
            until("all of it") { session.isSeeding() }
            engine.removeTorrent(session)
            return (System.nanoTime() - start) / 1_000_000
        }
        val limited = download(TorrentRuntimeOptions(downloadLimit = 100_000))
        assertTrue(limited > 900, "200 kB at 100 kB/s took $limited ms")
        seeding.updateOptions { it.copy(uploadLimit = 100_000) }
        val behind = download(TorrentRuntimeOptions())
        assertTrue(behind > 900, "200 kB from a seed with 100 kB/s took $behind ms")
        engine.close()
        seeder.close()
    }

    @Test
    fun peerExchangeCanBeOff() = engineTest { _ ->
        for (on in listOf(true, false)) ScriptedPeer.withSession(torrent(), memory(torrent())) { session ->
            session.updateOptions { it.copy(usePeerExchange = on) }
            val hello = ScriptedPeer.run(session).filterIsInstance<PeerMessage.Extended>().first { it.extId == ExtensionHandshake.HANDSHAKE_ID }
            assertEquals(on, ExtensionHandshake.parse(hello.payload)!!.utPexId != null)
            session.close()
        }
    }

    @Test
    fun aTorrentThatIsNotAutoManagedDoesNotWait() = engineTest { scope ->
        val engine = engine(scope)
        engine.activeLimit = 1
        suspend fun add(name: String, auto: Boolean): TorrentSession {
            val torrent = testTorrent(data, name = name)
            return engine.addTorrent(TorrentAddSpec(torrent, ::memory, options = TorrentRuntimeOptions(isAutoManaged = auto)))
        }
        val free = add("free", auto = false)
        val first = add("first", auto = true)
        val second = add("second", auto = true)
        assertEquals(listOf(true, true, false), listOf(free, first, second).map { it.isActive })
        delay(300)
        assertEquals(listOf(true, true, false), listOf(free, first, second).map { it.isActive })
        second.updateOptions { it.copy(isAutoManaged = false) }
        until("the second one") { second.isActive }
        second.updateOptions { it.copy(isAutoManaged = true) }
        until("its end") { second.isQueued && !second.isActive }
        engine.close()
    }

    @Test
    fun whatIsNotSupportedIsRefused() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        var made = 0
        val features = listOf("seed_mode", "upload_mode")
        val resume = ResumeSnapshot(torrent, unsupported = features)
        val spec = TorrentAddSpec(torrent, { made++; memory(it) }, resume)
        assertEquals(features, assertFailsWith<UnsupportedResumeException> { engine.addTorrent(spec) }.features)
        assertEquals(0, made)
        assertEquals(0, engine.torrents().size)
        val session = engine.addTorrent(spec.copy(resume = resume.copy(unsupported = emptyList())))
        assertFailsWith<UnsupportedResumeException> { session.applyResumeData(resume) }

        assertFailsWith<IllegalArgumentException> { spec.copy(filePriorities = listOf(1)) }
        assertFailsWith<IllegalArgumentException> { spec.copy(filePriorities = listOf(1, 8)) }
        assertFailsWith<IllegalArgumentException> { spec.copy(renamedFiles = mapOf(2 to "x")) }
        assertFailsWith<IllegalArgumentException> { spec.copy(renamedFiles = mapOf(0 to "../x")) }
        engine.close()
    }

    @Test
    fun aDuplicateIsRefusedOrReturned() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        val session = engine.addTorrent(TorrentAddSpec(torrent, ::memory))
        val second = TorrentAddSpec(torrent, { error("nobody needs a second storage") }, isPaused = true)
        assertEquals(LibtorrentError.DUPLICATE_TORRENT, assertFailsWith<TorrentException> { engine.addTorrent(second) }.error)
        assertSame(session, engine.addTorrent(second.copy(ifPresent = IfPresent.RETURN_EXISTING)))
        assertTrue(session.isActive)
        engine.close()
    }

    @Test
    fun renamedFilesAreLookedForAndNotMoved() = engineTest { scope ->
        val torrent = torrent()
        // the two have changed places since the beginning
        File(dir, "t").mkdirs()
        File(dir, "t/b").writeBytes(data.copyOf(65536))
        File(dir, "t/a").writeBytes(data.copyOfRange(65536, data.size))
        val engine = engine(scope)
        val session = engine.addTorrent(TorrentAddSpec(torrent, { FileDiskIo(it.storage, dir.path) }, renamedFiles = mapOf(0 to "t/b", 1 to "t/a")))
        assertTrue(session.isSeeding())
        assertEquals(mapOf(0 to "t/b", 1 to "t/a"), session.saveResumeData().renamedFiles)
        assertContentEquals(data.copyOf(65536), File(dir, "t/b").readBytes())
        engine.close()
        for (names in listOf(mapOf(0 to "../x"), mapOf(0 to "t/b"), mapOf(0 to "x", 1 to "x/y"), mapOf(0 to "x/y/z", 1 to "x"))) {
            val disk = FileDiskIo(torrent.storage, dir.path)
            assertFailsWith<Exception> { disk.restoreNames(names) }
            assertEquals(emptyMap(), disk.renamedFiles())
        }
    }

    /** The storage is in use, so it has to move the files, and that can fail. */
    @Test
    fun resumeDataIsTakenOverWholeOrNotAtAll() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        val session = engine.addTorrent(TorrentAddSpec(torrent, { FileDiskIo(it.storage, dir.path) }, isPaused = true))
        ScriptedPeer.fill(session.disk, torrent, data)
        session.recheck()
        val before = session.saveResumeData()
        val other = before.copy(
            options = options, trackers = listOf(listOf("http://127.0.0.1:1/new")), webSeeds = listOf("http://127.0.0.1:1/new"), filePriorities = listOf(1, 0),
            history = history,
        )
        File(dir, "busy").writeText("somebody else's")
        // the second name is taken, and two that change places are too much
        for (names in listOf(mapOf(0 to "new", 1 to "busy"), mapOf(0 to "t/b", 1 to "t/a"))) {
            assertFailsWith<StorageCollisionException> { session.applyResumeData(other.copy(renamedFiles = names)) }
            assertEquals(before, session.saveResumeData())
            assertEquals(setOf("t/a", "t/b", "busy"), dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet())
        }
        session.applyResumeData(before.copy(renamedFiles = mapOf(0 to "x", 1 to "y/z")))
        assertEquals(setOf("x", "y/z", "busy"), dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet())
        engine.removeTorrent(session)

        // these files are there from an earlier run, and nothing is at the other place
        val again = engine.addTorrent(TorrentAddSpec(torrent, { FileDiskIo(it.storage, dir.path) }, isPaused = true))
        assertEquals(0, again.numHave())
        again.recheck()
        again.applyResumeData(before.copy(renamedFiles = mapOf(0 to "x", 1 to "y/z")), ResumeCheck.EVERYTHING)
        assertEquals(torrent.numPieces, again.numHave())
        // null is what the torrent says, for trackers as well as for web seeds
        again.applyResumeData(ResumeSnapshot(torrent, trackers = listOf(listOf("http://127.0.0.1:1/x"))))
        again.applyResumeData(ResumeSnapshot(torrent))
        assertEquals(torrent.trackers, again.saveResumeData().trackers)
        engine.close()
    }

    /** What the guide says about saving and going on. */
    @Test
    fun aDownloadGoesOnInTheNextRun() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val one = engine(scope)
        val session = one.addTorrent(torrent, FileDiskIo(torrent.storage, dir.path))
        val removed = one.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)) as RemoveTorrentResult.Removed
        val bytes = ResumeData.write(removed.resumeData!!)
        one.close()

        val restored = ResumeData.read(bytes)
        val two = engine(scope)
        val again = two.addTorrent(restored.torrent!!, FileDiskIo(restored.torrent!!.storage, dir.path), restored)
        again.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
        until("the rest of it") { again.isSeeding() }
        two.close()
        seeder.close()
    }

    @Test
    fun aFullDiskIsNotAPauseOfTheUser() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val engine = engine(scope)
        val inner = memory(torrent)
        val full = object : DiskIo by inner {
            override suspend fun write(piece: Int, offset: Int, data: ByteArray) = throw java.io.IOException("No space left on device")
        }
        val session = engine.addTorrent(TorrentAddSpec(torrent, { full }, peers = listOf(HostPort("127.0.0.1", seeder.boundListenPort))))
        until("the failure") { session.state == TorrentState.PAUSED }
        assertFalse(session.saveResumeData().isPaused)
        val removed = engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)) as RemoveTorrentResult.Removed
        assertFalse(removed.resumeData!!.isPaused)
        engine.close()
        seeder.close()
    }

    @Test
    fun nodesThatAreGoneDoNotDelayTheSearch() = engineTest { scope ->
        UdpSink.dhtNode().use { node -> UdpSink { null }.use { gone ->
            val torrent = torrent()
            val engine = engine(scope, dht = true)
            val hash = String(torrent.wireInfoHash().toByteArray(), Charsets.ISO_8859_1)
            val nodes = List(20) { HostPort("127.0.0.1", gone.port) } + HostPort("127.0.0.1", node.port)
            val start = System.nanoTime()
            engine.addTorrent(TorrentAddSpec(torrent, ::memory, dhtNodes = nodes))
            until("the search") { node.received.any { hash in String(it.data, Charsets.ISO_8859_1) } }
            assertTrue(System.nanoTime() - start < 3_000_000_000, "a node that is gone takes 15 s")
            engine.close()
        } }
    }

    @Test
    fun aSearchThatIsNotWantedAnyMoreDoesNotAnnounce() = engineTest { scope ->
        val gate = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val node = UdpSink { query ->
            val message = Bdecode.decodeExact(query).node
            if (message.dictFindStringValue("q") == "get_peers") {
                asked.countDown()
                gate.await()
            }
            Bencode.encode(Entry.dict().apply {
                this["r"] = Entry.dict().apply { this["id"] = Entry.of(ByteArray(20) { 5 }); this["token"] = Entry.of(byteArrayOf(1, 2, 3)) }
                this["t"] = Entry.of(message.dictFindStringBytes("t")!!)
                this["y"] = Entry.of("r")
            })
        }
        node.use {
            val engine = engine(scope, dht = true)
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            val torrent = torrent()
            val session = engine.addTorrent(torrent, memory(torrent))
            asked.await()
            session.updateOptions { it.copy(useDht = false) }
            gate.countDown()
            delay(1_000)
            assertFalse(node.received.any { "announce_peer" in String(it.data, Charsets.ISO_8859_1) })
            engine.close()
        }
    }

    @Test
    fun whatAMagnetLinkSaysIsUsed() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val engine = engine(scope)
        val magnet = MagnetUri.parseMagnetUri(
            "magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}&x.pe=127.0.0.1:${seeder.boundListenPort}&ws=http%3A%2F%2F127.0.0.1%3A1%2Fseed&dht=127.0.0.1:1&so=1",
        )
        val session = engine.addMagnet(magnet, configure = { it.copy(isPaused = true, options = TorrentRuntimeOptions(uploadLimit = 5000)) }) { memory(it) }
        assertEquals(TorrentState.PAUSED, session.state)
        assertEquals(5000, session.options.uploadLimit)
        val saved = session.saveResumeData()
        assertEquals(listOf(0, 4), saved.filePriorities)
        assertEquals(listOf("http://127.0.0.1:1/seed"), saved.webSeeds)
        assertEquals(listOf(HostPort("127.0.0.1", 1)), saved.dhtNodes)
        assertEquals(listOf(seeder.boundListenPort), saved.peers.map { it.port })
        session.resume()
        until("the second file") { session.isFinished() }
        engine.close()
        seeder.close()
    }

    @Test
    fun theTimesGoOn() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        val before = System.currentTimeMillis() / 1000
        val full = memory(torrent).also { ScriptedPeer.fill(it, torrent, data) }
        val session = engine.addTorrent(torrent, full, ResumeSnapshot(torrent, history = TorrentHistory(activeSeconds = 100, finishedSeconds = 50, seedingSeconds = 20)))
        until("two ticks") { session.history().seedingSeconds >= 22 }
        val now = session.history()
        assertEquals(now.activeSeconds - 100, now.seedingSeconds - 20)
        assertEquals(now.finishedSeconds - 50, now.seedingSeconds - 20)
        assertTrue(now.addedAt >= before && now.completedAt >= before)
        // the time of the earlier run counts for the limit
        session.updateOptions { it.copy(seedTimeLimitSeconds = 60) }
        assertTrue(session.isActive)
        session.applyResumeData(session.saveResumeData().copy(history = now.copy(finishedSeconds = 60)))
        until("the limit") { session.state == TorrentState.PAUSED }
        assertFalse(session.isQueued)
        engine.close()
    }

    /** What the user wants counts, whatever else has stopped it. */
    @Test
    fun aPauseOfTheUserOutlivesAFailure() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        var isBroken = false
        val inner = memory(torrent)
        val disk = object : DiskIo by inner {
            override suspend fun hashPiece(piece: Int) = if (isBroken) throw java.io.IOException("EIO") else inner.hashPiece(piece)
            override suspend fun checkExistingFiles() = BooleanArray(torrent.numPieces) { true }
        }
        val session = engine.addTorrent(torrent, disk)
        session.pause()
        isBroken = true
        session.recheck()
        assertTrue(session.storageError != null)
        assertTrue(session.saveResumeData().isPaused, "paused, and then it failed")

        session.resume()
        until("the failure") { session.storageError != null && session.state == TorrentState.PAUSED }
        assertFalse(session.saveResumeData().isPaused)
        session.pause()
        assertTrue(session.saveResumeData().isPaused, "failed, and then it was paused")
        val removed = engine.removeTorrent(session, RemoveTorrentOptions(saveResumeData = true)) as RemoveTorrentResult.Removed
        assertTrue(removed.resumeData!!.isPaused)
        engine.close()
    }

    /** One of them is always slow or gone, and it must not hold up those that answer. */
    @Test
    fun aMagnetLinkGoesOnWithTheFirstThatAnswers() = engineTest { scope ->
        val torrent = torrent()
        val seeder = engine(scope)
        seeder.addTorrent(torrent, memory(torrent).also { ScriptedPeer.fill(it, torrent, data) })
        val port = seeder.boundListenPort
        val peer = byteArrayOf(127, 0, 0, 1, (port shr 8).toByte(), port.toByte())
        val release = CountDownLatch(1)
        UdpSink { null }.use { gone ->
            HttpOrigin { release.await(); HttpOrigin.announce() }.use { slow ->
                HttpOrigin { HttpOrigin.announce(peer) }.use { quick ->
                    val base = "magnet:?xt=urn:btih:${torrent.infoHashV1!!.toHex()}&dht=127.0.0.1:${gone.port}&tr=${slow.url()}"
                    for (source in listOf("x.pe=127.0.0.1:$port", "tr=${quick.url()}")) {
                        val engine = engine(scope, dht = true)
                        val start = System.nanoTime()
                        engine.addMagnet(MagnetUri.parseMagnetUri("$base&$source"), configure = { it.copy(isPaused = true) }) { memory(it) }
                        assertTrue(System.nanoTime() - start < 5_000_000_000, "a node that is gone takes 15 s, and that tracker forever")
                        engine.cancel()
                    }
                }
                release.countDown()
            }
        }
        seeder.close()
    }

    @Test
    fun theSearchBeginsWhenTheDhtKnowsAnyone() = engineTest { scope ->
        UdpSink.dhtNode().use { node -> UdpSink { null }.use { gone ->
            val torrent = torrent()
            val engine = engine(scope, dht = true)
            val hash = String(torrent.wireInfoHash().toByteArray(), Charsets.ISO_8859_1)
            val adding = scope.launch { engine.addTorrent(TorrentAddSpec(torrent, ::memory, dhtNodes = listOf(HostPort("127.0.0.1", gone.port)))) }
            until("the question to the node that is gone") { gone.received.isNotEmpty() }
            engine.bootstrapDht(listOf(HostPort("127.0.0.1", node.port)))
            until("the search", 5_000) { node.received.any { hash in String(it.data, Charsets.ISO_8859_1) } }
            engine.close()
            adding.join()
        } }
    }

    /** The names are the first that changes, so they have to go back if something else fails. */
    @Test
    fun filesGetTheirNamesBackIfTheRestFails() = engineTest { scope ->
        val torrent = torrent()
        val engine = engine(scope)
        val inner = FileDiskIo(torrent.storage, dir.path)
        var isBroken = false
        val disk = object : DiskIo by inner {
            override suspend fun fingerprints() = if (isBroken) throw java.io.IOException("EIO") else inner.fingerprints()
        }
        ScriptedPeer.fill(inner, torrent, data)
        val session = engine.addTorrent(torrent, disk)
        session.renameFile(0, "mine")
        val before = session.saveResumeData()
        isBroken = true
        assertFailsWith<java.io.IOException> { session.applyResumeData(before.copy(renamedFiles = mapOf(0 to "x", 1 to "y"))) }
        assertEquals(setOf("mine", "t/b"), dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet())
        isBroken = false
        assertEquals(before.renamedFiles, session.saveResumeData().renamedFiles.filter { it.value != "t/b" })
        engine.close()
    }

    /** Its peers talk to each other over TLS only, so in the clear nobody would answer, or somebody who should not. */
    @Test
    fun anSslTorrentIsRefused() = engineTest { scope ->
        val storage = torrent().storage
        val made = CreateTorrent(storage, TorrentFormat.V1).setRootCert("a certificate").apply {
            for (piece in 0 until storage.numPieces) setHash(piece, torrent().pieceHashV1(piece)!!)
        }
        val secured = TorrentInfo.parse(made.generateBuffer())
        assertEquals("a certificate" to null, secured.sslCertificate to torrent().sslCertificate)
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = localSettings()).also { it.start() }
        val refused = assertFailsWith<TorrentException> { engine.addTorrent(TorrentAddSpec(secured, { error("no files for it") })) }
        assertEquals(LibtorrentError.REQUIRES_SSL_CONNECTION, refused.error)
        assertTrue(engine.torrents().isEmpty())

        // From a magnet link it shows only when the metadata is here. There is a peer that sends it in the clear.
        val magnet = MagnetUri.parseMagnetUri("magnet:?xt=urn:btih:${secured.infoHashV1!!.toHex()}")
        val network = NetworkRuntime(Dispatchers.IO)
        val server = network.bindTcp(0, "127.0.0.1")
        val serving = scope.launch {
            val peer = PeerConnection(server.accept().asByteStream(), secured.wireInfoHash(), ScriptedPeer.peerId(1), numPieces = 0)
            peer.performHandshake()
            peer.sendExtended(ExtensionHandshake.HANDSHAKE_ID, ExtensionHandshake.build(metadataSize = secured.infoBytes.size.toLong()))
            try {
                peer.receiveLoop { message ->
                    val asked = (message as? PeerMessage.Extended)?.takeIf { it.extId == ExtensionHandshake.UT_METADATA_ID }?.let { UtMetadata.parse(it.payload) }
                    if (asked != null) peer.sendExtended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeData(asked.piece, secured.infoBytes.size.toLong(), secured.infoBytes))
                }
            } catch (_: IOException) {
                // it has what it wanted
            }
        }
        val refusedToo = assertFailsWith<TorrentException> { engine.addMagnet(magnet, listOf(HostPort("127.0.0.1", server.localPort))) { error("no files for it") } }
        assertEquals(LibtorrentError.REQUIRES_SSL_CONNECTION, refusedToo.error)
        serving.cancel()
        server.close()
        network.close()
        engine.close()
    }

    @Test
    fun anEmptyCertificateIsNone() {
        val info = torrent().infoBytes
        val withKey = info.copyOf(info.size - 1) + "8:ssl-cert0:e".encodeToByteArray()
        assertEquals(null, TorrentInfo.fromInfoDict(withKey).sslCertificate)
    }
}
