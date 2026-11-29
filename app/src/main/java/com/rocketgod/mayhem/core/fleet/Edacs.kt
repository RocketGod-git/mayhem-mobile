package com.rocketgod.mayhem.core.fleet

import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * EDACS (GE / Ericsson / Harris Enhanced Digital Access Communications System) control channels: two-level FSK at
 * 9600 bit/s (4800 on narrow systems), sent without a break. The same as the web app's edacs.ts.
 *
 * Each outbound frame is the 48-bit sync 0x555557125555, then two messages, each sent three times with the middle copy
 * inverted. A message is 40 bits: 28 data bits and a 12-bit BCH check (the data times x^12 modulo
 * x^12 + x^10 + x^8 + x^5 + x^4 + x^3 + 1, the shortened (63,51) code of GF(64) on x^6 + x + 1). The copies are voted bit
 * by bit before the check. Frame, vote and check were confirmed on sigidwiki's 9600 bit/s recordings ("EDACS96 Sound":
 * 693 frames, "EDACS 96": 284, every one through its check).
 *
 * Messages are read as DSD-FME's edacs-fme.c reads them (after TSB 69.3, the Standard and Networked layout, and the
 * Extended Addressing layout of US patent 7,546,135). The two layouts share their opcode bits and cannot be told apart
 * from one message: a system starts as Standard (both recordings are: their dynamic regroup plan bitmaps and site
 * broadcasts read as Standard), and is taken as Extended Addressing once several frames carry an Extended Addressing
 * system information message (opcode 1F/8 with a bare control channel LCN as its second message), which a Standard
 * system never sends. Digital voice on EDACS is ProVoice: such calls are shown as ProVoice and not decoded.
 */
object Edacs {
    const val SYNC_HI = 0x5555
    const val SYNC_LO = 0x57125555
    private val SYNC_BITS = IntArray(48).also { b -> for (i in 0 until 16) b[i] = (SYNC_HI shr (15 - i)) and 1; for (i in 0 until 32) b[16 + i] = (SYNC_LO ushr (31 - i)) and 1 }
    private const val G = 0x1539

    /** The 12-bit BCH check of 28 data bits. */
    fun bch(m: Int): Int {
        var rem = 0
        for (i in 27 downTo 0) { val fb = ((m shr i) and 1) xor ((rem shr 11) and 1); rem = (rem shl 1) and 0xfff; if (fb != 0) rem = rem xor (G and 0xfff) }
        return rem
    }
    /** A message's 40 bits as sent, data first. */
    fun word(m: Int): IntArray {
        val b = IntArray(40); val c = bch(m)
        for (i in 0 until 28) b[i] = (m shr (27 - i)) and 1
        for (i in 0 until 12) b[28 + i] = (c shr (11 - i)) and 1
        return b
    }
    /** A whole outbound frame as sent (288 bits): sync, then each message three times, the middle copy inverted. */
    fun frame(m1: Int, m2: Int): IntArray {
        val out = IntArray(288); SYNC_BITS.copyInto(out, 0)
        fun put(at: Int, w: IntArray, inv: Boolean) { for (i in 0 until 40) out[at + i] = w[i] xor (if (inv) 1 else 0) }
        val a = word(m1); val b = word(m2)
        put(48, a, false); put(88, a, true); put(128, a, false); put(168, b, false); put(208, b, true); put(248, b, false)
        return out
    }
    /** Three copies of a message (the middle one as sent, inverted) voted to one; its data, or -1 when the check fails. */
    fun vote(bits: IntArray, at: Int): Int {
        var m = 0; var c = 0
        for (i in 0 until 40) {
            val s = (bits[at + i] and 1) + (1 - (bits[at + 40 + i] and 1)) + (bits[at + 80 + i] and 1); val v = if (s > 1) 1 else 0
            if (i < 28) m = m * 2 + v else c = c * 2 + v
        }
        return if (bch(m) == c) m else -1
    }

    /**
     * A frame's two messages to what they say, for the [ea] layout or the Standard one. LCNs above 25 are status values
     * (busy, queued, denied), not channels: a grant to one is no grant.
     */
    fun parse(f: EdacsFrame, ea: Boolean): List<EdacsEvent> {
        val m1 = f.m1; val m2 = f.m2
        if (ea) {
            val mt1 = (m1 shr 23) and 0x1f; val mt2 = (m1 shr 19) and 0xf
            if (mt1 == 0x1f) {
                return listOf(when (mt2) {
                    0x1 -> { val site = m1 and 0xff; if (site != 0) EdacsEvent("adjacent", site = site, lcn = (m1 shr 12) and 0x1f, index = (m1 shr 8) and 0xf) else EdacsEvent("other", "ADJACENT SITE TABLE") }
                    0x8 -> EdacsEvent("sysinfo", sysId = m1 and 0xffff, ccLcn = m2 and 0x1f)
                    0xa -> EdacsEvent("easite", site = (((m1 shr 12) and 7) shl 5) or (m1 and 0x1f), area = (m1 shr 5) and 0x7f)
                    0x4 -> EdacsEvent("other", "STATUS")
                    else -> EdacsEvent("other", "EA 1F/${mt2.toString(16).uppercase()}")
                })
            }
            if (mt1 == 0x1 || mt1 == 0x2 || mt1 == 0x3 || mt1 == 0x6) {
                val lcn = (m1 shr 17) and 0x1f
                val digital = mt1 == 0x1 || mt1 == 0x3; val data = mt1 == 0x2; val upd = mt1 == 0x3 || mt1 == 0x6
                return listOf(EdacsEvent("grant", call = if (data) "data" else "voice", group = true, tg = m1 and 0xffff, src = m2 and 0xfffff, lcn = lcn, digital = digital,
                    emergency = upd && ((m2 shr 20) and 1) == 1, update = upd && ((m1 shr 16) and 1) == 1))
            }
            if (mt1 == 0x10) {
                val lcn = (m2 shr 20) and 0x1f; val target = m1 and 0xfffff; val src = m2 and 0xfffff
                return listOf(EdacsEvent("grant", call = if (target == 0 && src == 0) "test" else "voice", group = false, tg = target, src = src, lcn = lcn, digital = ((m1 shr 21) and 1) == 1, update = ((m1 shr 20) and 1) == 1))
            }
            if (mt1 == 0x16) return listOf(EdacsEvent("grant", call = "allcall", group = true, tg = 0, src = m2 and 0xfffff, lcn = (m1 shr 17) and 0x1f, digital = ((m1 shr 16) and 1) == 1, update = ((m1 shr 15) and 1) == 1))
            if (mt1 == 0x19) return listOf(EdacsEvent("login", tg = m1 and 0xffff, src = m2 and 0xfffff))
            return listOf(EdacsEvent("other", "EA ${mt1.toString(16).uppercase()}"))
        }
        // Standard / Networked: each message on its own, except the group assignment whose LID runs into the second
        val out = ArrayList<EdacsEvent>()
        fun one(m: Int, next: Int, second: Boolean): Boolean {
            val a = (m shr 25) and 7; val b = (m shr 22) and 7; val d = (m shr 17) and 0x1f
            if (a <= 3) {
                if (second) return false
                val lid = (((m shr 18) and 0x7f) shl 7) or ((next shr 17) and 0x7f)
                out.add(EdacsEvent("grant", call = "voice", group = true, tg = m and 0x7ff, src = lid, lcn = (m shr 12) and 0x1f, digital = a >= 2, emergency = a == 1 || a == 3))
                return true
            }
            if (a == 5) {
                val lcn = (m shr 15) and 0x1f; val indiv = ((m shr 14) and 1) == 1
                out.add(EdacsEvent("grant", call = "data", group = !indiv, tg = if (indiv) m and 0x3fff else m and 0x7ff, src = 0, lcn = lcn, digital = true))
                return false
            }
            if (a == 6) { out.add(EdacsEvent("login", tg = (m shr 14) and 0x7ff, src = m and 0x3fff)); return false }
            if (a != 7) { out.add(EdacsEvent("other", "MT-A $a")); return false }
            if (b == 1) {
                val c = (m shr 20) and 3; val lcn = (m shr 15) and 0x1f; val indiv = ((m shr 14) and 1) == 1
                out.add(EdacsEvent("grant", call = "interconnect", group = !indiv, tg = if (indiv) m and 0x3fff else m and 0x7ff, src = 0, lcn = lcn, digital = c >= 2))
                return false
            }
            if (b == 3) {
                val c = (m shr 20) and 3; val lcn = (m shr 15) and 0x1f; val indiv = ((m shr 14) and 1) == 1
                out.add(EdacsEvent("grant", call = "voice", group = !indiv, tg = if (indiv) m and 0x3fff else m and 0x7ff, src = if (indiv && !second) next and 0x3fff else 0, lcn = lcn, digital = c == 1 || c == 3, update = true))
                return false
            }
            if (b == 5) {
                val lcn = (m shr 15) and 0x1f; val target = m and 0x3fff; val src = if (second) 0 else next and 0x3fff
                out.add(EdacsEvent("grant", call = if (target == src) "test" else "voice", group = false, tg = target, src = src, lcn = lcn, digital = ((m shr 14) and 1) == 1))
                return !second
            }
            if (b == 7) {
                if (d == 0x01) { out.add(EdacsEvent("adjacent", site = (m shr 4) and 0x1f, lcn = (m shr 12) and 0x1f, index = (m shr 9) and 7)); return false }
                if (d in 0x08..0x0b) { out.add(EdacsEvent("site", site = m and 0x1f, ccLcn = (m shr 12) and 0x1f, priority = (m shr 9) and 7, scat = ((m shr 7) and 1) == 1, failsoft = ((m shr 6) and 1) == 1, aux = ((m shr 5) and 1) == 1)); return false }
                if (d == 0x0f) {
                    out.add(EdacsEvent("grant", call = "allcall", group = true, tg = 0, src = (m and 0x7f) or (if (second) 0 else ((next and 0xfe) shl 6)), lcn = (m shr 12) and 0x1f, digital = ((m shr 11) and 1) == 1, update = ((m shr 10) and 1) == 1))
                    return !second
                }
                val names = mapOf(0x00 to "CANCEL DYNAMIC REGROUP", 0x02 to "EXTENDED SITE OPTIONS", 0x04 to "DYNAMIC REGROUP PLAN BITMAP", 0x05 to "AUXILIARY CONTROL CHANNEL", 0x06 to "TEST CALL", 0x07 to "UNIT ENABLE OR DISABLE", 0x10 to "DYNAMIC REGROUP")
                out.add(EdacsEvent("other", names[d] ?: "MT-D ${d.toString(16).uppercase()}"))
                return d == 0x10 && !second
            }
            val names = mapOf(0 to "STATUS", 2 to "CHANNEL UPDATE", 4 to "SYSTEM ASSIGNED ID", 6 to "CONSOLE")
            out.add(EdacsEvent("other", names[b] ?: "MT-B $b"))
            return false
        }
        if (!one(m1, m2, false)) one(m2, 0, true)
        return out
    }
    /** An Extended Addressing system information frame: opcode 1F/8 first, a bare control channel LCN second. */
    fun eaHint(f: EdacsFrame): Boolean = ((f.m1 shr 19) and 0x1ff) == 0x1f8 && f.m2 > 0 && f.m2 < 0x20
    /** A Standard site message (MT-A 7, MT-B 7, MT-D 8 to B) with a full second message: Standard systems send it. */
    fun stdHint(f: EdacsFrame): Boolean = ((f.m1 shr 22) and 0x3f) == 0x3f && ((f.m1 shr 17) and 0x1f) in 8..0xb && f.m2 >= 0x20
    /** Agency, fleet and subfleet of an 11-bit Standard group (the usual 4:4:3 split), as the radios show it: 05-123. */
    fun afs(g: Int): String = "${((g shr 7) and 15).toString().padStart(2, '0')}-${((g shr 3) and 15).toString().padStart(2, '0')}${g and 7}"
}

data class EdacsFrame(val m1: Int, val m2: Int, val baud: Int)

/**
 * What a frame's message says. [kind]: site, sysinfo, easite, adjacent, grant ([call]: voice, data, allcall,
 * interconnect or test), login or other ([name]); the fields each one carries, the rest 0 or false.
 */
class EdacsEvent(val kind: String, val name: String = "", val site: Int = 0, val ccLcn: Int = 0, val priority: Int = 0, val failsoft: Boolean = false, val aux: Boolean = false,
                 val scat: Boolean = false, val sysId: Int = 0, val area: Int = 0, val lcn: Int = 0, val index: Int = 0, val call: String = "", val group: Boolean = false,
                 val tg: Int = 0, val src: Int = 0, val digital: Boolean = false, val emergency: Boolean = false, val update: Boolean = false)

/**
 * The control channel receiver on a channel's complex baseband at [fs] (48 kS/s or more: a 9600 bit/s channel is
 * wider than the narrow channels' filter), for one bit rate: the FM discriminator, a moving average a bit long, the
 * clock pulled to the zero crossings, the sync searched at every bit (three errors at most, either polarity), then the
 * frame's 240 bits.
 */
class EdacsRx(val fs: Double, val baud: Int) {
    var onFrame: (EdacsFrame) -> Unit = {}
    /** Frames whose two messages passed their checks, and syncs seen. */
    var good = 0; private set
    var syncs = 0; private set
    private var pi = 0.0; private var pq = 0.0; private var dc = 0.0; private var ph = 0.0; private var last = 0; private var center = 0.0
    private val sps = fs / baud
    private val hist = DoubleArray(max(1, (sps * 0.7).roundToInt())); private var hp = 0; private var hs = 0.0
    private val ring = IntArray(512); private var n = 0L; private var hi = 0; private var lo = 0; private var take = -1L; private var inv = 0
    private var disc = FloatArray(0)
    /** Complex baseband: its discriminator, then [pushDisc]. */
    fun push(zi: FloatArray, zq: FloatArray, m: Int) {
        if (disc.size < m) disc = FloatArray(m)
        for (k in 0 until m) { val i = zi[k].toDouble(); val q = zq[k].toDouble(); disc[k] = atan2(q * pi - i * pq, i * pi + q * pq).toFloat(); pi = i; pq = q }
        pushDisc(disc, m)
    }
    /** Discriminator samples (radians a sample) at [fs]. */
    fun pushDisc(disc: FloatArray, m: Int) {
        val len = hist.size; val half = sps / 2
        for (k in 0 until m) {
            val f = disc[k].toDouble()
            hs += f - hist[hp]; hist[hp] = f; if (++hp >= len) hp = 0
            val v = hs / len; dc += (v - dc) / (sps * 300); val x = v - dc
            val sg = if (x > 0) 1 else -1
            if (sg != last) { var e = ph; if (e > half) e -= sps; ph -= 0.1 * e; last = sg }
            val was = ph; ph += 1
            if (was < half && ph >= half) center = x
            if (ph >= sps) { ph -= sps; bit(if (center > 0) 1 else 0) }
        }
    }
    private fun bit(v: Int) {
        val r = ring.size; ring[(n % r).toInt()] = v; n++
        hi = ((hi shl 1) or (lo ushr 31)) and 0xffff; lo = (lo shl 1) or v
        if (take >= 0) {
            if (n < take) return
            val b = IntArray(240) { ring[((n - 240 + it) % r).toInt()] xor inv }
            take = -1
            val m1 = Edacs.vote(b, 0); val m2 = Edacs.vote(b, 120)
            if (m1 >= 0 && m2 >= 0) { good++; onFrame(EdacsFrame(m1, m2, baud)) }
            return
        }
        if (n < 48) return
        fun e(h: Int, l: Int) = Integer.bitCount(h and 0xffff) + Integer.bitCount(l)
        val d = e(hi xor Edacs.SYNC_HI, lo xor Edacs.SYNC_LO); val di = e(hi xor Edacs.SYNC_HI.inv(), lo xor Edacs.SYNC_LO.inv())
        if (d > 3 && di > 3) return
        syncs++; inv = if (d <= 3) 0 else 1; take = n + 240
    }
}
