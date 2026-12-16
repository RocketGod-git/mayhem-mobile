package com.rocketgod.mayhem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.Tx
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.duplex.DOP_ROWS
import com.rocketgod.mayhem.core.duplex.DUPLEX_BANDS
import com.rocketgod.mayhem.core.duplex.DUPLEX_LEVELS
import com.rocketgod.mayhem.core.duplex.DUPLEX_MODES
import com.rocketgod.mayhem.core.duplex.DUPLEX_POINTS
import com.rocketgod.mayhem.core.duplex.DopplerRadar
import com.rocketgod.mayhem.core.duplex.DuplexApps
import com.rocketgod.mayhem.core.duplex.DuplexCtl
import com.rocketgod.mayhem.core.duplex.DuplexMode
import com.rocketgod.mayhem.core.duplex.AntennaMatch
import com.rocketgod.mayhem.core.duplex.DxValue
import com.rocketgod.mayhem.core.duplex.Passband
import com.rocketgod.mayhem.core.duplex.antennaMatch
import com.rocketgod.mayhem.core.duplex.passband
import com.rocketgod.mayhem.core.duplex.MOVING_DB
import com.rocketgod.mayhem.core.duplex.RADAR_BANDS
import com.rocketgod.mayhem.core.duplex.dxMhz
import com.rocketgod.mayhem.core.duplex.swrFromRl
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/*
 * The Duplex and Radar screens (the engines and their live loops are core/duplex): the readout and a waterfall, then
 * the app's own status lines, its plots and its controls, laid out as Live Eye's screen is. Radar keeps the receiver
 * waterfall. Duplex puts its plot full size in the waterfall's place (the radio hops to every sweep step), and the dial
 * follows the frequency being measured. Duplex: the plot (the newest reading at every frequency, the last whole sweep
 * faint where the new one has not reached yet, a thin progress bar over it, a headline with what the mode is for, a
 * readout where it is touched). Radar: the orb and the micro-Doppler waterfall, with TOWARD, AWAY or STILL in fixed slots. Twin of web/src/duplex-ui.ts.
 */

/** The plot's margins, dp: the dB (or SWR) scale on the left, the MHz scale under it. */
private const val PAD_L = 48f
private const val PAD_R = 10f

@Composable
fun DuplexScreen(accent: Color) = DuplexFrame(DuplexApps.duplex, accent)

@Composable
fun RadarScreen(accent: Color) = DuplexFrame(DuplexApps.radar, accent)

@Composable
private fun DuplexFrame(ctl: DuplexCtl, accent: Color) {
    val d = rememberDims()
    val spec by SdrEngine.spectrum.collectAsState()
    val lo by SdrEngine.freqHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val kind by Radio.kind.collectAsState()
    val active by SdrEngine.active.collectAsState()
    val needsPrompt by Tx.needsPrompt.collectAsState()
    val tick by ctl.tick.collectAsState()
    // running on entry, once the transmit question is answered, and once a radio connects and streams
    LaunchedEffect(kind, active, needsPrompt) { ctl.resume() }
    // the transmit question first, where there is a radio to send with; turning it down leaves for Home
    if (needsPrompt && kind == Radio.Kind.PLUTO) SafetyPromptDialog(accent) { Tx.acknowledgeSafety() }
    tick.let { }
    val face: @Composable () -> Unit = {
        FreqCard(accent, tag = if (ctl.radarApp) "RADAR" else "ANTENNA", title = if (ctl.radarApp) "MOTION · MICRO-DOPPLER" else "SWR · FILTERS · CABLES",
            // while Duplex sweeps, the dial shows the frequency being measured right now
            freq = if (!ctl.radarApp && ctl.stepHz != 0L) ctl.stepHz else lo, meter = level / 40f, left = "SIGNAL +%.0f dB".format(Locale.US, level), right = "", onTune = null,
            lamp = {
                when {
                    ctl.radarApp && ctl.radar != null -> Lamp("ON", Palette.ok)
                    ctl.radarApp && ctl.starting -> Lamp("STARTING", Palette.accent2, blink = true)
                    !ctl.radarApp && ctl.running -> Lamp(if (ctl.live) "LIVE" else "ENDING", Palette.ok)
                    !ctl.radarApp && !ctl.live -> Lamp("PAUSED", Palette.muted)
                    else -> Lamp("OFF", Palette.muted)
                }
            })
    }
    // Radar: the waterfall at the app's rate, on its band; it does not tune (the radar owns both LOs).
    // Duplex: no receiver waterfall (the radio hops to every step of the sweep), the sweep plot takes its place.
    val visual: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) {
            if (ctl.radarApp) WaterfallView(spec, SdrEngine.SPEC_BINS, accent, Modifier.fillMaxSize(), rows = if (d.wide) 160 else 80, traceFrac = 0.26f,
                labels = centredLabels(lo, SdrEngine.currentRate()), inScroll = !d.wide)
            else DuplexPlot(ctl, accent, Modifier.fillMaxSize())
        }
    }
    val controls: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(top = d.dp(6f), bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            if (ctl.radarApp) RadarControls(ctl, accent) else DuplexControls(ctl, accent)
        }
    }
    if (d.wide) AdaptivePane(face = face, visual = visual) {
        ScrollColumn(Modifier.fillMaxSize()) { controls() }
    } else {
        // a phone: one scrolling column, as the web is at phone width: the readout, the waterfall (Duplex: the plot), then the app
        val screenH = LocalConfiguration.current.screenHeightDp
        val wfH = if (ctl.radarApp) (screenH * 0.22f).coerceIn(130f, 240f).dp else 320.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            face()
            visual(Modifier.fillMaxWidth().height(wfH))
            controls()
            Spacer(Modifier.height(d.dp(6f)))
        }
    }
}

/** A control row: its label, then the controls (the web's ctlrow). */
@Composable
private fun DxRow(label: String, content: @Composable RowScope.() -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        if (label.isNotEmpty()) Box(Modifier.width(d.dp(56f))) { RowLabel(label) }
        content()
    }
}

// ---- Duplex ----

@Composable
private fun DuplexControls(ctl: DuplexCtl, accent: Color) {
    val d = rememberDims()
    val tick by ctl.tick.collectAsState()
    tick.let { }
    // one short status line, and a note under it only when there is one
    Column(Modifier.fillMaxWidth().padding(top = d.dp(2f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        Text(ctl.head(), color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.2.sp)
        if (ctl.note.isNotEmpty()) Text(ctl.note, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f))
        if (ctl.skipNote.isNotEmpty()) Text(ctl.skipNote, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f))
    }
    DxRow("MODE") {
        SegBar(DUPLEX_MODES.map { it.word }, DUPLEX_MODES.indexOfFirst { it.mode == ctl.mode }, accent, Modifier.weight(1f)) { ctl.pickMode(DUPLEX_MODES[it].mode) }
    }
    Text(DUPLEX_MODES.firstOrNull { it.mode == ctl.mode }?.how ?: "", color = Palette.ink.copy(alpha = 0.85f), fontFamily = Mono, fontSize = d.sp(12f), lineHeight = d.sp(17f))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Box(Modifier.width(d.dp(56f)).padding(top = d.dp(14f))) { RowLabel("BAND") }
        WrapRow(Modifier.weight(1f), gap = d.dp(6f)) {
            for ((w, a, z) in DUPLEX_BANDS) {
                Chip(w, a * 1_000_000L == ctl.startHz && z * 1_000_000L == ctl.stopHz, accent) { ctl.setBand(a * 1_000_000L, z * 1_000_000L) }
            }
        }
    }
    BandFields(ctl, accent)
    DxRow("POINTS") {
        SegBar(DUPLEX_POINTS.map { it.toString() }, DUPLEX_POINTS.indexOf(ctl.points), accent, Modifier.weight(1f)) { ctl.pickPoints(DUPLEX_POINTS[it]) }
    }
    DxRow("TX POWER") {
        SegBar(DUPLEX_LEVELS.map { it.first }, ctl.level, accent, Modifier.weight(1f)) { ctl.pickLevel(it) }
    }
    DxRow("") {
        ToggleBox(if (ctl.live) "PAUSE" else "RUN", ctl.live, accent, Modifier.weight(1f).fillMaxHeight()) { ctl.toggleLive() }
        val has = ctl.calFor() != null
        ToggleBox(if (ctl.calNext) "TAKING CAL" else if (has) "CLEAR CAL" else when (ctl.mode) { DuplexMode.REFLECT -> "CAL OPEN"; DuplexMode.THRU -> "CAL THRU"; else -> "CAL" }, has || ctl.calNext, accent, Modifier.weight(1f).fillMaxHeight()) { ctl.calTap() }
    }
}

/** FROM and TO, MHz: a band of your own, set when the field is done (Enter, or the field left). */
@Composable
private fun BandFields(ctl: DuplexCtl, accent: Color) {
    val d = rememberDims()
    val focus = LocalFocusManager.current
    var from by remember(ctl.startHz) { mutableStateOf(dxMhz(ctl.startHz)) }
    var to by remember(ctl.stopHz) { mutableStateOf(dxMhz(ctl.stopHz)) }
    fun commit() {
        val a = from.replace(',', '.').trim().toDoubleOrNull(); val z = to.replace(',', '.').trim().toDoubleOrNull()
        if (a == null || z == null || !a.isFinite() || !z.isFinite()) return
        val ah = (a * 1e6).roundToLong(); val zh = (z * 1e6).roundToLong()
        if (ah != ctl.startHz || zh != ctl.stopHz) ctl.setBand(ah, zh)
    }
    @Composable
    fun field(v: String, onV: (String) -> Unit, m: Modifier) {
        val shape = RoundedCornerShape(d.dp(12f))
        Box(m.fillMaxHeight().heightIn(min = d.dp(40f)).clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape)
            .padding(horizontal = d.dp(10f)), contentAlignment = Alignment.CenterStart) {
            BasicTextField(v, { s -> onV(s.filter { it.isDigit() || it == '.' || it == ',' }.take(10)) }, singleLine = true, cursorBrush = SolidColor(accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }),
                textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f)),
                modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) commit() })
        }
    }
    DxRow("FROM") {
        field(from, { from = it }, Modifier.weight(1f))
        RowLabel("TO")
        field(to, { to = it }, Modifier.weight(1f))
        RowLabel("MHZ")
    }
}

/** The plot: the instrument's display, in the panel where a receiver has its waterfall; a readout where it is touched. */
@Composable
private fun DuplexPlot(ctl: DuplexCtl, accent: Color, modifier: Modifier) {
    val tm = rememberTextMeasurer()
    val tick by ctl.tick.collectAsState()
    var cursorTick by remember { mutableIntStateOf(0) }
    Canvas(modifier.background(Palette.paper).pointerInput(ctl) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent()
                val p = e.changes.firstOrNull() ?: continue
                if (!p.pressed) continue
                val padL = PAD_L * density; val padR = PAD_R * density
                val f = (p.position.x - padL) / (size.width - padL - padR)
                ctl.cursorHz = if (f in 0f..1f) ctl.startHz + (f * (ctl.stopHz - ctl.startHz)).roundToLong() else 0L
                cursorTick++
            }
        }
    }) {
        tick.let { }; cursorTick.let { }
        paintPlot(ctl, tm, accent)
    }
}

/** The SWR scale's poor zone (above 2:1). */
private val SWR_RED = Color(0xFFFF5D5D)
/** The SWR scale's top (log spaced from 1, as a meter's). */
private const val SWR_TOP = 5.0

/**
 * The instrument's display. It answers the question each mode is for: REFLECT with a reference is an SWR curve over its
 * zones (green under 1.5, amber to 2, red above), the antenna's best match marked and its 2:1 span shaded; THRU with a
 * reference finds the passband, its -3 dB edges and the band between them; LOOP says how flat the path is. A headline
 * over the plot gives the numbers that matter, read from the last whole sweep so they hold still while the next one draws.
 */
private fun DrawScope.paintPlot(ctl: DuplexCtl, tm: TextMeasurer, accent: Color) {
    val dp = density
    val w = size.width; val h = size.height
    val padL = PAD_L * dp; val padR = PAD_R * dp; val padT = 10 * dp; val padB = 22 * dp
    val pw = w - padL - padR; val ph = h - padT - padB
    if (pw <= 0 || ph <= 0) return
    val start = ctl.startHz; val stop = ctl.stopHz
    // the new sweep as far as it has come, and the last whole one: together, the newest reading at every frequency
    val cur = ctl.values()
    val prev = ctl.lastFull.let { if (it.size == ctl.points) it else emptyList() }
    val merged = if (prev.isNotEmpty()) prev.mapIndexed { i, p -> if (i < cur.size) cur[i] else p } else cur
    val v = merged.filter { it.v.isFinite() }
    val cal = ctl.calFor() != null
    val swrMode = ctl.mode == DuplexMode.REFLECT && cal
    fun x(hz: Double) = (padL + (hz - start) / (stop - start) * pw).toFloat()
    fun x(hz: Long) = x(hz.toDouble())
    // the y axis: SWR from 1 to 5 (log spaced, as a meter's) in REFLECT with a reference, dB otherwise
    fun swrOf(d: Double) = min(SWR_TOP, swrFromRl(-d))
    var top = 0.0; var bot = -60.0
    if (v.isNotEmpty() && !swrMode) {
        val mx = v.maxOf { it.v }; val mn = v.minOf { it.v }
        top = ceil((mx + 2) / 10) * 10; bot = min(top - 20, floor((mn - 2) / 10) * 10)
    }
    fun yS(s: Double) = (padT + (1 - ln(max(1.0, min(SWR_TOP, s))) / ln(SWR_TOP)) * ph).toFloat()
    fun y(d: Double) = if (swrMode) yS(swrOf(d)) else (padT + (top - d) / (top - bot) * ph).toFloat()
    val small = TextStyle(color = Palette.muted, fontFamily = Mono, fontSize = (11 * dp).toSp())
    val grid = Palette.muted.copy(alpha = 0.25f)
    if (swrMode) {
        // the SWR zones, then their gridlines
        fun zone(a: Double, b: Double, c: Color) = drawRect(c, Offset(padL, yS(b)), Size(pw, yS(a) - yS(b)))
        zone(1.0, 1.5, Palette.ok.copy(alpha = 0.10f)); zone(1.5, 2.0, Palette.accent2.copy(alpha = 0.09f)); zone(2.0, SWR_TOP, SWR_RED.copy(alpha = 0.07f))
        for ((s, word) in listOf(1.0 to "1:1", 1.5 to "1.5:1", 2.0 to "2:1", 3.0 to "3:1", 5.0 to "5:1")) {
            drawLine(grid, Offset(padL, yS(s)), Offset(w - padR, yS(s)), 1f)
            val t = tm.measure(word, small)
            drawText(t, topLeft = Offset(padL - 4 * dp - t.size.width, yS(s) - t.size.height / 2f))
        }
    } else {
        val stepDb = if (top - bot > 60) 20 else 10
        var db = top
        while (db >= bot) {
            drawLine(grid, Offset(padL, y(db)), Offset(w - padR, y(db)), 1f)
            val t = tm.measure(String.format(Locale.US, "%.0f", db), small)
            drawText(t, topLeft = Offset(padL - 4 * dp - t.size.width, y(db) - t.size.height / 2f))
            db -= stepDb
        }
    }
    for (i in 0..4) {
        val hz = start + (stop - start) * i / 4
        drawLine(grid, Offset(x(hz), padT), Offset(x(hz), padT + ph), 1f)
        val t = tm.measure(dxMhz(hz), small)
        val cx = min(w - 24 * dp, max(padL + 16 * dp, x(hz)))
        drawText(t, topLeft = Offset(cx - t.size.width / 2f, padT + ph + 5 * dp))
    }
    if (ctl.sweeping && ctl.points > 0) {
        drawRect(accent.copy(alpha = 0.7f), Offset(padL, 0f), Size(pw * min(1f, ctl.trace.size.toFloat() / ctl.points), 3 * dp))
    }
    if (v.isEmpty()) {
        val msg = if (ctl.live) "the first sweep draws here as it goes" else "PAUSED, tap RUN to sweep"
        val t = tm.measure(msg, TextStyle(color = Palette.muted, fontFamily = Mono, fontSize = (13 * dp).toSp(), textAlign = TextAlign.Center),
            constraints = Constraints(maxWidth = max(1, (pw - 16 * dp).toInt())))
        drawText(t, topLeft = Offset(padL + pw / 2 - t.size.width / 2f, padT + ph / 2 - t.size.height / 2f))
        return
    }
    // the analysis, from the last whole sweep (or this one, before there is one)
    val basis = if (prev.isNotEmpty()) prev else v
    val pb = if (ctl.mode == DuplexMode.THRU && cal) passband(basis) else null
    val am = if (swrMode) antennaMatch(basis) else null
    val dash = PathEffect.dashPathEffect(floatArrayOf(4 * dp, 4 * dp))
    fun band(lo: Double?, hi: Double?, c: Color) {
        val a = x(lo ?: start.toDouble()); val b = x(hi ?: stop.toDouble())
        drawRect(c, Offset(a, padT), Size(b - a, ph))
        for (e in listOf(lo, hi)) if (e != null) drawLine(Palette.ink.copy(alpha = 0.45f), Offset(x(e), padT), Offset(x(e), padT + ph), 1f, pathEffect = dash)
    }
    if (pb != null) band(pb.loHz, pb.hiHz, Palette.ok.copy(alpha = 0.10f))
    if (am != null && am.inBand) band(am.loHz, am.hiHz, Palette.ok.copy(alpha = 0.12f))
    fun line(pts: List<DxValue>, c: Color, width: Float) {
        val path = Path()
        var first = true
        for (p in pts) {
            if (!p.v.isFinite()) { first = true; continue }
            if (first) path.moveTo(x(p.hz), y(p.v)) else path.lineTo(x(p.hz), y(p.v))
            first = false
        }
        drawPath(path, c, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    // the last whole sweep, faint, where the new one has not reached yet
    if (prev.isNotEmpty() && cur.size < prev.size) line(prev.drop(max(0, cur.size - 1)), accent.copy(alpha = 0.35f), 1.5f * dp)
    // the new sweep glows: a wide soft pass under a sharp one
    line(cur, accent.copy(alpha = 0.16f), 8 * dp)
    line(cur, accent, 2.5f * dp)
    // the points that matter, marked
    fun dot(hz: Long, d: Double, c: Color, r: Float = 5f) = drawCircle(c, r * dp, Offset(x(hz), y(d)))
    if (am != null) {
        val b = basis.firstOrNull { it.hz == am.bestHz }
        if (b != null) dot(b.hz, b.v, if (am.bestSwr <= 1.5) Palette.ok else if (am.bestSwr <= 2) Palette.accent2 else SWR_RED, 6f)
    } else if (pb != null) dot(pb.peakHz, pb.peakDb, Palette.ok, 6f)
    else if (!swrMode) {
        val lo = v.minBy { it.v }; val hi = v.maxBy { it.v }
        dot(lo.hz, lo.v, Palette.accent2); dot(hi.hz, hi.v, Palette.ok)
    }
    paintHeadline(ctl, tm, padL, padR, padT, basis, pb, am, cal)
    // the cursor: a line where the plot is touched, and the point's reading by it
    val ch = ctl.cursorHz
    if (ch != 0L) {
        val near = v.minBy { abs(it.hz - ch) }
        val cx = x(near.hz); val cy = y(near.v)
        drawLine(Palette.ink.copy(alpha = 0.6f), Offset(cx, padT), Offset(cx, padT + ph), 1f)
        drawCircle(Palette.ink, 3.5f * dp, Offset(cx, cy))
        var txt = String.format(Locale.US, "%s MHz  %.1f %s", dxMhz(near.hz), near.v, if (cal) "dB" else "dBFS")
        if (swrMode) {
            val s = swrFromRl(-near.v)
            txt = String.format(Locale.US, "%s MHz  SWR %s  RL %.1f dB", dxMhz(near.hz), if (s.isFinite()) String.format(Locale.US, "%.2f", s) else "over 99", -near.v)
        }
        val t = tm.measure(txt, TextStyle(color = Palette.ink, fontFamily = Mono, fontSize = (12 * dp).toSp()))
        val tw = t.size.width + 14 * dp; val bh = max(20 * dp, t.size.height + 4 * dp)
        val bx = min(w - padR - tw, max(padL, cx - tw / 2)); val by = padT + ph - 26 * dp
        drawRect(Palette.paper.copy(alpha = 0.88f), Offset(bx, by), Size(tw, bh))
        drawRect(Palette.ink.copy(alpha = 0.35f), Offset(bx, by), Size(tw, bh), style = Stroke(1f))
        drawText(t, topLeft = Offset(bx + 7 * dp, by + (bh - t.size.height) / 2f))
    }
}

/** The numbers that matter for the mode, big, over the plot's top left. */
private fun DrawScope.paintHeadline(ctl: DuplexCtl, tm: TextMeasurer, padL: Float, padR: Float, padT: Float,
    basis: List<DxValue>, pb: Passband?, am: AntennaMatch?, cal: Boolean) {
    val dp = density
    var big = ""; var small = ""; var tone = Palette.ink
    fun wide(lo: Double?, hi: Double?) = if (lo == null || hi == null) "wider than this band" else String.format(Locale.US, "%.2f MHz", (hi - lo) / 1e6)
    when (ctl.mode) {
        DuplexMode.REFLECT -> if (!cal) { big = "NOT CALIBRATED"; small = "tap CAL OPEN with nothing on the bridge's DUT port"; tone = Palette.muted }
            else if (am != null) {
                big = "SWR " + if (am.bestSwr >= 99) "over 99" else String.format(Locale.US, "%.2f", am.bestSwr)
                tone = if (am.bestSwr <= 1.5) Palette.ok else if (am.bestSwr <= 2) Palette.accent2 else SWR_RED
                small = if (am.inBand) "resonant at ${dxMhz(am.bestHz)} MHz · 2:1 bandwidth ${wide(am.loHz, am.hiHz)}" else "lowest at ${dxMhz(am.bestHz)} MHz · never under 2:1 in this band"
            }
        DuplexMode.THRU -> if (!cal) { big = "NOT CALIBRATED"; small = "tap CAL THRU with a plain cable or barrel in place"; tone = Palette.muted }
            else if (pb != null) {
                big = if (pb.peakDb > 0.5) String.format(Locale.US, "GAIN %.1f dB", pb.peakDb) else String.format(Locale.US, "LOSS %.1f dB", max(0.0, -pb.peakDb))
                val ctr = if (pb.loHz != null && pb.hiHz != null) (pb.loHz + pb.hiHz) / 2 else pb.peakHz.toDouble()
                small = "${if (pb.peakDb > 0.5) "gain" else "insertion loss"} at ${dxMhz(pb.peakHz)} MHz · center ${dxMhz(ctr.roundToLong())} MHz · -3 dB bandwidth ${wide(pb.loHz, pb.hiHz)}"
            }
        else -> {
            val f = basis.filter { it.v.isFinite() }
            if (f.isNotEmpty()) {
                val spread = f.maxOf { it.v } - f.minOf { it.v }
                big = if (spread <= 1) "SELF-TEST OK" else "SELF-TEST UNEVEN"
                tone = if (spread <= 1) Palette.ok else Palette.accent2
                small = String.format(Locale.US, "flat within %.1f dB across the band, nothing on the air", spread)
            }
        }
    }
    if (big.isEmpty()) return
    val x0 = padL + 12 * dp; val y0 = padT + 10 * dp
    val bigStyle = TextStyle(color = tone, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = (28 * dp).toSp())
    val smallStyle = TextStyle(color = Palette.muted, fontFamily = Mono, fontSize = (12 * dp).toSp())
    val bw = tm.measure(big, bigStyle, softWrap = false, maxLines = 1).size.width
    val sw = tm.measure(small, smallStyle, softWrap = false, maxLines = 1).size.width
    val boxW = min(size.width - padL - padR - 16 * dp, max(bw, sw) + 24 * dp)
    drawRect(Palette.paper.copy(alpha = 0.78f), Offset(x0 - 12 * dp, y0 - 8 * dp), Size(boxW, 62 * dp))
    // a line wider than the box is set smaller to fit, never cut
    fun fitted(s: String, st: TextStyle, natural: Int): androidx.compose.ui.text.TextLayoutResult {
        val room = boxW - 24 * dp
        val style = if (natural > room && room > 0) st.copy(fontSize = st.fontSize * (room / natural)) else st
        return tm.measure(s, style, softWrap = false, maxLines = 1)
    }
    drawText(fitted(big, bigStyle, bw), topLeft = Offset(x0, y0))
    drawText(fitted(small, smallStyle, sw), topLeft = Offset(x0, y0 + 34 * dp))
}

// ---- Radar ----

@Composable
private fun RadarControls(ctl: DuplexCtl, accent: Color) {
    val d = rememberDims()
    val tick by ctl.tick.collectAsState()
    tick.let { }
    val screenH = LocalConfiguration.current.screenHeightDp
    // the orb and the waterfall move every frame while the radar runs
    var frame by remember { mutableIntStateOf(0) }
    val on = ctl.radar != null
    LaunchedEffect(on) {
        if (!on) return@LaunchedEffect
        var last = 0L
        while (true) { withFrameMillis { t -> if (t - last >= 33) { last = t; frame++ } } }
    }
    Column(Modifier.fillMaxWidth().padding(top = d.dp(2f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        Text(ctl.head(), color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.2.sp)
        frame.let { }
        MotionSlots(ctl, accent)
        if (ctl.note.isNotEmpty()) Text(ctl.note, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f))
    }
    val shape = RoundedCornerShape(d.dp(10f))
    val tm = rememberTextMeasurer()
    val box = Modifier.clip(shape).border(1.dp, Palette.line, shape).background(Palette.paper)
    val wfBmp = remember { arrayOfNulls<android.graphics.Bitmap>(1) }
    val copied = remember { longArrayOf(-1L) }
    // side by side, the waterfall a little wider, where the pane has room; one over the other on a phone
    if (d.wide) {
        val hh = (screenH * 0.32f).coerceIn(200f, 340f).dp
        Row(Modifier.fillMaxWidth().height(hh), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Canvas(box.weight(1f).fillMaxHeight()) { frame.let { }; paintOrb(ctl, tm, accent) }
            Canvas(box.weight(1.4f).fillMaxHeight()) { frame.let { }; tick.let { }; paintDoppler(ctl, tm, wfBmp, copied) }
        }
    } else {
        val hh = (screenH * 0.28f).coerceIn(180f, 280f).dp
        Canvas(box.fillMaxWidth().height(hh)) { frame.let { }; paintOrb(ctl, tm, accent) }
        Canvas(box.fillMaxWidth().height(hh)) { frame.let { }; tick.let { }; paintDoppler(ctl, tm, wfBmp, copied) }
    }
    DxRow("BAND") {
        SegBar(RADAR_BANDS.map { "$it MHZ" }, RADAR_BANDS.indexOf(ctl.radarMhz), accent, Modifier.weight(1f)) { ctl.pickRadarBand(RADAR_BANDS[it]) }
    }
    DxRow("TX POWER") {
        SegBar(DUPLEX_LEVELS.map { it.first }, ctl.level, accent, Modifier.weight(1f)) { ctl.pickLevel(it) }
    }
    DxRow("") { ToggleBox("CLEAR", false, accent, Modifier.fillMaxHeight()) { ctl.clearRadar() } }}

/**
 * The radar's reading in fixed slots, so nothing on screen moves as it changes: which way (TOWARD, AWAY, STILL), how
 * fast, and how far over the usual.
 */
@Composable
private fun MotionSlots(ctl: DuplexCtl, accent: Color) {
    val d = rememberDims()
    val r = ctl.radar
    val h = ctl.held
    val live = System.currentTimeMillis() - h.at < 800
    var dir = "OFF"; var spd = "—"; var ovr = "—"
    var ink = Palette.muted; var fill = Color.Transparent; var edge = Palette.line
    if (r != null && !r.settled) { dir = "LEARNING" }
    else if (r != null && live) {
        val v = ctl.speed(h.hz)
        dir = if (v > 0) "TOWARD" else "AWAY"
        val c = if (v > 0) Palette.accent2 else accent
        ink = Color(0xFF05080A); fill = c; edge = c
        spd = Units.fmtSpeedMs(abs(v), 1); ovr = String.format(Locale.US, "%.0f dB", h.overDb)
    } else if (r != null) { dir = "STILL"; ink = Palette.ok; edge = Palette.ok }
    val shape = RoundedCornerShape(d.dp(10f))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
        Box(Modifier.width(d.dp(110f)).clip(shape).background(fill).border(1.dp, edge, shape).padding(vertical = d.dp(4f)), contentAlignment = Alignment.Center) {
            Text(dir, color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 1.5.sp, maxLines = 1, softWrap = false)
        }
        Text(spd, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(18f), textAlign = TextAlign.End,
            modifier = Modifier.width(d.dp(120f)), maxLines = 1, softWrap = false)
        Text(ovr, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f), textAlign = TextAlign.End, modifier = Modifier.width(d.dp(56f)), maxLines = 1, softWrap = false)
    }
}

/** A caption along the bottom of a view, wrapped to its width. */
private fun DrawScope.label(tm: TextMeasurer, s: String, c: Color) {
    val dp = density
    val t = tm.measure(s, TextStyle(color = c, fontFamily = Mono, fontSize = (10 * dp).toSp(), textAlign = TextAlign.Center),
        constraints = Constraints(maxWidth = max(1, (size.width - 8 * dp).toInt())))
    drawText(t, topLeft = Offset(size.width / 2 - t.size.width / 2f, size.height - 4 * dp - t.size.height))
}

/** The orb: the echo's motion as a glowing trail in the I/Q plane, newest brightest; a ring marks the scale. */
private fun DrawScope.paintOrb(ctl: DuplexCtl, tm: TextMeasurer, accent: Color) {
    val dp = density
    val w = size.width; val h = size.height
    val cx = w / 2; val cy = h / 2; val rr = min(w, h) * 0.42f
    val ringC = Palette.muted.copy(alpha = 0.22f)
    for (f in floatArrayOf(1f, 0.5f)) drawCircle(ringC, rr * f, Offset(cx, cy), style = Stroke(1f))
    drawLine(ringC, Offset(cx - rr, cy), Offset(cx + rr, cy), 1f)
    drawLine(ringC, Offset(cx, cy - rr), Offset(cx, cy + rr), 1f)
    val rd = ctl.radar
    if (rd == null) { label(tm, if (ctl.starting) "starting" else "waiting for the radio", Palette.muted); return }
    val tt = DopplerRadar.TRAIL; val tr = rd.trail; val at = rd.trailAt
    var m = 0.0
    for (i in 0 until tt) m = max(m, hypot(tr[2 * i].toDouble(), tr[2 * i + 1].toDouble()))
    // the scale follows the motion: up at once, down slowly, so stillness shrinks to a dot rather than noise filling the ring
    ctl.orbScale = max(max(ctl.orbScale * 0.985, m), 2e-5)
    val s = (rr / ctl.orbScale).toFloat()
    val pk = ctl.peak
    val moving = pk.overDb >= MOVING_DB
    val col = if (moving) (if (pk.hz > 0) Palette.accent2 else accent) else Palette.muted
    val seg = 30
    var a = 0
    while (a < tt) {
        val path = Path()
        var j = 0
        while (j <= seg && a + j < tt) {
            val i = (at + a + j) % tt
            val px = cx + tr[2 * i] * s; val py = cy - tr[2 * i + 1] * s
            if (j == 0) path.moveTo(px, py) else path.lineTo(px, py)
            j++
        }
        val age = a.toFloat() / tt; val lw = (1 + 2 * age) * dp
        drawPath(path, col.copy(alpha = (0.12f * age * age).coerceIn(0f, 1f)), style = Stroke(lw * 4, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(path, col.copy(alpha = (0.08f + 0.92f * age * age).coerceIn(0f, 1f)), style = Stroke(lw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        a += seg
    }
    val last = (at + tt - 1) % tt
    drawCircle(col, 4 * dp, Offset(cx + tr[2 * last] * s, cy - tr[2 * last + 1] * s))
    label(tm, String.format(Locale.US, "ECHO PHASE · ring %.0f dBFS", 20 * log10(ctl.orbScale)), Palette.muted)
}

/** The micro-Doppler waterfall: speed across (away left, toward right), time down, newest at the top. */
private fun DrawScope.paintDoppler(ctl: DuplexCtl, tm: TextMeasurer, bmp: Array<android.graphics.Bitmap?>, copied: LongArray) {
    val dp = density
    val w = size.width; val h = size.height
    val n = DopplerRadar.N
    val (half, _, nb) = ctl.view()
    val axis = 18 * dp
    synchronized(ctl.wfLock) {
        val img = ctl.wf
        val iw = ctl.wfNb
        if (img != null && iw > 0) {
            val b = bmp[0]?.takeIf { it.width == iw && it.height == DOP_ROWS }
                ?: android.graphics.Bitmap.createBitmap(iw, DOP_ROWS, android.graphics.Bitmap.Config.ARGB_8888).also { bmp[0] = it; copied[0] = -1L }
            if (copied[0] != ctl.wfRows) { b.setPixels(img, 0, iw, 0, 0, iw, DOP_ROWS); copied[0] = ctl.wfRows }
            drawImage(b.asImageBitmap(), IntOffset.Zero, IntSize(iw, DOP_ROWS), IntOffset.Zero,
                IntSize(w.toInt(), (h - axis).toInt().coerceAtLeast(1)), filterQuality = FilterQuality.Low)
        }
    }
    // speed ticks: zero in the middle, then the speeds at a quarter and the edge of the Doppler span
    val small = TextStyle(color = Palette.muted, fontFamily = Mono, fontSize = (10 * dp).toSp())
    val tickC = Palette.ink.copy(alpha = 0.25f)
    val span = half.toDouble() * DopplerRadar.OUT_RATE / n
    for (f in doubleArrayOf(-1.0, -0.5, 0.0, 0.5, 1.0)) {
        val px = (w / 2 + f * (w / 2) * (1 - 1.0 / nb)).toFloat()
        drawLine(tickC, Offset(px, 0f), Offset(px, h - axis), 1f)
        val txt = if (f == 0.0) "0" else Units.fmtSpeedMs(abs(ctl.speed(f * span)), 1)
        val t = tm.measure(txt, small)
        val cxx = min(w - 30 * dp, max(30 * dp, px))
        drawText(t, topLeft = Offset(cxx - t.size.width / 2f, h - axis + 3 * dp))
    }
    drawText(tm.measure("AWAY", small), topLeft = Offset(4 * dp, 4 * dp))
    val tw = tm.measure("TOWARD", small)
    drawText(tw, topLeft = Offset(w - 4 * dp - tw.size.width, 4 * dp))
}
