package com.rocketgod.mayhem.core.analyzer

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * Decoded frames as a table, for a spreadsheet (CSV) or a script (JSON): one row per frame of every burst, with
 * when and where it was heard, how it was read, its bits and hex, the named fields of the protocol it matched and
 * whether that protocol's checksum held.
 *
 * Columns, in order: burst, frame, time (when the frame starts: ISO 8601 for live bursts, counted back from when the
 * burst ended; seconds into the file for imports), source (the file, or empty), freq_hz, modulation, coding,
 * symbol_us, baud, bits, hex, fields (name=value pairs joined by "; "), protocol, check ("ok", "bad" or empty).
 * JSON holds the same as objects, `fields` as an object.
 *
 * Twin of web/src/dsp/analyzer/table.ts and Table.swift.
 */

class FrameRow(
    val burst: Int,
    val frame: Int,
    val time: String,
    val source: String,
    val freqHz: Long,
    val modulation: String,
    val coding: String,
    val symbolUs: Double,
    val baud: Double,
    val bits: String,
    val hex: String,
    val fields: Map<String, String>,
    val protocol: String,
    val check: String,
)

/** What a row is made from: a burst's reading and, when it matched a protocol, that protocol's field values. */
class RowIn(
    val id: Int,
    /** Live: wall-clock ms; file: seconds into it (with `src`). */
    val wall: Long, val t: Double, val src: String? = null,
    val freqHz: Double,
    val mod: String, val coding: String, val symUs: Double, val baud: Double,
    val frames: List<String>,
    /** Each frame's start, seconds from the burst's first sample, and the burst's length, seconds. */
    val offsets: List<Double>? = null,
    val dur: Double? = null,
    val protocol: String? = null,
    /** Field values per frame, and whether the check held per frame (null: no check). */
    val fields: List<Map<String, String>>? = null,
    val checks: List<Boolean?>? = null,
)

/** JavaScript's toFixed then back to a number: the value rounded to `d` decimals. */
private fun roundTo(v: Double, d: Int): Double = java.math.BigDecimal(v).setScale(d, java.math.RoundingMode.HALF_UP).toDouble()

private fun isoOf(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

fun frameRows(bursts: List<RowIn>): List<FrameRow> {
    val out = ArrayList<FrameRow>()
    for (b in bursts) {
        b.frames.forEachIndexed { i, bits ->
            val off = b.offsets?.getOrNull(i) ?: 0.0
            out.add(FrameRow(b.id, i + 1,
                if (b.src != null) String.format(Locale.US, "%.6f", b.t + off) else isoOf(Math.round(b.wall - ((b.dur ?: 0.0) - off) * 1000)),
                b.src ?: "", Math.round(b.freqHz), b.mod, b.coding, roundTo(b.symUs, 2), roundTo(b.baud, 1),
                bits, bitsToHex(bits), b.fields?.getOrNull(i) ?: emptyMap(), b.protocol ?: "",
                when (b.checks?.getOrNull(i)) { true -> "ok"; false -> "bad"; null -> "" }))
        }
    }
    return out
}

/** A number as the web writes it: whole numbers without a decimal point. */
private fun num(v: Double): String = if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()

private val NEEDS_QUOTE = Regex("[\",\n;]")
private fun cell(s: String): String = if (NEEDS_QUOTE.containsMatchIn(s)) "\"" + s.replace("\"", "\"\"") + "\"" else s

fun rowsCsv(rows: List<FrameRow>): String {
    val head = "burst,frame,time,source,freq_hz,modulation,coding,symbol_us,baud,bits,hex,fields,protocol,check"
    val sb = StringBuilder(head)
    for (r in rows) {
        sb.append('\n')
        sb.append(listOf(r.burst.toString(), r.frame.toString(), r.time, r.source, r.freqHz.toString(), r.modulation, r.coding, num(r.symbolUs), num(r.baud), r.bits, r.hex,
            r.fields.entries.joinToString("; ") { "${it.key}=${it.value}" }, r.protocol, r.check).joinToString(",") { cell(it) })
    }
    return sb.append('\n').toString()
}

fun rowsJson(rows: List<FrameRow>): String {
    val a = JSONArray()
    for (r in rows) {
        val f = JSONObject(); for ((k, v) in r.fields) f.put(k, v)
        a.put(JSONObject().put("burst", r.burst).put("frame", r.frame).put("time", r.time).put("source", r.source).put("freqHz", r.freqHz)
            .put("modulation", r.modulation).put("coding", r.coding).put("symbolUs", r.symbolUs).put("baud", r.baud).put("bits", r.bits).put("hex", r.hex)
            .put("fields", f).put("protocol", r.protocol).put("check", r.check))
    }
    return a.toString(1).replace("\\/", "/")
}

/** A time offset in seconds as the cards show it: "+0.010 s", "-0.010 s" (never "+-"), and "+0.000 s" for nothing. Twin of table.ts. */
fun offsetText(s: Double): String {
    val v = String.format(java.util.Locale.US, "%.3f", s)
    return if (v == "-0.000" || !v.startsWith("-")) "+${v.removePrefix("-")} s" else "$v s"
}

/**
 * Whether the last frame is a repeat cut short (a recording that ends inside it, or a capture that hit its limit):
 * the frames before it all hold the same number of bits and it holds fewer. It is still shown, marked CUT, but not
 * counted as a repeat (the generator sends the whole ones). Twin of table.ts.
 */
fun cutLast(frames: List<Frame>): Boolean {
    if (frames.size < 2) return false
    val len = frames[0].bits.length
    return frames.dropLast(1).all { it.bits.length == len } && frames.last().bits.length < len
}

/** The repeats a burst holds: its frames, less a last one cut short. Twin of table.ts. */
fun wholeFrames(frames: List<Frame>): Int = frames.size - if (cutLast(frames)) 1 else 0
