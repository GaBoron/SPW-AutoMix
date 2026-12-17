package automix

import automix.SpotifyMixPlanning.EdgeProfile
import automix.SpotifyMixPlanning.Track
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.sin

/**
 * Bittner et al., Automatic Playlist Sequencing and Transitions (ISMIR 2017),
 * §3.1, Fig. 2 and HAM-1/2. G uses directed outro-to-intro edges and its own
 * feature weights and audio descriptors. Build the coordinates once per edge
 * profile, keeping linear storage even for long queues.
 */
internal object SpotifySequencing {
    // A unit circle's chord grows by 2π per octave near zero. Preserve G's
    // local tempo weight while mapping half/double time to the same point.
    private const val TEMPO_SCALE = 2.4 / (2 * PI)
    private val fifths = DoubleArray(7) { sin(PI * it / 12) }

    private class Point(val profile: EdgeProfile, reliable: Boolean) {
        val hasTempo = reliable && profile.bpm.isFinite() && profile.bpm > 0.0
        private val angle = if (hasTempo) 2 * PI * (log2(profile.bpm) % 1.0) else 0.0
        private val x = TEMPO_SCALE * cos(angle)
        private val y = TEMPO_SCALE * sin(angle)
        private val key = profile.key?.dropLast(1)?.toIntOrNull()?.takeIf { it in 1..12 }

        // The vertical separation of the two mode circles equals one fifth.
        private fun keyDistanceSquared(other: Point): Double {
            if (key == null || other.key == null) return 0.45 * 0.45
            val steps = abs(key - other.key)
            val circle = fifths[minOf(steps, 12 - steps)]
            val mode = if (profile.key?.last() == other.profile.key?.last()) 0.0 else fifths[1]
            return circle * circle + mode * mode
        }

        fun strong(other: Point): Boolean = hasTempo && other.hasTempo &&
            Plan.canAlignBeatMatch(profile.bpm, other.profile.bpm, 2) && keyDistanceSquared(other) <= 0.6 * 0.6

        // Only comparisons of individual edges are needed in HAM-1 and HAM-2.
        fun costSquared(other: Point): Double {
            val tempo = if (hasTempo && other.hasTempo) {
                (x - other.x) * (x - other.x) + (y - other.y) * (y - other.y)
            } else 0.75 * 0.75
            val a = profile.timbre
            val b = other.profile.timbre
            val timbre = if (a != null && b != null) {
                a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) } * 0.5
            } else 0.12
            val energy = (abs(profile.energy - other.profile.energy) / 18.0).coerceAtMost(1.0)
            val clash = profile.voice * other.profile.voice
            return 0.50 * tempo + 0.30 * keyDistanceSquared(other) + 0.10 * timbre +
                0.10 * energy * energy + 0.08 * clash * clash
        }
    }

    private class Vertex(track: Track) {
        val index = track.index
        val intro = Point(track.intro, track.reliable)
        val outro = Point(track.outro, track.reliable)
    }

    fun sequence(input: List<Track?>, anchorFirst: Boolean): PlaylistSequenceResult {
        val waiting = input.mapNotNullTo(linkedSetOf()) { it?.let(::Vertex) }
        val path = ArrayDeque<Vertex>()
        val anchor = waiting.firstOrNull()?.takeIf { anchorFirst && input.firstOrNull() != null }
        if (waiting.isNotEmpty()) {
            val seed = anchor ?: waiting.firstOrNull { it.intro.hasTempo } ?: waiting.first()
            path.add(seed)
            waiting.remove(seed)
        }
        // A pinned first track allows only tail extension (HAM-1). Otherwise
        // consider both ends (HAM-2), retaining costs for the unchanged end.
        val headCosts = DoubleArray(input.size)
        val tailCosts = DoubleArray(input.size)
        var updateHead = true
        var updateTail = true
        while (waiting.isNotEmpty()) {
            checkDspInterrupted()
            var next: Vertex? = null
            var prepend = false
            var best = Double.POSITIVE_INFINITY
            val head = path.first().intro
            val tail = path.last().outro
            for (track in waiting) {
                val i = track.index
                if (anchor == null && updateHead) headCosts[i] = track.outro.costSquared(head)
                if (updateTail) tailCosts[i] = tail.costSquared(track.intro)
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

        var longest = emptyList<Vertex>()
        var start = 0
        var weak = 0
        for (i in path.indices) {
            if (i < path.lastIndex && path[i].outro.strong(path[i + 1].intro)) continue
            if (i < path.lastIndex) weak++
            if (i - start + 1 > longest.size) longest = path.subList(start, i + 1)
            start = i + 1
        }
        val missingAnchor = anchorFirst && input.isNotEmpty() && input.first() == null
        val order = buildList {
            if (missingAnchor) add(0)
            path.mapTo(this) { it.index }
            for (i in input.indices) if (input[i] == null && !(missingAnchor && i == 0)) add(i)
        }
        weak += (input.size - maxOf(1, path.size)).coerceAtLeast(0)
        return PlaylistSequenceResult(
            longest.takeIf { it.size >= 2 }.orEmpty().map { it.index }, order, path.size, weak
        )
    }
}
