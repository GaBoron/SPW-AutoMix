package automix

import com.sun.jna.NativeLibrary
import com.sun.jna.WString
import com.sun.jna.ptr.FloatByReference
import java.nio.file.Path
import kotlin.math.abs

/** Exercise isolated decode-only FileTempoStream equivalents on the same BASS device as DspPcm. */
internal fun checkLiveTempo(path: Path, tempo: MixTempo) {
    val resources = Path.of(System.getProperty("compose.application.resources.dir"))
    val bass = NativeLibrary.getInstance(resources.resolve("bass.dll").toRealPath().toString())
    val fx = NativeLibrary.getInstance(resources.resolve("bass_fx.dll").toRealPath().toString())
    val get = bass.getFunction("BASS_ChannelGetAttribute")
    val set = bass.getFunction("BASS_ChannelSetAttribute")
    val free = bass.getFunction("BASS_StreamFree")
    val attr = 0x10000
    val base = 12.5f

    fun change(channel: Int, percent: Float) {
        check(set.invokeInt(arrayOf<Any>(channel, attr, percent)) != 0)
    }

    fun percent(channel: Int): Float {
        val result = FloatByReference()
        check(get.invokeInt(arrayOf(channel, attr, result)) != 0)
        return result.value
    }

    fun withDeck(test: (Int) -> Unit) {
        val source = bass.getFunction("BASS_StreamCreateFile").invokeInt(
            arrayOf(0, WString(path.toRealPath().toString()), 0L, 0L, Int.MIN_VALUE or 0x200100)
        )
        check(source != 0)
        try {
            val stream = fx.getFunction("BASS_FX_TempoCreate").invokeInt(arrayOf(source, 0x200000))
            check(stream != 0)
            try {
                change(stream, base)
                test(stream)
            } finally {
                free.invokeInt(arrayOf(stream))
            }
        } finally {
            free.invokeInt(arrayOf(source))
        }
    }

    withDeck { a ->
        withDeck { b ->
            var active = false
            fun attach() = checkNotNull(HostLiveTempo.attach(a, b, tempo) { active })
            val live = attach()
            live.update(0.0)
            live.update(0.25)
            check(percent(a) == base && percent(b) == base)
            active = true
            live.update(0.05)
            check(percent(b) != base)
            live.update(0.5)
            check(percent(a) != base || percent(b) != base)
            check(abs(percent(a) - (112.5 * tempo.rateA(0.5) - 100)) < 1e-4)
            check(abs(percent(b) - (112.5 * tempo.rateB(0.5) - 100)) < 1e-4)
            live.close()
            live.update(0.75)
            check(percent(a) == base && percent(b) == base)
            attach().use {
                for (tick in 1..313) {
                    val progress = tick * 0.025 / tempo.duration
                    it.update(progress)
                    check(abs(percent(a) - (112.5 * tempo.rateA(progress) - 100)) < 1e-4)
                    check(abs(percent(b) - (112.5 * tempo.rateB(progress) - 100)) < 1e-4)
                }
                it.update(1.0)
                check(percent(a) == base && percent(b) == base)
            }
            attach().use {
                it.update(0.5)
                active = false
                it.update(0.6)
                check(percent(a) == base && percent(b) == base)
            }
            active = true
            attach().use {
                it.update(0.5)
                change(b, -8f)
                it.update(0.7)
                check(percent(a) == base && percent(b) == -8f)
            }
            check(percent(b) == -8f && HostLiveTempo.attach(a, b, tempo) { active } == null)
        }
    }
    println("PASS native tempo automation preserves user speed, cancellation and external control")
}
