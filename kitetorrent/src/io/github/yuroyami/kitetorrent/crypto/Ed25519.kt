// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import kotlin.math.floor

/**
 * Ed25519 signatures (RFC 8032), used for BEP 44 mutable DHT items.
 *
 * Field elements are sixteen 16-bit limbs held in a [DoubleArray], the representation TweetNaCl.js
 * uses. Every product and every sum of products stays far below 2^53, so the arithmetic is exact,
 * and it runs at native speed on JavaScript, where a [Long] is emulated.
 *
 * The curve and scalar arithmetic takes the same steps whatever the secret is: the scalar ladder
 * does one swap, one addition and one doubling per bit, the swap is a mask and not a branch, and
 * the loop counts are fixed. [verify] works on public values only and may return early.
 *
 * This is not a hardened implementation. No compiler or JIT promises to keep the steps constant in
 * time, and on JavaScript the SHA-512 over the nonce prefix runs on `BigInt`, whose speed depends
 * on the values. Use a platform library for keys that matter outside the DHT.
 *
 * Key layout matches libtorrent:
 *  - `createKeypair(seed32)` -> (publicKey 32, privateKey 64) where privateKey = SHA-512(seed),
 *    privateKey[0..32) is the clamped scalar and privateKey[32..64) is the nonce prefix.
 *  - `sign` and `verify` work on those 32 and 64 byte arrays.
 */
public object Ed25519 {

    /**
     * Derive a key pair from a 32-byte seed (libtorrent's `ed25519_create_keypair`).
     * @return Pair(publicKey 32 bytes, privateKey 64 bytes).
     */
    public fun createKeypair(seed: ByteArray): Pair<ByteArray, ByteArray> {
        require(seed.size == 32) { "seed must be 32 bytes, was ${seed.size}" }
        val privateKey = Sha512.hash(seed)
        privateKey[0] = (privateKey[0].toInt() and 248).toByte()
        privateKey[31] = ((privateKey[31].toInt() and 63) or 64).toByte()
        return encodePoint(scalarMultBase(privateKey)) to privateKey
    }

    /**
     * Sign [message] (libtorrent's `ed25519_sign`).
     * @param publicKey 32 bytes, @param privateKey 64 bytes (from [createKeypair]).
     * @return 64-byte signature R || S.
     */
    public fun sign(message: ByteArray, publicKey: ByteArray, privateKey: ByteArray): ByteArray {
        require(publicKey.size == 32) { "public key must be 32 bytes" }
        require(privateKey.size == 64) { "private key must be 64 bytes" }

        // r = SHA-512(prefix || message) mod L
        val nonceHash = Sha512()
        val nonce = nonceHash.update(privateKey, 32, 32).update(message).digest()
        nonceHash.wipe()
        val r = reduceScalar(nonce)
        nonce.fill(0)
        val rEnc = encodePoint(scalarMultBase(r))
        // k = SHA-512(R || A || message) mod L
        val k = reduceScalar(Sha512().update(rEnc).update(publicKey).update(message).digest())

        // S = (r + k * a) mod L
        val x = DoubleArray(64)
        for (i in 0 until 32) x[i] = digit(r, i)
        for (i in 0 until 32) {
            for (j in 0 until 32) x[i + j] += digit(k, i) * digit(privateKey, j)
        }
        val s = modL(x)
        r.fill(0)
        return rEnc + s
    }

    /**
     * Verify [signature] over [message] under [publicKey] (libtorrent's `ed25519_verify`).
     * Returns true iff valid. An `S` at or above the group order, and a public key that is not the
     * canonical encoding of a curve point, are both rejected.
     */
    public fun verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || publicKey.size != 32) return false
        val s = signature.copyOfRange(32, 64)
        if (!isBelow(s, ORDER)) return false
        val minusA = decodeNegated(publicKey) ?: return false

        // k = SHA-512(R || A || message) mod L
        val k = reduceScalar(Sha512().update(signature, 0, 32).update(publicKey).update(message).digest())

        // [S]B - [k]A must encode to R.
        val r = scalarMult(minusA, k)
        add(r, scalarMultBase(s))
        val rEnc = encodePoint(r)
        for (i in 0 until 32) if (rEnc[i] != signature[i]) return false
        return true
    }

    // ---- field arithmetic mod 2^255 - 19 ----

    private fun fe(vararg limbs: Int): DoubleArray = DoubleArray(16) { if (it < limbs.size) limbs[it].toDouble() else 0.0 }

    private val D = fe(
        0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070,
        0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203,
    )
    private val D2 = fe(
        0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0,
        0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
    )
    private val SQRT_M1 = fe(
        0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43,
        0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83,
    )
    private val BASE_X = fe(
        0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c,
        0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169,
    )
    private val BASE_Y = fe(
        0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
        0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
    )

    /** The field prime, little-endian. */
    private val PRIME = ByteArray(32) { if (it == 0) 0xed.toByte() else if (it == 31) 0x7f else -1 }

    /** The group order L = 2^252 + 27742317777372353535851937790883648493, little-endian. */
    private val ORDER = byteArrayOf(
        0xed.toByte(), 0xd3.toByte(), 0xf5.toByte(), 0x5c, 0x1a, 0x63, 0x12, 0x58,
        0xd6.toByte(), 0x9c.toByte(), 0xf7.toByte(), 0xa2.toByte(), 0xde.toByte(), 0xf9.toByte(), 0xde.toByte(), 0x14,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
    )

    private fun feAdd(o: DoubleArray, a: DoubleArray, b: DoubleArray) {
        for (i in 0 until 16) o[i] = a[i] + b[i]
    }

    private fun feSub(o: DoubleArray, a: DoubleArray, b: DoubleArray) {
        for (i in 0 until 16) o[i] = a[i] - b[i]
    }

    /** Bring every limb back near 16 bits, folding the top carry in as 38 because 2^256 = 38 mod p. */
    private fun carry(o: DoubleArray) {
        var c = 0.0
        for (i in 0 until 16) {
            val v = o[i] + c
            c = floor(v / 65536.0)
            o[i] = v - c * 65536.0
        }
        o[0] += 38.0 * c
    }

    private fun feMul(o: DoubleArray, a: DoubleArray, b: DoubleArray) {
        val t = DoubleArray(31)
        for (i in 0 until 16) {
            val ai = a[i]
            for (j in 0 until 16) t[i + j] += ai * b[j]
        }
        for (i in 0 until 15) t[i] += 38.0 * t[i + 16]
        t.copyInto(o, 0, 0, 16)
        carry(o)
        carry(o)
    }

    /** a^(p-2), the inverse of [a]. The exponent is public. */
    private fun feInvert(a: DoubleArray): DoubleArray {
        val c = a.copyOf()
        for (i in 253 downTo 0) {
            feMul(c, c, c)
            if (i != 2 && i != 4) feMul(c, c, a)
        }
        return c
    }

    /** a^((p-5)/8), the core of the square root. The exponent is public. */
    private fun fePow2523(a: DoubleArray): DoubleArray {
        val c = a.copyOf()
        for (i in 250 downTo 0) {
            feMul(c, c, c)
            if (i != 1) feMul(c, c, a)
        }
        return c
    }

    /** The canonical 32-byte little-endian form of [n]. */
    private fun fePack(n: DoubleArray): ByteArray {
        val t = n.copyOf()
        repeat(3) { carry(t) }
        val m = IntArray(16)
        val v = IntArray(16) { t[it].toInt() }
        // Subtract p twice, keeping the difference only when it did not go negative.
        repeat(2) {
            m[0] = v[0] - 0xffed
            for (i in 1 until 15) {
                m[i] = v[i] - 0xffff - ((m[i - 1] shr 16) and 1)
                m[i - 1] = m[i - 1] and 0xffff
            }
            m[15] = v[15] - 0x7fff - ((m[14] shr 16) and 1)
            m[14] = m[14] and 0xffff
            val keep = -((m[15] shr 16) and 1) // all ones when the subtraction went negative
            for (i in 0 until 16) v[i] = (v[i] and keep) or (m[i] and keep.inv())
        }
        return ByteArray(32) { (v[it shr 1] shr ((it and 1) * 8)).toByte() }
    }

    private fun feUnpack(b: ByteArray): DoubleArray {
        val o = DoubleArray(16) { ((b[2 * it].toInt() and 0xff) or ((b[2 * it + 1].toInt() and 0xff) shl 8)).toDouble() }
        o[15] = (o[15].toInt() and 0x7fff).toDouble()
        return o
    }

    private fun feEquals(a: DoubleArray, b: DoubleArray): Boolean = fePack(a).contentEquals(fePack(b))

    // ---- points in extended coordinates (X, Y, Z, T), T = XY/Z ----

    private class Point(val x: DoubleArray, val y: DoubleArray, val z: DoubleArray, val t: DoubleArray)

    /** p += q. The formula is complete, so it also doubles when p and q are the same object. */
    private fun add(p: Point, q: Point) {
        val a = DoubleArray(16)
        val b = DoubleArray(16)
        val c = DoubleArray(16)
        val d = DoubleArray(16)
        val t = DoubleArray(16)
        feSub(a, p.y, p.x)
        feSub(t, q.y, q.x)
        feMul(a, a, t)
        feAdd(b, p.x, p.y)
        feAdd(t, q.x, q.y)
        feMul(b, b, t)
        feMul(c, p.t, q.t)
        feMul(c, c, D2)
        feMul(d, p.z, q.z)
        feAdd(d, d, d)
        val e = DoubleArray(16)
        val f = DoubleArray(16)
        val g = DoubleArray(16)
        val h = DoubleArray(16)
        feSub(e, b, a)
        feSub(f, d, c)
        feAdd(g, d, c)
        feAdd(h, b, a)
        feMul(p.x, e, f)
        feMul(p.y, h, g)
        feMul(p.z, g, f)
        feMul(p.t, e, h)
    }

    /** Exchange [p] and [q] when [bit] is 1, touching the same memory either way. */
    private fun conditionalSwap(p: Point, q: Point, bit: Int) {
        val mask = -bit
        conditionalSwap(p.x, q.x, mask)
        conditionalSwap(p.y, q.y, mask)
        conditionalSwap(p.z, q.z, mask)
        conditionalSwap(p.t, q.t, mask)
    }

    private fun conditionalSwap(a: DoubleArray, b: DoubleArray, mask: Int) {
        for (i in 0 until 16) {
            // Limbs come out of carry, so they are whole numbers that fit an Int.
            val x = a[i].toInt()
            val y = b[i].toInt()
            val t = mask and (x xor y)
            a[i] = (x xor t).toDouble()
            b[i] = (y xor t).toDouble()
        }
    }

    /** [scalar] times [point], over all 256 bits. [point] is overwritten. */
    private fun scalarMult(point: Point, scalar: ByteArray): Point {
        val r = Point(fe(), fe(1), fe(1), fe())
        for (i in 255 downTo 0) {
            val bit = (scalar[i shr 3].toInt() shr (i and 7)) and 1
            conditionalSwap(r, point, bit)
            add(point, r)
            add(r, r)
            conditionalSwap(r, point, bit)
        }
        return r
    }

    private fun scalarMultBase(scalar: ByteArray): Point {
        val t = DoubleArray(16)
        feMul(t, BASE_X, BASE_Y)
        return scalarMult(Point(BASE_X.copyOf(), BASE_Y.copyOf(), fe(1), t), scalar)
    }

    /** Little-endian y, with the low bit of x in the top bit. */
    private fun encodePoint(p: Point): ByteArray {
        val zi = feInvert(p.z)
        val x = DoubleArray(16)
        val y = DoubleArray(16)
        feMul(x, p.x, zi)
        feMul(y, p.y, zi)
        val out = fePack(y)
        out[31] = (out[31].toInt() xor ((fePack(x)[0].toInt() and 1) shl 7)).toByte()
        return out
    }

    /** The negation of the point [encoded] names, or null if it names none (RFC 8032, 5.1.3). */
    private fun decodeNegated(encoded: ByteArray): Point? {
        val sign = (encoded[31].toInt() ushr 7) and 1
        val bytes = encoded.copyOf()
        bytes[31] = (bytes[31].toInt() and 0x7f).toByte()
        if (!isBelow(bytes, PRIME)) return null

        val one = fe(1)
        val y = feUnpack(bytes)
        // x^2 = u/v with u = y^2 - 1 and v = d*y^2 + 1
        val u = DoubleArray(16)
        val v = DoubleArray(16)
        feMul(u, y, y)
        feMul(v, u, D)
        feSub(u, u, one)
        feAdd(v, v, one)
        // Candidate root: u * v^3 * (u * v^7)^((p-5)/8)
        val v3 = DoubleArray(16)
        feMul(v3, v, v)
        feMul(v3, v3, v)
        val t = DoubleArray(16)
        feMul(t, v3, v3)
        feMul(t, t, v)
        feMul(t, t, u)
        var x = fePow2523(t)
        feMul(x, x, v3)
        feMul(x, x, u)

        fun squaresBack(): Boolean {
            feMul(t, x, x)
            feMul(t, t, v)
            return feEquals(t, u)
        }
        if (!squaresBack()) {
            feMul(x, x, SQRT_M1)
            if (!squaresBack()) return null
        }

        val packed = fePack(x)
        // -0 is not a valid encoding.
        if (sign == 1 && packed.all { it.toInt() == 0 }) return null
        if ((packed[0].toInt() and 1) == sign) x = DoubleArray(16).also { feSub(it, fe(), x) }
        val xy = DoubleArray(16)
        feMul(xy, x, y)
        return Point(x, y, one, xy)
    }

    // ---- scalars mod L ----

    /** Byte [i] of [bytes] as an unsigned base-256 digit. */
    private fun digit(bytes: ByteArray, i: Int): Double = (bytes[i].toInt() and 0xff).toDouble()

    /** Reduce a 64-byte little-endian hash mod L. */
    private fun reduceScalar(hash: ByteArray): ByteArray = modL(DoubleArray(64) { digit(hash, it) })

    /**
     * Reduce the 64 little-endian base-256 digits in [x] mod L, and wipe [x]. The digits may
     * exceed 255: a 256-bit product summed by columns stays below 2^22, and every intermediate
     * value here stays below 2^40, so a [Double] holds all of them exactly.
     */
    private fun modL(x: DoubleArray): ByteArray {
        for (i in 63 downTo 32) {
            var carry = 0.0
            for (j in i - 32 until i - 12) {
                val v = x[j] + carry - 16.0 * x[i] * digit(ORDER, j - (i - 32))
                carry = floor((v + 128.0) / 256.0)
                x[j] = v - carry * 256.0
            }
            x[i - 12] += carry
            x[i] = 0.0
        }
        var carry = 0.0
        val top = floor(x[31] / 16.0)
        for (j in 0 until 32) {
            val v = x[j] + carry - top * digit(ORDER, j)
            carry = floor(v / 256.0)
            x[j] = v - carry * 256.0
        }
        for (j in 0 until 32) x[j] -= carry * digit(ORDER, j)
        val out = ByteArray(32)
        for (i in 0 until 32) {
            x[i + 1] += floor(x[i] / 256.0)
            out[i] = x[i].toInt().toByte()
        }
        x.fill(0.0)
        return out
    }

    /** Whether the little-endian [a] is below [limit]. For public values only. */
    private fun isBelow(a: ByteArray, limit: ByteArray): Boolean {
        for (i in 31 downTo 0) {
            val x = a[i].toInt() and 0xff
            val y = limit[i].toInt() and 0xff
            if (x != y) return x < y
        }
        return false
    }
}
