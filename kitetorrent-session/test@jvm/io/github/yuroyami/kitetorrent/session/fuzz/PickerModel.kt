package io.github.yuroyami.kitetorrent.session.fuzz

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.PiecePicker
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A [PiecePicker] and next to it the same worked out the simple way: no counters and no order that is
 * kept up to date, everything is looked up again each time.
 */
internal class PickerModel {
    private enum class State { FREE, REQUESTED, WRITING, FINISHED }

    private class Block {
        var state = State.FREE
        var requests = 0
        var peer: String? = null

        fun become(state: State, peer: String?) {
            this.state = state
            this.peer = peer
            requests = if (state == State.REQUESTED) 1 else 0
        }
    }

    private class Piece {
        val blocks = List(BLOCKS) { Block() }
        var available = 0
        var priority = 4
        var isHad = false
        var isLocked = false

        val isTouched get() = blocks.any { it.state != State.FREE }
        val isPartial get() = isTouched && blocks.any { it.state == State.FREE }
        val isWanted get() = !isHad && priority > 0

        /** Smaller is picked sooner. */
        val rank get() = (available + 1) * (8 - priority) * 3 - if (isTouched) 3 else 2

        fun reset() {
            blocks.forEach { it.become(State.FREE, null) }
            isLocked = false
        }

        /** A piece of which nothing is left is one that nobody has touched. */
        fun forgetIfEmpty() {
            if (!isTouched) isLocked = false
        }
    }

    private val picker = PiecePicker(PIECES, BLOCKS)
    private val pieces = List(PIECES) { Piece() }
    private var seeds = 0

    /** Do what [what] says, with the piece, the block and the peer that [number] says. False if there is no such thing. */
    fun does(what: Int, number: Int): Boolean {
        val index = number % PIECES
        val piece = pieces[index]
        val place = PieceBlock(index, number / PIECES % BLOCKS)
        val block = piece.blocks[place.blockIndex]
        val peer = "peer ${number / 64}"
        when (what) {
            0 -> { picker.incRefcount(index); piece.available++ }
            1 -> if (piece.available > 0) { picker.decRefcount(index); piece.available-- }
            2 -> { picker.incRefcountAll(); seeds++ }
            3 -> if (seeds > 0) { picker.decRefcountAll(); seeds-- }
            4 -> if (!piece.isHad) {
                val isOpen = block.state == State.FREE || block.state == State.REQUESTED
                assertEquals(isOpen, picker.markAsDownloading(place, peer))
                if (block.state == State.REQUESTED) { block.requests++; block.peer = peer } else if (isOpen) block.become(State.REQUESTED, peer)
            }
            5 -> {
                val isNew = !piece.isHad && (block.state == State.FREE || block.state == State.REQUESTED)
                assertEquals(isNew, picker.markAsWriting(place, peer))
                if (isNew) block.become(State.WRITING, peer) else if (!piece.isHad) block.peer = peer
            }
            6 -> {
                picker.markAsFinished(place, peer)
                if (!piece.isHad && block.state != State.FINISHED) block.become(State.FINISHED, peer)
            }
            7 -> if (!piece.isHad && piece.blocks.all { it.state == State.FINISHED }) {
                picker.piecePassed(index)
                if (!piece.isLocked) { piece.isHad = true; piece.reset() }
            }
            8 -> { picker.weDontHave(index); piece.isHad = false; piece.reset() }
            9 -> { picker.setPiecePriority(index, number % 8); piece.priority = number % 8 }
            10 -> { picker.clearPeer(peer); pieces.flatMap { it.blocks }.filter { it.peer == peer }.forEach { it.peer = null } }
            11 -> {
                picker.abortDownload(place, peer)
                if (block.state == State.REQUESTED) {
                    if (block.peer == peer) block.peer = null
                    if (--block.requests == 0) block.become(State.FREE, null)
                    piece.forgetIfEmpty()
                }
            }
            12 -> {
                picker.markAsCanceled(place)
                if (block.state == State.WRITING) { block.become(State.FREE, null); piece.forgetIfEmpty() }
            }
            13 -> {
                picker.writeFailed(place)
                if (block.state == State.WRITING) { block.become(State.FREE, null); piece.isLocked = true; piece.forgetIfEmpty() }
            }
            14 -> { picker.restorePiece(index); piece.reset() }
            15 -> { picker.lockPiece(index); piece.isLocked = piece.isTouched }
            16 -> if (!piece.isHad && !piece.isLocked) {
                for (i in 0 until BLOCKS) picker.markAsFinished(PieceBlock(index, i))
                picker.piecePassed(index)
                piece.isHad = true
                piece.reset()
            }
            17 -> pick(number, peer)
            18 -> {
                picker.restorePiece(index, intArrayOf(place.blockIndex))
                piece.isLocked = false
                if (block.state != State.REQUESTED) block.become(State.FREE, null)
            }
            else -> return false
        }
        return true
    }

    fun check() {
        val had = pieces.count { it.isHad }
        val wanted = pieces.indices.filter { pieces[it].isWanted }
        assertContentEquals(IntArray(PIECES) { pieces[it].available + seeds }, picker.availability())
        assertEquals(pieces.map { it.isHad }, pieces.indices.map(picker::havePiece))
        assertEquals(had, picker.numHave())
        assertEquals(wanted.size, picker.numWantLeft())
        assertEquals(pieces.count { it.priority > 0 }, picker.numWant())
        assertEquals(wanted.isEmpty(), picker.isFinished())
        assertEquals(if (wanted.isEmpty()) PIECES else wanted.first(), picker.cursor())
        assertEquals(if (wanted.isEmpty()) 0 else wanted.last() + 1, picker.reverseCursor())
        for ((index, piece) in pieces.withIndex()) for ((i, block) in piece.blocks.withIndex()) {
            val place = PieceBlock(index, i)
            assertEquals(block.state == State.REQUESTED, picker.isRequested(place), "$place")
            assertEquals(piece.isHad || block.state == State.WRITING || block.state == State.FINISHED, picker.isDownloaded(place), "$place")
            assertEquals(piece.isHad || block.state == State.FINISHED, picker.isFinished(place), "$place")
            assertEquals(block.requests, picker.numPeers(place), "$place")
            assertEquals(block.peer, picker.getDownloader(place), "$place")
        }
    }

    /** Pick for [peer]. [number] says how many blocks it wants and in which order, and which pieces it has. */
    private fun pick(number: Int, peer: String) {
        val wanted = 1 + number % 16
        val options = ORDERS[number / 16 % ORDERS.size]
        val has = Bitfield(PIECES).also { for (i in 0 until PIECES) if ((number + i) % 4 != 3) it.setBit(i) }
        // With so many peers there are never too many partial pieces.
        val picked = picker.pickPieces(has, wanted, options, numPeers = 100, requesterPeer = peer)
        assertEquals(picked.size, picked.toSet().size, "a block was picked twice")

        fun isBusy(it: PieceBlock) = pieces[it.pieceIndex].blocks[it.blockIndex].state != State.FREE
        val open = pieces.indices.filter { has.getBit(it) && pieces[it].isWanted && !pieces[it].isLocked }
        val pickable = open.filter { i -> pieces[i].available + seeds > 0 && pieces[i].blocks.any { it.state == State.FREE } }
        val byRank = pickable.sortedBy { pieces[it].rank }
        val order = when (options) {
            PiecePicker.OPTION_SEQUENTIAL -> byRank.filter { pieces[it].priority == 7 } + pickable.filter { pieces[it].priority != 7 }
            PARTIALS_FIRST -> open.filter { pieces[it].isPartial }.sortedBy { pieces[it].available }.let { it + (byRank - it.toSet()) }
            else -> byRank
        }
        val free = order.flatMap { i -> (0 until BLOCKS).map { PieceBlock(i, it) }.filterNot(::isBusy) }
        if (options == REVERSE) { // which of two equal ones comes first is up to the picker
            val ranks = picked.filterNot(::isBusy).map { pieces[it.pieceIndex].rank }
            assertEquals(free.map { pieces[it.pieceIndex].rank }.reversed().take(wanted), ranks)
        } else {
            assertEquals(free.take(wanted), picked.filterNot(::isBusy))
        }
        // When there are too few of them it adds one that somebody else was asked for.
        val busy = open.flatMap { i -> (0 until BLOCKS).map { PieceBlock(i, it) } }.filter {
            pieces[it.pieceIndex].blocks[it.blockIndex].run { state == State.REQUESTED && this.peer != peer }
        }
        val mayAdd = free.size < wanted && busy.isNotEmpty() && options != ON_PAROLE
        assertEquals(if (mayAdd) 1 else 0, picked.count(::isBusy))
        assertTrue(picked.filter(::isBusy).all { it in busy && it == picked.last() })
    }

    private companion object {
        const val PIECES = 5
        const val BLOCKS = 3
        const val REVERSE = PiecePicker.OPTION_RAREST_FIRST or PiecePicker.OPTION_REVERSE
        const val PARTIALS_FIRST = PiecePicker.OPTION_RAREST_FIRST or PiecePicker.OPTION_PRIORITIZE_PARTIALS
        const val ON_PAROLE = PiecePicker.OPTION_RAREST_FIRST or PiecePicker.OPTION_ON_PAROLE
        val ORDERS = listOf(PiecePicker.OPTION_RAREST_FIRST, REVERSE, PiecePicker.OPTION_SEQUENTIAL, PARTIALS_FIRST, ON_PAROLE)
    }
}
