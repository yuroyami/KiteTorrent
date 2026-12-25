package io.github.yuroyami.kitetorrent.benchmark

import com.sun.management.ThreadMXBean
import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.FileDiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.disk.PieceHashes
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.TorrentSession
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.UtpSocketManager
import io.github.yuroyami.kitetorrent.session.net.bindTcp
import io.github.yuroyami.kitetorrent.session.net.bindUdp
import io.github.yuroyami.kitetorrent.session.net.connectTcp
import io.github.yuroyami.kitetorrent.session.tracker.AnnounceRequest
import io.github.yuroyami.kitetorrent.session.tracker.HttpTracker
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.TimeSource

private const val BLOCK = 16 * 1024
private const val MIB = 1024 * 1024

private suspend fun idleEngine(scope: CoroutineScope) = KiteTorrentEngine(scope, listenPort = 0, settings = local()).also { it.start() }

/** What a torrent does all by itself, without any peers. */
internal fun sessionBenchmarks(): List<Benchmark> = listOf(100, 10_000, 100_000).flatMap { files ->
    fun session(): TorrentSession {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val torrent = zeros(files, pieces = maxOf(10_000, files))
        return runBlocking { idleEngine(scope).addTorrent(torrent, NoDisk(torrent)) }
    }
    listOf(
        Benchmark("session/one-file-priority/files=$files") {
            val session = session()
            var n = 0
            step { n++; runBlocking { session.setFilePriority(files / 2, 1 + n % 2) } }
        },
        Benchmark("session/all-file-priorities/files=$files") {
            val session = session()
            var n = 0
            step { n++; runBlocking { session.setFilePriorities(IntArray(files) { 1 + (it + n) % 7 }) } }
        },
        Benchmark("session/save-resume/files=$files") {
            val session = session()
            step { runBlocking { session.saveResumeData() } }
        },
    )
} + Benchmark("http/announce/2000-peers-in-small-chunks") {
    val answer = "d8:intervali1800e5:peers12000:".encodeToByteArray() + Random(1).nextBytes(12_000) + 'e'.code.toByte()
    val server = server { exchange ->
        exchange.sendResponseHeaders(200, 0) // chunked
        exchange.responseBody.use { out -> for (at in answer.indices step 100) out.write(answer, at, minOf(100, answer.size - at)).also { out.flush() } }
    }
    val tracker = HttpTracker(network = NetworkRuntime(Dispatchers.IO), allowPrivateAddresses = true)
    val request = AnnounceRequest(Sha1Hash.of(ByteArray(20)), PeerId.of(ByteArray(20)), port = 1, uploaded = 0, downloaded = 0, left = 0)
    step { runBlocking { tracker.announce("http://127.0.0.1:${server.address.port}/announce", request) } }
}

/** Something that runs as a whole, a few times, because it takes long or needs many threads. */
internal class Scenario(val name: String, val run: () -> List<Measurement>)

internal fun scenarios(): List<Scenario> = listOf(
    memory(files = 1),
    memory(files = 100_000),
    transfer("transport/tcp", 256, ::overTcp),
    transfer("transport/utp", 32, ::overUtp),
    swarm("swarm/v1", 64),
    swarm("swarm/v2", 64, v2 = true),
    swarm("swarm/files", 64, onDisk = true),
    swarm("swarm/encrypted", 64) { setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_FORCED) },
    swarm("swarm/utp", 32, utp = true),
    webSeed(64),
    underLoad(pieces = 10_000, peers = 20),
    underLoad(pieces = 100_000, peers = 20),
)

private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

private const val RUNS = 5

/** Times the time for one MiB. The first run is not counted. What all threads allocate is. */
private fun transfer(name: String, mib: Int, body: suspend (bytes: Int) -> Unit) = Scenario("$name/${mib}MiB") {
    val times = ArrayList<Double>()
    val allocated = ArrayList<Double>()
    repeat(RUNS + 1) { round ->
        val before = threads.totalThreadAllocatedBytes
        val took = runBlocking { withTimeout(300_000) { time { withContext(Dispatchers.Default) { body(mib * MIB) } } } }
        if (round == 0) return@repeat
        times += took / mib
        allocated += (threads.totalThreadAllocatedBytes - before).toDouble() / mib
    }
    listOf(Measurement.of("$name/${mib}MiB", times, allocated.sorted()[RUNS / 2]))
}

private inline fun time(block: () -> Unit): Double {
    val begin = TimeSource.Monotonic.markNow()
    block()
    return begin.elapsedNow().inWholeNanoseconds.toDouble()
}

private suspend fun overTcp(bytes: Int) = coroutineScope {
    val network = NetworkRuntime(Dispatchers.IO)
    val server = network.bindTcp(0, "127.0.0.1")
    val sender = launch {
        val connection = server.accept()
        val block = ByteArray(BLOCK)
        repeat(bytes / BLOCK) { connection.write(block) }
    }
    val connection = network.connectTcp("127.0.0.1", server.localPort)
    repeat(bytes / BLOCK) { connection.readExactly(BLOCK) }
    sender.join()
    connection.close()
    server.close()
    network.close()
}

private suspend fun overUtp(bytes: Int) = coroutineScope {
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val network = NetworkRuntime(Dispatchers.IO)
    val here = UtpSocketManager(network.bindUdp(0, "127.0.0.1"), scope).also { it.start() }
    val there = UtpSocketManager(network.bindUdp(0, "127.0.0.1"), scope).also { it.start() }
    val done = CompletableDeferred<Unit>()
    there.onIncomingConnection = { stream ->
        repeat(bytes / BLOCK) { stream.readExactly(BLOCK) }
        done.complete(Unit)
    }
    val stream = here.connect("127.0.0.1", there.localPort)
    val block = ByteArray(BLOCK)
    repeat(bytes / BLOCK) { stream.write(block) }
    done.await()
    here.cancel()
    there.cancel()
    network.close()
    scope.cancel()
}

/** What a torrent keeps in memory. There is no time to measure here, so that is zero. */
private fun memory(files: Int) = Scenario("memory/session/files=$files") {
    fun used(): Long {
        repeat(3) { System.gc() }
        return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
    }
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val engine = runBlocking { idleEngine(scope) }
    val before = used()
    val torrent = zeros(files, pieces = 100_000)
    val session = runBlocking { engine.addTorrent(torrent, NoDisk(torrent)) }
    val kept = used() - before
    check(!session.have.allSet()) // so that it is still there
    scope.cancel()
    listOf(Measurement.of("memory/session/files=$files", listOf(0.0), kept.toDouble()))
}

/** One engine downloads a torrent from another one over the loopback interface. */
private fun swarm(
    name: String,
    mib: Int,
    v2: Boolean = false,
    onDisk: Boolean = false,
    utp: Boolean = false,
    change: SettingsPack.() -> Unit = {},
): Scenario {
    val data by lazy { Random(1).nextBytes(mib * MIB) }
    val torrent by lazy { torrentOf(data, v2) }
    return transfer(name, mib) {
        engines(utp, change) { source, engine ->
            source.addTorrent(torrent, InMemoryDiskIo(torrent.storage).also { fill(it, torrent, data) })
            val disk = if (onDisk) FileDiskIo(torrent.storage, temporaryDirectory()) else InMemoryDiskIo(torrent.storage)
            engine.addTorrent(torrent, disk).finishFrom(source)
        }
    }
}

private fun webSeed(mib: Int): Scenario {
    val data by lazy { Random(1).nextBytes(mib * MIB) }
    return transfer("swarm/web-seed", mib) {
        val server = server { exchange ->
            val (first, last) = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-').map(String::toInt)
            exchange.responseHeaders.add("Content-Range", "bytes $first-$last/${data.size}")
            exchange.sendResponseHeaders(206, last - first + 1L)
            exchange.responseBody.use { it.write(data, first, last - first + 1) }
        }
        val torrent = torrentOf(data, v2 = false, seed = "http://127.0.0.1:${server.address.port}/t")
        engines(utp = false, change = {}) { _, engine -> engine.addTorrent(torrent, InMemoryDiskIo(torrent.storage)).finishFrom(null) }
        server.stop(0)
    }
}

/**
 * A torrent that downloads as fast as it can from many peers, and somebody who asks it something all
 * the time, which needs its lock. So the time for an answer shows how long the lock is held. The
 * data is made up, so that neither the disk nor memory get in the way.
 */
private fun underLoad(pieces: Int, peers: Int) = Scenario("session/under-load/pieces=$pieces/peers=$peers") {
    // about 6 GiB, because it must not be through before we are
    val torrent = zeros(files = 1, pieces, pieceLength = 4 * BLOCK * (100_000 / pieces).takeHighestOneBit())
    val waits = ArrayList<Double>()
    var perMiB = 0.0
    var allocated = 0.0
    runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val sources = List(peers) { KiteTorrentEngine(scope, listenPort = 0, settings = local()).also { it.start() } }
        for (source in sources) source.addTorrent(torrent, NoDisk(torrent, full = true))
        val engine = KiteTorrentEngine(scope, listenPort = 0, settings = local()).also { it.start() }
        val session = engine.addTorrent(torrent, NoDisk(torrent))
        session.connect(sources.map { HostPort("127.0.0.1", it.boundListenPort) })
        delay(3_000) // for the connections, and the compiler
        val bytes = session.bytesDownloaded
        val before = threads.totalThreadAllocatedBytes
        val took = time {
            repeat(2_000) {
                waits += time { session.numPeers() }
                delay(2)
            }
        }
        val mib = (session.bytesDownloaded - bytes).toDouble() / MIB
        check(mib > 0) { "nothing was downloaded" }
        check(!session.isFinished()) { "the download was over before the measurement" }
        perMiB = took / mib
        allocated = (threads.totalThreadAllocatedBytes - before) / mib
        (sources + engine).forEach { it.cancel() }
        scope.cancel()
    }
    val name = "pieces=$pieces/peers=$peers"
    listOf(
        Measurement.of("session/lock-wait/$name", waits, null),
        Measurement.of("session/download/$name", listOf(perMiB), allocated),
    )
}

// --- what they need ------------------------------------------------------------------------------

private fun local() = SettingsPack().apply {
    setBool(BoolSetting.SSRF_MITIGATION, false)
    setBool(BoolSetting.ENABLE_UPNP, false) // it would ask the network that this runs in
    setInt(IntSetting.MAX_WEB_SEED_CONNECTIONS, 4)
}

private suspend fun engines(
    utp: Boolean,
    change: SettingsPack.() -> Unit,
    block: suspend (source: KiteTorrentEngine, engine: KiteTorrentEngine) -> Unit,
) {
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val both = List(2) { KiteTorrentEngine(scope, listenPort = 0, enableUtp = utp, settings = local().apply(change)) }
    for (engine in both) engine.start()
    block(both[0], both[1])
    for (engine in both) engine.cancel()
    scope.cancel()
}

private suspend fun TorrentSession.finishFrom(source: KiteTorrentEngine?) {
    if (source != null) connect(listOf(HostPort("127.0.0.1", source.boundListenPort)))
    while (!isSeeding()) delay(1)
}

private fun server(answer: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { exchange -> exchange.use(answer) }
        start()
    }

private fun torrentOf(data: ByteArray, v2: Boolean, seed: String? = null): TorrentInfo {
    val piece = 256 * 1024
    val storage = FileStorage.of("t", piece, listOf(FileEntry("t", data.size.toLong(), 0)))
    val create = CreateTorrent(storage, if (v2) TorrentFormat.V2 else TorrentFormat.V1)
    if (v2) {
        create.setFileV2Leaves(0, (data.indices step BLOCK).map { Hasher256.hash(data, it, minOf(BLOCK, data.size - it)) })
    } else {
        for (p in 0 until storage.numPieces) create.setHash(p, Hasher.hash(data, p * piece, storage.pieceSize(p)))
    }
    if (seed != null) create.addUrlSeed(seed)
    return TorrentInfo.parse(create.generateBuffer())
}

private suspend fun fill(disk: DiskIo, torrent: TorrentInfo, data: ByteArray) {
    for (p in 0 until torrent.numPieces) disk.write(p, 0, data.copyOfRange(p * torrent.pieceLength, p * torrent.pieceLength + torrent.storage.pieceSize(p)))
}

/** A torrent of nothing but zeros, so that it can be large without being anywhere. */
private fun zeros(files: Int, pieces: Int, pieceLength: Int = 256 * 1024): TorrentInfo {
    val total = pieces.toLong() * pieceLength
    val each = total / files
    val storage = FileStorage.of("t", pieceLength, List(files) { n ->
        FileEntry("t/directory${n / 100}/file$n", if (n == files - 1) total - each * n else each, each * n)
    })
    val hash = Hasher.hash(ByteArray(pieceLength))
    val create = CreateTorrent(storage, TorrentFormat.V1)
    for (p in 0 until storage.numPieces) create.setHash(p, hash)
    return TorrentInfo.parse(create.generateBuffer())
}

/** Has all the zeros in the world, and forgets what is written. */
private class NoDisk(private val torrent: TorrentInfo, private val full: Boolean = false) : DiskIo {
    private val written = AtomicLong()

    override suspend fun read(piece: Int, offset: Int, length: Int) = ByteArray(length)
    override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
        written.addAndGet(data.size.toLong())
    }
    override suspend fun hashPiece(piece: Int) = PieceHashes(torrent.pieceHashV1(piece), emptyList())
    override suspend fun checkExistingFiles() = BooleanArray(torrent.numPieces) { full }
    override suspend fun flush() {}
    override suspend fun close() {}
}
