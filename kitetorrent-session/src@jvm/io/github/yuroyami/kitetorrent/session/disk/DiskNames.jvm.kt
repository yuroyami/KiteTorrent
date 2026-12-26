// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

internal actual val hasStrictNames: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
