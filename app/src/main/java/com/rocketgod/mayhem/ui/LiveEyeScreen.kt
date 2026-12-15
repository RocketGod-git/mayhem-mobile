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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.analyzer.Analyzer
import com.rocketgod.mayhem.core.liveeye.EYE_DEMODS
import com.rocketgod.mayhem.core.liveeye.EYE_RATE
import com.rocketgod.mayhem.core.liveeye.EyeSnap
import com.rocketgod.mayhem.core.liveeye.EyeState
import com.rocketgod.mayhem.core.liveeye.EyeTrail
import com.rocketgod.mayhem.core.liveeye.LiveEyeApp
import java.util.Locale
import kotlin.math.floor

/*
 * The Live Eye screen: the lock (LOCKED, HOLDING or SEARCHING, with what was read or why not), the eye and the I×Q
 * view side by side (stacked on a phone), and the controls: the band presets, the demodulation (AUTO, or OOK, ASK,
 * FSK by hand), the symbol rate (AUTO, or typed in), the trail (how many traces stay on screen), FREEZE and CLEAR.
 * The processor does the work (core/liveeye/LiveEyeProcessor.kt); this draws what it sends, with the waterfall over
 * it as every receiver has, laid out as the Analyzer's screen is.
 * Twin of web/src/liveeye-ui.ts (and its part of web/src/main.ts) and the Apple App/ui/LiveEyeScreen.swift.
 */

const val LIVE_EYE_ABOUT = "Live Eye folds the tuned signal onto itself, symbol by symbol, as it plays. AUTO reads the signal the way the Analyzer does, OOK and ASK from the envelope and FSK from the frequency, fits the symbol rate, narrows the channel to the signal so its neighbors stay out, then runs a clock that every edge pulls into line, and draws the two symbols around each tick, the older traces fading. LOCKED means the edges land on the clock, HOLDING that the signal paused between bursts, SEARCHING that nothing steady was found yet, and why. A different signal heard twice re-locks on its own. Pick the demodulation or type the rate to hold either, a rate typed in keeps its period and the clock follows only the phase. I×Q shows the samples on the carrier, each symbol\'s middle brighter. Tune by tapping the waterfall or with the dial."

/** The rate field's hint, and the same in a field too narrow for it (a foldable open, a phone): never cut. */
internal const val RATE_HINT = "symbols a second"
internal const val RATE_HINT_SHORT = "symbols/s"
/** A controls pane narrower than this gives FREEZE and CLEAR a row of their own under TRAIL (the web's and Apple's same width). */
private val TRAIL_ROOM = 420.dp

private val CODING_WORD = mapOf("NRZ" to "NRZ", "Manchester" to "MANCHESTER", "PWM" to "PWM", "PPM" to "PPM")

internal fun eyeStateWord(s: EyeState): String = when (s) { EyeState.LOCKED -> "LOCKED"; EyeState.HOLDING -> "HOLDING"; EyeState.SEARCHING -> "SEARCHING" }

/** A rate in words: 4800, 2.40k. */
internal fun eyeRateWords(v: Double): String = when {
    v >= 10_000 -> String.format(Locale.US, "%.1fk", v / 1000)
    v >= 1000 -> String.format(Locale.US, "%.2fk", v / 1000)
    else -> String.format(Locale.US, "%.0f", v)
}

/** The reading line under the lock: what was read, in the app's words. */
internal fun readingOf(s: EyeSnap): String {
    if (s.mod.isEmpty()) return ""
    val parts = arrayListOf(s.mod, "${eyeRateWords(s.symRate)} symbols a second")
    if (s.coding.isNotEmpty()) parts.add("${CODING_WORD[s.coding] ?: s.coding} ${eyeRateWords(s.baud)} bits a second")
    if (s.shiftHz > 0) parts.add(String.format(Locale.US, "%.1f kHz shift", s.shiftHz / 1000))
    if (s.state == EyeState.LOCKED) parts.add(String.format(Locale.US, "jitter %.0f%%", s.jitterPct))
    if (s.snrDb > 0) parts.add(String.format(Locale.US, "%.0f dB over the noise", s.snrDb))
    if (s.chanHz > 0) parts.add(String.format(Locale.US, "%.0f kHz channel", s.chanHz / 1000))
    return parts.joinToString(" · ")
}

/** What was set by hand, for the end of the reason line. */
internal fun handWords(s: EyeSnap): String = when {
    s.manualRate -> "rate held by hand, the clock follows the phase only"
    s.manual -> "set by hand"
    else -> ""
}

/** The number typed for the rate, as the web's field shows it (4800, not 4800.0). */
private fun rateField(v: Double): String = if (v <= 0) "" else if (v == floor(v) && v < 1e15) v.toLong().toString() else v.toString()

@Composable
fun LiveEyeScreen(accent: Color) {
    val d = rememberDims()
    val spec by SdrEngine.spectrum.collectAsState()
    val lo by SdrEngine.freqHz.collectAsState()
    val offset by SdrEngine.offsetHz.collectAsState()
    val rate by SdrEngine.rateHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val s by LiveEyeApp.frame.collectAsState()
    val settings by LiveEyeApp.settings.collectAsState()
    val trail by LiveEyeApp.trail.collectAsState()
    val frozen by LiveEyeApp.frozen.collectAsState()
    val chan = lo + offset
    val st = s?.state ?: EyeState.SEARCHING

    val face: @Composable () -> Unit = {
        FreqCard(accent, tag = "LIVE EYE", title = "EYE DIAGRAM · I×Q", freq = chan, meter = level / 40f, left = orDash("SIGNAL +%.0f dB".format(Locale.US, level), "SIGNAL"),
            right = orDash(s?.takeIf { it.mod.isNotEmpty() }?.let { "${it.mod} · ${eyeRateWords(it.symRate)} symbols a second" } ?: ""),
            lamp = {
                if (!radioUp()) NoRadioLamp() else when (st) {
                    EyeState.LOCKED -> Lamp("LOCKED", Palette.ok)
                    EyeState.HOLDING -> Lamp("HOLDING", Palette.accent2, blink = true)
                    EyeState.SEARCHING -> Lamp("SEARCHING", Palette.muted, blink = true)
                }
            })
    }
    // the waterfall as the Analyzer places it, the channel the eye reads marked at its width; a tap tunes inside the span
    val visual: @Composable (Modifier) -> Unit = { m ->
        Box(m.clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) {
            val half = EYE_RATE / 2
            val channel = if (rate <= 0) null else (0.5f + (offset - half).toFloat() / rate) to (0.5f + (offset + half).toFloat() / rate)
            WaterfallView(spec, SdrEngine.SPEC_BINS, accent, Modifier.fillMaxSize(),
                rows = if (d.wide) 160 else 80, traceFrac = 0.26f, centreMarker = offset != 0, channel = channel,
                labels = centredLabels(lo, SdrEngine.currentRate()),
                onPreviewFrac = { f -> Tuning.previewHz = f?.let { spanHz(lo, SdrEngine.currentRate(), it) } },
                onSlide = { SdrEngine.slideSpan(it) }, onRecentre = { SdrEngine.recenterView() },
                onTapFrac = { f -> SdrEngine.tune(spanHz(lo, SdrEngine.currentRate(), f)) },
                // on a phone the waterfall is part of the one scrolling column: an up or down swipe scrolls it
                inScroll = !d.wide)
        }
    }
    val views: @Composable () -> Unit = { EyeViews(s, trail.traces, accent, d.wide) }
    val controls: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(top = d.dp(6f), bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            TileRow(Analyzer.BANDS.map { (label, hz) -> Tile(label, "MHz", chan == hz) }, accent, width = 84.dp) { SdrEngine.tune(Analyzer.BANDS[it].second) }
            StatusLine(s, frozen)
            views()
            EyeCtlRow("DEMOD") {
                SegBar(EYE_DEMODS.map { it.name }, EYE_DEMODS.indexOf(settings.demod), accent, Modifier.weight(1f)) { LiveEyeApp.setDemod(EYE_DEMODS[it]) }
            }
            RateRow(settings.symRate, accent)
            // the pane's width, measured as it lays out (not BoxWithConstraints: no subcomposition among the controls)
            var paneW by remember { mutableIntStateOf(0) }
            val roomPx = with(LocalDensity.current) { TRAIL_ROOM.roundToPx() }
            Box(Modifier.fillMaxWidth().onSizeChanged { paneW = it.width }) {
                val trailBar: @Composable (Modifier) -> Unit = { m ->
                    SegBar(EyeTrail.entries.map { it.name }, trail.ordinal, accent, m) { LiveEyeApp.setTrail(EyeTrail.entries[it]) }
                }
                if (paneW == 0 || paneW >= roomPx) EyeCtlRow("TRAIL") {
                    trailBar(Modifier.weight(1f))
                    ToggleBox("FREEZE", frozen, accent, Modifier.fillMaxHeight()) { LiveEyeApp.toggleFreeze() }
                    ToggleBox("CLEAR", false, accent, Modifier.fillMaxHeight()) { LiveEyeApp.clear() }
                } else Column(verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    // a narrow pane: FREEZE and CLEAR on a row of their own, so SHORT and LONG keep their room
                    EyeCtlRow("TRAIL") { trailBar(Modifier.weight(1f)) }
                    EyeCtlRow("") {
                        ToggleBox("FREEZE", frozen, accent, Modifier.weight(1f).fillMaxHeight()) { LiveEyeApp.toggleFreeze() }
                        ToggleBox("CLEAR", false, accent, Modifier.weight(1f).fillMaxHeight()) { LiveEyeApp.clear() }
                    }
                }
            }
            Text(LIVE_EYE_ABOUT, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f),
                modifier = Modifier.fillMaxWidth().padding(top = d.dp(2f)))
        }
    }
    if (d.wide) AdaptivePane(face = face, visual = visual) {
        ScrollColumn(Modifier.fillMaxSize()) { controls() }
    } else {
        // a phone: one scrolling column, as the web is at phone width: the readout, the waterfall, then the eye and the controls
        val wfH = (LocalConfiguration.current.screenHeightDp * 0.3f).coerceIn(170f, 320f).dp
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
private fun EyeCtlRow(label: String, content: @Composable RowScope.() -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Box(Modifier.width(d.dp(56f))) { RowLabel(label) }
        content()
    }
}

/** RATE: AUTO, or symbols a second typed in and set (Enter or SET). */
@Composable
private fun RateRow(symRate: Double, accent: Color) {
    val d = rememberDims()
    val focus = LocalFocusManager.current
    val tm = rememberTextMeasurer()
    var text by remember { mutableStateOf(rateField(symRate)) }
    fun commit() {
        val v = text.replace(',', '.').trim().toDoubleOrNull()
        if (v != null && v > 0 && v.isFinite()) { LiveEyeApp.setRate(v); focus.clearFocus() }
    }
    EyeCtlRow("RATE") {
        ToggleBox("AUTO", symRate <= 0, accent, Modifier.fillMaxHeight()) { LiveEyeApp.setRate(0.0); text = "" }
        val shape = RoundedCornerShape(d.dp(12f))
        Box(Modifier.weight(1f).fillMaxHeight().heightIn(min = d.dp(40f)).clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape)
            .padding(horizontal = d.dp(10f)), contentAlignment = Alignment.CenterStart) {
            // the hint whole, or its short form where the field is too narrow for it
            val hint = TextStyle(fontFamily = Mono, fontSize = d.sp(12f))
            // the field's width, measured as it lays out (the row asks its children for intrinsic heights, which
            // BoxWithConstraints cannot answer)
            var fieldW by remember { mutableIntStateOf(0) }
            Box(Modifier.fillMaxWidth().onSizeChanged { fieldW = it.width }, contentAlignment = Alignment.CenterStart) {
                val fits = fieldW == 0 || tm.measure(RATE_HINT, hint, maxLines = 1, softWrap = false).size.width <= fieldW
                if (text.isEmpty()) Text(if (fits) RATE_HINT else RATE_HINT_SHORT, color = Palette.muted, style = hint, maxLines = 1, softWrap = false)
            }
            BasicTextField(text, { v -> text = v.filter { it.isDigit() || it == '.' || it == ',' }.take(12) }, singleLine = true, cursorBrush = SolidColor(accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f)), modifier = Modifier.fillMaxWidth())
        }
        ToggleBox("SET", false, accent, Modifier.fillMaxHeight()) { commit() }
    }
}

/** The lock and what was read, then why (the web's le-status). */
@Composable
private fun StatusLine(s: EyeSnap?, frozen: Boolean) {
    val d = rememberDims()
    val st = s?.state ?: EyeState.SEARCHING
    val read = s?.let { readingOf(it) } ?: ""
    Column(Modifier.fillMaxWidth().padding(top = d.dp(2f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        WrapRow(gap = d.dp(8f)) {
            when (st) {
                EyeState.LOCKED -> EyePill("LOCKED", Color(0xFF05080A), Palette.ok, Palette.ok)
                EyeState.HOLDING -> EyePill("HOLDING", Palette.accent2, Palette.accent2, Palette.surface)
                EyeState.SEARCHING -> EyePill("SEARCHING", Palette.muted, Palette.line, Palette.surface)
            }
            if (frozen) EyePill("FROZEN", Palette.accent, Palette.accent, Palette.surface)
            if (read.isNotEmpty()) Text(read, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(12f))
        }
        Text(orDash((s?.why?.ifEmpty { null } ?: "listening") + (s?.let { handWords(it) }?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")),
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f))
    }
}

@Composable
private fun EyePill(text: String, ink: Color, edge: Color, fill: Color) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    Text(text, color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.5.sp, maxLines = 1, softWrap = false,
        modifier = Modifier.clip(shape).background(fill).border(1.dp, edge, shape).padding(horizontal = d.dp(9f), vertical = d.dp(3f)))
}

/** The eye and the I×Q view: side by side, the eye twice as wide, or stacked on a phone. */
@Composable
private fun EyeViews(s: EyeSnap?, trail: Int, accent: Color, wide: Boolean) {
    val d = rememberDims()
    val tm = rememberTextMeasurer()
    val k = EyeColors(Palette.ink, accent, Palette.accent2, Palette.muted, Palette.paper, Palette.ok)
    val shape = RoundedCornerShape(d.dp(8f))
    val screenH = LocalConfiguration.current.screenHeightDp
    val screenW = LocalConfiguration.current.screenWidthDp
    val box = Modifier.clip(shape).border(1.dp, Palette.line, shape)
    if (wide) {
        val h = (screenH * 0.34f).coerceIn(220f, 420f).dp
        Row(Modifier.fillMaxWidth().height(h), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Canvas(box.weight(2f).fillMaxHeight()) { paintLiveEye(tm, s, trail, k) }
            Canvas(box.weight(1f).fillMaxHeight()) { paintLiveIq(tm, s, k) }
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Canvas(box.fillMaxWidth().height(maxOf(200f, screenH * 0.3f).dp)) { paintLiveEye(tm, s, trail, k) }
            Canvas(box.fillMaxWidth().height(minOf(screenW * 0.8f, 320f).dp)) { paintLiveIq(tm, s, k) }
        }
    }
}
