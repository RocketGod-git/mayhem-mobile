package com.rocketgod.mayhem.core.liveeye

import com.rocketgod.mayhem.core.IqProcessor
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.r433.Baseband
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Live Eye, the DSP side: the tuned channel mixed down from wherever it sits in the span, brought down to about 250 kHz
 * by the same decimator the Analyzer's channels use, and fed to the eye as unrounded I/Q (the eye narrows it further to
 * the signal and makes its own envelope and discriminator).
 *
 * Out: an [EyeSnap] about 15 times a second, through [emit] (on the DSP thread).
 * Twin of web/src/dsp/liveeye/processor.ts and the Apple Sources/MayhemCore/LiveEye/LiveEyeProcessor.swift.
 *
 * [offset] is where the tuned channel sits from the radio's center, Hz, read every buffer. [center] is the radio's
 * center: a retune that moves the radio with the channel (the offset unchanged) also starts the eye over.
 */
class LiveEyeProcessor(
    private val emit: (EyeSnap) -> Unit,
    private val offset: () -> Int,
    private val center: () -> Long = { 0L },
) : IqProcessor {
    private var bb = Baseband()
    private var eye: LiveEye? = null
    private var rate = 0
    private var off = Int.MIN_VALUE
    private var lo = Long.MIN_VALUE
    private var mixed = ByteArray(0)
    // the mixer's phasor, carried across buffers
    private var cr = 1.0; private var ci = 0.0
    private var since = 0
    // the screen's asks, taken on the DSP thread at the next buffer (the engine is only ever touched there)
    @Volatile private var settings = EyeSettings()
    @Volatile private var clearAsked = false

    override fun reset(rate: Int) {
        this.rate = rate
        val decim = max(1, Math.round(rate.toDouble() / EYE_RATE).toInt())
        bb = Baseband(); bb.decim = decim; bb.keepIqF = true
        eye = LiveEye(rate.toDouble() / decim).also { it.set(settings) }
        cr = 1.0; ci = 0.0; off = offset(); lo = center(); since = 0
        clearAsked = false
    }

    /** The demodulation and symbol rate (each change starts the search again). */
    fun set(s: EyeSettings) { settings = s }
    /** Forget the traces and points drawn so far. */
    fun clear() { clearAsked = true }

    override fun onIq(iq: ByteArray, len: Int, rate: Int) {
        if (rate != this.rate || eye == null) reset(rate)
        val eye = this.eye!!
        eye.set(settings)
        if (clearAsked) { clearAsked = false; eye.clear() }
        // a retune moves another signal under the eye: start over
        val off = offset(); val lo = center()
        if (off != this.off || lo != this.lo) { this.off = off; this.lo = lo; cr = 1.0; ci = 0.0; eye.restart("retuned") }
        val n = len shr 1
        val src: ByteArray
        if (off == 0) src = iq
        else {
            if (mixed.size < 2 * n) mixed = ByteArray(2 * n)
            val out = mixed
            // the channel down to the center: multiply by e^(-j 2 pi off t), the phasor stepped by a rotation. The radio's
            // bytes are offset by 128 and go back to the Baseband the same way, each rounded to a whole step as the web's int8
            val w = -2 * Math.PI * off / rate; val dr = cos(w); val di = sin(w)
            var c = cr; var s = ci
            for (k in 0 until n) {
                val x = (iq[2 * k].toInt() and 0xff) - 128; val y = (iq[2 * k + 1].toInt() and 0xff) - 128
                val r = x * c - y * s; val q = x * s + y * c
                out[2 * k] = ((if (r > 127) 127 else if (r < -128) -128 else Math.round(r).toInt()) + 128).toByte()
                out[2 * k + 1] = ((if (q > 127) 127 else if (q < -128) -128 else Math.round(q).toInt()) + 128).toByte()
                val nr = c * dr - s * di; s = c * di + s * dr; c = nr
            }
            // held to unit length, so rounding never lets it grow or shrink over a long run
            val m = hypot(c, s).let { if (it != 0.0) it else 1.0 }
            cr = c / m; ci = s / m
            src = out
        }
        val got = bb.process(src, 2 * n)
        eye.push(bb.iqf, got)
        since += got
        if (since >= eye.rate / SHOW_HZ) {
            since = 0
            emit(eye.snapshot())
        }
    }

    private companion object {
        /** Frames a second to the screen. */
        const val SHOW_HZ = 15
    }
}

/** The trail lengths: the newest traces drawn. */
enum class EyeTrail(val traces: Int) { SHORT(48), LONG(256) }

/**
 * The Live Eye app: its processor on the radio, the newest frame for the screen, and the screen's choices (the
 * demodulation, the rate by hand, the trail, FREEZE), kept while the app runs as the web's LiveEyeUi keeps them.
 */
object LiveEyeApp {
    private val _frame = MutableStateFlow<EyeSnap?>(null)
    /** The newest frame; it stands still while frozen. */
    val frame: StateFlow<EyeSnap?> = _frame.asStateFlow()
    private val _settings = MutableStateFlow(EyeSettings())
    val settings: StateFlow<EyeSettings> = _settings.asStateFlow()
    private val _trail = MutableStateFlow(EyeTrail.LONG)
    val trail: StateFlow<EyeTrail> = _trail.asStateFlow()
    private val _frozen = MutableStateFlow(false)
    val frozen: StateFlow<Boolean> = _frozen.asStateFlow()

    val proc = LiveEyeProcessor({ s -> if (!_frozen.value) _frame.value = s }, { SdrEngine.offsetHz.value }, { SdrEngine.freqHz.value })

    fun setDemod(d: EyeDemod) = setSettings(_settings.value.copy(demod = d))
    /** Symbols a second by hand, 0 for AUTO. */
    fun setRate(r: Double) = setSettings(_settings.value.copy(symRate = r))
    private fun setSettings(s: EyeSettings) { _settings.value = s; proc.set(s) }
    fun setTrail(t: EyeTrail) { _trail.value = t }
    fun toggleFreeze() { _frozen.value = !_frozen.value }
    /** CLEAR: the traces and points go, on the screen now and in the engine at its next buffer. */
    fun clear() { proc.clear(); _frame.value = _frame.value?.cleared() }
}
