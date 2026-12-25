// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * [real], but whoever waits when it ends, or when its key is cancelled, gets an [IOException].
 *
 * Java has other exceptions for both. What ktor runs for each UDP socket does not expect those. If the socket is being closed
 * as well, nobody is left to take them, and on Android that ends the whole app.
 */
internal class QuietSelector(internal val real: SelectorManager) : SelectorManager by real {
    override suspend fun select(selectable: Selectable, interest: SelectInterest) {
        try {
            real.select(selectable, interest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("cannot wait for the socket any more: $e", e)
        }
    }
}
