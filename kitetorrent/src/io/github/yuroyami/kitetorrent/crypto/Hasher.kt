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
 *
 * It uses the implementation of the platform, and [Sha1] where there is none. An instance computes
 * one digest and is not thread safe.
 */
public class Hasher {
    private val sha = CheckedDigest(newSha1())

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha1Hash]. */
    public fun final(): Sha1Hash = Sha1Hash.of(sha.digest())

    public companion object {
        /** One-shot SHA-1 over [data], as a [Sha1Hash]. */
        public fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha1Hash =
            Hasher().update(data, offset, length).final()
    }
}

/**
 * Incremental SHA-256 hasher producing a [Sha256Hash], the port of libtorrent's
 * `hasher256`. Used for BitTorrent v2 piece hashing and merkle-tree nodes. The rules of [Hasher] apply.
 */
public class Hasher256 {
    private val sha = CheckedDigest(newSha256())

    public fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher256 {
        sha.update(data, offset, length)
        return this
    }

    /** Finish and return the digest as a [Sha256Hash]. */
    public fun final(): Sha256Hash = Sha256Hash.of(sha.digest())

    public companion object {
        /** One-shot SHA-256 over [data], as a [Sha256Hash]. */
        public fun hash(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Sha256Hash =
            Hasher256().update(data, offset, length).final()
    }
}
