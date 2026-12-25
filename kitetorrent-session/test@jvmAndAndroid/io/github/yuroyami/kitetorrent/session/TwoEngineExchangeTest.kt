package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.session.disk.InMemoryDiskIo
import io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine
import io.github.yuroyami.kitetorrent.session.engine.ScriptedPeer
import io.github.yuroyami.kitetorrent.session.engine.Proves
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.EncLevel
import io.github.yuroyami.kitetorrent.settings.EncPolicy
import io.github.yuroyami.kitetorrent.settings.IntSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The strongest end-to-end test: **two real [KiteTorrentEngine] instances** exchange a
 * torrent over loopback. The seeder serves blocks from its pre-filled disk (the upload
 * path: inbound accept → handshake → unchoke → serve requests), and the leecher
 * downloads and verifies them (the download path). Neither side uses a fake, so this
 * proves two KiteTorrent peers interoperate.
 */
class TwoEngineExchangeTest {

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
    fun twoEnginesExchangeATorrent() = runBlocking {
        val data = ByteArray(120_000) { ((it * 73 + 11) and 0xff).toByte() }
        val torrent = buildTorrent("payload.bin", data)
        val workers = CoroutineScope(coroutineContext + SupervisorJob())

        // --- seeder engine: a disk pre-filled with the whole torrent ---
        val seederDisk = InMemoryDiskIo(torrent.storage)
        var off = 0
        for (p in 0 until torrent.numPieces) {
            val len = torrent.storage.pieceSize(p)
            seederDisk.write(p, 0, data.copyOfRange(off, off + len))
            off += len
        }
        val seeder = KiteTorrentEngine(workers, peerId = peerId("KT-seeder"), listenPort = 0)
        seeder.start() // binds the listen socket
        val seederSession = seeder.addTorrent(torrent, seederDisk)
        assertTrue(seederSession.isSeeding(), "seeder should have every piece after recheck")

        // --- leecher engine: empty disk, connects to the seeder ---
        val leecherDisk = InMemoryDiskIo(torrent.storage)
        val leecher = KiteTorrentEngine(workers, peerId = peerId("KT-leecher"), listenPort = 0)
        leecher.start()
        val leecherSession = leecher.addTorrent(torrent, leecherDisk)
        leecherSession.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))

        withTimeout(25_000) {
            while (!leecherSession.isSeeding()) delay(25)
        }

        workers.cancel()
        seeder.close()
        leecher.close()

        assertTrue(
            leecherDisk.snapshot().copyOf(data.size).contentEquals(data),
            "leecher's downloaded bytes must match the seeder's",
        )
    }

    @Test
    fun twoEnginesExchangeWithEncryptionForced() = runBlocking {
        val data = ByteArray(120_000) { ((it * 73 + 11) and 0xff).toByte() }
        val torrent = buildTorrent("payload.bin", data)
        val workers = CoroutineScope(coroutineContext + SupervisorJob())

        // both peers REQUIRE MSE/PE, so no plaintext fallback can hide a broken handshake
        fun forced() = SettingsPack().apply {
            setInt(IntSetting.OUT_ENC_POLICY, EncPolicy.PE_FORCED)
            setInt(IntSetting.IN_ENC_POLICY, EncPolicy.PE_FORCED)
        }

        val seederDisk = InMemoryDiskIo(torrent.storage)
        var off = 0
        for (p in 0 until torrent.numPieces) {
            val len = torrent.storage.pieceSize(p)
            seederDisk.write(p, 0, data.copyOfRange(off, off + len))
            off += len
        }
        val seeder = KiteTorrentEngine(workers, peerId = peerId("KT-seeder"), listenPort = 0, settings = forced())
        seeder.start()
        val seederSession = seeder.addTorrent(torrent, seederDisk)
        assertTrue(seederSession.isSeeding())

        val leecherDisk = InMemoryDiskIo(torrent.storage)
        val leecher = KiteTorrentEngine(workers, peerId = peerId("KT-leecher"), listenPort = 0, settings = forced())
        leecher.start()
        val leecherSession = leecher.addTorrent(torrent, leecherDisk)
        leecherSession.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))

        withTimeout(25_000) {
            while (!leecherSession.isSeeding()) delay(25)
        }

        workers.cancel()
        seeder.close()
        leecher.close()

        assertTrue(
            leecherDisk.snapshot().copyOf(data.size).contentEquals(data),
            "leecher must download the whole torrent over a forced-encryption (MSE/PE) connection",
        )
    }

    /**
     * True if a leecher with the [outgoing] settings downloads from a seeder with the
     * [incoming] ones. A failure can only be seen by waiting, so it gets less time.
     */
    private suspend fun exchanges(scope: CoroutineScope, outgoing: SettingsPack, incoming: SettingsPack, expected: Boolean): Boolean {
        val limitMs = if (expected) 25_000L else 1_500L
        val data = ScriptedPeer.data(20_000)
        val torrent = ScriptedPeer.v1(data)
        val workers = CoroutineScope(scope.coroutineContext + SupervisorJob())
        val seederDisk = InMemoryDiskIo(torrent.storage).also { ScriptedPeer.fill(it, torrent, data) }
        val seeder = KiteTorrentEngine(workers, listenPort = 0, settings = incoming)
        val leecher = KiteTorrentEngine(workers, listenPort = 0, settings = outgoing)
        try {
            seeder.start()
            seeder.addTorrent(torrent, seederDisk)
            leecher.start()
            val session = leecher.addTorrent(torrent, InMemoryDiskIo(torrent.storage))
            session.connect(listOf(HostPort("127.0.0.1", seeder.boundListenPort)))
            return withTimeoutOrNull(limitMs) { while (!session.isSeeding()) delay(10); true } ?: false
        } finally {
            seeder.close()
            leecher.close()
            workers.cancel()
        }
    }

    @Test
    @Proves(IntSetting.OUT_ENC_POLICY, IntSetting.IN_ENC_POLICY, IntSetting.ALLOWED_ENC_LEVEL)
    fun theEncryptionPoliciesDecideWhoCanConnect() = runBlocking {
        fun pack(policy: Int, level: Int) = SettingsPack().apply {
            setInt(IntSetting.OUT_ENC_POLICY, policy)
            setInt(IntSetting.IN_ENC_POLICY, policy)
            setInt(IntSetting.ALLOWED_ENC_LEVEL, level)
            setBool(BoolSetting.ENABLE_OUTGOING_UTP, false) // one transport is enough here, and TCP connects at once
        }
        val forced = EncPolicy.PE_FORCED
        val disabled = EncPolicy.PE_DISABLED
        val policies = listOf(forced, EncPolicy.PE_ENABLED, disabled)
        for (out in policies) for (inc in policies) {
            val works = !(out == forced && inc == disabled) && !(out == disabled && inc == forced)
            assertEquals(works, exchanges(this, pack(out, EncLevel.PE_BOTH), pack(inc, EncLevel.PE_BOTH), works), "out=$out in=$inc")
        }
        val levels = listOf(EncLevel.PE_PLAINTEXT, EncLevel.PE_RC4, EncLevel.PE_BOTH)
        for (offer in levels) for (allow in levels) {
            val works = offer and allow != 0
            assertEquals(works, exchanges(this, pack(forced, offer), pack(forced, allow), works), "offer=$offer allow=$allow")
        }
    }
}
