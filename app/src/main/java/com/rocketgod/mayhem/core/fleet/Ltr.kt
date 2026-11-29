package com.rocketgod.mayhem.core.fleet

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * LTR (E.F. Johnson Logic Trunked Radio) and LTR Passport: the low-speed data every repeater of the system sends under
 * its voice while it is keyed, 300 bits a second of plain NRZ below the voice band. There is no control channel: each
 * repeater says what it carries. The same as the web app's ltr.ts.
 *
 * LTR Standard, outbound (sdrtrunk's LTRStandardMessage, CRCLTR): 40 bits, the sync 101011000, then area (1), the
 * channel the call is on (5), the talkgroup's home repeater (5), its group (8), the free repeater (5) and a 7-bit check
 * (the XOR of a column for every set bit of the 24 data bits). The talkgroup is area-home-group (0-05-004). Channel 31
 * is the turn-off word that ends a call; group 255 on a word whose channel is its free channel is idle. Confirmed on
 * sigidwiki's "Ltrtx" recording (a call to 0-05-004 on repeater 5, the free repeater stepping 3, 1, 2, then turn-off).
 *
 * LTR Passport (sdrtrunk's PassportMessage, CRCPassport): 68 bits, the same sync, then the digital color code (2), the
 * channel (11), the site (7), the group (16), the type (4), the free channel (11) and an 8-bit check over bits 9 to 59.
 * The radio ID is site and group together (23 bits) on the messages that carry one. Passport channels are 12.5 kHz
 * steps from the base of a band the idle message names. No Passport recording was at hand: it is proved on synthetic
 * words only.
 *
 * Both run on the channel's discriminator: a moving average half a bit long and a one-pole low-pass keep only what is
 * under the voice, the DC is tracked out, the bit clock is pulled to the zero crossings, and every bit position is tried
 * for the sync (either polarity: an inverted sync is the inbound word, or the receiver's own spectrum turned over).
 */
data class LtrWord(val area: Int, val ch: Int, val home: Int, val group: Int, val free: Int, val inbound: Boolean = false)
data class PassportWord(val dcc: Int, val ch: Int, val site: Int, val group: Int, val type: Int, val free: Int, val radio: Int = 0, val inbound: Boolean = false)

object Ltr {
    const val BAUD = 300
    const val SYNC = 0b101011000
    /** The check column of each data bit (area, channel 4..0, home 4..0, group 7..0, free 4..0). */
    private val LTR_COLS = intArrayOf(0x38, 0x1c, 0x0e, 0x46, 0x23, 0x51, 0x68, 0x75, 0x7a, 0x3d, 0x1f, 0x4f, 0x26, 0x52, 0x29, 0x15, 0x0b, 0x45, 0x62, 0x31, 0x19, 0x0d, 0x07, 0x43)
    /** Passport's check columns for bits 9 to 59 (color code 1..0, channel 10..0, site 6..0, group 15..0, type 3..0, free 10..0). */
    private val PP_COLS = intArrayOf(0x6e, 0xbf, 0xd6, 0xe3, 0xf8, 0x7c, 0x3e, 0x97, 0xc2, 0xe9, 0x75, 0x3b, 0x94, 0x4a, 0xad, 0x57, 0xa2, 0xd9, 0x6d, 0x37, 0x92, 0xc1, 0x61, 0x31, 0x19, 0x0d,
        0x07, 0x8a, 0xcd, 0x67, 0xba, 0xd5, 0x6b, 0xbc, 0x5e, 0xa7, 0xda, 0xe5, 0x73, 0xb0, 0x58, 0x2c, 0x16, 0x83, 0xc8, 0x64, 0x32, 0x91, 0x49, 0x25, 0x13)

    private fun v(b: IntArray, from: Int, n: Int): Int { var x = 0; for (i in 0 until n) x = x * 2 + (b[from + i] and 1); return x }
    /** The LTR check of a 40-bit word's data bits (9 to 32). */
    fun check(b: IntArray): Int { var c = 0; for (k in 9 until 33) if (b[k] != 0) c = c xor LTR_COLS[k - 9]; return c }
    /** The Passport check residual of a 68-bit word: 0 when it passes. */
    fun passportResidual(b: IntArray): Int { var c = 0; for (k in 9..59) if (b[k] != 0) c = c xor PP_COLS[k - 9]; return (c xor v(b, 60, 8)) and 0xff }

    private fun put(b: IntArray, from: Int, n: Int, x: Int) { for (i in 0 until n) b[from + i] = (x shr (n - 1 - i)) and 1 }
    /** An LTR word as sent (40 bits, sync first), for the tests' transmitter. */
    fun encode(w: LtrWord): IntArray {
        val b = IntArray(40)
        put(b, 0, 9, SYNC); put(b, 9, 1, w.area); put(b, 10, 5, w.ch); put(b, 15, 5, w.home); put(b, 20, 8, w.group); put(b, 28, 5, w.free); put(b, 33, 7, check(b))
        return b
    }
    /** A Passport word as sent (68 bits), for the tests. */
    fun encodePassport(w: PassportWord): IntArray {
        val b = IntArray(68)
        put(b, 0, 9, SYNC); put(b, 9, 2, w.dcc); put(b, 11, 11, w.ch); put(b, 22, 7, w.site); put(b, 29, 16, w.group); put(b, 45, 4, w.type); put(b, 49, 11, w.free)
        var c = 0; for (k in 9..59) if (b[k] != 0) c = c xor PP_COLS[k - 9]
        put(b, 60, 8, c)
        return b
    }
    /** An LTR word from its 40 bits (polarity applied), or null when its check fails or a field is out of range. */
    fun read(b: IntArray, inbound: Boolean = false): LtrWord? {
        if (v(b, 0, 9) != SYNC) return null
        val c = check(b); val t = v(b, 33, 7)
        if (c != t && !(inbound && (c xor 0x7f) == t)) return null
        val w = LtrWord(b[9] and 1, v(b, 10, 5), v(b, 15, 5), v(b, 20, 8), v(b, 28, 5), inbound)
        // repeaters are numbered 1 to 20; 31 is the turn-off word
        if (!((w.ch in 1..20) || w.ch == 31) || w.home < 1 || w.home > 20 || w.free > 20) return null
        return w
    }
    fun readPassport(b: IntArray, inbound: Boolean = false): PassportWord? {
        if (v(b, 0, 9) != SYNC || passportResidual(b) != 0) return null
        return PassportWord(v(b, 9, 2), v(b, 11, 11), v(b, 22, 7), v(b, 29, 16), v(b, 45, 4), v(b, 49, 11), v(b, 22, 23), inbound)
    }

    /** A talkgroup as LTR radios show it: area, home repeater, group (0-05-004). */
    fun tg(area: Int, home: Int, group: Int): Int = (area shl 13) or (home shl 8) or group
    fun tgText(tg: Int): String = "${(tg shr 13) and 1}-${((tg shr 8) and 31).toString().padStart(2, '0')}-${(tg and 255).toString().padStart(3, '0')}"
    /**
     * Passport: a call start (types 0, 2, and 1 below channel 1792), idle (type 1 on 1792 or 1793), call end (type 1 on
     * 2047). One of call, idle, end, page, radio, data, register, tgas or other.
     */
    fun passportKind(w: PassportWord): String = when (w.type) {
        0, 2 -> "call"
        1 -> if (w.free == 2042) "tgas" else if (w.ch < 1792) "call" else if (w.ch == 1792 || w.ch == 1793) "idle" else if (w.ch == 2047) "end" else "other"
        5 -> "page"
        6 -> "radio"
        9 -> "data"
        11 -> "register"
        else -> "other"
    }
    /** Passport band bases (Hz) by the 4-bit band code its idle message carries; 0 where the band has no fixed base. */
    val PASSPORT_BANDS = longArrayOf(800_000_000L, 900_000_000L, 400_000_000L, 420_000_000L, 440_000_000L, 450_000_000L, 460_000_000L, 470_000_000L, 480_000_000L, 490_000_000L, 0, 0, 0, 216_000_000L, 0, 700_000_000L)
    fun passportHz(band: Int, ch: Int): Long { val b = PASSPORT_BANDS.getOrElse(band) { 0L }; return if (b != 0L) b + ch * 12_500L else 0L }
}

/** The 300 bps receiver on a channel's discriminator samples (radians a sample) at [fs]. */
class LtrRx(val fs: Double) {
    var onLtr: (LtrWord) -> Unit = {}
    var onPassport: (PassportWord) -> Unit = {}
    /** Words that passed their check. */
    var good = 0; private set
    private val sps = fs / Ltr.BAUD
    private val hist = DoubleArray(max(2, (sps * 0.5).roundToInt())); private var hp = 0; private var hs = 0.0
    private var lp = 0.0; private var dc = 0.0; private var hi = 0.0; private var lo = 0.0; private var ph = 0.0; private var last = 0; private var acc = 0.0; private var accN = 0
    private val ring = IntArray(128); private var n = 0L; private var hold = 0L
    private class Pend(val len: Int, val ltr: LtrWord?, val pp: PassportWord?)
    private var end = -1L; private var endLen = 0; private var pend: Pend? = null
    fun push(disc: FloatArray, m: Int) {
        val len = hist.size; val half = sps / 2; val a = 2 * PI * 160 / fs
        for (k in 0 until m) {
            val f = disc[k].toDouble()
            hs += f - hist[hp]; hist[hp] = f; if (++hp >= len) hp = 0
            lp += a * (hs / len - lp)
            // the slow DC (the radio's frequency error), then a slicer between the levels the ones and the zeros come at
            // (words with long runs of one level would pull a DC tracker fast enough to follow the error off the middle)
            dc += (lp - dc) / (sps * 200)
            val x = lp - dc - (hi + lo) / 2; val sg = if (x > 0) 1 else -1
            if (sg != last) { var e = ph; if (e > half) e -= sps; ph -= 0.05 * e; last = sg }
            // the middle half of the bit is what is summed
            if (ph > sps * 0.25 && ph < sps * 0.75) { acc += x; accN++ }
            ph += 1
            if (ph >= sps) {
                ph -= sps
                val v = if (accN != 0) acc / accN + (hi + lo) / 2 else 0.0; val one = acc > 0
                if (one) hi += 0.05 * (v - hi) else lo += 0.05 * (v - lo)
                bit(if (one) 1 else 0); acc = 0.0; accN = 0
            }
        }
    }
    private fun bit(v: Int) {
        val r = ring.size; ring[(n % r).toInt()] = v; n++
        if (n < 40 || n < hold) return
        fun get(s: Long, i: Int) = ring[((s + i) % r).toInt()]
        // a whole LTR word just ended, or a whole Passport word
        for (len in intArrayOf(40, 68)) {
            if (n < len) continue
            val s0 = n - len; var sync = 0; for (i in 0 until 9) sync = (sync shl 1) or get(s0, i)
            val inv = sync == (Ltr.SYNC.inv() and 0x1ff); if (sync != Ltr.SYNC && !inv) continue
            val b = IntArray(len) { get(s0, it) xor (if (inv) 1 else 0) }
            val lw = if (len == 40) Ltr.read(b, inv) else null; val pw = if (len == 68) Ltr.readPassport(b, inv) else null
            if (lw == null && pw == null) continue
            hold = n + len - 1
            // a repeater sends its words back to back: one counts when the word before it ended where it starts (the
            // first of a run is handed on with the second), so a chance pass in the voice (a 16- or 17-bit check) does not
            val run = end == s0 && endLen == len
            val first = pend; pend = if (run) null else Pend(len, lw, pw); end = n; endLen = len
            if (!run) return
            if (first != null) give(first.ltr, first.pp)
            give(lw, pw)
            return
        }
    }
    private fun give(lw: LtrWord?, pw: PassportWord?) {
        good++
        if (lw != null) onLtr(lw) else if (pw != null) onPassport(pw)
    }
}
