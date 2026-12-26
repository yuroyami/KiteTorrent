// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session

import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.bencode.Bdecode
import io.github.yuroyami.kitetorrent.bencode.BdecodeLimits
import io.github.yuroyami.kitetorrent.dht.DhtMessage
import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.extensions.UtMetadata
import io.github.yuroyami.kitetorrent.extensions.UtPex
import io.github.yuroyami.kitetorrent.session.net.HttpUrl
import io.github.yuroyami.kitetorrent.session.net.Upnp
import io.github.yuroyami.kitetorrent.session.tracker.HttpTrackerCodec
import io.github.yuroyami.kitetorrent.session.tracker.UdpTrackerCodec
import io.github.yuroyami.kitetorrent.torrent.MagnetUri
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo
import io.github.yuroyami.kitetorrent.torrent.resume.ResumeData
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The work of a parser must not grow faster than its input. The fuzzer cannot see that, because its inputs are short. */
class LargestInputTest {
    private class Parser(val name: String, val maxBytes: Int, val parse: (ByteArray) -> Unit)

    private val parsers = listOf(
        Parser("torrent", 4 shl 20) { TorrentInfo.parse(it) },
        Parser("resume", 4 shl 20) { ResumeData.read(it) },
        Parser("announce", 2 shl 20) { HttpTrackerCodec.parseAnnounceResponse(it) },
        Parser("scrape", 2 shl 20) { HttpTrackerCodec.parseScrapeResponse(it, emptyList()) },
        Parser("udp tracker", 65_507) { UdpTrackerCodec.parseAnnounceResponse(it, 0) },
        Parser("router", 256 shl 10) { Upnp.findControlUrl(it.decodeToString()) },
        Parser("dht", 65_507) { data -> Bdecode.decodePrefixOrNull(data, BdecodeLimits.DATAGRAM)?.let { DhtMessage.parse(it.node) } },
        Parser("extensions", 1 shl 20) { ExtensionHandshake.parse(it) },
        Parser("pex", 1 shl 20) { UtPex.parse(it) },
        Parser("metadata", 1 shl 20) { UtMetadata.parse(it) },
        Parser("magnet", 1 shl 20) { MagnetUri.parseMagnetUriOrNull(it.decodeToString()) },
        Parser("url", 1 shl 20) { HttpUrl.parse(it.decodeToString()) },
    )

    /** The beginning, what is repeated, and the end. */
    private val shapes = listOf(
        Triple("", "l", ""), Triple("", "d", ""), Triple("l", "0:", "e"), Triple("l", "le", "e"), Triple("d", "1:a0:", "e"), Triple("", "9", ""), Triple("i", "9", "e"),
        Triple("<a>", "<a>", ""), Triple("", "<", ""), Triple("", "&amp;", ""), Triple("<!--", "-", ""), Triple("<root>", "<service></service>", "</root>"),
        Triple("magnet:?", "&tr=a", ""), Triple("magnet:?dn=", "%41", ""), Triple("magnet:?dn=", "%", ""), Triple("http://a/", "../", ""), Triple("http://", "a.", "/"),
        Triple("http://", "@", "/"), Triple("", " ", ""), Triple("", "\u0000", ""),
    )

    @Test
    fun theLargestInputTakesNoLongerThanItShould() {
        for (parser in parsers) for ((start, part, end) in shapes) {
            val data = (start + part.repeat((parser.maxBytes - start.length - end.length) / part.length) + end).encodeToByteArray()
            check(parser, data, "'$start$part…'")
        }
    }

    @Test
    fun aLongTextInAnAnswerTakesNoLongerThanItShould() {
        val announce = parsers.single { it.name == "announce" }
        for (part in listOf("http://", "a:", "?", " ", "//", "h", "http://a.b/c ")) {
            val text = part.repeat((announce.maxBytes - 100) / part.length)
            for (key in listOf("failure reason", "warning message", "tracker id")) check(announce, "d${key.length}:$key${text.length}:${text}e".encodeToByteArray(), "$key '$part'")
        }
    }

    private fun check(parser: Parser, data: ByteArray, what: String) {
        val started = TimeSource.Monotonic.markNow()
        try {
            parser.parse(data)
        } catch (_: KiteTorrentException) {
        }
        assertTrue(started.elapsedNow() < 5.seconds, "${parser.name} took ${started.elapsedNow()} for ${data.size} bytes of $what")
    }
}
