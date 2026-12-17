@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.*

private fun nearestIn(arr: DoubleArray, target: Double): Pair<Double, Double>? {
    if (arr.isEmpty()) return null
    val index = arr.binarySearch(target)
    if (index >= 0) return arr[index] to 0.0
    val next = -index - 1
    val before = arr[(next - 1).coerceAtLeast(0)]
    val after = arr[next.coerceAtMost(arr.lastIndex)]
    val nearest = if (abs(before - target) <= abs(after - target)) before else after
    return nearest to abs(nearest - target)
}

internal fun usesMovableSwap(plan: Plan): Boolean = plan.usesSwap

internal fun swapRange(): ClosedFloatingPointRange<Double> = 0.05..0.95

internal const val maxDownbeatSnapSeconds = 0.045
internal const val maxBeatSnapSeconds = 0.018

private data class CueAlignment(val cue: Double, val strong: Boolean) {
    fun result() = cue to if (strong) "已对齐交接区强拍" else "已对齐交接区拍点"
}

private fun snapAlignedCue(
    movingIdx: Int,
    rawCue: Double,
    minCue: Double,
    maxCue: Double,
    plan: Plan,
    waveA: TrackWaves,
    waveB: TrackWaves,
    downbeatTolSec: Double,
    beatTolSec: Double
): CueAlignment? {
    // Moving either cue invalidates the analyzed beat map.
    val dur = plan.bars * 240.0 / plan.bpmA
    val moving = if (movingIdx == 0) waveA else waveB
    val fixed = if (movingIdx == 0) waveB else waveA
    val fixedCue = if (movingIdx == 0) plan.cueB else plan.cueA
    val lengthA = (waveA.duration * 1000.0).roundToLong()
    val lengthB = (waveB.duration * 1000.0).roundToLong()

    fun findBest(movingArr: DoubleArray, fixedArr: DoubleArray, tolSec: Double): Double? {
        var best: Double? = null
        var cueDistance = Double.POSITIVE_INFINITY
        var centerDistance = Double.POSITIVE_INFINITY
        for (fixedBeat in fixedArr) {
            val offset = fixedBeat - fixedCue
            if (offset < 0.0) continue
            if (offset > dur) break
            val movingBeat = nearestIn(movingArr, rawCue + offset) ?: break
            if (movingBeat.second > tolSec) continue
            val cue = movingBeat.first - offset
            if (cue !in minCue..maxCue) continue
            val candidate = if (movingIdx == 0) plan.copy(cueA = cue, tempo = null) else plan.copy(cueB = cue, tempo = null)
            val window = candidate.window(lengthA, lengthB) ?: continue
            val start = window.leadMs / 1000.0
            val end = (window.leadMs + window.durationMs) / 1000.0
            if (offset !in start..end) continue
            val distance = abs(offset - (start + end) * 0.5)
            if (movingBeat.second < cueDistance - 0.001 ||
                (abs(movingBeat.second - cueDistance) <= 0.001 && distance < centerDistance)) {
                best = cue
                cueDistance = movingBeat.second
                centerDistance = distance
            }
        }
        return best
    }

    findBest(moving.downbeats, fixed.downbeats, downbeatTolSec)?.let { return CueAlignment(it, strong = true) }
    return findBest(moving.beats, fixed.beats, beatTolSec)?.let { CueAlignment(it, strong = false) }
}

internal fun snapCue(
    movingIdx: Int,
    rawCue: Double,
    minCue: Double,
    maxCue: Double,
    plan: Plan,
    waveA: TrackWaves,
    waveB: TrackWaves,
    downbeatTolSec: Double,
    beatTolSec: Double
): Pair<Double, String>? {
    snapAlignedCue(movingIdx, rawCue, minCue, maxCue, plan, waveA, waveB, downbeatTolSec, beatTolSec)
        ?.let { return it.result() }
    val moving = if (movingIdx == 0) waveA else waveB

    fun localBeat(beats: DoubleArray, tolerance: Double, label: String): Pair<Double, String>? {
        val (time, distance) = nearestIn(beats, rawCue) ?: return null
        return if (distance <= tolerance && time in minCue..maxCue) time to label else null
    }

    return localBeat(moving.downbeats, downbeatTolSec, "仅吸附本轨强拍")
        ?: localBeat(moving.beats, beatTolSec, "仅吸附本轨拍点")
}

internal suspend fun PointerInputScope.detectHistoryDragGestures(
    onDragStart: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onDrag: (PointerInputChange, Offset) -> Unit,
) {
    var dragging = false
    fun finish() {
        if (!dragging) return
        dragging = false
        onDragEnd()
    }
    try {
        detectDragGestures(
            onDragStart = {
                dragging = true
                onDragStart(it)
            },
            onDragEnd = ::finish,
            onDragCancel = ::finish,
            onDrag = onDrag,
        )
    } finally {
        finish()
    }
}
