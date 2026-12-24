package io.github.yuroyami.kitetorrent.benchmark

import com.sun.management.OperatingSystemMXBean
import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import kotlin.system.exitProcess

/**
 * Runs the benchmarks and prints them as a table. Settings come from the environment:
 *
 *  - `KITE_FILTER`: only the benchmarks with this in their name. Several are separated by commas.
 *  - `KITE_MS`: how long to measure each of them, in milliseconds. 1000 if it is not set.
 *  - `KITE_OUT`: the file for the results as JSON.
 */
fun main() {
    // Otherwise every switch between coroutines writes out a name for the thread, which is a good part of all work.
    System.setProperty("kotlinx.coroutines.debug", "off")
    val filters = System.getenv("KITE_FILTER")?.split(',')?.filter { it.isNotBlank() }.orEmpty().ifEmpty { listOf("") }
    val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
    val harness = Harness(System.getenv("KITE_MS")?.toInt() ?: 1000) { threads.totalThreadAllocatedBytes }
    fun wanted(name: String) = filters.any { it in name }

    val results = ArrayList<Measurement>()
    println("name".padEnd(58) + "median".padStart(12) + "p99".padStart(12) + "allocated".padStart(14))
    fun done(result: Measurement) {
        results += result
        println(result)
    }
    for (benchmark in coreBenchmarks() + diskBenchmarks() + sessionBenchmarks()) {
        if (wanted(benchmark.name)) done(harness.run(benchmark))
    }
    for (scenario in scenarios()) if (wanted(scenario.name)) scenario.run().forEach(::done)

    System.getenv("KITE_OUT")?.let { out ->
        File(out).writeText(
            "{\"schema\":1,\"environment\":${environment()},\"results\":[\n" + results.joinToString(",\n") { it.json() } + "\n]}\n",
        )
    }
    exitProcess(0) // the web servers of some benchmarks still run
}

/** Times can only be compared between runs in the same environment. */
private fun environment(): String {
    val system = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
    val cpu = runCatching { File("/proc/cpuinfo").useLines { lines -> lines.first { "model name" in it }.substringAfter(": ") } }
    return listOf(
        "runtime" to "jvm " + System.getProperty("java.vm.version"),
        "os" to System.getProperty("os.name"),
        "arch" to System.getProperty("os.arch"),
        "cpu" to cpu.getOrDefault("unknown"),
        "cores" to system.availableProcessors.toString(),
        "maxHeapMiB" to (Runtime.getRuntime().maxMemory() shr 20).toString(),
        "date" to Instant.now().toString(),
    ).joinToString(",", "{", "}") { (key, value) -> "\"$key\":\"$value\"" }
}
