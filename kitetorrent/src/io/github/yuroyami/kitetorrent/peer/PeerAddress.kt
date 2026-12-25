// Derived from libtorrent 2.0.12: src/ip_helpers.cpp
// Copyright (c) 2020, Arvid Norberg
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.peer

/**
 * A parsed IP address: the pure-Kotlin stand-in for libtorrent's
 * `libtorrent::address` (Boost.Asio) inside the peer-list port.
 *
 * KiteTorrent v0 deliberately keeps a peer's address as a host **string** (see
 * [TorrentPeer.host]); there are no socket types in `commonMain`. But several
 * faithful behaviours genuinely need the address in its numeric, network-byte-order
 * form: BEP 40 peer priority ([peerPriority]), local-address preference
 * ([isLocal]), IPv6 link-local rejection, and the canonical address ordering that
 * keeps the peer list sorted. [PeerAddress] provides exactly that: it
 * parses a dotted-quad / colon-hex literal into its raw bytes and exposes the
 * predicates those behaviours require, and nothing more.
 *
 * This class understands only numeric literals (it never resolves DNS, which is
 * a platform concern). [parseOrNull] returns `null` for anything it cannot parse
 * as a literal IPv4 or IPv6 address, and callers treat such hosts as opaque.
 *
 * @property bytes the address in network byte order: 4 bytes for IPv4, 16 for
 *   IPv6. It is copied.
 */
public class PeerAddress private constructor(internal val raw: ByteArray) : Comparable<PeerAddress> {

    /** The address in network byte order, 4 bytes for IPv4 or 16 for IPv6. This is a copy. */
    public val bytes: ByteArray get() = raw.copyOf()

    /** True if this is an IPv4 (4-byte) address. */
    public val isV4: Boolean get() = raw.size == 4

    /** True if this is an IPv6 (16-byte) address. */
    public val isV6: Boolean get() = raw.size == 16

    /**
     * True for the "unspecified" / any address (`0.0.0.0` or `::`). This is the
     * analogue of comparing against a default-constructed `address`. libtorrent's
     * `add_peer` ignores such endpoints.
     */
    public val isUnspecified: Boolean get() = isAllZero(0, raw.size)

    /**
     * True for an IPv6 link-local address (`fe80::/10`): the port of
     * `address_v6::is_link_local`. libtorrent refuses to add such peers in
     * `peer_list::add_peer` because they require a scope/interface to be usable.
     * Always false for IPv4.
     */
    public val isV6LinkLocal: Boolean
        get() = isV6 &&
            (raw[0].toInt() and 0xFF) == 0xFE &&
            (raw[1].toInt() and 0xC0) == 0x80

    /**
     * True if this address is "local" in the sense of
     * `aux::is_local(address const&)` (`src/ip_helpers.cpp`). Local peers are
     * always tried first in `comparePeer`.
     *
     * IPv4: the RFC 1918 / CGNAT / loopback / link-local ranges
     * (10/8, 172.16/12, 192.168/16, 169.254/16, 127/8, 100.64/10).
     * IPv6: loopback, link-local, (deprecated) site-local, the two multicast
     * link/site-local prefixes, and unique-local `fc00::/7`.
     */
    public val isLocal: Boolean
        get() {
            if (isV4) {
                val ip = ((raw[0].toLong() and 0xFF) shl 24) or
                    ((raw[1].toLong() and 0xFF) shl 16) or
                    ((raw[2].toLong() and 0xFF) shl 8) or
                    (raw[3].toLong() and 0xFF)
                return (ip and 0xFF000000L) == 0x0A000000L ||  // 10.x.x.x
                    (ip and 0xFFF00000L) == 0xAC100000L ||      // 172.16.x.x
                    (ip and 0xFFFF0000L) == 0xC0A80000L ||      // 192.168.x.x
                    (ip and 0xFFFF0000L) == 0xA9FE0000L ||      // 169.254.x.x
                    (ip and 0xFF000000L) == 0x7F000000L ||      // 127.x.x.x
                    (ip and 0xFFC00000L) == 0x64400000L         // 100.64.0.0/10
            }
            // IPv6
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            // ::1 loopback
            if (isAllZero(0, 15) && raw[15].toInt() == 1) return true
            // fe80::/10 link-local
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // fec0::/10 site-local (deprecated)
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
            // ff02::/16 multicast link-local, ff05::/16 multicast site-local
            if (b0 == 0xFF && (b1 == 0x02 || b1 == 0x05)) return true
            // fc00::/7 unique local
            if ((b0 and 0xFE) == 0xFC) return true
            return false
        }

    private fun isAllZero(from: Int, until: Int): Boolean {
        for (i in from until until) if (raw[i].toInt() != 0) return false
        return true
    }

    /**
     * Total ordering over addresses matching `address::operator<`: IPv4 sorts
     * before IPv6 (fewer bytes first), and within a family the comparison is the
     * unsigned lexicographic order of the network-byte-order bytes. This is the
     * ordering [PeerList] keeps its peer vector in.
     */
    override fun compareTo(other: PeerAddress): Int {
        if (raw.size != other.raw.size) return raw.size - other.raw.size
        for (i in raw.indices) {
            val d = (raw[i].toInt() and 0xFF) - (other.raw[i].toInt() and 0xFF)
            if (d != 0) return if (d < 0) -1 else 1
        }
        return 0
    }

    override fun equals(other: Any?): Boolean =
        other is PeerAddress && raw.contentEquals(other.raw)

    override fun hashCode(): Int = raw.fold(0) { acc, b -> acc * 31 + b }

    /** The address as text, which [parseOrNull] reads again: `1.2.3.4`, or `2001:db8::1` without brackets. */
    override fun toString(): String = if (isV4) v4Literal(raw) else v6Literal(raw)

    public companion object {
        /** The address in [bytes], 4 for IPv4 or 16 for IPv6, in network byte order. They are copied. */
        public fun of(bytes: ByteArray): PeerAddress {
            require(bytes.size == 4 || bytes.size == 16) { "an address has 4 or 16 bytes, not ${bytes.size}" }
            return PeerAddress(bytes.copyOf())
        }

        private fun v4Literal(b: ByteArray): String =
            "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}"

        private fun v6Literal(b: ByteArray): String {
            // Group into 8 hex words; collapse the single longest run of zero words
            // into "::" (canonical-ish; PeerAddress.parseOrNull accepts it either way).
            val words = IntArray(8) { ((b[it * 2].toInt() and 0xFF) shl 8) or (b[it * 2 + 1].toInt() and 0xFF) }
            // find longest zero run
            var bestStart = -1
            var bestLen = 0
            var i = 0
            while (i < 8) {
                if (words[i] == 0) {
                    var j = i
                    while (j < 8 && words[j] == 0) j++
                    if (j - i > bestLen) { bestLen = j - i; bestStart = i }
                    i = j
                } else i++
            }
            if (bestLen < 2) { bestStart = -1; bestLen = 0 }
            val sb = StringBuilder()
            i = 0
            while (i < 8) {
                if (i == bestStart) {
                    sb.append("::")
                    i += bestLen
                    continue
                }
                if (sb.isNotEmpty() && sb[sb.length - 1] != ':') sb.append(':')
                sb.append(hexWord(words[i]))
                i++
            }
            return if (sb.isEmpty()) "::" else sb.toString()
        }

        private fun hexWord(w: Int): String {
            val digits = "0123456789abcdef"
            val sb = StringBuilder()
            var started = false
            for (shift in intArrayOf(12, 8, 4, 0)) {
                val nib = (w ushr shift) and 0xF
                if (nib != 0 || started || shift == 0) {
                    sb.append(digits[nib])
                    started = true
                }
            }
            return sb.toString()
        }

        /**
         * Parse [host] as a literal IPv4 or IPv6 address, returning `null` if it
         * is neither (e.g. a DNS name). IPv4 is recognised as four
         * dot-separated decimal octets; IPv6 as colon-separated hex groups with
         * optional `::` compression and an optional trailing dotted-quad
         * (IPv4-mapped form).
         */
        public fun parseOrNull(host: String): PeerAddress? {
            if (host.isEmpty()) return null
            // IPv6 literals always contain a ':'; IPv4 never does.
            return if (host.indexOf(':') >= 0) parseV6(host) else parseV4(host)
        }

        private fun parseV4(host: String): PeerAddress? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3) return null
                var v = 0
                for (c in p) {
                    if (c < '0' || c > '9') return null
                    v = v * 10 + (c - '0')
                }
                if (v > 255) return null
                out[i] = v.toByte()
            }
            return PeerAddress(out)
        }

        private fun parseV6(host: String): PeerAddress? {
            // Split off a possible "%zone" scope suffix (ignored for parsing).
            val zoneIdx = host.indexOf('%')
            val text = if (zoneIdx >= 0) host.substring(0, zoneIdx) else host

            val doubleColon = text.indexOf("::")
            if (text.indexOf("::", doubleColon + 1) >= 0) return null // at most one "::"

            val head: String
            val tail: String
            if (doubleColon >= 0) {
                head = text.substring(0, doubleColon)
                tail = text.substring(doubleColon + 2)
            } else {
                head = text
                tail = ""
            }

            val headGroups = if (head.isEmpty()) emptyList() else head.split(':')
            val tailGroups = if (tail.isEmpty()) emptyList() else tail.split(':')

            // The final group of either side may be an embedded IPv4 dotted-quad.
            val headBytes = groupsToBytes(headGroups) ?: return null
            val tailBytes = groupsToBytes(tailGroups) ?: return null

            return if (doubleColon >= 0) {
                val fill = 16 - headBytes.size - tailBytes.size
                if (fill < 0) return null
                val out = ByteArray(16)
                headBytes.copyInto(out, 0)
                tailBytes.copyInto(out, 16 - tailBytes.size)
                PeerAddress(out)
            } else {
                if (headBytes.size != 16) return null
                PeerAddress(headBytes)
            }
        }

        /**
         * Convert a list of IPv6 hex groups (the last of which may itself be a
         * dotted-quad IPv4 literal) into their raw bytes, or `null` on any
         * malformed group.
         */
        private fun groupsToBytes(groups: List<String>): ByteArray? {
            if (groups.isEmpty()) return ByteArray(0)
            val bytes = ArrayList<Byte>(16)
            for (i in groups.indices) {
                val g = groups[i]
                if (i == groups.size - 1 && g.indexOf('.') >= 0) {
                    // embedded IPv4 occupies the final two 16-bit groups
                    val v4 = parseV4(g) ?: return null
                    for (b in v4.bytes) bytes.add(b)
                    continue
                }
                if (g.isEmpty() || g.length > 4) return null
                var v = 0
                for (c in g) {
                    val d = hexDigit(c)
                    if (d < 0) return null
                    v = (v shl 4) or d
                }
                bytes.add((v ushr 8).toByte())
                bytes.add((v and 0xFF).toByte())
            }
            return bytes.toByteArray()
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> 10 + (c - 'a')
            in 'A'..'F' -> 10 + (c - 'A')
            else -> -1
        }
    }
}
