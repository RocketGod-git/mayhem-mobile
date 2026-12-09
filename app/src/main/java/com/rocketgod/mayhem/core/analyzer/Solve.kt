package com.rocketgod.mayhem.core.analyzer

import java.util.Locale

/*
 * Working out an unknown checksum from frames that carry it.
 *
 * The common CRCs and sums are tried first (Fields.kt findCheck, the fast path). When none holds, this solves for
 * one, given where the check sits (byte `at`, 8 or 16 bits wide, either byte order):
 *
 *  - CRC, any polynomial, any start value and final XOR, either bit order. A CRC is linear over GF(2) apart from a
 *    constant that depends only on the start value, the final XOR and the length: so for two frames of the same
 *    length, the XOR of their checks equals the plain CRC (start 0, final XOR 0) of the XOR of their bytes, and the
 *    start value and final XOR cancel. Every polynomial (all 65535 for 16 bits, 255 for 8) is tested on those
 *    differences in both bit orders; the frames' leading bytes that never differ add nothing to a CRC started at 0,
 *    so the polynomial does not depend on where the covered bytes begin. For each polynomial that holds, the start
 *    of the covered bytes and the start value are then looked for: start values 0 and all ones are tried from every
 *    byte, and the final XOR follows from the first frame. A result with a final XOR of 0 or all ones is preferred
 *    (as real protocols use), then the widest coverage. Frames of other lengths must agree too.
 *  - byte sums and XORs plus a constant: SUM-8 (or its negation) and XOR-8 over any run of bytes up to the check.
 *  - a Galois LFSR digest (8-bit): a key register steps through a Galois LFSR with generator g, one step per message
 *    bit (most significant bit first); every 1 bit XORs the current key into the digest; the key steps right, the
 *    generator XORed in when the bit shifted out was 1 (or left, XORed in when the top bit was 1). Any generator and
 *    starting key (65536 pairs, both directions), plus a final XOR from the first frame. The 16-bit digest the same
 *    way with a 16-bit key and generator, its key solved by linear algebra (see solveLfsr16).
 *
 * Without at least two frames that differ there is nothing to solve. With few frames many answers can fit: every
 * one found is returned, and the person is told to capture more.
 *
 * Bytes are IntArrays of 0..255, as Fields.kt keeps them. Twin of web/src/dsp/analyzer/solve.ts and Solve.swift.
 */

class Solved(
    /** "crc", "sum8", "negsum8", "xor8", "lfsr8" or "lfsr16". */
    val kind: String,
    val width: Int,
    val poly: Int,
    val init: Int,
    val xorout: Int,
    val refl: Boolean,
    /** LFSR digest: the starting key, and whether the key steps left. */
    val key: Int = 0,
    val left: Boolean = false,
    /** Bytes [from, to) covered, the check at byte `at`, and its byte order (16-bit). */
    val from: Int,
    val to: Int,
    val at: Int,
    val little: Boolean,
    val name: String,
)

private fun hx(v: Int, w: Int): String = "0x" + Integer.toHexString(v).uppercase(Locale.US).padStart((w + 3) / 4, '0')

/** A CRC over bytes [a, b) with any parameters; reflected input and output when `refl`. */
fun crcAny(bytes: IntArray, a: Int, b: Int, width: Int, poly: Int, init: Int, refl: Boolean, xorout: Int): Int {
    val mask = if (width == 16) 0xffff else 0xff
    var crc = init and mask
    if (!refl) {
        val top = 1 shl (width - 1)
        for (i in a until b) {
            crc = crc xor (bytes[i] shl (width - 8))
            for (k in 0 until 8) crc = (if (crc and top != 0) (crc shl 1) xor poly else crc shl 1) and mask
        }
        return (crc xor xorout) and mask
    }
    // reflected: shift right with the polynomial reversed, which is the same CRC with input and output reflected
    var rp = 0; for (k in 0 until width) if (poly and (1 shl k) != 0) rp = rp or (1 shl (width - 1 - k))
    var r = 0; for (k in 0 until width) if (crc and (1 shl k) != 0) r = r or (1 shl (width - 1 - k))
    crc = r
    for (i in a until b) {
        crc = crc xor bytes[i]
        for (k in 0 until 8) crc = if (crc and 1 != 0) (crc ushr 1) xor rp else crc ushr 1
    }
    return (crc xor xorout) and mask
}

/** The 16-bit Galois LFSR digest over bytes [a, b): as the 8-bit one with a 16-bit key and generator. */
fun lfsrDigest16(bytes: IntArray, a: Int, b: Int, gen: Int, key: Int, left: Boolean): Int {
    var sum = 0; var k = key and 0xffff
    for (i in a until b) {
        for (bit in 7 downTo 0) {
            if ((bytes[i] shr bit) and 1 != 0) sum = sum xor k
            k = if (left) ((k shl 1) xor (if (k and 0x8000 != 0) gen else 0)) and 0xffff else (k shr 1) xor (if (k and 1 != 0) gen else 0)
        }
    }
    return sum
}

/** The 8-bit Galois LFSR digest over bytes [a, b) (see the top of this file). */
fun lfsrDigest8(bytes: IntArray, a: Int, b: Int, gen: Int, key: Int, left: Boolean): Int {
    var sum = 0; var k = key and 0xff
    for (i in a until b) {
        for (bit in 7 downTo 0) {
            if ((bytes[i] shr bit) and 1 != 0) sum = sum xor k
            k = if (left) ((k shl 1) xor (if (k and 0x80 != 0) gen else 0)) and 0xff else (k shr 1) xor (if (k and 1 != 0) gen else 0)
        }
    }
    return sum
}

private fun storedOf(r: IntArray, at: Int, wb: Int, little: Boolean): Int =
    if (wb == 1) r[at] else if (little) r[at] or (r[at + 1] shl 8) else (r[at] shl 8) or r[at + 1]

/**
 * Solve for the check at byte `at` (`width` 8 or 16) over `rows` (each frame's bytes from the data start). Returns
 * every model that holds on every frame, best first: CRCs, then sums and XORs, then LFSR digests. Stops after
 * `limit` CRC polynomials.
 */
fun solveCheck(rows: List<IntArray>, at: Int, width: Int, limit: Int = 12): List<Solved> {
    val wb = width shr 3
    val fit = rows.filter { it.size >= at + wb }
    if (fit.size < 2 || at < 1) return emptyList()
    val out = ArrayList<Solved>()
    for (little in if (wb == 2) listOf(false, true) else listOf(false)) {
        val s = fit.map { storedOf(it, at, wb, little) }
        if (s.all { it == s[0] }) continue
        out.addAll(solveCrc(fit, s, at, width, little, limit))
        if (width == 8) { out.addAll(solveSums(fit, s, at)); out.addAll(solveLfsr(fit, s, at)) }
        else out.addAll(solveLfsr16(fit, s, at, little))
    }
    return out
}

private class Diff(val d: IntArray, val x: Int)

private fun diffsOf(rows: List<IntArray>, s: List<Int>, at: Int): List<Diff> {
    val out = ArrayList<Diff>()
    for (j in 1 until rows.size) {
        val d = IntArray(at)
        var any = false
        for (i in 0 until at) { d[i] = rows[0][i] xor rows[j][i]; if (d[i] != 0) any = true }
        if (any) out.add(Diff(d, s[0] xor s[j]))
    }
    return out
}

private fun solveCrc(rows: List<IntArray>, s: List<Int>, at: Int, width: Int, little: Boolean, limit: Int): List<Solved> {
    val mask = if (width == 16) 0xffff else 0xff; val ones = mask
    // differences between frames of the first frame's length: init and xorout cancel
    val r0 = rows[0]
    val diffs = diffsOf(rows, s, at)
    if (diffs.isEmpty()) return emptyList()
    // the first byte where any frame differs: coverage may start anywhere up to it
    var firstDiff = at
    for (df in diffs) for (i in 0 until at) if (df.d[i] != 0) { firstDiff = minOf(firstDiff, i); break }
    val out = ArrayList<Solved>()
    for (refl in listOf(false, true)) {
        for (poly in 1..mask) {
            if (!diffs.all { crcAny(it.d, 0, at, width, poly, 0, refl, 0) == it.x }) continue
            // where the covered bytes start, the start value, and the final XOR
            var best: Solved? = null; var bestScore = -1
            for (from in firstDiff downTo 0) {
                for (init in listOf(0, ones)) {
                    val xorout = s[0] xor crcAny(r0, from, at, width, poly, init, refl, 0)
                    if (!rows.indices.all { crcAny(rows[it], from, at, width, poly, init, refl, xorout) == s[it] }) continue
                    val nice = if (xorout == 0 || xorout == ones) 2 else 0
                    val score = nice * 1000 + (if (init == ones) 1 else 0) * 500 + (at - from)
                    if (score > bestScore) { bestScore = score; best = Solved("crc", width, poly, init, xorout, refl, from = from, to = at, at = at, little = little, name = "") }
                }
            }
            val b = best ?: continue
            out.add(Solved("crc", width, poly, b.init, b.xorout, refl, from = b.from, to = at, at = at, little = little,
                name = "CRC-$width poly ${hx(poly, width)}, init ${hx(b.init, width)}${if (refl) ", reflected" else ""}, xor ${hx(b.xorout, width)}"))
            if (out.size >= limit) return out
        }
    }
    return out
}

private fun solveSums(rows: List<IntArray>, s: List<Int>, at: Int): List<Solved> {
    val out = ArrayList<Solved>()
    for (from in 0 until at) {
        fun sum(r: IntArray): Int { var v = 0; for (i in from until at) v += r[i]; return v and 0xff }
        fun xor(r: IntArray): Int { var v = 0; for (i in from until at) v = v xor r[i]; return v }
        val c1 = (s[0] - sum(rows[0])) and 0xff
        if (rows.indices.all { ((sum(rows[it]) + c1) and 0xff) == s[it] })
            out.add(Solved("sum8", 8, 0, 0, c1, false, from = from, to = at, at = at, little = false, name = "SUM-8 over bytes $from–${at - 1}${if (c1 != 0) " plus ${hx(c1, 8)}" else ""}"))
        val c2 = (s[0] + sum(rows[0])) and 0xff
        if (rows.indices.all { ((c2 - sum(rows[it])) and 0xff) == s[it] })
            out.add(Solved("negsum8", 8, 0, 0, c2, false, from = from, to = at, at = at, little = false, name = "${hx(c2, 8)} minus SUM-8 over bytes $from–${at - 1}"))
        val c3 = s[0] xor xor(rows[0])
        if (rows.indices.all { (xor(rows[it]) xor c3) == s[it] })
            out.add(Solved("xor8", 8, 0, 0, c3, false, from = from, to = at, at = at, little = false, name = "XOR-8 over bytes $from–${at - 1}${if (c3 != 0) " xor ${hx(c3, 8)}" else ""}"))
    }
    // the widest coverage first
    return out.sortedBy { it.from }.take(6)
}

private fun solveLfsr(rows: List<IntArray>, s: List<Int>, at: Int): List<Solved> {
    val out = ArrayList<Solved>()
    for (left in listOf(false, true)) {
        for (gen in 1 until 256) {
            for (key in 1 until 256) {
                // the digest is linear in the message: the difference of two frames' checks is the digest of their difference
                var ok = true
                var j = 1
                while (j < rows.size && ok) {
                    var d = 0; var k = key
                    for (i in 0 until at) {
                        val x = rows[0][i] xor rows[j][i]
                        for (bit in 7 downTo 0) {
                            if ((x shr bit) and 1 != 0) d = d xor k
                            k = if (left) ((k shl 1) xor (if (k and 0x80 != 0) gen else 0)) and 0xff else (k shr 1) xor (if (k and 1 != 0) gen else 0)
                        }
                    }
                    if (d != (s[0] xor s[j])) ok = false
                    j++
                }
                if (!ok) continue
                val xorout = s[0] xor lfsrDigest8(rows[0], 0, at, gen, key, left)
                out.add(Solved("lfsr8", 8, gen, 0, xorout, false, key, left, 0, at, at, false,
                    "LFSR digest-8, generator ${hx(gen, 8)}, key ${hx(key, 8)}, ${if (left) "shifting left" else "shifting right"}${if (xorout != 0) ", xor ${hx(xorout, 8)}" else ""} over bytes 0–${at - 1}"))
                if (out.size >= 6) return out
            }
        }
    }
    return out
}

/**
 * The 16-bit LFSR digest: 65535 generators each way are too many keys to try one by one (2^32 pairs), but for one
 * generator the digest is linear in the starting key: the digest of a message is the XOR of the key register's
 * values at its 1 bits, and each of those is a fixed linear map of the starting key. So for each generator the
 * digest of the first difference is worked out for each of the 16 single-bit keys (the columns of a 16 x 16 matrix
 * over GF(2)); a generator for which no key gives the wanted value is dropped at once. For the rest, every
 * difference's matrix is stacked and the key solved by elimination, then checked on every difference; the final XOR
 * follows from the first frame. Covers bytes 0..at-1; at most 6 found.
 */
private fun solveLfsr16(rows: List<IntArray>, s: List<Int>, at: Int, little: Boolean): List<Solved> {
    val out = ArrayList<Solved>()
    val diffs = diffsOf(rows, s, at)
    if (diffs.isEmpty()) return out
    val d0 = diffs[0]
    val col = IntArray(16)
    for (left in listOf(false, true)) {
        for (gen in 1..0xffff) {
            for (b in 0 until 16) col[b] = lfsrDigest16(d0.d, 0, at, gen, 1 shl b, left)
            // the first difference alone rules out nearly every generator; the rest pin the key down (one difference
            // may leave some key bits free)
            if (solveGf2(listOf(col to d0.x)) < 0) continue
            val sys = diffs.map { df -> IntArray(16) { b -> lfsrDigest16(df.d, 0, at, gen, 1 shl b, left) } to df.x }
            val key = solveGf2(sys)
            if (key < 0) continue
            if (!diffs.all { lfsrDigest16(it.d, 0, at, gen, key, left) == it.x }) continue
            val xorout = s[0] xor lfsrDigest16(rows[0], 0, at, gen, key, left)
            out.add(Solved("lfsr16", 16, gen, 0, xorout, false, key, left, 0, at, at, little,
                "LFSR digest-16, generator ${hx(gen, 16)}, key ${hx(key, 16)}, ${if (left) "shifting left" else "shifting right"}${if (xorout != 0) ", xor ${hx(xorout, 16)}" else ""} over bytes 0–${at - 1}"))
            if (out.size >= 6) return out
        }
    }
    return out
}

/**
 * Solve A k = x over GF(2) for a 16-bit k, A stacked from one or more 16 x 16 blocks each given by its columns
 * (column b = the block applied to the key with only bit b set). Returns a key (free bits taken as 0), or -1 when
 * there is none.
 */
private fun solveGf2(blocks: List<Pair<IntArray, Int>>): Int {
    // one row per output bit of each block: bits 0..15 say which key bits feed it, bit 16 holds the target
    val m = IntArray(blocks.size * 16)
    var mi = 0
    for ((cols, x) in blocks) for (r in 0 until 16) { var v = 0; for (b in 0 until 16) if ((cols[b] shr r) and 1 != 0) v = v or (1 shl b); m[mi++] = v or (((x shr r) and 1) shl 16) }
    val pivotOf = IntArray(16)
    var row = 0
    var b = 0
    while (b < 16 && row < m.size) {
        var p = -1
        for (r in row until m.size) if ((m[r] shr b) and 1 != 0) { p = r; break }
        if (p < 0) { b++; continue }
        val t = m[p]; m[p] = m[row]; m[row] = t
        for (r in m.indices) if (r != row && (m[r] shr b) and 1 != 0) m[r] = m[r] xor m[row]
        pivotOf[row] = b; row++
        b++
    }
    for (r in row until m.size) if ((m[r] shr 16) and 1 != 0) return -1
    var k = 0
    for (r in 0 until row) if ((m[r] shr 16) and 1 != 0) k = k or (1 shl pivotOf[r])
    return k
}

/** The value a solved model gives for a frame's bytes (to check it, or to fix a frame edited in the generator). */
fun solvedValue(m: Solved, bytes: IntArray): Int {
    if (m.kind == "crc") return crcAny(bytes, m.from, m.to, m.width, m.poly, m.init, m.refl, m.xorout)
    if (m.kind == "lfsr8") return lfsrDigest8(bytes, m.from, m.to, m.poly, m.key, m.left) xor m.xorout
    if (m.kind == "lfsr16") return lfsrDigest16(bytes, m.from, m.to, m.poly, m.key, m.left) xor m.xorout
    var v = 0
    for (i in m.from until m.to) v = if (m.kind == "xor8") v xor bytes[i] else v + bytes[i]
    return when (m.kind) { "sum8" -> (v + m.xorout) and 0xff; "negsum8" -> (m.xorout - v) and 0xff; else -> (v xor m.xorout) and 0xff }
}

/** A check found on one frame: its name and where it is stored. */
class SingleCheck(val name: String, val at: Int)

/**
 * A 16-bit CRC that holds on one frame on its own: each common model (Fields.kt checkSpecs) over bytes [0, at) stored
 * at `at`, either byte order. Used to tell whether dewhitening uncovered a packet: with one frame, only a 16-bit
 * check is unlikely enough to hold by chance. Returns the check's name and place, or null.
 */
fun singleFrameCrc16(bytes: IntArray, specs: List<CheckSpec>): SingleCheck? {
    for (at in bytes.size - 2 downTo 2) {
        for (sp in specs) {
            if (sp.kind != CheckKind.Crc || sp.width != 16) continue
            val v = crcAny(bytes, 0, at, 16, sp.poly, sp.init, sp.refl, sp.xorout)
            if (v == ((bytes[at] shl 8) or bytes[at + 1]) || v == (bytes[at] or (bytes[at + 1] shl 8)))
                return SingleCheck("CRC-16 poly ${hx(sp.poly, 16)}, init ${hx(sp.init, 16)}${if (sp.refl) ", reflected" else ""}${if (sp.xorout != 0) ", xor ${hx(sp.xorout, 16)}" else ""}", at)
        }
    }
    return null
}

/**
 * Why the solver cannot work on these frames, or null when it can: fewer than two frames reach the check, or every
 * frame that does is the same over the data and the check (a check is solved from how frames differ, so identical
 * frames carry nothing to solve from). Shown as the SOLVER line, and in capitals as the flash. Twin of solve.ts.
 */
fun solverNote(rows: List<IntArray>, at: Int, width: Int): String? {
    val end = at + width / 8
    val reach = rows.filter { it.size >= end }
    if (reach.size < 2) return "fewer than two frames reach the check, capture more frames"
    val r0 = reach[0]
    if (reach.all { r -> (0 until end).all { r[it] == r0[it] } }) return "the frames are the same, capture frames that differ"
    return null
}

/** The SOLVER line under COMPARE for what the solver found over [rows] frames. Twin of solve.ts. */
fun solverLine(solved: List<Solved>, rows: Int, note: String? = null): String = "SOLVER · " + when {
    note != null -> note
    solved.isNotEmpty() -> "${if (solved.size == 1) "1 model holds" else "${solved.size} models hold"} on all $rows frames${if (solved.size > 3) ", capture more frames to narrow them" else ""}"
    else -> "nothing holds on every frame"
}

/** The flash after SOLVE CHECK. Twin of solve.ts. */
fun solverFlash(solved: List<Solved>, note: String? = null): String = when {
    note != null -> note.uppercase(java.util.Locale.US)
    solved.isEmpty() -> "NOTHING HOLDS, check the field or capture more frames"
    solved.size == 1 -> "1 MODEL HOLDS"
    else -> "${solved.size} MODELS HOLD"
}

/**
 * The same-frames note for frames compared whole (before any check is marked): every frame the same over the bytes
 * they all hold (and at least two frames), else null. SOLVE CHECK says this before asking for a check field. Twin of solve.ts.
 */
fun sameFramesNote(rows: List<IntArray>): String? {
    if (rows.size < 2) return null
    val len = rows.minOf { it.size }
    if (len == 0) return null
    return solverNote(rows, 0, 8 * len)?.takeIf { it.startsWith("the frames are the same") }
}
