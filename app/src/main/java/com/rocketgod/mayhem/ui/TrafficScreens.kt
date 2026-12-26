package com.rocketgod.mayhem.ui

import com.rocketgod.mayhem.core.Units
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.AdsbStore
import com.rocketgod.mayhem.core.AdsbDecoder.squawkMeaning
import com.rocketgod.mayhem.core.AdsbJournal
import com.rocketgod.mayhem.core.AircraftInfo
import com.rocketgod.mayhem.core.AircraftNotableCat
import com.rocketgod.mayhem.core.NotableAircraft
import com.rocketgod.mayhem.core.NotableSighting
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Geo
import com.rocketgod.mayhem.core.PacketLog
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.apps.AprsStation
import com.rocketgod.mayhem.core.apps.Vessel
import com.rocketgod.mayhem.core.apps.aprsSymbolName
import com.rocketgod.mayhem.core.apps.atonTypeName
import com.rocketgod.mayhem.core.apps.mmsiInfo
import com.rocketgod.mayhem.core.apps.navStatusName
import com.rocketgod.mayhem.core.apps.shipTypeName
import com.rocketgod.mayhem.core.ham.CallInfo
import com.rocketgod.mayhem.core.ham.HamGrid
import com.rocketgod.mayhem.core.ham.HamLayers
import com.rocketgod.mayhem.core.ham.HamSpot
import com.rocketgod.mayhem.core.ham.HamSpots
import com.rocketgod.mayhem.core.ham.SpotMode
import com.rocketgod.mayhem.core.ham.latLonToGrid
import com.rocketgod.mayhem.core.ham.lookupCall
import com.rocketgod.mayhem.core.ham.parseCall
import com.rocketgod.mayhem.model.Aircraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class View { MAP, LIST, LOG, JOURNAL }

/**
 * The three traffic receivers share a frame: the face card (tag, what it has heard, a lamp counting what is live,
 * the digits and the level) over the waterfall, then [extra] (presets), MAP / LIST / LOG with PAUSE and CLEAR, the
 * selected item's card, and the chosen view. PAUSE freezes the rows for reading while decoding goes on.
 */
@Composable
private fun TrafficFrame(
    accent: Color, tunable: Boolean, tag: String, title: String, count: Int, unit: String, views: List<View>, view: View, onView: (View) -> Unit,
    paused: Boolean, onPause: () -> Unit, onClear: () -> Unit,
    /** The radio sits this far above the channel (AIS, APRS): the card shows the channel, a tap tunes to it. */
    shift: Long = 0L,
    extra: @Composable ColumnScope.() -> Unit = {},
    /** Whether the waterfall shows, and the WATERFALL button's action (null: no button, the waterfall always shows). */
    waterfall: Boolean = true,
    onWaterfall: (() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val d = rememberDims()
    val spec by SdrEngine.spectrum.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val onPreview: (Float?) -> Unit = { f -> Tuning.previewHz = f?.let { spanHz(freq, SdrEngine.currentRate(), it) } }
    val onTune: (Float) -> Unit = { frac -> SdrEngine.tune(spanHz(freq, SdrEngine.currentRate(), frac) + shift) }
    val rate = SdrEngine.currentRate()
    val channel: Pair<Float, Float>? = if (shift != 0L && rate > 0) {
        val c = 0.5f - shift.toFloat() / rate; val half = 6_000f / rate
        (c - half) to (c + half)
    } else null
    AdaptivePane(
        // the card keeps its height; the waterfall and the map or list split the rest evenly
        share = true, noVisual = !waterfall,
        face = {
            FreqCard(accent, tag = tag, title = title, freq = freq - shift, meter = level / 40f, left = orDash("SIGNAL +%.0f dB".format(level), "SIGNAL"),
                right = orDash(if (count > 0) "$count ${unit.lowercase()}" else "listening"),
                onTune = if (tunable) ({ f: Long -> SdrEngine.tune(f + shift) }) else null,
                lamp = { if (count > 0 && radioUp()) Lamp("$count $unit", Palette.ok) else ListenLamp() })
        },
        visual = { m ->
            Box(m.clip(RoundedCornerShape(d.dp(12f))).border(1.dp, Palette.line, RoundedCornerShape(d.dp(12f)))) {
                WaterfallView(spec, SdrEngine.SPEC_BINS, accent, Modifier.fillMaxSize(),
                    rows = if (d.wide) 160 else 80, traceFrac = 0.26f, channel = channel, labels = centredLabels(freq, SdrEngine.currentRate()),
                    onPreviewFrac = if (tunable) onPreview else null, onHide = onWaterfall, onTapFrac = if (tunable) onTune else null)
            }
        }
    ) {
        if (!waterfall && onWaterfall != null) WaterfallCorner(false, Modifier.fillMaxWidth().padding(top = d.dp(6f)), onWaterfall)
        Column(Modifier.fillMaxWidth().padding(top = d.dp(6f), bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            extra()
            TrafficSwitcher(accent, views, view, onView, paused, onPause, onClear, Modifier.fillMaxWidth())
        }
        body()
    }
}

/** MAP / LIST / LOG, then PAUSE and CLEAR: the same inline and full screen. */
@Composable
private fun TrafficSwitcher(accent: Color, views: List<View>, view: View, onView: (View) -> Unit, paused: Boolean, onPause: () -> Unit, onClear: () -> Unit,
                            modifier: Modifier = Modifier) {
    val d = rememberDims()
    Row(modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        SegBar(views.map { it.name }, views.indexOf(view), accent, Modifier.weight(1f).fillMaxHeight()) { onView(views[it]) }
        ToggleBox(if (paused) "RESUME" else "PAUSE", paused, accent, Modifier.fillMaxHeight()) { onPause() }
        IconBox(ClearIcon, "Clear", Modifier.fillMaxHeight()) { onClear() }
    }
}

@Composable
private fun EmptyPanel(text: String, modifier: Modifier) {
    val d = rememberDims()
    // an app with an empty state (adsb, ais, aprs) shows it; anything else its line of text
    if (EMPTY.containsKey(text)) { Box(modifier.panel()) { EmptyState(text, Modifier.fillMaxSize()) }; return }
    Box(modifier.panel()) { Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(d.dp(10f))) }
}

/** Two-line rows: the name in bold, the readings under it; the selected one in gold. */
@Composable
private fun <T> TwoLineList(items: List<T>, key: (T) -> String, selected: String?, modifier: Modifier, empty: String,
                            top: (T) -> String, bottom: (T) -> String, onPick: (T) -> Unit) {
    val d = rememberDims()
    val state = rememberLazyListState()
    if (items.isEmpty()) { EmptyPanel(empty, modifier); return }
    Box(modifier.panel()) {
        LazyColumn(Modifier.fillMaxSize().scrollGlow(state).padding(horizontal = d.dp(4f), vertical = d.dp(2f)), state = state) {
            itemsIndexed(items, key = { _, it -> key(it) }) { i, it ->
                val on = key(it) == selected
                Column(Modifier.fillMaxWidth().background(if (i % 2 == 1) Palette.panel.copy(alpha = 0.5f) else Color.Transparent, RoundedCornerShape(3.dp))
                    .clickable { onPick(it) }.padding(vertical = d.dp(5f), horizontal = d.dp(4f))) {
                    Text(top(it), color = if (on) Palette.accent2 else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                    Text(bottom(it), color = if (on) Palette.accent2.copy(alpha = 0.85f) else Palette.muted, fontFamily = Mono, fontSize = d.sp(10.5f))
                }
            }
        }
    }
}

/** The packet log, frozen while paused. A tapped line selects whoever sent it, as the list and the map do. */
@Composable
private fun FrozenLog(log: PacketLog, paused: Boolean, modifier: Modifier, empty: String, emptyKey: String? = null, onTap: ((String) -> Unit)? = null) {
    val lines by log.lines.collectAsState()
    var held by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(paused) { held = if (paused) lines else null }
    LogList(held ?: lines, modifier, empty = empty, onTap = onTap, emptyKey = emptyKey)
}

/** Recomposes once a second, for "heard 12 s ago". */
@Composable
private fun ticker(): Long = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }.value

// ---- ADS-B ---------------------------------------------------------------------------------------------------------
@Composable
fun AdsbScreen(accent: Color) {
    val d = rememberDims()
    val live by AdsbStore.flow.collectAsState()
    val frames by AdsbStore.frames.collectAsState()
    val home by Geo.fix.collectAsState()
    val ctx = LocalContext.current
    // the map opens on you: ask for the location here if it is not allowed yet
    LaunchedEffect(Unit) { Geo.ask(ctx) }
    var view by rememberSaveable { mutableStateOf(View.MAP) }
    var sel by rememberSaveable { mutableStateOf<String?>(null) }
    // ACARS's ADS-B button: open on that aircraft
    LaunchedEffect(Unit) { Apps.adsbPick?.let { sel = it; Apps.adsbPick = null } }
    var frozen by remember { mutableStateOf<List<Aircraft>?>(null) }
    var focusKey by remember { mutableStateOf(0) }
    var full by rememberSaveable { mutableStateOf(false) }
    // the journal (loads the persisted log + alert prefs) and the per-session first-seen notable banner
    LaunchedEffect(Unit) { AdsbJournal.bind(ctx) }
    var banner by remember { mutableStateOf<NotableSighting?>(null) }
    LaunchedEffect(Unit) {
        AdsbJournal.sightings.collect { s ->
            banner = s
            runCatching {
                val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 70)
                tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 150); delay(300); tg.release()
            }
        }
    }
    LaunchedEffect(banner) { if (banner != null) { delay(6500); banner = null } }
    val planes = frozen ?: live
    val now = ticker()
    val a = live.firstOrNull { it.icao == sel } ?: planes.firstOrNull { it.icao == sel }
    val mapPane: @Composable (Modifier) -> Unit = { mm ->
        AdsbMap(planes, accent, home, sel, mm.panel(), focus = a?.let { p -> p.lat?.let { la -> p.lon?.let { la to it } } }, focusKey = focusKey,
            emptyTitle = if (planes.any { it.lat != null }) "" else "NOTHING HEARD YET",
            emptySub = mapEmptySub("aircraft appear here once each one sends its position", home),
            full = full, onFull = { full = !full }) { sel = it }
    }
    // a journal row picks its aircraft, and one with a position opens on the map
    val pickJournal: (String) -> Unit = { icao -> sel = icao; planes.firstOrNull { it.icao == icao }?.let { if (it.lat != null) { view = View.MAP; focusKey++ } } }
    // 1090 MHz pulses hardly show on a waterfall: a phone gives its room to the map
    val wf = waterfallOn(MayhemApp.ADSB, phoneDefault = false)
    TrafficFrame(accent, tunable = false, tag = "AIRCRAFT", title = "${orDash("$frames")} FRAMES", count = planes.size, unit = "AIRCRAFT",
        waterfall = wf, onWaterfall = { Apps.setWaterfall(MayhemApp.ADSB, !wf) },
        views = listOf(View.MAP, View.LIST, View.JOURNAL), view = view, onView = { view = it },
        paused = frozen != null, onPause = { frozen = if (frozen == null) live else null }, onClear = { AdsbStore.clear(); sel = null; if (frozen != null) frozen = emptyList() }) {
        banner?.let { s -> NotableBanner(s, onDismiss = { banner = null }) { sel = s.icao; if (s.lat != null) { view = View.MAP; focusKey++ }; banner = null } }
        if (a != null) AircraftCard(a, home, now, onMap = if (a.lat != null) ({ view = View.MAP; focusKey++ }) else null) { sel = null }
        // the list and the journal carry the full screen button on their top right corner; the map has its own
        FullWindow(if (view == View.MAP) null else ({ full = true }), Modifier.fillMaxWidth().weight(1f)) {
            val m = Modifier.fillMaxSize()
            when (view) {
                View.MAP -> if (full) EmptyPanel("the map is open full screen", m) else mapPane(m)
                View.JOURNAL -> AircraftJournal(now, m, pickJournal)
                else -> AircraftList(notableSorted(planes), sel, home, m) { p ->
                    sel = p.icao; if (p.lat != null) { view = View.MAP; focusKey++ }
                }
            }
        }
    }
    // the journal over the whole window, the selected aircraft over it; a flight with a position turns it into the map
    if (full && view == View.JOURNAL) FullscreenPanel("FLIGHTS · JOURNAL", accent, onClose = { full = false }) {
        if (a != null) AircraftCard(a, home, now, onMap = if (a.lat != null) ({ view = View.MAP; focusKey++ }) else null) { sel = null }
        AircraftJournal(now, Modifier.fillMaxWidth().weight(1f), pickJournal)
    }
    // the map over the whole window, the selected aircraft and the list with it
    else if (full) FullscreenPanel("FLIGHTS · ${planes.size} AIRCRAFT", accent, onClose = { full = false }) {
        val pick: (Aircraft) -> Unit = { p -> sel = p.icao; if (p.lat != null) focusKey++ }
        if (d.wide) Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            mapPane(Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.width(d.dp(360f)).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                if (a != null) AircraftCard(a, home, now, onMap = null) { sel = null }
                AircraftList(notableSorted(planes), sel, home, Modifier.fillMaxWidth().weight(1f), pick)
            }
        } else {
            if (a != null) AircraftCard(a, home, now, onMap = null) { sel = null }
            mapPane(Modifier.fillMaxWidth().weight(0.62f).padding(vertical = d.dp(6f)))
            AircraftList(notableSorted(planes), sel, home, Modifier.fillMaxWidth().weight(0.38f), pick)
        }
    }
}

/**
 * The aircraft list: the photo (a plane glyph until the registry sends one), callsign and hex, registration and type,
 * operator, then altitude with a climb arrow, speed, and distance and bearing from you.
 */
@Composable
private fun AircraftList(planes: List<Aircraft>, selected: String?, home: Pair<Double, Double>?, modifier: Modifier, onPick: (Aircraft) -> Unit) {
    val d = rememberDims()
    val state = rememberLazyListState()
    AircraftInfo.changed.collectAsState().value
    if (planes.isEmpty()) { EmptyPanel("adsb", modifier); return }
    Box(modifier.panel()) {
        LazyColumn(Modifier.fillMaxSize().scrollGlow(state).padding(horizontal = d.dp(4f), vertical = d.dp(2f)), state = state) {
            itemsIndexed(planes, key = { _, it -> it.icao }) { i, p ->
                LaunchedEffect(p.icao) { AircraftInfo.lookup(p.icao) }
                val info = AircraftInfo.get(p.icao)
                val hit = NotableAircraft.classify(p.icao, p.flight, p.squawk, info?.owner, info?.reg)
                val on = p.icao == selected
                val ink = if (on) Palette.accent2 else Palette.ink
                val sub = if (on) Palette.accent2.copy(alpha = 0.85f) else Palette.muted
                val call = p.flight?.trim().orEmpty()
                val rowBg = hit?.let { Color(it.cat.colorArgb).copy(alpha = 0.12f) } ?: if (i % 2 == 1) Palette.panel.copy(alpha = 0.5f) else Color.Transparent
                Row(Modifier.fillMaxWidth().background(rowBg, RoundedCornerShape(3.dp))
                    .clickable { onPick(p) }.padding(vertical = d.dp(5f), horizontal = d.dp(4f)),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    Box(Modifier.size(d.dp(56f), d.dp(40f)).clip(RoundedCornerShape(4.dp)).background(Palette.surface), contentAlignment = Alignment.Center) {
                        val photo = info?.photo
                        if (photo != null) Image(remember(photo) { photo.asImageBitmap() }, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        else AppGlyph(MayhemApp.ADSB, Palette.muted, Modifier.size(d.dp(26f)))
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                            Text(call.ifEmpty { p.icao.uppercase() }, color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                            if (call.isNotEmpty()) Text(p.icao.uppercase(), color = sub, fontFamily = Mono, fontSize = d.sp(10f))
                            p.squawk?.let { sq ->
                                val why = squawkMeaning(sq)
                                Text("SQ $sq" + if (why.isNotEmpty()) " $why" else "", color = if (why.isNotEmpty()) Palette.danger else sub, fontFamily = Mono,
                                    fontWeight = if (why.isNotEmpty()) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(10f))
                            }
                            hit?.let { NotableChip(it.cat) }
                        }
                        val id = listOfNotNull(info?.reg, info?.typeIcao).joinToString(" · ").ifEmpty { if (info != null && !info.done) "looking up…" else "" }
                        if (id.isNotEmpty()) Text(id, color = sub, fontFamily = Mono, fontSize = d.sp(10.5f))
                        val op = info?.owner ?: listOfNotNull(info?.maker, info?.type).joinToString(" ")
                        if (op.isNotEmpty()) Text(op, color = sub, fontFamily = Mono, fontSize = d.sp(10.5f))
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        val climb = p.vertRate?.let { if (it > 300) " ▲" else if (it < -300) " ▼" else "" } ?: ""
                        Text((p.altBaro?.let { "%,d ft".format(it) } ?: "— ft") + climb, color = ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                        Text(p.gs?.let { "$it kt" } ?: "— kt", color = sub, fontFamily = Mono, fontSize = d.sp(10.5f))
                        val la = p.lat; val lo = p.lon
                        val far = if (la == null || lo == null) "no position" else home?.let { h ->
                            val (km, deg) = com.rocketgod.mayhem.core.ham.distanceBearing(h.first, h.second, la, lo)
                            "%.0f nmi · %d°".format(km * 0.539957, Math.round(deg).toInt())
                        } ?: ""
                        if (far.isNotEmpty()) Text(far, color = sub, fontFamily = Mono, fontSize = d.sp(10f))
                    }
                }
            }
        }
    }
}

@Composable
private fun AircraftCard(a: Aircraft, home: Pair<Double, Double>?, now: Long, onMap: (() -> Unit)?, onClose: () -> Unit) {
    val d = rememberDims()
    LaunchedEffect(a.icao) { AircraftInfo.lookup(a.icao) }
    AircraftInfo.changed.collectAsState().value
    val info = AircraftInfo.get(a.icao)
    val hit = NotableAircraft.classify(a.icao, a.flight, a.squawk, info?.owner, info?.reg)
    val call = a.flight?.trim().orEmpty()
    val lines = buildList {
        if (info?.reg != null || info?.typeIcao != null) add(listOfNotNull(info.reg, info.typeIcao).joinToString("  "))
        listOfNotNull(info?.maker, info?.type).joinToString(" ").takeIf { it.isNotEmpty() }?.let { add(it) }
        info?.owner?.let { add(it) }
        info?.country?.let { add(it) }
        a.squawk?.let { add("squawk $it" + squawkMeaning(it).let { w -> if (w.isNotEmpty()) " · $w" else "" }) }
        if (isEmpty()) add(if (info == null || !info.done) "looking up the registry…" else "not in the registry")
    }
    DetailCard(
        call.ifEmpty { a.icao.uppercase() }, if (call.isNotEmpty()) a.icao.uppercase() else "no callsign yet", lines,
        listOf(
            "ALTITUDE" to (a.altBaro?.let { "%,d ft".format(it) } ?: "—"),
            "GROUND SPEED" to (a.gs?.let { "$it kt" } ?: "—"),
            "TRACK" to (a.track?.let { "$it°" } ?: "—"),
            "CLIMB" to (a.vertRate?.let { "${if (it > 0) "+" else ""}$it ft/min" } ?: "—"),
            "POSITION" to (if (a.lat != null && a.lon != null) "%.4f, %.4f".format(a.lat, a.lon) else "no position yet"),
            "FROM YOU" to fromYou(home, a.lat, a.lon),
            "HEARD" to ageText(now - a.seenAtMs),
            "FIRST HEARD" to "${ageText(now - a.firstSeenMs)} · ${clockOf(a.firstSeenMs)}",
        ),
        onMap, onClose, photo = info?.photo?.asImageBitmap(),
        frameColor = hit?.let { Color(it.cat.colorArgb) },
        topBadge = hit?.let { h ->
            {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalAlignment = Alignment.CenterVertically) {
                    NotableChip(h.cat)
                    Text(h.reason, color = Color(h.cat.colorArgb), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.weight(1f))
                }
            }
        },
    )
}

/** A small category chip, used in the list, the card badge and the journal. */
@Composable
private fun NotableChip(cat: AircraftNotableCat) {
    val d = rememberDims()
    val col = Color(cat.colorArgb)
    Text(cat.label, color = inkOn(col), fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(8f), 
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(col).padding(horizontal = d.dp(5f), vertical = d.dp(1f)))
}

/** The first-seen banner: the category color, the plane, the callsign and why it was flagged; tap to jump to it. */
@Composable
private fun NotableBanner(s: NotableSighting, onDismiss: () -> Unit, onOpen: () -> Unit) {
    val d = rememberDims()
    val col = Color(s.hit.cat.colorArgb)
    val shape = RoundedCornerShape(d.dp(10f))
    Row(Modifier.fillMaxWidth().clip(shape).background(col.copy(alpha = 0.18f)).border(1.dp, col, shape)
        .clickable { onOpen() }.padding(horizontal = d.dp(10f), vertical = d.dp(7f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        AppGlyph(MayhemApp.ADSB, col, Modifier.size(d.dp(18f)))
        NotableChip(s.hit.cat)
        Text(s.call, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(13f))
        Text(s.hit.reason, color = Palette.ink.copy(alpha = 0.8f), fontFamily = Mono, fontSize = d.sp(10.5f), modifier = Modifier.weight(1f))
        Text("✕", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f), modifier = Modifier.clickable { onDismiss() }.padding(d.dp(2f)))
    }
}

/** Notable aircraft ride at the top of the list, strongest category first; everything else by most-recently-heard. */
private fun notableSorted(planes: List<Aircraft>): List<Aircraft> =
    // the decoder thread keeps updating these planes, so each key is read once before sorting (a key that changes mid-sort crashes TimSort)
    planes.map { p -> val info = AircraftInfo.get(p.icao)
        Triple(NotableAircraft.classify(p.icao, p.flight, p.squawk, info?.owner, info?.reg)?.cat?.priority ?: 0, p.seenAtMs, p) }
        .sortedWith(compareByDescending<Triple<Int, Long, Aircraft>> { it.first }.thenByDescending { it.second })
        .map { it.third }

/** The journal view: filter chips (all / notable / each category, with counts) over the logged flights, newest first. */
@Composable
private fun AircraftJournal(now: Long, modifier: Modifier, onPick: (String) -> Unit) {
    val d = rememberDims()
    val entries by AdsbJournal.flow.collectAsState()
    var filter by rememberSaveable { mutableStateOf("all") }
    val counts = remember(entries) {
        val m = HashMap<String, Int>()
        m["all"] = entries.size; m["notable"] = entries.count { it.cat != null }
        for (c in AircraftNotableCat.entries) m[c.name] = entries.count { it.cat == c }
        m
    }
    val shown = entries.filter { when (filter) { "all" -> true; "notable" -> it.cat != null; else -> it.cat?.name == filter } }
    Column(modifier) {
        val sc = rememberScrollState()
        Row(Modifier.fillMaxWidth().horizontalScroll(sc).padding(bottom = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(5f)), verticalAlignment = Alignment.CenterVertically) {
            JournalFilterChip("ALL", counts["all"] ?: 0, filter == "all", null) { filter = "all" }
            JournalFilterChip("NOTABLE", counts["notable"] ?: 0, filter == "notable", null) { filter = "notable" }
            for (c in AircraftNotableCat.entries) JournalFilterChip(c.label, counts[c.name] ?: 0, filter == c.name, Color(c.colorArgb)) { filter = c.name }
            Text("CLEAR", color = Palette.danger, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f),
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).border(1.dp, Palette.danger.copy(alpha = 0.4f), RoundedCornerShape(6.dp)).clickable { AdsbJournal.clearJournal() }.padding(horizontal = d.dp(8f), vertical = d.dp(4f)))
        }
        if (shown.isEmpty()) { EmptyPanel("No flights logged yet. Every aircraft the radio hears lands here, notable or not.", Modifier.fillMaxWidth().weight(1f)); return@Column }
        val state = rememberLazyListState()
        Box(Modifier.fillMaxWidth().weight(1f).panel()) {
            LazyColumn(Modifier.fillMaxSize().scrollGlow(state).padding(horizontal = d.dp(4f), vertical = d.dp(2f)), state = state) {
                itemsIndexed(shown, key = { _, j -> j.icao }) { _, j ->
                    val col = j.cat?.let { Color(it.colorArgb) }
                    Row(Modifier.fillMaxWidth().background(col?.copy(alpha = 0.10f) ?: Color.Transparent, RoundedCornerShape(3.dp))
                        .clickable { onPick(j.icao) }.padding(vertical = d.dp(5f), horizontal = d.dp(6f)),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                                Text(j.call.ifEmpty { j.icao.uppercase() }, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                                if (j.call.isNotEmpty()) Text(j.icao.uppercase(), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                                j.cat?.let { NotableChip(it) }
                            }
                            Text(j.reason.ifEmpty { if (j.squawk.isNotEmpty()) "squawk ${j.squawk}" else "ordinary traffic" }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(ageText(now - j.lastMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
                            Text("first ${clockOf(j.firstMs)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalFilterChip(label: String, count: Int, on: Boolean, col: Color?, onClick: () -> Unit) {
    val d = rememberDims()
    val tint = col ?: Palette.accent2
    val shape = RoundedCornerShape(6.dp)
    Row(Modifier.clip(shape).background(if (on) tint.copy(alpha = 0.16f) else Palette.surface).border(1.dp, if (on) tint else Palette.line, shape)
        .clickable { onClick() }.padding(horizontal = d.dp(7f), vertical = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        Text(label, color = if (on) Palette.ink else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f))
        Text("$count", color = if (on) tint else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f))
    }
}

// ---- AIS -----------------------------------------------------------------------------------------------------------
@Composable
fun AisScreen(accent: Color) {
    val live by Apps.ais.table.collectAsState()
    val count by Apps.aisLog.count.collectAsState()
    val home by Geo.fix.collectAsState()
    val ctx = LocalContext.current
    // the map opens on you: ask for the location here if it is not allowed yet
    LaunchedEffect(Unit) { Geo.ask(ctx) }
    var view by rememberSaveable { mutableStateOf(View.MAP) }
    var sel by rememberSaveable { mutableStateOf(0) }
    var frozen by remember { mutableStateOf<List<Vessel>?>(null) }
    var focusKey by remember { mutableStateOf(0) }
    val vessels = frozen ?: live
    val now = ticker()
    val v = live.firstOrNull { it.mmsi == sel } ?: vessels.firstOrNull { it.mmsi == sel }
    var full by remember { mutableStateOf(false) }
    val views = listOf(View.MAP, View.LIST, View.LOG)
    val onPause: () -> Unit = { frozen = if (frozen == null) live else null }
    val onClear: () -> Unit = { Apps.ais.clear(); Apps.aisLog.clear(); sel = 0; if (frozen != null) frozen = emptyList() }
    /** The selected vessel's card and the chosen view: the same inline and full screen. */
    @Composable
    fun ColumnScope.stage(onFull: (() -> Unit)?) {
        if (v != null) VesselCard(v, home, now, onMap = if (v.lat != null) ({ view = View.MAP; focusKey++ }) else null) { sel = 0 }
        FullWindow(onFull, Modifier.fillMaxWidth().weight(1f)) {
            val m = Modifier.fillMaxSize()
            when (view) {
                View.MAP -> GeoMapView(
                    vessels.mapNotNull { x -> val la = x.lat; val lo = x.lon; if (la == null || lo == null) null else
                        GeoItem(x.mmsi.toString(), la, lo, x.name?.takeIf { it.isNotEmpty() } ?: x.mmsi.toString(),
                            when (x.cls) { "AtoN" -> GeoItem.Kind.ATON; "base" -> GeoItem.Kind.OBJECT; else -> GeoItem.Kind.SHIP },
                            heading = (x.hdg?.toDouble() ?: x.cog)?.takeIf { (x.sog ?: 0.0) > 0.3 || x.hdg != null }) },
                    accent, m.panel(), home = home, selected = sel.toString(), start = remember { mapStart(home) },
                    emptyTitle = if (vessels.any { it.lat != null }) "" else "NOTHING HEARD YET",
                    emptySub = mapEmptySub("ships and buoys appear here as their AIS position reports come in", home),
                    focus = v?.let { x -> x.lat?.let { la -> x.lon?.let { la to it } } }, focusKey = focusKey) { sel = it.toIntOrNull() ?: 0 }
                View.LIST -> TwoLineList(vessels, { it.mmsi.toString() }, sel.toString(), m, "ais",
                    top = { it.name?.takeIf { n -> n.isNotEmpty() } ?: it.mmsi.toString() },
                    bottom = { x -> listOfNotNull(if (!x.name.isNullOrEmpty()) "${x.mmsi}" else null,
                        if (x.lat != null && x.lon != null) "%.3f,%.3f".format(x.lat, x.lon) else "no fix", x.sog?.let { "%.1f kn".format(it) },
                        shipTypeName(x.shipType).takeIf { it.isNotEmpty() }).joinToString(" · ") }) { x ->
                    sel = x.mmsi; if (x.lat != null) view = View.MAP
                }
                View.LOG -> FrozenLog(Apps.aisLog, frozen != null, m, "listening on the AIS channel…", "ais") { l ->
                    Regex("MMSI (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()?.let { sel = it }
                }
                View.JOURNAL -> {}
            }
        }
    }
    TrafficFrame(accent, tunable = true, tag = "SHIPS", title = "${orDash("$count")} PACKETS", count = vessels.size, unit = "VESSELS",
        views = views, view = view, onView = { view = it },
        paused = frozen != null, onPause = onPause, onClear = onClear,
        shift = Apps.NARROW_SHIFT,
        extra = { PresetTiles(accent, listOf(Preset("161.975", "AIS A", 161_975_000L), Preset("162.025", "AIS B", 162_025_000L)), shift = Apps.NARROW_SHIFT) }) {
        stage { full = true }
    }
    // full screen: the title and its exit on top, the views with PAUSE and CLEAR under them, then the card and the view
    if (full) FullscreenPanel(when (view) { View.LIST -> "SHIPS · ${vessels.size} VESSELS"; View.LOG -> "SHIPS · LOG"; else -> "SHIPS · MAP" }, accent, onClose = { full = false }) {
        TrafficSwitcher(accent, views, view, { view = it }, frozen != null, onPause, onClear, Modifier.fillMaxWidth().padding(bottom = rememberDims().dp(6f)))
        stage(null)
    }
}

@Composable
private fun VesselCard(v: Vessel, home: Pair<Double, Double>?, now: Long, onMap: (() -> Unit)?, onClose: () -> Unit) {
    val (flag, whoKind) = mmsiInfo(v.mmsi)
    val kind = when (v.cls) {
        "A" -> "Class A"; "B" -> "Class B"; "base" -> "Base station"; "SAR" -> "SAR aircraft"
        "AtoN" -> if (v.virtualAton) "Virtual aid to navigation" else "Aid to navigation"
        else -> whoKind
    }
    val lines = buildList {
        listOfNotNull(v.callsign?.takeIf { it.isNotEmpty() }?.let { "call $it" }, v.imo?.let { "IMO $it" }).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { add(it) }
        add(listOf(kind, if (v.cls == "AtoN") atonTypeName(v.atonType) else shipTypeName(v.shipType)).filter { it.isNotEmpty() }.joinToString(" · "))
        navStatusName(v.navStatus).takeIf { it.isNotEmpty() }?.let { add(it) }
        v.dest?.takeIf { it.isNotEmpty() }?.let { dst -> add("→ $dst" + (v.eta?.let { e -> " · ETA %02d/%02d %02d:%02d UTC".format(e[1], e[0], e[2], e[3]) } ?: "")) }
        val len = if (v.dimA != null && v.dimB != null) v.dimA!! + v.dimB!! else 0
        val beam = if (v.dimC != null && v.dimD != null) v.dimC!! + v.dimD!! else 0
        listOfNotNull(if (len > 0) "$len m long" else null, if (beam > 0) "$beam m beam" else null, v.draft?.let { "draft %.1f m".format(it) })
            .joinToString(" · ").takeIf { it.isNotEmpty() }?.let { add(it) }
        flag?.let { add(it) }
        v.vendor?.takeIf { it.isNotEmpty() }?.let { add("transponder $it") }
    }
    DetailCard(
        v.name?.takeIf { it.isNotEmpty() } ?: "MMSI ${v.mmsi}", if (!v.name.isNullOrEmpty()) "MMSI ${v.mmsi}" else "no name yet", lines,
        listOf(
            "SPEED" to (v.sog?.let { "%.1f kn".format(it) } ?: "—"),
            "COURSE" to (v.cog?.let { "%.0f°".format(it) } ?: "—"),
            "HEADING" to (v.hdg?.let { "$it°" } ?: "—"),
            "TURN" to (v.rot?.let { if (abs(it) < 0.5) "steady" else "${if (it > 0) "→" else "←"} %.0f°/min".format(abs(it)) } ?: "—"),
            "POSITION" to (if (v.lat != null && v.lon != null) "%.4f, %.4f%s".format(v.lat, v.lon, if (v.accuracy) "" else " (≈)") else "no fix yet"),
            "FROM YOU" to fromYou(home, v.lat, v.lon),
            "HEARD" to ageText(now - v.lastMs),
            "FIRST HEARD" to "${ageText(now - v.firstMs)} · ${clockOf(v.firstMs)}",
            "MESSAGES" to v.msgs.toString(),
        ) + (v.alt?.let { listOf("ALTITUDE" to "$it m") } ?: emptyList()),
        onMap, onClose,
    )
}

// ---- APRS ----------------------------------------------------------------------------------------------------------
/** Who a callsign belongs to, looked up once per base call when its card opens. */
private object StationLookups {
    /** Calls already looked up (or being looked up), so each is asked once. A ConcurrentHashMap holds no nulls, so the
     *  "asked, nothing found" mark lives here, not as a null in [cache]: that null crashed the first APRS card. */
    val asked: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val cache = java.util.concurrent.ConcurrentHashMap<String, CallInfo>()
    val changed = kotlinx.coroutines.flow.MutableStateFlow(0)
}

/** FT8 and JS8 squares and markers each in their own color, so the layers tell apart on the map. */
private val SPOT_ARGB = mapOf(SpotMode.FT8 to 0xFF4FC3F7.toInt(), SpotMode.JS8 to 0xFFFFB74D.toInt())
/** One row of the Ham Map list: an APRS station or an FT8 / JS8 station, its mode first. */
private class HamRow(val key: String, val top: String, val bottom: String, val ms: Long, val onMap: Boolean)

@Composable
fun AprsScreen(accent: Color) {
    val live by Apps.aprs.table.collectAsState()
    val count by Apps.aprsLog.count.collectAsState()
    val liveSpots by HamSpots.list.collectAsState()
    val layers by HamSpots.layers.collectAsState()
    val home by Geo.fix.collectAsState()
    val ctx = LocalContext.current
    // the map opens on you: ask for the location here if it is not allowed yet
    LaunchedEffect(Unit) { Geo.ask(ctx) }
    var view by rememberSaveable { mutableStateOf(View.MAP) }
    var sel by rememberSaveable { mutableStateOf("") }
    var frozen by remember { mutableStateOf<List<AprsStation>?>(null) }
    var frozenSpots by remember { mutableStateOf<List<HamSpot>?>(null) }
    var focusKey by remember { mutableStateOf(0) }
    val now = ticker()
    // aged stations leave on the next check even with nothing new heard
    val ageTick = now / 15_000
    val spotsAll = frozenSpots ?: remember(liveSpots, ageTick) { HamSpots.current() }
    val aprsAll = frozen ?: live
    val stations = if (layers.aprs) aprsAll else emptyList()
    val spots = spotsAll.filter { layers.shows(it.mode) }
    val isSpot = sel.startsWith("ft8:") || sel.startsWith("js8:")
    val s = if (isSpot) null else live.firstOrNull { it.call == sel } ?: aprsAll.firstOrNull { it.call == sel }
    val sp = if (!isSpot) null else spotsAll.firstOrNull { it.id == sel }
    // distances from your position, else from the grid in Settings
    val ref = home ?: com.rocketgod.mayhem.core.ham.gridToLatLon(com.rocketgod.mayhem.core.Station.grid())
    val gap = rememberDims().dp(6f)
    var full by remember { mutableStateOf(false) }
    val views = listOf(View.MAP, View.LIST, View.LOG)
    val onPause: () -> Unit = { if (frozen == null) { frozen = live; frozenSpots = spotsAll } else { frozen = null; frozenSpots = null } }
    val onClear: () -> Unit = { Apps.aprs.clear(); Apps.aprsLog.clear(); HamSpots.clear(); sel = ""; if (frozen != null) { frozen = emptyList(); frozenSpots = emptyList() } }
    /** APRS, FT8 and JS8: which layers show, the same inline and full screen. */
    @Composable
    fun layerChips(modifier: Modifier = Modifier) {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Chip("APRS", layers.aprs, accent, Modifier.weight(1f)) { HamSpots.setLayers(layers.copy(aprs = !layers.aprs)) }
            Chip("FT8", layers.ft8, Color(SPOT_ARGB.getValue(SpotMode.FT8)), Modifier.weight(1f)) { HamSpots.setLayers(layers.copy(ft8 = !layers.ft8)) }
            Chip("JS8", layers.js8, Color(SPOT_ARGB.getValue(SpotMode.JS8)), Modifier.weight(1f)) { HamSpots.setLayers(layers.copy(js8 = !layers.js8)) }
        }
    }
    /** The selected station's card and the chosen view: the same inline and full screen. */
    @Composable
    fun ColumnScope.stage(onFull: (() -> Unit)?) {
        // the card takes at most half of what is left and scrolls inside it, so the map or list keeps the other half
        val half = Modifier.weight(1f, fill = false)
        if (s != null && layers.aprs) StationCard(s, home, now, onMap = if (s.lat != null) ({ view = View.MAP; focusKey++ }) else null, modifier = half) { sel = "" }
        else if (sp != null && layers.shows(sp.mode)) SpotCard(sp, ref, now, onMap = { view = View.MAP; focusKey++ }, modifier = half) { sel = "" }
        FullWindow(onFull, Modifier.fillMaxWidth().weight(1f)) {
            val m = Modifier.fillMaxSize()
            when (view) {
                View.MAP -> {
                    val items = stations.mapNotNull { x -> val la = x.lat; val lo = x.lon; if (la == null || lo == null) null else
                        GeoItem(x.call, la, lo, x.call, if (x.kind == "station") GeoItem.Kind.STATION else GeoItem.Kind.OBJECT, heading = x.course?.toDouble()) } +
                        spots.map { x -> GeoItem(x.id, x.lat, x.lon, x.call, GeoItem.Kind.QSO, color = SPOT_ARGB[x.mode]) }
                    // labels claim room newest first (the selected one before all), and one that would overlap is left off
                    val heard = stations.associate { it.call to it.lastMs } + spots.associate { it.id to it.lastMs }
                    val ordered = items.sortedByDescending { heard[it.id] ?: 0L }
                    val shapes = spots.map { x -> GeoShape(x.id, HamGrid.ring(x.grid), line = false, color = SPOT_ARGB.getValue(x.mode), sel = x.id == sel) }
                    val line = if (sp != null && ref != null && layers.shows(sp.mode)) listOf(ref to (sp.lat to sp.lon)) else emptyList()
                    val focus = s?.let { x -> x.lat?.let { la -> x.lon?.let { la to it } } } ?: sp?.let { it.lat to it.lon }
                    GeoMapView(ordered, accent, m.panel(), home = home, selected = sel, layers = GeoLayers(lines = line, shapes = shapes), withHome = true, start = remember { mapStart(home) }, declutter = true,
                        emptyTitle = if (items.isNotEmpty()) "" else "NOTHING HEARD YET",
                        emptySub = mapEmptySub("APRS stations, and FT8 and JS8 stations that send a grid, appear here as they are heard", home),
                        focus = focus, focusKey = focusKey) { sel = it }
                }
                View.LIST -> {
                    val rows = (stations.map { x ->
                        HamRow(x.call, "APRS " + x.call + if (x.kind != "station") "  ${x.kind} by ${x.owner ?: "?"}" else "",
                            listOfNotNull(aprsSymbolName(x.table, x.symbol).takeIf { it.isNotEmpty() },
                                if (x.lat != null && x.lon != null) "%.3f,%.3f".format(x.lat, x.lon) else null,
                                x.speed?.takeIf { it > 0 }?.let { "%.0f kn".format(it) }).joinToString(" · "), x.lastMs, x.lat != null)
                    } + spots.map { x ->
                        HamRow(x.id, "${x.mode.name.padEnd(5)}${x.call}",
                            listOf(x.grid, HamGrid.bandLabel(x.dial), HamGrid.snrText(x.snr), ageText(now - x.lastMs)).filter { it.isNotEmpty() }.joinToString(" · "), x.lastMs, true)
                    }).sortedByDescending { it.ms }
                    TwoLineList(rows, { it.key }, sel, m, "aprs", top = { it.top }, bottom = { it.bottom }) { x -> sel = x.key; if (x.onMap) view = View.MAP }
                }
                View.LOG -> HamLog(layers, frozen != null, m) { sel = it }
                View.JOURNAL -> {}
            }
        }
    }
    TrafficFrame(accent, tunable = true, tag = "HAM MAP", title = "${orDash("$count")} PACKETS" + if (spots.isNotEmpty()) " · ${spots.size} GRIDS" else "",
        count = stations.size + spots.size, unit = "STATIONS",
        views = views, view = view, onView = { view = it },
        paused = frozen != null, onPause = onPause, onClear = onClear,
        shift = Apps.NARROW_SHIFT,
        extra = {
            PresetTiles(accent, listOf(Preset("144.390", "N. America", 144_390_000L), Preset("144.800", "Europe", 144_800_000L),
                Preset("145.175", "Australia", 145_175_000L), Preset("144.640", "Japan", 144_640_000L)), shift = Apps.NARROW_SHIFT)
            layerChips()
        }) {
        stage { full = true }
    }
    // full screen: the title and its exit on top, the layers and the views under them, then the card and the view
    if (full) FullscreenPanel(when (view) { View.LIST -> "HAM MAP · ${stations.size + spots.size} STATIONS"; View.LOG -> "HAM MAP · LOG"; else -> "HAM MAP · MAP" }, accent, onClose = { full = false }) {
        layerChips(Modifier.padding(bottom = gap))
        TrafficSwitcher(accent, views, view, { view = it }, frozen != null, onPause, onClear, Modifier.fillMaxWidth().padding(bottom = gap))
        stage(null)
    }
}

/** The log: APRS packets and the FT8 and JS8 decodes that carried a grid, newest first, each with its mode first. */
@Composable
private fun HamLog(layers: HamLayers, paused: Boolean, modifier: Modifier, onPick: (String) -> Unit) {
    val aprs by Apps.aprsLog.snapshot.collectAsState()
    val spotLog by HamSpots.log.collectAsState()
    val merged = remember(aprs, spotLog, layers) {
        val rows = ArrayList<Pair<Long, String>>()
        if (layers.aprs) aprs.lines.forEachIndexed { i, l -> rows += (aprs.stamps.getOrNull(i) ?: 0L) to "APRS $l" }
        for (x in spotLog) if (layers.shows(x.mode)) rows += x.ms to x.line
        rows.sortedByDescending { it.first }.take(300).map { it.second }
    }
    var held by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(paused) { held = if (paused) merged else null }
    LogList(held ?: merged, modifier, empty = "listening on the APRS frequency…", emptyKey = "aprs") { l ->
        if (l.startsWith("APRS ")) Regex("^([A-Za-z0-9-]+)>").find(l.removePrefix("APRS "))?.let { onPick(it.groupValues[1]) }
        else Regex("^(FT8|JS8) (\\S+)").find(l)?.let { onPick("${it.groupValues[1].lowercase()}:${it.groupValues[2]}") }
    }
}

@Composable
private fun SpotCard(s: HamSpot, ref: Pair<Double, Double>?, now: Long, onMap: () -> Unit, modifier: Modifier = Modifier, onClose: () -> Unit) {
    val base = parseCall(s.call).base
    StationLookups.changed.collectAsState().value
    LaunchedEffect(base) {
        if (base.isNotEmpty() && StationLookups.asked.add(base)) {
            val i = withContext(Dispatchers.IO) { runCatching { lookupCall(base) }.getOrNull() }
            if (i != null) StationLookups.cache[base] = i
            StationLookups.changed.value++
        }
    }
    val info = StationLookups.cache[base]
    val lines = buildList {
        add("${s.mode.name} station · grid ${s.grid}")
        listOfNotNull(info?.name, info?.qth).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { add(it) }
        info?.country?.let { add(it + (info.cls?.let { c -> " · $c" } ?: "")) }
        add(s.text)
    }
    val grid = listOf(
        "GRID" to "${s.grid} · ${if (s.grid.length >= 6) "subsquare" else "square"}",
        "POSITION" to "%.3f, %.3f (center)".format(s.lat, s.lon),
        "FROM YOU" to (if (ref == null) "allow location or set your grid" else fromYou(ref, s.lat, s.lon, land = true)),
        "BAND" to HamGrid.bandLabel(s.dial).ifEmpty { "—" },
        "FREQUENCY" to "${HamGrid.freqText(s)} · ${s.offset.roundToInt()} Hz audio",
        "SNR" to HamGrid.snrText(s.snr),
        "HEARD" to ageText(now - s.lastMs),
        "FIRST HEARD" to "${ageText(now - s.firstMs)} · ${clockOf(s.firstMs)}",
        "DECODES" to s.heard.toString(),
    )
    DetailCard(s.call, s.mode.name, lines, grid, onMap, onClose, modifier = modifier)
}

@Composable
private fun StationCard(s: AprsStation, home: Pair<Double, Double>?, now: Long, onMap: (() -> Unit)?, modifier: Modifier = Modifier, onClose: () -> Unit) {
    val base = parseCall(s.call.replace(Regex("-\\d+$"), "")).base
    StationLookups.changed.collectAsState().value
    LaunchedEffect(base) {
        if (s.kind == "station" && base.isNotEmpty() && StationLookups.asked.add(base)) {
            val i = withContext(Dispatchers.IO) { runCatching { lookupCall(base) }.getOrNull() }
            if (i != null) StationLookups.cache[base] = i
            StationLookups.changed.value++
        }
    }
    val info = StationLookups.cache[base]
    val lines = buildList {
        add(listOf(when (s.kind) { "object" -> "Object from ${s.owner}"; "item" -> "Item from ${s.owner}"; else -> "" }, aprsSymbolName(s.table, s.symbol))
            .filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "APRS station" })
        listOfNotNull(info?.name, info?.qth).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { add(it) }
        info?.country?.let { add(it + (info?.cls?.let { c -> " · $c" } ?: "")) }
        s.mice?.let { add("Mic-E: $it") }
        s.status?.takeIf { it.isNotEmpty() }?.let { add(it) }
        s.comment?.takeIf { it.isNotEmpty() }?.let { add(it) }
        s.lastMsg?.let { (to, text) -> add("→ $to: $text") }
        if (!s.path.isNullOrEmpty() || s.via != null) add(listOfNotNull(s.dest?.let { "to $it" }, if (!s.path.isNullOrEmpty()) "via ${s.path}" else "direct", s.via?.let { "relayed by $it" }).joinToString(" · "))
    }
    val hasPos = s.lat != null && s.lon != null
    val grid = buildList {
        add("POSITION" to (if (hasPos) "%.4f, %.4f".format(s.lat, s.lon) else "no position"))
        add("GRID" to (if (hasPos) latLonToGrid(s.lat!!, s.lon!!, 8) else "—"))
        add("FROM YOU" to fromYou(home, s.lat, s.lon, land = true))
        add("COURSE" to (s.course?.let { "$it°" } ?: "—"))
        add("SPEED" to (s.speed?.let { Units.fmtSpeedKmh(it.toDouble() * 1.852) } ?: "—"))
        add("ALTITUDE" to (s.alt?.let { Units.fmtAlt(it.toDouble()) } ?: "—"))
        s.wx?.let { w ->
            add("TEMP" to (w.tempF?.let { Units.fmtTemp(Units.fToC(it.toDouble())) } ?: "—"))
            add("WIND" to (w.windMph?.let { Units.fmtSpeedKmh(it.toDouble() * Units.KM_PER_MI) + (w.windDir?.let { dd -> " from $dd°" } ?: "") } ?: "—"))
            add("GUST" to (w.gustMph?.let { Units.fmtSpeedKmh(it.toDouble() * Units.KM_PER_MI) } ?: "—"))
            add("HUMIDITY" to (w.humidity?.let { "$it %" } ?: "—"))
            add("PRESSURE" to (w.pressureMb?.let { Units.fmtPressure(it) } ?: "—"))
            add("RAIN 1H" to (w.rain1h?.let { Units.fmtRain(it / 100.0 * Units.MM_PER_IN) } ?: "—"))
            add("RAIN 24H" to (w.rain24h?.let { Units.fmtRain(it / 100.0 * Units.MM_PER_IN) } ?: "—"))
        }
        add("HEARD" to ageText(now - s.lastMs))
        add("FIRST HEARD" to "${ageText(now - s.firstMs)} · ${clockOf(s.firstMs)}")
        add("PACKETS" to s.packets.toString())
    }
    DetailCard(s.call, if (s.kind == "station") "APRS" else s.kind, lines, grid, onMap, onClose, modifier = modifier)
}
