package io.github.yuroyami.kitetorrent.protocol

import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.torrent.Merkle
import io.github.yuroyami.kitetorrent.torrent.MerkleTree
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the peer codecs do with bytes and arguments that no honest peer sends. */
class HostilePeerMessageTest {

    private val root = ByteArray(32) { it.toByte() }
    private val hash = ByteArray(32) { 7 }

    // --- body widths (#11) ----------------------------------------------------

    private val fixedWidth = listOf(
        PeerMessage.Choke, PeerMessage.Unchoke, PeerMessage.Interested, PeerMessage.NotInterested,
        PeerMessage.HaveAll, PeerMessage.HaveNone, PeerMessage.Have(1), PeerMessage.Request(1, 2, 3),
        PeerMessage.Cancel(1, 2, 3), PeerMessage.Port(6881), PeerMessage.Suggest(1),
        PeerMessage.RejectRequest(1, 2, 3), PeerMessage.AllowedFast(1),
        PeerMessage.HashRequest(root, 0, 0, 2, 0), PeerMessage.HashReject(root, 0, 0, 2, 0),
    )

    private fun body(msg: PeerMessage): ByteArray = msg.encode().let { it.copyOfRange(4, it.size) }

    @Test
    fun fixedWidthMessagesRefuseOneByteMoreOrLess() {
        for (msg in fixedWidth) {
            val exact = body(msg)
            assertEquals(msg, PeerMessage.decode(exact))
            val e = assertFailsWith<MalformedMessageException>("$msg") { PeerMessage.decode(exact + 0) }
            assertEquals(msg.id, e.messageId)
            if (exact.size > 1) {
                assertFailsWith<MalformedMessageException>("$msg") { PeerMessage.decode(exact.copyOf(exact.size - 1)) }
            }
        }
    }

    @Test
    fun variableMessagesRefuseABodyShorterThanTheirHeader() {
        assertFailsWith<MalformedMessageException> { PeerMessage.decode(ByteArray(8).also { it[0] = 7 }) }
        assertFailsWith<MalformedMessageException> { PeerMessage.decode(byteArrayOf(20)) }
        assertFailsWith<MalformedMessageException> { PeerMessage.decode(ByteArray(48).also { it[0] = 22 }) }
    }

    @Test
    fun indicesAboveTheSignedRangeAreRefused() {
        for (msg in listOf(PeerMessage.Have(1), PeerMessage.Suggest(1), PeerMessage.AllowedFast(1))) {
            assertFailsWith<MalformedMessageException> { PeerMessage.decode(body(msg).also { it[1] = -1 }) }
        }
        for (msg in listOf(PeerMessage.Request(1, 2, 3), PeerMessage.Cancel(1, 2, 3), PeerMessage.RejectRequest(1, 2, 3))) {
            for (field in listOf(1, 5, 9)) {
                assertFailsWith<MalformedMessageException> { PeerMessage.decode(body(msg).also { it[field] = -128 }) }
            }
        }
        assertFailsWith<IllegalArgumentException> { PeerMessage.Have(-1).encode() }
        assertFailsWith<IllegalArgumentException> { PeerMessage.Piece(0, -1, ByteArray(1)).encode() }
    }

    @Test
    fun encodersRefuseWhatDoesNotFitTheWire() {
        for (id in listOf(-1, 256, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { PeerMessage.Extended(id, ByteArray(0)) }
        }
        for (port in listOf(-1, 65536)) assertFailsWith<IllegalArgumentException> { PeerMessage.Port(port) }
        assertEquals(65535, (PeerMessage.decode(body(PeerMessage.Port(65535))) as PeerMessage.Port).port)
        for (width in listOf(0, 20, 31, 33)) {
            val bad = ByteArray(width)
            assertFailsWith<IllegalArgumentException> { PeerMessage.HashRequest(bad, 0, 0, 2, 0) }
            assertFailsWith<IllegalArgumentException> { PeerMessage.HashReject(bad, 0, 0, 2, 0) }
            assertFailsWith<IllegalArgumentException> { PeerMessage.Hashes(bad, 0, 0, 1, 0, listOf(hash)) }
            assertFailsWith<IllegalArgumentException> { PeerMessage.Hashes(root, 0, 0, 1, 0, listOf(bad)) }
        }
    }

    @Test
    fun aHashReplyMustCarryExactlyWhatItsHeaderPromises() {
        fun decode(length: Int, proofLayers: Int, hashes: Int) =
            PeerMessage.decode(body(PeerMessage.Hashes(root, 0, 0, length, proofLayers, List(hashes) { hash })))
        // 4 hashes fold two layers on their own, so 3 proof layers add 2 uncles
        assertEquals(6, (decode(4, 3, 6) as PeerMessage.Hashes).hashes.size)
        for (count in listOf(0, 4, 5, 7)) assertFailsWith<MalformedMessageException> { decode(4, 3, count) }
        assertFailsWith<MalformedMessageException> { decode(0, 0, 0) }
        assertFailsWith<MalformedMessageException> { decode(-1, 0, 1) }
        assertFailsWith<MalformedMessageException> { decode(1, -1, 1) }
        assertFailsWith<MalformedMessageException> { decode(2, Int.MAX_VALUE, 2) }
        assertFailsWith<MalformedMessageException> { decode(Int.MAX_VALUE, 0, 1) }
    }

    // --- framing (#11) --------------------------------------------------------

    private fun prefix(length: Long) = ByteArray(4) { (length ushr (24 - 8 * it)).toByte() }

    @Test
    fun framingRefusesLengthsAboveTheLimit() {
        val lengths = listOf(
            PeerMessage.DEFAULT_MAX_MESSAGE_LENGTH + 1L,
            Int.MAX_VALUE - 3L, Int.MAX_VALUE - 1L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE + 1L, 0xffffffffL,
        )
        for (length in lengths) {
            val e = assertFailsWith<BadFrameLengthException> { PeerMessage.tryReadMessage(prefix(length) + ByteArray(8)) }
            assertEquals(length, e.declaredLength)
        }
        assertNull(PeerMessage.tryReadMessage(prefix(PeerMessage.DEFAULT_MAX_MESSAGE_LENGTH.toLong())))
        // a caller that raises the limit all the way still gets "not complete yet"
        assertNull(PeerMessage.tryReadMessage(prefix(Int.MAX_VALUE.toLong()) + ByteArray(8), 0, Int.MAX_VALUE))
        assertFailsWith<BadFrameLengthException> { PeerMessage.tryReadMessage(PeerMessage.Have(1).encode(), 0, 4) }
        assertNotNull(PeerMessage.tryReadMessage(PeerMessage.Have(1).encode(), 0, 5))
    }

    @Test
    fun framingChecksItsOffset() {
        val wire = PeerMessage.Unchoke.encode()
        assertNull(PeerMessage.tryReadMessage(wire, wire.size))
        for (offset in listOf(-1, wire.size + 1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { PeerMessage.tryReadMessage(wire, offset) }
        }
    }

    // --- hash requests (#10) --------------------------------------------------

    private val extremes = listOf(Int.MIN_VALUE, -1, 0, 8192, 8193, Int.MAX_VALUE)

    /** 16384 blocks, 4 blocks to a piece, every leaf known. */
    private val tree = MerkleTree.fromLeaves(List(16384) { Sha256Hash.of(ByteArray(32) { 1 }) }, blocksPerPiece = 4)

    @Test
    fun hashRequestExtremesNeverThrow() {
        for (base in extremes) for (index in extremes) for (count in extremes) for (proof in extremes) {
            val answer = tree.getHashes(base, index, count, proof)
            val valid = base == 0 && index in listOf(0, 8192) && count == 8192 && proof == 0
            assertEquals(valid, answer != null, "base=$base index=$index count=$count proof=$proof")
        }
    }

    @Test
    fun hashRequestRangesCannotWrap() {
        for ((index, count) in listOf(
            Int.MAX_VALUE to 1, Int.MAX_VALUE to 8192, Int.MAX_VALUE - 8191 to 8192,
            1 to Int.MAX_VALUE, 16384 to 1, 8193 to 8192,
        )) assertNull(tree.getHashes(0, index, count, 0), "index=$index count=$count")
        assertNotNull(tree.getHashes(0, 16382, 2, 0))
        assertNull(tree.getHashes(0, 16383, 1, 0), "BEP 52 wants at least two")
    }

    @Test
    fun theProofStopsBelowTheRoot() {
        // 16384 leaves make 14 layers below the root
        for (base in 0..13) {
            val atRoot = 14 - base
            assertNull(tree.getHashes(base, 0, 2.coerceAtMost(16384 shr base), atRoot), "base=$base")
            val answer = assertNotNull(tree.getHashes(base, 0, 2, atRoot - 1), "base=$base")
            assertEquals(2 + HashRequestRules.proofHashCount(2, atRoot - 1), answer.size)
            assertTrue(Merkle.verifyProof(tree.root(), answer.take(2), 0, answer.drop(2), Sha256Hash.ZERO))
        }
        assertNull(tree.getHashes(14, 0, 1, 0), "the root itself is not a layer to ask for")
    }

    // --- handshake (#12) ------------------------------------------------------

    private val sha1 = Sha1Hash.ZERO
    private val peer = PeerId.of(ByteArray(20))

    @Test
    fun aHandshakeOnlyExistsWithTheRightWidths() {
        for (width in listOf(0, 2, 7, 9)) {
            assertFailsWith<IllegalArgumentException> { Handshake.of(sha1, peer, ByteArray(width)) }
        }
    }

    @Test
    fun aHandshakeDoesNotShareItsReservedBytes() {
        val mine = Handshake.defaultReserved()
        val hs = Handshake.of(sha1, peer, mine)
        val set = hashSetOf(hs)
        mine.fill(0)
        hs.reserved.fill(0)
        assertTrue(hs.supportsDht && hs.supportsFast && hs.supportsExtended)
        assertTrue(hs in set)
        assertContentEquals(Handshake.defaultReserved(), hs.reserved)

        val wire = hs.encode()
        val decoded = assertNotNull(Handshake.decode(wire))
        wire.fill(0)
        assertEquals(hs, decoded)
    }
}
