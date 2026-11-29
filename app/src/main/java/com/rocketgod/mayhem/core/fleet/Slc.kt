package com.rocketgod.mayhem.core.fleet

/**
 * DMR Short Link Control: what a base station puts in the CACH of every burst between the access type bits (ETSI TS
 * 102 361-1 7.1.4 and 9.3.6, TS 102 361-2 7.1.3). The same as the web app's slc.ts.
 *
 * Each CACH carries 7 TACT bits (access type, slot, LCSS, Hamming(7,4)) and 17 payload bits. Four payloads, first
 * (LCSS 1), two continuations (3) and last (2), make 68 bits; bit i of the block is bit (4 i) mod 67 of what was sent
 * (bit 67 stays). The block is three rows of Hamming(17,12,3) and a column parity row; the rows' 36 data bits are a
 * 28-bit Short LC and its CRC-8 (x^8 + x^2 + x + 1).
 *
 * Opcodes read (the ETSI ones and the vendor ones as DSD-FME's dmr_flco.c reads them; none of the vendor ones is
 * documented by its maker):
 *  - 1 activity update (what each slot carries, and the hash of its address); 2 and 3 system parameters on a control
 *    and on a payload channel (the 14-bit system identity code: model, network, site);
 *  - 9 and A: Motorola Connect Plus, a traffic and a control channel, its network and site;
 *  - E: Motorola Capacity Max activity update (the target being served);
 *  - F: Motorola Capacity Plus, its site (Linked Capacity Plus numbers its sites) and the rest channel;
 *  - 8: Hytera XPT, the free repeater, and the priority repeater with its talkgroup hash.
 */
class Slc(val op: Int, var name: String, val bits: IntArray) {
    var text = ""
    /** System parameters: model, network and site (site counted from 1), registration, the common slot counter. */
    var model: String? = null; var net: Int? = null; var site: Int? = null; var sysCode: Int? = null
    /** The vendor systems: "CONNECT PLUS", "CAPACITY MAX", "CAPACITY PLUS", "XPT", and what they carry. */
    var vendor: String? = null; var rest: Int? = null; var free: Int? = null; var target: Int? = null; var control: Boolean? = null
    /** Activity update: per slot, what it carries ("" idle) and the 8-bit hash of its address. */
    var act: List<SlcAct>? = null
}
data class SlcAct(val what: String, val hash: Int)

object Slcs {
    /** The TACT bits' places in the 24-bit CACH; the payload bits are the 17 others, in order. */
    internal val TACT_POS = intArrayOf(0, 4, 8, 12, 14, 18, 22)
    internal val PAYLOAD_POS = (0 until 24).filter { it !in TACT_POS }.toIntArray()

    /** Hamming(17,12,3) parity of a row's 12 data bits, as the five bits 12..16 (TS 102 361-1 B.3.2). */
    private fun h17(d: IntArray, o: Int = 0): IntArray {
        fun x(i: Int) = d[o + i]
        return intArrayOf(x(0) xor x(1) xor x(2) xor x(3) xor x(6) xor x(7) xor x(9), x(0) xor x(1) xor x(2) xor x(3) xor x(4) xor x(7) xor x(8) xor x(10),
            x(1) xor x(2) xor x(3) xor x(4) xor x(5) xor x(8) xor x(9) xor x(11), x(0) xor x(1) xor x(4) xor x(5) xor x(7) xor x(10),
            x(0) xor x(1) xor x(2) xor x(5) xor x(6) xor x(8) xor x(11))
    }
    private fun syn(r: IntArray): Int { val p = h17(r); var s = 0; for (i in 0 until 5) if (p[i] != (r[12 + i] and 1)) s = s or (1 shl i); return s }
    /** The syndrome of a one-bit error at each of the 17 places. */
    private val SYN_AT: Map<Int, Int> = HashMap<Int, Int>().also { t -> for (i in 0 until 17) { val r = IntArray(17); r[i] = 1; t[syn(r)] = i } }
    /** A row checked and a single error corrected in place; false when it cannot be. */
    internal fun fixRow(r: IntArray): Boolean { val s = syn(r); if (s == 0) return true; val at = SYN_AT[s] ?: return false; r[at] = r[at] xor 1; return true }

    fun crc8(bits: IntArray, n: Int): Int {
        var c = 0
        for (i in 0 until n) { val fb = (bits[i] and 1) xor ((c shr 7) and 1); c = (c shl 1) and 0xff; if (fb != 0) c = c xor 0x07 }
        return c
    }

    private val MODELS = arrayOf("TINY", "SMALL", "LARGE", "HUGE"); private val NET_BITS = intArrayOf(9, 7, 4, 2)
    private val ACT = mapOf(0 to "", 2 to "group CSBK", 3 to "individual CSBK", 8 to "group voice", 9 to "individual voice", 10 to "individual data", 11 to "group data", 12 to "group emergency", 13 to "individual emergency")

    /** A Short LC's 28 bits to what they say. */
    fun parse(bits: IntArray): Slc {
        fun f(from: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = v * 2 + (bits[from + i] and 1); return v }
        val op = f(0, 4); val s = Slc(op, "SHORT LC ${op.toString(16).uppercase()}", bits)
        when (op) {
            0 -> s.name = "NULL"
            1 -> {
                s.name = "ACTIVITY UPDATE"
                val act = listOf(SlcAct(ACT[f(4, 4)] ?: "type ${f(4, 4)}", f(12, 8)), SlcAct(ACT[f(8, 4)] ?: "type ${f(8, 4)}", f(20, 8))); s.act = act
                s.text = act.mapIndexed { i, a -> "TS${i + 1} ${a.what.ifEmpty { "idle" }}${if (a.what.isNotEmpty()) " (hash ${a.hash})" else ""}" }.joinToString(" · ")
            }
            2, 3 -> {
                val m = f(4, 2); val nb = NET_BITS[m]; val sb = 12 - nb
                s.name = if (op == 2) "SYSTEM PARAMETERS (CONTROL)" else "SYSTEM PARAMETERS (PAYLOAD)"
                s.model = MODELS[m]; s.net = f(6, nb); s.site = f(6 + nb, sb) + 1; s.sysCode = f(4, 14)
                s.text = "${s.model} network ${s.net} site ${s.site}${if (op == 2) " · registration ${if (f(18, 1) != 0) "required" else "not required"} · slot counter ${f(19, 9)}" else ""}"
            }
            9, 10 -> {
                s.vendor = "CONNECT PLUS"; s.control = op == 10; s.net = f(8, 8); s.site = f(16, 8)
                s.name = if (op == 10) "CONNECT PLUS CONTROL CHANNEL" else "CONNECT PLUS TRAFFIC CHANNEL"; s.text = "network ${s.net} site ${s.site}"
            }
            14 -> { s.vendor = "CAPACITY MAX"; s.target = f(4, 24); s.name = "CAPACITY MAX ACTIVITY"; s.text = "target ${s.target}" }
            15 -> { s.vendor = "CAPACITY PLUS"; s.rest = f(16, 4); s.site = f(22, 3); s.name = "CAPACITY PLUS SITE"; s.text = "site ${s.site} · rest channel ${s.rest}" }
            8 -> {
                s.vendor = "XPT"; s.free = f(12, 4); s.rest = f(16, 4); s.name = "XPT FREE REPEATER"
                s.text = "free repeater ${s.free}${if (s.rest != 0) " · priority repeater ${s.rest} (hash ${f(20, 8)})" else ""}"
            }
        }
        return s
    }

    /** A Short LC as sent, for the tests' transmitter: the four 17-bit CACH payloads (LCSS 1, 3, 3, 2). */
    fun encode(data28: IntArray): List<IntArray> {
        val d = IntArray(36); for (i in 0 until 28) d[i] = data28[i] and 1
        val c = crc8(d, 28); for (i in 0 until 8) d[28 + i] = (c shr (7 - i)) and 1
        val blk = IntArray(68)
        for (r in 0 until 3) { val p = h17(d, r * 12); for (i in 0 until 12) blk[r * 17 + i] = d[r * 12 + i]; for (i in 0 until 5) blk[r * 17 + 12 + i] = p[i] }
        for (i in 0 until 17) blk[51 + i] = blk[i] xor blk[17 + i] xor blk[34 + i]
        val raw = IntArray(68); for (i in 0 until 67) raw[(i * 4) % 67] = blk[i]; raw[67] = blk[67]
        return (0 until 4).map { j -> raw.copyOfRange(j * 17, j * 17 + 17) }
    }
    /** A whole 24-bit CACH from its TACT fields and a 17-bit payload. */
    fun cachOf(at: Int, slot: Int, lcss: Int, payload: IntArray): IntArray {
        val c = IntArray(24); val t = Codes.tactEncode(at, slot, lcss)
        TACT_POS.forEachIndexed { i, p -> c[p] = t[i] }
        PAYLOAD_POS.forEachIndexed { i, p -> c[p] = payload[i] and 1 }
        return c
    }
}

/** Short LCs put together from a base station's CACHs, one burst at a time. */
class SlcAssembler {
    var onSlc: (Slc) -> Unit = {}
    /** Short LCs through their checks. */
    var good = 0; private set
    private var parts = ArrayList<IntArray>()
    fun push(cach: IntArray) {
        val t = Slcs.TACT_POS.map { cach[it] and 1 }; val lcss = (t[2] shl 1) or t[3]
        val e = Codes.tactEncode(t[0], t[1], lcss)
        if (e.indices.any { e[it] != t[it] }) { parts = ArrayList(); return }
        val pay = IntArray(17) { cach[Slcs.PAYLOAD_POS[it]] and 1 }
        if (lcss == 0) return
        if (lcss == 1) { parts = arrayListOf(pay); return }
        if (parts.isEmpty()) return
        parts.add(pay)
        if (lcss == 3) { if (parts.size > 3) parts = ArrayList(); return }
        val got = parts; parts = ArrayList()
        if (got.size != 4) return
        val raw = IntArray(68); got.forEachIndexed { j, p -> p.copyInto(raw, j * 17) }
        val blk = IntArray(68); for (i in 0 until 67) blk[i] = raw[(i * 4) % 67]; blk[67] = raw[67]
        val rows = (0 until 3).map { r -> blk.copyOfRange(r * 17, r * 17 + 17) }
        if (!rows.all { Slcs.fixRow(it) }) return
        val d = IntArray(36); rows.forEachIndexed { k, r -> r.copyInto(d, k * 12, 0, 12) }
        var c = 0; for (i in 0 until 8) c = c * 2 + d[28 + i]
        if (Slcs.crc8(d, 28) != c) return
        val s = Slcs.parse(d.copyOfRange(0, 28))
        if (s.op == 0) return
        good++; onSlc(s)
    }
}
