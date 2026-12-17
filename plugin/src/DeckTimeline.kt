@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.moriafly.salt.ui.UnstableSaltUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.*

@Composable
internal fun StackedTimelineMinimap(
    waveA: TrackWaves,
    waveB: TrackWaves,
    plan: Plan,
    palette: StagePalette,
    onJumpCue: (idx: Int, rawSec: Double, snap: Boolean) -> Unit,
    onDragStart: () -> Unit = {},
    onDragEnd: () -> Unit
) {
    val curPlan by rememberUpdatedState(plan)
    val mover by rememberUpdatedState(onJumpCue)
    val startDrag by rememberUpdatedState(onDragStart)
    val endDrag by rememberUpdatedState(onDragEnd)
    val lowA = remember(waveA.peaks, waveA.low) {
        WaveformEnvelope(IntArray(waveA.peaks.size) { i -> max(waveA.peaks[i], waveA.low.getOrElse(i) { 0 }) }, useRms = true)
    }
    val midA = remember(waveA.mid) { WaveformEnvelope(waveA.mid, useRms = true) }
    val highA = remember(waveA.high) { WaveformEnvelope(waveA.high, useRms = true) }
    val lowB = remember(waveB.peaks, waveB.low) {
        WaveformEnvelope(IntArray(waveB.peaks.size) { i -> max(waveB.peaks[i], waveB.low.getOrElse(i) { 0 }) }, useRms = true)
    }
    val midB = remember(waveB.mid) { WaveformEnvelope(waveB.mid, useRms = true) }
    val highB = remember(waveB.high) { WaveformEnvelope(waveB.high, useRms = true) }

    val centerSec = plan.cueA + plan.duration * 0.5
    val halfSpan = maxOf(waveA.duration, waveB.duration, 60.0) * 1.02
    val tMin = centerSec - halfSpan
    val totalSpan = 2.0 * halfSpan
    val bStart = plan.cueA - plan.cueB

    val duration = plan.duration
    val raster = remember { WaveformRaster() }
    val waveform = remember(lowA, midA, highA, lowB, midB, highB, tMin, totalSpan, bStart, duration, plan.beatTempo, palette) {
        val clockA = DeckClock(plan, outgoing = true)
        val clockB = DeckClock(plan, outgoing = false)
        Modifier.cacheWaveform(raster) {
            val w = size.width
            val h = size.height
            val edgeInset = 1.dp.toPx()
            if (w <= 0f || h <= 2 * edgeInset) return@cacheWaveform
            val halfH = h / 2f
            val winW = maxOf((duration / totalSpan * w).toFloat(), 16.dp.toPx()).coerceAtMost(w)
            val winX = (w - winW) * 0.5f

            clipRect {
                val centerYA = halfH * 0.5f
                val centerYB = halfH * 1.5f
                val lowScale = halfH * 0.42f
                val midScale = halfH * 0.36f
                val highScale = halfH * palette.waveHighScale

                drawPath(lowA.path(tMin, totalSpan, w, centerYA, lowScale, clockA), palette.waveLow)
                drawPath(midA.path(tMin, totalSpan, w, centerYA, midScale, clockA), palette.waveMid)
                drawPath(highA.path(tMin, totalSpan, w, centerYA, highScale, clockA), palette.waveHigh)

                drawPath(lowB.path(tMin - bStart, totalSpan, w, centerYB, lowScale, clockB), palette.waveLow)
                drawPath(midB.path(tMin - bStart, totalSpan, w, centerYB, midScale, clockB), palette.waveMid)
                drawPath(highB.path(tMin - bStart, totalSpan, w, centerYB, highScale, clockB), palette.waveHigh)
            }

            drawLine(palette.centerLine, Offset(0f, halfH), Offset(w, halfH), 0.5.dp.toPx())

            if (winX > 0f) {
                drawRect(palette.outsideDim, Offset.Zero, Size(winX, h))
                drawRect(palette.outsideDim, Offset(winX + winW, 0f), Size(w - winX - winW, h))
            }

            val cr = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            drawRoundRect(palette.overviewWin, Offset(winX, edgeInset), Size(winW, h - 2 * edgeInset), cr)
            drawRoundRect(
                palette.overviewBorder,
                Offset(winX, edgeInset),
                Size(winW, h - 2 * edgeInset),
                cr,
                style = Stroke(width = 1.1.dp.toPx())
            )
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(palette.overviewBg)
            .border(0.8.dp, palette.wellBorder, RoundedCornerShape(8.dp))
            .then(waveform)
            .pointerInput(waveA, waveB) {
                detectTapGestures { pos ->
                    if (size.width <= 0) return@detectTapGestures
                    val p = curPlan
                    val pMin = (p.cueA + p.duration * 0.5) - halfSpan
                    val tHit = pMin + (pos.x / size.width) * totalSpan
                    val outgoing = pos.y <= size.height / 2f
                    val display = if (outgoing) tHit else tHit - (p.cueA - p.cueB)
                    val source = DeckClock(p, outgoing).sourceTime(display)
                    // A manual jump clears the tempo map. Center the resulting original-speed window.
                    val halfDur = p.bars * 120.0 / p.bpmA
                    mover(if (outgoing) 0 else 1, source - halfDur, true)
                }
            }
            .pointerInput(waveA, waveB) {
                var dragIdx = 0
                var dragStartCue = 0.0
                var cumDx = 0f
                detectHistoryDragGestures(
                    onDragStart = { start ->
                        startDrag()
                        dragIdx = if (start.y <= size.height / 2f) 0 else 1
                        dragStartCue = if (dragIdx == 0) curPlan.cueA else curPlan.cueB
                        cumDx = 0f
                    },
                    onDragEnd = { endDrag() }
                ) { change, delta ->
                    if (size.width <= 0) return@detectHistoryDragGestures
                    change.consume()
                    cumDx += delta.x
                    val rawCue = dragStartCue - (cumDx / size.width) * totalSpan
                    mover(dragIdx, rawCue, curPlan.snap)
                }
            }
    )
}

@Composable
internal fun BeatGridSeam(
    waveA: TrackWaves,
    waveB: TrackWaves,
    plan: Plan,
    palette: StagePalette
) {
    val cueA = plan.cueA
    val cueB = plan.cueB
    val duration = plan.duration
    val bars = plan.bars
    val raster = remember { WaveformRaster() }
    val tempo = plan.beatTempo
    val ticks = remember(waveA.beats, waveA.downbeats, waveB.beats, waveB.downbeats, cueA, cueB, duration, bars, tempo, palette) {
        Modifier.cacheWaveform(raster) {
            val w = size.width
            val h = size.height
            val mixL = 0.12f * w
            val mixW = 0.76f * w
            drawRect(palette.mixBg, Offset(mixL, 0f), Size(mixW, h))
            drawRect(palette.mixTint, Offset(mixL, 0f), Size(mixW, h))

            val totalBeats = 4 * bars
            for (b in 0..totalBeats) {
                val gx = mixL + mixW * (tempo?.beatPhase(b)?.toFloat() ?: (b.toFloat() / totalBeats))
                drawLine(
                    if (b % 4 == 0) palette.barGrid else palette.beatGrid,
                    Offset(gx, 0f),
                    Offset(gx, h),
                    if (b % 4 == 0) 1.0f else 0.7f
                )
            }

            val dur = duration
            val uMin = -0.16 * dur
            val uMax = 1.16 * dur
            fun uToX(u: Double): Float = (0.12f + 0.76f * (u / dur).toFloat()) * w

            val midY = round(h / 2f)
            val tickH = round(8.5.dp.toPx()).coerceAtLeast(4f)
            val downbeatW = round(2.6.dp.toPx()).coerceAtLeast(3f)
            val beatW = (round(1.8.dp.toPx()) - 1f).coerceAtLeast(1f)
            val beatTickCol = palette.beatTick

            fun drawBeatGrid(wave: TrackWaves, cue: Double, topHalf: Boolean) {
                val top = if (topHalf) midY - tickH else midY
                for (beat in wave.beats) {
                    val offset = tempo?.playbackSeconds(beat - cue, topHalf) ?: (beat - cue)
                    if (offset < uMin) continue
                    if (offset > uMax) break
                    val x = uToX(offset)
                    val isDownbeat = wave.downbeats.binarySearch(beat) >= 0
                    val rectW = if (isDownbeat) downbeatW else beatW
                    val color = if (isDownbeat) palette.downbeatTick else beatTickCol
                    drawRect(
                        color = color,
                        topLeft = Offset(round(x - rectW / 2f), top),
                        size = Size(rectW, tickH)
                    )
                }
            }

            drawRect(palette.outsideDim, Offset.Zero, Size(mixL, h))
            drawRect(palette.outsideDim, Offset(mixL + mixW, 0f), Size(w - mixL - mixW, h))

            drawBeatGrid(waveA, cueA, topHalf = true)
            drawBeatGrid(waveB, cueB, topHalf = false)

            val edgeCol = palette.mixEdge
            drawLine(edgeCol, Offset(mixL, 0f), Offset(mixL, h), 1.dp.toPx())
            drawLine(edgeCol, Offset(mixL + mixW, 0f), Offset(mixL + mixW, h), 1.dp.toPx())
        }
    }
    Box(Modifier.fillMaxWidth().height(24.dp).background(palette.wellBg).then(ticks))
}

@Composable
internal fun DeckPlayhead(
    modifier: Modifier,
    position: () -> Double?,
    mixStart: Double,
    duration: Double,
    color: Color
) {
    Canvas(modifier.graphicsLayer()) {
        val time = position() ?: return@Canvas
        val width = size.width
        val x = 0.12f * width + 0.76f * width * ((time - mixStart) / duration).toFloat()
        if (x in 0f..width) {
            drawLine(color, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}
