// Derived from libtorrent 2.0.12: include/libtorrent/bencode.hpp
// Copyright (c) 2003-2005, 2007-2009, 2012-2019, Arvid Norberg
// Copyright (c) 2016, Alden Torres
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bencode

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi
import io.github.yuroyami.kitetorrent.io.ByteArrayBuilder

/**
 * Bencode *encoder*, the port of libtorrent's `bencode()` and `bencode_recursive`
 * (bencode.hpp). Turns an [Entry] tree into canonical bencoded bytes.
 *
 * Dictionary keys are emitted in ascending raw-byte order. This is mandatory: the
 * info-hash of a torrent is the SHA-1/SHA-256 of its bencoded `info` dictionary, so
 * any client that sorts keys differently would compute a different hash and fail to
 * find peers. libtorrent gets canonical order for free because its `entry` dict is a
 * `std::map`; we sort explicitly here.
 */
public object Bencode {

    /** Encode [e] to a fresh byte array. */
    public fun encode(e: Entry): ByteArray {
        val out = ByteArrayBuilder(256)
        encodeInto(out, e)
        return out.toByteArray()
    }

    /** Encode [e], appending to an existing [out] buffer. */
    @InternalKiteTorrentApi
    public fun encodeInto(out: ByteArrayBuilder, e: Entry) {
        when (e) {
            is Entry.Int -> {
                out.append('i'.code.toByte())
                out.appendAscii(e.value.toString())
                out.append('e'.code.toByte())
            }
            is Entry.Str -> {
                out.appendAscii(e.bytes.size.toString())
                out.append(':'.code.toByte())
                out.append(e.bytes)
            }
            is Entry.ListEntry -> {
                out.append('l'.code.toByte())
                for (item in e.items) encodeInto(out, item)
                out.append('e'.code.toByte())
            }
            is Entry.Dict -> {
                out.append('d'.code.toByte())
                // Canonical order: ascending raw bytes. A key keeps its bytes, so sorting
                // and writing never convert text.
                for (k in e.map.keys.sorted()) {
                    val kb = k.rawBytes()
                    out.appendAscii(kb.size.toString())
                    out.append(':'.code.toByte())
                    out.append(kb)
                    encodeInto(out, e.map.getValue(k))
                }
                out.append('e'.code.toByte())
            }
            is Entry.Preformatted -> out.append(e.bytes)
            Entry.Undefined -> {
                // libtorrent writes an empty string for an undefined entry
                out.append('0'.code.toByte())
                out.append(':'.code.toByte())
            }
        }
    }
}
