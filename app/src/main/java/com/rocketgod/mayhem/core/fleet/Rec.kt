package com.rocketgod.mayhem.core.fleet

import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One call REC kept: when, who, where, and its audio file (or none). Every field is kept so the CSV carries all of it.
 * [id] is the file name without ".wav" (unique among the recordings), also for a call kept with no audio.
 */
data class RecRow(
    val id: String, val startMs: Long, val endMs: Long, val proto: String, val tdma: Boolean, val sys: String, val sysLabel: String, val site: String,
    val hz: Long, val tg: Int, val group: Boolean, val tgName: String, val unit: Int, val unitAlias: String, val emergency: Boolean, val encrypted: Boolean,
    /** The .wav file's name, or "" when the call has no audio. */
    val audio: String, val audioMs: Long, val bytes: Long,
    /** The agency of the call's system at the time of the call ("" none known). */
    val agency: String = "",
) {
    val lenMs: Long get() = max(0L, endMs - startMs)
    /** Why there is no audio: "ENCRYPTED" or "NO AUDIO", or "" when there is. */
    val status: String get() = if (encrypted) "ENCRYPTED" else if (audioMs > 0 && audio.isNotEmpty()) "" else "NO AUDIO"
}

/** REC's file formats, apart from the device: the call row, the file names, the CSV, the WAV and the export zip. */
object DispatchRecs {
    const val RATE = 8000
    const val ROWS_FILE = "calls.jsonl"
    const val CSV_FILE = "calls.csv"
    private val STAMP = ThreadLocal.withInitial { java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") } }
    private val ISO = ThreadLocal.withInitial { java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") } }

    /** A call's file name without ".wav": its start (UTC), talkgroup and unit, YYYYMMDD-HHMMSS_TG<tg>_<unit>. */
    fun baseName(startMs: Long, tg: Int, unit: Int): String = "${STAMP.get()!!.format(java.util.Date(startMs))}_TG${tg}_$unit"
    /** [base], or base-2, base-3... the first not in [taken]. */
    fun unique(base: String, taken: Set<String>): String { if (base !in taken) return base; var k = 2; while ("$base-$k" in taken) k++; return "$base-$k" }

    /**
     * The row for a call that ended, with the system's label, the talkgroup's name at the time (group calls only) and
     * the unit's alias (the call's own, else [unitAlias]). An encrypted call keeps no audio.
     */
    fun row(c: CallRow, id: String, sysLabel: String, tgName: String, unitAlias: String, audio: String, audioMs: Long, bytes: Long, agency: String = ""): RecRow {
        val has = audio.isNotEmpty() && audioMs > 0 && !c.encrypted
        return RecRow(id, c.startMs, if (c.endMs > 0) c.endMs else c.lastMs, c.proto, c.tdma, c.sys, sysLabel, c.site, c.hz, c.tg, c.group, if (c.group) tgName else "",
            c.src, c.alias.ifEmpty { unitAlias }, c.emergency, c.encrypted, if (has) audio else "", if (has) audioMs else 0, if (has) bytes else 0, agency)
    }

    fun toJson(r: RecRow): JSONObject = JSONObject().put("id", r.id).put("startMs", r.startMs).put("endMs", r.endMs).put("lenMs", r.lenMs).put("proto", r.proto).put("tdma", r.tdma)
        .put("sys", r.sys).put("sysLabel", r.sysLabel).put("site", r.site).put("hz", r.hz).put("tg", r.tg).put("group", r.group).put("tgName", r.tgName).put("unit", r.unit)
        .put("unitAlias", r.unitAlias).put("emergency", r.emergency).put("encrypted", r.encrypted).put("audio", r.audio).put("audioMs", r.audioMs).put("bytes", r.bytes).put("agency", r.agency)
    fun fromJson(o: JSONObject): RecRow? {
        val id = o.optString("id"); if (id.isEmpty()) return null
        return RecRow(id, o.optLong("startMs"), o.optLong("endMs"), o.optString("proto"), o.optBoolean("tdma"), o.optString("sys"), o.optString("sysLabel"), o.optString("site"),
            o.optLong("hz"), o.optInt("tg"), o.optBoolean("group", true), o.optString("tgName"), o.optInt("unit"), o.optString("unitAlias"), o.optBoolean("emergency"),
            o.optBoolean("encrypted"), o.optString("audio"), o.optLong("audioMs"), o.optLong("bytes"), o.optString("agency"))
    }
    /** The rows of calls.jsonl, oldest first; lines that do not read are skipped. */
    /**
     * What ties a recorded row to the call it was kept from: the system, talkgroup or unit, the talker and the start.
     * A row's [RecRow.id] is its file name, not the call's key, so a call finds its recording by these.
     */
    fun matchKey(sys: String, tg: Int, group: Boolean, unit: Int, startMs: Long): String = "$sys|$tg|$group|$unit|$startMs"
    fun matchKey(r: RecRow): String = matchKey(r.sys, r.tg, r.group, r.unit, r.startMs)
    fun matchKey(c: CallRow): String = matchKey(c.sys, c.tg, c.group, c.src, c.startMs)
    /** The recorded rows by [matchKey], the newest kept when two share one. */
    fun byCall(rows: List<RecRow>): Map<String, RecRow> { val m = HashMap<String, RecRow>(); for (r in rows) m.putIfAbsent(matchKey(r), r); return m }
    fun parseRows(text: String): List<RecRow> = text.lineSequence().filter { it.isNotBlank() }.mapNotNull { l -> runCatching { fromJson(JSONObject(l)) }.getOrNull() }.toList()

    /** calls.csv's columns, in order (the same on every platform). */
    val CSV_HEADER = listOf("start_utc", "end_utc", "seconds", "protocol", "system", "system_key", "site", "frequency_hz", "talkgroup", "talkgroup_name",
        "unit", "unit_alias", "emergency", "encrypted", "audio_file", "agency")
    private fun q(v: String) = if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${v.replace("\"", "\"\"")}\"" else v
    /** One CSV line of a row: every field, "yes" or empty for the flags, the audio file as named in the zip. */
    fun csvLine(r: RecRow): String {
        val iso = ISO.get()!!
        return listOf(iso.format(java.util.Date(r.startMs)), iso.format(java.util.Date(r.endMs)), String.format(java.util.Locale.US, "%.1f", r.lenMs / 1000.0),
            if (r.proto == "P25" && r.tdma) "P25 PHASE 2" else r.proto, r.sysLabel, r.sys, r.site, if (r.hz != 0L) "${r.hz}" else "", if (r.tg != 0) "${r.tg}" else "", r.tgName,
            if (r.unit != 0) "${r.unit}" else "", r.unitAlias, if (r.emergency) "yes" else "", if (r.encrypted) "yes" else "", r.audio, r.agency).joinToString(",") { q(it) }
    }
    /** Every row as CSV, oldest first, with its header. */
    fun csv(rows: List<RecRow>): String {
        val sb = StringBuilder(CSV_HEADER.joinToString(",")).append('\n')
        for (r in rows.sortedBy { it.startMs }) sb.append(csvLine(r)).append('\n')
        return sb.toString()
    }

    /** The 44-byte header of a WAV of [n] samples, 16-bit mono PCM at [rate]. */
    fun wavHeader(n: Int, rate: Int = RATE): ByteArray {
        val data = n * 2; val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(data)
        return b.array()
    }
    /** Samples as 16-bit little-endian PCM, times [gain], rounded off near full scale rather than clipped ([soft]). */
    fun pcm16(x: FloatArray, gain: Double = 1.0): ByteArray {
        val out = ByteArray(x.size * 2)
        for (i in x.indices) {
            val v = (soft(x[i] * gain) * 32767).roundToInt().coerceIn(-32768, 32767)
            out[2 * i] = (v and 255).toByte(); out[2 * i + 1] = ((v shr 8) and 255).toByte()
        }
        return out
    }
    /** A whole WAV, 16-bit mono PCM at [rate]. */
    fun wav(x: FloatArray, gain: Double = 1.0, rate: Int = RATE): ByteArray = wavHeader(x.size, rate) + pcm16(x, gain)
    /**
     * A call's audio as heard, streamed to [out] as a WAV: the 8 kHz vocoder audio through the same leveler and make-up
     * the speaker gets. Returns the samples written.
     */
    fun writeHeard(out: OutputStream, chunks: List<FloatArray>): Int {
        val n = chunks.sumOf { it.size }
        out.write(wavHeader(n))
        val lev = Leveler()
        for (c in chunks) out.write(pcm16(lev.process(c), MAKEUP))
        return n
    }
    /** The samples of a 16-bit mono PCM WAV (-1..1), and its rate; null when it is not one. */
    fun readWav(b: ByteArray): Pair<FloatArray, Int>? {
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") return null
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var p = 12; var rate = 0; var bits = 0; var ch = 0
        while (p + 8 <= b.size) {
            val id = String(b, p, 4); val len = bb.getInt(p + 4); val body = p + 8
            if (id == "fmt ") { ch = bb.getShort(body + 2).toInt(); rate = bb.getInt(body + 4); bits = bb.getShort(body + 14).toInt() }
            else if (id == "data") {
                if (bits != 16 || ch != 1) return null
                val n = minOf(len, b.size - body) / 2
                return FloatArray(n) { bb.getShort(body + 2 * it) / 32767f } to rate
            }
            p = body + len + (len and 1)
        }
        return null
    }

    /**
     * The samples of a 16-bit mono PCM WAV read from [input] [block] samples at a time (-1..1), so a long recording is
     * never held whole; null when it is not one. The sequence reads [input] as it goes; the caller closes it.
     */
    fun wavBlocks(input: java.io.InputStream, block: Int = 16_000): Sequence<FloatArray>? {
        val d = java.io.DataInputStream(input)
        fun bytes(n: Int): ByteArray { val b = ByteArray(n); d.readFully(b); return b }
        fun le(b: ByteArray) = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun tag() = String(bytes(4), Charsets.US_ASCII)
        var bits = 0; var ch = 0; var len = 0
        try {
            if (tag() != "RIFF") return null
            bytes(4)
            if (tag() != "WAVE") return null
            while (true) {
                val id = tag(); len = le(bytes(4)).int
                if (id == "data") break
                if (id == "fmt ") { val f = le(bytes(len)); ch = f.getShort(2).toInt(); bits = f.getShort(14).toInt(); if (len and 1 == 1) d.skipBytes(1) }
                else d.skipBytes(len + (len and 1))
            }
        } catch (e: java.io.IOException) { return null }
        if (bits != 16 || ch != 1) return null
        var left = len / 2
        return generateSequence {
            if (left <= 0) return@generateSequence null
            val want = minOf(block, left) * 2; val b = ByteArray(want); var k = 0
            while (k < want) { val r = runCatching { d.read(b, k, want - k) }.getOrDefault(-1); if (r < 0) break; k += r }
            val n = k / 2
            if (n == 0) { left = 0; return@generateSequence null }
            left -= n
            val bb = le(b); FloatArray(n) { bb.getShort(2 * it) / 32767f }
        }
    }

    /** The export: calls.csv (every row) and each call's .wav, in one zip. */
    fun zip(out: OutputStream, rows: List<RecRow>, dir: File) {
        ZipOutputStream(out).use { z ->
            z.setLevel(1)
            z.putNextEntry(ZipEntry(CSV_FILE)); z.write(csv(rows).toByteArray()); z.closeEntry()
            val buf = ByteArray(65536)
            for (r in rows.sortedBy { it.startMs }) {
                if (r.audio.isEmpty()) continue
                val f = File(dir, r.audio); if (!f.isFile) continue
                z.putNextEntry(ZipEntry(r.audio))
                f.inputStream().use { i -> while (true) { val k = i.read(buf); if (k < 0) break; z.write(buf, 0, k) } }
                z.closeEntry()
            }
        }
    }

    /** The RECORDED header: "n calls · h:mm of audio · size" (the audio files' size). */
    fun header(rows: List<RecRow>): String {
        val m = Math.round(rows.sumOf { it.audioMs } / 60_000.0)
        return "${rows.size} ${if (rows.size == 1) "call" else "calls"} · ${m / 60}:${(m % 60).toString().padStart(2, '0')} of audio · ${sizeText(rows.sumOf { it.bytes })}"
    }
    /** A byte count, short: "820 KB", "12.4 MB", "1.20 GB". */
    fun sizeText(bytes: Long): String = when {
        bytes < 1_000_000 -> "${Math.round(bytes / 1000.0)} KB"
        bytes < 1_000_000_000 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1e6)
        else -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1e9)
    }
    /** Who a row is to, the way the calls name it: "NAME · TG 1234" (the name kept with it, else the one known now), or "UNIT 1234" for a call to a unit. */
    fun who(r: RecRow): String {
        if (r.tg == 0) return "UNKNOWN TALKGROUP"
        if (!r.group) return "UNIT ${DispatchView.tgText(r.sys, r.tg)}"
        val n = r.tgName.ifEmpty { TgNames.name(r.sys, r.tg) }; val t = "TG ${DispatchView.tgText(r.sys, r.tg)}"
        return if (n.isEmpty()) t else "$n · $t"
    }
    /** Who talked: the unit's alias, else its number, "" when no unit was heard. */
    fun talker(r: RecRow): String = if (r.unit == 0) "" else r.unitAlias.ifEmpty { "${r.unit}" }
}
