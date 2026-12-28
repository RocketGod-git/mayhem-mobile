package com.rocketgod.mayhem.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rocketgod.mayhem.core.Dsp
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.analyzer.AnBurst
import com.rocketgod.mayhem.core.analyzer.Alignment as BitAlignment
import com.rocketgod.mayhem.core.analyzer.Analysis
import com.rocketgod.mayhem.core.analyzer.informative
import com.rocketgod.mayhem.core.analyzer.Analyzer
import com.rocketgod.mayhem.core.analyzer.BurstMeta
import com.rocketgod.mayhem.core.analyzer.CODINGS
import com.rocketgod.mayhem.core.analyzer.CaptureFilter
import com.rocketgod.mayhem.core.analyzer.CheckFound
import com.rocketgod.mayhem.core.analyzer.Coding
import com.rocketgod.mayhem.core.analyzer.FIELD_KINDS
import com.rocketgod.mayhem.core.analyzer.FM_SCALE
import com.rocketgod.mayhem.core.analyzer.Field
import com.rocketgod.mayhem.core.analyzer.FieldKind
import com.rocketgod.mayhem.core.analyzer.Frame
import com.rocketgod.mayhem.core.analyzer.GroupIn
import com.rocketgod.mayhem.core.analyzer.Transmission
import com.rocketgod.mayhem.core.analyzer.groupPresses
import com.rocketgod.mayhem.core.analyzer.newestFirst
import com.rocketgod.mayhem.core.analyzer.channelText
import com.rocketgod.mayhem.core.analyzer.offsetText
import com.rocketgod.mayhem.core.analyzer.cutLast
import com.rocketgod.mayhem.core.analyzer.wholeFrames
import com.rocketgod.mayhem.core.analyzer.sameFrame
import com.rocketgod.mayhem.core.analyzer.MODS
import com.rocketgod.mayhem.core.analyzer.Mod
import com.rocketgod.mayhem.core.analyzer.Overrides
import com.rocketgod.mayhem.core.analyzer.Protocol
import com.rocketgod.mayhem.core.analyzer.Similar
import com.rocketgod.mayhem.core.analyzer.align
import com.rocketgod.mayhem.core.analyzer.analyze
import com.rocketgod.mayhem.core.analyzer.bitsToAscii
import com.rocketgod.mayhem.core.analyzer.bitsToHex
import com.rocketgod.mayhem.core.analyzer.carrierOf
import com.rocketgod.mayhem.core.analyzer.checkHolds
import com.rocketgod.mayhem.core.analyzer.dataStart
import com.rocketgod.mayhem.core.analyzer.fieldValue
import com.rocketgod.mayhem.core.analyzer.fromStart
import com.rocketgod.mayhem.core.analyzer.histogram
import com.rocketgod.mayhem.core.analyzer.noiseOf
import com.rocketgod.mayhem.core.analyzer.recognize
import com.rocketgod.mayhem.core.analyzer.similar
import com.rocketgod.mayhem.core.analyzer.suggest
import com.rocketgod.mayhem.core.analyzer.AUDIO_RATE
import com.rocketgod.mayhem.core.analyzer.Annotation
import com.rocketgod.mayhem.core.analyzer.AudioMode
import com.rocketgod.mayhem.core.analyzer.CheckKind
import com.rocketgod.mayhem.core.analyzer.CheckSpec
import com.rocketgod.mayhem.core.analyzer.GenTiming
import com.rocketgod.mayhem.core.analyzer.IqFormat
import com.rocketgod.mayhem.core.analyzer.RowIn
import com.rocketgod.mayhem.core.analyzer.SessionBurst
import com.rocketgod.mayhem.core.analyzer.Solved
import com.rocketgod.mayhem.core.analyzer.WHITENINGS
import com.rocketgod.mayhem.core.analyzer.Whitening
import com.rocketgod.mayhem.core.analyzer.bestFrame
import com.rocketgod.mayhem.core.analyzer.bytesOf
import com.rocketgod.mayhem.core.analyzer.checkOf
import com.rocketgod.mayhem.core.analyzer.checkSpecs
import com.rocketgod.mayhem.core.analyzer.decodeBundle
import com.rocketgod.mayhem.core.analyzer.demodToAudio
import com.rocketgod.mayhem.core.analyzer.dewhiten
import com.rocketgod.mayhem.core.analyzer.diffProtocols
import com.rocketgod.mayhem.core.analyzer.encodeBurst
import com.rocketgod.mayhem.core.analyzer.genGapIqUs
import com.rocketgod.mayhem.core.analyzer.genGapUs
import com.rocketgod.mayhem.core.analyzer.encodeF
import com.rocketgod.mayhem.core.analyzer.exportName
import com.rocketgod.mayhem.core.analyzer.flexSpec
import com.rocketgod.mayhem.core.analyzer.frameRows
import com.rocketgod.mayhem.core.analyzer.hexDiff
import com.rocketgod.mayhem.core.analyzer.i8ToF
import com.rocketgod.mayhem.core.analyzer.pairBursts
import com.rocketgod.mayhem.core.analyzer.rowsCsv
import com.rocketgod.mayhem.core.analyzer.rowsJson
import com.rocketgod.mayhem.core.analyzer.setField
import com.rocketgod.mayhem.core.analyzer.sigmfMeta
import com.rocketgod.mayhem.core.analyzer.singleFrameCrc16
import com.rocketgod.mayhem.core.analyzer.solveCheck
import com.rocketgod.mayhem.core.analyzer.solverFlash
import com.rocketgod.mayhem.core.analyzer.solverLine
import com.rocketgod.mayhem.core.analyzer.solverNote
import com.rocketgod.mayhem.core.analyzer.sameFramesNote
import com.rocketgod.mayhem.core.analyzer.synthIq
import com.rocketgod.mayhem.core.analyzer.synthesize
import com.rocketgod.mayhem.core.analyzer.tarOf
import com.rocketgod.mayhem.core.analyzer.timingOf
import com.rocketgod.mayhem.core.analyzer.toCs8
import com.rocketgod.mayhem.core.analyzer.toSub
import com.rocketgod.mayhem.core.analyzer.toWav
import com.rocketgod.mayhem.core.analyzer.whitenStart
import com.rocketgod.mayhem.core.analyzer.whitenStarts
import com.rocketgod.mayhem.core.r433.Devices
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import com.rocketgod.mayhem.core.analyzer.FrameSeg
import com.rocketgod.mayhem.core.analyzer.INNER
import com.rocketgod.mayhem.core.analyzer.Levels
import com.rocketgod.mayhem.core.analyzer.PulseTable
import com.rocketgod.mayhem.core.analyzer.classCsv
import com.rocketgod.mayhem.core.analyzer.clockDrift
import com.rocketgod.mayhem.core.analyzer.edgesOf
import com.rocketgod.mayhem.core.analyzer.eyeStarts
import com.rocketgod.mayhem.core.analyzer.frameSegments
import com.rocketgod.mayhem.core.analyzer.framesCsv
import com.rocketgod.mayhem.core.analyzer.levels
import com.rocketgod.mayhem.core.analyzer.pulseCsv
import com.rocketgod.mayhem.core.analyzer.pulseTable
import com.rocketgod.mayhem.core.analyzer.samplesCsv
import com.rocketgod.mayhem.core.analyzer.selectionCsv
import com.rocketgod.mayhem.core.analyzer.signalOf
import com.rocketgod.mayhem.core.analyzer.symbolFit
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/*
 * The Analyzer: the list of captured signals (marked on the waterfall too), the selected one full screen with its
 * waveform in four views, its bits on the trace, its demodulation (worked out, or set by hand), its frames as bits,
 * hex and text, its pulse lengths, and its repeats lined up bit by bit with named fields that save as a protocol.
 * Twin of the web app's web/src/analyzer-ui.ts; the capture and the reading are core/analyzer.
 */

private fun fmt(f: String, vararg a: Any?) = String.format(Locale.US, f, *a)
private fun mhzOf(hz: Double) = fmt("%.3f MHz", hz / 1e6)
internal val CODING_LABEL = mapOf(Coding.NRZ to "NRZ", Coding.Manchester to "MANCH", Coding.PWM to "PWM", Coding.PPM to "PPM",
    Coding.DiffManchester to "DIFF M", Coding.Miller to "MILLER", Coding.BiphaseMark to "BI-M", Coding.BiphaseSpace to "BI-S")
private fun rateLabel(bps: Double) = if (bps >= 1000) fmt("%.2f kbit/s", bps / 1000) else fmt("%.0f bit/s", bps)
private fun group8(bits: String) = bits.chunked(8).joinToString(" ")
private fun modColor(m: Mod): Color = when (m) { Mod.OOK -> Color(0xFFFFB020); Mod.ASK -> Color(0xFFB48CFF); Mod.FSK, Mod.FSK4 -> Color(0xFF3FD0C9); Mod.BPSK, Mod.DBPSK -> Color(0xFFFF6FAE) }

/** Field colors by kind: preamble gray, sync blue, ID green, counter orange, CRC red, data purple. */
private fun kindColor(k: FieldKind): Color = when (k) {
    FieldKind.Preamble -> Color(0xFF8A939C); FieldKind.Sync -> Color(0xFF4C8DFF); FieldKind.Id -> Color(0xFF3FBF6F)
    FieldKind.Counter -> Color(0xFFFF9A3C); FieldKind.Crc -> Color(0xFFE5484D); FieldKind.Crypto -> Color(0xFFFF5DB0); FieldKind.Data -> Color(0xFFA77BFF)
}
private val KIND_LABEL = mapOf(FieldKind.Preamble to "PRE", FieldKind.Sync to "SYNC", FieldKind.Id to "ID", FieldKind.Counter to "CNT", FieldKind.Crc to "CRC", FieldKind.Crypto to "ROLL", FieldKind.Data to "DATA")

/** The card glyph: a pulse train, in a 24-unit box. */
private const val WAVE_GLYPH = "M2 17h3V7h3.5v10H11V7h1.8v10h3V7H20v10h2"
private var wavePath: Path? = null

/** Where the burst was: its absolute frequency, or its offset from center when the center is not known. */
private fun whereOf(a: AnBurst): String =
    if (a.center != 0L) mhzOf(Analyzer.freqOf(a)) else fmt("%s%.0f kHz", if (a.b.hz >= 0) "+" else "", a.b.hz / 1e3)
private fun whenOf(a: AnBurst): String = if (a.b.src != null) offsetText(a.b.t) else Devices.clock(a.b.wall)

/** The longest frame of a reading. */
private fun bestOf(a: Analysis): Frame? = a.frames.filter { informative(it.bits) }.maxByOrNull { it.bits.length } ?: a.frames.maxByOrNull { it.bits.length }

/** What a pick in the detail panel is waiting to save, for the document picker. */
private class PendingSave(val bytes: ByteArray)

/** What the screen keeps between bursts and visits: the view, the text format, and the list's toggles. */
internal object UiState {
    var view by mutableStateOf(0)
    /** SELECT, MEASURE or PAN. */
    var tool by mutableStateOf(0)
    var samplesAxis by mutableStateOf(false)
    var durations by mutableStateOf(false)
    var clock by mutableStateOf(false)
    /** Vertical zoom by view (amplitude, frequency, I/Q): 1 (AUTO), 2, 4 … 64. */
    val yZoom = mutableStateMapOf<Int, Int>()
    /** Which panels are open, by title. */
    val open = mutableStateMapOf<String, Boolean>()
    var fmt by mutableStateOf(1)
    var selOnly by mutableStateOf(false)
    var starredOnly by mutableStateOf(false)
    /** The list full screen: the readout and the waterfall step aside for it. */
    var listFull by mutableStateOf(false)
    var showFilter by mutableStateOf(false)
    var showProtocols by mutableStateOf(false)
    /** The pop-up row under the buttons: the frames table's choices. */
    var table by mutableStateOf(false)
    /** DIFF, full screen. */
    var diff by mutableStateOf(false)
    /** The last grouping of the list, shown while the next is worked out. */
    var txs: List<Transmission> = emptyList()
}

@Composable
fun AnalyzerScreen(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val spec by SdrEngine.spectrum.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val bursts by Analyzer.bursts.collectAsState()
    val meta by Analyzer.meta.collectAsState()
    val protocols by Analyzer.protocols.collectAsState()
    val stats by Analyzer.stats.collectAsState()
    val capturing by Analyzer.capturing.collectAsState()
    val note by Analyzer.note.collectAsState()
    val filtered by Analyzer.filtered.collectAsState()
    val filter by Analyzer.filter.collectAsState()
    var sel by rememberSaveable { mutableStateOf(0) }
    var comparing by rememberSaveable { mutableStateOf(false) }
    /** The transmission open in the sheet (its first burst's id), 0 for none. */
    var openTx by rememberSaveable { mutableStateOf(0) }
    val picked = bursts.firstOrNull { it.b.id == sel }
    // a hidden channel's bursts leave the list (a starred one stays); they are still kept, so its chip in FILTER
    // brings them back
    val listed = remember(bursts, meta, filter.hidden) { if (filter.hidden.isEmpty()) bursts else bursts.filter { meta[it.b.id]?.star == true || !Analyzer.hiddenNow(it, filter) } }
    // one press is many bursts: the list shows transmissions
    // grouped off the main thread (200 bursts compared frame to frame took it most of a second on every arrival); the
    // last grouping stands in until the new one is ready
    val txs by produceState(UiState.txs, listed) {
        val got = withContext(Dispatchers.Default) { groupPresses(listed.map { groupInOf(it) }) }
        UiState.txs = got; value = got
    }
    val byId = remember(bursts) { bursts.associateBy { it.b.id } }
    val opened = txs.firstOrNull { it.id == openTx }
    // a press opens straight on its best frame's full view; its other frames are a strip along the top of it
    fun openTransmission(t: Transmission) { comparing = false; if (t.ids.size == 1) { openTx = 0; sel = t.id } else { openTx = t.id; sel = repOf(t.ids.mapNotNull { byId[it] }).b.id } }

    LaunchedEffect(Unit) { AnFiles.init(ctx) }
    // import: any files the document picker offers, several at once. Recordings open in the files panel (read a window
    // at a time); sessions and Flipper files are read whole, as before
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val rest = AnFiles.open(ctx, uris)
        if (rest.isNotEmpty()) kotlin.concurrent.thread(isDaemon = true, name = "analyzer-import") {
            for ((uri, name) in rest) {
                val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                if (bytes == null) android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(ctx, "Could not read $name", Toast.LENGTH_LONG).show() }
                else Analyzer.import(name, bytes)
            }
        }
    }
    // the burst ANALYZE asked for opens as it arrives
    val openReq = AnFiles.openReq
    // taken once: left standing, it opened the burst again every time the Analyzer was opened, after it was closed
    LaunchedEffect(openReq) { if (openReq != 0) { comparing = false; openTx = 0; sel = openReq; AnFiles.openReq = 0 } }
    var pending by remember { mutableStateOf<PendingSave?>(null) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val p = pending; pending = null
        if (uri != null && p != null) runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(p.bytes) } }
            .onFailure { Toast.makeText(ctx, "Could not save the file", Toast.LENGTH_LONG).show() }
    }
    val save: (String, ByteArray) -> Unit = { name, bytes -> pending = PendingSave(bytes); runCatching { saver.launch(name) } }

    val onPreview: (Float?) -> Unit = { f -> Tuning.previewHz = f?.let { spanHz(freq, SdrEngine.currentRate(), it) } }
    val onTune: (Float) -> Unit = { frac -> SdrEngine.tune(spanHz(freq, SdrEngine.currentRate(), frac)) }
    // each live frame as a box on the waterfall at its time and frequency (imports have no place in its history),
    // labeled with where it was and what it is, fading over 30 s; tapping one opens its transmission
    val rate = SdrEngine.currentRate()
    val boxes = remember(listed, txs, sel, openTx, freq, rate) {
        // one label per press, on its strongest frame: what it is, or (unnamed) where it is; the rest are boxed only,
        // so a key heard on three channels does not stack six copies of its name
        val top = txs.associate { t -> t.id to (listed.filter { it.b.id in t.ids }.maxByOrNull { it.b.snr }?.b?.id ?: -1) }
        if (rate <= 0) emptyList() else listed.filter { it.b.src == null && it.center != 0L }.map { x ->
            // the capture stamps a burst when its channel lets go, about 60 ms after the carrier ends
            val t1 = x.b.wall - 60
            val t0 = t1 - Math.round(max(max(x.b.n / x.b.rate * 1000 - 70, x.b.ms), 4.0))
            val tx = txs.firstOrNull { x.b.id in it.ids }
            val lead = tx == null || top[tx.id] == x.b.id
            val name = tx?.label?.takeIf { it.isNotEmpty() }?.let { shortLabel(it) } ?: x.b.matches.firstOrNull()?.let { shortLabel(it) } ?: ""
            WfMark(tx?.id ?: x.b.id, t0, t1, (0.5 + (Analyzer.freqOf(x) - freq) / rate).toFloat(), (max(20_000.0, if (x.auto.mod == Mod.FSK) x.auto.shiftHz * 1.6 else 0.0) / rate).toFloat(),
                modColor(x.auto.mod), bold = x.b.id == sel || (openTx != 0 && tx?.id == openTx),
                label = if (!lead) "" else name.ifEmpty { fmt("%.3f", Analyzer.freqOf(x) / 1e6) }, fadeMs = 30_000L)
        }
    }
    val face: @Composable () -> Unit = {
        FreqCard(accent, tag = "ANALYZER", title = "CAPTURE · DEMOD · COMPARE", freq = freq, meter = level / 40f, left = "SIGNAL +%.0f dB".format(level),
            right = "${txs.size} transmission${if (txs.size == 1) "" else "s"}",
            lamp = {
                when {
                    !capturing -> Lamp("CAPTURE OFF", Palette.muted)
                    (stats?.channels ?: 0) > 0 -> Lamp("CAPTURING", Palette.ok, blink = true)
                    else -> Lamp("WATCHING", Palette.accent2, blink = true)
                }
            })
    }
    val visual: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) {
            WaterfallView(spec, SdrEngine.SPEC_BINS, accent, Modifier.fillMaxSize(),
                rows = if (d.wide) 160 else 80, traceFrac = 0.26f, labels = centredLabels(freq, SdrEngine.currentRate()),
                onPreviewFrac = onPreview, onTapFrac = onTune, boxes = boxes, onBox = { id -> txs.firstOrNull { it.id == id }?.let { openTransmission(it) } },
                // on a phone the waterfall is an item of the one scrolling column: an up or down swipe scrolls it
                inScroll = !d.wide)
        }
    }
    // the band presets, the buttons, FILTER and the other pop-up panels, the files and the status lines
    val head: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(top = d.dp(6f), bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            if (!UiState.listFull) TileRow(Analyzer.BANDS.map { (label, hz) -> Tile(label, "MHz", freq == hz) }, accent, width = 84.dp) { Analyzer.pickFreq(Analyzer.BANDS[it].second) }
            // wraps onto a second line on a phone, so FRAMES TABLE, DIFF and the rest are never off the edge
            WrapRow(gap = d.dp(6f)) {
                // first in the row, so it is always in reach: the list full screen, and back to the waterfall
                ToggleBox("FULL LIST", UiState.listFull, accent, Modifier.fillMaxHeight()) { UiState.listFull = !UiState.listFull }
                ToggleBox("CAPTURE", capturing, accent, Modifier.fillMaxHeight()) { Analyzer.setCapturing(!capturing) }
                ToggleBox("IMPORT", false, accent, Modifier.fillMaxHeight()) { runCatching { importer.launch(IMPORT_TYPES) } }
                ToggleBox(if (filter.hidden.isEmpty()) "FILTER" else "FILTER · ${filter.hidden.size} HIDDEN", UiState.showFilter, accent, Modifier.fillMaxHeight()) { UiState.showFilter = !UiState.showFilter }
                ToggleBox("★ STARRED", UiState.starredOnly, accent, Modifier.fillMaxHeight()) { UiState.starredOnly = !UiState.starredOnly }
                ToggleBox("PROTOCOLS${if (protocols.isNotEmpty()) " ${protocols.size}" else ""}", UiState.showProtocols, accent, Modifier.fillMaxHeight()) { UiState.showProtocols = !UiState.showProtocols }
                ToggleBox("EXPORT SESSION", false, accent, Modifier.fillMaxHeight(), dim = bursts.isEmpty() && protocols.isEmpty()) {
                    if (bursts.isNotEmpty() || protocols.isNotEmpty()) save(Analyzer.sessionName(), Analyzer.exportSession())
                }
                ToggleBox("FRAMES TABLE", UiState.table, accent, Modifier.fillMaxHeight()) { UiState.table = !UiState.table }
                ToggleBox("DIFF", UiState.diff, accent, Modifier.fillMaxHeight()) { UiState.diff = true }
                IconBox(ClearIcon, "Clear", Modifier.fillMaxHeight()) { Analyzer.clear(); if (Analyzer.bursts.value.none { it.b.id == sel || it.b.id == openTx }) { sel = 0; openTx = 0; comparing = false } }
            }
            if (UiState.showFilter) FilterRow(accent)
            if (UiState.table) FramesTableRow(bursts, protocols, accent, save)
            FilesPanel(accent, Modifier.heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.34f).dp))
            if (UiState.showProtocols) ProtocolList(protocols, accent)
            StatusLines(stats, freq, capturing, listed, txs.size, note, filtered, bursts.size - listed.size)
        }
    }
    val shown = if (UiState.starredOnly) txs.filter { t -> t.ids.any { meta[it]?.star == true } } else txs
    val onHide: (Double) -> Unit = { hz -> Analyzer.hide(hz) }
    if (d.wide) AdaptivePane(
        share = true,
        noVisual = UiState.listFull,
        face = if (UiState.listFull) null else face,
        visual = visual
    ) {
        head()
        Box(Modifier.fillMaxWidth().weight(1f)) {
            TransmissionCards(shown, listed, byId, meta, protocols, if (openTx != 0) openTx else sel, UiState.starredOnly, Modifier.fillMaxSize(), onHide) { openTransmission(it) }
        }
    } else {
        // a phone: one scrolling column, as every app is on the web at phone width. The readout, the waterfall and the
        // buttons are the first items and scroll away, so the cards get the screen (they were a strip under it all)
        val order = remember(shown, listed) { val at = listed.withIndex().associate { (i, x) -> x.b.id to i }; newestFirst(shown) { at[it] ?: -1 } }
        val wfH = (LocalConfiguration.current.screenHeightDp * 0.3f).coerceIn(170f, 320f).dp
        LazyVerticalGrid(GridCells.Adaptive(d.dp(230f)), Modifier.fillMaxSize(), state = rememberLazyGridState(),
            horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            if (!UiState.listFull) {
                item(key = "face", span = { GridItemSpan(maxLineSpan) }) { face() }
                item(key = "waterfall", span = { GridItemSpan(maxLineSpan) }) { visual(Modifier.fillMaxWidth().height(wfH)) }
            }
            item(key = "head", span = { GridItemSpan(maxLineSpan) }) { head() }
            if (order.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                if (UiState.starredOnly) EmptyState("analyzer", Modifier.fillMaxWidth().panel(), title = "Nothing starred yet", tips = listOf("Open a burst and tap ☆ to keep it here"))
                else EmptyState("analyzer", Modifier.fillMaxWidth().panel())
            }
            else cardItems(order, byId, meta, protocols, if (openTx != 0) openTx else sel, onHide) { openTransmission(it) }
            item(key = "end", span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(d.dp(6f))) }
        }
    }
    if (AnFiles.fv != 0) FileViewDialog(accent)
    if (UiState.diff) DiffDialog(protocols, bursts, accent) { UiState.diff = false }
    val members = opened?.ids?.mapNotNull { byId[it] } ?: emptyList()
    if (picked != null || (opened != null && members.isNotEmpty())) {
        val c = modColor((picked ?: repOf(members)).auto.mod)
        // back steps out of compare to the frame; from a frame it closes (a press's frames are in the strip, not a level up)
        val back = { if (comparing) { comparing = false; if (sel == 0 && opened != null && members.isNotEmpty()) sel = repOf(members).b.id } else { sel = 0; openTx = 0 } }
        val closeAll = { sel = 0; openTx = 0; comparing = false }
        Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
            val shape = RoundedCornerShape(d.dp(14f))
            Box(Modifier.fillMaxSize().padding(d.dp(4f)).clip(shape).background(Palette.paper)
                .background(Brush.linearGradient(listOf(c.copy(alpha = 0.08f), Palette.paper)))
                .border(1.5.dp, c.copy(alpha = 0.8f), shape)) {
                when {
                    // COMPARE from a burst lines up the frames like it; from a transmission, exactly its frames
                    comparing && picked != null -> ComparePanel(picked, similarTo(picked, bursts), protocols, c, onBack = { comparing = false }, onClose = closeAll)
                    comparing && opened != null -> repOf(members).let { r ->
                        ComparePanel(r, similarTo(r, members), protocols, c, onBack = { comparing = false; sel = r.b.id }, onClose = closeAll, title = "frames of one transmission like burst ${r.b.id}")
                    }
                    picked != null -> BurstDetail(picked, meta[picked.b.id] ?: BurstMeta(), protocols, c, save, onCompare = { comparing = true }, onClose = closeAll,
                        onBack = null,
                        frames = if (opened != null && members.size > 1) members else null, onFrame = { sel = it }, onCompareAll = { sel = 0; comparing = true },
                        onTx = { a, pulses ->
                            // closed first: Transmit takes the screen, and the burst must not reopen on the way back
                            val keep = sel; val keepTx = openTx; sel = 0; openTx = 0; comparing = false
                            val why = if (pulses != null) Analyzer.sendToTx(picked, a, pulses) else Analyzer.sendToTx(picked, a)
                            if (why != null) { sel = keep; openTx = keepTx; Toast.makeText(ctx, why, Toast.LENGTH_LONG).show() }
                        })
                    opened != null -> TransmissionView(opened, members, meta, protocols, c, onCompare = { comparing = true }, onClose = closeAll) { sel = it }
                }
            }
        }
    }
}

/** What grouping needs of a kept burst: when (file time, or wall clock less its length), how long, where, and its bits. */
private fun groupInOf(x: AnBurst): GroupIn {
    val dur = x.b.n / x.b.rate
    return GroupIn(x.b.id, if (x.b.src != null) x.b.t else x.b.wall / 1000.0 - dur, dur, Analyzer.freqOf(x), x.b.matches, x.best, x.b.src, x.auto.mod.label)
}

/** A decoder's reading without its family ("car key: Land Rover FSK A824" → "Land Rover FSK A824"). */
private fun shortLabel(m: String): String = m.substringAfter(": ", m)

/**
 * The frame that stands for a transmission: the member most of the others are the same frame as (ties: the stronger).
 * The first is often an FSK key's bare carrier, not a packet.
 */
private fun repOf(ms: List<AnBurst>): AnBurst {
    // a key's wake-ups agree with each other too: among copies that carry data when any do
    val pool = ms.filter { informative(it.best) }.ifEmpty { ms }
    return pool.maxWithOrNull(compareBy<AnBurst>({ x -> ms.count { y -> y !== x && sameFrame(x.best, y.best) } }, { it.b.snr })) ?: ms.first()
}

/** The frames read like this one, for COMPARE from a burst. */
private fun similarTo(sel: AnBurst, bursts: List<AnBurst>): List<AnBurst> {
    if (sel.best.isEmpty()) return listOf(sel)
    val sum = bursts.filter { it.best.isNotEmpty() }.map { Cand(it, it.auto.mod, it.auto.coding, it.auto.symUs, it.best.length) }
    return similar(sum, sum.first { it.x.b.id == sel.b.id }).map { it.x }
}

private fun Double.roundToLong(): Long = Math.round(this)

@Composable
private fun StatusLines(s: com.rocketgod.mayhem.core.analyzer.AnalyzerStats?, center: Long, capturing: Boolean, bursts: List<AnBurst>, nTx: Int, note: String, filtered: Int, hidden: Int = 0) {
    val d = rememberDims()
    val matched = bursts.count { it.b.matches.isNotEmpty() }
    val top = if (s != null) fmt("WATCHING %.2f–%.2f MHz", (center - s.span / 2) / 1e6, (center + s.span / 2) / 1e6) +
        (if (s.channels > 0) " · TUNED TO ${s.channels} BURST${if (s.channels == 1) "" else "S"} NOW" else "") + (if (capturing) "" else " · CAPTURE OFF")
        else if (capturing) "listening…" else "CAPTURE OFF"
    Text(top, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp)
    Text("$nTx transmission${if (nTx == 1) "" else "s"} (${bursts.size} frame${if (bursts.size == 1) "" else "s"}) · $matched matched a Devices decoder" + (if (filtered > 0) " · $filtered filtered out" else "") + (if (hidden > 0) " · $hidden on hidden channels" else "") +
        (if (s != null) " · ${s.followed} bursts followed" else "") +
        (if (note.isNotEmpty()) " · $note" else ""), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
}

// ---- the capture filter and the protocols -------------------------------------------------------------------------

private fun numOf(s: String): Double = s.trim().toDoubleOrNull() ?: 0.0
private fun numText(v: Double, scale: Double = 1.0): String = if (v == 0.0) "" else fmt("%s", (v / scale).let { if (it == floor(it)) it.toLong().toString() else fmt("%.3f", it).trimEnd('0').trimEnd('.') })

/** FILTER: what gets kept as bursts arrive. Blank is no limit. */
@Composable
private fun FilterRow(accent: Color) {
    val d = rememberDims()
    val f by Analyzer.filter.collectAsState()
    // the band edges are frequencies, typed on the app's keypad like every other frequency
    var edge by remember { mutableStateOf<String?>(null) }
    var snr by remember { mutableStateOf(numText(f.minSnr)) }
    var minMs by remember { mutableStateOf(numText(f.minMs)) }
    var maxMs by remember { mutableStateOf(numText(f.maxMs)) }
    fun apply(g: (CaptureFilter) -> CaptureFilter) = Analyzer.setFilter(g(Analyzer.filter.value))
    Column(Modifier.fillMaxWidth().panel(accent.copy(alpha = 0.5f)).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            KeypadField("FROM", if (f.loHz > 0) numText(f.loHz, 1e6) + " MHz" else null, accent, Modifier.weight(1f).fillMaxHeight(),
                onClear = { apply { x -> x.copy(loHz = 0.0) } }) { edge = "lo" }
            KeypadField("TO", if (f.hiHz > 0) numText(f.hiHz, 1e6) + " MHz" else null, accent, Modifier.weight(1f).fillMaxHeight(),
                onClear = { apply { x -> x.copy(hiHz = 0.0) } }) { edge = "hi" }
        }
        // three fields of a third each: beside the two toggles they were squeezed to a caret with no label
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            TxField(snr, accent, "MIN SNR dB", Modifier.weight(1f), kb = Kb.DECIMAL) { snr = decimalOf(it); apply { x -> x.copy(minSnr = numOf(snr)) } }
            TxField(minMs, accent, "MIN ms", Modifier.weight(1f), kb = Kb.DECIMAL) { minMs = decimalOf(it); apply { x -> x.copy(minMs = numOf(minMs)) } }
            TxField(maxMs, accent, "MAX ms", Modifier.weight(1f), kb = Kb.DECIMAL) { maxMs = decimalOf(it); apply { x -> x.copy(maxMs = numOf(maxMs)) } }
        }
        WrapRow(gap = d.dp(6f)) {
            ToggleBox("WITH DATA", f.dataOnly, accent, Modifier.fillMaxHeight()) { apply { x -> x.copy(dataOnly = !x.dataOnly) } }
            ToggleBox("ONLY UNKNOWN", f.unknownOnly, accent, Modifier.fillMaxHeight()) { apply { x -> x.copy(unknownOnly = !x.unknownOnly) } }
        }
        if (f.hidden.isNotEmpty()) {
            Text(HIDDEN_HEAD, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            WrapRow(gap = d.dp(6f)) {
                for (h in f.hidden) ToggleBox("${channelText(h)} MHz ✕", true, accent, Modifier.fillMaxHeight()) { Analyzer.show(h) }
            }
        }
        edge?.let { e -> EdgeKeypad(e, f, accent, onSet = { which, hz -> apply { x -> if (which == "lo") x.copy(loHz = hz) else x.copy(hiHz = hz) } }) { edge = null } }
        Text(FILTER_HELP, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
    }
}

/** FILTER's help line (twin of the web's). */
internal const val FILTER_HELP = "Kept bursts must pass every limit set, and a blank field is no limit. WITH DATA skips spurs, plain carriers and blips with no bits. " +
    "A recording with no frequency in its name skips the MHz test. HIDE on a card hides its channel, 10 kHz either side, until its chip here is removed."
internal const val HIDDEN_HEAD = "HIDDEN CHANNELS, TAP ONE TO SHOW IT AGAIN"

/**
 * The keypad for FILTER's band edges, with FROM and TO on a switch at its top: tapping the other edge keeps what was
 * typed (in MHz) and moves the keypad there, so a value meant for TO never lands in FROM. A unit key enters the edge;
 * after FROM it moves on to TO while TO is still open, otherwise it closes.
 */
@Composable
private fun EdgeKeypad(start: String, f: CaptureFilter, accent: Color, onSet: (String, Double) -> Unit, onClose: () -> Unit) {
    val d = rememberDims()
    var e by remember { mutableStateOf(start) }
    var text by remember { mutableStateOf("") }
    // what each edge holds now, with what was typed into this one so far
    var lo by remember { mutableStateOf(f.loHz) }
    var hi by remember { mutableStateOf(f.hiHz) }
    fun typed(mult: Double): Double? = text.toDoubleOrNull()?.let { it * mult }?.takeIf { it.isFinite() && it > 0 }?.let { Math.round(it).toDouble() }
    fun commit(mult: Double): Boolean {
        val hz = typed(mult) ?: return false
        if (e == "lo") lo = hz else hi = hz
        onSet(e, hz)
        return true
    }
    fun move(to: String) { if (to == e) return; commit(1e6); e = to; text = "" }
    fun enter(mult: Double) {
        val ok = commit(mult)
        if (ok && e == "lo" && hi <= 0) { e = "hi"; text = ""; return }
        onClose()
    }
    val cur = if (e == "lo") lo else hi
    KeypadDialog(if (e == "lo") "FROM" else "TO", text, hint = if (cur > 0) keypadMhz(cur.toLong()) else "any", units = FREQ_UNITS, signed = false, accent = accent,
        onKey = { text = keypadEdit(text, it) }, onUnit = { enter(it) },
        onHardKey = { k ->
            when {
                k == "esc" -> { onClose(); true }
                k == "enter" -> { enter(if ((text.toDoubleOrNull() ?: 0.0) >= 1e5) 1.0 else 1e6); true }
                k == "bs" -> { text = keypadEdit(text, "bs"); true }
                k == "," || k == "." -> { text = keypadEdit(text, "."); true }
                k.length == 1 && k[0].isDigit() -> { text = keypadEdit(text, k); true }
                else -> FREQ_UNITS.firstOrNull { it.first[0].lowercaseChar().toString() == k }?.let { enter(it.second); true } ?: false
            }
        },
        onClose = onClose,
        header = {
            fun label(name: String, hz: Double) = if (hz > 0) "$name ${numText(hz, 1e6)}" else "$name any"
            SegBar(listOf(label("FROM", lo), label("TO", hi)), if (e == "lo") 0 else 1, accent, Modifier.fillMaxWidth().height(d.dp(40f))) { move(if (it == 0) "lo" else "hi") }
        })
}

/** The saved protocols: rename or delete. */
@Composable
private fun ProtocolList(protocols: List<Protocol>, accent: Color) {
    val d = rememberDims()
    var renaming by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().panel(accent.copy(alpha = 0.5f)).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        if (protocols.isEmpty()) Text("no saved protocols yet: open a burst, COMPARE, name its fields and SAVE AS PROTOCOL",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
        for (p in protocols) {
            Column(verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name, color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                        Text("${p.mod} · ${p.coding} · ${fmt("%.0f", p.symUs)} µs · sync ${bitsToHex(p.sync)} · ${p.fields.size} fields" + (p.check?.let { " · ${it.name.substringBefore(" (")}" } ?: ""),
                            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    }
                    ToggleBox("RENAME", renaming == p.name, accent, Modifier.fillMaxHeight()) { renaming = if (renaming == p.name) null else p.name; newName = p.name }
                    ToggleBox("DELETE", false, Palette.danger, Modifier.fillMaxHeight()) { Analyzer.deleteProtocol(p.name) }
                }
                if (renaming == p.name) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    TxField(newName, accent, "NAME", Modifier.weight(1f)) { newName = it.take(40) }
                    ToggleBox("SAVE", false, accent) { Analyzer.renameProtocol(p.name, newName.trim()); renaming = null }
                }
            }
        }
    }
}

// ---- the cards ------------------------------------------------------------------------------------------------

@Composable
private fun TransmissionCards(txs: List<Transmission>, bursts: List<AnBurst>, byId: Map<Int, AnBurst>, meta: Map<Int, BurstMeta>, protocols: List<Protocol>, sel: Int, starredOnly: Boolean,
                              modifier: Modifier, onHide: (Double) -> Unit, onOpen: (Transmission) -> Unit) {
    val d = rememberDims()
    Box(modifier) {
        if (txs.isEmpty()) {
            if (starredOnly) EmptyState("analyzer", Modifier.fillMaxSize().panel(), title = "Nothing starred yet", tips = listOf("Open a burst and tap ☆ to keep it here"))
            else EmptyState("analyzer", Modifier.fillMaxSize().panel())
        } else {
            // newest arrival on top, live or from a file (see newestFirst)
            val shown = remember(txs, bursts) { val at = bursts.withIndex().associate { (i, x) -> x.b.id to i }; newestFirst(txs) { at[it] ?: -1 } }
            LazyVerticalGrid(GridCells.Adaptive(d.dp(230f)), Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                cardItems(shown, byId, meta, protocols, sel, onHide, onOpen)
            }
        }
    }
}

/**
 * The cards, newest first, as grid items: the wide list and the phone's one scrolling column share them. Unkeyed on
 * purpose: keyed, the grid keeps the card on screen anchored while newer ones are added above it, so a fresh import
 * opened scrolled to its oldest burst instead of its newest.
 */
private fun LazyGridScope.cardItems(shown: List<Transmission>, byId: Map<Int, AnBurst>, meta: Map<Int, BurstMeta>, protocols: List<Protocol>, sel: Int,
                                    onHide: (Double) -> Unit, onOpen: (Transmission) -> Unit) {
    items(shown) { t ->
        val ms = t.ids.mapNotNull { byId[it] }
        if (ms.size == 1) BurstCard(ms[0], meta[ms[0].b.id] ?: BurstMeta(), protocols, sel == t.id, onHide) { onOpen(t) }
        else if (ms.isNotEmpty()) TxCard(t, ms, meta, protocols, sel == t.id, onHide) { onOpen(t) }
    }
}

/** The channels a transmission was sent on, as text: "314.695 / 315.014 / 315.314 MHz". */
private fun channelsText(t: Transmission, first: AnBurst): String =
    if (first.center == 0L) t.freqs.joinToString(" / ") { fmt("%+.0f", it / 1e3) } + " kHz" else t.freqs.joinToString(" / ") { fmt("%.3f", it / 1e6) } + " MHz"

/** One press heard as several frames: what it is, how many frames on how many channels, and where. */
@Composable
private fun TxCard(t: Transmission, ms: List<AnBurst>, meta: Map<Int, BurstMeta>, protocols: List<Protocol>, selected: Boolean, onHide: (Double) -> Unit, onClick: () -> Unit) {
    val d = rememberDims()
    val x = remember(ms) { repOf(ms) }
    val a = x.auto
    val c = modColor(a.mod)
    val star = ms.any { meta[it.b.id]?.star == true }
    val name = ms.firstNotNullOfOrNull { meta[it.b.id]?.name?.takeIf { n -> n.isNotEmpty() } }
    val proto = remember(ms, protocols) { ms.firstNotNullOfOrNull { Analyzer.recognized(it, protocols) } }
    val big = if (t.label.isNotEmpty()) shortLabel(t.label) else "${a.mod} · ${a.coding.name.uppercase()}"
    val sub = "${ms.size} frames on ${t.freqs.size} channel${if (t.freqs.size == 1) "" else "s"} · ${channelsText(t, x)}"
    val best = x.best
    val shape = RoundedCornerShape(d.dp(14f))
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.linearGradient(listOf(c.copy(alpha = 0.10f), Palette.panel)))
        .border(if (selected) 2.5.dp else 1.dp, c.copy(alpha = if (selected) 1f else 0.3f), shape)
        .clickable { onClick() }.padding(d.dp(11f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            WaveGlyph(c)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
                Text(if (x.center != 0L) mhzOf(t.freqs.first()) else whereOf(x), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                Text(name ?: x.b.src ?: "transmission ${t.id}", color = if (name != null) Palette.ink else Palette.muted, fontFamily = Mono,
                    fontWeight = if (name != null) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(9f))
            }
            Text(whenOf(x), color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            CardStar(star) { val on = !star; for (mm in ms) Analyzer.setMeta(mm.b.id) { it.copy(star = on) } }
        }
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
            Text(big, color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(18f))
            Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
        }
        EnvThumb(x, c)
        if (best.isNotEmpty()) Text(bitsToHex(best), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
        if (proto != null) Pill("PROTOCOL: ${proto.protocol.name}", Palette.accent2)
        if (t.label.isNotEmpty()) Pill(t.label, Palette.ok)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmt("%.0f ms in all", (t.end - t.t) * 1000), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
            Text(fmt("%.0f dB SNR best", ms.maxOf { it.b.snr }), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
        }
        OpenFoot(c, "${ms.size} FRAMES · ", if (x.center != 0L) Analyzer.freqOf(x) else null, onHide)
    }
}

/** A transmission opened: what it is, its frames (tap one for its detail), and COMPARE over exactly these frames. */
@Composable
private fun TransmissionView(t: Transmission, ms: List<AnBurst>, meta: Map<Int, BurstMeta>, protocols: List<Protocol>, c: Color,
                             onCompare: () -> Unit, onClose: () -> Unit, onOpen: (Int) -> Unit) {
    val d = rememberDims()
    val x = remember(ms) { repOf(ms) }
    val proto = remember(ms, protocols) { ms.firstNotNullOfOrNull { Analyzer.recognized(it, protocols) } }
    Column(Modifier.fillMaxSize().padding(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Column(Modifier.weight(1f)) {
                Text("TRANSMISSION", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp)
                Text(if (t.label.isNotEmpty()) shortLabel(t.label) else "${x.auto.mod} · ${x.auto.coding.name.uppercase()}", color = c, fontFamily = Mono,
                    fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
                Text("${ms.size} frames on ${t.freqs.size} channel${if (t.freqs.size == 1) "" else "s"} · ${channelsText(t, x)}", color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
                Text((if (x.b.src != null) "${x.b.src} · ${whenOf(x)}" else whenOf(x)) + fmt(" · %.0f ms in all", (t.end - t.t) * 1000),
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
            ToggleBox("✕", false, c, Modifier.fillMaxHeight()) { onClose() }
        }
        ToggleBox("COMPARE", false, c, Modifier.fillMaxWidth()) { onCompare() }
        if (proto != null) Pill("PROTOCOL: ${proto.protocol.name}", Palette.accent2)
        Text("FRAMES (tap one to open it)", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            for (m in ms) {
                val mc = modColor(m.auto.mod)
                val mm = meta[m.b.id]
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dp(10f))).background(Palette.panel).border(1.dp, mc.copy(alpha = 0.35f), RoundedCornerShape(d.dp(10f)))
                    .clickable { onOpen(m.b.id) }.padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
                    Row(horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalAlignment = Alignment.CenterVertically) {
                        Text(whereOf(m), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                        Text(fmt("%.1f ms · %.0f dB SNR", m.b.ms, m.b.snr), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.weight(1f))
                        if (mm?.star == true) Text("★", color = Palette.accent2, fontSize = d.sp(12f))
                        Text(whenOf(m), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    }
                    if (m.best.isNotEmpty()) Text(bitsToHex(m.best), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
                    else Text(m.auto.why, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                }
            }
        }
    }
}

@Composable
private fun WaveGlyph(c: Color) {
    val d = rememberDims()
    Box(Modifier.size(d.dp(34f)).background(c.copy(alpha = 0.16f), RoundedCornerShape(d.dp(10f))), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(d.dp(22f))) {
            val path = wavePath ?: PathParser().parsePathString(WAVE_GLYPH).toPath().also { wavePath = it }
            val s = size.minDimension / 24f
            scale(s, s, pivot = Offset.Zero) { drawPath(path, c, style = Stroke(width = 1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
        }
    }
}

/** One captured burst: where and when, how it reads in big type, its bits as hex, its name, star and protocol. */
@Composable
private fun BurstCard(x: AnBurst, m: BurstMeta, protocols: List<Protocol>, selected: Boolean, onHide: (Double) -> Unit, onClick: () -> Unit) {
    val d = rememberDims()
    val a = x.auto
    val c = modColor(a.mod)
    val proto = remember(x, protocols) { Analyzer.recognized(x, protocols) }
    val big = if (a.frames.isNotEmpty()) "${a.mod} · ${a.coding.name.uppercase()}" else if (a.mod == Mod.OOK && a.why.startsWith("a plain")) "CARRIER" else a.mod.label
    val sub = if (a.frames.isNotEmpty()) "${rateLabel(a.baud)} · ${x.best.length} bits${if (a.frames.size > 1) " · ${a.frames.size} frames" else ""}" else a.why
    val shape = RoundedCornerShape(d.dp(14f))
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.linearGradient(listOf(c.copy(alpha = 0.10f), Palette.panel)))
        .border(if (selected) 2.5.dp else 1.dp, c.copy(alpha = if (selected) 1f else 0.3f), shape)
        .clickable { onClick() }.padding(d.dp(11f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            WaveGlyph(c)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
                Text(whereOf(x), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                Text(m.name.ifEmpty { x.b.src ?: "burst ${x.b.id}" }, color = if (m.name.isNotEmpty()) Palette.ink else Palette.muted, fontFamily = Mono,
                    fontWeight = if (m.name.isNotEmpty()) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(9f))
            }
            Text(whenOf(x), color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            CardStar(m.star) { Analyzer.setMeta(x.b.id) { it.copy(star = !it.star) } }
        }
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
            Text(big, color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(18f))
            Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
        }
        EnvThumb(x, c)
        if (x.best.isNotEmpty()) Text(bitsToHex(x.best), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
        if (proto != null) Pill("PROTOCOL: ${proto.protocol.name}", Palette.accent2)
        for (mm in x.b.matches.take(2)) Pill(mm, Palette.ok)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmt("%.1f ms", x.b.ms), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
            Text(fmt("%.0f dBFS · %.0f dB SNR", x.b.dbfs, x.b.snr), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
        }
        OpenFoot(c, "", if (x.center != 0L) Analyzer.freqOf(x) else null, onHide)
    }
}

/** A card's star: tap to keep it (through CLEAR, and in STARRED) without opening the card; tap again to let it go. */
@Composable
private fun CardStar(on: Boolean, onToggle: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(10f))
    Box(Modifier.size(d.dp(34f)).clip(shape).background(if (on) Palette.accent2.copy(alpha = 0.14f) else Palette.surface)
        .border(1.dp, if (on) Palette.accent2 else Palette.line, shape).clickable { onToggle() }, contentAlignment = Alignment.Center) {
        Text(if (on) "★" else "☆", color = if (on) Palette.accent2 else Palette.muted, fontSize = d.sp(17f))
    }
}

/** A card's thumbnail: the burst's envelope, the peak of each slice, so a card shows it holds a waveform to open. */
@Composable
private fun EnvThumb(x: AnBurst, c: Color) {
    val d = rememberDims()
    val peaks = remember(x.b.id) {
        val env = x.b.env; val n = min(x.b.n, env.size); val cols = 240
        val p = FloatArray(cols); var top = 1f
        if (n >= 2) for (k in 0 until cols) {
            val i0 = k * n / cols; val i1 = max(i0 + 1, (k + 1) * n / cols)
            var mx = 0; for (i in i0 until min(i1, n)) { val v = abs(env[i].toInt()); if (v > mx) mx = v }
            p[k] = mx.toFloat(); if (mx > top) top = mx.toFloat()
        }
        for (k in 0 until cols) p[k] /= top
        p
    }
    Canvas(Modifier.fillMaxWidth().height(d.dp(40f)).clip(RoundedCornerShape(d.dp(6f))).background(c.copy(alpha = 0.07f))) {
        val w = size.width / peaks.size; val h = size.height - 2f
        for (k in peaks.indices) { val ph = max(1f, peaks[k] * (h - 2f)); drawRect(c, Offset(k * w, h - ph), Size(max(1f, w), ph)) }
    }
}

/**
 * What a tap on a card opens, said on the card: a summary that looks finished does not get tapped. [hideHz] (the
 * card's channel, absolute; null when it is not known) adds HIDE <MHz>, which hides that channel from the list.
 */
@Composable
private fun OpenFoot(c: Color, lead: String, hideHz: Double? = null, onHide: (Double) -> Unit = {}) {
    val d = rememberDims()
    Box(Modifier.fillMaxWidth().height(1.dp).background(c.copy(alpha = 0.3f)))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        if (hideHz != null) Text("HIDE ${channelText(hideHz)}", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), letterSpacing = 1.sp, 
            modifier = Modifier.clip(RoundedCornerShape(d.dp(8f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(8f))).clickable { onHide(hideHz) }
                .padding(horizontal = d.dp(8f), vertical = d.dp(5f)))
        Text("${lead}WAVEFORM · BITS · DEMOD · COMPARE", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f), letterSpacing = 1.sp,
            modifier = Modifier.weight(1f))
        Text("OPEN ›", color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10.5f), letterSpacing = 1.5.sp)
    }
}

// ---- the detail ---------------------------------------------------------------------------------------------

/** Bits [b0, b1) of frame [frame] lit on the trace, the bit strip and the decoded text. */
internal data class Hl(val frame: Int, val b0: Int, val b1: Int)

/** The samples bits [b0, b1) of a frame span. */
private fun spanOf(f: Frame, b0: Int, b1: Int): Pair<Int, Int>? {
    if (f.spans.isEmpty() || b0 >= b1 || 2 * (b1 - 1) + 1 >= f.spans.size) return null
    return f.spans[2 * b0] to f.spans[2 * (b1 - 1) + 1]
}

/** The bit whose span holds sample [at], if any. */
private fun bitAt(a: Analysis, at: Double): Hl? {
    a.frames.forEachIndexed { fi, f ->
        for (k in 0 until f.spans.size / 2) if (at >= f.spans[2 * k] && at < f.spans[2 * k + 1]) return Hl(fi, k, k + 1)
    }
    return null
}

/** Text index to bit range, for the format shown (BITS grouped by 8, HEX, ASCII). */
private fun bitsAtChar(fmtI: Int, c: Int, nBits: Int): Pair<Int, Int>? = when (fmtI) {
    0 -> if (c % 9 == 8) null else (c / 9 * 8 + c % 9).let { if (it < nBits) it to it + 1 else null }
    1 -> (4 * c).let { if (it < nBits) it to min(nBits, it + 4) else null }
    else -> (8 * c).let { if (it + 8 <= nBits) it to it + 8 else null }
}

/** Bit range to text range [c0, c1). */
private fun charsOf(fmtI: Int, b0: Int, b1: Int): Pair<Int, Int> = when (fmtI) {
    0 -> (b0 / 8 * 9 + b0 % 8) to ((b1 - 1) / 8 * 9 + (b1 - 1) % 8 + 1)
    1 -> (b0 / 4) to ((b1 - 1) / 4 + 1)
    else -> (b0 / 8) to ((b1 - 1) / 8 + 1)
}

@Composable
private fun BurstDetail(x: AnBurst, m: BurstMeta, protocols: List<Protocol>, c: Color, save: (String, ByteArray) -> Unit,
                        onCompare: () -> Unit, onClose: () -> Unit, onBack: (() -> Unit)?, onTx: (Analysis, List<Int>?) -> Unit,
                        frames: List<AnBurst>? = null, onFrame: (Int) -> Unit = {}, onCompareAll: () -> Unit = {}) {
    val d = rememberDims()
    val b = x.b
    val clip = LocalClipboardManager.current
    val ctx = LocalContext.current
    fun copy(text: String) { clip.setText(AnnotatedString(text)); Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show() }
    val overs by Analyzer.over.collectAsState()
    val ts = remember(b.id) { TraceState(b.n, fitOf(x)) }
    // the zoom history: a state is kept once the view has held still for 400 ms
    LaunchedEffect(ts, ts.a0, ts.a1) { delay(400); ts.record() }
    var pick by remember(b.id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var hl by remember(b.id) { mutableStateOf<Hl?>(null) }
    val o = overs[b.id] ?: Overrides()
    val selOnly = UiState.selOnly
    val a: Analysis = remember(b.id, o, selOnly, pick) {
        val p = pick
        val oo = if (selOnly && p != null) o.copy(from = p.first.toDouble(), to = p.second.toDouble()) else o
        if (oo == Overrides()) x.auto else analyze(b.env, b.fm, b.n, b.rate, oo, b.iq)
    }
    fun setOver(f: (Overrides) -> Overrides) = Analyzer.setOver(b.id, f(o))
    val hlSpan = hl?.let { h -> a.frames.getOrNull(h.frame)?.let { spanOf(it, h.b0, h.b1) } }
    // measured off the main thread (pulse table, levels, eye, drift): opening a long burst stalled the screen
    // (the first time; a change made by hand after that is measured right away, so the trace never pairs a new reading
    // with the old one's measurements)
    val measured by produceState<Pair<Analysis, Measured>?>(null, b.id) { value = withContext(Dispatchers.Default) { a to Measured(a, b) } }
    val screenH = LocalConfiguration.current.screenHeightDp
    val traceH = max(200f, screenH * 0.30f).coerceAtMost(screenH * 0.45f)
    // the symbol for counting a selection: the hand setting, else the whole burst's own (not the selection's)
    val symUs = o.symUs ?: x.auto.symUs
    Column(Modifier.fillMaxSize().padding(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        // header: where, when, how long and strong, the name and star, and what to do with it
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Column(Modifier.weight(1f)) {
                Text(whereOf(x) + if (m.name.isNotEmpty()) " · ${m.name}" else "", color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
                Text((if (b.src != null) "${b.src} · ${whenOf(x)}" else whenOf(x)) + fmt(" · %.1f ms · %.0f dB SNR", b.ms, b.snr),
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
            if (onBack != null) ToggleBox("BACK", false, c, Modifier.fillMaxHeight()) { onBack() }
            ToggleBox(if (m.star) "★" else "☆", m.star, Palette.accent2, Modifier.fillMaxHeight()) { Analyzer.setMeta(b.id) { it.copy(star = !it.star) } }
            ToggleBox("✕", false, c, Modifier.fillMaxHeight()) { onClose() }
        }
        val first = measured ?: run { Text("reading…", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f)); return@Column }
        val meas = if (first.first === a) first.second else remember(a, b.id) { Measured(a, b) }
        val txKind by com.rocketgod.mayhem.core.Radio.kind.collectAsState()
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            ToggleBox("COMPARE", false, c, Modifier.weight(1f).fillMaxHeight()) { onCompare() }
            // no Transmit to send to on a radio that hides it (an RTL-SDR)
            if (!com.rocketgod.mayhem.core.AppVisibility.hidden(com.rocketgod.mayhem.core.MayhemApp.TRANSMIT, txKind))
                ToggleBox("SEND TO TX", false, Palette.danger, Modifier.weight(1f).fillMaxHeight(), dim = a.runs.isEmpty()) { if (a.runs.isNotEmpty()) onTx(a, null) }
        }
        // every frame of the press this one belongs to: tap one to read it, or compare them all
        if (frames != null) ChipRow {
            Text("${frames.size} FRAMES", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp, modifier = Modifier.align(Alignment.CenterVertically))
            frames.forEachIndexed { i, f ->
                ToggleBox("F${i + 1} ${if (f.center != 0L) fmt("%.3f", Analyzer.freqOf(f) / 1e6) else whereOf(f)} · ${fmt("%.0f", f.b.snr)} dB", f.b.id == b.id, c, Modifier.fillMaxHeight()) { onFrame(f.b.id) }
            }
            ToggleBox("COMPARE ALL ${frames.size}", false, c, Modifier.fillMaxHeight()) { onCompareAll() }
        }
        // a wide screen: the trace and its bits on the left at full height, the readings in a column beside them
        val split = d.wide && LocalConfiguration.current.screenWidthDp >= 1000
        val tracePart: @Composable ColumnScope.(Boolean) -> Unit = { fill ->
        // the views, and the tools and zoom (rows that scroll sideways on a narrow screen)
        // the views as one bar across the width: all six fit a phone (a row of boxes cut I×Q off)
        SegBar(if (d.wide) VIEWS else VIEWS_SHORT, UiState.view, c) { UiState.view = it }
        WrapRow(gap = d.dp(6f)) {
            SegBar(listOf("SELECT", "MEASURE", "PAN"), UiState.tool, c, Modifier.width(d.dp(270f))) { UiState.tool = it }
            ToggleBox("−", false, c, Modifier.fillMaxHeight()) { ts.zoomBy(1 / 1.25 / 1.25, 0.5) }
            ToggleBox("+", false, c, Modifier.fillMaxHeight()) { ts.zoomBy(1.25 * 1.25, 0.5) }
            ToggleBox("FIT", false, c, Modifier.fillMaxHeight()) { val f = fitOf(x); ts.set(f.first.toDouble(), f.second.toDouble()) }
            ToggleBox("FULL", false, c, Modifier.fillMaxHeight()) { ts.set(0.0, b.n.toDouble()) }
            ToggleBox("ZOOM", false, c, Modifier.fillMaxHeight(), dim = pick == null) { pick?.let { ts.set(it.first.toDouble(), it.second.toDouble()); pick = null } }
            ToggleBox("◀", false, c, Modifier.fillMaxHeight(), dim = !ts.canBack()) { ts.back() }
            ToggleBox("▶", false, c, Modifier.fillMaxHeight(), dim = !ts.canForward()) { ts.forward() }
        }
        OverviewStrip(x, ts, c, Modifier.fillMaxWidth().height(d.dp(30f)))
        WaveCanvas(x, a, meas, ts, pick, hlSpan, c, if (fill) Modifier.fillMaxWidth().weight(1f).heightIn(min = d.dp(220f)) else Modifier.fillMaxWidth().height(d.dp(traceH)), onTapAt = { at -> hl = bitAt(a, at) }) { pick = it }
        BitStrip(a, ts.a0 to ts.a1, hl, c, Modifier.fillMaxWidth().height(d.dp(22f))) { hl = it }
        // the decoded output, pinned under the trace
        SegBar(listOf("BITS", "HEX", "ASCII"), UiState.fmt, c) { UiState.fmt = it }
        Box(Modifier.fillMaxWidth().heightIn(max = d.dp(96f)).panel().padding(d.dp(6f))) {
            if (a.frames.isEmpty()) Text("no frames: set the modulation, symbol or cut by hand, or select the part that carries data", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
            else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                // a last repeat cut short (the recording ends inside it) is marked, and not counted as a repeat
                val cut = if (cutLast(a.frames)) a.frames.size - 1 else -1
                a.frames.forEachIndexed { i, f ->
                    Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                        Text("${i + 1}", color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.width(d.dp(18f)))
                        Text("${f.bits.length}${if (i == cut) " CUT" else ""}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.widthIn(min = d.dp(30f)))
                        FrameText(i, f, UiState.fmt, hl, Modifier.weight(1f), onHl = { hl = it }, onPick = { pick = it })
                    }
                }
            }
        }
        }
        // the readings: under the trace, or beside it on a wide screen
        val readings: @Composable ColumnScope.() -> Unit = {
            // what is selected, counted in the burst's own symbol
            val r = pick
            Text(if (r != null) fmt("%.3f ms · %.1f symbols at %.0f µs", (r.second - r.first) / b.rate * 1000, (r.second - r.first) / b.rate * 1e6 / max(1e-9, symUs), symUs)
                else when (UiState.tool) {
                    1 -> "MEASURE: tap to place cursor A, then B; tap or drag again to move the nearer one"
                    2 -> "PAN: drag to move along; pinch to zoom; two fingers pan in any mode"
                    else -> "SELECT: drag across the trace to select; tap to light a bit; tap the sliced row for the lengths at an edge"
                }, color = if (r != null) Palette.ink else Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
            WrapRow(gap = d.dp(6f)) {
                SegBar(listOf("TIME", "SAMPLES"), if (UiState.samplesAxis) 1 else 0, c, Modifier.width(d.dp(190f))) { UiState.samplesAxis = it == 1 }
                ToggleBox("DURATIONS", UiState.durations, c, Modifier.fillMaxHeight()) { UiState.durations = !UiState.durations }
                ToggleBox("CLOCK", UiState.clock, c, Modifier.fillMaxHeight()) { UiState.clock = !UiState.clock }
                if (UiState.view <= 2) {
                    val z = UiState.yZoom[UiState.view] ?: 1
                    ToggleBox("Y−", false, c, Modifier.fillMaxHeight(), dim = z <= 1) { UiState.yZoom[UiState.view] = max(1, z / 2) }
                    ToggleBox("Y+", false, c, Modifier.fillMaxHeight(), dim = z >= 64) { UiState.yZoom[UiState.view] = min(64, z * 2) }
                    ToggleBox(if (z == 1) "Y AUTO" else "Y ×$z", z == 1, c, Modifier.fillMaxHeight()) { UiState.yZoom[UiState.view] = 1 }
                }
            }
            Section("CURSORS", c, copyText = cursorText(x, ts, UiState.view, symUs)?.let { t -> { copy(t) } }) {
                Text(cursorText(x, ts, UiState.view, symUs) ?: "switch to MEASURE and tap the trace to place cursors A and B", color = if (ts.curA != null) Palette.ink else Palette.muted,
                    fontFamily = Mono, fontSize = d.sp(10f))
                if (ts.curA != null) ToggleBox("CLEAR CURSORS", false, c) { ts.curA = null; ts.curB = null; ts.cross = null }
            }
            Section("DEMODULATION", c) {
            // two rows each, so every choice fits a phone: the kinds worked out, then the ones picked by hand
            CtlRow("MOD") {
                val opts = listOf<Mod?>(null) + MODS.take(3)
                SegBar(opts.map { it?.label ?: "AUTO" }, opts.indexOf(o.mod), c, Modifier.weight(1f)) { i -> setOver { it.copy(mod = opts[i], thr = null) } }
            }
            CtlRow("") {
                val opts = MODS.drop(3)
                SegBar(opts.map { it.label }, opts.indexOf(o.mod), c, Modifier.weight(1f)) { i -> setOver { it.copy(mod = opts[i], thr = null) } }
            }
            CtlRow("CODING") {
                val opts = listOf<Coding?>(null) + CODINGS.take(4)
                SegBar(opts.map { if (it == null) "AUTO" else CODING_LABEL.getValue(it) }, opts.indexOf(o.coding), c, Modifier.weight(1f)) { i -> setOver { it.copy(coding = opts[i]) } }
            }
            CtlRow("") {
                val opts = CODINGS.drop(4)
                SegBar(opts.map { CODING_LABEL.getValue(it) }, opts.indexOf(o.coding), c, Modifier.weight(1f)) { i -> setOver { it.copy(coding = opts[i]) } }
            }
            CtlRow("SYMBOL") {
                ToggleBox("−", false, c, Modifier.fillMaxHeight()) { setOver { it.copy(symUs = a.symUs / 1.05) } }
                Text(fmt("%.1f µs", a.symUs), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.width(d.dp(76f)))
                ToggleBox("+", false, c, Modifier.fillMaxHeight()) { setOver { it.copy(symUs = a.symUs * 1.05) } }
                Spacer(Modifier.weight(1f))
                ToggleBox("AUTO", o.symUs == null, c, Modifier.fillMaxHeight()) { setOver { it.copy(symUs = null) } }
            }
            CtlRow("CUT") {
                var drag by remember(b.id, a.thr) { mutableStateOf((a.thr * 100).toFloat()) }
                Slider(drag, { drag = it }, Modifier.weight(1f), valueRange = 2f..98f, onValueChangeFinished = { val v = drag / 100.0; setOver { it.copy(thr = v) } },
                    colors = SliderDefaults.colors(thumbColor = c, activeTrackColor = c, inactiveTrackColor = Palette.line))
                Text("${drag.roundToInt()}%", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.width(d.dp(40f)))
                ToggleBox("AUTO", o.thr == null, c, Modifier.fillMaxHeight()) { setOver { it.copy(thr = null) } }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                ToggleBox("INVERT", o.invert, c, Modifier.fillMaxHeight()) { setOver { it.copy(invert = !it.invert) } }
                ToggleBox("SELECTION ONLY", selOnly, c, Modifier.fillMaxHeight()) { UiState.selOnly = !selOnly }
            }
            WhitenRows(x, a, o, m.edited, c) { f -> setOver(f) }
            }
            val why = "${if (a.gauss) "GFSK" else a.mod.label} (${a.why}${if (a.gauss) ", Gaussian-shaped tone changes" else ""}) · ${a.coding} · symbol ${fmt("%.1f", a.symUs)} µs · ${rateLabel(a.baud)}" +
                (if (a.mod == Mod.FSK || a.mod == Mod.FSK4) fmt(" · shift %.1f kHz", a.shiftHz / 1e3) else "") + (a.carrierHz?.let { fmt(" · carrier %.2f kHz", it / 1e3) } ?: "")
            Text(why, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            // the reading as an rtl_433 flex decoder line, to paste after rtl_433
            val flex = remember(a, m.name) { flexSpec(a, b.rate, m.name.ifEmpty { Analyzer.recognized(x, protocols)?.protocol?.name ?: "analyzer_${b.id}" }, b.env) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text("RTL_433 FLEX", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
                if (flex != null) {
                    // breaks only after a comma, never inside a number (the line is one long word otherwise)
                    SelectionContainer(Modifier.weight(1f)) { Text(flex.replace(",", ",\u200B"), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f)) }
                    Text("COPY", color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f),
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { copy(flex) }.padding(horizontal = d.dp(8f), vertical = d.dp(2f)))
                } else Text("no flex equivalent for ${a.mod.label} ${CODING_LABEL.getValue(a.coding)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
            }
            val fit = meas.fit
            if (fit.runs > 0) Text(fmt("symbol %.1f µs ± %.1f%% over %d runs · %s", fit.symUs, fit.errPct, fit.runs, rateLabel(fit.baud)), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            if (a.runs.size > 2) {
                Text("PULSE LENGTHS", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
                HistogramView(a, b.rate, meas.table, c, Modifier.fillMaxWidth().height(d.dp(90f)))
            }
            Section("PULSES", c, copyText = { copy(classCsv(meas.table) + "\n\n" + pulseCsv(meas.table)) }) { PulsePanel(meas.table, c) }
            if (UiState.clock || meas.drift.isNotEmpty()) Section("CLOCK", c) {
                Text(if (UiState.clock) "the symbol grid is drawn over the trace" else "CLOCK draws the symbol grid over the trace", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                for (dr in meas.drift) Text(fmt("F%d  worst %.0f%%  mean %.0f%% of a symbol", dr.frame + 1, dr.worstPct, dr.meanPct), color = if (dr.worstPct > 35) Palette.danger else Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            }
            Section("FRAMES", c, copyText = { copy(framesCsv(meas.segs)) }) { FramesPanel(meas.segs) }
            Section("LEVELS", c, copyText = { copy(levelsText(a, meas.lv)) }) { LevelsPanel(a, meas.lv, c) }
            Section("GENERATOR · EDIT AND SEND", c, startOpen = false) { GeneratorPanel(x, a, m, protocols, c, save, onTx) }
            ToggleBox("SELECTION .CSV", false, c) {
                val (s0, s1) = pick ?: (ts.a0 to ts.a1)
                save(Analyzer.nameFor(x, "csv").replace(".csv", "_${s0}-${s1}.csv"),
                    selectionCsv(samplesCsv(b.iq, b.env, b.fm, b.rate, s0, min(b.n, s1)), pulseCsv(meas.table), classCsv(meas.table), framesCsv(meas.segs)).toByteArray(Charsets.UTF_8))
            }
            Text(if (b.matches.isNotEmpty()) "DEVICES DECODERS: ${b.matches.joinToString(" · ")}" else "no Devices decoder claimed it",
                color = if (b.matches.isNotEmpty()) Palette.ok else Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
            ProtocolFields(a, protocols)
            // name and note
            var name by remember(b.id) { mutableStateOf(m.name) }
            var noteText by remember(b.id) { mutableStateOf(m.note) }
            TxField(name, c, "NAME") { name = it.take(48); Analyzer.setMeta(b.id) { mm -> mm.copy(name = name.trim()) } }
            TxField(noteText, c, "NOTE", lines = 2) { noteText = it.take(500); Analyzer.setMeta(b.id) { mm -> mm.copy(note = noteText) } }
            WrapRow(gap = d.dp(6f)) {
                Box(Modifier.width(d.dp(74f)), contentAlignment = Alignment.CenterStart) { RowLabel("EXPORT") }
                ToggleBox(".CU8", false, c, Modifier.fillMaxHeight()) { save(Analyzer.nameFor(x, "cu8"), Analyzer.cu8(x)) }
                ToggleBox(".CS8", false, c, Modifier.fillMaxHeight()) { save(Analyzer.nameFor(x, "cs8"), Analyzer.cs8(x)) }
                ToggleBox(".SUB", false, c, Modifier.fillMaxHeight(), dim = a.runs.isEmpty()) { if (a.runs.isNotEmpty()) save(Analyzer.nameFor(x, "sub"), Analyzer.sub(x, a)) }
                // the further formats: raw layouts, WAV I/Q, SigMF, or sound
                var more by remember { mutableStateOf(MORE_EXPORTS[0]) }
                PickBox(more.second, c, MORE_EXPORTS.map { it.second }, Modifier.fillMaxHeight()) { more = MORE_EXPORTS[it] }
                ToggleBox("SAVE", false, c, Modifier.fillMaxHeight()) { exportMore(x, a, m, more.first, save) }
            }
            Text(fmt("%.0f kHz I/Q, %d samples", b.rate / 1e3, b.n), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
        if (split) {
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(14f))) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) { tracePart(true) }
                Column(Modifier.width(d.dp((LocalConfiguration.current.screenWidthDp * 0.34f).coerceIn(380f, 620f))).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(d.dp(6f))) { readings() }
            }
        } else {
            // a phone: the trace scrolls away with the readings under it, so the readings (and a field being typed in,
            // with the keyboard up) get the whole height instead of what a pinned trace left
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                tracePart(false)
                readings()
            }
        }
    }
}

private val VIEWS = listOf("AMPLITUDE", "FREQUENCY", "I/Q", "SPECTROGRAM", "EYE", "CONSTELLATION")
private val VIEWS_SHORT = listOf("AMP", "FREQ", "I/Q", "SPEC", "EYE", "I×Q")

/** A row of chips that scrolls sideways when it does not fit. */
@Composable
private fun ChipRow(content: @Composable RowScope.() -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

/**
 * Controls in a row that wraps onto more lines when the screen is too narrow, so every one stays in view (a row that
 * scrolls sideways hid FRAMES TABLE, DIFF, CLOCK and I×Q off the edge of a phone). Each keeps its own width (a wide one
 * is held to the row's), and each line takes the height of its tallest, as a Row of IntrinsicSize.Min does, so a
 * child's fillMaxHeight still lines the boxes up. Twin of the web's wrapping .an-ctl rows.
 */
@Composable
internal fun WrapRow(modifier: Modifier = Modifier, gap: androidx.compose.ui.unit.Dp = 6.dp, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, modifier.fillMaxWidth()) { ms, cs ->
        val g = gap.roundToPx(); val maxW = cs.maxWidth
        val w = ms.map { min(it.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity), maxW) }
        // greedy lines
        val lines = ArrayList<IntRange>(); var start = 0; var x = 0
        for (i in ms.indices) {
            val need = if (i == start) w[i] else x + g + w[i]
            if (i > start && need > maxW) { lines.add(start until i); start = i; x = w[i] } else x = need
        }
        if (ms.isNotEmpty()) lines.add(start until ms.size)
        val hs = lines.map { r -> r.maxOf { ms[it].maxIntrinsicHeight(w[it]) } }
        val ps = ms.indices.map { i -> val li = lines.indexOfFirst { i in it }; ms[i].measure(androidx.compose.ui.unit.Constraints.fixed(w[i], hs[li])) }
        val height = hs.sum() + g * max(0, lines.size - 1)
        layout(maxW, height) {
            var y = 0
            lines.forEachIndexed { li, r -> var xx = 0; for (i in r) { ps[i].place(xx, y); xx += w[i] + g }; y += hs[li] + g }
        }
    }
}

/** A collapsible panel with an optional COPY. */
@Composable
private fun Section(title: String, c: Color, copyText: (() -> Unit)? = null, startOpen: Boolean? = null, content: @Composable () -> Unit) {
    val d = rememberDims()
    val open = UiState.open[title] ?: startOpen ?: (d.wide || title == "DEMODULATION")
    Column(Modifier.fillMaxWidth().panel(if (open) c.copy(alpha = 0.5f) else Palette.line).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        Row(Modifier.fillMaxWidth().clickable { UiState.open[title] = !open }, verticalAlignment = Alignment.CenterVertically) {
            Text((if (open) "▾ " else "▸ ") + title, color = if (open) c else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            if (copyText != null && open) Text("COPY", color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f),
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { copyText() }.padding(horizontal = d.dp(8f), vertical = d.dp(2f)))
        }
        if (open) content()
    }
}

/** Everything measured on a reading, worked out once. */
internal class Measured(a: Analysis, b: com.rocketgod.mayhem.core.analyzer.Burst) {
    val table = pulseTable(a, b.rate, b.env)
    /** Each run's edges at the halfway level, for lengths edge to edge (as the pulse table measures them). */
    val edges = edgesOf(a, b.env)
    val fit = symbolFit(a, b.rate)
    val drift = clockDrift(a, b.rate)
    val segs = frameSegments(a, b.rate)
    val lv = levels(a, b.env, b.fm, b.rate)
    val eye = eyeStarts(a, b.rate)
}

@Composable
private fun PulsePanel(t: PulseTable, c: Color) {
    val d = rememberDims()
    val s = d.sp(9.5f)
    @Composable fun row(cells: List<String>, color: Color, bold: Boolean = false) {
        Row(Modifier.fillMaxWidth()) {
            val w = listOf(34f, 42f, 50f, 50f, 50f, 42f, 46f, 40f)
            cells.forEachIndexed { i, v -> Text(v, color = color, fontFamily = Mono, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, fontSize = s, modifier = Modifier.width(d.dp(w.getOrElse(i) { 44f }))) }
        }
    }
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
        row(listOf("CLASS", "COUNT", "MEAN", "MIN", "MAX", "σ", "JIT%", "SYM"), Palette.muted, true)
        for ((hi, list) in listOf(true to t.marks, false to t.spaces)) list.forEachIndexed { i, k ->
            row(listOf("${if (hi) "M" else "G"}${i + 1}", "${k.count}", fmt("%.0f", k.mean), fmt("%.0f", k.min), fmt("%.0f", k.max), fmt("%.0f", k.sd), fmt("%.1f", k.jitterPct), fmt("%.2f", k.symbols)),
                if (hi) c else Palette.accent2)
        }
    }
    Text("MARK CUTS ${t.markCuts.joinToString(" ") { fmt("%.0f µs", it) }.ifEmpty { "none" }} · GAP CUTS ${t.spaceCuts.joinToString(" ") { fmt("%.0f µs", it) }.ifEmpty { "none" }}",
        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
    Text("EVERY PULSE (${t.pulses.size})", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
    Column(Modifier.fillMaxWidth().heightIn(max = d.dp(160f)).verticalScroll(rememberScrollState())) {
        for (p in t.pulses.take(2000)) Text(fmt("F%-3d #%-4d %-4s %8.1f µs  %s%d", p.frame + 1, p.index, if (p.hi) "mark" else "gap", p.us, if (p.hi) "M" else "G", p.cls + 1),
            color = if (p.hi) Palette.ink else Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
    }
}

@Composable
private fun FramesPanel(segs: List<FrameSeg>) {
    val d = rememberDims()
    if (segs.isEmpty()) { Text("no frames", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f)); return }
    val h0 = segs[0].hex
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        Text(fmt("%-4s %9s %8s %8s %9s %5s  %s", "", "START ms", "LEN ms", "GAP ms", "EVERY ms", "BITS", "HEX (differences from F1 lit)"), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        for (s in segs) {
            val line = buildAnnotatedString {
                append(fmt("%-4s %9.3f %8.3f %8.3f %9.3f %5d  ", "F${s.index + 1}", s.startMs, s.endMs - s.startMs, s.gapMs, s.intervalMs, s.bits))
                for (k in s.hex.indices) {
                    val diff = s.index > 0 && (k >= h0.length || h0[k] != s.hex[k])
                    if (diff) withStyle(SpanStyle(color = Palette.accent2, fontWeight = FontWeight.Bold)) { append(s.hex[k]) } else append(s.hex[k])
                }
            }
            Text(line, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
        }
    }
}

private fun levelsText(a: Analysis, lv: Levels): String = buildString {
    append(fmt("mark %.1f dBFS · gap %.1f dBFS · depth %.1f dB", lv.markDbfs, lv.spaceDbfs, lv.depthDb))
    if (a.mod != Mod.FSK) append(fmt("\nrise %.1f µs · fall %.1f µs\ncarrier %+.1f kHz from the channel center", lv.riseUs, lv.fallUs, lv.carrierHz / 1e3))
    if (a.mod == Mod.FSK) append(fmt("\ntones %+.1f / %+.1f kHz · center %+.1f kHz · deviation %.1f kHz", lv.toneLoHz / 1e3, lv.toneHiHz / 1e3, lv.centerHz / 1e3, lv.deviationHz / 1e3))
    if (a.mod == Mod.ASK) append(fmt("\nASK levels %.1f / %.1f dBFS", lv.askLoDbfs, lv.askHiDbfs))
}

@Composable
private fun LevelsPanel(a: Analysis, lv: Levels, c: Color) {
    val d = rememberDims()
    Text(levelsText(a, lv), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
    if (a.mod == Mod.FSK) {
        // the tone histogram: 2 kHz bins from −60 to +60 kHz
        val measurer = rememberTextMeasurer()
        val label = TextStyle(color = Palette.muted, fontFamily = Mono, fontSize = 9.sp)
        val paper = Palette.paper
        Canvas(Modifier.fillMaxWidth().height(d.dp(70f)).clip(RoundedCornerShape(6.dp)).border(1.dp, Palette.line, RoundedCornerShape(6.dp))) {
            drawRect(paper)
            val h = lv.toneHist; val pk = max(1, h.maxOrNull() ?: 1)
            val axisH = 12.dp.toPx(); val ph = size.height - axisH - 2.dp.toPx(); val bw = size.width / h.size
            for (i in h.indices) { val v = h[i].toFloat() / pk * ph; if (v > 0) drawRect(c, Offset(i * bw, 2.dp.toPx() + ph - v), Size(max(1f, bw - 1f), v)) }
            drawText(measurer, "−60 kHz", Offset(2f, size.height - axisH), label)
            val mid = measurer.measure("0", label); drawText(mid, topLeft = Offset(size.width / 2 - mid.size.width / 2, size.height - axisH))
            val e = measurer.measure("+60 kHz", label); drawText(e, topLeft = Offset(size.width - e.size.width - 2f, size.height - axisH))
        }
    }
}

/** The cursors' readout: where A and B are, the time and samples between them, and the values there in this view. */
private fun cursorText(x: AnBurst, ts: TraceState, view: Int, symUs: Double): String? {
    val b = x.b
    val ca = ts.curA ?: return null
    fun t(s: Int) = timeLabel(s / b.rate)
    val sb = StringBuilder("A ${t(ca)}")
    ts.curB?.let { cb ->
        val dt = abs(cb - ca) / b.rate
        sb.append(" · B ${t(cb)} · Δt ${timeLabel(dt)}")
        if (dt > 0) sb.append(fmt(" · 1/Δt %s", hzLabel(1 / dt)))
        sb.append(fmt(" · Δ %d samples · %.2f symbols", abs(cb - ca), dt * 1e6 / max(1e-9, symUs)))
    }
    sb.append(" · A ${valueAt(b, view, ca)}")
    ts.curB?.let { sb.append(" · B ${valueAt(b, view, it)}") }
    return sb.toString()
}

private fun hzLabel(hz: Double) = when { hz >= 1e6 -> fmt("%.3f MHz", hz / 1e6); hz >= 1e3 -> fmt("%.2f kHz", hz / 1e3); else -> fmt("%.1f Hz", hz) }

/** A time in seconds as text, in s, ms or µs. */
internal fun timeLabel(s: Double): String = when {
    abs(s) >= 1 -> fmt("%.4f s", s)
    abs(s) >= 1e-3 -> fmt("%.3f ms", s * 1e3)
    else -> fmt("%.1f µs", s * 1e6)
}

/** The value at a sample in a view: dBFS for amplitude, kHz for frequency, I and Q otherwise. */
private fun valueAt(b: com.rocketgod.mayhem.core.analyzer.Burst, view: Int, s: Int): String {
    val i = s.coerceIn(0, max(0, b.n - 1))
    return when (view) {
        0 -> fmt("%.1f dBFS", 20 * log10(max(1.0, b.env[i].toDouble()) / 16384))
        1 -> fmt("%+.1f kHz", b.fm[i] / FM_SCALE * b.rate / (2 * PI) / 1e3)
        else -> "I ${b.iq[2 * i]} Q ${b.iq[2 * i + 1]}"
    }
}

/** A saved protocol this reading carries: each field's value and whether its check holds. */
@Composable
private fun ProtocolFields(a: Analysis, protocols: List<Protocol>) {
    val d = rememberDims()
    val f = bestOf(a) ?: return
    val hit = remember(f.bits, protocols, a.mod, a.coding) { recognize(protocols, f.bits, a.mod.label, a.coding.name) } ?: return
    val p = hit.protocol
    val holds = checkHolds(p, f.bits, hit.start)
    Column(Modifier.fillMaxWidth().panel(Palette.accent2.copy(alpha = 0.6f)).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        Text("PROTOCOL: ${p.name}", color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp)
        for (fl in p.fields) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(fl.name, color = kindColor(fl.kind), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.width(d.dp(130f)))
            Text(fieldValue(f.bits, hit.start, fl), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
        }
        p.check?.let { ck ->
            Text("${ck.name} over bytes ${ck.from}–${ck.to - 1}: " + when (holds) { true -> "✓ holds"; false -> "✗ fails"; null -> "frame too short" },
                color = when (holds) { true -> Palette.ok; false -> Palette.danger; null -> Palette.muted }, fontFamily = Mono, fontSize = d.sp(10f))
        }
    }
}

@Composable
private fun CtlRow(label: String, content: @Composable RowScope.() -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Box(Modifier.width(d.dp(74f))) { RowLabel(label) }
        content()
    }
}

/**
 * One frame in the format chosen. Tapping a character lights its bits on the trace; a long press and drag over
 * characters selects that stretch of the trace. The bits lit from the strip light their characters here.
 */
@Composable
private fun FrameText(i: Int, f: Frame, fmtI: Int, hl: Hl?, modifier: Modifier, onHl: (Hl?) -> Unit, onPick: (Pair<Int, Int>?) -> Unit) {
    val d = rememberDims()
    val body = when (fmtI) { 0 -> group8(f.bits); 1 -> bitsToHex(f.bits); else -> bitsToAscii(f.bits) }
    val lit = Palette.accent2
    val text: AnnotatedString = remember(body, hl, fmtI, lit) {
        val h = hl?.takeIf { it.frame == i }
        if (h == null) AnnotatedString(body) else buildAnnotatedString {
            val (c0, c1) = charsOf(fmtI, h.b0, h.b1)
            val a0 = c0.coerceIn(0, body.length); val a1 = c1.coerceIn(a0, body.length)
            append(body.substring(0, a0))
            withStyle(SpanStyle(background = lit.copy(alpha = 0.45f), color = Color.White, fontWeight = FontWeight.Bold)) { append(body.substring(a0, a1)) }
            append(body.substring(a1))
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val hlNow by rememberUpdatedState(onHl); val pickNow by rememberUpdatedState(onPick)
    fun bitsAt(p: Offset): Pair<Int, Int>? { val l = layout ?: return null; return bitsAtChar(fmtI, l.getOffsetForPosition(p), f.bits.length) }
    Text(text, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10.5f), onTextLayout = { layout = it },
        modifier = modifier
            .pointerInput(f, fmtI) { detectTapGestures { p -> val r = bitsAt(p); hlNow(r?.let { Hl(i, it.first, it.second) }) } }
            .pointerInput(f, fmtI) {
                var from: Pair<Int, Int>? = null
                detectDragGesturesAfterLongPress(onDragStart = { p -> from = bitsAt(p); from?.let { hlNow(Hl(i, it.first, it.second)) } }) { ch, _ ->
                    val s = from ?: return@detectDragGesturesAfterLongPress
                    val e = bitsAt(ch.position) ?: return@detectDragGesturesAfterLongPress
                    val b0 = min(s.first, e.first); val b1 = max(s.second, e.second)
                    hlNow(Hl(i, b0, b1)); spanOf(f, b0, b1)?.let { pickNow(it) }
                    ch.consume()
                }
            })
}

/**
 * The bits under the trace: each one's span a cell, with its 0 or 1 where there is room (otherwise the boundaries
 * alone). Tapping or dragging over a cell lights that bit here, on the trace and in the text.
 */
@Composable
private fun BitStrip(a: Analysis, shown: Pair<Int, Int>, hl: Hl?, c: Color, modifier: Modifier, onHl: (Hl?) -> Unit) {
    val (a0, a1) = shown
    val len = max(1, a1 - a0)
    val measurer = rememberTextMeasurer()
    val ink = Palette.ink; val muted = Palette.muted; val lit = Palette.accent2; val paper = Palette.surface
    val style = TextStyle(color = ink, fontFamily = Mono, fontSize = 9.sp)
    val zero = remember(measurer) { measurer.measure("0", style) }
    val one = remember(measurer) { measurer.measure("1", style) }
    val shownNow by rememberUpdatedState(shown); val aNow by rememberUpdatedState(a); val hlNow by rememberUpdatedState(onHl)
    fun bitAt(x: Float, w: Float): Hl? {
        val (s0, s1) = shownNow
        return bitAt(aNow, (s0 + (x / w).coerceIn(0f, 1f) * (s1 - s0)).toDouble())
    }
    Canvas(modifier.clip(RoundedCornerShape(4.dp)).background(paper)
        .pointerInput(Unit) { detectTapGestures { p -> hlNow(bitAt(p.x, size.width.toFloat())) } }
        .pointerInput(Unit) { detectHorizontalDragGestures { ch, _ -> bitAt(ch.position.x, size.width.toFloat())?.let { hlNow(it) }; ch.consume() } }) {
        val W = size.width; val H = size.height
        fun xOf(i: Int) = (i - a0).toFloat() / len * W
        val room = 7.dp.toPx()
        a.frames.forEachIndexed { fi, f ->
            val n = f.spans.size / 2
            for (k in 0 until n) {
                val x0 = xOf(f.spans[2 * k]); val x1 = xOf(f.spans[2 * k + 1])
                if (x1 < 0 || x0 > W) continue
                val on = hl != null && hl.frame == fi && k >= hl.b0 && k < hl.b1
                if (on) drawRect(lit.copy(alpha = 0.55f), Offset(x0, 0f), Size(max(1f, x1 - x0), H))
                else if (f.bits[k] == '1') drawRect(c.copy(alpha = 0.16f), Offset(x0, 0f), Size(max(1f, x1 - x0), H))
                drawLine(muted.copy(alpha = 0.5f), Offset(x0, 0f), Offset(x0, H), 1f)
                if (x1 - x0 >= room) {
                    val t = if (f.bits[k] == '1') one else zero
                    drawText(t, topLeft = Offset((x0 + x1) / 2 - t.size.width / 2, (H - t.size.height) / 2))
                }
            }
        }
    }
}

// ---- compare ------------------------------------------------------------------------------------------------

private class Cand(val x: AnBurst, override val mod: Mod, override val coding: Coding, override val symUs: Double, override val bits: Int) : Similar

/** Bursts left out of the comparison, by id. */
private val leftOut = mutableStateMapOf<Int, Boolean>()

/** The fields being named in COMPARE and the check found, by the burst it was opened from. */
private object CompareState {
    val fields = mutableStateMapOf<Int, List<Field>>()
    val checks = mutableStateMapOf<Int, CheckFound?>()
    /** The whitening taken off every row, and which of the places it may start (see whitenStarts). */
    val whiten = mutableStateMapOf<Int, Whitening?>()
    val whitenAt = mutableStateMapOf<Int, Int>()
    /** The models the checksum solver found. */
    val solved = mutableStateMapOf<Int, List<Solved>?>()
    /** Why the solver could not work on these frames (see solverNote), and the solver's last word, shown under its button. */
    val solveNote = mutableStateMapOf<Int, String?>()
    val solveMsg = mutableStateMapOf<Int, String>()
}

/** A frame as COMPARE lines it up: its bits, dewhitened when a whitening is picked. */
private fun cmpBits(x: AnBurst, w: Whitening?, at: Int): String = if (w == null) x.best else dewhiten(x.best, w, whitenStarts(x.best).getOrNull(at) ?: whitenStart(x.best))

/**
 * The repeats of the selected burst lined up bit by bit: each one's longest frame, read with its own auto settings,
 * fixed bits plain and changing ones in the accent, the named fields in a bar over them.
 */
@Composable
private fun ComparePanel(sel: AnBurst, group: List<AnBurst>, protocols: List<Protocol>, c: Color, onBack: () -> Unit, onClose: () -> Unit, title: String? = null) {
    val d = rememberDims()
    val rows = group.filter { leftOut[it.b.id] != true || it.b.id == sel.b.id }
    val id = sel.b.id
    val ctx = LocalContext.current
    val cw = CompareState.whiten[id]; val cwAt = CompareState.whitenAt[id] ?: 0
    val al = remember(rows, cw, cwAt) { align(rows.map { cmpBits(it, cw, cwAt) }) }
    val solved = CompareState.solved[id]
    // a burst that is a saved protocol starts with that protocol's fields
    if (CompareState.fields[id] == null) {
        val rec = Analyzer.recognized(sel, protocols)
        if (rec != null) { CompareState.fields[id] = rec.protocol.fields; CompareState.checks[id] = rec.protocol.check }
    }
    val fields = CompareState.fields[id] ?: emptyList()
    val check = CompareState.checks[id]
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(d.dp(11f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Column(Modifier.weight(1f)) {
                Text("COMPARE", color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(18f))
                Text((title ?: "${rows.size} frame${if (rows.size == 1) "" else "s"} like burst ${sel.b.id}") + " · ${sel.auto.mod} · ${sel.auto.coding} · ${fmt("%.0f", sel.auto.symUs)} µs",
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
            ToggleBox("BACK", false, c, Modifier.fillMaxHeight()) { onBack() }
            ToggleBox("✕", false, c, Modifier.fillMaxHeight()) { onClose() }
        }
        if (rows.size < 2) {
            Text("capture the same button a few more times: frames that read alike are lined up here", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
        } else {
            WrapRow(gap = d.dp(6f)) {
                ToggleBox("SUGGEST", false, c, Modifier.fillMaxHeight()) {
                    var sg = suggest(al)
                    // nothing holds on the raw bits: try them dewhitened, and keep the whitening that makes a check hold
                    if (sg.check == null && cw == null) {
                        search@ for (at in 0 until 4) for (kind in WHITENINGS) {
                            val s2 = suggest(align(rows.map { cmpBits(it, kind, at) }))
                            val ck = s2.check
                            if (ck != null) {
                                sg = s2; CompareState.whiten[id] = kind; CompareState.whitenAt[id] = at
                                Toast.makeText(ctx, "${whitenLabel(kind)} DEWHITENING, ${ck.name.substringBefore(" (")} HOLDS", Toast.LENGTH_LONG).show()
                                break@search
                            }
                        }
                    }
                    CompareState.fields[id] = sg.fields; CompareState.checks[id] = sg.check; CompareState.solved[id] = null; CompareState.solveMsg.remove(id)
                }
                ToggleBox("SOLVE CHECK", false, c, Modifier.fillMaxHeight()) {
                    val f = fields.firstOrNull { it.kind == FieldKind.Crc }
                    val w = if (f != null) f.to - f.from else 0
                    // frames that are all the same carry nothing to solve from, whatever is marked: say that first
                    val all = fromStart(al, dataStart(al)).map { bytesOf(it) }
                    val same = sameFramesNote(all)
                    if (same != null) {
                        CompareState.solveNote[id] = same; CompareState.solved[id] = emptyList()
                        CompareState.solveMsg[id] = solverFlash(emptyList(), same)
                        Toast.makeText(ctx, CompareState.solveMsg[id], Toast.LENGTH_LONG).show()
                    } else if (f == null || (w != 8 && w != 16) || f.from % 8 != 0) {
                        val why = "Mark the checksum first, drag across its 8 or 16 bits (on a byte boundary from the data start) and name it with kind crc."
                        CompareState.solveMsg[id] = why
                        Toast.makeText(ctx, why, Toast.LENGTH_LONG).show()
                    } else {
                        CompareState.solveMsg[id] = "SOLVING…"
                        val byteRows = fromStart(al, dataStart(al)).map { bytesOf(it) }
                        kotlin.concurrent.thread(isDaemon = true, name = "analyzer-solve") {
                            // identical frames (or too few reaching the check) carry nothing to solve from: say so
                            val note = solverNote(byteRows, f.from / 8, w)
                            val got = runCatching { if (note != null) emptyList() else solveCheck(byteRows, f.from / 8, w) }
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                val list = got.getOrDefault(emptyList())
                                CompareState.solveNote[id] = note
                                CompareState.solved[id] = list
                                val msg = if (got.isFailure) "the solver stopped, ${got.exceptionOrNull()?.message ?: "an error"}" else solverFlash(list, note)
                                CompareState.solveMsg[id] = msg
                                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                ToggleBox("CLEAR FIELDS", false, c, Modifier.fillMaxHeight(), dim = fields.isEmpty()) { CompareState.fields[id] = emptyList(); CompareState.checks[id] = null }
            }
            CompareState.solveMsg[id]?.let { Text(it, color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(10f)) }
            // take whitening off every frame
            val wopts = listOf<Whitening?>(null) + WHITENINGS
            SegBar(wopts.map { if (it == null) "RAW" else whitenLabel(it) }, wopts.indexOf(cw), c) { i -> CompareState.whiten[id] = wopts[i]; CompareState.whitenAt[id] = 0; CompareState.solved[id] = null; CompareState.solveMsg.remove(id) }
            AlignedRows(al, rows, sel.b.id, c, fields, check, extra = {
                if (cw != null) Text("BITS SHOWN DEWHITENED (${whitenLabel(cw)}) after the training run and a ${if (cwAt < 2) 16 else 32}-bit sync", color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
                if (solved != null) SolverBlock(solved, rows.size, c, CompareState.solveNote[id]) { m -> CompareState.checks[id] = CheckFound(m.name, CheckSpec(CheckKind.Crc, m.width, m.poly, m.init, m.refl, m.xorout), m.from, m.to, m.at, m.little) }
            }) { CompareState.fields[id] = it }
            SaveProtocol(sel, al, fields, check, protocols, c)
        }
        val out = group.filter { leftOut[it.b.id] == true && it.b.id != sel.b.id }
        if (out.isNotEmpty()) {
            Text("LEFT OUT (tap to put back)", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                for (x in out) ToggleBox("#${x.b.id}", false, c) { leftOut.remove(x.b.id) }
            }
        }
    }
}

/** SAVE AS PROTOCOL: a name, then the sync word, the reading and the fields go into the saved list. */
@Composable
private fun SaveProtocol(sel: AnBurst, al: BitAlignment, fields: List<Field>, check: CheckFound?, protocols: List<Protocol>, c: Color) {
    val d = rememberDims()
    var asking by remember(sel.b.id) { mutableStateOf(false) }
    val known = Analyzer.recognized(sel, protocols)?.protocol?.name
    var name by remember(sel.b.id) { mutableStateOf(known ?: "protocol ${protocols.size + 1}") }
    // a sync field of the person's own wins over the one lined up; the fields then count from it (where recognize()
    // finds the data start), and a check found from the old start no longer lines up, so it is dropped
    val start = dataStart(al)
    val sf = fields.firstOrNull { it.kind == FieldKind.Sync }
    val sync = if (sf != null) al.consensus.substring((start + sf.from).coerceIn(0, al.width), (start + sf.to).coerceIn(0, al.width)).filter { it != '?' } else al.sync?.bits ?: ""
    val base = sf?.from ?: 0
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        ToggleBox("SAVE AS PROTOCOL", asking, Palette.accent2, Modifier.fillMaxHeight(), dim = fields.isEmpty() || sync.length < 8) { if (fields.isNotEmpty() && sync.length >= 8) asking = !asking }
        Text(if (sync.length < 8) "mark a sync field of 8 bits or more: a protocol is recognized by its sync word" else if (fields.isEmpty()) "name some fields first (SUGGEST, or drag over the field bar)"
            else if (known != null) "this burst is \"$known\" already: saving under that name replaces it" else "",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.weight(1f))
    }
    if (asking) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        TxField(name, Palette.accent2, "PROTOCOL NAME", Modifier.weight(1f)) { name = it.take(40) }
        ToggleBox("SAVE", false, Palette.accent2) {
            val n = name.trim()
            if (n.isNotEmpty()) {
                Analyzer.saveProtocol(Protocol(n, sync, sel.auto.mod.label, sel.auto.coding.name, sel.auto.symUs,
                    fields.map { it.copy(from = it.from - base, to = it.to - base) }, if (base == 0) check else null))
                asking = false
            }
        }
    }
}

/** Bits to hex, four at a time, a short last nibble padded with zeros (as the web and Swift readouts show them). */
private fun hexOfBits(bits: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < bits.length) { sb.append(Integer.toHexString(bits.substring(i, min(i + 4, bits.length)).padEnd(4, '0').toInt(2)).uppercase(Locale.US)); i += 4 }
    return sb.toString()
}

/** One READS cell: the decoded text, its color, whether bold (the counter), its step from the frame above, and its check mark (0 none, 1 ✓, 2 ✗). */
private data class AnCell(val text: String, val color: Color, val bold: Boolean, val delta: String, val mark: Int)

/**
 * READS: every frame decoded field by field, so a counter's sequence reads straight down (with the step from the
 * frame before, flagging missed presses) and a checksum shows ✓ or ✗ per frame. Only the informative fields show
 * (ID, counter, CRC, data); nothing until SUGGEST or a hand-marked field gives something to read. Twin of the web
 * readsHtml and the Swift ReadsRows.
 */
@Composable
private fun ReadsRows(al: BitAlignment, rows: List<AnBurst>, start: Int, fields: List<Field>, check: CheckFound?) {
    val d = rememberDims()
    val show = fields.filter { it.kind == FieldKind.Id || it.kind == FieldKind.Counter || it.kind == FieldKind.Crc || it.kind == FieldKind.Crypto || it.kind == FieldKind.Data }
    if (show.isEmpty()) return
    val fs = fromStart(al, start)
    var steps = 0; var skips = 0; var anyCrc = false; var allOk = true
    val prev = HashMap<Int, Long>()
    val table = al.rows.map { r ->
        val bits = fs.getOrElse(r.index) { "" }
        show.mapIndexed { fi, f ->
            if (f.from < 0 || f.to > bits.length) AnCell("—", Palette.muted, false, "", 0)
            else {
                val seg = bits.substring(f.from, f.to)
                when (f.kind) {
                    FieldKind.Counter -> {
                        val v = (if (f.name.contains("LSB")) seg.reversed() else seg).toLong(2)
                        var delta = ""
                        val p = prev[fi]
                        if (p != null) { val diff = v - p; if (diff > 0) { steps++; if (diff > 1) skips += (diff - 1).toInt() }; if (diff != 0L) delta = (if (diff > 0) "+" else "") + diff }
                        prev[fi] = v
                        AnCell(v.toString(), kindColor(FieldKind.Counter), true, delta, 0)
                    }
                    FieldKind.Crc -> {
                        var mark = 0
                        if (check != null) {
                            val by = bytesOf(bits); val wb = check.spec.width shr 3
                            if (check.at + wb <= by.size) {
                                val stored = if (wb == 1) by[check.at] else if (check.little) by[check.at] or (by[check.at + 1] shl 8) else (by[check.at] shl 8) or by[check.at + 1]
                                val ok = checkOf(check.spec, by, check.from, check.to) == stored
                                anyCrc = true; if (!ok) allOk = false
                                mark = if (ok) 1 else 2
                            }
                        }
                        AnCell(hexOfBits(seg), Palette.ink, false, "", mark)
                    }
                    else -> AnCell(hexOfBits(seg), Palette.ink, false, "", 0)
                }
            }
        }
    }
    val notes = buildList {
        if (steps > 0) add("counter steps ${steps}×" + if (skips > 0) ", $skips skipped (missed presses)" else ", no skips")
        if (anyCrc) add(if (allOk) "checksum holds on every frame" else "checksum fails on a frame")
    }
    Text("READS · EACH FRAME DECODED" + if (notes.isNotEmpty()) " · ${notes.joinToString(" · ")}" else "",
        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
    val cellW = d.dp(62f)
    Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text("#", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.width(d.dp(28f)))
            for (f in show) Text(f.name, color = kindColor(f.kind), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), maxLines = 1, modifier = Modifier.width(cellW))
        }
        al.rows.forEachIndexed { ri, r ->
            Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                Text("${rows[r.index].b.id}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10.5f), modifier = Modifier.width(d.dp(28f)))
                for (cell in table[ri]) {
                    Row(Modifier.width(cellW), verticalAlignment = Alignment.CenterVertically) {
                        Text(cell.text, color = cell.color, fontFamily = Mono, fontWeight = if (cell.bold) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(10.5f))
                        if (cell.delta.isNotEmpty()) Text(cell.delta, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.padding(start = d.dp(3f)))
                        if (cell.mark == 1) Text(" ✓", color = Palette.ok, fontFamily = Mono, fontSize = d.sp(10.5f))
                        if (cell.mark == 2) Text(" ✗", color = Palette.danger, fontFamily = Mono, fontSize = d.sp(10.5f))
                    }
                }
            }
        }
    }
}

@Composable
private fun AlignedRows(al: BitAlignment, rows: List<AnBurst>, selId: Int, c: Color, fields: List<Field>, check: CheckFound?, extra: @Composable () -> Unit = {}, onFields: (List<Field>) -> Unit) {
    val d = rememberDims()
    val pre = al.preamble; val sync = al.sync
    val start = dataStart(al)
    Text("${rows.size} frames · " + (if (pre != null) "preamble ${pre.second - pre.first} bits · " else "") + (if (sync != null) "sync ${sync.hex} · " else "") +
        "${al.fixedBits} fixed · ${al.changingBits} changing", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
    // the check, and whether it holds on every row
    if (check != null) {
        val holds = remember(al, check) { fromStart(al, start).all { r -> val p = Protocol("", "", "", "", 0.0, emptyList(), check); checkHolds(p, r, 0) == true } }
        Text("${check.name} over bytes ${check.from}–${check.to - 1} ${if (holds) "✓" else "✗"}", color = if (holds) Palette.ok else Palette.danger,
            fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
    }
    extra()
    // the segment bar: fixed and changing stretches, with their lengths where there is room
    val total = max(1, al.segments.sumOf { it.to - it.from })
    if (al.segments.isNotEmpty()) Row(Modifier.fillMaxWidth().height(d.dp(18f)).clip(RoundedCornerShape(4.dp)), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        for (s in al.segments) {
            val w = s.to - s.from
            Box(Modifier.weight(w.toFloat()).fillMaxHeight().background(if (s.fixed) Palette.line else c.copy(alpha = 0.7f)), contentAlignment = Alignment.Center) {
                if (w > total / 12) Text("$w", color = if (s.fixed) Palette.ink else inkOn(c), fontFamily = Mono, fontSize = d.sp(8.5f))
            }
        }
    }
    // the consensus a byte at a time from the data start: hex where all eight bits are fixed, dots where any change
    val bytes = buildAnnotatedString {
        var col = start
        while (col + 8 <= al.width) {
            var fixed = true; for (k in 0 until 8) if (al.state[col + k] != 1) fixed = false
            if (fixed) withStyle(SpanStyle(color = Palette.ink)) { append(Integer.toHexString(al.consensus.substring(col, col + 8).toInt(2)).uppercase(Locale.US).padStart(2, '0')) }
            else withStyle(SpanStyle(color = c)) { append("··") }
            append(' ')
            col += 8
        }
    }
    Text("BYTES FROM THE ${if (sync != null) "SYNC WORD" else if (pre != null) "END OF THE PREAMBLE" else "FIRST SHARED BIT"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
    SelectionContainer { Text(bytes, fontFamily = Mono, fontSize = d.sp(10.5f)) }
    ReadsRows(al, rows, start, fields, check)
    // the field being made: a column range dragged out on the bar, or a field tapped
    var selCols by remember(al) { mutableStateOf<Pair<Int, Int>?>(null) }
    var editing by remember(al) { mutableStateOf(-1) }
    var fName by remember { mutableStateOf("") }
    var fKind by remember { mutableStateOf(FieldKind.Data) }
    // the rows, scrolled sideways together under the field bar and a ruler: P over the preamble, S over the sync, a tick every byte
    val ruler = buildString {
        for (col in 0 until al.width) append(
            if (pre != null && col >= pre.first && col < pre.second) 'P' else if (sync != null && col >= sync.from && col < sync.to) 'S'
            else if (col >= start && (col - start) % 8 == 0) '|' else ' ')
    }
    val bitSize = d.sp(10f)
    val measurer = rememberTextMeasurer()
    val bitStyle = TextStyle(fontFamily = Mono, fontSize = bitSize)
    val charW = remember(measurer, bitSize) { measurer.measure("0".repeat(64), bitStyle).size.width / 64f }
    val density = LocalDensity.current
    val barW = with(density) { (charW * max(1, al.width)).toDp() }
    val fieldsNow by rememberUpdatedState(fields)
    Row(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            Box(Modifier.height(d.dp(18f)))
            Text(" ", fontFamily = Mono, fontSize = bitSize)
            for (r in al.rows) {
                val x = rows[r.index]
                val me = x.b.id == selId
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                    Text("${x.b.id}", color = if (me) c else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = bitSize, modifier = Modifier.width(d.dp(30f)))
                    Text(if (me) "  " else "IN", color = Palette.ok, fontFamily = Mono, fontSize = bitSize,
                        modifier = Modifier.width(d.dp(20f)).then(if (me) Modifier else Modifier.clickable { leftOut[x.b.id] = true }))
                }
            }
        }
        Column(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            // the field bar: drag across it (or the ruler) to select columns, tap a field to rename, retype or delete it
            val sc = selCols
            val tm = rememberTextMeasurer()
            val small = TextStyle(fontFamily = Mono, fontSize = 8.sp, color = Color.White)
            Column(Modifier.pointerInput(al, charW) {
                fun colAt(px: Float) = (px / charW).toInt().coerceIn(0, max(0, al.width - 1))
                var from = -1
                detectHorizontalDragGestures(onDragStart = { p -> from = colAt(p.x); selCols = from to from + 1; editing = -1 }) { ch, _ ->
                    val to = colAt(ch.position.x)
                    selCols = min(from, to) to max(from, to) + 1
                    ch.consume()
                }
            }.pointerInput(al, charW) {
                detectTapGestures { p ->
                    val col = (p.x / charW).toInt() - start
                    val i = fieldsNow.indexOfFirst { col >= it.from && col < it.to }
                    if (i >= 0) { editing = i; selCols = null; fName = fieldsNow[i].name; fKind = fieldsNow[i].kind } else { editing = -1; selCols = null }
                }
            }) {
                Canvas(Modifier.width(barW).height(d.dp(18f))) {
                    val h = size.height
                    fields.forEachIndexed { i, f ->
                        val x0 = (start + f.from) * charW; val x1 = (start + f.to) * charW
                        val col = kindColor(f.kind)
                        drawRect(col.copy(alpha = if (i == editing) 1f else 0.75f), Offset(x0, 0f), Size(max(1f, x1 - x0 - 1f), h))
                        val t = tm.measure(f.name, small)
                        if (t.size.width + 4 < x1 - x0) drawText(t, topLeft = Offset(x0 + 2f, (h - t.size.height) / 2))
                    }
                    if (sc != null) {
                        drawRect(Color.White.copy(alpha = 0.25f), Offset(sc.first * charW, 0f), Size((sc.second - sc.first) * charW, h))
                        drawRect(Color.White, Offset(sc.first * charW, 0f), Size((sc.second - sc.first) * charW, h), style = Stroke(1.5f))
                    }
                }
                Text(ruler, color = Palette.accent2, fontFamily = Mono, fontSize = bitSize)
            }
            for (r in al.rows) {
                val line = buildAnnotatedString {
                    append(" ".repeat(r.shift))
                    for (j in r.bits.indices) {
                        val st = al.state[r.shift + j]
                        val col = r.shift + j
                        val inSel = sc != null && col >= sc.first && col < sc.second
                        withStyle(SpanStyle(color = when (st) { 1 -> Palette.ink; 0 -> c; else -> Palette.muted.copy(alpha = 0.5f) }, fontWeight = if (st == 0) FontWeight.Bold else FontWeight.Normal,
                            background = if (inSel) Color.White.copy(alpha = 0.18f) else Color.Unspecified)) { append(r.bits[j]) }
                    }
                }
                Text(line, fontFamily = Mono, fontSize = bitSize)
            }
        }
    }
    // naming the selection, or the field tapped
    val sc = selCols
    if (sc != null || editing >= 0) {
        val range = if (editing >= 0) fields.getOrNull(editing)?.let { "bits ${it.from}..${it.to} from the data start (${it.to - it.from})" }
            else sc?.let { "bits ${it.first - start}..${it.second - start} from the data start (${it.second - it.first})" }
        Column(Modifier.fillMaxWidth().panel(kindColor(fKind).copy(alpha = 0.7f)).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
            Text((if (editing >= 0) "FIELD · " else "NEW FIELD · ") + (range ?: ""), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
            TxField(fName, kindColor(fKind), "NAME") { fName = it.take(32) }
            SegBar(FIELD_KINDS.map { KIND_LABEL.getValue(it) }, FIELD_KINDS.indexOf(fKind), kindColor(fKind), tints = FIELD_KINDS.map { kindColor(it) }) { fKind = FIELD_KINDS[it] }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                ToggleBox(if (editing >= 0) "SAVE FIELD" else "ADD FIELD", false, c, Modifier.fillMaxHeight()) {
                    val n = fName.trim().ifEmpty { fKind.key }
                    if (editing >= 0) onFields(fields.mapIndexed { i, f -> if (i == editing) f.copy(name = n, kind = fKind) else f })
                    else if (sc != null) onFields((fields.filter { it.to <= sc.first - start || it.from >= sc.second - start } + Field(n, fKind, sc.first - start, sc.second - start)).sortedBy { it.from })
                    selCols = null; editing = -1; fName = ""
                }
                if (editing >= 0) ToggleBox("DELETE", false, Palette.danger, Modifier.fillMaxHeight()) { onFields(fields.filterIndexed { i, _ -> i != editing }); editing = -1 }
                ToggleBox("CANCEL", false, c, Modifier.fillMaxHeight()) { selCols = null; editing = -1 }
            }
        }
    }
    if (fields.isNotEmpty()) {
        // the fields and the selected burst's values for them
        val me = al.rows.firstOrNull { rows[it.index].b.id == selId }
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            for (f in fields) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Text(f.name, color = kindColor(f.kind), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.width(d.dp(130f)))
                Text("${f.kind.key} · ${f.from}..${f.to}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.width(d.dp(110f)))
                if (me != null) Text(fieldValue(me.bits, start - me.shift, f), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            }
        }
    }
    Text("fixed in plain · changing in color · dim where one frame only · tap IN to leave a frame out · drag the field bar to name columns",
        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
}


// ---- whitening, the generator and the further exports --------------------------------------------------------------

private fun whitenLabel(w: Whitening?): String = when (w) { null -> "OFF"; Whitening.PN9 -> "PN9"; Whitening.CCITT7 -> "CCITT 7" }

/** What dewhitening finds on one frame when the raw bits hold no check: a 16-bit CRC only (see singleFrameCrc16). */
private class WhitenFound(val kind: Whitening, val name: String, val from: Int)
private fun whitenOf(o: Overrides, a: Analysis): WhitenFound? {
    val bits = bestFrame(a.frames)
    if (o.whiten != null || bits.length < 48) return null
    val specs = checkSpecs()
    // each place the whitening may start (see whitenStarts), each kind; only when the raw bits hold no check there
    for (from in whitenStarts(bits)) {
        if (singleFrameCrc16(bytesOf(bits.substring(from)), specs) != null) continue
        for (kind in WHITENINGS) { val c = singleFrameCrc16(bytesOf(dewhiten(bits, kind, from).substring(from)), specs); if (c != null) return WhitenFound(kind, c.name, from) }
    }
    return null
}

/** WHITEN: off, PN9 or CCITT 7, from which bit (or AUTO: after the training run and the sync), and what trying them found. */
@Composable
private fun WhitenRows(x: AnBurst, a: Analysis, o: Overrides, edited: String?, c: Color, setOver: ((Overrides) -> Overrides) -> Unit) {
    val d = rememberDims()
    CtlRow("WHITEN") {
        val opts = listOf<Whitening?>(null) + WHITENINGS
        SegBar(opts.map { whitenLabel(it) }, opts.indexOf(o.whiten), c, Modifier.weight(1f)) { i -> setOver { it.copy(whiten = opts[i]) } }
    }
    CtlRow("") {
        val on = o.whiten != null
        fun step(k: Int) { if (!on) return; val cur = o.whitenFrom ?: whitenStart(edited ?: bestFrame(a.frames)); setOver { it.copy(whitenFrom = max(0, cur + k)) } }
        ToggleBox("−", false, c, Modifier.fillMaxHeight(), dim = !on) { step(-1) }
        Text(if (o.whitenFrom != null) "from bit ${o.whitenFrom}" else "after the sync", color = if (on) Palette.ink else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold,
            fontSize = d.sp(11f), modifier = Modifier.weight(1f))
        ToggleBox("+", false, c, Modifier.fillMaxHeight(), dim = !on) { step(1) }
        ToggleBox("AUTO", o.whitenFrom == null, c, Modifier.fillMaxHeight(), dim = !on) { if (on) setOver { it.copy(whitenFrom = null) } }
    }
    val wf = remember(x.b.id, o, a) { whitenOf(o, a) }
    if (wf != null) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Text("${whitenLabel(wf.kind)} WHITENING · once dewhitened, ${wf.name} holds", color = Palette.ok, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
        ToggleBox("APPLY", false, c, Modifier.fillMaxHeight()) { setOver { it.copy(whiten = wf.kind, whitenFrom = wf.from) } }
    }
}

/** The timings the generator sends with, from the burst's own reading. */
private fun genTiming(x: AnBurst, a: Analysis): GenTiming {
    val t = timingOf(a, x.b.rate, x.b.env)
    return GenTiming(a.symUs, t.markShort, t.markLong, (t.markShort + t.spaceLong + t.markLong + t.spaceShort) / 2, t.spaceShort, t.spaceLong, max(1, wholeFrames(a.frames)), if (t.frameGap != 0.0) t.frameGap else 10_000.0, gapExact = t.frameGap > 0)
}

/** The generator's frame put back the way it was on the air: whitened again, inverted again. */
private fun genAir(bits0: String, a: Analysis, o: Overrides): String {
    var bits = bits0
    val whiten = o.whiten
    if (whiten != null) bits = dewhiten(bits, whiten, o.whitenFrom ?: whitenStart(bits))
    if (a.invert) bits = bits.map { if (it == '0') '1' else if (it == '1') '0' else it }.joinToString("")
    return bits
}

private fun isKeyed(m: Mod) = m == Mod.OOK || m == Mod.ASK || m == Mod.FSK

/** The generator's frame as pulses, line coded with the burst's own coding and timing. */
private fun genPulses(x: AnBurst, a: Analysis, o: Overrides, bits: String): List<Int> = encodeBurst(genAir(bits, a, o), a.coding, genTiming(x, a))

/** The generator's frame as I/Q at 1 Msps: keyed codes through their pulses, 4FSK and phase keying directly (synthIq). */
private fun genIq(x: AnBurst, a: Analysis, o: Overrides, bits: String): ByteArray {
    if (isKeyed(a.mod)) return synthesize(genPulses(x, a, o, bits), a.mod == Mod.FSK)
    val t = genTiming(x, a)
    // 4FSK: the symbol carries two bits, and the reading's symbol is its length
    return synthIq(genAir(bits, a, o), a.mod, a.symUs, t.repeats, t.gapUs, a.levels4?.let { lv -> DoubleArray(lv.size) { lv[it] / FM_SCALE * x.b.rate / (2 * PI) } }, t.gapExact)
}

/** Under the generator when FIX CHECK has no check to write. */
private const val FIX_CHECK_NEEDS = "FIX CHECK needs a saved protocol with its check, mark the check in COMPARE and save the protocol"

/** GENERATOR · EDIT AND SEND: the frame (by field, or as hex), sent as a .sub, as I/Q, or to Transmit. */
@Composable
private fun GeneratorPanel(x: AnBurst, a: Analysis, m: BurstMeta, protocols: List<Protocol>, c: Color, save: (String, ByteArray) -> Unit, onTx: (Analysis, List<Int>?) -> Unit) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val b = x.b
    val o = Analyzer.over.collectAsState().value[b.id] ?: Overrides()
    if (a.frames.isEmpty()) { Text("no frames to edit, read the burst to bits first", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f)); return }
    val keyed = isKeyed(a.mod)
    val bits = m.edited ?: bestFrame(a.frames)
    val t = remember(a, b.id) { genTiming(x, a) }
    val hit = remember(x, protocols) { Analyzer.recognized(x, protocols) }
    val p = hit?.protocol
    val chk = if (p?.check != null) checkHolds(p, bits, hit.start) else null
    fun edit(next: String) = Analyzer.setMeta(b.id) { it.copy(edited = next) }
    // the spacing shown is the spacing sent (see genGapUs)
    val gap = if (keyed) genGapUs(t) else genGapIqUs(a.symUs, t.gapUs, t.gapExact)
    Text("SENT AS ${a.mod.label} · ${CODING_LABEL.getValue(a.coding)} · ${fmt("%.1f", a.symUs)} µs · ${t.repeats} time${if (t.repeats == 1) "" else "s"}" +
        (if (t.repeats > 1) fmt(", %.1f ms apart", gap / 1000) else "") + (if (m.edited != null) " · EDITED" else "") + when (chk) { null -> ""; true -> " · CHECK ✓"; false -> " · CHECK ✗" },
        color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
    if (p != null) for (f in p.fields.filter { it.kind != FieldKind.Preamble }) {
        var text by remember(b.id, f.name, m.edited == null) { mutableStateOf(fieldValue(bits, hit.start, f).split(' ')[0]) }
        var bad by remember(b.id, f.name) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            TxField(text, if (bad) Palette.danger else c, f.name.uppercase(Locale.US).take(10), Modifier.weight(1f)) { v ->
                text = v
                val next = setField(m.edited ?: bestFrame(a.frames), hit.start + f.from, hit.start + f.to, v)
                bad = next == null
                if (next != null) edit(next)
            }
            Text("${f.to - f.from} bit${if (f.to - f.from == 1) "" else "s"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
    }
    var hex by remember(b.id, m.edited == null) { mutableStateOf(bitsToHex(bits)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        TxField(hex, c, "FRAME", Modifier.weight(1f), kb = Kb.HEX, lines = 2) { v ->
            hex = v
            val orig = bestFrame(a.frames).let { if (m.edited != null) m.edited else it }
            val digits = v.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
            val sb = StringBuilder(); for (ch in digits) sb.append(Integer.toBinaryString(Character.digit(ch, 16)).padStart(4, '0'))
            // the hex shows whole digits: the frame keeps its own length (its last digit padded)
            val all = sb.toString()
            val keep = max(orig.length, min(all.length, orig.length + 4 * (digits.length - (orig.length + 3) / 4)))
            val next = all.take(keep)
            if (next.length >= 8) edit(next)
        }
        Text("${bits.length} bits, as hex", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
    }
    val txKind by com.rocketgod.mayhem.core.Radio.kind.collectAsState()
    val txShown = !com.rocketgod.mayhem.core.AppVisibility.hidden(com.rocketgod.mayhem.core.MayhemApp.TRANSMIT, txKind)
    WrapRow(gap = d.dp(6f)) {
        Box(Modifier.width(d.dp(74f)), contentAlignment = Alignment.CenterStart) { RowLabel("SEND") }
        ToggleBox("FIX CHECK", false, c, Modifier.fillMaxHeight(), dim = p?.check == null) {
            val ck = p?.check
            if (ck == null) { Toast.makeText(ctx, FIX_CHECK_NEEDS, Toast.LENGTH_LONG).show(); return@ToggleBox }
            val bytes = bytesOf(bits.substring(min(bits.length, hit.start)))
            if (ck.at + (ck.spec.width shr 3) <= bytes.size) {
                val v = checkOf(ck.spec, bytes, ck.from, ck.to)
                val w = ck.spec.width
                val value = if (w == 16 && ck.little) ((v and 0xff) shl 8) or (v shr 8) else v
                setField(bits, hit.start + ck.at * 8, hit.start + ck.at * 8 + w, Integer.toBinaryString(value).padStart(w, '0'))?.let { edit(it) }
            }
        }
        ToggleBox("RESET", false, c, Modifier.fillMaxHeight(), dim = m.edited == null) { Analyzer.setMeta(b.id) { it.copy(edited = null) } }
        if (keyed) ToggleBox(".SUB", false, c, Modifier.fillMaxHeight()) {
            save(Analyzer.nameFor(x, "sub").replace(".sub", "_gen.sub"),
                toSub(genPulses(x, a, o, bits), if (x.center != 0L) Analyzer.freqOf(x) else 433_920_000.0, a.mod == Mod.FSK, a.shiftHz).toByteArray(Charsets.UTF_8))
        }
        ToggleBox(".CS8", false, c, Modifier.fillMaxHeight()) { save(exportName(Analyzer.freqOf(x), 1e6, b.id, "cs8").replace(".cs8", "_gen.cs8"), toCs8(genIq(x, a, o, bits))) }
        if (keyed && txShown) ToggleBox("SEND TO TX", false, Palette.danger, Modifier.fillMaxHeight()) { onTx(a, genPulses(x, a, o, bits)) }
    }
    if (p?.check == null) Text(FIX_CHECK_NEEDS, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
    if (!keyed) Text("${a.mod.label} goes out as I/Q only, a Flipper .sub and Transmit's replay key a carrier on and off or between two tones",
        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
}

/** The further export formats, as the web's select lists them. */
private val MORE_EXPORTS = listOf("cs16" to ".CS16", "cu16" to ".CU16", "cf32" to ".CF32", "cf64" to ".CF64", "wav" to "WAV I/Q", "sigmf" to "SIGMF", "am" to "AUDIO AM", "fm" to "AUDIO FM")

/** A burst in one of the further formats: raw layouts, WAV I/Q, SigMF, or sound. */
private fun exportMore(x: AnBurst, a: Analysis, m: BurstMeta, kind: String, save: (String, ByteArray) -> Unit) {
    val b = x.b
    val hz = Analyzer.freqOf(x); val f = i8ToF(b.iq)
    when (kind) {
        "wav" -> save(exportName(hz, b.rate, b.id, "wav"), toWav(f, b.rate, 2, 16, if (x.center != 0L) hz else 0.0))
        "am", "fm" -> save(exportName(hz, b.rate, b.id, "wav").replace(".wav", "_$kind.wav"), toWav(demodToAudio(f, b.rate, if (kind == "am") AudioMode.AM else AudioMode.FM), AUDIO_RATE, 1, 16))
        "sigmf" -> {
            val base = exportName(hz, b.rate, b.id, "sigmf").removeSuffix(".sigmf")
            val bw = max(20_000.0, a.shiftHz * 1.6)
            val label = "${if (a.gauss) "GFSK" else a.mod.label} ${a.coding} ${fmt("%.1f", a.symUs)} us${if (x.best.isNotEmpty()) " ${bitsToHex(x.best)}" else ""}${if (m.name.isNotEmpty()) " (${m.name})" else ""}"
            val ann = Annotation(a.from.toLong(), max(1, a.to - a.from).toLong(), label, if (x.center != 0L) hz - bw / 2 else null, if (x.center != 0L) hz + bw / 2 else null)
            val meta = sigmfMeta(IqFormat.CS8, b.rate, if (x.center != 0L) hz else 0.0, m.note.ifEmpty { m.name }.ifEmpty { "Analyzer burst" }, listOf(ann))
            save("$base.sigmf", tarOf(listOf("$base/$base.sigmf-meta" to meta.toByteArray(Charsets.UTF_8), "$base/$base.sigmf-data" to toCs8(b.iq))))
        }
        else -> { val fm = IqFormat.of(kind) ?: return; save(exportName(hz, b.rate, b.id, fm.ext), encodeF(f, fm)) }
    }
}

// ---- the frames table and DIFF ---------------------------------------------------------------------------------------

/** Every frame of every kept burst, as the frames table holds them (each burst read with its own settings). */
private fun tableRows(bursts: List<AnBurst>, protocols: List<Protocol>, overs: Map<Int, Overrides>): List<RowIn> = bursts.map { x ->
    val b = x.b
    val a = overs[b.id]?.let { analyze(b.env, b.fm, b.n, b.rate, it, b.iq) } ?: x.auto
    val frames = a.frames.map { it.bits }
    val p = Analyzer.recognized(x, protocols)?.protocol
    val hits = if (p != null) frames.map { recognize(listOf(p), it, a.mod.label, a.coding.name) } else emptyList()
    RowIn(b.id, b.wall, b.t, b.src, Analyzer.freqOf(x), if (a.gauss) "GFSK" else a.mod.label, a.coding.name, a.symUs, a.baud, frames,
        a.frames.map { it.start / b.rate }, b.n / b.rate, p?.name,
        if (p != null) frames.mapIndexed { i, bits -> val h = hits[i]; if (h != null) p.fields.associate { it.name to fieldValue(bits, h.start, it) } else emptyMap() } else null,
        if (p != null) frames.mapIndexed { i, bits -> hits[i]?.let { checkHolds(p, bits, it.start) } } else null)
}

/** The frames table's row under the buttons: what it holds, and SAVE .CSV / .JSON. */
@Composable
private fun FramesTableRow(bursts: List<AnBurst>, protocols: List<Protocol>, accent: Color, save: (String, ByteArray) -> Unit) {
    val d = rememberDims()
    val frames = bursts.sumOf { it.auto.frames.size }
    Row(Modifier.fillMaxWidth().panel(accent.copy(alpha = 0.5f)).padding(d.dp(8f)).height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Column(Modifier.weight(1f)) {
            RowLabel("FRAMES TABLE")
            Text("$frames frame${if (frames == 1) "" else "s"} of ${bursts.size} burst${if (bursts.size == 1) "" else "s"} · time, frequency, modulation, coding, symbol, bits, hex, fields, check",
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
        fun base() = "analyzer_frames_" + java.text.SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(java.util.Date())
        ToggleBox("SAVE .CSV", false, accent, Modifier.fillMaxHeight(), dim = frames == 0) {
            if (frames > 0) save("${base()}.csv", rowsCsv(frameRows(tableRows(bursts, protocols, Analyzer.over.value))).toByteArray(Charsets.UTF_8))
        }
        ToggleBox("SAVE .JSON", false, accent, Modifier.fillMaxHeight(), dim = frames == 0) {
            if (frames > 0) save("${base()}.json", rowsJson(frameRows(tableRows(bursts, protocols, Analyzer.over.value))).toByteArray(Charsets.UTF_8))
        }
    }
}

/** A session read for DIFF: its name, protocols and bursts as DIFF compares them. */
private class DiffSession(val name: String, val protocols: List<Protocol>, val bursts: List<SessionBurst>)

private fun readDiffSession(name: String, bytes: ByteArray): DiffSession? {
    val s = decodeBundle(bytes) ?: return null
    val ps = s.meta.optJSONArray("protocols")
    val protos = if (ps == null) emptyList() else (0 until ps.length()).mapNotNull { k -> ps.optJSONObject(k)?.let { runCatching { Protocol.fromJson(it) }.getOrNull() } }
    val list = s.meta.optJSONArray("bursts")
    val bursts = ArrayList<SessionBurst>()
    if (list != null) for (k in 0 until list.length()) {
        val o = list.optJSONObject(k) ?: continue
        val arr = s.arrays.getOrNull(k) ?: continue
        val n = arr.env.size
        val a = analyze(arr.env, arr.fm, n, o.optDouble("rate", 250_000.0), Overrides(), arr.iq)
        bursts.add(SessionBurst(o.optInt("id"), o.optString("name", ""), a.mod.label, a.coding.name, a.symUs, bestFrame(a.frames), o.optLong("center", 0L) + o.optDouble("hz", 0.0)))
    }
    return DiffSession(name, protos, bursts)
}

/** DIFF: two protocols, or two sessions, side by side, what differs lit. */
@Composable
private fun DiffDialog(protocols: List<Protocol>, bursts: List<AnBurst>, accent: Color, onClose: () -> Unit) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val meta by Analyzer.meta.collectAsState()
    var mode by remember { mutableStateOf(0) }
    var pa by remember { mutableStateOf(0) }
    var pb by remember { mutableStateOf(min(1, max(0, protocols.size - 1))) }
    var other by remember { mutableStateOf<Pair<DiffSession, DiffSession>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val here = DiffSession("this session", protocols, bursts.map { x -> SessionBurst(x.b.id, meta[x.b.id]?.name ?: "", x.auto.mod.label, x.auto.coding.name, x.auto.symUs, x.best, Analyzer.freqOf(x)) })
        kotlin.concurrent.thread(isDaemon = true, name = "analyzer-diff") {
            val got = uris.take(2).mapNotNull { u -> runCatching { ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } }.getOrNull()?.let { readDiffSession(displayNameOf(ctx, u), it) } }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (got.isEmpty()) Toast.makeText(ctx, "NOT A SESSION FILE", Toast.LENGTH_LONG).show()
                else other = if (got.size == 2) got[0] to got[1] else here to got[0]
            }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        val shape = RoundedCornerShape(d.dp(14f))
        Column(Modifier.fillMaxSize().padding(d.dp(4f)).clip(shape).background(Palette.paper).border(1.5.dp, accent.copy(alpha = 0.8f), shape).padding(d.dp(10f)),
            verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Column(Modifier.weight(1f)) {
                    Text("DIFF", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
                    Text("differences lit", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                }
                ToggleBox("✕", false, accent, Modifier.fillMaxHeight()) { onClose() }
            }
            SegBar(listOf("PROTOCOLS", "SESSIONS"), mode, accent) { mode = it }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                val lit = Palette.accent2
                @Composable fun cells(k: String, a: String, b: String, same: Boolean, w0: Float = 0.8f) {
                    Row(Modifier.fillMaxWidth().background(if (same) Color.Transparent else lit.copy(alpha = 0.14f)).padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                        Text(k, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.weight(w0))
                        Text(a, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
                        Text(b, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
                    }
                }
                if (mode == 0) {
                    if (protocols.size < 2) Text("save two protocols in COMPARE to set them side by side", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                    else {
                        val ia = pa.coerceIn(0, protocols.size - 1); val ib = pb.coerceIn(0, protocols.size - 1)
                        CtlRow("A") { PickBox(protocols[ia].name, accent, protocols.map { it.name }, Modifier.fillMaxHeight()) { pa = it } }
                        CtlRow("B") { PickBox(protocols[ib].name, accent, protocols.map { it.name }, Modifier.fillMaxHeight()) { pb = it } }
                        cells("", "A", "B", true)
                        for (r in diffProtocols(protocols[ia], protocols[ib])) cells(r.key, r.a, r.b, r.same)
                    }
                } else {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                        ToggleBox("PICK SESSION FILES", false, accent, Modifier.fillMaxHeight()) { runCatching { picker.launch(arrayOf("*/*")) } }
                        Text("one file, compared with this session · two, with each other", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.weight(1f))
                    }
                    other?.let { (sa, sb) ->
                        Text("${sa.name} ↔ ${sb.name}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
                        val na = sa.protocols.map { it.name }.toSet(); val nb = sb.protocols.map { it.name }.toSet()
                        val names = (na + nb).toList()
                        cells("PROTOCOL", "A", "B", true)
                        if (names.isEmpty()) Text("no protocols", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                        for (n in names) cells(n, if (n in na) "✓" else "-", if (n in nb) "✓" else "-", n in na && n in nb)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                            Text("A", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
                            Text("B", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
                        }
                        for (p in pairBursts(sa.bursts, sb.bursts)) {
                            val pa = p.a; val pb = p.b
                            val hd = if (pa != null && pb != null) hexDiff(pa.bits, pb.bits) else null
                            @Composable fun side(x: SessionBurst?, marks: List<Int>, mod: Modifier) {
                                Column(mod) {
                                    if (x == null) { Text("-", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f)); return@Column }
                                    Text("#${x.id}${if (x.name.isNotEmpty()) " ${x.name}" else ""}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
                                    Text("${x.mod} · ${x.coding} · ${fmt("%.0f", x.symUs)} µs", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                                    val set = marks.toSet(); val h = bitsToHex(x.bits)
                                    Text(buildAnnotatedString { h.forEachIndexed { i, ch -> if (i in set) withStyle(SpanStyle(color = lit, fontWeight = FontWeight.Bold)) { append(ch) } else append(ch) } },
                                        color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
                                }
                            }
                            Row(Modifier.fillMaxWidth().background(if (p.same) Color.Transparent else lit.copy(alpha = 0.10f)).padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                                side(p.a, hd?.a ?: emptyList(), Modifier.weight(1f))
                                side(p.b, hd?.b ?: emptyList(), Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The checksum solver's answer: every model that holds on all the frames, a CRC usable as the compare's check. */
@Composable
private fun SolverBlock(solved: List<Solved>, rows: Int, c: Color, note: String?, onUse: (Solved) -> Unit) {
    val d = rememberDims()
    Column(Modifier.fillMaxWidth().panel(Palette.accent2.copy(alpha = 0.6f)).padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        Text(solverLine(solved, rows, note),
            color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp)
        for (m in solved) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Text(m.name + (if (m.kind == "crc") " over bytes ${m.from}–${m.to - 1}" else "") + (if (m.width == 16) (if (m.little) ", low byte first" else ", high byte first") else ""),
                color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
            if (m.kind == "crc") ToggleBox("USE", false, c, Modifier.fillMaxHeight()) { onUse(m) }
        }
    }
}
