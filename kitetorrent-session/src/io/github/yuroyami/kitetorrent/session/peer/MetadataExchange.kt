// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.peer

import io.github.yuroyami.kitetorrent.Digest
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.MetadataTransfer
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.protocol.PeerMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fetch a torrent's metadata (the `info` dict) from a peer over BEP-9 (`ut_metadata`),
 * negotiated via the BEP-10 extension handshake. This is how a download starts from a
 * magnet link, where we have only the info-hash. Port of libtorrent's `ut_metadata`
 * plugin driving `metadata_transfer`.
 *
 * The owning [pc] must already have completed the BitTorrent handshake with the
 * extension bit set, and must have been created with `numPieces = 0`, because we do not
 * know the piece count until the metadata arrives. `PeerConnection` tolerates an
 * unknown-size bitfield in that mode.
 */
internal class MetadataExchange(
    private val pc: PeerConnection,
    /**
     * The info-hash the received metadata must verify against. A 20-byte digest is treated as a
     * BEP-3 v1 (SHA-1) hash; a 32-byte digest as a BEP-52 v2 (SHA-256) hash. For a hybrid magnet
     * pass whichever hash the magnet carried. Verification dispatches by width
     * ([MetadataTransfer.verify]), so a v2-only (btmh) magnet verifies via SHA-256.
     */
    private val infoHash: Digest,
    /** What we call ourselves. An anonymous client says nothing. */
    private val clientVersion: String = ExtensionHandshake.CLIENT_VERSION,
) {
    /**
     * Run the exchange and return the raw, verified `info`-dict bytes (whose SHA-1, or SHA-256
     * for a v2 hash, equals [infoHash]), or null if the peer can't/won't provide them within
     * [timeoutMillis].
     */
    suspend fun fetch(timeoutMillis: Long = 30_000): ByteArray? = coroutineScope {
        if (!pc.supportsExtended) return@coroutineScope null
        val result = CompletableDeferred<ByteArray?>()
        var transfer: MetadataTransfer? = null

        // 1. send our extension handshake (we advertise ut_metadata = id 1).
        pc.sendExtended(ExtensionHandshake.HANDSHAKE_ID, ExtensionHandshake.build(clientVersion = clientVersion, supportUtPex = false))

        // 2. drive the peer's messages; we only care about `extended` ones.
        val loop = launch {
            try {
                pc.receiveLoop { msg ->
                    if (msg !is PeerMessage.Extended) return@receiveLoop
                    when (msg.extId) {
                        ExtensionHandshake.HANDSHAKE_ID -> {
                            if (transfer != null) return@receiveLoop // a second one would ask for everything again
                            // parse() drops a size that is missing, zero or above the cap
                            // (libtorrent's `m_metadata_size` check), so what is
                            // collected below can never be larger than MAX_METADATA_SIZE.
                            val hs = ExtensionHandshake.parse(msg.payload, MAX_METADATA_SIZE)
                            val size = hs?.metadataSize
                            val metadataId = hs?.utMetadataId
                            if (metadataId != null && size != null) {
                                val t = MetadataTransfer(size.toInt(), MAX_METADATA_SIZE)
                                transfer = t
                                for (piece in t.missingPieces()) {
                                    pc.sendExtended(metadataId, UtMetadata.encodeRequest(piece))
                                }
                            } else {
                                result.complete(null) // peer has no metadata to give (or an absurd size)
                            }
                        }
                        ExtensionHandshake.UT_METADATA_ID -> {
                            // a ut_metadata message addressed to us (we advertised id 1)
                            val m = UtMetadata.parse(msg.payload) ?: return@receiveLoop
                            val t = transfer ?: return@receiveLoop
                            if (m.type == UtMetadata.Kind.REJECT) {
                                result.complete(null) // somebody else has to be asked
                                return@receiveLoop
                            }
                            t.addMessage(m)
                            if (t.isComplete) result.complete(t.assembled().takeIf { t.verify(infoHash) })
                        }
                    }
                }
            } catch (_: Throwable) {
                // peer disconnected / protocol error
            }
            if (!result.isCompleted) result.complete(null)
        }

        val out = withTimeoutOrNull(timeoutMillis) { result.await() }
        loop.cancel()
        out
    }

    companion object {
        /** Sanity cap on advertised metadata size (libtorrent's default is similar). */
        const val MAX_METADATA_SIZE: Int = UtMetadata.MAX_METADATA_SIZE
    }
}
