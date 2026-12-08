package com.rocketgod.mayhem.core.analyzer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * A recording opened in the Analyzer, read a window at a time so a file of any size is never loaded whole.
 *
 * What it holds is worked out from, in order: its header or metadata (WAV, SigMF), its extension, and its bytes
 * (see sniffFormat), and the person can override any of it. The rate and center come from the header or metadata,
 * then the file name (rateFromName, freqFromName), else the last rate the person used: shown as a guess, never
 * silently. A sound recording (mono WAV, a two-channel WAV marked as sound, a real SigMF datatype, or anything the
 * phone decoded: MP3, OGG, FLAC, M4A) is read as its analytic signal (see Audio.kt).
 *
 * Every reader hands out interleaved I, Q floats at full scale 1.0. The byte gain the capture uses ([Source.gain])
 * puts the file's peak on 127: for 8-bit files it is exactly 128 (they are copied across unscaled, as before).
 *
 * Twin of web/src/dsp/analyzer/source.ts and Source.swift.
 */

/** Where a fact about a file came from. */
enum class From(val key: String) { HEADER("header"), META("meta"), NAME("name"), SNIFF("sniff"), USER("user"), GUESS("guess"), NONE("none") }

/** What the person has set by hand for a file (anything left out is worked out). */
data class OpenOpts(
    val fmt: IqFormat? = null,
    val rate: Double? = null,
    val centerHz: Double? = null,
    /** Read a two-channel WAV as sound rather than I/Q. */
    val wavAudio: Boolean = false,
    /** The rate to assume when nothing says (the last one the person used); 2 Msps if unset. */
    val guessRate: Double? = null,
)

/** Sound or I/Q. */
enum class SourceKind { IQ, AUDIO }

data class SourceInfo(
    val name: String,
    val kind: SourceKind,
    val fmt: IqFormat, val fmtFrom: From, val fmtWhy: String, val sure: Boolean,
    val rate: Double, val rateFrom: From,
    val centerHz: Double, val centerFrom: From,
    val nSamples: Long,
    val annotations: List<Annotation>,
    /** The largest |I| or |Q| (sound: |x|), full scale 1.0; measured on up to 64 spread windows of a big file. */
    val peak: Double,
    /** What it was opened from: 'WAV I/Q', 'WAV sound', 'SigMF', 'SigMF sound', 'sound', or the layout. */
    val container: String,
)

/** A byte range reader: hands out bytes [a, b) of a file (fewer at its end). */
fun interface ByteReader { fun read(a: Long, b: Long): ByteArray }

/** A reader over bytes in memory. */
fun bytesReader(bytes: ByteArray): ByteReader = ByteReader { a, b -> bytes.copyOfRange(min(bytes.size.toLong(), a).toInt(), min(bytes.size.toLong(), b).toInt()) }

/** cos, sin of 2 pi p / 5, p = 0..4. */
private val ROT5 = DoubleArray(10) { i -> if (i and 1 != 0) sin(2 * PI * (i shr 1) / 5) else cos(2 * PI * (i shr 1) / 5) }

class Source(
    var info: SourceInfo,
    private val reader: ByteReader?,
    /** Where the samples start in the file, and how a sample is laid out there. */
    private val offset: Long = 0,
    private val swap: Boolean = false,
    private val channels: Int = 2,
    /** A sound recording decoded whole by the phone (MP3 and the like). */
    private val pcm: FloatArray? = null,
) {
    /** The gain from full scale 1.0 to the capture's bytes: 128 for 8-bit I/Q (unscaled), else 127 over the peak. */
    val gain: Double get() = if (info.kind == SourceKind.IQ && (info.fmt == IqFormat.CU8 || info.fmt == IqFormat.CS8)) 128.0 else gainForPeak(info.peak)

    private var measured = 0.0
    /**
     * The recording's real peak, for setting a sound level (CONVERT to AUDIO AM). `info.peak` is 1 for 8-bit I/Q,
     * which is never scaled for the capture; here it is measured as for the other layouts (whole, or 64 spread windows
     * of a big file), once. Twin of source.ts levelPeak.
     */
    fun levelPeak(): Double {
        val i = info
        if (!(i.kind == SourceKind.IQ && (i.fmt == IqFormat.CU8 || i.fmt == IqFormat.CS8)) || reader == null) return i.peak
        if (measured == 0.0) measured = max(1e-9, measurePeak(reader, offset, i.nSamples * i.fmt.sampleBytes, i.fmt, swap))
        return measured
    }

    /** One channel of a sound recording, samples [a, b), zero outside the recording. */
    fun readReal(a: Long, b: Long): FloatArray {
        val out = FloatArray((b - a).toInt()); val n = info.nSamples
        val a0 = max(0L, a); val b0 = min(n, b)
        if (b0 <= a0) return out
        if (pcm != null) { System.arraycopy(pcm, a0.toInt(), out, (a0 - a).toInt(), (b0 - a0).toInt()); return out }
        val vb = info.fmt.valueBytes; val ch = channels
        val bytes = reader!!.read(offset + a0 * vb * ch, offset + b0 * vb * ch)
        val v = decodeValues(bytes, info.fmt, swap)
        for (i in 0 until (b0 - a0).toInt()) { val k = i * ch; if (k < v.size) out[(a0 - a).toInt() + i] = v[k] }
        return out
    }

    /** Samples [start, start + count) as interleaved I, Q floats (sound: its analytic signal), zero past the end. */
    fun readF(start: Long, count: Int): FloatArray {
        if (info.kind == SourceKind.AUDIO) {
            val m = HILBERT_DELAY
            val real = readReal(start - m, start + count + m)
            return analytic(real, m, count)
        }
        val n = info.nSamples; val a = max(0L, min(n, start)); val b = max(a, min(n, start + count))
        val sb = info.fmt.sampleBytes
        val out = FloatArray(2 * count)
        if (b > a) {
            val v = decodeF(reader!!.read(offset + a * sb, offset + b * sb), info.fmt, swap)
            System.arraycopy(v, 0, out, (2 * (a - start)).toInt(), min(v.size, out.size - (2 * (a - start)).toInt()))
        }
        return out
    }

    /**
     * How many times a recording is upsampled for the capture, whose finder needs about 250 kHz to see a burst: sound
     * always (see upFactor), I/Q only below 125 kHz (narrow recordings); and the rate the capture reads at.
     */
    val up: Int get() = if (info.kind == SourceKind.AUDIO || info.rate < 125_000) upFactor(info.rate) else 1
    /** Whether the capture reads this recording upsampled and moved up (sound, or narrow I/Q), rather than as it is. */
    val lifted: Boolean get() = info.kind == SourceKind.AUDIO || up > 1
    val captureRate: Double get() = info.rate * up
    val captureSamples: Long get() = info.nSamples * up
    /** Where zero frequency lands for the capture when lifted: a fifth of its rate up (else 0). Bursts are moved back by it. */
    val captureShift: Double get() = if (lifted) captureRate / 5 else 0.0

    /**
     * Samples [start, start + count) at the capture's rate as signed bytes. 8-bit I/Q is copied across exactly as
     * before; sound is its analytic signal upsampled to about 250 kHz (see Audio.kt).
     */
    fun readI8(start: Long, count: Int): ByteArray {
        val f = info.fmt
        if (lifted) {
            val k = up
            val a = Math.floorDiv(start, k.toLong()) - INTERP_HALF
            val b = Math.floorDiv(start + count + k - 1, k.toLong()) + INTERP_HALF
            val v = upsample(readF(a, (b - a).toInt()), a, k, start, count); val g = gain; val out = ByteArray(v.size)
            // moved up by a fifth of the capture rate, clear of the finder's center: the phase repeats every 5 samples
            for (j in 0 until count) {
                val p = ((start + j) % 5).toInt(); val c = ROT5[2 * p]; val sn = ROT5[2 * p + 1]; val i = v[2 * j].toDouble(); val q = v[2 * j + 1].toDouble()
                val x = Math.round((i * c - q * sn) * g); val y = Math.round((i * sn + q * c) * g)
                out[2 * j] = (if (x > 127) 127 else if (x < -128) -128 else x).toByte(); out[2 * j + 1] = (if (y > 127) 127 else if (y < -128) -128 else y).toByte()
            }
            return out
        }
        if (info.kind == SourceKind.IQ && (f == IqFormat.CU8 || f == IqFormat.CS8)) {
            val n = info.nSamples; val a = max(0L, min(n, start)); val b = max(a, min(n, start + count))
            if (b <= a) return ByteArray(0)
            return decodeI8(reader!!.read(offset + a * 2, offset + b * 2), f, 128.0)
        }
        val v = readF(start, count); val g = gain
        return ByteArray(v.size) { val x = Math.round(v[it] * g); (if (x > 127) 127 else if (x < -128) -128 else x).toByte() }
    }
}

/** A file's first bytes, for headers and sniffing. */
private const val HEAD = 1 shl 18

/**
 * The peak of a recording: the whole of it when under 64 MB, else 64 windows of 64 KB spread evenly through it
 * (the first and last included). Values are |I|, |Q| (or |x| for one channel).
 */
private fun measurePeak(read: ByteReader, offset: Long, bytes: Long, fmt: IqFormat, swap: Boolean): Double {
    val vb = fmt.valueBytes
    if (bytes <= 64L shl 20) {
        var p = 0.0
        var a = 0L
        while (a < bytes) { p = max(p, peakOf(decodeValues(read.read(offset + a, offset + min(bytes, a + (8L shl 20))), fmt, swap))); a += 8L shl 20 }
        return p
    }
    val win = 64L shl 10; val step = (bytes - win).toDouble() / 63
    var p = 0.0
    for (k in 0 until 64) {
        val a = Math.floor(k * step / vb).toLong() * vb
        p = max(p, peakOf(decodeValues(read.read(offset + a, offset + a + win), fmt, swap)))
    }
    return p
}

private class Named(val rate: Double, val rateFrom: From, val centerHz: Double, val centerFrom: From)

/** Rate and center from a file name, or the guess. */
private fun fromName(name: String, o: OpenOpts): Named {
    val r = rateFromName(name); val c = freqFromName(name)?.toDouble()
    return Named(o.rate ?: r ?: o.guessRate ?: 2_000_000.0, if (o.rate != null && o.rate != 0.0) From.USER else if (r != null) From.NAME else From.GUESS,
        o.centerHz ?: c ?: 0.0, if (o.centerHz != null && o.centerHz != 0.0) From.USER else if (c != null && c != 0.0) From.NAME else From.NONE)
}

private fun extOf(name: String) = name.substringAfterLast('.')

/** Open a raw I/Q file (any of the layouts, by extension or sniffed). */
fun openRaw(name: String, size: Long, read: ByteReader, o: OpenOpts = OpenOpts(), offset: Long = 0, length: Long = size - offset, swap: Boolean = false, fixed: IqFormat? = null): Source {
    val head = read.read(offset, offset + min(length, HEAD.toLong()))
    val fmt: IqFormat; val fmtFrom: From; val fmtWhy: String; var sure = true
    val byName = formatFromName(name)
    if (o.fmt != null) { fmt = o.fmt; fmtFrom = From.USER; fmtWhy = "set by hand" }
    else if (fixed != null) { fmt = fixed; fmtFrom = From.META; fmtWhy = "from the metadata" }
    else if (byName != null && !vagueName(name)) { fmt = byName; fmtFrom = From.NAME; fmtWhy = "from the .${extOf(name)} extension" }
    else {
        val s = sniffFormat(head)
        // a vague name that this app has always read as unsigned (.iq .raw) stays unsigned unless the bytes plainly say otherwise
        if (byName != null && !s.sure) { fmt = byName; fmtFrom = From.NAME; fmtWhy = "from the .${extOf(name)} extension (the bytes did not say otherwise)"; sure = false }
        else { fmt = s.fmt; fmtFrom = From.SNIFF; fmtWhy = s.why; sure = s.sure }
    }
    val nm = fromName(name, o)
    val nSamples = length / fmt.sampleBytes
    val peak = if (fmt == IqFormat.CU8 || fmt == IqFormat.CS8) 1.0 else measurePeak(read, offset, nSamples * fmt.sampleBytes, fmt, swap)
    return Source(SourceInfo(name, SourceKind.IQ, fmt, fmtFrom, fmtWhy, sure, nm.rate, nm.rateFrom, nm.centerHz, nm.centerFrom, nSamples, emptyList(), peak, fmt.id),
        read, offset, swap)
}

/** Open a WAV: two channels as I/Q (unless marked as sound), one as sound. */
fun openWav(name: String, size: Long, read: ByteReader, o: OpenOpts = OpenOpts()): Source? {
    val w = parseWav(read.read(0, min(size, HEAD.toLong())), size) ?: return null
    val audio = w.channels != 2 || o.wavAudio
    val fmt = o.fmt ?: w.fmt
    val vb = w.fmt.valueBytes; val frames = w.dataBytes / (vb * w.channels)
    val centerName = freqFromName(name)?.toDouble()
    val peak = measurePeak(read, w.dataOffset, frames * vb * w.channels, fmt, false)
    val info = SourceInfo(name, if (audio) SourceKind.AUDIO else SourceKind.IQ, fmt, if (o.fmt != null) From.USER else From.HEADER,
        "WAV ${if (w.float) "float" else "integer"} ${w.bits}-bit, ${w.channels} channel${if (w.channels == 1) "" else "s"}", true,
        o.rate ?: w.rate, if (o.rate != null) From.USER else From.HEADER,
        o.centerHz ?: w.centerHz ?: centerName ?: 0.0, if (o.centerHz != null) From.USER else if (w.centerHz != null) From.HEADER else if (centerName != null) From.NAME else From.NONE,
        frames, emptyList(), peak, if (audio) "WAV sound" else "WAV I/Q")
    return Source(info, read, w.dataOffset, false, w.channels)
}

/** What opening a file gave: a source, or why not. */
sealed class Opened {
    class Ok(val src: Source) : Opened()
    class Err(val why: String) : Opened()
}

/** Open a SigMF recording: its metadata and its data file (or both inside a `.sigmf` archive). */
fun openSigmf(metaText: String, dataName: String, dataSize: Long, read: ByteReader, o: OpenOpts = OpenOpts(), dataOffset: Long = 0): Opened {
    val m = parseSigmfMeta(metaText) ?: return Opened.Err("the .sigmf-meta is not valid JSON")
    val mf = m.fmt ?: return Opened.Err("datatype ${m.datatype.ifEmpty { "(none)" }} is not one this reads")
    val nm = fromName(dataName, o)
    val rate = o.rate ?: m.rate ?: nm.rate; val centerHz = o.centerHz ?: m.centerHz ?: nm.centerHz
    val rateFrom = if (o.rate != null) From.USER else if (m.rate != null && m.rate != 0.0) From.META else nm.rateFrom
    val centerFrom = if (o.centerHz != null) From.USER else if (m.centerHz != null && m.centerHz != 0.0) From.META else nm.centerFrom
    val fmt = o.fmt ?: mf
    if (m.real) {
        val vb = fmt.valueBytes; val n = dataSize / vb
        val peak = measurePeak(read, dataOffset, n * vb, fmt, m.swap)
        return Opened.Ok(Source(SourceInfo(dataName, SourceKind.AUDIO, fmt, if (o.fmt != null) From.USER else From.META, "SigMF ${m.datatype}", true,
            rate, rateFrom, centerHz, centerFrom, n, m.annotations, peak, "SigMF sound"), read, dataOffset, m.swap, 1))
    }
    val s = openRaw(dataName, dataOffset + dataSize, read, o.copy(fmt = fmt), dataOffset, dataSize, m.swap, fmt)
    s.info = s.info.copy(rate = rate, rateFrom = rateFrom, centerHz = centerHz, centerFrom = centerFrom, fmtFrom = if (o.fmt != null) From.USER else From.META,
        fmtWhy = "SigMF ${m.datatype}", annotations = m.annotations, container = "SigMF")
    return Opened.Ok(s)
}

/** A `.sigmf` archive: its first .sigmf-meta and the .sigmf-data beside it. */
fun openSigmfArchive(name: String, size: Long, read: ByteReader, o: OpenOpts = OpenOpts()): Opened {
    val ents = tarEntries(read, size)
    val meta = ents.firstOrNull { it.name.endsWith(".sigmf-meta") } ?: return Opened.Err("no .sigmf-meta inside the archive")
    val base = meta.name.removeSuffix(".sigmf-meta")
    val data = ents.firstOrNull { it.name == "$base.sigmf-data" } ?: ents.firstOrNull { it.name.endsWith(".sigmf-data") } ?: return Opened.Err("no .sigmf-data inside the archive")
    val text = String(read.read(meta.offset, meta.offset + meta.size), Charsets.UTF_8)
    val s = openSigmf(text, data.name.substringAfterLast('/').ifEmpty { name }, data.size, read, o, data.offset)
    if (s is Opened.Ok) s.src.info = s.src.info.copy(name = name)
    return s
}

/** A sound recording decoded by the phone: one channel of floats at its rate. */
fun openPcm(name: String, pcm: FloatArray, rate: Double, o: OpenOpts = OpenOpts()): Source {
    val c = freqFromName(name)?.toDouble()
    return Source(SourceInfo(name, SourceKind.AUDIO, IqFormat.CF32, From.HEADER, "sound, decoded by the phone (left channel)", true,
        rate, From.HEADER, o.centerHz ?: c ?: 0.0, if (o.centerHz != null) From.USER else if (c != null) From.NAME else From.NONE,
        pcm.size.toLong(), emptyList(), max(1e-9, peakOf(pcm)), "sound"), null, pcm = pcm)
}

/** A file to open: its name, size and a reader of its bytes. */
class FileIn(val name: String, val size: Long, val read: ByteReader)

private val SIGMF_PART = Regex("\\.sigmf-(meta|data)$", RegexOption.IGNORE_CASE)

/** Open whatever a file is, by its name (and header). `companions` are the other files picked with it (a SigMF pair). */
fun openFile(f: FileIn, o: OpenOpts = OpenOpts(), companions: List<FileIn> = emptyList()): Opened {
    val kind = kindFromName(f.name)
    if (kind == FileKind.WAV) return openWav(f.name, f.size, f.read, o)?.let { Opened.Ok(it) } ?: Opened.Err("not a WAV this reads (PCM 8, 16, 24, 32-bit or float)")
    if (kind == FileKind.SIGMF) return openSigmfArchive(f.name, f.size, f.read, o)
    if (kind == FileKind.SIGMF_META || kind == FileKind.SIGMF_DATA) {
        val base = SIGMF_PART.replace(f.name, "")
        val other = companions.firstOrNull { SIGMF_PART.replace(it.name, "") == base && it.name != f.name }
            ?: return Opened.Err("pick the .sigmf-${if (kind == FileKind.SIGMF_META) "data" else "meta"} file with it")
        val meta = if (kind == FileKind.SIGMF_META) f else other; val data = if (kind == FileKind.SIGMF_META) other else f
        return openSigmf(String(meta.read.read(0, meta.size), Charsets.UTF_8), data.name, data.size, data.read, o)
    }
    return Opened.Ok(openRaw(f.name, f.size, f.read, o))
}
