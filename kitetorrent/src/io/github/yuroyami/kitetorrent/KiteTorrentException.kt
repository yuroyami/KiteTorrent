// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * What all errors have in common that come from data or from the other side: a torrent file, resume data
 * or bencoding that cannot be read, a peer, a tracker, a proxy or a DHT node that breaks its protocol.
 * A subclass says which. Wrong arguments and calls at the wrong time throw an [IllegalArgumentException]
 * or an [IllegalStateException] instead, and trouble with files and sockets an `IOException`. It is
 * unchecked, or Java could only catch it where a function declares it.
 */
public abstract class KiteTorrentException(message: String?, cause: Throwable? = null) : RuntimeException(message, cause)
