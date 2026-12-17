package automix

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

private const val MORVANIUM = "com.xuncorp.spc.morvanium.automix.Morvanium"
private const val STRING = "Ljava/lang/String;"
private const val LIST = "Ljava/util/List;"
private const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
private const val OBJECT = "Ljava/lang/Object;"

private fun HostSymbols.dataField(type: HostType, label: String, descriptor: String) =
    field(type.dataField(label, descriptor))

private fun HostSymbols.enums(type: HostType, vararg required: String): Map<String, Any> {
    val values = checkNotNull(resolve(type).enumConstants) { "宿主类型不是枚举 · ${type.owner}" }
        .associateBy { (it as Enum<*>).name }
    check(required.all(values::containsKey)) { "宿主枚举缺少必要成员 · ${type.owner}" }
    return values
}

internal class HostMixTargets(symbols: HostSymbols) {
    private val analyzedType = symbols.named(MORVANIUM + "AnalyzedTrack")
    private val profileType = symbols.named(MORVANIUM + "TrackProfile")
    private val tempoType = symbols.named(MORVANIUM + "TempoProfile")
    private val arrangedType = symbols.named(MORVANIUM + "ArrangedTransitionPlan")
    private val planType = symbols.named(MORVANIUM + "TransitionPlan")
    private val modeType = symbols.named(MORVANIUM + "TransitionMode")
    private val sceneType = symbols.named(MORVANIUM + "TransitionScene")
    private val envelopeType = symbols.named(MORVANIUM + "ParameterEnvelope")
    private val eventType = symbols.named(MORVANIUM + "TransitionEvent")
    private val confidenceType = symbols.named(MORVANIUM + "Confidence")
    private val gainCurveType = symbols.named(MORVANIUM + "GainCurve")
    private val targetType = symbols.named(MORVANIUM + "ProcessingTarget")
    private val processingType = symbols.named(MORVANIUM + "ProcessingCapabilities")
    private val capabilitiesType = symbols.named(MORVANIUM + "HostCapabilities")
    private val relationshipType = symbols.named(MORVANIUM + "TrackRelationship")

    private val plannerType = symbols.named(MORVANIUM + "ArrangedTransitionPlanner")
    private val plannerSymbol = plannerType.method("过渡规划") {
        it.isPublic && !it.isStatic && it.symbol.arguments == listOf(analyzedType.descriptor, analyzedType.descriptor,
            capabilitiesType.descriptor, "J", processingType.descriptor, relationshipType.descriptor) &&
            it.symbol.returns == arrangedType.descriptor
    }.symbol

    // The scheduling coroutine itself may be relocated by the host's obfuscator.
    val schedule = symbols.methods.filter { method ->
        plannerSymbol in method.calls && method.calls.any {
            it.owner.startsWith("com/xuncorp/pisces/") && it.name == "onPeekNext" &&
                it.descriptor == "($CONTINUATION)$OBJECT"
        }
    }.uniqueHost("Pisces 的过渡规划调用点")
    val planner = symbols.method(plannerSymbol)

    val profile = symbols.dataField(analyzedType, "trackProfile", profileType.descriptor)
    val trackId = symbols.dataField(profileType, "trackId", STRING)
    val length = symbols.dataField(profileType, "durationMs", "J")
    private val entranceRegion = symbols.dataField(profileType, "entrance", symbols.named(MORVANIUM + "MixRegion").descriptor)
    private val regionRange = symbols.dataField(symbols.named(MORVANIUM + "MixRegion"), "range", symbols.named(MORVANIUM + "TimeRange").descriptor)
    private val rangeStart = symbols.dataField(symbols.named(MORVANIUM + "TimeRange"), "startMs", "J")
    val tempo = symbols.dataField(profileType, "tempo", tempoType.descriptor)
    val bpm = symbols.dataField(tempoType, "bpm", "D")
    private val beats = tempoType.dataField("beatTimesMs", LIST)
    private val offset = tempoType.dataField("downbeatOffset", "I")
    val downbeats = symbols.method(tempoType.method("小节重拍") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "()$LIST" && it.reads.containsAll(listOf(beats, offset))
    }.symbol)
    val beatTimes = symbols.field(beats)
    private val consecutiveAlbum = symbols.dataField(relationshipType, "consecutiveAlbumTracks", "Z")
    private val gaplessPreferred = symbols.dataField(relationshipType, "gaplessPreferred", "Z")
    private val liveRecording = symbols.dataField(relationshipType, "liveOrContinuousRecording", "Z")

    fun preservesGapless(relationship: Any?): Boolean = relationship != null && (
        consecutiveAlbum.getBoolean(relationship) ||
            gaplessPreferred.getBoolean(relationship) ||
            liveRecording.getBoolean(relationship)
        )

    fun entranceStartMs(trackProfile: Any): Long? =
        runCatching { entranceRegion.get(trackProfile)?.let(regionRange::get)?.let(rangeStart::getLong) }.getOrNull()
    val mode = symbols.dataField(planType, "mode", modeType.descriptor)
    val confidence = symbols.dataField(planType, "confidence", confidenceType.descriptor)
    val cueA = symbols.dataField(planType, "outgoingCueMs", "J")
    val cueB = symbols.dataField(planType, "incomingCueMs", "J")
    val duration = symbols.dataField(planType, "durationMs", "J")
    val speedA = symbols.dataField(planType, "outgoingPlaybackRate", "D")
    val speedB = symbols.dataField(planType, "incomingPlaybackRate", "D")
    private val pitchPreserving = runCatching {
        symbols.dataField(capabilitiesType, "pitchPreservingTimeStretch", "Z")
    }.getOrNull()

    fun supportsTempo(capabilities: Any?) =
        capabilities != null && pitchPreserving?.getBoolean(capabilities) == true
    val active = symbols.method(planType.method("过渡启用状态") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "()Z"
    }.symbol)
    val spectral = symbols.method(processingType.method("处理能力判定") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "(${STRING})Z" &&
            it.calls.any { call -> call.owner == "java/util/Set" && call.name == "contains" }
    }.symbol)

    val transition = symbols.constructor(planType, modeType.descriptor, confidenceType.descriptor,
        "J", "J", "J", "D", "D", gainCurveType.descriptor, LIST)
    val gainCurve = symbols.constructor(gainCurveType, LIST)
    val gainPoint = symbols.constructor(symbols.named(MORVANIUM + "GainPoint"), "D", "D", "D")
    val paramPoint = symbols.constructor(symbols.named(MORVANIUM + "ParameterPoint"), "D", "D")
    val envelope = symbols.constructor(envelopeType, targetType.descriptor, STRING, LIST)

    private fun arrangedField(symbols: HostSymbols, role: String, descriptor: String, generic: HostType? = null) =
        symbols.field(arrangedType.field(role) { field, signature ->
            field.descriptor == descriptor && (generic == null || signature == "Ljava/util/List<${generic.descriptor}>;")
        })

    val arrangedPlanField = arrangedField(symbols, "内置过渡计划", planType.descriptor)
    val arrangedSceneField = arrangedField(symbols, "过渡场景", sceneType.descriptor)
    val arrangedStrategyField = arrangedField(symbols, "过渡标识", STRING)
    val arrangedCurvesField = arrangedField(symbols, "过渡包络", LIST, envelopeType)
    val arrangedEventsField = arrangedField(symbols, "过渡事件", LIST, eventType)
    val targets = symbols.enums(targetType, "OUTGOING", "INCOMING").let {
        listOf(it.getValue("OUTGOING"), it.getValue("INCOMING"))
    }
    val modes = symbols.enums(modeType, "GAPLESS", "ENERGY_CROSSFADE", "BEAT_ALIGNED", "BEAT_MATCHED")
    val scenes = symbols.enums(sceneType, "TRANSPARENT_BLEND", "SPECTRAL_HANDOFF", "ECHO_RELEASE")
}

internal class HostQueueTargets(symbols: HostSymbols) {
    private val controller = symbols.named(PLAYBACK_CONTROLLER)
    private val controllerClass = symbols.resolve(controller)
    private val instance = controllerClass.getField("INSTANCE")
    private val observe = controllerClass.getMethod("getPlaybackQueueState").also {
        check(StateFlow::class.java.isAssignableFrom(it.returnType)) { "播放队列不再是 StateFlow" }
    }
    private val move = controllerClass.getMethod("moveMediaItem", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    private val state = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueueState")
    private val item = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueueItem")
    private val media = symbols.named("com.xuncorp.pisces.PiscesMediaItem")
    private val mode = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueue\$Mode")

    val queueMode = symbols.dataField(state, "mode", mode.descriptor)
    val normalQueue = symbols.dataField(state, "normalQueue", LIST)
    val normalIndex = symbols.dataField(state, "normalIndex", "I")
    val randomQueue = symbols.dataField(state, "randomQueue", LIST)
    val randomIndex = symbols.dataField(state, "randomIndex", "I")
    val queueItemId = symbols.dataField(item, "id", "I")
    val queueMedia = symbols.dataField(item, "data", OBJECT)
    private val mediaFields = media.constructorProperties("id", "title", "artist", "album", "albumArtist", "path")
    private fun mediaField(symbols: HostSymbols, name: String) = symbols.field(mediaFields.getValue(name)).also {
        check(it.type == String::class.java) { "播放项属性已变化 · $name" }
    }
    val mediaId = mediaField(symbols, "id")
    val mediaTitle = mediaField(symbols, "title")
    val mediaArtist = mediaField(symbols, "artist")
    val mediaPath = mediaField(symbols, "path")
    private val shuffledMove = runCatching { HostShuffledQueueMove(symbols, controller, queueItemId) }.getOrNull()
    val canMoveShuffled: Boolean get() = shuffledMove != null

    fun states(): StateFlow<*> = observe.invoke(instance.get(null)) as StateFlow<*>
    fun move(from: Int, to: Int) { move.invoke(instance.get(null), from, to) }
    fun order(state: Any, shuffled: Boolean = false): List<Int> =
        ((if (shuffled) randomQueue else normalQueue).get(state) as List<*>).map(queueItemId::getInt)
    fun index(state: Any, shuffled: Boolean): Int = (if (shuffled) randomIndex else normalIndex).getInt(state)
    suspend fun moveShuffled(state: Any, id: Int, before: Int?): Boolean =
        shuffledMove?.move(state, id, before) == true

    suspend fun reorderNative(initial: QueueOrder, target: List<Int>): QueueReorderOutcome? =
        shuffledMove?.reorder(initial, target)

    fun isShuffled(state: Any) = (queueMode.get(state) as Enum<*>).name == "Random"

    fun playbackIndex(state: Any, entry: QueueTrackEntry): Pair<Int, Boolean>? {
        val shuffled = isShuffled(state)
        val items = (if (shuffled) randomQueue else normalQueue).get(state) as List<*>
        val index = items.indexOfFirst { it != null && queueItemId.getInt(it) == entry.queueId }
        val media = items.getOrNull(index)?.let(queueMedia::get) ?: return null
        return index.takeIf { mediaId.get(media) == entry.sourceId && mediaPath.get(media) == entry.sourcePath }
            ?.let { it to shuffled }
    }
}

internal class HostShuffledQueueMove(symbols: HostSymbols, controller: HostType, private val itemId: java.lang.reflect.Field) {
    private val queue = symbols.named("com.xuncorp.spc.core.queue.PlaybackQueue")
    private val moveBefore = symbols.method(queue.method("随机队列按 ID 调序") { method ->
        method.isPublic && !method.isStatic &&
            method.symbol.descriptor == "($OBJECT${OBJECT}Lkotlin/jvm/functions/Function1;$CONTINUATION)$OBJECT" &&
            method.calls.any { it.owner == "kotlinx/coroutines/sync/Mutex" && it.name == "lock" } &&
            method.calls.any { it.owner == queue.owner && it.descriptor == "(IIZ)V" }
    }.symbol)
    private val queueStates = symbols.method(queue.method("随机队列原生状态") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "()Lkotlinx/coroutines/flow/StateFlow;"
    }.symbol)
    private val serviceType = symbols.named("com.xuncorp.voxzen.service.PlaybackService")
    private val service = symbols.field(controller.field("播放服务") { field, _ -> field.descriptor == serviceType.descriptor })
    private val playbackQueue = symbols.field(serviceType.field("原生播放队列") { field, _ -> field.descriptor == queue.descriptor })
    private val queueMutex = symbols.field(serviceType.field("播放队列操作锁") { field, _ ->
        field.name == "playbackQueueMutex" && field.descriptor == "Lkotlinx/coroutines/sync/Mutex;"
    })
    private val remoteCompanion = Class.forName("com.xuncorp.voxzen.service.realtime.DesktopLivePlayback", false,
        moveBefore.declaringClass.classLoader).getField("Companion")
    private val remoteSession = remoteCompanion.type.getMethod("getCurrent")

    private val batch = runCatching { HostQueueBatch(symbols, queue, itemId, queueStates) }.getOrNull()

    private fun isLocalPlayback() = remoteSession.invoke(remoteCompanion.get(null)) == null

    suspend fun move(state: Any, id: Int, before: Int?): Boolean =
        withServiceQueue { nativeQueue -> moveBefore(nativeQueue, state, id, before, ::isLocalPlayback) } == true

    suspend fun reorder(initial: QueueOrder, target: List<Int>): QueueReorderOutcome? =
        withServiceQueue { nativeQueue -> batch?.reorder(nativeQueue, initial, target, ::isLocalPlayback) }

    private suspend fun <T> withServiceQueue(action: suspend (Any) -> T): T? {
        val playbackService = service.get(null) ?: return null
        val nativeQueue = playbackQueue.get(playbackService) ?: return null
        val mutex = queueMutex.get(playbackService) as Mutex
        mutex.lock()
        try {
            if (service.get(null) !== playbackService || playbackQueue.get(playbackService) !== nativeQueue) return null
            return action(nativeQueue)
        } finally {
            mutex.unlock()
        }
    }

    suspend fun moveBefore(nativeQueue: Any, state: Any, id: Int, before: Int?, localPlayback: () -> Boolean): Boolean {
        val states = queueStates.invoke(nativeQueue) as StateFlow<*>
        var matches: Boolean? = null
        // The native method evaluates the key function under its queue mutex.
        val keyOf: (Any) -> Int? = { item ->
            val valid = matches ?: (states.value === state && localPlayback()).also { matches = it }
            if (valid) itemId.getInt(item) else null
        }
        return suspendCoroutineUninterceptedOrReturn { continuation: Continuation<Boolean> ->
            try {
                moveBefore.invoke(nativeQueue, id, before, keyOf, continuation)
            } catch (failure: java.lang.reflect.InvocationTargetException) {
                throw failure.targetException
            }
        }
    }
}

internal class HostTrackPlayback(symbols: HostSymbols) {
    private val controller = symbols.resolve(symbols.named(PLAYBACK_CONTROLLER))
    private val instance = controller.getField("INSTANCE")
    private val playAt = controller.getMethod("playMusicAt", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
    private val setQueue = controller.getMethod("setPlaybackQueue", List::class.java, Int::class.javaPrimitiveType)
    private val prepare = controller.getMethod("prepare")
    private val play = controller.getMethod("play")
    private val mediaType = symbols.named("com.xuncorp.pisces.PiscesMediaItem")
    private val media = symbols.constructor(mediaType, STRING, STRING, STRING, STRING, STRING, STRING)
    private val addToPlayNext = controller.methods.firstOrNull {
        it.name == "addToPlayNext" && it.parameterCount == 2 && it.parameterTypes[1].isArray
    }
    private val afterCurrent = addToPlayNext?.parameterTypes?.get(0)?.enumConstants
        ?.firstOrNull { (it as? Enum<*>)?.name == "AfterCurrent" }
    val queueNotifications = runCatching { HostQueueNotifications(symbols, checkNotNull(addToPlayNext)) }.getOrNull()
    val canQueueNext: Boolean get() = addToPlayNext != null && afterCurrent != null

    init {
        mediaType.constructorProperties("id", "title", "artist", "album", "albumArtist", "path")
    }

    fun playQueueIndex(index: Int, shuffled: Boolean) {
        playAt.invoke(instance.get(null), index, shuffled)
    }

    fun playPlaylist(tracks: List<MediaItem>, index: Int) {
        require(index in tracks.indices)
        val items = tracks.map { media.newInstance(it.id, it.title, it.artist, it.album, it.albumArtist, it.path) }
        val player = instance.get(null)
        // Match the native playlist action: queue replacement, preparation, then playback.
        setQueue.invoke(player, items, index)
        prepare.invoke(player)
        play.invoke(player)
    }

    fun addNext(tracks: List<MediaItem>) {
        if (tracks.isEmpty()) return
        val method = checkNotNull(addToPlayNext) { "宿主不支持添加到下一首" }
        val position = checkNotNull(afterCurrent) { "宿主不支持添加到下一首" }
        val items = tracks.map { media.newInstance(it.id, it.title, it.artist, it.album, it.albumArtist, it.path) }
        val array = java.lang.reflect.Array.newInstance(method.parameterTypes[1].componentType, items.size)
        items.forEachIndexed { idx, item -> java.lang.reflect.Array.set(array, idx, item) }
        val tracked = queueNotifications?.track(items.first())
        try {
            method.invoke(instance.get(null), position, array)
        } catch (failure: Throwable) {
            tracked?.close()
            throw failure
        }
    }
}

internal class HostPlaylistTargets(symbols: HostSymbols) {
    private val repo = symbols.named("com.xuncorp.voxzen.data.repo.PlaylistRepo")
    private val sort = symbols.named("com.xuncorp.voxzen.ui.screen.track.TrackSort")
    private val update = symbols.named("com.xuncorp.voxzen.data.update.PlaylistTrackOrderUpdate")
    val orderUpdate = symbols.constructor(update, STRING, STRING, "I")
    val customSort = symbols.enums(sort, "Custom").getValue("Custom")
    // Some hosts narrow suspend methods to a generated continuation that external callers cannot supply.
    private val save = repo.method("可调用的歌单排序接口") {
        it.isPublic && it.symbol.descriptor == "($LIST$CONTINUATION)$OBJECT" &&
            it.signature?.startsWith("(Ljava/util/List<${update.descriptor}>;") == true
    }
    val saveOrders = symbols.method(save.symbol)
    val setSort = symbols.method(repo.method("设置歌单排序模式") {
        it.isPublic && it.isStatic == save.isStatic && it.symbol.descriptor == "($STRING${sort.descriptor}$CONTINUATION)$OBJECT"
    }.symbol)
    val setDescending = symbols.method(repo.method("设置歌单排序方向") {
        it.isPublic && it.isStatic == save.isStatic && it.symbol.descriptor == "(${STRING}Z$CONTINUATION)$OBJECT"
    }.symbol)

    private val repositoryGetter = if (save.isStatic) null else {
        val companion = symbols.named("com.xuncorp.voxzen.data.repo.PlaylistRepo\$Companion")
        val getter = companion.method("歌单仓库实例") {
            it.isPublic && it.symbol.descriptor == "()${repo.descriptor}"
        }
        val field = if (getter.isStatic) null else symbols.field(repo.field("歌单仓库 Companion") { key, _ ->
            key.descriptor == companion.descriptor
        })
        symbols.method(getter.symbol) to field
    }

    fun repository(): Any? = repositoryGetter?.let { (getter, field) -> getter.invoke(field?.get(null)) }
}

internal class HostRescheduleTargets(symbols: HostSymbols, schedule: HostMethod?) {
    private val controller = symbols.named(PLAYBACK_CONTROLLER)
    private val player = symbols.named("com.xuncorp.pisces.PiscesPlayer")
    private val bassPlayer = symbols.named("com.xuncorp.pisces.BassPiscesPlayer")
    private val bassPlayerClass = symbols.resolve(bassPlayer)
    private val activeType = symbols.named("com.xuncorp.pisces.automix.ActiveAutomix")
    private val preparedType = symbols.named("com.xuncorp.pisces.automix.PreparedAutomix")
    private val mediaType = symbols.named("com.xuncorp.pisces.PiscesMediaItem")
    private val toggle = controller.method("切换智能过渡") {
        it.symbol.name == "changeAutoMixEnabled" && it.symbol.descriptor == "(Z)V"
    }
    val toggleMethod = symbols.method(toggle.symbol)
    private val controllerInstance = symbols.resolve(controller).getField("INSTANCE")
    private val service = symbols.field(toggle.reads.filter { it.owner == controller.owner }.uniqueHost("播放服务"))
    private val getPlayer = service.type.getMethod("getPlayer").also {
        check(it.returnType.descriptorString() == player.descriptor) { "播放服务的播放器类型已变化" }
    }
    private val enabled = symbols.method(player.method("智能过渡开关状态") { getter ->
        getter.isPublic && !getter.isStatic && getter.symbol.descriptor == "()Z" && getter.reads.singleOrNull()?.let { field ->
            field.owner == player.owner && field.descriptor == "Z" && player.methods.any {
                it.symbol.descriptor == "(Z)V" && it.writes == listOf(field) && it.calls.isEmpty()
            }
        } == true && "automixEnabled" in player.original
    }.symbol)
    private val currentMedia = symbols.method(player.method("当前播放项") {
        it.isPublic && !it.isStatic && it.symbol.descriptor == "()${mediaType.descriptor}" && it.calls.isEmpty() &&
            it.reads.singleOrNull()?.descriptor == mediaType.descriptor
    }.symbol)
    private val mediaId = symbols.field(mediaType.constructorProperties("id", "title", "artist", "album", "albumArtist", "path").getValue("id"))
    private val automixState = if (bassPlayer.fields.keys.any { it.descriptor == activeType.descriptor }) bassPlayer
        else symbols.named("com.xuncorp.pisces.automix.AutomixController")
    private val automixController = if (automixState == bassPlayer) null else symbols.field(
        bassPlayer.field("智能过渡控制器") { field, _ -> field.descriptor == automixState.descriptor }
    )
    private val activeSymbol = automixState.field("活动过渡状态") { field, _ -> field.descriptor == activeType.descriptor }
    private val preparedSymbol = automixState.field("预备过渡状态") { field, _ -> field.descriptor == preparedType.descriptor }
    private val activeAutomix = symbols.field(activeSymbol)
    private val preparedAutomix = symbols.field(preparedSymbol)
    private val preparedOutgoing = symbols.field(preparedType.fields.keys.filter { it.descriptor == mediaType.descriptor }
        .also { check(it.size == 2) { "预备过渡曲目字段已变化" } }[0])
    private val preparedIncoming = symbols.field(preparedType.fields.keys.filter { it.descriptor == mediaType.descriptor }[1])
    private val nativeStart = if ("nativeStartState" in preparedType.original) {
        val atomicInteger = "java/util/concurrent/atomic/AtomicInteger"
        val state = preparedType.methods.filter { method ->
            method.symbol.descriptor == "()Z" &&
                method.calls.any { it.owner == atomicInteger && it.name == "compareAndSet" }
        }.flatMap { method ->
            method.reads.filter { it.owner == preparedType.owner && it.descriptor == "L$atomicInteger;" }
        }.distinct().uniqueHost("预备过渡原生启动状态")
        symbols.field(state)
    } else null
    private val preparedFlags = if (nativeStart == null) {
        preparedType.fields.keys.filter { it.descriptor == "Ljava/util/concurrent/atomic/AtomicBoolean;" }
            .also { check(it.size >= 2) { "预备过渡提交状态字段已变化" } }.take(2).map(symbols::field)
    } else emptyList()
    private val enqueueOutput = runCatching {
        val descriptor = "(Lkotlin/jvm/functions/Function1;)V"
        fun acceptsOperation(method: HostMethod) =
            !method.isStatic && method.symbol.descriptor == descriptor &&
                method.signature?.contains("Lkotlin/coroutines/Continuation<-Lkotlin/Unit;>") == true
        val output = bassPlayer.methods.filter { method ->
            method.isPublic && acceptsOperation(method) &&
                method.calls.any { it.owner == player.owner && it.descriptor == descriptor }
        }.singleOrNull() ?: player.method("Pisces 播放操作队列", ::acceptsOperation)
        symbols.method(output.symbol)
    }
    private val replanning = runCatching {
        val jobDescriptor = "Lkotlinx/coroutines/Job;"
        val invalidate = automixState.method("失效预备过渡") { method ->
            !method.isStatic && method.symbol.arguments in listOf(emptyList(), listOf("Z")) &&
                method.symbol.returns in listOf(preparedType.descriptor, "V") &&
                method.writes.any { it == preparedSymbol } &&
                method.writes.any { it.owner == automixState.owner && it.descriptor == jobDescriptor }
        }
        val prepareAgain = automixState.method("重调度预备过渡") { method ->
            !method.isStatic && method.symbol.descriptor == "()V" &&
                method.reads.containsAll(listOf(preparedSymbol, activeSymbol)) &&
                method.writes.any { it.owner == automixState.owner && it.descriptor == jobDescriptor } &&
                method.calls.any { it.name.startsWith("launch") && it.returns == jobDescriptor }
        }
        val await = automixState.methods.singleOrNull { method ->
            !method.isStatic && method.symbol.arguments.size == 2 && method.symbol.arguments[0] == "Z" &&
                method.symbol.arguments[1] in listOf(CONTINUATION, "Lkotlin/coroutines/jvm/internal/ContinuationImpl;") &&
                method.symbol.returns == OBJECT && invalidate.symbol in method.calls
        }
        Triple(symbols.method(invalidate.symbol), await?.let { symbols.method(it.symbol) }, symbols.method(prepareAgain.symbol))
    }
    private val positionMethod = runCatching {
        val posCall = checkNotNull(schedule).calls.filter {
            it.owner == player.owner && it.descriptor == "()J"
        }.distinct().uniqueHost("实时播放位置")
        symbols.method(posCall)
    }.getOrNull()

    private fun currentPlayer(): Any? = service.get(controllerInstance.get(null))?.let { getPlayer.invoke(it) }

    fun automixEnabled(): Boolean? = currentPlayer()?.let { enabled.invoke(it) as Boolean }

    fun currentPositionMs(): Pair<String, Long>? {
        val actualPlayer = currentPlayer() ?: return null
        val media = currentMedia.invoke(actualPlayer) ?: return null
        val id = mediaId.get(media) as? String ?: return null
        val pos = (positionMethod?.invoke(actualPlayer) as? Long)?.takeIf { it >= 0L } ?: return null
        return id to pos
    }

    fun canRefresh(): Boolean = enqueueOutput.isSuccess && replanning.isSuccess

    fun refresh(affectedKey: String? = null, expectedSession: Any? = null): Boolean {
        val actualPlayer = currentPlayer() ?: return false
        if (!bassPlayerClass.isInstance(actualPlayer) || enabled.invoke(actualPlayer) != true) return false
        val enqueue = enqueueOutput.getOrNull() ?: return false
        val (invalidate, await, scheduleAgain) = replanning.getOrNull() ?: return false
        val operation: suspend () -> Unit = operation@{
            if (currentPlayer() !== actualPlayer || enabled.invoke(actualPlayer) != true) return@operation
            val state = if (automixController == null) actualPlayer else automixController.get(actualPlayer) ?: return@operation
            if (!canInvalidate(actualPlayer, state, affectedKey, expectedSession)) return@operation
            if (await != null) {
                suspendCoroutineUninterceptedOrReturn { continuation: Continuation<Unit> ->
                    try {
                        await.invoke(state, false, continuation)
                    } catch (failure: java.lang.reflect.InvocationTargetException) {
                        throw failure.targetException
                    }
                }
            } else if (invalidate.parameterCount == 0) {
                invalidate.invoke(state)
            } else {
                invalidate.invoke(state, false)
            }
            if (currentPlayer() === actualPlayer && enabled.invoke(actualPlayer) == true) scheduleAgain.invoke(state)
        }
        enqueue.invoke(actualPlayer, operation)
        return true
    }

    private fun canInvalidate(actualPlayer: Any, state: Any, affectedKey: String?, expectedSession: Any?): Boolean {
        // This runs on Pisces's output queue, alongside its own transition state updates.
        if (activeAutomix.get(state) != null) return false
        val prepared = preparedAutomix.get(state)
        if (expectedSession != null && prepared !== expectedSession) return false
        if (prepared != null) {
            val started = if (nativeStart != null) (nativeStart.get(prepared) as AtomicInteger).get() != 0
                else preparedFlags.any { (it.get(prepared) as AtomicBoolean).get() }
            if (started) return false
            if (affectedKey != null) {
                val outgoing = (preparedOutgoing.get(prepared)?.let(mediaId::get) as? String).orEmpty()
                val incoming = (preparedIncoming.get(prepared)?.let(mediaId::get) as? String).orEmpty()
                if (outgoing.isNotEmpty() && incoming.isNotEmpty() && pairKey(outgoing, incoming) != affectedKey) return false
            }
        } else if (affectedKey != null) {
            val current = (currentMedia.invoke(actualPlayer)?.let(mediaId::get) as? String).orEmpty()
            if (current.isNotEmpty() && !affectedKey.startsWith("${current.length}:$current")) return false
        }
        return true
    }
}
