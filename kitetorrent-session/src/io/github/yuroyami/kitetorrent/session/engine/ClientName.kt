// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.engine

import io.github.yuroyami.kitetorrent.extensions.ExtensionHandshake
import io.github.yuroyami.kitetorrent.settings.BoolSetting
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.settings.StringSetting

/** What we tell other people's programs that we are. An anonymous client does not say it. */
internal fun SettingsPack.clientName(): String = when {
    getBool(BoolSetting.ANONYMOUS_MODE) -> ""
    getString(StringSetting.HANDSHAKE_CLIENT_VERSION).isNotEmpty() -> getString(StringSetting.HANDSHAKE_CLIENT_VERSION)
    hasVal(StringSetting.USER_AGENT) && getString(StringSetting.USER_AGENT).isNotEmpty() -> getString(StringSetting.USER_AGENT)
    else -> ExtensionHandshake.CLIENT_VERSION
}
