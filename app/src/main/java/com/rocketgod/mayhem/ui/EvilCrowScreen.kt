package com.rocketgod.mayhem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.crow.EvilCrow
import kotlinx.coroutines.launch

/**
 * The Evil Crow app: a self-contained home for the Evil Crow RF V2 (ESP32 + two CC1101 radios) running our CrowLink
 * firmware. It connects over USB serial on its own (not the SDR radio), and until an Evil Crow is connected it says so.
 * Once connected it carries the functional sub-apps the web Evil Crow app has: a dual-radio Signal Generator (the two
 * CC1101s run the same or different waveforms at once), Capture (a received burst opens as a decoded key in
 * ProtoPirate), and a Scan waterfall. Flashing CrowLink lives in the Firmware tool, not here.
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
        val scope = rememberCoroutineScope()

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
            Text("CrowLink ${fw.ifBlank { "…" }} · Radio A ${if (radios.first) "ok" else "—"} · Radio B ${if (radios.second) "ok" else "—"}",
                color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
            if (crowStatus.isNotBlank()) Text(crowStatus, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
            Box(Modifier.padding(top = d.dp(10f))) { ActionButton("DISCONNECT", Palette.muted, Modifier.fillMaxWidth()) {
                l.jamStop(0); l.jamStop(1); l.scanStop(0); l.stopRx(); EvilCrow.disconnect()
            } }
        }

        // ---- Signal Generator: the two CC1101s, each its own waveform and frequency --------------------------
        SigRadioCard(accent = Palette.danger, title = "RADIO A", onStart = { t, hz -> l.jam(0, t, hz) }, onStop = { l.jamStop(0) })
        SigRadioCard(accent = Palette.danger, title = "RADIO B", onStart = { t, hz -> l.jam(1, t, hz) }, onStop = { l.jamStop(1) })

        // ---- Capture: a received burst opens in ProtoPirate as a decoded key ---------------------------------
        Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
            EcHead("CAPTURE", "listen on radio A · fobs open in ProtoPirate", accent)
            var capFreq by remember { mutableStateOf("433.92") }
            var listening by remember { mutableStateOf(false) }
            var testResult by remember { mutableStateOf("") }
            SubLabelEc("Band")
            SegBar(EC_BANDS.map { it.first }, EC_BANDS.indexOfFirst { mhzToHz(capFreq) == it.second }, accent) { capFreq = EC_BANDS[it].second.let { hz -> "%.2f".format(hz / 1e6) } }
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

        // ---- Scan: an RSSI sweep across the band, newest row on top ------------------------------------------
        Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
            EcHead("SCAN", "RSSI sweep · radio A", accent)
            var band by remember { mutableStateOf(1) }
            var scanning by remember { mutableStateOf(false) }
            val rows = remember { mutableStateListOf<IntArray>() }
            val scanRow by l.scanRow.collectAsState()
            LaunchedEffect(scanRow) { scanRow?.let { rows.add(0, it); while (rows.size > 48) rows.removeAt(rows.size - 1) } }
            SubLabelEc("Band · sub-GHz")
            SegBar(EC_BANDS.map { it.first }, band, accent) { band = it }
            Box(Modifier.padding(top = d.gap)) {
                if (!scanning) ActionButton("▶ START SCAN", accent, Modifier.fillMaxWidth()) {
                    rows.clear()
                    val center = EC_BANDS[band].second; val step = 200_000L; val n = 64
                    l.scan(0, center - (n / 2) * step, step, n); scanning = true
                } else ToggleBox("■ STOP", true, accent, Modifier.fillMaxWidth()) { l.scanStop(0); scanning = false }
            }
            ScanWaterfall(rows, accent, Modifier.fillMaxWidth().height(d.dp(140f)).padding(top = d.dp(8f)))
        }

        Note("The Signal Generator transmits on air. Use a dummy load or a cabled, attenuated path — radiating it where you are is almost certainly illegal.")
    }
}

/** No Evil Crow yet. */
@Composable
private fun EcIdle(status: String, onConnect: () -> Unit) {
    val d = rememberDims()
    val accent = Palette.accent
    Column(Modifier.fillMaxWidth().panel(accent).padding(d.dp(16f))) {
        Text("CONNECT AN EVIL CROW", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 2.sp)
        Text("Plug an Evil Crow RF V2 into the USB-OTG port. It needs our CrowLink firmware first — flash it in the Firmware tool, then come back here.",
            color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(8f)))
        if (status.isNotBlank()) Text(status, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(8f)))
        Box(Modifier.padding(top = d.dp(12f))) { ActionButton("CONNECT", accent, Modifier.fillMaxWidth()) { onConnect() } }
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

@Composable
private fun ScanWaterfall(rows: List<IntArray>, accent: Color, modifier: Modifier) {
    val base = Palette.panel
    Canvas(modifier) {
        if (rows.isEmpty()) return@Canvas
        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
        val cw = size.width / cols
        val rh = size.height / rows.size
        for ((ri, row) in rows.withIndex()) {
            for (ci in 0 until cols) {
                val dbm = if (ci < row.size) row[ci] else -120
                val t = ((dbm + 110f) / 80f).coerceIn(0f, 1f)
                drawRect(lerp(base, accent, t), topLeft = Offset(ci * cw, ri * rh), size = Size(cw + 0.5f, rh + 0.5f))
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
