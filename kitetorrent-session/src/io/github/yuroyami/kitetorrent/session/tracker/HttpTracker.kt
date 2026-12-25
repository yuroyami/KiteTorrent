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

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.session.net.HttpFetcher
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.Traffic
import io.github.yuroyami.kitetorrent.session.net.UrlRules
import io.ktor.client.HttpClient

/**
 * HTTP(S) tracker client, the network half of libtorrent's `http_tracker_connection`. The
 * protocol itself, meaning the announce URL and the bencoded answer, is in `HttpTrackerCodec`.
 *
 * Tracker URLs come out of torrent files, so they are not trusted. A request goes only to public
 * addresses unless `allowPrivateAddresses` is set, and an answer may take up to
 * `maxResponseBytes` and has to be complete within `timeoutMs`.
 *
 * [io.github.yuroyami.kitetorrent.session.engine.KiteTorrentEngine] makes its own out of the
 * client and the settings it is given, so an application needs this class only to talk to a
 * tracker without an engine.
 *
 * It closes nothing: `client` and `network` stay yours.
 *
 * @param client does the `https` requests, and the `http` ones when there is no `network`. The
 *   application picks its engine, such as CIO on the JVM and Darwin on iOS.
 * @param network when set, `http` requests use it and so go through its proxy.
 * @param clientUsesProxy set this when `client` itself goes through a proxy. `https` requests are
 *   refused without it while `network` has a proxy to use.
 */
@InternalKiteTorrentApi
public class HttpTracker(
    internal val client: HttpClient? = null,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val network: NetworkRuntime? = null,
    internal val clientUsesProxy: Boolean = false,
    private val allowPrivateAddresses: Boolean = false,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private var fetcher = HttpFetcher(client, network, clientUsesProxy) { UrlRules(publicOnly = !allowPrivateAddresses) }

    /** This tracker with an engine's connections and rules in place of its own. */
    internal fun through(engine: NetworkRuntime, userAgent: () -> String, rules: () -> UrlRules): HttpTracker =
        HttpTracker(client, maxResponseBytes, engine, clientUsesProxy, allowPrivateAddresses, timeoutMs).also {
            it.fetcher = HttpFetcher(client, engine, clientUsesProxy, userAgent, rules)
        }

    /**
     * Announce to [announceUrl] and parse the swarm response.
     *
     * @throws kotlinx.io.IOException if the URL may not be opened.
     * @throws TorrentException if the answer is an error, malformed, too large or too late.
     * @throws io.github.yuroyami.kitetorrent.KiteTorrentException if the tracker refuses the announce.
     */
    public suspend fun announce(announceUrl: String, req: AnnounceRequest): AnnounceResponse =
        HttpTrackerCodec.parseAnnounceResponse(fetch(HttpTrackerCodec.buildAnnounceUrl(announceUrl, req)))

    /**
     * Scrape swarm stats for [infoHashes] from the tracker behind [announceUrl]. Those that the
     * tracker does not know are not in the result, and neither is any if it cannot be scraped.
     *
     * Trackers limit how many they answer at once and how long a URL may be. So each request asks
     * for up to [MAX_HASHES_PER_SCRAPE], and more than that take several requests, one by one. If
     * one of them fails, all of this does.
     *
     * @throws kotlinx.io.IOException if the URL may not be opened.
     * @throws TorrentException if the answer is an error, malformed, too large or too late.
     * @throws io.github.yuroyami.kitetorrent.KiteTorrentException if the tracker refuses the scrape.
     */
    public suspend fun scrape(announceUrl: String, infoHashes: List<Sha1Hash>): Map<Sha1Hash, ScrapeResponse> {
        if (HttpTrackerCodec.announceToScrape(announceUrl) == null) return emptyMap()
        val out = HashMap<Sha1Hash, ScrapeResponse>()
        for (some in infoHashes.distinct().chunked(MAX_HASHES_PER_SCRAPE)) {
            out += HttpTrackerCodec.parseScrapeResponse(fetch(HttpTrackerCodec.buildScrapeUrl(announceUrl, some)), some)
        }
        return out
    }

    private suspend fun fetch(url: String): ByteArray {
        val answer = fetcher.fetch(url, Traffic.TRACKER, maxResponseBytes, timeoutMs)
        if (!answer.isSuccess) throw TorrentException(LibtorrentError.HTTP_ERROR)
        return answer.body
    }

    public companion object {
        /** Default response-body cap: 2 MiB, libtorrent's `max_http_recv_buffer_size` default. */
        public const val DEFAULT_MAX_RESPONSE_BYTES: Int = 2 * 1024 * 1024

        /** What opentracker allows, and a URL of less than 5 KB. */
        public const val MAX_HASHES_PER_SCRAPE: Int = 64

        /** The time for a whole request, redirects included: `tracker_completion_timeout`'s default. */
        public const val DEFAULT_TIMEOUT_MS: Long = 30_000L
    }
}
