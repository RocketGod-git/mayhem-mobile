package com.rocketgod.mayhem.core.fleet

import com.rocketgod.mayhem.core.ham.ambeFecErrs
import com.rocketgod.mayhem.core.ham.rW
import com.rocketgod.mayhem.core.ham.rX
import com.rocketgod.mayhem.core.ham.rY
import com.rocketgod.mayhem.core.ham.rZ

/**
 * NXDN Type-1 "Scrambler" voice/data encryption (NXDN cipher type 1), receive/research only. Kotlin port of
 * web/src/nxdnscrambler.ts.
 *
 * An additive stream cipher: a 15-bit LFSR seeded by a 15-bit scrambling key (0..32767) produces one keystream bit
 * per step, XORed onto the traffic content (the AMBE voice bits, or the user-data octets). Scramble and descramble
 * are the same XOR. The whole key is only 15 bits, so a passive receiver recovers it by exhaustive search in
 * milliseconds. NOT the unkeyed frame whitening of 4.6 (nxdnScrambler in Nxdn.kt); this is the keyed privacy option.
 *
 * Clean-room (GopherTrunk's provisional model): 15-bit Fibonacci LFSR, taps at bits 14 and 13, output the MSB. The
 * tap mask is a parameter so a real known-key capture can pin it later; the recover-and-decode proof holds for
 * whatever the true taps are, since encryption and the brute-force use the same generator.
 */

/** Default feedback tap mask: bits 14 and 13 set (x^15 + x^14 + 1), the GopherTrunk working model. */
const val NXDN_SCRAMBLER_TAPS = (1 shl 14) or (1 shl 13)
/** The 15-bit key space. */
const val NXDN_SCRAMBLER_KEYS = 1 shl 15
/** The fewest AMBE voice frames the crack needs before it commits (the C0 Golay check is linear; see nxdnCrackKey). */
const val NXDN_CRACK_MIN_FRAMES = 8

/** The NXDN Type-1 scrambler keystream: a 15-bit LFSR. Each step outputs the MSB, then shifts left with the XOR of
 *  the tapped bits fed into bit 0. Key 0 yields an all-zero keystream (the "clear" degenerate case). */
fun nxdnScramblerKeystream(key: Int, n: Int, taps: Int = NXDN_SCRAMBLER_TAPS): IntArray {
    var state = key and 0x7fff
    val out = IntArray(n)
    for (i in 0 until n) {
        out[i] = (state shr 14) and 1
        var fb = 0
        for (b in 0 until 15) if (((taps shr b) and 1) != 0) fb = fb xor ((state shr b) and 1)
        state = ((state shl 1) or fb) and 0x7fff
    }
    return out
}

/** XOR [n] keystream bits (from [key]) onto [bits] starting at [from], one array element per bit. In place. */
fun nxdnScramblerXorBits(bits: IntArray, from: Int, n: Int, key: Int, taps: Int = NXDN_SCRAMBLER_TAPS) {
    val ks = nxdnScramblerKeystream(key, n, taps)
    for (i in 0 until n) bits[from + i] = (bits[from + i] xor ks[i]) and 1
}

/** XOR the scrambler keystream onto a run of bytes (NXDN data-call octets), MSB first within each byte. New array. */
fun nxdnScramblerXorBytes(data: IntArray, key: Int, taps: Int = NXDN_SCRAMBLER_TAPS): IntArray {
    val ks = nxdnScramblerKeystream(key, data.size * 8, taps)
    val out = IntArray(data.size)
    for (i in data.indices) {
        var b = data[i] and 0xff
        for (bit in 0 until 8) b = b xor (ks[i * 8 + bit] shl (7 - bit))
        out[i] = b and 0xff
    }
    return out
}

/**
 * Brute-force the NXDN scrambler key from the decoded voice channel halves (each a 144-bit EHR half carrying two
 * 72-bit AMBE frames, or a single 72-bit frame; one array element per bit). Each candidate key descrambles every
 * frame, which is de-interleaved into the four AMBE+2 code words and scored by the real C0/C1 Golay(23,12) FEC
 * (ambeFecErrs). The right key leaves every frame bit-perfect (total weight 0); a wrong one scrambles C0/C1 into
 * errors. The C0 Golay check is linear, so a single frame leaves hundreds of FEC-clean keys; the count is reliably
 * unique by NXDN_CRACK_MIN_FRAMES. With fewer frames, or when more than one key survives with zero errors, it
 * declines (returns -1) so a false key is never committed. 32768 candidates, a few ms.
 */
fun nxdnCrackKey(halves: List<IntArray>, taps: Int = NXDN_SCRAMBLER_TAPS): Int {
    val list = halves.filter { it.size >= 72 }
    // each 144-bit half carries two 72-bit AMBE frames, at keystream offsets 0 and 72
    val frameH = ArrayList<IntArray>(); val frameOff = ArrayList<Int>()
    for (h in list) { frameH.add(h); frameOff.add(0); if (h.size >= 144) { frameH.add(h); frameOff.add(72) } }
    if (frameH.size < NXDN_CRACK_MIN_FRAMES) return -1
    val fr = arrayOf(IntArray(24), IntArray(24), IntArray(24), IntArray(24))
    var best = -1; var bestErr = Int.MAX_VALUE; var zeros = 0
    for (key in 1 until NXDN_SCRAMBLER_KEYS) {
        val ks = nxdnScramblerKeystream(key, 144, taps)
        var tot = 0; var broke = false
        for (k in frameH.indices) {
            val h = frameH[k]; val off = frameOff[k]
            for (row in fr) row.fill(0)
            for (i in 0 until 36) {
                fr[rW[i]][rX[i]] = (h[off + 2 * i] xor ks[off + 2 * i]) and 1
                fr[rY[i]][rZ[i]] = (h[off + 2 * i + 1] xor ks[off + 2 * i + 1]) and 1
            }
            tot += ambeFecErrs(fr)
            if (tot > bestErr) { broke = true; break }
        }
        if (broke) continue
        if (tot < bestErr) { bestErr = tot; best = key; zeros = if (tot == 0) 1 else 0 }
        else if (tot == bestErr && tot == 0) zeros++
    }
    return if (bestErr == 0 && zeros == 1) best else -1
}
