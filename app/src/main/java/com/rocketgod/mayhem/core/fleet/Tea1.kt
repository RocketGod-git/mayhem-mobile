package com.rocketgod.mayhem.core.fleet

/**
 * TEA1 key stream generator (TETRA air interface encryption, TEA set A), receive/research only.
 *
 * TEA1 is the export-grade TETRA cipher. Its 80-bit cipher key is passed through a key-register initialization that
 * collapses it to a 32-bit register before any keystream is produced (tea1InitKeyRegister). That compression is the
 * deliberate weakening behind CVE-2022-24402 (Midnight Blue, TETRA:BURST, USENIX Security 2023): the keystream
 * depends on the key only through those 32 bits, so the effective key space is 2^32 and can be searched exhaustively.
 * TEA2 and TEA3 do not have this reduction and are NOT broken this way.
 *
 * Clean-room Kotlin port of web/src/tea1.ts, written against the public (Midnight Blue "TETRA_crypto", Apache-2.0;
 * cryptomuseum.com) description. The register math is done in two 32-bit halves (Int) rather than Long so the
 * brute-force search runs fast; tea1Inner is the hot path.
 */

private val SBOX = intArrayOf(
    0x9B, 0xF8, 0x3B, 0x72, 0x75, 0x62, 0x88, 0x22, 0xFF, 0xA6, 0x10, 0x4D, 0xA9, 0x97, 0xC3, 0x7B,
    0x9F, 0x78, 0xF3, 0xB6, 0xA0, 0xCC, 0x17, 0xAB, 0x4A, 0x41, 0x8D, 0x89, 0x25, 0x87, 0xD3, 0xE3,
    0xCE, 0x47, 0x35, 0x2C, 0x6D, 0xFC, 0xE7, 0x6A, 0xB8, 0xB7, 0xFA, 0x8B, 0xCD, 0x74, 0xEE, 0x11,
    0x23, 0xDE, 0x39, 0x6C, 0x1E, 0x8E, 0xED, 0x30, 0x73, 0xBE, 0xBB, 0x91, 0xCA, 0x69, 0x60, 0x49,
    0x5F, 0xB9, 0xC0, 0x06, 0x34, 0x2A, 0x63, 0x4B, 0x90, 0x28, 0xAC, 0x50, 0xE4, 0x6F, 0x36, 0xB0,
    0xA4, 0xD2, 0xD4, 0x96, 0xD5, 0xC9, 0x66, 0x45, 0xC5, 0x55, 0xDD, 0xB2, 0xA1, 0xA8, 0xBF, 0x37,
    0x32, 0x2B, 0x3E, 0xB5, 0x5C, 0x54, 0x67, 0x92, 0x56, 0x4C, 0x20, 0x6B, 0x42, 0x9D, 0xA7, 0x58,
    0x0E, 0x52, 0x68, 0x95, 0x09, 0x7F, 0x59, 0x9C, 0x65, 0xB1, 0x64, 0x5E, 0x4F, 0xBA, 0x81, 0x1C,
    0xC2, 0x0C, 0x02, 0xB4, 0x31, 0x5B, 0xFD, 0x1D, 0x0A, 0xC8, 0x19, 0x8F, 0x83, 0x8A, 0xCF, 0x33,
    0x9E, 0x3A, 0x80, 0xF2, 0xF9, 0x76, 0x26, 0x44, 0xF1, 0xE2, 0xC4, 0xF5, 0xD6, 0x51, 0x46, 0x07,
    0x14, 0x61, 0xF4, 0xC1, 0x24, 0x7A, 0x94, 0x27, 0x00, 0xFB, 0x04, 0xDF, 0x1F, 0x93, 0x71, 0x53,
    0xEA, 0xD8, 0xBD, 0x3D, 0xD0, 0x79, 0xE6, 0x7E, 0x4E, 0x9A, 0xD7, 0x98, 0x1B, 0x05, 0xAE, 0x03,
    0xC7, 0xBC, 0x86, 0xDB, 0x84, 0xE8, 0xD1, 0xF7, 0x16, 0x21, 0x6E, 0xE5, 0xCB, 0xA3, 0x1A, 0xEC,
    0xA2, 0x7D, 0x18, 0x85, 0x48, 0xDA, 0xAA, 0xF0, 0x08, 0xC6, 0x40, 0xAD, 0x57, 0x0D, 0x29, 0x82,
    0x7C, 0xE9, 0x8C, 0xFE, 0xDC, 0x0F, 0x2D, 0x3C, 0x2E, 0xF6, 0x15, 0x2F, 0xAF, 0xE1, 0xEB, 0x3F,
    0x99, 0x43, 0x13, 0x0B, 0xE0, 0xA5, 0x12, 0x77, 0x5D, 0xB3, 0x38, 0xD9, 0xEF, 0x5A, 0x01, 0x70,
)
private val LUT_A = intArrayOf(0xDA86, 0x85E9, 0x29B5, 0x2BC6, 0x8C6B, 0x974C, 0xC671, 0x93E2)
private val LUT_B = intArrayOf(0x85D6, 0x791A, 0xE985, 0xC671, 0x2B9C, 0xEC92, 0xC62B, 0x9C47)

/** A state 16-bit word to a derived byte, one bit at a time (taps on bits 7,0 of the low byte and 1,2 of the high). */
private fun stateWordToByte(w: Int, lut: IntArray): Int {
    var s0 = w and 0xff; var s1 = (w shr 8) and 0xff; var out = 0
    for (i in 0 until 8) {
        val dist = ((s0 shr 7) and 1) or ((s0 shl 1) and 2) or ((s1 shl 1) and 12)
        if ((lut[i] and (1 shl dist)) != 0) out = out or (1 shl i)
        s0 = ((s0 shr 1) or (s0 shl 7)) and 0xff
        s1 = ((s1 shr 1) or (s1 shl 7)) and 0xff
    }
    return out
}

/** A fixed bit re-ordering of one state byte. */
private fun reorderByte(b: Int): Int {
    var o = 0
    o = o or ((b shl 6) and 0x40); o = o or ((b shl 1) and 0x20); o = o or ((b shl 2) and 0x08); o = o or ((b shr 3) and 0x14)
    o = o or ((b shr 2) and 0x01); o = o or ((b shr 5) and 0x02); o = o or ((b shl 4) and 0x80)
    return o and 0xff
}

private val NEWBYTE_A = IntArray(0x10000) { stateWordToByte(it, LUT_A) }
private val NEWBYTE_B = IntArray(0x10000) { stateWordToByte(it, LUT_B) }
private val REORDER = IntArray(0x100) { reorderByte(it) }

/** The expanded 64-bit IV register as two 32-bit halves. */
class Tea1Iv(val hi: Int, val lo: Int)

/**
 * Expand the 32-bit short IV (the TETRA frame numbers, see tetraBuildIv) into the 64-bit IV register, as [hi, lo].
 * Done once per burst, so Long is fine here.
 */
fun tea1ExpandIv(shortIv: Int): Tea1Iv {
    val s = shortIv.toLong() and 0xFFFFFFFFL
    var x = s xor 0x96724FA1L
    x = ((x shl 8) or (x ushr 24)) and 0xFFFFFFFFL          // rotate left 8 (32-bit)
    var iv = (s shl 32) or x                                 // 64-bit
    iv = (iv ushr 8) or (iv shl 56)                          // rotate right 8 (64-bit)
    return Tea1Iv(((iv ushr 32) and 0xFFFFFFFFL).toInt(), (iv and 0xFFFFFFFFL).toInt())
}

/** Initialize the 32-bit key register from the 80-bit (10-byte) cipher key. The entropy-reducing step. */
fun tea1InitKeyRegister(key: IntArray): Int {
    var r = 0
    for (i in 0 until 10) r = (r shl 8) or SBOX[((r ushr 24) xor key[i] xor r) and 0xff]
    return r
}

/**
 * The TEA1 core. [ivHi]/[ivLo] are the 64-bit IV register (from tea1ExpandIv); [keyReg] is the 32-bit key register
 * (from tea1InitKeyRegister, or a brute-force candidate). Writes [n] keystream bytes (0..255) to [out].
 * 54 warm-up rounds before the first output byte, 19 between each byte after (per the public reference).
 */
fun tea1Inner(ivHi: Int, ivLo: Int, keyReg: Int, n: Int, out: IntArray) {
    var hi = ivHi; var lo = ivLo; var kr = keyReg
    var skip = 54
    for (i in 0 until n) {
        for (j in 0 until skip) {
            val sb = SBOX[((kr ushr 24) xor kr) and 0xff]            // key-register non-linear feedback
            kr = (kr shl 8) or sb
            val mix = NEWBYTE_A[(lo ushr 8) and 0xffff]              // bits 8..23 of the IV register
            val d56 = NEWBYTE_B[(hi ushr 8) and 0xffff]             // bits 40..55
            val re4 = REORDER[hi and 0xff]                          // bits 32..39
            val nb = (d56 xor (hi ushr 24) xor re4 xor sb) and 0xff // new low byte, bits 56..63 mixed in
            val newHi = ((hi shl 8) or (lo ushr 24)) xor mix        // reg<<8, mix xored at bit 32
            val newLo = (lo shl 8) or nb                            // new byte at bit 0
            hi = newHi; lo = newLo
        }
        out[i] = (hi ushr 24) and 0xff
        skip = 19
    }
}

/** Full TEA1: from the 32-bit short IV and the 10-byte key to [n] keystream bytes. */
fun tea1(shortIv: Int, key: IntArray, n: Int): IntArray {
    val iv = tea1ExpandIv(shortIv)
    val out = IntArray(n)
    tea1Inner(iv.hi, iv.lo, tea1InitKeyRegister(key), n, out)
    return out
}

/**
 * Build the 32-bit short IV from the TETRA frame numbers (hyperframe, multiframe 1..60, frame 1..18, timeslot 1..4,
 * direction 0 downlink / 1 uplink). All observable by a passive receiver.
 */
fun tetraBuildIv(hn: Int, mn: Int, fn: Int, tn: Int, dir: Int): Int =
    (tn - 1) or (fn shl 2) or (mn shl 7) or ((hn and 0x7fff) shl 13) or (dir shl 28)

/** XOR [n] bits of TEA1 keystream (bytes, MSB first) onto [bits] starting at [from]. Same op for encrypt/decrypt. */
fun tea1XorBits(bits: IntArray, from: Int, n: Int, ks: IntArray) {
    for (i in 0 until n) {
        val kb = (ks[i ushr 3] ushr (7 - (i and 7))) and 1
        bits[from + i] = (bits[from + i] xor kb) and 1
    }
}
