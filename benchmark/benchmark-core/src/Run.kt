package io.github.yuroyami.kitetorrent.benchmark

/**
 * Run the benchmarks of the core and give each result to [say] as one line of JSON.
 *
 * @param filter parts of their names with commas in between, or nothing for all of them.
 * @param ms how long each may take, 1000 if there is nothing.
 */
fun runCore(filter: String?, ms: String?, say: (String) -> Unit) {
    val filters = filter.orEmpty().split(',').filter { it.isNotBlank() }.ifEmpty { listOf("") }
    val harness = Harness(ms?.toInt() ?: 1000)
    for (benchmark in coreBenchmarks(listOf(10_000, 100_000))) {
        if (filters.any { it in benchmark.name }) say(harness.run(benchmark).json())
    }
}
