package com.rocketgod.mayhem.core.hfdl

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * HFDL (HF Data Link, ARINC 635 / ICAO Annex 10 Vol III) physical layer: our own implementation of the burst format.
 *
 * A burst is 1800 symbols a second of PSK on a carrier 1440 Hz above the assigned (USB) frequency:
 * - a prekey of 448 symbols (the receiver does not use its contents), then the preamble: the 127-symbol sequence A twice
 *   (A1, A2), M1 (127 symbols, one of eight cyclic shifts of a second m-sequence; the shift says the data rate and the
 *   interleaver: single or double slot), M2 (the first 15 symbols of the same shift) and nine 15-symbol probes T;
 * - then data segments of 30 symbols, each followed by a probe T: 72 segments in a single slot, 168 in a double slot.
 * Every preamble and probe symbol is BPSK (bit 0 = +1). Data is BPSK (300 and 600 bps), 4-PSK (1200) or 8-PSK (1800),
 * Gray mapped (bits most significant first), each data symbol turned by pi when a 15-stage scrambler (x^15 + x + 1
 * taps 14 and 0, start 0x6959, restarted every 120 data symbols) gives a 1. Under that, a K = 7 rate 1/2 convolutional
 * code (0x6D, 0x4F, newest bit least significant), at 300 bps each coded bit sent twice, and a 40-row block
 * interleaver (written down the rows with the column stepping back 17 or 23 each bit, read with the row stepping 9).
 * The bits inside the code are octets sent least significant bit first.
 *
 * These details follow the published format as dumphfdl reads it (we read that project to learn the format, the code
 * here is our own). They are verified here by exact round trips on synthetic bursts only: no on-air HFDL recording
 * has been checked against this file yet.
 *
 * Twin of web/src/dsp/hfdl/phy.ts (same names, same numbers). Bits and octets are IntArrays (0/1 and 0..255).
 */

const val HFDL_SYMBOL_RATE = 1800
/** The carrier sits this far above the assigned frequency (the channel is upper sideband). */
const val HFDL_CARRIER_HZ = 1440
const val PREKEY_LEN = 448
const val A_LEN = 127
const val M_LEN = 127
const val M2_LEN = 15
const val T_LEN = 15
const val PRE_T_CNT = 9
const val DATA_LEN = 30
const val SEGS_SINGLE = 72
const val SEGS_DOUBLE = 168
/** Symbols before the first data segment, from the start of A1. */
const val PREAMBLE_LEN = 2 * A_LEN + M_LEN + M2_LEN + PRE_T_CNT * T_LEN

/**
 * The eight burst kinds M1 names, in order: bits a symbol (1 BPSK, 2 4-PSK, 3 8-PSK), repeats of each coded bit,
 * data segments, the interleaver's column step, and the user data rate (bps).
 */
data class HfdlMode(val idx: Int, val arity: Int, val rep: Int, val segs: Int, val shift: Int, val bps: Int, val slots: Int)

val HFDL_MODES: List<HfdlMode> = listOf(
    HfdlMode(0, 1, 2, SEGS_SINGLE, 17, 300, 1),
    HfdlMode(1, 1, 1, SEGS_SINGLE, 17, 600, 1),
    HfdlMode(2, 2, 1, SEGS_SINGLE, 17, 1200, 1),
    HfdlMode(3, 3, 1, SEGS_SINGLE, 17, 1800, 1),
    HfdlMode(4, 1, 2, SEGS_DOUBLE, 23, 300, 2),
    HfdlMode(5, 1, 1, SEGS_DOUBLE, 23, 600, 2),
    HfdlMode(6, 2, 1, SEGS_DOUBLE, 23, 1200, 2),
    HfdlMode(7, 3, 1, SEGS_DOUBLE, 23, 1800, 2),
)

/** Symbols in a whole burst of this mode, from the start of A1 (the prekey not counted). */
fun burstSymbols(m: HfdlMode): Int = PREAMBLE_LEN + m.segs * (DATA_LEN + T_LEN)
/** Coded bits a burst carries (repeats counted), and the user bits under the code. */
fun codedBits(m: HfdlMode): Int = m.segs * DATA_LEN * m.arity
fun infoBits(m: HfdlMode): Int = codedBits(m) / (2 * m.rep)
/** The most octets a burst can carry with the code's six tail bits left zero. */
fun payloadOctets(m: HfdlMode): Int = Math.floorDiv(infoBits(m) - 6, 8)

// ---- the known sequences (bits; 0 is sent as +1, 1 as -1) ----
private fun bitsOf(octets: IntArray, n: Int): IntArray {
    val o = IntArray(octets.size * 8)
    var j = 0
    for (b in octets) for (i in 7 downTo 0) o[j++] = (b shr i) and 1
    return o.copyOf(n)
}

/** A (sent twice): a 127-bit m-sequence. */
val A_BITS: IntArray = bitsOf(intArrayOf(0x5B, 0xBC, 0x74, 0x57, 0x03, 0xD9, 0x89, 0x39, 0xF2, 0x08, 0xD5, 0x36, 0x94, 0x2C, 0x32, 0xFE), A_LEN)
/** The sequence M1 and M2 are shifts of. */
private val M_BASE: IntArray = bitsOf(intArrayOf(0x76, 0xF4, 0x59, 0x7C, 0x40, 0xCD, 0x8E, 0x75, 0xC2, 0x60, 0xAB, 0x49, 0x4F, 0x23, 0x50, 0xFE), M_LEN)
private val M_SHIFTS = intArrayOf(72, 82, 113, 123, 61, 103, 93, 9)
/** M1 for each mode (127 bits). */
val M1_BITS: List<IntArray> = M_SHIFTS.map { s -> IntArray(M_LEN) { j -> M_BASE[(s + j) % M_LEN] } }
/** The probe T. */
val T_BITS: IntArray = intArrayOf(0, 0, 0, 1, 0, 0, 1, 1, 0, 1, 0, 1, 1, 1, 1)
fun bpsk(b: Int): Int = if (b != 0) -1 else 1

// ---- the scrambler ----
/** The scrambler's 120 bits (it restarts every 120 data symbols). */
val SCRAMBLER: IntArray = run {
    val o = IntArray(120)
    var v = 0x6959
    for (i in 0 until 120) { val b = ((v shr 14) xor v) and 1; v = ((v shl 1) or b) and 0x7FFF; o[i] = b }
    o
}

// ---- the interleaver ----
private const val ROWS = 40
private const val POP_ROW_STEP = 9

/** The interleaver's two orders over its table (row * columns + column). */
class HfdlInterleaver(
    /** Where the j-th bit sent goes. */
    val push: IntArray,
    /** Where the i-th bit into the decoder comes from. */
    val pop: IntArray,
)

private val permCache = arrayOfNulls<HfdlInterleaver>(8)

/**
 * The interleaver as two orders over its table (row * columns + column): `push[j]` is where the j-th bit sent goes,
 * `pop[i]` where the i-th bit into the decoder comes from.
 */
fun interleaver(m: HfdlMode): HfdlInterleaver {
    permCache[m.idx]?.let { return it }
    val n = codedBits(m); val cols = n / ROWS
    val push = IntArray(n); val pop = IntArray(n)
    var r = 0; var c = 0
    for (j in 0 until n) {
        push[j] = r * cols + c
        r++; if (r == ROWS) { r = 0; c++ }
        c -= m.shift; if (c < 0) c += cols
    }
    r = 0; c = 0
    for (i in 0 until n) { pop[i] = r * cols + c; r = (r + POP_ROW_STEP) % ROWS; if (r == 0) c++ }
    val out = HfdlInterleaver(push, pop)
    permCache[m.idx] = out
    return out
}

// ---- the convolutional code ----
private const val POLY_A = 0x6D
private const val POLY_B = 0x4F
private fun par7(v: Int): Int { var x = v and 0x7F; x = x xor (x shr 4); x = x xor (x shr 2); x = x xor (x shr 1); return x and 1 }
/** The two code bits for each register value (7 bits, newest least significant). */
private val OUT_A = IntArray(128) { par7(it and POLY_A) }
private val OUT_B = IntArray(128) { par7(it and POLY_B) }

fun convEncode(bits: IntArray): IntArray {
    val o = IntArray(2 * bits.size)
    var reg = 0
    for (i in bits.indices) { reg = ((reg shl 1) or bits[i]) and 0x7F; o[2 * i] = OUT_A[reg]; o[2 * i + 1] = OUT_B[reg] }
    return o
}

/**
 * Soft Viterbi decoding of the rate 1/2 code from state 0: `soft[k]` > 0 means coded bit k looks like 0. Ends on the
 * best state (a burst padded with zeros ends on state 0 anyway).
 */
fun viterbi(soft: FloatArray, nBits: Int): IntArray {
    val neg = -1e30
    var pm = DoubleArray(64) { neg }; var nm = DoubleArray(64)
    pm[0] = 0.0
    val dec = ByteArray(nBits * 64)
    for (t in 0 until nBits) {
        val s0 = soft[2 * t].toDouble(); val s1 = soft[2 * t + 1].toDouble()
        for (s in 0 until 64) {
            // s = ((p << 1) | b) & 63: the predecessors are p = s >> 1 and p + 32, the input bit b = s & 1
            val p0 = s shr 1; val p1 = p0 or 32
            val r0 = ((p0 shl 1) or (s and 1)) and 0x7F; val r1 = ((p1 shl 1) or (s and 1)) and 0x7F
            val m0 = pm[p0] + (if (OUT_A[r0] != 0) -s0 else s0) + (if (OUT_B[r0] != 0) -s1 else s1)
            val m1 = pm[p1] + (if (OUT_A[r1] != 0) -s0 else s0) + (if (OUT_B[r1] != 0) -s1 else s1)
            if (m1 > m0) { nm[s] = m1; dec[t * 64 + s] = 1 } else { nm[s] = m0; dec[t * 64 + s] = 0 }
        }
        val tmp = pm; pm = nm; nm = tmp
    }
    var s = 0; for (k in 1 until 64) if (pm[k] > pm[s]) s = k
    val out = IntArray(nBits)
    for (t in nBits - 1 downTo 0) { out[t] = s and 1; s = (s shr 1) or (dec[t * 64 + s].toInt() shl 5) }
    return out
}

// ---- symbols ----
/** Gray mapping: the phase index (of 2^arity) for each bit group (most significant bit first). */
private fun grayDecode(g0: Int): Int { var g = g0; var n = g; while (true) { g = g shr 1; if (g == 0) break; n = n xor g }; return n }

/** The constellation of each arity as [re, im] points, index = bit group (index 0 is empty). */
val CONSTELLATION: List<List<DoubleArray>> = listOf(emptyList<DoubleArray>()) + (1..3).map { a ->
    val m = 1 shl a
    List(m) { v -> val k = if (a == 1) v else grayDecode(v); doubleArrayOf(cos(2 * PI * k / m), sin(2 * PI * k / m)) }
}

/**
 * A whole burst as complex symbols (interleaved re, im), from the start of the prekey: [payload] padded with zeros to
 * the mode's capacity. For tests and tools: the transmit side of everything the receiver undoes.
 */
fun hfdlBurstSymbols(payload: IntArray, m: HfdlMode, prekey: Boolean = true): FloatArray {
    val nInfo = infoBits(m)
    require(payload.size <= payloadOctets(m)) { "HFDL: ${payload.size} octets do not fit a ${m.bps} bps burst" }
    val u = IntArray(nInfo)
    for (i in payload.indices) for (k in 0 until 8) u[8 * i + k] = (payload[i] shr k) and 1
    val coded = convEncode(u)
    val seq = if (m.rep == 2) IntArray(2 * coded.size) { coded[it shr 1] } else coded
    val il = interleaver(m)
    val table = IntArray(seq.size)
    for (i in seq.indices) table[il.pop[i]] = seq[i]
    val sent = IntArray(seq.size)
    for (j in seq.indices) sent[j] = table[il.push[j]]
    val nSym = (if (prekey) PREKEY_LEN else 0) + burstSymbols(m)
    val out = FloatArray(2 * nSym)
    var o = 0
    fun b1(b: Int) { out[o++] = bpsk(b).toFloat(); out[o++] = 0f }
    if (prekey) for (i in 0 until PREKEY_LEN) b1(T_BITS[i % T_LEN])
    A_BITS.forEach(::b1); A_BITS.forEach(::b1); M1_BITS[m.idx].forEach(::b1)
    for (k in 0 until M2_LEN) b1(M1_BITS[m.idx][k])
    for (t in 0 until PRE_T_CNT) T_BITS.forEach(::b1)
    var j = 0; var d = 0
    for (s in 0 until m.segs) {
        for (k in 0 until DATA_LEN) {
            var v = 0; for (q in 0 until m.arity) v = (v shl 1) or sent[j++]
            val p = CONSTELLATION[m.arity][v]; val f = if (SCRAMBLER[d % 120] != 0) -1 else 1
            out[o++] = (p[0] * f).toFloat(); out[o++] = (p[1] * f).toFloat()
            d++
        }
        T_BITS.forEach(::b1)
    }
    return out
}

/**
 * The receiver's last step: soft values for each data symbol's bits (in the order sent, > 0 meaning 0) back to the
 * octets under the code. [soft] holds codedBits(m) values.
 */
fun hfdlDecodeSoft(soft: FloatArray, m: HfdlMode): IntArray {
    val il = interleaver(m)
    val n = soft.size; val table = FloatArray(n)
    for (j in 0 until n) table[il.push[j]] = soft[j]
    val nIn = n / m.rep; val vin = FloatArray(nIn)
    for (i in 0 until nIn) vin[i] = if (m.rep == 2) table[il.pop[2 * i]] + table[il.pop[2 * i + 1]] else table[il.pop[i]]
    val bits = viterbi(vin, nIn / 2)
    val out = IntArray((bits.size + 7) / 8)
    for (i in bits.indices) out[i shr 3] = out[i shr 3] or (bits[i] shl (i and 7))
    return out
}

/** CRC-16 as HFDL frames carry it (the X.25 one: reflected 0x1021, start and final XOR 0xFFFF, low octet first). */
fun hfdlFcs(b: IntArray, from: Int, to: Int): Int {
    var c = 0xFFFF
    for (i in from until to) { c = c xor (b[i] and 0xFF); for (k in 0 until 8) c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
    return c xor 0xFFFF
}

/** Whether the two octets after [from, to) are that range's frame check. */
fun fcsOk(b: IntArray, from: Int, to: Int): Boolean = to + 2 <= b.size && (b[to] or (b[to + 1] shl 8)) == hfdlFcs(b, from, to)
