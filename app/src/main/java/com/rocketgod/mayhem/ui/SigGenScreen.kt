package com.rocketgod.mayhem.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SIG_WAVES
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.SigGenApp
import com.rocketgod.mayhem.core.SigKnob
import com.rocketgod.mayhem.core.SigParams
import com.rocketgod.mayhem.core.SigWave
import com.rocketgod.mayhem.core.Tx
import com.rocketgod.mayhem.core.sigWaveOf
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * The Signal Generator app: one radio (a HackRF or a Pluto), seventeen waveforms, keyed until STOP. The screen is the
 * signal itself: its spectrum with a waterfall under it, its I×Q phasor and its time trace, all drawn live from the
 * same engine (core/SigGen.kt) the transmitter plays, so the picture is what goes out (SigGenPaint.kt draws it).
 * Under the stage, a big round KEY that rings while on air, the frequency, the bands, the wave's knobs and a card
 * for every wave, each showing its own shape. Settings move while it transmits, without a click in the carrier.
 * Twin of web/src/siggen-ui.ts (and its part of web/src/main.ts).
 */

const val SIG_GEN_ABOUT = "Signal Generator transmits a test signal on one radio, a HackRF or a Pluto, until you press STOP. Use a dummy load or a cable and attenuator into the equipment you are testing. Sending these on the air where others can hear them is against the law in most places. The spectrum, waterfall, I×Q and trace above are drawn from the same generator the radio plays. For two radios at once, use the Evil Crow app."

private val SIG_BANDS = listOf("315.00" to 315_000_000L, "390.00" to 390_000_000L, "433.92" to 433_920_000L, "868.35" to 868_350_000L, "915.00" to 915_000_000L, "2.4 GHz" to 2_440_000_000L)
private val SIG_GROUPS = listOf("TONES", "SHAPES", "DATA", "SWEEP · NOISE")
/** Each wave's shape for its card, made once by the engine. */
private val SIG_GLYPHS: Map<String, FloatArray> by lazy { SIG_WAVES.associate { it.id to sigGlyph(it.id) } }

private fun mhz(hz: Long) = String.format(Locale.US, "%.4f MHz", hz / 1e6)

@Composable
fun SigGenScreen(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    remember { SigGenApp.load(ctx) }
    val enabled by Tx.enabled.collectAsState()
    val active by Tx.active.collectAsState()
    val status by Tx.status.collectAsState()
    val gain by Tx.gain.collectAsState()
    val amp by Tx.amp.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val needsPrompt by Tx.needsPrompt.collectAsState()
    val radio by Radio.kind.collectAsState()
    val p by SigGenApp.params.collectAsState()
    val txGen by SigGenApp.txGen.collectAsState()
    val canTx = !Radio.receiveOnly(radio)
    val on = active && txGen != null
    if (needsPrompt && canTx && enabled) SafetyPromptDialog(Palette.danger) { Tx.acknowledgeSafety() }
    // the radio stopped on its own (an error, the radio gone): nothing of ours is on the air
    LaunchedEffect(active) { if (!active) SigGenApp.ended() }
    // the dial moved while keyed: the transmission follows it
    LaunchedEffect(freq, on) { if (on) SigGenApp.follow(freq) }

    if (!canTx) { ScrollColumn(Modifier.fillMaxSize()) { ReceiveOnlyNote(Palette.danger) }; return }
    if (!enabled) {
        ScrollColumn(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().panel(Palette.danger).padding(d.dp(12f))) {
                Text("TRANSMIT IS OFF", color = Palette.danger, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 2.sp)
                Text("Transmit is switched off in Settings. Turn it back on there when you want to use the Signal Generator.", color = Palette.ink, fontFamily = Mono,
                    fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(6f)))
                Box(Modifier.padding(top = d.dp(10f))) { ActionButton("OPEN SETTINGS", Palette.danger) { Apps.open(MayhemApp.SETTINGS) } }
            }
        }
        return
    }

    val face: @Composable () -> Unit = {
        FreqCard(accent, tag = "SIGNAL GEN", title = "ONE RADIO · TEST SIGNALS", freq = freq, meter = gain / 47f,
            scale = listOf(0f to "0", 10f / 47f to "10", 20f / 47f to "20", 30f / 47f to "30", 1f to "47 dB"),
            left = "GAIN $gain dB", right = if (amp) "AMP +14 dB" else "AMP off", rightColor = if (amp) Palette.danger else Palette.muted,
            lamp = { if (on) Lamp("ON AIR", Palette.danger, blink = true) else Lamp("PREVIEW", Palette.muted) })
    }
    val gainRow: @Composable () -> Unit = {
        // IF gain 0 to 47 dB; AMP adds 14 dB
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
            val gains = listOf(0, 10, 20, 30, 47)
            RowLabel("GAIN")
            SegBar(gains.map { "$it" }, gains.indexOf(gain), accent, Modifier.weight(1f).fillMaxHeight()) { Tx.setGain(gains[it]) }
            ToggleBox("AMP", amp, Palette.danger, Modifier.fillMaxHeight()) { Tx.toggleAmp() }
        }
    }
    val panel: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            KeyRow(on, accent, freq, radio, status)
            BandRow(freq, accent)
            Knobs(p, accent)
            for (g in SIG_GROUPS) {
                GroupHead(g)
                WaveGrid(SIG_WAVES.filter { it.group == g }, p.wave, accent)
            }
            Text(SIG_GEN_ABOUT, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f),
                modifier = Modifier.fillMaxWidth().padding(top = d.dp(10f), bottom = d.dp(6f)))
        }
    }
    if (d.wide) AdaptivePane(face = face, visual = { m -> Stage(m, p, freq, on, accent) }) {
        ScrollColumn(Modifier.fillMaxSize()) { gainRow(); Spacer(Modifier.height(d.dp(4f))); panel() }
    } else {
        // a phone: one scrolling column, as the web is at phone width
        val stageH = (LocalConfiguration.current.screenHeightDp * 0.42f).coerceIn(260f, 460f).dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            face()
            gainRow()
            Stage(Modifier.fillMaxWidth().height(stageH), p, freq, on, accent)
            panel()
        }
    }
}

/** The stage: the live drawing, with the HUD over its top right (PREVIEW or a blinking ON AIR, the wave, the clock). */
@Composable
private fun Stage(modifier: Modifier, p: SigParams, freq: Long, on: Boolean, accent: Color) {
    val d = rememberDims()
    val tm = rememberTextMeasurer()
    val stage = remember { SigStage() }
    var frame by remember { mutableLongStateOf(0L) }
    // a frame every vsync while the screen shows; the loop ends with the screen
    LaunchedEffect(Unit) { while (true) withFrameNanos { frame = it } }
    // the waterfall's bitmap goes with the screen
    DisposableEffect(Unit) { onDispose { stage.release() } }
    val shape = RoundedCornerShape(d.dp(12f))
    val hot = if (on) Palette.danger else accent
    val glow by animateFloatAsState(if (on) 1f else 0.6f, tween(400), label = "stageGlow")
    val k = SigColors(accent, Palette.accent2, Palette.danger, Palette.paper, Palette.ink, Palette.muted)
    Box(modifier.padding(top = d.dp(2f))
        .shadow((18 * glow).dp, shape, ambientColor = hot, spotColor = hot)
        .clip(shape).background(Palette.paper)
        .border(1.dp, if (on) Palette.danger else lerp(Palette.line, accent, 0.25f), shape)) {
        Canvas(Modifier.fillMaxSize()) {
            frame   // read, so every frame redraws
            with(stage) { paint(tm, p, freq, on, k) }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(top = d.dp(8f), end = d.dp(10f)), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)),
            verticalAlignment = Alignment.CenterVertically) {
            Badge(on, accent)
            Text(sigWaveOf(p.wave).name.uppercase(), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 2.sp,
                style = TextStyle(shadow = Shadow(accent, blurRadius = 12f)))
            if (on) Clock()
        }
    }
}

@Composable
private fun Badge(on: Boolean, accent: Color) {
    val d = rememberDims()
    val shape = RoundedCornerShape(50)
    if (on) {
        val a by rememberInfiniteTransition(label = "sgBadge").animateFloat(1f, 0.55f, infiniteRepeatable(tween(550), RepeatMode.Reverse), label = "blink")
        Text("ON AIR", color = Color.White, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(10f), letterSpacing = 2.sp,
            modifier = Modifier.alpha(a).clip(shape).background(Palette.danger).border(1.dp, Palette.danger, shape).padding(horizontal = d.dp(10f), vertical = d.dp(3f)))
    } else Text("PREVIEW", color = accent, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(10f), letterSpacing = 2.sp,
        modifier = Modifier.clip(shape).background(Palette.paper.copy(alpha = 0.7f)).border(1.dp, accent.copy(alpha = 0.6f), shape).padding(horizontal = d.dp(10f), vertical = d.dp(3f)))
}

/** mm:ss since KEY, while on the air. */
@Composable
private fun Clock() {
    val d = rememberDims()
    var s by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) { s = (android.os.SystemClock.elapsedRealtime() - SigGenApp.keyedAt) / 1000; kotlinx.coroutines.delay(250) }
    }
    Text(String.format(Locale.US, "%02d:%02d", s / 60, s % 60), color = Palette.danger, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
}

/** The KEY, the frequency in big digits, the radio that sends and what it said. */
@Composable
private fun KeyRow(on: Boolean, accent: Color, freq: Long, radio: Radio.Kind, status: String) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().padding(top = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
        KeyButton(on, accent) { SigGenApp.toggle(freq) }
        Column(Modifier.weight(1f)) {
            Text(mhz(freq), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(if (d.widthDp <= 420) 26f else 34f), letterSpacing = 1.sp,
                style = TextStyle(shadow = Shadow((if (on) Palette.danger else accent).copy(alpha = 0.55f), blurRadius = 22f)))
            Text(when (radio) { Radio.Kind.HACKRF -> "on the HackRF"; Radio.Kind.PLUTO -> "on the Pluto"; else -> "connect a HackRF or a Pluto to transmit" },
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), letterSpacing = 1.sp)
            Text(status, color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(11f), minLines = 1)
        }
    }
}

/**
 * The big round KEY: lit from the top left in the accent; on the air it turns red, a bright arc spins around its rim
 * and a ring pulses out from it, and it says STOP.
 */
@Composable
private fun KeyButton(on: Boolean, accent: Color, onClick: () -> Unit) {
    val d = rememberDims()
    val btn = if (d.widthDp <= 420) 78.dp else 92.dp
    val inf = rememberInfiniteTransition(label = "sgKey")
    val spin by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "spin")
    val pulse by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = androidx.compose.animation.core.LinearOutSlowInEasing)), label = "pulse")
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.95f else 1f, tween(120), label = "press")
    val live by animateFloatAsState(if (on) 1f else 0f, tween(300), label = "live")
    val danger = Palette.danger
    Box(Modifier.size(btn + 28.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().graphicsLayer { scaleX = press; scaleY = press }) {
            val c = center
            val r = btn.toPx() / 2
            val tint = lerp(accent, danger, live)
            // the glow under it
            drawCircle(Brush.radialGradient(listOf(tint.copy(alpha = 0.45f + 0.2f * live), Color.Transparent), center = c + Offset(0f, 8.dp.toPx() * (1 - live)), radius = r * 1.3f),
                r * 1.3f, c + Offset(0f, 8.dp.toPx() * (1 - live)))
            // on the air: a ring pulsing out
            if (on) {
                val pr = (r + 14.dp.toPx()) * (0.85f + 0.5f * pulse)
                drawCircle(danger.copy(alpha = 0.8f * (1 - pulse)), pr.coerceAtMost(size.minDimension / 2), c, style = Stroke(2.dp.toPx()))
            }
            // the body: lit from the top left, its own highlight and shade
            val top = lerp(lerp(accent, Color.White, 0.30f), Color(0xFFFF8A95), live)
            val mid = lerp(accent, danger, live)
            val low = lerp(lerp(accent, Color.Black, 0.25f), lerp(danger, Color.Black, 0.40f), live)
            drawCircle(Brush.radialGradient(0f to top, 0.55f to mid, 1f to low, center = Offset(c.x - r * 0.3f, c.y - r * 0.4f), radius = r * 1.5f), r, c)
            drawCircle(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.22f), Color.Transparent), startY = c.y - r, endY = c.y), r - 1.dp.toPx(), c)
            drawCircle(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.30f)), startY = c.y, endY = c.y + r), r, c)
            // the rim: a quiet ring at rest; on the air a bright arc spinning around it
            val ringR = r + 6.dp.toPx()
            if (on) rotate(spin, c) {
                val w = ringR * 0.4f
                drawCircle(Brush.sweepGradient(0f to Color.Transparent, 0.55f to Color.Transparent, 0.8f to danger, 1f to Color.White, center = c), ringR - w / 2, c, style = Stroke(w))
            } else drawCircle(accent.copy(alpha = 0.45f), ringR, c, style = Stroke(2.dp.toPx()))
        }
        Box(Modifier.size(btn).clip(CircleShape).clickable(src, indication = null) { onClick() }, contentAlignment = Alignment.Center) {
            Text(if (on) "STOP" else "KEY", color = Color.White, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(17f), letterSpacing = 3.sp,
                style = TextStyle(shadow = Shadow(Color.Black.copy(alpha = 0.5f), Offset(0f, 2f), 4f)), modifier = Modifier.graphicsLayer { scaleX = press; scaleY = press })
        }
    }
}

/** The band presets, in a row that scrolls sideways rather than cut a label. */
@Composable
private fun BandRow(freq: Long, accent: Color) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().scrollGlow(scroll, horizontal = true).horizontalScroll(scroll).padding(vertical = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        for ((label, hz) in SIG_BANDS) Chip(label, abs(hz - freq) < 1000, accent, Modifier.widthIn(min = d.dp(72f))) { SdrEngine.tune(hz) }
    }
}

/** The wave's knobs: RATE and DEV on log scales with their readouts, DUTY 2 to 98%, or a word for a carrier. */
@Composable
private fun Knobs(p: SigParams, accent: Color) {
    val d = rememberDims()
    val w = sigWaveOf(p.wave)
    Column(Modifier.fillMaxWidth().padding(vertical = d.dp(4f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        w.rate?.let { k -> LogKnob(p.wave + "r", k, p.rate, accent) { SigGenApp.apply(SigGenApp.params.value.copy(rate = it)) } }
        w.dev?.let { k -> LogKnob(p.wave + "d", k, p.dev, accent) { SigGenApp.apply(SigGenApp.params.value.copy(dev = it)) } }
        if (w.duty) {
            var drag by remember(p.wave) { mutableStateOf<Float?>(null) }
            val shown = drag ?: (p.duty * 100).toFloat()
            KnobRow("DUTY", "${shown.roundToInt()}%") {
                Slider(shown, { v -> drag = v; SigGenApp.apply(SigGenApp.params.value.copy(duty = v.roundToInt() / 100.0)) }, Modifier.weight(1f),
                    valueRange = 2f..98f, onValueChangeFinished = { drag = null }, colors = sliderColors(accent))
            }
        }
        if (w.rate == null && w.dev == null && !w.duty)
            Text("a carrier has nothing to set, tune it with the dial", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f), modifier = Modifier.padding(vertical = d.dp(4f)))
    }
}

@Composable
private fun LogKnob(key: String, k: SigKnob, value: Double, accent: Color, onSet: (Double) -> Unit) {
    var drag by remember(key) { mutableStateOf<Float?>(null) }
    val shown = drag ?: sigToPos(value, k.min, k.max).toFloat()
    KnobRow(k.label, sigFmtVal(value, k.unit)) {
        Slider(shown, { v -> drag = v; onSet(sigFromPos(v.toDouble(), k.min, k.max)) }, Modifier.weight(1f),
            valueRange = 0f..1000f, onValueChangeFinished = { drag = null }, colors = sliderColors(accent))
    }
}

@Composable
private fun sliderColors(accent: Color) = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Palette.line)

/** One knob: its name, the slider, the value in amber (never cut: the readout grows to fit). */
@Composable
private fun KnobRow(label: String, value: String, slider: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val d = rememberDims()
    val compact = d.widthDp <= 420
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(if (compact) 6f else 10f))) {
        Box(Modifier.width(d.dp(if (compact) 64f else 84f))) {
            Text(label, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp, softWrap = false)
        }
        slider()
        Text(value, color = Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), textAlign = TextAlign.End, softWrap = false,
            modifier = Modifier.widthIn(min = d.dp(if (compact) 84f else 96f)))
    }
}

/** A group's name with a line fading out after it. */
@Composable
private fun GroupHead(name: String) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().padding(top = d.dp(10f), bottom = d.dp(2f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
        Text(name, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(10f), letterSpacing = 3.sp, softWrap = false)
        Box(Modifier.weight(1f).height(1.dp).background(Brush.horizontalGradient(listOf(Palette.line, Color.Transparent))))
    }
}

/** A group's wave cards, as many across as fit (two at least), each row as tall as its tallest card. */
@Composable
private fun WaveGrid(waves: List<SigWave>, selected: String, accent: Color) {
    val d = rememberDims()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = maxOf(2, (maxWidth / d.dp(150f)).toInt())
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            for (row in waves.chunked(cols)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    for (w in row) WaveCard(w, w.id == selected, accent, Modifier.weight(1f).fillMaxHeight())
                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** One wave: its shape drawn by the engine, its name and what it is. Selected, it glows in the accent with an amber shape. */
@Composable
private fun WaveCard(w: SigWave, on: Boolean, accent: Color, modifier: Modifier) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(10f))
    val look = if (on) Modifier.shadow(10.dp, shape, ambientColor = accent, spotColor = accent).clip(shape)
        .background(Brush.linearGradient(listOf(lerp(Palette.surface, accent, 0.22f), Palette.surface)), shape).border(1.dp, accent, shape)
    else Modifier.clip(shape).background(Brush.linearGradient(listOf(lerp(Palette.surface, accent, 0.08f), Palette.surface)), shape).border(1.dp, Palette.line, shape)
    val pts = SIG_GLYPHS[w.id]
    val ink = if (on) Palette.accent2 else lerp(accent, Palette.muted, 0.3f)
    Column(modifier.pressable(look = look) { SigGenApp.pick(w.id) }.padding(start = d.dp(11f), end = d.dp(11f), top = d.dp(10f), bottom = d.dp(9f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        Canvas(Modifier.fillMaxWidth().height(d.dp(30f))) {
            if (pts == null || pts.size < 4) return@Canvas
            val path = Path()
            val h = size.height; val wd = size.width
            for (i in 0 until pts.size / 2) {
                val x = pts[2 * i] * wd; val y = h / 2 - pts[2 * i + 1] * (h / 2 - 2.dp.toPx())
                if (i > 0) path.lineTo(x, y) else path.moveTo(x, y)
            }
            val sw = 1.4.dp.toPx()
            if (on) for ((extra, a) in listOf(6.dp.toPx() to 0.12f, 3.dp.toPx() to 0.22f))
                drawPath(path, ink.copy(alpha = a), style = Stroke(sw + extra, cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(path, ink, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        Text(w.name, color = Palette.ink, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 0.5.sp)
        Text(w.blurb, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(13f))
    }
}
