package com.rocketgod.mayhem.core.analyzer

import kotlin.math.max
import kotlin.math.min

/*
 * A burst as an rtl_433 flex decoder line: `-X "n=name,m=OOK_PWM,s=…,l=…,r=…,g=…,t=…"`, ready to paste after
 * `rtl_433` so the same device decodes there from then on.
 *
 * Written from the flex option meanings rtl_433 documents (all times in microseconds):
 *  - m: the modulation and coding. OOK_PCM / FSK_PCM a level per bit (NRZ), OOK_PWM / FSK_PWM the width of each
 *    pulse, OOK_PPM the width of each gap, OOK_MC_ZEROBIT / FSK_MC_ZEROBIT Manchester, OOK_DMC differential
 *    Manchester;
 *  - s, l: the short and the long element (PWM the two pulse widths, PPM the two gap widths, PCM the bit for both,
 *    Manchester the half bit and the bit, differential Manchester the same);
 *  - g: the gap limit, a gap longer than this ends a row (one repeat), so it sits above every gap inside a frame;
 *  - r: the reset limit, a gap longer than this ends the whole message, so it sits above the gap between repeats;
 *  - t: the tolerance on s and l.
 * ASK is read by rtl_433 from the envelope as on-off keying, so it gets the OOK names. Miller, biphase, 4-FSK and
 * PSK have no flex equivalent: no line for those.
 *
 * Twin of web/src/dsp/analyzer/flex.ts and Flex.swift.
 */

/** The timings of a burst, µs, measured edge to edge. */
class Timing(
    val symUs: Double,
    val markShort: Double, val markLong: Double,
    val spaceShort: Double, val spaceLong: Double,
    /** The longest gap inside a frame, and the shortest gap between two frames (0 with one frame). */
    val inGapMax: Double,
    val frameGap: Double,
    val frames: Int,
)

/** The timings flex and the generator need, from a reading. */
fun timingOf(a: Analysis, rate: Double, env: ShortArray? = null): Timing {
    val t = pulseTable(a, rate, env)
    val ms = t.marks; val ss = t.spaces
    val usPer = 1e6 / rate
    val markShort = if (ms.isNotEmpty()) ms[0].mean else a.symUs; val markLong = if (ms.isNotEmpty()) ms[ms.size - 1].mean else a.symUs
    val spaceShort = if (ss.isNotEmpty()) ss[0].mean else a.symUs; val spaceLong = if (ss.isNotEmpty()) ss[ss.size - 1].mean else a.symUs
    var inGapMax = 0.0
    for (p in t.pulses) if (!p.hi) inGapMax = max(inGapMax, p.us)
    var frameGap = 0.0
    for (i in 1 until a.frames.size) {
        val g = (a.frames[i].start - a.frames[i - 1].end) * usPer
        if (g > 0 && (frameGap == 0.0 || g < frameGap)) frameGap = g
    }
    return Timing(a.symUs, markShort, markLong, spaceShort, spaceLong, inGapMax, frameGap, a.frames.size)
}

/** The flex modulation name for a reading, or null when flex has none. */
fun flexMod(a: Analysis): String? {
    val fsk = a.mod == Mod.FSK
    if (a.mod != Mod.OOK && a.mod != Mod.ASK && !fsk) return null
    return when (a.coding) {
        Coding.NRZ -> if (fsk) "FSK_PCM" else "OOK_PCM"
        Coding.PWM -> if (fsk) "FSK_PWM" else "OOK_PWM"
        Coding.PPM -> if (fsk) null else "OOK_PPM"
        Coding.Manchester -> if (fsk) "FSK_MC_ZEROBIT" else "OOK_MC_ZEROBIT"
        Coding.DiffManchester -> if (fsk) null else "OOK_DMC"
        else -> null
    }
}

private val NAME_BAD = Regex("[^A-Za-z0-9_-]+")
private val NAME_EDGE = Regex("^_+|_+$")

/**
 * The flex line, or null. s and l per the modulation (above); g is 1.5 times the longest gap inside a frame, kept
 * under the gap between repeats when there are repeats; r is 1.5 times the gap between repeats, or with one frame
 * 4 times the longest gap inside it (at least twice g); t is a fifth of s. Every value is whole microseconds.
 */
fun flexSpec(a: Analysis, rate: Double, name: String = "analyzer", env: ShortArray? = null): String? {
    val m = flexMod(a) ?: return null
    if (a.frames.isEmpty() || !(a.symUs > 0)) return null
    val tm = timingOf(a, rate, env)
    val s: Double; val l: Double
    when (a.coding) {
        Coding.PWM -> { s = tm.markShort; l = tm.markLong }
        Coding.PPM -> { s = tm.spaceShort; l = tm.spaceLong }
        Coding.NRZ -> { s = a.symUs; l = a.symUs }
        else -> { s = a.symUs; l = 2 * a.symUs }
    }
    val inGap = max(tm.inGapMax, if (a.coding == Coding.NRZ) a.symUs else l)
    var g = inGap * 1.5
    if (tm.frameGap != 0.0) g = min(g, (inGap + tm.frameGap) / 2)
    val r = if (tm.frameGap != 0.0) max(tm.frameGap * 1.5, g * 2) else max(inGap * 4, g * 2)
    val t = max(1.0, s * 0.2)
    val n = NAME_EDGE.replace(NAME_BAD.replace(name, "_"), "").ifEmpty { "analyzer" }
    fun v(x: Double) = max(1L, Math.round(x))
    return "-X \"n=$n,m=$m,s=${v(s)},l=${v(l)},r=${v(r)},g=${v(g)},t=${v(t)}\""
}
