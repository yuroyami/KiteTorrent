package io.github.yuroyami.kitetorrent.benchmark

/** For Android, where `benchmark.py` runs it without an app. `KITE_FILTER` and `KITE_MS` are as in Node. */
object CoreOnly {
    @JvmStatic
    fun main(@Suppress("unused") args: Array<String>) {
        runCore(System.getenv("KITE_FILTER"), System.getenv("KITE_MS"), ::println)
    }
}
