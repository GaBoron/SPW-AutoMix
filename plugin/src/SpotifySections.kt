package automix

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.sqrt

/**
 * McFee & Ellis, "Analyzing Song Structure with Spectral Clustering", ISMIR 2014.
 * Reuse the cached chroma and timbre bands in place of CQT and MFCC. Keep the
 * repetition graph sparse and solve only for the lowest Laplacian modes.
 */
internal object SpotifySections {
    private const val MAX_NODES = 640
    private const val BANDS = DspMixFeatures.BANDS

    fun boundaries(profile: DspProfile, features: DspMixFeatures): BooleanArray {
        checkDspInterrupted()
        val times = features.times
        val result = BooleanArray(times.size)
        // A synthetic anchor in a gap, or outside an AI edge analysis, is not a beat.
        var start = 0
        for (i in 0..times.size) {
            if (i < times.size && profile.beats.binarySearch(times[i]) >= 0) continue
            if (i - start >= 32 && times[i - 1] - times[start] >= 20.0) {
                analyze(features, start, i, result)
            }
            start = i + 1
        }
        return result
    }

    private fun analyze(f: DspMixFeatures, start: Int, end: Int, result: BooleanArray) {
        // Group adjacent beats for long tracks to bound the pairwise search.
        var stride = 1
        while (end - start > MAX_NODES * stride) stride *= 2
        val n = (end - start) / stride
        val frames = Array(n) { i ->
            DoubleArray(2 * BANDS) { band ->
                val first = start + i * stride
                (first until first + stride).sumOf { f.value(it, band) } / stride
            }
        }
        val length = f.times[end - 1] - f.times[start]
        val modes = minOf(8, (length / 10).toInt())
        val radius = maxOf(1, 17 / stride)
        val graph = graph(frames, radius, 3 / stride + 1)
        val vectors = graph.embedding(frames, modes)
        var bestScore = 0.0
        var best = emptyList<Int>()
        for (k in 2..modes) {
            checkDspInterrupted()
            val labels = cluster(vectors, k)
            val sections = 1 + (1 until n).count { labels[it] != labels[it - 1] }
            // The paper requires a mean section length of at least 10 s. Discount
            // entropy for cuts that have no support in the source audio.
            if (sections * 10 > length) continue
            val cuts = (1 until n).mapNotNull { i ->
                if (labels[i] == labels[i - 1]) null else
                    refineCut(f, start, end, start + i * stride, maxOf(4, stride))
            }.distinct()
            if (cuts.isEmpty()) continue
            val counts = IntArray(k)
            for (label in labels) counts[label]++
            val entropy = counts.sumOf {
                val p = it.toDouble() / n
                if (it == 0) 0.0 else -p * ln(p)
            }
            val score = entropy * cuts.size / (sections - 1)
            if (score > bestScore) {
                bestScore = score
                best = cuts
            }
        }
        // Adjacent cluster changes on opposite sides of one peak should mark a single cut.
        for (index in best) {
            val peak = refineCut(f, start, end, index, 4) ?: continue
            result[peak] = true
        }
    }

    // A homogeneous passage can be partitioned by time alone. Compare full bars
    // on either side so a repeating kick or chord pattern cannot create a new cut.
    private fun refineCut(f: DspMixFeatures, start: Int, end: Int, at: Int, radius: Int): Int? {
        var peak = 0.03
        var boundary: Int? = null
        for (j in maxOf(start + 4, at - radius)..minOf(end - 4, at + radius)) {
            var change = 0.0
            for (band in 0 until 2 * BANDS) {
                var delta = 0.0
                for (k in 0..3) delta += f.value(j + k, band) - f.value(j + k - 4, band)
                change += delta * delta / 16
            }
            val score = change * (1 + f.phraseBoundaries[j])
            if (score > peak) {
                peak = score
                boundary = j
            }
        }
        return boundary
    }

    private class Neighbors(k: Int) {
        val indices = IntArray(k) { -1 }
        val distances = DoubleArray(k) { Double.POSITIVE_INFINITY }

        fun offer(index: Int, distance: Double) {
            var p = indices.lastIndex
            if (distance >= distances[p]) return
            while (p > 0 && distances[p - 1] > distance) {
                distances[p] = distances[p - 1]
                indices[p] = indices[p - 1]
                p--
            }
            distances[p] = distance
            indices[p] = index
        }
    }

    private data class Edge(val i: Int, val j: Int, var weight: Double)

    private fun graph(frames: Array<DoubleArray>, radius: Int, separation: Int): List<Edge> {
        val n = frames.size
        fun distance(i: Int, j: Int, offset: Int): Double {
            var sum = 0.0
            for (p in offset until offset + BANDS) {
                val delta = frames[i][p] - frames[j][p]
                sum += delta * delta
            }
            return sum
        }
        fun harmonic(i: Int, j: Int) = distance(i, j, BANDS) +
            distance(maxOf(0, i - 1), maxOf(0, j - 1), BANDS)

        val k = 1 + ceil(2 * log2(n.toDouble())).toInt()
        val near = Array(n) { Neighbors(k) }
        for (i in 0 until n) {
            checkDspInterrupted()
            for (j in i + separation until n) {
                val d = harmonic(i, j)
                near[i].offer(j, d)
                near[j].offer(i, d)
            }
        }
        val scale = near.sumOf { it.distances.last() }.coerceAtLeast(1e-8) / n
        // Mutual neighbors grouped by lag. A sliding majority vote along the
        // diagonal rejects isolated chord matches and fills small gaps (eq. 2).
        val lags = Array(n) { ArrayList<Int>() }
        for (i in near.indices) for (j in near[i].indices) {
            if (j > i && i in near[j].indices) lags[j - i] += i
        }
        val edges = ArrayList<Edge>()
        val recurrence = DoubleArray(n)
        val local = DoubleArray(n)
        for (lag in separation until n) {
            val positions = lags[lag]
            if (positions.size <= radius) continue
            var left = 0
            var right = 0
            for (i in 0 until n - lag) {
                while (left < positions.size && positions[left] < i - radius) left++
                while (right < positions.size && positions[right] <= i + radius) right++
                if (right - left <= radius) continue
                val j = i + lag
                val weight = exp(-0.5 * harmonic(i, j) / scale)
                recurrence[i] += weight
                recurrence[j] += weight
                edges += Edge(i, j, weight)
            }
        }
        val split = edges.size
        val timbre = DoubleArray(n - 1) { distance(it, it + 1, 0) }
        val width = timbre.average().coerceAtLeast(1e-8)
        for (i in timbre.indices) {
            val weight = exp(-0.5 * timbre[i] / width).coerceAtLeast(1e-6)
            local[i] += weight
            local[i + 1] += weight
            edges += Edge(i, i + 1, weight)
        }

        // Least-squares degree balance (eq. 7), followed by symmetric normalization.
        val total = DoubleArray(n) { local[it] + recurrence[it] }
        val balance = total.indices.sumOf { total[it] * local[it] } / total.sumOf { it * it }
        val mix = if (balance >= 1.0 - 1e-8) 0.0 else balance
        val root = DoubleArray(n) { sqrt((1 - mix) * local[it] + mix * recurrence[it]) }
        for ((index, edge) in edges.withIndex()) {
            edge.weight *= (if (index < split) mix else 1 - mix) / (root[edge.i] * root[edge.j])
        }
        return edges
    }

    private fun List<Edge>.embedding(frames: Array<DoubleArray>, modes: Int): Array<DoubleArray> {
        // Orthogonal iteration on 2I - L has the lowest Laplacian modes as its
        // dominant eigenvectors. A fixed iteration budget keeps playback preparation bounded.
        // Seed the search with spectral projections. A small temporal component
        // keeps the seeds distinct even when a section has a constant spectrum.
        val n = frames.size
        val basis = Array(modes) { j ->
            val projection = DoubleArray(2 * BANDS) { cos(PI * j * (it + 0.5) / (2 * BANDS)) }
            DoubleArray(n) { i ->
                if (j == 0) 1.0 else
                    projection.indices.sumOf { projection[it] * frames[i][it] } + 0.001 * cos(PI * j * (i + 0.5) / n)
            }
        }
        val next = DoubleArray(n)
        repeat(48) {
            checkDspInterrupted()
            for (k in basis.indices) {
                val vector = basis[k]
                vector.copyInto(next)
                for ((i, j, weight) in this) {
                    next[i] += weight * vector[j]
                    next[j] += weight * vector[i]
                }
                for (p in 0 until k) {
                    var dot = 0.0
                    for (i in next.indices) dot += next[i] * basis[p][i]
                    for (i in next.indices) next[i] -= dot * basis[p][i]
                }
                val norm = sqrt(next.sumOf { it * it }).coerceAtLeast(1e-12)
                for (i in next.indices) vector[i] = next[i] / norm
            }
        }
        return basis
    }

    private fun cluster(vectors: Array<DoubleArray>, k: Int): IntArray {
        val points = Array(vectors.first().size) { i ->
            val norm = sqrt((0 until k).sumOf { vectors[it][i] * vectors[it][i] }).coerceAtLeast(1e-12)
            DoubleArray(k) { vectors[it][i] / norm }
        }
        val labels = IntArray(points.size) { -1 }
        val centers = Array(k) { DoubleArray(k) }
        fun distance(i: Int, c: Int) = (0 until k).sumOf {
            val d = points[i][it] - centers[c][it]
            d * d
        }
        // Farthest-first seeds keep repeated analyses deterministic.
        for (c in centers.indices) {
            val seed = if (c == 0) 0 else points.indices.maxBy { i -> (0 until c).minOf { distance(i, it) } }
            points[seed].copyInto(centers[c])
        }
        repeat(20) {
            var changed = false
            for (i in labels.indices) {
                val c = centers.indices.minBy { distance(i, it) }
                if (labels[i] != c) changed = true
                labels[i] = c
            }
            if (!changed) return labels
            val sizes = IntArray(k)
            centers.forEach { it.fill(0.0) }
            for (i in labels.indices) {
                val c = labels[i]
                sizes[c]++
                for (j in 0 until k) centers[c][j] += points[i][j]
            }
            for (c in centers.indices) if (sizes[c] > 0) {
                for (j in 0 until k) centers[c][j] /= sizes[c].toDouble()
            }
        }
        return labels
    }
}
