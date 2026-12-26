// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.EOFException
import kotlinx.io.IOException

/** Which URLs out of untrusted data may be opened. */
internal data class UrlRules(
    /** Only public addresses, as [Destinations.isPublic] sees it. */
    val publicOnly: Boolean = true,
    /** Internationalised names, which can be made to look like other names. */
    val allowIdna: Boolean = false,
) {
    val allow: ((ByteArray) -> Boolean)? get() = if (publicOnly) Destinations::isPublic else null

    /** Everything that can be said about [host] without looking it up. */
    fun check(host: String) {
        requireHost(host)
        val idna = host.any { it > '\u007F' } || host.split('.').any { it.startsWith("xn--", ignoreCase = true) }
        if (idna && !allowIdna) throw OutboundBlockedException("$host is an internationalised name")
        allow?.let { Destinations.requireAllowedName(host, it) }
    }
}

/** A whole HTTP answer. The names in [headers] are in lower case. */
internal class HttpAnswer(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    /** Our own address on the connection, when it was one of ours. */
    val localAddress: String? = null,
    /** Where it came from, after all redirects. */
    val url: String = "",
) {
    val isSuccess: Boolean get() = status in 200..299
}

/**
 * Makes the HTTP requests whose URLs come from torrents, trackers and gateways. All of them are
 * treated as hostile: where a request goes is checked again on every redirect, and an answer
 * never takes more memory than the caller allows for it.
 *
 * Plain `http` is spoken here, over [connectTcp], when there is a [network]. That way the address
 * that was checked is the one connected to, and the proxy is the one the engine uses. `https`
 * needs [client], because there is no TLS in common code. A client opens its own connections, so
 * its name lookup cannot be tied to the check made here. The certificate covers that gap: a name
 * that is pointed at a private host has none that is valid for it.
 *
 * @param clientUsesProxy the application's promise that [client] itself goes through a proxy.
 *   Without it, `https` is refused whenever the engine has to use one.
 */
internal class HttpFetcher(
    private val client: HttpClient?,
    private val network: NetworkRuntime?,
    private val clientUsesProxy: Boolean = false,
    private val userAgent: () -> String = { "" },
    private val rules: () -> UrlRules,
) {
    /**
     * Ask for [url] and return the answer, whatever its status is.
     *
     * @param headers extra request headers. The values must not come from outside.
     * @param body sent with a `POST` when there is one. Otherwise this is a `GET`.
     * @param keeper keeps the connection for the next `GET`. It is for plain `http`. An `HttpClient` has its own way.
     * @throws OutboundBlockedException if the URL, or one it redirects to, may not be opened.
     * @throws TorrentException if the answer is malformed, larger than [maxBytes], or not complete
     *   within [timeoutMs], or if nothing at all arrives for [idleTimeoutMs].
     */
    suspend fun fetch(
        url: String,
        traffic: Traffic,
        maxBytes: Int,
        timeoutMs: Long,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        redirects: Int = MAX_REDIRECTS,
        idleTimeoutMs: Long = timeoutMs,
        keeper: HttpKeeper? = null,
    ): HttpAnswer = withTimeoutOrNull(timeoutMs) {
        var current = parse(url)
        var left = redirects
        while (true) {
            val answer = request(current, traffic, maxBytes, headers, body, idleTimeoutMs, keeper.takeIf { body == null })
            if (answer.status !in REDIRECTS) {
                return@withTimeoutOrNull HttpAnswer(answer.status, answer.headers, answer.body, answer.localAddress, current.toString())
            }
            if (left-- == 0) throw TorrentException(LibtorrentError.INVALID_REDIRECTION)
            val location = answer.headers["location"] ?: throw TorrentException(LibtorrentError.HTTP_MISSING_LOCATION)
            val next = current.resolve(location) ?: throw TorrentException(LibtorrentError.INVALID_REDIRECTION)
            // What was asked for in private must not be repeated in the open.
            if (current.secure && !next.secure) throw TorrentException(LibtorrentError.INVALID_REDIRECTION)
            current = next
        }
        @Suppress("UNREACHABLE_CODE") // the loop only ends by returning or throwing
        null
    } ?: throw TorrentException(LibtorrentError.TIMED_OUT)

    private fun parse(url: String): HttpUrl = HttpUrl.parse(url) ?: throw TorrentException(
        when (url.substringBefore("://").lowercase()) {
            "http", "https" -> LibtorrentError.URL_PARSE_ERROR
            else -> LibtorrentError.UNSUPPORTED_URL_PROTOCOL
        },
    )

    private suspend fun request(
        url: HttpUrl,
        traffic: Traffic,
        maxBytes: Int,
        headers: Map<String, String>,
        body: ByteArray?,
        idleTimeoutMs: Long,
        keeper: HttpKeeper?,
    ): HttpAnswer {
        val rules = rules()
        rules.check(url.host)
        if (network != null && !url.secure) return overTcp(network, url, traffic, rules, maxBytes, headers, body, idleTimeoutMs, keeper)

        val proxy = network?.proxyFor(traffic)
        if (proxy != null && !clientUsesProxy) {
            throw OutboundBlockedException("https cannot go through the proxy unless the HttpClient uses one itself")
        }
        val client = client ?: throw OutboundBlockedException("https needs an HttpClient, and the engine was given none")
        // Behind a proxy the name must not be looked up here. That would tell the resolver.
        val allow = rules.allow
        if (allow != null && !clientUsesProxy && !resolveAll(url.host).all(allow)) throw Destinations.blocked(url.host)
        // Redirects are followed here, so that each one is checked, and a bad status is an answer.
        val own = client.config {
            followRedirects = false
            expectSuccess = false
        }
        // It shares the connections, and as long as it is active those of [client] cannot be closed. To
        // close it would close what the plugins of [client] use, such as its cookies.
        return try {
            overClient(own, url, maxBytes, headers, body, idleTimeoutMs)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("the HttpClient is closed", e) // it says so as if we had been cancelled
        } finally {
            // Not cancelled, because if this is the last user of the connections, they would be too.
            (own.coroutineContext[Job] as? CompletableJob)?.complete()
        }
    }

    private suspend fun overClient(
        client: HttpClient,
        url: HttpUrl,
        maxBytes: Int,
        headers: Map<String, String>,
        body: ByteArray?,
        idleTimeoutMs: Long,
    ): HttpAnswer = client.prepareRequest(url.toString()) {
        method = if (body == null) HttpMethod.Get else HttpMethod.Post
        // Even an empty one has to be set, or ktor puts in its own name.
        header("User-Agent", headerValue(userAgent()))
        for ((name, value) in headers) header(name, value)
        body?.let { setBody(it) }
    }.execute { response ->
        val answered = HashMap<String, String>()
        response.headers.forEach { name, values -> answered[name.lowercase()] = values.last() }
        val status = response.status.value
        val declared = answered["content-length"]?.toLongOrNull()
        val sink = BoundedSink(maxBytes)
        if (status !in REDIRECTS) {
            if (declared != null) sink.expect(declared)
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = notIdle(idleTimeoutMs) { channel.readAvailable(buffer, 0, buffer.size) }
                if (n < 0) break
                sink.append(buffer, 0, n)
            }
        }
        HttpAnswer(status, answered, sink.toByteArray())
    }

    private suspend fun overTcp(
        network: NetworkRuntime,
        url: HttpUrl,
        traffic: Traffic,
        rules: UrlRules,
        maxBytes: Int,
        headers: Map<String, String>,
        body: ByteArray?,
        idleTimeoutMs: Long,
        keeper: HttpKeeper?,
    ): HttpAnswer {
        // Many HTTP proxies allow a CONNECT only for https, so they are asked for the page itself.
        val proxy = network.proxyFor(traffic) as? HttpProxyConfig
        val head = buildString {
            append(if (body == null) "GET " else "POST ")
            if (proxy != null) append("http://").append(url.authority)
            append(url.target).append(" HTTP/1.1\r\n")
            append("Host: ").append(url.authority).append("\r\n")
            if (proxy != null) append(proxy.loginLine())
            userAgent().ifEmpty { null }?.let { append("User-Agent: ").append(headerValue(it)).append("\r\n") }
            for ((name, value) in headers) append(name).append(": ").append(headerValue(value)).append("\r\n")
            if (body != null) append("Content-Length: ").append(body.size).append("\r\n")
            append("Accept-Encoding: identity\r\n")
            if (keeper == null) append("Connection: close\r\n")
            append("\r\n")
        }.encodeToByteArray() + (body ?: ByteArray(0))
        // A kept connection has gone the same way, and to a server that the same rules allow.
        val key = listOf(url.authority, network.proxyFor(traffic), network.requireProxy, rules)
        while (true) {
            val kept = keeper?.take(key) ?: break
            val answer = exchange(kept, head, maxBytes, idleTimeoutMs, keeper, key, isKept = true)
            if (answer != null) return answer // otherwise the server has closed it meanwhile
        }
        var opened: TcpConnection? = null
        val connection = try {
            notIdle(idleTimeoutMs) {
                val it = if (proxy != null) network.connectToHttpProxy(proxy, url.host, rules.allow)
                else network.connectTcp(url.host, url.port, traffic = traffic, allow = rules.allow)
                opened = it
                it
            }
        } catch (e: Throwable) {
            opened?.close() // it was ready just as the time ran out or the caller left
            throw e
        }
        val answer = checkNotNull(exchange(connection, head, maxBytes, idleTimeoutMs, keeper, key, isKept = false))
        if (proxy != null && answer.status == PROXY_LOGIN_NEEDED) throw ProxyException("HTTP proxy: it wants another login")
        return answer
    }

    /** Send [request] and read the answer. Null if a connection [isKept] and turns out to be over. */
    private suspend fun exchange(
        connection: TcpConnection,
        request: ByteArray,
        maxBytes: Int,
        idleTimeoutMs: Long,
        keeper: HttpKeeper?,
        key: Any,
        isKept: Boolean,
    ): HttpAnswer? {
        var hasAnswer = false
        var isKeptOn = false
        try {
            connection.write(request)
            val reader = HttpReader(maxBytes) { into ->
                notIdle(idleTimeoutMs) { connection.readSome(into) }.also { if (it > 0) hasAnswer = true }
            }
            val answer = reader.read()
            isKeptOn = keeper != null && reader.isReusable
            return HttpAnswer(answer.status, answer.headers, answer.body, connection.localAddress)
        } catch (e: IOException) {
            if (isKept && !hasAnswer) return null
            throw e
        } finally {
            if (isKeptOn) keeper?.keep(key, connection) else connection.close()
        }
    }

    private suspend fun <T : Any> notIdle(timeoutMs: Long, block: suspend () -> T): T =
        withTimeoutOrNull(timeoutMs) { block() } ?: throw TorrentException(LibtorrentError.TIMED_OUT)

    private fun headerValue(value: String): String {
        require(value.none { it < ' ' || it == '\u007F' }) { "a header value cannot contain control characters" }
        return value
    }

    internal companion object {
        const val MAX_REDIRECTS = 5
        const val BUFFER = 8 * 1024
        private const val PROXY_LOGIN_NEEDED = 407
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}

/** Collects bytes and refuses to hold more than [limit]. */
private class BoundedSink(private val limit: Int) {
    private var bytes = ByteArray(0)
    private var size = 0

    /** Throw unless [more] bytes still fit. */
    fun requireRoom(more: Long) {
        if (more < 0 || more > limit - size) throw TorrentException(LibtorrentError.PACKET_TOO_LARGE)
    }

    /**
     * [more] bytes are said to follow. If that is true they are copied only once. If it is not, it
     * costs no more than [MAX_ADVANCE].
     */
    fun expect(more: Long) {
        requireRoom(more)
        if (size + more > bytes.size) bytes = bytes.copyOf(size + minOf(more, MAX_ADVANCE.toLong()).toInt())
    }

    fun append(from: ByteArray, offset: Int, length: Int) {
        requireRoom(length.toLong())
        val needed = size + length
        if (needed > bytes.size) bytes = bytes.copyOf(minOf(maxOf(needed.toLong(), bytes.size * 2L, 1024L), limit.toLong()).toInt())
        from.copyInto(bytes, size, offset, offset + length)
        size = needed
    }

    /** Everything so far. Nothing may be added after that. */
    fun toByteArray(): ByteArray = if (size == bytes.size) bytes else bytes.copyOf(size)

    private companion object {
        const val MAX_ADVANCE = 1024 * 1024
    }
}

/**
 * Reads one HTTP/1.1 answer from [readSome], which fills an array and returns how much it got, or
 * -1 at the end. Every part has a limit, and what the sender claims about a size is not trusted.
 */
internal class HttpReader(private val maxBytes: Int, private val readSome: suspend (ByteArray) -> Int) {
    private val buffer = ByteArray(HttpFetcher.BUFFER)
    private var position = 0
    private var limit = 0

    /** What the status line, the headers, the chunk lines and the trailers may still take together. */
    private var lineBudget = MAX_LINE_BYTES

    /** The server speaks HTTP/1.1, whose connections stay open unless somebody says otherwise. */
    private var staysOpen = false

    /** The end of the body was known without the end of the connection. */
    private var hasEnd = false

    /** After [read]: the connection can take another request. */
    val isReusable: Boolean get() = staysOpen && hasEnd && position == limit

    suspend fun read(): HttpAnswer {
        repeat(MAX_INTERIM_ANSWERS) {
            val status = readStatus()
            val headers = readHeaders()
            if (headers["connection"]?.split(',')?.any { it.trim().equals("close", ignoreCase = true) } == true) staysOpen = false
            if (status !in 100..199) return HttpAnswer(status, headers, readBody(status, headers))
        }
        throw malformed()
    }

    private suspend fun readStatus(): Int {
        val parts = readLine().split(' ', limit = 3)
        val code = parts.getOrNull(1)
        if (!parts[0].startsWith("HTTP/1.") || code?.length != 3 || code.any { it !in '0'..'9' }) throw malformed()
        staysOpen = parts[0] != "HTTP/1.0"
        return code.toInt()
    }

    private suspend fun readHeaders(): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon <= 0 || line.substring(0, colon).any { it <= ' ' }) throw malformed()
            val name = line.substring(0, colon).lowercase()
            val value = line.substring(colon + 1).trim()
            val previous = headers.put(name, value)
            // Two lengths that disagree leave no way to tell where the body ends.
            if (previous != null && previous != value && name == "content-length") throw malformed()
        }
    }

    private suspend fun readBody(status: Int, headers: Map<String, String>): ByteArray {
        val sink = BoundedSink(maxBytes)
        val encoding = headers["transfer-encoding"]
        val declared = headers["content-length"]
        if (status == 204 || status == 304 || status in HttpFetcher.REDIRECTS) {
            hasEnd = status == 204 || status == 304 || encoding == null && declared == "0"
            return sink.toByteArray()
        }
        hasEnd = encoding != null || declared != null
        when {
            encoding != null -> {
                if (!encoding.equals("chunked", ignoreCase = true)) throw malformed()
                readChunks(sink)
            }
            declared != null -> {
                if (declared.isEmpty() || declared.any { it !in '0'..'9' }) throw malformed()
                // Too many digits for a Long is too large as well.
                val length = declared.toLongOrNull() ?: Long.MAX_VALUE
                sink.expect(length)
                copy(length.toInt(), sink)
            }
            else -> while (fill()) {
                sink.append(buffer, position, limit - position)
                position = limit
            }
        }
        return sink.toByteArray()
    }

    private suspend fun readChunks(sink: BoundedSink) {
        while (true) {
            val digits = readLine().substringBefore(';').trim()
            if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) throw malformed()
            val size = digits.toLongOrNull(16) ?: Long.MAX_VALUE
            if (size == 0L) break
            sink.requireRoom(size)
            copy(size.toInt(), sink)
            if (readLine().isNotEmpty()) throw malformed()
        }
        readHeaders() // the trailers, which end with an empty line like the headers do
    }

    private suspend fun copy(length: Int, sink: BoundedSink) {
        var left = length
        while (left > 0) {
            if (!fill()) throw EOFException("the HTTP answer ended early")
            val n = minOf(left, limit - position)
            sink.append(buffer, position, n)
            position += n
            left -= n
        }
    }

    /** A line without its line break. A bare LF ends one too, as RFC 9112 allows. */
    private suspend fun readLine(): String {
        val line = StringBuilder()
        while (true) {
            if (!fill()) throw EOFException("the HTTP answer ended early")
            val c = buffer[position++].toInt() and 0xFF
            if (--lineBudget < 0) throw TorrentException(LibtorrentError.HTTP_PARSE_ERROR)
            if (c == '\n'.code) break
            line.append(c.toChar())
        }
        return line.toString().removeSuffix("\r")
    }

    /** Make sure that there is something in the buffer. False at the end. */
    private suspend fun fill(): Boolean {
        while (position == limit) {
            val n = readSome(buffer)
            if (n < 0) return false
            position = 0
            limit = n
        }
        return true
    }

    private fun malformed() = TorrentException(LibtorrentError.HTTP_PARSE_ERROR)

    private companion object {
        /** Enough for 16 KiB chunks of the largest answer, and for any sane set of headers. */
        const val MAX_LINE_BYTES = 64 * 1024
        const val MAX_INTERIM_ANSWERS = 4
    }
}
