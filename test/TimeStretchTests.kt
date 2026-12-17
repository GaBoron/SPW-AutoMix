package automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun checkTimeStretch(tempo: MixTempo) {
    checkDeckClock()
    val rate = 48_000
    val prefix = 4_831
    val tail = 2_917
    val outputFrames = (tempo.duration * 1000).roundToInt() * (rate / 1000)
    for (outgoing in listOf(true, false)) {
        val sourceFrames = (tempo.sourceSeconds(outgoing) * rate).roundToInt()
        val input = FloatArray(2 * (prefix + sourceFrames + tail))
        fun render() = DspTimeStretch.stretch(input, prefix, sourceFrames, outputFrames, tempo, outgoing)
        // Opposite polarities cancel in a mono search. Both channels must use one splice.
        for (i in 0 until input.size / 2) {
            input[2 * i] = sin(2 * PI * 440 * i / rate).toFloat()
            input[2 * i + 1] = -input[2 * i]
        }
        val tone = render()
        check(tone.size == 2 * (prefix + outputFrames + tail))
        check((0 until 2 * (prefix + 480)).all { tone[it] == input[it] })
        check((1..2 * (tail + 480)).all { tone[tone.size - it] == input[input.size - it] })
        for (i in 1 until tone.size / 2) {
            check(tone[2 * i] == -tone[2 * i + 1])
            check(abs(tone[2 * i] - tone[2 * (i - 1)]) < 0.07f)
        }
        for (start in prefix until prefix + outputFrames - rate step rate) {
            val hz = (start until start + rate).count { tone[2 * it] <= 0f && tone[2 * it + 2] > 0f }
            check(hz in 438..442) { "Pitch moved from 440 Hz to $hz Hz" }
        }

        // Isolated attacks reveal duplicated grains, missing hits and accumulated clock drift.
        input.fill(0f)
        val hits = (1..15).map { it * outputFrames / 16 }
        for (hit in hits) {
            val source = (tempo.sourcePhase(hit.toDouble() / outputFrames, outgoing) * sourceFrames).roundToInt()
            input[2 * (prefix + source) + 1] = 1f
        }
        val clicks = render()
        val heard = (0 until outputFrames).filter { clicks[2 * (prefix + it) + 1] > 0.1f }
        check(heard.size == hits.size) { "Expected ${hits.size} attacks, got $heard" }
        for ((expected, actual) in hits.zip(heard)) {
            check(abs(expected - actual) <= rate / 100) { "Attack moved by ${actual - expected} frames" }
            check(clicks[2 * (prefix + actual) + 1] > 0.98f)
        }
    }
    println("PASS stereo tempo preview preserves pitch, attacks and adjacent dry audio")
}

private fun checkDeckClock() {
    val tempo = checkNotNull(MixTempo.create(List(17) { it * 500 }, List(17) { it * 480 }))
    val plan = Plan(109.2, 1.6, 120.0, 125.0, 4, "mix-power", false, 0.5, snap = true, tempo = tempo)
    for (outgoing in listOf(true, false)) {
        val clock = DeckClock(plan, outgoing)
        val cue = if (outgoing) plan.cueA else plan.cueB
        val beat = if (outgoing) 0.5 else 0.48
        for (i in 0..16) {
            val position = clock.displayTime(cue + i * beat) - cue
            check(abs(position - tempo.duration * tempo.beatPhase(i)) < 1e-9)
        }
        check(abs(clock.displayTime(cue + 16 * beat + 2.5) - cue - tempo.duration - 2.5) < 1e-9)
        for (i in -20..120) {
            val source = cue + i / 10.0
            check(abs(clock.sourceTime(clock.displayTime(source)) - source) < 1e-9)
        }
    }
}
