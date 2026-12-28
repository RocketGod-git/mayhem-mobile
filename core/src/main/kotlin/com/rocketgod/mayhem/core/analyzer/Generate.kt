package com.rocketgod.mayhem.core.analyzer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * The generator: a frame's bits, edited by hand or field by field, sent back out the way the burst was keyed.
 *
 * The bits are line coded with the burst's own coding and timing into marks and gaps (microseconds, positive
 * high, as a Flipper RAW file holds them), repeated as many times as the burst repeated its frame with the gap it
 * left between them. From there they go to a `.sub` file, to I/Q (synthesize), or to Transmit, which asks its
 * own safety question as always. Nothing here predicts or makes up a rolling code: what is sent is what the
 * person typed.
 *
 * Line codes (h = half a bit, `symUs` for the half-bit codes, a whole bit for NRZ):
 *  - NRZ: each bit a level for one symbol; equal neighbors merge.
 *  - Manchester: 1 is high then low, 0 low then high.
 *  - differential Manchester: a change in the middle of every bit; a 0 also changes at its start.
 *  - biphase mark: a change at the start of every bit; a 1 also changes in its middle. Biphase space: the same
 *    with 0 changing in the middle.
 *  - Miller: a 1 changes in its middle; a 0 changes at its start only after another 0.
 *  - PWM: each bit a mark (long for 1, short for 0) then a gap filling the bit's period.
 *  - PPM: each bit a short mark then a gap (long for 1, short for 0), and a closing mark.
 * The line starts low (Miller: high, so the first mark starts a bit), and a leading or trailing gap is dropped.
 *
 * Twin of web/src/dsp/analyzer/generate.ts and Generate.swift.
 */

data class GenTiming(
    /** The symbol (NRZ: a bit; the half-bit codes: half a bit), µs. */
    val symUs: Double,
    /** PWM: the short and long marks and the bit period; PPM: the mark and the short and long gaps. */
    val markShort: Double, val markLong: Double, val period: Double,
    val spaceShort: Double, val spaceLong: Double,
    /** Times the frame is sent, and the gap between, µs. */
    val repeats: Int,
    val gapUs: Double,
    /**
     * The gap is the burst's own (measured between its frames): sent exactly, so the copies sit as far apart as on
     * the air and read as one burst again. Otherwise (a guess) it is kept at least 21 symbols, so frames never merge.
     */
    val gapExact: Boolean = false,
)

/** The quiet between the frames the generator sends, µs (see GenTiming.gapExact). Twin of generate.ts. */
fun genGapUs(t: GenTiming): Double = if (t.gapExact) t.gapUs else max(t.gapUs, 21 * max(t.symUs, max(t.period, t.spaceLong)))

/** The same for 4FSK and phase keying (synthIq), whose symbol is the only timing. */
fun genGapIqUs(symUs: Double, gapUs: Double, gapExact: Boolean): Double = if (gapExact) gapUs else max(gapUs, 21 * symUs)

/** Levels (true high) of `n` half bits each, from bits. */
private fun halves(bits: String, coding: Coding): BooleanArray {
    val out = ArrayList<Boolean>()
    // Miller's two phases read equally well, so its reader takes the first mark as the start of a bit: the line is
    // taken to have been high before it, so the first bit starts high
    var lvl = coding == Coding.Miller
    fun put(v: Boolean) { out.add(v); lvl = v }
    var prev0 = false
    for (c in bits) {
        val one = c == '1'
        when (coding) {
            Coding.Manchester -> { put(one); put(!one) }
            Coding.DiffManchester -> { val a = if (one) lvl else !lvl; put(a); put(!a) }
            Coding.BiphaseMark -> { val a = !lvl; put(a); put(if (one) !a else a) }
            Coding.BiphaseSpace -> { val a = !lvl; put(a); put(if (one) a else !a) }
            Coding.Miller -> {
                val a = if (!one && prev0) !lvl else lvl
                put(a); put(if (one) !a else a)
                prev0 = !one
            }
            else -> put(one)
        }
    }
    return out.toBooleanArray()
}

/** One frame's bits as signed microseconds (positive high), starting on its first mark. */
fun encodeFrame(bits: String, coding: Coding, t: GenTiming): List<Int> {
    val out = ArrayList<Int>()
    fun add(hi: Boolean, us: Double) {
        val v = max(1L, Math.round(us)).toInt()
        val last = out.lastOrNull()
        val sv = if (hi) v else -v
        if (last != null && (last > 0) == hi) out[out.size - 1] = last + sv
        else out.add(sv)
    }
    when (coding) {
        Coding.PWM -> for (b in bits) { val m = if (b == '1') t.markLong else t.markShort; add(true, m); add(false, max(1.0, t.period - m)) }
        Coding.PPM -> { for (b in bits) { add(true, t.markShort); add(false, if (b == '1') t.spaceLong else t.spaceShort) }; add(true, t.markShort) }
        else -> for (h in halves(bits, coding)) add(h, t.symUs)
    }
    while (out.isNotEmpty() && out[0] < 0) out.removeAt(0)
    while (out.isNotEmpty() && out[out.size - 1] < 0) out.removeAt(out.size - 1)
    return out
}

/** The frame sent `repeats` times with genGapUs(t) of quiet between. */
fun encodeBurst(bits: String, coding: Coding, t: GenTiming): List<Int> {
    val one = encodeFrame(bits, coding, t)
    val gap = genGapUs(t)
    val out = ArrayList<Int>()
    for (r in 0 until max(1, t.repeats)) {
        if (r != 0) out.add(-Math.round(gap).toInt())
        out.addAll(one)
    }
    return out
}

private val BIN = Regex("^[01]+$")
private val HEX = Regex("^(0x)?[0-9a-f]+$", RegexOption.IGNORE_CASE)
private val SPACE = Regex("\\s+")

/** Bits with `value` (hex, or binary when it is only 0s and 1s and as long as the field) written into [from, to). */
fun setField(bits: String, from: Int, to: Int, value: String): String? {
    val w = to - from
    if (from < 0 || to > bits.length || w <= 0) return null
    val v = SPACE.replace(value.trim(), "")
    var b: String
    if (BIN.matches(v) && v.length == w) b = v
    else if (HEX.matches(v)) {
        val sb = StringBuilder()
        for (c in v.removePrefix("0x").removePrefix("0X")) sb.append(Integer.toBinaryString(Character.digit(c, 16)).padStart(4, '0'))
        b = sb.toString()
        // a hex value is right-aligned in the field: extra leading digits must be zero, short values padded
        if (b.length > w) { if (b.substring(0, b.length - w).contains('1')) return null; b = b.substring(b.length - w) }
        b = b.padStart(w, '0')
    } else return null
    return bits.substring(0, from) + b + bits.substring(to)
}

/** The generator's I/Q sample rate and quiet lead, as `synthesize` makes them. */
const val GEN_RATE = 1_000_000

/**
 * 4FSK and phase-keyed frames straight to I/Q (signed bytes at 1 Msps): a Flipper `.sub` and Transmit's replay only
 * key a carrier on and off or between two tones, so these go out as I/Q only. 0.1 s of quiet either side, the frame
 * sent `repeats` times with `gapUs` of quiet between, at amplitude 100 over noise of ±1 (four close tones need a
 * cleaner line than `synthesize`'s ±3 under 60), around +100 kHz as `synthesize` does.
 *  - 4FSK: each pair of bits a symbol of `symUs` on one of four tones, 00 01 10 11 low to high, the tones `tonesHz`
 *    from the reading (offsets from the burst's center), centered on +100 kHz.
 *  - BPSK: each bit a symbol of `symUs`, 1 at phase 0 and 0 at phase pi, on a carrier at +100 kHz.
 *  - DBPSK: each bit flips the phase (1) or holds it (0), after a first reference symbol.
 */
fun synthIq(bits: String, mod: Mod, symUs: Double, repeats: Int, gapUs: Double, tonesHz: DoubleArray? = null, gapExact: Boolean = false): ByteArray {
    val rate = GEN_RATE.toDouble(); val sym = max(1L, Math.round(symUs * rate / 1e6)).toInt()
    val out = java.io.ByteArrayOutputStream()
    var seed = 7L; var ph = 0.0
    fun noise(): Long { seed = lcg(seed); return ((seed ushr 16) % 3) - 1 }
    fun put(amp: Double, hz: Double, phase: Double) {
        ph += 2 * PI * hz / rate
        if (ph > PI) ph -= 2 * PI
        out.write(max(-128L, min(127L, Math.round(amp * cos(ph + phase)) + noise())).toInt())
        out.write(max(-128L, min(127L, Math.round(amp * sin(ph + phase)) + noise())).toInt())
    }
    fun quiet(us: Double) { for (i in 0 until Math.round(us * rate / 1e6).toInt()) put(0.0, 0.0, 0.0) }
    val tones = if (tonesHz != null && tonesHz.size == 4) tonesHz else doubleArrayOf(-45_000.0, -15_000.0, 15_000.0, 45_000.0)
    val mid = (tones[0] + tones[3]) / 2
    quiet(100_000.0)
    for (r in 0 until max(1, repeats)) {
        if (r != 0) quiet(genGapIqUs(symUs, gapUs, gapExact))
        if (mod == Mod.FSK4) {
            var i = 0
            while (i + 1 < bits.length) { val f = 100_000 + tones[bits.substring(i, i + 2).toInt(2)] - mid; for (k in 0 until sym) put(100.0, f, 0.0); i += 2 }
        } else {
            val syms = if (mod == Mod.BPSK) bits else {
                var s = 1
                val sb = StringBuilder("1")
                for (b in bits) { s = s xor (if (b == '1') 1 else 0); sb.append(if (s != 0) '1' else '0') }
                sb.toString()
            }
            for (c in syms) for (k in 0 until sym) put(100.0, 100_000.0, if (c == '1') 0.0 else PI)
        }
    }
    quiet(100_000.0)
    return out.toByteArray()
}
