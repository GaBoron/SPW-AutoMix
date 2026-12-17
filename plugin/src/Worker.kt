package automix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.BooleanControl
import javax.sound.sampled.Clip
import javax.sound.sampled.FloatControl
import javax.sound.sampled.LineEvent
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal data class TrackAnalysisMetadata(val bpm: Double?, val keyName: String?, val camelot: String?) {
    constructor(profile: DspProfile) : this(
        profile.bpm.takeIf { profile.beatCoverage == BeatCoverage.Full }, profile.keyName, profile.camelot
    )

    val keyLabel: String? get() = if (keyName != null && camelot != null) "$keyName · $camelot" else null

    val bpmLabel: String? get() = bpm?.let { "${formatBpm(it)} BPM" }

    companion object {
        fun formatBpm(value: Double): String {
            val tenths = (value * 10).roundToInt()
            return if (tenths % 10 == 0) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
        }
    }
}

internal data class PlaylistScanResult(
    val analyzed: Int,
    val firstTrackError: String?,
    val mode: AnalysisAlgorithm,
    val summaries: Map<Int, PlaylistTrackSummary>
)

internal sealed interface PlaylistTrackSummary

internal data class PlaylistSequenceResult(
    val matched: List<Int>,
    val all: List<Int>,
    val analyzed: Int,
    val weakLinks: Int
)

internal data class PairAnalysis(
    val a: DspTrack, val b: DspTrack, val recommendation: DspRecommendation,
    private val fullA: CompletableFuture<DspTrackAnalysis>? = null,
    private val fullB: CompletableFuture<DspTrackAnalysis>? = null
) {
    val hasPendingBeats get() = fullA != null || fullB != null

    suspend fun completedTracks(): Pair<DspTrack, DspTrack> {
        suspend fun result(future: CompletableFuture<DspTrackAnalysis>?, initial: DspTrack): DspTrack {
            if (future == null) return initial
            return suspendCancellableCoroutine { continuation ->
                future.whenComplete { complete, _ ->
                    val profile = complete?.profile?.takeIf { it.analyzer == "beat-this-small0" }
                    continuation.resume(if (profile == null) initial else DspTrack(profile, complete.waveform))
                }
            }
        }
        return result(fullA, a) to result(fullB, b)
    }
}

internal data class StorageInfo(
    val tracks: Long,
    val database: Long,
    val journal: Long,
    val history: Long,
    val hostIndex: Long,
    val runtime: Long
) {
    val total get() = database + journal + history + hostIndex + runtime
}

internal class Worker(
    private val cache: Path,
    private val analysisMode: () -> AnalysisAlgorithm = { AnalysisAlgorithm.Legacy },
    legacyCache: Path? = null,
    private val masterVolume: () -> Float? = { null },
    private val autoPauseHost: () -> Unit = {}
) {
    private var previewThread: Thread? = null
    private var clip: Clip? = null
    private var closed = false
    private var hostPlaying: Boolean? = null
    private var audition = 0L
    private val beatModels = AnalysisPriority.entries.associateWith {
        BeatModelWorker(cache.resolveSibling("runtime"))
    }
    private val tracks = DspTrackCache(cache, beatModels::get, analysisMode, legacyCache)
    private val scrubDirectory = cache.resolveSibling("scrub-ratios")

    private data class RecommendationKey(
        val a: DspProfile, val b: DspProfile, val algorithm: MixAlgorithm,
        val featuresA: DspMixFeatures?, val featuresB: DspMixFeatures?,
        val dropsA: Set<Double> = emptySet(), val dropsB: Set<Double> = emptySet()
    )

    // Profile identities change when a source file changes.
    private val recommendations = object : LinkedHashMap<RecommendationKey, DspRecommendation>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RecommendationKey, DspRecommendation>) = size > 64
    }

    private data class PreviewKey(
        val a: DspTrackCache.Source, val b: DspTrackCache.Source, val plan: Plan, val window: TransitionWindow,
        val gains: PreviewGains
    )

    private var cachedKey: PreviewKey? = null
    private var cachedWav: ByteArray? = null

    @Synchronized fun playingChanged(playing: Boolean) {
        hostPlaying = playing
        if (playing) stopPreview()
    }

    @Synchronized fun stopPreview() {
        audition++
        previewThread?.interrupt()
        val old = clip
        clip = null
        old?.stop()
        old?.close()
    }

    @Synchronized fun isPlaying(): Boolean = clip?.isOpen == true

    @Synchronized fun positionSeconds(): Double? {
        val c = clip ?: return null
        return if (c.isOpen) c.microsecondPosition / 1_000_000.0 else null
    }

    @Synchronized fun seekSeconds(sec: Double): Boolean {
        val c = clip?.takeIf { it.isOpen } ?: return false
        syncPreviewVolume()
        if (clip !== c) return false
        c.seekTo(sec)
        if (!c.isRunning) c.start()
        return true
    }

    private fun Clip.seekTo(sec: Double) {
        microsecondPosition = (sec * 1_000_000.0).toLong().coerceIn(0L, (microsecondLength - 1).coerceAtLeast(0L))
    }

    private fun Clip.syncVolume() {
        val level = checkNotNull(masterVolume()) { "无法读取 SPW 主音量，已停止试听" }
        check(isControlSupported(FloatControl.Type.MASTER_GAIN) && isControlSupported(BooleanControl.Type.MUTE)) {
            "当前音频设备不支持试听音量或静音控制"
        }
        val gain = getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        val mute = getControl(BooleanControl.Type.MUTE) as BooleanControl
        applyPreviewVolume(gain, mute, level)
    }

    @Synchronized fun syncPreviewVolume() {
        val current = clip ?: return
        try {
            current.syncVolume()
        } catch (failure: Exception) {
            stopPreview()
            System.err.println("AutoMix 试听音量同步失败 · ${failure.message}")
        }
    }

    @Synchronized private fun listen(wavBytes: ByteArray, key: PreviewKey, ticket: Long, position: () -> Double?) {
        check(!closed && audition == ticket) { "试听已取消" }
        stopPreview()
        val next = AudioSystem.getClip()
        try {
            AudioSystem.getAudioInputStream(ByteArrayInputStream(wavBytes)).use { next.open(it) }
            next.addLineListener { event ->
                if (event.type == LineEvent.Type.STOP) synchronized(this) {
                    if (clip === next && next.microsecondPosition >= next.microsecondLength - 50_000L) {
                        stopPreview()
                    }
                }
            }
            position()?.let { next.seekTo(it) }
            // Read after rendering, even on a cache hit, and before pausing the host or starting the clip.
            next.syncVolume()
            // A plugin enabled during playback may not have received an initial playback event yet.
            if (hostPlaying != false) autoPauseHost()
            clip = next
            next.start()
            cachedKey = key
            cachedWav = wavBytes
        } catch (e: Exception) {
            if (clip === next) clip = null
            next.close()
            throw e
        }
    }

    suspend fun planPair(a: String, b: String, algorithm: MixAlgorithm): Plan = coroutineScope {
        val mode = analysisMode()
        val pendingA = async {
            runInterruptible(Dispatchers.IO) { profile(a, algorithm, AnalysisPriority.Playback, BeatCoverage.Outro, mode) }
        }
        val pendingB = async {
            runInterruptible(Dispatchers.IO) { profile(b, algorithm, AnalysisPriority.Playback, BeatCoverage.Intro, mode) }
        }
        val first = pendingA.await()
        val second = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val plan = recommend(a, b, first, second, algorithm).plan
            queueCompletion(a, first.first, algorithm)
            queueCompletion(b, second.first, algorithm)
            plan
        }
    }

    suspend fun analyzePair(a: String, b: String, algorithm: MixAlgorithm): PairAnalysis = coroutineScope {
        val mode = analysisMode()
        val needMix = algorithm == MixAlgorithm.Spotify
        val pendingA = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(a, BeatCoverage.Outro, needMix, mode) } }
        val pendingB = async { runInterruptible(Dispatchers.IO) { tracks.trackAndMix(b, BeatCoverage.Intro, needMix, mode) } }
        val (first, featuresA) = pendingA.await()
        val (second, featuresB) = pendingB.await()
        runInterruptible(Dispatchers.IO) {
            val recommendation = recommend(a, b, first.profile to featuresA, second.profile to featuresB, algorithm)
            PairAnalysis(first, second, recommendation, queueCompletion(a, first.profile, algorithm), queueCompletion(b, second.profile, algorithm))
        }
    }

    private fun queueCompletion(path: String, profile: DspProfile, algorithm: MixAlgorithm): CompletableFuture<DspTrackAnalysis>? =
        if (profile.beatCoverage == BeatCoverage.Full) null else runCatching { tracks.finishInBackground(path, profile, algorithm == MixAlgorithm.Spotify) }.getOrNull()

    private fun recommend(
        pathA: String, pathB: String,
        a: Pair<DspProfile, DspMixFeatures?>, b: Pair<DspProfile, DspMixFeatures?>, algorithm: MixAlgorithm
    ): DspRecommendation {
        val (first, featuresA) = a
        val (second, featuresB) = b
        val key = if (algorithm == MixAlgorithm.Spotify) {
            RecommendationKey(first, second, algorithm, featuresA, featuresB,
                SpotifyDrops.read(scrubDirectory, pathA, first), SpotifyDrops.read(scrubDirectory, pathB, second))
        } else RecommendationKey(first, second, algorithm, null, null)
        synchronized(recommendations) { recommendations[key] }?.let { return it }
        val result = if (algorithm == MixAlgorithm.Spotify) {
            SpotifyMixPlanning.transition(first, second, featuresA, featuresB, key.dropsA, key.dropsB)
        } else {
            DspPlanning.transition(first, second)
        }
        check(result.plan.valid()) { "自动过渡参数无效" }
        return synchronized(recommendations) { recommendations.getOrPut(key) { result } }
    }

    private fun profile(
        path: String, algorithm: MixAlgorithm, priority: AnalysisPriority, coverage: BeatCoverage = BeatCoverage.Full,
        mode: AnalysisAlgorithm = analysisMode()
    ): Pair<DspProfile, DspMixFeatures?> {
        if (algorithm == MixAlgorithm.Original) return tracks.profile(path, priority, coverage, mode) to null
        return try {
            tracks.mix(path, priority, coverage, mode)
        } catch (e: IOException) {
            checkDspInterrupted()
            if (e is AudioRuntimeException) throw e
            tracks.cachedMix(path, mode) ?: throw e
        } catch (e: IllegalArgumentException) {
            // Older cached results can still supply tempo and cues if fresh analysis fails.
            tracks.cachedMix(path, mode) ?: throw e
        }
    }

    suspend fun preAnalyze(path: String, algorithm: MixAlgorithm) = runInterruptible(Dispatchers.IO) {
        profile(path, algorithm, AnalysisPriority.Background)
        Unit
    }

    suspend fun scanPlaylist(
        paths: List<String?>, algorithm: MixAlgorithm, forSequence: Boolean, onProgress: (Int) -> Unit
    ): PlaylistScanResult {
        val mode = analysisMode()
        val revision = analysisRevision.value
        var firstError: String? = null
        var analyzed = 0
        val summaries = HashMap<Int, PlaylistTrackSummary>()
        val byPath = HashMap<String, PlaylistTrackSummary?>()
        for ((index, path) in paths.withIndex()) {
            coroutineContext.ensureActive()
            if (analysisRevision.value != revision) throw kotlinx.coroutines.CancellationException("分析缓存已清空")
            if (path != null) {
                try {
                    if (path !in byPath) {
                        byPath[path] = runInterruptible(Dispatchers.IO) {
                            val (profile, features) = profile(path, algorithm, AnalysisPriority.Background, mode = mode)
                            if (!forSequence) null else when (algorithm) {
                                MixAlgorithm.Spotify -> SpotifyMixPlanning.sequenceTrack(index, profile, features)
                                MixAlgorithm.Original -> DspPlanning.sequenceTrack(profile)
                            }
                        }
                    }
                    byPath[path]?.let { summaries[index] = it }
                    analyzed++
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    if (e is AudioRuntimeException) throw e
                    if (firstError == null) firstError = e.message ?: "音频解码失败"
                } catch (e: IllegalArgumentException) {
                    if (firstError == null) firstError = e.message ?: "音频分析失败"
                }
            }
            onProgress(index + 1)
        }
        return PlaylistScanResult(analyzed, firstError, mode, summaries)
    }

    suspend fun sequenceTracks(
        paths: List<String?>,
        algorithm: MixAlgorithm,
        anchorFirst: Boolean,
        scanned: Map<Int, PlaylistTrackSummary> = emptyMap(),
        mode: AnalysisAlgorithm = analysisMode()
    ): PlaylistSequenceResult {
        val result = runInterruptible(Dispatchers.IO) {
            if (algorithm == MixAlgorithm.Spotify) {
                val input = paths.mapIndexed { index, path ->
                    (scanned[index] as? SpotifyMixPlanning.Track)?.copy(index = index)
                        ?: path?.let { tracks.cachedMix(it, mode) }?.let { (profile, features) ->
                            SpotifyMixPlanning.sequenceTrack(index, profile, features)
                        }
                }
                SpotifyMixPlanning.sequence(input, anchorFirst)
            } else {
                val input = paths.mapIndexed { index, path ->
                    scanned[index] as? DspPlanning.SequenceTrack
                        ?: path?.let { tracks.cachedProfile(it, mode) }?.let(DspPlanning::sequenceTrack)
                }
                DspPlanning.sequenceSummaries(input, anchorFirst)
            }
        }
        check(result.all.size == paths.size && result.all.toSet() == paths.indices.toSet() &&
            result.matched.distinct().size == result.matched.size &&
            result.matched.all { it in paths.indices }) { "歌单排序结果无效" }
        return result
    }

    suspend fun cachedTrackMetadata(paths: List<String>): Map<String, TrackAnalysisMetadata> = runInterruptible(Dispatchers.IO) {
        tracks.cachedTrackMetadata(paths)
    }

    suspend fun pruneAnalysisCache(force: Boolean = false) = runInterruptible(Dispatchers.IO) {
        runCatching { PortableRuntime.pruneIdle(cache.resolveSibling("runtime")) }
            .onFailure {
                if (force) throw it
                System.err.println("AutoMix 运行环境回收失败 · ${it.message}")
            }
        checkDspInterrupted()
        tracks.pruneAnalysisCache(force)
    }

    fun checkpointIfIdle() = tracks.checkpointIfIdle()

    val analysisRevision = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun clearAnalysis() {
        stopPreview()
        tracks.clearAnalysis()
        synchronized(recommendations) { recommendations.clear() }
        synchronized(this) {
            cachedKey = null
            cachedWav = null
            analysisRevision.value++
        }
    }

    fun storageInfo(): StorageInfo {
        val count = tracks.trackCount()
        fun bytes(path: Path): Long = try {
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.size(path) else 0L
        } catch (_: java.nio.file.NoSuchFileException) {
            // SQLite may remove a sidecar between the directory lookup and the size check.
            0L
        }
        fun journals(name: String) = listOf("-wal", "-shm", "-journal").sumOf { bytes(cache.resolve(name + it)) }
        val runtime = cache.resolveSibling("runtime")
        val runtimeBytes = if (Files.isDirectory(runtime)) {
            Files.walk(runtime).use { files -> files.mapToLong { bytes(it) }.sum() }
        } else 0L
        val analysis = tracks.databaseName
        return StorageInfo(
            tracks = count,
            database = bytes(cache.resolve(analysis)),
            journal = journals(analysis) + journals("legacy.sqlite3"),
            history = bytes(cache.resolve("legacy.sqlite3")) + tracks.looseSize(),
            hostIndex = bytes(cache.resolve("host-symbols.gz")),
            runtime = runtimeBytes
        )
    }

    suspend fun preview(
        a: String,
        b: String,
        plan: Plan,
        window: TransitionWindow,
        gains: PreviewGains,
        position: () -> Double? = { null }
    ) = runInterruptible(Dispatchers.IO) {
        val key = PreviewKey(tracks.source(a), tracks.source(b), plan, window, gains)
        val thread = Thread.currentThread()
        val (ticket, hitBytes) = synchronized(this) {
            check(!closed) { "插件已停用" }
            previewThread?.interrupt()
            previewThread = thread
            ++audition to cachedWav?.takeIf { cachedKey == key }
        }

        val wav = try {
            hitBytes ?: run {
                val second = tracks.profile(b, coverage = BeatCoverage.Intro)
                DspPreview.render(a, b, second.duration, plan, window, gains)
            }
        } finally {
            synchronized(this) {
                if (previewThread === thread) previewThread = null
            }
        }
        if (Thread.interrupted()) throw InterruptedException()
        check(tracks.source(a) == key.a && tracks.source(b) == key.b) { "试听期间音频文件已改变" }
        listen(wav, key, ticket, position)
    }

    fun stop() {
        synchronized(this) {
            closed = true
            cachedWav = null
            cachedKey = null
            stopPreview()
        }
        tracks.close()
        // Close native beat workers off the caller thread so deactivation never stalls the UI.
        Thread({ beatModels.values.forEach { runCatching { it.close() } } }, "AutoMix-BeatWorker-Close").apply {
            isDaemon = true
            start()
        }
    }
}
