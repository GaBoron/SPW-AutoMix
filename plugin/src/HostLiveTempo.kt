package automix

import com.sun.jna.NativeLibrary
import com.sun.jna.ptr.FloatByReference
import java.nio.file.Path
import kotlin.math.abs

/** Pitch-preserving automation of the two FileTempoStreams owned by one Pisces transition. */
internal class HostLiveTempo private constructor(
    private val outgoing: Deck,
    private val incoming: Deck,
    private val tempo: MixTempo,
    private val active: () -> Boolean
) : AutoCloseable {
    private var closed = false
    private var lastProgress = 0.0

    // Pisces installs effects while preparing the next stream, possibly minutes before playback.
    // Only positive mixer-clock ticks may change the tempo. The controller serializes ticks and cleanup.
    fun update(progress: Double) {
        if (closed || !progress.isFinite() || progress <= lastProgress) return
        if (!active()) {
            // A held start may receive a positive tick before either deck has
            // started. Do not consume progress or discard its pending map.
            if (lastProgress > 0.0) close()
            return
        }
        lastProgress = progress
        if (progress >= 1.0) return close()
        val applied = runCatching {
            outgoing.applyRate(tempo.rateA(progress)) && incoming.applyRate(tempo.rateB(progress))
        }.getOrDefault(false)
        if (!applied) close()
    }

    override fun close() {
        if (closed) return
        closed = true
        // A released stream or a failed native call must not prevent recovery of the other deck.
        runCatching { outgoing.restore() }
        runCatching { incoming.restore() }
    }

    private class Deck(private val channel: Int) {
        private val value = FloatByReference()
        private val readArgs = arrayOf<Any>(channel, TEMPO, value)
        private val writeArgs = arrayOf<Any>(channel, TEMPO, 0f)
        val base = checkNotNull(read())
        private var last = base

        private fun read(): Float? =
            if (Bass.getAttribute.invokeInt(readArgs) != 0) value.value else null

        private fun set(percent: Float): Boolean {
            writeArgs[2] = percent
            return Bass.setAttribute.invokeInt(writeArgs) != 0
        }

        fun applyRate(factor: Double): Boolean {
            if (factor !in 0.90..1.10 || read() != last) return false
            // The channel attribute is a percent offset, including the user's playback speed.
            val target = ((100.0 + base) * factor - 100.0).toFloat()
            if (target !in -95f..5000f) return false
            if (target != last && !set(target)) return false
            last = target
            return true
        }

        fun restore() {
            // If the host or a different session took over, leave its setting alone.
            if (last != base && read() == last) set(base)
        }
    }

    // Resolve both functions at preparation, outside the real-time mixer callback.
    private object Bass {
        private val resources = System.getProperty("compose.application.resources.dir")?.let(Path::of)
            ?: HostSymbols.source(HostLiveTempo::class.java.classLoader).resolveSibling("resources")
        private val library = NativeLibrary.getInstance(resources.resolve("bass.dll").toRealPath().toString())
        val getAttribute = library.getFunction("BASS_ChannelGetAttribute")
        val setAttribute = library.getFunction("BASS_ChannelSetAttribute")
    }

    companion object {
        private const val TEMPO = 0x10000 // BASS_ATTRIB_TEMPO

        fun attach(outgoing: Int, incoming: Int, tempo: MixTempo, active: () -> Boolean): HostLiveTempo? {
            if (outgoing == 0 || incoming == 0 || outgoing == incoming) return null
            return runCatching {
                val a = Deck(outgoing)
                val b = Deck(incoming)
                if (a.base !in -95f..5000f || b.base !in -95f..5000f || abs(a.base - b.base) > 0.001f) return null
                HostLiveTempo(a, b, tempo, active)
            }.getOrNull()
        }
    }
}
