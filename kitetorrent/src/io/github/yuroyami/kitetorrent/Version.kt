package io.github.yuroyami.kitetorrent

/**
 * KiteTorrent version info, tracking the libtorrent release it is ported from
 * (version.hpp). The protocol-level peer-id prefix follows libtorrent's
 * convention of "-LT<major><minor><tiny>-" style fingerprints.
 */
public object Version {
    /** The upstream libtorrent release this port tracks. */
    public const val LIBTORRENT_VERSION: String = "2.0.12.0"

    public const val MAJOR: Int = 0
    public const val MINOR: Int = 0
    public const val TINY: Int = 1

    /** KiteTorrent's own version, as its artifacts have it. `release.py` keeps it the same. */
    public const val VERSION: String = "0.0.1-SNAPSHOT"
}
