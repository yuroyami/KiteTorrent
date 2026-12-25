// Derived from libtorrent 2.0.12: include/libtorrent/bt_peer_connection.hpp, include/libtorrent/io.hpp,
//   src/bt_peer_connection.cpp
// Copyright (c) 2004, 2006-2022, Arvid Norberg
// Copyright (c) 2007, Un Shyam
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2016-2020, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016-2018, Pavel Pimenov
// Copyright (c) 2016-2020, Steven Siloti
// Copyright (c) 2017, Antoine Dahan
// Copyright (c) 2018, Greg Hazel
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.protocol

import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder
import io.github.yuroyami.kitetorrent.torrent.Merkle

/**
 * One message of the BitTorrent peer wire protocol. This is the pure-Kotlin port of the
 * `write_*` senders and `on_*` parsers in `bt_peer_connection.cpp`, plus the message
 * id enum `bt_peer_connection::message_type` (include/libtorrent/bt_peer_connection.hpp).
 *
 * Every non-keepalive message on the wire is length-prefixed:
 *
 * ```
 * <4-byte big-endian length N><1-byte message id><N-1 bytes payload>
 * ```
 *
 * A keep-alive is the degenerate case `N == 0`: just four zero bytes, no id, no body
 * (`write_keepalive()` sends `{0,0,0,0}`).
 *
 * The message set spans three specs:
 *  - [BEP-3](https://www.bittorrent.org/beps/bep_0003.html): choke, unchoke,
 *    interested, not-interested, have, bitfield, request, piece, cancel.
 *  - [BEP-5](https://www.bittorrent.org/beps/bep_0005.html): the DHT `port` message.
 *  - [BEP-6](https://www.bittorrent.org/beps/bep_0006.html) Fast extension: suggest,
 *    have-all, have-none, reject-request, allowed-fast.
 *  - [BEP-10](https://www.bittorrent.org/beps/bep_0010.html): the extension-protocol
 *    `extended` carrier message.
 *
 * [encode] returns the full frame including the 4-byte length prefix, ready to write
 * to a socket. Decoding is split: [PeerMessage.decode] parses ONE already-deframed
 * body (id byte + payload, the length prefix already stripped), while
 * [PeerMessage.tryReadMessage] does length-prefixed stream framing.
 *
 * Indices, offsets and lengths are unsigned on the wire. A value above [Int.MAX_VALUE]
 * cannot name anything in a torrent, so decoding refuses it, and encoding refuses a
 * negative one. The BEP-52 hash messages are the exception: they keep the raw bits so
 * that a request with nonsense in it can still be answered with a matching reject. Check
 * those with [HashRequestRules].
 *
 * ### Ownership
 * A message is on its way from or to the wire, so its arrays are not copied: whoever makes it does not
 * change them any more, and neither does whoever gets it.
 */
public sealed class PeerMessage {

    /** The full on-the-wire frame: 4-byte big-endian length prefix + id + payload. */
    public abstract fun encode(): ByteArray

    /**
     * The numeric message id, or -1 for [KeepAlive] (which has no id byte on the wire).
     * Matches `bt_peer_connection::message_type`.
     */
    public abstract val id: Int

    /** True for the messages that BEP 6 adds. A peer may only send them once both sides set the fast bit. */
    public val isFastExtension: Boolean get() = id in MessageId.SUGGEST..MessageId.ALLOWED_FAST

    /** Keep-alive: four zero bytes, length 0, no id, no payload. */
    public object KeepAlive : PeerMessage() {
        override val id: Int get() = -1
        override fun encode(): ByteArray = byteArrayOf(0, 0, 0, 0)
    }

    /** `choke` (id 0): sender will not honour the receiver's requests. */
    public object Choke : PeerMessage() {
        override val id: Int get() = MessageId.CHOKE
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `unchoke` (id 1): sender will now honour the receiver's requests. */
    public object Unchoke : PeerMessage() {
        override val id: Int get() = MessageId.UNCHOKE
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `interested` (id 2): sender wants to request pieces. */
    public object Interested : PeerMessage() {
        override val id: Int get() = MessageId.INTERESTED
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `not_interested` (id 3): sender no longer wants to request pieces. */
    public object NotInterested : PeerMessage() {
        override val id: Int get() = MessageId.NOT_INTERESTED
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `have` (id 4): the sender now has piece [piece]. */
    public data class Have(val piece: Int) : PeerMessage() {
        override val id: Int get() = MessageId.HAVE
        override fun encode(): ByteArray = encodeInts(id, piece)
    }

    /**
     * `bitfield` (id 5): the complete set of pieces the sender has. The payload is
     * the bitfield's raw bytes (MSB-first, exactly `Bitfield.data()`).
     */
    public data class Bitfield(val bitfield: io.github.yuroyami.kitetorrent.Bitfield) : PeerMessage() {
        override val id: Int get() = MessageId.BITFIELD
        override fun encode(): ByteArray {
            val payload = bitfield.data()
            val b = ByteArrayBuilder(5 + payload.size)
            ByteIo.writeUInt32BE(b, (1 + payload.size).toLong())
            b.append(id.toByte())
            b.append(payload)
            return b.toByteArray()
        }
    }

    /** `request` (id 6): ask for [length] bytes at [begin] within [piece]. */
    public data class Request(val piece: Int, val begin: Int, val length: Int) : PeerMessage() {
        override val id: Int get() = MessageId.REQUEST
        override fun encode(): ByteArray = encodeInts(id, piece, begin, length)
    }

    /**
     * `piece` (id 7): a block of data, [block] bytes at [begin] within [piece].
     * On the wire: `[len][7][int32 piece][int32 begin][raw block]`, len = `block.size + 9`.
     */
    public data class Piece(val piece: Int, val begin: Int, val block: ByteArray) : PeerMessage() {
        override val id: Int get() = MessageId.PIECE
        override fun encode(): ByteArray {
            val b = ByteArrayBuilder(13 + block.size)
            ByteIo.writeUInt32BE(b, (9 + block.size).toLong())
            b.append(id.toByte())
            requireUnsigned(piece)
            requireUnsigned(begin)
            ByteIo.writeUInt32BE(b, piece.toLong())
            ByteIo.writeUInt32BE(b, begin.toLong())
            b.append(block)
            return b.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Piece) return false
            return piece == other.piece && begin == other.begin && block.contentEquals(other.block)
        }

        override fun hashCode(): Int {
            var h = piece
            h = h * 31 + begin
            h = h * 31 + block.contentHashCode()
            return h
        }

        override fun toString(): String = "Piece(piece=$piece, begin=$begin, block.size=${block.size})"
    }

    /** `cancel` (id 8): cancel a previously sent [Request]. Same body as request. */
    public data class Cancel(val piece: Int, val begin: Int, val length: Int) : PeerMessage() {
        override val id: Int get() = MessageId.CANCEL
        override fun encode(): ByteArray = encodeInts(id, piece, begin, length)
    }

    /**
     * `port` (id 9, BEP-5): the sender's DHT UDP [port]. On the wire the port is a
     * 16-bit big-endian value (`write_dht_port` emits `{0,0,0,3, 9, hi, lo}`).
     */
    public data class Port(val port: Int) : PeerMessage() {
        init {
            require(port in 0..0xffff) { "port $port does not fit in 16 bits" }
        }

        override val id: Int get() = MessageId.DHT_PORT
        override fun encode(): ByteArray {
            val b = ByteArrayBuilder(7)
            ByteIo.writeUInt32BE(b, 3L) // 1 (id) + 2 (uint16 port)
            b.append(id.toByte())
            ByteIo.writeUInt16BE(b, port)
            return b.toByteArray()
        }
    }

    /** `suggest` (id 13, BEP-6): a hint that the receiver may want [piece]. */
    public data class Suggest(val piece: Int) : PeerMessage() {
        override val id: Int get() = MessageId.SUGGEST
        override fun encode(): ByteArray = encodeInts(id, piece)
    }

    /** `have_all` (id 14, BEP-6): the sender has every piece (a seed). */
    public object HaveAll : PeerMessage() {
        override val id: Int get() = MessageId.HAVE_ALL
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `have_none` (id 15, BEP-6): the sender has no pieces. */
    public object HaveNone : PeerMessage() {
        override val id: Int get() = MessageId.HAVE_NONE
        override fun encode(): ByteArray = encodeEmpty(id)
    }

    /** `reject_request` (id 16, BEP-6): refuse a [Request]. Same body as request. */
    public data class RejectRequest(val piece: Int, val begin: Int, val length: Int) : PeerMessage() {
        override val id: Int get() = MessageId.REJECT_REQUEST
        override fun encode(): ByteArray = encodeInts(id, piece, begin, length)
    }

    /** `allowed_fast` (id 17, BEP-6): the receiver may request [piece] even while choked. */
    public data class AllowedFast(val piece: Int) : PeerMessage() {
        override val id: Int get() = MessageId.ALLOWED_FAST
        override fun encode(): ByteArray = encodeInts(id, piece)
    }

    /**
     * `extended` (id 20, BEP-10): the extension-protocol carrier. [extId] is the
     * single-byte extended message id (0 = the extension handshake), followed by an
     * opaque (usually bencoded) [payload]. On the wire:
     * `[len][20][uint8 extId][payload]`, len = `payload.size + 2`.
     */
    public data class Extended(val extId: Int, val payload: ByteArray) : PeerMessage() {
        init {
            require(extId in 0..0xff) { "extended message id $extId does not fit in one byte" }
        }

        override val id: Int get() = MessageId.EXTENDED
        override fun encode(): ByteArray {
            val b = ByteArrayBuilder(6 + payload.size)
            ByteIo.writeUInt32BE(b, (2 + payload.size).toLong())
            b.append(id.toByte())
            b.append(extId.toByte())
            b.append(payload)
            return b.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Extended) return false
            return extId == other.extId && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = extId * 31 + payload.contentHashCode()

        override fun toString(): String = "Extended(extId=$extId, payload.size=${payload.size})"
    }

    /**
     * `hash_request` (id 21, BEP-52): ask the peer for a range of v2 Merkle-tree
     * hashes. The payload is a fixed 48-byte header:
     * `[pieces_root 32 bytes][int32 base][int32 index][int32 length][int32 proof_layers]`.
     * On the wire: `[len=49][21][header]`. Mirrors `write_hash_request` /
     * `on_hash_request` in `bt_peer_connection.cpp` (the C++ `hash_request` carries
     * `file`/`base`/`index`/`count`/`proof_layers`; the file is identified on the wire
     * by its `pieces_root`, and `count` is named [length] here).
     */
    public data class HashRequest(
        val piecesRoot: ByteArray,
        val baseLayer: Int,
        val index: Int,
        val length: Int,
        val proofLayers: Int,
    ) : PeerMessage() {
        init {
            requireRoot(piecesRoot)
        }

        override val id: Int get() = MessageId.HASH_REQUEST
        override fun encode(): ByteArray = encodeHashHeader(id, piecesRoot, baseLayer, index, length, proofLayers, null)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is HashRequest) return false
            return baseLayer == other.baseLayer && index == other.index &&
                length == other.length && proofLayers == other.proofLayers &&
                piecesRoot.contentEquals(other.piecesRoot)
        }

        override fun hashCode(): Int {
            var h = piecesRoot.contentHashCode()
            h = h * 31 + baseLayer
            h = h * 31 + index
            h = h * 31 + length
            h = h * 31 + proofLayers
            return h
        }

        override fun toString(): String =
            "HashRequest(piecesRoot.size=${piecesRoot.size}, baseLayer=$baseLayer, index=$index, length=$length, proofLayers=$proofLayers)"
    }

    /**
     * `hashes` (id 22, BEP-52): the response to a [HashRequest], carrying the requested
     * range of 32-byte SHA-256 Merkle hashes. The payload is the same 48-byte header as
     * [HashRequest] followed by N concatenated 32-byte [hashes]. On the wire:
     * `len=49+32*N`, `22`, the header, the hashes. Mirrors `write_hashes` / `on_hashes`.
     */
    public data class Hashes(
        val piecesRoot: ByteArray,
        val baseLayer: Int,
        val index: Int,
        val length: Int,
        val proofLayers: Int,
        val hashes: List<ByteArray>,
    ) : PeerMessage() {
        init {
            requireRoot(piecesRoot)
            require(hashes.all { it.size == Merkle.HASH_SIZE }) { "every merkle hash must be 32 bytes" }
        }

        override val id: Int get() = MessageId.HASHES
        override fun encode(): ByteArray = encodeHashHeader(id, piecesRoot, baseLayer, index, length, proofLayers, hashes)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Hashes) return false
            if (baseLayer != other.baseLayer || index != other.index ||
                length != other.length || proofLayers != other.proofLayers
            ) return false
            if (!piecesRoot.contentEquals(other.piecesRoot)) return false
            if (hashes.size != other.hashes.size) return false
            for (i in hashes.indices) if (!hashes[i].contentEquals(other.hashes[i])) return false
            return true
        }

        override fun hashCode(): Int {
            var h = piecesRoot.contentHashCode()
            h = h * 31 + baseLayer
            h = h * 31 + index
            h = h * 31 + length
            h = h * 31 + proofLayers
            for (hash in hashes) h = h * 31 + hash.contentHashCode()
            return h
        }

        override fun toString(): String =
            "Hashes(piecesRoot.size=${piecesRoot.size}, baseLayer=$baseLayer, index=$index, length=$length, proofLayers=$proofLayers, hashes.size=${hashes.size})"
    }

    /**
     * `hash_reject` (id 23, BEP-52): refuse a [HashRequest]. The payload is the identical
     * 48-byte header as [HashRequest], with no trailing hashes. On the wire:
     * `[len=49][23][header]`. Mirrors `write_hash_reject` / `on_hash_reject`.
     */
    public data class HashReject(
        val piecesRoot: ByteArray,
        val baseLayer: Int,
        val index: Int,
        val length: Int,
        val proofLayers: Int,
    ) : PeerMessage() {
        init {
            requireRoot(piecesRoot)
        }

        override val id: Int get() = MessageId.HASH_REJECT
        override fun encode(): ByteArray = encodeHashHeader(id, piecesRoot, baseLayer, index, length, proofLayers, null)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is HashReject) return false
            return baseLayer == other.baseLayer && index == other.index &&
                length == other.length && proofLayers == other.proofLayers &&
                piecesRoot.contentEquals(other.piecesRoot)
        }

        override fun hashCode(): Int {
            var h = piecesRoot.contentHashCode()
            h = h * 31 + baseLayer
            h = h * 31 + index
            h = h * 31 + length
            h = h * 31 + proofLayers
            return h
        }

        override fun toString(): String =
            "HashReject(piecesRoot.size=${piecesRoot.size}, baseLayer=$baseLayer, index=$index, length=$length, proofLayers=$proofLayers)"
    }

    /**
     * A frame whose message id is not one this codec recognises. libtorrent would
     * route this to a peer-plugin or drop the connection; we surface it so the caller
     * can decide. [id] is the raw id byte, [payload] is everything after it.
     */
    public data class Unknown(override val id: Int, val payload: ByteArray) : PeerMessage() {
        override fun encode(): ByteArray {
            val b = ByteArrayBuilder(5 + payload.size)
            ByteIo.writeUInt32BE(b, (1 + payload.size).toLong())
            b.append(id.toByte())
            b.append(payload)
            return b.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Unknown) return false
            return id == other.id && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = id * 31 + payload.contentHashCode()

        override fun toString(): String = "Unknown(id=$id, payload.size=${payload.size})"
    }

    public companion object {
        /**
         * The largest message body [tryReadMessage] accepts unless told otherwise. A block
         * needs 16 KiB and the largest hash reply 256 KiB, and 1 MiB of bitfield covers
         * eight million pieces, so no honest peer comes near it.
         */
        public const val DEFAULT_MAX_MESSAGE_LENGTH: Int = 1 shl 20

        private fun requireUnsigned(value: Int) =
            require(value >= 0) { "a peer message cannot carry the negative value $value" }

        private fun requireRoot(root: ByteArray) =
            require(root.size == Merkle.HASH_SIZE) { "pieces root must be 32 bytes, was ${root.size}" }

        /** Encode a body-less message: `[len=1][id]`. */
        private fun encodeEmpty(id: Int): ByteArray =
            byteArrayOf(0, 0, 0, 1, id.toByte())

        /** Encode `[len=1+4n][id][int32 BE args...]`: the `send_message` template shape. */
        private fun encodeInts(id: Int, vararg ints: Int): ByteArray {
            val len = 1 + ints.size * 4
            val out = ByteArray(4 + len)
            // 4-byte big-endian length prefix
            out[0] = ((len ushr 24) and 0xff).toByte()
            out[1] = ((len ushr 16) and 0xff).toByte()
            out[2] = ((len ushr 8) and 0xff).toByte()
            out[3] = (len and 0xff).toByte()
            out[4] = id.toByte()
            var p = 5
            for (v in ints) {
                requireUnsigned(v)
                out[p++] = ((v ushr 24) and 0xff).toByte()
                out[p++] = ((v ushr 16) and 0xff).toByte()
                out[p++] = ((v ushr 8) and 0xff).toByte()
                out[p++] = (v and 0xff).toByte()
            }
            return out
        }

        /** Byte width of the fixed v2 hash-message header that follows the id byte. */
        private const val HASH_HEADER_SIZE: Int = 32 + 4 + 4 + 4 + 4 // pieces_root + base + index + length + proof_layers

        /**
         * Encode a BEP-52 v2 hash message: `[len][id][pieces_root 32][int32 base]
         * [int32 index][int32 length][int32 proof_layers]( [hash 32]... )`. When
         * [hashes] is non-null its 32-byte entries are appended (the `hashes` message);
         * for `hash_request`/`hash_reject` pass null.
         * The message constructors have already checked every width.
         */
        private fun encodeHashHeader(
            id: Int,
            piecesRoot: ByteArray,
            baseLayer: Int,
            index: Int,
            length: Int,
            proofLayers: Int,
            hashes: List<ByteArray>?,
        ): ByteArray {
            val bodyLen = 1 + HASH_HEADER_SIZE + (hashes?.size ?: 0) * Merkle.HASH_SIZE
            val b = ByteArrayBuilder(4 + bodyLen)
            ByteIo.writeUInt32BE(b, bodyLen.toLong())
            b.append(id.toByte())
            b.append(piecesRoot)
            ByteIo.writeUInt32BE(b, baseLayer.toLong())
            ByteIo.writeUInt32BE(b, index.toLong())
            ByteIo.writeUInt32BE(b, length.toLong())
            ByteIo.writeUInt32BE(b, proofLayers.toLong())
            if (hashes != null) for (h in hashes) b.append(h)
            return b.toByteArray()
        }

        /**
         * Parse ONE already-deframed message body: the 4-byte length prefix has been
         * stripped, so [frame] is the id and then the payload (length >= 1 for a real message).
         * An empty [frame] is a keep-alive (the caller saw `length == 0`).
         *
         * Mirrors the per-type `on_*` parsers and the `dispatch_message` switch. An id this
         * codec does not know becomes [Unknown]. A known id whose body has the wrong width,
         * or a value that cannot be right, throws [MalformedMessageException]: libtorrent
         * disconnects such a peer, because nothing after it can be trusted either.
         */
        @Throws(MalformedMessageException::class)
        public fun decode(frame: ByteArray): PeerMessage {
            if (frame.isEmpty()) return KeepAlive
            val id = frame[0].toInt() and 0xff
            return when (id) {
                MessageId.CHOKE -> Choke.also { requireSize(id, frame, 1) }
                MessageId.UNCHOKE -> Unchoke.also { requireSize(id, frame, 1) }
                MessageId.INTERESTED -> Interested.also { requireSize(id, frame, 1) }
                MessageId.NOT_INTERESTED -> NotInterested.also { requireSize(id, frame, 1) }
                MessageId.HAVE_ALL -> HaveAll.also { requireSize(id, frame, 1) }
                MessageId.HAVE_NONE -> HaveNone.also { requireSize(id, frame, 1) }
                MessageId.HAVE -> {
                    requireSize(id, frame, 5)
                    Have(readIndex(id, frame, 1))
                }
                MessageId.SUGGEST -> {
                    requireSize(id, frame, 5)
                    Suggest(readIndex(id, frame, 1))
                }
                MessageId.ALLOWED_FAST -> {
                    requireSize(id, frame, 5)
                    AllowedFast(readIndex(id, frame, 1))
                }
                MessageId.BITFIELD -> {
                    val raw = frame.copyOfRange(1, frame.size)
                    if (raw.size > Int.MAX_VALUE / 8) throw MalformedMessageException(id, "bitfield is too long")
                    Bitfield(io.github.yuroyami.kitetorrent.Bitfield.fromBytes(raw, raw.size * 8))
                }
                MessageId.REQUEST -> {
                    requireSize(id, frame, 13)
                    Request(readIndex(id, frame, 1), readIndex(id, frame, 5), readIndex(id, frame, 9))
                }
                MessageId.CANCEL -> {
                    requireSize(id, frame, 13)
                    Cancel(readIndex(id, frame, 1), readIndex(id, frame, 5), readIndex(id, frame, 9))
                }
                MessageId.REJECT_REQUEST -> {
                    requireSize(id, frame, 13)
                    RejectRequest(readIndex(id, frame, 1), readIndex(id, frame, 5), readIndex(id, frame, 9))
                }
                MessageId.PIECE -> {
                    requireAtLeast(id, frame, 9)
                    Piece(readIndex(id, frame, 1), readIndex(id, frame, 5), frame.copyOfRange(9, frame.size))
                }
                MessageId.DHT_PORT -> {
                    requireSize(id, frame, 3)
                    Port(ByteIo.readUInt16BE(frame, 1))
                }
                MessageId.EXTENDED -> {
                    requireAtLeast(id, frame, 2)
                    Extended(frame[1].toInt() and 0xff, frame.copyOfRange(2, frame.size))
                }
                MessageId.HASH_REQUEST -> {
                    requireSize(id, frame, 1 + HASH_HEADER_SIZE)
                    HashRequest(
                        frame.copyOfRange(1, 33),
                        ByteIo.readUInt32BEAsInt(frame, 33),
                        ByteIo.readUInt32BEAsInt(frame, 37),
                        ByteIo.readUInt32BEAsInt(frame, 41),
                        ByteIo.readUInt32BEAsInt(frame, 45),
                    )
                }
                MessageId.HASHES -> decodeHashes(frame)
                MessageId.HASH_REJECT -> {
                    requireSize(id, frame, 1 + HASH_HEADER_SIZE)
                    HashReject(
                        frame.copyOfRange(1, 33),
                        ByteIo.readUInt32BEAsInt(frame, 33),
                        ByteIo.readUInt32BEAsInt(frame, 37),
                        ByteIo.readUInt32BEAsInt(frame, 41),
                        ByteIo.readUInt32BEAsInt(frame, 45),
                    )
                }
                else -> Unknown(id, frame.copyOfRange(1, frame.size))
            }
        }

        /**
         * A `hashes` body: the header, then exactly the hashes the header promises. The
         * count is checked before anything is copied, as libtorrent's `on_hashes` does.
         */
        private fun decodeHashes(frame: ByteArray): Hashes {
            val id = MessageId.HASHES
            requireAtLeast(id, frame, 1 + HASH_HEADER_SIZE)
            val baseLayer = ByteIo.readUInt32BEAsInt(frame, 33)
            val index = ByteIo.readUInt32BEAsInt(frame, 37)
            val length = ByteIo.readUInt32BEAsInt(frame, 41)
            val proofLayers = ByteIo.readUInt32BEAsInt(frame, 45)
            if (!HashRequestRules.isWellFormed(baseLayer, index, length, proofLayers)) {
                throw MalformedMessageException(id, "header is out of range")
            }
            val count = length.toLong() + HashRequestRules.proofHashCount(length, proofLayers)
            if (frame.size.toLong() != 1 + HASH_HEADER_SIZE + count * Merkle.HASH_SIZE) {
                throw MalformedMessageException(id, "header promises $count hashes, body is ${frame.size} bytes")
            }
            val hashes = ArrayList<ByteArray>(count.toInt())
            for (p in 1 + HASH_HEADER_SIZE until frame.size step Merkle.HASH_SIZE) {
                hashes.add(frame.copyOfRange(p, p + Merkle.HASH_SIZE))
            }
            return Hashes(frame.copyOfRange(1, 33), baseLayer, index, length, proofLayers, hashes)
        }

        private fun requireSize(id: Int, frame: ByteArray, size: Int) {
            if (frame.size != size) {
                throw MalformedMessageException(id, "body is ${frame.size} bytes, must be $size")
            }
        }

        private fun requireAtLeast(id: Int, frame: ByteArray, size: Int) {
            if (frame.size < size) {
                throw MalformedMessageException(id, "body is ${frame.size} bytes, must be at least $size")
            }
        }

        /** Read a piece index, an offset or a length. */
        private fun readIndex(id: Int, frame: ByteArray, off: Int): Int {
            val value = ByteIo.readUInt32BE(frame, off)
            if (value > Int.MAX_VALUE) throw MalformedMessageException(id, "value $value is out of range")
            return value.toInt()
        }

        /**
         * Stream-framing read. Treats `buffer[offset until buffer.size]` as a byte
         * stream and tries to pull exactly one length-prefixed message off the front.
         *
         * Returns the decoded message paired with the total number of bytes consumed
         * (the 4 length bytes + the body), or null if fewer than a whole message is
         * available yet, in which case the caller keeps buffering and retries. This is the codec
         * half of libtorrent's `m_recv_buffer` packet machinery: read a 4-byte length,
         * then wait for that many body bytes before dispatching.
         *
         * A declared length of 0 is a keep-alive consuming 4 bytes. A declared length above
         * [maxMessageLength] throws at once, so a caller never buffers towards a size that
         * the peer made up.
         *
         * @throws PeerWireException if the peer broke the protocol; disconnect it.
         * @throws IllegalArgumentException if [offset] is outside [buffer].
         */
        @Throws(PeerWireException::class)
        public fun tryReadMessage(
            buffer: ByteArray,
            offset: Int = 0,
            maxMessageLength: Int = DEFAULT_MAX_MESSAGE_LENGTH,
        ): Pair<PeerMessage, Int>? {
            require(offset in 0..buffer.size) { "offset $offset is outside a buffer of ${buffer.size} bytes" }
            require(maxMessageLength >= 0) { "maxMessageLength must not be negative, was $maxMessageLength" }
            val available = buffer.size - offset
            if (available < 4) return null
            val len = ByteIo.readUInt32BE(buffer, offset) // unsigned, as Long
            if (len == 0L) return KeepAlive to 4
            if (len > maxMessageLength) throw BadFrameLengthException(len, maxMessageLength)
            val total = 4 + len
            if (available < total) return null // body not fully buffered yet
            // total is now at most the buffer size, so it fits an Int
            val body = buffer.copyOfRange(offset + 4, offset + total.toInt())
            return decode(body) to total.toInt()
        }
    }
}

/**
 * A peer broke the wire protocol. Its stream cannot be trusted any more, so the only
 * answer is to close the connection.
 */
public open class PeerWireException(message: String) : KiteTorrentException(message)

/** A peer announced a message longer than the receiver accepts. */
public class BadFrameLengthException(
    /** The announced body length, 0 to 2^32-1. */
    public val declaredLength: Long,
    /** The limit it exceeds. */
    public val maxLength: Int,
) : PeerWireException("peer announced a message of $declaredLength bytes, the limit is $maxLength")

/** A message with a known id whose body does not have the shape that id requires. */
public class MalformedMessageException(
    /** The id byte of the message. */
    public val messageId: Int,
    reason: String,
) : PeerWireException("malformed peer message $messageId: $reason")

/**
 * The numeric BitTorrent peer-message ids. This is a faithful copy of the
 * `bt_peer_connection::message_type` enum (include/libtorrent/bt_peer_connection.hpp).
 */
public object MessageId {
    public const val CHOKE: Int = 0
    public const val UNCHOKE: Int = 1
    public const val INTERESTED: Int = 2
    public const val NOT_INTERESTED: Int = 3
    public const val HAVE: Int = 4
    public const val BITFIELD: Int = 5
    public const val REQUEST: Int = 6
    public const val PIECE: Int = 7
    public const val CANCEL: Int = 8

    /** DHT extension (BEP-5). */
    public const val DHT_PORT: Int = 9

    // Fast extension (BEP-6).
    public const val SUGGEST: Int = 13
    public const val HAVE_ALL: Int = 14
    public const val HAVE_NONE: Int = 15
    public const val REJECT_REQUEST: Int = 16
    public const val ALLOWED_FAST: Int = 17

    /** Extension protocol (BEP-10). */
    public const val EXTENDED: Int = 20

    // BitTorrent v2 hash messages (BEP-52). See HashRequestRules for their limits.
    public const val HASH_REQUEST: Int = 21
    public const val HASHES: Int = 22
    public const val HASH_REJECT: Int = 23
}

/**
 * Big-endian integer read/write helpers over [ByteArray] / [ByteArrayBuilder].
 * libtorrent does this with `aux::write_uint32`/`aux::read_int32` (aux_/io.hpp); on
 * Kotlin/common we have no pointer arithmetic, so these operate on explicit offsets.
 */
internal object ByteIo {
    /** Append a 32-bit big-endian value (low 32 bits of [value]) to [b]. */
    fun writeUInt32BE(b: ByteArrayBuilder, value: Long) {
        b.append(((value ushr 24) and 0xff).toByte())
        b.append(((value ushr 16) and 0xff).toByte())
        b.append(((value ushr 8) and 0xff).toByte())
        b.append((value and 0xff).toByte())
    }

    /** Append a 16-bit big-endian value (low 16 bits of [value]) to [b]. */
    fun writeUInt16BE(b: ByteArrayBuilder, value: Int) {
        b.append(((value ushr 8) and 0xff).toByte())
        b.append((value and 0xff).toByte())
    }

    /** Read a 32-bit big-endian value at [off] as an unsigned [Long] (0..2^32-1). */
    fun readUInt32BE(buf: ByteArray, off: Int): Long {
        return ((buf[off].toLong() and 0xff) shl 24) or
            ((buf[off + 1].toLong() and 0xff) shl 16) or
            ((buf[off + 2].toLong() and 0xff) shl 8) or
            (buf[off + 3].toLong() and 0xff)
    }

    /**
     * Read a 32-bit big-endian value at [off] as a signed [Int]. That is the natural Kotlin
     * type for piece indices, offsets and lengths (matches `aux::read_int32`).
     */
    fun readUInt32BEAsInt(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xff) shl 24) or
            ((buf[off + 1].toInt() and 0xff) shl 16) or
            ((buf[off + 2].toInt() and 0xff) shl 8) or
            (buf[off + 3].toInt() and 0xff)
    }

    /** Read a 16-bit big-endian value at [off] as an unsigned [Int] (0..65535). */
    fun readUInt16BE(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xff) shl 8) or (buf[off + 1].toInt() and 0xff)
    }
}
