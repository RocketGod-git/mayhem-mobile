package com.rocketgod.mayhem.ui

import com.rocketgod.mayhem.core.Units
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import com.rocketgod.mayhem.core.fleet.SmartNet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import com.rocketgod.mayhem.core.DispatchRec
import com.rocketgod.mayhem.core.fleet.DispatchRecs
import com.rocketgod.mayhem.core.fleet.RecRow
import com.rocketgod.mayhem.core.fleet.TgNames
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.Dispatch
import com.rocketgod.mayhem.core.fleet.tea1InitKeyRegister
import com.rocketgod.mayhem.core.Geo
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.Saves
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.fleet.CallRow
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.lerp
import com.rocketgod.mayhem.core.fleet.DispatchWho
import com.rocketgod.mayhem.core.fleet.CarrierRow
import com.rocketgod.mayhem.core.fleet.DispatchView
import com.rocketgod.mayhem.core.fleet.Lock
import com.rocketgod.mayhem.core.fleet.TgPrefs
import com.rocketgod.mayhem.core.fleet.UnitRow
import com.rocketgod.mayhem.core.fleet.FleetBands
import com.rocketgod.mayhem.core.fleet.FleetCustom
import com.rocketgod.mayhem.core.fleet.ForceProto
import com.rocketgod.mayhem.core.fleet.Agencies
import com.rocketgod.mayhem.core.fleet.AgencyGroup
import com.rocketgod.mayhem.core.fleet.AgencyLabel
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.atlas.AgencyHit
import com.rocketgod.mayhem.core.atlas.agencyKindChip
import com.rocketgod.mayhem.core.atlas.agencyKindText
import com.rocketgod.mayhem.core.fleet.FleetProcessor
import com.rocketgod.mayhem.core.fleet.FleetSnap
import com.rocketgod.mayhem.core.fleet.GrantRow
import com.rocketgod.mayhem.core.fleet.Iden
import com.rocketgod.mayhem.core.fleet.SiteRow
import com.rocketgod.mayhem.core.fleet.SystemRow
import com.rocketgod.mayhem.core.fleet.TrailPt
import com.rocketgod.mayhem.core.fleet.hx
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One color per system, used on the cards, the map, the feed and the frequency list. */
private val FLEET_COLORS = listOf(0xFF4C8DFF, 0xFFFFAF00, 0xFF3DDC84, 0xFFFF5BD2, 0xFF00D5FF, 0xFFFF7A45, 0xFFB18CFF, 0xFFE8E14A, 0xFFFF5B52, 0xFF52FFB8).map { Color(it) }
private val VIEWS = listOf("SYSTEMS", "CALLS", "MAP", "GRANTS", "FREQS", "LOG", "TALKGROUPS", "RECORDED")
private const val V_SYSTEMS = 0
private const val V_CALLS = 1
private const val V_MAP = 2
private const val V_GRANTS = 3
private const val V_FREQS = 4
private const val V_LOG = 5
/** The talkgroup grid: ALL, and a tile per talkgroup that a tap follows. The first view. */
private const val V_TGS = 6
/** The calls REC kept: shown only while REC is on or recordings exist, after the other tabs. */
private const val V_REC = 7
/** On a wide screen the map has the big pane, so it is not a tab. */
private val WIDE_VIEWS = listOf(V_TGS, V_SYSTEMS, V_CALLS, V_GRANTS, V_FREQS, V_LOG, V_REC)

private fun mhz(hz: Long, d: Int = 5): String = if (hz > 0) "%.${d}f".format(java.util.Locale.US, hz / 1e6) else "-"
private fun mhz(hz: Double, d: Int = 5): String = if (hz > 0) "%.${d}f".format(java.util.Locale.US, hz / 1e6) else "-"
/** How long ago, short; "" for a time never stamped, never a negative or nonsense time. */
private fun flAgo(ms: Long): String = DispatchWho.ago(ms)
private fun flAgoText(ms: Long): String = DispatchWho.agoText(ms)
/** The family color of public safety (the agency line of a public safety call). */
private val FAM_SAFETY = Color(0xFFFF6B5E)
private fun flClock(ms: Long): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
/** A date and time on the device's clock, for recorded calls. */
private fun flDate(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
/** A time in UTC, for a recorded call's detail. */
private fun flUtc(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(ms))
/** A recorded call's time: the clock when it was today, else the date with it. */
private fun flWhen(ms: Long, now: Long): String = if (flDate(ms).take(10) == flDate(now).take(10)) flClock(ms) else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(ms))
private fun liveCarriers(s: FleetSnap, now: Long) = s.carriers.filter { it.hz > s.spanLo && it.hz < s.spanHi && now - it.lastMs < 4_000 }
/** A call's length as m:ss. */
private fun flDur(ms: Long): String { val t = max(0L, Math.round(ms / 1000.0)); return "${t / 60}:${(t % 60).toString().padStart(2, '0')}" }
/** The talkgroup key the preferences use ("sys/tg", "sys/uN" for a unit). */
private fun dispatchKey(c: CallRow) = if (c.group) "${c.sys}/${c.tg}" else "${c.sys}/u${c.tg}"
/** What tapping a call's talkgroup opens. */
/** What a tap on a call opens: its talkgroup (or the unit it called); with no talkgroup known, the talking unit, else its
 *  system. */
private fun dispatchSel(c: CallRow) = when {
    c.tg != 0 -> if (c.group) "tg:${dispatchKey(c)}" else "unit:${c.sys}/${c.tg}"
    c.src != 0 && c.sys.isNotEmpty() -> "unit:${c.sys}/${c.src}"
    else -> "sys:${c.sys}"
}
/** Why a call has no audio, in a few words, or "" when it has some. */
private fun dispatchAudioNote(c: CallRow, codecs: List<String>): String = when {
    c.encrypted -> "encrypted, no audio"
    c.audioMs > 0 -> ""
    c.decoded >= 10 && c.badFrames > 0.5 * c.decoded -> "weak signal"
    c.sec == "unknown" && c.voiceMs > 0 -> "no voice decoded yet"
    c.codec == "provoice" -> "ProVoice, digital voice that is not decoded"
    c.codec !in codecs -> if (c.codec == "imbe") "no audio yet, the P25 full-rate vocoder is not built" else if (c.codec == "tetra") "no audio yet, the TETRA codec is not built" else "no audio yet, the half-rate vocoder for ${if (c.proto == "DMR") "DMR" else "Phase 2"} is not built"
    c.voiceMs > 0 -> ""
    else -> "voice channel not heard"
}
/** The level of the call heard, 0 to 1, from the processor's level reports. */
private fun dispatchVuFrac(vu: FleetProcessor.VuLevel, key: String): Float = if (vu.key == key) ((vu.db + 60) / 54f).coerceIn(0f, 1f) else 0f

/**
 * Dispatch: trunked radio systems and their calls, receive only. P25, DMR, TETRA and NXDN: every carrier in the span is
 * found and the live ones decoded at once. The calls on the air stack on top (emergencies first, then the call heard),
 * with the now-playing bar over them. SYSTEMS groups what is heard by trunk (each system in its own color everywhere),
 * CALLS is the log with replay, MAP puts the units that report a position where they say they are, GRANTS is the live
 * feed with per-talkgroup activity, FREQS every carrier in the span, LOG every decoded block. A tap opens all it carried.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun FleetScreen(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val live by Apps.fleet.snap.collectAsState()
    val band by Apps.fleetBand.collectAsState()
    val scan by Apps.fleetScan.collectAsState()
    val logSnap by Apps.fleetLog.snapshot.collectAsState()
    val fix by Geo.fix.collectAsState()
    val kind by Radio.kind.collectAsState()
    val rate by SdrEngine.rateHz.collectAsState()
    val prefs by Dispatch.prefs.collectAsState()
    val lock by Dispatch.lock.collectAsState()
    val audioOn by Dispatch.audioOn.collectAsState()
    val gain by Dispatch.gain.collectAsState()
    val following by Dispatch.following.collectAsState()
    val vu by Apps.fleet.vu.collectAsState()
    val recOn by DispatchRec.on.collectAsState()
    val recRows by DispatchRec.rows.collectAsState()
    val recStatus by DispatchRec.status.collectAsState()
    // a name set or imported redraws every talkgroup
    @Suppress("UNUSED_VARIABLE") val namesVersion by TgNames.version.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    var view by rememberSaveable { mutableIntStateOf(V_TGS) }
    /** What is open for its details: "unit:<key>", "tg:<key>", "sys:<key>" or "car:<key>". */
    var sel by rememberSaveable { mutableStateOf<String?>(null) }
    var held by remember { mutableStateOf<FleetSnap?>(null) }
    var full by remember { mutableStateOf(false) }
    var focusKey by remember { mutableIntStateOf(0) }
    /** Bumped when something asks for the map on a phone: the page scrolls to it. */
    var jumpMap by remember { mutableIntStateOf(0) }
    var focusAt by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var keysOpen by remember { mutableStateOf(false) }
    /** A wide screen's tabs region: its height in dp when dragged (0 = as tall as the waterfall, remembered) and whether it fills the column. */
    val flPrefs = remember { ctx.getSharedPreferences("mayhem", android.content.Context.MODE_PRIVATE) }
    var botH by remember { mutableStateOf(flPrefs.getFloat(K_BOT_H, 0f)) }
    var botFull by remember { mutableStateOf(false) }
    fun saveBotH(v: Float) { flPrefs.edit().putFloat(K_BOT_H, v).apply() }
    // a key an auto-crack recovered: persist it and show it in the dialog
    val recovered by Apps.fleet.recovered.collectAsState()
    LaunchedEffect(recovered) { recovered?.let { Dispatch.onRecovered(it.first, it.second) } }
    if (keysOpen) KeysDialog(accent) { keysOpen = false }
    var rangesOpen by remember { mutableStateOf(false) }
    var forceOpen by remember { mutableStateOf(false) }
    val custom by Apps.fleetCustom.collectAsState()
    val force by Apps.fleetForce.collectAsState()
    if (rangesOpen) RangesDialog(accent) { rangesOpen = false }
    if (forceOpen) ForceDialog(accent, force?.hz ?: live?.centerHz ?: scan.windows.getOrNull(scan.idx)?.hz ?: 0L) { forceOpen = false }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(250); value = System.currentTimeMillis() } }.value
    LaunchedEffect(Unit) { Geo.start(ctx) }
    LaunchedEffect(fix) { Apps.fleetRef(fix) }
    // the band scan, AUTO, the lock and the follow run while the screen is up
    LaunchedEffect(Unit) { while (true) { delay(500); Apps.fleetTick(System.currentTimeMillis()); DispatchRec.tick(System.currentTimeMillis()) } }
    // what was heard is kept on the phone when the screen goes
    DisposableEffect(Unit) { onDispose { Dispatch.saveKnown() } }
    val s = held ?: live
    // agencies: each system's from the atlas near the listener (none with no position or no atlas), and the list grouped
    val atlas by Atlas.data.collectAsState()
    val agencyVer by Agencies.version.collectAsState()
    val collapsed by Dispatch.collapsed.collectAsState()
    val agencyPos = fix ?: Geo.lastKnownPos()
    val agencies = remember(s, atlas, agencyVer, agencyPos) { s?.let { Agencies.labels(it.systems, atlas, agencyPos) } ?: emptyMap() }
    val sysRows = remember(s, agencies) { s?.let { Agencies.grouped(it.systems, agencies) } ?: emptyList() }
    val colorOf: (String) -> Color = { key -> s?.systems?.firstOrNull { it.key == key }?.let { FLEET_COLORS[it.color % FLEET_COLORS.size] } ?: Palette.muted }
    val me = fix ?: Geo.lastKnownPos()
    val pins = s?.units.orEmpty().filter { it.lat != null && it.lon != null }
    // the units of calls on the air pulse on the map while they talk; old positions fade
    val talking = s?.calls.orEmpty().filter { it.onAir && it.pos != null && !it.outside }.map { "${it.sys}/${it.pos!!.unit}" }.toSet()
    val mapItems = pins.map {
        val age = now - it.posMs
        GeoItem(it.key, it.lat!!, it.lon!!, "${it.id}", GeoItem.Kind.STATION, color = colorOf(it.sys).toArgb(), pulse = it.key in talking,
            alpha = if (it.key in talking) 1f else if (age > 3_600_000) 0.35f else if (age > 600_000) 0.6f else 1f)
    }
    val trails = s?.units.orEmpty().filter { it.trail.size > 1 }.map { u -> GeoShape(u.key, u.trail.map { it.lat to it.lon }, true, colorOf(u.sys).toArgb(), sel = sel == "unit:${u.key}") }
    val wf = waterfallOn(MayhemApp.FLEET, phoneDefault = false)
    val wide = d.wide
    LaunchedEffect(wide) { if (wide) { if (view == V_MAP) view = V_TGS; full = false } }
    val tiles = s?.let { DispatchView.tgTiles(it.tgs, it.calls, prefs, now) } ?: emptyList()
    val flBottom = flWideBottom(LocalConfiguration.current.screenHeightDp)
    // RECORDED only while REC is on or something was recorded: never clutter otherwise
    val showRec = recOn || recRows.isNotEmpty()
    val tabs = (if (wide) WIDE_VIEWS else VIEWS.indices.toList()).filter { it != V_REC || showRec }
    LaunchedEffect(showRec) { if (!showRec && view == V_REC) view = V_TGS }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, containerColor = Palette.surface, textContentColor = Palette.ink,
        text = { Text("Delete all ${recRows.size} recorded calls? Export first to keep them.", fontFamily = Mono) },
        confirmButton = { TextButton(onClick = { DispatchRec.clear(); confirmClear = false; if (sel?.startsWith("rec:") == true) sel = null }) { Text("DELETE ALL", color = Palette.danger, fontFamily = Mono) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("KEEP", color = Palette.muted, fontFamily = Mono) } })

    fun pick(k: String) { sel = if (sel == k) null else k }
    fun export() {
        val (csv, json) = Apps.fleet.exportAll(); val stamp = Saves.stamp()
        val a = Saves.toDownloads(ctx, "dispatch-log-$stamp.csv", "text/csv", csv.toByteArray())
        val b = Saves.toDownloads(ctx, "dispatch-tables-$stamp.json", "application/json", json.toByteArray())
        Toast.makeText(ctx, if (a != null && b != null) "saved $a and $b" else "could not save", Toast.LENGTH_LONG).show()
    }
    /** Shows a call's position on the map: the map view on a phone, centered there, the unit picked when there is one. */
    fun goTo(lat: Double, lon: Double, unitKey: String) {
        if (!wide) { view = V_MAP; jumpMap++ }
        if (unitKey.isNotEmpty() && s?.units?.any { it.key == unitKey } == true) sel = "unit:$unitKey"
        focusAt = lat to lon; focusKey++
    }
    fun lockFor(sys: String, site: String = "") { Dispatch.lockFor(sys, site)?.let { Dispatch.setLock(it) } }
    val who = remember(s, atlas, agencyVer, agencyPos, agencies) {
        DispatchWho(s, { k -> agencies[k]?.hits ?: emptyList() },
            { hz -> if (agencyPos == null || atlas.empty) emptyList() else atlas.at(hz, agencyPos.first, agencyPos.second) }, { Agencies.pin(it) }, { Agencies.name(it) })
    }
    val acts = DispatchActs(::pick, { k, key -> Dispatch.pref(k, key) }, { Dispatch.replay(it) }, ::goTo, ::lockFor, { Dispatch.setLock(null) }, who)
    /** The systems list as items: an agency's header, then its cards unless it is folded shut. Returns how many items. */
    fun LazyListScope.systemItems(p: String, s: FleetSnap): Int {
        var n = 0
        for (r in sysRows) when (r) {
            is AgencyGroup -> {
                item(key = "$p:ag:${r.key}") { AgencyHead(r, s, r.key in collapsed, accent) { Dispatch.toggleCollapsed(r.key) } }; n++
                if (r.key !in collapsed) { items(r.systems, key = { "$p:${it.key}" }) { x -> SystemCard(x, s, now, sel == "sys:${x.key}", lock, colorOf, acts, agencies[x.key]) }; n += r.systems.size }
            }
            is SystemRow -> { item(key = "$p:${r.key}") { SystemCard(r, s, now, sel == "sys:${r.key}", lock, colorOf, acts, agencies[r.key]) }; n++ }
        }
        return n
    }
    /** EXPORT of RECORDED: one zip (calls.csv and the .wav files) to the share sheet. */
    fun exportRec() {
        if (recRows.isEmpty()) { DispatchRec.note("nothing recorded to export yet"); return }
        DispatchRec.export { f ->
            if (f == null) return@export
            runCatching {
                val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".logs", f)
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/zip"; putExtra(android.content.Intent.EXTRA_STREAM, uri); putExtra(android.content.Intent.EXTRA_SUBJECT, f.name)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(android.content.Intent.createChooser(send, "Export the recorded calls").apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) })
            }.onFailure { DispatchRec.note("could not export") }
        }
    }
    /** The RECORDED view as items of a scroll: the header with EXPORT and CLEAR, then the calls, newest first. */
    fun LazyListScope.recItems(p: String) {
        item(key = "$p:sum") { RecHead(recRows, accent, ::exportRec) { if (recRows.isNotEmpty()) confirmClear = true } }
        if (recStatus.startsWith("REC turned off")) item(key = "$p:note") { RecStatus(recStatus) }
        if (recRows.isEmpty()) item(key = "$p:none") { FlDim(if (recOn) "REC is on, every call heard is kept here when it ends, with its audio when it is clear" else "nothing recorded") }
        else items(recRows, key = { "$p:${it.id}" }) { r -> RecLine(r, now, if (r.sys.isNotEmpty()) colorOf(r.sys) else Palette.muted, sel == "rec:${r.id}", acts) }
    }

    @Composable
    fun switcher(withFull: Boolean, modifier: Modifier = Modifier, actions: Boolean = true, trailing: (@Composable () -> Unit)? = null, onTab: () -> Unit = {}) {
        val counts = listOf("${s?.systems?.size ?: 0}", "${s?.calls?.size ?: 0}", "${pins.size}", "${s?.grants?.size ?: 0}", "${s?.let { liveCarriers(it, now).size } ?: 0}", "${logSnap.total}", "${tiles.size}", "${recRows.size}")
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalAlignment = Alignment.Top) {
            FlSeg(tabs.map { if (it == V_LOG) VIEWS[it] else "${VIEWS[it]} ${counts[it]}" }, tabs.indexOf(view), accent, Modifier.weight(1f)) {
                view = tabs[it]
                // a tab is a new view: an open card closes, so what the tab shows is what is on screen
                if (wide) sel = null
                onTab()
            }
            if (actions) {
                ToggleBox("EXPORT", false, accent) { export() }
                ToggleBox(if (held != null) "RESUME" else "PAUSE", held != null, accent) { held = if (held == null) live else null }
                IconBox(ClearIcon, "Clear") { Apps.fleet.clear(); Apps.fleetLog.clear(); Dispatch.forget(); held = null; sel = null }
                if (withFull && !wide) IconBox(FullscreenIcon, "Full screen") { full = true }
            }
            trailing?.invoke()
        }
    }

    @Composable
    fun fleetMap(modifier: Modifier, page: androidx.compose.foundation.lazy.LazyListState? = null) {
        Box(modifier) {
            val pu = pins.firstOrNull { "unit:${it.key}" == sel }
            GeoMapView(mapItems, accent, Modifier.fillMaxSize().panel(), home = fix, selected = pu?.key, layers = GeoLayers(shapes = trails),
                // on the phone page one finger scrolls past the map, two move it
                twoFinger = page != null,
                start = remember { mapStart(Geo.fix.value) }, focus = focusAt ?: pu?.let { it.lat!! to it.lon!! }, focusKey = focusKey, steady = true, fitPins = true, declutter = true,
                fallback = { Geo.fix.value ?: Geo.lastKnownPos() ?: Geo.zoneGuess() },
                // unit reports carry only the low bits of a position: with no position of our own, the region on the map resolves them
                onDragEnd = { lat, lon -> if (Geo.fix.value == null && Geo.lastKnownPos() == null) Apps.fleet.setRef(lat, lon) }) { pick("unit:$it") }
            if (pins.isEmpty()) Text(if (s != null && s.units.any { it.posMs > 0 } && !s.ref) "unit positions need a region, drag the map to your area" else "no unit positions on the air yet",
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.align(Alignment.BottomStart).padding(d.dp(10f)))
        }
    }

    @Composable
    fun detail(modifier: Modifier, inline: Boolean = false) {
        if (s != null && sel != null) {
            FleetCard(s, sel!!, now, if (wide) V_MAP else view, wide, prefs, me, colorOf, acts, modifier, inline,
                onMap = { if (!wide) { view = V_MAP; jumpMap++ }; focusAt = null; focusKey++ }) { sel = null }
        }
    }

    @Composable
    fun onAir(modifier: Modifier) {
        if (s == null || view == V_LOG) return
        OnAirStack(s, now, if (view == V_MAP && !wide) 2 else 4, audioOn, following?.key, me, vu, prefs, lock, colorOf, acts, modifier)
    }

    @Composable
    fun stage(modifier: Modifier) {
        Box(modifier) {
            val gap = Arrangement.spacedBy(d.dp(8f))
            when (view) {
                V_TGS -> LazyColumn(Modifier.fillMaxSize()) { item(key = "tgs") { TgGrid(tiles, s, prefs.hold, colorOf, accent, acts) } }
                V_SYSTEMS -> if (s == null || s.systems.isEmpty()) EmptyState("fleet", Modifier.fillMaxSize().panel(), accent)
                    // two to a row where the column holds them
                    else LazyVerticalGrid(GridCells.Adaptive(d.dp(if (wide) 330f else 600f)), Modifier.fillMaxSize(), verticalArrangement = gap, horizontalArrangement = gap) {
                        for (r in sysRows) when (r) {
                            is AgencyGroup -> {
                                item(key = "ag:${r.key}", span = { GridItemSpan(maxLineSpan) }) { AgencyHead(r, s, r.key in collapsed, accent) { Dispatch.toggleCollapsed(r.key) } }
                                if (r.key !in collapsed) items(r.systems, key = { it.key }) { x -> SystemCard(x, s, now, sel == "sys:${x.key}", lock, colorOf, acts, agencies[x.key]) }
                            }
                            is SystemRow -> item(key = r.key) { SystemCard(r, s, now, sel == "sys:${r.key}", lock, colorOf, acts, agencies[r.key]) }
                        }
                    }
                V_CALLS -> if (s == null) EmptyState("fleet", Modifier.fillMaxSize().panel(), accent) else CallsList(s, now, me, colorOf, acts, Modifier.fillMaxSize())
                V_MAP -> fleetMap(Modifier.fillMaxSize())
                V_GRANTS -> if (s == null) EmptyState("fleet", Modifier.fillMaxSize().panel(), accent) else LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                    item(key = "bars") { TgBars(s, now, colorOf, ::pick) }
                    if (s.grants.isEmpty()) item(key = "none") { FlDim("no grants yet · a quiet system may go minutes between calls") }
                    items(s.grants, key = { "${it.sys}|${it.tg}|${it.group}|${it.ch}|${it.ms}" }) { g -> GrantLine(g, now, colorOf(g.sys), ::pick) }
                }
                V_FREQS -> if (s == null || s.carriers.none { now - it.lastMs < 600_000 }) FlDim("no carriers found yet", Modifier.fillMaxSize())
                    else LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                        items(s.carriers.filter { now - it.lastMs < 600_000 }, key = { it.key }) { c -> FreqLine(c, s, now, sel == "car:${c.key}", if (c.sys.isNotEmpty()) colorOf(c.sys) else Color.Transparent, ::pick) }
                    }
                V_REC -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) { recItems("rec") }
                else -> LogList(logSnap.lines, Modifier.fillMaxSize(), empty = "watching for control channels…", total = logSnap.total, accent = accent)
            }
            if (!wide) detail(Modifier.align(Alignment.BottomCenter).padding(d.dp(6f)))
        }
    }

    /** What the wide column's tab shows, as items of the column's one scroll. */
    fun LazyListScope.wideStage(s: FleetSnap?, view: Int, tiles: List<DispatchView.TgTile>, now: Long) {
        if (view == V_REC) { recItems("rec"); return }
        if (s == null) { item(key = "none") { EmptyState("fleet", Modifier.fillMaxWidth().height(d.dp(280f)).panel(), accent) }; return }
        when (view) {
            V_TGS -> item(key = "tgs") { TgGrid(tiles, s, prefs.hold, colorOf, accent, acts) }
            V_SYSTEMS -> if (s.systems.isEmpty()) item(key = "sys:none") { EmptyState("fleet", Modifier.fillMaxWidth().height(d.dp(280f)).panel(), accent) }
                else systemItems("sys", s)
            V_CALLS -> if (s.calls.isEmpty()) item(key = "calls:none") { FlDim("no calls yet · each voice grant and each transmission heard is logged here") }
                else {
                    val ended = s.calls.filter { !it.onAir && it.kind == "call" }
                    item(key = "calls:sum") { FlDim("${ended.size} recent calls · ${flDur(ended.sumOf { it.endMs - it.startMs })} on the air${if (s.codecs.isNotEmpty()) " · audio kept in memory for replay, up to 2 min a call" else ""}") }
                    items(s.calls, key = { "calls:${it.key}" }) { c -> CallLine(c, now, me, if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted, acts) }
                }
            V_GRANTS -> {
                item(key = "grants:bars") { TgBars(s, now, colorOf, ::pick) }
                if (s.grants.isEmpty()) item(key = "grants:none") { FlDim("no grants yet · a quiet system may go minutes between calls") }
                else items(s.grants, key = { "grants:${it.sys}|${it.tg}|${it.group}|${it.ch}|${it.ms}" }) { g -> GrantLine(g, now, colorOf(g.sys), ::pick) }
            }
            V_FREQS -> {
                val cars = s.carriers.filter { now - it.lastMs < 600_000 }
                if (cars.isEmpty()) item(key = "freqs:none") { FlDim("no carriers found yet") }
                else items(cars, key = { "freqs:${it.key}" }) { c -> FreqLine(c, s, now, sel == "car:${c.key}", if (c.sys.isNotEmpty()) colorOf(c.sys) else Color.Transparent, ::pick) }
            }
            else -> logItems(logSnap.lines, logSnap.total, accent)
        }
    }

    val onAirNow = s?.calls.orEmpty().filter { it.onAir && it.kind == "call" && !it.outside }
    // a frequency put in by hand (digits, keypad, a tap): the radio goes beside it, clear of its spike, the card shows it
    val dialed by Dispatch.dial.collectAsState()
    PacketFrame(accent, Apps.fleetLog, tag = "DISPATCH", title = "TRUNKED DISPATCH · CALLS", roomy = true, waterfall = wf,
        retune = { Dispatch.dialTo(it) }, shownHz = dialed.takeIf { it != 0L },
        widePane = { m -> fleetMap(m) }, paneWaterfall = flBottom,
        onWaterfall = { Apps.setWaterfall(MayhemApp.FLEET, !wf) },
        lamp = {
            if (!radioUp()) NoRadioLamp()
            else if (onAirNow.any { it.emergency }) Lamp("EMERGENCY", Palette.danger, blink = true)
            else if (onAirNow.isNotEmpty()) Lamp("${onAirNow.size} ON AIR", Palette.ok, blink = true)
            else if (s != null && s.systems.isNotEmpty()) Lamp("${s.systems.size} SYSTEM${if (s.systems.size == 1) "" else "S"}", Palette.ok)
            else ListenLamp()
        },
        controls = {
            // AUTO scans every band; a tap on a band picks it or drops it, and only the picked ones are scanned
            val picked = if (band == "AUTO") emptyList() else band.split(',')
            val bands = FleetProcessor.BANDS + custom
            FlSeg(listOf("ALL BANDS") + bands.map { it.label }, -1, accent, Modifier.fillMaxWidth(),
                isOn = { i -> force == null && (if (i == 0) band == "AUTO" else bands[i - 1].id in picked) }) {
                Apps.setFleetBand(if (it == 0) "AUTO" else bands[it - 1].id)
            }
            if (kind != Radio.Kind.RTLSDR) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                RowLabel("SPAN")
                val whys = FleetProcessor.SPANS.map { Radio.rateWhy(it.first) }
                SegBar(FleetProcessor.SPANS.map { it.second }, FleetProcessor.SPANS.indexOfFirst { it.first == rate }, accent, Modifier.weight(1f),
                    tints = whys.map { if (it.isNotEmpty()) Palette.muted.copy(alpha = 0.45f) else null }) { i -> gated(whys[i]) { Apps.setFleetSpan(FleetProcessor.SPANS[i].first) }() }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                val anyKey = prefs.tea1Key >= 0 || prefs.nxdnKey >= 0 || prefs.adp != null || prefs.des != null
                Chip("± RANGES", false, accent) { rangesOpen = true }
                Chip("1 FREQ", force != null, accent) { forceOpen = true }
                Chip("KEYS", anyKey, accent) { keysOpen = true }
            }
        }, body = {
            @Composable
            fun modeRow() = ListenRow(prefs.hold, lock, accent, onAll = { Dispatch.followTalkgroup("") }) { all -> if (all) Dispatch.setLock(null) else if (!Dispatch.lockSomething(sel?.takeIf { it.startsWith("sys:") }?.substringAfter(':')))
                Toast.makeText(ctx, "no system to lock on yet, wait for one to show or lock from its card", Toast.LENGTH_SHORT).show() }
            if (!wide) {
                // the phone: one page that scrolls, nothing hidden behind tabs. The section chips and the now-playing bar
                // stay pinned on top; a chip scrolls to its section, and the chip of the section on screen lights up.
                // The map is always the big size (70% of the screen, 320 to 560 dp)
                val list = rememberLazyListState()
                val scope = rememberCoroutineScope()
                val starts = remember { IntArray(FL_SECTIONS.size) }
                val sections = if (showRec) FL_SECTIONS.size else FL_SECTIONS.size - 1
                val mapH = (LocalConfiguration.current.screenHeightDp * 0.7f).coerceIn(320f, 560f).dp
                val th = with(LocalDensity.current) { d.dp(24f).roundToPx() }
                val counts = listOf(pins.size, tiles.size, s?.systems?.size ?: 0, s?.calls?.count { it.kind == "call" } ?: 0, s?.grants?.size ?: 0,
                    s?.let { liveCarriers(it, now).size } ?: 0, logSnap.total, recRows.size)
                LaunchedEffect(jumpMap) { if (jumpMap > 0) list.animateScrollToItem(starts[0]) }
                // a card opens at the top of the page, under the controls (the chips, the live bar and the head come first)
                LaunchedEffect(sel) { if (sel != null) list.animateScrollToItem(3) }
                val active by remember(sections) { derivedStateOf {
                    val first = list.layoutInfo.visibleItemsInfo.firstOrNull { it.offset + it.size > th }
                    val k = (first?.key as? String)?.substringBefore(':') ?: "map"
                    if (!list.canScrollForward && list.canScrollBackward) sections - 1 else FL_SECTIONS.indexOfFirst { it.first == k }.coerceAtLeast(0)
                } }
                Column(Modifier.fillMaxWidth().weight(1.6f).padding(top = d.dp(8f))) {
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        LazyColumn(Modifier.fillMaxSize(), state = list, verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                            var idx = 0
                            // nothing on the page sticks: the section chips (wrapping, so none hides) and the live bar
                            // scroll with everything else, so they never cover what sits under them (as on the web)
                            item(key = "top:jump") { FlJump(FL_CHIPS.take(sections), counts, active, accent) { i -> scope.launch { list.animateScrollToItem(starts[i]) } } }
                            idx++
                            // the live bar: always one height
                            item(key = "top:live") { LiveBar(s, now, audioOn, prefs.hold, lock, me, vu, colorOf, acts) }
                            idx++
                            item(key = "map:top") {
                                Column(Modifier.fillMaxWidth().padding(top = d.dp(4f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                                    FleetHead(s, scan, now, accent)
                                    modeRow()
                                    if (s != null && s.codecs.isNotEmpty()) AudioRow(audioOn, gain, recOn, accent)
                                    RecStatus(recStatus)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f), Alignment.End)) {
                                        ToggleBox("EXPORT", false, accent) { export() }
                                        ToggleBox(if (held != null) "RESUME" else "PAUSE", held != null, accent) { held = if (held == null) live else null }
                                        IconBox(ClearIcon, "Clear") { Apps.fleet.clear(); Apps.fleetLog.clear(); Dispatch.forget(); held = null; sel = null }
                                        // the tabbed view over the whole screen, as the web app's full-screen button gives
                                        IconBox(FullscreenIcon, "Full screen") { full = true }
                                    }
                                    if (s != null) OnAirStack(s, now, 4, audioOn, following?.key, me, vu, prefs, lock, colorOf, acts, Modifier.fillMaxWidth())
                                }
                            }
                            idx++
                            item(key = "map:card") { detail(Modifier.fillMaxWidth(), inline = true) }; idx++
                            starts[0] = idx; item(key = "map:head") { FlSecHead(FL_SECTIONS[0].second) }; idx++
                            item(key = "map:map") { fleetMap(Modifier.fillMaxWidth().height(mapH), list) }; idx++
                            starts[1] = idx; item(key = "tgs:head") { FlSecHead(FL_SECTIONS[1].second) }; idx++
                            item(key = "tgs:grid") { TgGrid(tiles, s, prefs.hold, colorOf, accent, acts) }; idx++
                            starts[2] = idx; item(key = "sys:head") { FlSecHead(FL_SECTIONS[2].second) }; idx++
                            if (s == null || s.systems.isEmpty()) { item(key = "sys:empty") { EmptyState("fleet", Modifier.fillMaxWidth().height(d.dp(280f)).panel(), accent) }; idx++ }
                            else idx += systemItems("sys", s)
                            starts[3] = idx; item(key = "calls:head") { FlSecHead(FL_SECTIONS[3].second) }; idx++
                            if (s == null || s.calls.isEmpty()) { item(key = "calls:none") { FlDim("no calls yet · each voice grant and each transmission heard is logged here") }; idx++ }
                            else {
                                val ended = s.calls.filter { !it.onAir && it.kind == "call" }
                                item(key = "calls:sum") { FlDim("${ended.size} recent calls · ${flDur(ended.sumOf { it.endMs - it.startMs })} on the air${if (s.codecs.isNotEmpty()) " · audio kept in memory for replay, up to 2 min a call" else ""}") }; idx++
                                items(s.calls, key = { "calls:${it.key}" }) { c -> CallLine(c, now, me, if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted, acts) }; idx += s.calls.size
                            }
                            starts[4] = idx; item(key = "grants:head") { FlSecHead(FL_SECTIONS[4].second) }; idx++
                            if (s != null) { item(key = "grants:bars") { TgBars(s, now, colorOf, ::pick) }; idx++ }
                            if (s == null || s.grants.isEmpty()) { item(key = "grants:none") { FlDim("no grants yet · a quiet system may go minutes between calls") }; idx++ }
                            else { items(s.grants, key = { "grants:${it.sys}|${it.tg}|${it.group}|${it.ch}|${it.ms}" }) { g -> GrantLine(g, now, colorOf(g.sys), ::pick) }; idx += s.grants.size }
                            starts[5] = idx; item(key = "freqs:head") { FlSecHead(FL_SECTIONS[5].second) }; idx++
                            val cars = s?.carriers.orEmpty().filter { now - it.lastMs < 600_000 }
                            if (s == null || cars.isEmpty()) { item(key = "freqs:none") { FlDim("no carriers found yet") }; idx++ }
                            else { items(cars, key = { "freqs:${it.key}" }) { c -> FreqLine(c, s, now, sel == "car:${c.key}", if (c.sys.isNotEmpty()) colorOf(c.sys) else Color.Transparent, ::pick) }; idx += cars.size }
                            starts[6] = idx; item(key = "log:head") { FlSecHead(FL_SECTIONS[6].second) }; idx++
                            // the log is part of the page's one scroll; it keeps its own short line when empty
                            logItems(logSnap.lines, logSnap.total, accent); idx += max(1, logSnap.lines.size)
                            if (showRec) { starts[7] = idx; item(key = "rec:head") { FlSecHead(FL_SECTIONS[7].second) }; recItems("rec") }
                        }
                    }
                }
            } else Column(Modifier.fillMaxWidth().weight(1.6f).padding(top = d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                // a steady grid beside the map: the controls never move; the live bar keeps one height; the calls on
                // the air fill the space beside the map and scroll there; the tabs and what they show sit in a region
                // as tall as the waterfall under the map; a card opens over those two. Calls starting and stopping
                // move nothing
                val list = rememberLazyListState()
                FleetHead(s, scan, now, accent)
                modeRow()
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { if (s != null && s.codecs.isNotEmpty()) AudioRow(audioOn, gain, recOn, accent) }
                    ToggleBox("EXPORT", false, accent) { export() }
                    ToggleBox(if (held != null) "RESUME" else "PAUSE", held != null, accent) { held = if (held == null) live else null }
                    IconBox(ClearIcon, "Clear") { Apps.fleet.clear(); Apps.fleetLog.clear(); Dispatch.forget(); held = null; sel = null }
                }
                RecStatus(recStatus)
                LiveBar(s, now, audioOn, prefs.hold, lock, me, vu, colorOf, acts)
                val foldProbe = rememberFoldProbe()
                val crease = foldProbe.crease()
                val density = LocalDensity.current
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).then(foldProbe.modifier)) {
                    // the tabs region: as tall as the waterfall, or dragged taller by the bar over it (110 dp at least,
                    // 90 dp kept for the calls), or the whole column with the full-height button
                    val colH = maxHeight.value
                    // A foldable half open on a table with the fold across this column: the bar snaps to the fold (the
                    // calls over it, the tabs under it) and is not draggable there, since nothing to touch sits on the fold.
                    val fold = crease?.takeIf { !it.vertical }?.let { c -> with(density) { c.rect.top.toDp().value to c.rect.bottom.toDp().value } }
                        ?.takeIf { (top, bottom) -> top >= 90f && colH - bottom >= 110f }
                    val bottomH = fold?.let { colH - it.second }
                        ?: (if (botH > 0f) botH else d.dp(flBottom).value).coerceAtMost(colH - 90f).coerceAtLeast(min(110f, colH))
                    Column(Modifier.fillMaxSize()) {
                        if (!botFull || fold != null) {
                            val anyOnAir = s?.calls.orEmpty().any { it.onAir && it.kind == "call" }
                            val ended = remember(s) { s?.let { DispatchView.endedCalls(it.calls) } ?: emptyList() }
                            val recs = remember(recRows) { DispatchRecs.byCall(recRows) }
                            Box(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(d.dp(12f))).background(Palette.surface.copy(alpha = 0.35f))) {
                                if (!anyOnAir && ended.isEmpty()) Text("no calls on the air", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.align(Alignment.Center))
                                // the calls on the air, then every call that ended, one line each, newest first, in one scroll
                                else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(d.dp(6f))) {
                                    item(key = "air") {
                                        if (!anyOnAir) Text("no calls on the air", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), textAlign = TextAlign.Center,
                                            modifier = Modifier.fillMaxWidth().padding(top = d.dp(4f)))
                                        else if (s != null) OnAirStack(s, now, 12, audioOn, following?.key, me, vu, prefs, lock, colorOf, acts, Modifier.fillMaxWidth().animateContentSize())
                                    }
                                    if (ended.isNotEmpty()) {
                                        item(key = "ended:head") { EndedHead(ended.size) }
                                        items(ended, key = { "ended:${it.key}" }) { c -> EndedLine(c, recs[DispatchRecs.matchKey(c)], if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted, acts) }
                                    }
                                }
                            }
                            // the bar between the calls and the tabs: drag it up to give the tabs more room, double-tap to put it back
                            if (fold != null) FoldGutter(false, Modifier.fillMaxWidth().height((fold.second - fold.first).dp))
                            else SplitBar(accent, onDrag = { dy -> botH = ((if (botH > 0f) botH else bottomH) - dy).coerceAtMost(colH - 90f).coerceAtLeast(min(110f, colH)) },
                                onDragEnd = { saveBotH(botH) }, onReset = { botH = 0f; saveBotH(0f) })
                        }
                        Column((if (botFull && fold == null) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().height(bottomH.dp)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                            switcher(true, Modifier.fillMaxWidth(), actions = false, trailing = {
                                IconBox(if (botFull) FullscreenExitIcon else FullscreenIcon, if (botFull) "back to the calls" else "tabs full height") { botFull = !botFull }
                            })
                            LaunchedEffect(view) { list.scrollToItem(0) }
                            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(d.dp(6f))) { wideStage(s, view, tiles, now) }
                        }
                    }
                    // a card opens over the calls and the tabs, in a scroll of its own
                    if (s != null && sel != null) Column(Modifier.fillMaxSize().background(Palette.paper).verticalScroll(rememberScrollState())) { detail(Modifier.fillMaxWidth(), inline = true) }
                }
            }
        })
    if (full) FullscreenPanel("DISPATCH · ${VIEWS[view]}", accent, onClose = { full = false }) {
        switcher(false, Modifier.fillMaxWidth().padding(bottom = d.dp(8f)))
        onAir(Modifier.fillMaxWidth().padding(bottom = d.dp(8f)))
        stage(Modifier.fillMaxWidth().weight(1f))
    }
}

/** A wide screen's waterfall under the map, and the region beside it with the tabs: one height, so the columns line up;
 *  230 dp, 22% of the screen's height, 120 to 230 dp, so the calls keep room. */
private fun flWideBottom(screenHeightDp: Int) = (screenHeightDp * 0.22f).coerceIn(120f, 230f)
/** Where the dragged height of a wide screen's tabs region is kept, in dp (0 = as tall as the waterfall). */
private const val K_BOT_H = "fleet.botH"

/** The bar between the calls and the tabs on a wide screen: a drag moves it ([onDrag] gets the move in dp), a double-tap resets it. */
@Composable
private fun SplitBar(accent: Color, onDrag: (Float) -> Unit, onDragEnd: () -> Unit, onReset: () -> Unit) {
    var dragging by remember { mutableStateOf(false) }
    val density = LocalDensity.current.density
    val drag by androidx.compose.runtime.rememberUpdatedState(onDrag)
    val end by androidx.compose.runtime.rememberUpdatedState(onDragEnd)
    val reset by androidx.compose.runtime.rememberUpdatedState(onReset)
    Box(Modifier.fillMaxWidth().height(14.dp)
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { reset() }) }
        .pointerInput(Unit) {
            detectVerticalDragGestures(onDragStart = { dragging = true }, onDragEnd = { dragging = false; end() }, onDragCancel = { dragging = false; end() }) { ch, dy ->
                ch.consume(); drag(dy / density)
            }
        }
        .semantics { contentDescription = "resize the tabs, drag, or double-tap to reset" }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(44.dp, 4.dp).background(if (dragging) accent else Palette.line, RoundedCornerShape(2.dp)))
    }
}

/** The ENDED header over a wide screen's one-line rows of calls that ended. */
@Composable
private fun EndedHead(n: Int) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().padding(start = d.dp(2f), end = d.dp(2f), top = d.dp(8f), bottom = d.dp(4f)), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
        Text("ENDED", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(9f), letterSpacing = 1.5.sp)
        Text("$n · newest first · tap one for details", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.SemiBold, fontSize = d.sp(9f), letterSpacing = 0.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * A call that ended, one line under the ones on the air on a wide screen: start, protocol, talkgroup or unit, agency,
 * talker, the MI and privacy header an encrypted call sent, length, then REC ▶ (its recording), ▶ (the audio still in
 * memory) or its ENC pill. A tap opens its recording when REC kept it, else its talkgroup or unit.
 */
@Composable
private fun EndedLine(c: CallRow, r: RecRow?, col: Color, acts: DispatchActs) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    val bar = if (c.emergency) Palette.danger else col
    Row(Modifier.fillMaxWidth().padding(bottom = d.dp(3f)).height(d.dp(30f)).clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape)
        .drawBehind { drawRect(bar, size = Size(3.dp.toPx(), size.height)) }
        .clickable { acts.pick("call:${c.key}") }.padding(start = d.dp(10f), end = d.dp(8f)),
        horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
        Text(flClock(c.startMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1)
        FlPill(DispatchView.protoLabel(c.proto, c.tdma), col)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
            Text(DispatchView.callWho(c), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(11f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(4f, fill = false).widthIn(min = d.dp(40f)))
            val ag = acts.who.agency(c)?.name.orEmpty()
            if (ag.isNotEmpty()) Text(ag, color = Palette.accent, fontFamily = Mono, fontSize = d.sp(11f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(3f, fill = false))
            val who = acts.who.alias(c).ifEmpty { if (c.src != 0) "${c.src}" else "" }
            if (who.isNotEmpty()) Text("← $who", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(2f, fill = false))
            val mi = DispatchView.secAir(c)
            if (mi.isNotEmpty()) Text(mi, color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 0.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Text(flDur(c.endMs - c.startMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1)
        when {
            r != null && r.audioMs > 0 && r.audio.isNotEmpty() -> RecPlayChip { DispatchRec.play(r) }
            c.audioMs > 0 -> ToggleBox("▶", false, col) { acts.replay(c.key) }
            c.encrypted -> FlPill(DispatchView.secText(c).replaceFirst("ENCRYPTED", "ENC").ifEmpty { "ENC" }, Palette.accent2)
        }
    }
}

/** REC ▶ with its red dot: plays the call's recording. */
@Composable
private fun RecPlayChip(onTap: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(50)
    Row(Modifier.clip(shape).border(1.dp, Palette.line, shape).clickable { onTap() }.semantics { contentDescription = "play the recording" }
        .padding(horizontal = d.dp(8f), vertical = d.dp(2f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Box(Modifier.size(6.dp).background(Palette.danger, CircleShape))
        Text("REC ▶", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), maxLines = 1)
    }
}

/** The phone page's sections: the key its rows carry and the header. */
private val FL_SECTIONS = listOf("map" to "MAP", "tgs" to "TALKGROUPS", "sys" to "SYSTEMS", "calls" to "CALLS", "grants" to "GRANTS", "freqs" to "FREQUENCIES", "log" to "LOG", "rec" to "RECORDED")
private val FL_CHIPS = listOf("MAP", "TALKGROUPS", "SYSTEMS", "CALLS", "GRANTS", "FREQS", "LOG", "RECORDED")

/** The Dispatch log as items of a page's own scroll (no scroll inside it), newest first, with its short line when empty. */
private fun LazyListScope.logItems(lines: List<String>, total: Int, accent: Color) {
    if (lines.isEmpty()) { item(key = "log:none") { FlDim("watching for control channels…") }; return }
    itemsIndexed(lines, key = { i, _ -> "log:${total - i}" }) { i, l -> LogLine(i, l, total - i, accent) }
}

/**
 * The talkgroup grid: ALL first (every talkgroup, the first to talk is heard), then a small tile per talkgroup with its
 * system, when it was last heard (or ON THE AIR) and its encryption. A tap follows the talkgroup, so only it is heard; a
 * tap on the followed tile, or on ALL, hears every talkgroup again. The i on a tile opens its card.
 */
@Composable
private fun TgGrid(tiles: List<DispatchView.TgTile>, s: FleetSnap?, hold: String, colorOf: (String) -> Color, accent: Color, acts: DispatchActs) {
    val d = rememberDims()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = max(2, (maxWidth / d.dp(132f)).toInt())
        val now = System.currentTimeMillis()
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            val cells: List<DispatchView.TgTile?> = listOf<DispatchView.TgTile?>(null) + tiles
            for (row in cells.chunked(cols)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    for (t in row) {
                        if (t == null) TgTileBox(Modifier.weight(1f).fillMaxHeight(), "ALL", "EVERY TALKGROUP", "first to talk is heard", false, "", hold.isEmpty(),
                            false, false, Palette.muted, accent, null) { Dispatch.followTalkgroup("") }
                        else {
                            val sys = s?.systems?.firstOrNull { it.key == t.sys }
                            TgTileBox(Modifier.weight(1f).fillMaxHeight(), TgNames.label(t.sys, t.tg), (sys?.let { DispatchView.protoLabel(it.proto) + "  " + Dispatch.sysTitle(it) }) ?: t.sys,
                                if (t.live) "ON THE AIR" else if (t.lastMs > 0) DispatchView.agoShort(now - t.lastMs).let { if (it == "now") it else "$it ago" } else "not heard yet",
                                t.live, t.sec, t.followed, t.muted, t.emergency, colorOf(t.sys), accent, { acts.pick("tg:${t.key}") }) { Dispatch.followTalkgroup(t.key) }
                        }
                    }
                    repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (tiles.isEmpty()) FlDim("talkgroups show here as the control channels grant them and their calls are heard")
        }
    }
}

@Composable
private fun TgTileBox(modifier: Modifier, title: String, sub: String, whenText: String, live: Boolean, sec: String, followed: Boolean, muted: Boolean, emergency: Boolean,
                      col: Color, accent: Color, onInfo: (() -> Unit)?, onTap: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(10f))
    val edge = if (emergency) Palette.danger else if (followed) accent else col
    val border = if (followed) accent else if (emergency) Palette.danger else if (live) Palette.ok.copy(alpha = 0.6f) else Palette.line
    val glass = Palette.glass
    val gshape = RoundedCornerShape(d.dp(14f))
    // Layered Glass: a raised tile lit in its system's color from the top-left corner with a tinted edge, in place of
    // the stripe; followed and emergency keep their accent and danger edge and glow
    val look = if (glass) Modifier.raised(gshape, edge = if (followed || emergency || live) border else lerp(Glass.line, edge, 0.35f), glow = followed || emergency)
            .drawBehind { drawRect(Brush.radialGradient(listOf(edge.copy(alpha = if (followed) 0.30f else 0.20f), Color.Transparent), center = Offset.Zero, radius = size.width * 0.9f)) }
        else Modifier.clip(shape).background(if (followed) accent.copy(alpha = 0.16f) else Palette.surface).border(1.dp, border, shape)
            .drawBehind { drawRect(edge, size = Size(3.dp.toPx(), size.height)) }
    Box(modifier.alpha(if (muted) 0.5f else 1f).pressable(look = look) { onTap() }) {
        Column(Modifier.fillMaxWidth().padding(start = d.dp(11f), end = d.dp(9f), top = d.dp(7f), bottom = d.dp(7f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            Text(title, color = if (onInfo == null) accent else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(if (title.length > 12) 12f else 14f), maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = d.dp(18f)))
            Text(sub, color = Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.sp, maxLines = 3)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                if (onInfo != null) Box(Modifier.size(d.dp(6f)).background(if (live) Palette.ok else Palette.line, CircleShape))
                Text(whenText, color = if (live) Palette.ok else Palette.muted, fontFamily = Mono, fontWeight = if (live) FontWeight.Bold else FontWeight.Normal, fontSize = d.sp(10f), maxLines = 2)
            }
            if (sec.isNotEmpty()) Text(sec, color = if (sec == "CLEAR") Palette.ok else Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.sp)
            if (onInfo != null && (followed || muted)) Text(if (followed) "FOLLOWING" else "MUTED", color = accent, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(8f), letterSpacing = 1.5.sp)
        }
        // the "i" keeps its small look with a 40 dp hit area around it
        if (onInfo != null) Box(Modifier.align(Alignment.TopEnd).size(d.dp(40f)).clip(CircleShape).clickable { onInfo() }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(d.dp(18f)).clip(CircleShape).border(1.dp, if (Palette.glass) Glass.lineHi else Palette.line, CircleShape),
            contentAlignment = Alignment.Center) { Text("i", color = Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f)) }
        }
    }
}

/**
 * What is heard: ALL (every talkgroup, the first to talk is heard) or the one talkgroup followed (only it plays), with a
 * tap back to ALL; and the system lock beside it (LOCK SYSTEM stays on one system, LOCKED ON taps to unlock).
 */
@Composable
private fun ListenRow(hold: String, lock: Lock?, accent: Color, onAll: () -> Unit, onLock: (all: Boolean) -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(10f))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
        val on = hold.isNotEmpty()
        Row(Modifier.weight(1f).clip(shape).background(if (on) accent.copy(alpha = 0.14f) else Palette.surface).border(1.dp, if (on) accent else Palette.line, shape)
            .padding(horizontal = d.dp(10f), vertical = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(if (on) "FOLLOWING" else "HEARING", color = if (on) accent else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(8f), letterSpacing = 1.5.sp)
            Text(if (on) DispatchView.holdLabel(hold) else "ALL", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), maxLines = 1)
            Text(DispatchView.listenText(hold, lock), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 2, modifier = Modifier.weight(1f))
            if (on) ToggleBox("BACK TO ALL", false, accent) { onAll() }
        }
        if (lock != null) {
            Row(Modifier.clip(shape).background(accent.copy(alpha = 0.14f)).border(1.dp, accent, shape).clickable { onLock(true) }.padding(horizontal = d.dp(9f), vertical = d.dp(6f)),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Text("LOCKED ON", color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
                Text(lock.label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = d.dp(180f)))
                Text("UNLOCK", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            }
        } else ToggleBox("LOCK SYSTEM", false, accent) { onLock(false) }
    }
}

/** A section's small header on the phone page. */
@Composable
private fun FlSecHead(text: String) {
    val d = rememberDims()
    Text(text, color = Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 2.sp,
        modifier = Modifier.padding(top = d.dp(10f), start = d.dp(2f), bottom = d.dp(2f)))
}

/** The section chips: one row that scrolls sideways, a count on each (none at 0), the section on screen lit. */
@Composable
private fun FlJump(chips: List<String>, counts: List<Int>, active: Int, accent: Color, onPick: (Int) -> Unit) {
    SectionChips(chips, counts, active, accent, onPick)
}

private class DispatchActs(val pick: (String) -> Unit, val pref: (String, String) -> Unit, val replay: (String) -> Unit,
                           val goTo: (Double, Double, String) -> Unit, val lock: (String, String) -> Unit, val unlock: () -> Unit,
                           /** Who is talking: the agency from the atlas, the talker alias, the listener's own names. */
                           val who: DispatchWho = DispatchWho(null))

@Composable
private fun FlDim(text: String, modifier: Modifier = Modifier) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = modifier.padding(d.dp(8f)))
}

/** What it is watching (band and span), the counters, and the scan state. */
@Composable
private fun FleetHead(s: FleetSnap?, scan: Dispatch.Scan, now: Long, accent: Color) {
    val d = rememberDims()
    val w = scan.windows.getOrNull(scan.idx); val c = s?.centerHz ?: w?.hz ?: 0L
    val band = FleetBands.bandAt(Apps.fleetBandList(), c, w?.band ?: "")
    val scanText = if (radioUp()) Dispatch.scanText(now) else "NO RADIO"
    val onAir = s?.calls?.count { it.onAir && it.kind == "call" && !it.outside } ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        val spanText = if (s != null) "${mhz(s.spanLo, 3)}–${mhz(s.spanHi, 3)} MHz · ${orDash("${liveCarriers(s, now).size}")} carriers · ${orDash("${s.slots}")} decoding" else ""
        if (d.wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(band?.let { "${it.name} MHz" } ?: "", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp, maxLines = 1)
            Text(spanText, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(9f), modifier = Modifier.weight(1f))
            Text(scanText, color = if (scan.found) Palette.ok else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp, maxLines = 1)
        } else {
            // a phone: the band, the span line under it (wrapping, never cut off) and the scan state on a line of its own
            Text(band?.let { "${it.name} MHz" } ?: "", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 1.sp)
            if (spanText.isNotEmpty()) Text(spanText, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(10f))
            if (scanText.isNotEmpty()) Text(scanText, color = if (scan.found) Palette.ok else Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp,
                textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth())
        }
        // step back, pause or resume, step on: by hand, through the band's windows (a row of their own, so the band and
        // the scan line above keep their whole width on a phone)
        if (scan.windows.size > 1 && Dispatch.lock.value == null && Dispatch.visit.value == null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f), Alignment.End)) {
                Chip("‹", false, accent, Modifier.widthIn(min = 56.dp)) { Dispatch.stepWindow(-1) }
                Chip(if (scan.paused) "▶" else "❚❚", scan.paused, accent, Modifier.widthIn(min = 56.dp)) { Dispatch.stepWindow(0) }
                Chip("›", false, accent, Modifier.widthIn(min = 56.dp)) { Dispatch.stepWindow(1) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            val sites = s?.systems?.sumOf { it.sites.size } ?: 0
            for ((n, l) in listOf("${s?.systems?.size ?: 0}" to "SYSTEMS", "$sites" to "SITES", "${s?.units?.size ?: 0}" to "UNITS", "$onAir" to "ON AIR", "${s?.perMin ?: 0}" to "GRANTS/MIN", "${s?.blocks ?: 0}" to "BLOCKS")) {
                val air = l == "ON AIR" && onAir > 0 && radioUp()
                Column(Modifier.weight(1f).panel(if (air) Palette.ok else Palette.line).padding(horizontal = d.dp(4f), vertical = d.dp(4f)), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(orDash(n), color = if (air) Palette.ok else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), maxLines = 1, softWrap = false)
                    // a narrow card breaks GRANTS/MIN after the slash rather than spilling out of its card
                    Text(l.replace("/", "/\u200B"), color = Glass.muted, fontFamily = Mono, fontSize = d.sp(7.5f), letterSpacing = 0.4.sp, textAlign = TextAlign.Center, lineHeight = d.sp(9f))
                }
            }
        }
    }
}

/**
 * The live bar: the call heard right now (who, talkgroup, unit, system, its level and length), or LISTENING with what is
 * heard (every talkgroup, the one followed, the lock). Two lines, always the same height, so nothing under it jumps when
 * calls start and stop; tapping a call opens its talkgroup.
 */
@Composable
private fun LiveBar(s: FleetSnap?, now: Long, audioOn: Boolean, hold: String, lock: Lock?, me: Pair<Double, Double>?, vu: FleetProcessor.VuLevel, colorOf: (String) -> Color, acts: DispatchActs) {
    val d = rememberDims()
    val c = if (s != null && audioOn) DispatchView.nowPlaying(s.calls, s.playing) else null
    val col = if (c == null) Palette.line else if (c.emergency) Palette.danger else if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.accent
    val shape = RoundedCornerShape(d.dp(12f))
    // one fixed height that holds the talker, the agency and where (two lines on a wide screen, three on a phone)
    Column(Modifier.fillMaxWidth().height(d.dp(if (d.wide) 66f else 80f))
        .then(if (Palette.glass) Modifier.raised(RoundedCornerShape(d.dp(16f)), edge = if (c != null) col else null, glow = c != null)
            .background(Brush.horizontalGradient(listOf(col.copy(alpha = if (c != null) 0.22f else 0f), Color.Transparent)))
        else Modifier.clip(shape).background(Brush.horizontalGradient(listOf(col.copy(alpha = if (c != null) 0.24f else 0.05f), Palette.surface)))
            .border(1.dp, col.copy(alpha = if (c != null) 0.9f else 0.6f), shape)).clickable(enabled = c != null) { c?.let { acts.pick(dispatchSel(it)) } }
        .padding(horizontal = d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f), Alignment.CenterVertically)) {
        if (c == null) {
            Text(if (radioUp()) "LISTENING" else "NO RADIO", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), letterSpacing = 2.sp)
            Text(if (!radioUp()) NO_RADIO_HINT else if (!audioOn) "audio is off · the calls show below" else acts.who.silentText(s?.calls.orEmpty()).ifEmpty { "nothing clear on the air · ${DispatchView.listenText(hold, lock)}" },
                color = Glass.muted, fontFamily = Mono, fontSize = d.sp(9.5f), maxLines = 3, lineHeight = d.sp(12.5f))
            return@Column
        }
        val blink = (now / 500) % 2 == 0L
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Box(Modifier.size(d.dp(8f)).alpha(if (blink) 1f else 0.35f).background(Palette.ok, CircleShape))
            Text("NOW PLAYING", color = Palette.ok, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), letterSpacing = 2.sp, maxLines = 1)
            FlPill(DispatchView.protoLabel(c.proto, c.tdma), colorOf(c.sys))
            Text(DispatchView.callWho(c), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            Text(flDur(now - c.startMs), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            val sys = s?.systems?.firstOrNull { it.key == c.sys }
            // the talker and the agency lead, then where
            val talker = acts.who.talker(c); val agency = acts.who.agency(c)?.name ?: ""
            Text(buildAnnotatedString {
                if (talker.isNotEmpty()) { withStyle(SpanStyle(color = Palette.ink, fontWeight = FontWeight.Bold)) { append(talker) }; append(" · ") }
                if (agency.isNotEmpty()) { withStyle(SpanStyle(color = Palette.ink, fontWeight = FontWeight.Bold)) { append(agency) }; append(" · ") }
                append("${sys?.let { Dispatch.sysTitle(it) } ?: c.sys.ifEmpty { c.proto }}${if (c.site.isNotEmpty()) " · SITE ${c.site}" else ""} · ${DispatchWho.mhz4(c.hz)} MHz${c.pos?.let { " · ${DispatchView.posText(it, me)}" } ?: ""}")
            }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = if (d.wide) 2 else 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            FlBar(dispatchVuFrac(vu, c.key), Palette.ok, Modifier.width(d.dp(70f)).height(d.dp(6f)))
        }
    }
}

/** The audio switch and the volume (0 to 150 %). */
@Composable
private fun AudioRow(on: Boolean, gain: Double, rec: Boolean, accent: Color) {
    val d = rememberDims()
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
        ToggleBox(if (on) "AUDIO ON" else "AUDIO OFF", on, accent) { Dispatch.setAudio(!on) }
        RowLabel("VOLUME")
        Slider(value = dragging ?: (gain * 100).toFloat(), onValueChange = { dragging = it; Dispatch.setAudio(on, it / 100.0) }, onValueChangeFinished = { dragging = null },
            valueRange = 0f..150f, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Palette.line), modifier = Modifier.weight(1f))
        Text("${((dragging ?: (gain * 100).toFloat())).toInt()}%", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        RecToggle(rec, accent)
    }
}

/** REC: off by default; on, a small red dot and every call is kept when it ends. */
@Composable
private fun RecToggle(on: Boolean, accent: Color) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    val c = if (on) Palette.danger else Palette.line
    Row(Modifier.clip(shape).background(if (on) Palette.danger.copy(alpha = 0.14f) else Palette.surface).border(1.dp, c, shape).clickable { DispatchRec.setOn(!on) }
        .padding(horizontal = d.dp(9f), vertical = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        if (on) Box(Modifier.size(d.dp(7f)).background(Palette.danger, CircleShape))
        Text("REC", color = if (on) Palette.danger else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp, maxLines = 1)
    }
}

/** The status line under the controls: the storage, an import, an export (nothing when there is nothing to say). */
@Composable
private fun RecStatus(text: String) {
    if (text.isEmpty()) return
    val d = rememberDims()
    Text(text, color = if (text.startsWith("REC turned off") || text.startsWith("could not") || text.contains("could not be read")) Palette.danger else Palette.accent2, fontFamily = Mono, fontWeight = FontWeight.Bold,
        fontSize = d.sp(10f), modifier = Modifier.padding(horizontal = d.dp(4f)))
}

/** The RECORDED header: how many calls, how much audio and space, then EXPORT and CLEAR. */
@Composable
private fun RecHead(rows: List<RecRow>, accent: Color, onExport: () -> Unit, onClear: () -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().padding(vertical = d.dp(2f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Text(DispatchRecs.header(rows), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 2, modifier = Modifier.weight(1f).padding(start = d.dp(4f)))
        ToggleBox("EXPORT", false, accent) { onExport() }
        ToggleBox("CLEAR", false, accent) { onClear() }
    }
}

/** One recorded call: time, talkgroup (its name), unit (its alias), system and site, length, and ▶ where it has audio. A tap opens all of it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecLine(r: RecRow, now: Long, col: Color, selected: Boolean, acts: DispatchActs) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    FlowRow(Modifier.fillMaxWidth().clip(shape).background(Brush.horizontalGradient(listOf(col.copy(alpha = if (selected) 0.22f else 0.06f), Palette.panel)))
        .border(1.dp, if (r.emergency) Palette.danger else col.copy(alpha = if (selected) 0.9f else 0.35f), shape).clickable { acts.pick("rec:${r.id}") }
        .padding(horizontal = d.dp(8f), vertical = d.dp(5f)),
        horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f)), itemVerticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(d.dp(4f), d.dp(16f)).background(col, RoundedCornerShape(2.dp)))
        Text(flWhen(r.startMs, now), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        FlPill(DispatchView.protoLabel(r.proto, r.tdma), col)
        Text(DispatchRecs.who(r), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1)
        if (r.agency.isNotEmpty()) Text(r.agency, color = lerp(col, Palette.ink, 0.5f), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f))
        if (r.unitAlias.isNotEmpty()) Text(buildAnnotatedString {
            append("← "); withStyle(SpanStyle(color = col, fontWeight = FontWeight.ExtraBold)) { append(r.unitAlias) }; if (r.unit != 0) append(" ${r.unit}")
        }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        else DispatchRecs.talker(r).takeIf { it.isNotEmpty() }?.let { Text("← $it", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), maxLines = 1) }
        Text(listOf(r.sysLabel, if (r.site.isNotEmpty()) "SITE ${r.site}" else "").filter { it.isNotEmpty() }.joinToString(" · "), color = Palette.muted, fontFamily = Mono,
            fontSize = d.sp(9f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(flDur(r.lenMs), color = col, fontFamily = Mono, fontSize = d.sp(9.5f))
        if (r.emergency) FlPill("EMERG", Palette.danger)
        if (r.status.isNotEmpty()) FlPill(r.status, if (r.encrypted) Palette.accent2 else Palette.muted)
        if (r.audio.isNotEmpty()) ToggleBox("▶", false, col) { DispatchRec.play(r) }
    }
}

/** The one line a system's detail shows when the device has never had a position. */
private const val AGENCY_NO_POS = "Turn on location to see which agency this is"

/** The agency under a system's name: its name and a tiny kind chip. */
@Composable
private fun AgencyLine(name: String, kind: String) {
    val d = rememberDims()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Text(name, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        val chip = agencyKindChip(kind)
        if (chip.isNotEmpty()) Text(chip, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(7.5f), letterSpacing = 1.sp, maxLines = 1,
            modifier = Modifier.border(1.dp, Palette.line, RoundedCornerShape(d.dp(4f))).padding(horizontal = d.dp(4f), vertical = d.dp(1f)))
    }
}

/**
 * The AGENCY section of a system's card: up to 3 candidates (a tap pins one, a tap on the pinned one lets it go) and the
 * NAME the listener types, which overrides everything. With no position ever, one line instead; with no atlas and nothing
 * pinned or named, no section (as before the atlas).
 */
private fun agencySec(x: SystemRow, s: FleetSnap, col: Color): CardSec? {
    val pos = Dispatch.agencyPos()
    if (pos == null) return CardSec("AGENCY") { AgencyNoPos() }
    val data = Atlas.data.value
    val pin = Agencies.pin(x.key); val named = Agencies.name(x.key)
    if (data.empty && pin == null && named.isEmpty()) return null
    val hits = if (data.empty) emptyList() else data.forSystem(Agencies.freqsOf(x), com.rocketgod.mayhem.core.atlas.atlasModeOf(x.proto), pos.first, pos.second)
    return CardSec("AGENCY") {
        @Suppress("UNUSED_VARIABLE") val v by Agencies.version.collectAsState()
        val p = Agencies.pin(x.key)
        for (h in hits) AgencyHitRow(h, true, p?.key == h.key, col) { Agencies.setPin(x.key, if (p?.key == h.key) null else h) }
        AgencyNameField(x.key, col)
    }
}

/** "Turn on location to see which agency this is": a tap asks for the position. */
@Composable
private fun AgencyNoPos() {
    val d = rememberDims()
    val ctx = LocalContext.current
    Text(AGENCY_NO_POS, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.fillMaxWidth().clickable { Geo.ask(ctx); Geo.start(ctx) }.padding(vertical = d.dp(4f)))
}

/** A candidate as the AGENCY section lists it: kind, frequencies matched (or its frequency), distance, call sign and source. */
private fun agencyFacts(h: AgencyHit, system: Boolean): String = listOf(agencyKindText(h.kind),
    if (system) "${h.matched} ${if (h.matched == 1) "frequency" else "frequencies"} matched" else "${mhz(h.hz)} MHz",
    "${if (h.fixed) "" else "mobile, "}${Units.fmtDist(h.km)}", h.call, h.source).filter { it.isNotEmpty() }.joinToString(" · ")

/** One candidate: name, kind, how many of the system's frequencies it holds, distance, call sign and source. */
@Composable
private fun AgencyHitRow(h: AgencyHit, system: Boolean, pinned: Boolean, col: Color, onTap: (() -> Unit)?) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().panel(if (pinned) col else Palette.line).then(if (onTap != null) Modifier.clickable { onTap() } else Modifier).padding(horizontal = d.dp(8f), vertical = d.dp(5f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Column(Modifier.weight(1f)) {
            Text(h.name, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(agencyFacts(h, system), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f), maxLines = 2)
        }
        if (onTap != null) Text(if (pinned) "PINNED" else "PIN", color = if (pinned) col else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
    }
}

/** The agency NAME the listener gives a system: SAVE (or done on the keyboard) keeps it, an empty one clears it. */
@Composable
private fun AgencyNameField(sys: String, col: Color) {
    val d = rememberDims()
    val cur = Agencies.name(sys)
    var text by remember(sys, cur) { mutableStateOf(cur) }
    fun save() { Agencies.setName(sys, text) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        OutlinedTextField(text, { text = it.take(Agencies.MAX_LEN) }, singleLine = true, modifier = Modifier.weight(1f),
            label = { Text("NAME", fontFamily = Mono, fontSize = d.sp(10f)) },
            placeholder = { Text("name this agency", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f)) },
            textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(13f)),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { save() }),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = col, unfocusedBorderColor = Palette.line, cursorColor = col))
        if (text.trim() != cur) ToggleBox(if (text.isBlank()) "CLEAR" else "SAVE", false, col) { save() }
    }
}

/**
 * An agency's header over its systems: "City of Los Angeles · 4 systems · 12 calls" and a chevron. Folded shut, it also
 * shows the busiest talkgroup on the air now among them.
 */
@Composable
private fun AgencyHead(g: AgencyGroup, s: FleetSnap, closed: Boolean, accent: Color, onToggle: () -> Unit) {
    val d = rememberDims()
    val keys = g.systems.map { it.key }.toSet()
    val calls = s.calls.filter { it.kind == "call" && it.sys in keys }
    // folded: the busiest talkgroup on the air now (the most calls heard, then the newest), else LIVE or when last heard
    val air = calls.filter { it.onAir && it.group && !it.outside }
    fun count(c: com.rocketgod.mayhem.core.fleet.CallRow) = calls.count { it.sys == c.sys && it.tg == c.tg }
    val busy = air.sortedWith(compareByDescending<com.rocketgod.mayhem.core.fleet.CallRow> { count(it) }.thenByDescending { it.startMs }).firstOrNull()
    val now = System.currentTimeMillis(); val last = g.systems.maxOf { it.lastMs }; val live = now - last < 15_000
    Row(Modifier.fillMaxWidth().panel(accent.copy(alpha = 0.5f)).clickable { onToggle() }.padding(horizontal = d.dp(10f), vertical = d.dp(7f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text(if (closed) "›" else "⌄", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
        Text(g.name, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Text("${g.systems.size} systems · ${calls.size} ${if (calls.size == 1) "call" else "calls"}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1)
        if (closed) {
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(d.dp(7f)).background(if (busy != null || live) Palette.ok else Palette.muted, CircleShape))
            Text(if (busy != null) TgNames.label(busy.sys, busy.tg) else if (live) "LIVE" else flAgo(now - last), color = if (busy != null || live) Palette.ok else Palette.muted,
                fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A talkgroup's NAME, edited in place: SAVE (or done on the keyboard) keeps it, an empty one clears it. */
@Composable
private fun TgNameField(sys: String, tg: Int, col: Color) {
    val d = rememberDims()
    val cur = TgNames.name(sys, tg)
    var text by remember(sys, tg, cur) { mutableStateOf(cur) }
    fun save() { TgNames.set(sys, tg, text) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        OutlinedTextField(text, { text = it.take(TgNames.MAX_LEN) }, singleLine = true, modifier = Modifier.weight(1f),
            placeholder = { Text("no name yet", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f)) },
            textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(13f)),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { save() }),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = col, unfocusedBorderColor = Palette.line, cursorColor = col))
        if (text.trim() != cur) ToggleBox(if (text.isBlank()) "CLEAR" else "SAVE", false, col) { save() }
    }
}

/** A system's talkgroup names: how many it has, and IMPORT NAMES (a talkgroup CSV from RadioReference, Uniden, Trunk-Recorder or SDRTrunk). */
@Composable
private fun ImportNames(sys: String, col: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) DispatchRec.importNames(sys) { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }
    }
    val n = TgNames.count(sys)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        CardNote(if (n > 0) "$n talkgroup${if (n == 1) "" else "s"} named" else "no names yet, import a talkgroup CSV (RadioReference, Uniden, Trunk-Recorder, SDRTrunk)")
        Spacer(Modifier.weight(1f))
        ToggleBox("IMPORT NAMES", false, col) { pick.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream")) }
    }
}

/**
 * The calls on the air: emergencies pinned on top (and for a minute after they end), then the call being heard, then
 * the rest. Encrypted calls and calls with no talkgroup or audio fold into one line each under the cards, so they
 * never push a clear call out; calls outside the lock are left out and counted.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnAirStack(s: FleetSnap, now: Long, max: Int, audioOn: Boolean, following: String?, me: Pair<Double, Double>?, vu: FleetProcessor.VuLevel,
                       prefs: TgPrefs, lock: Lock?, colorOf: (String) -> Color, acts: DispatchActs, modifier: Modifier) {
    val d = rememberDims()
    val all = DispatchView.onAirOrder(s.calls, s.playing, now).filter { !it.outside }
    val quiet = all.filter { it.onAir && DispatchView.unnamedQuiet(it, s.playing) }
    val stack = all.filter { !it.encrypted && it !in quiet }; val locked = all.filter { it.encrypted && it.onAir }
    val others = s.calls.count { it.onAir && it.kind == "call" && it.outside }
    if (stack.isEmpty() && others == 0 && locked.isEmpty() && quiet.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        for (c in stack.take(max)) androidx.compose.runtime.key(c.key) { OnAirCard(c, s, now, audioOn, following == c.key, me, vu, prefs, lock, colorOf, acts) }
        if (stack.size > max) FlDim("${stack.size - max} more on the air")
        if (locked.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().panel(Palette.accent2.copy(alpha = 0.5f)).padding(d.dp(7f)), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)),
            verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
            Text("ENCRYPTED ON THE AIR", color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
            for (c in locked) Text("${acts.who.whoLine(c)} · ${listOf(DispatchView.secText(c).removePrefix("ENCRYPTED").removePrefix(" · ").ifEmpty { "encrypted" }, DispatchView.secAir(c)).filter { it.isNotEmpty() }.joinToString(" · ")}",
                color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(50)).border(1.dp, Palette.accent2.copy(alpha = 0.6f), RoundedCornerShape(50)).clickable { acts.pick(dispatchSel(c)) }
                    .padding(horizontal = d.dp(7f), vertical = d.dp(2f)))
        }
        if (quiet.isNotEmpty()) FlDim("${quiet.size} more with no talkgroup or audio yet (${quiet.map { it.proto }.distinct().joinToString(", ")})")
        if (others > 0) FlDim("$others on other systems, not heard while locked")
    }
}

/** A CW ID chip: the callsign, and how long ago it was keyed (left off when that time is not known). */
@Composable
private fun IdChip(id: String, ago: Long, label: String = "ID", tint: Color = Palette.accent2) {
    val d = rememberDims()
    Row(Modifier.clip(RoundedCornerShape(50)).border(1.dp, tint.copy(alpha = 0.7f), RoundedCornerShape(50)).background(tint.copy(alpha = 0.08f))
        .padding(horizontal = d.dp(7f), vertical = d.dp(2f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Text(label, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(7.5f), letterSpacing = 1.sp)
        Text(id, color = tint, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f), maxLines = 1)
        // a time that was never stamped (0) reads as no time at all, never hundreds of thousands of hours ago
        val t = DispatchWho.idAgo(ago)
        if (t.isNotEmpty()) Text(t, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), maxLines = 1)
    }
}

/** A call's position as a button that shows it on the map. */
@Composable
private fun PosChip(c: CallRow, long: Boolean, me: Pair<Double, Double>?, now: Long, acts: DispatchActs) {
    val p = c.pos ?: return
    val d = rememberDims()
    val col = if (c.onAir) Palette.ok else Palette.muted
    Row(Modifier.clip(RoundedCornerShape(d.dp(8f))).border(1.dp, col.copy(alpha = 0.7f), RoundedCornerShape(d.dp(8f))).clickable { acts.goTo(p.lat, p.lon, "${c.sys}/${p.unit}") }
        .padding(horizontal = d.dp(7f), vertical = d.dp(3f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Text(if (long) "HEARD FROM" else "AT", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(7.5f), letterSpacing = 1.sp)
        Text(DispatchView.posText(p, me), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (long) Text("${if (p.via == "unit") "UNIT" else "TG MEMBER"} ${p.unit} · ${flAgoText(now - p.ms)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), maxLines = 1)
    }
}

/** MUTE, HOLD and PRIORITY for one talkgroup. */
@Composable
private fun PrefButtons(key: String, prefs: TgPrefs, acts: DispatchActs) {
    val d = rememberDims()
    Row(horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        for ((k, label, on) in listOf(Triple("mute", "MUTE", key in prefs.mute), Triple("hold", "FOLLOW", prefs.hold == key), Triple("prio", "PRIORITY", key in prefs.prio))) {
            val c = if (on) (if (k == "mute") Palette.muted else if (k == "prio") Palette.accent2 else Palette.ok) else Palette.line
            SmallKeyBox(label, on, c) { acts.pref(k, key) }
        }
    }
}

/** Security as the call itself states it: PROTECTED? while only a grant or link control said so, else the state. */
@Composable
private fun SecPill(c: CallRow) {
    val t = DispatchView.secText(c)
    if (c.protectedHint && !c.encrypted) FlPill("PROTECTED?", Palette.muted)
    else if (t.isNotEmpty()) FlPill(t, if (c.encrypted) Palette.accent2 else Palette.ok)
}

/**
 * The ON AIR card, everything at a glance and nothing cut: the status row, WHO (the talkgroup, the listener's own name
 * for it, and the agency from the atlas), TALKER (the radio's alias, the unit ID), WHERE (system, site, frequency,
 * slot), then the level and MUTE, FOLLOW, PRIORITY, LOCK.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnAirCard(c: CallRow, s: FleetSnap, now: Long, audioOn: Boolean, following: Boolean, me: Pair<Double, Double>?, vu: FleetProcessor.VuLevel,
                      prefs: TgPrefs, lock: Lock?, colorOf: (String) -> Color, acts: DispatchActs) {
    val d = rememberDims()
    val col = if (c.emergency) Palette.danger else if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.accent
    val sys = s.systems.firstOrNull { it.key == c.sys }
    val playing = s.playing == c.key && audioOn; val ended = !c.onAir
    val badge = if (ended) "ENDED" else if (c.emergency) "EMERGENCY" else if (c.outside) "OTHER SYSTEM" else if (c.muted) "MUTED" else if (playing) "PLAYING" else "ON AIR"
    val analogTrunk = c.proto == "SMARTNET" || c.proto == "MPT1327" || c.proto == "EDACS" || c.proto == "LTR"
    val lpName = if (c.proto == "NXDN" || c.proto == "SMARTNET") "CH" else if (analogTrunk) DispatchView.chanWord(c.sys) else "LPCN"; val lp = if (c.lpcn >= 0) " · $lpName ${c.lpcn}" else ""
    val ch = if (c.hz > 0) "${DispatchWho.mhz4(c.hz)} MHz${if (c.tdma) " · TDMA S${c.slot + 1}" else if (c.proto == "DMR" || c.proto == "TETRA") " · TS${c.slot + 1}" else ""}$lp"
        else if (c.lpcn >= 0) "$lpName ${c.lpcn}${if (c.proto == "DMR") " · TS${c.slot + 1}" else ""} · ${if (analogTrunk) "channel plan not known" else "learning its frequency"}" else "channel not resolved"
    // a Type II voice channel the radio cannot see from here: the follow goes there when it is the call to hear
    val away = if (analogTrunk && c.onAir && c.hz > 0 && (c.hz < s.spanLo || c.hz > s.spanHi) && !following) " · $SN_AWAY" else ""
    val car = if (c.hz > 0) s.carriers.firstOrNull { abs(it.hz - c.hz) < 3_200 && it.callsign.isNotEmpty() } else null
    val note = dispatchAudioNote(c, s.codecs)
    val blink = (now / 500) % 2 == 1L
    val shape = RoundedCornerShape(d.dp(14f))
    // Layered Glass: a raised card lit from its top-left corner in the system's color, with a tinted edge and a glow of
    // that color; an emergency keeps its blinking red edge
    Column(Modifier.fillMaxWidth().alpha(if (c.muted || ended) 0.6f else 1f)
        .then(if (Palette.glass) Modifier.raised(RoundedCornerShape(d.dp(16f)), edge = col.copy(alpha = if (c.emergency && blink) 1f else if (playing) 0.9f else 0.6f), glow = true)
            .drawBehind { drawRect(Brush.radialGradient(listOf(col.copy(alpha = if (playing) 0.30f else 0.20f), Color.Transparent), center = Offset.Zero, radius = size.width * 0.8f)) }
        else Modifier.clip(shape)
            .background(Brush.linearGradient(listOf(col.copy(alpha = if (playing) 0.26f else 0.14f), Palette.panel)))
            .border(if (playing || c.emergency) 2.dp else 1.dp, col.copy(alpha = if (c.emergency && blink) 1f else 0.75f), shape)).padding(d.dp(if (Palette.glass) 12f else 10f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(7f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                Box(Modifier.size(d.dp(8f)).alpha(if (ended || blink) 0.4f else 1f).background(if (c.emergency) Palette.danger else if (ended) Palette.muted else Palette.ok, CircleShape))
                // an emergency on the air reads big
                Text(badge, color = if (c.emergency) Palette.danger else if (ended) Palette.muted else Palette.ok, fontFamily = Mono, fontWeight = FontWeight.Black,
                    fontSize = d.sp(if (c.emergency && !ended) 14f else 8.5f), letterSpacing = if (c.emergency && !ended) 2.5.sp else 1.5.sp)
            }
            FlPill(DispatchView.protoLabel(c.proto, c.tdma), col)
            if (c.emergency && ended) FlPill("EMERGENCY · ${flAgoText(now - c.endMs)}", Palette.danger)
            SecPill(c)
            Text(flDur((if (ended) c.endMs else now) - c.startMs), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
        }
        // WHO on the left and TALKER, WHERE on the right on a wide screen; one column on a phone
        val where = listOf(sys?.let { Dispatch.sysTitle(it) } ?: c.sys.ifEmpty { "no control channel" }, if (c.site.isNotEmpty()) "SITE ${c.site}" else "").filter { it.isNotEmpty() }.joinToString(" · ") +
            " · " + ch + (if (following) " · FOLLOWING" else "") + away
        if (d.wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(14f))) {
            Column(Modifier.weight(0.42f), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) { OnAirWho(c, col, acts) }
            Column(Modifier.weight(0.58f).align(Alignment.CenterVertically), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) { OnAirTalker(c, col, acts); OnAirWhere(where, car, now) }
        } else {
            OnAirWho(c, col, acts); OnAirTalker(c, col, acts); OnAirWhere(where, car, now)
        }
        PosChip(c, true, me, now, acts)
        if (c.encrypted) {
            val bits = listOfNotNull(c.mi.takeIf { it.isNotEmpty() }?.let { "MI ${it.uppercase()}" }, c.pi.takeIf { it.isNotEmpty() }?.let { "PRIVACY HEADER ${it.uppercase()}" },
                c.secFrom.takeIf { it.isNotEmpty() }?.let { "from the ${DispatchView.SEC_FROM[it] ?: it}" })
            if (bits.isNotEmpty()) Text(bits.joinToString(" · "), color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(8.5f))
        }
        if (playing) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text("AUDIO", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
            FlBar(dispatchVuFrac(vu, c.key), Palette.ok, Modifier.weight(1f).height(d.dp(6f)))
        }
        // the signal as a segmented meter, the top three hot
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(2f))) {
            val segs = 16; val lit = Math.round((c.levelDb / 40).coerceIn(0.0, 1.0) * segs).toInt()
            for (i in 0 until segs) Box(Modifier.weight(1f).height(d.dp(5f)).background(if (i < lit) (if (i >= segs - 3) Palette.danger else Palette.ok) else Palette.line, RoundedCornerShape(1.dp)))
            Text(if (c.levelDb > 0) "%.0f dB".format(java.util.Locale.US, c.levelDb) else "", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), modifier = Modifier.padding(start = d.dp(4f)))
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(listOf(if (c.voiceMs > 0) "VOICE %.1f s".format(java.util.Locale.US, c.voiceMs / 1000.0) else if (c.granted) "GRANTED" else "", note).filter { it.isNotEmpty() }.joinToString(" · "),
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f))
            Row(horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                PrefButtons(dispatchKey(c), prefs, acts)
                if (lock == null && c.sys.isNotEmpty()) SmallKey("LOCK") { acts.lock(c.sys, "") }
            }
        }
    }
}

/** A small key the size of MUTE, FOLLOW and PRIORITY. */
@Composable
private fun SmallKey(label: String, onTap: () -> Unit) {
    val d = rememberDims()
    SmallKeyBox(label, false, Palette.line, onTap)
}

/** MUTE, FOLLOW, PRIORITY and LOCK on a card: small words, each a 44 dp target on a phone. */
@Composable
private fun SmallKeyBox(label: String, on: Boolean, c: Color, onTap: () -> Unit) {
    val d = rememberDims()
    val glass = Palette.glass
    val shape = RoundedCornerShape(d.dp(if (glass) 12f else 6f))
    val look = if (glass) (if (on) Modifier.clip(shape).background(lerp(Glass.ctl, c, 0.25f), shape).border(1.dp, c.copy(alpha = 0.85f), shape) else Modifier.glassCtl(shape))
        else Modifier.clip(shape).border(1.dp, c, shape).background(if (on) c.copy(alpha = 0.18f) else Color.Transparent)
    Box(Modifier.then(if (d.cls == ScreenClass.COMPACT) Modifier.heightIn(min = 44.dp) else Modifier).pressable(look = look) { onTap() }
        .padding(horizontal = d.dp(if (glass) 10f else 7f), vertical = d.dp(3f)), contentAlignment = Alignment.Center) {
        Text(label, color = if (on || label == "LOCK") Palette.ink else Glass.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.sp, maxLines = 1)
    }
}

/** The listener's own name for something, labeled as theirs (it stays on the device). */
@Composable
private fun YourName(text: String) {
    if (text.isEmpty()) return
    val d = rememberDims()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        Text("YOUR NAME", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(7.5f), letterSpacing = 1.5.sp, maxLines = 1)
        Text(text, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
    }
}

/** A row label of the ON AIR card (TALKER, WHERE), a fixed width so the rows line up. */
@Composable
private fun AirLabel(text: String) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(7.5f), letterSpacing = 1.5.sp, maxLines = 1, modifier = Modifier.width(d.dp(54f)))
}

/**
 * WHO, the largest text on the card: the talkgroup (and the listener's own name for it), then the agency from the
 * atlas with its kind and call sign (always shown when matched), and the listener's own name for the agency.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnAirWho(c: CallRow, col: Color, acts: DispatchActs) {
    val d = rememberDims()
    val tgOwn = if (c.group && c.tg != 0) TgNames.name(c.sys, c.tg) else ""
    val bare = if (c.tg == 0) "UNKNOWN TALKGROUP" else "${if (c.group) "TG" else "UNIT"} ${DispatchView.tgText(c.sys, c.tg)}"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f)), itemVerticalAlignment = Alignment.CenterVertically) {
        Text(bare, color = if (c.emergency) Palette.danger else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(if (d.wide) 22f else 24f), letterSpacing = 1.sp,
            modifier = Modifier.clickable { acts.pick(dispatchSel(c)) })
        YourName(tgOwn)
    }
    val ag = acts.who.agency(c) ?: return
    val agc = if (ag.kind == "ps") FAM_SAFETY else col
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f)), itemVerticalAlignment = Alignment.CenterVertically) {
        if (ag.name.isNotEmpty()) {
            Text(ag.name, color = lerp(agc, Palette.ink, 0.45f), fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(14f))
            DispatchWho.kindText(ag.kind).takeIf { it.isNotEmpty() }?.let { Text(it, color = agc, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f)) }
            listOf(ag.call, ag.src).filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · "), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 0.5.sp) }
        }
        YourName(ag.own)
    }
}

/** TALKER: the alias the radio sent, big, with its unit ID small; the unit ID alone when no alias came. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnAirTalker(c: CallRow, col: Color, acts: DispatchActs) {
    val d = rememberDims()
    val alias = acts.who.alias(c)
    val unitTap = if (c.src != 0) Modifier.clickable { acts.pick("unit:${c.sys}/${c.src}") } else Modifier
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f)), itemVerticalAlignment = Alignment.CenterVertically) {
        AirLabel("TALKER")
        if (alias.isNotEmpty()) {
            Text(alias, color = col, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(if (d.wide) 16f else 18f), letterSpacing = 0.5.sp, modifier = unitTap)
            if (c.src != 0) Text("UNIT ${c.src}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = unitTap)
        } else if (c.src != 0) Text("UNIT ${c.src}", color = col, fontFamily = Mono, fontWeight = FontWeight.ExtraBold, fontSize = d.sp(15f), modifier = unitTap)
        else Text("unit not sent yet", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
    }
}

/** WHERE: the system, site, frequency (MHz, four decimals) and slot, and the channel's CW ID. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnAirWhere(where: String, car: CarrierRow?, now: Long) {
    val d = rememberDims()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f)), itemVerticalAlignment = Alignment.CenterVertically) {
        AirLabel("WHERE")
        Text(where, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10.5f))
        if (car != null) IdChip(car.callsign, now - car.callsignMs)
    }
}

/** The call log: every call and CW ID, newest first, with replay where audio was kept. */
@Composable
private fun CallsList(s: FleetSnap, now: Long, me: Pair<Double, Double>?, colorOf: (String) -> Color, acts: DispatchActs, modifier: Modifier) {
    val d = rememberDims()
    if (s.calls.isEmpty()) { FlDim("no calls yet · each voice grant and each transmission heard is logged here", modifier); return }
    val ended = s.calls.filter { !it.onAir && it.kind == "call" }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        item(key = "sum") { FlDim("${ended.size} recent calls · ${flDur(ended.sumOf { it.endMs - it.startMs })} on the air${if (s.codecs.isNotEmpty()) " · audio kept in memory for replay, up to 2 min a call" else ""}") }
        items(s.calls, key = { it.key }) { c -> CallLine(c, now, me, if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted, acts) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CallLine(c: CallRow, now: Long, me: Pair<Double, Double>?, col: Color, acts: DispatchActs) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    FlowRow(Modifier.fillMaxWidth().alpha(if (c.outside) 0.55f else 1f).clip(shape).background(Brush.horizontalGradient(listOf(col.copy(alpha = if (c.onAir) 0.18f else 0.06f), Palette.panel)))
        .border(1.dp, if (c.emergency) Palette.danger else col.copy(alpha = 0.35f), shape).padding(horizontal = d.dp(8f), vertical = d.dp(5f)),
        horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f)), itemVerticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(d.dp(4f), d.dp(16f)).background(col, RoundedCornerShape(2.dp)))
        Text(flClock(c.startMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        if (c.kind != "id") FlPill(DispatchView.protoLabel(c.proto, c.tdma), col)
        if (c.kind == "id") {
            IdChip(c.cwId, now - c.startMs)
            Text("CW ID · ${mhz(c.hz)} MHz", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            return@FlowRow
        }
        Text(DispatchView.callWho(c), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1, modifier = Modifier.clickable { acts.pick("call:${c.key}") })
        acts.who.agency(c)?.name?.takeIf { it.isNotEmpty() }?.let { Text(it, color = lerp(col, Palette.ink, 0.5f), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f)) }
        val alias = acts.who.alias(c)
        if (alias.isNotEmpty()) Text(buildAnnotatedString {
            append("← "); withStyle(SpanStyle(color = col, fontWeight = FontWeight.ExtraBold)) { append(alias) }; if (c.src != 0) append(" ${c.src}")
        }, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        else if (c.src != 0) Text("← ${c.src}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), maxLines = 1)
        Text(flDur((if (c.onAir) now else c.endMs) - c.startMs) + if (c.voiceMs > 0) " · voice %.1f s".format(java.util.Locale.US, c.voiceMs / 1000.0) else "", color = col, fontFamily = Mono, fontSize = d.sp(9.5f))
        // an encrypted call's message indicator and privacy header, as the air sent them
        DispatchView.secAir(c).takeIf { it.isNotEmpty() }?.let { Text(it, color = Palette.accent2, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 0.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (c.onAir) FlPill("ON AIR", Palette.ok)
        if (c.emergency) FlPill("EMERG", Palette.danger)
        if (c.encrypted) FlPill(DispatchView.secText(c).replaceFirst("ENCRYPTED", "ENC"), Palette.accent2)
        if (c.cwId.isNotEmpty()) IdChip(c.cwId, now - c.endMs)
        if (c.audioMs > 0) ToggleBox("▶", false, col) { acts.replay(c.key) }
        PosChip(c, false, me, now, acts)
    }
}

@Composable
private fun FlPill(text: String, c: Color) {
    val d = rememberDims()
    Text(text, color = c, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.sp, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(50)).border(1.dp, c.copy(alpha = 0.7f), RoundedCornerShape(50)).background(c.copy(alpha = 0.10f))
            .padding(horizontal = d.dp(7f), vertical = d.dp(2f)))
}

/** A level bar, 0..1. */
@Composable
private fun FlBar(frac: Float, c: Color, modifier: Modifier) {
    val track = Palette.line
    Canvas(modifier) {
        drawRoundRect(track.copy(alpha = 0.6f), cornerRadius = CornerRadius(size.height / 2))
        drawRoundRect(c, size = Size(size.width * frac.coerceIn(0f, 1f), size.height), cornerRadius = CornerRadius(size.height / 2))
    }
}

/**
 * One trunk: its identity, its sites with their control channels, channel tables and neighbors. On a narrow screen the
 * header's name keeps its width and the CW ID, LOCK and status wrap under it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemCard(x: SystemRow, s: FleetSnap, now: Long, selected: Boolean, lock: Lock?, colorOf: (String) -> Color, acts: DispatchActs, agency: AgencyLabel? = null) {
    val d = rememberDims()
    val col = colorOf(x.key); val age = now - x.lastMs; val flash = max(0f, 1 - age / 1500f); val live = age < 15_000
    val out = lock != null && lock.sys != x.key; val lockedHere = lock?.sys == x.key && lock.site.isEmpty()
    val away = x.heardHz.isNotEmpty() && x.heardHz.all { it < s.spanLo || it > s.spanHi }
    val shape = RoundedCornerShape(d.dp(14f))
    Column(Modifier.fillMaxWidth().alpha(if (live && !out) 1f else 0.75f).clip(shape)
        .background(Brush.linearGradient(listOf(col.copy(alpha = 0.10f + 0.16f * flash), Palette.panel)))
        .border(if (selected || lock?.sys == x.key) 2.5.dp else (1 + 1.4f * flash).dp, col.copy(alpha = if (selected || lock?.sys == x.key) 1f else 0.35f + 0.6f * flash), shape).padding(d.dp(11f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        FlowRow(Modifier.fillMaxWidth().clickable { acts.pick("sys:${x.key}") }, horizontalArrangement = Arrangement.spacedBy(d.dp(10f)),
            verticalArrangement = Arrangement.spacedBy(d.dp(6f)), itemVerticalAlignment = Alignment.CenterVertically) {
            FlPill(x.proto, col)
            Column(Modifier.widthIn(min = d.dp(160f)).weight(1f)) {
                Text(Dispatch.sysTitle(x), color = col, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (agency != null) AgencyLine(agency.name, agency.kind)
                Text("${if (x.security.isNotEmpty()) "${x.security} · " else ""}${if (x.callsign.isNotEmpty()) "${x.callsign} · " else ""}${x.sites.size} site${if (x.sites.size == 1) "" else "s"} · ${x.units} units · ${x.tgs} talkgroups · ${x.grants} grants",
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 2)
            }
            if (x.cwId.isNotEmpty()) IdChip(x.cwId, now - x.cwIdMs)
            ToggleBox(if (lockedHere) "LOCKED" else "LOCK", lockedHere, col) { if (lockedHere) acts.unlock() else acts.lock(x.key, "") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
                Box(Modifier.size(d.dp(8f)).background(if (live) Palette.ok else Palette.muted, CircleShape))
                Text(if (live) "LIVE" else if (away) "NOT IN SPAN · LAST HEARD ${flAgoText(age).uppercase()}" else flAgo(age), color = if (live) Palette.ok else Palette.muted,
                    fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 1.sp)
            }
        }
        for (site in x.sites) SiteBlock(x, site, s, now, col, lock, acts)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SiteBlock(sys: SystemRow, site: SiteRow, s: FleetSnap, now: Long, col: Color, lock: Lock?, acts: DispatchActs) {
    val d = rememberDims()
    val age = now - site.lastMs; val live = age < 10_000
    val cars = site.carriers.mapNotNull { k -> s.carriers.firstOrNull { it.key == k } }
    Column(Modifier.fillMaxWidth().alpha(if (live) 1f else 0.7f).panel().padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(if (sys.proto == "P25") "SITE ${site.label}" else site.label.uppercase(), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
            if (site.callsign.isNotEmpty() && sys.proto == "P25") Text(site.callsign, color = col, fontFamily = Mono, fontSize = d.sp(10f))
            if (sys.proto == "P25") {
                val here = lock?.sys == sys.key && lock.site == site.label
                ToggleBox(if (here) "LOCKED" else "LOCK SITE", here, col) { if (here) acts.unlock() else acts.lock(sys.key, site.label) }
            }
            FlBar((site.levelDb / 50).toFloat(), col, Modifier.width(d.dp(80f)).height(d.dp(5f)))
            Text("%.0f dB · %s".format(java.util.Locale.US, site.levelDb, flAgo(age)), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(5f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            for (c in cars) {
                val role = when (c.role) { "rest" -> "REST"; "control" -> if (sys.proto == "P25" || sys.proto == "TETRA" || sys.proto == "SMARTNET") "CONTROL" else "REPEATER"; else -> c.role.uppercase() }
                Column(Modifier.clip(RoundedCornerShape(d.dp(8f))).border(1.dp, col.copy(alpha = if (c.role == "rest") 1f else 0.5f), RoundedCornerShape(d.dp(8f)))
                    .background(col.copy(alpha = if (c.role == "rest") 0.18f else 0.06f)).clickable { acts.pick("car:${c.key}") }.padding(horizontal = d.dp(7f), vertical = d.dp(3f))) {
                    Text(mhz(c.hz), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                    Text(role + if (c.lcn.isNotEmpty()) " · LCN ${c.lcn}" else "", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
                }
            }
        }
        when (sys.proto) {
            "MPT1327", "EDACS", "LTR" -> {
                val word = DispatchView.chanWord(sys.key)
                FlKv(listOfNotNull(if (sys.proto == "EDACS" && sys.cc > 0) "CONTROL CHANNEL" to "LCN ${sys.cc}" else null, if (sys.proto == "LTR" && site.rest >= 0) "FREE" to "$word ${site.rest}" else null,
                    if (site.time.isNotEmpty()) "CHANNEL PLAN" to site.time.uppercase() else null))
                if (site.lcns.isNotEmpty()) FlChips("CHANNELS", site.lcns.map { "$word ${it.lcn} ${mhz(it.hz)}" to (sys.proto == "LTR" && it.lcn == site.rest) }, col)
                if (site.neighbors.isNotEmpty()) FlChips("ADJACENT", site.neighbors.map { "${it.label.uppercase()}${if (it.ch.isNotEmpty()) " ${it.ch}" else ""}" to false }, col)
            }
            "SMARTNET" -> {
                FlKv(listOfNotNull(if (site.site >= 0) "CONTROL CHANNEL" to "${site.site}" else null))
                PlanLine(site, col)
                if (site.lcns.isNotEmpty()) FlChips("CHANNELS", site.lcns.map { "CH ${it.lcn} ${mhz(it.hz)}" to false }, col)
            }
            "NXDN" -> {
                FlKv(listOfNotNull((if (sys.trunk == "CONVENTIONAL") "RAN" else "SITE") to "${site.site}", if (site.nac >= 0 && sys.trunk == "TYPE-C") "RAN" to "${site.nac}" else null,
                    if (site.time.isNotEmpty()) "" to site.time.uppercase() else null, if (site.cls > 0) "VERSION" to "${site.cls}" else null))
                if (site.neighbors.isNotEmpty()) FlChips("ADJACENT", site.neighbors.map { "${it.label.uppercase()} ${if (it.hz > 0) mhz(it.hz) else it.ch}" to it.heard }, col)
                if (site.lcns.isNotEmpty()) FlChips("CHANNELS", site.lcns.map { "${if (sys.trunk == "TYPE-D") "REPEATER" else "CH"} ${it.lcn} ${mhz(it.hz)}" to false }, col)
            }
            "TETRA" -> {
                FlKv(listOfNotNull(if (site.lra >= 0) "LA" to "${site.lra}" else null, "COLOR CODE" to "${site.site}", if (site.time.isNotEmpty()) "" to site.time.uppercase() else null,
                    if (site.cls >= 0) "CELL LOAD" to (listOf("LOW", "MEDIUM", "HIGH", "UNKNOWN").getOrNull(site.cls) ?: "${site.cls}") else null, if (sys.security.isNotEmpty()) "" to sys.security else null))
                if (site.secondary.isNotEmpty()) FlChips("CARRIERS", site.secondary.map { (if (it.second.isNotEmpty()) "${mhz(it.first)} ${it.second.uppercase()}" else mhz(it.first)) to false }, col)
            }
            "P25" -> {
                FlKv(listOfNotNull("NAC" to (if (site.nac >= 0) hx(site.nac, 3) else "-"), "RFSS" to "${site.rfss}", "SITE" to "${site.site}", if (site.time.length >= 19) "CLOCK" to site.time.substring(11, 19) else null))
                if (site.neighbors.isNotEmpty()) FlChips("NEIGHBORS", site.neighbors.map { "${it.label} ${mhz(it.hz)}" to it.heard }, col)
                if (site.secondary.isNotEmpty()) FlChips("SECONDARY", site.secondary.map { mhz(it.first) to false }, col)
                IdenTable(site.idens)
            }
            else -> {
                if (site.lcns.isNotEmpty() || site.rest >= 0) {
                    val chips = site.lcns.map { l -> "LCN ${l.lcn} ${mhz(l.hz)} TS${l.slot + 1}" to (l.lcn == site.rest) } +
                        (if (site.rest >= 0 && site.lcns.none { it.lcn == site.rest }) listOf("LCN ${site.rest} rest, not heard" to true) else emptyList()) +
                        site.busy.filter { n -> site.lcns.none { it.lcn == n } }.map { "LCN $it busy" to false }
                    FlChips("CHANNELS", chips, col)
                }
                FlKv(listOfNotNull("UNITS" to "${site.units}", if (site.rest >= 0) (if (sys.trunk == "XPT") "FREE" else "REST") to "LCN ${site.rest}" else null))
                if (site.neighbors.isNotEmpty()) FlChips("ADJACENT", site.neighbors.map { "${it.label.uppercase()}${if (it.ch.isNotEmpty()) " ${it.ch.uppercase()}" else ""}" to false }, col)
            }
        }
    }
}

private const val SN_NO_PLAN = "Voice can't be followed yet: this system's channel plan isn't known. Learning it from the air, or enter it."
private const val SN_AWAY = "outside what the radio can see from here; Dispatch tunes there when it is the call to hear"
private const val SN_PLAN_ERR = "Check the numbers: base and high from 25 to 1300 MHz with high at or above base, spacing from 1 to 100 kHz, and the first channel a whole number, with the last channel no higher than 1023."

/** What a Type II site's channel plan is, or that it is not known yet, with ENTER PLAN when it can be given by hand. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlanLine(site: SiteRow, col: Color) {
    val p = site.plan ?: return
    val d = rememberDims()
    var open by remember { mutableStateOf(false) }
    val kept = p.how == "entered" || p.how == "learned"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
        if (p.text.isNotEmpty()) FlKv(listOf("CHANNEL PLAN" to p.text))
        else Text(SN_NO_PLAN, color = Palette.hold, fontFamily = Mono, fontSize = d.sp(10f))
        if (p.text.isEmpty() || kept) ToggleBox("ENTER PLAN", false, col) { open = true }
    }
    if (open) PlanDialog(p.ccHz, kept, col) { open = false }
}

/**
 * The channel plan of a VHF or UHF Type II system, typed in from its published plan: base and high MHz, the spacing
 * and the first channel number. Kept for the control channel on [ccHz]; FORGET goes back to learning it from the air.
 */
@Composable
private fun PlanDialog(ccHz: Long, kept: Boolean, accent: Color, close: () -> Unit) {
    val d = rememberDims()
    var base by remember { mutableStateOf("") }; var high by remember { mutableStateOf("") }
    var step by remember { mutableStateOf("") }; var first by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    fun num(t: String): Double = t.trim().replace(',', '.').toDoubleOrNull() ?: Double.NaN
    @Composable
    fun field(label: String, hint: String, v: String, set: (String) -> Unit) {
        OutlinedTextField(v, { set(it.take(12)) }, singleLine = true, label = { Text(label, fontFamily = Mono, fontSize = d.sp(10f)) },
            placeholder = { Text(hint, fontFamily = Mono, color = Palette.muted) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(14f)),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Palette.line, cursorColor = accent))
    }
    AlertDialog(onDismissRequest = close, containerColor = Palette.surface, titleContentColor = Palette.ink, textContentColor = Palette.ink,
        title = { Text("CHANNEL PLAN", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text("Control channel ${mhz(ccHz)} MHz. Enter the system's published plan: channel numbers from the first channel up map to base, base plus one spacing, and so on, up to high.",
                    fontFamily = Mono, fontSize = d.sp(11f))
                field("BASE MHz", "453.0125", base) { base = it }
                field("HIGH MHz", "453.9875", high) { high = it }
                field("SPACING kHz", "12.5", step) { step = it }
                field("FIRST CHANNEL", "0", first) { first = it }
                if (bad) Text(SN_PLAN_ERR, color = Palette.danger, fontFamily = Mono, fontSize = d.sp(10f))
            }
        },
        confirmButton = { TextButton({
            val plan = SmartNet.enteredPlan(num(base), num(high), num(step), num(first))
            if (plan == null) bad = true else { Dispatch.setPlan(ccHz, plan); close() }
        }) { Text("SAVE", color = accent, fontFamily = Mono) } },
        dismissButton = { Row {
            if (kept) TextButton({ Dispatch.setPlan(ccHz, null); close() }) { Text("FORGET", color = Palette.muted, fontFamily = Mono) }
            TextButton(close) { Text("CANCEL", color = Palette.muted, fontFamily = Mono) }
        } })
}

/** Add, list or drop the listener's own scan ranges (low to high MHz). They scan with the bands and become pickable chips. */
@Composable
private fun RangesDialog(accent: Color, close: () -> Unit) {
    val d = rememberDims()
    val custom by Apps.fleetCustom.collectAsState()
    var lo by remember { mutableStateOf("") }; var hi by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    @Composable
    fun field(label: String, hint: String, v: String, set: (String) -> Unit) {
        OutlinedTextField(v, { set(it.take(12)) }, singleLine = true, label = { Text(label, fontFamily = Mono, fontSize = d.sp(10f)) },
            placeholder = { Text(hint, fontFamily = Mono, color = Palette.muted) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(14f)),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Palette.line, cursorColor = accent))
    }
    AlertDialog(onDismissRequest = close, containerColor = Palette.surface, titleContentColor = Palette.ink, textContentColor = Palette.ink,
        title = { Text("SCAN RANGES", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text("Ranges you add scan alongside the bands and appear as chips you can pick, including inside the ham bands AUTO otherwise skips. Low and high in MHz.",
                    fontFamily = Mono, fontSize = d.sp(11f))
                if (custom.isEmpty()) Text("no ranges yet", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                for (b in custom) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    Text("${b.label} MHz", fontFamily = Mono, fontSize = d.sp(11f), modifier = Modifier.weight(1f))
                    Chip("✕ REMOVE", false, accent) { Apps.setFleetCustom(custom.filter { it.id != b.id }) }
                }
                field("LOW MHz", "420", lo) { lo = it }
                field("HIGH MHz", "430", hi) { hi = it }
                if (bad) Text(FleetCustom.RANGE_ERR, color = Palette.danger, fontFamily = Mono, fontSize = d.sp(10f))
            }
        },
        confirmButton = { TextButton({
            val l = FleetCustom.parseMhz(lo); val h = FleetCustom.parseMhz(hi)
            if (l == null || h == null || !FleetCustom.rangeOk(l, h, custom.size)) bad = true
            else { bad = false; Apps.setFleetCustom(custom + FleetCustom.band("C${System.currentTimeMillis()}", l, h)); lo = ""; hi = "" }
        }) { Text("ADD RANGE", color = accent, fontFamily = Mono) } },
        dismissButton = { TextButton(close) { Text("CLOSE", color = Palette.muted, fontFamily = Mono) } })
}

/** Pin one frequency to one protocol (or AUTO to go back to scanning). The receiver holds there and reads only that. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForceDialog(accent: Color, startHz: Long, close: () -> Unit) {
    val d = rememberDims()
    val cur by Apps.fleetForce.collectAsState()
    var hz by remember { mutableStateOf(if (startHz > 0) String.format(java.util.Locale.US, "%.5f", startHz / 1e6) else "") }
    var bad by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, containerColor = Palette.surface, titleContentColor = Palette.ink, textContentColor = Palette.ink,
        title = { Text("ONE FREQUENCY", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text("Pin a single frequency to one decoder and hold there instead of scanning, for a channel that will not classify itself. AUTO goes back to the band scan. Frequency in MHz.",
                    fontFamily = Mono, fontSize = d.sp(11f))
                OutlinedTextField(hz, { hz = it.take(12) }, singleLine = true, label = { Text("MHz", fontFamily = Mono, fontSize = d.sp(10f)) },
                    placeholder = { Text("422.100", fontFamily = Mono, color = Palette.muted) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(14f)),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Palette.line, cursorColor = accent))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                    for ((k, l) in FleetCustom.FORCE_PROTOS) Chip(l, (cur?.proto ?: "") == k, accent) {
                        if (k.isEmpty()) { Apps.setFleetForce(null); close() }
                        else {
                            val h = FleetCustom.parseMhz(hz)
                            if (h == null || !FleetCustom.forceOk(h)) bad = true else { Apps.setFleetForce(ForceProto(h, k)); close() }
                        }
                    }
                }
                if (bad) Text(FleetCustom.FORCE_ERR, color = Palette.danger, fontFamily = Mono, fontSize = d.sp(10f))
            }
        },
        confirmButton = { TextButton(close) { Text("CLOSE", color = Palette.muted, fontFamily = Mono) } })
}

/** Decryption keys: manual TEA1/NXDN/ADP entry, and the TEA1 sieve that brute-forces the key from captured voice. */
@Composable
private fun KeysDialog(accent: Color, close: () -> Unit) {
    val d = rememberDims()
    val prefs by Dispatch.prefs.collectAsState()
    val progress by Dispatch.tea1Progress.collectAsState()
    val ready by Apps.fleet.tea1Ready.collectAsState()
    var tea1 by remember { mutableStateOf(if (prefs.tea1Key >= 0) prefs.tea1Key.toString(16).uppercase().padStart(8, '0') else "") }
    var nxdn by remember { mutableStateOf(if (prefs.nxdnKey >= 0) prefs.nxdnKey.toString() else "") }
    var adp by remember { mutableStateOf(prefs.adp?.joinToString("") { "%02x".format(it) }?.uppercase() ?: "") }
    var des by remember { mutableStateOf(prefs.des?.let { java.lang.Long.toHexString(it).uppercase().padStart(16, '0') } ?: "") }
    var deskid by remember { mutableStateOf(if (prefs.desKid >= 0) prefs.desKid.toString(16).uppercase().padStart(4, '0') else "") }
    var err by remember { mutableStateOf("") }
    LaunchedEffect(prefs.tea1Key) { if (prefs.tea1Key >= 0) tea1 = prefs.tea1Key.toString(16).uppercase().padStart(8, '0') }
    LaunchedEffect(prefs.nxdnKey) { if (prefs.nxdnKey >= 0) nxdn = prefs.nxdnKey.toString() }
    @Composable
    fun field(label: String, hint: String, v: String, set: (String) -> Unit) {
        OutlinedTextField(v, set, singleLine = true, label = { Text(label, fontFamily = Mono, fontSize = d.sp(10f)) },
            placeholder = { Text(hint, fontFamily = Mono, color = Palette.muted) },
            textStyle = TextStyle(fontFamily = Mono, color = Palette.ink, fontSize = d.sp(14f)),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = accent, unfocusedBorderColor = Palette.line, cursorColor = accent))
    }
    fun apply(): Boolean {
        val t = tea1.trim().replace(" ", "")
        val tKey: Long = when {
            t.isEmpty() -> -1
            t.matches(Regex("[0-9a-fA-F]{8}")) -> t.toLong(16)
            t.matches(Regex("[0-9a-fA-F]{20}")) -> tea1InitKeyRegister(IntArray(10) { t.substring(it * 2, it * 2 + 2).toInt(16) }).toLong() and 0xFFFFFFFFL
            else -> { err = "TEA1: 20 hex (80-bit key) or 8 hex (32-bit register)"; return false }
        }
        val n = nxdn.trim()
        val nKey: Int = if (n.isEmpty()) -1 else (n.toIntOrNull()?.takeIf { it in 0..32767 } ?: run { err = "NXDN: 0 to 32767"; return false })
        val a = adp.trim().replace(" ", "")
        val aKey: IntArray? = if (a.isEmpty()) null else if (a.matches(Regex("[0-9a-fA-F]{10}"))) IntArray(5) { a.substring(it * 2, it * 2 + 2).toInt(16) } else { err = "ADP: 10 hex digits"; return false }
        val dRaw = des.trim().replace(" ", "")
        val dKey: Long? = if (dRaw.isEmpty()) null else if (dRaw.matches(Regex("[0-9a-fA-F]{16}"))) java.lang.Long.parseUnsignedLong(dRaw, 16) else { err = "DES: 16 hex digits"; return false }
        val dkRaw = deskid.trim().replace(" ", "")
        val dKid: Int = if (dKey == null || dkRaw.isEmpty()) -1 else (dkRaw.toIntOrNull(16)?.takeIf { it in 0..0xffff } ?: run { err = "DES key ID: up to 4 hex (0-FFFF)"; return false })
        Dispatch.setKeys(tKey, nKey, aKey, dKey, dKid)
        return true
    }
    AlertDialog(onDismissRequest = close, containerColor = Palette.surface, titleContentColor = Palette.ink, textContentColor = Palette.ink,
        title = { Text("DECRYPTION KEYS", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text("Keys to decrypt live calls. TEA1 is 80 bits (20 hex) or the 32-bit register (8 hex). NXDN scrambler is 0-32767. P25 ADP is 40 bits (10 hex). P25 DES is 64 bits (16 hex); set its key ID (from the call's ENCRYPTION SYNC) so it decrypts only matching calls and leaves the rest encrypted, or leave the key ID blank to try any DES call. Empty clears a key.",
                    fontFamily = Mono, fontSize = d.sp(11f))
                field("TEA1", "80-bit hex or 32-bit register", tea1) { tea1 = it.take(20) }
                field("NXDN", "0-32767", nxdn) { nxdn = it.take(5) }
                field("ADP", "40-bit hex (10 chars)", adp) { adp = it.take(10) }
                field("DES", "64-bit hex (16 chars)", des) { des = it.take(16) }
                field("DES KEY ID", "hex, blank = any", deskid) { deskid = it.take(4) }
                if (err.isNotEmpty()) Text(err, color = Palette.danger, fontFamily = Mono, fontSize = d.sp(10f))
                Text("TEA1 KEY SIEVE", fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), color = accent)
                when {
                    prefs.tea1Key >= 0 -> Text("TEA1 key is set. The sieve recovers the 32-bit register from about 24 captured encrypted voice slots.", fontFamily = Mono, fontSize = d.sp(10f), color = Palette.muted)
                    progress >= 0 -> {
                        Text("Recovering TEA1 key on all cores... ${"%.1f".format(progress * 100)}%", fontFamily = Mono, fontSize = d.sp(10f))
                        Box(Modifier.fillMaxWidth().height(d.dp(6f)).background(Palette.line)) {
                            Box(Modifier.fillMaxWidth(progress.toFloat().coerceIn(0f, 1f)).height(d.dp(6f)).background(accent))
                        }
                    }
                    ready >= 4 -> TextButton({ Dispatch.tea1Crack() }) { Text("RECOVER TEA1 KEY ($ready SLOTS)", color = accent, fontFamily = Mono) }
                    else -> Text("Tune encrypted TETRA voice and wait for clean slots to be captured, then a RECOVER button appears here.", fontFamily = Mono, fontSize = d.sp(10f), color = Palette.muted)
                }
            }
        },
        confirmButton = { TextButton({ err = ""; if (apply()) close() }) { Text("APPLY", color = accent, fontFamily = Mono) } },
        dismissButton = { TextButton(close) { Text("CLOSE", color = Palette.muted, fontFamily = Mono) } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlKv(kv: List<Pair<String, String>>) {
    val d = rememberDims()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(12f))) {
        for ((k, v) in kv) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            if (k.isNotEmpty()) Text(k, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp)
            Text(v, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
        }
    }
}

/** A labeled row of chips; a lit one (heard, or the rest channel) in the system's color. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlChips(label: String, chips: List<Pair<String, Boolean>>, col: Color, onTap: ((Int) -> Unit)? = null) {
    val d = rememberDims()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(5f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f)), itemVerticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
        chips.forEachIndexed { i, (t, lit) ->
            val m = Modifier.clip(RoundedCornerShape(50)).border(1.dp, if (lit) col else Palette.line, RoundedCornerShape(50)).background(if (lit) col.copy(alpha = 0.14f) else Color.Transparent)
            Text(t, color = if (lit) Palette.ink else Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1,
                modifier = (if (onTap != null) m.clickable { onTap(i) } else m).padding(horizontal = d.dp(7f), vertical = d.dp(2f)))
        }
    }
}

/** A channel table as heard: identifier, base, step, offset and kind. */
@Composable
private fun IdenTable(idens: List<Iden>) {
    val d = rememberDims()
    if (idens.isEmpty()) { Text("no channel table heard yet", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f)); return }
    val cols = listOf(0.12f, 0.28f, 0.2f, 0.2f, 0.2f)
    @Composable
    fun row(cells: List<String>, head: Boolean) = Row(Modifier.fillMaxWidth()) {
        cells.forEachIndexed { i, c -> Text(c, color = if (head) Palette.muted else Palette.ink, fontFamily = Mono, fontWeight = if (head) FontWeight.Bold else FontWeight.Normal,
            fontSize = d.sp(if (head) 8f else 9.5f), maxLines = 1, modifier = Modifier.weight(cols[i])) }
    }
    Column {
        row(listOf("ID", "BASE MHz", "STEP", "OFFSET", "KIND"), true)
        for (i in idens) row(listOf("${i.iden}", "%.5f".format(java.util.Locale.US, i.base / 1e6), "%.3fk".format(java.util.Locale.US, i.spacing / 1e3),
            (if (i.txOffset >= 0) "+" else "") + "%.3f".format(java.util.Locale.US, i.txOffset / 1e6), if (i.tdma) "TDMA ×${i.slots}" else i.form), false)
    }
}

/** Per-talkgroup activity over the last 10 minutes, busiest first. */
@Composable
private fun TgBars(s: FleetSnap, now: Long, colorOf: (String) -> Color, pick: (String) -> Unit) {
    val d = rememberDims()
    val tgs = s.tgs.filter { it.recent.isNotEmpty() }.sortedWith(compareByDescending<com.rocketgod.mayhem.core.fleet.TgRow> { it.recent.size }.thenByDescending { it.lastMs }).take(14)
    if (tgs.isEmpty()) { FlDim("talkgroup activity over the last 10 minutes shows here"); return }
    val top = tgs.maxOf { it.recent.size }.coerceAtLeast(1)
    Column(Modifier.fillMaxWidth().panel().padding(d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        for (t in tgs) Row(Modifier.fillMaxWidth().clickable { pick("tg:${t.key}") }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(TgNames.label(t.sys, t.tg), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), modifier = Modifier.width(d.dp(84f)), maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlBar(t.recent.size.toFloat() / top, colorOf(t.sys), Modifier.weight(1f).height(d.dp(7f)))
            Text("${t.recent.size} · ${flAgo(now - t.lastMs)}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1)
        }
    }
}

/** One grant on the feed: talkgroup, source, channel in MHz, slot and flags; a fresh one flashes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GrantLine(g: GrantRow, now: Long, col: Color, pick: (String) -> Unit) {
    val d = rememberDims()
    val flash = max(0f, 1 - (now - g.ms) / 1200f)
    val lp = g.lpcn ?: -1
    val nx = g.sys.startsWith("NXDN") || g.sys.startsWith("SMARTNET") || g.sys.startsWith("MPT1327") || g.sys.startsWith("EDACS") || g.sys.startsWith("LTR") || g.ch.startsWith("LSN")
    val ch = if (g.hz > 0) mhz(g.hz) + (if (g.tdma) " · TDMA S${g.slot + 1}" else if (nx) " · ${g.ch}" else if (lp >= 0) " · TS${g.slot + 1} · LPCN $lp" else "")
        else g.ch + (if (nx) "" else if (lp >= 0) " · TS${g.slot + 1}" else if (g.tdma && g.slot >= 0) " · TS${g.slot + 1}" else "")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dp(8f))).background(Brush.horizontalGradient(listOf(col.copy(alpha = 0.06f + 0.25f * flash), Palette.panel)))
        .border(1.dp, if (g.emergency) Palette.danger else col.copy(alpha = 0.3f + 0.6f * flash), RoundedCornerShape(d.dp(8f)))
        .clickable(enabled = g.group) { pick("tg:${g.sys}/${g.tg}") }.padding(horizontal = d.dp(8f), vertical = d.dp(5f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Box(Modifier.size(d.dp(4f), d.dp(18f)).background(col, RoundedCornerShape(2.dp)))
        Text(flClock(g.ms), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        Text(if (g.group) TgNames.label(g.sys, g.tg) else "UNIT ${DispatchView.tgText(g.sys, g.tg)}", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1)
        Text(if (g.src != 0) "← ${g.src}" else "", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), maxLines = 1, modifier = Modifier.weight(1f))
        Text(ch, color = col, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), maxLines = 1)
        if (g.emergency) FlPill("EMERG", Palette.danger)
        if (g.encrypted) FlPill("ENC", Palette.accent2)
        if (g.kind == "datagrant") FlPill("DATA", Palette.muted) else if (g.kind == "u2u") FlPill("PRIVATE", Palette.muted)
    }
}

/** One carrier in the span: class, role, level, identity and state. */
@Composable
private fun FreqLine(c: CarrierRow, s: FleetSnap, now: Long, selected: Boolean, col: Color, pick: (String) -> Unit) {
    val d = rememberDims()
    val age = now - c.lastMs; val inSpan = c.hz > s.spanLo && c.hz < s.spanHi; val live = inSpan && age < 4_000
    val id = if (c.nac >= 0) "NAC ${hx(c.nac, 3)}" else if (c.cc >= 0) "CC ${c.cc}" else ""
    Row(Modifier.fillMaxWidth().alpha(if (live) 1f else 0.6f).panel(if (selected) col else Palette.line).clickable { pick("car:${c.key}") }.padding(horizontal = d.dp(8f), vertical = d.dp(5f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Box(Modifier.size(d.dp(8f)).background(if (col == Color.Transparent) Palette.line else col, CircleShape))
        Text(mhz(c.hz), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.width(d.dp(78f)))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text(c.cls.ifEmpty { if (c.decoding) "LISTENING" else "NOT HEARD YET" }, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
                if (c.callsign.isNotEmpty()) IdChip(c.callsign, now - c.callsignMs)
                // an analog carrier's MDC-1200 unit or FleetSync fleet and unit
                if (c.ident.isNotEmpty()) {
                    val who = Regex("^MDC-1200 UNIT (\\S+)|^FLEETSYNC I+ (\\S+)").find(c.ident)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: c.ident
                    IdChip(who + if (c.identEmergency) " EMERGENCY" else "", now - c.identMs, if (c.ident.startsWith("MDC")) "MDC" else "FS", if (c.identEmergency) Palette.danger else Palette.accent2)
                }
            }
            Text(listOf(c.role.uppercase() + if (c.tdma) " TDMA" else "", id).filter { it.isNotBlank() }.joinToString(" · "), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f))
            // a conventional channel (no system) is named from its one frequency
            if (c.sys.isEmpty()) Dispatch.agencyPos()?.let { p -> Atlas.data.value.at(c.hz, p.first, p.second).firstOrNull() }?.let { AgencyLine(it.name, it.kind) }
        }
        FlBar((2 * c.levelDb / 100).toFloat(), if (live) Palette.ok else Palette.muted, Modifier.width(d.dp(40f)).height(d.dp(5f)))
        Text("%.0f dB".format(java.util.Locale.US, c.levelDb), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1)
        Text(if (live) (if (c.decoding) "DECODING" else "LIVE") else if (inSpan) flAgo(age) else "OUT OF SPAN", color = if (c.decoding && live) Palette.ok else Palette.muted,
            fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.sp, maxLines = 1)
    }
}

// ------------------------------------------------------------------------------------------------ detail cards
/** A status chip on a card's header: its tone, and whether it pulses (something live). */
private enum class ChipTone { PLAIN, OK, RED, ACC }
private class CardChip(val text: String, val tone: ChipTone = ChipTone.PLAIN, val live: Boolean = false)
/** One section of a card: a narrow one sits beside another on a wide screen, a wide one takes the row. */
private class CardSec(val title: String, val wide: Boolean = false, val body: @Composable () -> Unit)

/** What kind of system it is, as the cards name it. */
private fun sysType(x: SystemRow, s: FleetSnap): String = when (x.proto) {
    "P25" -> if (s.carriers.any { it.sys == x.key && it.tdma } || s.calls.any { it.sys == x.key && it.tdma }) "P25 PHASE 1 AND 2" else "P25 PHASE 1"
    "DMR" -> when (x.trunk) {
        "CAPACITY PLUS" -> "DMR CAPACITY PLUS"; "LINKED CAPACITY PLUS" -> "DMR LINKED CAPACITY PLUS"; "CONNECT PLUS" -> "DMR CONNECT PLUS"
        "CAPACITY MAX" -> "DMR CAPACITY MAX"; "XPT" -> "DMR HYTERA XPT"; "TIER III" -> "DMR TIER III"; else -> "DMR"
    }
    "MPT1327" -> "MPT 1327"
    "EDACS" -> if (x.trunk.startsWith("EDACS EA")) "EDACS EXTENDED ADDRESSING ${x.trunk.drop(9)}" else x.trunk.ifEmpty { "EDACS" }
    "LTR" -> if (x.trunk == "LTR") "LTR" else "LTR PASSPORT"
    "NXDN" -> if (x.trunk.isNotEmpty()) "NXDN ${x.trunk}" else "NXDN"
    "SMARTNET" -> "MOTOROLA TYPE II"
    "DPMR" -> "dPMR"
    else -> x.proto
}
/** Only what has data: a field with no value is left out, never shown as a dash. */
private fun kvOf(vararg f: Pair<String, String?>): List<Pair<String, String>> = f.mapNotNull { (k, v) -> if (v.isNullOrEmpty()) null else k to v }
private fun hex(v: Int) = Integer.toHexString(v).uppercase()
private fun seenChip(ms: Long, now: Long) = if (now - ms < 15_000) CardChip("LIVE", ChipTone.OK) else CardChip("HEARD ${DispatchView.agoShort(now - ms).uppercase()} AGO")
private fun encChip(calls: List<CallRow>): CardChip? = DispatchView.encWord(calls).takeIf { it.isNotEmpty() }?.let { CardChip(it, if (calls.any { c -> c.encrypted }) ChipTone.ACC else ChipTone.OK) }

/** The selected unit, talkgroup, system or carrier as a card: a header with its status, then every section that has data. */
@Composable
private fun FleetCard(s: FleetSnap, sel: String, now: Long, view: Int, wide: Boolean, prefs: TgPrefs, me: Pair<Double, Double>?, colorOf: (String) -> Color, acts: DispatchActs,
                      modifier: Modifier, inline: Boolean, onMap: () -> Unit, onClose: () -> Unit) {
    val kind = sel.substringBefore(':'); val key = sel.substringAfter(':')
    val secs = ArrayList<CardSec>()
    val id: String; val kindLabel: String; val label: String; val col: Color; val chips = ArrayList<CardChip>()
    var mapBtn = false; var tgKey: String? = null
    when (kind) {
        "call" -> {
            // one call, everything the air said about it: when, where, who, and the security fields as sent
            val c = s.calls.firstOrNull { it.key == key }
            if (c == null) {
                // the call has dropped out of the live snapshot: fall back to its recording when one is kept
                val r = DispatchRec.rows.value.firstOrNull { it.id == key } ?: return
                FleetCard(s, "rec:${r.id}", now, view, wide, prefs, me, colorOf, acts, modifier, inline, onMap, onClose); return
            }
            val sys = s.systems.firstOrNull { it.key == c.sys }
            val rec = DispatchRecs.byCall(DispatchRec.rows.value)[DispatchRecs.matchKey(c)]
            val ag = acts.who.agency(c)
            col = if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted
            id = DispatchView.callWho(c); kindLabel = "CALL"; label = listOf(sys?.let { Dispatch.sysTitle(it) } ?: c.sys, if (c.site.isNotEmpty()) "SITE ${c.site}" else "").filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { DispatchView.protoLabel(c.proto, c.tdma) }
            if (c.onAir) chips.add(CardChip(if (s.playing == c.key) "PLAYING" else "ON THE AIR", ChipTone.OK, true))
            if (c.emergency) chips.add(CardChip("EMERGENCY", ChipTone.RED))
            DispatchView.secText(c).takeIf { it.isNotEmpty() }?.let { chips.add(CardChip(it, if (c.encrypted) ChipTone.ACC else ChipTone.OK)) }
            // play the recording when one has audio, else replay the audio still in memory
            if (rec != null && rec.audioMs > 0 && rec.audio.isNotEmpty()) secs.add(CardSec("AUDIO", true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleBox("▶ PLAY RECORDING", false, col) { DispatchRec.play(rec) }
                    CardNote("${flDur(rec.audioMs)} · ${rec.audio}")
                }
            }) else if (c.audioMs > 0) secs.add(CardSec("AUDIO", true) { ToggleBox("▶ REPLAY", false, col) { acts.replay(c.key) } })
            secs.add(CardSec("CALL", true) {
                CardKv(kvOf("STARTED" to flDate(c.startMs), "ENDED" to (if (!c.onAir && c.endMs > 0) "${flClock(c.endMs)}${if (c.end.isNotEmpty()) " · ${c.end}" else ""}" else null),
                    "LENGTH" to flDur((if (c.onAir) now else c.endMs) - c.startMs), "VOICE" to (if (c.voiceMs > 0) "%.1f s · ${c.frames} frames".format(java.util.Locale.US, c.voiceMs / 1000.0) else null),
                    "PROTOCOL" to DispatchView.protoLabel(c.proto, c.tdma), "FREQUENCY" to (if (c.hz > 0) "${mhz(c.hz)} MHz" else null), "SLOT" to (if (c.tdma || c.proto == "DMR") "${c.slot + 1}" else null),
                    "AGENCY" to (ag?.name?.ifEmpty { ag.own } ?: ag?.own),
                    (if (c.group) "TALKGROUP" else "UNIT CALLED") to (if (c.tg != 0) "${DispatchView.tgText(c.sys, c.tg)} · 0x${hex(c.tg).padStart(4, '0')}" else "not sent"),
                    "TALKGROUP NAME" to (if (c.group && c.tg != 0) TgNames.name(c.sys, c.tg) else ""),
                    "TALKER" to acts.who.talker(c), "UNITS HEARD" to (if (c.srcs.size > 1) c.srcs.joinToString(", ") else ""),
                    "WHERE" to (c.pos?.let { DispatchView.posText(it, me) } ?: ""),
                    "AUDIO" to (if (c.audioMs > 0) "${flDur(c.audioMs)} kept" else if (c.encrypted) "encrypted, not played" else "none decoded"),
                    "RECORDED" to (if (rec != null) (if (rec.audioMs > 0) "yes · ${rec.audio}" else "yes, no audio") else "")))
            })
            secs.add(CardSec("SECURITY AS SENT", true) {
                CardKv(kvOf("STATE" to DispatchView.secText(c).ifEmpty { if (c.encrypted) "ENCRYPTED" else "CLEAR" },
                    "ALGORITHM" to (if (c.algId >= 0) "${DispatchView.algName(c.algId)} · ALGID 0x${hex(c.algId).padStart(2, '0')}" else null),
                    "KEY ID" to (if (c.keyId >= 0) "0x${hex(c.keyId).padStart(4, '0')}" else null),
                    "MESSAGE INDICATOR" to (if (c.mi.isNotEmpty()) c.mi.uppercase() else null),
                    "DES BLOCK PAIR" to (if (c.algId == 0x81 && c.mi.length >= 16) "${c.mi.substring(0, 8).uppercase()} · ${c.mi.substring(8, 16).uppercase()}" else null),
                    "PRIVACY HEADER" to (if (c.pi.isNotEmpty()) c.pi.uppercase() else null),
                    "READ FROM" to (if (c.secFrom.isNotEmpty()) DispatchView.SEC_FROM[c.secFrom] ?: c.secFrom else null),
                    "GRANTED ENCRYPTED" to (if (c.protectedHint && !c.encrypted) "grant said protected, not confirmed by encryption sync" else null),
                    "LINK CONTROL" to (if (c.lcVerified) "confirmed by voice link control" else if (c.granted) "from grant only" else null)))
            })
            val site = sys?.sites?.firstOrNull { it.key == c.site }
            val sysKv = kvOf(
                "NAC" to (if (sys?.proto == "P25" && site != null && site.nac >= 0) site.nac.toString(16).uppercase().padStart(3, '0') else null),
                "WACN" to (if (sys != null && sys.wacn != 0) sys.wacn.toString(16).uppercase().padStart(5, '0') else null),
                "SYSTEM ID" to (if (sys != null && sys.sysId != 0) sys.sysId.toString(16).uppercase().padStart(3, '0') else null),
                "RFSS" to (if (site != null && site.rfss != 0) "${site.rfss}" else null),
                "SITE" to (site?.site?.takeIf { it != 0 }?.toString() ?: c.site.ifEmpty { null }),
                "COLOR CODE" to (if (sys?.proto == "DMR" || sys?.proto == "TETRA") "${sys.cc}" else null),
                "NETWORK" to (if (sys != null && sys.net >= 0) "${sys.net}" else null),
                "MANUFACTURER ID" to (if (sys != null && sys.fid != 0) "0x${sys.fid.toString(16).uppercase().padStart(2, '0')}" else null),
                "MODEL" to sys?.model?.ifEmpty { null },
                "TRUNKING" to sys?.trunk?.ifEmpty { null },
                "SECURITY" to sys?.security?.ifEmpty { null },
                "CW ID" to (c.cwId.ifEmpty { sys?.cwId }?.ifEmpty { null }),
            )
            if (sysKv.isNotEmpty()) secs.add(CardSec("SYSTEM", true) { CardKv(sysKv) })
            val codecLabel = mapOf("imbe" to "IMBE (P25 Phase 1)", "ambe2" to "AMBE+2 (half rate)", "tetra" to "TETRA ACELP", "fm" to "analog FM", "provoice" to "ProVoice")
            val sigKv = kvOf(
                "CODEC" to (codecLabel[c.codec] ?: c.codec).ifEmpty { null },
                "SIGNAL LEVEL" to (if (c.levelDb != 0.0) "%.1f dB".format(java.util.Locale.US, c.levelDb) else null),
                "PEAK LEVEL" to (if (c.peakDb != 0.0) "%.1f dB".format(java.util.Locale.US, c.peakDb) else null),
                "AUDIO LEVEL" to (if (c.audioDb != 0.0) "%.1f dBFS".format(java.util.Locale.US, c.audioDb) else null),
                "VOCODER FRAMES" to (if (c.decoded > 0) "${c.decoded}${if (c.badFrames > 0) " · ${c.badFrames} errors" else ""}" else null),
                "LOGICAL CHANNEL" to (if (c.lpcn != 0) "${c.lpcn}${if (c.chDerived) " (derived)" else ""}" else null),
            )
            if (sigKv.isNotEmpty()) secs.add(CardSec("SIGNAL", true) { CardKv(sigKv) })
            val open = ArrayList<Triple<String, String, String>>()
            if (c.tg != 0) open.add(Triple(DispatchView.callWho(c), if (c.group) "TALKGROUP" else "UNIT CALLED", if (c.group) "tg:${c.sys}/${c.tg}" else "unit:${c.sys}/${c.tg}"))
            for (u in c.srcs.take(12)) open.add(Triple("$u", "UNIT", "unit:${c.sys}/$u"))
            if (c.sys.isNotEmpty()) open.add(Triple(sys?.let { Dispatch.sysTitle(it) } ?: c.sys, "SYSTEM", "sys:${c.sys}"))
            if (open.isNotEmpty()) secs.add(CardSec("OPEN") { CardTags(open, col, acts) })
        }
        "unit" -> {
            val u = s.units.firstOrNull { it.key == key } ?: return
            val sys = s.systems.firstOrNull { it.key == u.sys }; val dmr = sys?.proto == "DMR"
            col = colorOf(u.sys)
            val full = Apps.fleet.unitDetail(u.key)
            val reports = full?.reports ?: u.reports; val trail = full?.trail ?: u.trail
            val calls = s.calls.filter { it.kind == "call" && it.sys == u.sys && (it.src == u.id || u.id in it.srcs || (!it.group && it.tg == u.id)) }
            val talking = calls.firstOrNull { it.onAir && (it.src == u.id || it.pos?.unit == u.id) }
            val alias = u.alias.ifEmpty { calls.firstOrNull { it.alias.isNotEmpty() }?.alias ?: "" }
            id = "${u.id}"; kindLabel = "UNIT"; label = listOf(alias, sys?.let { Dispatch.sysTitle(it) } ?: u.sys).filter { it.isNotEmpty() }.joinToString(" · ")
            chips.add(seenChip(u.lastMs, now))
            if (talking != null) chips.add(CardChip("TALKING NOW", ChipTone.OK, true))
            if (calls.any { it.emergency && (it.onAir || now - it.endMs < 600_000) }) chips.add(CardChip("EMERGENCY", ChipTone.RED))
            encChip(calls)?.let { chips.add(it) }
            mapBtn = u.lat != null && view != V_MAP
            // where: the track over the rest of the system's units, and what it gives
            val tr = trail.ifEmpty { if (u.lat != null && u.lon != null) listOf(TrailPt(u.lat, u.lon, u.posMs)) else emptyList() }
            val off = full?.offArea ?: u.offArea
            if (tr.isNotEmpty() || off > 0 || u.posMs > 0) secs.add(CardSec("WHERE", true) {
                if (tr.isNotEmpty()) {
                    val last = tr.last()
                    val others = s.units.filter { it.sys == u.sys && it.key != u.key && it.lat != null && it.lon != null && abs(it.lat - last.lat) < 0.6 && abs(it.lon - last.lon) < 0.8 }
                    val st = DispatchView.trackStats(tr); val dist = me?.let { DispatchView.distBearing(it.first, it.second, last.lat, last.lon) }
                    // a real map, the main map's tiles: the unit and its track over the rest of its system's units (dimmed),
                    // framed on the track and you; the others show where they fall in that view
                    val c = col.toArgb()
                    CardMap("unit:${u.key}", others.map { GeoItem(it.key, it.lat!!, it.lon!!, "${it.id}", GeoItem.Kind.STATION, color = c, alpha = 0.55f) } +
                        GeoItem(u.key, last.lat, last.lon, "${u.id}", GeoItem.Kind.STATION, color = c, pulse = talking != null),
                        u.key, if (tr.size > 1) listOf(GeoShape(u.key, tr.map { it.lat to it.lon }, true, c, sel = true)) else emptyList(),
                        if (dist != null && dist.mi < 60) me else null, tr.map { it.lat to it.lon }, acts)
                    StatTiles(listOfNotNull(
                        dist?.let { DispatchView.distText(it) to "FROM YOU · ${Math.round(it.deg)}°" },
                        st.mph?.let { v -> if (st.moving) Units.fmtSpeedKmh(v * Units.KM_PER_MI) to "HEADING ${st.dir} · ${st.course}°" else "STOPPED" to "NOT MOVING" },
                        "${st.fixes}" to (if (st.fixes == 1) "POSITION FIX" else if (st.spanMs > 0) "FIXES OVER ${DispatchView.spanShort(st.spanMs)}" else "FIXES"),
                        DispatchView.agoShort(now - last.ms) to "SINCE LAST FIX",
                        if (st.mi >= 0.05) Units.fmtDist(st.mi * Units.KM_PER_MI) to "TRAVELED" else null))
                    CardKv(kvOf("POSITION" to "%.5f, %.5f".format(java.util.Locale.US, last.lat, last.lon), "LAST FIX" to "${flClock(last.ms)}${if (u.posVerified) " · checked" else ""}"))
                }
                if (off > 0) CardNote("$off position ${if (off == 1) "report" else "reports"} outside the system's area, not placed")
                else if (tr.isEmpty()) CardNote(if (s.ref) "position reports outside the system's area, not placed" else "position reports waiting for your location to resolve")
            })
            if (calls.isNotEmpty()) secs.add(CardSec("CALLS") { CardCalls(calls, 10, now, me, colorOf, acts) })
            if (u.tgCounts.isNotEmpty()) secs.add(CardSec("TALKGROUPS") { CardTags(u.tgCounts.take(16).map { (tg, n) -> Triple(TgNames.label(u.sys, tg), "$n", "tg:${u.sys}/$tg") }, col, acts) })
            val site = u.site.ifEmpty { calls.firstOrNull { it.site.isNotEmpty() }?.site ?: "" }
            val slots = calls.filter { it.proto == "DMR" || it.proto == "TETRA" || it.tdma }.map { it.slot + 1 }.distinct()
            val freqs = (u.carriers.map { k -> s.carriers.firstOrNull { it.key == k }?.hz ?: k } + calls.map { it.hz }.filter { it > 0 }).distinct().sorted()
            val rest = if (dmr) (sys.sites.firstOrNull { it.label == site } ?: sys.sites.firstOrNull()) else null
            val dbs = reports.mapNotNull { it.db }
            secs.add(CardSec("RADIO") {
                CardKv(kvOf("UNIT ID" to "${u.id} · 0x${hex(u.id)}", "TALKER ALIAS" to alias, "SYSTEM" to (sys?.let { "${Dispatch.sysTitle(it)} · ${sysType(it, s)}" } ?: u.sys),
                    "SITE" to site, "COLOR CODE" to (if (dmr && sys.cc >= 0) "${sys.cc}" else null), "SLOT" to slots.joinToString(", ") { "TS$it" },
                    "REST CHANNEL" to (if (rest != null && rest.rest >= 0) "LCN ${rest.rest}" else null),
                    "WACN · SYSTEM" to (if (sys?.proto == "P25") "${hx(sys.wacn, 5)} · ${hx(sys.sysId, 3)}" else null),
                    "HEARD ON" to freqs.joinToString(" · ") { mhz(it) }, "GRANTS" to (if (u.grants > 0) "${u.grants}" else null), "CW ID" to sys?.callsign,
                    "FIRST HEARD" to "${flClock(u.firstMs)} · ${DispatchView.agoShort(now - u.firstMs)} ago", "LAST HEARD" to "${flClock(u.lastMs)} · ${DispatchView.agoShort(now - u.lastMs)} ago"))
                if (dbs.size >= 3 && dbs.max() - dbs.min() >= 1) Spark("SIGNAL · ${Math.round(dbs.min())} to ${Math.round(dbs.max())} dB", dbs.takeLast(40).map { max(1.0, it).toFloat() }, col)
            })
            activitySec(reports.map { it.ms } + calls.map { it.startMs }, now, col)?.let { secs.add(it) }
            if (reports.isNotEmpty()) secs.add(CardSec("EVERY REPORT · ${reports.size}", true) { CardReports(reports) })
        }
        "tg" -> {
            val t = s.tgs.firstOrNull { it.key == key }
            val tg = t?.tg ?: key.substringAfterLast('/').toIntOrNull() ?: return
            val sysKey = t?.sys ?: key.substringBeforeLast('/')
            val sys = s.systems.firstOrNull { it.key == sysKey }
            col = colorOf(sysKey); tgKey = key
            val calls = s.calls.filter { it.kind == "call" && it.group && it.sys == sysKey && it.tg == tg }
            val onAir = calls.firstOrNull { it.onAir }
            id = TgNames.label(sysKey, tg); kindLabel = "TALKGROUP"; label = sys?.let { Dispatch.sysTitle(it) } ?: sysKey
            chips.add(seenChip(max(t?.lastMs ?: 0L, calls.maxOfOrNull { if (it.onAir) now else it.endMs } ?: 0L), now))
            if (onAir != null) chips.add(CardChip(if (s.playing == onAir.key) "PLAYING" else "ON THE AIR", ChipTone.OK, true))
            if (calls.any { it.emergency }) chips.add(CardChip("EMERGENCY", ChipTone.RED))
            encChip(calls)?.let { chips.add(it) }
            val units = s.units.filter { it.sys == sysKey && (t?.members?.contains(it.id) == true || tg in it.groups) }.sortedByDescending { it.lastMs }
            val placed = units.filter { it.lat != null && it.lon != null }
            secs.add(CardSec("NAME", true) { TgNameField(sysKey, tg, col) })
            secs.add(CardSec("NOW", true) {
                StatTiles(listOf("${t?.grants ?: 0}" to "GRANTS", "${t?.recent?.size ?: 0}" to "IN 10 MIN", "${calls.size}" to "CALLS KEPT", "${units.size}" to "UNITS"))
                CardKv(kvOf("TALKGROUP" to "$tg · 0x${hex(tg)}", "SYSTEM" to sys?.let { "${Dispatch.sysTitle(it)} · ${sysType(it, s)}" },
                    "FIRST HEARD" to t?.let { flClock(it.firstMs) }, "LAST HEARD" to t?.let { "${flClock(it.lastMs)} · ${DispatchView.agoShort(now - it.lastMs)} ago" }))
            })
            if (calls.isNotEmpty()) secs.add(CardSec("RECENT CALLS") { CardCalls(calls, 14, now, me, colorOf, acts) })
            if (units.isNotEmpty()) secs.add(CardSec("UNITS · ${units.size}") {
                if (placed.isNotEmpty()) CardUnitsMap("tg:$key", placed, col, me, acts)
                CardTags(units.take(40).map { Triple("${it.id}", DispatchView.agoShort(now - it.lastMs), "unit:${it.key}") }, col, acts)
            })
            activitySec(t?.history.orEmpty().map { it.ms } + t?.recent.orEmpty() + calls.map { it.startMs }, now, col)?.let { secs.add(it) }
            if (t != null && t.history.isNotEmpty()) secs.add(CardSec("GRANTS", true) { Column(verticalArrangement = Arrangement.spacedBy(3.dp)) { for (g in t.history) GrantLine(g, now, col) {} } })
        }
        "sys" -> {
            val x = s.systems.firstOrNull { it.key == key } ?: return
            col = colorOf(x.key)
            val calls = s.calls.filter { it.kind == "call" && it.sys == x.key }
            val units = s.units.filter { it.sys == x.key }; val placed = units.filter { it.lat != null && it.lon != null }
            id = Dispatch.sysTitle(x); kindLabel = "SYSTEM"; label = x.label
            chips.add(if (s.carriers.any { it.sys == x.key && now - it.lastDecodeMs < 10_000 }) CardChip("LIVE", ChipTone.OK) else seenChip(x.lastMs, now))
            chips.add(CardChip(sysType(x, s)))
            encChip(calls)?.let { chips.add(it) }
            calls.count { it.onAir }.takeIf { it > 0 }?.let { chips.add(CardChip("$it ON THE AIR", ChipTone.OK, true)) }
            val tgs = s.tgs.filter { it.sys == x.key }.sortedWith(compareByDescending<com.rocketgod.mayhem.core.fleet.TgRow> { it.grants }.thenByDescending { it.lastMs })
            val busiest = if (tgs.isNotEmpty()) tgs.take(12).map { it.tg to it.grants }
                else calls.filter { it.group && it.tg != 0 }.groupingBy { it.tg }.eachCount().entries.sortedByDescending { it.value }.take(12).map { it.key to it.value }
            val (enc, n) = DispatchView.encShare(calls)
            secs.add(CardSec("OVERVIEW", true) {
                StatTiles(listOfNotNull("${x.sites.size}" to "SITES", "${units.size}" to "UNITS", "${if (x.tgs > 0) x.tgs else tgs.size}" to "TALKGROUPS", "${x.grants}" to "GRANTS",
                    if (n > 0) "${Math.round(100.0 * enc / n)}%" to "ENCRYPTED" else null))
                val ids = when (x.proto) {
                    "SMARTNET" -> arrayOf<Pair<String, String?>>("SYSTEM ID" to hx(x.sysId, 4), "CHANNEL PLAN" to x.sites.firstOrNull { it.time.isNotEmpty() }?.time)
                    "MPT1327" -> arrayOf<Pair<String, String?>>("SYSTEM IDENTITY" to "${x.sysId}", "CHANNEL PLAN" to x.sites.firstOrNull { it.time.isNotEmpty() }?.time)
                    "EDACS" -> arrayOf<Pair<String, String?>>((if (x.trunk.startsWith("EDACS EA")) "SYSTEM ID" else "SITE") to (if (x.trunk.startsWith("EDACS EA")) hx(x.sysId, 4) else "${x.sysId}"),
                        "CONTROL CHANNEL" to (if (x.cc > 0) "LCN ${x.cc}" else null), "CHANNEL PLAN" to x.sites.firstOrNull { it.time.isNotEmpty() }?.time)
                    "LTR" -> arrayOf<Pair<String, String?>>((if (x.trunk == "LTR") "AREA" else "SITE") to "${x.sysId}", "CHANNEL PLAN" to x.sites.firstOrNull { it.time.isNotEmpty() }?.time)
                    "NXDN" -> when (x.trunk) {
                        "CONVENTIONAL" -> arrayOf<Pair<String, String?>>("RAN" to "${x.sysId}")
                        "TYPE-D" -> arrayOf<Pair<String, String?>>("SITE CODE" to "${x.sysId}")
                        else -> arrayOf<Pair<String, String?>>("CATEGORY" to x.model, "SYSTEM CODE" to "${x.sysId}")
                    }
                    "TETRA" -> arrayOf<Pair<String, String?>>("MCC" to "${x.wacn}", "MNC" to "${x.sysId}", "COLOR CODE" to "${x.cc}", "AIR INTERFACE" to x.security.ifEmpty { null })
                    "P25" -> arrayOf<Pair<String, String?>>("WACN" to hx(x.wacn, 5), "SYSTEM" to hx(x.sysId, 3))
                    else -> arrayOf<Pair<String, String?>>("COLOR CODE" to "${x.cc}", "FEATURE SET" to (if (x.fid >= 0) "0x${hx(x.fid, 2)}" else null), "NETWORK" to (if (x.net >= 0) "${x.model} ${x.net}" else null))
                }
                CardKv(kvOf("TYPE" to sysType(x, s), *ids, "CW ID" to x.callsign, "FIRST HEARD" to "${flClock(x.firstMs)} · ${DispatchView.agoShort(now - x.firstMs)} ago",
                    "LAST HEARD" to "${flClock(x.lastMs)} · ${DispatchView.agoShort(now - x.lastMs)} ago", "ENCRYPTION" to (if (n > 0) "$enc of $n calls" else null)))
            })
            if (x.sites.isNotEmpty() || x.lpcns.isNotEmpty()) secs.add(CardSec("SITES AND CHANNELS") {
                for (st in x.sites) CardSite(x, st, col)
                if (x.lpcns.isNotEmpty()) {
                    if (x.proto == "NXDN") FlChips("CHANNELS", x.lpcns.map { "${if (x.trunk == "TYPE-D") "REPEATER" else "CH"} ${it.lpcn} ${mhz(it.hz)} · ${it.votes} heard" to true }, col)
                    else FlChips("LOGICAL CHANNELS", x.lpcns.map { "LPCN ${it.lpcn} ${mhz(it.hz)} · ${it.votes} calls" to true }, col)
                }
            })
            agencySec(x, s, col)?.let { secs.add(it) }
            secs.add(CardSec("TALKGROUP NAMES") { ImportNames(x.key, col) })
            if (busiest.isNotEmpty()) secs.add(CardSec("BUSIEST TALKGROUPS") { CardTags(busiest.map { (tg, c) -> Triple(TgNames.label(x.key, tg), "$c", "tg:${x.key}/$tg") }, col, acts) })
            if (placed.isNotEmpty()) secs.add(CardSec("COVERAGE") {
                CardUnitsMap("sys:${x.key}", placed, col, me, acts)
                val la0 = placed.minOf { it.lat!! }; val la1 = placed.maxOf { it.lat!! }; val lo0 = placed.minOf { it.lon!! }; val lo1 = placed.maxOf { it.lon!! }
                val h = DispatchView.distBearing(la0, lo0, la0, lo1).mi; val v = DispatchView.distBearing(la0, lo0, la1, lo0).mi
                CardKv(kvOf("UNITS PLACED" to "${placed.size} of ${units.size}", "AREA" to "${Units.fmtDist(max(0.1, h) * Units.KM_PER_MI)} × ${Units.fmtDist(max(0.1, v) * Units.KM_PER_MI)}"))
            })
            if (units.isNotEmpty()) secs.add(CardSec("UNITS · ${units.size}") {
                CardTags(units.sortedByDescending { it.lastMs }.take(40).map { Triple("${it.id}", DispatchView.agoShort(now - it.lastMs), "unit:${it.key}") }, col, acts)
                if (units.size > 40) CardNote("${units.size - 40} more")
            })
            activitySec(s.grants.filter { it.sys == x.key }.map { it.ms } + calls.map { it.startMs }, now, col)?.let { secs.add(it) }
            if (calls.isNotEmpty()) secs.add(CardSec("RECENT CALLS") { CardCalls(calls, 8, now, me, colorOf, acts) })
            if (x.proto == "P25" && x.idens.isNotEmpty()) secs.add(CardSec("CHANNEL TABLE", true) { IdenTable(x.idens) })
        }
        "rec" -> {
            val r = DispatchRec.rows.value.firstOrNull { it.id == key } ?: return
            col = if (r.sys.isNotEmpty()) colorOf(r.sys) else Palette.muted
            id = DispatchRecs.who(r); kindLabel = "RECORDED CALL"; label = listOf(r.sysLabel, if (r.site.isNotEmpty()) "SITE ${r.site}" else "").filter { it.isNotEmpty() }.joinToString(" · ")
            if (r.emergency) chips.add(CardChip("EMERGENCY", ChipTone.RED))
            chips.add(if (r.status.isNotEmpty()) CardChip(r.status, if (r.encrypted) ChipTone.ACC else ChipTone.PLAIN) else CardChip("AUDIO KEPT", ChipTone.OK))
            if (r.audio.isNotEmpty()) secs.add(CardSec("AUDIO", true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleBox("▶ PLAY", false, col) { DispatchRec.play(r) }
                    CardNote("${flDur(r.audioMs)} · ${DispatchRecs.sizeText(r.bytes)} · ${r.audio}")
                }
            })
            secs.add(CardSec("CALL", true) {
                CardKv(kvOf("STARTED" to "${flDate(r.startMs)} · ${flUtc(r.startMs)} UTC", "ENDED" to flClock(r.endMs), "LENGTH" to flDur(r.lenMs), "PROTOCOL" to DispatchView.protoLabel(r.proto, r.tdma),
                    "SYSTEM" to r.sysLabel, "SYSTEM KEY" to r.sys, "AGENCY" to r.agency, "SITE" to r.site, "FREQUENCY" to (if (r.hz > 0) "${mhz(r.hz)} MHz" else null),
                    (if (r.group) "TALKGROUP" else "UNIT CALLED") to (if (r.tg != 0) "${DispatchView.tgText(r.sys, r.tg)} · 0x${hex(r.tg)}" else null),
                    "TALKGROUP NAME" to r.tgName.ifEmpty { if (r.group) TgNames.name(r.sys, r.tg) else "" },
                    "UNIT" to (if (r.unit != 0) "${r.unit}" else null), "UNIT ALIAS" to r.unitAlias,
                    "EMERGENCY" to (if (r.emergency) "yes" else null), "ENCRYPTED" to (if (r.encrypted) "yes" else null),
                    "AUDIO" to (if (r.audioMs > 0) "${flDur(r.audioMs)} · ${r.audio}" else r.status)))
            })
            if (r.group && r.tg != 0) secs.add(CardSec("TALKGROUP") { CardTags(listOf(Triple(DispatchRecs.who(r), "", "tg:${r.sys}/${r.tg}")), col, acts) })
        }
        else -> {
            val c = s.carriers.firstOrNull { "${it.key}" == key } ?: return
            val sys = if (c.sys.isNotEmpty()) s.systems.firstOrNull { it.key == c.sys } else null
            col = if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted
            val calls = s.calls.filter { it.kind == "call" && abs(it.hz - c.hz) < 3_200 }
            id = mhz(c.hz); kindLabel = "CARRIER"; label = sys?.let { Dispatch.sysTitle(it) } ?: c.cls.ifEmpty { "not classed yet" }
            chips.add(if (now - c.lastDecodeMs < 10_000) CardChip("DECODING", ChipTone.OK) else if (now - c.lastMs < 4_000) CardChip("ON THE AIR", ChipTone.OK) else seenChip(c.lastMs, now))
            if (c.cls.isNotEmpty()) chips.add(CardChip(c.cls))
            if (c.role.isNotEmpty()) chips.add(CardChip(c.role.uppercase(), ChipTone.ACC))
            secs.add(CardSec("SIGNAL", true) {
                StatTiles(listOfNotNull("%.0f dB".format(java.util.Locale.US, c.levelDb) to "LEVEL · PEAK %.0f".format(java.util.Locale.US, c.peakDb),
                    if (c.blocks > 0) "${Math.round(100.0 * c.crcOk / max(1, c.blocks))}%" to "BLOCKS PASSING · ${c.crcOk}/${c.blocks}" else null,
                    if (c.frames > 0) "${c.frames}" to "FRAMES" else null, if (c.onMs > 0) DispatchView.spanShort(c.onMs) to "ON THE AIR" else null))
                CardKv(kvOf("FREQUENCY" to "${mhz(c.hz)} MHz", "SYSTEM" to sys?.let { "${Dispatch.sysTitle(it)} · ${sysType(it, s)}" },
                    "NAC" to (if (c.nac >= 0) hx(c.nac, 3) else null), "COLOR CODE" to (if (c.cc >= 0) "${c.cc}" else null), "LCN" to c.lcn,
                    "CW ID" to (if (c.callsign.isNotEmpty()) c.callsign + (if (c.callsignMs > 0) " · ${flClock(c.callsignMs)}" else "") else null),
                    "UNIT ID" to (if (c.ident.isNotEmpty()) c.ident + (if (c.identEmergency) " · EMERGENCY" else "") + " · ${flClock(c.identMs)}" else null),
                    "ENVELOPE" to "%.2f (constant near 0, linear near 0.3)".format(java.util.Locale.US, c.envCv), "EYE" to "%.2f".format(java.util.Locale.US, c.eye),
                    "FIRST HEARD" to flClock(c.firstMs), "LAST HEARD" to "${flClock(c.lastMs)} · ${DispatchView.agoShort(now - c.lastMs)} ago"))
            })
            if (calls.isNotEmpty()) secs.add(CardSec("CALLS ON THIS CHANNEL") { CardCalls(calls, 8, now, me, colorOf, acts) })
            activitySec(calls.map { it.startMs }, now, col)?.let { secs.add(it) }
            // a conventional channel: who holds the license on its frequency
            if (sys == null) {
                val pos = Dispatch.agencyPos()
                val hits = if (pos == null) emptyList() else Atlas.data.value.at(c.hz, pos.first, pos.second)
                if (hits.isNotEmpty()) secs.add(CardSec("AGENCY") { for (h in hits) AgencyHitRow(h, false, false, col, null) })
            }
        }
    }
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(14f))
    val scroll = rememberScrollState()
    Column(modifier.fillMaxWidth().then(if (inline) Modifier else Modifier.heightIn(max = d.dp(if (wide) 560f else 460f))).clip(shape).background(Palette.panel.copy(alpha = 0.97f))
        .border(1.5.dp, col.copy(alpha = 0.8f), shape).then(if (inline) Modifier else Modifier.scrollGlow(scroll).verticalScroll(scroll)).padding(d.dp(10f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
        CardHead(id, kindLabel, label, col, chips, now, wide, if (mapBtn) onMap else null, onClose)
        if (tgKey != null) PrefButtons(tgKey, prefs, acts)
        CardGrid(secs)
    }
}

/** The activity section: calls and reports in the last hour (30 bars) and the last day (24), when there were any. */
private fun activitySec(times: List<Long>, now: Long, col: Color): CardSec? {
    if (times.isEmpty()) return null
    val hr = DispatchView.activityBuckets(times, now, 3_600_000, 30); val day = DispatchView.activityBuckets(times, now, 86_400_000, 24)
    val inHour = hr.sum(); val inDay = day.sum()
    if (inHour == 0 && inDay <= inHour) return null
    return CardSec("ACTIVITY") {
        if (inHour > 0) Spark("LAST HOUR · $inHour", hr.map { it.toFloat() }, col)
        if (inDay > inHour) Spark("LAST DAY · $inDay", day.map { it.toFloat() }, col)
    }
}

/** The card's header: a big ID, what it is, its system, the status chips, and MAP and close. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardHead(id: String, kind: String, label: String, col: Color, chips: List<CardChip>, now: Long, wide: Boolean, onMap: (() -> Unit)?, onClose: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(12f))
    Row(Modifier.fillMaxWidth().clip(shape).background(Brush.linearGradient(listOf(col.copy(alpha = 0.24f), col.copy(alpha = 0.04f))))
        .border(1.dp, col.copy(alpha = 0.45f), shape).padding(horizontal = d.dp(11f), vertical = d.dp(9f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(if (wide) 14f else 10f))) {
        Column(Modifier.widthIn(max = d.dp(if (wide) 360f else 190f))) {
            val big = if (id.length > 12) (if (wide) 24f else 19f) else if (wide) 34f else 28f
            Text(id, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(big), letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = androidx.compose.ui.text.TextStyle(shadow = androidx.compose.ui.graphics.Shadow(col.copy(alpha = 0.55f), blurRadius = 18f)))
            Text(kind, color = col, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), letterSpacing = 3.sp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            if (label.isNotEmpty()) Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(5f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) { for (c in chips) StatusChip(c, now) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(d.dp(5f)), horizontalAlignment = Alignment.End) {
            ToggleBox("✕", false, col) { onClose() }
            if (onMap != null) ToggleBox("MAP", false, col) { onMap() }
        }
    }
}

@Composable
private fun StatusChip(c: CardChip, now: Long) {
    val d = rememberDims()
    val tone = when (c.tone) { ChipTone.OK -> Palette.ok; ChipTone.RED -> Palette.danger; ChipTone.ACC -> Palette.accent2; ChipTone.PLAIN -> Palette.muted }
    val filled = c.tone == ChipTone.RED
    Row(Modifier.clip(RoundedCornerShape(50)).background(if (filled) tone else Color.Transparent).border(1.dp, tone.copy(alpha = if (c.tone == ChipTone.PLAIN) 0.4f else 0.6f), RoundedCornerShape(50))
        .padding(horizontal = d.dp(8f), vertical = d.dp(3f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        if (c.live) Box(Modifier.size(d.dp(6f)).alpha(if ((now / 500) % 2 == 1L) 0.25f else 1f).background(tone, CircleShape))
        Text(c.text, color = if (filled) Color.White else tone, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(8.5f), letterSpacing = 1.2.sp, maxLines = 1)
    }
}

/** The sections: one column on a phone, two side by side where the card is wide enough; a wide section takes the row. */
@Composable
private fun CardGrid(secs: List<CardSec>) {
    val d = rememberDims()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val two = maxWidth >= d.dp(600f)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            if (!two) for (x in secs) SecBox(x, Modifier.fillMaxWidth())
            else {
                var i = 0
                while (i < secs.size) {
                    val a = secs[i]
                    if (a.wide) { SecBox(a, Modifier.fillMaxWidth()); i++; continue }
                    val b = secs.getOrNull(i + 1)?.takeIf { !it.wide }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalAlignment = Alignment.Top) {
                        SecBox(a, Modifier.weight(1f))
                        if (b != null) SecBox(b, Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
                    }
                    i += if (b != null) 2 else 1
                }
            }
        }
    }
}

@Composable
private fun SecBox(x: CardSec, modifier: Modifier) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(10f))
    Column(modifier.clip(shape).background(Palette.surface.copy(alpha = 0.55f)).border(1.dp, Palette.line, shape).padding(horizontal = d.dp(11f), vertical = d.dp(10f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text(x.title, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), letterSpacing = 2.sp)
        x.body()
    }
}

@Composable
private fun CardKv(kv: List<Pair<String, String>>) {
    if (kv.isEmpty()) return
    SelectionContainer { FieldGrid(kv, labelWidth = 104f, minColumn = 260f) }
}

@Composable
private fun CardNote(text: String) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
}

/** Big numbers: a value and what it is. A zero is left out, never shown as a tile. */
@Composable
private fun StatTiles(stats: List<Pair<String, String>>) {
    val shown = stats.filter { it.first != "0" && it.first != "0%" }
    if (shown.isEmpty()) return
    val d = rememberDims()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = d.dp(6f)
        val cols = ((maxWidth + gap) / (d.dp(104f) + gap)).toInt().coerceIn(1, shown.size)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in shown.chunked(cols)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (i in 0 until cols) {
                    val t = row.getOrNull(i)
                    if (t == null) { Spacer(Modifier.weight(1f)); continue }
                    val shape = RoundedCornerShape(d.dp(8f))
                    Column(Modifier.weight(1f).clip(shape).background(Palette.panel).border(1.dp, Palette.line, shape).padding(horizontal = d.dp(8f), vertical = d.dp(7f)),
                        verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
                        Text(t.first, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(17f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.second, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.2.sp, maxLines = 2)
                    }
                }
            }
        }
    }
}

/**
 * The map on a detail card: the main map's tiles and markers at a fixed height, so the rest of the card stays in reach.
 * Framed on [fit] and you; one finger scrolls the card past it, two move it. A new card ([key]) starts a new view.
 */
@Composable
private fun CardMap(key: String, items: List<GeoItem>, selected: String?, shapes: List<GeoShape>, me: Pair<Double, Double>?, fit: List<Pair<Double, Double>>, acts: DispatchActs) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    androidx.compose.runtime.key(key) {
        GeoMapView(items, Palette.accent, Modifier.fillMaxWidth().height(d.dp(220f)).clip(shape).border(1.dp, Palette.line, shape),
            home = me, selected = selected, layers = GeoLayers(shapes = shapes), fitPts = fit + listOfNotNull(me), fitPins = true, steady = true,
            twoFinger = true, declutter = true, fitItems = false) { if (it != selected) acts.pick("unit:$it") }
    }
}

/** A talkgroup's or system's placed units on the card map, labeled, you with them when you are within 60 miles. */
@Composable
private fun CardUnitsMap(key: String, placed: List<UnitRow>, col: Color, me: Pair<Double, Double>?, acts: DispatchActs) {
    val c = col.toArgb()
    val near = me?.takeIf { m -> placed.any { DispatchView.distBearing(m.first, m.second, it.lat!!, it.lon!!).mi < 60 } }
    CardMap(key, placed.map { GeoItem(it.key, it.lat!!, it.lon!!, "${it.id}", GeoItem.Kind.STATION, color = c) }, null, emptyList(), near,
        placed.map { it.lat!! to it.lon!! }, acts)
}

/** A bar sparkline under its label: empty buckets as a thin baseline. */
@Composable
private fun Spark(label: String, b: List<Float>, col: Color) {
    if (b.isEmpty()) return
    val d = rememberDims()
    val line = Palette.line
    Column(verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        Text(label, color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8f), letterSpacing = 1.2.sp)
        Canvas(Modifier.fillMaxWidth().height(d.dp(34f))) {
            val top = max(1f, b.max()); val bw = size.width / b.size; val hh = size.height
            b.forEachIndexed { i, v ->
                val x = i * bw + 0.5f; val wd = max(1f, bw - 1f)
                if (v > 0) { val bh = (hh - 4f) * v / top + 2f; drawRoundRect(col, Offset(x, hh - bh), Size(wd, bh), CornerRadius(1.5f)) }
                else drawRect(line, Offset(x, hh - 2f), Size(wd, 2f))
            }
        }
    }
}

/** Tappable tags: a name and a count or age; a tap opens that unit or talkgroup. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardTags(tags: List<Triple<String, String, String>>, col: Color, acts: DispatchActs) {
    val d = rememberDims()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(5f)), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        for ((name, sub, sel) in tags) {
            val shape = RoundedCornerShape(d.dp(7f))
            Row(Modifier.clip(shape).background(Palette.panel).border(1.dp, col.copy(alpha = 0.45f), shape).clickable { acts.pick(sel) }.padding(horizontal = d.dp(8f), vertical = d.dp(4f)),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text(name, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), maxLines = 1)
                if (sub.isNotEmpty()) Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1)
            }
        }
    }
}

/** Calls, newest first, each with its replay where audio was kept. */
@Composable
private fun CardCalls(calls: List<CallRow>, n: Int, now: Long, me: Pair<Double, Double>?, colorOf: (String) -> Color, acts: DispatchActs) {
    val d = rememberDims()
    Column(verticalArrangement = Arrangement.spacedBy(d.dp(3f))) {
        for (c in calls.take(n)) CallLine(c, now, me, if (c.sys.isNotEmpty()) colorOf(c.sys) else Palette.muted, acts)
        if (calls.size > n) CardNote("${calls.size - n} more")
    }
}

/** A system's site: its channels, the logical channels with the rest one lit, its CW ID and neighbors. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardSite(x: SystemRow, st: SiteRow, col: Color) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.panel).border(1.dp, Palette.line, shape).padding(horizontal = d.dp(8f), vertical = d.dp(6f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(10f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f)), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(if (x.proto == "P25") "SITE ${st.label}" else st.label.uppercase(), color = col, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp)
            val chs = st.ccHz.joinToString(" · ") { mhz(it) } + if (st.callsign.isNotEmpty()) " · ${st.callsign}" else ""
            if (chs.isNotEmpty()) Text(chs, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            if (st.neighbors.isNotEmpty()) Text("${st.neighbors.size} neighbor${if (st.neighbors.size > 1) "s" else ""}", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
        if (st.lcns.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(4f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            for (l in st.lcns) {
                val c = if (l.lcn == st.rest) Palette.ok else if (l.lcn in st.busy) Palette.accent2 else Palette.muted
                Text("LCN ${l.lcn} ${mhz(l.hz)}", color = c, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1,
                    modifier = Modifier.clip(RoundedCornerShape(d.dp(5f))).border(1.dp, if (c == Palette.muted) Palette.line else c, RoundedCornerShape(d.dp(5f))).padding(horizontal = d.dp(6f), vertical = d.dp(1f)))
            }
        }
    }
}

/** Every report a unit sent, newest first: time, what and where, the decoded line, the block as sent. */
@Composable
private fun CardReports(reports: List<com.rocketgod.mayhem.core.fleet.UnitReport>) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    SelectionContainer {
        Column(Modifier.heightIn(max = d.dp(280f)).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
            for (r in reports.reversed().take(40)) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Text(flClock(r.ms), color = if (r.verified) Palette.ink else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), modifier = Modifier.width(d.dp(64f)))
                Column(Modifier.weight(1f)) {
                    Text("${r.kind} · ${mhz(r.hz)}" + (if (r.lat != null && r.lon != null) " · %.5f, %.5f".format(java.util.Locale.US, r.lat, r.lon) else ""), color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9.5f))
                    Text(r.text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
                    Text(r.hex, color = Palette.ink.copy(alpha = 0.55f), fontFamily = Mono, fontSize = d.sp(8.5f))
                }
            }
        }
    }
}

/** Choices sized to their labels that wrap onto another line rather than clip. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlSeg(labels: List<String>, selected: Int, accent: Color, modifier: Modifier, isOn: (Int) -> Boolean = { it == selected }, onPick: (Int) -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(9f))
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(d.dp(4f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        labels.forEachIndexed { i, label ->
            val on = isOn(i)
            Text(label, color = if (on) inkOn(accent) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp, maxLines = 1, softWrap = false,
                modifier = Modifier.clip(shape).background(if (on) accent else Palette.surface).border(1.dp, if (on) accent else Palette.line, shape).clickable { onPick(i) }
                    .padding(horizontal = d.dp(10f), vertical = d.dp(7f)))
        }
    }
}
