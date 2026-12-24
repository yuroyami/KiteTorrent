package io.github.yuroyami.kitetorrent.crypto

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash

/**
 * Incremental SHA-1 hasher producing a [Sha1Hash], the port of libtorrent's `hasher`
 * (hasher.hpp). It computes v1 info-hashes and piece hashes.
 */
class Hasher {
    private val sha = Sha1()

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha1Hash]. */
    fun final(): Sha1Hash = Sha1Hash.of(sha.digest())

    companion object {
        /** One-shot SHA-1 over [data], as a [Sha1Hash]. */
        fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha1Hash =
            Sha1Hash.of(Sha1.hash(data, offset, length))
    }
}

/**
 * Incremental SHA-256 hasher producing a [Sha256Hash], the port of libtorrent's
 * `hasher256`. Used for BitTorrent v2 piece hashing and merkle-tree nodes.
 */
class Hasher256 {
    private val sha = Sha256()

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher256 {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha256Hash]. */
    fun final(): Sha256Hash = Sha256Hash.of(sha.digest())

    companion object {
        /** One-shot SHA-256 over [data], as a [Sha256Hash]. */
        fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha256Hash =
            Sha256Hash.of(Sha256.hash(data, offset, length))
    }
}
