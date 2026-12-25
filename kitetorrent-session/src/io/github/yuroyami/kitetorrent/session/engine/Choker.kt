// Derived from libtorrent 2.0.12: src/choker.cpp
// Copyright (c) 2014-2020, Arvid Norberg
// Copyright (c) 2016, 2018, Alden Torres
// Copyright (c) 2016, Steven Siloti
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2019, Monson Shao
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

/**
 * The unchoke decision, the port of libtorrent's `choker.cpp`.
 *
 * BitTorrent is **tit-for-tat**: you only upload ("unchoke") to a small number of
 * peers, and you pick the ones that give you the most. While *downloading* that means
 * the peers sending to you the fastest. While *seeding*, it means the peers you can
 * send to the fastest. Everyone else stays "choked" (you refuse to upload to them). On top of that,
 * one of the slots is **optimistic**: it goes to a random choked peer, and moves on after a
 * while, so you can discover new fast partners you'd otherwise never try.
 *
 * This object is pure and deterministic given its inputs, so it's unit-tested in
 * isolation; [TorrentSession] supplies the live rates and the rotating optimistic pick.
 */
internal object Choker {
    /**
     * @param rates       candidate peer → its rate this round (bytes received-from while
     *                    leeching, sent-to while seeding). Pass only *interested* peers.
     * @param uploadSlots the most peers to unchoke, with the optimistic one. Negative means no limit.
     * @param optimistic  a peer to unchoke regardless of rate (the caller rotates this every
     *                    few rounds), or null. It takes one of the slots.
     * @return the set of peers that should be unchoked this round.
     */
    fun <T> chooseUnchoked(rates: Map<T, Long>, uploadSlots: Int, optimistic: T?): Set<T> {
        if (uploadSlots == 0) return emptySet()
        val result = LinkedHashSet<T>()
        if (optimistic != null) result.add(optimistic)
        for ((peer, _) in rates.entries.sortedByDescending { it.value }) {
            if (uploadSlots in 0..result.size) break
            result.add(peer)
        }
        return result
    }
}
