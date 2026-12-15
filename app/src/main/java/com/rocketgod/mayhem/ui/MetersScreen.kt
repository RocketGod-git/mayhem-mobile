package com.rocketgod.mayhem.ui

import com.rocketgod.mayhem.core.Units
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.apps.MeshDecoder
import com.rocketgod.mayhem.core.apps.MeshDevice
import com.rocketgod.mayhem.core.apps.MeshNet
import com.rocketgod.mayhem.core.r433.jsRound
import com.rocketgod.mayhem.core.r433.jsStr
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min

/**
 * Meters: every utility meter the rtl_433 meter decoders read (Itron ERT, Neptune R900, Badger ORION, Master Meter,
 * wireless M-Bus), the hopping mesh networks and Gridstream meters, all heard at once. DEVICES shows every device
 * live; MAP puts the ones that broadcast a position where they say they are (only positions decoded off the air:
 * this device's own location is not used), with the mesh links between them. A tap on a card or a pin opens
 * everything decoded from that device.
 */
@Composable
fun MetersScreen(accent: Color) {
    val d = rememberDims()
    val rate by SdrEngine.rateHz.collectAsState()
    val freq by SdrEngine.freqHz.collectAsState()
    val nets by Apps.mesh.nets.collectAsState()
    val live by Apps.mesh.devices.collectAsState()
    val bursts by Apps.mesh.bursts.collectAsState()
    val links by Apps.mesh.links.collectAsState()
    val logSnap by Apps.metersLog.snapshot.collectAsState()
    // PAUSE holds the cards and the log still for reading; decoding carries on and RESUME catches up
    var held by remember { mutableStateOf<Pair<List<MeshDevice>, List<String>>?>(null) }
    val devices = held?.first ?: live
    var view by rememberSaveable { mutableIntStateOf(0) }
    var sel by rememberSaveable { mutableStateOf<String?>(null) }
    var focusKey by remember { mutableIntStateOf(0) }
    var full by remember { mutableStateOf(false) }
    // the network the cards are narrowed to ("" for all), and each network's color, given in the order first heard
    var netFilter by rememberSaveable { mutableStateOf("") }
    val colors = remember { HashMap<String, Color>() }
    fun netColor(key: String): Color = colors.getOrPut(key) { NET_PALETTE[colors.size % NET_PALETTE.size] }
    // the cards run their clocks on between frames and flash as each one arrives
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(100); value = System.currentTimeMillis() } }.value

    val ertCount = devices.count { it.net == MeshDecoder.ERT }
    val fnCount = devices.count { it.net == MeshDecoder.FLEXNET }
    val mapItems = devices.mapNotNull { dv ->
        val la = dv.lat; val lo = dv.lon
        if (la != null && lo != null) GeoItem(dv.key, la, lo, dv.label, GeoItem.Kind.DEVICE) else null
    }
    val mapLayers = run {
        val byId = HashMap<Long, Pair<Double, Double>>()
        for (dv in devices) if (dv.net == MeshDecoder.GRIDSTREAM) { val la = dv.lat; val lo = dv.lon; if (la != null && lo != null) byId[dv.id] = la to lo }
        GeoLayers(lines = links.mapNotNull { k -> val a = byId[k.a]; val b = byId[k.b]; if (a != null && b != null) a to b else null })
    }
    val picked = live.firstOrNull { it.key == sel } ?: devices.firstOrNull { it.key == sel }

    val wf = waterfallOn(MayhemApp.ERT, phoneDefault = true)
    @Composable
    fun switcher(withFull: Boolean, modifier: Modifier = Modifier) {
        Row(modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
            // DEVICES, MAP and the decode LOG: one switcher, the same inline and full screen
            SegBar(listOf("DEVICES · ${devices.size}", "MAP · ${mapItems.size}", "LOG · ${logSnap.total}"), view, accent, Modifier.weight(1f).fillMaxHeight()) { view = it }
            if (withFull) IconBox(FullscreenIcon, "Full screen", Modifier.fillMaxHeight()) { full = true }
            PauseClear(held != null, accent, onPause = { held = if (held == null) live to logSnap.lines else null }) {
                Apps.mesh.clear(); Apps.metersLog.clear(); sel = null; if (held != null) held = emptyList<MeshDevice>() to emptyList()
            }
        }
    }

    // one tab per network, in its color, with how many devices it has; known owners first
    val groups = LinkedHashMap<String, Triple<String, Int, Boolean>>()
    for (dv in devices) { val w = meterWho(dv, nets); val g = groups[w.netKey]; groups[w.netKey] = Triple(w.netLabel, (g?.second ?: 0) + 1, w.known) }
    if (netFilter.isNotEmpty() && !groups.containsKey(netFilter)) netFilter = ""
    @Composable
    fun netTabs() {
        if (groups.size < 2) return
        val order = groups.entries.sortedWith(compareByDescending<Map.Entry<String, Triple<String, Int, Boolean>>> { it.value.third }.thenByDescending { it.value.second })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            NetTab("ALL ${devices.size}", accent, netFilter.isEmpty(), dot = false) { netFilter = "" }
            for ((k, g) in order) NetTab("${g.first} ${g.second}", netColor(k), netFilter == k, dot = true) { netFilter = if (netFilter == k) "" else k }
        }
    }

    /** The device cards or the map, with the selected device's details over them. */
    @Composable
    fun stage(modifier: Modifier) {
        Box(modifier) {
            if (view == 2) {
                LogList(held?.second ?: logSnap.lines, Modifier.fillMaxSize(), empty = "watching the band for meters…", total = if (held == null) logSnap.total else null, accent = accent)
            } else if (view == 0 && devices.isEmpty()) {
                EmptyState("ert", Modifier.fillMaxSize().panel(), accent)
            } else if (view == 0) {
                // meters whose owner the frames name come first, then the rest; each group in the order first heard
                val sorted = devices.filter { netFilter.isEmpty() || meterWho(it, nets).netKey == netFilter }
                    .sortedWith(compareByDescending<MeshDevice> { meterWho(it, nets).known }.thenBy { it.firstMs }.thenBy { it.key })
                LazyVerticalGrid(GridCells.Adaptive(d.dp(if (full) 300f else 250f)), Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    items(sorted, key = { it.key }) { dv ->
                        val who = meterWho(dv, nets)
                        MeshDeviceCard(dv, who, netColor(who.netKey), freq, rate, now, selected = sel == dv.key) { sel = if (sel == dv.key) null else dv.key }
                    }
                }
            } else {
                val pla = picked?.lat; val plo = picked?.lon
                val focus = if (pla != null && plo != null) pla to plo else null
                Box(Modifier.fillMaxSize()) {
                    GeoMapView(mapItems, accent, Modifier.fillMaxSize().panel(), home = null, selected = sel, layers = mapLayers,
                        start = remember { mapStart(com.rocketgod.mayhem.core.Geo.fix.value) },
                        focus = focus, focusKey = focusKey, fitHome = true) { sel = it }
                    if (mapItems.isEmpty()) Text("no positions yet", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f),
                        modifier = Modifier.align(Alignment.BottomStart).padding(d.dp(10f)))
                }
            }
            if (picked != null) {
                val pw = meterWho(picked, nets)
                MeshDetail(picked, pw, netColor(pw.netKey), Modifier.align(Alignment.BottomCenter).padding(d.dp(6f)),
                    onMap = if (mapItems.any { it.id == picked.key }) ({ view = 1; focusKey++ }) else null,
                    onCards = if (view != 0) ({ view = 0 }) else null) { sel = null }
            }
        }
    }

    PacketFrame(accent, Apps.metersLog, tag = "METERS", title = "UTILITY METERS", roomy = true, waterfall = wf,
        onWaterfall = { Apps.setWaterfall(MayhemApp.ERT, !wf) }, controls = {
        PresetTiles(accent, listOf(Preset("904.0", "low", 904_000_000L), Preset("911.6", "lower mid", 911_600_000L), Preset("916.0", "mid", 916_000_000L),
            Preset("920.0", "upper mid", 920_000_000L), Preset("925.0", "high", 925_000_000L), Preset("868.6 EU", "M-Bus", 868_600_000L),
            Preset("940.6", "FlexNet", 940_600_000L, 2_000_000)))
        val why = Radio.rateWhy(MeshDecoder.RATE)
        val whyWide = Radio.rateWhy(MeshDecoder.WIDE)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
            RowLabel("SPAN")
            SegBar(listOf("2 MHz", "4.2 MHz", "19.2 MHz"),
                when (rate) { MeshDecoder.WIDE -> 2; MeshDecoder.RATE -> 1; 2_000_000 -> 0; else -> -1 }, accent, Modifier.weight(1f),
                tints = listOf(null, if (why.isNotEmpty()) Palette.muted.copy(alpha = 0.45f) else null, if (whyWide.isNotEmpty()) Palette.muted.copy(alpha = 0.45f) else null)) {
                when (it) {
                    0 -> SdrEngine.setRate(2_000_000)
                    1 -> gated(why) { SdrEngine.setRate(MeshDecoder.RATE) }()
                    else -> gated(whyWide) { SdrEngine.setRate(MeshDecoder.WIDE) }()
                }
            }
        }
    }, body = {
        // the log is a tab of its own (LOG), so the cards and the waterfall share the height between them
        Column(Modifier.fillMaxWidth().weight(1.6f).padding(top = d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Column(verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                if (nets.isEmpty() && ertCount == 0 && fnCount == 0) Text(orDash(if (bursts > 0) "$bursts bursts heard, no network locked yet" else "watching the band for meters"),
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                for (n in nets.take(3)) NetLine(n, accent)
                if (ertCount > 0) Text("METERS · ${meterCounts(devices)}", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp)
                if (fnCount > 0) Text("FLEXNET · $fnCount base station${if (fnCount == 1) "" else "s"}", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp)
            }
            switcher(true, Modifier.fillMaxWidth())
            if (view == 0) netTabs()
            stage(Modifier.fillMaxWidth().weight(1f))
        }
    })
    // full screen: the title and its exit on top (the switcher crowded the exit off a phone's edge), the tabs below
    if (full) FullscreenPanel(listOf("METERS · ${devices.size} DEVICES", "METERS · MAP", "METERS · LOG")[view], accent, onClose = { full = false }) {
        switcher(false, Modifier.fillMaxWidth().padding(bottom = d.dp(8f)))
        if (view == 0) Box(Modifier.padding(bottom = d.dp(8f))) { netTabs() }
        stage(Modifier.fillMaxWidth().weight(1f))
    }
}

/** One color per network, distinct in light and dark themes. */
private val NET_PALETTE = listOf(0xFF4F9DFF, 0xFFFFB547, 0xFF3DDC84, 0xFFFF6B8A, 0xFFB388FF, 0xFF2ED3C6, 0xFFFF8A3D, 0xFFC6E04A, 0xFFF06BD6, 0xFF8FB4FF, 0xFFFFD166, 0xFF7AE0A8).map { Color(it) }

/** What a meter is, in words: "Electric meter", "Water meter", ... */
private fun meterNoun(commodity: String): String {
    val c = commodity.lowercase()
    return if (c == "electric" || c == "gas" || c == "water" || c == "heat") "${c.replaceFirstChar { it.uppercase() }} meter" else if (c.isNotEmpty() && c != "unknown") "Meter ($c)" else "Meter"
}

/** Who and what a device is: its owner, what it is, and the network it belongs to (its tag, color and filter tab). */
private data class MeterWho(val owner: String, val what: String, val netKey: String, val netLabel: String, val known: Boolean)

/**
 * The words a person wants first: the owner (the utility when the frames name it, else the maker), what it is, and its
 * network. Gridstream meters with no utility of their own take the one their network's CRC seed names.
 */
private fun meterWho(dv: MeshDevice, nets: List<MeshNet>): MeterWho = when (dv.net) {
    MeshDecoder.GRIDSTREAM -> {
        val netU = nets.firstOrNull { it.sync == MeshDecoder.GRIDSTREAM }?.utilities ?: emptyList()
        val u = (dv.utility.ifEmpty { if (netU.size == 1) netU.first() else "" }).replace(UTILITY_PLACE, "")
        MeterWho(u.ifEmpty { "Landis+Gyr Gridstream" }, "Electric meter", "gs:$u", if (u.isNotEmpty()) "$u · Gridstream" else "Gridstream", u.isNotEmpty())
    }
    MeshDecoder.ERT -> { val maker = dv.maker.ifEmpty { "Meter" }; MeterWho(maker, meterNoun(dv.commodity), "ert:${dv.ertKind}", dv.ertKind.ifEmpty { maker }, true) }
    MeshDecoder.FLEXNET -> MeterWho("Sensus FlexNet", "Meter network tower", "flexnet", "FlexNet 940 MHz", true)
    MeshDecoder.SUN -> {
        val id = (dv.fields.firstOrNull { it.name == "NETWORK ID" }?.value ?: "").replace(" ", "")
        MeterWho("Unidentified mesh radio", "Type and owner not on the air", "sun:$id", "802.15.4g mesh ${id.take(4)}", false)
    }
    else -> MeterWho("Unidentified mesh radio", "Type and owner not on the air", "net:${dv.net}", "${MeshDecoder.syncName(dv.net)} mesh", false)
}

/** A network filter tab: its color dot, name and count. */
@Composable
private fun NetTab(label: String, color: Color, on: Boolean, dot: Boolean, onClick: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(50)
    Row(Modifier.clip(shape).background(if (on) color.copy(alpha = 0.26f) else Palette.panel).border(1.dp, if (on) color else Palette.line, shape)
        .clickable { onClick() }.padding(horizontal = d.dp(10f), vertical = d.dp(6f)), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        if (dot) Box(Modifier.size(d.dp(7f)).background(color, CircleShape))
        Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 0.5.sp, maxLines = 1)
    }
}

/** The meters heard, by what they measure: 3 electric · 2 water. */
private fun meterCounts(devs: List<MeshDevice>): String {
    val c = LinkedHashMap<String, Int>()
    for (d in devs) if (d.net == MeshDecoder.ERT) { val k = d.commodity.ifEmpty { "unknown" }.lowercase(); c[k] = (c[k] ?: 0) + 1 }
    return c.entries.sortedByDescending { it.value }.joinToString(" · ") { "${it.value} ${it.key}" }
}

@Composable
private fun NetLine(n: MeshNet, accent: Color) {
    val d = rememberDims()
    val span = if (n.hiHz > n.loHz) "%.2f–%.2f MHz".format(n.loHz / 1e6, n.hiHz / 1e6) else "%.3f MHz".format(n.loHz / 1e6)
    val name = when (n.sync) { MeshDecoder.GRIDSTREAM -> "GRIDSTREAM"; MeshDecoder.SUN -> "802.15.4g SUN"; else -> "NETWORK ${MeshDecoder.syncName(n.sync)}" }
    val who = if (n.utilities.isNotEmpty()) " · " + n.utilities.joinToString(", ") else ""
    Text("$name$who · ${n.frames} frames · ${n.channels.size} channels · $span", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold,
        fontSize = d.sp(10f), letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** Everything decoded from one device, field by field, with MAP when it has a position. */
@Composable
private fun MeshDetail(dev: MeshDevice, who: MeterWho, accent: Color, modifier: Modifier, onMap: (() -> Unit)?, onCards: (() -> Unit)?, onClose: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(14f))
    val scroll = rememberScrollState()
    val kind = "${who.owner.uppercase()} · ${who.what.uppercase()}"
    Column(modifier.fillMaxWidth().clip(shape).background(Palette.panel.copy(alpha = 0.94f))
        .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.16f), Palette.panel)))
        .border(1.5.dp, accent.copy(alpha = 0.8f), shape).scrollGlow(scroll).verticalScroll(scroll).padding(d.dp(11f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Text(dev.label, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f))
            Text(kind, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 2.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (onMap != null) ToggleBox("MAP", false, accent, Modifier.fillMaxHeight()) { onMap() }
            if (onCards != null) ToggleBox("CARDS", false, accent, Modifier.fillMaxHeight()) { onCards() }
            ToggleBox("✕", false, accent, Modifier.fillMaxHeight()) { onClose() }
        }
        val iv = dev.intervals
        if (iv != null) Column(Modifier.fillMaxWidth().padding(bottom = d.dp(2f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            Text("INTERVAL HISTORY", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            Text(dev.intervalNote, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9f))
            MeterBars(iv, accent, Modifier.fillMaxWidth().height(d.dp(70f)))
        }
        SelectionContainer {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                FieldGrid(dev.fields.map { it.name to Units.fmtText(it.value) }, labelWidth = 96f, minColumn = 220f)
                if (dev.net == MeshDecoder.GRIDSTREAM && dev.wanVotes.size > 1) {
                    Text("position heard ${dev.wanVotes.values.maxOrNull() ?: 0}× of ${dev.wanVotes.values.sum()} beacons (the most-heard one is shown)",
                        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                }
            }
        }
    }
}

/**
 * One device, live, in its network's color: who owns it and what it is first, then its reading (or the most useful
 * thing it does send), where its last hops landed across the span or its interval history, its signal, and a tag
 * naming its network. The card lights up as each frame arrives.
 */
@Composable
private fun MeshDeviceCard(dev: MeshDevice, who: MeterWho, accent: Color, centerHz: Long, rate: Int, now: Long, selected: Boolean, onClick: () -> Unit) {
    val d = rememberDims()
    val age = if (dev.lastMs > 0) (now - dev.lastMs) / 1000.0 else 1e9
    val flash = max(0.0, 1 - age / 0.7).toFloat()
    // bursty senders go quiet for a while between bursts: a device stays lit for a minute, and once found it stays
    // on the board, dimmed only a little
    val live = age < 60
    val shape = RoundedCornerShape(d.dp(14f))
    val ert = dev.net == MeshDecoder.ERT
    val gs = dev.net == MeshDecoder.GRIDSTREAM
    val fn = dev.net == MeshDecoder.FLEXNET
    // the big number: the reading where the meter sends one, else the most useful thing it does send
    val big: String; val unit: String; val small: String
    if (ert) {
        val u = dev.unit; val up = jsRound((dev.cons - dev.consFirst) * 1000) / 1000
        if (dev.cons < 0) { big = "--"; unit = ""; small = "NO READING IN ITS FRAMES" }
        else { big = jsStr(dev.cons); unit = u; small = if (up > 0) "+${jsStr(up)}${if (u.isNotEmpty()) " $u" else ""} SINCE FIRST HEARD" else if (u.isNotEmpty()) "READING" else "ON THE DIAL" }
    } else if (gs) {
        val up = dev.uptimeAt(now)
        if (up >= 0) {
            val days = up / 86400
            val since = java.util.Date(now - up * 1000L)
            val day = java.text.SimpleDateFormat("MMM d", java.util.Locale.US).format(since).uppercase()
            val time = if (days < 1) " " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(since) else ""
            if (days >= 1) { big = "$days"; unit = if (days == 1) "day" else "days" } else { big = "${up / 3600}"; unit = "h" }
            small = "WITH POWER · SINCE $day$time"
        } else { big = "${dev.frames}"; unit = if (dev.frames == 1) "frame" else "frames"; small = "ON THE MESH · USAGE IS SENT ENCRYPTED" }
    } else if (fn) {
        big = "${dev.fnMessages}"; unit = "messages"; small = "${dev.frames} FRAMES · ${dev.fnHeaders} HEADERS"
    } else {
        big = "${dev.frames}"; unit = if (dev.frames == 1) "frame" else "frames"; small = "%.1f A SECOND · READINGS NOT IN THE CLEAR".format(dev.perSecond())
    }
    Column(Modifier.fillMaxWidth().alpha(if (live) 1f else 0.8f).clip(shape)
        .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.10f + 0.14f * flash), Palette.panel)))
        .drawBehind { drawRect(accent, size = Size(4.dp.toPx(), size.height)) }
        .border(if (selected) 2.5.dp else (1 + 1.4f * flash).dp, accent.copy(alpha = if (selected) 1f else 0.22f + 0.7f * flash), shape)
        .clickable { onClick() }.padding(start = d.dp(15f), end = d.dp(11f), top = d.dp(11f), bottom = d.dp(11f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        // who and what
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(1f))) {
                Text(who.owner, color = Palette.ink, fontWeight = FontWeight.Bold, fontFamily = Mono, fontSize = d.sp(15f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row {
                    Text("${who.what} · ", color = Palette.ink.copy(alpha = 0.8f), fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1)
                    Text(dev.label, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(Modifier.padding(top = d.dp(3f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                Box(Modifier.size(d.dp(8f) * (1 + 0.5f * flash)).background(if (live) Palette.ok else Palette.muted, CircleShape))
                Text(when { live -> "LIVE"; dev.lastMs == 0L -> "HEARD OF"; age < 120 -> "${age.toInt()} s ago"; else -> "${(age / 60).toInt()} min ago" },
                    color = if (live) Palette.ok else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            }
        }
        // the big number
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Text(big, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(22f))
            if (unit.isNotEmpty()) Text(unit, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.padding(bottom = d.dp(3f)))
            Text(small, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp, maxLines = 2,
                modifier = Modifier.weight(1f).padding(bottom = d.dp(3f)))
        }
        if (!ert) HopTrail(dev, accent, centerHz, rate, now, Modifier.fillMaxWidth().height(d.dp(46f)))
        val iv = dev.intervals
        if (ert && iv != null) MeterBars(iv, accent, Modifier.fillMaxWidth().height(d.dp(34f)))
        else if (ert) ConsSpark(dev, accent, Modifier.fillMaxWidth().height(d.dp(34f))) else if (dev.snr.size >= 2) SnrSpark(dev, accent, Modifier.fillMaxWidth().height(d.dp(24f)))
        // the network tag
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Row(Modifier.weight(1f, fill = false).clip(RoundedCornerShape(50)).background(accent.copy(alpha = 0.14f)).padding(horizontal = d.dp(8f), vertical = d.dp(3f)),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                Box(Modifier.size(d.dp(6f)).background(accent, CircleShape))
                Text(who.netLabel.uppercase(), color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (dev.lat != null) Text("ON THE MAP", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
        }
    }
}

/** Each recent hop at its frequency across the span; time runs down the strip, joined by a faint path. */
@Composable
private fun HopTrail(dev: MeshDevice, accent: Color, centerHz: Long, rate: Int, now: Long, modifier: Modifier) {
    val back = Palette.paper; val grid = Palette.line
    Canvas(modifier) {
        val w = size.width; val h = size.height
        drawRoundRect(back.copy(alpha = 0.55f), cornerRadius = CornerRadius(6.dp.toPx()))
        for (k in 1 until 8) { val x = w * k / 8; drawLine(grid.copy(alpha = 0.35f), Offset(x, 2f), Offset(x, h - 2f), 0.5.dp.toPx()) }
        val hops = dev.hops; val n = hops.size
        if (n == 0) return@Canvas
        val lo = centerHz - rate / 2.0; val span = max(rate, 1).toDouble()
        val pts = hops.mapIndexed { i, hp ->
            val fx = ((hp.hz - lo) / span).coerceIn(0.0, 1.0).toFloat()
            val y = if (n == 1) h / 2 else 4f + (h - 8f) * i / (n - 1)
            Offset(w * fx, y)
        }
        val path = Path().apply { moveTo(pts[0].x, pts[0].y); for (p in pts.drop(1)) lineTo(p.x, p.y) }
        drawPath(path, accent.copy(alpha = 0.22f), style = Stroke(1.dp.toPx()))
        for ((i, p) in pts.withIndex()) {
            val a = 0.15f + 0.85f * (i + 1) / n
            drawCircle(accent.copy(alpha = a), (if (i == n - 1) 3.6f else 2.2f).dp.toPx(), p)
        }
        val fresh = max(0f, 1 - (now - dev.lastMs) / 900f)
        val r = (4 + 9 * (1 - fresh)).dp.toPx()
        drawCircle(accent.copy(alpha = 0.8f * fresh), r, pts.last(), style = Stroke(1.5.dp.toPx()))
    }
}

/** A Gridstream utility as "Oncor (Dallas TX)": the card shows the name alone. */
private val UTILITY_PLACE = Regex(" \\(.*\\)$")

/** An interval history as bars, newest at the left as the meter sends it. */
@Composable
private fun MeterBars(v: List<Int>, accent: Color, modifier: Modifier) {
    val back = Palette.paper
    Canvas(modifier) {
        val w = size.width; val h = size.height
        drawRoundRect(back.copy(alpha = 0.55f), cornerRadius = CornerRadius(6.dp.toPx()))
        val n = v.size
        if (n == 0) return@Canvas
        val top = max(1, v.max()).toFloat(); val bw = w / n
        for ((i, x) in v.withIndex()) {
            val bh = h * x / top
            drawRect(accent.copy(alpha = 0.75f), Offset(i * bw + 0.5f, h - bh), androidx.compose.ui.geometry.Size(max(0.5f, bw - 1), bh))
        }
    }
}

/** A meter's register across its readings, as a rising line. */
@Composable
private fun ConsSpark(dev: MeshDevice, accent: Color, modifier: Modifier) {
    val v = dev.consHistory
    if (v.size < 2) {
        Box(modifier, contentAlignment = Alignment.CenterStart) {
            Text("waiting for the next reading", color = Palette.ink.copy(alpha = 0.6f), fontFamily = Mono, fontSize = 9.sp)
        }
        return
    }
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val lo = v.min(); val hi = v.max(); val span = if (hi > lo) hi - lo else 1.0
        val pts = v.mapIndexed { i, c -> Offset(w * i / (v.size - 1), h - h * ((c - lo) / span).toFloat()) }
        val path = Path().apply { moveTo(pts[0].x, pts[0].y); for (p in pts.drop(1)) lineTo(p.x, p.y) }
        drawPath(path, accent.copy(alpha = 0.9f), style = Stroke(1.6.dp.toPx()))
        for (p in pts) drawCircle(accent, 2.dp.toPx(), p)
    }
}

/** Signal of the recent frames, as a filled line. */
@Composable
private fun SnrSpark(dev: MeshDevice, accent: Color, modifier: Modifier) {
    val v = dev.snr
    Box(modifier) {
        if (v.size >= 2) Canvas(Modifier.fillMaxSize()) {
            val lo = (v.min() - 3).toDouble(); val hi = (v.max() + 3).toDouble()
            val w = size.width; val h = size.height
            val pts = v.mapIndexed { i, s -> Offset(w * i / (v.size - 1), h - h * ((s - lo) / max(hi - lo, 1.0)).toFloat()) }
            val line = Path().apply { moveTo(pts[0].x, pts[0].y); for (p in pts.drop(1)) lineTo(p.x, p.y) }
            val fill = Path().apply { addPath(line); lineTo(w, h); lineTo(0f, h); close() }
            drawPath(fill, Brush.verticalGradient(listOf(accent.copy(alpha = 0.35f), accent.copy(alpha = 0.02f)), 0f, h))
            drawPath(line, accent.copy(alpha = 0.9f), style = Stroke(1.4.dp.toPx()))
        }
        if (v.size >= 2) Text("+${v.last()} dB", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 9.sp,
            modifier = Modifier.align(Alignment.TopEnd))
    }
}
