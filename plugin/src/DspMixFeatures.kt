package automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class DspMixFeatures(
    val times: DoubleArray,
    val descriptors: FloatArray,
    val boundaries: FloatArray,
    val drops: FloatArray,
    val audibleStart: Double,
    val audibleEnd: Double,
    val loudness100ms: FloatArray? = null,
    val phraseBoundaries: FloatArray = boundaries
) {
    // Keep the graph out of the disk cache. Partial and full beat grids can
    // share audio, so reuse a segmentation only for the same real beats.
    @Volatile private var sections: Pair<DoubleArray, BooleanArray>? = null

    fun sectionBoundaries(profile: DspProfile): BooleanArray {
        sections?.takeIf { it.first === profile.beats }?.let { return it.second }
        return SpotifySections.boundaries(profile, this).also { sections = profile.beats to it }
    }

    fun value(beat: Int, feature: Int) = descriptors[beat * WIDTH + feature].toDouble()

    fun timbreMean(from: Double, to: Double): DoubleArray? {
        val active = times.indices.filter { times[it] in from..to && value(it, LEVEL) > 0.15 }
        if (active.isEmpty()) return null
        return DoubleArray(BANDS) { band -> active.sumOf { value(it, band) } / active.size }
    }

    fun featureMean(feature: Int, from: Double, to: Double): Double {
        var sum = 0.0
        var count = 0
        for (i in times.indices) {
            if (times[i] in from..to && value(i, LEVEL) > 0.10) {
                sum += value(i, feature)
                count++
            }
        }
        return if (count > 0) sum / count else 0.0
    }

    companion object {
        const val BANDS = 12
        const val CHROMA = 12
        const val LEVEL = 24
        const val VOICE = 25
        const val BASS = 26
        const val PERC = 27
        const val WIDTH = 28
    }
}

internal object DspMixAnalysis {
    private const val RATE = 22050
    private const val FRAME = 2048
    private const val HOP = 768 // 34.8 ms hop (~28.7 fps) resolves percussive transients and 4-8 Hz vocal modulation
    private const val SUBBANDS_PER_BAND = 4
    private const val SUBBANDS = DspMixFeatures.BANDS * SUBBANDS_PER_BAND
    private const val VOCAL_FIRST_SUB = 16 // 240 Hz
    private const val VOCAL_SUB_COUNT = 20 // 240..3800 Hz
    private const val HPSS_WIN_HARM = 11 // ~383 ms horizontal median
    private const val HPSS_WIN_PERC = 11 // ~2.75 octaves vertical median
    private const val HPSS_MARGIN_SQ = 1.35f * 1.35f

    private const val UNBEATED_GAP_SECONDS = 1.8
    private const val ANCHOR_STEP_SECONDS = 0.5

    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2.0 * PI * it / FRAME) }
    private val bandStartHz = doubleArrayOf(32.0, 60.0, 95.0, 150.0, 240.0, 380.0, 600.0, 950.0, 1500.0, 2400.0, 3800.0, 6000.0)
    private val bandEndHz = doubleArrayOf(60.0, 95.0, 150.0, 240.0, 380.0, 600.0, 950.0, 1500.0, 2400.0, 3800.0, 6000.0, 9500.0)

    // Map each FFT bin in 32..9500 Hz to one of 48 quarter-octave subbands (4 per timbre band).
    private val subbandEndBins: IntArray = buildSubbandEndBins()
    private val firstAnalyzedBin = 3 // ~32.3 Hz at 22050 / 2048
    private val lastBass200HzBin = (200.0 * FRAME / RATE).roundToInt() // Aligns with DspPreview's 200 Hz crossover
    private val lastKickSubband = 13 // ~185 Hz
    private val firstSnareHatSubband = 24 // 600 Hz

    internal class FrameSpectrum(
        val frameCount: Int,
        val descriptors: FloatArray,
        val vocalSubbands: FloatArray,
        val vocalEnvelope: FloatArray,
        val percFlux: FloatArray
    )

    private fun buildSubbandEndBins(): IntArray {
        val ends = IntArray(SUBBANDS)
        for (band in 0 until DspMixFeatures.BANDS) {
            val lo = ln(bandStartHz[band])
            val hi = ln(bandEndHz[band])
            for (sub in 0 until SUBBANDS_PER_BAND) {
                val hz = exp(lo + (hi - lo) * (sub + 1) / SUBBANDS_PER_BAND)
                val rawBin = (hz * FRAME / RATE).roundToInt()
                val prev = if (band == 0 && sub == 0) firstAnalyzedBin - 1 else ends[band * SUBBANDS_PER_BAND + sub - 1]
                ends[band * SUBBANDS_PER_BAND + sub] = max(prev, min(FRAME / 2 - 2, rawBin))
            }
        }
        return ends
    }

    /**
     * Builds the feature-bucketing time grid by keeping every real beat verbatim (so binarySearch
     * in planners finds every beat/downbeat) while filling long unbeated intros, outros, and
     * breakdowns with ~0.5 s anchors so quiet audio never collapses into one bucket.
     */
    fun featureGrid(profile: DspProfile): DoubleArray {
        val beats = profile.beats
        if (beats.size < 2) {
            return DoubleArray((profile.duration * 2).toInt().coerceAtLeast(1)) { it * ANCHOR_STEP_SECONDS }
        }
        val grid = ArrayList<Double>(beats.size + 32)
        fun appendGap(start: Double, end: Double, includeStart: Boolean) {
            val span = end - start
            if (span <= UNBEATED_GAP_SECONDS) {
                if (includeStart && start >= 0.0 && start < end - 0.05) grid.add(roundToScale(start, 1000.0))
                return
            }
            val steps = (span / ANCHOR_STEP_SECONDS).toInt().coerceAtLeast(1)
            val step = span / steps
            val firstIdx = if (includeStart) 0 else 1
            for (k in firstIdx until steps) {
                val t = roundToScale(start + k * step, 1000.0)
                if (grid.isEmpty() || t > grid.last() + 1e-4) grid.add(t)
            }
        }
        if (beats.first() > UNBEATED_GAP_SECONDS) {
            appendGap(0.0, beats.first(), includeStart = true)
        }
        for (i in beats.indices) {
            val t = beats[i]
            if (grid.isEmpty() || t > grid.last() + 1e-4) grid.add(t)
            if (i + 1 < beats.size && beats[i + 1] - t > UNBEATED_GAP_SECONDS) {
                appendGap(t, beats[i + 1], includeStart = false)
            }
        }
        if (profile.duration - beats.last() > UNBEATED_GAP_SECONDS) {
            appendGap(beats.last(), profile.duration, includeStart = false)
        }
        return grid.toDoubleArray()
    }

    fun describe(samples: FloatArray): FrameSpectrum {
        if (samples.isEmpty()) {
            return FrameSpectrum(0, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
        }
        val frameCount = (samples.size + HOP - 1) / HOP
        val subMag = FloatArray(frameCount * SUBBANDS)
        val vocalPeakPower = FloatArray(frameCount * VOCAL_SUB_COUNT)
        val rawChroma = FloatArray(frameCount * DspMixFeatures.BANDS)
        val bass200Power = FloatArray(frameCount)
        val totalFramePower = FloatArray(frameCount)

        val fft = DspFft(FRAME)
        val lastBin = subbandEndBins.last()
        val power = DoubleArray(lastBin + 3)
        val notePower = DoubleArray(DspMixFeatures.BANDS)
        val subPower = DoubleArray(SUBBANDS)
        val invFrameSq = 1.0 / (FRAME.toDouble() * FRAME)

        for (frame in 0 until frameCount) {
            if ((frame and 63) == 0) checkDspInterrupted()
            val offset = frame * HOP
            fft.windowed(samples, offset, window)
            for (bin in (firstAnalyzedBin - 1)..(lastBin + 1)) {
                val real = fft.real[bin]
                val imag = fft.imaginary[bin]
                power[bin] = (real * real + imag * imag) * invFrameSq
            }

            subPower.fill(0.0)
            notePower.fill(0.0)
            var sub = 0
            var low200 = 0.0
            var total = 0.0
            val vocalBase = frame * VOCAL_SUB_COUNT

            for (bin in firstAnalyzedBin..lastBin) {
                while (sub < SUBBANDS - 1 && bin > subbandEndBins[sub]) sub++
                val p = power[bin]
                subPower[sub] += p
                total += p
                if (bin <= lastBass200HzBin) low200 += p

                // Parabolic harmonic peak detection with local contrast rejection against flat drum noise.
                if (bin !in 6..360 || p <= 1e-12 || p <= power[bin - 1] || p < power[bin + 1]) continue
                val flankFloor = 0.25 * (power[max(2, bin - 3)] + power[bin - 2] + power[bin + 2] + power[min(lastBin + 1, bin + 3)])
                if (p < flankFloor * 1.55) continue

                val left = ln(power[bin - 1].coerceAtLeast(1e-16))
                val right = ln(power[bin + 1].coerceAtLeast(1e-16))
                val denom = left - 2.0 * ln(p) + right
                val displacement = if (abs(denom) > 1e-12) (0.5 * (left - right) / denom).coerceIn(-0.5, 0.5) else 0.0
                val frequency = (bin + displacement) * RATE / FRAME
                val note = 69.0 + 12.0 * log2(frequency / 440.0)
                val nearest = note.roundToInt()
                if (abs(note - nearest) < 0.38) {
                    notePower[Math.floorMod(nearest, 12)] += sqrt(p)
                }
                if (sub in VOCAL_FIRST_SUB until (VOCAL_FIRST_SUB + VOCAL_SUB_COUNT)) {
                    vocalPeakPower[vocalBase + (sub - VOCAL_FIRST_SUB)] += p.toFloat()
                }
            }

            val subBase = frame * SUBBANDS
            for (s in 0 until SUBBANDS) subMag[subBase + s] = sqrt(subPower[s]).toFloat()
            val chromaBase = frame * DspMixFeatures.BANDS
            val chromaSum = notePower.sum().coerceAtLeast(1e-12)
            for (c in 0 until DspMixFeatures.BANDS) rawChroma[chromaBase + c] = (notePower[c] / chromaSum).toFloat()
            bass200Power[frame] = low200.toFloat()
            totalFramePower[frame] = total.toFloat()
        }

        // Median-filtering HPSS (Fitzgerald 2010 / Driedger 2014; librosa.decompose.hpss).
        val harmMed = horizontalMedian(subMag, frameCount, SUBBANDS, HPSS_WIN_HARM)
        val percMed = verticalMedian(subMag, frameCount, SUBBANDS, HPSS_WIN_PERC)

        val descriptors = FloatArray(frameCount * DspMixFeatures.WIDTH)
        val vocalSubbands = FloatArray(frameCount * VOCAL_SUB_COUNT)
        val vocalEnvelope = FloatArray(frameCount)
        val percFlux = FloatArray(frameCount)
        val prevPercLog = FloatArray(SUBBANDS)
        val bandEnergy = DoubleArray(DspMixFeatures.BANDS)

        val powerSamples = DoubleArray(frameCount) { totalFramePower[it].toDouble() }
        val refPower = if (frameCount > 0) samplePercentile(powerSamples, 0.80).coerceAtLeast(1e-9) else 1e-9

        for (frame in 0 until frameCount) {
            if ((frame and 127) == 0) checkDspInterrupted()
            bandEnergy.fill(0.0)
            val subBase = frame * SUBBANDS
            val vocalBase = frame * VOCAL_SUB_COUNT
            var harmonicVocalPeaks = 0.0
            var harmonicVocalTotal = 0.0
            var bassHarmAndKick = 0.0
            var percWeightedPower = 0.0
            var frameFlux = 0.0

            for (s in 0 until SUBBANDS) {
                val mag = subMag[subBase + s]
                val h = harmMed[subBase + s]
                val p = percMed[subBase + s]
                val h2 = h * h
                val p2 = p * p
                val maskH = h2 / (h2 + HPSS_MARGIN_SQ * p2 + 1e-12f)
                val maskP = p2 / (p2 + HPSS_MARGIN_SQ * h2 + 1e-12f)

                val fullSubPower = (mag * mag).toDouble()
                val harmPower = fullSubPower * maskH
                val percPower = fullSubPower * maskP
                bandEnergy[s / SUBBANDS_PER_BAND] += fullSubPower

                if (s <= lastKickSubband) {
                    bassHarmAndKick += harmPower + 0.65 * percPower
                    percWeightedPower += 1.25 * percPower
                } else if (s >= firstSnareHatSubband) {
                    percWeightedPower += 1.10 * percPower
                } else {
                    percWeightedPower += 0.45 * percPower
                }

                if (s in VOCAL_FIRST_SUB until (VOCAL_FIRST_SUB + VOCAL_SUB_COUNT)) {
                    val vIdx = vocalBase + (s - VOCAL_FIRST_SUB)
                    val harmMagVal = mag * maskH
                    vocalSubbands[vIdx] = harmMagVal
                    harmonicVocalTotal += harmPower
                    harmonicVocalPeaks += vocalPeakPower[vIdx].toDouble() * maskH
                }

                val percLog = ln1p(24.0 * mag * maskP).toFloat()
                if (frame > 0 && (s <= lastKickSubband || s >= firstSnareHatSubband)) {
                    val diff = percLog - prevPercLog[s]
                    if (diff > 0f) frameFlux += diff
                }
                prevPercLog[s] = percLog
            }

            val total = totalFramePower[frame].toDouble()
            val denom = total + 1e-12
            val base = frame * DspMixFeatures.WIDTH
            val chromaBase = frame * DspMixFeatures.BANDS
            for (b in 0 until DspMixFeatures.BANDS) {
                descriptors[base + b] = sqrt(bandEnergy[b] / denom).coerceIn(0.0, 1.0).toFloat()
                descriptors[base + DspMixFeatures.CHROMA + b] = rawChroma[chromaBase + b].coerceIn(0f, 1f)
            }
            descriptors[base + DspMixFeatures.LEVEL] = total.toFloat()

            // Perceptual midrange denominator prevents 50 Hz sub-bass energy from drowning out lead vocals.
            val perceptualDenom = (total - 0.72 * bass200Power[frame].toDouble()).coerceAtLeast(total * 0.25) +
                refPower * 0.02 + 1e-12
            val peakRatio = harmonicVocalPeaks / perceptualDenom
            val bandRatio = harmonicVocalTotal / perceptualDenom
            descriptors[base + DspMixFeatures.VOICE] = (0.76 * peakRatio + 0.24 * bandRatio).coerceIn(0.0, 1.0).toFloat()

            // Align BASS to <= 200 Hz (combining sub-200 Hz bins with HPSS sustained/kick weighting).
            val rawBass200 = bass200Power[frame].toDouble() / denom
            val hpssBass = bassHarmAndKick / denom
            descriptors[base + DspMixFeatures.BASS] = (0.55 * rawBass200 + 0.45 * hpssBass).coerceIn(0.0, 1.0).toFloat()

            // Scale-anchored percussive ratio prevents quiet drumless tracks from normalizing noise up to 1.0.
            val percRatio = percWeightedPower / (total + refPower * 0.04 + 1e-12)
            descriptors[base + DspMixFeatures.PERC] = percRatio.coerceIn(0.0, 1.0).toFloat()

            vocalEnvelope[frame] = ln1p(18.0 * sqrt(harmonicVocalTotal / (refPower + 1e-12))).toFloat()
            percFlux[frame] = frameFlux.toFloat()
        }

        return FrameSpectrum(frameCount, descriptors, vocalSubbands, vocalEnvelope, percFlux)
    }

    fun extract(spectrum: FrameSpectrum, profile: DspProfile, loudness100ms: FloatArray): DspMixFeatures {
        val times = featureGrid(profile)
        val width = DspMixFeatures.WIDTH
        val bucketCount = times.size
        val frames = FloatArray(bucketCount * width)
        val counts = IntArray(bucketCount)
        val beatVocalSubbands = FloatArray(bucketCount * VOCAL_SUB_COUNT)
        val syllabicMod = FloatArray(bucketCount)
        val bucketFlux = FloatArray(bucketCount)
        val onBeatFlux = FloatArray(bucketCount)

        // 3-frame smoothing (~100 ms) isolates 4-8 Hz vocal syllabic/vibrato modulation from frame jitter.
        val smoothVocalEnv = FloatArray(spectrum.frameCount) { f ->
            val a = spectrum.vocalEnvelope[(f - 1).coerceAtLeast(0)]
            val b = spectrum.vocalEnvelope[f]
            val c = spectrum.vocalEnvelope[(f + 1).coerceAtMost(spectrum.frameCount - 1)]
            (a + 2f * b + c) * 0.25f
        }
        val fluxSamples = DoubleArray(spectrum.frameCount) { spectrum.percFlux[it].toDouble() }
        val fluxScale = if (fluxSamples.isNotEmpty()) max(0.35, samplePercentile(fluxSamples, 0.96)) else 1.0

        var bucket = 0
        var beatCursor = 0
        val realBeats = profile.beats
        for (row in 0 until spectrum.frameCount) {
            val center = (row * HOP + FRAME / 2.0) / RATE
            while (bucket + 1 < bucketCount && times[bucket + 1] <= center) bucket++
            val dstBase = bucket * width
            val srcBase = row * width
            for (feature in 0 until width) {
                frames[dstBase + feature] += spectrum.descriptors[srcBase + feature]
            }
            val dstVocal = bucket * VOCAL_SUB_COUNT
            val srcVocal = row * VOCAL_SUB_COUNT
            for (v in 0 until VOCAL_SUB_COUNT) {
                beatVocalSubbands[dstVocal + v] += spectrum.vocalSubbands[srcVocal + v]
            }
            if (row >= 2) {
                val envDelta = abs(smoothVocalEnv[row] - smoothVocalEnv[row - 2])
                val envBase = max(0.12f, smoothVocalEnv[row])
                syllabicMod[bucket] += (envDelta / envBase)
            }
            val normFlux = (spectrum.percFlux[row] / fluxScale).coerceIn(0.0, 1.5).toFloat()
            bucketFlux[bucket] += normFlux
            if (realBeats.isNotEmpty()) {
                while (beatCursor + 1 < realBeats.size && realBeats[beatCursor + 1] <= center) beatCursor++
                val distPrev = abs(center - realBeats[beatCursor])
                val distNext = if (beatCursor + 1 < realBeats.size) abs(realBeats[beatCursor + 1] - center) else Double.POSITIVE_INFINITY
                if (min(distPrev, distNext) <= 0.048) onBeatFlux[bucket] += normFlux
            }
            counts[bucket]++
        }

        for (i in 0 until bucketCount) {
            val c = counts[i]
            if (c == 0) continue
            val inv = 1f / c
            val base = i * width
            for (feature in 0 until width) frames[base + feature] *= inv
            val vocalBase = i * VOCAL_SUB_COUNT
            for (v in 0 until VOCAL_SUB_COUNT) beatVocalSubbands[vocalBase + v] *= inv
            syllabicMod[i] = (syllabicMod[i] * inv * 3.2f).coerceIn(0f, 1f)
            bucketFlux[i] = (bucketFlux[i] * inv).coerceIn(0f, 1f)
            onBeatFlux[i] = (onBeatFlux[i] / max(1, c)).coerceIn(0f, 1f)
        }

        fun index(beatIndex: Int, feature: Int) = beatIndex * width + feature
        val energies = DoubleArray(bucketCount) { frames[index(it, DspMixFeatures.LEVEL)].toDouble() }
        val reference = if (energies.isNotEmpty()) samplePercentile(energies, 0.8).coerceAtLeast(1e-9) else 1e-9
        val percBurst = FloatArray(bucketCount)

        for (i in 0 until bucketCount) {
            val relativeDb = 10.0 * log10(energies[i].coerceAtLeast(1e-14) / reference)
            val level = ((relativeDb + 24.0) / 24.0).coerceIn(0.0, 1.0).toFloat()
            frames[index(i, DspMixFeatures.LEVEL)] = level
            frames[index(i, DspMixFeatures.VOICE)] = (frames[index(i, DspMixFeatures.VOICE)] * level).coerceIn(0f, 1f)
            frames[index(i, DspMixFeatures.BASS)] = frames[index(i, DspMixFeatures.BASS)].coerceIn(0f, 1f)

            val percRatio = frames[index(i, DspMixFeatures.PERC)].toDouble()
            val meanFlux = bucketFlux[i].toDouble()
            val beatLock = if (realBeats.size >= 4 && meanFlux > 1e-4) {
                (0.75 + 0.45 * (onBeatFlux[i] / (meanFlux + 1e-5)).coerceIn(0.0, 1.0))
            } else {
                0.90
            }
            val groove = ((0.58 * percRatio + 0.42 * meanFlux) * beatLock * (0.35 + 0.65 * level))
                .coerceIn(0.0, 1.0).toFloat()
            frames[index(i, DspMixFeatures.PERC)] = groove
            percBurst[i] = max(groove, bucketFlux[i]).coerceIn(0f, 1f)
        }

        val activeFirst = energies.indexOfFirst { it > reference * 0.04 }
        val activeLast = energies.indexOfLast { it > reference * 0.04 }
        val audibleStart = times.getOrNull(activeFirst) ?: 0.0
        val audibleEnd = times.getOrNull(activeLast + 1)?.takeIf { activeLast >= 0 } ?: profile.duration

        val structure = DspPhraseStructure.analyze(
            times = times,
            frames = frames,
            vocalSubbands = beatVocalSubbands,
            vocalBandCount = VOCAL_SUB_COUNT,
            syllabicModulation = syllabicMod,
            percussiveBurst = percBurst,
            profile = profile,
            audibleStart = audibleStart,
            audibleEnd = audibleEnd
        )
        for (i in 0 until bucketCount) {
            frames[index(i, DspMixFeatures.VOICE)] = structure.refinedVoice[i].coerceIn(0f, 1f)
        }

        return DspMixFeatures(
            times = times,
            descriptors = frames,
            boundaries = structure.localBoundaries,
            drops = structure.drops,
            audibleStart = audibleStart,
            audibleEnd = audibleEnd,
            loudness100ms = loudness100ms,
            phraseBoundaries = structure.phraseBoundaries
        )
    }

    private fun horizontalMedian(matrix: FloatArray, rows: Int, cols: Int, kernel: Int): FloatArray {
        val out = FloatArray(rows * cols)
        if (rows == 0 || cols == 0) return out
        val half = kernel / 2
        val windowBuf = FloatArray(kernel)
        for (col in 0 until cols) {
            for (row in 0 until rows) {
                for (k in 0 until kernel) {
                    val r = reflect(row + k - half, rows)
                    windowBuf[k] = matrix[r * cols + col]
                }
                out[row * cols + col] = medianOf(windowBuf, kernel)
            }
        }
        return out
    }

    private fun verticalMedian(matrix: FloatArray, rows: Int, cols: Int, kernel: Int): FloatArray {
        val out = FloatArray(rows * cols)
        if (rows == 0 || cols == 0) return out
        val half = kernel / 2
        val windowBuf = FloatArray(kernel)
        for (row in 0 until rows) {
            val base = row * cols
            for (col in 0 until cols) {
                for (k in 0 until kernel) {
                    val c = reflect(col + k - half, cols)
                    windowBuf[k] = matrix[base + c]
                }
                out[base + col] = medianOf(windowBuf, kernel)
            }
        }
        return out
    }

    private fun reflect(index: Int, length: Int): Int {
        if (length <= 1) return 0
        var i = index
        if (i < 0) i = -i
        if (i >= length) i = 2 * (length - 1) - i
        return i.coerceIn(0, length - 1)
    }

    private fun medianOf(values: FloatArray, length: Int): Float {
        for (i in 1 until length) {
            val current = values[i]
            var j = i - 1
            while (j >= 0 && values[j] > current) {
                values[j + 1] = values[j]
                j--
            }
            values[j + 1] = current
        }
        return values[length / 2]
    }
}
