// Derived from libtorrent 2.0.12: include/libtorrent/hasher.hpp
// Copyright (c) 2003-2004, 2007, 2009, 2012-2020, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2016, Alden Torres
// Copyright (c) 2017, 2019, Andrei Kurushin
// Copyright (c) 2017, Steven Siloti
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash

/**
 * Incremental SHA-1 hasher producing a [Sha1Hash], the port of libtorrent's `hasher`
 * (hasher.hpp). It computes v1 info-hashes and piece hashes.
 */
public class Hasher {
    private val sha = Sha1()

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha1Hash]. */
    public fun final(): Sha1Hash = Sha1Hash.of(sha.digest())

    public companion object {
        /** One-shot SHA-1 over [data], as a [Sha1Hash]. */
        public fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha1Hash =
            Sha1Hash.of(Sha1.hash(data, offset, length))
    }
}

/**
 * Incremental SHA-256 hasher producing a [Sha256Hash], the port of libtorrent's
 * `hasher256`. Used for BitTorrent v2 piece hashing and merkle-tree nodes.
 */
public class Hasher256 {
    private val sha = Sha256()

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher256 {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha256Hash]. */
    public fun final(): Sha256Hash = Sha256Hash.of(sha.digest())

    public companion object {
        /** One-shot SHA-256 over [data], as a [Sha256Hash]. */
        public fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha256Hash =
            Sha256Hash.of(Sha256.hash(data, offset, length))
    }
}
