package com.rocketgod.mayhem.core.analyzer

import com.rocketgod.mayhem.core.Dsp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * Phase keying: a carrier whose level and frequency stay put while its phase flips by half a turn (BPSK), the
 * bits either in the phase itself or in whether it flipped (DBPSK).
 *
 * Telling it: squaring the signal doubles every phase, so a carrier flipping between 0 and pi turns into a steady
 * line at twice its frequency, while the signal itself shows no line at all (its power is spread over the
 * keying's sidebands). A burst whose square has a line standing 20 dB over its spectrum's median, at least 8 dB
 * clearer than the strongest line of the signal itself, is BPSK.
 *
 * Reading it: the line gives the carrier's offset (half the line's frequency); a Costas loop then holds the phase:
 * each sample is turned back by the loop's phase, the error is I*Q / (I^2 + Q^2) (zero when the carrier sits on
 * the I axis either way up), and a second-order loop at a normalized bandwidth of 0.004 per sample with damping
 * 0.707 corrects phase and frequency. The I arm, which swings between the two phases, is the line read as bits.
 *
 * Twin of web/src/dsp/analyzer/psk.ts and Psk.swift.
 */

/** Costas loop: normalized noise bandwidth per sample, and damping. */
const val COSTAS_BW = 0.004
const val COSTAS_ZETA = 0.707
/** The squared signal's line over its median, and over the plain signal's line, for BPSK (dB). */
private const val LINE_DB = 20.0
private const val CLEAR_DB = 8.0

private class Line(val db: Double, val bin: Int, val n: Int)

/** The power spectrum of samples [from, to) (as I, Q pairs, optionally squared), up to 65536 points, and its peak. */
private fun lineOf(iq: ByteArray, from: Int, to: Int, square: Boolean): Line {
    var n = 1024
    while (n < to - from && n < 65536) n *= 2
    val re = FloatArray(n); val im = FloatArray(n)
    val m = min(n, to - from)
    for (k in 0 until m) {
        val i = iq[2 * (from + k)].toFloat(); val q = iq[2 * (from + k) + 1].toFloat()
        if (square) { re[k] = i * i - q * q; im[k] = 2 * i * q } else { re[k] = i; im[k] = q }
    }
    Dsp.fft(re, im)
    val p = FloatArray(n)
    var peak = 0f; var bin = 0
    for (k in 0 until n) { p[k] = re[k] * re[k] + im[k] * im[k]; if (p[k] > peak) { peak = p[k]; bin = k } }
    val s = p.copyOf(); s.sort()
    val med = max(1e-9, s[n shr 1].toDouble())
    return Line(10 * log10(peak / med), if (bin >= n / 2) bin - n else bin, n)
}

/** What pskDetect found: BPSK or not, the carrier's offset (cycles per sample), and the two lines (dB). */
class PskFound(val psk: Boolean, val freq: Double, val lineDb: Double, val plainDb: Double)

/**
 * Whether samples [from, to) of a burst are BPSK, and the carrier's offset (cycles per sample) if so. The span
 * must hold at least 256 samples.
 */
fun pskDetect(iq: ByteArray, from: Int, to: Int): PskFound {
    if (to - from < 256) return PskFound(false, 0.0, 0.0, 0.0)
    val sq = lineOf(iq, from, to, true); val plain = lineOf(iq, from, to, false)
    val psk = sq.db >= LINE_DB && sq.db - plain.db >= CLEAR_DB
    return PskFound(psk, sq.bin.toDouble() / sq.n / 2, sq.db, plain.db)
}

/**
 * The Costas loop's I arm over the burst, scaled to about ±16384, zero outside [from, to): the line BPSK is sliced
 * from. `freq` is the carrier's offset, cycles per sample (from pskDetect).
 */
fun costas(iq: ByteArray, n: Int, from: Int, to: Int, freq: Double): ShortArray {
    val out = ShortArray(n)
    val th = COSTAS_BW / (COSTAS_ZETA + 1 / (4 * COSTAS_ZETA))
    val d = 1 + 2 * COSTAS_ZETA * th + th * th
    val alpha = 4 * COSTAS_ZETA * th / d; val beta = 4 * th * th / d
    var ph = 0.0; var w = 2 * PI * freq
    // the arm is scaled by the burst's own level, so a weak burst fills the range as a strong one does
    var lvl = 0.0
    for (k in from until to) lvl += hypot(iq[2 * k].toDouble(), iq[2 * k + 1].toDouble())
    lvl = max(1.0, lvl / max(1, to - from))
    for (k in from until to) {
        val x = iq[2 * k].toDouble(); val y = iq[2 * k + 1].toDouble(); val c = cos(ph); val s = sin(ph)
        val i = x * c + y * s; val q = y * c - x * s
        val e = (i * q) / (i * i + q * q + 1e-9)
        w += beta * e
        ph += w + alpha * e
        if (ph > PI) ph -= 2 * PI else if (ph < -PI) ph += 2 * PI
        val v = Math.round(i / lvl * 16384)
        out[k] = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()
    }
    return out
}

/** DBPSK: a bit is 1 where the phase flipped from the symbol before, 0 where it held. The first symbol gives no bit. */
fun differential(symbols: String): String {
    val out = StringBuilder()
    for (i in 1 until symbols.length) out.append(if (symbols[i] == symbols[i - 1]) '0' else '1')
    return out.toString()
}
