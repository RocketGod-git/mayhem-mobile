package com.rocketgod.mayhem.core.fleet

/**
 * Clean-room DES (FIPS 46-3) and P25 Phase 1 DES-OFB (ALGID 0x81) keystream. Kotlin port of web/src/p25des.ts.
 *
 * The DES block cipher, the OFB keystream generator a P25 radio runs (IV = first 8 octets of the 72-bit Message
 * Indicator, O_1 = DES(IV), O_{i+1} = DES(O_i)), and the keystream-octet application onto the 88-bit IMBE parameter
 * vector of each voice frame.
 *
 * DES verified bit-exact against the FIPS known-answer vectors; the P25 keystream layout is validated by decrypting
 * the published known-key DES-OFB voice samples and matching the reference audio.
 */

// DES permutation / selection tables
private val DES_IP = intArrayOf(58,50,42,34,26,18,10,2,60,52,44,36,28,20,12,4,62,54,46,38,30,22,14,6,64,56,48,40,32,24,16,8,
    57,49,41,33,25,17,9,1,59,51,43,35,27,19,11,3,61,53,45,37,29,21,13,5,63,55,47,39,31,23,15,7)
private val DES_FP = intArrayOf(40,8,48,16,56,24,64,32,39,7,47,15,55,23,63,31,38,6,46,14,54,22,62,30,37,5,45,13,53,21,61,29,
    36,4,44,12,52,20,60,28,35,3,43,11,51,19,59,27,34,2,42,10,50,18,58,26,33,1,41,9,49,17,57,25)
private val DES_E = intArrayOf(32,1,2,3,4,5,4,5,6,7,8,9,8,9,10,11,12,13,12,13,14,15,16,17,16,17,18,19,20,21,20,21,
    22,23,24,25,24,25,26,27,28,29,28,29,30,31,32,1)
private val DES_P = intArrayOf(16,7,20,21,29,12,28,17,1,15,23,26,5,18,31,10,2,8,24,14,32,27,3,9,19,13,30,6,22,11,4,25)
private val DES_PC1 = intArrayOf(57,49,41,33,25,17,9,1,58,50,42,34,26,18,10,2,59,51,43,35,27,19,11,3,60,52,44,36,
    63,55,47,39,31,23,15,7,62,54,46,38,30,22,14,6,61,53,45,37,29,21,13,5,28,20,12,4)
private val DES_PC2 = intArrayOf(14,17,11,24,1,5,3,28,15,6,21,10,23,19,12,4,26,8,16,7,27,20,13,2,
    41,52,31,37,47,55,30,40,51,45,33,48,44,49,39,56,34,53,46,42,50,36,29,32)
private val DES_SHIFTS = intArrayOf(1,1,2,2,2,2,2,2,1,2,2,2,2,2,2,1)
private val DES_SBOX = arrayOf(
    intArrayOf(14,4,13,1,2,15,11,8,3,10,6,12,5,9,0,7,0,15,7,4,14,2,13,1,10,6,12,11,9,5,3,8,4,1,14,8,13,6,2,11,15,12,9,7,3,10,5,0,15,12,8,2,4,9,1,7,5,11,3,14,10,0,6,13),
    intArrayOf(15,1,8,14,6,11,3,4,9,7,2,13,12,0,5,10,3,13,4,7,15,2,8,14,12,0,1,10,6,9,11,5,0,14,7,11,10,4,13,1,5,8,12,6,9,3,2,15,13,8,10,1,3,15,4,2,11,6,7,12,0,5,14,9),
    intArrayOf(10,0,9,14,6,3,15,5,1,13,12,7,11,4,2,8,13,7,0,9,3,4,6,10,2,8,5,14,12,11,15,1,13,6,4,9,8,15,3,0,11,1,2,12,5,10,14,7,1,10,13,0,6,9,8,7,4,15,14,3,11,5,2,12),
    intArrayOf(7,13,14,3,0,6,9,10,1,2,8,5,11,12,4,15,13,8,11,5,6,15,0,3,4,7,2,12,1,10,14,9,10,6,9,0,12,11,7,13,15,1,3,14,5,2,8,4,3,15,0,6,10,1,13,8,9,4,5,11,12,7,2,14),
    intArrayOf(2,12,4,1,7,10,11,6,8,5,3,15,13,0,14,9,14,11,2,12,4,7,13,1,5,0,15,10,3,9,8,6,4,2,1,11,10,13,7,8,15,9,12,5,6,3,0,14,11,8,12,7,1,14,2,13,6,15,0,9,10,4,5,3),
    intArrayOf(12,1,10,15,9,2,6,8,0,13,3,4,14,7,5,11,10,15,4,2,7,12,9,5,6,1,13,14,0,11,3,8,9,14,15,5,2,8,12,3,7,0,4,10,1,13,11,6,4,3,2,12,9,5,15,10,11,14,1,7,6,0,8,13),
    intArrayOf(4,11,2,14,15,0,8,13,3,12,9,7,5,10,6,1,13,0,11,7,4,9,1,10,14,3,5,12,2,15,8,6,1,4,11,13,12,3,7,14,10,15,6,8,0,5,9,2,6,11,13,8,1,4,10,7,9,5,0,15,14,2,3,12),
    intArrayOf(13,2,8,4,6,15,11,1,10,9,3,14,5,0,12,7,1,15,13,8,10,3,7,4,12,5,6,11,0,14,9,2,7,11,4,1,9,12,14,2,0,6,10,13,15,3,5,8,2,1,14,7,4,10,8,13,15,12,9,0,3,5,6,11),
)

/** Bit i (1-based from the MSB) of a width-bit word. */
private fun desBit(x: Long, i: Int, width: Int): Long = (x ushr (width - i)) and 1L
private fun desPermute(src: Long, table: IntArray, srcWidth: Int): Long {
    var r = 0L
    for (i in table.indices) r = (r shl 1) or desBit(src, table[i], srcWidth)
    return r
}

/** 16 round subkeys (48-bit each) from a 64-bit key (parity bits ignored). */
fun desSubkeys(key: Long): LongArray {
    val k56 = desPermute(key, DES_PC1, 64)
    var c = ((k56 ushr 28) and 0x0fffffffL).toInt()
    var d = (k56 and 0x0fffffffL).toInt()
    val ks = LongArray(16)
    for (r in 0 until 16) {
        val s = DES_SHIFTS[r]
        c = ((c shl s) or (c ushr (28 - s))) and 0x0fffffff
        d = ((d shl s) or (d ushr (28 - s))) and 0x0fffffff
        val cd = (c.toLong() shl 28) or d.toLong()
        ks[r] = desPermute(cd, DES_PC2, 56)
    }
    return ks
}

private fun desFeistel(r: Int, k: Long): Int {
    val er = desPermute(r.toLong() and 0xffffffffL, DES_E, 32) xor k    // 48 bits
    var out = 0
    for (b in 0 until 8) {
        val six = ((er ushr (42 - 6 * b)) and 0x3fL).toInt()
        val row = ((six and 0x20) shr 4) or (six and 1)
        val col = (six shr 1) and 0xf
        out = (out shl 4) or DES_SBOX[b][row * 16 + col]
    }
    return desPermute(out.toLong() and 0xffffffffL, DES_P, 32).toInt()
}

/** Encrypt one 64-bit block under precomputed subkeys. */
fun desEncryptBlock(block: Long, ks: LongArray): Long {
    val ip = desPermute(block, DES_IP, 64)
    var l = (ip ushr 32).toInt()
    var r = (ip and 0xffffffffL).toInt()
    for (round in 0 until 16) { val nl = r; r = l xor desFeistel(r, ks[round]); l = nl }
    val pre = ((r.toLong() and 0xffffffffL) shl 32) or (l.toLong() and 0xffffffffL)    // R||L swap before FP
    return desPermute(pre, DES_FP, 64)
}

private fun desToBig(bytes: IntArray): Long { var v = 0L; for (b in bytes) v = (v shl 8) or (b.toLong() and 0xff); return v }
private fun desToBytes(v: Long, n: Int): IntArray { val o = IntArray(n); var vv = v; for (i in n - 1 downTo 0) { o[i] = (vv and 0xff).toInt(); vv = vv ushr 8 }; return o }

/**
 * P25 DES-OFB keystream: IV = first 8 octets of the MI. Returns [blocks] consecutive 64-bit OFB outputs concatenated
 * as a byte stream (one byte per element). O_1 = DES(IV), O_{i+1} = DES(O_i); the keystream is those outputs in order.
 */
fun desOfbKeystream(key: Long, ivBytes: IntArray, blocks: Int): IntArray {
    val ks = desSubkeys(key)
    val out = IntArray(blocks * 8)
    var o = desToBig(ivBytes.copyOf(8))
    for (i in 0 until blocks) { o = desEncryptBlock(o, ks); val b = desToBytes(o, 8); for (j in 0 until 8) out[i * 8 + j] = b[j] }
    return out
}
