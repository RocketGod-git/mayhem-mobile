package com.rocketgod.mayhem.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.Signal
import com.rocketgod.mayhem.desktop.usb.DesktopHackRf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The desktop receiver, the phone's receiver screen laid out for a wide window: the same GLASS palette, the same
 * monospace instrument voice, the same spectrum pane over the same Inferno waterfall, and the same raised panels.
 * Everything it draws comes from [SdrEngine]'s public flows and everything it moves goes through its public calls;
 * the transport is [DesktopHackRf], started on its own thread like the Android driver runs on its own.
 */
@Composable
fun ReceiverScreen() {
    val status = remember { MutableStateFlow("No HackRF session. Attach a HackRF One (WinUSB) and connect.") }
    // One state for the transport, so the button can never disagree with the thread: IDLE, OPENING (bring-up in
    // flight), OPEN (a session is streaming). The driver reports its own bring-up and streaming lines to [status].
    val session = remember { MutableStateFlow(Session.IDLE) }
    // Which way the session ended: a STOP the user asked for, or the transport stopping on its own (it says why).
    val stopRequested = remember { AtomicBoolean(false) }
    // True while a STOP is waiting for the transport to confirm it: while set, the driver's own status lines
    // cannot dislodge the "stopping…" line, and a watchdog bounds how long that line can stay up.
    val stopPending = remember { MutableStateFlow(false) }
    val statusText by status.collectAsState()
    val sessionNow by session.collectAsState()
    val stopPendingNow by stopPending.collectAsState()
    // The engine's own marker that IQ is flowing: the session is open as soon as the engine says so, even when the
    // driver's status callback never ran (SdrEngine.setActive(true) is wrapped in runCatching in the transport).
    val active by SdrEngine.active.collectAsState()
    val liveSession = if (active) Session.OPEN else sessionNow

    val kind by Radio.kind.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val rate by SdrEngine.rateHz.collectAsState()
    val offset by SdrEngine.offsetHz.collectAsState()
    val mode by SdrEngine.mode.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val health by SdrEngine.rxHealth.collectAsState()
    val scale by SdrEngine.specScale.collectAsState()
    val spectrum by SdrEngine.spectrum.collectAsState()
    val signals by SdrEngine.signals.collectAsState()
    val lna by SdrEngine.radioLna.collectAsState()
    val vga by SdrEngine.radioVga.collectAsState()
    val amp by SdrEngine.radioAmp.collectAsState()
    val squelch by SdrEngine.squelchDb.collectAsState()
    val muted by SdrEngine.muted.collectAsState()
    // The demod output gain has a setter but no flow of its own in SdrEngine (a private field that starts at 1), so
    // the window keeps the readout here, at the engine's own 100 %, and every step hands the engine the same number.
    // It lives above the wide/narrow split so resizing the window never loses it. This is the speaker side gain, not
    // the radio's LNA / VGA in the GAIN panel.
    var volume by remember { mutableIntStateOf(100) }

    // The click-time guards: the switch's label and its decision share one composition snapshot ([liveSession]),
    // and these re-read the live values so a click that raced a state change is an idempotent no-op.
    fun liveSessionNow(): Session = if (SdrEngine.active.value) Session.OPEN else session.value

    fun connect() {
        if (liveSessionNow() != Session.IDLE) return
        // The engine already holds the dial (start-up configure) and carries it to the transport through syncDriver:
        // configuring again here would throw an in-span tuning offset away (configure() zeroes _offsetHz).
        session.value = Session.OPENING
        stopRequested.set(false)
        stopPending.value = false
        // Ordering: clear the driver's abort latch here, before t.start(); an abort after that must stay latched.
        DesktopHackRf.prepare()
        status.value = "HackRF: opening…"
        // The launch boundary is narrow: the worker's catch only sees what runs inside the thread, so a thread that
        // cannot be created or started is handled here instead of stranding the session in OPENING.
        try {
            val t = Thread({
                try {
                    // While a stop is pending, the driver's intermediate lines cannot overwrite "stopping…".
                    DesktopHackRf.start { s -> if (!stopPending.value) status.value = s }
                } catch (e: Exception) {
                    val detail = "${e.javaClass.name}: ${e.message}"
                    appLog("HackRF start failed: $detail\n${e.stackTraceToString()}")
                    status.value = "HackRF: ${e.javaClass.simpleName.ifEmpty { e.javaClass.name }}${e.message?.let { ": $it" } ?: ""}"
                } finally {
                    // Order matters: leave the STOP state first, then settle the line. A session the user stopped says so;
                    // a bring-up that failed keeps the driver's own line, which already says why.
                    session.value = Session.IDLE
                    stopPending.value = false
                    if (!DesktopHackRf.running) Radio.attached(Radio.Kind.NONE)
                    if (stopRequested.get()) status.value = "HackRF: stopped — attach a HackRF One (WinUSB) and connect."
                }
            }, "desktop-hackrf")
            // Not a daemon: closing the window aborts, and the JVM then waits for start()'s finally to switch RX off and
            // release libusb instead of killing it mid-transfer.
            t.isDaemon = false
            t.start()
        } catch (e: Throwable) {
            val cls = e.javaClass.simpleName.ifEmpty { e.javaClass.name }
            appLog("HackRF thread launch failed: ${e.javaClass.name}: ${e.message}\n${e.stackTraceToString()}")
            session.value = Session.IDLE
            Radio.attached(Radio.Kind.NONE)
            status.value = "HackRF: could not start the receiver thread ($cls${e.message?.let { ": $it" } ?: ""})"
        }
    }

    fun stop() {
        // OPENING is stoppable too: the driver honours the abort latch before bring-up and in the RX loop, so a stuck
        // open can always be ended.
        if (liveSessionNow() == Session.IDLE) return
        stopRequested.set(true)
        stopPending.value = true
        DesktopHackRf.abort()
        status.value = "HackRF: stopping…"
    }

    // A receiver with no radio attached still has a dial: the engine is configured once at start-up, so the frequency,
    // rate and gain controls move the readouts before CONNECT, and the session opens on what the window shows.
    LaunchedEffect(Unit) {
        if (!SdrEngine.listening() && !DesktopHackRf.running) {
            // loadGains() already restored the saved dial; configuring the transport's default here would throw it away.
            val dial = if (SdrEngine.radioFreqHz > 0) SdrEngine.radioFreqHz else DesktopHackRf.targetFreqHz
            // setRate() keeps no preference in core, so the window remembers the chosen rate through the engine's
            // existing key-value seam ([SdrEngine.savedLong]/[SdrEngine.saveLong]) instead of a core change.
            val savedRate = SdrEngine.savedLong(RATE_KEY)
            SdrEngine.configure(
                SdrEngine.Mode.NFM,
                dial,
                if (savedRate > 0) savedRate.toInt() else DesktopHackRf.targetRateHz,
                DesktopHackRf.ovrLnaDb,
                DesktopHackRf.ovrVgaDb,
                DesktopHackRf.ovrAmp != 0,
                null,
            )
        }
    }

    // The rate the window opens on, kept for the next launch: every path that moves the radio's rate (the presets and
    // the zoom ladder) lands in this flow, so one effect covers them all.
    LaunchedEffect(rate) { if (rate > 0) SdrEngine.saveLong(RATE_KEY, rate.toLong()) }

    // A STOP the transport never confirms must not leave the window saying "stopping…" forever: eight seconds in,
    // the watchdog names the way out. Keying the effect on the flag cancels the wait the moment the worker's
    // finally confirms the stop by clearing it.
    LaunchedEffect(stopPendingNow) {
        if (!stopPendingNow) return@LaunchedEffect
        delay(8_000)
        if (stopPending.value) {
            appLog("HackRF stop not confirmed after 8 s (session=${session.value}, running=${DesktopHackRf.running})")
            status.value = "HackRF: stop not confirmed — close the window to abort"
        }
    }

    Box(Modifier.fillMaxSize()) {
        // The phone's ground sits behind every pane: the same navy, the same two drifting colour fields.
        GlassGround()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // The phone stacks everything; a wide window puts the controls beside the spectrum instead.
            val wide = maxWidth >= 1000.dp
            Column(Modifier.fillMaxSize()) {
                DeviceBar(
                    status = statusText,
                    kind = kind,
                    freq = freq,
                    offset = offset,
                    rate = rate,
                    mode = mode,
                    level = level,
                    session = liveSession,
                    wide = wide,
                    // The label and the decision are the same snapshot, so the switch can never do the opposite
                    // of what it says; connect()/stop() re-check the live values and stay idempotent.
                    onToggle = { if (liveSession == Session.IDLE) connect() else stop() },
                )
                if (wide) {
                    Row(
                        Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SpectrumPane(
                            Modifier.weight(1f).fillMaxHeight(),
                            spectrum, scale, freq, rate, offset, mode, level, health, signals, active,
                        )
                        ControlStrip(
                            Modifier.width(320.dp).fillMaxHeight(),
                            rate, mode, level, health, lna, vga, amp, signals.size,
                            squelch, muted, volume,
                            onVolume = { pct -> volume = pct; SdrEngine.setAppGain(pct / 100f) },
                        )
                    }
                } else {
                    Column(
                        Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SpectrumPane(
                            Modifier.weight(1f).fillMaxWidth(),
                            spectrum, scale, freq, rate, offset, mode, level, health, signals, active,
                        )
                        ControlStrip(
                            Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            rate, mode, level, health, lna, vga, amp, signals.size,
                            squelch, muted, volume,
                            onVolume = { pct -> volume = pct; SdrEngine.setAppGain(pct / 100f) },
                        )
                    }
                }
            }
        }
    }
}

// ---- the device bar ----------------------------------------------------------------------------------------------

/** The desktop transport's three states: nothing attached, bring-up in flight, a session streaming. */
private enum class Session { IDLE, OPENING, OPEN }

/** Identity, the transport status, the two readouts that matter every second, and the one switch. */
@Composable
private fun DeviceBar(
    status: String,
    kind: Radio.Kind,
    freq: Long,
    offset: Int,
    rate: Int,
    mode: SdrEngine.Mode,
    level: Float,
    session: Session,
    wide: Boolean,
    onToggle: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .glassPane(shape = RoundedCornerShape(Glass.rCard))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Wide: identity, the two constant readouts, the radio, and the switch, one line. Narrow: the identity keeps
        // its line and the transport controls get their own, so a small window can never push the switch off the pane.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "MAYHEM DESKTOP",
                    color = Glass.ink,
                    fontFamily = Mono,
                    fontWeight = FontWeight.Black,
                    fontSize = 15.sp,
                    letterSpacing = 3.sp,
                )
                Text(
                    status,
                    color = Glass.muted,
                    fontFamily = Mono,
                    fontSize = 9.5.sp,
                    letterSpacing = 1.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (wide) {
                Readout("RATE", fmtMsps(rate))
                Spacer(Modifier.width(18.dp))
                Readout("MODE", mode.name)
                Spacer(Modifier.width(18.dp))
                RadioChip(kind)
                Spacer(Modifier.width(14.dp))
                SwitchButton(session = session, onToggle = onToggle)
            }
        }
        if (!wide) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioChip(kind)
                Spacer(Modifier.width(14.dp))
                SwitchButton(session = session, onToggle = onToggle)
            }
        }
        // The frequency readout spans the bar, as it does across the phone's receiver screen: digits, then the level.
        FreqReadout(
            accent = Palette.accent,
            hz = freq + offset,
            level = level,
            big = wide,
            onCentre = { SdrEngine.recentre() },
        )
    }
}

@Composable
private fun Readout(label: String, value: String, accent: Color = Glass.ink) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 9.sp, letterSpacing = 2.sp)
        Text(value, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    }
}

/** What the engine has attached, said plainly: the phone's radio label in the header. */
@Composable
private fun RadioChip(kind: Radio.Kind) {
    val text = if (kind == Radio.Kind.NONE) "NO RADIO" else "${kind.name}  ${Radio.label}"
    Text(
        text,
        color = if (kind == Radio.Kind.NONE) Glass.muted else Glass.ink,
        fontFamily = Mono,
        fontWeight = FontWeight.Bold,
        fontSize = 9.5.sp,
        letterSpacing = 1.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .glassCtl(shape = RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** The one switch: lit to stop a live session or abort one still opening, plainly inert only when nothing is attached. */
@Composable
private fun SwitchButton(session: Session, onToggle: () -> Unit) {
    val (label, tint, enabled) = when (session) {
        Session.OPEN -> Triple("STOP", Palette.danger, true)
        // Bring-up can be aborted: the STOP stays live while the transport opens, so a stuck open can always be ended.
        Session.OPENING -> Triple("STOP", Palette.accent, true)
        else -> Triple("CONNECT HACKRF", Palette.accent, true)
    }
    Text(
        label,
        color = if (enabled) Glass.litInk else Glass.muted,
        fontFamily = Mono,
        fontWeight = FontWeight.Black,
        fontSize = 11.5.sp,
        letterSpacing = 2.sp,
        modifier = Modifier
            .then(if (enabled) Modifier.lit(tint) else Modifier.glassCtl(edge = Palette.line))
            .clickable(enabled = enabled) { onToggle() }
            .padding(horizontal = 18.dp, vertical = 11.dp),
    )
}

// ---- the spectrum pane and its waterfall --------------------------------------------------------------------------

/**
 * The waterfall over the live spectrum, drawn the way `ui/Waterfall.kt` draws it: the Inferno history filling the pane
 * and fading into the spectrum's floor, a dB grid against the noise floor, the accent fill and line, the amber peak
 * hold, and the frequency ruler under it.
 */
@Composable
private fun SpectrumPane(
    modifier: Modifier,
    spectrum: FloatArray,
    scale: Pair<Float, Float>,
    freq: Long,
    rate: Int,
    offset: Int,
    mode: SdrEngine.Mode,
    level: Float,
    health: String,
    signals: List<Signal>,
    active: Boolean,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = Palette.muted, fontSize = 9.sp, fontFamily = Mono, letterSpacing = 0.5.sp)
    val fillPath = remember { Path() }
    val linePath = remember { Path() }
    val holdPath = remember { Path() }
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.paper)
            .border(1.dp, Palette.line, RoundedCornerShape(12.dp)),
    ) {
        val wPx = with(density) { maxWidth.toPx() }
        val hPx = with(density) { maxHeight.toPx() }
        val axisH = with(density) { 22.dp.toPx() }
        // one pixel column per screen pixel, as on the phone: the spectrum is never smoother than the screen. The
        // width is quantised to 64-px steps so a drag holds the history key steady instead of rebuilding the ring
        // per pixel step, and the ring never grows past the phone's pixel budget, rows shrinking first.
        val cols = ((wPx.roundToInt() / 64).coerceAtLeast(1) * 64).coerceIn(64, 8192)
        val bodyPx = (hPx - axisH).coerceAtLeast(80f)
        // the history is as tall as the pane can show, in the same 64-px steps, and never past the pixel budget
        val rows = min((max(8f, min(600f, bodyPx)) / 64f).toInt() * 64, (MEM_PX / cols) / 8 * 8)
        val history = remember(cols, rows) { WaterfallHistory(cols, rows) }
        // The ring lives outside Compose state: this counter is what redraws the canvas after each push.
        var frame by remember(history) { mutableIntStateOf(0) }

        LaunchedEffect(cols) { SdrEngine.specBinsWanted = SdrEngine.specBinsFor(cols) }
        DisposableEffect(Unit) {
            onDispose { SdrEngine.specBinsWanted = SdrEngine.SPEC_BINS }
        }
        // A stopped session must not look live: when the engine's stream ends, the rows still in the ring belong
        // to a session that is gone, so the ring is cleared and the pane says it is paused until a new session
        // lays rows down again. Declared before the push so both see one composition in the same order.
        LaunchedEffect(active, history) {
            if (!active) {
                history.clear()
                frame++
            }
        }
        // The ring is keyed to the span and centre (a change clears it), and a new spectrum frame — never the same
        // array twice — lays down one row. Pushed here, not in the draw lambda, so an unpainted frame loses no row.
        // The frame the key changed in is skipped: the spectrum in hand is still the old span's, and laying it
        // down would relabel it; the next new frame from the engine is the new span's first row.
        LaunchedEffect(spectrum, history, rate, freq) {
            val cleared = history.key(rate, freq)
            if (cleared) {
                frame++
            } else if (spectrum.isNotEmpty() && spectrum !== history.lastSpec) {
                history.push(spectrum, rate, freq)
                frame++
            }
        }

        Canvas(Modifier.fillMaxSize()) {
            frame
            val w = size.width
            val h = size.height
            val bodyH = h - axisH
            val traceFrac = 0.26f
            val wfH = bodyH * (1f - traceFrac)
            val traceTop = wfH + 2f
            val traceBase = bodyH
            val floorDb = scale.first
            val rangeDb = scale.second

            // ---- the history: newest row at the top, drawn as the two slices a ring splits into
            val n = min(history.filled, history.rows)
            if (n > 0) {
                val a = history.firstSlice()
                val perRow = wfH / n
                val split = (a * perRow).roundToInt()
                drawImage(
                    history.bitmap,
                    srcOffset = IntOffset(0, history.head),
                    srcSize = IntSize(cols, a),
                    dstOffset = IntOffset(0, 0),
                    dstSize = IntSize(w.roundToInt(), split),
                    filterQuality = FilterQuality.None,
                )
                if (n - a > 0) drawImage(
                    history.bitmap,
                    srcOffset = IntOffset(0, 0),
                    srcSize = IntSize(cols, n - a),
                    dstOffset = IntOffset(0, split),
                    dstSize = IntSize(w.roundToInt(), wfH.roundToInt() - split),
                    filterQuality = FilterQuality.None,
                )
            }

            // The history fades out down the spectrum pane instead of stopping at a hard edge.
            drawRect(
                Brush.verticalGradient(
                    0f to Palette.paper.copy(alpha = 0.15f),
                    0.45f to Palette.paper.copy(alpha = 0.72f),
                    1f to Palette.paper.copy(alpha = 0.92f),
                    startY = wfH,
                    endY = traceBase,
                ),
                topLeft = Offset(0f, wfH),
                size = Size(w, traceBase - wfH),
            )

            // ---- the dB grid against the floor, labelled on the right as on the phone
            val steps = max(2, (rangeDb / 10f).roundToInt())
            for (k in 1 until steps) {
                val y = traceBase - (traceBase - traceTop) * k / steps
                drawLine(Color.White.copy(alpha = 0.07f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                if (!floorDb.isNaN()) {
                    val layout = measurer.measure("${(floorDb + k * rangeDb / steps).roundToInt()}", labelStyle)
                    drawText(layout, topLeft = Offset(w - layout.size.width - 4.dp.toPx(), y + 1.dp.toPx()))
                }
            }

            // ---- the live spectrum: accent fill, glow, line, amber peak hold
            if (history.hasTrace && cols > 1) {
                val tr = history.trace
                val pk = history.peak
                val band = traceBase - traceTop
                val step = w / cols
                fillPath.reset(); fillPath.moveTo(0f, traceBase); fillPath.lineTo(0f, traceBase - tr[0] * band)
                for (i in 0 until cols) fillPath.lineTo((i + 0.5f) * step, traceBase - tr[i] * band)
                fillPath.lineTo(w, traceBase - tr[cols - 1] * band); fillPath.lineTo(w, traceBase); fillPath.close()
                drawPath(
                    fillPath,
                    Brush.verticalGradient(
                        listOf(Palette.accent.copy(alpha = 0.66f), Palette.accent.copy(alpha = 0.06f)),
                        startY = traceTop,
                        endY = traceBase,
                    ),
                )
                linePath.reset(); linePath.moveTo(0.5f * step, traceBase - tr[0] * band)
                for (i in 1 until cols) linePath.lineTo((i + 0.5f) * step, traceBase - tr[i] * band)
                drawPath(
                    linePath,
                    Palette.accent.copy(alpha = 0.25f),
                    style = Stroke(5f * density.density / 2f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                drawPath(
                    linePath,
                    Palette.accent,
                    style = Stroke(1.25f * density.density, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                holdPath.reset(); holdPath.moveTo(0.5f * step, traceBase - pk[0] * band)
                for (i in 1 until cols) holdPath.lineTo((i + 0.5f) * step, traceBase - pk[i] * band)
                drawPath(holdPath, Palette.hold.copy(alpha = 0.6f), style = Stroke(1f))
            }

            // ---- the tuned channel, in the signal labels' amber, on a dark casing so it reads over the trace
            if (offset != 0 && rate > 0) {
                val x = w / 2f + offset.toFloat() / rate * w
                drawLine(Color.Black.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, bodyH), strokeWidth = 3.5f * density.density)
                drawLine(Palette.hold.copy(alpha = 0.85f), Offset(x, 0f), Offset(x, bodyH), strokeWidth = 1f * density.density)
            }

            // ---- the signals in view, marked where the phone marks them: a tick up to a label
            if (!floorDb.isNaN() && rate > 0 && signals.isNotEmpty()) {
                val band = traceBase - traceTop
                var labelled = 0
                for (s in signals.sortedByDescending { it.snr }) {
                    val f = 0.5 + (s.hz - freq) / rate
                    if (f < 0.0 || f > 1.0) continue
                    val x = (f * w).toFloat()
                    val y = traceBase - ((s.db.toFloat() - floorDb) / rangeDb).coerceIn(0f, 1f) * band
                    drawLine(Palette.hold.copy(alpha = 0.8f), Offset(x, y - 6.dp.toPx()), Offset(x, y), strokeWidth = 1.5f * density.density)
                    if (labelled >= 4) continue
                    labelled++
                    val text = "%.3f%s %ddB".format(
                        Locale.US, s.hz / 1e6,
                        if (s.cls.isEmpty()) "" else " ${s.cls}${if (s.conf < 0.6) "?" else ""}",
                        s.db.roundToInt(),
                    )
                    val layout = measurer.measure(text, labelStyle.copy(color = Palette.hold.copy(alpha = 0.8f)))
                    val lx = (x - layout.size.width / 2f).coerceIn(3.dp.toPx(), w - layout.size.width - 3.dp.toPx())
                    drawText(layout, topLeft = Offset(lx, y - 6.dp.toPx() - layout.size.height))
                }
            }

            // ---- the span bar under the pane: the whole span as the phone draws its waterfall bar, the ends named
            drawLine(Palette.line, Offset(0f, traceBase), Offset(w, traceBase), strokeWidth = 1f)
            drawRoundRect(
                Palette.accent.copy(alpha = 0.85f),
                topLeft = Offset(4.dp.toPx(), traceBase + 2.dp.toPx()),
                size = Size(w - 8.dp.toPx(), 5.dp.toPx()),
                cornerRadius = CornerRadius(2.dp.toPx()),
            )
            if (rate > 0) {
                val labelTop = traceBase + 8.dp.toPx()
                val lo = measurer.measure(fmtMhzAlone(freq - rate / 2L, 2), labelStyle)
                val hi = measurer.measure(fmtMhzAlone(freq + rate / 2L, 2), labelStyle)
                drawText(lo, topLeft = Offset(4.dp.toPx(), labelTop))
                drawText(hi, topLeft = Offset(w - hi.size.width - 4.dp.toPx(), labelTop))
            }

            // ---- the corner note: how loudly the band is coming in, and what the transport says
            val note = buildString {
                if (level.isFinite() && level != 0f) append("%+.0f dB".format(Locale.US, level))
                if (signals.isNotEmpty()) append("  ${signals.size} signals")
                if (health.isNotEmpty()) append("  $health")
                if (mode == SdrEngine.Mode.NONE) append("  no demodulator")
            }
            if (note.isNotEmpty()) {
                val noteLayout = measurer.measure(note, labelStyle)
                drawRect(
                    Palette.paper.copy(alpha = 0.72f),
                    topLeft = Offset(8.dp.toPx(), 6.dp.toPx()),
                    size = Size(noteLayout.size.width + 8.dp.toPx(), noteLayout.size.height.toFloat()),
                )
                drawText(noteLayout, topLeft = Offset(12.dp.toPx(), 6.dp.toPx()))
            }

            // ---- a pane with no stream says so: dim, centred in the body, in the phone's instrument voice
            if (!active) {
                val paused = measurer.measure("PAUSED", labelStyle.copy(color = Palette.muted.copy(alpha = 0.85f)))
                val pad = 6.dp.toPx()
                val px = (w - paused.size.width) / 2f
                val py = (bodyH - paused.size.height) / 2f
                drawRoundRect(
                    Palette.paper.copy(alpha = 0.66f),
                    topLeft = Offset(px - pad, py - pad / 2f),
                    size = Size(paused.size.width + 2 * pad, paused.size.height + pad),
                    cornerRadius = CornerRadius(4.dp.toPx()),
                )
                drawText(paused, topLeft = Offset(px, py))
            }
        }

        // The phone's − / span / + row on the waterfall's corner: the span's own steps, drawn over the pane.
        Row(
            Modifier.align(Alignment.TopEnd).padding(4.dp)
                .background(Palette.surface.copy(alpha = 0.82f), RoundedCornerShape(6.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ZoomBtn("−", enabled = SdrEngine.stepSpan(-1, ZoomCap, dry = true)) { SdrEngine.stepSpan(-1, ZoomCap) }
            Text(fmtMsps(rate), color = Palette.muted, fontFamily = Mono, fontSize = 10.sp)
            ZoomBtn("+", enabled = SdrEngine.stepSpan(1, ZoomCap, dry = true)) { SdrEngine.stepSpan(1, ZoomCap) }
        }
    }
}

// ---- the control strip ---------------------------------------------------------------------------------------------

/** The phone's Audio demodulators, in its own order (`ui/AudioScreen.kt`'s MODES); NONE is no demodulator, not a choice. */
private val AudioModes = listOf(
    SdrEngine.Mode.WFM, SdrEngine.Mode.NFM, SdrEngine.Mode.AM, SdrEngine.Mode.USB, SdrEngine.Mode.LSB,
)

/**
 * Audio, rate, gain and the readouts: the essentials, one raised panel each, as the phone raises them. AUDIO leads
 * the strip the way the mode row, volume and squelch lead the phone's Audio controls.
 */
@Composable
private fun ControlStrip(
    modifier: Modifier,
    rate: Int,
    mode: SdrEngine.Mode,
    level: Float,
    health: String,
    lna: Int,
    vga: Int,
    amp: Boolean,
    signals: Int,
    squelch: Int,
    muted: Boolean,
    volume: Int,
    onVolume: (Int) -> Unit,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Panel("AUDIO") {
            // The phone's Audio modes in its own order, one chip each: the lit one is what SdrEngine is demodulating.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (m in AudioModes) Chip(m.name, on = mode == m, onClick = { SdrEngine.setMode(m) })
            }
            // The speaker side of the receiver: the demodulated audio's gain (SdrEngine.setAppGain, 0..1.5), in 10 %
            // steps. It is not the radio's LNA / VGA in the GAIN panel below; this scales what comes out of the demod.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("VOL", color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 1.sp)
                Stepper(
                    "−10", "$volume%", "+10",
                    atMin = volume <= 0, atMax = volume >= 150,
                    onStep = { d -> onVolume((volume + d * 10).coerceIn(0, 150)) },
                )
            }
            Text(
                "demod output gain, 0–150 %",
                color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 0.5.sp,
            )
            // Squelch: 0 dB is off and reads OFF, as the phone's SQL bar writes it; the threshold itself lives in the
            // engine and is read straight back from it, so the panel and the gate can never disagree.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("SQL", color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 1.sp)
                Stepper(
                    "−2",
                    if (squelch == 0) "OFF" else "$squelch dB",
                    "+2",
                    atMin = squelch <= 0, atMax = squelch >= 40,
                    onStep = { d -> SdrEngine.setSquelch((squelch + d * 2).coerceIn(0, 40)) },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Lit while muted: the one badge in the panel that says the speaker is silenced right now.
                Chip(if (muted) "MUTED" else "MUTE", on = muted, onClick = { SdrEngine.toggleMute() })
            }
        }
        Panel("RATE") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // A preset can be chosen before CONNECT: the engine clamps and keeps it, and the next session applies
                // it. These are ordinary HackRF rates (1..20 MHz takes any value); the zoom row walks the engine's own
                // span ladder instead (1.92 / 3.84 / 7.68 / 15.36 / 19.2), which is a different set on purpose.
                for (preset in intArrayOf(2_000_000, 8_000_000, 20_000_000)) {
                    Chip(fmtMsps(preset), on = rate == preset, onClick = { SdrEngine.setRate(preset) })
                }
            }
            Text(
                "span %s wide".format(Locale.US, fmtMsps(rate)),
                color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 0.5.sp,
            )
        }
        Panel("GAIN") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("LNA", color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 1.sp)
                Stepper(
                    "−8", "$lna dB", "+8",
                    atMin = lna <= 0, atMax = lna >= 40,
                    onStep = { d -> SdrEngine.setRadioLna((lna + d * 8).coerceIn(0, 40)) },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("VGA", color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 1.sp)
                Stepper(
                    "−2", "$vga dB", "+2",
                    atMin = vga <= 0, atMax = vga >= SdrEngine.vgaMax(),
                    onStep = { d -> SdrEngine.setRadioVga((vga + d * 2).coerceIn(0, SdrEngine.vgaMax())) },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("AMP +14 dB", on = amp, onClick = { SdrEngine.toggleRadioAmp() })
            }
        }
        Panel("READOUT") {
            KeyValue("LEVEL", if (level.isFinite()) "%+.0f dB".format(Locale.US, level) else "—")
            KeyValue("MODE", mode.name)
            KeyValue("SIGNALS", if (signals > 0) "$signals in view" else "none in view")
            if (health.isNotEmpty()) Text(health, color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 0.5.sp)
        }
    }
}

@Composable
private fun Panel(title: String, tint: Color = Palette.accent, content: @Composable ColumnScope.() -> Unit) {
    // The phone's tile: the skin's surface lifted toward the accent at the top, its own tint in the hairline, 12 dp.
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.verticalGradient(listOf(lerp(Palette.surface, tint, 0.10f), Palette.surface)))
            .border(1.dp, lerp(Palette.line, tint, 0.35f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(title, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 9.sp, letterSpacing = 2.sp)
        content()
    }
}

/** − value +, the width of its panel: the phone's stepped readout. An arrow at a bound is dimmed and inert. */
@Composable
private fun Stepper(
    minus: String,
    value: String,
    plus: String,
    atMin: Boolean = false,
    atMax: Boolean = false,
    onStep: (Int) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.surface)
            .border(1.dp, Palette.line, RoundedCornerShape(12.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.fillMaxHeight().clickable(enabled = !atMin) { onStep(-1) }.padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(minus, color = if (atMin) Palette.muted else Palette.accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Text(
                value, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold,
                fontSize = 11.5.sp, letterSpacing = 1.sp,
            )
        }
        Box(
            Modifier.fillMaxHeight().clickable(enabled = !atMax) { onStep(1) }.padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(plus, color = if (atMax) Palette.muted else Palette.accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
    }
}

/** A small control: a rate preset, a switch. The phone's badge: accent-filled when it is on. */
@Composable
private fun Chip(text: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    // The whole badge is the hit target, not only its label: a Box around the Text, as the phone's chips are.
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (on) Palette.accent else Palette.panel)
            .border(1.dp, if (on) Palette.accent else Palette.line, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (on) Palette.paper else if (enabled) Palette.ink else Palette.muted,
            fontFamily = Mono,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            letterSpacing = 1.sp,
        )
    }
}

@Composable
private fun SmallButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.panel)
            .border(1.dp, Palette.line, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = Palette.accent,
            fontFamily = Mono,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            letterSpacing = 1.sp,
        )
    }
}

@Composable
private fun KeyValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Palette.muted, fontFamily = Mono, fontSize = 8.5.sp, letterSpacing = 1.2.sp)
        Spacer(Modifier.weight(1f))
        Text(value, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 10.5.sp)
    }
}

// ---- formatting ----------------------------------------------------------------------------------------------------

/** The radio's stepped-span cap: the phone's wide layout passes 20 MHz to the zoom ladder. */
private const val ZoomCap = 20_000_000

/** The waterfall history's pixel budget, the phone's `MEM_PX`: a resize never allocates a ring past this. */
private const val MEM_PX = 2_500_000

/** Where the window keeps the rate it opened on; core persists the dial but has no rate key. */
private const val RATE_KEY = "desktop_rate"

/** The phone's zoom key: dimmed and inert at either end of the ladder. */
@Composable
private fun ZoomBtn(t: String, enabled: Boolean = true, onClick: () -> Unit) = Box(
    Modifier.clickable(enabled = enabled) { onClick() }.padding(horizontal = 10.dp, vertical = 5.dp),
    contentAlignment = Alignment.Center,
) {
    Text(
        t,
        color = if (enabled) Palette.ink else Palette.ink.copy(alpha = 0.3f),
        fontFamily = Mono,
        fontWeight = FontWeight.Bold,
        fontSize = 23.sp,
    )
}

/** 92.300 MHz, the way the phone writes a dial. */
private fun fmtMhz(hz: Long): String = "%.3f MHz".format(Locale.US, hz / 1e6)

/** Just the number, for a bar end: 92.30. */
private fun fmtMhzAlone(hz: Long, dec: Int): String = "%.${dec}f".format(Locale.US, hz / 1e6)

/** 2 Msps, 1.92 Msps: the rate as the radio says it. */
private fun fmtMsps(hz: Int): String =
    if (hz % 1_000_000 == 0) "%d Msps".format(Locale.US, hz / 1_000_000)
    else "%.2f Msps".format(Locale.US, hz / 1e6)
