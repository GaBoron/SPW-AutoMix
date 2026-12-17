package automix

import kotlin.math.abs
import kotlin.math.ceil

/** Rank proposed blends on their playback timeline without decoding audio inside the planner. */
internal object SpotifyBlendCost {
    private const val CONTEXT = 0.8

    // Cheap block averages screen all pairs before sampling the actual envelopes.
    fun screen(plan: Plan, a: MixLoudness, b: MixLoudness, endA: Double, endB: Double): Double {
        if (!a.detailed || !b.detailed) return 0.0
        val before = a.meanPower(plan.cueA - CONTEXT, plan.cueA)
        val after = b.meanPower(endB, endB + CONTEXT)
        val stepA = (endA - plan.cueA) / 8
        val stepB = (endB - plan.cueB) / 8
        var cost = 0.0
        for (i in 0..7) {
            val u = (i + 0.5) / 8
            val w = incomingMixPower(u, plan.pivot, plan.volume == "mix-handoff")
            val pa = a.meanPower(plan.cueA + stepA * i, plan.cueA + stepA * (i + 1))
            val pb = b.meanPower(plan.cueB + stepB * i, plan.cueB + stepB * (i + 1))
            val actual = pa * (1 - w) + pb * w
            val target = before * (1 - u) + after * u
            cost += abs(MixLoudness.decibels(actual) - MixLoudness.decibels(target)).coerceAtMost(16.0)
        }
        return 0.018 * cost / 8
    }

    fun estimate(plan: Plan, a: MixLoudness, b: MixLoudness, x: DspMixFeatures, y: DspMixFeatures): Double {
        if (!a.detailed || !b.detailed) return 0.0
        val tempo = plan.beatTempo
        val duration = plan.duration
        val length = kotlin.math.round(duration * 1000).toLong()
        val knots = TransitionWindow(0, 0, length, 0, length).gains(plan)
        val eqA = plan.eqEnvelope(0)
        val eqB = plan.eqEnvelope(1)
        val before = a.meanPower(plan.cueA - CONTEXT, plan.cueA)
        val endB = plan.cueB + (tempo?.sourceSeconds(false) ?: duration)
        val after = b.meanPower(endB, endB + CONTEXT)
        val steps = ceil(duration / 0.10).toInt().coerceIn(8, 192)
        var knot = 0
        var sum = 0.0
        var worstDip = 0.0
        var worstRise = 0.0
        for (i in 0..steps) {
            val u = i.toDouble() / steps
            while (knot < knots.lastIndex - 1 && knots[knot + 1].first < u) knot++
            val left = knots[knot]
            val right = knots[knot + 1]
            val t = (u - left.first) / (right.first - left.first)
            val ga = left.second + (right.second - left.second) * t
            val gb = left.third + (right.third - left.third) * t
            val timeA = plan.cueA + (tempo?.let { it.sourcePhase(u, true) * it.sourceSeconds(true) } ?: (duration * u))
            val timeB = plan.cueB + (tempo?.let { it.sourcePhase(u, false) * it.sourceSeconds(false) } ?: (duration * u))
            val ix = x.indexAt(timeA)
            val iy = y.indexAt(timeB)
            val pa = a.meanPower(timeA - 0.2, timeA + 0.2) * ga * ga * lowShelf(x, ix, eqA, u)
            val pb = b.meanPower(timeB - 0.2, timeB + 0.2) * gb * gb * lowShelf(y, iy, eqB, u)
            val reference = before * (1 - u) + after * u
            val db = MixLoudness.decibels(pa + pb) - MixLoudness.decibels(reference)
            worstDip = maxOf(worstDip, -db)
            worstRise = maxOf(worstRise, db)
            val voices = x.value(ix, DspMixFeatures.VOICE) * y.value(iy, DspMixFeatures.VOICE)
            sum += 0.075 * abs(db).coerceAtMost(14.0) + ga * gb * (voices * 6.0).coerceAtMost(0.5)
        }
        // Check for dropouts independently: an earlier surge can otherwise
        // hide a second, nearly as large hole at the bass handover.
        return sum / (steps + 1) + 0.045 * (worstRise - 3.0).coerceIn(0.0, 12.0) +
            0.09 * (worstDip - 3.0).coerceIn(0.0, 12.0)
    }

    private fun DspMixFeatures.indexAt(time: Double): Int {
        val hit = times.binarySearch(time)
        return (if (hit >= 0) hit else -hit - 2).coerceIn(times.indices)
    }

    private fun lowShelf(features: DspMixFeatures, i: Int, envelope: EqEnvelope?, phase: Double): Double {
        if (envelope == null) return 1.0
        // The raw sub-200 Hz ratio overstates its share of K-weighted loudness.
        val low = features.value(i, DspMixFeatures.BASS) * 0.65
        return 1.0 - low * (1.0 - MixLoudness.power(EqBand.Low.cutDb * envelope.attenuationAt(phase)))
    }
}
