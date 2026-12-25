// The parts below the engine are not for apps.
import io.github.yuroyami.kitetorrent.bandwidth.BandwidthManager
import io.github.yuroyami.kitetorrent.session.engine.RateLimiter // error: it is internal
import io.github.yuroyami.kitetorrent.session.net.NetworkRuntime
import io.github.yuroyami.kitetorrent.session.peer.PeerConnection // error: it is internal

fun wrong(
    manager: BandwidthManager, // error: this is only for the modules of kitetorrent itself
    runtime: NetworkRuntime, // error: this is only for the modules of kitetorrent itself
) = Unit
