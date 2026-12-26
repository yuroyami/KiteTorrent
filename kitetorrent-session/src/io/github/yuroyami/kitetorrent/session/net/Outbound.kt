// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.io.IOException

/** What a connection is for. It decides whether the proxy applies, and what a private mode refuses. */
@InternalKiteTorrentApi
public enum class Traffic {
    /** Peers, over TCP or uTP, and the DHT. */
    PEER,

    /** HTTP and UDP trackers. */
    TRACKER,

    /** Web seeds. They follow the tracker settings, because both are HTTP requests to named hosts. */
    WEB_SEED,

    /** The router on this network, for port mapping. A proxy cannot reach it. */
    GATEWAY,

    /** The proxy itself. */
    PROXY,
}

/**
 * Nothing was sent, because sending it would have broken a rule the user set: it could not go
 * through the proxy, or it pointed at a place that untrusted data may not reach.
 */
internal open class OutboundBlockedException(message: String) : IOException(message)

/** It pointed at a place that untrusted data may not reach. */
internal class BlockedDestinationException(message: String) : OutboundBlockedException(message)

/** Nobody knows the address of a host. */
internal class NameNotFoundException(message: String) : IOException(message)

/**
 * Where addresses and names from untrusted places may point. Torrent files, trackers and other
 * peers all hand us addresses, and none of them should be able to aim this process at the
 * machine it runs on or at the network around it.
 */
internal object Destinations {

    /** True for an address on the public internet. [address] is 4 or 16 bytes. */
    fun isPublic(address: ByteArray): Boolean = if (address.size == 4) isPublicV4(address) else isPublicV6(address)

    private fun isPublicV4(a: ByteArray): Boolean {
        val b0 = a[0].toInt() and 0xFF
        val b1 = a[1].toInt() and 0xFF
        val b2 = a[2].toInt() and 0xFF
        return when (b0) {
            0, 10, 127 -> false
            100 -> b1 !in 64..127 // carrier NAT
            169 -> b1 != 254 // link-local, and where cloud metadata lives
            172 -> b1 !in 16..31
            192 -> !(b1 == 168 || (b1 == 0 && b2 == 0))
            198 -> b1 !in 18..19 // benchmarking
            else -> b0 < 224 // multicast and reserved above
        }
    }

    private fun isPublicV6(a: ByteArray): Boolean {
        fun b(i: Int) = a[i].toInt() and 0xFF
        // Forms that carry an IPv4 address are as public as that address.
        val embedded = when {
            (0 until 10).all { b(it) == 0 } && b(10) == 0xFF && b(11) == 0xFF -> 12 // ::ffff:a.b.c.d
            b(0) == 0 && b(1) == 0x64 && b(2) == 0xFF && b(3) == 0x9B && (4 until 12).all { b(it) == 0 } -> 12 // NAT64
            b(0) == 0x20 && b(1) == 0x02 -> 2 // 6to4
            else -> -1
        }
        if (embedded >= 0) return isPublicV4(a.copyOfRange(embedded, embedded + 4))
        return b(0) in 0x20..0x3F // 2000::/3 is all the global unicast space there is
    }

    /**
     * True for an address where a peer can be. Looser than [isPublic]: peers on the same network
     * are normal, but nothing outside should name this machine, a group or a link-local host.
     */
    fun isPeer(address: ByteArray): Boolean {
        val literal = PeerAddress.parseOrNull(addressLiteral(address)) ?: return false
        val a = literal.bytes
        val b0 = a[0].toInt() and 0xFF
        return if (literal.isV4) {
            b0 != 0 && b0 != 127 && b0 < 224 && !(b0 == 169 && (a[1].toInt() and 0xFF) == 254)
        } else {
            val loopback = (0 until 15).all { a[it].toInt() == 0 } && a[15].toInt() == 1
            !literal.isUnspecified && !literal.isV6LinkLocal && !loopback && b0 != 0xFF
        }
    }

    /**
     * Throw unless [host] could be the name of a public host, or an address [allow] accepts. This is
     * all that can be checked when a proxy looks the name up.
     */
    fun requireAllowedName(host: String, allow: (ByteArray) -> Boolean) {
        val literal = PeerAddress.parseOrNull(host.removeSurrounding("[", "]"))
        if (literal != null) {
            if (!allow(literal.bytes)) throw blocked(host)
            return
        }
        val name = host.trimEnd('.').lowercase()
        val lastLabel = name.substringAfterLast('.')
        // "127.1" and "0x7f000001" are not names. Resolvers read them as addresses.
        val numeric = lastLabel.isNotEmpty() && lastLabel[0].isDigit()
        if (name.isEmpty() || numeric || lastLabel == "localhost" || lastLabel == "local" || lastLabel == "internal") {
            throw blocked(host)
        }
    }

    fun blocked(host: String): OutboundBlockedException = BlockedDestinationException("$host is not a public address")
}

/** The most bytes a host name may take on the wire: SOCKS gives its length one byte. */
internal const val MAX_HOST_BYTES = 255

/**
 * Throw unless [host] is an address or can be a host name. Names come from torrent files and are
 * written into proxy requests, so nothing that could end a line or a field may be in them.
 */
internal fun requireHost(host: String) {
    if (PeerAddress.parseOrNull(host) != null) return
    val bad = host.isEmpty() || host.any { it <= ' ' || it in '\u007F'..'\u009F' || it.isWhitespace() || it in "/?#@\\:[]%\"<>" }
    if (bad || host.encodeToByteArray().size > MAX_HOST_BYTES) throw IOException("not a usable host name")
}

internal fun requirePort(port: Int) {
    if (port !in 1..0xffff) throw IOException("not a usable port: $port")
}

/** Lookups have threads of their own, and not many. A long list of slow names must not hold up the files. */
private val lookups = blockingCalls.limitedParallelism(32)

/**
 * All addresses that [host] stands for, each as 4 or 16 bytes, also those that we cannot reach.
 *
 * @throws NameNotFoundException if the name does not resolve.
 */
internal suspend fun resolveAll(host: String): List<ByteArray> {
    canonicalAddress(host)?.let { return listOf(PeerAddress.parseOrNull(it)!!.bytes) }
    // The resolver call blocks and cannot be interrupted. It runs outside the caller's job, so
    // that a caller which is cancelled or out of time can leave without waiting for it.
    val looking = CoroutineScope(lookups).async { addressesOf(host) }
    val found = try {
        looking.await()
    } finally {
        looking.cancel() // if it still waits for its turn, nobody needs it any more
    }
    if (found.isEmpty()) throw NameNotFoundException("cannot resolve $host")
    return found.map(::addressLiteral).distinct().map { PeerAddress.parseOrNull(it)!!.bytes }
}

/**
 * The same without those that cannot be reached from this platform, see [reachesIpv6].
 *
 * @throws IOException if none is left.
 */
internal suspend fun lookUpAll(host: String): List<ByteArray> = resolveAll(host).filter { reachesIpv6 || it.size == 4 }
    .ifEmpty { throw IOException("$host has only IPv6 addresses, which cannot be reached on this platform yet") }

/** The first of [lookUpAll] that [allow] accepts. */
internal suspend fun lookUp(host: String, allow: ((ByteArray) -> Boolean)? = null): ByteArray =
    lookUpAll(host).firstOrNull { allow == null || allow(it) } ?: throw Destinations.blocked(host)

/** An absolute `http` or `https` URL, taken apart. [target] is the path and query. */
internal class HttpUrl private constructor(val secure: Boolean, val host: String, val port: Int, val target: String) {

    /** The `Host` header: the port is left out when it is the usual one. */
    val authority: String
        get() {
            val name = if (':' in host) "[$host]" else host
            return if (port == defaultPort(secure)) name else "$name:$port"
        }

    override fun toString(): String = "${scheme(secure)}://$authority$target"

    /** The URL a `Location` header of this one's answer points at, or null if it is unusable. */
    fun resolve(location: String): HttpUrl? = when {
        location.startsWith("//") -> parse("${scheme(secure)}:$location")
        location.startsWith("/") -> parse("${scheme(secure)}://$authority$location")
        "://" in location.substringBefore('?') -> parse(location)
        else -> parse("${scheme(secure)}://$authority${target.substringBefore('?').substringBeforeLast('/')}/$location")
    }

    companion object {
        private fun scheme(secure: Boolean) = if (secure) "https" else "http"
        private fun defaultPort(secure: Boolean) = if (secure) 443 else 80

        /** Null unless [url] is `http` or `https` with a usable host and port and no control characters. */
        fun parse(url: String): HttpUrl? {
            if (url.any { it <= ' ' || it == '\u007F' }) return null
            val secure = when (url.substringBefore("://", "").lowercase()) {
                "http" -> false
                "https" -> true
                else -> return null
            }
            val rest = url.substringAfter("://").substringBefore('#')
            val authority = rest.takeWhile { it != '/' && it != '?' }
            if ('@' in authority) return null // credentials, or a name made to look like another
            val target = rest.substring(authority.length).let { if (it.startsWith("/")) it else "/$it" }
            val (host, port) = splitAuthority(authority, defaultPort(secure)) ?: return null
            return HttpUrl(secure, host, port, target)
        }

        /** Split `host`, `host:port` or `[v6]:port`. Null when either half is unusable. */
        fun splitAuthority(authority: String, defaultPort: Int?): Pair<String, Int>? {
            val host: String
            val portText: String
            if (authority.startsWith("[")) {
                val end = authority.indexOf(']')
                if (end < 0) return null
                host = authority.substring(1, end)
                if (PeerAddress.parseOrNull(host)?.isV6 != true) return null
                portText = authority.substring(end + 1)
            } else {
                host = authority.substringBefore(':')
                portText = authority.substring(host.length)
                if (runCatching { requireHost(host) }.isFailure) return null
            }
            val port = when {
                portText.isEmpty() || portText == ":" -> defaultPort
                portText.length <= 6 && portText[0] == ':' && portText.drop(1).all { it in '0'..'9' } -> portText.drop(1).toInt()
                else -> null
            }
            if (port == null || port !in 1..0xffff) return null
            return host to port
        }
    }
}

/** Host and port of a `udp://host:port/...` tracker URL, or null. There is no usual port to fall back on. */
internal fun parseUdpTrackerUrl(url: String): Pair<String, Int>? =
    HttpUrl.splitAuthority(url.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }, defaultPort = null)

/** Path and query of a `udp://` tracker URL, which some trackers need to know who asks. Empty if there is nothing in them. */
internal fun udpTrackerPath(url: String): String =
    url.substringAfter("://").substringBefore('#').dropWhile { it != '/' && it != '?' }.takeIf { it != "/" }.orEmpty()

/** What these settings say about URLs out of torrents and trackers. */
internal fun SettingsPack.urlRules() = UrlRules(
    publicOnly = getBool(BoolSetting.SSRF_MITIGATION),
    allowIdna = getBool(BoolSetting.ALLOW_IDNA),
)

/**
 * The address to use for [host], which came from somewhere untrusted. When a proxy looks names
 * up, that is [host] itself.
 *
 * @throws OutboundBlockedException if [allow] rejects it.
 */
internal suspend fun NetworkRuntime.resolveChecked(host: String, traffic: Traffic, allow: (ByteArray) -> Boolean): String {
    requireHost(host)
    if (proxyFor(traffic) != null && (proxyHostnames || requireProxy)) {
        Destinations.requireAllowedName(host, allow)
        return host
    }
    return addressLiteral(lookUp(host, allow))
}
