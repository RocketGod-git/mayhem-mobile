package com.rocketgod.mayhem.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.r433.Devices
import com.rocketgod.mayhem.core.r433.ProtoPirate
import com.rocketgod.mayhem.core.r433.ProtoPirate.Btn
import com.rocketgod.mayhem.core.r433.ProtoPirate.CheckState
import com.rocketgod.mayhem.core.r433.ProtoPirate.Fob
import com.rocketgod.mayhem.core.r433.ProtoPirate.Seg
import com.rocketgod.mayhem.core.r433.fmtValue
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * ProtoPirate: car key fobs heard by the Devices decoders, one key tag per fob. Receive only. The fob on the frequency
 * card lights the button each press used, an odometer shows the last counter, and the tell-tales show LISTENING, KEY
 * and REPLAY. LIVE: one tag per fob; VEHICLES: the fobs by make; SAVED and FILES are placeholders for the next phase.
 * A tag opens its readout: the key bit by bit with each field in its own color, every press with its counter step,
 * the rolling code timeline, and a warning when a counter repeats. Twin of the web app's protopirate-ui.ts.
 */

/** The dashboard tell-tale amber; red is kept for PANIC and REPLAY. */
private val pp: Color get() = Palette.accent2
private val ppRed: Color get() = Palette.danger
private val ppOk: Color get() = Palette.ok

private fun segColor(k: Seg): Color = when (k) {
    Seg.SYNC -> Color(0xFF8FA3C7); Seg.SERIAL -> Color(0xFF4C9DFF); Seg.BUTTON -> Color(0xFFFFAF00); Seg.COUNTER -> Color(0xFF3DDC84)
    Seg.HOP -> Color(0xFFB28CFF); Seg.CRC -> Color(0xFFFF7AC6); Seg.DATA -> Color(0xFF5B6678)
}

private enum class PPTab(val label: String) { LIVE("LIVE"), VEHICLES("VEHICLES"), SAVED("SAVED"), FILES("FILES") }

@Composable
fun ProtoPirateScreen(accent: Color) {
    val d = rememberDims()
    val spec by SdrEngine.spectrum.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val live by ProtoPirate.list.collectAsState()
    val rep by Devices.proc.report.collectAsState()
    val hop by ProtoPirate.hop.collectAsState()
    val connected = RadioStatus.connected
    var paused by remember { mutableStateOf<List<Fob>?>(null) }
    val fobs = paused ?: live
    var tab by rememberSaveable { mutableStateOf(PPTab.LIVE) }
    var sel by rememberSaveable { mutableStateOf<String?>(null) }
    var full by remember { mutableStateOf(false) }
    // ages and the live dots run on between presses
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }.value

    // HOP: turns between 315 and 433.92, tuning through the normal path so the waterfall follows
    LaunchedEffect(hop) { while (hop) { delay(ProtoPirate.HOP_MS); ProtoPirate.hopNext() } }

    val onPreview: (Float?) -> Unit = { f -> Tuning.previewHz = f?.let { spanHz(freq, SdrEngine.currentRate(), it) } }
    val onTune: (Float) -> Unit = { frac -> SdrEngine.tune(spanHz(freq, SdrEngine.currentRate(), frac)) }
    val wf = waterfallOn(MayhemApp.PROTOPIRATE, phoneDefault = true)
    val onWaterfall = { Apps.setWaterfall(MayhemApp.PROTOPIRATE, !wf) }

    /** LIVE, VEHICLES, SAVED, FILES, then PAUSE and CLEAR. */
    @Composable
    fun tabs(modifier: Modifier) {
        Row(modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            val makes = fobs.map { it.make }.toSet().size
            SegBar(PPTab.entries.map { t -> when (t) { PPTab.LIVE -> "LIVE ${fobs.size}"; PPTab.VEHICLES -> "VEHICLES $makes"; else -> t.label } },
                tab.ordinal, pp, Modifier.weight(1f).fillMaxHeight()) { tab = PPTab.entries[it]; sel = null }
            ToggleBox(if (paused != null) "RESUME" else "PAUSE", paused != null, accent, Modifier.fillMaxHeight()) { paused = if (paused == null) live else null }
            IconBox(ClearIcon, "Clear", Modifier.fillMaxHeight()) { ProtoPirate.clear(); sel = null; if (paused != null) paused = emptyList() }
        }
    }
    @Composable
    fun stage(modifier: Modifier) { PPStage(fobs, tab, sel, now, modifier) { sel = it } }

    AdaptivePane(
        share = true, noVisual = !wf,
        // a phone: the page scrolls as one, the waterfall a strip, so the tags (or the empty card) get the screen
        slimVisual = if (d.wide) null else d.dp(130f),
        face = {
            FreqCard(accent, tag = "PROTOPIRATE", title = "CAR KEY FOBS · ROLLING CODES",
                freq = freq, meter = level / 40f, left = "SIGNAL +%.0f dB".format(level), right = if (rep.span > 0) "${rep.followed} bursts followed" else "listening",
                lamp = {
                    when {
                        hop -> Lamp("HOPPING", Palette.accent2, blink = true)
                        fobs.isNotEmpty() -> Lamp("${fobs.size} HEARD", Palette.ok)
                        else -> Lamp("LISTENING", Palette.accent2, blink = true)
                    }
                },
                footer = { FobCluster(live, connected) })
        },
        visual = { m ->
            Box(m.clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) {
                WaterfallView(spec, SdrEngine.SPEC_BINS, accent, Modifier.fillMaxSize(),
                    rows = if (d.wide) 160 else 80, traceFrac = 0.26f, labels = centredLabels(freq, SdrEngine.currentRate()),
                    onPreviewFrac = onPreview, onHide = onWaterfall, onTapFrac = onTune)
            }
        }
    ) {
        if (!wf) WaterfallCorner(false, Modifier.fillMaxWidth().padding(top = d.dp(6f)), onWaterfall)
        Column(Modifier.fillMaxWidth().padding(top = d.dp(6f), bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            val tiles = ProtoPirate.BANDS.map { (label, hz) -> label.split(" · ").let { Tile(it[0], it.getOrElse(1) { "MHz" }, freq == hz) } }
            if (d.wide) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { TileRow(tiles, accent, width = 84.dp) { ProtoPirate.pickFreq(ProtoPirate.BANDS[it].second) } }
                ToggleBox("HOP", hop, accent, Modifier.fillMaxHeight()) { ProtoPirate.setHop(!hop) }
            } else {
                TileRow(tiles, accent, width = 84.dp) { ProtoPirate.pickFreq(ProtoPirate.BANDS[it].second) }
                ToggleBox("HOP", hop, accent, Modifier.fillMaxWidth().heightIn(min = 44.dp)) { ProtoPirate.setHop(!hop) }
            }
            tabs(Modifier.fillMaxWidth())
        }
        FullWindow({ full = true }, Modifier.fillMaxWidth().weight(1f)) { stage(Modifier.fillMaxSize()) }
    }
    // full screen: the title and its exit on top, the tabs under it, then the stage (no corner button of its own)
    if (full) FullscreenPanel("PROTOPIRATE · ${fobs.size} FOB${if (fobs.size == 1) "" else "S"}", pp, onClose = { full = false }) {
        tabs(Modifier.fillMaxWidth().padding(bottom = d.dp(6f)))
        stage(Modifier.fillMaxWidth().weight(1f))
    }
}

// ------------------------------------------------------------------------------------------------ the fob cluster

/** A small line drawing of each button, the way a fob's own buttons are marked (24-unit box). */
private val BTN_PATH: Map<Btn, String> = mapOf(
    Btn.LOCK to "M7.5 10.5h9a2 2 0 0 1 2 2v6a2 2 0 0 1 -2 2h-9a2 2 0 0 1 -2 -2v-6a2 2 0 0 1 2 -2zM8.5 10.5V7.5a3.5 3.5 0 0 1 7 0v3",
    Btn.UNLOCK to "M7.5 10.5h9a2 2 0 0 1 2 2v6a2 2 0 0 1 -2 2h-9a2 2 0 0 1 -2 -2v-6a2 2 0 0 1 2 -2zM8.5 10.5V7.5a3.5 3.5 0 0 1 6.8 -1.2",
    Btn.TRUNK to "M3.5 17.5h17M5 17.5v-4l2.5-5h9l2.5 5v4M7.5 8.5L10 4h6.5M6.4 17.5a1.6 1.6 0 1 0 3.2 0a1.6 1.6 0 1 0 -3.2 0M14.4 17.5a1.6 1.6 0 1 0 3.2 0a1.6 1.6 0 1 0 -3.2 0",
    Btn.PANIC to "M12 4l9 16H3zM12 10v4.5M12 17.2v.3",
    Btn.OTHER to "M5 12a7 7 0 1 0 14 0a7 7 0 1 0 -14 0M9.8 12a2.2 2.2 0 1 0 4.4 0a2.2 2.2 0 1 0 -4.4 0",
)
private val btnPaths = HashMap<Btn, Path>()

@Composable
private fun BtnIcon(b: Btn, c: Color, size: Float) {
    val d = rememberDims()
    Canvas(Modifier.size(d.dp(size))) {
        val path = btnPaths.getOrPut(b) { PathParser().parsePathString(BTN_PATH.getValue(b)).toPath() }
        val s = this.size.minDimension / 24f
        scale(s, s, pivot = Offset.Zero) { drawPath(path, c, style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    }
}

private fun btnColor(b: Btn): Color = when (b) { Btn.PANIC -> ppRed; Btn.OTHER -> Palette.muted; else -> pp }

/** The fob with its buttons, the odometer counter, KEYS HEARD and PRESSES, and the tell-tales, under the dial. */
@Composable
private fun FobCluster(fobs: List<Fob>, connected: Boolean) {
    val d = rememberDims()
    val last by ProtoPirate.lastPress.collectAsState()
    // each press flashes the tell-tale and the button it used, then settles
    val flash = remember { Animatable(0f) }
    LaunchedEffect(last?.second) { if (last != null) { flash.snapTo(1f); flash.animateTo(0f, tween(1600)) } }
    val top = fobs.firstOrNull()
    val topPress = top?.presses?.lastOrNull()
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f))) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
        Row(Modifier.fillMaxWidth().padding(top = d.dp(10f)), horizontalArrangement = Arrangement.spacedBy(d.dp(if (d.wide) 14f else 10f)), verticalAlignment = Alignment.CenterVertically) {
            // the fob on its ring
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(d.dp(26f)).border(d.dp(3f), Palette.muted.copy(alpha = 0.7f), CircleShape))
                val body = RoundedCornerShape(topStart = d.dp(26f), topEnd = d.dp(26f), bottomStart = d.dp(34f), bottomEnd = d.dp(34f))
                Column(Modifier.offset(y = -d.dp(6f)).width(d.dp(92f)).clip(body)
                    .background(Brush.linearGradient(listOf(Color(0xFF20283A), Color(0xFF0D121C))))
                    .border(1.dp, Palette.line, body).padding(horizontal = d.dp(8f), vertical = d.dp(10f)),
                    verticalArrangement = Arrangement.spacedBy(d.dp(7f))) {
                    for (row in listOf(listOf(Btn.LOCK, Btn.UNLOCK), listOf(Btn.TRUNK, Btn.PANIC))) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(7f))) {
                        for (b in row) FobButton(b, Modifier.weight(1f), lit = last?.first == b, flash = if (last?.first == b) flash.value else 0f)
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Column(verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                    SmallLabel("LAST COUNTER")
                    Drums(topPress?.counter, small = false)
                    Text(if (top != null && topPress != null) "${top.make} · ${top.id.ifEmpty { top.model }}" else "no press yet",
                        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(d.dp(18f))) {
                    Stat("${fobs.size}", "KEYS HEARD")
                    Stat("${fobs.sumOf { it.presses.size }}", "PRESSES")
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                    TellTale("LISTENING", ppOk, connected)
                    TellTale("KEY", pp, last != null, glow = flash.value)
                    TellTale("REPLAY", ppRed, fobs.any { f -> f.presses.any { it.repeat } })
                }
            }
        }
    }
}

@Composable
private fun FobButton(b: Btn, modifier: Modifier, lit: Boolean, flash: Float) {
    val d = rememberDims()
    val hue = if (b == Btn.PANIC) ppRed else pp
    val base = if (b == Btn.PANIC) androidx.compose.ui.graphics.lerp(Palette.muted, ppRed, 0.55f) else Palette.muted
    val c = androidx.compose.ui.graphics.lerp(if (lit) hue else base, Color.White, flash)
    val shape = RoundedCornerShape(d.dp(12f))
    Column(modifier.offset(y = (flash * 1f).dp).clip(shape)
        .background(Brush.verticalGradient(listOf(androidx.compose.ui.graphics.lerp(Color(0xFF252E42), hue, 0.7f * flash), Color(0xFF161C2A))))
        .border(1.dp, if (lit) hue.copy(alpha = 0.45f + 0.55f * flash) else Color.Black.copy(alpha = 0.5f), shape)
        .padding(top = d.dp(6f), bottom = d.dp(4f)), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        BtnIcon(b, c, 18f)
        Text(b.word, color = c, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(6.5f), letterSpacing = 0.8.sp, softWrap = false)
    }
}

@Composable
private fun SmallLabel(text: String, color: Color = Palette.muted) {
    val d = rememberDims()
    Text(text, color = color, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.6.sp)
}

@Composable
private fun Stat(value: String, label: String) {
    val d = rememberDims()
    Column {
        Text(value, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f), lineHeight = d.sp(24f))
        SmallLabel(label)
    }
}

/** A dashboard tell-tale: a lamp and its word, lit in its color. */
@Composable
private fun TellTale(label: String, c: Color, on: Boolean, glow: Float = 0f) {
    val d = rememberDims()
    val col = if (on) c.copy(alpha = if (glow > 0f || c != pp) 1f else 0.75f) else Palette.muted.copy(alpha = 0.7f)
    val shape = RoundedCornerShape(d.dp(10f))
    Row(Modifier.drawBehind { if (on && glow > 0f) drawRoundRect(c.copy(alpha = 0.45f * glow), Offset(-4.dp.toPx(), -4.dp.toPx()), Size(size.width + 8.dp.toPx(), size.height + 8.dp.toPx()), CornerRadius(14.dp.toPx())) }
        .clip(shape).background(Color.Black.copy(alpha = 0.25f)).border(1.dp, if (on) c.copy(alpha = 0.45f) else Palette.line, shape)
        .padding(horizontal = d.dp(7f), vertical = d.dp(3f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Box(Modifier.size(d.dp(7f)).alpha(if (on) 1f else 0.45f).drawBehind { if (on) drawCircle(c.copy(alpha = 0.4f), radius = size.minDimension) }.background(col, CircleShape))
        Text(label, color = col, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(8.5f), letterSpacing = 1.2.sp, softWrap = false)
    }
}

/** The odometer: six drums that roll to the counter, the last one amber. */
@Composable
private fun Drums(n: Long?, small: Boolean) {
    val d = rememberDims()
    val s = if (n == null) "------" else n.toString().padStart(6, '0').takeLast(6)
    val w = d.dp(if (small) 15f else 19f); val h = d.dp(if (small) 22f else 28f)
    val hPx = with(LocalDensity.current) { h.toPx() }
    Row(Modifier.clip(RoundedCornerShape(d.dp(6f))).background(Color(0xFF05070B)).border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(d.dp(6f))).padding(d.dp(3f)),
        horizontalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        s.forEachIndexed { i, ch ->
            val target = if (ch == '-') 10f else (ch - '0').toFloat()
            val pos by animateFloatAsState(target, tween(900, easing = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)), label = "drum")
            val lastDrum = i == 5
            Box(Modifier.size(w, h).clip(RoundedCornerShape(d.dp(3f))).background(Brush.verticalGradient(
                if (lastDrum) listOf(Color(0xFF2A1A05), Color(0xFF4A2E08), Color(0xFF4A2E08), Color(0xFF2A1A05))
                else listOf(Color(0xFF0A0D12), Color(0xFF1C2230), Color(0xFF1C2230), Color(0xFF0A0D12)))).clipToBounds()) {
                Column(Modifier.wrapContentHeight(Alignment.Top, unbounded = true).offset { IntOffset(0, -(pos * hPx).roundToInt()) }) {
                    for (x in "0123456789-") Box(Modifier.size(w, h), contentAlignment = Alignment.Center) {
                        Text("$x", color = Color(0xFFF2F4F8), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(if (small) 13f else 17f))
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ the stage

private fun agoText(ms: Long) = Devices.ago(ms)

/** The list for the tab (or the empty card), with the open fob's readout over it. */
@Composable
private fun PPStage(fobs: List<Fob>, tab: PPTab, sel: String?, now: Long, modifier: Modifier, onSel: (String?) -> Unit) {
    val d = rememberDims()
    Box(modifier) {
        when {
            tab == PPTab.SAVED -> EmptyState("protopirate", Modifier.fillMaxSize().panel(), pp, title = "SAVED KEYS ARE COMING",
                tips = listOf("Keep any fob from LIVE: every press, its counter history and the raw frames, kept on this device to compare later", "A saved key shows here with its make and when it was last heard, and opens to the same readout"))
            tab == PPTab.FILES -> EmptyState("protopirate", Modifier.fillMaxSize().panel(), pp, title = "FILES ARE COMING",
                tips = listOf("Open a .sub file from a Flipper Zero, or a capture made in this app, and every press in it is decoded here, the way ProtoPirate's Sub Decode reads them", "Each file lists its fobs as LIVE does"))
            fobs.isEmpty() -> EmptyState("protopirate", Modifier.fillMaxSize().panel(), pp, note = ProtoPirate.ABOUT)
            tab == PPTab.LIVE -> LazyVerticalGrid(GridCells.Adaptive(d.dp(260f)), Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                item(span = { GridItemSpan(maxLineSpan) }) { Caption("${fobs.size} FOB${if (fobs.size == 1) "" else "S"} · NEWEST FIRST") }
                items(fobs, key = { it.key }) { f -> KeyTag(f, now, sel == f.key) { onSel(if (sel == f.key) null else f.key) } }
            }
            else -> {
                val by = fobs.groupBy { it.make }.entries.sortedWith(compareBy<Map.Entry<String, List<Fob>>>({ -it.value.size }, { it.key }))
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                    item { Caption("${by.size} MAKES · ${fobs.size} FOBS") }
                    items(by, key = { it.key }) { (make, fs) -> VehicleBlock(make, fs, sel, now, onSel) }
                }
            }
        }
        val picked = fobs.firstOrNull { it.key == sel }
        if (picked != null && (tab == PPTab.LIVE || tab == PPTab.VEHICLES)) FobDetail(picked, now, Modifier.fillMaxWidth()) { onSel(null) }
    }
}

@Composable
private fun Caption(text: String) {
    val d = rememberDims()
    Box(Modifier.fillMaxWidth().height(d.dp(36f)).padding(start = d.dp(4f), end = d.dp(44f)), contentAlignment = Alignment.CenterStart) {
        Text(text, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(9f), letterSpacing = 1.8.sp)
    }
}

/** An oval, as a car's badge is. */
private val Oval: Shape = GenericShape { s, _ -> addOval(Rect(Offset.Zero, s)) }

/** The make's chrome emblem: an oval badge, its color from the make's name. */
@Composable
private fun Emblem(make: String, big: Boolean = false) {
    val d = rememberDims()
    var h = 0L
    for (c in make) h = (h * 31 + c.code) and 0xFFFFFFFFL
    val hue = (h % 360).toFloat()
    Box(Modifier.drawBehind { drawOval(Color.Black.copy(alpha = 0.6f), Offset(-1.dp.toPx(), -1.dp.toPx()), Size(size.width + 2.dp.toPx(), size.height + 2.dp.toPx())) }
        .widthIn(min = d.dp(if (big) 96f else 64f)).height(d.dp(if (big) 34f else 24f)).clip(Oval)
        .background(Brush.verticalGradient(listOf(Color.hsl(hue, 0.30f, 0.26f), Color.hsl(hue, 0.34f, 0.12f))))
        .border(1.5.dp, Color(0xFFC9D2E0), Oval).padding(horizontal = d.dp(if (big) 14f else 10f)), contentAlignment = Alignment.Center) {
        Text(make, color = Color(0xFFEEF2F8), fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(if (big) 11f else 9f),
            letterSpacing = if (big) 2.sp else 1.6.sp, softWrap = false)
    }
}

@Composable
private fun CheckChip(c: ProtoPirate.Check) {
    val d = rememberDims()
    val col = when (c.state) { CheckState.OK -> ppOk; CheckState.ERR -> ppRed; CheckState.NONE -> Palette.muted }
    val shape = RoundedCornerShape(d.dp(10f))
    Text(c.text, color = col, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(8.5f), letterSpacing = 1.sp, softWrap = false,
        modifier = Modifier.clip(shape).background(if (c.state == CheckState.NONE) Color.Transparent else col.copy(alpha = 0.11f))
            .border(1.dp, if (c.state == CheckState.NONE) Palette.line else col.copy(alpha = 0.5f), shape).padding(horizontal = d.dp(7f), vertical = d.dp(3f)))
}

@Composable
private fun LiveMark(live: Boolean, age: Long) {
    val d = rememberDims()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Box(Modifier.size(d.dp(8f)).background(if (live) Palette.ok else Palette.muted, CircleShape))
        Text(if (live) "LIVE" else agoText(age), color = if (live) Palette.ok else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp, softWrap = false)
    }
}

/** One fob as a key tag: the ring hole, its emblem, protocol and serial, the button, counter and check. */
@Composable
private fun KeyTag(f: Fob, now: Long, selected: Boolean, onClick: () -> Unit) {
    val d = rememberDims()
    val p = f.presses.last()
    val age = now - f.last
    val live = age < 15_000
    val flash = max(0f, 1 - age / 2500f)
    val rep = f.presses.any { it.repeat }
    val shape = RoundedCornerShape(topStart = d.dp(30f), bottomStart = d.dp(30f), topEnd = d.dp(12f), bottomEnd = d.dp(12f))
    val edge = when { selected -> pp; rep -> ppRed.copy(alpha = 0.6f); else -> pp.copy(alpha = 0.18f + 0.7f * flash) }
    Box(Modifier.fillMaxWidth().alpha(if (live) 1f else 0.85f).raised(shape, elevation = 4.dp)
        .background(Brush.horizontalGradient(0f to pp.copy(alpha = 0.08f + 0.18f * flash), 0.6f to Color.Transparent))
        .border(if (selected) 2.dp else 1.dp, edge, shape).clickable { onClick() }
        .padding(start = d.dp(40f), end = d.dp(12f), top = d.dp(10f), bottom = d.dp(10f))) {
        // the valet tag's ring hole
        Box(Modifier.align(Alignment.CenterStart).offset(x = -d.dp(27f)).size(d.dp(16f)).background(Palette.paper, CircleShape)
            .border(2.dp, Palette.muted.copy(alpha = 0.55f), CircleShape))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(7f))) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Emblem(f.make)
                Text(f.model, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp, modifier = Modifier.weight(1f))
                LiveMark(live, age)
            }
            Column(verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
                Text("SERIAL", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.6.sp)
                Text(f.id.ifEmpty { "none sent" }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(21f), letterSpacing = 1.5.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                    BtnIcon(p.btn, btnColor(p.btn), 20f)
                    Text(p.btn.word, color = btnColor(p.btn), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.2.sp, softWrap = false)
                    if (p.button.isNotEmpty()) Text(p.button, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("COUNTER", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.6.sp)
                    Text("${p.counter ?: "-"}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(15f))
                }
                CheckChip(p.check)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row {
                    Text("${f.presses.size} press${if (f.presses.size == 1) "" else "es"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    if (rep) Text(" · COUNTER REPEATED", color = ppRed, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f))
                }
                if (p.hz > 0) Text(Devices.mhz(p.hz), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
        }
    }
}

/** VEHICLES: a block per make, its emblem over its fobs. */
@Composable
private fun VehicleBlock(make: String, fs: List<Fob>, sel: String?, now: Long, onSel: (String?) -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(14f))
    Column(Modifier.fillMaxWidth().raised(shape, elevation = 4.dp).border(1.dp, Palette.line, shape).padding(horizontal = d.dp(12f), vertical = d.dp(10f))) {
        Row(Modifier.padding(bottom = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(12f))) {
            Emblem(make, big = true)
            Column {
                Text("${fs.size} fob${if (fs.size == 1) "" else "s"}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
                Text(fs.map { it.model }.distinct().joinToString(" · "), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
            }
        }
        for (f in fs) {
            val p = f.presses.last()
            Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line.copy(alpha = 0.7f)))
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(Modifier.fillMaxWidth().heightIn(min = d.dp(44f)).clip(RoundedCornerShape(d.dp(8f)))
                .background(if (sel == f.key) pp.copy(alpha = 0.10f) else Color.Transparent)
                .clickable { onSel(if (sel == f.key) null else f.key) }.padding(horizontal = d.dp(4f), vertical = d.dp(8f)),
                horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                Box(Modifier.align(Alignment.CenterVertically)) { BtnIcon(p.btn, btnColor(p.btn), 16f) }
                Text(f.id.ifEmpty { f.model }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 1.sp, modifier = Modifier.align(Alignment.CenterVertically))
                Text("${f.model} · ${f.presses.size}× · counter ${p.counter ?: "-"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f),
                    modifier = Modifier.weight(1f).widthIn(min = d.dp(120f)).align(Alignment.CenterVertically))
                Box(Modifier.align(Alignment.CenterVertically)) { CheckChip(p.check) }
                Text(agoText(now - f.last), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.align(Alignment.CenterVertically))
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ the readout

/** A dashboard tile's rounded oval: half the width across, a third of the height down. */
private val DashShape: Shape = GenericShape { s, _ -> addRoundRect(RoundRect(Rect(Offset.Zero, s), CornerRadius(s.width * 0.5f, s.height * 0.34f))) }

/** The readout over the list: everything the fob sent, its bits, every press and the counter over time. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FobDetail(f: Fob, now: Long, modifier: Modifier, onClose: () -> Unit) {
    val d = rememberDims()
    val p = f.presses.last()
    val reps = f.presses.filter { it.repeat }.mapNotNull { it.counter }.distinct()
    val shape = RoundedCornerShape(d.dp(16f))
    val scroll = rememberScrollState()
    LaunchedEffect(f.key) { scroll.scrollTo(0) }
    Column(modifier.clip(shape).background(Brush.verticalGradient(listOf(lerpC(Color(0xFF121826), pp, 0.06f), Color(0xFF090C13))))
        .border(1.5.dp, pp.copy(alpha = 0.7f), shape).verticalScroll(scroll).padding(start = d.dp(14f), end = d.dp(14f), top = d.dp(12f), bottom = d.dp(14f))) {
        // the header: emblem, serial, protocol and age, the check, and the close button left of the full screen corner
        Row(Modifier.fillMaxWidth().padding(end = d.dp(36f)), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Box(Modifier.align(Alignment.CenterVertically)) { Emblem(f.make, big = true) }
                Column(Modifier.widthIn(min = d.dp(120f)).align(Alignment.CenterVertically)) {
                    Text(f.id.ifEmpty { f.model }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f), letterSpacing = 1.5.sp)
                    Text("${f.model} · ${agoText(now - f.last)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                }
                Box(Modifier.align(Alignment.CenterVertically)) { CheckChip(p.check) }
            }
            val cs = RoundedCornerShape(d.dp(10f))
            Box(Modifier.size(d.dp(30f)).clip(cs).background(Palette.surface).border(1.dp, Palette.line, cs).clickable { onClose() }, contentAlignment = Alignment.Center) {
                Text("✕", color = Palette.ink, fontSize = d.sp(12f))
            }
        }
        Spacer(Modifier.height(d.dp(10f)))
        if (reps.isNotEmpty()) {
            val ws = RoundedCornerShape(d.dp(10f))
            Column(Modifier.fillMaxWidth().padding(bottom = d.dp(10f)).clip(ws).background(ppRed.copy(alpha = 0.12f)).border(1.dp, ppRed.copy(alpha = 0.6f), ws)
                .padding(horizontal = d.dp(11f), vertical = d.dp(9f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                Text("COUNTER ${reps.joinToString(", ")} HEARD ON TWO PRESSES", color = ppRed, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10.5f), letterSpacing = 1.4.sp)
                Text("A fob steps its counter on every press and never sends one twice. A repeat means a replayed or recorded signal, or a misread frame: compare the rolling codes below.",
                    color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(15f))
            }
        }
        // the dash: button, counter drums, presses, bits (two by two on a phone)
        val tiles: List<Pair<String, @Composable () -> Unit>> = listOf(
            "BUTTON" to { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) { BtnIcon(p.btn, btnColor(p.btn), 20f)
                Text(p.btn.word, color = btnColor(p.btn), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.2.sp) } },
            "COUNTER" to { Drums(p.counter, small = true) },
            "PRESSES" to { Text("${f.presses.size}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(20f)) },
            "BITS" to { Text("${p.bits}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(20f)) },
        )
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            for (row in tiles.chunked(if (d.wide) 4 else 2)) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                for ((label, inner) in row) Column(Modifier.weight(1f).fillMaxHeight().clip(DashShape)
                    .background(Brush.radialGradient(listOf(Color(0xFF1B2232), Color(0xFF0B0F17)))).border(1.dp, Color.White.copy(alpha = 0.08f), DashShape)
                    .padding(vertical = d.dp(9f), horizontal = d.dp(4f)), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(d.dp(5f), Alignment.CenterVertically)) {
                    SmallLabel(label); inner()
                }
            }
        }
        Section("THE KEY, BIT BY BIT") { BitTrace(p.code, f.data, p.bits) }
        Section("EVERY PRESS") { PressStrip(f) }
        Section("ROLLING CODE TIMELINE") { Timeline(f) }
        Section("READOUT") { Readout(f) }
    }
}

private fun lerpC(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val d = rememberDims()
    Column(Modifier.fillMaxWidth().padding(top = d.dp(12f))) {
        Text(title, color = pp, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(9f), letterSpacing = 2.sp, modifier = Modifier.padding(bottom = d.dp(6f)))
        content()
    }
}

@Composable
private fun NoneLine(text: String) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(vertical = d.dp(6f)))
}

/** The raw key as a level trace, one bit per step, each decoded field's bits in its own color. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BitTrace(code: String, data: Map<String, Any?>, decoded: Int) {
    val d = rememberDims()
    if (code.isEmpty()) { NoneLine("no raw key sent"); return }
    val kinds = remember(code, data) { ProtoPirate.segmentsOf(code, data) }
    val bits = ArrayList<Int>(); val bk = ArrayList<Seg>()
    for ((i, ch) in code.withIndex()) { val n = ch.digitToIntOrNull(16) ?: 0; for (b in 3 downTo 0) { bits.add((n shr b) and 1); bk.add(kinds[i]) } }
    val n = bits.size
    val runs = ArrayList<Triple<Seg, Int, Int>>()
    for ((i, k) in bk.withIndex()) { val r = runs.lastOrNull(); if (r != null && r.first == k) runs[runs.size - 1] = Triple(k, r.second, i + 1) else runs.add(Triple(k, i, i + 1)) }
    // the trace draws itself left to right when a fob is opened
    val draw = remember(code) { Animatable(0f) }
    LaunchedEffect(code) { draw.animateTo(1f, tween(1300, easing = FastOutSlowInEasing)) }
    val measurer = rememberTextMeasurer()
    val style = TextStyle(fontFamily = Mono, fontSize = d.sp(9f), fontWeight = FontWeight.Bold)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val minW = d.dp(minOf(n * 4f, 520f))
        val w = if (maxWidth > minW) maxWidth else minW
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Canvas(Modifier.width(w).height(d.dp(64f))) {
                val H = size.height * 30f / 46f
                val top = size.height * 4f / 46f
                val sx = size.width / n
                for ((k, a, b) in runs) drawRect(segColor(k).copy(alpha = 0.13f), Offset(a * sx, 0f), Size((b - a) * sx, H + 2f))
                clipRect(right = size.width * draw.value) {
                    for ((k, a, b) in runs) {
                        val path = Path()
                        path.moveTo(a * sx, if (bits[a] == 1) top else H)
                        for (i in a until b) { val y = if (bits[i] == 1) top else H; path.lineTo(i * sx, y); path.lineTo((i + 1) * sx, y) }
                        drawPath(path, segColor(k), style = Stroke(1.6.dp.toPx(), join = StrokeJoin.Miter))
                    }
                }
                for ((i, ch) in code.uppercase().withIndex()) {
                    val t = measurer.measure("$ch", style.copy(color = segColor(kinds[i])))
                    drawText(t, topLeft = Offset((i * 4 + 2) * sx - t.size.width / 2f, H + (size.height - H - t.size.height) / 2f + 2f))
                }
            }
        }
    }
    FlowRow(Modifier.padding(top = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        for (k in kinds.distinct()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
            Box(Modifier.size(d.dp(10f), d.dp(4f)).background(segColor(k), RoundedCornerShape(2.dp)))
            Text(k.word, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.2.sp)
        }
    }
    Text("$n bits as received in hex (${if (decoded > 0) decoded else n} decoded). Each field is placed where its decoded value sits in the key; bits no field claims show as OTHER.",
        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), lineHeight = d.sp(13.5f), modifier = Modifier.padding(top = d.dp(5f)))
}

/** Every press, newest first, with its counter step: +1 is a fob doing what it should, REPEAT is not. */
@Composable
private fun PressStrip(f: Fob) {
    val d = rememberDims()
    val ps = f.presses.asReversed()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        ps.forEachIndexed { i, p ->
            val prev = ps.getOrNull(i + 1)
            val delta = if (p.counter != null && prev?.counter != null) p.counter - prev.counter else null
            val dt = when { delta == null -> "FIRST"; delta == 0L -> "REPEAT"; delta > 0 -> "+$delta"; else -> "$delta" }
            val bad = p.repeat || (delta != null && delta < 0)
            val shape = RoundedCornerShape(d.dp(10f))
            Column(Modifier.widthIn(min = d.dp(68f)).clip(shape).background(if (p.repeat) ppRed.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.25f))
                .border(1.dp, if (p.repeat) ppRed.copy(alpha = 0.6f) else Palette.line, shape).padding(horizontal = d.dp(8f), vertical = d.dp(7f)),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
                BtnIcon(p.btn, btnColor(p.btn), 16f)
                Text("${p.counter ?: "-"}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                Text(dt, color = if (bad) ppRed else ppOk, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(9f))
                Text(Devices.clock(p.t), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f))
            }
        }
    }
}

/** The counter against time, one dot per press; a repeat is drawn red. */
@Composable
private fun Timeline(f: Fob) {
    val d = rememberDims()
    val ps = f.presses.filter { it.counter != null }
    if (ps.size < 2) { NoneLine("the timeline draws from the second press"); return }
    val t0 = ps.first().t; val t1 = max(ps.last().t, t0 + 1)
    val lo = ps.minOf { it.counter!! }; val hi = ps.maxOf { it.counter!! }; val span = max(hi - lo, 1L)
    val line = Palette.line
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().height(d.dp(110f))) {
            Column(Modifier.width(d.dp(40f)).fillMaxHeight().padding(vertical = d.dp(6f)), verticalArrangement = Arrangement.SpaceBetween) {
                Text("$hi", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                Text("$lo", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
            Canvas(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(d.dp(8f))).background(Color.Black.copy(alpha = 0.28f))) {
                val W = size.width; val H = size.height
                val pad = 8f / 300f * W
                fun x(t: Long) = pad + (W - 2 * pad) * (t - t0).toFloat() / (t1 - t0).toFloat()
                fun y(c: Long) = H - 10f / 90f * H - (H - 22f / 90f * H) * (c - lo).toFloat() / span.toFloat()
                for (i in 0..3) { val yy = 12f / 90f * H + i * (H - 22f / 90f * H) / 3f; drawLine(line, Offset(0f, yy), Offset(W, yy), 0.6.dp.toPx()) }
                val path = Path()
                ps.forEachIndexed { i, p -> val o = Offset(x(p.t), y(p.counter!!)); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
                drawPath(path, segColor(Seg.COUNTER), style = Stroke(1.6.dp.toPx(), join = StrokeJoin.Round))
                for (p in ps) {
                    val c = when { p.repeat -> ppRed; p.btn == Btn.PANIC -> ppRed; p.btn == Btn.UNLOCK -> segColor(Seg.COUNTER); else -> pp }
                    drawCircle(c, (if (p.repeat) 4f else 3f).dp.toPx(), Offset(x(p.t), y(p.counter!!)))
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = d.dp(40f), top = d.dp(3f)), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(Devices.clock(t0), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            Text("${ps.size} presses · counter $lo to $hi", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            Text(Devices.clock(t1), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
    }
}

/** Every field, then where and when it was heard. */
@Composable
private fun Readout(f: Fob) {
    val d = rememberDims()
    val p = f.presses.last()
    val rows = ArrayList<Pair<String, String>>()
    rows += "MAKE" to f.make; rows += "PROTOCOL" to f.model; rows += "SERIAL" to f.id.ifEmpty { "none sent" }
    rows += "BUTTON" to "${p.btn.word}${if (p.button.isNotEmpty()) " (${p.button})" else ""}"
    rows += "COUNTER" to (p.counter?.let { "$it (0x${it.toString(16).uppercase()})" } ?: "none sent")
    rows += "CHECK" to p.check.text; rows += "BITS" to "${p.bits}"; rows += "RAW KEY" to p.code
    val skip = setOf("model", "id", "button", "counter", "code", "bits", "crc", "chk", "checksum")
    for ((k, v) in f.data) if (k !in skip) rows += k.replace('_', ' ').uppercase() to fmtValue(v)
    if (p.hz > 0) rows += "FREQUENCY" to Devices.mhz(p.hz)
    rows += "HEARD" to "${f.presses.size} press${if (f.presses.size == 1) "" else "es"} · first ${Devices.clock(f.first)} · last ${Devices.clock(f.last)}"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = max(1, (maxWidth / d.dp(244f)).toInt())
        Column {
            for (chunk in rows.chunked(cols)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(14f))) {
                for ((a, b) in chunk) Column(Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = d.dp(5f)), horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalAlignment = Alignment.Top) {
                        Text(a, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.2.sp, modifier = Modifier.width(d.dp(92f)).padding(top = d.dp(2f)))
                        androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) {
                            Text(b, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f))
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line.copy(alpha = 0.6f)))
                }
                repeat(cols - chunk.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
