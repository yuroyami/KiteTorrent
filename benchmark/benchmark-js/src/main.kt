import io.github.yuroyami.kitetorrent.benchmark.Harness
import io.github.yuroyami.kitetorrent.benchmark.coreBenchmarks

private external val process: dynamic

/** One result for each line. `KITE_FILTER` picks benchmarks by parts of their names with commas in between, `KITE_MS` says how long each may take. */
fun main() {
    val filters = (process.env.KITE_FILTER as? String).orEmpty().split(',').filter { it.isNotBlank() }.ifEmpty { listOf("") }
    val harness = Harness((process.env.KITE_MS as? String)?.toInt() ?: 1000)
    for (benchmark in coreBenchmarks(listOf(10_000, 100_000))) {
        if (filters.any { it in benchmark.name }) println(harness.run(benchmark).json())
    }
}
