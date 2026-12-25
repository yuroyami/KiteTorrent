// What describes a torrent cannot be changed or made up.
import io.github.yuroyami.kitetorrent.HostPort
import io.github.yuroyami.kitetorrent.settings.SettingsPack
import io.github.yuroyami.kitetorrent.torrent.TorrentInfo

fun wrong(torrent: TorrentInfo, settings: SettingsPack) {
    torrent.webSeeds.clear() // error: unresolved reference
    torrent.name = "other" // error: 'val' cannot be reassigned
    HostPort("10.0.0.1") // error: no value passed for parameter 'port'
}
