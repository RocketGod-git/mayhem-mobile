package com.rocketgod.mayhem.core.analyzer

import kotlin.math.ceil
import kotlin.math.min

/*
 * CONVERT: any recording the Analyzer opens, written whole in any other format, a block at a time (so a file of
 * any size streams through), with its rate and center carried into the new name and into the header or metadata.
 *
 * Targets:
 *  - a raw layout (cu8 cs8 cs16 cu16 cf32 cf64): the I/Q (sound: its analytic signal);
 *  - WAV: two-channel 16-bit WAV I/Q, with an `auxi` chunk holding the center;
 *  - SIGMF: a `.sigmf` archive (tar: the `.sigmf-meta`, then the `.sigmf-data` as cf32_le, or the source's own
 *    layout when it is one SigMF names), the source's annotations carried over;
 *  - AM / FM: the recording demodulated to sound, a one-channel 16-bit WAV at 48 kHz;
 *  - AUDIO: a sound recording's own samples as a one-channel 16-bit WAV at its rate.
 * Going down to 8 bits from anything wider, the samples are scaled so the recording's peak lands at full scale, so
 * a quiet recording is not crushed into a few steps; otherwise values are carried across as they are.
 *
 * Twin of web/src/dsp/analyzer/convert.ts and Convert.swift. The web keeps the blocks and saves them at the end; here
 * each block goes straight to the file the person picked.
 */

enum class Target(val id: String, val label: String, val fmt: IqFormat? = null) {
    CU8("cu8", ".CU8", IqFormat.CU8), CS8("cs8", ".CS8", IqFormat.CS8), CS16("cs16", ".CS16", IqFormat.CS16), CU16("cu16", ".CU16", IqFormat.CU16),
    CF32("cf32", ".CF32", IqFormat.CF32), CF64("cf64", ".CF64", IqFormat.CF64),
    WAV("wav", "WAV I/Q"), SIGMF("sigmf", "SIGMF"), AM("am", "AUDIO AM"), FM("fm", "AUDIO FM"), AUDIO("audio", "AUDIO WAV");
    companion object { fun of(id: String?): Target? = entries.firstOrNull { it.id == id } }
}
val TARGETS: List<Target> = Target.entries

/** Whether a target makes sense for a source: sound has no AM or FM to take, I/Q has no sound of its own. */
fun targetFits(t: Target, kind: SourceKind): Boolean = if (kind == SourceKind.AUDIO) t != Target.AM && t != Target.FM else t != Target.AUDIO

private val BASE_EXT = Regex("\\.(sigmf-meta|sigmf-data|sigmf|[a-z0-9]{1,11})$", RegexOption.IGNORE_CASE)

/** The output's name: the source's, with its rate and center, and the target's extension. */
fun targetName(src: Source, t: Target): String {
    val i = src.info; val base = BASE_EXT.replaceFirst(i.name, "")
    return when (t) {
        Target.AM, Target.FM -> nameWith("${base}_${t.id}", AUDIO_RATE, i.centerHz, "wav")
        Target.AUDIO -> nameWith("${base}_sound", i.rate, i.centerHz, "wav")
        Target.WAV -> nameWith("${base}_iq", i.rate, i.centerHz, "wav")
        Target.SIGMF -> nameWith(base, i.rate, i.centerHz, "sigmf")
        else -> nameWith(base, i.rate, i.centerHz, t.fmt!!.ext)
    }
}

/** Bits per value of a layout, for telling a step down to 8 bits. */
private fun bitsOf(f: IqFormat): Int = when (f) { IqFormat.CU8, IqFormat.CS8 -> 8; IqFormat.CS16, IqFormat.CU16 -> 16; IqFormat.CS24 -> 24; IqFormat.CS32, IqFormat.CF32 -> 32; IqFormat.CF64 -> 64 }

/**
 * Write `src` as `t`, handing each block of bytes to `out` in order. `progress` gets samples done; `stop` ends it
 * early (what was written so far is not a whole file). Returns the name to save as.
 */
fun convert(src: Source, t: Target, out: (ByteArray) -> Unit, progress: ((Long) -> Unit)? = null, stop: (() -> Boolean)? = null, block: Int = 1 shl 18): String {
    val i = src.info; val n = i.nSamples
    val name = targetName(src, t)
    val sourceBits = if (i.kind == SourceKind.AUDIO) 32 else bitsOf(i.fmt)
    fun scale(f: IqFormat) = if (bitsOf(f) == 8 && sourceBits > 8 && i.peak > 1e-9) 0.999 / i.peak else 1.0
    fun scaled(v: FloatArray, g: Double): FloatArray { if (g != 1.0) for (k in v.indices) v[k] = (v[k] * g).toFloat(); return v }
    fun each(f: (FloatArray) -> ByteArray) {
        var p = 0L
        while (p < n) {
            if (stop?.invoke() == true) return
            out(f(src.readF(p, min(block.toLong(), n - p).toInt())))
            progress?.invoke(min(n, p + block))
            p += block
        }
    }
    when (t) {
        Target.AM, Target.FM -> {
            // the level from the recording's real peak (an 8-bit file's `info.peak` is a nominal 1, see Source.levelPeak)
            val peak = src.levelPeak()
            val d = AudioDemod(i.rate, if (t == Target.AM) AudioMode.AM else AudioMode.FM, if (peak > 1e-9) 0.9 / peak else 1.0)
            // the length is not known before demodulating, so the header says the most it can be; players read to the end
            val est = ceil(n / (i.rate / AUDIO_RATE)).toLong() + 2
            out(wavHeader(AUDIO_RATE, 1, 16, false, est * 2))
            var written = 0L
            each { v -> val a = d.push(v); written += a.size; encodeF(a, IqFormat.CS16) }
            var left = est - written
            while (left > 0) { val k = min(left, 1L shl 20).toInt(); out(ByteArray(k * 2)); left -= k }
        }
        Target.AUDIO -> {
            out(wavHeader(i.rate, 1, 16, false, n * 2))
            val g = if (i.peak > 1) 1 / i.peak else 1.0
            var p = 0L
            while (p < n) {
                if (stop?.invoke() == true) break
                out(encodeF(scaled(src.readReal(p, min(n, p + block)), g), IqFormat.CS16))
                progress?.invoke(min(n, p + block))
                p += block
            }
        }
        Target.WAV -> {
            out(wavHeader(i.rate, 2, 16, false, n * 4, i.centerHz))
            val g = if (scale(IqFormat.CS16) == 1.0 && i.peak > 1) 1 / i.peak else 1.0
            each { v -> encodeF(scaled(v, g), IqFormat.CS16) }
        }
        Target.SIGMF -> {
            val f = if (i.kind == SourceKind.IQ && i.fmt in RAW_FORMATS) i.fmt else IqFormat.CF32
            val base = name.removeSuffix(".sigmf")
            val meta = sigmfMeta(f, i.rate, i.centerHz, "converted from ${i.name}", i.annotations).toByteArray(Charsets.UTF_8)
            out(tarHead("$base/$base.sigmf-meta", meta.size.toLong())); out(meta); out(tarPad(meta.size.toLong()))
            val size = n * f.sampleBytes
            out(tarHead("$base/$base.sigmf-data", size))
            each { v -> encodeF(v, f) }
            out(tarPad(size)); out(ByteArray(1024))
        }
        else -> {
            val f = t.fmt!!
            val g = scale(f)
            each { v -> encodeF(scaled(v, g), f) }
        }
    }
    return name
}
