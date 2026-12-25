package com.rocketgod.mayhem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.crow.CrowFlash
import com.rocketgod.mayhem.core.crow.CrowLink
import com.rocketgod.mayhem.core.crow.EvilCrow
import com.rocketgod.mayhem.core.r433.ProtoPirate
import kotlinx.coroutines.launch

/**
 * The Evil Crow app: a self-contained home for the Evil Crow RF V2 (ESP32 + two CC1101 radios) running our CrowLink
 * firmware. It connects over USB serial on its own (not the SDR radio), and until an Evil Crow is connected it says so.
 * Once connected the header carries the firmware and both radios, and the work is split into tabs the same way the
 * other apps are: a dual-radio SIGNAL GEN (the two CC1101s run the same or different waveforms at once), CAPTURE (a
 * received burst opens as a decoded key in ProtoPirate), and a SCAN waterfall. Each tab stops its own radio when you
 * leave it, so transmit or receive is never left running behind your back. Flashing lives in the Firmware tool.
 */
private data class SigMode(val label: String, val token: String)

private val SIG_MODES = listOf(
    SigMode("OOK 650", "ook650"), SigMode("2-FSK 238", "2fsk238"), SigMode("2-FSK 476", "2fsk476"),
    SigMode("MSK", "msk"), SigMode("GFSK", "gfsk"), SigMode("Brute", "bruteforce"),
    SigMode("Sine", "sine"), SigMode("Square", "square"), SigMode("Sawtooth", "sawtooth"),
    SigMode("White", "whitenoise"), SigMode("Triangle", "triangle"), SigMode("Chirp", "chirp"),
    SigMode("Gaussian", "gaussian"), SigMode("Burst", "burst"),
)

private val EC_BANDS = listOf("315" to 315_000_000L, "433.92" to 433_920_000L, "868.35" to 868_350_000L, "915" to 915_000_000L)

private fun mhzToHz(mhz: String): Long = ((mhz.trim().toDoubleOrNull() ?: 0.0) * 1_000_000.0).toLong()

@Composable
fun EvilCrowScreen(accent: Color) {
    val ctx = LocalContext.current
    val link by EvilCrow.link.collectAsState()
    val status by EvilCrow.status.collectAsState()
    val l = link

    ScrollColumn(Modifier.fillMaxSize()) {
        if (l == null) {
            EcIdle(status) { EvilCrow.connect(ctx) }
            return@ScrollColumn
        }

        val d = rememberDims()
        val fw by l.fw.collectAsState()
        val radios by l.radios.collectAsState()
        val rxCount by l.rxCount.collectAsState()
        val crowStatus by l.status.collectAsState()
        var tab by rememberSaveable { mutableStateOf(0) }

        // ask the firmware who it is the moment the link appears
        LaunchedEffect(l) { l.ping() }
        // leaving the screen (or disconnecting) must never leave a radio transmitting or listening
        DisposableEffect(l) {
            onDispose { l.jamStop(0); l.jamStop(1); l.scanStop(0); l.stopRx() }
        }

        // ---- header: firmware and the two radios -------------------------------------------------------------
        Column(Modifier.fillMaxWidth().panel(accent).padding(d.dp(12f))) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("EVIL CROW", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 2.sp, modifier = Modifier.weight(1f))
                Lamp(if (radios.first && radios.second) "2 RADIOS" else if (radios.first || radios.second) "1 RADIO" else "LINK", accent)
            }
            Text("CrowLink ${fw.ifBlank { "…" }} · Radio A ${if (radios.first) "ok" else "off"} · Radio B ${if (radios.second) "ok" else "off"}",
                color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
            if (crowStatus.isNotBlank()) Text(crowStatus, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
            // firmware update: when the board runs an older CrowLink than the app hosts, offer to flash the new one
            val flashRun by CrowFlash.state.collectAsState()
            if (flashRun.busy || flashRun.ok != null) {
                Text(flashRun.message, color = if (flashRun.ok == false) Palette.danger else Palette.accent2, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(8f)))
            } else if (fw.isNotBlank() && CrowFlash.isOutdated(fw)) {
                Column(Modifier.padding(top = d.dp(10f))) {
                    Text("CrowLink ${CrowFlash.LATEST} is available, this board has $fw", color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(bottom = d.dp(6f)))
                    ActionButton("UPDATE CROWLINK", Palette.accent2, Modifier.fillMaxWidth()) { CrowFlash.flash(ctx, CrowFlash.Firmware.CROWLINK) }
                }
            }
            Box(Modifier.padding(top = d.dp(10f))) { ActionButton("DISCONNECT", Palette.muted, Modifier.fillMaxWidth()) {
                l.jamStop(0); l.jamStop(1); l.scanStop(0); l.stopRx(); EvilCrow.disconnect()
            } }
        }

        // ---- tabs, the same way the other apps are split -----------------------------------------------------
        Box(Modifier.padding(top = d.dp(10f))) {
            EcTabs(listOf("SIGNAL GEN", "CAPTURE", "SCAN", "PROTOPIRATE"), tab, accent, Modifier.fillMaxWidth().height(d.dp(42f))) { tab = it }
        }
        when (tab) {
            0 -> EcGenerator(l)
            1 -> EcCapture(l, rxCount, accent)
            2 -> EcScan(l, accent)
            else -> EcProtoPirate(accent)
        }
    }
}

/** No Evil Crow yet. */
@Composable
private fun EcIdle(status: String, onConnect: () -> Unit) {
    val d = rememberDims()
    val accent = Palette.accent
    Column(Modifier.fillMaxWidth().panel(accent).padding(d.dp(16f))) {
        Text("CONNECT AN EVIL CROW", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 2.sp)
        Text("Plug an Evil Crow RF V2 into the USB-OTG port. It needs our CrowLink firmware first, flash it in the Firmware tool, then come back here.",
            color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(8f)))
        if (status.isNotBlank()) Text(status, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(8f)))
        // a firmware update flashes through CrowFlash, which drops the link, so the write progress shows here too
        val flashRun by CrowFlash.state.collectAsState()
        if (flashRun.busy || flashRun.ok != null) Text(flashRun.message, color = if (flashRun.ok == false) Palette.danger else accent, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(8f)))
        Box(Modifier.padding(top = d.dp(12f))) { ActionButton("CONNECT", accent, Modifier.fillMaxWidth()) { onConnect() } }
    }
}

/**
 * The tab bar, built like the Wi-Fi app's: every label whole, the tabs share the row when they fit, and the bar
 * scrolls sideways (an edge glows while there is more) when they do not, never cutting a label.
 */
@Composable
private fun EcTabs(labels: List<String>, selected: Int, accent: Color, modifier: Modifier, onPick: (Int) -> Unit) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    var viewW by remember { mutableIntStateOf(0) }
    val gap = d.dp(3f)
    val outer = RoundedCornerShape(d.dp(12f)); val inner = RoundedCornerShape(d.dp(9f))
    val share = with(density) { ((viewW - 6.dp.toPx() - gap.toPx() * (labels.size - 1)) / labels.size).coerceAtLeast(0f).toDp() }
    Box(modifier.clip(outer).background(Palette.surface, outer).border(1.dp, Palette.line, outer).onSizeChanged { viewW = it.width }) {
        Row(Modifier.fillMaxHeight().scrollGlow(scroll, horizontal = true).horizontalScroll(scroll).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(gap)) {
            labels.forEachIndexed { i, labl ->
                val on = i == selected
                Box(Modifier.widthIn(min = share).fillMaxHeight().clip(inner).background(if (on) accent else Color.Transparent, inner)
                    .clickable { onPick(i) }.padding(horizontal = d.dp(10f), vertical = d.dp(8f)), contentAlignment = Alignment.Center) {
                    Text(labl, color = if (on) inkOn(accent) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 1.5.sp)
                }
            }
        }
    }
}

/** SIGNAL GEN tab: the two CC1101s, each its own waveform and frequency; both stop on air when you leave the tab. */
@Composable
private fun EcGenerator(l: CrowLink) {
    DisposableEffect(l) { onDispose { l.jamStop(0); l.jamStop(1) } }
    SigRadioCard(accent = Palette.danger, title = "RADIO A", onStart = { t, hz -> l.jam(0, t, hz) }, onStop = { l.jamStop(0) })
    SigRadioCard(accent = Palette.danger, title = "RADIO B", onStart = { t, hz -> l.jam(1, t, hz) }, onStop = { l.jamStop(1) })
    Note("The Signal Generator transmits on air. Use a dummy load or a cabled, attenuated path, radiating it where you are is almost certainly illegal.")
}

/** CAPTURE tab: listen on radio A; every burst opens in ProtoPirate as a decoded key. Receive stops on leaving. */
@Composable
private fun EcCapture(l: CrowLink, rxCount: Int, accent: Color) {
    val d = rememberDims()
    val scope = rememberCoroutineScope()
    DisposableEffect(l) { onDispose { l.stopRx() } }
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        EcHead("CAPTURE", "listen on radio A, fobs open in ProtoPirate", accent)
        var capFreq by remember { mutableStateOf("433.92") }
        var listening by remember { mutableStateOf(false) }
        var testResult by remember { mutableStateOf("") }
        SubLabelEc("Band")
        SegBar(EC_BANDS.map { it.first }, EC_BANDS.indexOfFirst { mhzToHz(capFreq) == it.second }, accent) { capFreq = "%.2f".format(EC_BANDS[it].second / 1e6) }
        Row(Modifier.fillMaxWidth().padding(top = d.gap), horizontalArrangement = Arrangement.spacedBy(d.gap), verticalAlignment = Alignment.CenterVertically) {
            TxField(capFreq, accent, "MHz", Modifier.weight(1f), Kb.DECIMAL) { capFreq = decimalOf(it) }
            if (!listening) ActionButton("▶ LISTEN", accent, Modifier.weight(1f)) { l.startRx(mhzToHz(capFreq)); listening = true }
            else ToggleBox("■ STOP", true, accent, Modifier.weight(1f)) { l.stopRx(); listening = false }
        }
        Text("$rxCount captured this session", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(6f)))
        Box(Modifier.padding(top = d.dp(6f))) {
            ActionButton("SELF-TEST", Palette.accent2, Modifier.fillMaxWidth()) {
                testResult = "Running the on-board self-test…"
                scope.launch { testResult = l.selfTest() }
            }
        }
        if (testResult.isNotBlank()) Text(testResult, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(6f)))
    }
}

/** SCAN tab: an RSSI sweep across the band on radio A, newest row on top, in the app's own waterfall colors. */
@Composable
private fun EcScan(l: CrowLink, accent: Color) {
    val d = rememberDims()
    var band by rememberSaveable { mutableStateOf(1) }
    var scanning by remember { mutableStateOf(false) }
    val rows = remember { mutableStateListOf<IntArray>() }
    val scanRow by l.scanRow.collectAsState()
    DisposableEffect(l) { onDispose { l.scanStop(0) } }
    LaunchedEffect(scanRow) { scanRow?.let { rows.add(0, it); while (rows.size > 64) rows.removeAt(rows.size - 1) } }
    val step = 200_000L; val n = 64
    val center = EC_BANDS[band].second
    val loHz = center - (n / 2) * step
    val hiHz = loHz + n * step
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        EcHead("SCAN", "RSSI sweep across the band, radio A", accent)
        SubLabelEc("Band, sub-GHz")
        SegBar(EC_BANDS.map { it.first }, band, accent) { band = it; if (scanning) { rows.clear(); l.scan(0, EC_BANDS[it].second - (n / 2) * step, step, n) } }
        Box(Modifier.padding(top = d.gap)) {
            if (!scanning) ActionButton("▶ START SCAN", accent, Modifier.fillMaxWidth()) {
                rows.clear(); l.scan(0, loHz, step, n); scanning = true
            } else ToggleBox("■ STOP", true, accent, Modifier.fillMaxWidth()) { l.scanStop(0); scanning = false }
        }
        ScanWaterfall(rows, Modifier.fillMaxWidth().height(d.dp(150f)).padding(top = d.dp(8f)))
        Row(Modifier.fillMaxWidth().padding(top = d.dp(4f))) {
            Text("%.1f".format(loHz / 1e6), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), textAlign = TextAlign.Start, modifier = Modifier.weight(1f))
            Text("%.2f MHz".format(center / 1e6), color = accent, fontFamily = Mono, fontSize = d.sp(9f), textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            Text("%.1f".format(hiHz / 1e6), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), textAlign = TextAlign.End, modifier = Modifier.weight(1f))
        }
        val peak = rows.firstOrNull()
        if (peak != null && peak.isNotEmpty()) {
            val ci = peak.indices.maxByOrNull { peak[it] } ?: 0
            Text("peak ${peak[ci]} dBm @ %.2f MHz".format((loHz + ci.toLong() * step) / 1e6),
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
        } else {
            Text("START SCAN sweeps ±6.4 MHz around the band", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
        }
    }
}

/** PROTOPIRATE tab: captures decode in the ProtoPirate app; this points there and jumps straight to it. */
@Composable
private fun EcProtoPirate(accent: Color) {
    val d = rememberDims()
    val fobs by ProtoPirate.list.collectAsState()
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        EcHead("PROTOPIRATE", "captured fobs decode here", accent)
        Text("Every burst the Evil Crow captures on radio A decodes in ProtoPirate as a car key, garage or gate remote, with its serial, button and rolling counter. Start LISTEN in the Capture tab, or open ProtoPirate and listen through the Crow from there.",
            color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(bottom = d.dp(8f)))
        Text("${fobs.size} remote${if (fobs.size == 1) "" else "s"} decoded so far", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(bottom = d.dp(8f)))
        ActionButton("OPEN PROTOPIRATE →", accent, Modifier.fillMaxWidth()) { Apps.open(MayhemApp.PROTOPIRATE) }
    }
}

/** One CC1101's signal generator: pick a waveform and a frequency, start and stop it on its own. */
@Composable
private fun SigRadioCard(accent: Color, title: String, onStart: (String, Long) -> Unit, onStop: () -> Unit) {
    val d = rememberDims()
    var mode by remember { mutableStateOf(0) }
    var freq by remember { mutableStateOf("433.92") }
    var running by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("⚡ $title", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            if (running) Lamp("ON AIR", accent, blink = true) else Lamp("IDLE", Palette.muted)
        }
        Text("signal generator · ${SIG_MODES.size} waveforms", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(2f), bottom = d.dp(6f)))
        SubLabelEc("Waveform")
        for (row in SIG_MODES.chunked(3)) {
            Row(Modifier.fillMaxWidth().padding(bottom = d.gap), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
                for (m in row) {
                    val idx = SIG_MODES.indexOf(m)
                    ToggleBox(m.label, idx == mode, accent, Modifier.weight(1f)) {
                        mode = idx
                        if (running) onStart(m.token, mhzToHz(freq))
                    }
                }
                repeat(3 - row.size) { Box(Modifier.weight(1f)) }
            }
        }
        SubLabelEc("Band")
        SegBar(EC_BANDS.map { it.first }, EC_BANDS.indexOfFirst { mhzToHz(freq) == it.second }, accent) { freq = "%.2f".format(EC_BANDS[it].second / 1e6) }
        Row(Modifier.fillMaxWidth().padding(top = d.gap), horizontalArrangement = Arrangement.spacedBy(d.gap), verticalAlignment = Alignment.CenterVertically) {
            TxField(freq, accent, "MHz", Modifier.weight(1f), Kb.DECIMAL) { freq = decimalOf(it) }
            if (!running) ActionButton("▶ START", accent, Modifier.weight(1f)) { onStart(SIG_MODES[mode].token, mhzToHz(freq)); running = true }
            else ToggleBox("■ STOP", true, accent, Modifier.weight(1f)) { onStop(); running = false }
        }
    }
}

/**
 * The scan waterfall, painted in the app's chosen waterfall palette (the same inferno/rainbow/skin ramp every other
 * waterfall uses) instead of a flat two-color fade, so it reads like the rest of the app. Newest row on top; each
 * cell is one channel's dBm mapped through the shared color lookup.
 */
@Composable
private fun ScanWaterfall(rows: List<IntArray>, modifier: Modifier) {
    val lut = remember(Waterfalls.palette) { Waterfalls.lut(Waterfalls.palette, Palette.paper, Palette.accent, Palette.accent2) }
    val base = Color(lut[0])
    val shape = RoundedCornerShape(10.dp)
    Box(modifier.clip(shape).border(1.dp, Palette.line, shape)) {
        Canvas(Modifier.fillMaxSize()) {
            if (rows.isEmpty()) { drawRect(base); return@Canvas }
            val cols = rows.maxOf { it.size }.coerceAtLeast(1)
            val cw = size.width / cols
            val rh = size.height / rows.size
            for ((ri, row) in rows.withIndex()) {
                for (ci in 0 until cols) {
                    val dbm = if (ci < row.size) row[ci] else -120
                    val t = ((dbm + 110f) / 90f).coerceIn(0f, 1f)
                    drawRect(Color(lut[(t * 255f).toInt().coerceIn(0, 255)]), topLeft = Offset(ci * cw, ri * rh), size = Size(cw + 0.5f, rh + 0.5f))
                }
            }
        }
    }
}

@Composable
private fun EcHead(title: String, sub: String, accent: Color) {
    val d = rememberDims()
    Text(title, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 1.sp)
    Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(2f), bottom = d.dp(6f)))
}

@Composable
private fun SubLabelEc(text: String) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(10f), bottom = d.dp(4f)))
}
