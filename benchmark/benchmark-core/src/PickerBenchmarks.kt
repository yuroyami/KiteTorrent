package io.github.yuroyami.kitetorrent.benchmark

import io.github.yuroyami.kitetorrent.Bitfield
import io.github.yuroyami.kitetorrent.picker.PieceBlock
import io.github.yuroyami.kitetorrent.picker.PiecePicker
import kotlin.random.Random

/** Choosing blocks for a peer, and what else a peer costs. All of it happens under the lock of a torrent. */
internal fun pickerBenchmarks(pieces: List<Int>): List<Benchmark> = pieces.flatMap { count ->
    listOf(
        refill("rarest", count, want = 1),
        refill("rarest", count, want = 4),
        refill("rarest", count, want = 250),
        refill("rarest-sparse", count, want = 4, share = 0.01),
        refill("rarest-partials", count, want = 4, partials = 200),
        refill("reverse", count, want = 4, options = PiecePicker.OPTION_RAREST_FIRST or PiecePicker.OPTION_REVERSE),
        refill("sequential", count, want = 4, options = PiecePicker.OPTION_SEQUENTIAL),
        refill("random", count, want = 4, options = PiecePicker.OPTION_PRIORITIZE_PARTIALS),
        endgame(count),
        leave(count),
        have(count),
        comeAndGo(count),
    )
}

private const val BLOCKS = 16

private fun bitfield(size: Int, share: Double, random: Random) =
    Bitfield(size).also { for (i in 0 until size) if (random.nextDouble() < share) it.setBit(i) }

/** A download that is half done, with 50 peers that have different pieces. */
private fun picker(count: Int, random: Random) = PiecePicker(count, BLOCKS).also { picker ->
    for (piece in 0 until count) {
        repeat(1 + random.nextInt(50)) { picker.incRefcount(piece) }
        if (piece % 2 == 0) picker.pieceFlushed(piece)
    }
}

/** What `request_a_block` does: choose, mark as requested. Then it is given back. */
private fun refill(
    mode: String,
    count: Int,
    want: Int,
    share: Double = 1.0,
    partials: Int = 0,
    options: Int = PiecePicker.OPTION_RAREST_FIRST,
) = Benchmark("picker/refill/$mode/pieces=$count/want=$want") {
    val random = Random(1)
    val picker = picker(count, random)
    for (n in 0 until partials) picker.markAsFinished(PieceBlock(n * 2 + 1, 0), "old")
    val peer = bitfield(count, share, random)
    op {
        val blocks = picker.pickPieces(peer, want, options, random, numPeers = 500, requesterPeer = "me")
        for (block in blocks) picker.markAsDownloading(block, "me")
        for (block in blocks) picker.abortDownload(block, "me")
        blocks
    }
}

/** Every piece that is left has been requested, so there is only a busy block to find. */
private fun endgame(count: Int) = Benchmark("picker/refill/endgame/pieces=$count/want=1") {
    val random = Random(1)
    val picker = PiecePicker(count, BLOCKS)
    picker.incRefcountAll()
    for (piece in 0 until count) {
        if (piece % (count / 20) != 0) picker.pieceFlushed(piece)
        else for (b in 0 until BLOCKS) picker.markAsDownloading(PieceBlock(piece, b), "other")
    }
    val peer = bitfield(count, 1.0, random)
    op { picker.pickPieces(peer, 1, random = random, numPeers = 50, requesterPeer = "me") }
}

/** A peer leaves that was asked for ten blocks, while others are asked for a thousand. */
private fun leave(count: Int) = Benchmark("picker/leave/pieces=$count/outstanding=10") {
    val picker = picker(count, Random(1))
    for (n in 0 until 1000) picker.markAsDownloading(PieceBlock((n / BLOCKS) * 2 + 1, n % BLOCKS), "other")
    val mine = List(10) { PieceBlock(count - 1 - it / BLOCKS * 2 - count % 2, it % BLOCKS) }
    op {
        for (block in mine) picker.markAsDownloading(block, "me")
        for (block in mine) picker.abortDownload(block, "me")
        picker.clearPeer("me")
    }
}

/** One `have` message comes, and is taken back. */
private fun have(count: Int) = Benchmark("picker/have/pieces=$count") {
    val picker = picker(count, Random(1))
    var piece = 1
    op {
        piece = (piece + 7919) % count
        picker.incRefcount(piece)
        picker.decRefcount(piece)
    }
}

/** A peer with 70% of the pieces connects and disconnects. */
private fun comeAndGo(count: Int) = Benchmark("picker/churn/pieces=$count") {
    val random = Random(1)
    val picker = picker(count, random)
    val peer = bitfield(count, 0.7, random)
    op {
        picker.incRefcount(peer, "me")
        picker.decRefcount(peer, "me")
        picker.clearPeer("me")
    }
}
