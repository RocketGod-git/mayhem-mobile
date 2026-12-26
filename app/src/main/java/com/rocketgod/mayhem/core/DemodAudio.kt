package com.rocketgod.mayhem.core

import com.rocketgod.mayhem.core.audio.AudioRateConverter

internal class DemodAudio(private val emit: (ShortArray, Int) -> Unit) {
    private val buf = ShortArray(8192); private var len = 0
    private val rsIn = FloatArray(4096); private var rsN = 0; private var rsOut = FloatArray(0)
    private var converter: AudioRateConverter? = null; private var converterRate = 0.0

    var open = true
    var gain = 1f
    var voice: VoiceDetector? = null
    var peak = 0

    fun plan(exact: Boolean, audioRate: Double) {
        if (exact) { converter = null; return }
        if (converter == null || converterRate != audioRate) { converter = AudioRateConverter(audioRate); converterRate = audioRate; rsN = 0 }
    }

    fun push(v: Float) {
        val c = converter
        if (c == null) { sample(v); return }
        rsIn[rsN++] = v
        if (rsN >= rsIn.size) convert(c)
    }

    fun flush() {
        converter?.let { if (rsN > 0) convert(it) }
        if (len > 0) { emit(buf, len); len = 0 }
    }

    fun reset() { len = 0; rsN = 0; converter = null }

    private fun convert(c: AudioRateConverter) {
        if (rsOut.size < c.maxOut(rsN)) rsOut = FloatArray(c.maxOut(rsN))
        val k = c.process(rsIn, rsN, rsOut); rsN = 0
        for (i in 0 until k) sample(rsOut[i])
    }

    // Both rate paths end here, so the squelch reads the raw level and the app gain is applied exactly once.
    private fun sample(v: Float) {
        val s = v.coerceIn(-32000f, 32000f).toInt()
        val a = if (s < 0) -s else s; if (a > peak) peak = a
        voice?.push(s / 32768f)
        buf[len++] = if (open) (s * gain).toInt().coerceIn(-32767, 32767).toShort() else 0
        if (len >= buf.size) { emit(buf, len); len = 0 }
    }
}
