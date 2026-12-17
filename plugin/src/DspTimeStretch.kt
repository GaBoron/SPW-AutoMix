package automix

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Offline WSOLA for the preview's 48 kHz stereo PCM. Copy grains at the original
 * sample rate, moving their splice points to follow the two decks' tempo map.
 */
internal object DspTimeStretch {
    private const val HOP = 1536 // 32 ms
    private const val OVERLAP = 768 // 16 ms
    private const val SEARCH = 384 // ±8 ms around the absolute source clock
    private val fade = FloatArray(OVERLAP) { i ->
        val u = i.toFloat() / (OVERLAP - 1)
        u * u * (3f - 2f * u)
    }

    fun stretch(
        pcm: FloatArray, start: Int, sourceFrames: Int, frames: Int, tempo: MixTempo, outgoing: Boolean
    ): FloatArray {
        // A decoder may run short at EOF. Use the same silence as the dry preview.
        val end = start + sourceFrames
        val input = if (pcm.size < end * 2) pcm.copyOf(end * 2) else pcm
        val grains = frames / HOP
        require(grains >= 3 && sourceFrames >= 2 * HOP)
        val shift = IntArray(grains)
        shift[grains - 1] = sourceFrames - frames
        fun seam(i: Int) = (i.toLong() * frames / grains).toInt() - OVERLAP / 2

        // Anchor the first and last grains to the adjacent original-speed audio.
        // Work from the audible end so any residual phase error lands on the faded deck.
        val order = if (outgoing) 1 until grains - 1 else grains - 1 downTo 2
        for (i in order) {
            checkDspInterrupted()
            val position = seam(i)
            val center = position + OVERLAP / 2
            val phase = tempo.sourcePhase(center.toDouble() / frames, outgoing)
            val target = start + (phase * sourceFrames).roundToInt() - OVERLAP / 2
            val reference = start + position + shift[if (outgoing) i - 1 else i]
            val best = match(input, reference, target, start, end)
            shift[if (outgoing) i else i - 1] = best - start - position
        }

        val output = FloatArray(input.size + (frames - sourceFrames) * 2)
        var cursor = 0
        for (i in 1 until grains) {
            val dest = start + seam(i)
            val left = shift[i - 1]
            val right = shift[i]
            input.copyInto(output, cursor * 2, (cursor + left) * 2, (dest + left) * 2)
            for (k in 0 until OVERLAP) {
                val frame = dest + k
                for (channel in 0..1) {
                    val index = 2 * frame + channel
                    val a = input[index + 2 * left]
                    val b = input[index + 2 * right]
                    output[index] = a + fade[k] * (b - a)
                }
            }
            cursor = dest + OVERLAP
        }
        input.copyInto(output, cursor * 2, (cursor + shift.last()) * 2)
        return output
    }

    private fun match(input: FloatArray, reference: Int, target: Int, start: Int, end: Int): Int {
        // Don't split or replay a drum attack. Defer the correction by a grain
        // only while the source clock stays within a tightly bounded tolerance.
        val from = minOf(reference, target)
        val to = maxOf(reference, target) + OVERLAP
        if (abs(reference - target) <= SEARCH && hasAttack(input, from, to)) {
            return reference
        }
        val lower = maxOf(start, target - SEARCH)
        val upper = minOf(end - OVERLAP, target + SEARCH)
        var best = target
        var bestScore = Double.NEGATIVE_INFINITY
        fun compare(candidate: Int, stride: Int) {
            // One stereo correlation even for anti-phase or hard-panned material.
            var dot = 0.0
            var energy = 0.0
            var offset = 0
            while (offset < 2 * OVERLAP) {
                val a = 2 * reference + offset
                val b = 2 * candidate + offset
                val al = input[a]
                val ar = input[a + 1]
                val bl = input[b]
                val br = input[b + 1]
                dot += al * bl + ar * br
                energy += al * al + ar * ar + bl * bl + br * br
                offset += 2 * stride
            }
            val error = (candidate - target).toDouble() / SEARCH
            val score = 2 * dot / (energy + 1e-12) - 0.25 * error * error
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        for (candidate in lower..upper step 4) compare(candidate, 4)
        val coarse = best
        bestScore = Double.NEGATIVE_INFINITY
        for (candidate in maxOf(lower, coarse - 4)..minOf(upper, coarse + 4)) compare(candidate, 1)
        return best
    }

    private fun hasAttack(input: FloatArray, from: Int, to: Int): Boolean {
        // A 12 dB energy rise between consecutive 2 ms windows.
        var previous = Double.POSITIVE_INFINITY
        for (frame in (from - 96).coerceAtLeast(0) until to step 96) {
            var power = 0.0
            val end = minOf(input.size, 2 * (frame + 96))
            for (i in 2 * frame until end) power += input[i] * input[i]
            if (power > 16 * previous + 1e-6) return true
            previous = power
        }
        return false
    }
}
