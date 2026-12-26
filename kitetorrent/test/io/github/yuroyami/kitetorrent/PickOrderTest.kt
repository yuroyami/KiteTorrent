package io.github.yuroyami.kitetorrent

import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.PiecePicker
import io.github.yuroyami.kitetorrent.picker.PiecePicker.Companion.OPTION_ON_PAROLE
import io.github.yuroyami.kitetorrent.picker.PiecePicker.Companion.OPTION_PRIORITIZE_PARTIALS
import io.github.yuroyami.kitetorrent.picker.PiecePicker.Companion.OPTION_RAREST_FIRST
import io.github.yuroyami.kitetorrent.picker.PiecePicker.Companion.OPTION_REVERSE
import io.github.yuroyami.kitetorrent.picker.PiecePicker.Companion.OPTION_SEQUENTIAL
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The picker keeps its order up to date with every change. This compares that, after many random
 * changes, with an order that is worked out from nothing: look at every piece, and sort them.
 */
class PickOrderTest {
    private val blocksPerPiece = 4

    private inner class Swarm(val numPieces: Int, val random: Random) {
        val picker = PiecePicker(numPieces, blocksPerPiece)
        val locked = HashSet<Int>()
        val peers = LinkedHashMap<String, Bitfield>()
        private var names = 0

        private fun somePeer() = peers.keys.randomOrNull(random)

        fun changeSomething() {
            val block = PieceBlock(random.nextInt(numPieces), random.nextInt(blocksPerPiece))
            val piece = block.pieceIndex
            when (random.nextInt(20)) {
                0 -> if (peers.size < 12) {
                    val share = listOf(0, 1, 5, 50, 95, 100).random(random)
                    val has = Bitfield(numPieces)
                    for (p in 0 until numPieces) if (random.nextInt(100) < share) has.setBit(p)
                    peers["peer${names++}"] = has
                    picker.incRefcount(has)
                }
                1 -> somePeer()?.let {
                    picker.clearPeer(it)
                    picker.decRefcount(peers.remove(it)!!)
                    for (p in 0 until numPieces) assertTrue(it !in picker.getDownloaders(p))
                }
                2, 3 -> somePeer()?.let {
                    val has = peers.getValue(it)
                    // the picker counts a seed in another way, so nobody becomes one here
                    if (!has.getBit(piece) && has.count() < numPieces - 1) {
                        has.setBit(piece)
                        picker.incRefcount(piece)
                    }
                }
                4, 5 -> picker.setPiecePriority(piece, listOf(0, 1, 4, 4, 6, 7, 7).random(random))
                6 -> if (piece !in locked) picker.pieceFlushed(piece)
                7 -> picker.weDontHave(piece)
                8 -> picker.restorePiece(piece).also { locked -= piece }
                9 -> if (picker.isDownloading(piece)) {
                    picker.lockPiece(piece)
                    locked += piece
                }
                10, 11 -> picker.abortDownload(block, picker.getDownloader(block))
                12 -> picker.markAsWriting(block, somePeer())
                13 -> picker.markAsFinished(block, somePeer())
                14 -> picker.markAsCanceled(block)
                else -> if (!picker.isPieceFlushed(piece)) picker.markAsDownloading(block, somePeer())
            }
            if (!picker.isDownloading(piece)) locked -= piece // it was dropped, and the lock with it
        }

        private fun freeBlocks(piece: Int): List<PieceBlock> =
            if (piece in locked) emptyList()
            else (0 until blocksPerPiece).map { PieceBlock(piece, it) }.filter { !picker.isRequested(it) && !picker.isDownloaded(it) }

        private fun isPartial(piece: Int) =
            picker.isDownloading(piece) && picker.numFreeBlocksIn(piece) > 0 && picker.piecePriority(piece) > 0

        /** The free blocks that a peer with the pieces [has] can be asked for, in order. */
        fun expected(has: Bitfield, options: Int, numPeers: Int): List<PieceBlock> {
            val possible = (0 until numPieces).filter { picker.isPieceFree(it, has) }
            val numPartial = (0 until numPieces).count(::isPartial)
            assertEquals(numPartial, picker.numDownloadingPieces())
            val order = LinkedHashSet<Int>()
            if (options and OPTION_PRIORITIZE_PARTIALS != 0 || numPartial > numPeers * 3 / 2) {
                val partials = possible.filter(::isPartial)
                order += if (options and OPTION_RAREST_FIRST != 0) partials.sortedBy(picker::availability) else partials
            }
            val pickable = possible.filter { picker.effectivePriority(it) >= 0 }
            val sorted = pickable.sortedBy(picker::effectivePriority)
            val isReverse = options and OPTION_REVERSE != 0
            if (options and OPTION_SEQUENTIAL != 0) {
                order += sorted.filter { picker.piecePriority(it) == 7 }
                order += if (isReverse) pickable.reversed() else pickable
            } else if (options and OPTION_RAREST_FIRST != 0) {
                order += if (isReverse) sorted.reversed() else sorted
            } else {
                order += pickable
            }
            return order.flatMap(::freeBlocks)
        }
    }

    private val modes = listOf(OPTION_RAREST_FIRST, OPTION_RAREST_FIRST or OPTION_REVERSE, OPTION_SEQUENTIAL, OPTION_SEQUENTIAL or OPTION_REVERSE, 0)

    private fun compare(numPieces: Int, rounds: Int, seed: Int) {
        val random = Random(seed)
        val swarm = Swarm(numPieces, random)
        val picker = swarm.picker
        repeat(rounds) { round ->
            repeat(random.nextInt(1, 8)) { swarm.changeSomething() }
            val has = swarm.peers.values.randomOrNull(random) ?: return@repeat
            val mode = modes.random(random)
            val partialsFirst = random.nextBoolean()
            val options = mode or OPTION_ON_PAROLE or if (partialsFirst) OPTION_PRIORITIZE_PARTIALS else 0
            val wanted = listOf(1, 3, 10, Int.MAX_VALUE).random(random)
            val numPeers = random.nextInt(20)
            val expected = swarm.expected(has, options, numPeers)
            val what = "seed $seed, round $round, options $options, $wanted wanted"
            assertEquals(expected.take(wanted), picker.pickPieces(has, wanted, options, random = null, numPeers), what)

            // With chance in it the pieces may differ, but not what they are worth.
            val chosen = picker.pickPieces(has, wanted, options, random, numPeers)
            assertEquals(chosen.size, chosen.toSet().size, what)
            assertEquals(minOf(expected.size, wanted), chosen.size, what)
            assertTrue(expected.containsAll(chosen), what)
            if (mode and OPTION_RAREST_FIRST != 0 && !partialsFirst && picker.numDownloadingPieces() <= numPeers * 3 / 2) {
                val ranks = chosen.map { picker.effectivePriority(it.pieceIndex) }
                assertEquals(if (mode and OPTION_REVERSE != 0) ranks.sortedDescending() else ranks.sorted(), ranks, what)
                assertEquals(expected.firstOrNull()?.let { picker.effectivePriority(it.pieceIndex) }, ranks.firstOrNull(), what)
            }
        }
    }

    @Test
    fun theOrderIsAlwaysTheOneOfAFullSort() {
        for (seed in 1..12) compare(numPieces = 30, rounds = 100, seed)
        compare(numPieces = 700, rounds = 30, seed = 13)
        compare(numPieces = 3_001, rounds = 8, seed = 14)
    }

    /** With this many of the same rank they are not sorted, but looked for by index. */
    @Test
    fun manyPiecesOfOneRankComeByIndex() {
        val picker = PiecePicker(5_000, blocksPerPiece)
        val has = Bitfield(5_000, true)
        picker.incRefcount(has)
        picker.pieceFlushed(0)
        fun pick(options: Int, blocks: Int) = picker.pickPieces(has, blocks, options, numPeers = 100).map { it.pieceIndex }.distinct()
        assertEquals(listOf(1, 2, 3), pick(OPTION_RAREST_FIRST, 12))
        assertEquals(listOf(4_999, 4_998), pick(OPTION_RAREST_FIRST or OPTION_REVERSE, 8))
        for (p in 100 until 5_000) picker.setPiecePriority(p, 7)
        assertEquals(listOf(100, 101), pick(OPTION_SEQUENTIAL, 8))
    }

    /** All others are rarer, so they come first, and the few that this peer has are hard to come by. */
    @Test
    fun theFewPiecesOfAPeerAreFoundAmongMany() {
        val picker = PiecePicker(20_000, blocksPerPiece)
        val has = Bitfield(20_000)
        for (p in 5 until 20_000 step 1_000) has.setBit(p)
        picker.incRefcount(Bitfield(20_000, true))
        picker.incRefcount(has)
        for (p in 0 until 1_000) picker.setPiecePriority(p, 7)
        for (random in listOf(null, Random(1))) {
            val picked = picker.pickPieces(has, Int.MAX_VALUE, OPTION_RAREST_FIRST or OPTION_ON_PAROLE, random, numPeers = 2)
            assertEquals(5, picked.first().pieceIndex)
            assertEquals((5 until 20_000 step 1_000).toList(), picked.map { it.pieceIndex }.distinct().sorted())
            assertEquals(20 * blocksPerPiece, picked.size)
        }
    }

    @Test
    fun chanceGivesEveryPieceOfARankATurn() {
        val picker = PiecePicker(20, blocksPerPiece)
        val has = Bitfield(20, true)
        picker.incRefcount(has)
        val random = Random(1)
        val counts = IntArray(20)
        repeat(4_000) { counts[picker.pickPieces(has, 1, OPTION_RAREST_FIRST, random, numPeers = 10).single().pieceIndex]++ }
        assertTrue(counts.all { it in 130..270 }, counts.toList().toString())
    }

    @Test
    fun weAreInterestedInWhatWeWantAndLack() {
        val picker = PiecePicker(6, blocksPerPiece)
        fun has(vararg pieces: Int) = Bitfield(6).also { for (p in pieces) it.setBit(p) }
        assertTrue(picker.lacksAnyOf(has(3)))
        assertFalse(picker.lacksAnyOf(has()))
        for (block in 0 until blocksPerPiece) picker.markAsFinished(PieceBlock(3, block))
        assertTrue(picker.lacksAnyOf(has(3)), "it may turn out to be wrong")
        picker.pieceFlushed(3)
        assertFalse(picker.lacksAnyOf(has(3)))
        picker.weDontHave(3)
        assertTrue(picker.lacksAnyOf(has(3)))
        picker.setPiecePriority(3, 0)
        assertFalse(picker.lacksAnyOf(has(3)))
        assertTrue(picker.lacksAnyOf(has(3, 4)))
        picker.weHaveAll()
        assertFalse(picker.lacksAnyOf(has(0, 1, 2, 3, 4, 5)))
    }

    @Test
    fun superSeedingOffersWhatFewestHave() {
        val picker = PiecePicker(6, blocksPerPiece)
        fun has(vararg pieces: Int) = Bitfield(6).also { for (p in pieces) it.setBit(p) }
        assertEquals(-1, picker.rarestToOffer(has()) { false }, "only somebody who has everything can offer anything")
        picker.weHaveAll()
        picker.incRefcount(has(0, 1, 2))
        picker.incRefcount(has(0, 1, 3))
        assertEquals(4, picker.rarestToOffer(has()) { false })
        assertEquals(5, picker.rarestToOffer(has()) { it == 4 })
        assertEquals(2, picker.rarestToOffer(has(4, 5)) { false })
        picker.incRefcount(2)
        assertEquals(3, picker.rarestToOffer(has(4, 5)) { false }, "a piece that somebody got since then counts")
        assertEquals(-1, picker.rarestToOffer(has(0, 1, 2, 3, 4, 5)) { false })
        picker.weDontHave(1)
        assertEquals(-1, picker.rarestToOffer(has()) { false })
        assertEquals(listOf(1), picker.pickPieces(has(0, 1, 2), 4).map { it.pieceIndex }.distinct())
        picker.pieceFlushed(1)
        assertEquals(4, picker.rarestToOffer(has()) { false })
    }

    @Test
    fun commonBitsAreFoundFromBothEnds() {
        val random = Random(3)
        repeat(200) {
            val a = Bitfield(random.nextInt(1, 40)).also { b -> repeat(20) { b.setBit(random.nextInt(b.size())) } }
            val b = Bitfield(random.nextInt(1, 40)).also { b -> repeat(10) { b.setBit(random.nextInt(b.size())) } }
            val common = (0 until minOf(a.size(), b.size())).filter { a[it] && b[it] }
            assertEquals(common.size, a.countCommon(b))
            for (from in 0..40) {
                assertEquals(common.firstOrNull { it >= from } ?: -1, a.nextCommon(b, from))
                assertEquals(common.lastOrNull { it <= from } ?: -1, a.previousCommon(b, from))
            }
        }
    }
}
