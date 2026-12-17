package automix

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.ceil

/**
 * ISMIR 2017 §4.1.2. Only externally supplied, per-second aggregate ratios
 * enter this detector. Never count player seeks (including our own cueing).
 */
internal object SpotifyDrops {
    private const val RADIUS = 5
    private const val MAX_BYTES = 1024 * 1024

    fun read(directory: Path, track: String, profile: DspProfile): Set<Double> {
        if (profile.downbeats.isEmpty() || !Files.isDirectory(directory)) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256").digest(Path.of(track).toAbsolutePath()
            .normalize().toString().toByteArray(Charsets.UTF_8))
        val file = directory.resolve(HexFormat.of().formatHex(digest) + ".txt")
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return emptySet()
        val count = ceil(profile.duration).toInt()
        if (count !in 16..86_400) return emptySet()
        try {
            val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) return emptySet()
            val lines = bytes.decodeToString().lineSequence().iterator()
            val ratios = DoubleArray(count) {
                if (!lines.hasNext()) return emptySet()
                lines.next().trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return emptySet()
            }
            if (lines.asSequence().any { it.isNotBlank() }) return emptySet()
            return detect(ratios, profile.downbeats)
        } catch (_: IOException) {
            return emptySet()
        }
    }

    fun detect(ratios: DoubleArray, downbeats: DoubleArray): Set<Double> {
        val scale = ratios.maxOrNull() ?: return emptySet()
        if (scale <= 0.0 || downbeats.isEmpty()) return emptySet()
        // Window size and time resolution are local choices. Subtract the
        // adaptive median before finding local maxima, not after peak picking.
        val residual = DoubleArray(ratios.size)
        val buffer = DoubleArray(2 * RADIUS + 1)
        for (i in ratios.indices) {
            if (i % 256 == 0) checkDspInterrupted()
            val start = maxOf(0, i - RADIUS)
            val end = minOf(ratios.size, i + RADIUS + 1)
            val n = end - start
            ratios.copyInto(buffer, 0, start, end)
            buffer.sort(0, n)
            val median = buffer[n / 2] * 0.5 + buffer[(n - 1) / 2] * 0.5
            residual[i] = (ratios[i] - median) / scale
        }
        return buildSet {
            for (i in 15 until residual.lastIndex) {
                if (residual[i] <= 0 || residual[i] <= residual[i - 1] || residual[i] < residual[i + 1]) continue
                val hit = downbeats.binarySearch(i.toDouble())
                val before = if (hit >= 0) hit - 1 else -hit - 2
                // Partial AI analysis may skip whole minutes between intro and outro.
                if (before >= 0 && i - downbeats[before] <= 8.0) add(downbeats[before])
            }
        }
    }
}
