// Derived from libtorrent 2.0.12: include/libtorrent/alert_types.hpp, src/alert.cpp
// Copyright (c) 2003, Daniel Wallin
// Copyright (c) 2004-2022, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2008, Andrew Resch
// Copyright (c) 2014-2018, Steven Siloti
// Copyright (c) 2015-2018, Alden Torres
// Copyright (c) 2015, Thomas
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016, Pavel Pimenov
// Copyright (c) 2017, Andrei Kurushin
// Copyright (c) 2017, Antoine Dahan
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2020, AllSeeingEyeTolledEweSew
// Copyright (c) 2020, Fonic
// Copyright (c) 2020, Viktor Elofsson
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.alert

import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.TorrentId

/**
 * Concrete session-wide alerts (not tied to a torrent or peer) ported from
 * include/libtorrent/alert_types.hpp and src/alert.cpp. They extend [Alert]
 * directly.
 *
 * Where libtorrent prints an endpoint via `print_endpoint(address, port)` the
 * value is carried as a pre-formatted [endpoint] string plus the raw [address]
 * and [port], so callers may either reuse the formatted text or rebuild it.
 */

/**
 * Posted when a port is open and others can reach us on it, once for TCP and once for UDP. That is when
 * the engine starts, and when it listens again after anonymous mode. Ported from
 * `libtorrent::listen_succeeded_alert` (alert_type 49).
 *
 * libtorrent renders `successfully listening on [<socketType>] <endpoint>`.
 *
 * @property address the local address.
 * @property port the local port.
 * @property socketType the listen socket kind `"TCP"`, or `"UDP"` for uTP and the DHT.
 * @property endpoint the formatted `address:port` (or `[address]:port` for IPv6).
 */
public data class ListenSucceededAlert(
    val address: String,
    val port: Int,
    val socketType: String = "TCP",
    val endpoint: String = formatEndpoint(address, port),
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "listen_succeeded"
    override val category: Int get() = AlertCategory.status

    override fun message(): String =
        "successfully listening on [" + socketType + "] " + endpoint

    public companion object { public const val ALERT_TYPE: Int = 49 }
}

/**
 * Posted when the port could not be opened. What was going on, which is the start of the engine or the end
 * of anonymous mode, throws after that. Ported from `libtorrent::listen_failed_alert` (alert_type 48).
 *
 * libtorrent renders
 * `listening on <endpoint> (device: <listenInterface>) failed: [<operation>] [<socketType>] <errorMessage>`.
 *
 * @property listenInterface what `listen_interfaces` says.
 * @property address the address that was tried.
 * @property port the port that was tried. 0 lets the system choose.
 * @property operation the underlying operation that failed (`operation_name`).
 * @property socketType the listen socket kind.
 * @property errorMessage the system error description.
 * @property endpoint the formatted `address:port`.
 */
public data class ListenFailedAlert(
    val listenInterface: String,
    val address: String,
    val port: Int,
    val operation: String,
    val socketType: String,
    val errorMessage: String,
    val endpoint: String = formatEndpoint(address, port),
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "listen_failed"
    override val category: Int get() = AlertCategory.status or AlertCategory.error

    override fun message(): String =
        "listening on " + endpoint + " (device: " + listenInterface + ") failed: [" +
            operation + "] [" + socketType + "] " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 48 }
}

/**
 * Posted when we have joined the DHT, because one of the routers has answered. If none has, there is a
 * [DhtErrorAlert]. Ported from `libtorrent::dht_bootstrap_alert` (alert_type 62).
 */
public class DhtBootstrapAlert : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "dht_bootstrap"
    override val category: Int get() = AlertCategory.dht

    override fun message(): String = "DHT bootstrap complete"

    override fun equals(other: Any?): Boolean = other is DhtBootstrapAlert
    override fun hashCode(): Int = ALERT_TYPE

    public companion object { public const val ALERT_TYPE: Int = 62 }
}

/**
 * Posted when the DHT did not do what it was asked to: no router has answered, no node has answered a
 * lookup, or none has accepted an announce. Ported from `libtorrent::dht_error_alert` (alert_type 73).
 *
 * libtorrent renders `DHT error [<operation>] (<error value>) <errorMessage>`. There is no number here.
 *
 * @property operation what was going on: `bootstrap`, `get_peers` or `announce`.
 * @property torrentId the torrent that it was for, or null for `bootstrap`.
 */
public data class DhtErrorAlert(
    val operation: String,
    val errorMessage: String,
    val torrentId: TorrentId? = null,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "dht_error"
    override val category: Int get() = AlertCategory.dht or AlertCategory.error

    override fun message(): String = "DHT error [" + operation + "] " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 73 }
}

/**
 * Posted when another node announces a peer to our DHT node, and has the token for it. Ported from
 * `libtorrent::dht_announce_alert` (alert_type 55).
 *
 * libtorrent renders `incoming dht announce: <ip>:<port> (<info-hash hex>)`.
 *
 * @property ip the address of the peer, which is that of the node.
 * @property port the port of the peer.
 * @property infoHash the info-hash being announced.
 */
public data class DhtAnnounceAlert(
    val ip: String,
    val port: Int,
    val infoHash: Sha1Hash,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "dht_announce"
    override val category: Int get() = AlertCategory.dht

    override fun message(): String =
        "incoming dht announce: " + ip + ":" + port + " (" + infoHash.toHex() + ")"

    public companion object { public const val ALERT_TYPE: Int = 55 }
}

/**
 * Posted when another node asks our DHT node for the peers of a torrent. Ported from
 * `libtorrent::dht_get_peers_alert` (alert_type 56).
 *
 * libtorrent renders `incoming dht get_peers: <info-hash hex>`.
 *
 * @property infoHash the info-hash being queried.
 */
public data class DhtGetPeersAlert(
    val infoHash: Sha1Hash,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "dht_get_peers"
    override val category: Int get() = AlertCategory.dht

    override fun message(): String = "incoming dht get_peers: " + infoHash.toHex()

    public companion object { public const val ALERT_TYPE: Int = 56 }
}

/**
 * Posted when we learn which address others see us under, and again when they see another one. Ported
 * from `libtorrent::external_ip_alert` (alert_type 47).
 *
 * libtorrent renders `external IP received: <externalAddress>`.
 *
 * @property externalAddress the believed external IP address.
 */
public data class ExternalIpAlert(
    val externalAddress: String,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "external_ip"
    override val category: Int get() = AlertCategory.status

    override fun message(): String = "external IP received: " + externalAddress

    public companion object { public const val ALERT_TYPE: Int = 47 }
}

/**
 * Posted when UDP cannot go through the proxy. uTP, the DHT and UDP trackers all need that. It is tried
 * again. Ported from `libtorrent::udp_error_alert` (alert_type 46).
 *
 * libtorrent renders `UDP error: <errorMessage> from: <address> op: <operation>`.
 *
 * @property address the address of the proxy.
 * @property operation the operation that failed (`operation_name`).
 * @property errorMessage the error description.
 */
public data class UdpErrorAlert(
    val address: String,
    val operation: String,
    val errorMessage: String,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "udp_error"
    override val category: Int get() = AlertCategory.error

    override fun message(): String =
        "UDP error: " + errorMessage + " from: " + address + " op: " + operation

    public companion object { public const val ALERT_TYPE: Int = 46 }
}

/**
 * Posted when somebody connects to us, before it is known which torrent it is for, if any. Ported from
 * `libtorrent::incoming_connection_alert` (alert_type 66).
 *
 * libtorrent renders `incoming connection from <endpoint> (<socketType>)`.
 *
 * @property endpoint the formatted address and port the connection came from.
 * @property socketType the socket kind the connection was accepted on.
 */
public data class IncomingConnectionAlert(
    val endpoint: String,
    val socketType: String = "TCP",
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "incoming_connection"
    override val category: Int get() = AlertCategory.peer

    override fun message(): String =
        "incoming connection from " + endpoint + " (" + socketType + ")"

    public companion object { public const val ALERT_TYPE: Int = 66 }
}

/**
 * Formats an address and port the way libtorrent's `print_endpoint()` does:
 * `address:port` for an IPv4-looking address, `[address]:port` when the address
 * contains a `:` (i.e. an IPv6 literal). Exposed so callers can reproduce the
 * exact endpoint text used in alert messages.
 */
internal fun formatEndpoint(address: String, port: Int): String =
    if (address.contains(':')) "[$address]:$port" else "$address:$port"

/**
 * Posted when a router did not map a port. Ported from `libtorrent::portmap_error_alert`
 * (alert_type 50). Others may not be able to connect to us then. It is tried again.
 *
 * libtorrent renders `could not map port using <UPnP|NAT-PMP>: <errorMessage>`.
 *
 * @property transport the protocol that was used to ask.
 */
public data class PortmapErrorAlert(
    val transport: PortmapTransport,
    val errorMessage: String,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "portmap_error"
    override val category: Int get() = AlertCategory.portMapping or AlertCategory.error

    override fun message(): String = "could not map port using " + transport.label + ": " + errorMessage

    public companion object { public const val ALERT_TYPE: Int = 50 }
}

/**
 * Posted when a router has mapped a port for the first time, or another one than before. Ported
 * from `libtorrent::portmap_alert` (alert_type 51).
 *
 * libtorrent renders `successfully mapped port using <UPnP|NAT-PMP>. external port: <TCP|UDP>/<port>`.
 *
 * @property externalPort the port under which others reach us.
 * @property isTcp whether it is a TCP port. If not, it is a UDP port.
 */
public data class PortmapAlert(
    val transport: PortmapTransport,
    val externalPort: Int,
    val isTcp: Boolean,
) : Alert() {
    override val type: Int get() = ALERT_TYPE
    override val what: String get() = "portmap"
    override val category: Int get() = AlertCategory.portMapping

    override fun message(): String =
        "successfully mapped port using " + transport.label + ". external port: " + (if (isTcp) "TCP" else "UDP") + "/" + externalPort

    public companion object { public const val ALERT_TYPE: Int = 51 }
}

/** How a router is asked to map a port (`libtorrent::portmap_transport`). */
public enum class PortmapTransport(public val label: String) {
    NATPMP("NAT-PMP"),
    UPNP("UPnP"),
}
