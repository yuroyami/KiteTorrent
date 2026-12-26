package io.github.yuroyami.kitetorrent.session.fuzz

import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a fuzzer runs. [run] gets any bytes at all and must return, with every rule that it checks kept.
 * It catches what the code says that it throws, and nothing else, so everything else is a mistake.
 * It says whether the code could read the input. [seeds] are inputs that it can read, for the fuzzer to begin with,
 * and [refused] are some that it cannot.
 */
class FuzzTarget(val name: String, val seeds: List<ByteArray>, val refused: List<ByteArray> = emptyList(), val run: (ByteArray) -> Boolean)

/**
 * What the fuzzer has found: each line is an input in base64, and `#` begins a comment. An input that once
 * made something fail stays here for good. `fuzz.py` fills it.
 */
fun FuzzTarget.corpus(): List<ByteArray> =
    FuzzTarget::class.java.getResource("/fuzz/$name.txt")?.readText().orEmpty().lines()
        .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.map { Base64.getDecoder().decode(it) }

/** Where the fuzzer comes in. `fuzz.py` says in a property which target it is for. */
object Fuzzer {
    val targets: List<FuzzTarget> = CoreFuzz.all + SessionFuzz.all + SeriesFuzz.all
    private val target = System.getProperty("kitetorrent.fuzz")?.let { name -> targets.single { it.name == name } }

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {
        val _ = target!!.run(data)
    }

    /** Write what each target begins with to files in the folder [args], which is what the fuzzer reads. */
    @JvmStatic
    fun main(args: Array<String>) {
        for (target in targets) {
            val folder = File(args[0], target.name).apply { mkdirs() }
            for ((i, seed) in (target.seeds + target.refused + target.corpus()).withIndex()) File(folder, "$i").writeBytes(seed)
        }
    }
}

/** Runs all targets with what is known, so that whatever was found stays fixed also when nobody fuzzes. */
class FuzzCorpusTest {
    @Test
    fun whatTheFuzzerHasFoundIsFine() {
        for (target in Fuzzer.targets) {
            assertTrue(target.seeds.isNotEmpty(), "${target.name} has nothing to begin with")
            val inputs = target.seeds + target.refused + target.corpus()
            for (input in inputs + inputs.map { it.copyOf(it.size / 2) } + ByteArray(0)) {
                try {
                    val _ = target.run(input)
                } catch (e: Throwable) {
                    throw AssertionError("${target.name} fails with ${Base64.getEncoder().encodeToString(input)}", e)
                }
            }
        }
    }

    @Test
    fun whatItBeginsWithIsUnderstood() {
        for (target in Fuzzer.targets) for ((i, seed) in target.seeds.withIndex()) assertTrue(target.run(seed), "${target.name} cannot read its seed $i")
        for (target in Fuzzer.targets) for ((i, input) in target.refused.withIndex()) assertFalse(target.run(input), "${target.name} reads input $i that is wrong")
    }
}
