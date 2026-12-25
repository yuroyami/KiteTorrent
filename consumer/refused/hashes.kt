// A hash of one kind is not taken for one of another kind, although all of them are bytes.
import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.Sha1Hash
import io.github.yuroyami.kitetorrent.Sha256Hash
import io.github.yuroyami.kitetorrent.TorrentId
import io.github.yuroyami.kitetorrent.torrent.CreateTorrent

fun wrong(v2: Sha256Hash, peer: PeerId, made: CreateTorrent) {
    TorrentId(v2, null) // error: argument type mismatch
    made.setHash(0, v2) // error: argument type mismatch
    made.setHash(0, peer) // error: argument type mismatch
    val hash: Sha1Hash = peer // error: initializer type mismatch
}
