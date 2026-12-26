// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.KiteTorrentException
import io.github.yuroyami.kitetorrent.alert.redactUrl
import io.github.yuroyami.kitetorrent.alert.redactUrls
import io.github.yuroyami.kitetorrent.bencode.BdecodeException
import io.github.yuroyami.kitetorrent.error.LibtorrentError
import io.github.yuroyami.kitetorrent.error.TorrentException
import io.github.yuroyami.kitetorrent.protocol.PeerWireException
import io.github.yuroyami.kitetorrent.session.dht.DhtClosedException
import io.github.yuroyami.kitetorrent.session.dht.DhtProtocolException
import io.github.yuroyami.kitetorrent.session.disk.MissingDataException
import io.github.yuroyami.kitetorrent.session.disk.StorageCollisionException
import io.github.yuroyami.kitetorrent.session.net.NameNotFoundException
import io.github.yuroyami.kitetorrent.session.net.OutboundBlockedException
import io.github.yuroyami.kitetorrent.session.net.ProxyException
import io.github.yuroyami.kitetorrent.session.net.UtpEofException
import io.github.yuroyami.kitetorrent.session.net.UtpResetException
import io.github.yuroyami.kitetorrent.session.peer.DisconnectedException
import io.github.yuroyami.kitetorrent.session.peer.HandshakeException
import io.github.yuroyami.kitetorrent.session.peer.MseException
import io.github.yuroyami.kitetorrent.session.tracker.TrackerFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.io.IOException

/** What the engine was doing when something failed. */
public enum class Area {
    /** Opening a listen socket. */
    LISTEN,

    /** Accepting a connection that has arrived, for example without a free file descriptor. */
    ACCEPT,

    /** The first bytes of someone who has called us: not BitTorrent, no torrent of ours, or too slow. */
    INBOUND,

    /** Calling a peer. */
    PEER_CONNECT,

    /** The handshakes with a peer, that of the encryption included. */
    PEER_HANDSHAKE,

    /** A peer that broke the rules after that. One that just leaves is no failure. */
    PEER,

    /** An announce. */
    TRACKER,
    SCRAPE,
    WEB_SEED,
    DHT,

    /** Asking a peer for the metadata of a magnet link. */
    METADATA,

    /** UPnP and NAT-PMP. */
    PORT_MAPPING,

    /** Looking for peers in the local network. */
    LOCAL_DISCOVERY,

    /** The way through the proxy for UDP. */
    PROXY,

    /** The files of a torrent. */
    STORAGE,

    /** A setting that was set and has no effect. */
    SETTINGS,

    /** Something that should not happen. Please report it. */
    INTERNAL,
}

/** Why something failed. */
public enum class FailureKind {
    /** The settings forbid it, or it is switched off. Nothing was sent. */
    BLOCKED,

    /** A name that does not resolve. */
    NAME_LOOKUP,

    /** The TLS connection, for example because of the certificate. */
    TLS,

    /** The proxy refused, or did not do its part. */
    PROXY,

    /** No answer in time. */
    TIMEOUT,

    /** The other side has understood, and says no. */
    REFUSED,

    /** The other side does not speak as it should. */
    PROTOCOL,

    /** What we were asked to do makes no sense, such as a URL that is none. */
    INVALID,

    /** The engine does not do that. */
    UNSUPPORTED,

    /** The files. */
    STORAGE,

    /** The connection failed. */
    NETWORK,
    OTHER,
}

/**
 * One thing that went wrong.
 *
 * It can go into a log as it is. [endpoint] is the scheme, host and port of a tracker, web seed or
 * proxy, without the path that may hold a passkey, and null for a peer. [message] has its URLs cut
 * in the same way, and says nothing about which peer or torrent it was.
 *
 * @property message for developers, and not translated.
 */
public data class Failure(val area: Area, val kind: FailureKind, val endpoint: String?, val message: String) {
    override fun toString(): String = "$area $kind${endpoint?.let { " $it" }.orEmpty()}: $message"
}

/** How often something of one [Area] has failed, and how it did the last time. */
@ConsistentCopyVisibility
public data class FailureRecord internal constructor(val count: Long, val last: Failure)

/**
 * Something that was asked for did not work out, whatever way was tried.
 *
 * @property reason what is missing.
 * @property failures what went wrong on the way, at most `MAX_FAILURES` of them. This is empty if
 *   nothing did, and there was nobody to ask or nobody who knew.
 */
public class EngineException(public val reason: Reason, public val failures: List<Failure> = emptyList()) :
    KiteTorrentException(reason.text + failures.lastOrNull()?.let { " (${failures.size} failures, the last: $it)" }.orEmpty()) {

    public enum class Reason(internal val text: String) {
        /** Neither the trackers nor the DHT know a peer. */
        NO_PEERS("no peers were found"),

        /** None of the peers sent the metadata. */
        NO_METADATA("no peer has sent the metadata"),

        /** No tracker answered. */
        NO_TRACKER("no tracker has answered"),
    }

    public companion object {
        internal const val MAX_FAILURES = 50
    }
}

/**
 * Counts what fails, and remembers the last of each [Area]. Everything that the engine tries and
 * can live without ends up here when it does not work.
 */
internal class FailureLog {
    private val records = MutableStateFlow<Map<Area, FailureRecord>>(emptyMap())
    val all: StateFlow<Map<Area, FailureRecord>> = records.asStateFlow()

    fun record(failure: Failure): Failure {
        records.update { it + (failure.area to FailureRecord((it[failure.area]?.count ?: 0) + 1, failure)) }
        return failure
    }

    /** @param url what was asked. Only its host is kept. */
    fun record(area: Area, cause: Throwable, url: String? = null): Failure = record(failureOf(area, cause, url))

    fun record(area: Area, kind: FailureKind, message: String, url: String? = null): Failure =
        record(Failure(area, kind, url?.let(::redactUrl), message))

    /** Run [block], and go on if it fails. True if it did not. */
    suspend fun quietly(area: Area, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: Exception) {
        // Something that was closed under us can end in a CancellationException as well, and that is not ours.
        if (e is CancellationException) currentCoroutineContext().ensureActive()
        if (e !is CancellationException && e !is DhtClosedException) record(area, e)
        false
    }
}

/** Collects what goes wrong during one operation, for its [EngineException]. */
internal class Attempt(private val log: FailureLog) {
    private val seen = MutableStateFlow<List<Failure>>(emptyList())
    val failures: List<Failure> get() = seen.value

    fun failed(area: Area, cause: Throwable, url: String? = null) = add(log.record(area, cause, url))
    fun failed(area: Area, kind: FailureKind, message: String, url: String? = null) = add(log.record(area, kind, message, url))

    private fun add(failure: Failure) = seen.update { (it + failure).takeLast(EngineException.MAX_FAILURES) }
}

internal fun failureOf(area: Area, cause: Throwable, url: String? = null): Failure {
    val kind = kindOf(area, cause)
    val message = when {
        // It is the tracker's own text, and it may repeat what we sent.
        cause is TrackerFailure -> "the tracker has refused"
        // The text of a network error has the address of the peer in it, and that of a file error a path.
        area in PRIVATE_AREAS && kind != FailureKind.PROTOCOL -> cause.name
        else -> cause.message?.let { redactUrls(it, *listOfNotNull(url).toTypedArray()) } ?: cause.name
    }
    return Failure(area, kind, url?.let(::redactUrl), message)
}

private val PRIVATE_AREAS = setOf(
    Area.INBOUND, Area.PEER_CONNECT, Area.PEER_HANDSHAKE, Area.PEER, Area.METADATA, Area.STORAGE,
)

/** Whether this only says that the other side has gone, or that we have closed the connection. */
internal fun Throwable.isHangUp(): Boolean =
    this is IOException || this is DisconnectedException || this is UtpEofException || this is UtpResetException ||
        this is ClosedSendChannelException || this is ClosedReceiveChannelException

private val Throwable.name: String get() = this::class.simpleName ?: "it failed"

private fun kindOf(area: Area, cause: Throwable): FailureKind {
    val chain = generateSequence(cause) { it.cause }.take(MAX_CAUSES).toList()
    for (e in chain) {
        when (e) {
            is OutboundBlockedException -> return FailureKind.BLOCKED
            is NameNotFoundException -> return FailureKind.NAME_LOOKUP
            is ProxyException -> return FailureKind.PROXY
            is TimeoutCancellationException -> return FailureKind.TIMEOUT
            is TrackerFailure, is DhtProtocolException -> return FailureKind.REFUSED
            is MissingDataException, is StorageCollisionException -> return FailureKind.STORAGE
            is DisconnectedException -> return FailureKind.NETWORK
            is PeerWireException, is HandshakeException, is MseException, is BdecodeException -> return FailureKind.PROTOCOL
            is TorrentException -> return when (e.error) {
                LibtorrentError.TIMED_OUT -> FailureKind.TIMEOUT
                LibtorrentError.URL_PARSE_ERROR, LibtorrentError.UNSUPPORTED_URL_PROTOCOL -> FailureKind.INVALID
                LibtorrentError.TRACKER_FAILURE, LibtorrentError.HTTP_ERROR -> FailureKind.REFUSED
                else -> FailureKind.PROTOCOL
            }
        }
    }
    // What the platforms and HTTP clients throw has no common type, but the names say what it is.
    for (e in chain) {
        val name = e.name
        when {
            "Tls" in name || "Cert" in name || TLS_WORDS.containsMatchIn("$name ${e.message}") -> return FailureKind.TLS
            "Unresolved" in name || "UnknownHost" in name -> return FailureKind.NAME_LOOKUP
            "Timeout" in name -> return FailureKind.TIMEOUT
        }
    }
    return when {
        area == Area.STORAGE -> FailureKind.STORAGE
        cause is IOException -> FailureKind.NETWORK
        else -> FailureKind.OTHER
    }
}

private val TLS_WORDS = Regex("\\b(TLS|SSL)")
private const val MAX_CAUSES = 8
