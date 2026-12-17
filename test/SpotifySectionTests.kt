package automix

internal fun checkSpotifySections() {
    fun sections(n: Int, bridgeBeats: IntRange = IntRange.EMPTY, missing: IntRange = IntRange.EMPTY): List<Int> {
        val times = DoubleArray(n) { it * 0.5 }
        val beats = times.filterIndexed { i, _ -> i !in missing }.toDoubleArray()
        val profile = DspProfile(n * 0.5, 120.0, 0.95, beats, beats.filterIndexed { i, _ -> i % 4 == 0 }.toDoubleArray(),
            "C", "8B", -14.0, doubleArrayOf(), doubleArrayOf(), 0.0, 0.0)
        val descriptors = FloatArray(n * DspMixFeatures.WIDTH)
        for (i in times.indices) {
            val bridge = i in bridgeBeats
            val base = i * DspMixFeatures.WIDTH
            descriptors[base + if (bridge) 7 else 2] = 1f
            descriptors[base + DspMixFeatures.CHROMA + i % 4 + if (bridge) 5 else 0] = 1f
            descriptors[base + DspMixFeatures.LEVEL] = 0.85f
        }
        val features = DspMixFeatures(times, descriptors, FloatArray(n), FloatArray(n), 0.0, times.last())
        val flags = SpotifySections.boundaries(profile, features)
        check(flags.size == n)
        return flags.indices.filter { flags[it] }
    }
    check(sections(24, 8..15).isEmpty())
    check(sections(144).isEmpty())
    check(sections(144, 48..95, missing = 48..95).isEmpty())
    for ((n, bridge) in listOf(224 to 64..119, 1536 to 512..1023)) {
        val cuts = sections(n, bridge)
        check(cuts == listOf(bridge.first, bridge.last + 1)) { "Expected intro, bridge and reprise for $n beats, got $cuts" }
    }
    println("PASS spectral section boundaries, recurring sections, long tracks and synthetic gap anchors")
}
