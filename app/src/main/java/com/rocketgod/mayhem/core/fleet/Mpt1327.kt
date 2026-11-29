package com.rocketgod.mayhem.core.fleet

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * MPT 1327 trunked radio: 1200 bit/s FFSK (1200 Hz a 1, 1800 Hz a 0) on the FM audio of a control channel, and of a
 * traffic channel while it signals. The same as the web app's mpt1327.ts.
 *
 * Every codeword is 64 bits: 48 information bits, a 15-bit check (the information times x^15 modulo
 * x^15 + x^14 + x^13 + x^11 + x^4 + x^2 + 1, its last bit inverted) and a bit that makes the whole word's parity even.
 * The first information bit says what the word is: 1 an address codeword, 0 a data codeword (or the control channel
 * system codeword, CCSC). A control channel sends slots of two codewords without a break: the CCSC (0, the 15-bit
 * system identity, 16 bits CCS and the 1010 preamble, its check bits the sync 0xC4D7) and an address codeword. A traffic
 * channel's signalling starts with the sync 0xC4D7's complement, SYNT 0x3B28. The layout of the address codewords below
 * (prefix, IDENT1, the 9-bit message type, its parameters) is MPT 1327's; all of it was read back from sigidwiki's
 * recordings: a control channel (CCSC of system 17444, ALOHA and BCAST call maintenance parameters, every slot through
 * its check) and two traffic channels on 423.6 MHz (MAINT and CLEAR naming the channel itself, 288, and the control
 * channel to go back to, 264).
 *
 * A codeword's complement is a codeword too, and FFSK's tones do not turn over with the FM: no polarity is tried.
 */
object Mpt1327 {
    const val BAUD = 1200
    const val SYNC = 0xc4d7
    const val SYNT = 0x3b28
    private const val POLY = 0x6815

    /** The 15-bit check of 48 information bits (given as a number below 2^48). */
    fun crc(info: Long): Int {
        var r = 0
        for (i in 47 downTo 0) { val b = ((info ushr i) and 1L).toInt(); val fb = b xor ((r shr 14) and 1); r = (r shl 1) and 0x7fff; if (fb != 0) r = r xor POLY }
        return r xor 1
    }
    /** A codeword's 64 bits as sent, from its 48 information bits. */
    fun encode(info: Long): IntArray {
        val b = IntArray(64)
        for (i in 0 until 48) b[i] = ((info ushr (47 - i)) and 1L).toInt()
        val c = crc(info); for (i in 0 until 15) b[48 + i] = (c shr (14 - i)) and 1
        var p = 0; for (i in 0 until 63) p = p xor b[i]; b[63] = p
        return b
    }
    /** The 48 information bits of a 64-bit codeword that passes its check and parity, else -1. */
    fun read(b: IntArray, from: Int = 0): Long {
        var info = 0L; var c = 0; var p = 0
        for (i in 0 until 48) info = info * 2 + (b[from + i] and 1)
        for (i in 0 until 15) c = c * 2 + (b[from + 48 + i] and 1)
        for (i in 0 until 64) p = p xor (b[from + i] and 1)
        return if (p == 0 && crc(info) == c) info else -1L
    }
    /** Bits [from, from + n) of 48 information bits, bit 0 first. */
    fun field(info: Long, from: Int, n: Int): Int = ((info ushr (48 - from - n)) and ((1L shl n) - 1)).toInt()

    /** Address codeword message types (the 9 bits after prefix and IDENT1), as MPT 1327 names them. */
    private val TYPES = mapOf(
        256 to "ALOHA", 257 to "ALOHA (STANDARD DATA EXCLUDED)", 258 to "ALOHA (SIMPLE CALLS EXCLUDED)", 259 to "ALOHA (EMERGENCY ONLY)", 260 to "ALOHA (EMERGENCY OR REGISTRATION)",
        261 to "ALOHA (REGISTRATION EXCLUDED)", 262 to "ALOHA (FALLBACK)", 264 to "ACK", 265 to "ACK (MORE TO FOLLOW)", 266 to "ACK (QUEUED)", 267 to "ACK (REJECTED)", 268 to "ACK (UNAVAILABLE)",
        269 to "ACK (EMERGENCY)", 270 to "ACK (TRY ADDRESS)", 271 to "ACK (CALL BACK)", 272 to "AHOY", 274 to "AHOY (CANCEL)", 277 to "AHOY (PRESENCE CHECK)", 278 to "AHOY (STATUS)",
        279 to "AHOY (SHORT DATA)", 280 to "CONTROL CHANNEL MARKER", 281 to "CALL MAINTENANCE", 282 to "CLEAR DOWN", 283 to "MOVE", 284 to "BROADCAST",
    )
    private val SYSDEF = arrayOf("ANNOUNCE CONTROL CHANNEL", "WITHDRAW CONTROL CHANNEL", "CALL MAINTENANCE PARAMETERS", "REGISTRATION PARAMETERS", "ADJACENT SITE", "ADJACENT SITE", "VOTE NOW")
    fun typeName(t: Int): String = if (t < 256) "GO TO CHANNEL" else TYPES[t] ?: when (t) {
        in 288..303 -> "SHORT DATA"; in 304..319 -> "DATA HEADER"; in 320..335 -> "GO TO TRANSACTION"; in 416..447 -> "STANDARD DATA"; else -> "TYPE $t"
    }

    /** A codeword to what it says. Data codewords (other than the CCSC) carry the data of the message before them: "other". */
    fun parse(w: MptWord): MptEvent {
        val x = w.info
        fun f(from: Int, n: Int) = field(x, from, n)
        if (f(0, 1) == 0) return if (w.ccsc) MptEvent("ccsc", sys = f(1, 15)) else MptEvent("other", "DATA CODEWORD", info = x)
        val pfix = f(1, 7); val ident = f(8, 13)
        if (f(21, 1) == 0) return MptEvent("grant", pfix = pfix, ident = ident, from = f(33, 13), ch = f(23, 10), data = f(22, 1) == 1)
        val t = f(21, 9); val name = typeName(t)
        return when (t) {
            in 256..262 -> MptEvent("aloha", name, pfix = pfix, ident = ident, wait = f(34, 3), m = f(39, 5), n = f(44, 4))
            284 -> { val sd = f(1, 5); MptEvent("bcast", SYSDEF.getOrNull(sd) ?: "SYSDEF $sd", sysdef = sd, sys = f(6, 15), ch = f(30, 10), adj = f(40, 4)) }
            282 -> MptEvent("clear", ch = f(1, 10), cont = f(11, 10))
            281 -> MptEvent("maint", pfix = pfix, ident = ident, ch = f(30, 10), oper = f(40, 3))
            283 -> MptEvent("move", pfix = pfix, ident = ident, cont = f(30, 10))
            in 272..279 -> MptEvent("ahoy", name, pfix = pfix, ident = ident, ident2 = f(30, 13))
            in 264..271 -> MptEvent("ack", name, pfix = pfix, ident = ident, ident2 = f(30, 13))
            else -> MptEvent("other", name, info = x)
        }
    }
    /** An MPT 1343 address as the radios show it: prefix and ident (201-2345), the special idents by name. */
    fun idText(pfix: Int, ident: Int): String = when (ident) { 8191 -> "ALL"; 8190 -> "SYSTEM"; 0 -> "NONE"; else -> "$pfix-$ident" }
    /** A talkgroup key for an MPT address (prefix and ident in one number). */
    fun tg(pfix: Int, ident: Int): Int = pfix * 8192 + ident
    fun tgText(tg: Int): String = idText(tg / 8192, tg % 8192)
}

class MptWord(val info: Long, /** The sync this run of codewords followed: 'C' the control channel's, 'T' a traffic channel's. */ val sync: Char,
              /** A codeword that ended in the sync: the CCSC. */ val ccsc: Boolean)

/**
 * What a codeword says. [kind]: ccsc, aloha, grant (the GTC: [ident] the called address, [from] the caller), bcast, clear,
 * maint, move, ahoy, ack or other; the fields each one carries, the rest 0.
 */
class MptEvent(val kind: String, val name: String = "", val sys: Int = 0, val pfix: Int = 0, val ident: Int = 0, val from: Int = 0, val ch: Int = 0, val data: Boolean = false,
               val wait: Int = 0, val m: Int = 0, val n: Int = 0, val sysdef: Int = 0, val adj: Int = 0, val cont: Int = 0, val oper: Int = 0, val ident2: Int = 0, val info: Long = 0)

/**
 * The FFSK receiver on a channel's discriminator samples at [fs]: the audio mixed down about 1500 Hz and smoothed, its
 * frequency (above 1500 Hz a 0, below a 1) summed over each bit, the clock pulled to the transitions. A sync locks the
 * codeword boundary; while locked every 64 bits is read, and three failures in a row with no sync between let it go.
 */
class MptRx(val fs: Double) {
    var onWord: (MptWord) -> Unit = {}
    /** Codewords through their check, the codeword slots read while locked, and the good ones in a row since the last sync. */
    var good = 0; private set
    var expected = 0; private set
    var run = 0; private set
    /** Codewords that came right after their sync (sync and codeword together: 80 bits that fit). */
    var synced = 0; private set
    private var cr = 1.0; private var ci = 0.0
    private val dr: Double; private val di: Double; private val a: Double
    private var r1 = 0.0; private var i1 = 0.0; private var r2 = 0.0; private var i2 = 0.0; private var pr = 0.0; private var pi = 0.0; private var k = 0
    private val sps = fs / Mpt1327.BAUD; private var ph = 0.0; private var last = 0; private var acc = 0.0; private var sm = 0.0
    private val ring = IntArray(256); private var n = 0L; private var sh = 0
    private var lockAt = -1L; private var sync = 'C'; private var fails = 0; private var lastEnd = -1L

    init {
        val w = -2 * PI * 1500 / fs; dr = cos(w); di = sin(w)
        a = 1 - exp(-2 * PI * 1000 / fs)
    }
    fun push(disc: FloatArray, m: Int) {
        val half = sps / 2
        for (j in 0 until m) {
            val v = disc[j].toDouble()
            r1 += a * (v * cr - r1); i1 += a * (v * ci - i1)
            r2 += a * (r1 - r2); i2 += a * (i1 - i2)
            val nr = cr * dr - ci * di; ci = cr * di + ci * dr; cr = nr
            if ((++k and 255) == 0) { val g = 1 / hypot(cr, ci); cr *= g; ci *= g }
            // the tone's offset from 1500 Hz: below it (1200 Hz) a 1
            val f = atan2(i2 * pr - r2 * pi, r2 * pr + i2 * pi); pr = r2; pi = i2
            sm += 0.35 * (-f - sm)
            val x = sm; val sg = if (x > 0) 1 else -1
            if (sg != last) { var e = ph; if (e > half) e -= sps; ph -= 0.1 * e; last = sg }
            acc += x; ph += 1
            if (ph >= sps) { ph -= sps; bit(if (acc > 0) 1 else 0); acc = 0.0 }
        }
    }
    private fun word(end: Long): Long { val r = ring.size; val b = IntArray(64) { ring[((end - 64 + it) % r).toInt()] }; return Mpt1327.read(b) }
    private fun emit(info: Long, ccsc: Boolean) {
        if (lastEnd == n) return
        lastEnd = n; good++; run++
        if (!ccsc && n - lockAt == 64L) synced++
        onWord(MptWord(info, sync, ccsc))
    }
    private fun d(x: Int): Int = Integer.bitCount((x xor sh) and 0xffff)
    private fun bit(v: Int) {
        val r = ring.size; ring[(n % r).toInt()] = v; n++
        sh = ((sh shl 1) or v) and 0xffff
        val was = lockAt >= 0 && (n - lockAt) % 64 == 0L
        // while locked and reading cleanly, a sync off the codeword grid is a pattern inside a codeword
        if (n >= 16 && (d(Mpt1327.SYNC) <= 1 || d(Mpt1327.SYNT) <= 1) && (was || lockAt < 0 || fails > 0)) {
            sync = if (d(Mpt1327.SYNC) <= 1) 'C' else 'T'; lockAt = n; fails = 0
            if (!was) run = 0
            // the CCSC ends in the sync: a control channel's slot opens with it
            if (n >= 64) { val w = word(n); if (w >= 0 && Mpt1327.field(w, 0, 1) == 0) { if (was) expected++; emit(w, true); return } }
            return
        }
        if (!was) return
        expected++
        val w = word(n)
        if (w >= 0) { fails = 0; emit(w, false); return }
        run = 0
        if (++fails >= 3) lockAt = -1
    }
}
