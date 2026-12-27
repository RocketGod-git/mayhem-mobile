package com.rocketgod.mayhem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.analyzer.Analyzer
import com.rocketgod.mayhem.core.analyzer.toSub
import com.rocketgod.mayhem.core.flipper.FlipperCapture
import com.rocketgod.mayhem.core.flipper.FlipperLink
import com.rocketgod.mayhem.core.flipper.FlipperPreset
import com.rocketgod.mayhem.R
import com.rocketgod.mayhem.core.flipper.FlipperZero
import kotlinx.coroutines.delay

/**
 * The Flipper Zero app: a thin portal for a Flipper Zero on the USB-OTG port, used as a sub-GHz radio front end the way
 * the Evil Crow is. Nothing here decodes on its own: the Flipper streams its CC1101's raw pulse timings and every
 * interval goes into ProtoPirate's own decoders, so a remote the Flipper's firmware cannot name still decodes. It says
 * plainly what one CC1101 can and cannot do, listens on one frequency, and hands any capture to Analyze or a .sub file.
 * With the Mayhem TPP companion running on the Flipper (installed on connect) it also takes FM (2-FSK) keys, shows the
 * radio's RSSI live, and every decode lands on the Flipper's own screen.
 */
private val FZ_BANDS = listOf("315" to 315_000_000L, "433.92" to 433_920_000L, "868.35" to 868_350_000L, "915" to 915_000_000L)

private fun fzHz(mhz: String): Long = ((mhz.trim().toDoubleOrNull() ?: 0.0) * 1_000_000.0).toLong()

/** A CC1101 tunes 300 to 348, 387 to 464 and 779 to 928 MHz. */
private fun fzInBand(hz: Long) = hz in 300_000_000L..348_000_000L || hz in 387_000_000L..464_000_000L || hz in 779_000_000L..928_000_000L

@Composable
fun FlipperScreen(accent: Color) {
    val ctx = LocalContext.current
    val link by FlipperZero.link.collectAsState()
    val status by FlipperZero.status.collectAsState()
    val l = link
    ScrollColumn(Modifier.fillMaxSize()) {
        if (l == null) { FzIdle(status, accent) { FlipperZero.connect(ctx) }; return@ScrollColumn }
        FzHeader(l, accent)
        FzCompanion(l, accent)
        FzListen(l, accent)
        FzAbilities(l, accent)
    }
}

/** No Flipper yet. */
@Composable
private fun FzIdle(status: String, accent: Color, onConnect: () -> Unit) {
    val d = rememberDims()
    Column(Modifier.fillMaxWidth().panel(accent).padding(d.dp(16f))) {
        Text("CONNECT A FLIPPER ZERO", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 2.sp)
        Text("Plug a Flipper Zero into the USB-OTG port with a data cable and it starts listening on its own. Any firmware works. Mayhem takes the raw signal from its radio and decodes it itself, so it can read remotes the Flipper cannot.",
            color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(8f)))
        if (status.isNotBlank()) Text(status, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(8f)))
        Box(Modifier.padding(top = d.dp(12f))) { ActionButton("CONNECT", accent, Modifier.fillMaxWidth()) { onConnect() } }
    }
}

@Composable
private fun FzHeader(l: FlipperLink, accent: Color) {
    val d = rememberDims()
    val info by l.info.collectAsState()
    val listening by l.listening.collectAsState()
    val i = info
    Column(Modifier.fillMaxWidth().panel(accent).padding(d.dp(12f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("FLIPPER ZERO", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            Lamp(if (listening) "RX" else "USB", if (listening) accent else Palette.ok, blink = listening)
        }
        val line = listOfNotNull(i?.name?.takeIf { it.isNotBlank() }, i?.firmware?.takeIf { it.isNotBlank() }, i?.hardware?.takeIf { it.isNotBlank() },
            i?.region?.takeIf { it.isNotBlank() }?.let { "region $it" }).joinToString(" · ")
        if (line.isNotBlank()) Text(line, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(4f)))
        Box(Modifier.padding(top = d.dp(10f))) { ActionButton("DISCONNECT", Palette.muted, Modifier.fillMaxWidth()) { FlipperZero.disconnect() } }
    }
}

/** The Mayhem TPP companion: TPP skull, what it is doing, and the CC1101's RSSI as a live trace. */
@Composable
private fun FzCompanion(l: FlipperLink, accent: Color) {
    val d = rememberDims()
    val on by l.companion.collectAsState()
    val note by l.companionNote.collectAsState()
    val rssi by l.rssi.collectAsState()
    val listening by l.listening.collectAsState()
    val trace = remember { mutableStateListOf<Int>() }
    LaunchedEffect(rssi) { rssi?.let { trace.add(it); if (trace.size > 90) trace.removeAt(0) } }
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            Image(painterResource(R.drawable.tpp_skull), "The Pirates Plunder", Modifier.size(d.dp(54f)))
            Column(Modifier.weight(1f)) {
                Text("MAYHEM TPP", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 2.sp)
                Text(when {
                    on -> "Running on the Flipper. FM keys, live RSSI, and every decode shows on its screen."
                    note.isNotBlank() -> note
                    else -> "Checking the Flipper"
                }, color = if (on) Palette.ink else Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(2f)))
            }
            if (on) Lamp(rssi?.let { "$it dBm" } ?: "TPP", accent, blink = listening)
        }
        val fb by l.screen.collectAsState()
        fb?.let { FzMirror(it, Modifier.fillMaxWidth().padding(top = d.dp(10f))) }
        if (on && trace.size > 1) {
            val ink = accent
            Canvas(Modifier.fillMaxWidth().height(d.dp(44f)).padding(top = d.dp(8f))) {
                // -110 dBm at the bottom, -30 at the top, newest on the right
                val n = 90
                val dx = size.width / (n - 1)
                val path = Path()
                val start = n - trace.size
                for ((k, v) in trace.withIndex()) {
                    val y = size.height * (1f - ((v + 110).coerceIn(0, 80) / 80f))
                    val x = (start + k) * dx
                    if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawLine(ink.copy(alpha = 0.25f), Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f))
                drawPath(path, ink, style = Stroke(width = 2.5f))
            }
        }
    }
}

/** The Flipper's own screen, live from the companion: its orange LCD, pixel for pixel. */
@Composable
private fun FzMirror(fb: ByteArray, modifier: Modifier) {
    val img = remember(fb) {
        val px = IntArray(128 * 64)
        for (y in 0 until 64) for (x in 0 until 128) {
            val on = (fb[x + 128 * (y / 8)].toInt() shr (y % 8)) and 1 == 1
            px[y * 128 + x] = if (on) 0xFF1A0E00.toInt() else 0xFFFF8C1A.toInt()
        }
        android.graphics.Bitmap.createBitmap(px, 128, 64, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
    Box(modifier.clip(shape).background(Color(0xFF1A1A1A)).padding(6.dp)) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(2f)) {
            drawImage(img, dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()), filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
        }
    }
}

@Composable
private fun FzListen(l: FlipperLink, accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val listening by l.listening.collectAsState()
    val rxHz by l.rxHz.collectAsState()
    val linkStatus by l.status.collectAsState()
    val caps by l.captures.collectAsState()
    val heard by l.heard.collectAsState()
    val tuned by FlipperZero.hz.collectAsState()
    val preset by FlipperZero.preset.collectAsState()
    val companion by l.companion.collectAsState()
    var mhz by rememberSaveable { mutableStateOf("%.2f".format(java.util.Locale.US, tuned / 1e6)) }
    var note by remember { mutableStateOf("") }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }.value
    // No LISTEN or STOP (owner: if connected it should just work): a connected Flipper is always receiving, on the band
    // picked here, into ProtoPirate, whichever screen is open.

    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("RECEIVING", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            if (listening) Lamp("%.2f MHz".format(java.util.Locale.US, rxHz / 1e6), accent, blink = true)
        }
        Text("remotes and car keys land in ProtoPirate", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.padding(top = d.dp(2f), bottom = d.dp(8f)))
        SegBar(FZ_BANDS.map { it.first }, FZ_BANDS.indexOfFirst { tuned == it.second }, accent) {
            mhz = "%.2f".format(java.util.Locale.US, FZ_BANDS[it].second / 1e6); note = ""
            FlipperZero.tune(FZ_BANDS[it].second)
        }
        // AM for most remotes, FM (2-FSK) for Ford, Kia, Hyundai, Honda and more; FM needs the companion on the Flipper
        // AUTO takes turns between AM and FM and stays on the one that decodes, so a key needs no choosing
        val presets = FlipperPreset.entries
        val auto by FlipperZero.auto.collectAsState()
        val live by l.preset.collectAsState()
        SegBar(listOf("AUTO") + presets.map { it.label }, if (auto) 0 else 1 + presets.indexOf(if (companion) preset else FlipperPreset.OOK650), accent, Modifier.padding(top = d.gap)) {
            if (it == 0) { note = ""; FlipperZero.setAuto(true); return@SegBar }
            val p = presets[it - 1]
            if (p != FlipperPreset.OOK650 && !companion) note = "AM 270 and FM need Mayhem TPP on the Flipper"
            else { note = ""; FlipperZero.setPreset(p) }
        }
        if (auto && companion) Text("AUTO is on ${live.label} now", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.padding(top = d.dp(4f)))
        Row(Modifier.fillMaxWidth().padding(top = d.gap), horizontalArrangement = Arrangement.spacedBy(d.gap), verticalAlignment = Alignment.CenterVertically) {
            TxField(mhz, accent, "MHz", Modifier.weight(1f), Kb.DECIMAL) { mhz = decimalOf(it) }
            ActionButton("TUNE", accent, Modifier.weight(1f)) {
                val hz = fzHz(mhz)
                if (!fzInBand(hz)) note = "A CC1101 tunes 300 to 348, 387 to 464 and 779 to 928 MHz"
                else { note = ""; FlipperZero.tune(hz) }
            }
        }
        val line = note.ifBlank { if (listening) "$heard burst${if (heard == 1) "" else "s"} heard since it connected" else linkStatus }
        if (line.isNotBlank()) Text(line, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(6f)))
        // only when a listen failed (a refusal, a fork whose CLI differs): try the same band again
        if (!listening) Box(Modifier.padding(top = d.dp(8f))) { ActionButton("TRY AGAIN", Palette.accent2, Modifier.fillMaxWidth()) { FlipperZero.tune(tuned) } }
        Box(Modifier.padding(top = d.dp(8f))) { ActionButton("OPEN PROTOPIRATE →", accent, Modifier.fillMaxWidth()) { Apps.open(MayhemApp.PROTOPIRATE) } }

        if (caps.isNotEmpty()) {
            Text("CAPTURES", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), letterSpacing = 1.5.sp, modifier = Modifier.padding(top = d.dp(12f), bottom = d.dp(4f)))
            for ((n, c) in caps.take(8).withIndex()) FzCaptureRow(c, n, now, accent,
                onAnalyze = {
                    Analyzer.import(fzName(c, n), toSub(c.pulses.toList(), c.hz.toDouble(), c.fsk, c.shiftHz).toByteArray())
                    // with no SDR the dial is only a label: hand Analyze the capture's own frequency, which it opens on
                    // (it opens on its default 433.92 otherwise). An SDR in use keeps its tuning.
                    if (!RadioStatus.connected) Apps.handoffHz = c.hz
                    Apps.open(MayhemApp.ANALYZER)
                },
                onSave = {
                    note = try {
                        val dir = java.io.File(ctx.getExternalFilesDir(null), "flipper"); dir.mkdirs()
                        val f = java.io.File(dir, fzName(c, n)); f.writeText(toSub(c.pulses.toList(), c.hz.toDouble(), c.fsk, c.shiftHz))
                        "Saved ${f.name} to ${dir.absolutePath}"
                    } catch (e: Exception) { "Could not save the .sub" }
                })
        } else if (listening) {
            Text("Listening on %.3f MHz. Press a remote near the Flipper.".format(java.util.Locale.US, rxHz / 1e6), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(10f)))
        }
    }
}

private fun fzName(c: FlipperCapture, n: Int) = "flipper-%.2fMHz-%d.sub".format(java.util.Locale.US, c.hz / 1e6, c.at / 1000 + n)

@Composable
private fun FzCaptureRow(c: FlipperCapture, n: Int, now: Long, accent: Color, onAnalyze: () -> Unit, onSave: () -> Unit) {
    val d = rememberDims()
    val ago = ((now - c.at) / 1000).coerceAtLeast(0)
    Row(Modifier.fillMaxWidth().padding(top = d.dp(6f)), horizontalArrangement = Arrangement.spacedBy(d.gap), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("%.2f MHz · %d pulses".format(java.util.Locale.US, c.hz / 1e6, c.pulses.size), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10.5f))
            Text(if (ago < 60) "${ago}s ago" else "${ago / 60}m ago", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
        ActionButton("ANALYZE", accent) { onAnalyze() }
        ActionButton("SAVE", Palette.muted) { onSave() }
    }
}

/** What one CC1101 can and cannot do, said plainly. */
@Composable
private fun FzAbilities(l: FlipperLink, accent: Color) {
    val d = rememberDims()
    val companion by l.companion.collectAsState()
    Column(Modifier.fillMaxWidth().padding(top = d.dp(10f)).panel(accent).padding(d.dp(12f))) {
        Text("WHAT IT CAN DO", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 2.sp, modifier = Modifier.padding(bottom = d.dp(6f)))
        FzAbility(true, "Receive remotes and car keys, decoded by ProtoPirate's own decoders, not the Flipper's")
        FzAbility(true, "Open any capture in Analyze for its fields, rolling code and checksum")
        FzAbility(true, "Tune 300 to 348, 387 to 464 and 779 to 928 MHz")
        FzAbility(false, "One radio, so one frequency at a time")
        if (companion) FzAbility(true, "AM and FM (2-FSK) keys, with Mayhem TPP on the Flipper")
        if (companion) FzAbility(true, "Live RSSI, and each decode shows on the Flipper's screen")
        FzAbility(false, "No IQ spectrum, its CC1101 is not an SDR")
        FzAbility(false, "No raw IQ, it reports pulse timings")
        if (!companion) FzAbility(false, "AM (OOK) only without Mayhem TPP, it installs on connect for Momentum, Unleashed and official firmware")
        FzAbility(false, "Transmit and Bluetooth are not here yet")
    }
}

@Composable
private fun FzAbility(can: Boolean, text: String) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().padding(vertical = d.dp(3f)), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text(if (can) "✓" else "✗", color = if (can) Palette.ok else Palette.danger, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
        Text(text, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10.5f), modifier = Modifier.weight(1f))
    }
}
