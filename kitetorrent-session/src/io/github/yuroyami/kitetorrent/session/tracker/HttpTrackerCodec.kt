// Derived from libtorrent 2.0.12: src/http_tracker_connection.cpp
// Copyright (c) 2004-2022, Arvid Norberg
// Copyright (c) 2004, Magnus Jonsson
// Copyright (c) 2015, Mikhail Titov
// Copyright (c) 2016-2018, 2020, Alden Torres
// Copyright (c) 2016, Andrei Kurushin
// Copyright (c) 2016-2018, Steven Siloti
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.tracker

import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.alert.TrackerEvent
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.bencode.BdecodeNode
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.addressLiteral
import io.github.yuroyami.kitetorrent.session.net.requireHost
import io.github.yuroyami.kitetorrent.util.UrlEscape

/**
 * The pure, I/O-free half of the BEP-3 / BEP-23 / BEP-48 HTTP tracker protocol,
 * the codec to libtorrent's `http_tracker_connection` (`src/http_tracker_connection.cpp`).
 *
 * Every function here is a total function of its arguments: [buildAnnounceUrl] and
 * [buildScrapeUrl] turn a request plus a base URL into the exact GET URL libtorrent
 * would emit, and [parseAnnounceResponse] / [parseScrapeResponse] turn a bencoded
 * response body into the shared [AnnounceResponse] / [ScrapeResponse] value objects.
 * [HttpTracker] layers ktor's `HttpClient` round-trip on top, so the wire-format
 * logic stays testable without a socket, mirroring how [UdpTrackerCodec] backs
 * `UdpTracker`.
 *
 * libtorrent splits the same work between two free functions in
 * `http_tracker_connection.cpp`: `http_tracker_connection::start()` bakes the query
 * string, and `parse_tracker_response()` decodes the reply. The faithful details
 * preserved here are:
 *
 *  - `info_hash` / `peer_id` are percent-encoded over their **raw 20 bytes** with
 *    [UrlEscape.escapeString] (libtorrent `escape_string({...data(), 20})`), which
 *    keeps only `-_!.~*()` and alphanumerics and lower-cases its hex digits.
 *  - the fixed announce tail is
 *    `&port&uploaded&downloaded&left&corrupt&key=%08X&event&numwant&compact=1&no_peer_id=1`,
 *    with `key` as **upper-case** 8-digit hex (the lone `%08X` in libtorrent's
 *    `snprintf`) and `event` omitted entirely when it is [TrackerEvent.NONE].
 *  - the `event` token strings are `completed|started|stopped|paused`, selected by
 *    `event_string[event - 1]`, i.e. by the enum's wire [code][TrackerEvent.code],
 *    not by declaration order.
 *  - a scrape URL is the announce URL with the **last** path segment `announce`
 *    rewritten to `scrape` (libtorrent finds the first `"announce"` substring; we
 *    match the path component to avoid mangling a host like `announce.tracker.tld`),
 *    failing with [LibtorrentError.SCRAPE_NOT_AVAILABLE] when there is none.
 *  - the response parser defaults `interval` to 1800 and `min interval` to 30,
 *    surfaces `failure reason` as [LibtorrentError.TRACKER_FAILURE], accepts both the
 *    BEP-23 compact 6-byte `peers` string and the BEP-3 dict-model `peers` list, and
 *    also reads the 18-byte compact `peers6` string.
 */
internal object HttpTrackerCodec {

    /**
     * How many peers are taken from each list in an answer. We ask for 200, and a session connects to far
     * fewer, so a longer list is either a mistake or an attempt to fill our memory.
     */
    const val MAX_PEERS = 1000

    /**
     * The BEP-15 / HTTP event token for each [TrackerEvent], or `null` for
     * [TrackerEvent.NONE] (which libtorrent omits from the query string entirely).
     * libtorrent's table is `{"completed", "started", "stopped", "paused"}` indexed
     * by `event - 1`; keying off [TrackerEvent.code] reproduces exactly that mapping.
     */
    private fun eventToken(event: TrackerEvent): String? = event.takeIf { it != TrackerEvent.NONE }?.label

    /**
     * Build the announce GET URL for [req] against the tracker's [announceUrl],
     * porting the query-string assembly in `http_tracker_connection::start()`.
     *
     * The first parameter is joined with `?` or, if [announceUrl] already carries a
     * query string, `&`. This is exactly libtorrent's `url.find('?')` test. `compact=1` and
     * `no_peer_id=1` are always sent (BEP-23); `key` is emitted as upper-case
     * `%08X`; `corrupt` is sent as `0` to match libtorrent's always-present field.
     *
     * @throws IllegalArgumentException if the info-hash or peer-id is not 20 bytes.
     */
    fun buildAnnounceUrl(announceUrl: String, req: AnnounceRequest): String {
        val infoHash = req.infoHash.toByteArray()
        val peerId = req.peerId.toByteArray()
        require(infoHash.size == 20) { "info_hash must be 20 bytes, was ${infoHash.size}" }
        require(peerId.size == 20) { "peer_id must be 20 bytes, was ${peerId.size}" }

        val sb = StringBuilder(announceUrl.length + 256)
        sb.append(announceUrl)
        sb.append(if (announceUrl.indexOf('?') >= 0) '&' else '?')

        // info_hash + peer_id: percent-encode the RAW 20 bytes (libtorrent
        // escape_string({data(), 20})), lower-case hex per UrlEscape.
        sb.append("info_hash=").append(UrlEscape.escapeString(infoHash))
        sb.append("&peer_id=").append(UrlEscape.escapeString(peerId))

        sb.append("&port=").append(req.port)
        sb.append("&uploaded=").append(req.uploaded)
        sb.append("&downloaded=").append(req.downloaded)
        sb.append("&left=").append(req.left)
        sb.append("&corrupt=0")
        sb.append("&key=").append(upperHex8(req.key))

        eventToken(req.event)?.let { sb.append("&event=").append(it) }

        sb.append("&numwant=").append(req.numWant)
        sb.append("&compact=1")
        sb.append("&no_peer_id=1")

        // echo the tracker-supplied "tracker id" on subsequent announces, exactly as
        // http_tracker_connection::start() appends "&trackerid=" + escape_string(...)
        // when tracker_req().trackerid is non-empty. The value is percent-escaped over
        // its raw bytes like every other binary-ish field.
        if (req.trackerId.isNotEmpty()) {
            sb.append("&trackerid=").append(UrlEscape.escapeString(req.trackerId.encodeToByteArray()))
        }
        return sb.toString()
    }

    /**
     * Build the scrape GET URL for [infoHashes] against the tracker's [announceUrl],
     * porting `http_tracker_connection::start()`'s `announce`→`scrape` rewrite plus
     * the BEP-48 multi-`info_hash` query.
     *
     * @throws TorrentException with [LibtorrentError.SCRAPE_NOT_AVAILABLE] if the URL
     *   path has no `announce` segment to rewrite.
     * @throws IllegalArgumentException if any info-hash is not 20 bytes.
     */
    fun buildScrapeUrl(announceUrl: String, infoHashes: List<Sha1Hash>): String {
        val scrapeBase = announceToScrape(announceUrl)
            ?: throw TorrentException(LibtorrentError.SCRAPE_NOT_AVAILABLE)

        val sb = StringBuilder(scrapeBase.length + infoHashes.size * 64)
        sb.append(scrapeBase)
        var sep = if (scrapeBase.indexOf('?') >= 0) '&' else '?'
        for (h in infoHashes) {
            val bytes = h.toByteArray()
            require(bytes.size == 20) { "info_hash must be 20 bytes, was ${bytes.size}" }
            sb.append(sep).append("info_hash=").append(UrlEscape.escapeString(bytes))
            sep = '&'
        }
        return sb.toString()
    }

    /**
     * Rewrite the announce URL's last `announce` path segment to `scrape`, returning
     * `null` when the path contains no such segment.
     *
     * libtorrent does a blunt `url.find("announce")` substring replace; we constrain
     * the match to a whole path component (between the host and any `?`/`#`) so a
     * tracker hosted at e.g. `http://announce.example.com/x/announce` rewrites only
     * the trailing segment, not the hostname.
     */
    fun announceToScrape(announceUrl: String): String? {
        // isolate the path+query+fragment, leaving the scheme://authority prefix alone
        val schemeEnd = announceUrl.indexOf("://")
        val authorityStart = if (schemeEnd >= 0) schemeEnd + 3 else 0
        val pathStart = announceUrl.indexOf('/', authorityStart)
        if (pathStart < 0) return null

        val queryStart = announceUrl.indexOfFirst(pathStart) { it == '?' || it == '#' }
        val pathEnd = if (queryStart < 0) announceUrl.length else queryStart
        val path = announceUrl.substring(pathStart, pathEnd)

        // find the last segment and require it to begin with "announce"
        val lastSlash = path.lastIndexOf('/')
        val segStart = lastSlash + 1
        val segment = path.substring(segStart)
        if (!segment.startsWith("announce")) return null

        val rewrittenPath = path.substring(0, segStart) + "scrape" + segment.substring("announce".length)
        return announceUrl.substring(0, pathStart) + rewrittenPath + announceUrl.substring(pathEnd)
    }

    /**
     * Parse a bencoded announce response [bytes] into an [AnnounceResponse], porting
     * `parse_tracker_response()` (the non-scrape branch).
     *
     * Defaults `interval` to 1800 and `seeders`/`leechers` (libtorrent
     * `complete`/`incomplete`) to `-1` when absent. Both peer encodings are handled:
     * the BEP-23 compact 6-byte `peers` string and the BEP-3 dict-model `peers` list
     * (`ip`/`port`, ignoring `peer id`); the 18-byte compact `peers6` string is also
     * read and its endpoints appended.
     *
     * @throws TorrentException [LibtorrentError.INVALID_TRACKER_RESPONSE] if the body
     *   is not a bencoded dictionary, or [LibtorrentError.TRACKER_FAILURE] if the
     *   tracker returned a `failure reason` (its text is available via the thrown
     *   [TrackerFailure], a subclass that carries the reason).
     */
    fun parseAnnounceResponse(bytes: ByteArray): AnnounceResponse {
        val root = decodeDict(bytes)

        val interval = AnnounceInterval.clamp(
            root.dictFindIntValue("interval", AnnounceResponse.DEFAULT_INTERVAL.toLong()),
        )
        // A refusal has an interval as well: how long to stay away, or half an hour like in libtorrent.
        root.dictFindString("failure reason").let { failure ->
            if (failure.isValid) throw TrackerFailure(shortText(failure), interval)
        }
        // BEP-3 "min interval"; libtorrent defaults it to 30s when absent
        // (resp.min_interval = e.dict_find_int_value("min interval", 30)).
        val minInterval = AnnounceInterval.clampMinimum(
            root.dictFindIntValue("min interval", AnnounceResponse.DEFAULT_MIN_INTERVAL.toLong()),
        )
        val seeders = count(root, "complete")
        val leechers = count(root, "incomplete")

        // the optional "tracker id" we must echo on the next announce (resp.trackerid).
        val trackerIdNode = root.dictFindString("tracker id")
        val trackerId = if (trackerIdNode.isValid) trackerIdNode.stringValue() else ""

        val peers = ArrayList<HostPort>()
        decodePeers(root.dictFind("peers"), peers)
        decodeCompactPeers6(root.dictFindString("peers6"), peers)

        return AnnounceResponse(
            interval = interval,
            leechers = leechers,
            seeders = seeders,
            peers = peers,
            minInterval = minInterval,
            trackerId = trackerId,
            warning = root.dictFindString("warning message").let { if (it.isValid) shortText(it) else "" },
            externalIp = root.dictFindStringBytes("external ip")?.takeIf { it.size == 4 || it.size == 16 }?.let(::addressLiteral).orEmpty(),
        )
    }

    /**
     * Parse a bencoded scrape response [bytes], porting the scrape branch of
     * `parse_tracker_response()`: descend `files` → `<20-byte info-hash>` and read
     * `complete` / `downloaded` / `incomplete` (each defaulting to `-1`).
     *
     * The result has those of [infoHashes] that the tracker says something about. The
     * reply is decoded and gone through once, however many there are.
     *
     * @throws TorrentException [LibtorrentError.INVALID_TRACKER_RESPONSE] (non-dict
     *   body), [LibtorrentError.TRACKER_FAILURE] (`failure reason`) or
     *   [LibtorrentError.INVALID_FILES_ENTRY] (no `files` dict).
     */
    fun parseScrapeResponse(bytes: ByteArray, infoHashes: Collection<Sha1Hash>): Map<Sha1Hash, ScrapeResponse> {
        val root = decodeDict(bytes)

        root.dictFindString("failure reason").let { failure ->
            if (failure.isValid) throw TrackerFailure(shortText(failure))
        }

        val files = root.dictFindDict("files")
        if (!files.isValid) throw TorrentException(LibtorrentError.INVALID_FILES_ENTRY)

        val wanted = infoHashes.toHashSet()
        val out = HashMap<Sha1Hash, ScrapeResponse>()
        for (i in 0 until files.dictSize()) {
            if (out.size == wanted.size) break
            // the key is the raw 20-byte info-hash, NOT its hex form (BEP-48).
            val (key, entry) = files.dictAt(i)
            if (key.size != 20 || entry.type != BdecodeNode.Kind.DICT) continue
            val hash = Sha1Hash.of(key)
            if (hash !in wanted || hash in out) continue
            out[hash] = ScrapeResponse(
                seeders = count(entry, "complete"),
                completed = count(entry, "downloaded"),
                leechers = count(entry, "incomplete"),
            )
        }
        return out
    }

    // --- helpers -------------------------------------------------------------

    /** A swarm count, or -1 when it is missing or makes no sense. */
    private fun count(dict: BdecodeNode, key: String): Int {
        val value = dict.dictFindIntValue(key, -1L)
        return if (value < 0) -1 else value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun decodeDict(bytes: ByteArray): BdecodeNode {
        val root = try {
            Bdecode.decodePrefix(bytes, BdecodeLimits.TRACKER).node
        } catch (_: BdecodeException) {
            throw TorrentException(LibtorrentError.INVALID_TRACKER_RESPONSE)
        }
        if (root.type != BdecodeNode.Kind.DICT) {
            throw TorrentException(LibtorrentError.INVALID_TRACKER_RESPONSE)
        }
        return root
    }

    /**
     * Decode the `peers` member into [out]. A string member is the BEP-23 compact
     * 6-byte form; a list member is the BEP-3 dict model. Anything else is ignored
     * (libtorrent clears the node), matching `parse_tracker_response()`.
     */
    private fun decodePeers(node: BdecodeNode, out: MutableList<HostPort>) {
        when (node.type) {
            BdecodeNode.Kind.STRING -> decodeCompactPeers4(node, out)
            BdecodeNode.Kind.LIST -> {
                for (i in 0 until minOf(node.listSize(), MAX_PEERS)) {
                    decodeDictPeer(node.listAt(i))?.let(out::add)
                }
            }
            else -> { /* no peers / unsupported: ignore */ }
        }
    }

    /** BEP-23 compact IPv4 peers: consecutive 4-byte IP + 2-byte big-endian port. */
    private fun decodeCompactPeers4(node: BdecodeNode, out: MutableList<HostPort>) {
        val b = node.stringBytes()
        var i = 0
        while (i + 6 <= b.size && i / 6 < MAX_PEERS) {
            val host = "${b[i].toInt() and 0xFF}.${b[i + 1].toInt() and 0xFF}." +
                "${b[i + 2].toInt() and 0xFF}.${b[i + 3].toInt() and 0xFF}"
            val port = ((b[i + 4].toInt() and 0xFF) shl 8) or (b[i + 5].toInt() and 0xFF)
            if (port != 0) out.add(HostPort(host, port))
            i += 6
        }
    }

    /** Compact IPv6 peers (`peers6`): consecutive 16-byte IP + 2-byte big-endian port. */
    private fun decodeCompactPeers6(node: BdecodeNode, out: MutableList<HostPort>) {
        if (node.type != BdecodeNode.Kind.STRING) return
        val b = node.stringBytes()
        var i = 0
        while (i + 18 <= b.size && i / 18 < MAX_PEERS) {
            val sb = StringBuilder(39)
            for (group in 0 until 8) {
                if (group > 0) sb.append(':')
                val hi = b[i + group * 2].toInt() and 0xFF
                val lo = b[i + group * 2 + 1].toInt() and 0xFF
                sb.append(((hi shl 8) or lo).toString(16))
            }
            val port = ((b[i + 16].toInt() and 0xFF) shl 8) or (b[i + 17].toInt() and 0xFF)
            if (port != 0) out.add(HostPort(sb.toString(), port))
            i += 18
        }
    }

    /**
     * Extract one dict-model peer (`extract_peer_info`): requires string `ip` and int
     * `port`; the optional `peer id` is ignored since the shared [HostPort] does
     * not carry it. Returns `null` for a malformed entry (libtorrent skips it).
     */
    private fun decodeDictPeer(node: BdecodeNode): HostPort? {
        if (node.type != BdecodeNode.Kind.DICT) return null
        val ip = node.dictFindString("ip")
        val port = node.dictFindInt("port")
        if (!ip.isValid || ip.stringLength() == 0 || !port.isValid) return null
        if (port.intValue() !in 1L..0xffffL) return null
        val host = ip.stringValue()
        if (runCatching { requireHost(host) }.isFailure) return null
        return HostPort(host, port.intValue().toInt())
    }

    /** Format [v]'s low 32 bits as upper-case 8-digit hex, the `key=%08X` field. */
    private fun upperHex8(v: Int): String {
        val hex = (v.toLong() and 0xFFFFFFFFL).toString(16).uppercase()
        return if (hex.length >= 8) hex else "0".repeat(8 - hex.length) + hex
    }

    /** What a tracker says to people. It goes into alerts and logs, and an answer may be megabytes long. */
    private fun shortText(node: BdecodeNode): String = node.stringValue().take(MAX_TEXT)

    /** How many characters are kept of a text that a tracker sends for people to read. */
    internal const val MAX_TEXT = 1_000

    /** `indexOf` over a predicate starting at [from]; -1 if no char matches. */
    private inline fun String.indexOfFirst(from: Int, predicate: (Char) -> Boolean): Int {
        var i = from
        while (i < length) {
            if (predicate(this[i])) return i
            i++
        }
        return -1
    }
}

/**
 * Thrown when a tracker returns a `failure reason` member (BEP-3), the typed
 * counterpart of libtorrent setting `resp.failure_reason` and raising the
 * `errors::tracker_failure` code. Carries both the human-readable [reason] text the
 * tracker sent and the corresponding [error] code ([LibtorrentError.TRACKER_FAILURE]),
 * so a caller can surface the message or branch on the code uniformly with the
 * plain [TorrentException]s this codec also throws.
 *
 * (It is a distinct [Exception] rather than a subclass of [TorrentException], which
 * the core declares `final`; the [error] property gives the same code access.)
 *
 * @property reason the failure text the tracker sent.
 * @property retrySecs how long to wait at least before the next announce, or 0 if the tracker did not say.
 * @property error always [LibtorrentError.TRACKER_FAILURE].
 */
internal class TrackerFailure(val reason: String, val retrySecs: Int = 0) : KiteTorrentException(reason) {
    val error: LibtorrentError get() = LibtorrentError.TRACKER_FAILURE
}
