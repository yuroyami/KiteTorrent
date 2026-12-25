// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/** A copy that nobody can change, neither whoever has made the original nor whoever gets this one. */
internal fun <T> Collection<T>.frozen(): List<T> = buildList(size) { addAll(this@frozen) }

internal fun <K, V> Map<K, V>.frozen(): Map<K, V> = buildMap(size) { putAll(this@frozen) }
