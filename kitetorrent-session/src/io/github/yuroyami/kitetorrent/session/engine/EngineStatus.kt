// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.alert.PortmapTransport
import io.github.yuroyami.kitetorrent.session.dht.DhtStats
import io.github.yuroyami.kitetorrent.session.net.UtpStats

/** Where an engine is in its life. It goes through these in this order, and [CLOSED] is the end. */
public enum class EnginePhase { NEW, RUNNING, CLOSED }

/** How one part of the engine is doing. */
public enum class PartState {
    /** It was not asked for, or the settings rule it out. */
    OFF,

    /** It is there, and has not reached anyone yet. */
    WAITING,
    WORKING,

    /** It does not work, and [PartStatus.failure] says why. */
    FAILED,
}

/** @property failure what is wrong, when [state] is [PartState.FAILED]. */
@ConsistentCopyVisibility
public data class PartStatus internal constructor(val state: PartState, val failure: Failure? = null)

/** The [port] of the router under which others reach us, and how the router was asked for it. */
@ConsistentCopyVisibility
public data class ExternalPort internal constructor(val port: Int, val transport: PortmapTransport)

/** The way that some traffic takes. */
public enum class Route {
    DIRECT,
    PROXY,

    /** It needs a proxy, and there is none. Nothing is sent. */
    BLOCKED,
}

/**
 * What an engine is doing at one moment, see [KiteTorrentEngine.status]. The numbers are read one
 * after the other, so they need not fit together exactly.
 *
 * @property tcp the listen socket for peers. Off in anonymous mode.
 * @property udp the socket for uTP and the DHT.
 * @property dht waiting until it knows a node, for example before [KiteTorrentEngine.bootstrapDht].
 * @property upnp port mapping over UPnP.
 * @property natPmp port mapping over NAT-PMP.
 * @property externalPort the port of the router that leads to ours, or null when no port is mapped.
 * @property https whether `https` trackers and web seeds can be used. They need an HTTP client, and
 *   one that has a proxy of its own if the engine uses one.
 * @property peerRoute how peers and the DHT are reached.
 * @property trackerRoute how trackers and web seeds are reached.
 * @property torrents how many there are, those that wait or are paused included.
 * @property connections peers that are connected, over all torrents.
 * @property dialing connections to peers that are being set up. No more than 64 are at a time.
 * @property inboundHandshakes those who have called and have not said yet for which torrent.
 * @property blocksRequested blocks that peers have been asked for and have not sent yet.
 * @property openSockets all sockets, for whatever they are used. uTP needs only one for all peers.
 * @property openFiles the files that the torrents hold open.
 * @property utp null when uTP is off.
 * @property dhtStats null when the DHT is off.
 * @property uploadsWaiting pieces of data that wait for the upload limit.
 * @property downloadsWaiting the same for the download limit.
 * @property alertsWaiting alerts that nobody has taken yet.
 * @property alertsDropped alerts that were lost because nobody took them in time.
 * @property failures what has failed since the start of the engine.
 */
@ConsistentCopyVisibility
public data class EngineStatus internal constructor(
    val phase: EnginePhase,
    val tcp: PartStatus,
    val udp: PartStatus,
    val dht: PartStatus,
    val upnp: PartStatus,
    val natPmp: PartStatus,
    val externalPort: ExternalPort?,
    val https: PartStatus,
    val peerRoute: Route,
    val trackerRoute: Route,
    val torrents: Int,
    val connections: Int,
    val dialing: Int,
    val inboundHandshakes: Int,
    val blocksRequested: Int,
    val openSockets: Int,
    val openFiles: Int,
    val utp: UtpStats?,
    val dhtStats: DhtStats?,
    val uploadsWaiting: Int,
    val downloadsWaiting: Int,
    val alertsWaiting: Int,
    val alertsDropped: Long,
    val failures: Map<Area, FailureRecord>,
)

/**
 * What [KiteTorrentEngine.discoverPeers] has found.
 *
 * @property failures what went wrong with single trackers or the DHT, at most
 *   `EngineException.MAX_FAILURES` of them.
 */
@ConsistentCopyVisibility
public data class DiscoveredPeers internal constructor(val peers: List<HostPort>, val failures: List<Failure>)
