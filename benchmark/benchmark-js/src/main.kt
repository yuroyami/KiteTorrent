import io.github.yuroyami.kitetorrent.benchmark.runCore

private external val process: dynamic

/** One result for each line. `KITE_FILTER` picks benchmarks by parts of their names with commas in between, `KITE_MS` says how long each may take. */
fun main() = runCore(process.env.KITE_FILTER as? String, process.env.KITE_MS as? String, ::println)
