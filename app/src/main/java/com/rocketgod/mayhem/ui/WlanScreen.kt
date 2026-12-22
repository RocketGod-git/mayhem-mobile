package com.rocketgod.mayhem.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.DevHit
import com.rocketgod.mayhem.core.DeviceId
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.wlan.Wlan
import com.rocketgod.mayhem.core.wlan.WifiClient
import com.rocketgod.mayhem.core.wlan.WifiNet
import com.rocketgod.mayhem.core.wlan.WlanSnap
import com.rocketgod.mayhem.core.wlan.ZbNode
import com.rocketgod.mayhem.core.wlan.ZbPan
import com.rocketgod.mayhem.core.wlan.wifiCenter
import com.rocketgod.mayhem.core.wlan.zbCenter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// ---- Wi-Fi: every network, client and 802.15.4 network heard at 2.4 and 5 GHz, receive only (web: wlan-ui.ts) ----

private const val WL_LIVE_MS = 8_000L

private fun wlAgo(ms: Long): String = when {
    ms < 2_000 -> "now"
    ms < 60_000 -> "${ms / 1000} s ago"
    ms < 3_600_000 -> "${ms / 60_000} min ago"
    else -> "${ms / 3_600_000} h ago"
}
private fun hex4(v: Int) = "%04X".format(v)
private fun db(v: Double) = if (v.isFinite()) "${v.roundToInt()} dB" else "-"
private fun secTag(s: String) = if (s == "Open") "OPEN" else s.uppercase(Locale.US)
private fun netTitle(n: WifiNet) = n.ssid.ifEmpty { "(hidden network)" }
/** The owner of a BSSID: its vendor, or that it is locally administered (a second SSID on one router, or a mesh). */
private fun bssidMaker(n: WifiNet) = Wlan.vendorOf(n.bssid).ifEmpty { if (n.random) "locally administered BSSID" else "unknown maker" }
private fun ssidOfBssid(s: WlanSnap, b: String) = s.nets.firstOrNull { it.bssid == b }?.ssid ?: ""
private fun probeText(c: WifiClient) = c.probes.joinToString(", ") { if (it.isEmpty()) "any network" else "\"$it\"" }
private fun stackTag(p: ZbPan) = when {
    "Thread" in p.stack || "6LoWPAN" in p.stack -> "THREAD"
    "Zigbee" in p.stack -> "ZIGBEE"
    p.stack == "non-standard MAC" -> "OTHER"
    else -> "802.15.4"
}
private fun panTitle(p: ZbPan) = if (p.pan >= 0) "PAN ${hex4(p.pan)}" else "No PAN ID"
private fun stackText(p: ZbPan) = if (p.stack == "non-standard MAC") "802.15.4 radio, not an 802.15.4 MAC" else p.stack.ifEmpty { "802.15.4" }
private fun mhz(hz: Double) = "${(hz / 1e6).roundToInt()} MHz"

// ---- sort and filter: the cards hold still unless asked to move (web: wlArrange in wlan-ui.ts) ----------------------
private val WL_SORTS = listOf("NEWEST", "A-Z", "SIGNAL", "BUSIEST")
/** One list's filters each: ALL (networks, clients and 802.15.4 networks mixed), NETWORKS, CLIENTS, ZIGBEE. */
private val WL_FILTERS = listOf(
    listOf("all" to "ALL", "notable" to "NOTABLE"),
    listOf("all" to "ALL", "notable" to "NOTABLE", "named" to "NAMED", "hidden" to "HIDDEN", "open" to "OPEN", "wps" to "WPS"),
    listOf("all" to "ALL", "notable" to "NOTABLE", "on" to "CONNECTED", "probe" to "PROBING", "rand" to "RANDOM MAC"),
    listOf("all" to "ALL", "zigbee" to "ZIGBEE", "thread" to "THREAD", "other" to "OTHER"),
)
/** SIGNAL and BUSIEST change with every frame, so their order is redone this often, not on every redraw. */
private const val WL_RESORT_MS = 5_000L
/** [rank]: the notable category's priority (0 when ordinary): notable cards ride at the top under every sort. */
private class WlRow(val key: String, val name: String, val first: Long, val snr: Double, val busy: Int, val tags: List<String>, val rank: Int = 0)
private fun netRow(n: WifiNet) = Wlan.notableOf(n).let { h -> WlRow("net:${n.bssid}", if (n.ssid.isNotEmpty()) n.ssid.lowercase(Locale.US) else "\uffff${n.bssid}", n.first, n.snr,
    n.beacons + n.probeResps + n.data, listOf(if (n.ssid.isNotEmpty()) "named" else "hidden", if (n.security == "Open") "open" else "",
        if (n.wps?.let { !it.manufacturer.isNullOrEmpty() || !it.model.isNullOrEmpty() || !it.serial.isNullOrEmpty() } == true) "wps" else "",
        if (h != null) "notable" else ""), h?.cat?.priority ?: 0) }
private fun cliRow(c: WifiClient) = Wlan.notableOf(c).let { h -> WlRow("cli:${c.mac}", (if (c.random) "\uffff${c.mac}" else "${Wlan.vendorOf(c.mac).ifEmpty { "\ufffe" }} ${c.mac}").lowercase(Locale.US),
    c.first, c.snr, c.frames.values.sum(), listOf(if (c.bssid.isNotEmpty()) "on" else "", if (c.probes.isNotEmpty()) "probe" else "", if (c.random) "rand" else "",
        if (h != null) "notable" else ""), h?.cat?.priority ?: 0) }
/** A card in ALL keeps its own sort keys; only NOTABLE filters there, so the other tags are dropped. */
private fun anyRow(r: WlRow) = WlRow(r.key, r.name, r.first, r.snr, r.busy, r.tags.filter { it == "notable" }, r.rank)
private fun panRow(p: ZbPan) = WlRow("pan:${p.key}", if (p.pan >= 0) hex4(p.pan) else "\uffff${p.key}", p.first, p.snr, p.frames, listOf(stackTag(p).lowercase(Locale.US)))
private val byNew = Comparator<WlRow> { a, b -> b.first.compareTo(a.first).takeIf { it != 0 } ?: a.key.compareTo(b.key) }
private fun sigOf(r: WlRow) = if (r.snr.isFinite()) r.snr else -1e9
private val WL_CMP = listOf(byNew,
    Comparator<WlRow> { a, b -> a.name.compareTo(b.name).takeIf { it != 0 } ?: a.key.compareTo(b.key) },
    Comparator<WlRow> { a, b -> sigOf(b).compareTo(sigOf(a)).takeIf { it != 0 } ?: byNew.compare(a, b) },
    Comparator<WlRow> { a, b -> b.busy.compareTo(a.busy).takeIf { it != 0 } ?: byNew.compare(a, b) })
/** The order SIGNAL and BUSIEST hold between resorts, one per list. */
private class WlHeld { var sort = -1; var at = 0L; var rank: Map<String, Int> = emptyMap() }
/** The card keys to show, filtered and in order, and how many each filter holds. NEWEST and A-Z never reorder what is already there. */
private fun wlArrange(rows: List<WlRow>, sort: Int, filter: String, held: WlHeld, now: Long): Pair<List<String>, Map<String, Int>> {
    val counts = HashMap<String, Int>().apply { put("all", rows.size) }
    for (r in rows) for (t in r.tags) if (t.isNotEmpty()) counts[t] = (counts[t] ?: 0) + 1
    val kept = if (filter == "all") rows else rows.filter { filter in it.tags }
    val c = WL_CMP[sort]
    val out = if (sort >= 2) {
        if (held.sort != sort || now - held.at >= WL_RESORT_MS) {
            held.sort = sort; held.at = now
            held.rank = rows.sortedWith(c).withIndex().associate { (i, r) -> r.key to i }
        }
        kept.sortedWith(compareByDescending<WlRow> { it.rank }.thenBy { held.rank[it.key] ?: Int.MAX_VALUE }.then(byNew))
    } else { held.sort = sort; kept.sortedWith(compareByDescending<WlRow> { it.rank }.then(c)) }
    return out.map { it.key } to counts
}

/** The note under the cards; [has5]: this radio reaches the 5 GHz channels. */
private fun wlNote(has5: Boolean) = "Wi-Fi at 2.4 GHz${if (has5) " and 5 GHz" else ""} and 802.15.4 (Zigbee, Thread, Matter) from a HackRF or Pluto at 20 Msps, receive only. A channel is 20 MHz wide, so only the frames centered on the tuned channel decode. SWEEP steps through 2.4 GHz channels 1 to 13 and a stop at 2480 MHz for 802.15.4 channels 25 and 26${if (has5) ", then the 5 GHz UNII channels 36 to 165" else " (a radio that reaches past 5 GHz, such as a HackRF or a Pluto, adds the 5 GHz channels)"}; tap a channel to stay on it. Read here, 802.11a and 802.11g OFDM frames (6 to 54 Mbps) and 802.11b DSSS frames (1 and 2 Mbps), which carry every beacon and probe; 802.11n frames are counted. Every 802.15.4 channel inside the 20 MHz is read at once, while the ZIGBEE tab is open. Networks show their name, maker, channel, security, standard, rates, country, vendor elements, and the WPS manufacturer, model and serial when the router sends them. Clients show the networks they probe for; a randomized MAC is marked, and one phone can show up under several. Encrypted payloads are counted and named, never read."

/** The 5 GHz chips' own tint, so the band reads apart from the 2.4 GHz chips. */
private val WL_5G = Color(0xFF4EA1FF)

/**
 * The channel row: every stop this radio reaches, scrolling sideways like the app bar (an edge glows while there is
 * more), each chip at its full width, with SWEEP pinned at the right outside the scroller. The channel it is on is
 * kept in view, so a sweep can be followed by eye.
 */
@Composable
private fun WlChannelRow(stops: List<Wlan.Stop>, stop: Int, sweep: Boolean, accent: Color, onPick: (Int) -> Unit, onSweep: () -> Unit) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    val spots = remember { HashMap<Int, Pair<Int, Int>>() }
    var viewW by remember { mutableIntStateOf(0) }
    LaunchedEffect(stop, stops.size, viewW) {
        val (x, w) = spots[stop] ?: return@LaunchedEffect
        if (viewW <= 0) return@LaunchedEffect
        val pad = (viewW / 6)
        val to = when {
            x < scroll.value + pad -> x - pad
            x + w > scroll.value + viewW - pad -> x + w - viewW + pad
            else -> return@LaunchedEffect
        }
        scroll.animateScrollTo(to.coerceIn(0, scroll.maxValue))
    }
    val shape = RoundedCornerShape(d.dp(if (Palette.glass) 14f else 12f))
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Box(Modifier.weight(1f).onSizeChanged { viewW = it.width }) {
            Row(Modifier.fillMaxWidth().scrollGlow(scroll, horizontal = true).horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                stops.forEachIndexed { i, sp ->
                    val here = i == stop
                    val on = here && !sweep
                    val tint = if (Wlan.is5(sp)) WL_5G else null
                    val edge = when { on -> accent; here -> accent.copy(alpha = 0.6f); tint != null -> tint.copy(alpha = 0.55f); else -> Palette.line }
                    Column(Modifier.onGloballyPositioned { spots[i] = it.positionInParent().x.roundToInt() to it.size.width }
                        .widthIn(min = d.dp(48f)).clip(shape)
                        .background(if (on) Brush.verticalGradient(listOf(accent.copy(alpha = 0.24f), Palette.surface)) else Brush.verticalGradient(listOf(Palette.surface, Palette.surface)))
                        .border(if (here) 1.5.dp else 1.dp, edge, shape)
                        .clickable { onPick(i) }.padding(horizontal = d.dp(12f), vertical = d.dp(6f)),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(sp.label, color = if (here) Palette.ink else tint ?: Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f),
                            letterSpacing = 1.sp)
                        Text(mhz(sp.hz.toDouble()), color = if (here) accent else tint?.copy(alpha = 0.8f) ?: Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    }
                }
            }
        }
        Column(Modifier.fillMaxHeight().clip(shape)
            .background(if (sweep) Brush.verticalGradient(listOf(accent.copy(alpha = 0.24f), Palette.surface)) else Brush.verticalGradient(listOf(Palette.surface, Palette.surface)))
            .border(1.dp, if (sweep) accent else Palette.line, shape)
            .clickable { onSweep() }.padding(horizontal = d.dp(14f), vertical = d.dp(6f)),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text("SWEEP", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 1.sp)
            Text("${Wlan.DWELL_MS / 1000.0} s each", color = if (sweep) accent else Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
    }
}

/**
 * The list tabs, every label whole: they share the row when they fit, and the bar scrolls sideways (an edge glows
 * while there is more) when they do not, never cutting a label.
 */
@Composable
private fun WlTabs(labels: List<String>, selected: Int, accent: Color, modifier: Modifier, onPick: (Int) -> Unit) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    val density = androidx.compose.ui.platform.LocalDensity.current
    var viewW by remember { mutableIntStateOf(0) }
    val gap = d.dp(3f)
    val outer = RoundedCornerShape(d.dp(12f)); val inner = RoundedCornerShape(d.dp(9f))
    // each tab at least an equal share of the bar, so they fill it when they fit
    val share = with(density) { ((viewW - 6.dp.toPx() - gap.toPx() * (labels.size - 1)) / labels.size).coerceAtLeast(0f).toDp() }
    Box(modifier.clip(outer).background(Palette.surface, outer).border(1.dp, Palette.line, outer).onSizeChanged { viewW = it.width }) {
        Row(Modifier.fillMaxHeight().scrollGlow(scroll, horizontal = true).horizontalScroll(scroll).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(gap)) {
            labels.forEachIndexed { i, l ->
                val on = i == selected
                Box(Modifier.widthIn(min = share).fillMaxHeight().clip(inner).background(if (on) accent else Color.Transparent, inner)
                    .clickable { onPick(i) }.padding(horizontal = d.dp(10f), vertical = d.dp(8f)), contentAlignment = Alignment.Center) {
                    Text(l, color = if (on) inkOn(accent) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f),
                        letterSpacing = 1.5.sp)
                }
            }
        }
    }
}

/** A row of choices that scrolls sideways (an edge glows while there is more), every label at its full width. */
@Composable
private fun WlChips(labels: List<String>, selected: Int, accent: Color, onPick: (Int) -> Unit) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    val shape = RoundedCornerShape(d.dp(20f))
    Row(Modifier.fillMaxWidth().scrollGlow(scroll, horizontal = true).horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        labels.forEachIndexed { i, l ->
            val on = i == selected
            Text(l, color = if (on) inkOn(accent) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp,
                
                modifier = Modifier.clip(shape).background(if (on) accent else Palette.surface).border(1.dp, if (on) accent else Palette.line, shape)
                    .clickable { onPick(i) }.padding(horizontal = d.dp(11f), vertical = d.dp(7f)))
        }
    }
}

/**
 * The Wi-Fi screen: channel tiles 1 to 13 and 2480 plus SWEEP, then NETWORKS / CLIENTS / ZIGBEE / LOG. A card per
 * network, client or 802.15.4 PAN; a tap opens every field over the cards.
 */
@Composable
fun WlanScreen(accent: Color) {
    val d = rememberDims()
    val snap by Wlan.census.snap.collectAsState()
    val logSnap by Wlan.log.snapshot.collectAsState()
    val stop by Wlan.stop.collectAsState()
    val sweep by Wlan.sweep.collectAsState()
    val ouiReady by Wlan.ouiReady.collectAsState()
    // the channels follow the radio: 2.4 GHz on any, plus 5 GHz on one that reaches past 5 GHz
    val radioKind by com.rocketgod.mayhem.core.Radio.kind.collectAsState()
    @Suppress("UNUSED_VARIABLE") val radioStatus = RadioStatus.text   // a Pluto's range is known once bring-up has named it
    val stops = Wlan.stops()
    val has5 = stops.any { Wlan.is5(it) }
    LaunchedEffect(radioKind, stops.size) { if (stop >= stops.size) Wlan.go(0) }
    var view by rememberSaveable { mutableIntStateOf(0) }
    var sel by rememberSaveable { mutableStateOf("") }
    var held by remember { mutableStateOf<WlanSnap?>(null) }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var full by remember { mutableStateOf(false) }
    // the tabs: ALL (the default), NETWORKS, CLIENTS, ZIGBEE, LOG
    // 802.15.4 is read only while the ZIGBEE tab is open: it costs about a third of a core on its own
    LaunchedEffect(view) { Wlan.census.zbOn = view == 3 }
    var filters by rememberSaveable { mutableStateOf(listOf("all", "all", "all", "all")) }
    val holds = remember { List(4) { WlHeld() } }
    var heldLog by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(sweep) {
        while (sweep) {
            delay(Wlan.DWELL_MS)
            Wlan.go(Wlan.stop.value + 1)
        }
    }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }.value
    val s = held ?: snap
    // the vendor table and the device table arriving redraw the makers and the notable flags
    val devReady by DeviceId.ready.collectAsState()
    LaunchedEffect(ouiReady, devReady) {}
    val st = snap.stats
    val counts = listOf(s.nets.size + s.clients.size + s.pans.size, s.nets.size, s.clients.size, s.pans.size, logSnap.total)
    val labels = listOf("ALL", "NETWORKS", "CLIENTS", "ZIGBEE", "LOG").mapIndexed { i, l -> "$l ${counts[i]}" }
    // a notable network or client is announced once per session (banner and chime), when its category's alert is on
    LaunchedEffect(snap) {
        for (n in snap.nets) Wlan.notableOf(n)?.let { com.rocketgod.mayhem.core.DevIdAlerts.announce("wlan", "net:${n.bssid}", it.readable, it) }
        for (c in snap.clients) Wlan.notableOf(c)?.let { com.rocketgod.mayhem.core.DevIdAlerts.announce("wlan", "cli:${c.mac}", it.readable, it) }
    }

    val wf = waterfallOn(MayhemApp.WLAN, phoneDefault = false)
    // the tabs with PAUSE and CLEAR: one switcher, the same inline and full screen
    @Composable
    fun bar(withFull: Boolean) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = d.dp(8f), bottom = d.dp(6f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)),
            verticalAlignment = Alignment.CenterVertically) {
            WlTabs(labels, view, accent, Modifier.weight(1f).fillMaxHeight()) { view = it; sel = "" }
            if (withFull) IconBox(FullscreenIcon, "Full screen", Modifier.fillMaxHeight()) { full = true }
            ToggleBox(if (held != null) "RESUME" else "PAUSE", held != null, accent, Modifier.fillMaxHeight()) {
                if (held == null) { held = snap; heldLog = logSnap.lines } else { held = null; heldLog = null }
            }
            IconBox(ClearIcon, "Clear", Modifier.fillMaxHeight()) { Wlan.clear(); sel = ""; holds.forEach { it.sort = -1 }; if (held != null) { held = WlanSnap(); heldLog = emptyList() } }
        }
    }

    /** The cards of the selected tab or the log, with the selected card's details over the cards. */
    @Composable
    fun stage(modifier: Modifier) {
        if (view == 4) {
            LogList(heldLog ?: logSnap.lines, modifier, total = if (heldLog == null) logSnap.total else null, accent = accent, emptyKey = "wlan")
        } else Box(modifier) {
            val rows = when (view) {
                0 -> s.nets.map { anyRow(netRow(it)) } + s.clients.map { anyRow(cliRow(it)) } + s.pans.map { anyRow(panRow(it)) }
                1 -> s.nets.map(::netRow); 2 -> s.clients.map(::cliRow); else -> s.pans.map(::panRow)
            }
            val (keys, counts) = wlArrange(rows, sort, filters[view], holds[view], now)
            if (rows.isEmpty()) BoxWithConstraints(Modifier.fillMaxSize()) {
                val stageH = maxHeight
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    EmptyState("wlan", Modifier.fillMaxWidth().heightIn(min = stageH * 0.75f).panel(), accent)
                    AppNote(wlNote(has5))
                }
            } else Column(Modifier.fillMaxSize()) {
              // the sort and filter rows scroll sideways like the channel row, every label whole
              Column(Modifier.fillMaxWidth().padding(bottom = d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                val fs = WL_FILTERS[view]
                WlChips(WL_SORTS, sort, accent) { sort = it }
                WlChips(fs.map { (k, l) -> "$l ${counts[k] ?: 0}" }, fs.indexOfFirst { it.first == filters[view] }.coerceAtLeast(0), accent) { i ->
                    filters = filters.toMutableList().also { it[view] = fs[i].first }
                }
              }
              if (keys.isEmpty()) Text("Nothing here under this filter.", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.padding(d.dp(8f)))
              else LazyVerticalGrid(GridCells.Adaptive(d.dp(250f)), Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                items(keys, key = { it }) { k ->
                    val pick = { sel = if (sel == k) "" else k }
                    // a card by its key's kind, so ALL draws all three in one list
                    when (k.substringBefore(':')) {
                        "net" -> s.nets.firstOrNull { "net:${it.bssid}" == k }?.let { NetCard(it, accent, now, sel == k, pick) }
                        "cli" -> s.clients.firstOrNull { "cli:${it.mac}" == k }?.let { ClientCard(it, s, accent, now, sel == k, pick) }
                        else -> s.pans.firstOrNull { "pan:${it.key}" == k }?.let { PanCard(it, accent, now, sel == k, pick) }
                    }
                }
                item(key = "note", span = { GridItemSpan(maxLineSpan) }) { AppNote(wlNote(has5)) }
              }
            }
            val kind = sel.substringBefore(':'); val key = sel.substringAfter(':')
            val m = Modifier.align(Alignment.BottomCenter).padding(d.dp(6f))
            when (kind) {
                "net" -> s.nets.firstOrNull { it.bssid == key }?.let { NetDetail(it, s, accent, now, m, { sel = "" }) { c -> if (view != 0) view = 2; sel = "cli:$c" } }
                "cli" -> s.clients.firstOrNull { it.mac == key }?.let { ClientDetail(it, s, accent, now, m) { sel = "" } }
                "pan" -> s.pans.firstOrNull { it.key == key }?.let { PanDetail(it, s, accent, now, m) { sel = "" } }
            }
        }
    }

    PacketFrame(accent, Wlan.log, tag = "WI-FI", title = "NETWORKS · CLIENTS · ZIGBEE", tunable = false, emptyKey = "wlan", waterfall = wf,
        onWaterfall = { Apps.setWaterfall(MayhemApp.WLAN, !wf) },
        lamp = {
            val n = snap.nets.size; val z = snap.pans.size
            if (n + z > 0) Lamp("$n NETWORK${if (n == 1) "" else "S"}${if (z > 0) " · $z PAN${if (z == 1) "" else "S"}" else ""}", Palette.ok)
            else Lamp("LISTENING", Palette.accent2, blink = true)
        },
        controls = {
            WlChannelRow(stops, stop, sweep, accent, onPick = { i -> Wlan.setSweep(false); Wlan.go(i) }, onSweep = { Wlan.setSweep(!sweep) })
            val zbWhere = when { st.zbWorker > 0 -> " on its own core"; st.zbWorker < 0 -> " inline (its thread did not start)"; else -> "" }
            Text("HEARD ${st.wifiFrames} Wi-Fi frames (${st.wifiBad} damaged, ${st.ht} 802.11n, ${st.cck} CCK) · ${st.zbFrames} 802.15.4 · CPU ${st.cpuMs} ms a second for Wi-Fi, ${st.zbCpuMs} for 802.15.4$zbWhere" +
                (if (st.skipped > 0) " · ${st.skipped} bursts skipped" else "") + (if (st.zbDropped > 0) " · ${st.zbDropped} 802.15.4 buffers dropped" else ""),
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.padding(top = d.dp(6f)))
        },
        body = {
            // a banner opens its card where it is shown: ALL keeps it, another list goes to the card's own
            DevBannerHost("wlan", MayhemApp.WLAN) { k -> val own = if (k.startsWith("cli:")) 2 else 1; if (view != 0 && view != own) view = own; sel = k }
            bar(true)
            stage(Modifier.fillMaxWidth().weight(1f))
        })
    // full screen: the same tabs and the selected one at full height
    if (full) FullscreenPanel("WI-FI · " + listOf("ALL", "NETWORKS", "CLIENTS", "ZIGBEE", "LOG").getOrElse(view) { "" }, accent, onClose = { full = false }) {
        bar(false)
        stage(Modifier.fillMaxWidth().weight(1f))
    }
}

/** The card style Bluetooth uses: an accent wash, a thicker edge when picked, dimmed when quiet. */
private fun Modifier.wlCard(accent: Color, selected: Boolean, live: Boolean, d: Dims, hit: DevHit?, onClick: () -> Unit): Modifier {
    val shape = RoundedCornerShape(d.dp(14f))
    return this.fillMaxWidth().devEdge(hit).alpha(if (live) 1f else 0.8f).clip(shape)
        .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.10f), Palette.panel)))
        .border(if (selected) 2.dp else 1.dp, accent.copy(alpha = if (selected) 1f else 0.22f), shape)
        .clickable { onClick() }.padding(d.dp(11f))
}

/** One card: a tag, a title and its line, the live dot, an optional extra line, the signal, and a foot. */
@Composable
private fun WlCard(accent: Color, selected: Boolean, live: Boolean, tag: String, hot: Boolean, title: String, sub: String, extra: String?,
                   big: String, right: String, foot: String, age: String, hit: DevHit? = null, onClick: () -> Unit) {
    val d = rememberDims()
    Column(Modifier.wlCard(accent, selected, live, d, hit, onClick), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            val tc = if (hot) Palette.accent2 else accent
            Text(tag, color = tc, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.sp, lineHeight = d.sp(10f),
                modifier = Modifier.widthIn(max = d.dp(92f)).border(1.dp, tc.copy(alpha = 0.5f), RoundedCornerShape(6.dp)).padding(horizontal = d.dp(5f), vertical = d.dp(3f)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
                // names and lines wrap onto more lines rather than being cut
                Text(title, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 0.5.sp)
                Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                Box(Modifier.size(d.dp(9f)).background(if (live) Palette.ok else Palette.muted, CircleShape))
                Text(if (live) "LIVE" else age, color = if (live) Palette.ok else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            }
        }
        if (hit != null) DevNoteLine(hit)
        if (extra != null) Text(extra, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 0.5.sp)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(big, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f))
            Text("SIGNAL", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp, modifier = Modifier.weight(1f).padding(bottom = d.dp(3f)))
            Text(right, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(2f, fill = false).padding(bottom = d.dp(3f)))
        }
        Text(foot, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
    }
}

@Composable
private fun NetCard(n: WifiNet, accent: Color, now: Long, selected: Boolean, onClick: () -> Unit) {
    val w = n.wps
    val wps = if (w != null && (w.manufacturer != null || w.model != null || w.serial != null))
        "WPS · " + listOfNotNull(w.manufacturer, w.model, w.modelNo?.takeIf { it != w.model }, w.serial?.let { "s/n $it" }).filter { it.isNotEmpty() }.joinToString(" · ") else null
    val sub = listOf(bssidMaker(n), "ch ${n.ch}", n.gen, n.country).filter { it.isNotEmpty() }.joinToString(" · ")
    val right = "${n.beacons + n.probeResps} heard" + if (n.clients.isNotEmpty()) " · ${n.clients.size} client${if (n.clients.size == 1) "" else "s"}" else ""
    WlCard(accent, selected, now - n.last < WL_LIVE_MS, secTag(n.security), n.security == "Open", netTitle(n), sub, wps, db(n.snr), right,
        "${n.bssid} · first ${wlAgo(now - n.first)}", wlAgo(now - n.last), Wlan.notableOf(n), onClick)
}

@Composable
private fun ClientCard(c: WifiClient, s: WlanSnap, accent: Color, now: Long, selected: Boolean, onClick: () -> Unit) {
    val maker = if (c.random) "randomized MAC" else Wlan.vendorOf(c.mac).ifEmpty { "unknown maker" }
    val on = if (c.bssid.isNotEmpty()) ssidOfBssid(s, c.bssid).ifEmpty { c.bssid } else ""
    val looks = probeText(c)
    WlCard(accent, selected, now - c.last < WL_LIVE_MS, if (c.random) "RANDOM" else "DEVICE", c.random, c.mac,
        listOf(maker, if (on.isNotEmpty()) "on $on" else "", "ch ${c.ch}").filter { it.isNotEmpty() }.joinToString(" · "),
        if (looks.isNotEmpty()) "LOOKING FOR · $looks" else null, db(c.snr), "${c.frames.values.sum()} frames", "first ${wlAgo(now - c.first)}", wlAgo(now - c.last), Wlan.notableOf(c), onClick)
}

@Composable
private fun PanCard(p: ZbPan, accent: Color, now: Long, selected: Boolean, onClick: () -> Unit) {
    val right = "${p.frames} frames" + if (p.nodes.isNotEmpty()) " · ${p.nodes.size} node${if (p.nodes.size == 1) "" else "s"}" else ""
    val foot = if (p.secured > 0) "${p.secured} encrypted (not read) · first ${wlAgo(now - p.first)}" else "first ${wlAgo(now - p.first)}"
    WlCard(accent, selected, now - p.last < WL_LIVE_MS, stackTag(p), p.secured == 0, panTitle(p), "${stackText(p)} · ch ${p.ch} · ${mhz(zbCenter(p.ch))}",
        null, db(p.snr), right, foot, wlAgo(now - p.last), onClick = onClick)
}

/** A card's full detail over the cards: a title, what it is and ✕, then [content]. */
@Composable
private fun WlPanel(title: String, kind: String, accent: Color, modifier: Modifier, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(14f))
    val scroll = rememberScrollState()
    Column(modifier.fillMaxWidth().clip(shape).background(Palette.panel.copy(alpha = 0.95f))
        .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.16f), Palette.panel)))
        .border(1.5.dp, accent.copy(alpha = 0.8f), shape).scrollGlow(scroll).verticalScroll(scroll).padding(d.dp(11f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(title, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f), modifier = Modifier.weight(1f, fill = false))
            Text(kind, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 2.sp, modifier = Modifier.weight(1f))
            ToggleBox("✕", false, accent, Modifier.fillMaxHeight()) { onClose() }
        }
        content()
    }
}

@Composable
private fun WlCaption(text: String, accent: Color) {
    val d = rememberDims()
    Text(text, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 2.sp, modifier = Modifier.padding(top = d.dp(4f)))
}

/** A row of a table in a panel: the first cell in ink, the rest muted. */
@Composable
private fun WlRow(cells: List<String>, onClick: (() -> Unit)? = null) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        cells.forEachIndexed { i, c ->
            Text(c, color = if (i == 0) Palette.ink else Palette.muted, fontFamily = Mono, fontSize = d.sp(9f),
                modifier = Modifier.weight(if (i == 0) 1.4f else 1f))
        }
    }
}

@Composable
private fun NetDetail(n: WifiNet, s: WlanSnap, accent: Color, now: Long, modifier: Modifier, onClose: () -> Unit, onClient: (String) -> Unit) {
    val d = rememberDims()
    val w = n.wps
    val rows = buildList {
        addAll(devField(Wlan.notableOf(n)))
        add("BSSID" to n.bssid); add("Maker" to bssidMaker(n)); add("Channel" to "${n.ch} (${mhz(wifiCenter(n.ch))})")
        add("Security" to n.security); add("Standard" to n.gen)
        add("Rates" to if (n.rates.isNotEmpty()) n.rates.joinToString(", ") { if (it == Math.floor(it)) it.toInt().toString() else it.toString() } + " Mbps" else "-")
        add("Country" to n.country.ifEmpty { "-" })
        add("Beacon interval" to if (n.beaconTu > 0) "${n.beaconTu} TU (${(n.beaconTu * 1.024).roundToInt()} ms)" else "-")
        add("Vendor elements" to n.vendorIes.joinToString(", ").ifEmpty { "-" })
        add("Heard" to "${n.beacons} beacons · ${n.probeResps} probe responses · last at ${n.phy}")
        add("Data frames" to if (n.data > 0) "${n.data} (${n.dataProtected} encrypted, not read)" else "-")
        add("First heard" to "${clockOf(n.first)} · ${wlAgo(now - n.first)}"); add("Last heard" to "${clockOf(n.last)} · ${wlAgo(now - n.last)}")
        if (w != null) {
            w.manufacturer?.let { add("WPS manufacturer" to it) }; w.model?.let { add("WPS model" to it) }; w.modelNo?.let { add("WPS model number" to it) }
            w.serial?.let { add("WPS serial" to it) }; w.deviceName?.let { add("WPS device name" to it) }; w.deviceType?.let { add("WPS device type" to it) }
            w.configured?.let { add("WPS state" to if (it) "configured" else "not configured") }
        }
    }
    val clients = n.clients.mapNotNull { m -> s.clients.firstOrNull { it.mac == m } }
    WlPanel(netTitle(n), "${secTag(n.security)} · ${bssidMaker(n).uppercase(Locale.US)}", accent, modifier, onClose) {
        SelectionContainer { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) { FieldGrid(rows, labelWidth = 112f, minColumn = 320f) } }
        if (clients.isNotEmpty()) {
            WlCaption("CLIENTS · ${clients.size}", accent)
            for (c in clients) WlRow(listOf(c.mac, if (c.random) "random" else Wlan.vendorOf(c.mac).ifEmpty { "unknown" }, db(c.snr), wlAgo(now - c.last))) { onClient(c.mac) }
        }
    }
}

@Composable
private fun ClientDetail(c: WifiClient, s: WlanSnap, accent: Color, now: Long, modifier: Modifier, onClose: () -> Unit) {
    val d = rememberDims()
    val rows = devField(Wlan.notableOf(c)) + listOf(
        "MAC" to c.mac + if (c.random) " (randomized: changes, so one phone can show up as several)" else "",
        "Maker" to if (c.random) "hidden by the random address" else Wlan.vendorOf(c.mac).ifEmpty { "unknown" },
        "Connected to" to if (c.bssid.isNotEmpty()) "${ssidOfBssid(s, c.bssid).ifEmpty { "(network not heard)" }} · ${c.bssid}" else "-",
        "Looking for" to probeText(c).ifEmpty { "-" }, "Probe requests" to "${c.probeCount}",
        "Frames" to c.frames.entries.joinToString(" · ") { "${it.key} ${it.value}" }.ifEmpty { "-" },
        "Encrypted data" to if (c.dataProtected > 0) "${c.dataProtected} frames, not read" else "-",
        "Channel" to "${c.ch}", "First heard" to "${clockOf(c.first)} · ${wlAgo(now - c.first)}", "Last heard" to "${clockOf(c.last)} · ${wlAgo(now - c.last)}",
    )
    WlPanel(c.mac, if (c.random) "RANDOMIZED MAC" else Wlan.vendorOf(c.mac).ifEmpty { "UNKNOWN MAKER" }.uppercase(Locale.US), accent, modifier, onClose) {
        SelectionContainer { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) { FieldGrid(rows, labelWidth = 112f, minColumn = 320f) } }
    }
}

@Composable
private fun PanDetail(p: ZbPan, s: WlanSnap, accent: Color, now: Long, modifier: Modifier, onClose: () -> Unit) {
    val d = rememberDims()
    val nodes = s.nodes.filter { it.panKey == p.key }
    val rows = listOf(
        "PAN ID" to if (p.pan >= 0) "0x${hex4(p.pan)}" else "-", "Channel" to "${p.ch} (${mhz(zbCenter(p.ch))})",
        "Stack" to stackText(p), "Frames" to p.types.entries.joinToString(" · ") { "${it.key} ${it.value}" },
        "Encrypted" to if (p.secured > 0) "${p.secured} frames with MAC security, not read" else "none heard",
        "Last unencrypted payload" to p.sample.ifEmpty { "-" },
        "First heard" to "${clockOf(p.first)} · ${wlAgo(now - p.first)}", "Last heard" to "${clockOf(p.last)} · ${wlAgo(now - p.last)}",
    )
    WlPanel(panTitle(p), "${stackTag(p)} · CH ${p.ch}", accent, modifier, onClose) {
        SelectionContainer { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) { FieldGrid(rows, labelWidth = 112f, minColumn = 320f) } }
        if (nodes.isNotEmpty()) {
            WlCaption("NODES · ${nodes.size}", accent)
            for (n in nodes) WlRow(nodeCells(n, now))
        }
    }
}

private fun nodeCells(n: ZbNode, now: Long): List<String> {
    val sent = n.frames.entries.joinToString(" · ") { "${it.key} ${it.value}" }
    val addr = if (n.addr.length == 16) n.addr.chunked(2).joinToString(":") else "0x${n.addr.uppercase(Locale.US)}"
    val kind = (if (n.addr.length == 16) "long" else "short") + if (n.coordinator) " · coordinator" else ""
    return listOf(addr, kind, sent.ifEmpty { "addressed only" } + if (n.secured > 0) " · ${n.secured} encrypted" else "", "${db(n.snr)} ${wlAgo(now - n.last)}")
}
