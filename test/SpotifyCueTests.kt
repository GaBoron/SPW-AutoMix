package automix

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.abs

internal fun checkSpotifyCues(profile: DspProfile, features: DspMixFeatures) {
    val low = SpotifyCueCosts(1.0, 4.0, 0.1, 0.4, 0, 0)
    val middle = SpotifyCueCosts(4.0, 16.0, 0.2, 0.7, 1, 1)
    val high = SpotifyCueCosts(9.0, 36.0, 0.3, 1.0, 2, 2)
    val range = SpotifyCueCosts.Range()
    range.include(middle)
    check(range.score(middle) == 0.0)
    range.include(high)
    range.include(low)
    check(range.score(low) == 0.0 && abs(range.score(high) - 1.0) < 1e-9)
    check(abs(range.score(middle) - 0.5) < 1e-9)
    for (a in listOf(true, false)) for (b in listOf(true, false)) {
        check(SpotifyCueCosts.missing(a, b) == listOf(a, b).count { !it })
    }
    val levels = FloatArray(1200) { -14f }
    val head = features.copy(audibleStart = 12.5, loudness100ms = levels)
    val tail = features.copy(audibleEnd = 109.0, loudness100ms = levels)
    val mix = SpotifyMixPlanning.transition(profile, profile, tail, head).plan
    check(mix.snap && mix.cueB in 12.5..24.0 && mix.cueA + mix.duration in 90.0..109.0) { mix }
    check(profile.downbeats.binarySearch(mix.cueB) >= 0 && profile.downbeats.binarySearch(mix.cueA) >= 0)
    // With all other features tied, the best windows should END at both drops.
    val marked = SpotifyMixPlanning.transition(profile, profile, tail, head, setOf(106.0), setOf(24.0)).plan
    check(marked.cueA + marked.duration == 106.0 && marked.cueB + marked.duration == 24.0) { marked }
    // A musical boundary 28 s before the end still falls in the last quarter.
    val distant = profile.copy(downbeats = doubleArrayOf(76.0), beats = profile.beats.copyOf(185))
    val early = SpotifyMixPlanning.transition(distant, profile, features.copy(loudness100ms = levels), head).plan
    check(early.snap && early.cueA + early.duration == 92.0) { early }
    val smooth = SpotifyMixPlanning.transition(profile, profile, features, features, setOf(92.0), setOf(30.0)).plan
    check(smooth.cueA + smooth.duration == 92.0 && smooth.cueB + smooth.duration == 30.0) { smooth }
    // At incompatible tempos, a clean gap in the vocals wins even when the
    // nearest edit would retain much more of the introduction.
    val intro = features.descriptors.copyOf()
    for (i in features.times.indices) {
        intro[i * DspMixFeatures.WIDTH + DspMixFeatures.VOICE] = if (features.times[i] < 32.0) 0.9f else 0f
    }
    val unaligned = SpotifyMixPlanning.transition(profile, profile.copy(duration = 180.0, bpmConfidence = 0.1),
        features.copy(loudness100ms = levels), features.copy(descriptors = intro, loudness100ms = FloatArray(1800) { -14f })).plan
    check(!unaligned.snap && unaligned.cueB in 31.0..36.0) { unaligned }
    val ratios = DoubleArray(120) { 0.1 }
    ratios[9] = 1.0
    ratios[19] = 0.7
    ratios[40] = 0.8
    ratios[79] = 0.5
    ratios[80] = 0.5
    check(SpotifyDrops.detect(ratios, profile.downbeats) == setOf(18.0, 38.0, 78.0))
    check(SpotifyDrops.detect(ratios, doubleArrayOf(0.0, 2.0, 82.0)).isEmpty())
    check(SpotifyDrops.detect(DoubleArray(120) { 0.7 }, profile.downbeats).isEmpty())
    println("PASS six normalized cue costs, fade bounds, paired end events and median-filtered drop peaks")
}

internal fun checkSpotifyDropInput(root: Path, profile: DspProfile) {
    val track = root.resolve("track.flac").toString()
    val dir = root.resolve("scrub-ratios")
    check(SpotifyDrops.read(dir, track, profile).isEmpty())
    Files.createDirectory(dir)
    val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(track.toByteArray()))
    val path = dir.resolve("$hash.txt")
    val data = List(120) { if (it == 67) "1" else "0" }
    Files.write(path, data)
    check(SpotifyDrops.read(dir, track, profile) == setOf(66.0))
    check(SpotifyDrops.read(dir, track, profile.copy(duration = 121.0)).isEmpty())
    Files.write(path, data.map { if (it == "1") "NaN" else it })
    check(SpotifyDrops.read(dir, track, profile).isEmpty())
    println("PASS optional aggregate input, missing data, wrong duration and malformed ratios")
}
