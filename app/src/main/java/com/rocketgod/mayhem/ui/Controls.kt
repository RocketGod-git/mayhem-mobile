package com.rocketgod.mayhem.ui

import androidx.compose.ui.composed
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.RepeatMode
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rocketgod.mayhem.core.Scanner
import com.rocketgod.mayhem.core.SdrEngine
import kotlinx.coroutines.launch

@Composable
fun Chip(label: String, selected: Boolean, accent: Color, modifier: Modifier = Modifier, dim: Boolean = false, onClick: () -> Unit) {
    val d = rememberDims()
    val haptic = LocalHapticFeedback.current
    // a phone's chip is a 44 dp target (Layered Glass and the flat skins alike)
    val tall = d.cls == ScreenClass.COMPACT
    Box(
        modifier.alpha(if (dim) 0.38f else 1f).then(if (tall) Modifier.heightIn(min = 44.dp) else Modifier)
            .pressable(look = Modifier.control(accent, selected)) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() }.padding(vertical = d.dp(9f), horizontal = d.dp(6f)),
        contentAlignment = Alignment.Center
    ) {
        // A label that does not fit steps its size down a little first (FRS/GMRS used to break at the slash); past that
        // it wraps and the chip grows, never cut.
        var fit by remember(label) { mutableFloatStateOf(1f) }
        val shrinking = fit > 0.75f
        Text(label, color = if (selected) (if (Palette.glass) Glass.litInk else inkOn(accent)) else Palette.ink, fontFamily = Mono, fontSize = d.sp(12f) * fit,
            fontWeight = FontWeight.Bold, softWrap = !shrinking,
            onTextLayout = { r -> if (shrinking && r.didOverflowWidth) fit *= 0.9f })
    }
}

/** Where a transmit control would be, on a radio that cannot transmit: says so, and what would. */
@Composable
fun ReceiveOnlyNote(accent: Color) {
    val d = rememberDims()
    Column(Modifier.fillMaxWidth().alpha(0.85f).panel(Palette.line).padding(d.dp(12f))) {
        Text("${com.rocketgod.mayhem.core.Radio.name.uppercase()} RECEIVES ONLY", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 2.sp)
        Text("Transmitting needs a HackRF. Everything that listens works on this radio.", color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(top = d.dp(6f)))
    }
}

/**
 * Once ever, the first time a Pluto is set past its clean rate: what the wide view is and why audio breaks up there.
 * Audio is not muted; the note only says why.
 */
@Composable
internal fun PlutoWideDialog() {
    val show by com.rocketgod.mayhem.core.SdrEngine.plutoWideNote.collectAsState()
    if (!show) return
    val done = { com.rocketgod.mayhem.core.SdrEngine.plutoWideNoteSeen() }
    AlertDialog(
        onDismissRequest = done,
        containerColor = Palette.surface,
        titleContentColor = Palette.accent,
        textContentColor = Palette.ink,
        title = { Text("Wide view on the Pluto", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("The Pluto's USB 2.0 link carries about 6 MHz of samples at a time. Past that, the view shows short full-width snapshots, many a second, so you see the whole span at once.",
                    fontFamily = Mono, modifier = Modifier.padding(bottom = 8.dp))
                Text("Audio needs every sample, so it breaks up here. Step back to 6 MHz to listen.", fontFamily = Mono)
            }
        },
        confirmButton = { TextButton(onClick = done) { Text("GOT IT", color = Palette.accent, fontFamily = Mono, fontWeight = FontWeight.Bold) } },
    )
}

/** First-enable warning for a bias tee (RTL-SDR 4.5 V, HackRF antenna power 3.3 V): DC on the antenna port can damage the wrong gear. */
@Composable
internal fun BiasTeeDialog(accent: Color, volts: Double, radioName: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = Palette.surface,
        titleContentColor = accent,
        textContentColor = Palette.ink,
        title = { Text("Bias-tee: DC on the antenna port", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text("This puts about $volts V DC on the $radioName's antenna port to power an inline LNA.", fontFamily = Mono, modifier = Modifier.padding(bottom = 6.dp))
                Text("• Only turn it on with a bias-tee-ready LNA or feed.", fontFamily = Mono, color = Palette.muted, fontSize = 12.sp)
                Text("• Never into a plain antenna, a shorted feed, or gear that isn't DC-blocked.", fontFamily = Mono, color = Palette.muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("ENABLE BIAS-T", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("CANCEL", color = Palette.muted, fontFamily = Mono) } },
    )
}

/** Small uppercase caption above a control group. */
@Composable
fun SectionLabel(text: String) {
    val d = rememberDims()
    Text(text, color = Glass.muted, fontFamily = Mono, fontWeight = if (Palette.glass) FontWeight.Bold else null, fontSize = d.sp(9f), letterSpacing = 2.sp,
        modifier = Modifier.padding(top = d.dp(8f), bottom = d.dp(4f), start = 2.dp))
}

/** Peak-over-floor level meter, 0..45 dB → full width. */
@Composable
fun LevelBar(levelDb: Float, accent: Color, modifier: Modifier = Modifier) {
    val frac = (levelDb / 45f).coerceIn(0f, 1f)
    Box(modifier.clip(RoundedCornerShape(2.dp)).background(Palette.line)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(accent))
    }
}

/** A [Chip]-sized button holding an icon instead of a word. */
@Composable
fun IconChip(icon: ImageVector, description: String, accent: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val d = rememberDims()
    val haptic = LocalHapticFeedback.current
    Box(
        modifier.then(if (d.cls == ScreenClass.COMPACT) Modifier.heightIn(min = 44.dp) else Modifier)
            .pressable(look = Modifier.control(accent, false)) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() }
            .padding(vertical = d.dp(8f), horizontal = d.dp(10f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = description, tint = Palette.ink, modifier = Modifier.size(d.dp(18f)))
    }
}

/** Material's full-screen and exit-full-screen glyphs (Apache-2.0), kept as path data so no icon library is pulled in. */
val FullscreenIcon: ImageVector by lazy { pathIcon("Fullscreen", "M7 14H5v5h5v-2H7v-3zm-2-4h2V7h3V5H5v5zm12 7h-3v2h5v-5h-2v3zM14 5v2h3v3h2V5h-5z") }
/** Material's speaker glyphs: sound on, and muted. */
val SpeakerIcon: ImageVector by lazy { pathIcon("Speaker", "M3 9v6h4l5 5V4L7 9H3zm13.5 3A4.5 4.5 0 0 0 14 7.97v8.05c1.48-.73 2.5-2.25 2.5-4.02zM14 3.23v2.06c2.89.86 5 3.54 5 6.71s-2.11 5.85-5 6.71v2.06c4.01-.91 7-4.49 7-8.77s-2.99-7.86-7-8.77z") }
val SpeakerOffIcon: ImageVector by lazy { pathIcon("SpeakerOff", "M16.5 12A4.5 4.5 0 0 0 14 7.97v2.21l2.45 2.45c.03-.2.05-.41.05-.63zm2.5 0c0 .94-.2 1.82-.54 2.64l1.51 1.51A8.8 8.8 0 0 0 21 12c0-4.28-2.99-7.86-7-8.77v2.06c2.89.86 5 3.54 5 6.71zM4.27 3 3 4.27 7.73 9H3v6h4l5 5v-6.73l4.25 4.25c-.67.52-1.42.93-2.25 1.18v2.06a8.99 8.99 0 0 0 3.69-1.81L19.73 21 21 19.73l-9-9L4.27 3zM12 4 9.91 6.09 12 8.18V4z") }
/** Material's apps grid and star, for HOME and FAVES in the top bar. */
val AppsIcon: ImageVector by lazy { pathIcon("Apps", "M4 8h4V4H4v4zm6 12h4v-4h-4v4zm-6 0h4v-4H4v4zm0-6h4v-4H4v4zm6 0h4v-4h-4v4zm6-10v4h4V4h-4zm-6 4h4V4h-4v4zm6 6h4v-4h-4v4zm0 6h4v-4h-4v4z") }
val StarIcon: ImageVector by lazy { pathIcon("Star", "M12 17.27 18.18 21l-1.64-7.03L22 9.24l-7.19-.61L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21z") }
/** Material's tune (sliders) glyph, for RADIO. */
val TuneIcon: ImageVector by lazy { pathIcon("Tune", "M3 17v2h6v-2H3zM3 5v2h10V5H3zm10 16v-2h8v-2h-8v-2h-2v6h2zM7 9v2H3v2h4v2h2V9H7zm14 4v-2H11v2h10zm-6-4h2V7h4V5h-4V3h-2v6z") }
/** Material's settings gear. */
val GearIcon: ImageVector by lazy { pathIcon("Gear", "M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.49.49 0 0 0-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.48.48 0 0 0-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96a.49.49 0 0 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32a.49.49 0 0 0-.12-.61l-2.01-1.58zM12 15.6A3.6 3.6 0 1 1 12 8.4a3.6 3.6 0 0 1 0 7.2z") }

/** One tap: Mayhem's own sound on or off. The phone's volume buttons still set how loud. */
@Composable
fun SpeakerButton(modifier: Modifier = Modifier, size: Dp = 20.dp) {
    val muted by SdrEngine.muted.collectAsState()
    val haptic = LocalHapticFeedback.current
    Box(modifier.clip(RoundedCornerShape(6.dp)).clickable { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); SdrEngine.toggleMute() }.padding(4.dp),
        contentAlignment = Alignment.Center) {
        Icon(if (muted) SpeakerOffIcon else SpeakerIcon, contentDescription = if (muted) "Unmute" else "Mute",
            tint = if (muted) Palette.danger else Palette.muted, modifier = Modifier.size(size))
    }
}

/** Material's delete glyph, for CLEAR. */
/** A waterfall: rows of spectrum stacked over time, for the WATERFALL on / off button. */
val WaterfallIcon: ImageVector by lazy { pathIcon("Waterfall", "M3 4h18v3H3V4zm0 5h18v3H3V9zm0 5h18v2.5H3V14zm0 4.5h18V20H3v-1.5z") }
val InfoIcon: ImageVector by lazy { pathIcon("Info", "M11 7h2v2h-2zm0 4h2v6h-2zm1-9C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 18c-4.41 0-8-3.59-8-8s3.59-8 8-8 8 3.59 8 8-3.59 8-8 8z") }
val PauseIcon: ImageVector by lazy { pathIcon("Pause", "M6 19h4V5H6v14zm8-14v14h4V5h-4z") }
val PlayIcon: ImageVector by lazy { pathIcon("Play", "M8 5v14l11-7z") }
val ClearIcon: ImageVector by lazy { pathIcon("Clear", "M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z") }

val FullscreenExitIcon: ImageVector by lazy { pathIcon("FullscreenExit", "M5 16h3v3h2v-5H5v2zm3-8H5v2h5V5H8v3zm6 11h2v-3h3v-2h-5v5zm2-11V5h-2v5h5V8h-3z") }

private fun pathIcon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(path), fill = SolidColor(Color.Black)).build()

/** Frequency presets: label → Hz. */
@Composable
fun PresetRow(accent: Color, presets: List<Pair<String, Long>>, title: String = "PRESETS", onPick: (Long) -> Unit = { SdrEngine.tune(it) }) {
    val d = rememberDims()
    val freq by SdrEngine.freqHz.collectAsState()
    SectionLabel(title)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
        for ((label, hz) in presets) Chip(label, selected = freq == hz, accent = accent, modifier = Modifier.weight(1f)) { onPick(hz) }
    }
}

/**
 * Monospace scrolling log with striped rows, newest at the top.
 *
 * Given the log's running [total], each row is keyed by its place in the whole history, so a reader scrolled down
 * into older lines holds still while new ones arrive above instead of having the list slide out from under them.
 * At the top it follows new lines; scrolled away, a pill counts what has come in and jumps back. Without a total
 * (a paused log, a list that is not newest-first) it is a plain list.
 */
@Composable
fun LogList(lines: List<String>, modifier: Modifier = Modifier, empty: String = "listening…", total: Int? = null,
            accent: Color = Palette.accent,
            /** An [EMPTY] key: the list waits with that app's empty state (glyph, title, tips) instead of [empty]. */
            emptyKey: String? = null, onTap: ((String) -> Unit)? = null) {
    val d = rememberDims()
    val state = rememberLazyListState()
    Box(modifier.panel()) {
        if (lines.isEmpty() && emptyKey != null && EMPTY.containsKey(emptyKey)) {
            EmptyState(emptyKey, Modifier.fillMaxSize(), accent)
        } else if (lines.isEmpty()) {
            Text(empty, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(d.dp(10f)))
        } else {
            val follow = rememberFollowNewest(state, (total ?: 0).toLong(), enabled = total != null)
            // each line keeps its own stripe (by its place in the whole log, not on screen, so stripes hold still as
            // lines arrive), the time goes quiet, and its kind (MESHCORE, ERT, POCSAG...) takes a color of its own,
            // repeated as a thin bar down the line's left edge, so a glance tells one line and one kind from the next
            // A line with parts ("head · detail · detail") is two lines on purpose: the head (time or frequency and
            // level, the kind, the subject) over its details a size smaller, instead of a long line that wraps a few
            // characters. Each row's bar is inset top and bottom so rows of one kind still read as separate.
            val row: @Composable (Int, String) -> Unit = { i, l -> LogLine(i, l, if (total != null) total - i else lines.size - i, accent, onTap) }
            LazyColumn(Modifier.fillMaxSize().scrollGlow(state).padding(horizontal = d.dp(6f), vertical = d.dp(4f)), state = state) {
                if (total != null) itemsIndexed(lines, key = { i, _ -> total - i }) { i, l -> row(i, l) }
                else itemsIndexed(lines) { i, l -> row(i, l) }
            }
            if (total != null) NewestPill(follow, state, (total - follow.seen).toInt(), accent, Modifier.align(Alignment.TopCenter))
        }
    }
}

/** One line of a log: its stripe, its kind's color and bar, the subject chip, and the details under it. [n] is its number
 *  in the whole log (stripes hold still as lines arrive). Shared by [LogList] and pages that list a log in their own scroll. */
@Composable
fun LogLine(i: Int, l: String, n: Int, accent: Color = Palette.accent, onTap: ((String) -> Unit)? = null) {
    val d = rememberDims()
    val k = logKind(l)
    val kc = k?.let { logKindColor(it.second, accent) }
    val cut = l.indexOf(" · ").let { if (it > 0 && (k == null || it > k.first + k.second.length)) it else -1 }
    val head = if (cut > 0) l.substring(0, cut) else l
    val tail = if (cut > 0) l.substring(cut + 3) else null
    // the subject (a node, a device, a name: what follows the kind) gets a color of its own from its name, so
    // the same node is the same color every time it repeats; the bar takes it too
    val rest = if (k != null) head.substring(k.first + k.second.length) else ""
    // only a real identifier is a subject: a label and its ID ("node D7", "ID 12345678") or a bare ID
    // ("!61f882d4"); a frequency, a rate or a path is not, and its row takes the kind's color
    val subj = logSubject(rest)
    val sc = subj?.let { logNodeColor(it, kc) }
    val bar = sc ?: kc
    val m = Modifier.fillMaxWidth()
        .background(if (n % 2 == 0) Palette.ink.copy(alpha = 0.035f) else Color.Transparent, RoundedCornerShape(4.dp))
        .drawBehind {
            if (bar != null) { val inset = 3.dp.toPx(); drawRoundRect(bar, topLeft = Offset(0f, inset), size = Size(3.dp.toPx(), size.height - 2 * inset), cornerRadius = CornerRadius(1.5.dp.toPx())) }
        }
        .padding(vertical = d.dp(4f), horizontal = d.dp(8f))
    val base = if (i == 0) Palette.ink else Palette.ink.copy(alpha = 0.88f)
    val text = buildAnnotatedString {
        if (k == null) withStyle(SpanStyle(color = base)) { append(head) }
        else {
            withStyle(SpanStyle(color = Palette.muted)) { append(head.substring(0, k.first)) }
            withStyle(SpanStyle(color = kc!!, fontWeight = FontWeight.Bold)) { append(k.second) }
            val at = if (subj != null) rest.indexOf(subj) else -1
            if (subj != null && sc != null && at >= 0) {
                append(rest.substring(0, at))
                // a tinted chip: the node's color on a wash of itself
                withStyle(SpanStyle(color = sc, fontWeight = FontWeight.Bold, background = sc.copy(alpha = 0.16f))) { append(" $subj ") }
                withStyle(SpanStyle(color = base, fontWeight = FontWeight.SemiBold)) { append(rest.substring(at + subj.length)) }
            } else withStyle(SpanStyle(color = base, fontWeight = FontWeight.SemiBold)) { append(rest) }
        }
    }
    Column(if (onTap != null) m.clickable { onTap(l) } else m) {
        Text(text, fontFamily = Mono, fontSize = d.sp(11f))
        if (tail != null) Text(tail, color = Palette.ink.copy(alpha = 0.6f), fontFamily = Mono, fontSize = d.sp(10f),
            modifier = Modifier.padding(top = d.dp(1f)))
    }
}

/** A log line's kind: the first all-caps word after its leading time ("12:01:02 MESHCORE ..."), with where it starts. */
internal fun logKind(l: String): Pair<Int, String>? {
    // "12:01:02 MESHCORE ...", or a line that leads with its frequency and level ("910.649 +32 dB F6E56B node D7 ...",
    // whose first word after them, a network or a protocol, is its kind)
    val m = LOG_KIND.find(l) ?: LOG_KIND_FREQ.find(l) ?: return null
    return m.groups[1]!!.range.first to m.groups[1]!!.value
}
private val LOG_KIND = Regex("""^\s*(?:\d{1,2}:\d{2}(?::\d{2})?(?:\.\d+)?\s+)?([A-Z][A-Z0-9_-]{2,})\b""")
private val LOG_KIND_FREQ = Regex("""^\s*\d+(?:\.\d+)?(?:\s*MHz)?\s+(?:[+-]?\d+(?:\.\d+)?\s*dB\s+)?([A-Za-z0-9][A-Za-z0-9_-]{2,})\b""")

/** The subject that follows a line's kind: a label and its ID ("node D7", "ID 12345678", "unit 5") or a bare ID with a
 *  letter in it ("!61f882d4", "C3"); null for a frequency, a rate, a path or nothing. */
internal fun logSubject(rest: String): String? {
    val t = rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (t.size >= 2 && LOG_LABEL.matches(t[0]) && LOG_ID.matches(t[1]) && !LOG_DECIMAL.matches(t[1])) return t[0] + " " + t[1]
    if (t.isNotEmpty() && LOG_BARE.matches(t[0])) return t[0]
    return null
}
private val LOG_LABEL = Regex("[A-Za-z]{2,8}")
private val LOG_ID = Regex("[!#]?[A-Za-z0-9_-]{1,12}")
private val LOG_BARE = Regex("[!#]?(?=.*[A-Za-z])[A-Za-z0-9_-]{2,12}")
private val LOG_DECIMAL = Regex("\\d+\\.\\d+")

/** Twelve saturated colors chosen to stay apart on the dark panel (and from each other) for kinds and nodes. */
internal val LOG_COLORS = listOf(
    Color(0xFF4C8DFF), Color(0xFFFFAF00), Color(0xFF3DDC84), Color(0xFF22D3EE), Color(0xFFA78BFA), Color(0xFFF472B6),
    Color(0xFFFB7185), Color(0xFFFACC15), Color(0xFF2DD4BF), Color(0xFFF97316), Color(0xFFC084FC), Color(0xFF84CC16))

/** One steady color per kind of line; the app's accent goes first. */
internal fun logKindColor(kind: String, accent: Color): Color {
    val i = Math.floorMod(kind.hashCode(), LOG_COLORS.size)
    return if (i == 0) accent else LOG_COLORS[i]
}

/** One steady color per node (or device, or name), so the same one reads the same every time it repeats. */
internal fun logNodeColor(name: String, avoid: Color? = null): Color {
    // never the kind's own color, so the chip stands apart from the word before it
    var i = Math.floorMod(name.hashCode() * 31 + 7, LOG_COLORS.size)
    if (LOG_COLORS[i] == avoid) i = (i + 1) % LOG_COLORS.size
    return LOG_COLORS[i]
}

/** Whether a newest-first list is following its newest entry, and which entry the reader last had at the top. */
class FollowNewest { var follow by mutableStateOf(true); var seen by mutableLongStateOf(0L) }

/**
 * Keep a newest-first list on its top entry while the reader is there. Only the reader's own drag away stops it —
 * the jump back up after a new entry does not — and coming back to the top starts it again. [newest] is anything
 * that grows with each new entry: an id, or a running count.
 */
@Composable
fun rememberFollowNewest(list: LazyListState, newest: Long, enabled: Boolean = true): FollowNewest {
    val f = remember { FollowNewest() }
    val dragged = list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(list) {
        snapshotFlow { (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 24) to dragged.value }
            .collect { (top, drag) -> if (top) f.follow = true else if (drag) f.follow = false }
    }
    LaunchedEffect(newest, f.follow, enabled) {
        if (!enabled || !f.follow) return@LaunchedEffect
        f.seen = newest
        if (list.firstVisibleItemIndex != 0) list.animateScrollToItem(0)
    }
    return f
}

/** [rememberFollowNewest] for a grid of cards (a newest-first grid keeps the card it had at the top, so a card that
 *  moved up landed above the view). */
@Composable
fun rememberFollowNewest(grid: LazyGridState, newest: Long, enabled: Boolean = true): FollowNewest {
    val f = remember { FollowNewest() }
    val dragged = grid.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(grid) {
        snapshotFlow { (grid.firstVisibleItemIndex == 0 && grid.firstVisibleItemScrollOffset < 24) to dragged.value }
            .collect { (top, drag) -> if (top) f.follow = true else if (drag) f.follow = false }
    }
    LaunchedEffect(newest, f.follow, enabled) {
        if (!enabled || !f.follow) return@LaunchedEffect
        f.seen = newest
        if (grid.firstVisibleItemIndex != 0 || grid.firstVisibleItemScrollOffset != 0) grid.animateScrollToItem(0)
    }
    return f
}

/** [NewestPill] over a grid of cards. */
@Composable
fun NewestPill(f: FollowNewest, grid: LazyGridState, fresh: Int, accent: Color, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val scope = rememberCoroutineScope()
    val away by remember(grid) { derivedStateOf { grid.firstVisibleItemIndex > 0 } }
    if (f.follow || !away) return
    Text(if (fresh > 0) "↑ $fresh NEW" else "↑ NEWEST", color = inkOn(accent), fontFamily = Mono, fontWeight = FontWeight.Bold,
        fontSize = d.sp(11f), 
        modifier = modifier.padding(top = d.dp(6f)).clip(RoundedCornerShape(50)).background(accent)
            .clickable { f.follow = true; scope.launch { grid.animateScrollToItem(0) } }
            .padding(horizontal = d.dp(12f), vertical = d.dp(4f)))
}

/** "↑ 3 NEW" over a newest-first list the reader has scrolled away from; a tap goes back to the top and follows again. */
@Composable
fun NewestPill(f: FollowNewest, list: LazyListState, fresh: Int, accent: Color, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val scope = rememberCoroutineScope()
    val away by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    if (f.follow || !away) return
    Text(if (fresh > 0) "↑ $fresh NEW" else "↑ NEWEST", color = inkOn(accent), fontFamily = Mono, fontWeight = FontWeight.Bold,
        fontSize = d.sp(11f), 
        modifier = modifier.padding(top = d.dp(6f)).clip(RoundedCornerShape(50)).background(accent)
            .clickable { f.follow = true; scope.launch { list.animateScrollToItem(0) } }
            .padding(horizontal = d.dp(12f), vertical = d.dp(4f)))
}

/**
 * A full-screen sheet for a log: its title, any extra [actions], the exit-full-screen button, then the content
 * filling the rest. Back closes it too. The content is the same composable the inline view uses, so filters and
 * state carry over.
 */
@Composable
fun FullscreenPanel(title: String, accent: Color, onClose: () -> Unit, actions: @Composable RowScope.() -> Unit = {},
                    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val d = rememberDims()
        Column(Modifier.fillMaxSize().background(if (Palette.glass) Glass.paneSolid else Palette.paper).padding(d.dp(10f))) {
            Row(Modifier.fillMaxWidth().padding(bottom = d.dp(6f)), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                Text(title, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 2.sp,
                    modifier = Modifier.weight(1f))
                actions()
                IconChip(FullscreenExitIcon, "Exit full screen", accent) { onClose() }
            }
            content()
            val current by com.rocketgod.mayhem.core.Apps.current.collectAsState()
            LocationCard(current)
        }
    }
}

/**
 * The full screen button a message window carries on its own top right corner, the way the waterfall carries its
 * corner controls, so it sits on the thing it opens.
 */
@Composable
fun FullCorner(onFull: () -> Unit, modifier: Modifier = Modifier) {
    val d = rememberDims()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val shape = RoundedCornerShape(d.dp(8f))
    Box(modifier.clip(shape).background(Palette.paper.copy(alpha = 0.72f)).border(1.dp, Palette.line, shape)
        .clickable { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove); onFull() }
        .padding(d.dp(7f))) {
        androidx.compose.material3.Icon(FullscreenIcon, contentDescription = "Full screen", tint = Palette.ink, modifier = Modifier.size(d.dp(16f)))
    }
}

/** A message window with its [FullCorner] on the top right; [onFull] null leaves the window bare (already full screen). */
@Composable
fun FullWindow(onFull: (() -> Unit)?, modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    val d = rememberDims()
    Box(modifier) {
        content()
        if (onFull != null) FullCorner(onFull, Modifier.align(Alignment.TopEnd).padding(d.dp(6f)))
    }
}

/**
 * Two-pane on wide screens (visual left, controls right), stacked on phones. On a phone the waterfall always takes
 * the room nobody else needs:
 *
 *  - [share] off (controls that scroll): the controls take their own height and the visual flexes into the rest,
 *    never below [visualHeightNarrow] (or 40% of the pane); controls taller than what is left scroll.
 *  - [share] on (the controls hold a log or list with a weight): the visual and that list split what is left
 *    evenly, so a waterfall is as tall as the log beside it.
 *
 * [face] is a card that keeps its own height above the visual (the frequency card), so the even split is between
 * the waterfall and the log, not the card and the log.
 *
 * [stacked]: on a wide screen, short controls go beside the face along the top and the visual takes the full width
 * below, instead of a tall controls pane that sits mostly empty (Looking Glass, Capture).
 */
@Composable
fun AdaptivePane(
    visualHeightNarrow: Dp? = null,
    share: Boolean = false,
    face: (@Composable () -> Unit)? = null,
    stacked: Boolean = false,
    /** No waterfall at all: the controls (and their list) take its room. */
    noVisual: Boolean = false,
    /** The visual as a slim strip this tall (Mesh): the face, then the strip at full width, then the controls taking all
     *  the rest of the height, on every screen width. Null: the usual split. */
    slimVisual: Dp? = null,
    visual: @Composable (Modifier) -> Unit,
    controls: @Composable ColumnScope.() -> Unit
) {
    val d = rememberDims()
    if (slimVisual != null) BoxWithConstraints(Modifier.fillMaxSize()) {
        // On a phone the card and the strip can leave the controls and their window only a sliver: then the page
        // scrolls and the controls get [roomy] of the screen, so their window keeps real room under the tiles.
        val total = maxHeight
        val roomy = total * 0.85f
        val density = LocalDensity.current
        var room by remember(total) { mutableStateOf<Dp?>(null) }
        val scroll = rememberScrollState()
        val fixed = room
        Column(if (fixed != null) Modifier.fillMaxWidth().scrollGlow(scroll).verticalScroll(scroll) else Modifier.fillMaxSize()) {
            if (face != null) Box(Modifier.fillMaxWidth().padding(bottom = d.dp(6f))) { face() }
            if (!noVisual) visual(Modifier.fillMaxWidth().height(slimVisual))
            Column(if (fixed != null) Modifier.fillMaxWidth().height(fixed) else Modifier.fillMaxWidth().weight(1f).onSizeChanged { px ->
                val h = with(density) { px.height.toDp() }
                if (!d.wide && h < roomy) room = roomy
            }) { controls() }
        }
    } else if (FoldState.hinged && (d.fold != FoldPose.FLAT || (d.wide && !stacked))) {
        // A foldable: the wide layout, the book pose and the tabletop pose are one layout, so the readout, the
        // waterfall and the controls slide into place as the device folds and unfolds, and none of them sits on the
        // fold. Book: the readout and waterfall before the fold, the controls after it. Tabletop: the readout and
        // waterfall over the fold, the controls under it, in reach.
        FoldPanes(d.dp(10f), Modifier.fillMaxSize(), first = {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                face?.invoke()
                if (!noVisual) Box(Modifier.fillMaxWidth().weight(1f)) { visual(Modifier.fillMaxSize()) }
            }
        }, second = { ControlsPane(Modifier.fillMaxSize(), controls) })
    } else if (d.wide && stacked) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // a list among the controls ([share]) needs a height to fill: the top gets 45%, the visual the rest
            val top = if (share) Modifier.fillMaxWidth().height(maxHeight * 0.45f) else Modifier.fillMaxWidth()
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Row(top, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
                    Column(Modifier.weight(1.35f), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) { face?.invoke() }
                    Column(Modifier.weight(1f).then(if (share) Modifier.fillMaxHeight() else Modifier)) { controls() }
                }
                if (!noVisual) Box(Modifier.fillMaxWidth().weight(1f)) { visual(Modifier.fillMaxSize()) }
            }
        }
    } else if (d.wide) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            Column(Modifier.weight(1.35f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                face?.invoke()
                if (!noVisual) Box(Modifier.fillMaxWidth().weight(1f)) { visual(Modifier.fillMaxSize()) }
            }
            ControlsPane(Modifier.weight(1f).fillMaxHeight(), controls)
        }
    } else {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val total = maxHeight
            if (share) {
                // Under the card and the controls a phone can leave the waterfall and the list only a strip (more so with a
                // big display or font size). Then the page scrolls instead: the waterfall keeps the height it had (never
                // under [visFloor]) and the list below it gets [listRoom], so scrolled down the messages have most of the
                // screen. A phone that gives the list [cramped] or more lays out as it always has.
                val density = LocalDensity.current
                val cramped = maxOf(160.dp, total * 0.25f)
                val listRoom = maxOf(260.dp, total * 0.6f)
                val visFloor = 120.dp
                var room by remember(total) { mutableStateOf(total) }
                // the waterfall's height once the page scrolls (null: the usual even split, not scrolling)
                var visH by remember(total) { mutableStateOf<Dp?>(null) }
                val scroll = rememberScrollState()
                val outer = if (room > total) Modifier.fillMaxWidth().scrollGlow(scroll).verticalScroll(scroll) else Modifier.fillMaxSize()
                Column(outer) {
                    Column(Modifier.fillMaxWidth().height(room)) {
                        if (face != null) Box(Modifier.fillMaxWidth().padding(bottom = d.dp(6f))) { face() }
                        val fixed = visH
                        if (!noVisual) visual(if (fixed != null) Modifier.fillMaxWidth().height(fixed) else Modifier.fillMaxWidth().weight(1f).onSizeChanged { px ->
                            // the list's share of the leftover is about the waterfall's (they split it evenly)
                            val n = with(density) { px.height.toDp() }
                            if (n < cramped) {
                                val v = maxOf(n, visFloor)
                                visH = v
                                room = total + (listRoom - n) + (v - n)
                            }
                        })
                        controls()
                    }
                }
            } else Column(Modifier.fillMaxSize()) {
                if (face != null) Box(Modifier.fillMaxWidth().padding(bottom = d.dp(6f))) { face() }
                run {
                    // an upright tablet has the height for a real waterfall: at least a third of the screen
                    val floor = (visualHeightNarrow ?: total * 0.4f).let { if (d.cls != ScreenClass.COMPACT) maxOf(it, (d.heightDp * 0.32f).dp) else it }
                    visual(Modifier.fillMaxWidth().weight(1f))
                    Column(Modifier.fillMaxWidth().heightIn(max = (total - floor).coerceAtLeast(0.dp))) { controls() }
                }
            }
        }
    }
}

/** A phone on its side (or a foldable's tabletop half) is too short for a controls pane with a list or a map in it,
 *  so the pane scrolls and is laid out as if it had a tablet's height: lists and maps keep real room instead of
 *  collapsing. */
@Composable
private fun ControlsPane(modifier: Modifier, controls: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(modifier) {
        val room = 640.dp
        if (maxHeight >= room) Column(Modifier.fillMaxSize()) { controls() }
        else { val scroll = rememberScrollState(); Column(Modifier.fillMaxWidth().scrollGlow(scroll).verticalScroll(scroll)) { Column(Modifier.fillMaxWidth().height(room)) { controls() } } }
    }
}

/** A vertically scrolling controls column (for wide layouts where controls can exceed the height). */
@Composable
fun ScrollColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(modifier.scrollGlow(scroll).verticalScroll(scroll)) { content() }
}

/**
 * A soft accent glow over each edge of a scroller that has more past it, so a list says it goes on without a
 * scrollbar. Goes before the scroll modifier, so it draws on the viewport. [horizontal] for a sideways strip.
 */
fun Modifier.scrollGlow(state: ScrollableState, horizontal: Boolean = false): Modifier = composed {
    // the glow breathes, so an edge with more past it catches the eye without an arrow in the way
    val pulse by rememberInfiniteTransition(label = "glow").animateFloat(0.55f, 1f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "breath")
    drawWithContent {
    drawContent()
    val a = Palette.accent
    val depth = (if (horizontal) 22 else 18).dp.toPx()
    val edge = (if (horizontal) 2 else 1).dp.toPx()
    val stops = arrayOf(0f to a.copy(alpha = 0.34f * pulse), 0.5f to a.copy(alpha = 0.10f * pulse), 1f to Color.Transparent)
    fun glow(start: Boolean) {
        if (horizontal) {
            val x = if (start) 0f else size.width - depth
            drawRect(Brush.horizontalGradient(*stops, startX = if (start) 0f else size.width, endX = if (start) depth else size.width - depth),
                topLeft = Offset(x, 0f), size = Size(depth, size.height))
            drawRect(a.copy(alpha = 0.75f * pulse), topLeft = Offset(if (start) 0f else size.width - edge, 0f), size = Size(edge, size.height))
        } else {
            val y = if (start) 0f else size.height - depth
            drawRect(Brush.verticalGradient(*stops, startY = if (start) 0f else size.height, endY = if (start) depth else size.height - depth),
                topLeft = Offset(0f, y), size = Size(size.width, depth))
            drawRect(a.copy(alpha = 0.6f * pulse), topLeft = Offset(0f, if (start) 0f else size.height - edge), size = Size(size.width, edge))
        }
    }
    if (state.canScrollBackward) glow(true)
    if (state.canScrollForward) glow(false)
    }
}

/**
 * The section chips of a one-page app (Dispatch, Repeaters, CB, GMRS, JS8): a count on each (none at 0), the section
 * on screen lit. They wrap onto more lines rather than scrolling sideways, so none hides, and each is a 44 dp target.
 * Under Layered Glass the lit one is the lit capsule.
 */
@Composable
fun SectionChips(labels: List<String>, counts: List<Int>, active: Int, accent: Color, onPick: (Int) -> Unit) {
    val d = rememberDims()
    val glass = Palette.glass
    val shape = RoundedCornerShape(if (glass) 16.dp else 50.dp)
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(vertical = d.dp(4f), horizontal = d.dp(2f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        labels.forEachIndexed { i, label ->
            val on = i == active
            val ink = if (on) (if (glass) Glass.litInk else inkOn(accent)) else Palette.ink
            Row(Modifier.heightIn(min = 44.dp).pressable(look = if (glass) Modifier.control(accent, on, shape)
                    else Modifier.then(if (on) Modifier.shadow(d.dp(8f), shape, ambientColor = accent, spotColor = accent) else Modifier).clip(shape)
                        .background(if (on) accent else Palette.surface).border(1.dp, if (on) accent else Palette.line, shape)) { onPick(i) }
                .padding(horizontal = d.dp(12f), vertical = d.dp(7f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text(label, color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp)
                val n = counts.getOrElse(i) { 0 }
                if (n > 0) Text(if (n > 999) "999+" else "$n", color = if (on) accent else Palette.paper, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), 
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) ink else Glass.muted).padding(horizontal = d.dp(5f), vertical = d.dp(1f)))
            }
        }
    }
}
