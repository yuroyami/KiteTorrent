// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.alert

import io.github.yuroyami.kitetorrent.InternalKiteTorrentApi

/**
 * The part of [url] that can be shown to anyone: its scheme, host and port. A private tracker puts
 * the user's passkey into the path or the query, and there may be a password before the host. What
 * was left out shows as `/...`.
 */
public fun redactUrl(url: String): String {
    val scheme = url.substringBefore("://", "")
    if (scheme.isEmpty()) return HIDDEN
    val rest = url.substring(scheme.length + 3)
    val authority = rest.takeWhile { it !in "/?#" && !it.isWhitespace() }
    val host = authority.substringAfterLast('@')
    val port = if (host.startsWith("[")) host.substringAfter(']', "?") else host.dropWhile { it != ':' }
    // A password with a slash in it would end up here.
    if (host.isEmpty() || (port.isNotEmpty() && (port[0] != ':' || port.drop(1).any { it !in '0'..'9' }))) return "$scheme://$HIDDEN"
    return "$scheme://$host" + if (rest.length - authority.length > 1) "/$HIDDEN" else ""
}

/**
 * [text] with every URL in it cut down as [redactUrl] does. Messages of HTTP clients like to repeat
 * the URL. Pass those that were used as [known]. One with a space in it cannot be told from the text
 * around it otherwise, and a server may repeat just the passkey, which is removed then as well.
 */
@InternalKiteTorrentApi
public fun redactUrls(text: String, vararg known: String): String {
    var out = text
    for (url in known) if (url.isNotEmpty()) {
        out = out.replace(url, redactUrl(url))
        for (secret in secretsIn(url)) out = out.replace(secret, HIDDEN)
    }
    return cutUrls(out)
}

/**
 * Every `scheme://something` in [text], cut by [redactUrl]. This looks for `://` and goes back from there, because
 * the text may come from a server. A search from each letter would take the square of its length.
 */
private fun cutUrls(text: String): String {
    val out = StringBuilder(text.length)
    var done = 0
    var from = 0
    while (true) {
        val mark = text.indexOf("://", from)
        if (mark < 0) break
        from = mark + 3
        var start = mark
        while (start > done && isInScheme(text[start - 1])) start--
        while (start < mark && !isLetter(text[start])) start++ // a scheme begins with a letter
        if (start == mark) continue
        var end = from
        while (end < text.length && !text[end].isWhitespace()) end++
        if (end == from) continue
        out.append(text, done, start).append(redactUrl(text.substring(start, end)))
        done = end
        from = end
    }
    return out.append(text, done, text.length).toString()
}

private fun isLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
private fun isInScheme(c: Char): Boolean = isLetter(c) || c in '0'..'9' || c == '+' || c == '.' || c == '-'

/** The parts of [url] that are long enough for a passkey: directories, and values in the query. */
private fun secretsIn(url: String): List<String> {
    val rest = url.substringAfter("://").dropWhile { it != '/' && it != '?' }
    val values = rest.substringAfter('?', "").split('&').map { it.substringAfter('=') }
    return (rest.substringBefore('?').split('/') + values).filter { it.length >= MIN_SECRET && !it.startsWith("announce") }
}

private const val MIN_SECRET = 8
private const val HIDDEN = "..."
