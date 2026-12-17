package automix

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log2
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

    private class Deck(val profile: DspProfile, val features: DspMixFeatures) {
        val levels = MixLoudness(profile, features)
        val first = if (levels.detailed) levels.audibleStart else features.audibleStart
        val last = if (levels.detailed) levels.audibleEnd else features.audibleEnd
    }

    private data class Candidate(
        val plan: Plan, val drift: Double, val bass: Double, val vocalOverlap: Double,
        val score: Double, val ratio: BeatRatio
    )

    private data class Match(val candidate: Candidate, val compared: Int, val grid: Grid)

    fun transition(a: DspProfile, b: DspProfile, x: DspMixFeatures?, y: DspMixFeatures?): DspRecommendation {
        if (x == null || y == null) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "逐拍特征不完整")
        }
        if (minOf(a.bpmConfidence, b.bpmConfidence) < 0.35 || a.beats.size < 5 || b.beats.size < 5) {
            return SpotifySpectralHandoff.plan(a, b, x, y, "拍网可靠度不足")
        }

        val out = Deck(a, x)
        val into = Deck(b, y)
        val match = search(out, into, Grid.Downbeat) ?: search(out, into, Grid.Beat)
            ?: return SpotifySpectralHandoff.plan(a, b, x, y, "原速拍点漂移过大或可用拍点窗口不足")
        val chosen = match.candidate
        val plan = chosen.plan
        val rhythm = if (chosen.ratio.straight) match.grid.label else "倍半速${match.grid.label}"
        val timing = if (plan.beatTempo != null) {
            String.format(Locale.ROOT, "逐拍保调变速 %.1f → %.1f BPM", plan.bpmA, plan.bpmB)
        } else String.format(Locale.ROOT, "原速偏差最大 %.0f ms", chosen.drift * 1000)
        return DspRecommendation(plan, listOf(
            "G算法 · 比较 ${match.compared} 组${rhythm}窗口，按乐句、音色、鼓点、人声与混音响度选点",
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
            val shortlist = ArrayList<Candidate>()
            for (ratio in ratios) {
                val beats = 4 * bars * ratio.strideB / ratio.strideA
                val incoming = entrances.getOrPut(beats) { spans(into, beats, grid, outgoing = false) }
                for (from in outgoing) {
                    checkDspInterrupted()
                    for (to in incoming) {
                        // Compare the local phrase clocks, including half- and double-time
                        // passages that the track-wide BPM estimate cannot distinguish.
                        if (abs(to.duration - from.duration) > from.duration * 0.22) continue
                        val candidate = evaluate(out, into, from, to, bars, ratio) ?: continue
                        shortlist += candidate
                        compared++
                    }
                }
            }
            // Bound the expensive envelope simulation independently for each length.
            for (candidate in shortlist.sortedBy { it.score }.take(24)) {
                val score = candidate.score + SpotifyBlendCost.estimate(candidate.plan, out.levels, into.levels,
                    out.features, into.features)
                if (score < bestCost) {
                    best = candidate
                    bestCost = score
                }
            }
        }
        return best?.let { Match(it, compared, grid) }
    }

    private fun spans(
        deck: Deck, beats: Int, grid: Grid, outgoing: Boolean
    ): List<Span> {
        val times = deck.features.times
        // Apply the paper's head and tail regions to the audible span, including quiet program.
        val first = deck.first
        val last = deck.last
        val audibleLength = last - first
        val searchSeconds = if (grid == Grid.Downbeat) 45.0 else 18.0
        val earliestEnd = last - (audibleLength * 0.25).coerceAtMost(searchSeconds)
        val latestStart = first + (audibleLength * 0.20).coerceAtMost(searchSeconds)
        val realBeats = deck.profile.beats
        val points = if (grid == Grid.Downbeat) deck.profile.downbeats else realBeats
        return points.asIterable().mapNotNull { time ->
            val start = times.binarySearch(time)
            val end = start + beats
            if (start < 0 || end !in times.indices) return@mapNotNull null
            // Reject windows crossing synthetic 0.5 s gap anchors inserted by DspMixAnalysis.featureGrid.
            val beatStart = realBeats.binarySearch(time)
            val beatEnd = beatStart + beats
            if (beatStart < 0 || beatEnd !in realBeats.indices || abs(realBeats[beatEnd] - times[end]) > 1e-4) {
                return@mapNotNull null
            }
            val audible = if (outgoing) times[end] in earliestEnd..(last + 0.15)
                else time in (first - 0.25)..latestStart
            if (!audible || time < first - 0.25 || times[end] > deck.profile.duration) return@mapNotNull null
            val span = Span(start, end, time, times[end] - time)
            val period = span.duration / beats
            span.takeIf {
                it.bpm in 30.0..300.0 &&
                    (start until end).all { i -> (times[i + 1] - times[i]) / period in 0.65..1.35 }
            }
        }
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
        val minShift = maxOf(-to.time, high - driftLimit)
        val maxShift = minOf(b.duration - duration - to.time, low + driftLimit)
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
                timbre += weight * tone * tone
                chroma += weight * pitch * pitch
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
        val harmonicDistance = sqrt(chroma / (2 * power))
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
        val startPhrase = 0.35 * x.phraseBoundaries[from.start] + 0.65 * y.phraseBoundaries[to.start]
        val endPhrase = 0.45 * x.phraseBoundaries[from.end] + 0.55 * y.phraseBoundaries[to.end]
        val phrase = 0.45 * startPhrase + 0.55 * endPhrase
        val drop = 0.35 * x.drops[from.end] + 0.65 * y.drops[to.end]
        val lengthCost = when (bars) {
            1 -> 0.135
            2 -> 0.07
            8 -> 0.045 + mask * 0.35
            else -> 0.0
        }
        // Keep a cost for every additional second of audible program. A cap would
        // make skipping an entire verse as cheap as skipping the start of it.
        fun trim(seconds: Double) = 0.0035 * seconds + 0.0025 * (seconds - 12.0).coerceAtLeast(0.0)
        val score = 0.17 * sqrt(timbre / (2 * power)) + 0.17 * harmonicDistance + 0.10 * quiet / count +
            0.24 * vocals / count + 0.55 * mask + 0.07 * (1.0 - drop) + 0.16 * (1.0 - phrase) +
            0.08 * drift / driftLimit + 0.48 * drumDrift + lengthCost +
            trim(tail) + trim(head) +
            SpotifyBlendCost.screen(plan, out.levels, into.levels, endA, endB)
        return Candidate(plan, drift, lowOverlap, mask, score, ratio)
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

    fun sequence(input: List<Track?>, anchorFirst: Boolean = false): PlaylistSequenceResult {
        val tracks = input.filterNotNull()
        val path = ArrayDeque<Track>()
        val waiting = tracks.toMutableSet()
        val anchor = input.firstOrNull()?.takeIf { anchorFirst }
        if (tracks.isNotEmpty()) {
            val seed = anchor ?: tracks.firstOrNull(Track::reliable) ?: tracks.first()
            path.add(seed)
            waiting.remove(seed)
        }
        // Extend either end with its directed outgoing-to-incoming cost.
        // Retain each unused vertex's cost for the unchanged end.
        val headCosts = DoubleArray(input.size)
        val tailCosts = DoubleArray(input.size)
        var updateHead = true
        var updateTail = true
        while (waiting.isNotEmpty()) {
            checkDspInterrupted()
            var next: Track? = null
            var prepend = false
            var best = Double.POSITIVE_INFINITY
            val head = path.first()
            val tail = path.last()
            for (track in waiting) {
                val i = track.index
                if (anchor == null && updateHead) headCosts[i] = edgeCost(track, head)
                if (updateTail) tailCosts[i] = edgeCost(tail, track)
                val atHead = anchor == null && headCosts[i] < tailCosts[i]
                val cost = if (atHead) headCosts[i] else tailCosts[i]
                if (cost < best) {
                    next = track
                    prepend = atHead
                    best = cost
                }
            }
            val selected = checkNotNull(next)
            waiting.remove(selected)
            if (prepend) path.addFirst(selected) else path.addLast(selected)
            updateHead = prepend
            updateTail = !prepend
        }

        val ordered = path.toList()
        val longest = ArrayList<Track>()
        var start = 0
        var weak = 0
        for (i in ordered.indices) {
            val end = i == ordered.lastIndex || !strong(ordered[i], ordered[i + 1])
            if (!end) continue
            if (i < ordered.lastIndex) weak++
            if (i - start + 1 > longest.size) {
                longest.clear()
                longest.addAll(ordered.subList(start, i + 1))
            }
            start = i + 1
        }
        val missing = input.indices.filter { input[it] == null }
        if (ordered.isNotEmpty() || missing.isNotEmpty()) {
            weak += if (ordered.isEmpty()) missing.size - 1 else missing.size
        }
        return PlaylistSequenceResult(
            longest.takeIf { it.size >= 2 }.orEmpty().map(Track::index),
            ordered.map(Track::index) + missing, ordered.size, weak
        )
    }

    private fun strong(a: Track, b: Track): Boolean =
        a.reliable && b.reliable && Plan.canAlignBeatMatch(a.outro.bpm, b.intro.bpm, 2) &&
            keyDistance(a.outro.key, b.intro.key) <= 0.6

    private fun edgeCost(a: Track, b: Track): Double {
        val from = a.outro
        val to = b.intro
        val octaves = abs(log2(from.bpm / to.bpm))
        val tempo = if (a.reliable && b.reliable) {
            minOf(octaves, abs(octaves - octaves.roundToInt()) + 0.16) * 2.4
        } else 0.75
        val key = keyDistance(from.key, to.key)
        val x = from.timbre
        val y = to.timbre
        val timbre = if (x != null && y != null) {
            x.indices.sumOf { (x[it] - y[it]) * (x[it] - y[it]) } * 0.5
        } else 0.12
        val energy = (abs(from.energy - to.energy) / 18.0).coerceAtMost(1.0)
        val vocalClash = from.voice * to.voice
        return sqrt(
            0.50 * tempo * tempo + 0.30 * key * key + 0.10 * timbre +
                0.10 * energy * energy + 0.08 * vocalClash * vocalClash
        )
    }

    private fun keyDistance(a: String?, b: String?): Double {
        val n = a?.dropLast(1)?.toIntOrNull() ?: return 0.45
        val m = b?.dropLast(1)?.toIntOrNull() ?: return 0.45
        val steps = abs(n - m).coerceAtMost(12)
        val circle = sin(PI * minOf(steps, 12 - steps) / 12)
        val mode = if (a.last() == b.last()) 0.0 else sin(PI / 12)
        return sqrt(circle * circle + mode * mode)
    }

    private fun milliseconds(value: Double) = kotlin.math.round(value * 1000.0) / 1000.0
}
