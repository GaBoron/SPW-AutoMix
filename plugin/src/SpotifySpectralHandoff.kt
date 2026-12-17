package automix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round
import kotlin.math.sqrt

/** Time-based cue search for track pairs that cannot maintain an audible beat match. */
internal object SpotifySpectralHandoff {
    private const val SAMPLES = 10
    private const val LOUDNESS_REFERENCE_LUFS = -14
    private const val CONTEXT_SECONDS = 0.8

    // Each cue pair is evaluated against the same small set of gain curves.
    private class Fade(val pivot: Double, val focused: Boolean) {
        val power = DoubleArray(SAMPLES) { incomingMixPower((it + 0.5) / SAMPLES, pivot, focused) }
        val overlap = DoubleArray(SAMPLES) { 2 * sqrt(power[it] * (1 - power[it])) }
    }

    private val fades = listOf(0.5, 0.36, 0.64).flatMap { listOf(Fade(it, false), Fade(it, true)) }

    private class Timeline(val profile: DspProfile, private val features: DspMixFeatures?) {
        val loudness = MixLoudness(profile, features)
        val start get() = loudness.audibleStart
        val end get() = loudness.audibleEnd
        val hasGrid get() = profile.bpmConfidence >= 0.35 && profile.beats.size >= 5 && profile.downbeats.isNotEmpty()

        // Only use real downbeats. The spectral timeline can contain artificial
        // half-second buckets across a passage without any tracked beats.
        fun downbeatCues(first: Double, last: Double, seconds: Double, outgoing: Boolean): List<Double> {
            val beats = profile.downbeats
            val indices = if (outgoing) beats.indices.reversed() else beats.indices
            return indices.asSequence().map { beats[it] }
                .filter { it - seconds / 2 in first..last && profile.beats.binarySearch(it) >= 0 }
                .take(24)
                .map { it - seconds / 2 }
                .toList()
        }

        fun sample(time: Double): DoubleArray {
            if (features != null) {
                val found = features.times.binarySearch(time)
                val index = (if (found >= 0) found else -found - 2).coerceIn(features.times.indices)
                return DoubleArray(DspMixFeatures.WIDTH) { features.value(index, it) }
            }
            return DoubleArray(DspMixFeatures.WIDTH).apply {
                val bass = profile.lowRatio1s.getOrNull(time.toInt()) ?: 0.0
                this[DspMixFeatures.BASS] = bass.coerceIn(0.0, 1.0)
            }
        }

        fun phraseBoundaryNear(time: Double): Double {
            val f = features ?: return 0.0
            if (f.times.isEmpty()) return 0.0
            val found = f.times.binarySearch(time)
            val center = (if (found >= 0) found else -found - 1).coerceIn(f.times.indices)
            var best = 0.0
            for (idx in (center - 1).coerceAtLeast(0)..(center + 1).coerceAtMost(f.times.lastIndex)) {
                if (abs(f.times[idx] - time) <= 0.35) {
                    best = maxOf(best, f.phraseBoundaries[idx].toDouble())
                }
            }
            return best
        }
    }

    private data class Window(
        val cue: Double,
        val samples: Array<DoubleArray>,
        val power: DoubleArray,
        val context: Double,
        val skippedProgram: Double,
        val normalization: Double,
        val phraseEdge: Double
    )

    private data class Choice(
        val a: Window, val b: Window, val bars: Int, val cost: Double,
        val bass: Double, val pivot: Double, val focused: Boolean, val centered: Boolean
    )

    fun plan(a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?, reason: String): DspRecommendation {
        val bpmA = a.outroBpm ?: a.bpm
        val bpmB = b.introBpm ?: b.bpm
        val out = Timeline(a, x)
        val into = Timeline(b, y)
        val fullSpectrum = x != null && y != null
        var best: Choice? = null
        var compared = 0
        fun search(bars: Int, centered: Boolean) {
            val seconds = minOf(bars * 240.0 / bpmA, a.duration, b.duration)
            val outgoing = windows(out, seconds, outgoing = true, centered)
            val incoming = windows(into, seconds, outgoing = false, centered)
            for (from in outgoing) {
                checkDspInterrupted()
                for (to in incoming) {
                    val limit = best?.cost ?: Double.POSITIVE_INFINITY
                    val choice = evaluate(from, to, bars, fullSpectrum, centered, limit)
                    if (choice != null) best = choice
                    compared++
                }
            }
        }
        if (minOf(a.duration, b.duration) * 1000 >= Plan.MIN_OVERLAP_MS) {
            for (bars in 1..2) search(bars, centered = false)
            // At incompatible tempos a single shared accent can still carry a
            // short handoff. Keep both decks at native speed and snap disabled.
            if (fullSpectrum && out.hasGrid && into.hasGrid && minOf(a.duration, b.duration) >= 240.0 / bpmA) {
                search(1, centered = true)
            }
        }
        val choice = best ?: return DspRecommendation(
            Plan(a.duration, 0.0, bpmA, bpmB, 1, "off", false, 0.5),
            listOf("G算法 · 可用音频不足以重叠，直接衔接")
        )
        // Restore the incoming low end before the handoff. Cutting both lows
        // at the same time leaves a hole in slower bass-heavy passages.
        val eq = if (choice.bass > 0.14) "bass-cut-long" else "none"
        val plan = Plan(
            milliseconds(choice.a.cue), milliseconds(choice.b.cue), bpmA, bpmB, choice.bars,
            if (choice.focused) "mix-handoff" else "mix-power",
            eq != "none", choice.pivot, eq = eq
        )
        val duration = minOf(plan.duration, a.duration - plan.cueA, b.duration - plan.cueB)
        val sources = if (fullSpectrum) "响度、音色和频段重叠" else "可用的响度和低频特征"
        val mode = if (choice.centered) "不锁拍淡化，仅在交接点对齐一次强拍" else "不锁拍淡化"
        return DspRecommendation(plan, listOf(
            "G算法 · $reason，使用$mode",
            "比较 $compared 组时间窗口，按${sources}与混音响度连续性选点",
            String.format(Locale.ROOT, "A %.3fs → B %.3fs，重叠 %.2fs · %s",
                plan.cueA, plan.cueB, duration, Plan.volumes.getValue(plan.volume))
        ))
    }

    private fun windows(track: Timeline, seconds: Double, outgoing: Boolean, centered: Boolean): List<Window> {
        val latest = (track.profile.duration - seconds).coerceAtLeast(0.0)
        val preferred = if (outgoing) track.end - seconds else track.start
        val anchor = preferred.coerceIn(0.0, latest)
        val first = if (outgoing) (anchor - 12.0).coerceAtLeast(0.0) else anchor
        // Only search beyond deck B's physical start when its entrance dynamics were measured.
        val entranceRange = minOf(24.0, track.profile.duration * 0.20)
        val last = if (outgoing || !track.loudness.detailed) anchor else (anchor + entranceRange).coerceAtMost(latest)
        val cues = if (centered) track.downbeatCues(first, last, seconds, outgoing) else {
            val steps = ceil((last - first) / 0.40).toInt().coerceAtLeast(1)
            (0..steps).map { first + (last - first) * it / steps }.distinct()
        }
        val normalization = if (track.profile.lufs > -60.0)
            MixLoudness.power((LOUDNESS_REFERENCE_LUFS - track.profile.lufs).coerceIn(-12.0, 6.0)) else 1.0
        return cues.map { cue ->
            val samples = Array(SAMPLES) { i -> track.sample(cue + seconds * (i + 0.5) / SAMPLES) }
            val power = DoubleArray(SAMPLES) { i ->
                val center = cue + seconds * (i + 0.5) / SAMPLES
                track.loudness.meanPower(center - 0.2, center + 0.2)
            }
            val context = if (outgoing) track.loudness.meanPower(cue - CONTEXT_SECONDS, cue)
                else track.loudness.meanPower(cue + seconds, cue + seconds + CONTEXT_SECONDS)
            val skipped = if (outgoing) track.loudness.programBetween(cue + seconds, track.profile.duration)
                else track.loudness.programBetween(0.0, cue)
            val phraseEdge = 0.45 * track.phraseBoundaryNear(cue) + 0.55 * track.phraseBoundaryNear(cue + seconds)
            Window(cue, samples, power, context, skipped, normalization, phraseEdge)
        }
    }

    private fun evaluate(
        a: Window, b: Window, bars: Int, fullSpectrum: Boolean, centered: Boolean, limit: Double
    ): Choice? {
        var timbre = 0.0
        var chroma = 0.0
        var bass = 0.0
        var vocal = 0.0
        var perc = 0.0
        for (i in 0 until SAMPLES) {
            val x = a.samples[i]
            val y = b.samples[i]
            bass += x[DspMixFeatures.BASS] * y[DspMixFeatures.BASS]
            vocal += x[DspMixFeatures.VOICE] * y[DspMixFeatures.VOICE]
            perc += x[DspMixFeatures.PERC] * y[DspMixFeatures.PERC]
            if (!fullSpectrum) continue
            for (band in 0 until DspMixFeatures.BANDS) {
                val t = x[band] - y[band]
                val c = x[band + DspMixFeatures.CHROMA] - y[band + DspMixFeatures.CHROMA]
                timbre += t * t
                chroma += c * c
            }
        }
        bass /= SAMPLES
        vocal /= SAMPLES
        perc /= SAMPLES
        // Prefer a similar-sounding cue closer to the edge and aligned with major phrase boundaries.
        val trim = 0.011 * a.skippedProgram + 0.010 * b.skippedProgram
        val phraseBonus = if (fullSpectrum) 0.035 * (a.phraseEdge + b.phraseEdge) * 0.5 else 0.0
        // Prefer one shared accent when the gain and timbre fit is comparable.
        // A bad level mismatch or excessive trimming can still outweigh it.
        val beatBonus = if (centered) 0.065 + (0.5 * perc).coerceAtMost(0.035) else 0.0
        val fixedCost = trim - phraseBonus - beatBonus +
            0.08 * sqrt(timbre / SAMPLES) + 0.08 * sqrt(chroma / SAMPLES) + 0.07 * (bars - 1)
        // All bonuses are included above. Remaining fade penalties are non-negative,
        // so neither a losing pair nor a losing partial sum can overtake the winner.
        if (fixedCost >= limit) return null
        var bestCost = limit
        var bestFade = fades.first()
        // These scores are products of two beat averages, not single-deck levels.
        val busyDrums = perc >= 0.02 || centered && perc >= 0.01
        val crowded = fullSpectrum && (vocal >= 0.005 || bass >= 0.12 || busyDrums)
        fadeLoop@ for (fade in fades) {
            if (fade.focused && !crowded || centered && fade.pivot != 0.5) continue
            var cost = 0.0
            var worstDip = 0.0
            for (i in 0 until SAMPLES) {
                val u = (i + 0.5) / SAMPLES
                val incoming = fade.power[i]
                val mixA = (1.0 - incoming) * a.power[i]
                val mixB = incoming * b.power[i]
                val targetA = (1.0 - u) * a.context
                val targetB = u * b.context
                val raw = loudnessDeviation(mixA + mixB, targetA + targetB)
                val normalized = loudnessDeviation(mixA * a.normalization + mixB * b.normalization,
                    targetA * a.normalization + targetB * b.normalization)
                if (mixA + mixB < targetA + targetB) worstDip = maxOf(worstDip, raw)
                val coexistence = 2 * sqrt(a.power[i] * b.power[i]) / (a.power[i] + b.power[i] + 1e-12)
                val xa = a.samples[i]
                val yb = b.samples[i]
                val vocalStep = xa[DspMixFeatures.VOICE] * yb[DspMixFeatures.VOICE]
                val bassStep = xa[DspMixFeatures.BASS] * yb[DspMixFeatures.BASS]
                val drumClash = xa[DspMixFeatures.PERC] * yb[DspMixFeatures.PERC]
                cost += 0.04 * (raw + normalized) +
                    fade.overlap[i] * coexistence * (0.7 * vocalStep + 0.16 * bassStep + 0.65 * drumClash)
                if (fixedCost + cost / SAMPLES >= bestCost) continue@fadeLoop
            }
            // Two different rhythms coincide only at the shared downbeat.
            // Shorten their audible overlap unless a wider fade fits the levels better.
            val focusCost = when {
                !fade.focused && centered && crowded -> 0.012
                fade.focused && !busyDrums && !centered -> 0.010
                else -> 0.0
            }
            // One pronounced hole can be masked by the mean over an otherwise smooth fade.
            cost = fixedCost + cost / SAMPLES + 0.012 * worstDip + 0.08 * abs(fade.pivot - 0.5) + focusCost
            if (cost < bestCost) {
                bestCost = cost
                bestFade = fade
            }
        }
        if (bestCost >= limit) return null
        return Choice(a, b, bars, bestCost, bass, bestFade.pivot, bestFade.focused, centered)
    }

    private fun loudnessDeviation(power: Double, reference: Double): Double {
        val delta = MixLoudness.decibels(power) - MixLoudness.decibels(reference)
        val excess = (abs(delta) - if (delta < 0) 1.5 else 2.5).coerceIn(0.0, 16.0)
        return 0.35 * abs(delta).coerceAtMost(16.0) + 0.65 * excess
    }

    private fun milliseconds(value: Double) = round(value * 1000) / 1000
}
