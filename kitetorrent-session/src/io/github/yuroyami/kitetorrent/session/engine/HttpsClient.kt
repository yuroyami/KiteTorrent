// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The ktor client that a [KiteTorrentEngine] uses for `https`, and who closes it. The library has no TLS
 * of its own, so trackers and web seeds with an `https` URL need one. Plain `http` does not.
 *
 *  - [default] and [owned] are for one engine, which closes the client when it is closed itself, or when
 *    its scope ends. An engine that you make and never close, in a scope that never ends, keeps it open.
 *  - [borrowed] is for a client that you share with something else, or with several engines. It is never
 *    closed here. Close it when the last engine is closed.
 *
 * `goesThroughProxy` is your promise that the client has a proxy of its own. An engine with a proxy, or in
 * anonymous mode, refuses `https` without it, because it cannot see where the client connects.
 */
public class HttpsClient private constructor(
    internal val client: HttpClient,
    internal val isOwned: Boolean,
    internal val goesThroughProxy: Boolean,
) {
    private val isTaken = MutableStateFlow(false)

    /** An engine calls this once. One that is owned has only one owner. */
    internal fun take(): HttpsClient {
        check(isTaken.compareAndSet(expect = false, update = true) || !isOwned) {
            "this client belongs to another engine, which will close it. Use HttpsClient.borrowed to share one"
        }
        return this
    }

    public companion object {
        /**
         * A new client with the ktor engine that your build has, such as `ktor-client-cio` on Android and
         * the JVM or `ktor-client-darwin` on iOS. Throws if it has none.
         */
        public fun default(): HttpsClient = owned(HttpClient())

        /** The engine that gets this closes [client]. */
        public fun owned(client: HttpClient, goesThroughProxy: Boolean = false): HttpsClient = HttpsClient(client, isOwned = true, goesThroughProxy)

        /** You close [client], after the engines that use it. */
        public fun borrowed(client: HttpClient, goesThroughProxy: Boolean = false): HttpsClient = HttpsClient(client, isOwned = false, goesThroughProxy)
    }
}
