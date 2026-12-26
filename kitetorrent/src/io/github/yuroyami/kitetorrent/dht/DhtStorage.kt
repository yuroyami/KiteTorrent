// Derived from libtorrent 2.0.12: src/kademlia/dht_storage.cpp
// Copyright (c) 2015-2018, Alden Torres
// Copyright (c) 2015-2020, Arvid Norberg
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016, Steven Siloti
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2018, Amir Abrams
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.dht

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.peer.Endpoint
import kotlin.random.Random

/**
 * In-memory DHT data store. This is a pure-Kotlin port of libtorrent's
 * `dht_default_storage` (`src/kademlia/dht_storage.cpp`). It holds the three things
 * a DHT node serves:
 *
 *  - **announced peers** per info-hash (BEP-5 `announce_peer` / `get_peers`),
 *    bucketed by address family and aged out after [PEER_LIFETIME_SECONDS],
 *  - **immutable items** keyed by SHA-1(value) (BEP-44), and
 *  - **mutable items** keyed by SHA-1(public key ‖ salt) (BEP-44), where a higher
 *    sequence number supersedes a lower one.
 *
 * **Time.** libtorrent calls `aux::time_now()` internally; per this module's
 * contract that ambient clock is replaced by an explicit `now` parameter
 * (**seconds** since any fixed moment, as a [Long]) threaded through [announcePeer], [getPeers],
 * [putImmutableItem], [putMutableItem] and [tick]. This keeps the structure pure
 * and deterministically testable.
 *
 * **Scope.** This is the data structure only. The transport-side machinery in
 * `node::incoming_request` lives in the node layer and is not duplicated here. That
 * covers write-token generation and verification, BEP-42 id checks, the
 * `infohashes_sample` for BEP-51, the popularity-based eviction
 * (`pick_least_important_item`) and the `dht_max_*` capacity caps. [maxPeersPerTorrent] and
 * [maxItems] provide the same drop-when-full behaviour the settings drive upstream.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap. In the session module that is
 * `DhtNode`, which uses it only on its own dispatcher, one call after the other.
 */
public class DhtStorage(
    /** Cap on stored peers per torrent (`dht_max_peers`, default 500), for IPv4 and for IPv6. */
    public val maxPeersPerTorrent: Int = DEFAULT_MAX_PEERS,
    /** Cap on stored immutable + mutable items, each table (`dht_max_dht_items`, default 700). */
    public val maxItems: Int = DEFAULT_MAX_ITEMS,
    /** Cap on the number of distinct torrents tracked (`dht_max_torrents`, default 2000). */
    public val maxTorrents: Int = DEFAULT_MAX_TORRENTS,
    /** Cap on the stored peers of all torrents together. */
    public val maxPeers: Int = DEFAULT_MAX_TOTAL_PEERS,
) {

    /** One announced peer: the port of the anonymous `peer_entry` in dht_storage.cpp. */
    public class PeerEntry(
        /** The peer's endpoint (address + port). */
        public val endpoint: Endpoint,
        /** The time in seconds the announce was last (re)heard; drives expiry. */
        public var added: Long,
        /** True if the peer announced itself as a seed (`a["seed"]`). */
        public var seed: Boolean,
    )

    /** One tracked torrent: the port of the anonymous `torrent_entry`. */
    private class TorrentEntry {
        /** Optional torrent name (`a["n"]`), capped at 100 chars like libtorrent. */
        var name: String? = null

        /** IPv4 announcers. */
        val peers4 = ArrayList<PeerEntry>()

        /** IPv6 announcers. */
        val peers6 = ArrayList<PeerEntry>()

        fun isEmpty(): Boolean = peers4.isEmpty() && peers6.isEmpty()
    }

    /** The last time (seconds) an item was seen. [tick] uses it to expire items. */
    private class ItemSlot(val item: DhtItem, var lastSeen: Long)

    private val torrents = LinkedHashMap<Sha1Hash, TorrentEntry>()
    private val immutableTable = LinkedHashMap<Sha1Hash, ItemSlot>()
    private val mutableTable = LinkedHashMap<Sha1Hash, ItemSlot>()

    // --- counters (port of dht_storage_counters) ---------------------------------

    /** Number of distinct torrents currently tracked. */
    public val torrentCount: Int get() = torrents.size

    /** Total announced peers across all torrents. */
    public var peerCount: Int = 0
        private set

    /** Number of stored immutable items. */
    public val immutableCount: Int get() = immutableTable.size

    /** Number of stored mutable items. */
    public val mutableCount: Int get() = mutableTable.size

    /** Every info-hash with at least one stored peer. */
    public fun infoHashes(): List<Sha1Hash> = torrents.keys.toList()

    // --- peers (announce_peer / get_peers) ---------------------------------------

    /**
     * Record an `announce_peer`, the port of `dht_default_storage::announce_peer`. The
     * peer is keyed by address family; re-announcing the same endpoint refreshes its
     * timestamp/seed flag in place. A new torrent is created unless [maxTorrents] is
     * reached, and a new peer is added unless [maxPeersPerTorrent] or [maxPeers] is reached.
     * One host (an IPv4 address or an IPv6 /64) has at most [MAX_PORTS_PER_HOST] peers in a
     * torrent. One more takes the place of its oldest.
     *
     * @param now current time in seconds, used as the peer's `added` stamp.
     */
    public fun announcePeer(
        infoHash: Sha1Hash,
        endpoint: Endpoint,
        now: Long,
        seed: Boolean = false,
        name: String? = null,
    ) {
        val t = torrents[infoHash] ?: run {
            if (torrents.size >= maxTorrents || peerCount >= maxPeers) return  // at capacity, drop the announce
            TorrentEntry().also { torrents[infoHash] = it }
        }

        // store a torrent name if we have none and one was supplied
        if (t.name == null && !name.isNullOrEmpty()) {
            t.name = name.take(100)
        }

        val peers = if (endpoint.isV4) t.peers4 else t.peers6
        val existing = peers.firstOrNull { it.endpoint == endpoint }
        if (existing != null) {
            existing.added = now
            existing.seed = seed
            return
        }
        val sameHost = peers.filter { isSameHost(it.endpoint, endpoint) }
        if (sameHost.size >= MAX_PORTS_PER_HOST) {
            peers.remove(sameHost.minBy { it.added })
            peerCount--
        } else if (peers.size >= maxPeersPerTorrent || peerCount >= maxPeers) {
            return  // at capacity, drop the announce
        }
        peers.add(PeerEntry(endpoint, now, seed))
        peerCount++
    }

    private fun isSameHost(a: Endpoint, b: Endpoint): Boolean {
        val x = a.address.bytes
        val y = b.address.bytes
        return x.size == y.size && (0 until minOf(x.size, 8)).all { x[it] == y[it] }
    }

    /**
     * Fetch the announced peers for [infoHash] in the requester's address family.
     * This is the data half of `dht_default_storage::get_peers`. [noseed] excludes
     * seeds (for a seeding requester); [wantV4] picks `peers4` vs `peers6`. At most
     * [maxReply] peers are returned, or a quarter of that for IPv6, whose addresses are longer. If there are more, they are picked at random, so that
     * each of them is given out at times. The optional torrent name is returned alongside.
     *
     * @param now current time; used only to opportunistically skip already-expired
     *   peers without mutating the store (call [tick] to actually purge).
     * @return a [PeersResult], or `null` if the info-hash is unknown.
     */
    public fun getPeers(
        infoHash: Sha1Hash,
        wantV4: Boolean,
        now: Long,
        noseed: Boolean = false,
        maxReply: Int = DEFAULT_MAX_PEERS_REPLY,
    ): PeersResult? {
        val t = torrents[infoHash] ?: return null
        val peers = if (wantV4) t.peers4 else t.peers6
        val cutoff = now - PEER_LIFETIME_SECONDS
        // tick() will remove the stale ones
        val usable = peers.filterTo(ArrayList(peers.size)) { it.added >= cutoff && !(noseed && it.seed) }
        val count = minOf(if (wantV4) maxReply else (maxReply + 3) / 4, usable.size)
        if (count < usable.size) for (i in 0 until count) {
            val j = Random.nextInt(i, usable.size)
            usable[i] = usable[j].also { usable[j] = usable[i] }
        }
        return PeersResult(List(count) { usable[it].endpoint }, t.name)
    }

    /** Result of [getPeers]: the selected peer endpoints plus the torrent name (if any). */
    public class PeersResult(public val peers: List<Endpoint>, public val name: String?)

    // --- immutable items (BEP-44) ------------------------------------------------

    /**
     * Store an immutable item, the port of `put_immutable_item`. The key is
     * [DhtItem.target] (= SHA-1 of the bencoded value). Re-putting the same target
     * just refreshes its last-seen stamp. When the table is full a put of a *new*
     * target is dropped (libtorrent instead evicts the least-important item; that
     * popularity heuristic is a node-layer concern, so here a full table simply
     * refuses new targets).
     *
     * @param now current time in seconds (the item's last-seen stamp).
     */
    public fun putImmutableItem(item: ImmutableItem, now: Long) {
        val target = item.target
        val slot = immutableTable[target]
        if (slot != null) {
            slot.lastSeen = now
            return
        }
        if (immutableTable.size >= maxItems) return
        immutableTable[target] = ItemSlot(item, now)
    }

    /**
     * Fetch a stored immutable item by [target], the port of `get_immutable_item`.
     * Returns null if absent.
     */
    public fun getImmutableItem(target: Sha1Hash): ImmutableItem? =
        immutableTable[target]?.item as? ImmutableItem

    // --- mutable items (BEP-44) --------------------------------------------------

    /**
     * Store or update a mutable item, the port of `put_mutable_item`. The key is
     * [MutableItem.target] (= SHA-1(public key ‖ salt)). If a slot already exists,
     * the new item replaces it **only when its sequence number is strictly greater**
     * (`if (item.seq < seq)`), so older writes can never clobber newer ones; either
     * way the last-seen stamp is refreshed. A new slot is dropped when the table is
     * full (see [putImmutableItem] on eviction).
     *
     * The item must already be signed and verified. [MutableItem.verify] is the
     * caller's responsibility (the node layer rejects bad signatures before calling
     * this), mirroring libtorrent verifying in `incoming_request` before
     * `put_mutable_item`.
     *
     * @param now current time in seconds (the item's last-seen stamp).
     * @return true if the item was inserted or replaced; false if an equal/older
     *   sequence number left the stored item unchanged or the table was full.
     */
    public fun putMutableItem(item: MutableItem, now: Long): Boolean {
        val target = item.target
        val slot = mutableTable[target]
        if (slot == null) {
            if (mutableTable.size >= maxItems) return false
            mutableTable[target] = ItemSlot(item, now)
            return true
        }
        val current = slot.item as MutableItem
        if (current.seq < item.seq) {
            mutableTable[target] = ItemSlot(item, now)
            return true
        }
        // equal or older sequence number: keep the stored value, refresh last-seen.
        slot.lastSeen = now
        return false
    }

    /**
     * Fetch a stored mutable item by [target], the port of `get_mutable_item`.
     * Returns null if absent.
     */
    public fun getMutableItem(target: Sha1Hash): MutableItem? =
        mutableTable[target]?.item as? MutableItem

    /**
     * The stored sequence number for [target], or null if absent. This is the port
     * of `get_mutable_item_seq`. The node layer uses this for the BEP-44 `cas` /
     * old-sequence checks before a put.
     */
    public fun getMutableItemSeq(target: Sha1Hash): Long? =
        (mutableTable[target]?.item as? MutableItem)?.seq

    // --- maintenance -------------------------------------------------------------

    /**
     * Remove expired peers and items, the port of `dht_default_storage::tick`.
     * Peers older than [PEER_LIFETIME_SECONDS] are purged and torrents left with no
     * peers are removed; immutable/mutable items not heard about within
     * [itemLifetimeSeconds] are dropped.
     *
     * @param now current time in seconds.
     * @param itemLifetimeSeconds item lifetime; libtorrent clamps this to a minimum
     *   of 120 minutes, which we replicate.
     */
    public fun tick(now: Long, itemLifetimeSeconds: Long = DEFAULT_ITEM_LIFETIME_SECONDS) {
        val peerCutoff = now - PEER_LIFETIME_SECONDS
        val torrentIter = torrents.entries.iterator()
        while (torrentIter.hasNext()) {
            val t = torrentIter.next().value
            t.peers4.removeAll { it.added < peerCutoff }
            t.peers6.removeAll { it.added < peerCutoff }
            if (t.isEmpty()) torrentIter.remove()
        }
        peerCount = torrents.values.sumOf { it.peers4.size + it.peers6.size }

        if (itemLifetimeSeconds <= 0L) return
        val lifetime = if (itemLifetimeSeconds < MIN_ITEM_LIFETIME_SECONDS) {
            MIN_ITEM_LIFETIME_SECONDS
        } else {
            itemLifetimeSeconds
        }
        val itemCutoff = now - lifetime
        removeStale(immutableTable, itemCutoff)
        removeStale(mutableTable, itemCutoff)
    }

    /** Drop every slot in [table] whose last-seen stamp is older than [cutoff]. */
    private fun removeStale(table: MutableMap<Sha1Hash, ItemSlot>, cutoff: Long) {
        val it = table.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.lastSeen < cutoff) it.remove()
        }
    }

    public companion object {
        /**
         * How long an announced peer is kept. libtorrent removes peers older than
         * `announce_interval * 3 / 2` where `announce_interval` is 30 minutes, i.e.
         * 45 minutes = 2700 seconds.
         */
        public const val PEER_LIFETIME_SECONDS: Long = 45L * 60L

        /** Default per-torrent peer cap (`dht_max_peers`). */
        public const val DEFAULT_MAX_PEERS: Int = 500

        /** Default cap on the peers of all torrents. They take about 3 MB. */
        public const val DEFAULT_MAX_TOTAL_PEERS: Int = 20_000

        /** How many peers of a torrent may have the same host. */
        public const val MAX_PORTS_PER_HOST: Int = 8

        /** Default peers returned per `get_peers` reply (`dht_max_peers_reply`). */
        public const val DEFAULT_MAX_PEERS_REPLY: Int = 100

        /** Default per-table item cap (`dht_max_dht_items`). */
        public const val DEFAULT_MAX_ITEMS: Int = 700

        /** Default tracked-torrent cap (`dht_max_torrents`). */
        public const val DEFAULT_MAX_TORRENTS: Int = 2000

        /** Minimum item lifetime libtorrent enforces: 120 minutes. */
        public const val MIN_ITEM_LIFETIME_SECONDS: Long = 120L * 60L

        /** Default item lifetime (`dht_item_lifetime`), 2 hours. */
        public const val DEFAULT_ITEM_LIFETIME_SECONDS: Long = MIN_ITEM_LIFETIME_SECONDS
    }
}
