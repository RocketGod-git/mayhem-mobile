package com.rocketgod.mayhem.core.fleet

/**
 * P25 ADP (Motorola Advanced Digital Privacy, algorithm ID 0xAA), receive/research only. Kotlin port of
 * web/src/p25adp.ts.
 *
 * Plain RC4 keyed with a 40-bit (5-byte) user key concatenated with the first 8 bytes of the per-call Message
 * Indicator, first 256 keystream bytes discarded, the rest XORed onto the IMBE voice bits of each LDU. The MI is
 * sent in clear (Reed-Solomon protected) in the HDU and every LDU2 encryption sync, so a passive receiver reads it
 * off the air. The only secret is the 40-bit key; 2^40 is brute-forceable off-device but too large for an on-device
 * search, so ADP stays a manual-key decrypt here.
 *
 * Clean-room: the RC4 core matches RFC 6229; the ADP construction (key || MI, drop 256) is the OP25/DSD reference.
 */

/** RC4 (ARC4) state: the key-scheduled 256-byte permutation plus the two stream indices. */
class Rc4(val s: IntArray, var i: Int, var j: Int)

/** RC4 key schedule (KSA): build the permutation from [key] (byte values). */
fun rc4Init(key: IntArray): Rc4 {
    val s = IntArray(256) { it }
    var j = 0; val klen = key.size
    for (i in 0 until 256) {
        j = (j + s[i] + (key[i % klen] and 0xff)) and 0xff
        val t = s[i]; s[i] = s[j]; s[j] = t
    }
    return Rc4(s, 0, 0)
}

/** RC4 PRGA: pull [n] keystream bytes, advancing the state. */
fun rc4Keystream(r: Rc4, n: Int): IntArray {
    val out = IntArray(n); val s = r.s
    var i = r.i; var j = r.j
    for (k in 0 until n) {
        i = (i + 1) and 0xff
        j = (j + s[i]) and 0xff
        val t = s[i]; s[i] = s[j]; s[j] = t
        out[k] = s[(s[i] + s[j]) and 0xff]
    }
    r.i = i; r.j = j
    return out
}

/** Discard [n] keystream bytes (the ADP warm-up skips 256). */
fun rc4Discard(r: Rc4, n: Int) {
    val s = r.s; var i = r.i; var j = r.j
    for (k in 0 until n) {
        i = (i + 1) and 0xff
        j = (j + s[i]) and 0xff
        val t = s[i]; s[i] = s[j]; s[j] = t
    }
    r.i = i; r.j = j
}

/** How many keystream bytes ADP throws away before use. */
const val ADP_DROP = 256
/** ADP's algorithm ID in the P25 encryption sync. */
const val ADP_ALGID = 0xAA

/** The ADP RC4 key: 5 key bytes followed by the first 8 MI bytes (a 13-byte RC4 key). */
fun adpRc4Key(key5: IntArray, mi: IntArray): IntArray {
    val k = IntArray(13)
    for (i in 0 until 5) k[i] = key5[i] and 0xff
    for (i in 0 until 8) k[5 + i] = mi[i] and 0xff
    return k
}

/** The ADP keystream for one call: RC4 over (key5 || MI), the first ADP_DROP bytes discarded, then [n] bytes. */
fun adpKeystream(key5: IntArray, mi: IntArray, n: Int): IntArray {
    val r = rc4Init(adpRc4Key(key5, mi))
    rc4Discard(r, ADP_DROP)
    return rc4Keystream(r, n)
}

/** XOR [data] with the ADP keystream (key5 || MI, drop 256). New array; encryption and decryption are one call. */
fun adpXor(data: IntArray, key5: IntArray, mi: IntArray): IntArray {
    val ks = adpKeystream(key5, mi, data.size)
    return IntArray(data.size) { (data[it] xor ks[it]) and 0xff }
}
