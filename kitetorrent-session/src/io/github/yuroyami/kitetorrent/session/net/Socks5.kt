// Derived from libtorrent 2.0.12: src/udp_socket.cpp
// Copyright (c) 2007-2021, Arvid Norberg
// Copyright (c) 2015, Thomas Yuan
// Copyright (c) 2016-2018, 2020, Alden Torres
// Copyright (c) 2016, Andrei Kurushin
// Copyright (c) 2016, Steven Siloti
// Copyright (c) 2022, Andrei Borzenkov
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.peer.PeerAddress
import io.github.yuroyami.kitetorrent.session.peer.ByteStream
import io.github.yuroyami.kitetorrent.session.peer.asByteStream
import kotlinx.coroutines.CancellationException

/** Raised when a proxy negotiation fails. */
internal class ProxyException(message: String, cause: Throwable? = null) : KiteTorrentException(message, cause)

/** A proxy `connectTcp` tunnels outbound dials through. See `Socks5Config`, `HttpProxyConfig`. */
@InternalKiteTorrentApi
public sealed interface ProxyConfig {
    public val host: String
    public val port: Int
    public val username: String?
    public val password: String?
}

/**
 * SOCKS5 proxy configuration (`settings_pack::proxy_*`). [username]/[password] enable the
 * RFC-1929 username/password auth method; leave them null for a no-auth proxy.
 */
internal data class Socks5Config(
    override val host: String,
    override val port: Int,
    override val username: String? = null,
    override val password: String? = null,
) : ProxyConfig

/**
 * HTTP CONNECT proxy configuration. [username]/[password] enable HTTP Basic
 * `Proxy-Authorization`; leave them null for an open proxy.
 */
internal data class HttpProxyConfig(
    override val host: String,
    override val port: Int,
    override val username: String? = null,
    override val password: String? = null,
) : ProxyConfig

/**
 * SOCKS4 / SOCKS4a proxy configuration. [username] becomes the SOCKS4 USERID; [password] is
 * unused (SOCKS4 has no password auth). Hostname targets use the SOCKS4a extension.
 */
internal data class Socks4Config(
    override val host: String,
    override val port: Int,
    override val username: String? = null,
    override val password: String? = null,
) : ProxyConfig

/** Offer the methods [auth] allows and go through the one the proxy picks (RFC 1928 §3, RFC 1929). */
private suspend fun socks5Authenticate(proxy: ByteStream, auth: Socks5Config) {
    val credentials = auth.username?.let { name ->
        byteArrayOf(0x01, *lengthPrefixed("user name", name), *lengthPrefixed("password", auth.password ?: ""))
    }
    proxy.write(if (credentials != null) byteArrayOf(0x05, 2, 0x00, 0x02) else byteArrayOf(0x05, 1, 0x00))

    val sel = proxy.readExactly(2)
    if (sel[0].toInt() != 0x05) throw ProxyException("SOCKS5: bad version in method reply")
    when (sel[1].toInt() and 0xFF) {
        0x00 -> {} // no auth
        0x02 -> {
            if (credentials == null) throw ProxyException("SOCKS5: the proxy picked a method that was not offered")
            proxy.write(credentials)
            val ar = proxy.readExactly(2)
            if (ar[1].toInt() != 0x00) throw ProxyException("SOCKS5: username/password auth rejected")
        }
        0xFF -> throw ProxyException("SOCKS5: no acceptable auth method")
        else -> throw ProxyException("SOCKS5: unexpected auth method ${sel[1]}")
    }
}

/** [value] in UTF-8 behind its length. The length is one byte, and a longer value has no encoding. */
private fun lengthPrefixed(what: String, value: String): ByteArray {
    val bytes = value.encodeToByteArray()
    if (bytes.size > 255) throw ProxyException("SOCKS5: the $what is ${bytes.size} bytes long, and 255 is the limit")
    return byteArrayOf(bytes.size.toByte(), *bytes)
}

/**
 * Perform a SOCKS5 (RFC 1928) CONNECT handshake over an already-open connection to the proxy,
 * tunnelling to [targetHost]:[targetPort]. After this returns the [proxy] connection carries
 * raw bytes to/from the target, so a [io.github.yuroyami.kitetorrent.session.peer.PeerConnection]
 * runs over it unchanged. Supports no-auth and (when [auth] carries credentials) RFC-1929
 * username/password auth. Throws [ProxyException] on any negotiation failure.
 */
internal suspend fun socks5Connect(
    proxy: ByteStream,
    targetHost: String,
    targetPort: Int,
    auth: Socks5Config,
) {
    socks5Authenticate(proxy, auth)

    // CONNECT request: VER, CMD=connect, RSV, ATYP, DST.ADDR, DST.PORT
    requirePort(targetPort)
    val addr = encodeSocksAddr(targetHost)
    proxy.write(byteArrayOf(0x05, 0x01, 0x00, *addr, (targetPort ushr 8).toByte(), targetPort.toByte()))

    // reply: VER, REP, RSV, ATYP, BND.ADDR, BND.PORT
    val head = proxy.readExactly(4)
    if (head[1].toInt() != 0x00) throw ProxyException("SOCKS5: CONNECT failed (reply code ${head[1].toInt() and 0xFF})")
    val bndLen = when (head[3].toInt() and 0xFF) {
        0x01 -> 4
        0x04 -> 16
        0x03 -> proxy.readExactly(1)[0].toInt() and 0xFF
        else -> throw ProxyException("SOCKS5: unknown bound-address type")
    }
    proxy.readExactly(bndLen + 2) // consume BND.ADDR + BND.PORT; the tunnel is now open
}

/** The header line that logs in to this proxy, or nothing if it wants no login. */
internal fun HttpProxyConfig.loginLine(): String {
    if (username == null) return ""
    if (':' in username) throw ProxyException("HTTP proxy: a user name cannot contain a colon")
    return "Proxy-Authorization: Basic ${base64("$username:${password ?: ""}".encodeToByteArray())}\r\n"
}

/**
 * Perform an HTTP CONNECT (RFC 7231) handshake over an open connection to the proxy, tunnelling
 * to [targetHost]:[targetPort]. After a `200` reply [proxy] carries raw bytes to the target.
 * Sends HTTP Basic `Proxy-Authorization` when [auth] carries credentials. Throws on non-200.
 */
internal suspend fun httpConnect(
    proxy: ByteStream,
    targetHost: String,
    targetPort: Int,
    auth: HttpProxyConfig,
) {
    requireHost(targetHost)
    requirePort(targetPort)
    val authority = if (':' in targetHost) "[$targetHost]:$targetPort" else "$targetHost:$targetPort"
    val req = StringBuilder()
    req.append("CONNECT $authority HTTP/1.1\r\n")
    req.append("Host: $authority\r\n")
    req.append(auth.loginLine()).append("\r\n")
    proxy.write(req.toString().encodeToByteArray())

    // read the status line + headers up to the blank line
    val sb = StringBuilder()
    while (true) {
        val ch = proxy.readExactly(1)[0].toInt() and 0xFF
        sb.append(ch.toChar())
        if (ch == '\n'.code && sb.endsWith("\r\n\r\n")) break
        if (sb.length > 16384) throw ProxyException("HTTP proxy response too large")
    }
    val statusLine = sb.toString().substringBefore("\r\n")
    val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
        ?: throw ProxyException("HTTP proxy: malformed status line '$statusLine'")
    if (code != 200) throw ProxyException("HTTP CONNECT failed: $statusLine")
}

/**
 * Perform a SOCKS4 (or SOCKS4a, for hostname targets) CONNECT over an open connection to the
 * proxy, tunnelling to [targetHost]:[targetPort]. After a request-granted (0x5A) reply the
 * connection carries raw bytes to the target. SOCKS4 has no IPv6 support. Throws on rejection.
 */
internal suspend fun socks4Connect(
    proxy: ByteStream,
    targetHost: String,
    targetPort: Int,
    auth: Socks4Config,
) {
    requireHost(targetHost)
    requirePort(targetPort)
    val userId = (auth.username ?: "").encodeToByteArray()
    // A zero byte ends the field, so one inside it would start the next.
    if (userId.any { it.toInt() == 0 }) throw ProxyException("SOCKS4: the user id contains a zero byte")
    val ip = PeerAddress.parseOrNull(targetHost)
    val portHi = (targetPort ushr 8).toByte()
    val portLo = targetPort.toByte()
    when {
        ip != null && !ip.isV6 ->
            proxy.write(byteArrayOf(0x04, 0x01, portHi, portLo, *ip.bytes, *userId, 0x00))
        ip != null && ip.isV6 ->
            throw ProxyException("SOCKS4 does not support IPv6 targets")
        else -> { // SOCKS4a: invalid 0.0.0.x DST.IP signals "resolve this hostname"
            val h = targetHost.encodeToByteArray()
            proxy.write(byteArrayOf(0x04, 0x01, portHi, portLo, 0, 0, 0, 1, *userId, 0x00, *h, 0x00))
        }
    }
    val reply = proxy.readExactly(8) // VN(0), CD, DSTPORT(2), DSTIP(4)
    if (reply[1].toInt() != 0x5A) throw ProxyException("SOCKS4: request rejected (code ${reply[1].toInt() and 0xFF})")
}

/**
 * A live SOCKS5 UDP ASSOCIATE relay (RFC 1928 §6–§7). The proxy ends it when the [control]
 * connection closes, so that is held open for as long as the relay is used.
 *
 * [wrap] and [unwrap] mirror the functions of those names in libtorrent's `udp_socket.cpp`: they
 * build and parse the `RSV[2] FRAG ATYP ADDR PORT DATA` framing. [UdpSocket] does the sending.
 */
internal class Socks5UdpAssociation internal constructor(
    private val control: TcpConnection,
    /** Where the proxy told us to send wrapped datagrams. */
    val relayHost: String,
    val relayPort: Int,
) {
    /**
     * Build a SOCKS5 UDP request datagram: `RSV(0x0000) FRAG(0x00) ATYP DST.ADDR DST.PORT DATA`
     * targeting [targetHost]:[targetPort] with body [payload]. The result is ready to be sent
     * to [relayHost]:[relayPort]. FRAG is always 0 (no fragmentation), matching libtorrent.
     */
    fun wrap(targetHost: String, targetPort: Int, payload: ByteArray): ByteArray {
        requirePort(targetPort)
        val addr = encodeSocksAddr(targetHost)
        val header = byteArrayOf(
            0x00, 0x00,                 // RSV
            0x00,                       // FRAG
            *addr,                      // ATYP + DST.ADDR
            (targetPort ushr 8).toByte(), targetPort.toByte(), // DST.PORT
        )
        return header + payload
    }

    /**
     * Parse a datagram that came from the relay, stripping the SOCKS5 reply header
     * (`RSV[2] FRAG ATYP ADDR PORT`). Returns the origin (host, port) and the inner payload, or
     * `null` if the datagram is too short, fragmented (FRAG != 0), or otherwise malformed: the
     * same packets libtorrent's `socks5_unwrap` returns `false` for and the caller drops.
     */
    fun unwrap(datagram: ByteArray): Socks5UdpDatagram? {
        // minimum IPv4 header: RSV(2) + FRAG(1) + ATYP(1) + addr(4) + port(2) = 10, plus >=1 data
        if (datagram.size <= 10) return null
        var p = 2 // skip RSV
        val frag = datagram[p].toInt() and 0xFF; p += 1
        if (frag != 0) return null // fragmentation unsupported
        val atyp = datagram[p].toInt() and 0xFF; p += 1
        val host: String
        when (atyp) {
            0x01 -> { // IPv4
                host = ipv4ToString(datagram, p); p += 4
            }
            0x04 -> { // IPv6: needs 4 + 16 + 2 = 22 header bytes minimum
                if (datagram.size <= 22) return null
                host = addressLiteral(datagram.copyOfRange(p, p + 16)); p += 16
            }
            0x03 -> { // domain name
                val len = datagram[p].toInt() and 0xFF; p += 1
                if (p + len + 2 > datagram.size) return null
                host = datagram.decodeToString(p, p + len); p += len
            }
            else -> return null
        }
        if (p + 2 > datagram.size) return null
        val port = ((datagram[p].toInt() and 0xFF) shl 8) or (datagram[p + 1].toInt() and 0xFF); p += 2
        val payload = datagram.copyOfRange(p, datagram.size)
        return Socks5UdpDatagram(host, port, payload)
    }

    /** Suspend until the proxy ends the association. */
    suspend fun awaitEnd() {
        val ignored = ByteArray(64)
        try {
            while (control.readSome(ignored) >= 0) { /* nothing is expected here */ }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // a reset ends it as well
        }
    }

    /** End the association. */
    fun close() = control.close()
}

/** The decoded origin and payload of an inbound SOCKS5-wrapped UDP datagram (see [Socks5UdpAssociation.unwrap]). */
internal class Socks5UdpDatagram(val host: String, val port: Int, val payload: ByteArray)

/**
 * Open a SOCKS5 UDP ASSOCIATE relay (RFC 1928 §7) over [control], a fresh connection to the proxy.
 * The returned association owns it.
 *
 * The request names the local endpoint the datagrams will come from. `0.0.0.0:0` ("don't
 * restrict") is sent, as libtorrent does when it has nothing better. A wildcard address in the
 * reply means "the address you already reached me at", so the proxy's own host is used.
 *
 * Cross-ref `socks5::on_connected` → `socks_forward_udp` → `connect2`/`read_bindaddr` in
 * `udp_socket.cpp`. Throws [ProxyException] on any negotiation failure.
 */
internal suspend fun socks5UdpAssociate(control: TcpConnection, config: Socks5Config): Socks5UdpAssociation {
    socks5Authenticate(control.asByteStream(), config)

    // --- UDP ASSOCIATE request: VER, CMD=3, RSV, ATYP=IPv4, 0.0.0.0, port 0 ---
    control.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))

    // --- reply: VER, REP, RSV, ATYP, BND.ADDR, BND.PORT ---
    val head = control.readExactly(4)
    if (head[0].toInt() != 0x05) throw ProxyException("SOCKS5: bad version in ASSOCIATE reply")
    if (head[1].toInt() != 0x00) throw ProxyException("SOCKS5: UDP ASSOCIATE failed (reply code ${head[1].toInt() and 0xFF})")
    val relayHost: String = when (head[3].toInt() and 0xFF) {
        0x01 -> { val a = control.readExactly(4); ipv4ToString(a, 0) }
        0x04 -> { val a = control.readExactly(16); ipv6ToString(a, 0) }
        0x03 -> {
            val len = control.readExactly(1)[0].toInt() and 0xFF
            control.readExactly(len).decodeToString()
        }
        else -> throw ProxyException("SOCKS5: unknown bound-address type in ASSOCIATE reply")
    }
    val portBytes = control.readExactly(2)
    val relayPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

    if (relayPort == 0) throw ProxyException("SOCKS5: the relay has no port")

    // Always an address, because what arrives is compared with it. If the proxy returned the wildcard
    // address, RFC 1928 says reuse the proxy's address. That is the one this connection leads to.
    val isWildcard = PeerAddress.parseOrNull(relayHost)?.isUnspecified == true
    val effectiveHost = (if (isWildcard) hostOf(control.remoteAddress)?.let(::canonicalAddress) else canonicalAddress(relayHost))
        ?: addressLiteral(lookUp(if (isWildcard) config.host else relayHost))
    return Socks5UdpAssociation(control, effectiveHost, relayPort)
}

/** Render the 4 bytes at [off] of [b] as a dotted-quad IPv4 string. */
private fun ipv4ToString(b: ByteArray, off: Int): String =
    "${b[off].toInt() and 0xFF}.${b[off + 1].toInt() and 0xFF}." +
        "${b[off + 2].toInt() and 0xFF}.${b[off + 3].toInt() and 0xFF}"

/** Render the 16 bytes at [off] of [b] as a (non-compressed) colon-grouped IPv6 string. */
private fun ipv6ToString(b: ByteArray, off: Int): String {
    val sb = StringBuilder(39)
    for (g in 0 until 8) {
        if (g != 0) sb.append(':')
        val hi = b[off + g * 2].toInt() and 0xFF
        val lo = b[off + g * 2 + 1].toInt() and 0xFF
        sb.append(((hi shl 8) or lo).toString(16))
    }
    return sb.toString()
}

/** Standard Base64 of [data] (for HTTP Basic auth): no stdlib dependency, every KMP target. */
private fun base64(data: ByteArray): String {
    val tab = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = StringBuilder((data.size + 2) / 3 * 4)
    var i = 0
    while (i < data.size) {
        val b0 = data[i].toInt() and 0xFF
        val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
        val n = (b0 shl 16) or (b1 shl 8) or b2
        out.append(tab[(n ushr 18) and 0x3F])
        out.append(tab[(n ushr 12) and 0x3F])
        out.append(if (i + 1 < data.size) tab[(n ushr 6) and 0x3F] else '=')
        out.append(if (i + 2 < data.size) tab[n and 0x3F] else '=')
        i += 3
    }
    return out.toString()
}

/** Encode a target host into the SOCKS5 address field: IPv4 (ATYP 1), IPv6 (4), else domain (3). */
private fun encodeSocksAddr(host: String): ByteArray {
    val ip = PeerAddress.parseOrNull(host)
    return when {
        ip != null && !ip.isV6 -> byteArrayOf(0x01, *ip.bytes)        // IPv4 literal
        ip != null && ip.isV6 -> byteArrayOf(0x04, *ip.bytes)         // IPv6 literal
        else -> {                                                     // hostname → let the proxy resolve
            requireHost(host)
            byteArrayOf(0x03, *lengthPrefixed("host name", host))
        }
    }
}
