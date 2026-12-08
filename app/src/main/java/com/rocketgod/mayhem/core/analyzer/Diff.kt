package com.rocketgod.mayhem.core.analyzer

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/*
 * DIFF: two protocols, or two sessions, side by side, with what differs marked.
 *
 * Protocols are compared setting by setting (modulation, coding, symbol, sync word, checksum) and field by field,
 * fields paired by name (else by kind and position). Sessions are compared by their protocols and by their
 * bursts: each burst of the first is paired with the burst of the second whose frame is the same or most alike
 * (sameFrame, else the most bits in common, lined up), and the hex of each pair is marked where it differs.
 *
 * Twin of web/src/dsp/analyzer/diff.ts and Diff.swift.
 */

class DiffRow(val key: String, val a: String, val b: String, val same: Boolean)

private fun fieldText(f: Field?): String = if (f != null) "${f.kind.key} · bits ${f.from}–${f.to}" else "-"

fun diffProtocols(a: Protocol, b: Protocol): List<DiffRow> {
    fun row(key: String, x: String, y: String) = DiffRow(key, x, y, x == y)
    val rows = arrayListOf(
        row("modulation", a.mod, b.mod), row("coding", a.coding, b.coding),
        row("symbol µs", String.format(Locale.US, "%.1f", a.symUs), String.format(Locale.US, "%.1f", b.symUs)), row("sync", bitsToHex(a.sync), bitsToHex(b.sync)),
        row("check", a.check?.name ?: "-", b.check?.name ?: "-"),
    )
    val used = HashSet<Int>()
    for (f in a.fields) {
        var gi = b.fields.indices.firstOrNull { it !in used && b.fields[it].name == f.name }
        if (gi == null) gi = b.fields.indices.firstOrNull { it !in used && b.fields[it].kind == f.kind && b.fields[it].from == f.from }
        if (gi != null) used.add(gi)
        rows.add(row("field ${f.name}", fieldText(f), fieldText(gi?.let { b.fields[it] })))
    }
    b.fields.forEachIndexed { i, g -> if (i !in used) rows.add(row("field ${g.name}", "-", fieldText(g))) }
    return rows
}

/** Hex digit positions where two frames differ, the second slid to line up with the first. */
class HexDiff(val a: List<Int>, val b: List<Int>)

fun hexDiff(a: String, b: String): HexDiff {
    val s = if (a.length >= 16 && b.length >= 16) bestShift(a, b, 16) else 0
    val da = LinkedHashSet<Int>(); val db = LinkedHashSet<Int>()
    for (i in 0 until max(a.length, b.length + s)) {
        val x = a.getOrNull(i); val y = if (i - s >= 0) b.getOrNull(i - s) else null
        if (x == null || y == null || x != y) { if (x != null) da.add(i shr 2); if (y != null && i - s >= 0) db.add((i - s) shr 2) }
    }
    return HexDiff(da.toList(), db.toList())
}

class SessionBurst(val id: Int, val name: String, val mod: String, val coding: String, val symUs: Double, val bits: String, val hz: Double)

class BurstPair(val a: SessionBurst?, val b: SessionBurst?, val same: Boolean)

/** The bursts of two sessions paired up: each of the first with the most alike of the second (or none). */
fun pairBursts(a: List<SessionBurst>, b: List<SessionBurst>): List<BurstPair> {
    val left = LinkedHashSet(b)
    val out = ArrayList<BurstPair>()
    for (x in a) {
        var best: SessionBurst? = null; var score = -1.0
        for (y in left) {
            if (y.mod != x.mod || y.coding != x.coding) continue
            val sc = if (sameFrame(x.bits, y.bits)) 1e6 else agree(x.bits, y.bits).toDouble()
            if (sc > score) { score = sc; best = y }
        }
        val bb = best
        if (bb != null && score > min(x.bits.length, bb.bits.length) * 0.5) { left.remove(bb); out.add(BurstPair(x, bb, x.bits == bb.bits)) }
        else out.add(BurstPair(x, null, false))
    }
    for (y in left) out.add(BurstPair(null, y, false))
    return out
}

private fun agree(a: String, b: String): Int {
    if (a.isEmpty() || b.isEmpty()) return 0
    val s = if (a.length >= 16 && b.length >= 16) bestShift(a, b, 16) else 0
    var n = 0
    for (i in max(0, s) until min(a.length, s + b.length)) if (a[i] == b[i - s]) n++
    return n
}
