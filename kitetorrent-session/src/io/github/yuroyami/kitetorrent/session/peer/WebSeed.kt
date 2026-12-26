// Derived from libtorrent 2.0.12: src/file_storage.cpp, src/web_connection_base.cpp, src/web_peer_connection.cpp
// Copyright (c) 2006-2022, Arvid Norberg
// Copyright (c) 2009, Georg Rudoy
// Copyright (c) 2016-2020, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016, Falcosc
// Copyright (c) 2016-2019, Steven Siloti
// Copyright (c) 2017, Pavel Pimenov
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2021, Dmtry Soloviev
// Copyright (c) 2022, Konstantin Morozov
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.peer

import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.HttpKeeper
import io.github.yuroyami.kitetorrent.session.net.Traffic
import io.github.yuroyami.kitetorrent.session.net.UrlRules
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.util.UrlEscape
import io.ktor.client.HttpClient
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.io.IOException

/**
 * One HTTP byte range to fetch from a web seed: the fully-qualified [url] plus an
 * **inclusive** `[firstByte, lastByte]` interval, ready to drop straight into a
 * `Range: bytes=$firstByte-$lastByte` header.
 *
 * This is the pure, network-free output of [WebSeed.rangesFor]. See that function for
 * how a BitTorrent `(piece, offset, length)` request becomes a list of these.
 */
internal data class HttpRange(
    /** Absolute URL of the file this range lives in. */
    val url: String,
    /** First byte of the range *within that file* (0-based, inclusive). */
    val firstByte: Long,
    /** Last byte of the range *within that file* (inclusive), i.e. `offset + size - 1`. */
    val lastByte: Long,
    /** True for a BEP-47 padding file, which is all zeroes and is not on the server. */
    val isPadding: Boolean = false,
    /** The size of the whole file. */
    val fileSize: Long = lastByte + 1,
) {
    /** Number of bytes this range covers. */
    val length: Long get() = lastByte - firstByte + 1

    /** The HTTP/1.1 byte-range spec value, e.g. `bytes=0-16383` (RFC 7233 §2.1). */
    val rangeHeaderValue: String get() = "bytes=$firstByte-$lastByte"

    /** True if [contentRange], as in `bytes 0-16383/20000`, is this range. */
    internal fun isDescribedBy(contentRange: String): Boolean {
        val value = contentRange.trim()
        if (!value.startsWith("bytes ", ignoreCase = true)) return false
        val total = value.substringAfter('/', "").trim()
        return value.substring(6).substringBefore('/').trim() == "$firstByte-$lastByte" &&
            (total == "*" || total == fileSize.toString())
    }
}

/**
 * A BEP-19 *web seed* (`url-list`, "GetRight" style): a plain HTTP(S) server that
 * hosts the torrent's files so a client can download them with ordinary ranged GETs
 * instead of the BitTorrent wire protocol.
 *
 * Coroutine port of libtorrent's `web_peer_connection` (src/web_peer_connection.cpp)
 * and its base `web_connection_base` (src/web_connection_base.cpp). libtorrent runs a
 * web seed as a full pseudo-`peer_connection`: it fabricates a have-all bitfield,
 * lets the normal piece picker schedule blocks, then in `write_request` turns each
 * BitTorrent block request into one or more HTTP `GET … Range: bytes=a-b` requests, one
 * per file the block overlaps, and re-assembles the response bytes back into the piece.
 * This class is that request mapping and the checks on the answers. `TorrentSession` does the
 * scheduling: it picks the blocks to ask for and stores what comes back, as it does for a peer.
 *
 * **URL construction** mirrors `web_peer_connection`'s constructor and `write_request`:
 *  - **Single-file torrent**: the file *is* the torrent. libtorrent uses the seed URL
 *    as-is, except when the URL ends in `/` it appends the (already-encoded) torrent
 *    name (web_peer_connection.cpp:108-121). So here, [baseUrl] ending in `/` →
 *    `baseUrl + escapedName`, otherwise [baseUrl] verbatim.
 *  - **Multi-file torrent**: the seed URL is a directory. libtorrent ensures a
 *    trailing slash (web_peer_connection.cpp:101-107) then appends each file's
 *    percent-encoded path (`escape_file_path`, web_peer_connection.cpp:497), which starts
 *    with the torrent's name. So here, as BEP 19 has it, each URL is
 *    `baseUrl(/) + escapePath(name/dir/file)`.
 *
 * **Block → range mapping** ([rangesFor]) reproduces `file_storage::map_block`
 * (src/file_storage.cpp:485): the request's absolute torrent offset is
 * `piece * pieceLength + offset`, and the run of `length` bytes is sliced at file
 * boundaries, yielding one [HttpRange] per file touched. A block that straddles a
 * file boundary therefore produces multiple ranges, fetched and concatenated in
 * order. libtorrent does the same: it issues multiple `GET`s and joins the payloads.
 *
 * A server is only believed when it sends exactly the bytes that were asked for. A single [WebSeed]
 * may be shared across coroutines. It keeps connections and the results of redirects, so [close] it.
 *
 * BEP 17 seeds (`httpseeds`) are a different protocol that hardly any server speaks. They are kept
 * in the metadata and never contacted.
 *
 * @param baseUrl the web-seed URL from the torrent's `url-list`.
 * @param torrent the parsed torrent whose files this seed serves.
 */
internal class WebSeed internal constructor(
    private val fetcher: HttpFetcher,
    baseUrl: String,
    private val torrent: TorrentInfo,
    private val timeoutMs: () -> Long,
) {
    private val keeper = HttpKeeper()

    /** Where a URL has led to lately, and until when that counts. */
    private class Moved(val to: String, val since: TimeMark)

    private val moved = MutableStateFlow(emptyMap<String, Moved>())

    /** Close the connections that nobody uses now. */
    fun closeIdle() = keeper.closeIdle()

    /** Close all connections as soon as nobody uses them. */
    fun close() = keeper.close()

    /**
     * A seed for use without an engine. Its URL is not trusted, so only public addresses are
     * contacted unless [allowPrivateAddresses] is set.
     *
     * @param client the ktor [HttpClient] (engine chosen by the caller: CIO on JVM/Android, Darwin on iOS).
     */
    constructor(
        client: HttpClient,
        baseUrl: String,
        torrent: TorrentInfo,
        allowPrivateAddresses: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ) : this(HttpFetcher(client, network = null) { UrlRules(publicOnly = !allowPrivateAddresses) }, baseUrl, torrent, { timeoutMs })

    /**
     * The seed URL, normalised once up-front the way libtorrent does in the
     * `web_peer_connection` constructor: a trailing slash is ensured for the
     * multi-file case (so file paths append cleanly), and for a single-file torrent a
     * `/`-terminated URL gets the escaped torrent name appended.
     */
    val url: String = WebSeedMapper.normalizeBaseUrl(baseUrl, torrent)

    /**
     * Map a BitTorrent block request to the list of HTTP byte ranges that satisfy it.
     * This is the pure, network-free core of [fetchBlock]. It delegates to [WebSeedMapper],
     * the testable port of the URL + `Range` computation in
     * `web_peer_connection::write_request` together with `file_storage::map_block`.
     *
     * The request covers `length` bytes starting at absolute torrent offset
     * `piece * pieceLength + offset`. For a single-file torrent that is a single range
     * against [url]. For a multi-file torrent the span is cut at every file boundary
     * it crosses, producing one [HttpRange] per file (so a boundary-straddling block
     * yields ≥2 ranges); the per-byte offsets in each range are *file-relative*, as
     * HTTP `Range` demands.
     *
     * Padding files (BEP-47) are listed too, marked as [HttpRange.isPadding]. They hold nothing but
     * zeroes and no server has them, so [fetchBlock] fills them in.
     *
     * @throws IllegalArgumentException on an out-of-range or negative request.
     */
    fun rangesFor(piece: Int, offset: Int, length: Int): List<HttpRange> =
        WebSeedMapper.rangesFor(torrent, url, piece, offset, length)

    /**
     * Fetch one BitTorrent block (`length` bytes at `(piece, offset)`) from this web
     * seed, issuing a ranged HTTP `GET` per file the block overlaps ([rangesFor]) and
     * concatenating the bodies in order. Mirrors how `web_peer_connection` re-assembles
     * `incoming_payload` fragments into a single block.
     *
     * @return exactly [length] bytes.
     * @throws TorrentException if the server answers with anything other than the requested range.
     */
    suspend fun fetchBlock(piece: Int, offset: Int, length: Int): ByteArray {
        val ranges = rangesFor(piece, offset, length)
        ranges.singleOrNull()?.takeIf { !it.isPadding }?.let { return fetchRange(it) }
        val out = ByteArray(length)
        var at = 0
        for (range in ranges) {
            if (!range.isPadding) fetchRange(range).copyInto(out, at)
            at += range.length.toInt()
        }
        return out
    }

    /**
     * Download an entire piece by fetching it as a single contiguous block (offset 0,
     * the full [TorrentInfo.storage] piece size). The final piece is shorter than
     * [TorrentInfo.pieceLength]; [io.github.yuroyami.kitetorrent.torrent.FileStorage.pieceSize]
     * gives the exact length. Multi-file pieces still fan out to per-file ranges
     * inside [fetchBlock].
     */
    suspend fun downloadPiece(piece: Int): ByteArray =
        fetchBlock(piece, 0, torrent.storage.pieceSize(piece))

    /** Fetch one [range], and accept nothing but exactly that range. */
    private suspend fun fetchRange(range: HttpRange): ByteArray {
        val known = moved.value[range.url]?.takeIf { it.since.elapsedNow() < MOVED_FOR }
        if (known != null) {
            try {
                return fetchRange(range, known.to)
            } catch (_: TorrentException) {
                // such an address may only work for a while
            } catch (_: IOException) {
            }
            moved.update { it - range.url }
        }
        return fetchRange(range, range.url)
    }

    private suspend fun fetchRange(range: HttpRange, url: String): ByteArray {
        val idle = timeoutMs()
        val answer = fetcher.fetch(
            url,
            Traffic.WEB_SEED,
            maxBytes = range.length.toInt(),
            timeoutMs = idle * MAX_IDLE_TIMES,
            idleTimeoutMs = idle,
            headers = mapOf("Range" to range.rangeHeaderValue),
            keeper = keeper,
        )
        val matches = when (answer.status) {
            206 -> answer.headers["content-range"]?.let(range::isDescribedBy) == true
            // The whole file, which is as good if the whole file is what was asked for. A longer
            // one would not have fit into maxBytes.
            200 -> range.firstByte == 0L
            else -> throw TorrentException(LibtorrentError.HTTP_ERROR)
        }
        if (!matches || answer.body.size.toLong() != range.length) throw TorrentException(LibtorrentError.INVALID_RANGE)
        if (answer.url != url) {
            moved.update { before ->
                (if (before.size < MAX_MOVED) before else emptyMap()) + (range.url to Moved(answer.url, TimeSource.Monotonic.markNow()))
            }
        }
        return answer.body
    }

    companion object {
        /** How long a server may send nothing: `urlseed_timeout`'s default. */
        const val DEFAULT_TIMEOUT_MS = 20_000L

        /** One that sends a little now and then gets this many times as long for a whole request. */
        private const val MAX_IDLE_TIMES = 10

        /** How long the result of a redirect is used. */
        private val MOVED_FOR = 5.minutes
        private const val MAX_MOVED = 200
    }
}

/**
 * The pure, network-free URL + byte-range arithmetic behind [WebSeed], factored out
 * so it can be tested without constructing an [HttpClient] (which needs a platform
 * engine absent from the common test source set). Direct port of the relevant parts
 * of `web_peer_connection` (src/web_peer_connection.cpp) and `file_storage::map_block`
 * (src/file_storage.cpp).
 */
internal object WebSeedMapper {

    /**
     * Normalise the seed URL exactly as the `web_peer_connection` constructor does
     * (web_peer_connection.cpp:99-121). See [WebSeed.url].
     */
    fun normalizeBaseUrl(baseUrl: String, torrent: TorrentInfo): String {
        if (torrent.storage.isSingleFile) {
            // single-file: a URL ending in '/' is missing the filename, so append the
            // escaped torrent name (web_peer_connection.cpp:117-120). The torrent name
            // itself is the single file's name.
            return if (baseUrl.endsWith("/")) baseUrl + UrlEscape.escapePath(torrent.name) else baseUrl
        }
        // multi-file: the URL is a directory; ensure a trailing slash so file paths
        // append cleanly (ensure_trailing_slash, web_peer_connection.cpp:105-106).
        return if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
    }

    /**
     * Slice a `(piece, offset, length)` BitTorrent request into per-file HTTP ranges.
     * [normalizedUrl] is the already-[normalizeBaseUrl]'d seed URL. See
     * [WebSeed.rangesFor] for the full contract.
     */
    fun rangesFor(
        torrent: TorrentInfo,
        normalizedUrl: String,
        piece: Int,
        offset: Int,
        length: Int,
    ): List<HttpRange> {
        require(piece >= 0 && piece < torrent.numPieces) {
            "piece $piece out of range [0,${torrent.numPieces})"
        }
        require(offset >= 0) { "negative offset $offset" }
        require(length >= 0) { "negative length $length" }
        if (length == 0) return emptyList()

        // Absolute offset of the request within the torrent's concatenated byte
        // stream. See file_storage.cpp:499 (piece * piece_length + offset).
        val absStart = piece.toLong() * torrent.pieceLength + offset
        require(absStart + length <= torrent.totalSize) {
            "request [$absStart,${absStart + length}) past torrent end ${torrent.totalSize}"
        }

        val files = torrent.files

        // Single-file fast path. libtorrent special-cases this (web_peer_connection
        // .cpp:421): the whole request is one range against the single file URL, whose
        // byte offsets ARE the torrent offsets.
        if (torrent.storage.isSingleFile) {
            return listOf(HttpRange(normalizedUrl, absStart, absStart + length - 1, fileSize = torrent.totalSize))
        }

        // Multi-file: walk the file list, slicing the [absStart, absStart+length) span
        // at file boundaries. This is the loop in file_storage::map_block (file_storage.cpp
        // :507-531). `files` are in canonical order with monotonically increasing
        // offsets, so a linear scan from the file containing absStart suffices.
        val out = ArrayList<HttpRange>()
        var remaining = length.toLong()
        var cursor = absStart
        // find the first file the request starts in (largest offset <= cursor)
        var i = files.indexOfLast { it.offset <= cursor }
        if (i < 0) i = 0
        while (remaining > 0 && i < files.size) {
            val file = files[i]
            val fileEnd = file.offset + file.size
            if (cursor < fileEnd) {
                val inFileStart = cursor - file.offset
                val take = minOf(file.size - inFileStart, remaining)
                out.add(
                    HttpRange(
                        url = normalizedUrl + UrlEscape.escapePath(file.path),
                        firstByte = inFileStart,
                        lastByte = inFileStart + take - 1,
                        isPadding = file.isPadFile,
                        fileSize = file.size,
                    ),
                )
                cursor += take
                remaining -= take
            }
            i++
        }
        return out
    }
}
