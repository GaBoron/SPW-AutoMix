package automix

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Beat boundaries in milliseconds from each cue. The two source clocks share
 * a playback clock whose beat lengths interpolate from A to B (Bittner et al.,
 * ISMIR 2017, §4.2). Number the N source intervals from one through N.
 */
internal class MixTempo private constructor(
    private val a: List<Int>, private val b: List<Int>, private val output: DoubleArray, private val legacy: Boolean
) {
    val duration get() = output.last() / 1000.0
    fun sourceSeconds(outgoing: Boolean) = (if (outgoing) a else b).last() / 1000.0
    fun beatPhase(index: Int) = output[index] / output.last()

    private fun segment(ms: Double): Int {
        val hit = output.binarySearch(ms)
        return (if (hit >= 0) hit else -hit - 2).coerceIn(0, output.lastIndex - 1)
    }

    fun sourcePhase(phase: Double, outgoing: Boolean): Double {
        val source = if (outgoing) a else b
        val ms = phase.coerceIn(0.0, 1.0) * output.last()
        val i = segment(ms)
        val fraction = (ms - output[i]) / (output[i + 1] - output[i])
        return (source[i] + fraction * (source[i + 1] - source[i])) / source.last()
    }

    /** Place source beat ticks and waveform peaks on the preview clock, relative to the cue. */
    fun playbackSeconds(seconds: Double, outgoing: Boolean): Double {
        if (seconds <= 0.0) return seconds
        val source = if (outgoing) a else b
        val ms = seconds * 1000
        if (ms >= source.last()) return duration + (ms - source.last()) / 1000
        val hit = source.binarySearch(ms.toInt())
        val i = if (hit >= 0) hit else -hit - 2
        val fraction = (ms - source[i]) / (source[i + 1] - source[i])
        return (output[i] + fraction * (output[i + 1] - output[i])) / 1000
    }

    private fun rate(phase: Double, source: List<Int>): Double {
        val i = segment(phase * output.last())
        return (source[i + 1] - source[i]) / (output[i + 1] - output[i])
    }

    fun rateA(phase: Double) = rate(phase, a)
    fun rateB(phase: Double) = rate(phase, b)

    fun matches(plan: Plan): Boolean =
        plan.cueB >= 0 && a.lastIndex == 4 * plan.bars &&
            abs(a.last() - plan.bars * 240000.0 / plan.bpmA) < 1.1 &&
            abs(b.last() - plan.bars * 240000.0 / plan.bpmB) < 1.1

    fun json() = buildJsonObject {
        if (!legacy) put("interpolation", "n/N")
        putJsonArray("a") { a.forEach { add(it) } }
        putJsonArray("b") { b.forEach { add(it) } }
    }

    override fun equals(other: Any?) = other is MixTempo && a == other.a && b == other.b && legacy == other.legacy
    override fun hashCode() = 31 * (31 * a.hashCode() + b.hashCode()) + legacy.hashCode()

    companion object {
        /** Small onset jitter can make an otherwise regular phrase look like alternating
         * speed jumps. Smooth once, keeping both cues, both ends and the relative beat
         * error bounded. Missing beats and unstable sections still fail the rate limits.
         */
        fun fit(a: List<Int>, b: List<Int>): MixTempo? {
            create(a, b)?.let { return it }
            if (a.size != b.size || a.size < 3) return null
            fun smooth(grid: List<Int>) = List(grid.size) { i ->
                if (i == 0 || i == grid.lastIndex) grid[i]
                else ((grid[i - 1] + 2.0 * grid[i] + grid[i + 1]) / 4).roundToInt()
            }
            val sa = smooth(a)
            val sb = smooth(b)
            for (i in a.indices) {
                val shiftA = sa[i] - a[i]
                val shiftB = sb[i] - b[i]
                if (abs(shiftA) > 15 || abs(shiftB) > 15 || abs(shiftA - shiftB) > 20) return null
            }
            return create(sa, sb)
        }

        fun read(obj: JsonObject): MixTempo? {
            fun grid(name: String): List<Int>? {
                val values = obj[name] as? JsonArray ?: return null
                if (values.size !in 9..33) return null
                return values.map { it.jsonPrimitive.intOrNull ?: return null }
            }
            val legacy = when (obj["interpolation"]?.jsonPrimitive?.content) {
                null -> true
                "n/N" -> false
                else -> return null
            }
            return create(grid("a") ?: return null, grid("b") ?: return null, legacy)
        }

        fun create(a: List<Int>, b: List<Int>) = create(a, b, legacy = false)

        private fun create(a: List<Int>, b: List<Int>, legacy: Boolean): MixTempo? {
            if (a.size !in listOf(9, 17, 33) || a.size != b.size || a[0] != 0 || b[0] != 0) return null
            val output = DoubleArray(a.size)
            var previous = 1.0
            for (i in 1..a.lastIndex) {
                val da = a[i] - a[i - 1]
                val db = b[i] - b[i - 1]
                if (da !in 200..2000 || db !in 200..2000) return null
                val ratio = db.toDouble() / da
                // Do not chase isolated onset errors with audible speed jumps.
                if (ratio !in 0.93..1.075 || i > 1 && abs(ratio - previous) > 0.028) return null
                previous = ratio
                // Preserve the exact clock of previously saved plans.
                val fraction = if (legacy) (i - 1.0) / (a.lastIndex - 1) else i.toDouble() / a.lastIndex
                output[i] = output[i - 1] + da + fraction * (db - da)
            }
            if (a.indices.maxOf { abs(a[it] - b[it]) } < 24) return null
            return MixTempo(a.toList(), b.toList(), output, legacy)
        }
    }
}
