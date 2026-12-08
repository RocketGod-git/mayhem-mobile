package com.rocketgod.mayhem.core.analyzer

/*
 * Data whitening: many packet radios XOR their payload with a pseudo-random sequence before sending it, so long
 * runs of equal bits never reach the air. Reading such a packet, the bits after the sync word look random from
 * frame to frame even where the data is fixed; XORed with the same sequence again they read plainly.
 *
 *  - PN9, as the TI CC1101 and the Silicon Labs Si443x whiten: a 9-bit LFSR, x^9 + x^5 + 1, started at all ones
 *    (0x1FF). Each byte of the sequence is the register's low 8 bits; the register then steps 8 times, each step
 *    shifting right and feeding bit 0 XOR bit 5 in at bit 8. The sequence starts FF E1 1D 9A ED 85 33 24. Bytes
 *    go out most significant bit first, so it is XORed onto the bits in that order, starting at the first bit
 *    after the sync word.
 *  - CCITT 7-bit: the x^7 + x^4 + 1 scrambler, bit by bit from a register of all ones (0x7F): each step the
 *    output is bit 6 XOR bit 3, which is shifted in at bit 0.
 *
 * Twin of web/src/dsp/analyzer/whiten.ts and Whiten.swift.
 */

enum class Whitening(val key: String) {
    PN9("pn9"), CCITT7("ccitt7");
    companion object { fun of(key: String?): Whitening? = entries.firstOrNull { it.key == key } }
}
val WHITENINGS: List<Whitening> = Whitening.entries

/** The first `n` bytes of the PN9 sequence from `seed`. */
fun pn9Bytes(n: Int, seed: Int = 0x1ff): IntArray {
    val out = IntArray(n)
    var s = seed and 0x1ff
    for (i in 0 until n) {
        out[i] = s and 0xff
        for (k in 0 until 8) { val b = (s xor (s shr 5)) and 1; s = (s shr 1) or (b shl 8) }
    }
    return out
}

/** The sequence as bits ('0'/'1'), `n` of them, most significant bit of each byte first. */
fun whitenBits(kind: Whitening, n: Int): String {
    val out = StringBuilder(n)
    if (kind == Whitening.PN9) {
        for (b in pn9Bytes((n + 7) / 8)) out.append(Integer.toBinaryString(b).padStart(8, '0'))
        return out.substring(0, n)
    }
    var s = 0x7f
    for (i in 0 until n) { val o = ((s shr 6) xor (s shr 3)) and 1; s = ((s shl 1) or o) and 0x7f; out.append(if (o != 0) '1' else '0') }
    return out.toString()
}

/** Bits with the sequence XORed on from bit `from` (whitening and dewhitening are the same operation). */
fun dewhiten(bits: String, kind: Whitening, from: Int): String {
    if (from < 0 || from >= bits.length) return bits
    val seq = whitenBits(kind, bits.length - from)
    val out = StringBuilder(bits.length)
    out.append(bits, 0, from)
    for (i in from until bits.length) out.append(if (bits[i] == seq[i - from]) '0' else '1')
    return out.toString()
}

/**
 * Where a frame's whitened part may start: after its training run (alternating bits from the start, 16 or more) and
 * a sync word of 16 or 32 bits. Where the run ends is not certain by one bit: when the preamble's last bit and the
 * sync's first differ, the sync's first bit carries the alternation on (0xAA then 0xD3: …1010 1101…), so the run
 * seems to end a bit late. The places in order: run end + 16, run end - 1 + 16, run end + 32, run end - 1 + 32, or,
 * when the frame is a whole number of bytes from run end - 1 (a sync word and its packet are whole bytes), the
 * run end - 1 places first. Frames without a training run: after 16 or 32 bits.
 */
fun whitenStarts(bits: String): List<Int> {
    var e = 1
    while (e < bits.length && bits[e] != bits[e - 1]) e++
    val early = (bits.length - (e - 1)) % 8 == 0
    val c = if (e < 16) listOf(16, 32) else if (early) listOf(e + 15, e + 16, e + 31, e + 32) else listOf(e + 16, e + 15, e + 32, e + 31)
    return c.filter { it < bits.length }
}

/** The first of those places (what AUTO uses). */
fun whitenStart(bits: String): Int = whitenStarts(bits).firstOrNull() ?: bits.length
