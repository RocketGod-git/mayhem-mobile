package com.rocketgod.mayhem.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rocketgod.mayhem.Diag
import com.rocketgod.mayhem.core.analyzer.closedNote
import com.rocketgod.mayhem.core.analyzer.fileViewHelp
import com.rocketgod.mayhem.core.analyzer.Analyzer
import com.rocketgod.mayhem.core.analyzer.ByteReader
import com.rocketgod.mayhem.core.analyzer.FileIn
import com.rocketgod.mayhem.core.analyzer.FileKind
import com.rocketgod.mayhem.core.analyzer.From
import com.rocketgod.mayhem.core.analyzer.IqFormat
import com.rocketgod.mayhem.core.analyzer.OpenOpts
import com.rocketgod.mayhem.core.analyzer.Opened
import com.rocketgod.mayhem.core.analyzer.RAW_FORMATS
import com.rocketgod.mayhem.core.analyzer.REGION_LEAD_S
import com.rocketgod.mayhem.core.analyzer.traceLevel
import com.rocketgod.mayhem.core.analyzer.Source
import com.rocketgod.mayhem.core.analyzer.SourceInfo
import com.rocketgod.mayhem.core.analyzer.SourceKind
import com.rocketgod.mayhem.core.analyzer.TARGETS
import com.rocketgod.mayhem.core.analyzer.Target
import com.rocketgod.mayhem.core.analyzer.ViewReq
import com.rocketgod.mayhem.core.analyzer.ViewTile
import com.rocketgod.mayhem.core.analyzer.burstOf
import com.rocketgod.mayhem.core.analyzer.captureSource
import com.rocketgod.mayhem.core.analyzer.convert
import com.rocketgod.mayhem.core.analyzer.kindFromName
import com.rocketgod.mayhem.core.analyzer.movedBy
import com.rocketgod.mayhem.core.analyzer.openFile
import com.rocketgod.mayhem.core.analyzer.openPcm
import com.rocketgod.mayhem.core.analyzer.renderView
import com.rocketgod.mayhem.core.analyzer.targetFits
import com.rocketgod.mayhem.core.analyzer.targetName
import java.io.Closeable
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/*
 * The Analyzer's files: what IMPORT opened (any I/Q layout, WAV, SigMF, sound), what was worked out about each and
 * how to change it, and the full-screen FILE VIEW of one: the whole recording as a spectrogram (time across,
 * frequency up) with zoom and pan in both, time and frequency cursors, a symbol grid, and the amplitude and
 * frequency under it; a stretch picked on it is ANALYZED as a burst. CONVERT writes a file in any other format.
 *
 * The files are read through the document picker a window at a time (core/analyzer/Source.kt), on background
 * threads, a job id per file (the web runs the same jobs in its worker). Twin of web/src/analyzer-files-ui.ts and
 * the iPad/Mac App/ui/AnalyzerFiles.swift.
 */

private fun fmtF(f: String, vararg a: Any?) = String.format(Locale.US, f, *a)
/** A rate as text: Msps or ksps, without trailing zeros (as the web's +x.toFixed(3)). */
internal fun rateText(r: Double): String = if (r >= 1e6) "${trimNum(r / 1e6)} Msps" else "${trimNum(r / 1e3)} ksps"
private fun trimNum(v: Double): String = fmtF("%.3f", v).trimEnd('0').trimEnd('.')
internal fun hzText(hz: Double): String = if (abs(hz) >= 1e6) fmtF("%.4f MHz", hz / 1e6) else if (abs(hz) >= 1e3) fmtF("%.2f kHz", hz / 1e3) else fmtF("%.0f Hz", hz)

/** A time as text, its decimals following `step` (as the web's fmtTime). */
internal fun fmtTime(sec: Double, step: Double = 0.0): String {
    val a = abs(sec)
    fun d(v: Double, s: Double): String { val n = max(0, min(6, if (s > 0) -floor(log10(s)).toInt() else 3)); return fmtF("%.${n}f", v) }
    if (a < 1e-3) return "${d(sec * 1e6, step * 1e6)} µs"
    if (a < 1) return "${d(sec * 1e3, step * 1e3)} ms"
    return "${d(sec, step)} s"
}

/** Round tick marks for an axis from t0 to t1 over px pixels, about minPx apart. */
private class Ticks(val step: Double, val at: List<Double>)
private fun ticks(t0: Double, t1: Double, px: Float, minPx: Float): Ticks {
    val span = max(1e-12, t1 - t0); val raw = span / max(1.0, (px / minPx).toDouble())
    val p = 10.0.pow(floor(log10(raw)))
    val step = listOf(1.0, 2.0, 5.0, 10.0).map { it * p }.firstOrNull { it >= raw } ?: (10 * p)
    val at = ArrayList<Double>()
    var t = ceil(t0 / step) * step
    while (t < t1 && at.size < 500) { at.add(t); t += step }
    return Ticks(step, at)
}

/** The rate presets offered when a file does not say. */
private val RATE_PRESETS = listOf("250k" to 250e3, "1M" to 1e6, "2M" to 2e6, "2.4M" to 2.4e6, "8M" to 8e6, "10M" to 10e6, "20M" to 20e6)
private val RATE_UNITS = listOf("Msps" to 1e6, "ksps" to 1e3)
private val FROM_LABEL = mapOf(From.HEADER to "header", From.META to "SigMF", From.NAME to "file name", From.SNIFF to "bytes", From.USER to "set by hand", From.GUESS to "GUESS", From.NONE to "unknown")

/** The MIME types the IMPORT picker offers: anything (a recording's extension rarely has a type of its own). */
internal val IMPORT_TYPES = arrayOf("*/*")

// ---- reading a picked document a window at a time -------------------------------------------------------------------

/**
 * Bytes [a, b) of a picked document. Positional reads on its file descriptor where the provider gives a real file
 * (most do); otherwise its input stream, read on in order and opened again to go back (a scan reads in order, so it
 * streams). Safe from several threads.
 */
internal class SafReader(private val ctx: Context, private val uri: Uri) : ByteReader, Closeable {
    private val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
    private val channel: FileChannel? = pfd?.let { p -> runCatching { FileInputStream(p.fileDescriptor).channel.also { it.size() } }.getOrNull() }
    @Volatile private var seekable = channel != null
    private var stream: InputStream? = null
    private var pos = 0L
    val size: Long = runCatching { channel?.size() }.getOrNull() ?: pfd?.statSize?.takeIf { it >= 0 } ?: -1L

    override fun read(a: Long, b: Long): ByteArray {
        val n = max(0L, b - a).toInt()
        if (n == 0) return ByteArray(0)
        if (seekable) {
            val ch = channel!!
            val buf = ByteBuffer.allocate(n)
            try {
                var p = a
                while (buf.hasRemaining()) { val k = ch.read(buf, p); if (k <= 0) break; p += k }
                return if (buf.position() == n) buf.array() else buf.array().copyOf(buf.position())
            } catch (e: Exception) { seekable = false }
        }
        return synchronized(this) {
            if (stream == null || a < pos) { stream?.close(); stream = ctx.contentResolver.openInputStream(uri); pos = 0 }
            val s = stream ?: return@synchronized ByteArray(0)
            while (pos < a) { val k = s.skip(a - pos); if (k <= 0) { if (s.read() < 0) break; pos++ } else pos += k }
            val out = ByteArray(n); var got = 0
            while (got < n) { val k = s.read(out, got, n - got); if (k < 0) break; got += k }
            pos += got
            if (got == n) out else out.copyOf(got)
        }
    }

    override fun close() { runCatching { channel?.close() }; runCatching { pfd?.close() }; runCatching { stream?.close() } }
}

/** A picked document's size: from its descriptor, else what the provider says, else counted by reading it through. */
private fun sizeOf(ctx: Context, uri: Uri, r: SafReader): Long {
    if (r.size >= 0) return r.size
    runCatching { ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null } }
        .getOrNull()?.let { if (it >= 0) return it }
    return runCatching { ctx.contentResolver.openInputStream(uri)?.use { s -> var n = 0L; val buf = ByteArray(1 shl 16); while (true) { val k = s.read(buf); if (k < 0) break; n += k }; n } }.getOrNull() ?: 0L
}

internal fun displayNameOf(ctx: Context, uri: Uri): String =
    runCatching { ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull()
        ?: uri.lastPathSegment?.substringAfterLast('/') ?: "import.cu8"

/**
 * Sound the phone decodes (MP3, OGG, FLAC, M4A …): its left channel as floats, at its own rate. Null when no
 * decoder takes it.
 */
private fun decodeSound(ctx: Context, uri: Uri): Pair<FloatArray, Double>? {
    val ex = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        ex.setDataSource(ctx, uri, null)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec = c
        c.configure(fmt, null, null, 0)
        c.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).toDouble()
        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var float = false
        var out = FloatArray(1 shl 20); var n = 0
        val info = MediaCodec.BufferInfo()
        var inDone = false; var outDone = false
        while (!outDone) {
            if (!inDone) {
                val ii = c.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    val buf = c.getInputBuffer(ii)!!
                    val size = ex.readSampleData(buf, 0)
                    if (size < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { c.queueInputBuffer(ii, 0, size, ex.sampleTime, 0); ex.advance() }
                }
            }
            val oi = c.dequeueOutputBuffer(info, 10_000)
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val of = c.outputFormat
                rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE).toDouble(); channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                float = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            } else if (oi >= 0) {
                val buf = c.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                buf.position(info.offset); buf.limit(info.offset + info.size)
                val ch = max(1, channels)
                if (float) {
                    val fb = buf.asFloatBuffer(); val frames = fb.remaining() / ch
                    if (out.size < n + frames) out = out.copyOf(max(out.size * 2, n + frames))
                    for (k in 0 until frames) out[n++] = fb.get(k * ch)
                } else {
                    val sb = buf.asShortBuffer(); val frames = sb.remaining() / ch
                    if (out.size < n + frames) out = out.copyOf(max(out.size * 2, n + frames))
                    for (k in 0 until frames) out[n++] = sb.get(k * ch) / 32768f
                }
                c.releaseOutputBuffer(oi, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            }
        }
        return out.copyOf(n) to rate
    } catch (e: Exception) {
        Diag.log("Analyzer: could not decode the sound: ${e.message}")
        return null
    } finally {
        runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { ex.release() }
    }
}

// ---- the open files -----------------------------------------------------------------------------------------------

/** A reading or converting job's progress. */
internal data class Prog(val done: Long = 0, val total: Long = 0, val on: Boolean = false)

/** What the person set by hand for a file. */
internal data class FileOpts(val fmt: IqFormat? = null, val rate: Double? = null, val centerHz: Double? = null, val wavAudio: Boolean = false)

/** One file opened in the panel (a SigMF pair counts as one). */
internal class OpenFile(val fid: Int, val name: String, val uris: List<Uri>, val pcm: Pair<FloatArray, Double>?) {
    var info by mutableStateOf<SourceInfo?>(null)
    var error by mutableStateOf("")
    var opts by mutableStateOf(FileOpts())
    var scan by mutableStateOf(Prog(on = true))
    var conv by mutableStateOf(Prog())
    var convTo by mutableStateOf(Target.CS16)
    /** Its card shows the facts and settings (tap its name); folded, it is one line, so the burst list keeps the screen. */
    var open by mutableStateOf(false)
    @Volatile var src: Source? = null
    val readers = ArrayList<SafReader>()
    /** Bumped to stop the running scan or convert; the view's job, likewise. */
    val job = AtomicInteger(0)
}

/**
 * The files panel's state and jobs. Scans and conversions run on their own threads; the file view's pictures on one
 * thread of their own, a newer request ending an older one. State is written on the main thread.
 */
internal object AnFiles {
    val files = mutableStateListOf<OpenFile>()
    private var nextFid = 1
    private val main = Handler(Looper.getMainLooper())
    private val jobs = Executors.newCachedThreadPool { r -> Thread(r, "analyzer-files").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    private val viewer = Executors.newSingleThreadExecutor { r -> Thread(r, "analyzer-view").apply { isDaemon = true } }
    private var guessRate = 2e6
    private var guessCenter = 0.0
    private var prefs: android.content.SharedPreferences? = null
    /** ANALYZE asked for a burst: the screen opens it when it comes (its id, bumped to say "now"). */
    var openReq by mutableIntStateOf(0)

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.getSharedPreferences("analyzer", Context.MODE_PRIVATE)
        prefs = p
        guessRate = p.getFloat("fileRate", 2e6f).toDouble().takeIf { it > 0 } ?: 2e6
        guessCenter = p.getLong("fileCenter", 0L).toDouble()
    }

    private fun ui(f: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) f() else main.post(f) }

    /**
     * Open what was picked. Sessions and Flipper files are handed back (the screen reads those itself, as before);
     * a .sigmf-meta and its .sigmf-data picked together open as one; sound that is not WAV is decoded first.
     */
    fun open(ctx: Context, picked: List<Uri>): List<Pair<Uri, String>> {
        init(ctx)
        val rest = ArrayList<Pair<Uri, String>>()
        val named = picked.map { it to displayNameOf(ctx, it) }
        val used = HashSet<Uri>()
        val part = Regex("\\.sigmf-(meta|data)$", RegexOption.IGNORE_CASE)
        for ((u, name) in named) {
            if (u in used) continue
            val kind = kindFromName(name)
            if (kind == FileKind.SESSION || kind == FileKind.SUB) { rest.add(u to name); continue }
            if (kind == FileKind.SIGMF_META || kind == FileKind.SIGMF_DATA) {
                val base = part.replace(name, "")
                val mate = named.firstOrNull { (g, n) -> g != u && part.replace(n, "") == base }
                if (mate != null) used.add(mate.first)
                used.add(u)
                start(ctx, "$base.sigmf", if (mate != null) listOf(u, mate.first) else listOf(u), null)
                continue
            }
            used.add(u)
            if (kind == FileKind.AUDIO) {
                Analyzer.fileNote("DECODING $name…", "decoding $name")
                jobs.execute {
                    val pcm = decodeSound(ctx, u)
                    ui { if (pcm == null) Toast.makeText(ctx, "$name, the phone cannot decode it", Toast.LENGTH_LONG).show() else start(ctx, name, emptyList(), pcm) }
                }
                continue
            }
            start(ctx, name, listOf(u), null)
        }
        return rest
    }

    private fun start(ctx: Context, name: String, uris: List<Uri>, pcm: Pair<FloatArray, Double>?) {
        val f = OpenFile(nextFid++, name, uris, pcm)
        files.add(f)
        send(ctx, f)
    }

    /** Open (or open again with new settings) and scan a file. */
    private fun send(ctx: Context, f: OpenFile) {
        f.scan = Prog(on = true); f.error = ""; f.info = null
        val my = f.job.incrementAndGet()
        val o = f.opts
        val opts = OpenOpts(o.fmt, o.rate, o.centerHz ?: guessCenter.takeIf { it != 0.0 }, o.wavAudio, guessRate)
        jobs.execute {
            val got = runCatching {
                if (f.pcm != null) Opened.Ok(openPcm(f.name, f.pcm.first, f.pcm.second, opts))
                else {
                    synchronized(f.readers) { if (f.readers.isEmpty()) for (u in f.uris) f.readers.add(SafReader(ctx, u)) }
                    val all = f.uris.mapIndexed { i, u -> val r = f.readers[i]; FileIn(displayNameOf(ctx, u), sizeOf(ctx, u, r), r) }
                    openFile(all[0], opts, all.drop(1))
                }
            }.getOrElse { Opened.Err(it.message ?: "could not read it") }
            if (got is Opened.Err) { ui { f.error = got.why; f.scan = Prog() }; Analyzer.fileNote("${f.name}: ${got.why.uppercase(Locale.US)}", "${f.name}: ${got.why}"); return@execute }
            val src = (got as Opened.Ok).src
            f.src = src
            ui { f.info = src.info; if (fv == f.fid && cols == 0) fit() }
            scanNow(f, src, my)
        }
    }

    /** Every burst in a file, as if heard off the air: the whole file through a fresh capture, a window at a time. */
    private fun scanNow(f: OpenFile, src: Source, my: Int) {
        val total = src.captureSamples
        var last = 0L
        val count = runCatching {
            captureSource({ s, c -> src.readI8(s, c) }, total, src.captureRate, src.info.name, { b -> Analyzer.fileBurst(b.movedBy(-src.captureShift), src.info.centerHz.roundToLong()) },
                progress = { d -> val now = System.currentTimeMillis(); if (now - last > 250) { last = now; ui { if (f.job.get() == my) f.scan = Prog(d, total, true) } } },
                stop = { f.job.get() != my })
        }.getOrElse { e -> ui { f.error = e.message ?: "could not read it" }; 0 }
        ui { if (f.job.get() == my) f.scan = Prog(total, total, false) }
        val i = src.info
        val rate = if (i.rate % 1e6 != 0.0) fmtF("%.3f", i.rate / 1e6) else fmtF("%.0f", i.rate / 1e6)
        val note = "${i.container}, $rate Msps${if (i.rateFrom == From.GUESS) " (a guess)" else ""}"
        Analyzer.fileNote("$count BURST${if (count == 1) "" else "S"} IN ${i.name}", "$count burst${if (count == 1) "" else "s"} in ${i.name} ($note)")
    }

    fun stop(f: OpenFile) { f.job.incrementAndGet(); f.scan = f.scan.copy(on = false); f.conv = f.conv.copy(on = false) }

    fun close(f: OpenFile) {
        stop(f)
        files.remove(f)
        // the file's line on the status goes with it; its bursts stay, and the line says so
        val name = f.info?.name ?: f.name
        Analyzer.fileNote(closedNote(name, Analyzer.bursts.value.count { it.b.src == name }), "closed $name")
        if (fv == f.fid) closeView()
        jobs.execute { synchronized(f.readers) { f.readers.forEach { it.close() }; f.readers.clear() } }
    }

    /** Read a file again with what the person set: its old bursts go, the new ones come in. */
    fun reread(ctx: Context, f: OpenFile) {
        stop(f)
        Analyzer.dropFrom(f.info?.name ?: f.name)
        send(ctx, f)
    }

    fun setRate(ctx: Context, f: OpenFile, rate: Double) {
        if (!(rate >= 1000)) return
        f.opts = f.opts.copy(rate = rate); guessRate = rate; prefs?.edit()?.putFloat("fileRate", rate.toFloat())?.apply()
        reread(ctx, f)
    }

    fun setCenter(ctx: Context, f: OpenFile, hz: Double) {
        f.opts = f.opts.copy(centerHz = hz); guessCenter = hz; prefs?.edit()?.putLong("fileCenter", hz.roundToLong())?.apply()
        reread(ctx, f)
    }

    /** CONVERT: the whole file written to the document the person picked, a block at a time. */
    fun convertTo(ctx: Context, f: OpenFile, t: Target, uri: Uri) {
        val src = f.src ?: return
        val my = f.job.incrementAndGet()
        val n = src.info.nSamples
        f.conv = Prog(0, n, true)
        jobs.execute {
            var last = 0L
            val name = runCatching {
                ctx.contentResolver.openOutputStream(uri)!!.buffered(1 shl 20).use { os ->
                    convert(src, t, { os.write(it) }, progress = { d -> val now = System.currentTimeMillis(); if (now - last > 250) { last = now; ui { f.conv = Prog(d, n, true) } } }, stop = { f.job.get() != my })
                }
            }.getOrElse { e -> ui { f.conv = Prog(); Toast.makeText(ctx, "Could not convert, ${e.message}", Toast.LENGTH_LONG).show() }; return@execute }
            val stopped = f.job.get() != my
            ui {
                f.conv = Prog()
                Toast.makeText(ctx, if (stopped) "CONVERT STOPPED, the file is not whole" else "CONVERTED TO $name", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---- the file view ----------------------------------------------------------------------------------------

    /** The file view: which file, and its window, tool, cursors, grid and selection. */
    var fv by mutableIntStateOf(0)
    var win by mutableStateOf(Win(0.0, 1.0, -1.0, 1.0))
    var tool by mutableIntStateOf(0)
    var curA by mutableStateOf<Cur?>(null)
    var curB by mutableStateOf<Cur?>(null)
    var grid by mutableStateOf<Grid?>(null)
    var sel by mutableStateOf<Win?>(null)
    var hideSpec by mutableStateOf(false)
    /**
     * The picture as it arrives, for one request: dB per column and row, and the waveform's extremes per column. Built
     * up on the viewer thread (the floor's sort and the painting took the main thread over a second for a whole file);
     * only the finished picture and the waveform's copy are handed to the screen.
     */
    private class Pic(val cols: Int, val rows: Int) {
        val db = FloatArray(cols * rows) { -200f }; val amp = FloatArray(2 * cols); val fq = FloatArray(2 * cols) { Float.NaN }
        var dbMax = -200f; var dbFloor = 0f
    }
    var cols = 0; private set
    var rows = 0; private set
    var reqWin = Win(0.0, 1.0, -1.0, 1.0); private set
    /** The spectrogram as a picture, remade as tiles arrive; [tick] bumps to redraw. */
    var image by mutableStateOf<ImageBitmap?>(null); private set
    var tick by mutableIntStateOf(0); private set
    /** The waveform's extremes per column as drawn: a copy made as each tile arrives, so the canvas sees every one. */
    class Wave(val cols: Int, val amp: FloatArray, val fq: FloatArray)
    var wave by mutableStateOf(Wave(0, FloatArray(0), FloatArray(0))); private set
    private val viewJob = AtomicInteger(0)
    /** The canvas width in pixels, for how many columns to ask for. */
    var canvasW = 800
    private var paper = 0; private var accent = 0; private var accent2 = 0

    class Win(val t0: Double, val t1: Double, val f0: Double, val f1: Double)
    class Cur(val t: Double, val f: Double)
    class Grid(val t0: Double, val per: Double)

    fun cur(): OpenFile? = files.firstOrNull { it.fid == fv }

    fun openView(fid: Int) { fv = fid; sel = null; curA = null; curB = null; grid = null; fit() }
    fun closeView() { fv = 0; viewJob.incrementAndGet(); cols = 0; image = null }

    /** The whole file, and its whole band (a sound's positive half: its analytic signal has nothing below zero). */
    fun fit() {
        val i = cur()?.info ?: return
        win = Win(0.0, i.nSamples.toDouble(), if (i.kind == SourceKind.AUDIO) 0.0 else -i.rate / 2, i.rate / 2)
        request(0)
    }

    fun setWin(t0In: Double, t1In: Double, f0In: Double, f1In: Double) {
        val i = cur()?.info ?: return
        val n = i.nSamples.toDouble()
        val len = max(64.0, min(n, t1In - t0In))
        val t0 = max(0.0, min(n - len, t0In))
        val fl = if (i.kind == SourceKind.AUDIO) 0.0 else -i.rate / 2
        val fw = max(i.rate / 4096, min(i.rate / 2 - fl, f1In - f0In))
        val f0 = max(fl, min(i.rate / 2 - fw, f0In))
        win = Win(t0, t0 + len, f0, f0 + fw)
        request()
    }

    private val reqRun = Runnable { requestNow() }
    /** Ask for the window, a moment after the last change (a drag sends many). */
    fun request(delayMs: Long = 120) { main.removeCallbacks(reqRun); main.postDelayed(reqRun, delayMs) }

    fun colorsFrom(paper: Color, accent: Color, accent2: Color) { this.paper = paper.toArgb(); this.accent = accent.toArgb(); this.accent2 = accent2.toArgb() }

    private fun requestNow() {
        val f = cur() ?: return
        val src = f.src ?: return
        val i = f.info ?: return
        val c = max(64, min(1200, canvasW)); val r = 256
        val my = viewJob.incrementAndGet()
        cols = c; rows = r
        val pic = Pic(c, r)
        reqWin = win
        image = null
        wave = Wave(c, pic.amp.copyOf(), pic.fq.copyOf())
        val s = sel
        val q = ViewReq(floor(win.t0).toLong(), ceil(win.t1).toLong(), win.f0, win.f1, c, r, s?.let { it.f0 to it.f1 })
        tick++
        viewer.execute {
            if (viewJob.get() != my) return@execute
            runCatching {
                renderView({ st, ct -> src.readF(st, ct) }, i.rate, q, { t ->
                    if (viewJob.get() == my) {
                        val img = onTile(pic, t); val wv = Wave(pic.cols, pic.amp.copyOf(), pic.fq.copyOf())
                        ui { if (viewJob.get() == my && fv == f.fid) { image = img; wave = wv; tick++ } }
                    }
                }, { viewJob.get() != my })
            }.onFailure { Diag.log("Analyzer: file view: ${it.message}") }
        }
    }

    /** A tile into the picture, on the viewer thread; returns the picture painted so far. */
    private fun onTile(p: Pic, t: ViewTile): ImageBitmap? {
        if (t.c1 > p.cols) return null
        val r = p.rows
        System.arraycopy(t.db, 0, p.db, t.c0 * r, t.db.size)
        System.arraycopy(t.amp, 0, p.amp, 2 * t.c0, t.amp.size); System.arraycopy(t.fq, 0, p.fq, 2 * t.c0, t.fq.size)
        for (v in t.db) if (v > p.dbMax) p.dbMax = v
        // the floor: the median of what has arrived, so noise sits dark and signals stand out
        val got = FloatArray(t.c1 * r); var k = 0
        for (i in 0 until t.c1 * r) { val v = p.db[i]; if (v > -199) got[k++] = v }
        if (k > 0) { java.util.Arrays.sort(got, 0, k); p.dbFloor = got[k shr 1] }
        return paint(p)
    }

    /** The spectrogram picture: paper to the accent (60%) to the second accent, as the web paints it. */
    private fun paint(p: Pic): ImageBitmap? {
        val cols = p.cols; val rows = p.rows; val db = p.db; val dbFloor = p.dbFloor; val dbMax = p.dbMax
        if (cols == 0 || rows == 0) return null
        val px = IntArray(cols * rows)
        val floorV = dbFloor; val span = max(10f, dbMax - floorV)
        fun ch(c: Int, s: Int) = (c shr s) and 0xff
        fun mix(a: Int, b: Int, t: Float): Int {
            val rr = (ch(a, 16) + (ch(b, 16) - ch(a, 16)) * t).toInt(); val gg = (ch(a, 8) + (ch(b, 8) - ch(a, 8)) * t).toInt(); val bb = (ch(a, 0) + (ch(b, 0) - ch(a, 0)) * t).toInt()
            return (0xff shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
        for (c in 0 until cols) for (r in 0 until rows) {
            val v = db[c * rows + r]
            if (v <= -199) { px[r * cols + c] = 0; continue }
            val t = ((v - floorV) / span).coerceIn(0f, 1f).toDouble().pow(1.4).toFloat()
            px[r * cols + c] = if (t < 0.6f) mix(paper, accent, t / 0.6f) else mix(accent, accent2, (t - 0.6f) / 0.4f)
        }
        return Bitmap.createBitmap(px, cols, rows, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    /** ANALYZE: the selection read as one burst, opened when it comes. */
    fun analyze(ctx: Context) {
        val f = cur() ?: return; val src = f.src ?: return; val s = sel ?: return
        Analyzer.fileNote("READING THE SELECTION…", "reading a selection of ${src.info.name}")
        jobs.execute {
            runCatching {
                val up = src.up; val rate = src.captureRate
                val lead = Math.round(REGION_LEAD_S * rate)
                val a = max(0L, Math.round(floor(s.t0) * up) - lead); val b = min(src.captureSamples, Math.round(ceil(s.t1) * up))
                val iq = src.readI8(a, (b - a).toInt())
                val bu = burstOf(iq, rate, (s.f0 + s.f1) / 2 + src.captureShift, a / rate, src.info.name).movedBy(-src.captureShift)
                Analyzer.fileBurst(bu, src.info.centerHz.roundToLong()) { kept -> ui { closeView(); openReq = kept.b.id } }
                Analyzer.fileNote("1 BURST IN ${src.info.name}", "1 burst in ${src.info.name} (the selection, as one burst)")
            }.onFailure { e -> ui { Toast.makeText(ctx, "Could not read the selection, ${e.message}", Toast.LENGTH_LONG).show() } }
        }
    }
}

// ---- the files panel ------------------------------------------------------------------------------------------------

/** A chip with a menu of choices under it. */
@Composable
internal fun PickBox(label: String, accent: Color, options: List<String>, modifier: Modifier = Modifier, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        ToggleBox("$label ▾", open, accent, Modifier.fillMaxHeight()) { open = true }
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o, fontFamily = Mono) }, onClick = { open = false; onPick(i) }) }
        }
    }
}

/** The rate keypad: a sample rate in Msps or ksps. */
@Composable
private fun RateKeypad(hint: String, accent: Color, onDone: (Double?) -> Unit) {
    var text by remember { mutableStateOf("") }
    fun finish(mult: Double) { val v = text.toDoubleOrNull(); onDone(if (v == null || v <= 0) null else v * mult) }
    KeypadDialog("SAMPLE RATE", text, hint, RATE_UNITS, false, accent, onKey = { text = keypadEdit(text, it) }, onUnit = { finish(it) },
        onHardKey = { k ->
            when {
                k == "esc" -> { onDone(null); true }
                k == "enter" -> { finish(if ((text.toDoubleOrNull() ?: 0.0) >= 1e4) 1.0 else 1e6); true }
                k == "bs" -> { text = keypadEdit(text, "bs"); true }
                k == "." || k == "," -> { text = keypadEdit(text, "."); true }
                k.length == 1 && k[0].isDigit() -> { text = keypadEdit(text, k); true }
                k == "m" -> { finish(1e6); true }
                k == "k" -> { finish(1e3); true }
                else -> false
            }
        }, onClose = { onDone(null) })
}

/** The files panel: one block per file opened, with what was worked out about it and how to change it. */
@Composable
internal fun FilesPanel(accent: Color, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val ctx = LocalContext.current
    if (AnFiles.files.isEmpty()) return
    var rateFor by remember { mutableStateOf<OpenFile?>(null) }
    var freqFor by remember { mutableStateOf<OpenFile?>(null) }
    // saveable ids, not the file: the picker is another activity, and this screen may be recreated before it returns
    var convFid by rememberSaveable { mutableIntStateOf(0) }
    var convTarget by rememberSaveable { mutableStateOf("") }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val fid = convFid; val t = Target.of(convTarget); convFid = 0; convTarget = ""
        if (uri == null) return@rememberLauncherForActivityResult
        val f = AnFiles.files.firstOrNull { it.fid == fid }
        if (f?.src == null || t == null) Toast.makeText(ctx, "Could not convert, the file is no longer open", Toast.LENGTH_LONG).show()
        else AnFiles.convertTo(ctx, f, t, uri)
    }
    Column(modifier.fillMaxWidth().panel(accent.copy(alpha = 0.5f)).verticalScroll(rememberScrollState()).padding(horizontal = d.dp(8f), vertical = d.dp(4f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        for (f in AnFiles.files.toList()) FileBlock(f, accent, onRate = { rateFor = f }, onFreq = { freqFor = f }, onConvert = { t ->
            val src = f.src ?: return@FileBlock
            convFid = f.fid; convTarget = t.id
            runCatching { saver.launch(targetName(src, t)) }
        })
    }
    rateFor?.let { f -> RateKeypad(f.info?.let { rateText(it.rate) } ?: "", accent) { v -> rateFor = null; if (v != null) AnFiles.setRate(ctx, f, Math.round(v).toDouble()) } }
    freqFor?.let { f -> FreqKeypad("CENTER", f.info?.centerHz?.takeIf { it > 0 }?.roundToLong(), accent) { hz -> freqFor = null; if (hz != null) AnFiles.setCenter(ctx, f, hz.toDouble()) } }
}

@Composable
private fun FileBlock(f: OpenFile, accent: Color, onRate: () -> Unit, onFreq: () -> Unit, onConvert: (Target) -> Unit) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val i = f.info
    fun pct(p: Prog) = if (p.total > 0) Math.round(p.done * 100.0 / p.total).toInt() else 0
    val status = when { f.error.isNotEmpty() -> f.error; i == null -> "opening…"; f.scan.on -> "reading ${pct(f.scan)}%"; f.conv.on -> "converting ${pct(f.conv)}%"; else -> "read" }
    Column(verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            // one line: tap it to show or fold the facts and settings
            val guess = i != null && i.rateFrom == From.GUESS
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = Palette.muted)) { append(if (f.open) "▾ " else "▸ ") }
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(f.name) }
                withStyle(SpanStyle(color = if (f.error.isNotEmpty()) Palette.danger else Palette.muted)) { append(" · $status") }
                if (guess && !f.open) withStyle(SpanStyle(color = Palette.accent2, fontWeight = FontWeight.Bold)) { append(" · RATE GUESSED") }
            }, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).clickable { f.open = !f.open }.padding(vertical = d.dp(4f)))
            ToggleBox("VIEW", false, accent, Modifier.fillMaxHeight(), dim = i == null) { if (i != null) AnFiles.openView(f.fid) }
            if (f.scan.on || f.conv.on) ToggleBox("STOP", false, accent, Modifier.fillMaxHeight()) { AnFiles.stop(f) }
            ToggleBox("✕", false, accent, Modifier.fillMaxHeight()) { AnFiles.close(f) }
        }
        if (i != null && f.open) {
            // the facts, each with where it came from; a guessed rate stands out
            val facts = buildAnnotatedString {
                val dim = SpanStyle(color = Palette.muted)
                append("${i.container} · ${i.fmt.label}${if (i.kind == SourceKind.AUDIO) " sound" else ""} ")
                withStyle(dim) { append("(${i.fmtWhy})") }
                append(" · ${rateText(i.rate)} ")
                withStyle(if (i.rateFrom == From.GUESS) SpanStyle(color = Palette.accent2, fontWeight = FontWeight.Bold) else dim) { append("(${FROM_LABEL[i.rateFrom]})") }
                append(" · ${if (i.centerHz != 0.0) hzText(i.centerHz) else "no center"} ")
                withStyle(dim) { append("(${FROM_LABEL[i.centerFrom]})") }
                append(" · " + fmtTime(i.nSamples / i.rate) + if (i.annotations.isNotEmpty()) " · ${i.annotations.size} marked" else "")
            }
            Text(facts, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9f))
            WrapRow(gap = d.dp(6f)) {
                if (i.kind == SourceKind.IQ && i.container != "SigMF" && !i.container.startsWith("WAV")) {
                    val opts = listOf("LAYOUT: AUTO") + RAW_FORMATS.map { it.label.uppercase(Locale.US) }
                    PickBox(f.opts.fmt?.label?.uppercase(Locale.US) ?: "LAYOUT: AUTO", accent, opts, Modifier.fillMaxHeight()) { k ->
                        f.opts = f.opts.copy(fmt = if (k == 0) null else RAW_FORMATS[k - 1]); AnFiles.reread(ctx, f)
                    }
                }
                if (i.rateFrom == From.GUESS || i.rateFrom == From.NAME || i.rateFrom == From.USER) {
                    val guess = i.rateFrom == From.GUESS
                    Box(Modifier.fillMaxHeight().then(if (guess) Modifier.border(2.dp, Palette.accent2, RoundedCornerShape(d.dp(12f))) else Modifier)) {
                        ToggleBox("RATE ${rateText(i.rate)}", false, accent, Modifier.fillMaxHeight()) { onRate() }
                    }
                    for ((l, v) in RATE_PRESETS) ToggleBox(l, abs(i.rate - v) < 1, accent, Modifier.fillMaxHeight()) { AnFiles.setRate(ctx, f, v) }
                }
                ToggleBox("FREQ ${if (i.centerHz != 0.0) hzText(i.centerHz) else "SET"}", false, accent, Modifier.fillMaxHeight()) { onFreq() }
                if (i.container.startsWith("WAV") && (i.container == "WAV I/Q" || f.opts.wavAudio))
                    ToggleBox("STEREO IS SOUND", f.opts.wavAudio, accent, Modifier.fillMaxHeight()) { f.opts = f.opts.copy(wavAudio = !f.opts.wavAudio); AnFiles.reread(ctx, f) }
                ToggleBox("READ AGAIN", false, accent, Modifier.fillMaxHeight()) { AnFiles.reread(ctx, f) }
                val targets = TARGETS.filter { targetFits(it, i.kind) }
                PickBox(f.convTo.label, accent, targets.map { it.label }, Modifier.fillMaxHeight()) { k -> f.convTo = targets[k] }
                ToggleBox("CONVERT", false, accent, Modifier.fillMaxHeight(), dim = f.conv.on) { if (!f.conv.on) onConvert(if (targetFits(f.convTo, i.kind)) f.convTo else targets[0]) }
            }
        }
        val on = if (f.scan.on) f.scan else if (f.conv.on) f.conv else null
        if (on != null && on.total > 0) Box(Modifier.fillMaxWidth().height(3.dp).background(Palette.line)) {
            Box(Modifier.fillMaxWidth((on.done.toFloat() / on.total).coerceIn(0f, 1f)).fillMaxHeight().background(accent))
        }
    }
}

// ---- the file view --------------------------------------------------------------------------------------------------

private val FV_TOOLS = listOf("SELECT", "MEASURE", "GRID", "PAN")

/** The file view, full screen like the burst view: the spectrogram with its controls on it, the waveform under it, the readouts. */
@Composable
internal fun FileViewDialog(accent: Color) {
    val f = AnFiles.cur() ?: return
    val i = f.info ?: return
    val d = rememberDims()
    val ctx = LocalContext.current
    AnFiles.colorsFrom(Palette.paper, accent, Palette.accent2)
    Dialog(onDismissRequest = { AnFiles.closeView() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        val shape = RoundedCornerShape(d.dp(14f))
        Column(Modifier.fillMaxSize().padding(d.dp(4f)).clip(shape).background(Palette.paper).border(1.5.dp, accent.copy(alpha = 0.8f), shape).padding(d.dp(10f)),
            verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Column(Modifier.weight(1f)) {
                    Text("FILE", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
                    Text("${f.name} · ${i.container} · ${rateText(i.rate)}${if (i.centerHz != 0.0) " · ${hzText(i.centerHz)}" else ""} · ${fmtTime(i.nSamples / i.rate)}",
                        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                ToggleBox("ANALYZE", AnFiles.sel != null, accent, Modifier.fillMaxHeight(), dim = AnFiles.sel == null) { if (AnFiles.sel != null) AnFiles.analyze(ctx) }
                ToggleBox("✕", false, accent, Modifier.fillMaxHeight()) { AnFiles.closeView() }
            }
            // the four tools at a width that fits MEASURE; on a phone CLEAR wraps under them
            WrapRow(gap = d.dp(6f)) {
                SegBar(FV_TOOLS, AnFiles.tool, accent, Modifier.width(d.dp(400f))) { AnFiles.tool = it }
                ToggleBox("CLEAR", false, accent, Modifier.fillMaxHeight()) { AnFiles.curA = null; AnFiles.curB = null; AnFiles.grid = null; AnFiles.sel = null; AnFiles.request(0) }
            }
            // the spectrogram, its hide button and its zoom row on it
            Box(Modifier.fillMaxWidth().then(if (AnFiles.hideSpec) Modifier.height(26.dp) else Modifier.weight(1f)).clip(RoundedCornerShape(8.dp)).border(1.dp, Palette.line, RoundedCornerShape(8.dp))) {
                if (!AnFiles.hideSpec) FvCanvas(i, accent, true, Modifier.fillMaxSize())
                Text(if (AnFiles.hideSpec) "▸" else "▾", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f),
                    modifier = Modifier.align(Alignment.TopStart).padding(3.dp).clip(RoundedCornerShape(6.dp)).background(Palette.surface.copy(alpha = 0.85f))
                        .clickable { AnFiles.hideSpec = !AnFiles.hideSpec }.padding(horizontal = 8.dp, vertical = 1.dp))
                Row(Modifier.align(Alignment.TopEnd).padding(3.dp).clip(RoundedCornerShape(6.dp)).background(Palette.surface.copy(alpha = 0.85f)), verticalAlignment = Alignment.CenterVertically) {
                    @Composable fun zb(l: String, go: () -> Unit) = Text(l, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f),
                        modifier = Modifier.clip(RoundedCornerShape(5.dp)).clickable { go() }.padding(horizontal = 8.dp, vertical = 2.dp))
                    val w = AnFiles.win
                    val mt = (w.t0 + w.t1) / 2; val mf = (w.f0 + w.f1) / 2; val lt = w.t1 - w.t0; val lf = w.f1 - w.f0
                    zb("−") { AnFiles.setWin(mt - lt, mt + lt, w.f0, w.f1) }
                    Text(fmtF("%.0f×", max(1.0, i.nSamples / max(1.0, lt))), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                    zb("+") { AnFiles.setWin(mt - lt / 4, mt + lt / 4, w.f0, w.f1) }
                    zb("F−") { AnFiles.setWin(w.t0, w.t1, mf - lf, mf + lf) }
                    zb("F+") { AnFiles.setWin(w.t0, w.t1, mf - lf / 4, mf + lf / 4) }
                    zb("FIT") { AnFiles.fit() }
                }
            }
            FvCanvas(i, accent, false, Modifier.fillMaxWidth().height(d.dp(130f)).clip(RoundedCornerShape(8.dp)).border(1.dp, Palette.line, RoundedCornerShape(8.dp)))
            Text(readoutText(i), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 3)
            if (i.annotations.isNotEmpty()) {
                Text("MARKED IN THE FILE · TAP ONE TO SELECT IT", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    i.annotations.take(200).forEachIndexed { k, a ->
                        ToggleBox("${a.label.ifEmpty { "#${k + 1}" }} · ${fmtTime(a.count / i.rate)}", false, Palette.ok, Modifier.fillMaxHeight()) {
                            val w = AnFiles.win
                            val f0 = a.fLo?.let { it - i.centerHz } ?: w.f0; val f1 = a.fHi?.let { it - i.centerHz } ?: w.f1
                            AnFiles.sel = AnFiles.Win(a.start.toDouble(), (a.start + a.count).toDouble(), f0, f1)
                            val pad = a.count * 0.2
                            AnFiles.setWin(a.start - pad, a.start + a.count + pad, w.f0, w.f1)
                        }
                    }
                }
            }
            Text(fileViewHelp(touch = true),
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
    }
}

/** The readout line: cursors, their differences, the grid, the selection; with nothing set, how much is shown. */
private fun readoutText(i: SourceInfo): String {
    fun t(s: Double) = fmtTime(s / i.rate, 1e-6)
    val parts = ArrayList<String>()
    fun at(c: AnFiles.Cur) = "${t(c.t)} · ${hzText(i.centerHz + c.f)}"
    val a = AnFiles.curA; val b = AnFiles.curB; val g = AnFiles.grid; val s = AnFiles.sel; val w = AnFiles.win
    if (a != null) parts.add("A ${at(a)}")
    if (b != null) parts.add("B ${at(b)}")
    if (a != null && b != null) {
        val dt = abs(b.t - a.t) / i.rate; val df = abs(b.f - a.f)
        parts.add("Δt ${fmtTime(dt, 1e-6)} · 1/Δt ${if (dt > 0) (if (1 / dt >= 1000) fmtF("%.3f kHz", 1 / dt / 1000) else fmtF("%.1f Hz", 1 / dt)) else "-"} · Δf ${hzText(df)}")
    }
    if (g != null) parts.add("GRID ${fmtTime(g.per / i.rate, 1e-7)} a symbol · ${fmtF("%.1f", i.rate / g.per)} baud")
    if (s != null) parts.add("SELECTED ${fmtTime((s.t1 - s.t0) / i.rate, 1e-6)} × ${hzText(s.f1 - s.f0)} at ${hzText(i.centerHz + (s.f0 + s.f1) / 2)}")
    return if (parts.isNotEmpty()) parts.joinToString(" · ") else "showing ${fmtTime((w.t1 - w.t0) / i.rate, 1e-6)} of ${fmtTime(i.nSamples / i.rate, 1e-6)}"
}

private fun tAt(x: Float, w: Float): Double { val v = AnFiles.win; return v.t0 + x / w * (v.t1 - v.t0) }
private fun fAt(y: Float, h: Float): Double { val v = AnFiles.win; return v.f1 - y / h * (v.f1 - v.f0) }
private fun xOf(t: Double, w: Float): Float { val v = AnFiles.win; return ((t - v.t0) / (v.t1 - v.t0) * w).toFloat() }
private fun yOf(f: Double, h: Float): Float { val v = AnFiles.win; return ((v.f1 - f) / (v.f1 - v.f0) * h).toFloat() }

/** One of the two canvases (`spec`: the spectrogram; else the waveform), drawn and touched. */
@Composable
private fun FvCanvas(i: SourceInfo, accent: Color, spec: Boolean, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val ink = Palette.ink; val muted = Palette.muted; val paper = Palette.paper; val acc2 = Palette.accent2; val ok = Palette.ok
    val tick = AnFiles.tick
    Canvas(modifier.onSizeChanged { if (spec) { AnFiles.canvasW = it.width; if (AnFiles.cols == 0) AnFiles.request(0) } }
        .pointerInput(i.name, spec) { fvGestures(this, i, spec) }
        .pointerInput(i.name, spec) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent()
                    if (e.type != PointerEventType.Scroll) continue
                    val ch = e.changes.firstOrNull() ?: continue
                    val dy = ch.scrollDelta.y; val dx = ch.scrollDelta.x
                    val w = AnFiles.win; val W = size.width.toFloat(); val H = size.height.toFloat()
                    val z = exp(max(-1.0, min(1.0, dy * 0.25)))
                    if (e.keyboardModifiers.isShiftPressed) { val s = (if (dy != 0f) dy else dx) * 0.1 * (w.t1 - w.t0); AnFiles.setWin(w.t0 + s, w.t1 + s, w.f0, w.f1) }
                    else if (e.keyboardModifiers.isAltPressed && spec) { val fc = fAt(ch.position.y, H); val fr = (fc - w.f0) / (w.f1 - w.f0); val len = (w.f1 - w.f0) * z; AnFiles.setWin(w.t0, w.t1, fc - fr * len, fc - fr * len + len) }
                    else { val tc = tAt(ch.position.x, W); val tr = (tc - w.t0) / (w.t1 - w.t0); val len = (w.t1 - w.t0) * z; AnFiles.setWin(tc - tr * len, tc - tr * len + len, w.f0, w.f1) }
                    ch.consume()
                }
            }
        }) {
        // each tile that arrives redraws both canvases: the count is read here and in the composition (a new count
        // makes a new drawing)
        if (AnFiles.tick < 0 || tick < 0) return@Canvas
        drawRect(paper)
        val W = size.width; val H = size.height
        val dp1 = 1.dp.toPx()
        val req = AnFiles.reqWin; val v = AnFiles.win
        fun xr(t: Double) = ((t - v.t0) / (v.t1 - v.t0) * W).toFloat()
        if (spec) {
            AnFiles.image?.let { img ->
                // the picture was made for the window asked for; drawn where that window sits in the live one (pans show at once)
                val x0 = xr(req.t0); val x1 = xr(req.t1); val y0 = yOf(req.f1, H); val y1 = yOf(req.f0, H)
                drawImage(img, IntOffset.Zero, IntSize(img.width, img.height), IntOffset(x0.toInt(), y0.toInt()), IntSize(max(1, (x1 - x0).toInt()), max(1, (y1 - y0).toInt())), filterQuality = FilterQuality.None)
            }
            // frequency labels down the left
            val fk = ticks(v.f0, v.f1, H, 40 * dp1)
            val st = TextStyle(color = ink, fontFamily = Mono, fontSize = 10.sp)
            for (fv in fk.at) {
                val y = yOf(fv, H); if (y < 32 * dp1) continue
                drawRect(ink.copy(alpha = 0.25f), Offset(0f, y), Size(6 * dp1, 1f))
                val tl = measurer.measure(hzText(i.centerHz + fv), st)
                drawText(tl, topLeft = Offset(8 * dp1, y - tl.size.height / 2))
            }
            overlay(this, W, H, i, true, measurer, ok, acc2, accent)
        } else {
            val half = H / 2
            drawRect(muted.copy(alpha = 0.4f), Offset(0f, half), Size(W, 1f))
            var freqLabel = ""
            val wv = AnFiles.wave; val cols = wv.cols; val amp = wv.amp; val fq = wv.fq
            if (cols > 0 && amp.size >= 2 * cols) {
                var top = 1e-9f; var flo = Float.POSITIVE_INFINITY; var fhi = Float.NEGATIVE_INFINITY
                for (c in 0 until cols) top = max(top, amp[2 * c + 1])
                // the frequency where something stands above the noise (see traceLevel)
                val lvl = traceLevel(amp, cols)
                for (c in 0 until cols) { val a = fq[2 * c]; val b = fq[2 * c + 1]; if (!a.isNaN() && amp[2 * c + 1] >= lvl) { flo = min(flo, a); fhi = max(fhi, b) } }
                if (flo == Float.POSITIVE_INFINITY) { flo = -1f; fhi = 1f }
                val fr = max(max(abs(flo), abs(fhi)), 1f)
                val x0 = xr(req.t0); val x1 = xr(req.t1); val cw = (x1 - x0) / cols
                // each half keeps a strip at its top for its label (and the bottom one a strip for the time axis), so no
                // trace runs under the text
                val lab = 13 * dp1; val axis = 12 * dp1
                val aTop = lab + 2 * dp1; val aH = half - aTop - 2; val fTop = half + lab + 3 * dp1; val fH = H - axis - fTop; val fMid = fTop + fH / 2
                for (c in 0 until cols) {
                    val x = x0 + c * cw
                    if (x + cw < 0 || x > W) continue
                    val a = amp[2 * c] / top; val b = amp[2 * c + 1] / top
                    drawRect(ok, Offset(x, aTop + (1 - b) * aH), Size(max(1f, cw), max(1f, (b - a) * aH)))
                    val p = fq[2 * c]; val q = fq[2 * c + 1]
                    if (!p.isNaN() && amp[2 * c + 1] >= lvl) { val ya = fMid - q / fr * (fH / 2 - 1); val yb = fMid - p / fr * (fH / 2 - 1); drawRect(acc2, Offset(x, ya), Size(max(1f, cw), max(1f, yb - ya))) }
                }
                freqLabel = "FREQUENCY ±${hzText(fr.toDouble())}${if (AnFiles.sel != null) " · SELECTED BAND" else ""}"
            }
            // time axis
            val tk = ticks(v.t0 / i.rate, v.t1 / i.rate, W, 90 * dp1)
            val st = TextStyle(color = ink, fontFamily = Mono, fontSize = 9.sp)
            for (t in tk.at) {
                val x = xr(t * i.rate)
                drawRect(ink.copy(alpha = 0.3f), Offset(x, H - 6 * dp1), Size(1f, 6 * dp1))
                val tl = measurer.measure(fmtTime(t, tk.step), st)
                drawText(tl, topLeft = Offset(x + 2 * dp1, H - 1 - tl.size.height))
            }
            overlay(this, W, H, i, false, measurer, ok, acc2, accent)
            // the labels last, on their own strips, over the selection's tint
            val ls = TextStyle(color = muted, fontFamily = Mono, fontSize = 9.sp)
            fun label(text: String, y: Float) { val tl = measurer.measure(text, ls); drawRect(paper, Offset(2 * dp1, y), Size(tl.size.width + 6 * dp1, 12 * dp1)); drawText(tl, topLeft = Offset(5 * dp1, y)) }
            label("AMPLITUDE", dp1)
            if (freqLabel.isNotEmpty()) label(freqLabel, half + dp1)
        }
    }
}

/** The selection, cursors, grid and marked regions over a canvas (`spec`: frequency is meaningful on it). */
private fun overlay(s: DrawScope, W: Float, H: Float, i: SourceInfo, spec: Boolean, measurer: TextMeasurer, ok: Color, acc2: Color, accent: Color) = with(s) {
    val dp1 = 1.dp.toPx()
    for (a in i.annotations) {
        val x0 = xOf(a.start.toDouble(), W); val x1 = xOf((a.start + a.count).toDouble(), W)
        if (x1 < 0 || x0 > W) continue
        val y0 = if (spec && a.fHi != null) yOf(a.fHi - i.centerHz, H) else 0f; val y1 = if (spec && a.fLo != null) yOf(a.fLo - i.centerHz, H) else H
        drawRect(ok.copy(alpha = 0.9f), Offset(x0, y0), Size(max(1f, x1 - x0), y1 - y0), style = Stroke(dp1))
        if (spec && a.label.isNotEmpty()) drawText(measurer.measure(a.label.take(24), TextStyle(color = ok, fontFamily = Mono, fontSize = 9.sp)), topLeft = Offset(x0 + 2 * dp1, max(0f, y0) + 2 * dp1))
    }
    AnFiles.sel?.let { sl ->
        val x0 = xOf(sl.t0, W); val x1 = xOf(sl.t1, W)
        val y0 = if (spec) yOf(sl.f1, H) else 0f; val y1 = if (spec) yOf(sl.f0, H) else H
        drawRect(acc2.copy(alpha = 0.14f), Offset(x0, y0), Size(x1 - x0, y1 - y0))
        drawRect(acc2, Offset(x0, y0), Size(x1 - x0, y1 - y0), style = Stroke(1.5f * dp1))
    }
    AnFiles.grid?.let { g ->
        if (g.per > 0) {
            val v = AnFiles.win
            val n0 = ceil((v.t0 - g.t0) / g.per).toLong(); val n1 = floor((v.t1 - g.t0) / g.per).toLong()
            if (n1 - n0 < W / (3 * dp1)) for (n in n0..n1) {
                val x = xOf(g.t0 + n * g.per, W)
                drawRect((if (n == 0L) acc2 else accent).copy(alpha = if (n == 0L) 0.9f else 0.55f), Offset(x, 0f), Size(max(1f, dp1), H))
            }
        }
    }
    fun cur(c: AnFiles.Cur?, color: Color, name: String) {
        if (c == null) return
        val x = xOf(c.t, W)
        drawRect(color, Offset(x, 0f), Size(max(1f, dp1), H))
        if (spec) drawRect(color, Offset(0f, yOf(c.f, H)), Size(W, max(1f, dp1)))
        drawText(measurer.measure(name, TextStyle(color = color, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 10.sp)), topLeft = Offset(x + 3 * dp1, 2 * dp1))
    }
    cur(AnFiles.curA, ok, "A"); cur(AnFiles.curB, Color(0xFFFF5D5D), "B")
}

/**
 * The pointer on either canvas: SELECT drags a time × frequency box (on the waveform: time only), MEASURE places A
 * then B then moves the nearer, GRID drags out one symbol or drags a line to fit, PAN drags both axes. Two fingers
 * pinch and pan: spreading across zooms time, up and down zooms frequency (on the spectrogram); the point first
 * under their middle stays under it. A second finger drops any box or grid the first was drawing; the gesture ends
 * only when no finger is left.
 */
private suspend fun fvGestures(scope: androidx.compose.ui.input.pointer.PointerInputScope, i: SourceInfo, spec: Boolean) = with(scope) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val W = size.width.toFloat(); val H = size.height.toFloat()
        val x0 = down.position.x; val y0 = down.position.y
        val w0 = AnFiles.win
        var mode = "none"; var which = 'A'; var line = 0L
        var pinchDx = 0f; var pinchDy = 0f; var pinchMx = 0f; var pinchMy = 0f; var pinchW = w0
        val t = tAt(x0, W); val f = if (spec) fAt(y0, H) else 0.0
        val tool = AnFiles.tool
        when {
            tool == 3 -> mode = "pan"
            tool == 1 -> {
                mode = "cur"
                fun near(c: AnFiles.Cur?) = if (c != null) abs(xOf(c.t, W) - x0) else Float.POSITIVE_INFINITY
                which = if (AnFiles.curA == null) 'A' else if (AnFiles.curB == null) 'B' else if (near(AnFiles.curA) <= near(AnFiles.curB)) 'A' else 'B'
                val c = AnFiles.Cur(t, if (spec) f else (if (which == 'A') AnFiles.curA else AnFiles.curB)?.f ?: 0.0)
                if (which == 'A') AnFiles.curA = c else AnFiles.curB = c
            }
            tool == 2 -> {
                val g = AnFiles.grid
                val n = if (g != null && g.per > 0) Math.round((t - g.t0) / g.per) else 0L
                if (g != null && n != 0L && abs(xOf(g.t0 + n * g.per, W) - x0) < 10 * density) { mode = "gridline"; line = n }
                else { mode = "grid"; AnFiles.grid = AnFiles.Grid(t, 0.0) }
            }
            else -> { mode = "sel"; AnFiles.sel = null }
        }
        down.consume()
        while (true) {
            val e = awaitPointerEvent()
            val pressed = e.changes.filter { it.pressed }
            if (pressed.isEmpty()) {
                if (mode == "sel") {
                    val s = AnFiles.sel
                    if (s != null && abs(xOf(s.t1, W) - xOf(s.t0, W)) < 3) AnFiles.sel = null
                    // a band too narrow to mean anything is the whole band
                    AnFiles.sel?.let { if (it.f1 - it.f0 < i.rate / 2000) AnFiles.sel = AnFiles.Win(it.t0, it.t1, AnFiles.win.f0, AnFiles.win.f1) }
                    AnFiles.request(0)
                }
                if (mode == "grid" && !((AnFiles.grid?.per ?: 0.0) > 0)) AnFiles.grid = null
                e.changes.forEach { it.consume() }
                break
            }
            if (pressed.size >= 2 && mode != "pinch") {
                // a second finger ends whatever the first began (a box or grid it was making is dropped)
                if (mode == "sel") AnFiles.sel = null
                if (mode == "grid") AnFiles.grid = null
                mode = "pinch"
                val p = pressed[0].position; val q = pressed[1].position
                pinchDx = abs(p.x - q.x); pinchDy = abs(p.y - q.y); pinchMx = (p.x + q.x) / 2; pinchMy = (p.y + q.y) / 2; pinchW = AnFiles.win
                e.changes.forEach { it.consume() }
                continue
            }
            if (mode == "pinch") {
                if (pressed.size >= 2) {
                    val p = pressed[0].position; val q = pressed[1].position
                    val dx = abs(p.x - q.x); val dy = abs(p.y - q.y); val mx = (p.x + q.x) / 2; val my = (p.y + q.y) / 2
                    val w = pinchW
                    val lt = if (pinchDx > 30 * density && dx > 10 * density) (w.t1 - w.t0) * pinchDx / dx else w.t1 - w.t0
                    val lf = if (spec && pinchDy > 30 * density && dy > 10 * density) (w.f1 - w.f0) * pinchDy / dy else w.f1 - w.f0
                    // the time and frequency first under the fingers' middle stay under it
                    val tm = w.t0 + pinchMx / W * (w.t1 - w.t0); val fm = w.f1 - pinchMy / H * (w.f1 - w.f0)
                    val nt0 = tm - mx / W * lt; val nf1 = if (spec) fm + my / H * lf else w.f1
                    AnFiles.setWin(nt0, nt0 + lt, nf1 - lf, nf1)
                }
                e.changes.forEach { it.consume() }
                continue
            }
            val pos = e.changes.firstOrNull { it.id == down.id }?.position ?: pressed[0].position
            val tt = tAt(pos.x, W)
            when (mode) {
                "pan" -> { val dt = -(pos.x - x0) / W * (w0.t1 - w0.t0); val df = if (spec) (pos.y - y0) / H * (w0.f1 - w0.f0) else 0.0; AnFiles.setWin(w0.t0 + dt, w0.t1 + dt, w0.f0 + df, w0.f1 + df) }
                "cur" -> { val c = AnFiles.Cur(tt, if (spec) fAt(pos.y, H) else (if (which == 'A') AnFiles.curA else AnFiles.curB)?.f ?: 0.0); if (which == 'A') AnFiles.curA = c else AnFiles.curB = c }
                "grid" -> AnFiles.grid?.let { g -> val per = abs(tt - g.t0); AnFiles.grid = if (tt < g.t0) AnFiles.Grid(tt, per) else AnFiles.Grid(g.t0, per) }
                "gridline" -> AnFiles.grid?.let { g -> val per = (tt - g.t0) / line; if (per > 0) AnFiles.grid = AnFiles.Grid(g.t0, per) }
                "sel" -> {
                    val ta = tAt(min(x0, pos.x), W); val tb = tAt(max(x0, pos.x), W)
                    val fa = if (spec) fAt(max(y0, pos.y), H) else AnFiles.win.f0; val fb = if (spec) fAt(min(y0, pos.y), H) else AnFiles.win.f1
                    AnFiles.sel = AnFiles.Win(ta, tb, fa, fb)
                }
            }
            e.changes.forEach { it.consume() }
        }
    }
}
