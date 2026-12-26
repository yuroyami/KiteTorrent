package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.crypto.Hasher256
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.peer.FakeDuplex
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent
import io.github.yuroyami.kitetorrent.torrent.FileEntry
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import io.github.yuroyami.kitetorrent.torrent.TorrentFormat
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Helpers to run a real [TorrentSession] against a peer whose whole script is known up front. */
object ScriptedPeer {
    const val PIECE = 64 * 1024

    fun data(size: Int): ByteArray = ByteArray(size) { ((it * 31 + 7) and 0xff).toByte() }

    private fun storage(size: Int) =
        FileStorage.of("t.bin", PIECE, listOf(FileEntry(path = "t.bin", size = size.toLong(), offset = 0L)))

    /** A v1 torrent over [data]. */
    fun v1(data: ByteArray): TorrentInfo {
        val storage = storage(data.size)
        val create = CreateTorrent(storage, TorrentFormat.V1)
        for (p in 0 until storage.numPieces) {
            create.setHash(p, Hasher.hash(data, p * PIECE, storage.pieceSize(p)))
        }
        return TorrentInfo.parse(create.generateBuffer())
    }

    /** A v2-only torrent over [data]. */
    fun v2(data: ByteArray): TorrentInfo {
        val block = 16 * 1024
        val leaves = (data.indices step block).map { Hasher256.hash(data, it, minOf(block, data.size - it)) }
        return TorrentInfo.parse(CreateTorrent(storage(data.size), TorrentFormat.V2).setFileV2Leaves(0, leaves).generateBuffer())
    }

    fun peerId(n: Int): PeerId = PeerId.of(ByteArray(20) { n.toByte() })

    suspend fun fill(disk: DiskIo, torrent: TorrentInfo, data: ByteArray) {
        for (p in 0 until torrent.numPieces) {
            disk.write(p, 0, data.copyOfRange(p * torrent.pieceLength, p * torrent.pieceLength + torrent.storage.pieceSize(p)))
        }
    }

    /** Run [block] with a session that no tracker, DHT or socket is attached to. */
    internal suspend fun withSession(
        torrent: TorrentInfo,
        disk: DiskIo,
        settings: SettingsPack = SettingsPack(),
        limiter: RateLimiter? = null,
        connections: ConnectionBudget? = null,
        block: suspend (TorrentSession) -> Unit,
    ) = coroutineScope {
        val workers = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job]))
        val network = NetworkRuntime(workers.coroutineContext)
        try {
            block(
                TorrentSession(
                    torrent, disk, network, workers, listenPort = 0, settings = settings, limiter = limiter, connections = connections,
                ),
            )
        } finally {
            network.close()
            workers.cancel()
        }
    }

    /**
     * Connect an inbound peer that sends [script] and hangs up. Returns once the session
     * has handled all of it, with everything the session sent after its handshake.
     */
    suspend fun run(
        session: TorrentSession,
        vararg script: PeerMessage,
        reserved: ByteArray = Handshake.defaultReserved(),
        id: Int = 9,
    ): List<PeerMessage> {
        val duplex = FakeDuplex()
        for (msg in script) duplex.feed(msg.encode())
        val hello = Handshake.of(session.torrent.wireInfoHash(), peerId(id), reserved)
        session.start()
        session.acceptInbound(duplex, {}, hello)
        return sent(duplex)
    }

    /**
     * Connect an inbound seed at [address] and stay until [done]. [answer] gives the bytes for
     * a request, or null to leave it unanswered.
     */
    suspend fun seed(
        session: TorrentSession,
        address: String = "fake:0",
        done: suspend () -> Boolean,
        answer: (PeerMessage.Request) -> ByteArray?,
    ) = coroutineScope {
        val duplex = FakeDuplex(waitForMore = true, remoteAddress = address)
        val id = PeerId.of(Hasher.hash(address.encodeToByteArray()).toByteArray())
        val hello = Handshake.of(session.torrent.wireInfoHash(), id, Handshake.defaultReserved())
        session.start()
        val peer = launch { session.acceptInbound(duplex, { duplex.end() }, hello) }
        duplex.feed(PeerMessage.HaveAll.encode())
        duplex.feed(PeerMessage.Unchoke.encode())
        var answered = 0
        withTimeout(10_000) {
            while (!done()) {
                val requests = sent(duplex).filterIsInstance<PeerMessage.Request>()
                for (r in requests.drop(answered)) {
                    answer(r)?.let { duplex.feed(PeerMessage.Piece(r.piece, r.begin, it).encode()) }
                }
                answered = requests.size
                delay(5)
            }
        }
        duplex.end()
        peer.join()
    }

    /** The messages written to [duplex], without the leading handshake. */
    fun sent(duplex: FakeDuplex): List<PeerMessage> {
        val bytes = duplex.written.toByteArray()
        val out = ArrayList<PeerMessage>()
        var at = Handshake.LENGTH
        while (at < bytes.size) {
            val (msg, used) = checkNotNull(PeerMessage.tryReadMessage(bytes, at)) { "cut off frame at $at" }
            out.add(msg)
            at += used
        }
        return out
    }
}
