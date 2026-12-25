// Derived from libtorrent 2.0.12: include/libtorrent/kademlia/item.hpp, include/libtorrent/kademlia/types.hpp,
//   src/kademlia/item.cpp
// Copyright (c) 2013-2020, Arvid Norberg
// Copyright (c) 2013-2019, Steven Siloti
// Copyright (c) 2016-2017, Alden Torres
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.dht

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.bencode.Bencode
import io.github.yuroyami.kitetorrent.bencode.Entry
import io.github.yuroyami.kitetorrent.crypto.Ed25519
import io.github.yuroyami.kitetorrent.crypto.Sha1
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder

/**
 * The fixed-size ed25519 / sequence-number value types used by BEP-44 mutable DHT
 * items. This is the port of libtorrent's `dht::public_key`, `dht::secret_key`,
 * `dht::signature` and `dht::sequence_number` (include/libtorrent/kademlia/types.hpp).
 *
 * libtorrent fixes these widths as `std::array<char, len>`; here they're plain
 * [ByteArray]s validated against [PUBLIC_KEY_LEN] / [SECRET_KEY_LEN] /
 * [SIGNATURE_LEN]. The `sequence_number` is a 64-bit value, so a Kotlin [Long].
 */
@InternalKiteTorrentApi
public object DhtKeySizes {
    /** ed25519 public key length, from `public_key::len`. */
    public const val PUBLIC_KEY_LEN: Int = 32

    /** ed25519 secret (private) key length, from `secret_key::len`. */
    public const val SECRET_KEY_LEN: Int = 64

    /** ed25519 signature length, from `signature::len`. */
    public const val SIGNATURE_LEN: Int = 64

    /**
     * Maximum salt length the DHT will accept for a mutable put. libtorrent rejects a
     * `salt` longer than this in `node::incoming_request` ("salt too big", 207).
     */
    public const val MAX_SALT_LEN: Int = 64

    /**
     * Maximum size of the bencoded `v` value libtorrent will store/sign for a DHT
     * item. `node::incoming_request` rejects a `v` larger than this ("message too
     * big", 205). The `assign` path asserts the bencoding fits in 1000 bytes.
     */
    public const val MAX_VALUE_LEN: Int = 1000
}

/**
 * Builds the canonical byte buffer that gets signed/verified for a BEP-44 mutable
 * item. This is a direct port of the anonymous `canonical_string()` in
 * src/kademlia/item.cpp.
 *
 * The layout is, with the salt omitted entirely when empty:
 *
 *     4:salt<len>:<salt>3:seqi<seq>e1:v<bencoded-value>
 *
 * Note that `<bencoded-value>` is spliced in verbatim: it must already be valid
 * bencoding (libtorrent asserts this). So for a string value "Hello World!" the
 * tail is `1:v12:Hello World!`, and the whole thing for seq=1 with no salt is
 * `3:seqi1e1:v12:Hello World!`, which is the example in the BEP-44 spec.
 *
 * libtorrent assembles this with `snprintf` into a fixed 1200-byte stack buffer; we
 * build it allocation-checked into a [ByteArrayBuilder]. The bytes produced are
 * identical, and that is what matters: they are the ed25519 message.
 */
internal fun canonicalString(value: ByteArray, seq: Long, salt: ByteArray): ByteArray {
    // Pre-size: salt framing (~ "4:saltNN:" + salt) + seq framing + "1:v" + value.
    val out = ByteArrayBuilder(value.size + salt.size + 48)
    if (salt.isNotEmpty()) {
        // "4:salt" then "<len>:" then the raw salt bytes
        out.appendAscii("4:salt")
        out.appendAscii(salt.size.toString())
        out.append(':'.code.toByte())
        out.append(salt)
    }
    out.appendAscii("3:seqi")
    out.appendAscii(seq.toString())
    out.appendAscii("e1:v")
    out.append(value)
    return out.toByteArray()
}

/**
 * Free functions mirroring the file-scope helpers in src/kademlia/item.cpp:
 * `item_target_id`, `sign_mutable_item`, `verify_mutable_item`.
 */
public object DhtItems {

    /**
     * Target hash for an **immutable** item, from `sha1_hash item_target_id(span<char
     * const> v)` in item.cpp. The argument is the *already bencoded* value; the
     * target is simply its SHA-1.
     */
    public fun immutableTargetId(bencodedValue: ByteArray): Sha1Hash =
        Sha1Hash.of(Sha1.hash(bencodedValue))

    /**
     * Target hash for a **mutable** item, from `sha1_hash item_target_id(span<char
     * const> salt, public_key const& pk)` in item.cpp:
     * `sha1(public_key || salt)` (salt omitted when empty).
     */
    public fun mutableTargetId(publicKey: ByteArray, salt: ByteArray = EMPTY): Sha1Hash {
        require(publicKey.size == DhtKeySizes.PUBLIC_KEY_LEN) {
            "public key must be ${DhtKeySizes.PUBLIC_KEY_LEN} bytes, was ${publicKey.size}"
        }
        val h = Sha1()
        h.update(publicKey)
        if (salt.isNotEmpty()) h.update(salt)
        return Sha1Hash.of(h.digest())
    }

    /**
     * Produce an ed25519 signature over the canonical BEP-44 buffer. This is the port of
     * `signature sign_mutable_item(...)`. [bencodedValue] must be valid bencoding.
     */
    public fun signMutableItem(
        bencodedValue: ByteArray,
        salt: ByteArray,
        seq: Long,
        publicKey: ByteArray,
        secretKey: ByteArray,
    ): ByteArray {
        val msg = canonicalString(bencodedValue, seq, salt)
        return Ed25519.sign(msg, publicKey, secretKey)
    }

    /**
     * Verify an ed25519 signature over the canonical BEP-44 buffer. This is the port
     * of `bool verify_mutable_item(...)`.
     */
    public fun verifyMutableItem(
        bencodedValue: ByteArray,
        salt: ByteArray,
        seq: Long,
        publicKey: ByteArray,
        signature: ByteArray,
    ): Boolean {
        val msg = canonicalString(bencodedValue, seq, salt)
        return Ed25519.verify(signature, msg, publicKey)
    }

    internal val EMPTY = ByteArray(0)
}

/**
 * A DHT data item, the port of `class dht::item` (item.cpp, item.hpp). An item is
 * either **immutable** (target = SHA-1 of the bencoded value, BEP-44 §"Immutable
 * items") or **mutable** (target = SHA-1(public key + salt), signed by an ed25519
 * key, BEP-44 §"Mutable items").
 *
 * An item never changes, so what is signed is what is shown. It keeps the canonical bencoding, which is
 * what feeds the target hash and the signature, and makes everything else out of that. All arrays and
 * entries go in and out as copies. Use [ImmutableItem] / [MutableItem] rather than constructing this
 * directly.
 */
public sealed class DhtItem {
    /** Not a copy, so do not change it. */
    internal abstract val encoded: ByteArray

    /** The item's value. It is made anew each time, and to change it does not change the item. */
    public val value: Entry get() = Entry.from(Bdecode.decodeExact(encoded, BdecodeLimits(maxTokens = Int.MAX_VALUE, maxDepth = Int.MAX_VALUE)).node)

    /** The exact bencoding of [value]: the bytes that travel as `a["v"]`. This is a copy. */
    public val bencodedValue: ByteArray get() = encoded.copyOf()

    /** True for a BEP-44 mutable (signed) item. */
    public abstract val isMutable: Boolean

    /** The DHT key this item is stored under. */
    public abstract val target: Sha1Hash
}

/**
 * An immutable BEP-44 item, `item(entry v)` in libtorrent. Its [target] is the
 * SHA-1 of the bencoded value, so the value cannot change without changing the key.
 */
public class ImmutableItem private constructor(override val encoded: ByteArray) : DhtItem() {

    override val isMutable: Boolean get() = false

    override val target: Sha1Hash = DhtItems.immutableTargetId(encoded)

    public companion object {
        /** Build from an editable [Entry] (it is bencoded immediately). */
        public fun of(value: Entry): ImmutableItem = ImmutableItem(Bencode.encode(value))

        /** Build from a parsed `v` node, e.g. the `v` of an incoming get/put. */
        public fun of(value: BdecodeNode): ImmutableItem = ImmutableItem(value.dataSection())

        /**
         * Reconstruct from raw bencoding (e.g. the bytes pulled off the wire). The
         * bytes are kept verbatim so the target hash matches the sender's.
         */
        public fun fromBencoded(bencodedValue: ByteArray): ImmutableItem =
            ImmutableItem(bencodedValue.copyOf()).also { Bdecode.decode(it.encoded) }
    }
}

/**
 * A mutable BEP-44 item: the signed variant of `dht::item`. It holds the ed25519
 * public key, a salt (possibly empty), a 64-bit sequence number and a signature
 * over [DhtItems.signMutableItem]'s canonical buffer.
 *
 * [target] is `SHA-1(publicKey + salt)`, so the same key + salt always map to the
 * same slot and a higher [seq] supersedes a lower one (the DHT keeps the highest
 * sequence number it can verify). Make an unsigned one with [of], and [sign] returns a signed one; or
 * rebuild a received item with [received].
 */
public class MutableItem private constructor(
    override val encoded: ByteArray,
    private val key: ByteArray,
    private val ownSalt: ByteArray,
    /** Sequence number, from `seq()`. */
    public val seq: Long,
    private val sig: ByteArray?,
) : DhtItem() {

    /** ed25519 public key, 32 bytes, from `pk()`. This is a copy. */
    public val publicKey: ByteArray get() = key.copyOf()

    /** Salt, possibly empty, from `salt()`. This is a copy. */
    public val salt: ByteArray get() = ownSalt.copyOf()

    /** ed25519 signature, 64 bytes, or null if it is not signed. From `sig()`. This is a copy. */
    public val signature: ByteArray? get() = sig?.copyOf()

    init {
        require(key.size == DhtKeySizes.PUBLIC_KEY_LEN) {
            "public key must be ${DhtKeySizes.PUBLIC_KEY_LEN} bytes, was ${key.size}"
        }
        require(ownSalt.size <= DhtKeySizes.MAX_SALT_LEN) {
            "salt must be at most ${DhtKeySizes.MAX_SALT_LEN} bytes, was ${ownSalt.size}"
        }
        require(sig == null || sig.size == DhtKeySizes.SIGNATURE_LEN) {
            "signature must be ${DhtKeySizes.SIGNATURE_LEN} bytes, was ${sig?.size}"
        }
    }

    override val isMutable: Boolean get() = true

    override val target: Sha1Hash = DhtItems.mutableTargetId(key, ownSalt)

    /** True once a non-null signature is present. */
    public val isSigned: Boolean get() = sig != null

    /**
     * The exact bytes that are (or would be) signed: the BEP-44 canonical buffer
     * for this item's value, seq and salt. Exposed so callers can audit or re-verify.
     */
    public fun signingBuffer(): ByteArray = canonicalString(encoded, seq, ownSalt)

    /**
     * The same item, signed with [secretKey], which has to belong to [publicKey]. This mirrors
     * `item::assign(entry v, salt, seq, pk, sk)`.
     */
    public fun sign(secretKey: ByteArray): MutableItem = withSignature(DhtItems.signMutableItem(encoded, ownSalt, seq, key, secretKey))

    /** The same item with a [signature] that was made elsewhere. It is not checked, see [verify]. */
    public fun withSignature(signature: ByteArray): MutableItem = MutableItem(encoded, key, ownSalt, seq, signature.copyOf())

    /**
     * Verify this item's stored signature against its public key. This is the port of the
     * `verify_mutable_item` check in `item::assign(bdecode_node, salt, seq, pk,
     * sig)`. Returns false if unsigned.
     */
    public fun verify(): Boolean {
        return DhtItems.verifyMutableItem(encoded, ownSalt, seq, key, sig ?: return false)
    }

    public companion object {
        /**
         * Build an unsigned mutable item from an editable value. Only what [sign] returns
         * can be sent. Mirrors libtorrent constructing an `item` then `assign`-ing.
         */
        public fun of(
            value: Entry,
            publicKey: ByteArray,
            seq: Long,
            salt: ByteArray = DhtItems.EMPTY,
        ): MutableItem =
            MutableItem(Bencode.encode(value), publicKey.copyOf(), salt.copyOf(), seq, null)

        /**
         * Rebuild a mutable item received over the wire, verifying its signature.
         * This ports `bool item::assign(bdecode_node const& v, salt, seq, pk, sig)`,
         * which returns false (here: null) when verification fails.
         *
         * [value] is the parsed `v` node; its [BdecodeNode.dataSection] is the exact
         * bencoding that was signed, so the signature round-trips. A key, signature, salt, value
         * or sequence number that BEP-44 does not allow is refused before any cryptography.
         */
        public fun received(
            value: BdecodeNode,
            publicKey: ByteArray,
            seq: Long,
            signature: ByteArray,
            salt: ByteArray = DhtItems.EMPTY,
        ): MutableItem? {
            return unverified(value, publicKey, seq, signature, salt)?.takeIf { it.verify() }
        }

        /**
         * Rebuild a mutable item received over the wire after checking its widths, sizes and
         * sequence number, but **not** its signature. Null if BEP-44 does not allow one of them.
         * Call [verify] before trusting the result.
         */
        public fun unverified(
            value: BdecodeNode,
            publicKey: ByteArray,
            seq: Long,
            signature: ByteArray,
            salt: ByteArray = DhtItems.EMPTY,
        ): MutableItem? {
            if (publicKey.size != DhtKeySizes.PUBLIC_KEY_LEN) return null
            if (signature.size != DhtKeySizes.SIGNATURE_LEN) return null
            if (salt.size > DhtKeySizes.MAX_SALT_LEN || seq < 0) return null
            if (!value.isValid || value.dataSize() > DhtKeySizes.MAX_VALUE_LEN) return null
            return MutableItem(value.dataSection(), publicKey.copyOf(), salt.copyOf(), seq, signature.copyOf())
        }
    }
}
