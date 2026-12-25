package io.github.yuroyami.kitetorrent.consumer;

import io.github.yuroyami.kitetorrent.Sha1Hash;
import io.github.yuroyami.kitetorrent.settings.IntSetting;
import io.github.yuroyami.kitetorrent.settings.SettingsPack;
import io.github.yuroyami.kitetorrent.torrent.MagnetLink;
import io.github.yuroyami.kitetorrent.torrent.MagnetUri;
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo;

/** docs/platforms.md says that these parts can be called from Java as they are. */
public final class FromJava {
    private FromJava() {}

    public static String nameOf(byte[] torrentFile) {
        TorrentInfo torrent = TorrentInfo.Companion.parse(torrentFile);
        return torrent.getName();
    }

    public static Sha1Hash hashIn(String uri) {
        MagnetLink magnet = MagnetUri.INSTANCE.parseMagnetUri(uri);
        return magnet.getInfoHashV1();
    }

    public static int connectionsOf(int limit) {
        SettingsPack settings = new SettingsPack();
        settings.setInt(IntSetting.CONNECTIONS_LIMIT, limit);
        return settings.getInt(IntSetting.CONNECTIONS_LIMIT);
    }
}
