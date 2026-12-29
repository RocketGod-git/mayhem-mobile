package com.rocketgod.mayhem.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt

/** The groups the phone's readout is built from, top to bottom: unit and the weight of each digit in it. */
private val GROUPS = listOf(
    listOf(1_000_000_000L) to "GHz",
    listOf(100_000_000L, 10_000_000L, 1_000_000L) to "MHz",
    listOf(100_000L, 10_000L, 1_000L) to "kHz",
    listOf(100L, 10L, 1L) to "Hz",
)

/** A separator takes half a digit's width, so the digits get the rest. */
private const val DOT_WIDTH = 0.5f

/**
 * The frequency as digits from 1 GHz down to 1 Hz, each its own control, as `ui/Readout.kt` draws it: click the upper
 * half of a digit to add one of its weight, the lower half to take one away. Leading zeros are dimmed so the eye lands
 * on the live digits, each group is captioned with its unit, and every tunable digit carries the faint chevrons the
 * phone draws for a fingertip.
 */
@Composable
fun FreqDigits(
    hz: Long,
    tint: Color,
    big: Boolean = false,
    glow: Color? = null,
    modifier: Modifier = Modifier,
    onTune: ((Long) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // the advance of one digit at 100 sp: the row is sized from it to fill the width it is given
    val digit100 = remember(density) {
        measurer.measure("0", TextStyle(fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = 100.sp))
            .size.width.toFloat()
    }
    // Below 1 GHz the GHz digit is a zero nobody taps, so it goes and the rest get its width.
    val groups = if (hz >= 1_000_000_000L) GROUPS else GROUPS.drop(1)
    val chars = groups.sumOf { it.first.size } + (groups.size - 1) * DOT_WIDTH
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val fit = if (constraints.hasBoundedWidth && digit100 > 0f) constraints.maxWidth * 0.98f / chars / digit100 * 100f else 99f
        val fs = fit.coerceIn(26f, if (big) 72f else 60f).sp
        val fsPx = with(density) { fs.toPx() }
        var lead = true
        Row(verticalAlignment = Alignment.Bottom) {
            groups.forEachIndexed { gi, (weights, unit) ->
                if (gi > 0) Dot(fs)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row {
                        for (w in weights) {
                            val v = ((hz / w) % 10).toInt()
                            if (v != 0 || w <= 1_000_000L) lead = false
                            val dim = lead
                            val base = when {
                                dim -> Palette.muted.copy(alpha = 0.4f)
                                w >= 1_000_000L -> Palette.ink
                                else -> tint
                            }
                            val groupLabelStyle = TextStyle(fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = fs)
                            Text(
                                "$v",
                                color = base,
                                fontFamily = Mono,
                                fontWeight = if (w >= 1_000_000L) FontWeight.Black else FontWeight.Bold,
                                fontSize = fs,
                                style = if (glow != null && !dim) {
                                    TextStyle(fontFamily = Mono, shadow = Shadow(glow.copy(alpha = 0.6f), blurRadius = fsPx * 0.45f))
                                } else groupLabelStyle,
                                modifier = (if (onTune == null) Modifier else Modifier.drawBehind {
                                    // faint chevrons on every tunable digit: nothing on a desktop reveals them on hover
                                    val t = fsPx * 0.14f; val cx = size.width / 2
                                    val hint = Palette.accent2.copy(alpha = 0.35f)
                                    drawPath(Path().apply { moveTo(cx - t, t); lineTo(cx + t, t); lineTo(cx, 0f); close() }, hint)
                                    drawPath(
                                        Path().apply {
                                            moveTo(cx - t, size.height - t); lineTo(cx + t, size.height - t); lineTo(cx, size.height); close()
                                        },
                                        hint,
                                    )
                                }).then(
                                    if (onTune == null) Modifier else Modifier.pointerInput(w, hz) {
                                        detectTapGestures { at ->
                                            val up = at.y < size.height / 2f
                                            onTune.invoke(hz + if (up) w else -w)
                                        }
                                    },
                                ),
                            )
                        }
                    }
                    Text(unit, color = Palette.muted, fontFamily = Mono, fontSize = 8.sp, letterSpacing = 1.sp)
                }
            }
        }
    }
}

/** The dot between two groups: half a digit wide, sized by [layout] so it sits on the digits' baseline. */
@Composable
private fun Dot(fs: androidx.compose.ui.unit.TextUnit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.layout { measurable, constraints ->
            // the phone's trick: measure at the digit's width, then take up half of it
            val placeable = measurable.measure(constraints.copy(minWidth = 0))
            val w = (placeable.width * DOT_WIDTH).roundToInt()
            layout(w, placeable.height) { placeable.place((w - placeable.width) / 2, 0) }
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text("0", color = Color.Transparent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = fs)
            Text(".", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = fs)
        }
        Text(" ", color = Color.Transparent, fontFamily = Mono, fontSize = 8.sp, letterSpacing = 1.sp)
    }
}

/** The band's level, 0..45 dB over the floor, as `ui/Controls.kt` draws it: a filled fraction of a hairline bar. */
@Composable
fun LevelBar(levelDb: Float, accent: Color, modifier: Modifier = Modifier) {
    val frac = (levelDb / 45f).coerceIn(0f, 1f)
    Box(modifier.clip(RoundedCornerShape(2.dp)).background(Palette.line)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(accent))
    }
}

/**
 * The tuned frequency with digit tuning and keypad entry, then the level bar, as `ui/Readout.kt` composes them: the
 * digits take the whole width, the two small controls sit under them either side of the level bar.
 */
@Composable
fun FreqReadout(
    accent: Color,
    hz: Long,
    level: Float,
    big: Boolean = false,
    onTune: ((Long) -> Unit)? = { com.rocketgod.mayhem.core.SdrEngine.tune(it) },
    onCentre: (() -> Unit)? = null,
) {
    var keying by remember { mutableStateOf(false) }
    if (keying) FreqKeypad(hz, accent) { f ->
        keying = false
        if (f != null) onTune?.invoke(f)
    }
    FreqDigits(hz, accent, big = big, glow = accent, modifier = Modifier.fillMaxWidth(), onTune = onTune)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (onTune != null) {
            Text(
                "KEYPAD",
                color = Palette.muted,
                fontFamily = Mono,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .border(1.dp, Palette.line, RoundedCornerShape(4.dp))
                    .clickable { keying = true }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (onCentre != null) {
            Text(
                "CENTRE",
                color = Palette.accent,
                fontFamily = Mono,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .border(1.dp, Palette.line, RoundedCornerShape(4.dp))
                    .clickable { onCentre() }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Spacer8()
        LevelBar(level, accent, Modifier.weight(1f).height(4.dp))
    }
}

@Composable
private fun Spacer8() = Box(Modifier.width(8.dp))

/** The keypad entry's length cap, shared by the guard and the visible hint so a dropped key is never a silent no-op. */
private const val MAX_ENTRY = 12

/**
 * The app's keypad, reduced to a desktop pad: the entry reads back in MHz as it is typed, ← takes a digit off, ✓
 * tunes, × leaves the dial alone. Same mono tiles and hairline borders as the phone's `ui/Keypad.kt`.
 */
@Composable
fun FreqKeypad(hz: Long, accent: Color, onDone: (Long?) -> Unit) {
    var entry by remember { mutableStateOf("%.6f".format(Locale.US, hz / 1e6).trimEnd('0').trimEnd('.')) }
    val value = entry.toDoubleOrNull()
    // A dial has to be a positive frequency: empty, "." and zero cannot be tuned (the phone rejects v <= 0 too).
    val target = value?.takeIf { it.isFinite() && it > 0.0 }?.let { Math.round(it * 1e6) }?.takeIf { it > 0 }
    val full = entry.length >= MAX_ENTRY
    val hint = "%.6f".format(Locale.US, hz / 1e6).trimEnd('0').trimEnd('.')
    fun key(k: String) {
        when (k) {
            "←" -> if (entry.isNotEmpty()) entry = entry.dropLast(1)
            // round, not truncate: 92.3 MHz typed back must reach 92_300_000, not 92_299_999
            "✓" -> target?.let(onDone)
            "×" -> onDone(null)
            else -> if (!full && !(k == "." && entry.contains('.'))) entry += k
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                // An empty field shows the dial dim as a hint, as the phone does, never a fake "0 MHz".
                if (entry.isEmpty()) "$hint MHz" else "$entry MHz",
                color = if (entry.isEmpty()) Palette.muted else accent,
                fontFamily = Mono,
                fontWeight = FontWeight.Black,
                fontSize = 20.sp,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Start,
            )
            if (full) {
                Text("$MAX_ENTRY digits max", color = Palette.muted, fontFamily = Mono, fontSize = 9.sp, letterSpacing = 0.5.sp)
                Spacer8()
            }
            PadKey("×") { key("×") }
        }
        for (row in listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(".", "0", "←"))) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (k in row) PadKey(k, wide = true) { key(k) }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            PadKey("✓ TUNE", wide = true, accent = true, enabled = target != null) { key("✓") }
        }
    }
}

@Composable
private fun PadKey(text: String, wide: Boolean = false, accent: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        color = when {
            !enabled -> Palette.muted.copy(alpha = 0.45f)
            accent -> Palette.accent
            else -> Palette.ink
        },
        fontFamily = Mono,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .then(if (wide) Modifier.fillMaxWidth(0.32f) else Modifier)
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.surface)
            .border(1.dp, if (accent && enabled) Palette.accent else Palette.line, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 8.dp),
    )
}
