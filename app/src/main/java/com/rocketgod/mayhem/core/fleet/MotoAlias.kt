package com.rocketgod.mayhem.core.fleet

/**
 * Motorola P25 talker alias: the name a radio sends for itself, carried under Motorola's manufacturer ID (0x90).
 *
 * Phase 1 sends it in voice link control words: a header (opcode 0x15) naming the talkgroup, how many data blocks
 * follow and a 4-bit sequence number, then data blocks (opcode 0x17) of 44 bits each. Phase 2 sends it as MAC
 * messages: a header (0x91, 17 octets) that already carries the first 64 bits, then data blocks (0x95, 17 octets)
 * of 100 bits each. Put together, the bits are
 *
 *    WACN (20) · system (12) · unit (24) · encoded text (16 per character) · CRC-16 (16) · zero padding
 *
 * The CRC is CRC-16/GSM (polynomial 0x1021, start 0, result inverted) over the octets before it. The text is
 * obscured octet by octet with a running 16-bit state, a fixed substitution table and a multiply by an odd number;
 * undone it is UTF-16 big endian. The layout and the table were published by the SDRTrunk, DSD-FME and OP25 projects
 * (they agree on every value); the code here is our own, the same as the web app's motoalias.ts.
 */
data class MotoAliasText(val text: String, val wacn: Int, val sysId: Int, val unit: Int, val tg: Int, val seq: Int)

/** One received piece of an alias: the header (talkgroup, block count) or data block [n]. */
class MotoAliasPart(val header: Boolean, val tg: Int, val blocks: Int, val n: Int, val seq: Int, val bits: IntArray)

object MotoAlias {
    /** The substitution table, indexed by the encoded octet (a permutation of 0 to 255). */
    val SBOX: IntArray = ("d2f6d42b6349945ea75c7069f708b17d38cfccd8518fd5936af3ef7efb64f435" +
        "2707311487987634ca92331b4f8c094032367712d3c301ab728195c9c0e96552" +
        "24301cdb88e8979d58260439ac2a9eaa25d7ceeb96f50e8ddca92fdd1fea91b7" +
        "d6898bd1b099137ae79ab586ff4685b273dabfd071cb4d801567161a208e453e" +
        "f22e6690748a6f78bb53031168cd4417285f1e8475796e9b2cbe622df17cb883" +
        "d94e6d02613da806b9f89c373a23c150ed9faf3bbd82baa0dfc24722f0eea1fe" +
        "a2105b4857a305607b0df96cb3564cbc29a40fecb6a5a63c7f6bb421adaec4c8" +
        "c55ddee01d194bc60c3f5ac7e15955544a4342e2e3fa00e4e518410b0ae6fcfd").chunked(2).map { it.toInt(16) }.toIntArray()
    private val SBOX_INV = IntArray(256).also { v -> SBOX.forEachIndexed { i, s -> v[s] = i } }

    /** The inverse of an odd number modulo 256 (Newton's iteration doubles the correct low bits each round). */
    private fun inv256(a: Int): Int { var x = a; repeat(3) { x = (x * (2 - a * x)) and 255 }; return x and 255 }

    /** CRC-16/GSM: polynomial 0x1021, start 0, no reflection, result inverted. */
    fun crc16Gsm(b: IntArray, n: Int = b.size): Int {
        var r = 0
        for (i in 0 until n) {
            r = r xor ((b[i] and 255) shl 8)
            repeat(8) { r = if (r and 0x8000 != 0) ((r shl 1) xor 0x1021) and 0xffff else (r shl 1) and 0xffff }
        }
        return r xor 0xffff
    }

    /**
     * The octets of the alias text from their encoded form. The state starts at the number of octets and grows by
     * every encoded octet plus one; each octet is (table(e) minus the state's high octet) times the inverse of its low
     * octet made odd.
     */
    fun unscramble(enc: IntArray): IntArray {
        val out = IntArray(enc.size); var acc = enc.size and 0xffff
        for (i in enc.indices) {
            val k = (acc * 293 + 0x72e9) and 0xffff
            out[i] = ((SBOX[enc[i] and 255] - (k shr 8)) * inv256((k and 255) or 1)) and 255
            acc = (acc + (enc[i] and 255) + 1) and 0xffff
        }
        return out
    }
    /** The reverse (what a radio would send). */
    fun scramble(plain: IntArray): IntArray {
        val out = IntArray(plain.size); var acc = plain.size and 0xffff
        for (i in plain.indices) {
            val k = (acc * 293 + 0x72e9) and 0xffff
            out[i] = SBOX_INV[((plain[i] and 255) * ((k and 255) or 1) + (k shr 8)) and 255]
            acc = (acc + out[i] + 1) and 0xffff
        }
        return out
    }

    /**
     * The alias out of the whole bit string (SUID, text, CRC, padding). The end is the last 16-bit chunk that is not
     * zero; when that fails the check, the CRC itself may be 0x0000 and the next chunk is tried. Null when no length checks.
     */
    fun fromBits(bits: IntArray, tg: Int = 0, seq: Int = 0): MotoAliasText? {
        val chunks = (bits.size - 56) / 16
        if (bits.size < 56 || chunks < 2) return null
        val all = IntArray(7 + 2 * chunks) { i -> var v = 0; for (k in 0 until 8) v = v * 2 + bits.getOrElse(8 * i + k) { 0 }; v }
        var last = 0
        for (c in 0 until chunks) if (all[7 + 2 * c] != 0 || all[8 + 2 * c] != 0) last = c + 1
        for (n in intArrayOf(last, last + 1)) {
            if (n < 2 || n > chunks) continue                   // at least one character and the CRC
            val len = 7 + 2 * (n - 1)
            if (crc16Gsm(all, len) != ((all[len] shl 8) or all[len + 1])) continue
            val plain = unscramble(all.copyOfRange(7, len))
            val sb = StringBuilder(); var i = 0
            while (i + 1 < plain.size) { sb.append(((plain[i] shl 8) or plain[i + 1]).toChar()); i += 2 }
            val text = sb.filter { val c = it.code; !(c <= 0x1f || c in 0x7f..0x9f || c == 0xfffe || c == 0xffff) }.toString().trim()
            if (text.isEmpty()) return null
            return MotoAliasText(text, (all[0] shl 12) or (all[1] shl 4) or (all[2] shr 4), ((all[2] and 15) shl 8) or all[3],
                (all[4] shl 16) or (all[5] shl 8) or all[6], tg, seq)
        }
        return null
    }

    private fun bitsOf(b: IntArray, from: Int, to: Int) = IntArray(to - from) { (b[(from + it) shr 3] shr (7 - ((from + it) and 7))) and 1 }

    /** A Phase 1 link control word (9 octets, already checked): a Motorola alias header or data block, else null. */
    fun lcw(lc: IntArray): MotoAliasPart? {
        if (lc.size < 9 || lc[1] != 0x90) return null
        return when (lc[0] and 0x3f) {
            0x15 -> MotoAliasPart(true, (lc[2] shl 8) or lc[3], lc[4], 0, lc[7] shr 4, IntArray(0))
            0x17 -> MotoAliasPart(false, 0, 0, lc[2], lc[3] shr 4, bitsOf(lc, 28, 72))
            else -> null
        }
    }
    /** A Phase 2 MAC message (opcode octet, MFID, length, ...): a Motorola alias header or data block, else null. */
    fun mac(m: IntArray): MotoAliasPart? {
        if (m.size < 17 || m[1] != 0x90) return null
        return when (m[0]) {
            0x91 -> MotoAliasPart(true, (m[3] shl 8) or m[4], m[5], 0, m[8] shr 4, bitsOf(m, 72, 136))
            0x95 -> MotoAliasPart(false, 0, 0, m[3], m[4] shr 4, bitsOf(m, 36, 136))
            else -> null
        }
    }

    // -------------------------------------------------------------------------------------------- for the tests
    /** The whole payload for a name: SUID, scrambled UTF-16 text, CRC. */
    fun payload(text: String, wacn: Int, sysId: Int, unit: Int): IntArray {
        val plain = IntArray(text.length * 2); text.forEachIndexed { i, ch -> plain[2 * i] = ch.code shr 8; plain[2 * i + 1] = ch.code and 255 }
        val o = (intArrayOf((wacn shr 12) and 255, (wacn shr 4) and 255, ((wacn and 15) shl 4) or ((sysId shr 8) and 15), sysId and 255,
            (unit shr 16) and 255, (unit shr 8) and 255, unit and 255) + scramble(plain))
        val c = crc16Gsm(o)
        return o + intArrayOf(c shr 8, c and 255)
    }
    private fun putBits(dst: IntArray, at: Int, bits: IntArray, from: Int, to: Int) {
        for (i in from until minOf(to, bits.size)) if (bits[i] != 0) { val p = at + i - from; dst[p shr 3] = dst[p shr 3] or (0x80 shr (p and 7)) }
    }
    /** The Phase 1 link control words (header first) that carry [payload]. */
    fun lcws(payload: IntArray, tg: Int, seq: Int): List<IntArray> {
        val bits = bitsOf(payload, 0, payload.size * 8); val n = (bits.size + 43) / 44
        val out = ArrayList<IntArray>()
        out.add(intArrayOf(0x15, 0x90, tg shr 8, tg and 255, n, 1, 0, (seq and 15) shl 4, 0))
        for (k in 1..n) { val w = intArrayOf(0x17, 0x90, k, (seq and 15) shl 4, 0, 0, 0, 0, 0); putBits(w, 28, bits, (k - 1) * 44, k * 44); out.add(w) }
        return out
    }
    /** The Phase 2 MAC messages (header first) that carry [payload]. */
    fun macs(payload: IntArray, tg: Int, seq: Int): List<IntArray> {
        val bits = bitsOf(payload, 0, payload.size * 8); val n = maxOf(1, (bits.size - 64 + 99) / 100)
        val out = ArrayList<IntArray>()
        val h = IntArray(17); intArrayOf(0x91, 0x90, 17, tg shr 8, tg and 255, n, 1, 0, (seq and 15) shl 4).copyInto(h); putBits(h, 72, bits, 0, 64); out.add(h)
        for (k in 1..n) { val w = IntArray(17); intArrayOf(0x95, 0x90, 17, k, (seq and 15) shl 4).copyInto(w); putBits(w, 36, bits, 64 + (k - 1) * 100, 64 + k * 100); out.add(w) }
        return out
    }
}

/**
 * Puts one alias together from its header and data blocks, in any order. A piece with another sequence number starts
 * over. The alias comes out once the header and every block it counts are in and the CRC checks.
 */
class MotoAliasAssembler {
    private var seq = -1; private var head: MotoAliasPart? = null; private val blocks = HashMap<Int, IntArray>()
    fun push(p: MotoAliasPart?): MotoAliasText? {
        if (p == null) return null
        if (p.seq != seq) { seq = p.seq; head = null; blocks.clear() }
        if (p.header) head = p else if (p.n in 1..32) blocks[p.n] = p.bits
        val h = head ?: return null
        if (h.blocks < 1) return null
        val parts = ArrayList<IntArray>(); parts.add(h.bits)
        for (n in 1..h.blocks) parts.add(blocks[n] ?: return null)
        val bits = IntArray(parts.sumOf { it.size }); var o = 0
        for (x in parts) { x.copyInto(bits, o); o += x.size }
        val out = MotoAlias.fromBits(bits, h.tg, h.seq)
        reset()
        return out
    }
    fun reset() { seq = -1; head = null; blocks.clear() }
}
