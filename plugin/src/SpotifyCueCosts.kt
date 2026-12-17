package automix

import kotlin.math.sqrt

/**
 * Algorithm 1 in Bittner et al. (ISMIR 2017). One row per playable pair
 * of starting beats, not a dense matrix including pruned combinations.
 * Weights are G's, since the authors did not publish their combination.
 */
internal class SpotifyCueCosts(
    timbreSquared: Double, chromaSquared: Double, inverseLevel: Double, voiceSum: Double,
    missingDrops: Int, missingSections: Int
) {
    private val values = doubleArrayOf(
        sqrt(timbreSquared), sqrt(chromaSquared), inverseLevel, voiceSum,
        missingDrops.toDouble(), missingSections.toDouble()
    )

    class Range {
        private val min = DoubleArray(weights.size) { Double.POSITIVE_INFINITY }
        private val max = DoubleArray(weights.size) { Double.NEGATIVE_INFINITY }

        fun include(row: SpotifyCueCosts) {
            for (i in weights.indices) {
                min[i] = minOf(min[i], row.values[i])
                max[i] = maxOf(max[i], row.values[i])
            }
        }

        fun score(row: SpotifyCueCosts): Double {
            var cost = 0.0
            for (i in weights.indices) {
                val span = max[i] - min[i]
                // A constant matrix (e.g. neither song has any drops) is neutral.
                if (span > 1e-9) cost += weights[i] * (row.values[i] - min[i]) / span
            }
            return cost / total
        }
    }

    companion object {
        // §4.1.1 places observed drop events above section boundaries.
        const val DROP_WEIGHT = 0.24
        private val weights = doubleArrayOf(0.17, 0.17, 0.10, 0.24, DROP_WEIGHT, 0.16)
        private val total = weights.sum()

        fun missing(a: Boolean, b: Boolean) = (if (a) 0 else 1) + (if (b) 0 else 1)
    }
}
