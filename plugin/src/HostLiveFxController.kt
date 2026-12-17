package automix

import com.sun.jna.Memory
import java.lang.ref.WeakReference

internal data class LiveTransitionSpec @JvmOverloads constructor(
    val window: TransitionWindow,
    val threeBand: Boolean,
    val reverb: TransitionEffect?,
    val tempo: MixTempo? = null,
    val tempoKey: String? = null
) {
    init { require((tempo == null) == (tempoKey == null)) }
    val active: Boolean get() = threeBand || reverb != null || tempo != null
}

/**
 * Runs three-band EQ, Freeverb and tempo automation on SPW's Morvanium clock.
 * FX handles and tempo changes belong to a single host transition.
 */
internal class HostLiveFxController(
    private val targets: HostLiveSessionTargets,
    private val retryOriginalSpeed: (String, Any) -> Unit,
    private val onFailure: (String) -> Unit
) {
    private class PendingEntry(val planRef: WeakReference<Any>, val spec: LiveTransitionSpec)

    private class ActiveSession(
        val bridge: Any,
        val spec: LiveTransitionSpec,
        val outgoingChannel: Int,
        val incomingChannel: Int,
        val outMidFx: Int,
        val outHighFx: Int,
        val inMidFx: Int,
        val inHighFx: Int,
        val reverbFx: Int,
        val tempo: HostLiveTempo?
    ) {
        // Reused per-session native parameter buffers avoid allocation during 25 ms automation ticks.
        val bqfBuffer = Memory(HostBassLiveFilter.BQF_SIZE)
        val reverbBuffer = Memory(HostBassLiveFilter.FREEVERB_SIZE)
        var detached = false
    }

    private val stateLock = Any()
    private var closed = false
    private val pending = ArrayDeque<PendingEntry>()
    private val active = HashMap<Any, ActiveSession>()
    private var failedPair: String? = null

    // Repeated planning of the same pair (including saved transitions) must
    // stay on the dry clock until playback moves on to another pair.
    fun permitsTempo(key: String): Boolean = synchronized(stateLock) {
        if (failedPair != key) failedPair = null
        !closed && targets.supportsTempo && failedPair == null
    }

    fun register(planObj: Any, spec: LiveTransitionSpec) {
        if (!spec.active) return
        synchronized(stateLock) {
            if (closed) return
            pending.removeAll { it.planRef.get() == null || it.planRef.get() === planObj }
            pending.addLast(PendingEntry(WeakReference(planObj), spec))
            while (pending.size > 16) pending.removeFirst()
        }
    }

    private fun consumeSpec(planObj: Any?): LiveTransitionSpec? {
        if (planObj == null) return null
        synchronized(stateLock) {
            if (closed) return null
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val referent = entry.planRef.get()
                if (referent == null) {
                    iterator.remove()
                } else if (referent === planObj) {
                    iterator.remove()
                    return entry.spec
                }
            }
            return null
        }
    }

    fun onInstallEffects(engine: Any?, session: Any?, installed: Boolean) {
        if (session == null) return
        val planObj = runCatching { targets.sessionPlan.invoke(session) }.getOrNull() ?: return
        installPending(planObj, session) { spec ->
            installed && engine != null && install(engine, session, spec)
        }
    }

    fun installPending(planObj: Any, session: Any, install: (LiveTransitionSpec) -> Boolean) {
        val spec = consumeSpec(planObj) ?: return
        val result = runCatching { install(spec) }
        if (result.getOrDefault(false)) return
        result.exceptionOrNull()?.let { failure ->
            if (spec.threeBand || spec.reverb != null) onFailure(failure.message ?: failure.javaClass.simpleName)
        }
        val key = spec.tempoKey ?: return
        synchronized(stateLock) {
            if (closed || failedPair == key) return
            failedPair = key
        }
        // Pisces already sought B and scheduled the mapped duration. Changing
        // just the plan object here would leave that preparation intact.
        retryOriginalSpeed(key, session)
    }

    private fun install(engine: Any, session: Any, spec: LiveTransitionSpec): Boolean {
        val stateKey = targets.sessionProcessingState.invoke(session) ?: return false
        // Clean up any stale state for the same processing state before attaching new FX handles.
        val stale = synchronized(stateLock) {
            if (closed) return false
            active.remove(stateKey)
        }
        stale?.let(::detach)
        val bridge = targets.bassBridgeField.get(engine) ?: return false
        val outStream = targets.sessionOutgoingStream.invoke(session) ?: return false
        val inStream = targets.sessionIncomingStream.invoke(session) ?: return false
        val outChannel = (targets.channelHandle.invoke(outStream) as? Number)?.toInt() ?: 0
        val inChannel = (targets.channelHandle.invoke(inStream) as? Number)?.toInt() ?: 0
        if (outChannel == 0 || inChannel == 0) return false

        val clock = spec.tempo?.let { tempo ->
            val isActive = targets.tempoActive(session) ?: return false
            HostLiveTempo.attach(outChannel, inChannel, tempo, isActive) ?: return false
        }
        var outMidFx = 0
        var outHighFx = 0
        var inMidFx = 0
        var inHighFx = 0
        var reverbFx = 0
        val state: ActiveSession
        try {
            if (spec.threeBand) {
                outMidFx = createFx(bridge, outChannel, HostBassLiveFilter.FX_TYPE_BQF)
                outHighFx = createFx(bridge, outChannel, HostBassLiveFilter.FX_TYPE_BQF)
                inMidFx = createFx(bridge, inChannel, HostBassLiveFilter.FX_TYPE_BQF)
                inHighFx = createFx(bridge, inChannel, HostBassLiveFilter.FX_TYPE_BQF)
                check(outMidFx != 0 && outHighFx != 0 && inMidFx != 0 && inHighFx != 0) { "无法挂载三频段 BQF 效果器" }
            }
            if (spec.reverb != null) {
                reverbFx = createFx(bridge, outChannel, HostBassLiveFilter.FX_TYPE_FREEVERB)
                check(reverbFx != 0) { "无法挂载 Freeverb 混响效果器" }
            }
            state = ActiveSession(
                bridge = bridge,
                spec = spec,
                outgoingChannel = outChannel,
                incomingChannel = inChannel,
                outMidFx = outMidFx,
                outHighFx = outHighFx,
                inMidFx = inMidFx,
                inHighFx = inHighFx,
                reverbFx = reverbFx,
                tempo = clock
            )
            // Apply initial parameters before publishing; roll back all created FX if any write fails.
            applyAtProgress(state, 0.0)
        } catch (failure: Throwable) {
            clock?.close()
            removeFxQuietly(bridge, outChannel, outMidFx)
            removeFxQuietly(bridge, outChannel, outHighFx)
            removeFxQuietly(bridge, inChannel, inMidFx)
            removeFxQuietly(bridge, inChannel, inHighFx)
            removeFxQuietly(bridge, outChannel, reverbFx)
            throw failure
        }
        val removed = synchronized(stateLock) {
            if (closed) state else active.put(stateKey, state)
        }
        removed?.let(::detach)
        return removed !== state
    }

    fun onUpdateEffects(session: Any?, progress: Double) {
        if (session == null || !progress.isFinite()) return
        val stateKey = runCatching { targets.sessionProcessingState.invoke(session) }.getOrNull() ?: return
        val state = synchronized(stateLock) {
            if (closed) return
            active[stateKey]
        } ?: return
        runCatching { applyAtProgress(state, progress.coerceIn(0.0, 1.0)) }
            .onFailure {
                // Immediately detach extra FX so incoming mid/high attenuation cannot get stuck after a failure.
                val removed = synchronized(stateLock) {
                    if (active[stateKey] === state) active.remove(stateKey) else null
                }
                removed?.let(::detach)
                if (state.spec.threeBand || state.spec.reverb != null) onFailure(it.message ?: it.javaClass.simpleName)
            }
    }

    fun onCleanup(processingState: Any?) {
        if (processingState == null) return
        val removed = synchronized(stateLock) { active.remove(processingState) }
        removed?.let(::detach)
    }

    fun closeAll() {
        val remaining = synchronized(stateLock) {
            closed = true
            pending.clear()
            val sessions = active.values.toList()
            active.clear()
            sessions
        }
        for (session in remaining) {
            detach(session)
        }
    }

    private fun applyAtProgress(state: ActiveSession, progress: Double) {
        synchronized(state) {
            if (state.detached) return
            state.tempo?.update(progress)
            val window = state.spec.window
            val phase = window.phase(progress)
            if (state.spec.threeBand) {
                val outMidGain = EqBand.Mid.cutDb * THREE_BAND_MID_OUT.attenuationAt(phase)
                val outHighGain = EqBand.High.cutDb * THREE_BAND_HIGH_OUT.attenuationAt(phase)
                val inMidGain = EqBand.Mid.cutDb * THREE_BAND_MID_IN.attenuationAt(phase)
                val inHighGain = EqBand.High.cutDb * THREE_BAND_HIGH_IN.attenuationAt(phase)

                HostBassLiveFilter.writeThreeBandMid(state.bqfBuffer, outMidGain)
                setFxParameters(state.bridge, state.outMidFx, state.bqfBuffer)
                HostBassLiveFilter.writeThreeBandHigh(state.bqfBuffer, outHighGain)
                setFxParameters(state.bridge, state.outHighFx, state.bqfBuffer)

                HostBassLiveFilter.writeThreeBandMid(state.bqfBuffer, inMidGain)
                setFxParameters(state.bridge, state.inMidFx, state.bqfBuffer)
                HostBassLiveFilter.writeThreeBandHigh(state.bqfBuffer, inHighGain)
                setFxParameters(state.bridge, state.inHighFx, state.bqfBuffer)
            }
            val reverb = state.spec.reverb
            if (reverb != null && state.reverbFx != 0) {
                val rawWet = window.reverbWet(reverb, progress)
                // Taper Freeverb wet mix near progress=1.0 so unloading the outgoing stream never hard-cuts.
                val tailFade = if (reverb == TransitionEffect.ReverbEndCut) 1.0
                    else ((1.0 - progress) / 0.06).coerceIn(0.0, 1.0)
                HostBassLiveFilter.writeFreeverb(state.reverbBuffer, rawWet * tailFade, reverb)
                setFxParameters(state.bridge, state.reverbFx, state.reverbBuffer)
            }
        }
    }

    private fun detach(state: ActiveSession) {
        synchronized(state) {
            if (state.detached) return
            state.detached = true
            state.tempo?.close()
            removeFxQuietly(state.bridge, state.outgoingChannel, state.outMidFx)
            removeFxQuietly(state.bridge, state.outgoingChannel, state.outHighFx)
            removeFxQuietly(state.bridge, state.incomingChannel, state.inMidFx)
            removeFxQuietly(state.bridge, state.incomingChannel, state.inHighFx)
            removeFxQuietly(state.bridge, state.outgoingChannel, state.reverbFx)
        }
    }

    private fun createFx(bridge: Any, channel: Int, fxType: Int): Int {
        val result = targets.bassSetFx.invoke(bridge, channel, fxType, HostBassLiveFilter.FX_PRIORITY)
        return (result as? Number)?.toInt() ?: 0
    }

    private fun setFxParameters(bridge: Any, fxHandle: Int, buffer: Memory) {
        if (fxHandle == 0) return
        val result = targets.bassSetFxParameters.invoke(bridge, fxHandle, buffer)
        if (result?.javaClass?.name == "kotlin.Result\$Failure") {
            error("宿主 BASS_FX 参数写入失败 · $result")
        }
    }

    private fun removeFxQuietly(bridge: Any, channel: Int, fxHandle: Int) {
        if (channel == 0 || fxHandle == 0) return
        runCatching { targets.bassRemoveFx.invoke(bridge, channel, fxHandle) }
    }

    companion object {
        // Matches Plan.eqEnvelope for eq == "three-band" (EqBand.Mid and EqBand.High).
        private val THREE_BAND_MID_OUT = EqEnvelope(0.0, 1.0, 0.0, 1.0)
        private val THREE_BAND_MID_IN = EqEnvelope(0.0, 1.0, 1.0, 0.0)
        private val THREE_BAND_HIGH_OUT = EqEnvelope(0.08, 0.92, 0.0, 1.0)
        private val THREE_BAND_HIGH_IN = EqEnvelope(0.08, 0.92, 1.0, 0.0)
    }
}
