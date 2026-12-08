package com.rocketgod.mayhem.core.analyzer

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/*
 * Recording formats: every common way a radio's I/Q is written to disk, read and written here, plus the WAV and
 * SigMF containers around them and the guess at what a bare file holds.
 *
 * Inside the Analyzer every sample is a signed byte pair (I, Q), as the radio delivers it. A file in any other
 * layout is decoded to floats first (full scale = 1.0: an 8-bit value v reads as v/128, a 16-bit one as v/32768)
 * and then scaled into bytes by the file's measured peak, so a quiet 16-bit or float recording uses the whole
 * byte range instead of a few of its steps. The 8-bit layouts are copied straight across, unscaled, exactly as
 * before. Writing goes the other way: floats out in the chosen layout.
 *
 * Twin of web/src/dsp/analyzer/formats.ts and Formats.swift.
 */

/**
 * A sample layout, every one interleaved I then Q, little-endian:
 *  cu8 unsigned bytes (offset 128), cs8 signed bytes, cs16 / cu16 16-bit, cs24 / cs32 integer (WAV only, read),
 *  cf32 / cf64 IEEE floats. [id] is the name every saved file and the other apps use; it is also the extension.
 */
enum class IqFormat(val id: String, val label: String, val valueBytes: Int) {
    CU8("cu8", "unsigned 8-bit", 1), CS8("cs8", "signed 8-bit", 1), CS16("cs16", "signed 16-bit", 2), CU16("cu16", "unsigned 16-bit", 2),
    CS24("cs24", "signed 24-bit", 3), CS32("cs32", "signed 32-bit", 4), CF32("cf32", "32-bit float", 4), CF64("cf64", "64-bit float", 8);
    /** Bytes per complex sample (I and Q). */
    val sampleBytes: Int get() = 2 * valueBytes
    /** The extension a layout is written with. */
    val ext: String get() = id
    override fun toString(): String = id
    companion object { fun of(id: String?): IqFormat? = entries.firstOrNull { it.id == id } }
}
/** The layouts a raw file can be written in. */
val RAW_FORMATS: List<IqFormat> = listOf(IqFormat.CU8, IqFormat.CS8, IqFormat.CS16, IqFormat.CU16, IqFormat.CF32, IqFormat.CF64)

fun valueBytes(f: IqFormat): Int = f.valueBytes
fun sampleBytes(f: IqFormat): Int = f.sampleBytes

/** What a file name says it holds. */
enum class FileKind { IQ, WAV, SIGMF_META, SIGMF_DATA, SIGMF, AUDIO, SUB, SESSION, UNKNOWN }

private val AUDIO_EXT = Regex("\\.(mp3|ogg|oga|opus|flac|m4a|aac|webm|mp4|caf|aif|aiff)$")
private val VAGUE_EXT = Regex("\\.(raw|bin|dat|iq|cfile)$")

/** The kind of file a name is, from its extension alone. */
fun kindFromName(name: String): FileKind {
    val n = name.lowercase(Locale.US)
    if (n.endsWith(".sub")) return FileKind.SUB
    if (n.endsWith(".mmanalyzer")) return FileKind.SESSION
    if (n.endsWith(".sigmf-meta")) return FileKind.SIGMF_META
    if (n.endsWith(".sigmf-data")) return FileKind.SIGMF_DATA
    if (n.endsWith(".sigmf")) return FileKind.SIGMF
    if (n.endsWith(".wav") || n.endsWith(".wave")) return FileKind.WAV
    if (AUDIO_EXT.containsMatchIn(n)) return FileKind.AUDIO
    if (formatFromName(n) != null || VAGUE_EXT.containsMatchIn(n)) return FileKind.IQ
    return FileKind.UNKNOWN
}

private val NAME_FORMATS = listOf(
    Regex("\\.(cu8|u8|complex16u|iq|raw)$") to IqFormat.CU8,
    Regex("\\.(cs8|c8|s8|complex16s)$") to IqFormat.CS8,
    Regex("\\.(cs16|sc16|s16|complex32s|cs16le)$") to IqFormat.CS16,
    Regex("\\.(cu16|complex32u)$") to IqFormat.CU16,
    Regex("\\.(cf32|fc32|cfile|complex|cf32le)$") to IqFormat.CF32,
    Regex("\\.(cf64|fc64)$") to IqFormat.CF64,
)

/**
 * The layout a file's extension names, or null when it names none (or only a vague one: .raw .bin .dat, which are
 * sniffed). `.iq` is unsigned 8-bit, as this app has always read it (but it is sniffed too, see [vagueName]).
 * URH's names count samples in bits per complex sample: `.complex16u` is two unsigned bytes, `.complex32s` two
 * signed 16-bit values, `.complex` two 32-bit floats.
 */
fun formatFromName(name: String): IqFormat? {
    val n = name.lowercase(Locale.US)
    for ((re, f) in NAME_FORMATS) if (re.containsMatchIn(n)) return f
    return null
}

private val ANY_EXT = Regex("\\.[a-z0-9]{1,12}$", RegexOption.IGNORE_CASE)
private val VAGUE_ONLY = Regex("\\.(raw|bin|dat|iq)$", RegexOption.IGNORE_CASE)
/** Whether a name's extension says little about the layout (.raw .bin .dat .iq or none): the bytes are sniffed. */
fun vagueName(name: String): Boolean = !ANY_EXT.containsMatchIn(name) || VAGUE_ONLY.containsMatchIn(name)

// ---- decoding --------------------------------------------------------------------------------------------------

private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xff
private fun le16(b: ByteArray, p: Int, le: Boolean): Int = if (le) u8(b, p) or (u8(b, p + 1) shl 8) else u8(b, p + 1) or (u8(b, p) shl 8)
private fun le32(b: ByteArray, p: Int, le: Boolean): Int =
    if (le) u8(b, p) or (u8(b, p + 1) shl 8) or (u8(b, p + 2) shl 16) or (u8(b, p + 3) shl 24)
    else u8(b, p + 3) or (u8(b, p + 2) shl 8) or (u8(b, p + 1) shl 16) or (u8(b, p) shl 24)
private fun le64(b: ByteArray, p: Int, le: Boolean): Long {
    var v = 0L
    for (k in 0 until 8) v = v or ((u8(b, if (le) p + k else p + 7 - k).toLong()) shl (8 * k))
    return v
}
private fun put16(o: ByteArray, p: Int, v: Int) { o[p] = v.toByte(); o[p + 1] = (v shr 8).toByte() }
private fun put32(o: ByteArray, p: Int, v: Int) { o[p] = v.toByte(); o[p + 1] = (v shr 8).toByte(); o[p + 2] = (v shr 16).toByte(); o[p + 3] = (v shr 24).toByte() }
private fun put64(o: ByteArray, p: Int, v: Long) { for (k in 0 until 8) o[p + k] = (v shr (8 * k)).toByte() }

/**
 * Bytes of a layout to floats at full scale 1.0, interleaved I, Q. `bytes` must hold whole samples (the tail of a
 * partial sample is ignored). `swap` reads big-endian values (SigMF `_be`).
 */
fun decodeF(bytes: ByteArray, f: IqFormat, swap: Boolean = false): FloatArray {
    val vb = f.valueBytes
    return decodeValues(bytes, f, swap, (bytes.size / (2 * vb)) * 2 * vb)
}

/** Bytes of a layout to floats at full scale 1.0, value by value (any count: one audio channel, or I and Q). */
fun decodeValues(bytes: ByteArray, f: IqFormat, swap: Boolean = false, len: Int = bytes.size): FloatArray {
    val vb = f.valueBytes; val n = len / vb
    val out = FloatArray(n)
    val le = !swap
    when (f) {
        IqFormat.CU8 -> for (i in 0 until n) out[i] = (u8(bytes, i) - 128) / 128f
        IqFormat.CS8 -> for (i in 0 until n) out[i] = bytes[i] / 128f
        IqFormat.CS16 -> for (i in 0 until n) out[i] = le16(bytes, 2 * i, le).toShort() / 32768f
        IqFormat.CU16 -> for (i in 0 until n) out[i] = (le16(bytes, 2 * i, le) - 32768) / 32768f
        IqFormat.CS24 -> for (i in 0 until n) {
            val p = 3 * i
            val v = if (le) u8(bytes, p) or (u8(bytes, p + 1) shl 8) or (u8(bytes, p + 2) shl 16) else u8(bytes, p + 2) or (u8(bytes, p + 1) shl 8) or (u8(bytes, p) shl 16)
            out[i] = (((v shl 8) shr 8) / 8388608.0).toFloat()
        }
        IqFormat.CS32 -> for (i in 0 until n) out[i] = (le32(bytes, 4 * i, le) / 2147483648.0).toFloat()
        IqFormat.CF32 -> for (i in 0 until n) { val v = java.lang.Float.intBitsToFloat(le32(bytes, 4 * i, le)); out[i] = if (v.isFinite()) v else 0f }
        IqFormat.CF64 -> for (i in 0 until n) { val v = java.lang.Double.longBitsToDouble(le64(bytes, 8 * i, le)); out[i] = if (v.isFinite()) v.toFloat() else 0f }
    }
    return out
}

/**
 * Bytes of a layout to the Analyzer's signed bytes. The 8-bit layouts are copied across unscaled (as the import
 * always did); everything else goes through floats times `gain` (127 / the file's peak, see [peakOf]), rounded
 * and clipped to -128..127.
 */
fun decodeI8(bytes: ByteArray, f: IqFormat, gain: Double, swap: Boolean = false): ByteArray {
    if (f == IqFormat.CU8) { val n = bytes.size and 1.inv(); return ByteArray(n) { (u8(bytes, it) - 128).toByte() } }
    if (f == IqFormat.CS8) return bytes.copyOf(bytes.size and 1.inv())
    val fl = decodeF(bytes, f, swap)
    return ByteArray(fl.size) { val v = Math.round(fl[it] * gain); (if (v > 127) 127 else if (v < -128) -128 else v).toByte() }
}

/** The largest |I| or |Q| in a block of floats. */
fun peakOf(f: FloatArray): Double {
    var p = 0f
    for (x in f) { val a = abs(x); if (a > p) p = a }
    return p.toDouble()
}

/** The byte gain for a file whose measured peak (full scale 1.0) is `peak`: its peak lands on 127. */
fun gainForPeak(peak: Double): Double = if (peak > 1e-9) 127 / peak else 127.0

// ---- encoding --------------------------------------------------------------------------------------------------

private fun clip(x: Long, lo: Long, hi: Long): Long = if (x < lo) lo else if (x > hi) hi else x

/** Floats (full scale 1.0, interleaved I, Q) to a raw layout, rounded and clipped. Little-endian. */
fun encodeF(v: FloatArray, f: IqFormat): ByteArray {
    val vb = f.valueBytes; val out = ByteArray(v.size * vb)
    when (f) {
        IqFormat.CU8 -> for (i in v.indices) out[i] = clip(Math.round(v[i] * 128.0) + 128, 0, 255).toByte()
        IqFormat.CS8 -> for (i in v.indices) out[i] = clip(Math.round(v[i] * 128.0), -128, 127).toByte()
        IqFormat.CS16 -> for (i in v.indices) put16(out, 2 * i, clip(Math.round(v[i] * 32768.0), -32768, 32767).toInt())
        IqFormat.CU16 -> for (i in v.indices) put16(out, 2 * i, clip(Math.round(v[i] * 32768.0) + 32768, 0, 65535).toInt())
        IqFormat.CS24 -> for (i in v.indices) { val x = clip(Math.round(v[i] * 8388608.0), -8388608, 8388607).toInt(); out[3 * i] = x.toByte(); out[3 * i + 1] = (x shr 8).toByte(); out[3 * i + 2] = (x shr 16).toByte() }
        IqFormat.CS32 -> for (i in v.indices) put32(out, 4 * i, clip(Math.round(v[i] * 2147483648.0), -2147483648L, 2147483647L).toInt())
        IqFormat.CF32 -> for (i in v.indices) put32(out, 4 * i, java.lang.Float.floatToRawIntBits(v[i]))
        IqFormat.CF64 -> for (i in v.indices) put64(out, 8 * i, java.lang.Double.doubleToRawLongBits(v[i].toDouble()))
    }
    return out
}

/** The Analyzer's signed bytes as floats (v / 128): what a burst is exported from. Exact both ways for 8-bit. */
fun i8ToF(iq: ByteArray): FloatArray = FloatArray(iq.size) { iq[it] / 128f }

// ---- sniffing --------------------------------------------------------------------------------------------------

class Sniff(val fmt: IqFormat, val why: String, val sure: Boolean)

/** Shannon entropy, bits, of a byte histogram. */
private fun entropy(h: IntArray, n: Int): Double {
    var e = 0.0
    for (i in 0 until 256) if (h[i] != 0) { val p = h[i].toDouble() / n; e -= p * ln(p) / ln(2.0) }
    return e
}

/** How many of the values read as floats of this size are plausible samples: finite, under 1000, and zero or over 1e-12. */
private fun floatShare(bytes: ByteArray, len: Int, size: Int): Double {
    val n = len / size
    if (n < 64) return 0.0
    var ok = 0; var zero = 0
    for (i in 0 until n) {
        val v = if (size == 4) java.lang.Float.intBitsToFloat(le32(bytes, i * size, true)).toDouble() else java.lang.Double.longBitsToDouble(le64(bytes, i * size, true))
        if (v == 0.0) { zero++; ok++; continue }
        val a = abs(v)
        if (v.isFinite() && a < 1000 && a > 1e-12) ok++
    }
    // a file of nothing but zeros says nothing about its layout
    return if (zero > n * 0.9) 0.0 else ok.toDouble() / n
}

/**
 * A guess at a bare file's layout from its first bytes (a few hundred kilobytes is plenty), in this order:
 *  1. 64-bit floats: 99% of the 8-byte values are plausible samples (finite, |v| < 1000, zero or |v| > 1e-12);
 *  2. 32-bit floats: the same at 4 bytes (8-bit or 16-bit samples read as floats come out huge or denormal);
 *  3. 16-bit: the odd bytes (the high byte of each little-endian value) carry far less information than the even
 *     ones (1.5 bits of entropy less): a real recording rarely fills 16 bits, so its high bytes stay near 0x00 and
 *     0xFF (signed) or near 0x80 (unsigned), while the two halves of an 8-bit pair look alike;
 *  4. 8-bit: bytes gathered near 128 are unsigned, near 0 (both sides of it) signed. Unsure either way: unsigned.
 * `sure` is false when the evidence was thin; the person can always pick another.
 */
fun sniffFormat(bytes: ByteArray): Sniff {
    val len = bytes.size and 15.inv()
    if (len < 512) return Sniff(IqFormat.CU8, "too short to tell, read as unsigned 8-bit", false)
    if (floatShare(bytes, len, 8) >= 0.99) return Sniff(IqFormat.CF64, "every value is a plausible 64-bit float", true)
    if (floatShare(bytes, len, 4) >= 0.99) return Sniff(IqFormat.CF32, "every value is a plausible 32-bit float", true)
    val even = IntArray(256); val odd = IntArray(256)
    var i = 0
    while (i < len) { even[u8(bytes, i)]++; odd[u8(bytes, i + 1)]++; i += 2 }
    val half = len / 2
    val ee = entropy(even, half); val eo = entropy(odd, half)
    if (ee - eo > 1.5) {
        // the high bytes: near 0 (0x00 and 0xFF, either side of zero) is signed, near 0x80 unsigned
        var nearZero = 0; var nearMid = 0
        for (v in 0 until 256) { val d0 = min(v, 256 - v); val dm = abs(v - 128); if (d0 < 32) nearZero += odd[v]; if (dm < 32) nearMid += odd[v] }
        if (nearMid > nearZero) return Sniff(IqFormat.CU16, "high bytes sit near 0x80, unsigned 16-bit", nearMid > half * 0.8)
        return Sniff(IqFormat.CS16, "high bytes look like sign extension, signed 16-bit", nearZero > half * 0.8)
    }
    var d128 = 0.0; var d0 = 0.0
    for (v in 0 until 256) { val c = (even[v] + odd[v]).toDouble(); d128 += c * abs(v - 128); d0 += c * min(v, 256 - v) }
    d128 /= len; d0 /= len
    if (d0 < d128 * 0.6) return Sniff(IqFormat.CS8, "bytes gather near 0, signed 8-bit", d0 < d128 * 0.35)
    return Sniff(IqFormat.CU8, if (d128 < d0 * 0.6) "bytes gather near 128, unsigned 8-bit" else "no clear sign, read as unsigned 8-bit", d128 < d0 * 0.35)
}

// ---- WAV -----------------------------------------------------------------------------------------------------

class WavInfo(
    val channels: Int,
    val rate: Double,
    val bits: Int,
    /** 32/64-bit IEEE float samples rather than integers. */
    val float: Boolean,
    /** Where the samples start and how many bytes of them (to the end of the file when the header does not say). */
    val dataOffset: Long,
    val dataBytes: Long,
    /** The center frequency from an SDR#-style `auxi` chunk, Hz, or null. */
    val centerHz: Double?,
    /** The I/Q layout the samples are in when read as I/Q (two channels), or the per-channel layout for audio. */
    val fmt: IqFormat,
)

private fun tag(b: ByteArray, p: Int): String = String(CharArray(4) { (b[p + it].toInt() and 0xff).toChar() })

/**
 * Read a WAV (RIFF, or RF64 for files past 4 GB) header from the file's first bytes (64 KB is plenty unless big
 * chunks come before `fmt `). PCM 8-bit (unsigned), 16, 24 and 32-bit integers, 32 and 64-bit floats, plain or
 * WAVE_FORMAT_EXTENSIBLE. An `auxi` chunk (written by SDR# and HDSDR: two SYSTEMTIMEs, then the center frequency as
 * a 32-bit little-endian value at byte 32 of the chunk) gives the center. `fileSize` stands in for a data length of
 * 0 or 0xFFFFFFFF (a recorder that never went back to fill it in). Null when it is not a WAV.
 */
fun parseWav(head: ByteArray, fileSize: Long): WavInfo? {
    if (head.size < 12) return null
    val riff = tag(head, 0)
    if ((riff != "RIFF" && riff != "RF64") || tag(head, 8) != "WAVE") return null
    var p = 12L; var channels = 0; var rate = 0L; var bits = 0; var code = 0; var centerHz: Double? = null; var rf64Data = -1L
    while (p + 8 <= head.size) {
        val pi = p.toInt()
        val id = tag(head, pi); val size = le32(head, pi + 4, true).toLong() and 0xFFFFFFFFL; val body = pi + 8
        if (id == "ds64" && body + 24 <= head.size) rf64Data = le64(head, body + 8, true)
        if (id == "fmt " && body + 16 <= head.size) {
            code = le16(head, body, true); channels = le16(head, body + 2, true); rate = le32(head, body + 4, true).toLong() and 0xFFFFFFFFL; bits = le16(head, body + 14, true)
            // WAVE_FORMAT_EXTENSIBLE: the real format is the first two bytes of the subformat GUID
            if (code == 0xfffe && size >= 40 && body + 26 <= head.size) code = le16(head, body + 24, true)
        }
        if (id == "auxi" && body + 36 <= head.size) { val c = le32(head, body + 32, true).toLong() and 0xFFFFFFFFL; if (c > 0) centerHz = c.toDouble() }
        if (id == "data") {
            if (channels == 0 || rate == 0L) return null
            var dataBytes = if (riff == "RF64" && rf64Data >= 0) rf64Data else size
            if (dataBytes == 0L || dataBytes == 0xFFFFFFFFL || body + dataBytes > fileSize) dataBytes = fileSize - body
            val float = code == 3
            if (!(code == 1 || code == 3)) return null
            val fmt = if (float) (if (bits == 32) IqFormat.CF32 else if (bits == 64) IqFormat.CF64 else null)
                else when (bits) { 8 -> IqFormat.CU8; 16 -> IqFormat.CS16; 24 -> IqFormat.CS24; 32 -> IqFormat.CS32; else -> null }
            if (fmt == null) return null
            return WavInfo(channels, rate.toDouble(), bits, float, body.toLong(), dataBytes, centerHz, fmt)
        }
        p = body + size + (size and 1)
    }
    return null
}

/** A WAV header's `auxi` chunk: start and stop times (left zero) and the center frequency, as SDR# writes it. */
private fun auxiChunk(centerHz: Double): ByteArray {
    val out = ByteArray(8 + 64)
    out[0] = 'a'.code.toByte(); out[1] = 'u'.code.toByte(); out[2] = 'x'.code.toByte(); out[3] = 'i'.code.toByte()
    put32(out, 4, 64)
    put32(out, 8 + 32, max(0L, min(0xffffffffL, Math.round(centerHz))).toInt())
    return out
}

/**
 * A WAV header for `dataBytes` of samples: 16-bit integers or 32-bit floats, `channels` interleaved, with an
 * `auxi` chunk carrying the center frequency when there is one (two-channel I/Q).
 */
fun wavHeader(rate: Double, channels: Int, bits: Int, float: Boolean, dataBytes: Long, centerHz: Double = 0.0): ByteArray {
    val aux = if (centerHz > 0) auxiChunk(centerHz) else ByteArray(0)
    val out = ByteArray(12 + 24 + aux.size + 8)
    fun put(p: Int, s: String) { for (i in 0 until 4) out[p + i] = s[i].code.toByte() }
    put(0, "RIFF"); put32(out, 4, min(0xffffffffL, out.size - 8 + dataBytes).toInt()); put(8, "WAVE")
    put(12, "fmt "); put32(out, 16, 16)
    put16(out, 20, if (float) 3 else 1); put16(out, 22, channels); put32(out, 24, Math.round(rate).toInt())
    put32(out, 28, (Math.round(rate) * channels * bits / 8).toInt()); put16(out, 32, channels * bits / 8); put16(out, 34, bits)
    System.arraycopy(aux, 0, out, 36, aux.size)
    put(36 + aux.size, "data"); put32(out, 40 + aux.size, min(0xffffffffL, dataBytes).toInt())
    return out
}

/** Floats (any number of interleaved channels) as WAV sample bytes: 16-bit integers or 32-bit floats. */
fun wavSamples(v: FloatArray, bits: Int): ByteArray = encodeF(v, if (bits == 16) IqFormat.CS16 else IqFormat.CF32)

/** A whole WAV file. */
fun toWav(v: FloatArray, rate: Double, channels: Int, bits: Int = 16, centerHz: Double = 0.0): ByteArray {
    val data = wavSamples(v, bits); val head = wavHeader(rate, channels, bits, bits == 32, data.size.toLong(), centerHz)
    return head + data
}

// ---- SigMF ----------------------------------------------------------------------------------------------------

/** A region a SigMF file marks: samples [start, start + count), with its label and band edges when given. */
class Annotation(val start: Long, val count: Long, val label: String, val fLo: Double? = null, val fHi: Double? = null)

class SigmfInfo(
    /** The layout, and whether its values are big-endian; null when the datatype is not one read here. */
    val fmt: IqFormat?,
    val swap: Boolean,
    /** A real (one-channel) datatype: read as audio. */
    val real: Boolean,
    val datatype: String,
    val rate: Double?,
    val centerHz: Double?,
    val annotations: List<Annotation>,
    /** The first capture's sample offset into the data file, in samples (core:sample_start). */
    val sampleStart: Long,
    val description: String,
)

private val SIGMF_TYPES = mapOf("u8" to IqFormat.CU8, "i8" to IqFormat.CS8, "i16" to IqFormat.CS16, "u16" to IqFormat.CU16, "i32" to IqFormat.CS32, "f32" to IqFormat.CF32, "f64" to IqFormat.CF64)
private val SIGMF_DT = Regex("^([cr])(f32|f64|i32|i16|u32|u16|i8|u8)(?:_(le|be))?$")

private fun numOf(o: JSONObject?, k: String): Double? {
    if (o == null || !o.has(k) || o.isNull(k)) return null
    val v = o.opt(k)
    return if (v is Number && v.toDouble().isFinite()) v.toDouble() else null
}

/**
 * A `.sigmf-meta` file (SigMF 1.x JSON): `global.core:datatype` such as `ci16_le`, `cf32_le`, `cu8`, `ci8`
 * (c complex, r real; then the value type; then `_le` or `_be` for multi-byte values), `global.core:sample_rate`,
 * `captures[0].core:frequency` and `core:sample_start`, and `annotations[]` (`core:sample_start`,
 * `core:sample_count`, `core:label` or `core:comment`, `core:freq_lower_edge`, `core:freq_upper_edge`).
 */
fun parseSigmfMeta(text: String): SigmfInfo? {
    val j = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val g = j.optJSONObject("global") ?: JSONObject()
    val datatype = if (g.has("core:datatype") && !g.isNull("core:datatype")) g.opt("core:datatype").toString() else ""
    val m = SIGMF_DT.find(datatype.trim().lowercase(Locale.US))
    val fmt = m?.let { SIGMF_TYPES[it.groupValues[2]] }
    val caps = j.optJSONArray("captures") ?: JSONArray()
    val c0 = caps.optJSONObject(0)
    val ann = j.optJSONArray("annotations") ?: JSONArray()
    val anns = ArrayList<Annotation>()
    for (k in 0 until ann.length()) {
        val a = ann.optJSONObject(k) ?: continue
        val label = listOf("core:label", "core:comment", "core:description").firstOrNull { a.has(it) && !a.isNull(it) }?.let { a.opt(it).toString() } ?: ""
        val count = (numOf(a, "core:sample_count") ?: 0.0).toLong()
        if (count > 0) anns.add(Annotation((numOf(a, "core:sample_start") ?: 0.0).toLong(), count, label, numOf(a, "core:freq_lower_edge"), numOf(a, "core:freq_upper_edge")))
    }
    return SigmfInfo(fmt, m?.groupValues?.get(3) == "be", m?.groupValues?.get(1) == "r", datatype,
        numOf(g, "core:sample_rate"), numOf(c0, "core:frequency"), anns, (numOf(c0, "core:sample_start") ?: 0.0).toLong(),
        if (g.has("core:description") && !g.isNull("core:description")) g.opt("core:description").toString() else "")
}

/** The SigMF datatype a layout is written as. */
fun sigmfDatatype(f: IqFormat): String = when (f) {
    IqFormat.CU8 -> "cu8"; IqFormat.CS8 -> "ci8"; IqFormat.CS16 -> "ci16_le"; IqFormat.CU16 -> "cu16_le"
    IqFormat.CS24, IqFormat.CS32 -> "ci32_le"; IqFormat.CF32 -> "cf32_le"; IqFormat.CF64 -> "cf64_le"
}

/** A number as JSON writes it: whole numbers without a decimal point, as the web's JSON.stringify does. */
private fun jnum(v: Double): Any = if (v == Math.floor(v) && abs(v) < 9e15) v.toLong() else v

/** A `.sigmf-meta` for a recording in layout `fmt`. */
fun sigmfMeta(fmt: IqFormat, rate: Double, centerHz: Double, description: String? = null, annotations: List<Annotation> = emptyList(), datetime: String? = null): String {
    val g = JSONObject().put("core:datatype", sigmfDatatype(fmt)).put("core:sample_rate", jnum(rate)).put("core:version", "1.0.0").put("core:recorder", "Mayhem Mobile Analyzer")
    if (!description.isNullOrEmpty()) g.put("core:description", description)
    val cap = JSONObject().put("core:sample_start", 0)
    if (centerHz != 0.0) cap.put("core:frequency", jnum(centerHz))
    if (datetime != null) cap.put("core:datetime", datetime)
    val anns = JSONArray()
    for (a in annotations) {
        val o = JSONObject().put("core:sample_start", a.start).put("core:sample_count", a.count)
        if (a.label.isNotEmpty()) o.put("core:label", a.label)
        a.fLo?.let { o.put("core:freq_lower_edge", jnum(it)) }; a.fHi?.let { o.put("core:freq_upper_edge", jnum(it)) }
        anns.put(o)
    }
    return JSONObject().put("global", g).put("captures", JSONArray().put(cap)).put("annotations", anns).toString(2).replace("\\/", "/")
}

// ---- tar (the .sigmf archive) --------------------------------------------------------------------------------------

class TarEntry(val name: String, val offset: Long, val size: Long)
class TarHeader(val name: String, val size: Long, val file: Boolean)

/** One 512-byte tar header block: its file name (with the ustar prefix), size, and type ('0' or NUL: a file). Null at the end. */
fun tarHeader(block: ByteArray): TarHeader? {
    if (block.size < 512 || (0 until 512).all { block[it].toInt() == 0 }) return null
    fun str(a: Int, n: Int): String { val sb = StringBuilder(); var i = a; while (i < a + n && block[i].toInt() != 0) { sb.append((block[i].toInt() and 0xff).toChar()); i++ }; return sb.toString() }
    val size = str(124, 12).trim().ifEmpty { "0" }.let { s -> s.takeWhile { it in '0'..'7' }.ifEmpty { "0" }.toLong(8) }
    val type = block[156].toInt()
    val prefix = if (str(257, 6).startsWith("ustar")) str(345, 155) else ""
    val name = (if (prefix.isNotEmpty()) "$prefix/" else "") + str(0, 100)
    return TarHeader(name, size, type == '0'.code || type == 0)
}

/** Every file in a tar archive, from a reader of byte ranges (so a big archive is never read whole). */
fun tarEntries(read: ByteReader, total: Long): List<TarEntry> {
    val out = ArrayList<TarEntry>()
    var p = 0L
    while (p + 512 <= total) {
        val h = tarHeader(read.read(p, p + 512)) ?: break
        if (h.file) out.add(TarEntry(h.name, p + 512, h.size))
        p += 512 + (h.size + 511) / 512 * 512
    }
    return out
}

/** A member path split the way ustar stores it: [prefix] (offset 345, up to 155 bytes) and [name] (up to 100 bytes). */
data class TarSplit(val prefix: String, val name: String)

/**
 * A member path as ustar stores it: up to 100 bytes in the name field, and a longer path split at a '/' into the
 * prefix field (up to 155 bytes, at offset 345) and the name. A path no split fits is cut to 100 bytes.
 * Twin of formats.ts tarSplit.
 */
fun tarSplit(path: String): TarSplit {
    if (path.length <= 100) return TarSplit("", path)
    var i = path.lastIndexOf('/')
    while (i > 0) {
        if (i <= 155 && path.length - i - 1 <= 100) return TarSplit(path.substring(0, i), path.substring(i + 1))
        i = path.lastIndexOf('/', i - 1)
    }
    return TarSplit("", path.substring(0, 100))
}

/** One ustar header block (mode 0644, a plain file) for a file of `size` bytes; a long path uses the prefix field. */
fun tarHead(name: String, size: Long): ByteArray {
    val out = ByteArray(512)
    fun put(a: Int, s: String) { for (i in s.indices) out[a + i] = (s[i].code and 0x7f).toByte() }
    val sp = tarSplit(name)
    put(0, sp.name); put(345, sp.prefix)
    put(100, "0000644\u0000"); put(108, "0000000\u0000"); put(116, "0000000\u0000")
    put(124, java.lang.Long.toOctalString(size).padStart(11, '0') + "\u0000")
    put(136, java.lang.Long.toOctalString(System.currentTimeMillis() / 1000).padStart(11, '0') + "\u0000")
    out[156] = 48
    put(257, "ustar\u0000"); put(263, "00")
    put(148, "        ")
    var sum = 0; for (i in 0 until 512) sum += out[i].toInt() and 0xff
    put(148, Integer.toOctalString(sum).padStart(6, '0') + "\u0000 ")
    return out
}

/** Zeros that bring a tar member of `size` bytes to a whole block. */
fun tarPad(size: Long): ByteArray = ByteArray(((512 - (size % 512)) % 512).toInt())

/** A tar archive of a few in-memory files, for writing a `.sigmf`: each header, its data padded to 512, two empty blocks. */
fun tarOf(files: List<Pair<String, ByteArray>>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for ((name, data) in files) { out.write(tarHead(name, data.size.toLong())); out.write(data); out.write(tarPad(data.size.toLong())) }
    out.write(ByteArray(1024))
    return out.toByteArray()
}

private val NAME_EXT = Regex("\\.(sigmf-meta|sigmf-data|[a-z0-9]{1,11})$", RegexOption.IGNORE_CASE)
private val NAME_MHZ = Regex("_\\d+(?:\\.\\d+)?MHz", RegexOption.IGNORE_CASE)
private val NAME_K = Regex("_\\d+(?:\\.\\d+)?k(?=_|$)", RegexOption.IGNORE_CASE)

/** A name carrying the rate and center, as [rateFromName] and [freqFromName] read them back: `base_433.920MHz_2000k.ext`. */
fun nameWith(base: String, rate: Double, centerHz: Double, ext: String): String {
    val b = NAME_K.replaceFirst(NAME_MHZ.replaceFirst(NAME_EXT.replaceFirst(base, ""), ""), "")
    return "$b${if (centerHz != 0.0) String.format(Locale.US, "_%.3fMHz", centerHz / 1e6) else ""}_${Math.round(rate / 1e3)}k.$ext"
}
