package io.github.yuroyami.kitetorrent.session.peer

import io.github.yuroyami.kitetorrent.Digest
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.crypto.Hasher
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.protocol.Handshake
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** What a peer may say when it is asked for the metadata of a torrent. `MagnetMetadataTest` does it over a socket. */
class MetadataExchangeTest {
    private val info = ByteArray(20_000) { (it * 5 / 3).toByte() }
    private val hash = Hasher.hash(info)
    private val half = 16 * 1024

    private fun extended(id: Int, payload: ByteArray) = PeerMessage.Extended(id, payload).encode()
    private fun hello(size: Long? = info.size.toLong()) = extended(ExtensionHandshake.HANDSHAKE_ID, ExtensionHandshake.build(metadataSize = size))
    private fun data(piece: Int, of: ByteArray = info) =
        extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeData(piece, of.size.toLong(), of.copyOfRange(piece * half, minOf(of.size, (piece + 1) * half))))

    /** Everything the peer says is there from the start, and then it hangs up. */
    private fun fetch(vararg says: ByteArray, hashes: List<Digest> = listOf(hash), reserved: ByteArray = Handshake.defaultReserved()): ByteArray? = runBlocking {
        val all = says.fold(Handshake.encode(hash, PeerId.of(ByteArray(20) { 1 }), reserved)) { before, one -> before + one }
        val pc = PeerConnection(FakeDuplex(all), hash, PeerId.of(ByteArray(20) { 2 }), numPieces = 0)
        pc.performHandshake()
        MetadataExchange(pc, hashes).fetch(20_000)
    }

    @Test
    fun thePiecesMayComeInAnyOrder() {
        assertContentEquals(info, fetch(hello(), data(1), PeerMessage.Unchoke.encode(), data(0)))
        assertContentEquals(info, fetch(hello(), data(0), hello(5), data(1)), "a second handshake changes nothing")
    }

    @Test
    fun whoeverCannotGiveItIsLeft() {
        val reject = extended(ExtensionHandshake.UT_METADATA_ID, UtMetadata.encodeReject(0))
        assertNull(fetch(hello(null), data(0), data(1)))
        assertNull(fetch(data(0), data(1)), "without a handshake")
        assertNull(fetch(hello(), data(0), reject, data(1)))
        assertNull(fetch(hello(), data(0)), "hung up")
        assertNull(fetch(hello(), data(0), data(1), reserved = ByteArray(8)))
    }

    @Test
    fun itHasToFitEveryHash() {
        val wrong = info.copyOf().also { it[3]++ }
        assertNull(fetch(hello(), data(0, wrong), data(1, wrong)))
        assertNull(fetch(hello(), data(0), data(1), hashes = listOf(hash, Hasher.hash(wrong))))
    }
}
