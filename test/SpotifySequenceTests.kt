package automix

import automix.SpotifyMixPlanning.EdgeProfile
import automix.SpotifyMixPlanning.Track

internal fun checkSpotifySequencing() {
    fun edge(bpm: Double, key: String = "12A") = EdgeProfile(bpm, key, null, -12.0)
    fun track(index: Int, intro: EdgeProfile, outro: EdgeProfile = intro) = Track(index, true, intro, outro)
    fun successor(start: EdgeProfile, first: EdgeProfile, second: EdgeProfile): Int {
        val tracks = listOf(track(0, start), track(1, first), track(2, second))
        val result = SpotifyMixPlanning.sequence(tracks, anchorFirst = true)
        check(result.all.first() == 0)
        return result.all[1]
    }

    // A clean half/double match beats a small tempo mismatch in either direction.
    check(successor(edge(70.0), edge(72.0), edge(140.0)) == 2)
    check(successor(edge(140.0), edge(144.0), edge(70.0)) == 2)
    check(successor(edge(120.0), edge(60.0, "6A"), edge(121.0)) == 2)
    // Moving one fifth around the wrap and switching relative mode are tied.
    val start = edge(120.0)
    val fifth = edge(120.0, "1A")
    val relative = edge(120.0, "12B")
    check(successor(start, fifth, relative) == 1 && successor(start, relative, fifth) == 1)

    // An excellent predecessor with an incompatible intro is only prepended
    // when the queue has no fixed first track.
    val tracks = listOf(track(0, start), track(1, edge(80.0, "6B"), start), track(2, edge(121.0)))
    val free = SpotifyMixPlanning.sequence(tracks)
    check(free.all == listOf(1, 0, 2) && free.matched == free.all && free.weakLinks == 0) { free }
    val pinned = SpotifyMixPlanning.sequence(tracks, anchorFirst = true)
    check(pinned.all == listOf(0, 2, 1) && pinned.weakLinks == 1) { pinned }
    val partial = SpotifyMixPlanning.sequence(
        listOf(null, track(1, start), null, track(3, start)), anchorFirst = true
    )
    check(partial.all == listOf(0, 1, 3, 2) && partial.matched == listOf(1, 3) && partial.weakLinks == 2) { partial }
    val missing = SpotifyMixPlanning.sequence(listOf(null, null), anchorFirst = true)
    check(missing.all == listOf(0, 1) && missing.weakLinks == 1 && missing.analyzed == 0)
    println("PASS G sequencing matches octave-equivalent tempos, preserves key distances and respects queue anchors")
}
