package com.rocketgod.mayhem.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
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
import com.rocketgod.mayhem.core.Tx
import com.rocketgod.mayhem.core.crow.EvilCrow
import com.rocketgod.mayhem.core.r433.BrandLogos
import com.rocketgod.mayhem.core.r433.Devices
import com.rocketgod.mayhem.core.r433.ProtoPirate
import com.rocketgod.mayhem.core.r433.ProtoPirate.Btn
import com.rocketgod.mayhem.core.r433.ProtoPirate.CheckState
import com.rocketgod.mayhem.core.r433.ProtoPirate.Fob
import com.rocketgod.mayhem.core.r433.ProtoPirate.Kind
import com.rocketgod.mayhem.core.r433.ProtoPirate.Seg
import com.rocketgod.mayhem.core.r433.fmtValue
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * ProtoPirate: one list of every remote heard and decoded on the sub-GHz bands - car key fobs, Security+ 1.0/2.0
 * garage remotes, KeeLoq gate/garage/alarm remotes, and the fixed-code remotes. No tabs: filters at the top only
 * narrow the list (search, kind, saved, heard now). Each tag's emblem is the brand (a maker logo, lettered fallback)
 * and its outline the kind. SAVE keeps a remote on this device (pinned at the top), EMULATE sends the next press with
 * its counter stepped on, through the app's Transmit gate. Saved remotes export / import as Flipper .sub files, and
 * OPEN FILE decodes a .sub (key or RAW) into the list. The map plots where each capture was heard. Twin of the web
 * app's protopirate-ui.ts. Receive only unless the user emulates.
 */

private val pp: Color get() = Palette.accent2
private val ppRed: Color get() = Palette.danger
private val ppOk: Color get() = Palette.ok

private fun segColor(k: Seg): Color = when (k) {
    Seg.SYNC -> Color(0xFF8FA3C7); Seg.SERIAL -> Color(0xFF4C9DFF); Seg.BUTTON -> Color(0xFFFFAF00); Seg.COUNTER -> Color(0xFF3DDC84)
    Seg.HOP -> Color(0xFFB28CFF); Seg.CRC -> Color(0xFFFF7AC6); Seg.DATA -> Color(0xFF5B6678)
}

@Composable
fun ProtoPirateScreen(accent: Color) {
    val d = rememberDims()
    val spec by SdrEngine.spectrum.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val live by ProtoPirate.list.collectAsState()
    val rep by Devices.proc.report.collectAsState()
    val hop by ProtoPirate.hop.collectAsState()
    val txOn by Tx.enabled.collectAsState()
    val connected = RadioStatus.connected
    // An Evil Crow on the USB port is a sub-GHz receiver in its own right: ProtoPirate can listen through it even with
    // no SDR radio. Its captures already decode into this same list (CrowLink feeds ProtoPirate.openSub), so here we
    // only drive its receive and show it as the source.
    val crow by EvilCrow.link.collectAsState()
    var crowListen by remember { mutableStateOf(false) }
    var crowBand by rememberSaveable { mutableStateOf(1) }
    // A Flipper Zero is one more such receiver: its rx_raw stream runs through ProtoPirate's own decoders
    // (ProtoPirate.liveStream), never the Flipper's, so remotes its firmware cannot name still land here.
    val flip by com.rocketgod.mayhem.core.flipper.FlipperZero.link.collectAsState()
    val flipListen = flip?.listening?.collectAsState()?.value == true
    val flipHz by com.rocketgod.mayhem.core.flipper.FlipperZero.hz.collectAsState()
    val flipHeard = flip?.heard?.collectAsState()?.value ?: 0
    var paused by remember { mutableStateOf<List<Fob>?>(null) }
    val fobs = paused ?: live
    var sel by rememberSaveable { mutableStateOf<String?>(null) }
    var emuKey by remember { mutableStateOf<String?>(null) }
    var full by remember { mutableStateOf(false) }
    var mapOn by rememberSaveable { mutableStateOf(false) }
    // filters
    var query by rememberSaveable { mutableStateOf("") }
    var fKind by rememberSaveable { mutableStateOf<Kind?>(null) }
    var fSaved by rememberSaveable { mutableStateOf(false) }
    var fLive by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }.value

    LaunchedEffect(hop) { while (hop) { delay(ProtoPirate.HOP_MS); ProtoPirate.hopNext() } }
    // never leave the Evil Crow receiving after the screen is gone
    DisposableEffect(crow) { onDispose { if (crowListen) crow?.stopRx() } }
    // Listening through the Crow with no SDR: both CC1101s are receiving (A OOK, B FSK) and neither is an SDR, so there
    // is no spectrum to draw. The SDR waterfall would sit empty, so it is left out until an SDR is connected. The same
    // goes for a Flipper (one CC1101).
    val crowOnly = (crowListen && crow != null || flipListen) && !connected
    // with no SDR the Flipper is the radio: the dial and the band tiles show and set its frequency
    val viaFlipper = flipListen && !connected
    val dialHz = if (viaFlipper) flipHz else freq
    val pickBand: (Long) -> Unit = { hz -> if (viaFlipper) com.rocketgod.mayhem.core.flipper.FlipperZero.tune(hz) else ProtoPirate.pickFreq(hz) }

    // Back out of the open card, the same order the web backs out of it: emulate, then the detail, then the map.
    BackHandler(enabled = emuKey != null || sel != null || mapOn) {
        when {
            emuKey != null -> emuKey = null
            sel != null -> sel = null
            else -> mapOn = false
        }
    }

    val ctx = LocalContext.current
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file.sub"
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (text != null) status = "ProtoPirate: " + ProtoPirate.openSub(text, name)
        } catch (e: Exception) { status = "ProtoPirate: could not open file" }
    }
    fun exportSaved() {
        val saved = fobs.filter { it.saved }
        if (saved.isEmpty()) { status = "ProtoPirate: no saved remotes to export"; return }
        try {
            val dir = java.io.File(ctx.getExternalFilesDir(null), "protopirate"); dir.mkdirs()
            for (f in saved) java.io.File(dir, ProtoPirate.exportFileName(f)).writeText(ProtoPirate.keySub(f, freq))
            status = "ProtoPirate: exported ${saved.size} .sub to ${dir.absolutePath}"
        } catch (e: Exception) { status = "ProtoPirate: export failed" }
    }

    val onPreview: (Float?) -> Unit = { f -> Tuning.previewHz = f?.let { spanHz(freq, SdrEngine.currentRate(), it) } }
    val onTune: (Float) -> Unit = { frac -> SdrEngine.tune(spanHz(freq, SdrEngine.currentRate(), frac)) }
    val wf = waterfallOn(MayhemApp.PROTOPIRATE, phoneDefault = true)
    val onWaterfall = { Apps.setWaterfall(MayhemApp.PROTOPIRATE, !wf) }

    @Composable
    fun filters(modifier: Modifier) {
        FilterRow(fobs, query, fKind, fSaved, fLive, modifier,
            onQuery = { query = it }, onKind = { fKind = it }, onSaved = { fSaved = !fSaved }, onLive = { fLive = !fLive },
            onOpen = { opener.launch(arrayOf("*/*")) }, onExport = { exportSaved() })
    }
    @Composable
    fun stage(modifier: Modifier) {
        PPStage(filtered(fobs, query, fKind, fSaved, fLive, now), fobs.isEmpty(), sel, emuKey, now, freq, txOn, mapOn, modifier,
            onSel = { sel = it }, onSave = { ProtoPirate.toggleSave(it) }, onEmu = { emuKey = it; sel = it }, onEmuClose = { emuKey = null },
            onMap = { mapOn = !mapOn }, onFull = { full = true }, onStatus = { status = it },
            onSub = { f -> try { val dir = java.io.File(ctx.getExternalFilesDir(null), "protopirate"); dir.mkdirs(); java.io.File(dir, ProtoPirate.exportFileName(f)).writeText(ProtoPirate.keySub(f, freq)); status = "ProtoPirate: saved ${ProtoPirate.exportFileName(f)} to ${dir.absolutePath}" } catch (e: Exception) { status = "ProtoPirate: .sub failed" } })
    }

    AdaptivePane(
        share = true, noVisual = !wf || crowOnly,
        slimVisual = if (d.wide) null else d.dp(130f),
        face = {
            FreqCard(accent, tag = "PROTOPIRATE", title = "CAR FOBS · GARAGE · GATE · ROLLING CODES",
                freq = dialHz, meter = level / 40f, left = "SIGNAL +%.0f dB".format(level), right = if (rep.span > 0) "${rep.followed} bursts followed" else "listening",
                lamp = {
                    when {
                        hop -> Lamp("HOPPING", Palette.accent2, blink = true)
                        fobs.isNotEmpty() -> Lamp("${fobs.size} HEARD", Palette.ok)
                        crowListen && !connected -> Lamp("VIA EVIL CROW", Palette.accent2, blink = true)
                        flipListen && !connected -> Lamp("VIA FLIPPER", Palette.accent2, blink = true)
                        else -> Lamp("LISTENING", Palette.accent2, blink = true)
                    }
                },
                footer = { FobCluster(live, connected || crowListen || flipListen,
                    if (flipListen && flipHeard > 0) "$flipHeard burst${if (flipHeard == 1) "" else "s"} heard via Flipper, none decoded yet" else null) })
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
            val tiles = ProtoPirate.BANDS.map { (label, hz) -> label.split(" · ").let { Tile(it[0], it.getOrElse(1) { "MHz" }, dialHz == hz) } }
            if (d.wide) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { TileRow(tiles, accent, width = 84.dp) { pickBand(ProtoPirate.BANDS[it].second) } }
                ToggleBox("HOP", hop, accent, Modifier.fillMaxHeight()) { ProtoPirate.setHop(!hop) }
                ToggleBox(if (paused != null) "RESUME" else "PAUSE", paused != null, accent, Modifier.fillMaxHeight()) { paused = if (paused == null) live else null }
            } else {
                TileRow(tiles, accent, width = 84.dp) { pickBand(ProtoPirate.BANDS[it].second) }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    ToggleBox("HOP", hop, accent, Modifier.weight(1f).heightIn(min = 44.dp)) { ProtoPirate.setHop(!hop) }
                    ToggleBox(if (paused != null) "RESUME" else "PAUSE", paused != null, accent, Modifier.weight(1f).heightIn(min = 44.dp)) { paused = if (paused == null) live else null }
                }
            }
            val cl = crow
            if (cl != null) {
                val cs = RoundedCornerShape(d.dp(10f))
                Column(Modifier.fillMaxWidth().clip(cs).background(pp.copy(alpha = 0.07f)).border(1.dp, pp.copy(alpha = 0.5f), cs)
                    .padding(horizontal = d.dp(10f), vertical = d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                        Text("EVIL CROW", color = pp, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.5.sp)
                        Text(if (crowListen) "listening on ${ProtoPirate.BANDS[crowBand].first}" else "receive fobs on the Evil Crow's radio",
                            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.weight(1f))
                        if (crowListen) Lamp("RX", pp, blink = true)
                    }
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                        ProtoPirate.BANDS.forEachIndexed { i, b ->
                            Chip(b.first.split(" · ")[0], crowBand == i) { crowBand = i; if (crowListen) cl.startRx(b.second) }
                        }
                    }
                    ActButton(if (crowListen) "■ STOP EVIL CROW" else "▶ LISTEN VIA EVIL CROW", crowListen, true) {
                        if (crowListen) { cl.stopRx(); crowListen = false } else { cl.startRx(ProtoPirate.BANDS[crowBand].second); crowListen = true }
                    }
                }
            }
            val fl = flip
            if (fl != null) {
                // A connected Flipper is always receiving (no LISTEN button); this row picks its band and shows what it
                // hears, so a burst no decoder knows still shows the radio is working.
                val fs = RoundedCornerShape(d.dp(10f))
                val fStatus by fl.status.collectAsState()
                val heard by fl.heard.collectAsState()
                val fCaps by fl.captures.collectAsState()
                val lastAgo = fCaps.firstOrNull()?.let { ((now - it.at) / 1000).coerceAtLeast(0) }
                Column(Modifier.fillMaxWidth().clip(fs).background(pp.copy(alpha = 0.07f)).border(1.dp, pp.copy(alpha = 0.5f), fs)
                    .padding(horizontal = d.dp(10f), vertical = d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                        Text("FLIPPER ZERO", color = pp, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.5.sp)
                        Text(if (flipListen) "receiving on %.2f MHz".format(java.util.Locale.US, flipHz / 1e6) else fStatus.ifBlank { "connecting" },
                            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.weight(1f))
                        if (flipListen) Lamp("RX", pp, blink = true)
                    }
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                        ProtoPirate.BANDS.forEach { b ->
                            Chip(b.first.split(" · ")[0], flipHz == b.second) { com.rocketgod.mayhem.core.flipper.FlipperZero.tune(b.second) }
                        }
                    }
                    if (flipListen) Text(
                        when {
                            heard == 0 -> "Nothing heard yet. Press a remote near the Flipper."
                            fobs.isEmpty() -> "$heard burst${if (heard == 1) "" else "s"} heard, last ${lastAgo ?: 0}s ago, none a remote ProtoPirate knows. Open one in Analyze from the Flipper Zero app."
                            else -> "$heard burst${if (heard == 1) "" else "s"} heard, last ${lastAgo ?: 0}s ago"
                        }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    else ActButton("TRY AGAIN", false, true) { com.rocketgod.mayhem.core.flipper.FlipperZero.tune(flipHz) }
                }
            }
            filters(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.fillMaxWidth().clickable { status = "" })
        }
        FullWindow({ full = true }, Modifier.fillMaxWidth().weight(1f)) { stage(Modifier.fillMaxSize()) }
    }
    if (full) FullscreenPanel("PROTOPIRATE · ${fobs.size} REMOTE${if (fobs.size == 1) "" else "S"}", pp, onClose = { full = false }) {
        filters(Modifier.fillMaxWidth().padding(bottom = d.dp(6f)))
        stage(Modifier.fillMaxWidth().weight(1f))
    }
}

private fun filtered(all: List<Fob>, query: String, fKind: Kind?, fSaved: Boolean, fLive: Boolean, now: Long): List<Fob> {
    val q = query.trim().lowercase()
    var list = all
    if (fKind != null) list = list.filter { it.kind == fKind }
    if (fSaved) list = list.filter { it.saved }
    if (fLive) list = list.filter { now - it.last < 15_000 }
    if (q.isNotEmpty()) list = list.filter { ("${it.make} ${it.model} ${it.id} ${it.kind.word}").lowercase().contains(q) }
    return list.sortedWith(compareByDescending<Fob> { it.saved }.thenByDescending { it.last })
}

// ------------------------------------------------------------------------------------------------ the filters row

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterRow(fobs: List<Fob>, query: String, fKind: Kind?, fSaved: Boolean, fLive: Boolean, modifier: Modifier,
                      onQuery: (String) -> Unit, onKind: (Kind?) -> Unit, onSaved: () -> Unit, onLive: () -> Unit, onOpen: () -> Unit, onExport: () -> Unit) {
    val d = rememberDims()
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        // search
        val shape = RoundedCornerShape(d.dp(9f))
        Box(Modifier.widthIn(min = d.dp(150f)).weight(1f).heightIn(min = d.dp(34f)).clip(shape).background(Color.Black.copy(alpha = 0.25f)).border(1.dp, Palette.line, shape)
            .padding(horizontal = d.dp(9f)), contentAlignment = Alignment.CenterStart) {
            BasicTextField(query, onQuery, textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f)), singleLine = true,
                cursorBrush = Brush.verticalGradient(listOf(pp, pp)), modifier = Modifier.fillMaxWidth())
            if (query.isEmpty()) Text("search brand, serial, model", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
        }
        // kind seg
        val kinds: List<Pair<Kind?, String>> = listOf(null to "ALL", Kind.CAR to "CAR", Kind.GARAGE to "GARAGE", Kind.GATE to "GATE")
        Row(Modifier.height(IntrinsicSize.Min).clip(shape).border(1.dp, Palette.line, shape)) {
            for ((k, labl) in kinds) {
                val on = fKind == k
                Text(labl, color = if (on) Color.Black else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 0.8.sp, softWrap = false,
                    modifier = Modifier.background(if (on) pp else Color.Transparent).clickable { onKind(k) }.padding(horizontal = d.dp(9f), vertical = d.dp(7f)))
            }
        }
        Chip("SAVED", fSaved, onSaved); Chip("HEARD NOW", fLive, onLive)
        Chip("OPEN FILE", false, onOpen); Chip("EXPORT", false, onExport)
    }
}

@Composable
private fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(9f))
    Text(label, color = if (on) Color.Black else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 0.8.sp, softWrap = false,
        modifier = Modifier.clip(shape).background(if (on) pp else Color.Black.copy(alpha = 0.25f)).border(1.dp, if (on) pp else Palette.line, shape).clickable { onClick() }.padding(horizontal = d.dp(10f), vertical = d.dp(7f)))
}

// ------------------------------------------------------------------------------------------------ the fob cluster (face)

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

private val KIND_PATH: Map<Kind, String> = mapOf(
    Kind.CAR to "M3 13l1.6-4.2A2 2 0 0 1 6.5 7.5h11a2 2 0 0 1 1.9 1.3L21 13v4.5h-2.2M5.2 17.5H3V13h18M5.7 17.5a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0 -3.6 0M14.7 17.5a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0 -3.6 0",
    Kind.GARAGE to "M3 20V9l9-5 9 5v11M6 20v-7h12v7M6 16h12",
    Kind.GATE to "M3 20V8h18v12M3 12h18M7 8V5M11 8V5M15 8V5M19 8V5M7 20v-8M11 20v-8M15 20v-8",
)
private val kindPaths = HashMap<Kind, Path>()

@Composable
private fun KindIcon(k: Kind, c: Color, size: Float) {
    val d = rememberDims()
    Canvas(Modifier.size(d.dp(size))) {
        val path = kindPaths.getOrPut(k) { PathParser().parsePathString(KIND_PATH.getValue(k)).toPath() }
        val s = this.size.minDimension / 24f
        scale(s, s, pivot = Offset.Zero) { drawPath(path, c, style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    }
}

private fun btnColor(b: Btn): Color = when (b) { Btn.PANIC -> ppRed; Btn.OTHER -> Palette.muted; else -> pp }

@Composable
private fun FobCluster(fobs: List<Fob>, connected: Boolean, idleNote: String? = null) {
    val d = rememberDims()
    val last by ProtoPirate.lastPress.collectAsState()
    val flash = remember { Animatable(0f) }
    LaunchedEffect(last?.second) { if (last != null) { flash.snapTo(1f); flash.animateTo(0f, tween(1600)) } }
    val top = fobs.firstOrNull()
    val topPress = top?.presses?.lastOrNull()
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f))) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
        Row(Modifier.fillMaxWidth().padding(top = d.dp(10f)), horizontalArrangement = Arrangement.spacedBy(d.dp(if (d.wide) 14f else 10f)), verticalAlignment = Alignment.CenterVertically) {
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
                    Text(if (top != null && topPress != null) "${top.make} · ${top.id.ifEmpty { top.model }}" else idleNote ?: "no press yet",
                        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(d.dp(18f))) {
                    Stat("${fobs.size}", "REMOTES HEARD")
                    Stat("${fobs.sumOf { it.presses.size }}", "PRESSES")
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                    TellTale("LISTENING", ppOk, connected)
                    TellTale("PRESS", pp, last != null, glow = flash.value)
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

@Composable
private fun PPStage(fobs: List<Fob>, allEmpty: Boolean, sel: String?, emuKey: String?, now: Long, freq: Long, txOn: Boolean, mapOn: Boolean, modifier: Modifier,
                    onSel: (String?) -> Unit, onSave: (String) -> Unit, onEmu: (String) -> Unit, onEmuClose: () -> Unit,
                    onMap: () -> Unit, onFull: () -> Unit, onStatus: (String) -> Unit, onSub: (Fob) -> Unit) {
    val d = rememberDims()
    Box(modifier) {
        if (mapOn && d.wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Box(Modifier.weight(1f)) { FobList(fobs, allEmpty, sel, now, onSel, onSave, onEmu) }
                Box(Modifier.weight(1f).clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) { PPMap(fobs, sel, onSel) }
            }
        } else if (mapOn) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) { PPMap(fobs, sel, onSel) }
        } else {
            FobList(fobs, allEmpty, sel, now, onSel, onSave, onEmu)
        }
        // map toggle corner, left of the full-screen corner
        MapCorner(mapOn, Modifier.align(Alignment.TopEnd).padding(top = d.dp(6f), end = d.dp(42f)), onMap)

        val picked = fobs.firstOrNull { it.key == sel }
        if (picked != null && !mapOn) FobDetail(picked, now, freq, txOn, Modifier.fillMaxWidth(), onClose = { onSel(null) }, onSave = onSave, onEmu = onEmu, onSub = onSub)
        val emu = fobs.firstOrNull { it.key == emuKey }
        if (emu != null) EmulatePanel(emu, freq, txOn, onClose = onEmuClose, onStatus = onStatus)
    }
}

@Composable
private fun MapCorner(mapOn: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val d = rememberDims()
    val cs = RoundedCornerShape(d.dp(8f))
    Box(modifier.size(d.dp(30f)).clip(cs).background(Palette.surface.copy(alpha = 0.9f)).border(1.dp, Palette.line, cs).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Text(if (mapOn) "LIST" else "MAP", color = pp, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(7.5f), letterSpacing = 0.5.sp)
    }
}

@Composable
private fun FobList(fobs: List<Fob>, allEmpty: Boolean, sel: String?, now: Long, onSel: (String?) -> Unit, onSave: (String) -> Unit, onEmu: (String) -> Unit) {
    val d = rememberDims()
    when {
        allEmpty -> EmptyState("protopirate", Modifier.fillMaxSize().panel(), pp, note = ProtoPirate.ABOUT)
        fobs.isEmpty() -> EmptyState("protopirate", Modifier.fillMaxSize().panel(), pp, title = "Nothing matches these filters",
            tips = listOf("Clear the search or widen the kind, or turn off SAVED / HEARD NOW"))
        else -> LazyVerticalGrid(GridCells.Adaptive(d.dp(260f)), Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            item(span = { GridItemSpan(maxLineSpan) }) { Caption("${fobs.size} REMOTE${if (fobs.size == 1) "" else "S"} · ${if (fobs.any { it.saved }) "SAVED PINNED · " else ""}NEWEST FIRST") }
            items(fobs, key = { it.key }) { f -> KeyTag(f, now, sel == f.key, { onSel(if (sel == f.key) null else f.key) }, { onSave(f.key) }, { onEmu(f.key) }) }
        }
    }
}

@Composable
private fun Caption(text: String) {
    val d = rememberDims()
    Box(Modifier.fillMaxWidth().height(d.dp(36f)).padding(start = d.dp(4f), end = d.dp(80f)), contentAlignment = Alignment.CenterStart) {
        Text(text, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(9f), letterSpacing = 1.8.sp, softWrap = false)
    }
}

private val Oval: Shape = GenericShape { s, _ -> addOval(Rect(Offset.Zero, s)) }
private val logoPaths = HashMap<String, Path>()

/** The brand emblem: the real maker logo (brand color) when we have one, else the lettered oval badge. */
@Composable
private fun Emblem(make: String, big: Boolean = false) {
    val d = rememberDims()
    val logo = BrandLogos.of(make)
    if (logo != null) {
        val fill = Color(logo.hex.toInt())
        val sz = d.dp(if (big) 34f else 24f)
        Box(Modifier.size(sz), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(sz)) {
                val path = logoPaths.getOrPut(logo.path) { PathParser().parsePathString(logo.path).toPath() }
                val s = size.minDimension / 24f
                scale(s, s, pivot = Offset.Zero) { drawPath(path, fill) }
            }
        }
        return
    }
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

@Composable
private fun ActButton(label: String, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(9f))
    val c = if (!enabled) Palette.muted.copy(alpha = 0.5f) else if (on) Color.Black else pp
    Text(label, color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), letterSpacing = 0.8.sp, softWrap = false,
        modifier = Modifier.clip(shape).background(if (on) pp else Color.Black.copy(alpha = 0.25f)).border(1.dp, if (!enabled) Palette.line else pp.copy(alpha = 0.6f), shape)
            .then(if (enabled) Modifier.clickable { onClick() } else Modifier).padding(horizontal = d.dp(10f), vertical = d.dp(7f)))
}

/** One remote as a key tag: the brand logo emblem, the kind outline, serial, button, counter, the SAVE / EMULATE acts. */
@Composable
private fun KeyTag(f: Fob, now: Long, selected: Boolean, onClick: () -> Unit, onSave: () -> Unit, onEmu: () -> Unit) {
    val d = rememberDims()
    val p = f.presses.last()
    val age = now - f.last
    val live = age < 15_000
    val flash = max(0f, 1 - age / 2500f)
    val rep = f.presses.any { it.repeat }
    val emu = remember(f.key, f.presses.size, f.saved) { ProtoPirate.emulator(f) }
    val shape = RoundedCornerShape(topStart = d.dp(30f), bottomStart = d.dp(30f), topEnd = d.dp(12f), bottomEnd = d.dp(12f))
    val edge = when { selected -> pp; rep -> ppRed.copy(alpha = 0.6f); f.saved -> pp.copy(alpha = 0.5f); else -> pp.copy(alpha = 0.18f + 0.7f * flash) }
    Box(Modifier.fillMaxWidth().alpha(if (live) 1f else 0.85f).raised(shape, elevation = 4.dp)
        .background(Brush.horizontalGradient(0f to pp.copy(alpha = 0.08f + 0.18f * flash), 0.6f to Color.Transparent))
        .border(if (selected) 2.dp else 1.dp, edge, shape).clickable { onClick() }
        .padding(start = d.dp(40f), end = d.dp(12f), top = d.dp(10f), bottom = d.dp(10f))) {
        Box(Modifier.align(Alignment.CenterStart).offset(x = -d.dp(27f)).size(d.dp(16f)).background(Palette.paper, CircleShape)
            .border(2.dp, Palette.muted.copy(alpha = 0.55f), CircleShape))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(7f))) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Emblem(f.make)
                Text(f.model, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp, modifier = Modifier.weight(1f))
                if (f.saved) Text("★", color = pp, fontFamily = Mono, fontSize = d.sp(12f))
                KindIcon(f.kind, Palette.muted.copy(alpha = 0.8f), 18f)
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
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                ActButton(if (f.saved) "★ SAVED" else "☆ SAVE", f.saved, true, onSave)
                ActButton("⇈ EMULATE", false, emu.ok, onEmu)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row {
                    Text("${f.presses.size} press${if (f.presses.size == 1) "" else "es"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    if (rep) Text(" · COUNTER REPEATED", color = ppRed, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f))
                    if (f.places.isNotEmpty()) Text(" · ${f.places.size} place${if (f.places.size == 1) "" else "s"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                }
                if (p.hz > 0) Text(Devices.mhz(p.hz), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ the readout

private val DashShape: Shape = GenericShape { s, _ -> addRoundRect(RoundRect(Rect(Offset.Zero, s), CornerRadius(s.width * 0.5f, s.height * 0.34f))) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FobDetail(f: Fob, now: Long, freq: Long, txOn: Boolean, modifier: Modifier, onClose: () -> Unit, onSave: (String) -> Unit, onEmu: (String) -> Unit, onSub: (Fob) -> Unit) {
    val d = rememberDims()
    val p = f.presses.last()
    val reps = f.presses.filter { it.repeat }.mapNotNull { it.counter }.distinct()
    val emu = remember(f.key, f.presses.size, f.saved) { ProtoPirate.emulator(f) }
    val shape = RoundedCornerShape(d.dp(16f))
    val scroll = rememberScrollState()
    LaunchedEffect(f.key) { scroll.scrollTo(0) }
    Column(modifier.clip(shape).background(Brush.verticalGradient(listOf(lerpC(Color(0xFF121826), pp, 0.06f), Color(0xFF090C13))))
        .border(1.5.dp, pp.copy(alpha = 0.7f), shape).verticalScroll(scroll).padding(start = d.dp(14f), end = d.dp(14f), top = d.dp(12f), bottom = d.dp(14f))) {
        Row(Modifier.fillMaxWidth().padding(end = d.dp(36f)), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Box(Modifier.align(Alignment.CenterVertically)) { Emblem(f.make, big = true) }
                Column(Modifier.widthIn(min = d.dp(120f)).align(Alignment.CenterVertically)) {
                    Text(f.id.ifEmpty { f.model }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f), letterSpacing = 1.5.sp)
                    Text("${f.model} · ${f.kind.word} · ${agoText(now - f.last)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                }
                Box(Modifier.align(Alignment.CenterVertically)) { CheckChip(p.check) }
            }
            val cs = RoundedCornerShape(d.dp(10f))
            Box(Modifier.size(d.dp(30f)).clip(cs).background(Palette.surface).border(1.dp, Palette.line, cs).clickable { onClose() }, contentAlignment = Alignment.Center) {
                Text("✕", color = Palette.ink, fontSize = d.sp(12f))
            }
        }
        Spacer(Modifier.height(d.dp(8f)))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            ActButton(if (f.saved) "★ SAVED" else "☆ SAVE", f.saved, true) { onSave(f.key) }
            ActButton("⇈ EMULATE", false, emu.ok) { onEmu(f.key) }
            ActButton("⇩ .SUB", false, true) { onSub(f) }
        }
        if (!emu.ok) Text("EMULATE off: ${emu.reason}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.padding(top = d.dp(4f)))
        Spacer(Modifier.height(d.dp(8f)))
        if (reps.isNotEmpty()) {
            val ws = RoundedCornerShape(d.dp(10f))
            Column(Modifier.fillMaxWidth().padding(bottom = d.dp(10f)).clip(ws).background(ppRed.copy(alpha = 0.12f)).border(1.dp, ppRed.copy(alpha = 0.6f), ws)
                .padding(horizontal = d.dp(11f), vertical = d.dp(9f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                Text("COUNTER ${reps.joinToString(", ")} HEARD ON TWO PRESSES", color = ppRed, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10.5f), letterSpacing = 1.4.sp)
                Text("A fob steps its counter on every press and never sends one twice. A repeat means a replayed or recorded signal, or a misread frame: compare the rolling codes below.",
                    color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(15f))
            }
        }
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
        if (f.places.isNotEmpty()) Section("HEARD AT") { Places(f) }
        Section("READOUT") { Readout(f) }
    }
}

@Composable
private fun Places(f: Fob) {
    val d = rememberDims()
    Column(verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        for (pl in f.places.asReversed()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("%.5f, %.5f".format(java.util.Locale.US, pl.lat, pl.lon), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10.5f))
            Text(Devices.clock(pl.t), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        }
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

@Composable
private fun Readout(f: Fob) {
    val d = rememberDims()
    val p = f.presses.last()
    val rows = ArrayList<Pair<String, String>>()
    rows += "MAKE" to f.make; rows += "KIND" to f.kind.word; rows += "PROTOCOL" to f.model; rows += "SERIAL" to f.id.ifEmpty { "none sent" }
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

// ------------------------------------------------------------------------------------------------ EMULATE panel

private val ppAmber: Color = Color(0xFFE2A33C)

/**
 * The EMULATE card, built to read like the receiver's detail readout: a tag header (brand emblem, big serial or model,
 * the "model · KIND · NEXT PRESS" subline and the check chip), the fob face itself as the button picker (the same fob
 * graphic and lit glow the RX face uses, showing only the buttons that protocol supports; a keypad of lit tiles for
 * remotes with no 4-button fob), the odometer drums rolling to the counter the next press will send, the rolling /
 * fixed tell-tale with NEEDS RADIO, and SEND NEXT PRESS. Sending still hands off to Transmit's gate; nothing goes on
 * air from here. Twin of the web app's openEmulate / emuFaceHtml.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmulatePanel(f: Fob, freq: Long, txOn: Boolean, onClose: () -> Unit, onStatus: (String) -> Unit) {
    val d = rememberDims()
    val emu = remember(f.key, f.presses.size) { ProtoPirate.emulator(f) }
    val rolling = remember(f.key) { ProtoPirate.isRolling(f) }
    val choices = remember(f.key, f.presses.size) { ProtoPirate.buttonChoices(f) }
    val heard = remember(f.key, f.presses.size) { ProtoPirate.lastButtonValue(f) }
    val isFob = f.kind == Kind.CAR && choices.size > 1
    val cur = remember(f.key, f.presses.size) { ProtoPirate.lastCounter(f) }
    val hasCounter = cur != null
    val next = (cur ?: 0L) + 1
    var picked by remember(f.key) { mutableStateOf(choices.firstOrNull { it.value == heard }?.value ?: choices.firstOrNull()?.value ?: 0) }
    var localStatus by remember(f.key) { mutableStateOf("") }
    val p = f.presses.lastOrNull()
    val txReason = if (!txOn) "transmit is switched off in Settings" else ""
    val canSend = emu.ok && txReason.isEmpty()
    val shape = RoundedCornerShape(d.dp(16f))
    // the picker lights the chosen button the way RX lights the last press: a one-shot glow on each pick
    val pickFlash = remember { Animatable(0f) }
    LaunchedEffect(picked) { pickFlash.snapTo(1f); pickFlash.animateTo(0f, tween(600)) }
    // the drums roll from the current counter to the one the next press will send
    var drumTarget by remember(f.key) { mutableStateOf(if (hasCounter) cur else null) }
    LaunchedEffect(f.key) { if (rolling && hasCounter) drumTarget = next }
    // a dim scrim, then the card centered; same gradient and accent border as the RX readout
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { onClose() }, contentAlignment = Alignment.Center) {
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxWidth(if (d.wide) 0.62f else 0.94f).heightIn(max = d.dp(640f)).clip(shape)
            .background(Brush.verticalGradient(listOf(lerpC(Color(0xFF121826), pp, 0.06f), Color(0xFF090C13))))
            .border(1.5.dp, pp.copy(alpha = 0.7f), shape).clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) {}
            .verticalScroll(scroll).padding(d.dp(14f)), verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            // header: the tag readout
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    Box(Modifier.align(Alignment.CenterVertically)) { Emblem(f.make, big = true) }
                    Column(Modifier.widthIn(min = d.dp(120f)).align(Alignment.CenterVertically)) {
                        Text(f.id.ifEmpty { f.model }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(21f), letterSpacing = 1.5.sp)
                        Text("${f.model} · ${f.kind.word} · NEXT PRESS", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                    }
                    if (p != null) Box(Modifier.align(Alignment.CenterVertically)) { CheckChip(p.check) }
                }
                val cs = RoundedCornerShape(d.dp(10f))
                Box(Modifier.size(d.dp(28f)).clip(cs).background(Palette.surface).border(1.dp, Palette.line, cs).clickable { onClose() }, contentAlignment = Alignment.Center) { Text("✕", color = Palette.ink, fontSize = d.sp(11f)) }
            }
            // rolling codes keep the desync warning; fixed codes get the replay note
            if (rolling) {
                val ws = RoundedCornerShape(d.dp(10f))
                Column(Modifier.fillMaxWidth().clip(ws).background(ppRed.copy(alpha = 0.12f)).border(1.dp, ppRed.copy(alpha = 0.6f), ws).padding(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                    Text("⚠ ROLLING CODE, THIS MAY DESYNC THE REMOTE", color = ppRed, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10.5f), letterSpacing = 1.sp)
                    Text("Sending the next press steps the counter on. If the real receiver does not hear this press, the real fob can be a step behind and may need several presses, or a re-sync, before it works again. Only do this with a receiver you own.",
                        color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f), lineHeight = d.sp(14f))
                }
            } else {
                Text("A fixed-code remote repeats the same code, so emulating it is a replay, with no counter to step.", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
            }
            // the fob face: the picker on the left, the drums and tell-tales on the right
            Row(Modifier.fillMaxWidth().padding(top = d.dp(2f)), horizontalArrangement = Arrangement.spacedBy(d.dp(if (d.wide) 14f else 10f)), verticalAlignment = Alignment.CenterVertically) {
                if (isFob) EmuFobBody(choices, picked, pickFlash.value) { picked = it }
                else EmuPad(choices, picked, pickFlash.value) { picked = it }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    Column(verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                        SmallLabel(if (rolling && hasCounter) "NEXT COUNTER" else "COUNTER")
                        Drums(drumTarget, small = false)
                        Text(if (rolling && hasCounter) "steps $cur to $next" else if (hasCounter) "$cur, sent as heard" else "fixed code, no counter",
                            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                        TellTale(if (rolling) "ROLLING" else "FIXED", if (rolling) ppRed else ppAmber, true)
                        TellTale("NEEDS RADIO", pp, false)
                    }
                }
            }
            val statusText = when {
                localStatus.isNotEmpty() -> localStatus
                !emu.ok -> emu.reason
                txReason.isNotEmpty() -> txReason
                else -> "ready to hand to Transmit, ${emu.protocol} at ${Devices.mhz(freq)}, sending needs a HackRF or radio"
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                Text(statusText, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.weight(1f))
                val sshape = RoundedCornerShape(d.dp(10f))
                Text("⇈ SEND NEXT PRESS", color = if (canSend) Color.Black else Palette.muted.copy(alpha = 0.5f), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 0.8.sp, softWrap = false,
                    modifier = Modifier.clip(sshape).background(if (canSend) pp else Color.Black.copy(alpha = 0.25f)).border(1.dp, if (canSend) pp else Palette.line, sshape)
                        .then(if (canSend) Modifier.clickable {
                            val counter = ((ProtoPirate.lastCounter(f) ?: 0L) + 1).toInt()
                            when (val built = ProtoPirate.buildPress(f, picked, counter)) {
                                is ProtoPirate.Build.Err -> localStatus = built.reason
                                is ProtoPirate.Build.Ok -> {
                                    ProtoPirate.emulate(built.tx, freq, built.protocol)
                                    localStatus = "handed to Transmit, ${built.protocol}, press REPLAY there to send"
                                    onStatus("ProtoPirate emulate: ${built.protocol} queued to Transmit (counter $counter)")
                                }
                            }
                        } else Modifier).padding(horizontal = d.dp(12f), vertical = d.dp(8f)))
            }
        }
    }
}

/** The fob graphic as the picker: the ring and body of the RX face, the supported buttons laid out in rows of two. */
@Composable
private fun EmuFobBody(choices: List<ProtoPirate.BtnChoice>, picked: Int, flash: Float, onPick: (Int) -> Unit) {
    val d = rememberDims()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(d.dp(26f)).border(d.dp(3f), Palette.muted.copy(alpha = 0.7f), CircleShape))
        val body = RoundedCornerShape(topStart = d.dp(26f), topEnd = d.dp(26f), bottomStart = d.dp(34f), bottomEnd = d.dp(34f))
        Column(Modifier.offset(y = -d.dp(6f)).width(d.dp(104f)).clip(body)
            .background(Brush.linearGradient(listOf(Color(0xFF20283A), Color(0xFF0D121C))))
            .border(1.dp, Palette.line, body).padding(horizontal = d.dp(8f), vertical = d.dp(10f)),
            verticalArrangement = Arrangement.spacedBy(d.dp(7f))) {
            for (row in choices.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(7f))) {
                for (c in row) EmuFobButton(c, Modifier.weight(1f), c.value == picked, if (c.value == picked) flash else 0f) { onPick(c.value) }
            }
        }
    }
}

/** One fob-face button, the RX FobButton look plus a tap and the picked glow. */
@Composable
private fun EmuFobButton(c: ProtoPirate.BtnChoice, modifier: Modifier, lit: Boolean, flash: Float, onClick: () -> Unit) {
    val d = rememberDims()
    val hue = if (c.btn == Btn.PANIC) ppRed else pp
    val base = if (c.btn == Btn.PANIC) androidx.compose.ui.graphics.lerp(Palette.muted, ppRed, 0.55f) else Palette.muted
    val col = androidx.compose.ui.graphics.lerp(if (lit) hue else base, Color.White, flash)
    val shape = RoundedCornerShape(d.dp(12f))
    Column(modifier.offset(y = (flash * 1f).dp).clip(shape).clickable { onClick() }
        .background(Brush.verticalGradient(listOf(androidx.compose.ui.graphics.lerp(Color(0xFF252E42), hue, (if (lit) 0.45f else 0f) + 0.3f * flash), Color(0xFF161C2A))))
        .border(1.dp, if (lit) hue.copy(alpha = 0.45f + 0.55f * flash) else Color.Black.copy(alpha = 0.5f), shape)
        .padding(top = d.dp(6f), bottom = d.dp(4f)), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        BtnIcon(c.btn, col, 18f)
        Text(c.label, color = col, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(6.5f), letterSpacing = 0.8.sp, softWrap = false)
    }
}

/** Garage, gate, Security+ and fixed remotes with no 4-button fob: their own buttons as a keypad of lit tiles. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmuPad(choices: List<ProtoPirate.BtnChoice>, picked: Int, flash: Float, onPick: (Int) -> Unit) {
    val d = rememberDims()
    FlowRow(Modifier.widthIn(max = d.dp(150f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        for (c in choices) {
            val lit = c.value == picked
            val fl = if (lit) flash else 0f
            val hue = if (c.btn == Btn.PANIC) ppRed else pp
            val col = androidx.compose.ui.graphics.lerp(if (lit) hue else Palette.ink, Color.White, fl)
            val shape = RoundedCornerShape(d.dp(10f))
            Row(Modifier.clip(shape).clickable { onPick(c.value) }
                .background(Brush.verticalGradient(listOf(androidx.compose.ui.graphics.lerp(Color(0xFF252E42), hue, (if (lit) 0.45f else 0f) + 0.3f * fl), Color(0xFF161C2A))))
                .border(1.dp, if (lit) hue.copy(alpha = 0.45f + 0.55f * fl) else Palette.line, shape)
                .padding(horizontal = d.dp(11f), vertical = d.dp(8f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                BtnIcon(c.btn, col, 16f)
                Text(c.label, color = col, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), softWrap = false)
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ the map

@Composable
private fun PPMap(fobs: List<Fob>, sel: String?, onSel: (String?) -> Unit) {
    val items = remember(fobs, sel) {
        fobs.mapNotNull { f ->
            val pl = f.places.lastOrNull() ?: return@mapNotNull null
            val logo = BrandLogos.of(f.make)
            GeoItem(f.key, pl.lat, pl.lon, f.make, GeoItem.Kind.DEVICE, color = logo?.hex?.toInt(), alpha = if (f.saved) 1f else 0.9f)
        }
    }
    GeoMapView(items, pp, Modifier.fillMaxSize(), home = com.rocketgod.mayhem.core.Geo.lastKnownPos(), selected = sel,
        start = mapStart(com.rocketgod.mayhem.core.Geo.lastKnownPos()), fitPins = true,
        emptyTitle = if (fobs.isEmpty()) "No places yet" else "", emptySub = "Captures plot here when location is allowed.",
        onPick = { onSel(it) })
}
