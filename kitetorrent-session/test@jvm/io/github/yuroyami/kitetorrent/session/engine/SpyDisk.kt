package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.session.disk.DiskIo
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** Counts what is done to it, and complains about anything that comes after its end. */
class SpyDisk(private val inner: DiskIo) : DiskIo by inner {
    constructor(torrent: TorrentInfo) : this(InMemoryDiskIo(torrent.storage))

    val uses = AtomicInteger()
    val closes = AtomicInteger()
    val late = AtomicInteger()

    /** Writes wait for this. */
    @Volatile
    var gate: CompletableDeferred<Unit>? = null
    val writing = CompletableDeferred<Unit>()

    private fun used() {
        uses.incrementAndGet()
        if (closes.get() > 0) late.incrementAndGet()
    }

    override suspend fun read(piece: Int, offset: Int, length: Int) = used().let { inner.read(piece, offset, length) }
    override suspend fun hashPiece(piece: Int) = used().let { inner.hashPiece(piece) }
    override suspend fun checkExistingFiles() = used().let { inner.checkExistingFiles() }
    override suspend fun setFilePriorities(priorities: IntArray) = used().let { inner.setFilePriorities(priorities) }
    override suspend fun fingerprints() = used().let { inner.fingerprints() }
    override suspend fun flush() = used().let { inner.flush() }
    override suspend fun write(piece: Int, offset: Int, data: ByteArray) {
        used()
        writing.complete(Unit)
        gate?.await()
        inner.write(piece, offset, data)
        if (closes.get() > 0) late.incrementAndGet()
    }

    override suspend fun close() {
        closes.incrementAndGet()
        inner.close()
    }
}
