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
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.BasicButton
import com.moriafly.salt.ui.ButtonColors
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.material.glass
import com.moriafly.salt.ui.material.glassSource
import com.moriafly.salt.ui.material.rememberGlassSource
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.*

private fun fmtEdgeTime(sec: Double): String {
    val negative = sec < -0.05
    val tenths = (abs(sec) * 10.0).roundToInt()
    val totalSec = tenths / 10
    val frac = tenths % 10
    val prefix = if (negative) "-" else ""
    return "$prefix${totalSec / 60}:${"%02d".format(java.util.Locale.ROOT, totalSec % 60)}.$frac"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeckStage(
    trackA: MediaItem,
    trackB: MediaItem,
    covers: PlaylistCoverStore,
    waveA: TrackWaves,
    waveB: TrackWaves,
    deckHeight: Dp,
    editFeedback: String?,
    plan: Plan,
    editPlan: Plan,
    audibleWindow: TransitionWindow?,
    lengthA: Long,
    lengthB: Long,
    canAudition: Boolean,
    snapEnabled: Boolean,
    emphasizedParameter: TransitionParameter?,
    playheadSec: () -> Double?,
    previewMixStart: Double,
    isPlaying: Boolean,
    rendering: Boolean,
    onToggleAudition: () -> Unit,
    onUpdate: (Plan) -> Unit,
    onEditStart: () -> Unit,
    onEditEnd: () -> Unit,
    onSeekPreview: (Double) -> Unit,
    customWaveColors: WaveformColorSet,
    onPreviewWaveColor: (WaveformBand, Int?) -> Unit,
    onCommitWaveColor: (WaveformBand, Int?) -> Unit,
    editActions: @Composable () -> Unit
) {
    val skin = LocalSkin.current
    val palette = remember(skin, customWaveColors) { stagePalette(skin, customWaveColors) }
    val curPlan by rememberUpdatedState(editPlan)
    // Anchor displayed transition curves and swap handle to the fixed 0%..100% mix box
    // so dragging Track A or Track B never squeezes or pulls the curves with track edges.
    val curveWindow = remember(plan, audibleWindow) {
        if (audibleWindow == null) null
        else {
            val nominal = (plan.duration * 1000.0).roundToLong().coerceAtLeast(Plan.MIN_OVERLAP_MS)
            TransitionWindow(0L, 0L, nominal, 0L, nominal)
        }
    }
    val gainKnots = remember(plan, curveWindow) { curveWindow?.gains(plan).orEmpty() }
    val setter by rememberUpdatedState(onUpdate)
    val beginEdit by rememberUpdatedState(onEditStart)
    val endEdit by rememberUpdatedState(onEditEnd)
    val seeker by rememberUpdatedState(onSeekPreview)
    val snapOn by rememberUpdatedState(snapEnabled)
    var activeSnapMsg by remember { mutableStateOf<String?>(null) }
    var draggingDeck by remember { mutableStateOf(false) }
    var snapMsgSeq by remember { mutableStateOf(0) }

    LaunchedEffect(activeSnapMsg, snapMsgSeq, draggingDeck) {
        if (activeSnapMsg != null && !draggingDeck) {
            delay(2000L)
            activeSnapMsg = null
        }
    }

    fun moveCue(idx: Int, pos: Double, p: Plan): Plan {
        val clamped = pos.coerceIn(p.cueBounds(idx, lengthA, lengthB))
        return if (idx == 0) p.copy(cueA = clamped, tempo = null) else p.copy(cueB = clamped, tempo = null)
    }

    @Composable
    fun TrackInfoRow(
        idx: Int,
        tw: TrackWaves,
        track: MediaItem
    ) {
        val bpm = if (idx == 0) plan.bpmA else plan.bpmB
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlaylistCover(track.id, covers, playlistCoverSize)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    BasicText(
                        track.title,
                        style = skin.sub.copy(color = skin.text, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (track.artist.isNotBlank()) {
                        BasicText(
                            track.artist,
                            style = skin.sub.copy(color = skin.muted, fontSize = 11.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText("${TrackAnalysisMetadata.formatBpm(bpm)} BPM", style = skin.sub.copy(color = skin.text, fontWeight = FontWeight.Medium))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(skin.accent.copy(alpha = if (tw.keyLabel != null) 0.12f else 0f))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                ) {
                    BasicText(
                        tw.keyLabel ?: "调性未知",
                        style = skin.sub.copy(color = if (tw.keyLabel == null) skin.muted else skin.text, fontSize = 11.sp),
                        maxLines = 1
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(skin.background)
                        .border(0.5.dp, skin.line, RoundedCornerShape(5.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    BasicText("${"%.1f".format(tw.lufs)} LUFS", style = skin.sub.copy(color = skin.muted, fontSize = 11.sp))
                }
            }
        }
    }

    @Composable
    fun DeckCanvas(idx: Int, tw: TrackWaves) {
        val cue = if (idx == 0) plan.cueA else plan.cueB
        val span = plan.duration / 0.76
        val left = cue - 0.12 * span
        val low = remember(tw.peaks, tw.low) {
            WaveformEnvelope(IntArray(tw.peaks.size) { i -> max(tw.peaks[i], tw.low.getOrElse(i) { 0 }) })
        }
        val mid = remember(tw.mid) { WaveformEnvelope(tw.mid) }
        val high = remember(tw.high) { WaveformEnvelope(tw.high) }

        val duration = plan.duration
        val tempo = plan.beatTempo
        val deckBpm = if (idx == 0) plan.bpmA else plan.bpmB
        val raster = remember { WaveformRaster() }
        val waveform = remember(left, span, tw.duration, low, mid, high, deckBpm, duration, tempo, palette) {
            val clock = DeckClock(plan, outgoing = idx == 0)
            Modifier.cacheWaveform(raster) {
                val w = size.width
                val h = size.height
                val mixL = 0.12f * w
                val mixW = 0.76f * w
                val mixR = mixL + mixW
                drawRect(palette.mixBg, Offset(mixL, 0f), Size(mixW, h))
                drawRect(palette.mixTint, Offset(mixL, 0f), Size(mixW, h))

                val beatStep = 60.0 / deckBpm.coerceIn(30.0, 300.0)
                val maxBeats = if (tempo == null) floor(duration / beatStep + 1e-6).toInt() else 4 * plan.bars
                for (b in 0..maxBeats) {
                    val frac = (tempo?.beatPhase(b) ?: (b * beatStep / duration)).toFloat()
                    if (frac > 1.001f) break
                    val gx = mixL + mixW * frac.coerceIn(0f, 1f)
                    drawLine(
                        if (b % 4 == 0) palette.barGrid else palette.beatGrid,
                        Offset(gx, 0f),
                        Offset(gx, h),
                        if (b % 4 == 0) 1.2f else 0.7f
                    )
                }

                val midY = h / 2f
                val sourceStartX = ((-left / span) * w).toFloat().coerceIn(0f, w)
                val sourceEndX = (((clock.displayTime(tw.duration) - left) / span) * w).toFloat().coerceIn(0f, w)
                if (sourceStartX < sourceEndX) {
                    val lowScale = h * 0.44f
                    val midScale = h * 0.39f
                    val highScale = h * palette.waveHighScale
                    clipRect(left = sourceStartX, right = sourceEndX) {
                        drawPath(low.path(left, span, w, midY, lowScale, clock), palette.waveLow)
                        drawPath(mid.path(left, span, w, midY, midScale, clock), palette.waveMid)
                        drawPath(high.path(left, span, w, midY, highScale, clock), palette.waveHigh)
                    }
                }
                drawLine(palette.centerLine, Offset(0f, midY), Offset(w, midY), 0.5.dp.toPx())

                drawRect(palette.outsideDim, Offset.Zero, Size(mixL, h))
                drawRect(palette.outsideDim, Offset(mixR, 0f), Size(w - mixR, h))

                val edgeCol = palette.mixEdge
                drawLine(edgeCol, Offset(mixL, 0f), Offset(mixL, h), 1.dp.toPx())
                drawLine(edgeCol, Offset(mixR, 0f), Offset(mixR, h), 1.dp.toPx())
            }
        }
        val automation = remember(idx, plan, curveWindow, gainKnots, emphasizedParameter, palette) {
            Modifier.drawBehind {
                drawDeckAutomation(idx, plan, curveWindow, gainKnots, emphasizedParameter, palette)
            }
        }

        Box(Modifier.fillMaxWidth().height(deckHeight)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(palette.wellBg)
                    .then(waveform)
                    .then(automation)
                    .semantics { contentDescription = if (idx == 0) "拖动A轨波形调整退出点" else "拖动B轨波形调整进入点" }
                    .pointerInput(idx, tw) {
                        detectTapGestures { pos ->
                            if (size.width <= 0) return@detectTapGestures
                            val p = (pos.x / size.width - 0.12f) / 0.76f
                            seeker(p * curPlan.duration)
                        }
                    }
                    .pointerInput(idx, tw, lengthA, lengthB) {
                        var dragStartCue = 0.0
                        var dragStartSwap = 0.5
                        var draggingSwap = false
                        var cumDx = 0f
                        detectHistoryDragGestures(
                            onDragStart = { startOffset ->
                                beginEdit()
                                draggingDeck = true
                                dragStartCue = if (idx == 0) curPlan.cueA else curPlan.cueB
                                val range = swapRange()
                                dragStartSwap = curPlan.swap.coerceIn(range)
                                cumDx = 0f
                                val sx = (0.12f + 0.76f * dragStartSwap.toFloat()) * size.width
                                val hitX = 18.dp.toPx()
                                val hitY = 20.dp.toPx()
                                val nearHandleEdge = if (idx == 0) startOffset.y < hitY else startOffset.y > size.height - hitY
                                draggingSwap = usesMovableSwap(curPlan) &&
                                    abs(startOffset.x - sx) < hitX && nearHandleEdge
                            },
                            onDragEnd = {
                                draggingDeck = false
                                activeSnapMsg = null
                                endEdit()
                            }
                        ) { change, delta ->
                            if (size.width <= 0) return@detectHistoryDragGestures
                            change.consume()
                            cumDx += delta.x
                            val mixWidth = size.width * 0.76
                            if (draggingSwap) {
                                val range = swapRange()
                                var rawSwap = (dragStartSwap + cumDx / mixWidth).coerceIn(range)
                                var snapMsg: String? = null
                                if (snapOn) {
                                    for (k in 1 until curPlan.bars) {
                                        val anchor = curPlan.beatTempo?.beatPhase(4 * k) ?: (k.toDouble() / curPlan.bars)
                                        if (anchor in range && abs(rawSwap - anchor) * mixWidth <= 6.dp.toPx()) {
                                            rawSwap = anchor
                                            snapMsg = if (anchor == 0.5) "已吸附中点 50%" else "已吸附第 $k 小节"
                                            break
                                        }
                                    }
                                }
                                activeSnapMsg = snapMsg
                                setter(curPlan.copy(swap = rawSwap))
                            } else {
                                val curSpan = curPlan.duration / 0.76
                                val bounds = curPlan.cueBounds(idx, lengthA, lengthB)
                                val minC = bounds.start
                                val maxC = bounds.endInclusive
                                val rawCue = (dragStartCue - cumDx / size.width * curSpan).coerceIn(minC, maxC)
                                var finalCue = rawCue
                                var snapMsg: String? = null
                                if (snapOn) {
                                    val secondsPerPixel = curPlan.duration / mixWidth
                                    val dbTol = minOf(6.dp.toPx() * secondsPerPixel, maxDownbeatSnapSeconds)
                                    val bTol = minOf(3.dp.toPx() * secondsPerPixel, maxBeatSnapSeconds)
                                    val hit = snapCue(idx, rawCue, minC, maxC, curPlan, waveA, waveB, dbTol, bTol)
                                    if (hit != null) {
                                        finalCue = hit.first
                                        snapMsg = hit.second
                                    }
                                }
                                activeSnapMsg = snapMsg
                                setter(moveCue(idx, finalCue, curPlan))
                            }
                        }
                    }
            )
        }
    }

    @Composable
    fun DeckClockLabels(idx: Int) {
        val cue = if (idx == 0) plan.cueA else plan.cueB
        val startTimeLabel = fmtEdgeTime(cue)
        val endTimeLabel = fmtEdgeTime(cue + (plan.beatTempo?.sourceSeconds(idx == 0) ?: plan.duration))
        val cornerAlignmentStart = if (idx == 0) Alignment.TopStart else Alignment.BottomStart
        val cornerAlignmentEnd = if (idx == 0) Alignment.TopEnd else Alignment.BottomEnd
        val cornerVerticalPad = if (idx == 0) PaddingValues(top = 4.dp) else PaddingValues(bottom = 4.dp)
        val edgeTagStyle = skin.sub.copy(
            color = if (skin.isDark) Color(0xFFE5E7EB) else Color(0xFF1F2937),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum"
        )

        Box(Modifier.fillMaxWidth().height(deckHeight)) {
            Box(
                Modifier
                    .align(cornerAlignmentStart)
                    .fillMaxWidth(0.12f)
                    .padding(cornerVerticalPad)
                    .padding(end = 6.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                BasicText(startTimeLabel, style = edgeTagStyle, maxLines = 1, softWrap = false)
            }
            Box(
                Modifier
                    .align(cornerAlignmentEnd)
                    .fillMaxWidth(0.12f)
                    .padding(cornerVerticalPad)
                    .padding(start = 6.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicText(endTimeLabel, style = edgeTagStyle, maxLines = 1, softWrap = false)
            }
        }
    }

    SaltCard {
        // 1. Centered-box draggable overview minimap at the top.
        StackedTimelineMinimap(
            waveA,
            waveB,
            plan,
            palette,
            onJumpCue = { idx, rawSec, doSnap ->
                val bounds = curPlan.cueBounds(idx, lengthA, lengthB)
                val minC = bounds.start
                val maxC = bounds.endInclusive
                val clamped = rawSec.coerceIn(minC, maxC)
                val hit = if (doSnap && snapOn) {
                    snapCue(idx, clamped, minC, maxC, curPlan, waveA, waveB, maxDownbeatSnapSeconds, maxBeatSnapSeconds)
                } else null
                activeSnapMsg = hit?.second
                snapMsgSeq++
                setter(moveCue(idx, hit?.first ?: clamped, curPlan))
            },
            onDragStart = {
                beginEdit()
                draggingDeck = true
            },
            onDragEnd = {
                draggingDeck = false
                activeSnapMsg = null
                endEdit()
            }
        )

        // 2. Track A info row directly above Deck A.
        TrackInfoRow(0, waveA, trackA)

        // 3. Panoramic Dual-Deck Well with center Play/Stop.
        val wellShape = RoundedCornerShape(10.dp)
        val glassReady = !LocalAutoMixPageEntering.current && !LocalAutoMixPageClosing.current
        val stageGlass = rememberGlassSource()
        Box(
            Modifier
                .fillMaxWidth()
                .clip(wellShape)
                .border(1.dp, palette.wellBorder, wellShape)
        ) {
            Box(Modifier.fillMaxWidth().then(if (glassReady) Modifier.glassSource(stageGlass) else Modifier)) {
                Column(Modifier.fillMaxWidth()) {
                    DeckCanvas(0, waveA)
                    BeatGridSeam(waveA, waveB, plan, palette)
                    DeckCanvas(1, waveB)
                }
                DeckPlayhead(Modifier.matchParentSize(), playheadSec, previewMixStart, plan.duration, palette.playhead)
                Column(Modifier.matchParentSize()) {
                    DeckClockLabels(0)
                    Spacer(Modifier.height(24.dp))
                    DeckClockLabels(1)
                }
            }

            // Center Floating Audition Pill (Play triangle / Stop square) with SaltUI Glass.
            val btnShape = RoundedCornerShape(10.dp)
            val stageControlIcon = when {
                !skin.isDark -> if (canAudition) skin.text else skin.muted
                canAudition -> Color(0xFFF3F4F6)
                else -> Color(0x73F3F4F6)
            }
            var auditionHovered by remember { mutableStateOf(false) }
            BasicButton(
                onClick = onToggleAudition,
                modifier = Modifier
                    .align(Alignment.Center)
                    .width(42.dp)
                    .height(30.dp)
                    .then(if (glassReady) Modifier.glass(stageGlass, shape = btnShape) else Modifier)
                    .onPointerEvent(PointerEventType.Enter) { auditionHovered = true }
                    .onPointerEvent(PointerEventType.Exit) { auditionHovered = false }
                    .semantics { contentDescription = if (isPlaying || rendering) "停止试听" else "试听过渡" },
                enabled = canAudition,
                size = ControlSize.Small,
                shape = btnShape,
                colors = ButtonColors(
                    containerColor = if (skin.isDark) {
                        when {
                            glassReady && auditionHovered && canAudition -> Color(0x884A4E58)
                            glassReady -> Color(0x662B2E36)
                            auditionHovered && canAudition -> Color(0xEB3F434D)
                            else -> Color(0xE02A2D35)
                        }
                    } else {
                        when {
                            glassReady && auditionHovered && canAudition ->
                                if (skin.pageBackground.alpha < 1f) skin.hover else skin.hover.copy(alpha = 0.55f)
                            glassReady -> Color.White.copy(alpha = 0.52f)
                            auditionHovered && canAudition -> skin.hover.compositeOver(skin.popupBackground())
                            else -> skin.popupBackground().copy(alpha = 0.94f)
                        }
                    },
                    contentColor = stageControlIcon,
                    disabledContainerColor = if (skin.isDark) {
                        if (glassReady) Color(0x402B2E36) else Color(0xBF2A2D35)
                    } else {
                        if (glassReady) Color.White.copy(alpha = 0.35f) else skin.popupBackground()
                    },
                    disabledContentColor = if (skin.isDark) Color(0x73F3F4F6) else skin.muted
                ),
                border = if (skin.isDark) {
                    BorderStroke(0.8.dp, SolidColor(Color.White.copy(alpha = 0.18f)))
                } else {
                    BorderStroke(if (glassReady) 0.5.dp else 1.dp, SolidColor(skin.line.copy(alpha = if (glassReady) 0.75f else 1f)))
                },
                contentPadding = PaddingValues(0.dp),
                indication = null
            ) {
                Canvas(Modifier.size(12.dp)) {
                    val w = size.width
                    val h = size.height
                    if (isPlaying || rendering) {
                        drawRoundRect(
                            color = if (skin.isDark) stageControlIcon else skin.accent,
                            topLeft = Offset(w * 0.18f, h * 0.18f),
                            size = Size(w * 0.64f, h * 0.64f),
                            cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                        )
                    } else {
                        val tri = Path().apply {
                            moveTo(w * 0.22f, h * 0.12f)
                            lineTo(w * 0.88f, h * 0.50f)
                            lineTo(w * 0.22f, h * 0.88f)
                            close()
                        }
                        drawPath(tri, color = stageControlIcon)
                    }
                }
            }

        }

        // 4. Track B info row directly below Deck B.
        TrackInfoRow(1, waveB, trackB)

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                WaveformColorLegend(
                    lowColor = palette.waveLow,
                    midColor = palette.waveMid,
                    highColor = palette.waveHigh,
                    customColors = customWaveColors,
                    onPreviewColor = onPreviewWaveColor,
                    onCommitColor = onCommitWaveColor
                )
                activeSnapMsg?.let { msg ->
                    BasicText(msg, style = skin.sub.copy(color = skin.accent, fontWeight = FontWeight.Medium))
                }
                editFeedback?.let { Label(it, small = true) }
            }
            editActions()
        }
    }
}
