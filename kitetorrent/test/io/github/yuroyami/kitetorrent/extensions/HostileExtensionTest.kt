package io.github.yuroyami.kitetorrent.extensions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The BEP 9, 10 and 11 codecs against values that no honest peer sends (#13). */
class HostileExtensionTest {

    private fun handshake(body: String) = ExtensionHandshake.parse(body.encodeToByteArray())

    @Test
    fun onlyIdsFromOneTo255AreUsable() {
        for (id in listOf(-1L, 0L, 256L, 257L, 1L shl 32, Long.MAX_VALUE)) {
            val hs = assertNotNull(handshake("d1:md11:ut_metadatai${id}e6:ut_pexi3eee"))
            assertNull(hs.utMetadataId, "id $id")
            assertTrue(!hs.supportsMetadata)
            assertEquals(3, hs.utPexId)
        }
        for (id in listOf(1, 255)) assertEquals(id, handshake("d1:md11:ut_metadatai${id}eee")?.utMetadataId)
    }

    @Test
    fun anIdGivenToTwoExtensionsIsUsableForNeither() {
        val hs = assertNotNull(handshake("d1:md6:lt_fooi4e11:ut_metadatai4e6:ut_pexi5eee"))
        assertNull(hs.utMetadataId)
        assertEquals(5, hs.utPexId)
    }

    @Test
    fun metadataSizesOutsideTheLimitAreDropped() {
        val max = UtMetadata.MAX_METADATA_SIZE.toLong()
        for (size in listOf(Long.MAX_VALUE, Int.MAX_VALUE.toLong(), max + 1, 0L, -1L)) {
            assertNull(assertNotNull(handshake("d1:mde13:metadata_sizei${size}ee")).metadataSize, "size $size")
        }
        assertEquals(max, handshake("d1:mde13:metadata_sizei${max}ee")?.metadataSize)
        assertEquals(1, ExtensionHandshake.parse("d13:metadata_sizei1ee".encodeToByteArray(), 1)?.metadataSize)
        assertNull(ExtensionHandshake.parse("d13:metadata_sizei2ee".encodeToByteArray(), 1)?.metadataSize)
    }

    @Test
    fun theRequestQueueIsAPositiveNumberOrAbsent() {
        fun queue(value: String) = assertNotNull(handshake("d1:mde4:reqq${value}e")).requestQueue
        assertEquals(250, queue("i250e"))
        assertEquals(Int.MAX_VALUE, queue("i${Long.MAX_VALUE}e"))
        for (bad in listOf("i0e", "i-5e", "2:10", "le")) assertNull(queue(bad), bad)
        assertEquals(7, ExtensionHandshake.parse(ExtensionHandshake.build(requestQueue = 7))?.requestQueue)
        assertNull(ExtensionHandshake.parse(ExtensionHandshake.build())?.requestQueue)
    }

    @Test
    fun theHandshakeBuilderChecksItsArguments() {
        for (port in listOf(-1, 65536)) {
            assertFailsWith<IllegalArgumentException> { ExtensionHandshake.build(listenPort = port) }
        }
        for (port in listOf(0, 65535)) ExtensionHandshake.build(listenPort = port)
        for (size in listOf(-1L, 0L)) {
            assertFailsWith<IllegalArgumentException> { ExtensionHandshake.build(metadataSize = size) }
        }
    }

    @Test
    fun transfersCheckTheirSizeBeforeAllocating() {
        val max = UtMetadata.MAX_METADATA_SIZE
        assertEquals(512, MetadataTransfer(max).pieceCount)
        for (size in listOf(Int.MIN_VALUE, -1, 0, max + 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { MetadataTransfer(size) }
        }
        assertEquals(513, MetadataTransfer(max + 1, maxSize = max + 1).pieceCount)
    }

    /** The size is only a claim of the peer. 2,000 buffers of 8 MiB would fit into no heap. */
    @Test
    fun aTransferTakesNoMemoryForWhatHasNotArrived() {
        val transfers = List(2_000) { MetadataTransfer(UtMetadata.MAX_METADATA_SIZE) }
        assertTrue(transfers.all { it.addPiece(511, ByteArray(16)).not() && !it.isComplete })
    }

    @Test
    fun pieceGeometryCannotOverflow() {
        assertEquals(131072, UtMetadata.pieceCount(Int.MAX_VALUE))
        assertEquals(16383, UtMetadata.pieceLength(131071, Int.MAX_VALUE))
        for (piece in listOf(-1, 131072, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { UtMetadata.pieceLength(piece, Int.MAX_VALUE) }
        }
        val transfer = MetadataTransfer(20_000)
        // 262144 * 16384 is 2^32, which an Int product would turn into offset 0
        assertTrue(!transfer.addPiece(262144, ByteArray(UtMetadata.PIECE_SIZE)))
    }

    @Test
    fun metadataMessagesAreParsedInLong() {
        fun parse(body: String) = UtMetadata.parse(body.encodeToByteArray())
        val wrap = 1L shl 32
        assertNull(parse("d8:msg_typei${wrap}e5:piecei0ee"))
        assertNull(parse("d8:msg_typei0e5:piecei${wrap}ee"))
        assertNull(parse("d8:msg_typei0e5:piecei-1ee"))
        assertNull(parse("d8:msg_typei1e5:piecei0e10:total_sizei${Long.MAX_VALUE}eex"))
        assertNull(parse("d8:msg_typei1e5:piecei0e10:total_sizei-1eex"))
        assertNull(parse("d8:msg_typei1e5:piecei0e10:total_sizei20000ee" + "x".repeat(UtMetadata.PIECE_SIZE + 1)))
        assertEquals(Int.MAX_VALUE, parse("d8:msg_typei0e5:piecei${Int.MAX_VALUE}ee")?.piece)
        assertFailsWith<IllegalArgumentException> { UtMetadata.encodeRequest(-1) }
    }

    @Test
    fun pexPeersHaveARealAddressAndPort() {
        for (width in listOf(0, 5, 15, 17)) {
            assertFailsWith<IllegalArgumentException> { UtPex.PexPeer(ByteArray(width), 1) }
        }
        for (width in listOf(4, 16)) assertTrue(UtPex.PexPeer(ByteArray(width), 1).host.isNotEmpty())
        for (port in listOf(-1, 65536)) {
            assertFailsWith<IllegalArgumentException> { UtPex.PexPeer(ByteArray(4), port) }
            assertNull(UtPex.peerFromIpv4("1.2.3.4", port))
        }
        for (port in listOf(0, 65535)) assertEquals(port, UtPex.peerFromIpv4("1.2.3.4", port)?.port)
        for (flags in listOf(-1, 256)) {
            assertFailsWith<IllegalArgumentException> { UtPex.PexPeer(ByteArray(4), 1, flags) }
        }
    }

    @Test
    fun aNegativePexCapIsRefused() {
        assertFailsWith<IllegalArgumentException> { UtPex.encode(emptyList(), maxAdded = -1) }
        assertFailsWith<IllegalArgumentException> { UtPex.Builder(maxAdded = -1) }
        UtPex.encode(emptyList(), maxAdded = 0)
    }
}
