package automix

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class MixAlgorithm(val label: String) {
    Original("J算法"),
    Spotify("G算法")
}

internal object SpotifyMixPlanning {
    private enum class Grid(val label: String) {
        Downbeat("强拍"), Beat("普通拍点")
    }

    private data class BeatRatio(val strideA: Int, val strideB: Int) {
        val straight get() = strideA == strideB
    }

    private data class Span(val start: Int, val end: Int, val time: Double, val duration: Double) {
        val bpm = (end - start) * 60.0 / duration
    }

    private class Deck(val profile: DspProfile, val features: DspMixFeatures, val drops: Set<Double>) {
        val levels = MixLoudness(profile, features)
        val first = if (levels.detailed) levels.audibleStart else features.audibleStart
        val last = if (levels.detailed) levels.audibleEnd else features.audibleEnd
        // The local descriptors also track first/last beats above -14 dB
        // relative to the track's 80th percentile. Use these as fade edges.
        val afterFadeIn = maxOf(first, features.audibleStart)
        val beforeFadeOut = minOf(last, features.audibleEnd)
        val sections by lazy(LazyThreadSafetyMode.NONE) { features.sectionBoundaries(profile) }
    }

    private data class Candidate(
        val plan: Plan, val drift: Double, val bass: Double, val vocalOverlap: Double,
        val cost: SpotifyCueCosts, val penalty: Double, val absolute: Double, val ratio: BeatRatio
    )

    private data class Match(val candidate: Candidate, val compared: Int, val grid: Grid)

    fun transition(
        a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?,
        dropsA: Set<Double> = emptySet(), dropsB: Set<Double> = emptySet()
    ): DspRecommendation {
        if (x == null || y == null) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "逐拍特征不完整")
        }
        if (minOf(a.bpmConfidence, b.bpmConfidence) < 0.35 || a.beats.size < 5 || b.beats.size < 5) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "拍网可靠度不足")
        }

        val out = Deck(a, x, dropsA)
        val into = Deck(b, y, dropsB)
        val match = search(out, into, Grid.Downbeat) ?: search(out, into, Grid.Beat)
            ?: return SpotifySpectralHandoff.plan(a, b, x, y, "原速拍点漂移过大或可用拍点窗口不足")
        val chosen = match.candidate
        val plan = chosen.plan
        val rhythm = if (chosen.ratio.straight) match.grid.label else "倍半速${match.grid.label}"
        val timing = if (plan.beatTempo != null) {
            String.format(Locale.ROOT, "逐拍保调变速 %.1f → %.1f BPM", plan.bpmA, plan.bpmB)
        } else String.format(Locale.ROOT, "原速偏差最大 %.0f ms", chosen.drift * 1000)
        return DspRecommendation(plan, listOf(
            "G算法 · 比较 ${match.compared} 组${rhythm}窗口，按音色、和声、响度、人声、段落与 Drop 归一化选点",
            String.format(Locale.ROOT, "A %.3fs → B %.3fs，%d 小节，%s", plan.cueA, plan.cueB, plan.bars, timing),
            String.format(Locale.ROOT, "人声重叠代理 %.0f%% / 低频重叠 %.0f%% · %s + %s + %s",
                chosen.vocalOverlap * 100, chosen.bass * 100, Plan.volumes.getValue(plan.volume), plan.eq, plan.filter)
        ))
    }

    private fun search(out: Deck, into: Deck, grid: Grid): Match? {
        var compared = 0
        var best: Candidate? = null
        var bestCost = Double.POSITIVE_INFINITY
        val lengths = if (grid == Grid.Downbeat) intArrayOf(4, 2, 8, 1) else intArrayOf(4, 2, 1)
        val ratios = listOf(BeatRatio(1, 1), BeatRatio(1, 2), BeatRatio(2, 1))
        val entrances = mutableMapOf<Int, List<Span>>()
        for (bars in lengths) {
            val outgoing = spans(out, 4 * bars, grid, outgoing = true)
            for (ratio in ratios) {
                val candidates = ArrayList<Candidate>()
                val range = SpotifyCueCosts.Range()
                val beats = 4 * bars * ratio.strideB / ratio.strideA
                val incoming = entrances.getOrPut(beats) { spans(into, beats, grid, outgoing = false) }
                for (from in outgoing) {
                    checkDspInterrupted()
                    for (to in incoming) {
                        // Compare the local phrase clocks, including half- and double-time
                        // passages that the track-wide BPM estimate cannot distinguish.
                        if (abs(to.duration - from.duration) > from.duration * 0.22) continue
                        val candidate = evaluate(out, into, from, to, bars, ratio) ?: continue
                        range.include(candidate.cost)
                        candidates += candidate
                        compared++
                    }
                }
                // A minimum of zero in a one-pair matrix need not be a good
                // match. Use relative costs only within a fixed beat count.
                // G's existing safeguards use absolute time and dB. A full
                // min-max range can come from tiny differences between cues;
                // keep it on the scale of the previous acoustic cost.
                val ranked = candidates.map { (0.4 * range.score(it.cost) + it.penalty) to it }.sortedBy { it.first }
                var localBest = Double.POSITIVE_INFINITY
                var winner: Candidate? = null
                var absoluteCost = 0.0
                for ((score, candidate) in ranked.take(24)) {
                    if (score >= localBest) break
                    val blend = SpotifyBlendCost.estimate(candidate.plan, out.levels, into.levels,
                        out.features, into.features)
                    if (score + blend < localBest) {
                        localBest = score + blend
                        winner = candidate
                        absoluteCost = candidate.absolute + candidate.penalty + blend
                    }
                }
                if (winner != null && absoluteCost < bestCost) {
                    best = winner
                    bestCost = absoluteCost
                }
            }
        }
        return best?.let { Match(it, compared, grid) }
    }

    private fun spans(
        deck: Deck, beats: Int, grid: Grid, outgoing: Boolean
    ): List<Span> {
        val times = deck.features.times
        // §4.1.3 constrains the outgoing END, but the incoming START.
        val first = deck.first
        val last = deck.last
        val earliestEnd = deck.profile.duration * 0.75
        val latestStart = deck.profile.duration * 0.20
        val realBeats = deck.profile.beats
        val points = if (grid == Grid.Downbeat) deck.profile.downbeats else realBeats
        val windows = points.asIterable().mapNotNull { time ->
            val start = times.binarySearch(time)
            val end = start + beats
            if (start < 0 || end !in times.indices) return@mapNotNull null
            // Reject windows crossing synthetic 0.5 s gap anchors inserted by DspMixAnalysis.featureGrid.
            val beatStart = realBeats.binarySearch(time)
            val beatEnd = beatStart + beats
            if (beatStart < 0 || beatEnd !in realBeats.indices || abs(realBeats[beatEnd] - times[end]) > 1e-4) {
                return@mapNotNull null
            }
            val audible = if (outgoing) times[end] in earliestEnd..deck.beforeFadeOut
                else time in deck.afterFadeIn..latestStart
            if (!audible || time < first || times[end] > last) return@mapNotNull null
            val span = Span(start, end, time, times[end] - time)
            val period = span.duration / beats
            span.takeIf {
                it.bpm in 30.0..300.0 &&
                    (start until end).all { i -> (times[i + 1] - times[i]) / period in 0.65..1.35 }
            }
        }
        // Bound the cross product on long recordings; keep both edges and
        // sample the entire valid region instead of truncating to 45 seconds.
        val limit = if (grid == Grid.Downbeat) 96 else 48
        if (windows.size <= limit) return windows
        return List(limit) { windows[it * windows.lastIndex / (limit - 1)] }
    }

    private fun evaluate(
        out: Deck, into: Deck, from: Span, to: Span, bars: Int, ratio: BeatRatio
    ): Candidate? {
        val a = out.profile
        val b = into.profile
        val x = out.features
        val y = into.features
        val count = (from.end - from.start) / ratio.strideA
        val beat = 60.0 / maxOf(from.bpm, to.bpm)
        val driftLimit = 0.35 * beat
        val deviations = DoubleArray(count + 1) { offset ->
            (y.times[to.start + offset * ratio.strideB] - to.time) -
                (x.times[from.start + offset * ratio.strideA] - from.time)
        }
        val low = deviations.min()
        val high = deviations.max()
        val tempo = if (ratio.straight && bars >= 2 && minOf(a.bpmConfidence, b.bpmConfidence) >= 0.45 &&
            maxOf(abs(low), abs(high)) >= 0.024 && abs(to.duration / from.duration - 1.0) < 0.076) {
            fun offsets(f: DspMixFeatures, span: Span) =
                (span.start..span.end).map { ((f.times[it] - span.time) * 1000).roundToInt() }
            MixTempo.fit(offsets(x, from), offsets(y, to))?.takeIf {
                from.time + it.duration <= a.duration && to.time + it.duration <= b.duration
            }
        } else null
        val duration = tempo?.duration ?: from.duration
        val minShift = maxOf(into.afterFadeIn - to.time, high - driftLimit)
        val maxShift = minOf(b.duration - duration - to.time, low + driftLimit, b.duration * 0.20 - to.time)
        if (tempo == null && minShift > maxShift) return null

        fun value(features: DspMixFeatures, start: Int, stride: Int, feature: Int): Double {
            val first = features.value(start, feature)
            return if (stride == 1) first else (first + features.value(start + 1, feature)) * 0.5
        }

        var timbre = 0.0
        var chroma = 0.0
        var percussion = 0.0
        var quiet = 0.0
        var vocals = 0.0
        var vocalOverlap = 0.0
        var bass = 0.0
        var power = 0.0
        var voiceAFirstHalf = 0.0
        var voiceBFirstHalf = 0.0
        var firstHalfCount = 0
        var bassChange = 0.0
        var prevBass = -1.0
        for (k in 0 until count) {
            val i = from.start + k * ratio.strideA
            val j = to.start + k * ratio.strideB
            val weight = sin(PI * (k + 0.5) / count)
            for (f in 0 until DspMixFeatures.BANDS) {
                val tone = value(x, i, ratio.strideA, f) - value(y, j, ratio.strideB, f)
                val pitchBand = f + DspMixFeatures.CHROMA
                val pitch = value(x, i, ratio.strideA, pitchBand) - value(y, j, ratio.strideB, pitchBand)
                timbre += tone * tone
                chroma += pitch * pitch
            }
            quiet += 1.0 - (value(x, i, ratio.strideA, DspMixFeatures.LEVEL) +
                value(y, j, ratio.strideB, DspMixFeatures.LEVEL)) * 0.5
            val voiceA = value(x, i, ratio.strideA, DspMixFeatures.VOICE)
            val voiceB = value(y, j, ratio.strideB, DspMixFeatures.VOICE)
            vocals += (voiceA + voiceB) * 0.5
            vocalOverlap += weight * voiceA * voiceB
            if (k < (count + 1) / 2) {
                voiceAFirstHalf += voiceA
                voiceBFirstHalf += voiceB
                firstHalfCount++
            }
            val bassA = value(x, i, ratio.strideA, DspMixFeatures.BASS)
            val bassB = value(y, j, ratio.strideB, DspMixFeatures.BASS)
            percussion += weight * value(x, i, ratio.strideA, DspMixFeatures.PERC) *
                value(y, j, ratio.strideB, DspMixFeatures.PERC)
            bass += weight * bassA * bassB
            val combinedBass = (bassA + bassB) * 0.5
            if (prevBass >= 0.0) bassChange += abs(combinedBass - prevBass)
            prevBass = combinedBass
            power += weight
        }
        if (quiet / count > 0.85) return null

        val bar = 4 / ratio.strideA
        var pivotStep = count / 2
        var pivotCost = Double.POSITIVE_INFINITY
        val handoffs = (bar until count step bar).filter { it in count / 4..3 * count / 4 }.ifEmpty { listOf(pivotStep) }
        for (offset in handoffs) {
            val i = from.start + offset * ratio.strideA
            val j = to.start + offset * ratio.strideB
            val voice = x.value(i, DspMixFeatures.VOICE) + y.value(j, DspMixFeatures.VOICE)
            val novelty = 0.55 * (x.boundaries[i] + y.boundaries[j]) +
                0.45 * (x.phraseBoundaries[i] + y.phraseBoundaries[j])
            val phase = offset.toDouble() / count
            val phaseError = if (tempo == null) abs(deviations[offset] - deviations[offset].coerceIn(minShift, maxShift)) else 0.0
            val cost = voice - novelty * 0.7 + abs(phase - 0.5) + phaseError / beat
            if (cost < pivotCost) {
                pivotStep = offset
                pivotCost = cost
            }
        }
        val shift = if (tempo != null) 0.0 else deviations[pivotStep].coerceIn(minShift, maxShift)
        val cueB = to.time + shift
        val drift = if (tempo != null) 0.0 else maxOf(abs(low - shift), abs(high - shift))
        val pivotIndex = from.start + pivotStep * ratio.strideA
        var pivot = tempo?.beatPhase(pivotStep) ?: ((x.times[pivotIndex] - from.time) / duration).coerceIn(0.25, 0.75)
        val mask = vocalOverlap / power
        val lowOverlap = bass / power
        val harmonicDistance = sqrt(chroma / (2 * count))
        val drums = percussion / power
        val gentle = (bars >= 8 || maxOf(from.bpm, to.bpm) < 95.0) && bassChange / (count - 1) < 0.14
        val leadingVoice = (voiceAFirstHalf - voiceBFirstHalf) / firstHalfCount
        // Drop cuts are only safe on an actual incoming accent. Finish the
        // short gain ramp and the low-frequency swap before its attack.
        val dropStep = ((pivotStep - 2).coerceAtLeast(1)..(pivotStep + 2).coerceAtMost(count - 1))
            .maxBy { y.drops[to.start + it * ratio.strideB] - 0.02 * abs(it - pivotStep) }
        val dropIndex = to.start + dropStep * ratio.strideB
        val dropTime = y.times[dropIndex] - cueB
        val dropPhase = (tempo?.playbackSeconds(dropTime, false) ?: dropTime) / duration
        val dropCut = bars <= 4 && dropPhase in 0.28..0.75 && y.drops[dropIndex] >= 0.55 &&
            lowOverlap > 0.14 && mask < 0.018 && (tempo != null || abs(deviations[dropStep] - shift) < 0.040)
        val drumDrift = if (tempo == null) drums * (drift / 0.10).coerceAtMost(1.5) else 0.0
        val focused = mask > 0.010 || harmonicDistance > 0.52 || drumDrift > 0.042
        val eq = when {
            lowOverlap > 0.14 -> "fast-bass-cut"
            lowOverlap > 0.09 -> "bass-cut-fast"
            else -> "none"
        }
        val (volume, bassMode, filter) = when {
            dropCut -> {
                pivot = dropPhase - 0.125 / (4 * bars)
                Triple("dip-cut", "bass-gap", "none")
            }
            leadingVoice > 0.08 && mask < 0.012 && drumDrift < 0.04 ->
                Triple("duck-bed", eq, "low-out")
            gentle && lowOverlap < 0.14 && !focused && drums < 0.025 ->
                Triple("slow-melt", eq, "low-out-full")
            else -> Triple(if (focused) "mix-handoff" else "mix-power", eq,
                if (mask > 0.020) "low-out" else "none")
        }
        val plan = Plan(
            milliseconds(from.time), milliseconds(cueB), from.bpm, to.bpm, bars, volume,
            bassMode != "none", pivot, filter, eq = bassMode, snap = true, tempo = tempo
        )
        val endA = from.time + from.duration
        val endB = cueB + (tempo?.sourceSeconds(false) ?: duration)
        val tail = out.levels.programBetween(endA, a.duration)
        val head = into.levels.programBetween(0.0, cueB)
        // Keep the full search region for long fades and padded recordings,
        // but don't sacrifice an entire verse to force a beat match.
        if (maxOf(head, tail) > 24.0) return null
        val missingDrops = SpotifyCueCosts.missing(x.times[from.end] in out.drops, y.times[to.end] in into.drops)
        val missingSections = SpotifyCueCosts.missing(out.sections[from.end], into.sections[to.end])
        val cost = SpotifyCueCosts(timbre, chroma, quiet / count, 2 * vocals / count, missingDrops, missingSections)
        val lengthCost = when (bars) {
            1 -> 0.135
            2 -> 0.07
            8 -> 0.045 + mask * 0.35
            else -> 0.0
        }
        // Penalize each additional second of audible program inside the guard.
        fun trim(seconds: Double) = 0.0035 * seconds + 0.009 * (seconds - 12.0).coerceAtLeast(0.0)
        val absolute = 0.17 * sqrt(timbre / (2 * count)) + 0.17 * harmonicDistance + 0.10 * quiet / count +
            0.24 * vocals / count + SpotifyCueCosts.DROP_WEIGHT * missingDrops / 2 + 0.16 * missingSections / 2
        val penalty = 0.55 * mask + 0.08 * drift / driftLimit + 0.48 * drumDrift + lengthCost +
            trim(tail) + trim(head) +
            SpotifyBlendCost.screen(plan, out.levels, into.levels, endA, endB)
        return Candidate(plan, drift, lowOverlap, mask, cost, penalty, absolute, ratio)
    }

    data class EdgeProfile(
        val bpm: Double,
        val key: String?,
        val timbre: DoubleArray?,
        val energy: Double,
        val voice: Double = 0.0
    )

    data class Track(val index: Int, val reliable: Boolean, val intro: EdgeProfile, val outro: EdgeProfile) :
        PlaylistTrackSummary

    fun sequenceTrack(index: Int, profile: DspProfile, features: DspMixFeatures?): Track {
        val levels = MixLoudness(profile, features)
        val start = if (levels.detailed) levels.audibleStart else features?.audibleStart ?: 0.0
        val end = if (levels.detailed) levels.audibleEnd else features?.audibleEnd ?: profile.duration
        val span = ((end - start) * 0.25).coerceIn(3.0, 24.0)
        fun edge(from: Double, to: Double, bpm: Double?, key: DspTonality.Key?): EdgeProfile {
            val energy = (0..8).sumOf { MixLoudness.power(levels.level(from + (to - from) * it / 8)) } / 9
            val voice = features?.featureMean(DspMixFeatures.VOICE, from, to) ?: 0.0
            return EdgeProfile(bpm ?: profile.bpm, key?.camelot ?: profile.camelot,
                features?.timbreMean(from, to), MixLoudness.decibels(energy), voice)
        }
        val intro = edge(start, minOf(start + span, end), profile.introBpm, profile.introKey)
        val outro = edge(maxOf(start, end - span), end, profile.outroBpm, profile.outroKey)
        return Track(index, profile.bpmConfidence >= 0.35, intro, outro)
    }

    fun sequence(input: List<Track?>, anchorFirst: Boolean = false): PlaylistSequenceResult =
        SpotifySequencing.sequence(input, anchorFirst)

    private fun milliseconds(value: Double) = kotlin.math.round(value * 1000.0) / 1000.0
}
