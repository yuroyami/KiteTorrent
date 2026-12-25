// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.crypto

import kotlin.math.floor

/**
 * Modular exponentiation over one odd 768-bit modulus, for the MSE key exchange.
 *
 * Numbers are 48 little-endian 16-bit limbs in a [DoubleArray]. A column of a Montgomery product sums
 * at most 96 products below 2^32 plus a carry, which stays far below 2^53, so the arithmetic is exact
 * and needs no emulated [Long] on JavaScript.
 *
 * [pow] takes the same steps for every exponent: 192 windows of four bits, each with four squarings
 * and one multiplication, and it reads the whole table for every window. The final subtraction of
 * the modulus selects with a mask. This is constant time by construction in the source; no compiler
 * or JIT promises to keep it so.
 */
internal class ModExp768(modulusBytes: ByteArray) {

    private val modulus = limbsOf(modulusBytes)

    /** -modulus^-1 mod 2^16. */
    private val negInverse: Int

    /** 2^768 mod modulus, which is 1 in Montgomery form. */
    private val one: DoubleArray

    /** 2^1536 mod modulus, which converts into Montgomery form. */
    private val rSquared: DoubleArray

    init {
        require(modulusBytes.size == BYTES && modulusBytes.last().toInt() and 1 == 1)
        // Newton's iteration doubles the number of correct low bits, from 3 to 48.
        val n0 = modulus[0].toInt()
        var inverse = n0
        repeat(4) { inverse *= 2 - n0 * inverse }
        negInverse = -inverse and 0xffff

        val x = DoubleArray(LIMBS).also { it[0] = 1.0 }
        repeat(768) { double(x) }
        one = x.copyOf()
        repeat(768) { double(x) }
        rSquared = x
    }

    /** `base^exponent mod modulus`. Both inputs are 96 bytes, big-endian, and base is below the modulus. */
    fun pow(base: ByteArray, exponent: ByteArray): ByteArray {
        require(base.size == BYTES && exponent.size == BYTES)
        val scratch = DoubleArray(2 * LIMBS + 1)
        val table = Array(16) { DoubleArray(LIMBS) }
        one.copyInto(table[0])
        multiply(table[1], limbsOf(base), rSquared, scratch)
        for (i in 2 until 16) multiply(table[i], table[i - 1], table[1], scratch)

        val acc = one.copyOf()
        val picked = DoubleArray(LIMBS)
        for (window in 0 until 2 * BYTES) {
            repeat(4) { multiply(acc, acc, acc, scratch) }
            val b = exponent[window shr 1].toInt()
            select(picked, table, (b shr (4 - 4 * (window and 1))) and 15)
            multiply(acc, acc, picked, scratch)
        }
        val plainOne = DoubleArray(LIMBS).also { it[0] = 1.0 }
        multiply(acc, acc, plainOne, scratch)

        val out = ByteArray(BYTES)
        for (i in 0 until LIMBS) {
            val v = acc[i].toInt()
            out[BYTES - 1 - 2 * i] = v.toByte()
            out[BYTES - 2 - 2 * i] = (v shr 8).toByte()
        }
        for (entry in table) entry.fill(0.0)
        acc.fill(0.0)
        picked.fill(0.0)
        scratch.fill(0.0)
        return out
    }

    /** Copy `table[index]` into [out], reading every entry so the access pattern hides the index. */
    private fun select(out: DoubleArray, table: Array<DoubleArray>, index: Int) {
        for (i in 0 until LIMBS) {
            var v = 0
            for (k in 0 until 16) {
                val mask = ((k xor index) - 1) shr 31 // all ones only when k == index
                v = v or (table[k][i].toInt() and mask)
            }
            out[i] = v.toDouble()
        }
    }

    /** out = a * b / 2^768 mod modulus. [out] may be [a] or [b]. */
    private fun multiply(out: DoubleArray, a: DoubleArray, b: DoubleArray, t: DoubleArray) {
        t.fill(0.0)
        for (i in 0 until LIMBS) {
            val ai = a[i]
            for (j in 0 until LIMBS) t[i + j] += ai * b[j]
        }
        for (i in 0 until LIMBS) {
            val low = (t[i] - floor(t[i] / BASE) * BASE).toInt()
            val m = (low * negInverse and 0xffff).toDouble()
            for (j in 0 until LIMBS) t[i + j] += m * modulus[j]
            t[i + 1] += floor(t[i] / BASE)
        }
        var carry = 0.0
        for (i in 0 until LIMBS) {
            val v = t[LIMBS + i] + carry
            carry = floor(v / BASE)
            out[i] = v - carry * BASE
        }
        reduceOnce(out, carry.toInt())
    }

    private fun double(x: DoubleArray) {
        var carry = 0.0
        for (i in 0 until LIMBS) {
            val v = 2 * x[i] + carry
            carry = floor(v / BASE)
            x[i] = v - carry * BASE
        }
        reduceOnce(x, carry.toInt())
    }

    /** Subtract the modulus from [x] plus [high] * 2^768 when that is at least the modulus. */
    private fun reduceOnce(x: DoubleArray, high: Int) {
        val difference = IntArray(LIMBS)
        var borrow = 0
        for (i in 0 until LIMBS) {
            val v = x[i].toInt() - modulus[i].toInt() - borrow
            borrow = (v shr 16) and 1
            difference[i] = v and 0xffff
        }
        // Keep x only when the subtraction borrowed past the high limb.
        val keep = (high - borrow) shr 31
        for (i in 0 until LIMBS) x[i] = ((x[i].toInt() and keep) or (difference[i] and keep.inv())).toDouble()
        difference.fill(0)
    }

    private companion object {
        const val BYTES = 96
        const val LIMBS = 48
        const val BASE = 65536.0

        fun limbsOf(bytes: ByteArray): DoubleArray = DoubleArray(LIMBS) {
            val low = BYTES - 1 - 2 * it
            ((bytes[low].toInt() and 0xff) or ((bytes[low - 1].toInt() and 0xff) shl 8)).toDouble()
        }
    }
}
