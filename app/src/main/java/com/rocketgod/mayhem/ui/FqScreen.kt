package com.rocketgod.mayhem.ui

import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.Bookmark
import com.rocketgod.mayhem.core.Bookmarks
import com.rocketgod.mayhem.core.Geo
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.core.atlas.APP_COLOR
import com.rocketgod.mayhem.core.atlas.FQ_AIR_KM
import com.rocketgod.mayhem.core.atlas.FQ_FREQ_KM
import com.rocketgod.mayhem.core.atlas.FQ_NEARBY_HZ
import com.rocketgod.mayhem.core.atlas.FQ_NEAR_KM
import com.rocketgod.mayhem.core.atlas.FQ_WORLD_PAGE
import com.rocketgod.mayhem.core.atlas.FqAgency
import com.rocketgod.mayhem.core.atlas.FqAirport
import com.rocketgod.mayhem.core.atlas.FqChan
import com.rocketgod.mayhem.core.atlas.FqData
import com.rocketgod.mayhem.core.atlas.FqExtra
import com.rocketgod.mayhem.core.atlas.FqFileStore
import com.rocketgod.mayhem.core.atlas.FqFilter
import com.rocketgod.mayhem.core.atlas.FqGroup
import com.rocketgod.mayhem.core.atlas.FqPlace
import com.rocketgod.mayhem.core.atlas.FqPos
import com.rocketgod.mayhem.core.atlas.FqReading
import com.rocketgod.mayhem.core.atlas.FqRow
import com.rocketgod.mayhem.core.atlas.FqSite
import com.rocketgod.mayhem.core.atlas.FqTarget
import com.rocketgod.mayhem.core.atlas.FqWorldHit
import com.rocketgod.mayhem.core.atlas.MODE_CATS
import com.rocketgod.mayhem.core.atlas.PLAN_CATS
import com.rocketgod.mayhem.core.atlas.SEC_COLOR
import com.rocketgod.mayhem.core.atlas.SEC_LABEL
import com.rocketgod.mayhem.core.atlas.SEC_ORDER
import com.rocketgod.mayhem.core.atlas.SVC_NAME
import com.rocketgod.mayhem.core.atlas.agencyOf
import com.rocketgod.mayhem.core.atlas.airSummary
import com.rocketgod.mayhem.core.atlas.airTypeRank
import com.rocketgod.mayhem.core.atlas.airports
import com.rocketgod.mayhem.core.atlas.areaRows
import com.rocketgod.mayhem.core.atlas.callRows
import com.rocketgod.mayhem.core.atlas.cardFreqs
import com.rocketgod.mayhem.core.atlas.catMatches
import com.rocketgod.mayhem.core.atlas.counts
import com.rocketgod.mayhem.core.atlas.findPlaces
import com.rocketgod.mayhem.core.atlas.findZips
import com.rocketgod.mayhem.core.atlas.fmtHz
import com.rocketgod.mayhem.core.atlas.fmtKm
import com.rocketgod.mayhem.core.atlas.FQ_AREA_MAX_KM
import com.rocketgod.mayhem.core.atlas.FQ_CLOSE_HZ
import com.rocketgod.mayhem.core.atlas.FQ_FREQ_MAX_KM
import com.rocketgod.mayhem.core.atlas.FqScan
import com.rocketgod.mayhem.core.atlas.ATLAS_TOL_HZ
import com.rocketgod.mayhem.core.atlas.FqSet
import com.rocketgod.mayhem.core.atlas.FqTile
import com.rocketgod.mayhem.core.atlas.areaPart
import com.rocketgod.mayhem.core.atlas.closeLabel
import com.rocketgod.mayhem.core.atlas.detailArea
import com.rocketgod.mayhem.core.atlas.distLabel
import com.rocketgod.mayhem.core.atlas.distParts
import com.rocketgod.mayhem.core.atlas.distSteps
import com.rocketgod.mayhem.core.atlas.freqPart
import com.rocketgod.mayhem.core.atlas.nearBands
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.atlas.freqGroups
import com.rocketgod.mayhem.core.atlas.freqRows
import com.rocketgod.mayhem.core.atlas.groupAgencies
import com.rocketgod.mayhem.core.atlas.identCandidates
import com.rocketgod.mayhem.core.atlas.kmBetween
import com.rocketgod.mayhem.core.atlas.listenFor
import com.rocketgod.mayhem.core.atlas.nameRows
import com.rocketgod.mayhem.core.atlas.nearestFixedKm
import com.rocketgod.mayhem.core.atlas.onFreq
import com.rocketgod.mayhem.core.atlas.parseQuery
import com.rocketgod.mayhem.core.atlas.placeFold
import com.rocketgod.mayhem.core.atlas.placeLabel
import com.rocketgod.mayhem.core.atlas.placeRadius
import com.rocketgod.mayhem.core.atlas.planChannels
import com.rocketgod.mayhem.core.atlas.planName
import com.rocketgod.mayhem.core.atlas.pushRecent
import com.rocketgod.mayhem.core.atlas.secOf
import com.rocketgod.mayhem.core.atlas.sections
import com.rocketgod.mayhem.core.atlas.sitesOf
import com.rocketgod.mayhem.core.atlas.targetFor
import com.rocketgod.mayhem.core.atlas.worldCounts
import com.rocketgod.mayhem.core.atlas.worldSections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/*
 * FQ's screens (twin of the web app's fq-ui.ts): home (near me, categories, closest safety and airports), results (a
 * place strip, filter chips, grouped sections with business and roaming folded) and a detail card (stats, mode mix,
 * LISTEN, a site map and the frequencies grouped by mode and band). The logic is core/atlas/Fq.kt, the downloads
 * FqData.kt; this file only draws and wires. It opens over the running app and never touches the radio: LISTEN closes
 * it and hands the frequency to the app that hears it.
 */

// ---- colors (the web's CSS custom properties) ------------------------------------------------------------------------

private val FQ_BIZ = Color(0xFF6F7D98)
private val FQ_BIZ_BAR = Color(0xFF3A4660)
private fun fqColor(token: String): Color = when (token) {
    "--fam-safety" -> Color(0xFFFF6B5E); "--fam-voice" -> Color(0xFF4C9DFF); "--fam-util" -> Color(0xFF8FA3C7)
    "--fam-bcast" -> Color(0xFFB28CFF); "--fam-air" -> Color(0xFFFFB547); "--fam-sea" -> Color(0xFF2FD4C8)
    "--fam-ham" -> Color(0xFF3DDC84); "--fam-duplex" -> Color(0xFFFFE14D); "--fam-space" -> Color(0xFF2FD4C8)
    "--fq-biz" -> FQ_BIZ; "--muted" -> Palette.muted
    else -> Palette.accent
}
private fun secColor(s: String) = fqColor(SEC_COLOR[s] ?: "--muted")
private fun appColor(app: String) = fqColor(APP_COLOR[app] ?: "--fam-ham")
private val MODE_TAG = mapOf("P25" to "P25", "DMR" to "DMR", "NXDN" to "NXDN", "TETRA" to "TETRA", "analog" to "ANALOG", "other" to "OTHER")
private val MODE_COLOR = mapOf("P25" to Color(0xFF4C9DFF), "DMR" to Color(0xFFB28CFF), "NXDN" to Color(0xFF2FD4C8), "TETRA" to Color(0xFFFFB547), "analog" to Color(0xFFA9B5CA), "other" to Color(0xFF56627A))
private val MODE_ORDER_DRAW = listOf("P25", "DMR", "NXDN", "TETRA", "analog", "other")
/** The section an agency's color comes from: a roaming one wears its kind's. */
private fun colorSec(a: FqAgency): String { val s = secOf(a); return if (s == "roam") (if (a.kind == "biz") "biz" else a.kind) else s }
private val NUM = NumberFormat.getIntegerInstance(Locale.US)
private fun n(v: Int) = NUM.format(v)
private fun mix(a: Color, b: Color, k: Float) = lerp(b, a, k)

// ---- icons, drawn as the mockup draws them -----------------------------------------------------------------------

private fun icon(name: String, stroke: Float, vararg parts: Pair<String, Boolean>): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for ((d, fill) in parts) addPath(addPathNodes(d), fill = if (fill) SolidColor(Color.Black) else null, stroke = if (fill) null else SolidColor(Color.Black),
            strokeLineWidth = stroke, strokeLineCap = StrokeCap.Round)
    }.build()
private fun circ(cx: Float, cy: Float, r: Float) = "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0"
private object FqIcons {
    val search = icon("search", 2f, circ(11f, 11f, 7f) + "M20 20l-3.5-3.5" to false)
    val gps = icon("gps", 2.2f, circ(12f, 12f, 4f) + "M12 2v3M12 19v3M2 12h3M19 12h3" to false)
    val pin = icon("pin", 2.2f, "M12 22s7-6.2 7-12a7 7 0 0 0-14 0c0 5.8 7 12 7 12z" + circ(12f, 10f, 2.5f) to false)
    val wave = icon("wave", 2.2f, "M2 12c2.5 0 2.5-6 5-6s2.5 12 5 12 2.5-12 5-12 2.5 6 5 6" to false)
    val chev = icon("chev", 2.4f, "m9 5 7 7-7 7" to false)
    val play = icon("play", 1f, "M8 5v14l11-7z" to true)
    val back = icon("back", 2.6f, "m15 5-7 7 7 7" to false)
    private const val STAR = "M12 2.5l2.9 6 6.6.9-4.8 4.6 1.2 6.5L12 17.4l-5.9 3.1 1.2-6.5L2.5 9.4l6.6-.9z"
    val star = icon("star", 2f, STAR to false)
    val starOn = icon("staron", 2f, STAR to true, STAR to false)
    val share = icon("share", 2.2f, "M4 12v7a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-7M12 3v12M7 8l5-5 5 5" to false)
    val x = icon("x", 2.6f, "M6 6l12 12M18 6 6 18" to false)
    val safety = icon("safety", 2.2f, "M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6z" to false)
    val gov = icon("gov", 2.2f, "M3 21h18M5 21V10l7-5 7 5v11M9 21v-6h6v6" to false)
    val air = icon("air", 1f, "M21 15.5v-2L13.5 9V4a1.5 1.5 0 0 0-3 0v5L3 13.5v2l7.5-2.5V18l-2 1.5V21l3.5-1 3.5 1v-1.5l-2-1.5v-5z" to true)
    val rail = icon("rail", 2.2f, "M9 3h6a3 3 0 0 1 3 3v7a3 3 0 0 1-3 3H9a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3zM6 11h12M9 20l-2 2M15 20l2 2M9 16v3M15 16v3" to false)
    val util = icon("util", 1f, "M13 2 4 14h7l-1 8 9-12h-7z" to true)
    val ham = icon("ham", 2.2f, "M12 21V9M8 21h8M12 9 7 3M12 9l5-6M4.5 8.5a8 8 0 0 0 0 7M19.5 8.5a8 8 0 0 1 0 7" to false)
    val sea = icon("sea", 2.2f, "M12 3v14M7 7h10M5 14a7 7 0 0 0 14 0M2 20c2 0 2-1 4-1s2 1 4 1 2-1 4-1 2 1 4 1 2-1 4-1" to false)
    val hand = icon("hand", 2.2f, "M9 6h6a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H9a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2zM14 6V2M10 11h4M10 15h4" to false)
    val biz = icon("biz", 2.2f, "M5 7h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2zM8 7V4h8v3" to false)
}

/** The home tiles: a category, its icon, color and the search it runs. */
private class HomeCat(val q: String, val label: String, val icon: ImageVector, val color: String, val count: (HomeCounts) -> Int?)
private val HOME_CATS = listOf(
    HomeCat("safety", "Safety", FqIcons.safety, "--fam-safety") { it.sec["ps"] ?: 0 },
    HomeCat("gov", "Gov", FqIcons.gov, "--fam-voice") { it.sec["gov"] ?: 0 },
    HomeCat("air", "Air", FqIcons.air, "--fam-air") { it.airports },
    HomeCat("transit", "Transit", FqIcons.rail, "--fam-bcast") { it.sec["trans"] ?: 0 },
    HomeCat("utility", "Utility", FqIcons.util, "--fam-util") { it.sec["util"] ?: 0 },
    HomeCat("ham", "Ham", FqIcons.ham, "--fam-ham") { null },
    HomeCat("marine", "Marine", FqIcons.sea, "--fam-sea") { null },
    HomeCat("gmrs", "GMRS", FqIcons.hand, "--fam-duplex") { null },
    HomeCat("business", "Business", FqIcons.biz, "--fq-biz") { it.sec["biz"] ?: 0 },
)
private data class HomeCounts(val all: Int, val sec: Map<String, Int>, val airports: Int)

// ---- the state under the screens (the web's FqUi class, less the drawing) ----------------------------------------

/** A frequency searched: its strip (the plan's name and where it is heard). */
private data class FreqStrip(val hz: Long, val exact: Boolean, val name: String, val target: FqTarget)
/** What the results screen shows: [place] searched around (null: near me), [alts] the other places the text could be. */
private data class Results(
    val q: String, val place: FqPlace?, val alts: List<FqPlace>, val freq: FreqStrip?,
    val agencies: List<FqAgency>, val nearby: List<FqAgency>, val airports: List<FqAirport>, val chans: List<FqChan>, val ref: FqPos,
    /** A worldwide name or category search (fq/w), nearest to [ref] first; null when the tiles around were searched. */
    val world: WorldRes? = null,
    /** The range chips (distance, and closeness on a frequency typed with decimals), or null when none apply. */
    val reach: Reach? = null,
    /** A search wider than its own reach, read a page of tiles at a time as the list scrolls. */
    val scan: ScanRes? = null,
    /** The place (or "name") the search was run with, so a range chip runs it again the same way. */
    val forced: Any? = null,
)
/** The distance steps and the one picked (km), the closeness steps and the one picked (Hz). */
private data class Reach(val steps: List<Double>, val km: Double, val close: List<Long>, val hz: Long)
/** What a search makes of the rows it read (a wide search makes it again after each page). */
private data class Built(val agencies: List<FqAgency>, val nearby: List<FqAgency>, val airports: List<FqAirport>, val target: FqTarget?)
/** A wide search: the tiles read so far, what it keeps of each, and how the results are made from what is kept. */
private data class ScanRes(val sc: FqScan, val pick: (FqTile) -> FqTile, val build: (FqSet) -> Built, val loading: Boolean)
/** A distance in the units picked in Settings. */
private fun dist(km: Double) = fmtKm(km, Units.current)
/** A frequency's results within [km], [wideHz] off it for the nearby groups. */
private fun freqBuilt(set: FqSet, f: FqReading.Freq, base: FqPos, km: Double, wideHz: Long): Built {
    val rows = freqRows(set, f, base, km, wideHz)
    val on = if (f.exact) rows.filter { onFreq(it.hz, f.hz) } else rows
    val ags = groupAgencies(on, base)
    if (!f.exact) return Built(ags, emptyList(), emptyList(), null)
    val onKeys = ags.map { it.key }.toSet()
    val nb = groupAgencies(rows.filter { !onFreq(it.hz, f.hz) && it.key !in onKeys }, base)
    val ap = airports(set, base, km).filter { a -> a.chans.any { abs(it.hz - f.hz) <= 5_000 } || a.uhf.any { onFreq(it.hz, f.hz) } }
    val pt = ags.firstOrNull { it.fixed }?.rows?.firstOrNull { onFreq(it.hz, f.hz) }
    return Built(ags, nb, ap, if (pt != null) targetFor(f.hz, pt.mode) else targetFor(f.hz))
}
/** A world search on screen: the hits read so far, the first [want] shown, more read as the list scrolls. */
private data class WorldRes(
    val text: String, val ref: FqPos,
    val hits: List<FqWorldHit>, val certain: Int, val left: Int, val want: Int, val more: Boolean, val loading: Boolean,
)
private fun worldId(h: FqWorldHit) = "${h.entry.t}|${h.entry.key}|${h.entry.id}"
private sealed class Detail {
    data class Agency(val a: FqAgency, val ref: FqPos) : Detail()
    data class Airport(val ap: FqAirport) : Detail()
    /** A far world hit's tiles are being read for its card. */
    data object Wait : Detail()
}
private data class Home(val counts: HomeCounts, val safety: List<FqAgency>, val airports: List<FqAirport>, val ref: FqPos, val me: Boolean)

private object FqModel {
    var q by mutableStateOf("")
    var res by mutableStateOf<Results?>(null)
    var det by mutableStateOf<Detail?>(null)
    var filter by mutableStateOf(FqFilter())
    var opened by mutableStateOf(emptySet<String>())
    var altsShown by mutableStateOf(false)
    var home by mutableStateOf<Home?>(null)
    var busy by mutableStateOf(false)
    var recent by mutableStateOf(emptyList<String>())
    /** Bumped when the results list should go back to its top. */
    var toTop by mutableIntStateOf(0)
    /** The sidecar extras read so far, by tile (null: none for that tile), and a counter that changes with them. */
    private val extras = HashMap<String, Map<Int, FqExtra>?>()
    var extrasVer by mutableIntStateOf(0)
    var wide = false
    /** Pages read with no scroll in between (a short list reads the next one by itself, twice at most). */
    var autoLoads = 0
    private var detTok = 0
    private var seq = 0
    private var timer: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ctx: Context? = null
    private var dataOrNull: FqData? = null
    val data: FqData get() = dataOrNull!!
    private var homeAt: FqPos? = null

    fun init(c: Context) {
        if (dataOrNull != null) return
        val app = c.applicationContext
        ctx = app
        dataOrNull = FqData(store = FqFileStore(File(app.filesDir, "atlas/v1")), airportsText = { runCatching { app.assets.open("airports.json").use { String(it.readBytes()) } }.getOrNull() })
        runCatching {
            val a = JSONArray(app.getSharedPreferences("mayhem", Context.MODE_PRIVATE).getString(RECENT_KEY, "[]"))
            recent = (0 until a.length()).mapNotNull { a.opt(it) as? String }.take(8)
        }
    }

    /** The device's position (a fix, or the last one kept), or null. */
    fun pos(): FqPos? = (Geo.fix.value ?: Geo.lastKnownPos())?.let { FqPos(it.first, it.second) }
    /** A rough position when there is none (the time zone's), or null. */
    private fun fallback(): FqPos? = Geo.zoneGuess()?.let { FqPos(it.first, it.second) }
    private fun ref(): Pair<FqPos?, Boolean> { val p = pos(); return if (p != null) p to true else fallback() to false }

    /** Opened: home (or the last results), drawn at once and filled as the tiles arrive. */
    fun open() { if (res == null) loadHome() }
    /** The position may have changed (a fix arrived): home is measured again when it moved. */
    fun moved() {
        if (res != null) return
        val p = pos() ?: return
        val h = homeAt
        if (h == null || home?.me != true || kmBetween(h.lat, h.lon, p.lat, p.lon) > 0.5) loadHome()
    }

    private fun remember(v: String) {
        recent = pushRecent(recent, v)
        ctx?.getSharedPreferences("mayhem", Context.MODE_PRIVATE)?.edit()?.putString(RECENT_KEY, JSONArray(recent).toString())?.apply()
    }

    // ---- loading -------------------------------------------------------------------------------------------------

    fun loadHome() {
        val (ref, me) = ref(); if (ref == null) { home = null; return }
        val s = ++seq
        busy = true
        scope.launch {
            val h = withContext(Dispatchers.IO) {
                val set = data.around(ref.lat, ref.lon, FQ_AIR_KM)
                val list = groupAgencies(areaRows(set, ref, FQ_NEAR_KM), ref).filter { it.fixed }
                val c = counts(list); val aps = airports(set, ref, FQ_AIR_KM).filter { it.chans.isNotEmpty() }
                val safety = list.filter { it.kind == "ps" }.sortedWith(compareBy<FqAgency> { it.km }.thenByDescending { it.freqs.size }).take(3)
                Home(HomeCounts(c.all, c.sec, aps.size), safety, aps.take(6), ref, me)
            }
            if (s != seq) return@launch
            home = h; homeAt = ref; busy = false
        }
    }

    fun onInput(v: String) {
        q = v
        timer?.cancel()
        if (v.isBlank()) { res = null; det = null; seq++; busy = false; loadHome(); return }
        timer = scope.launch { delay(220); search(v) }
    }
    fun submit(v: String) { timer?.cancel(); remember(v); scope.launch { search(v) } }
    fun clear() { timer?.cancel(); q = ""; res = null; det = null; seq++; busy = false; loadHome() }
    fun pick(v: String) { q = v; remember(v); scope.launch { search(v) } }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Runs a search: every reading of the text, the first with data shown, the places it could also be on the strip. */
    suspend fun search(text: String, forced: Any? = null, range: Pair<Double, Long>? = null) {
        val qq = parseQuery(text); q = text
        val s = ++seq
        val me = ref().first
        val base = me ?: FqPos(39.5, -98.35)
        busy = true; filter = FqFilter(); opened = emptySet(); altsShown = false
        if (!wide) det = null
        toTop++
        var place: FqPlace? = null; var alts = ArrayList<FqPlace>(); var freq: FreqStrip? = null
        var agencies: List<FqAgency> = emptyList(); var nearby: List<FqAgency> = emptyList(); var aps: List<FqAirport> = emptyList()
        val chans = ArrayList<FqChan>(); var outRef = base; var world: WorldRes? = null
        var reach: Reach? = null; var scan: ScanRes? = null
        fun done() { if (s != seq) return; busy = false; res = Results(text, place, alts, freq, agencies, nearby, aps, chans, outRef, world, reach, scan, forced); toTop++ }
        fun take(b: Built) { agencies = b.agencies; nearby = b.nearby; aps = b.airports }
        val licCats = qq.cats.filter { it !in PLAN_CATS }
        val planCats = qq.cats.filter { it in PLAN_CATS }

        // a frequency: every agency on it around the reference, the plan's name for it, what is licensed next to it
        val f = qq.readings.firstOrNull { it is FqReading.Freq } as FqReading.Freq?
        if (f != null) {
            val km = range?.first ?: FQ_FREQ_KM
            val close = if (f.exact) range?.second ?: 0L else 0L
            val wideHz = if (f.exact) max(FQ_NEARBY_HZ, close) else 0L
            reach = Reach(distSteps(FQ_FREQ_KM, FQ_FREQ_MAX_KM), km, if (f.exact) FQ_CLOSE_HZ else emptyList(), close)
            val build: (FqSet) -> Built = { set -> freqBuilt(set, f, base, km, wideHz) }
            val lo = if (f.exact) f.hz - ATLAS_TOL_HZ - wideHz else f.lo
            val hi = if (f.exact) f.hz + ATLAS_TOL_HZ + wideHz else f.hi
            val r = io { if (km <= FQ_FREQ_KM) build(data.around(base.lat, base.lon, FQ_FREQ_KM)) to null else scanFirst(base, km, { t -> freqPart(t, lo, hi) }, build) }
            if (s != seq) return
            take(r.first); scan = r.second
            freq = FreqStrip(f.hz, f.exact, planName(if (f.exact) f.hz else (f.lo + f.hi) / 2), r.first.target ?: targetFor(f.hz))
            done(); return
        }

        // channel plans (ham, marine, weather, GMRS, MURS, CB): their channels
        if (planCats.isNotEmpty() && qq.rest.isEmpty()) {
            for (c in planCats) chans.addAll(planChannels(c))
            done(); return
        }

        // a place to search around: forced from the strip, a postal code, an airport, or a city or county name
        place = forced as? FqPlace
        val text0 = qq.rest
        if (place == null && forced != "name" && text0.isNotEmpty()) {
            for (r in qq.readings) {
                when (r) {
                    is FqReading.Zip -> { val z = io { findZips(data.zipRows(r.code), r.code, me) }; if (z.isNotEmpty()) { if (place == null) place = z[0]; alts.addAll(z.drop(1).take(3)) } }
                    is FqReading.Airport -> {
                        val list = io { data.airportList() }
                        for (id in identCandidates(r.ident)) { val a = list[id]; if (a != null) { val p = FqPlace(id, a.third, "", a.first, a.second, 0.0, "a", id); if (place == null) place = p else alts.add(p); break } }
                    }
                    is FqReading.Place -> { val pl = io { findPlaces(data.placeRows(r.text), r.text, me) }; if (pl.isNotEmpty()) { if (place == null) place = pl[0]; alts.addAll(pl.filter { it != place }.take(4)) } }
                    else -> {}
                }
                if (s != seq) return
            }
        }
        // a call sign: the rows with it around (a place found for it is not asked for)
        val call = qq.readings.firstOrNull { it is FqReading.Call } as FqReading.Call?
        if (call != null && forced == null) {
            val ags = io { groupAgencies(callRows(data.around(base.lat, base.lon, FQ_FREQ_KM), call.call), base) }; if (s != seq) return
            if (ags.isNotEmpty()) { agencies = ags; done(); return }
        }
        // an airport: its card opens, and the results are what is around it
        val pa = place
        if (pa?.type == "a") {
            val ap = io { airports(data.around(pa.lat, pa.lon, 30.0), pa.pos, 30.0).firstOrNull { it.ident == pa.code } }; if (s != seq) return
            // its distance is from the device, as every other distance on the card
            if (ap != null) { val at = ap.copy(km = if (me != null) kmBetween(me.lat, me.lon, ap.lat, ap.lon) else ap.km); aps = listOf(at); det = Detail.Airport(at) }
        }

        // names and categories worldwide (fq/w), nearest first: from the place for "place + words" ("pasadena fire"
        // is fire from Pasadena), else from the device. A place alone, an airport and a ZIP alone keep the area search;
        // no world index yet, a mode or "business" alone, or nothing found fall back to it as well.
        if (if (pa != null) pa.type != "a" && licCats.isNotEmpty() else text0.isNotEmpty() || licCats.isNotEmpty()) {
            val placeWords = if (pa != null) placeFold(text0).split(' ').toSet() else emptySet()
            val wText = if (pa != null) placeFold(text).split(' ').filter { it.isNotEmpty() && it !in placeWords }.joinToString(" ") else text
            val wRef = pa?.pos ?: base
            val r = if (wText.isNotEmpty()) io { data.worldSearch(wText, wRef, FQ_WORLD_PAGE) } else null
            if (s != seq) return
            if (r != null && !r.plan.partial && r.hits.isNotEmpty()) {
                world = WorldRes(wText, wRef, r.hits, r.certain, r.left, FQ_WORLD_PAGE, r.hits.size > FQ_WORLD_PAGE || r.left > 0, false)
                outRef = wRef
                autoLoads = 0
                done(); return
            }
        }

        if (pa != null) {
            // around a place: its own agencies first, the category words as a filter
            val own = placeRadius(pa)
            val km = range?.first ?: own
            reach = Reach(distSteps(own, FQ_AREA_MAX_KM), km, emptyList(), 0L)
            val had = aps
            val words = if (pa.type == "c" || pa.type == "k") placeFold(pa.name).replace(Regex(" county$"), "").uppercase().split(' ').filter { it.isNotEmpty() } else emptyList()
            val build: (FqSet) -> Built = { set ->
                var list = groupAgencies(areaRows(set, pa.pos, km), pa.pos, words)
                for (c in licCats) list = list.filter { catMatches(c, it) }
                val ap = if (licCats.isEmpty() || "air" in licCats) had.ifEmpty { airports(set, pa.pos, km + 15).filter { it.chans.isNotEmpty() }.take(6) } else had
                Built(list, emptyList(), ap, null)
            }
            val r = io { if (km <= own) build(data.around(pa.lat, pa.lon, km + 5)) to null else scanFirst(pa.pos, km + 5, { t -> areaPart(t, pa.pos, km) }, build) }
            if (s != seq) return
            take(r.first); scan = r.second; outRef = pa.pos
            for (c in planCats) chans.addAll(planChannels(c))
            done(); return
        }

        // near the device: categories as a filter over what is around, else the agency name
        if (licCats.isNotEmpty() && text0.isEmpty()) {
            val km = range?.first ?: FQ_NEAR_KM
            reach = Reach(distSteps(FQ_NEAR_KM, FQ_AREA_MAX_KM), km, emptyList(), 0L)
            val build: (FqSet) -> Built = { set ->
                var list = groupAgencies(areaRows(set, base, km), base)
                for (c in licCats) list = list.filter { catMatches(c, it) }
                Built(list, emptyList(), if ("air" in licCats) airports(set, base, max(FQ_AIR_KM, km)).filter { it.chans.isNotEmpty() } else emptyList(), null)
            }
            val r = io { if (km <= FQ_NEAR_KM) build(data.around(base.lat, base.lon, FQ_NEAR_KM + 5)) to null else scanFirst(base, km + 5, { t -> areaPart(t, base, km) }, build) }
            if (s != seq) return
            take(r.first); scan = r.second
            done(); return
        }
        val r = io {
            val set = data.around(base.lat, base.lon, FQ_FREQ_KM)
            var list = groupAgencies(nameRows(set, text0), base)
            for (c in licCats) list = list.filter { catMatches(c, it) }
            // a roaming agency with a fixed site out of range is still found by its name: show it as fixed when it has any
            list.map { a -> if (a.fixed) a else a.copy(fixed = a.rows.any { it.radiusKm == 0.0 }) }
        }
        if (s != seq) return
        agencies = r
        done()
    }

    /** The first page of a wide search, its results made (on the IO thread). */
    private fun scanFirst(ref: FqPos, km: Double, pick: (FqTile) -> FqTile, build: (FqSet) -> Built): Pair<Built, ScanRes> {
        val sc = data.scanMore(data.scanStart(ref, km), pick)
        return build(sc.set) to ScanRes(sc, pick, build, false)
    }
    /** A range chip: the same search again, out to [km] or [hz] off the frequency (the chip lights at once). */
    fun setReach(km: Double?, hz: Long?) {
        val r = res ?: return; val x = r.reach ?: return
        val next = x.copy(km = km ?: x.km, hz = hz ?: x.hz)
        if (next == x) return
        res = r.copy(reach = next)
        scope.launch { search(r.q, r.forced, next.km to next.hz) }
    }

    // ---- events --------------------------------------------------------------------------------------------------

    fun setSec(sec: String) { filter = filter.copy(sec = sec) }
    fun setMode(m: String) { filter = filter.copy(mode = if (filter.mode == m) "" else m) }
    fun fold(k: String) { opened = if (k in opened) opened - k else opened + k }
    fun alt(i: Int?) { val r = res ?: return; scope.launch { if (i == null) search(r.q, "name") else r.alts.getOrNull(i)?.let { search(r.q, it) } } }
    fun showAirport(ap: FqAirport) { detTok++; det = Detail.Airport(ap) }
    fun back() { detTok++; det = null }

    /** The next page of a world search (what was read already first, then the next files). */
    fun loadMore() {
        val r = res ?: return
        val x = r.scan
        if (x != null) {
            if (x.loading || x.sc.left == 0) return
            val s = seq
            res = r.copy(scan = x.copy(loading = true))
            scope.launch {
                val got = io { val sc = data.scanMore(x.sc, x.pick); sc to x.build(sc.set) }
                val now = res
                if (s != seq || now == null || now.scan == null) return@launch
                val b = got.second
                res = now.copy(agencies = b.agencies, nearby = b.nearby, airports = b.airports,
                    freq = now.freq?.let { fs -> if (b.target != null) fs.copy(target = b.target) else fs }, scan = x.copy(sc = got.first, loading = false))
            }
            return
        }
        val w = r.world ?: return
        if (!w.more || w.loading) return
        val s = seq; val want = w.want + FQ_WORLD_PAGE
        if (w.hits.size >= want && w.certain >= want) { res = r.copy(world = w.copy(want = want, more = w.hits.size > want || w.left > 0)); return }
        res = r.copy(world = w.copy(loading = true))
        scope.launch {
            val x = io { data.worldSearch(w.text, w.ref, want) }
            val now = res
            if (s != seq || now == null || now.q != r.q || now.world == null) return@launch
            res = now.copy(world = if (x == null) w.copy(loading = false, more = false)
                else w.copy(hits = x.hits, certain = x.certain, left = x.left, want = want, more = x.hits.size > want || x.left > 0, loading = false))
        }
    }
    /** A world hit's card: its tiles (or its airport's) are read for it, near or far. */
    fun openWorld(h: FqWorldHit) {
        val w = res?.world ?: return
        val tok = ++detTok
        det = Detail.Wait
        scope.launch {
            if (h.entry.t == "airport") {
                val ap = io { data.worldAirport(h, w.ref) }
                if (tok != detTok) return@launch
                val me = pos()
                det = ap?.let { Detail.Airport(it.copy(km = if (me != null) kmBetween(me.lat, me.lon, it.lat, it.lon) else it.km)) }
                return@launch
            }
            val a = io { data.worldAgency(h, w.ref) }
            if (tok != detTok) return@launch
            if (a == null) { det = null; return@launch }
            showAgency(a.copy(fixed = h.fixed), w.ref)
        }
    }

    /**
     * An agency's card: the agency as found (its rows on the frequency, or in the area) is widened to all its rows in
     * the tiles around, so the card lists every frequency and site it has there.
     */
    fun showAgency(a: FqAgency, ref: FqPos) {
        detTok++
        det = Detail.Agency(a, ref)
        scope.launch {
            val full = io {
                // one found far out by a wide search is read around its own nearest row
                val at = detailArea(a, ref)
                val set = data.around(at.lat, at.lon, at.km)
                val rows = if (at.far) set.rows.filter { it.key == a.key }
                    else set.rows.filter { r -> r.key == a.key && (if (r.radiusKm > 0) kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= r.radiusKm + 20 else kmBetween(ref.lat, ref.lon, r.lat, r.lon) <= max(FQ_FREQ_KM, a.km + 20)) }
                val full = (if (rows.size >= a.rows.size) agencyOf(rows, ref) else a).copy(nameHit = a.nameHit, fixed = a.fixed)
                // the FCC service and station class of its rows, where the sidecar is there
                val got = HashMap<String, Map<Int, FqExtra>?>()
                for (k in full.rows.map { it.tile }.toSet()) { val t = data.loaded(k); if (t != null && !extras.containsKey(k)) got[k] = data.extrasFor(t) }
                full to got
            }
            extras.putAll(full.second); extrasVer++
            val d = det
            if (d is Detail.Agency && d.a.key == a.key) det = Detail.Agency(full.first, ref)
        }
    }
    fun extrasOf(r: FqRow): FqExtra? = extras[r.tile]?.get(r.i)

    fun detailGroups(): List<FqGroup> { val d = det as? Detail.Agency ?: return emptyList(); return freqGroups(d.a, d.ref) { extrasOf(it) } }
    fun detailTarget(): FqTarget? {
        val d = det ?: return res?.freq?.target
        if (d is Detail.Wait) return null
        if (d is Detail.Airport) { val c = airSummary(d.ap, 1).firstOrNull() ?: d.ap.uhf.firstOrNull(); return c?.let { targetFor(it.hz, "", d.ap.ident) } }
        return listenFor(detailGroups())
    }
    fun detailName(): String = when (val d = det) {
        null -> res?.freq?.let { "${fmtHz(it.hz)} ${it.name}".trim() } ?: ""
        is Detail.Wait -> ""
        is Detail.Airport -> "${d.ap.ident} ${d.ap.name}"
        is Detail.Agency -> d.a.name
    }
    /** A bookmark is a frequency in Dispatch (digital) or Audio, whatever app LISTEN opens. */
    fun starTarget(): FqTarget? {
        val d = det ?: return null
        if (d is Detail.Wait) return null
        if (d is Detail.Airport) { val c = airSummary(d.ap, 1).firstOrNull(); return c?.let { FqTarget("audio", it.hz, "AM") } }
        val t = detailTarget() ?: return null
        return if (t.app == "fleet") t else FqTarget("audio", t.hz, t.mode)
    }
    fun share(c: Context) {
        val d = det ?: return
        val lines = when (d) {
            is Detail.Wait -> return
            is Detail.Airport -> listOf("${d.ap.ident} ${d.ap.name}") + d.ap.chans.sortedWith(compareBy<com.rocketgod.mayhem.core.atlas.FqAirChan> { airTypeRank(it.type) }.thenBy { it.hz })
                .map { "${it.type} ${"%.3f".format(Locale.US, it.hz / 1e6)}" }
            is Detail.Agency -> listOf(d.a.name) + detailGroups().flatMap { g -> g.rows.filter { !it.input }.map { r -> "${fmtHz(r.hz)} ${MODE_TAG[r.mode]}${if (r.calls.isNotEmpty()) " " + r.calls.joinToString(" ") else ""}" } }
        }
        runCatching {
            val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, lines[0]).putExtra(Intent.EXTRA_TEXT, lines.joinToString("\n"))
            c.startActivity(Intent.createChooser(i, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** LISTEN: FQ closes and the target's app opens on it. */
    fun listen(t: FqTarget, name: String) { Apps.closeFq(); fqListen(t, name) }
    /** FQ's star: a bookmark on the frequency, or off again. */
    fun star(t: FqTarget, name: String) {
        // a digital system is a Dispatch bookmark with mode NONE (what Dispatch's own star stores), analog an Audio one in its mode
        if (t.app == "fleet") Bookmarks.toggleFq(name, t.hz, SdrEngine.Mode.NONE, MayhemApp.FLEET)
        else Bookmarks.toggleFq(name, t.hz, modeOf(t.mode), MayhemApp.AUDIO)
    }

    private const val RECENT_KEY = "fq_recent"
}

private fun modeOf(m: String): SdrEngine.Mode = runCatching { SdrEngine.Mode.valueOf(m) }.getOrDefault(SdrEngine.Mode.NFM)

/**
 * LISTEN from FQ (twin of the web's fqListen): Dispatch opened and held on the frequency (no demod mode), Audio through a
 * bookmark (its mode and dial), Airband
 * on the field (the band set, then the field picked), Ham on the frequency, the rest only opened.
 */
private fun fqListen(t: FqTarget, name: String) {
    when (t.app) {
        // Dispatch decodes on its own (the engine's mode stays NONE): opened, then held on the frequency, no demod set
        "fleet" -> {
            if (Apps.playing() != MayhemApp.FLEET) Apps.open(MayhemApp.FLEET)
            com.rocketgod.mayhem.core.Dispatch.dialTo(t.hz)
        }
        // analog: Audio, bookmark style, in the band's mode
        "audio" -> Bookmarks.open(Bookmark(name, t.hz, modeOf(t.mode), MayhemApp.AUDIO.name))
        "airband" -> {
            if (Apps.playing() != MayhemApp.AIRBAND) Apps.open(MayhemApp.AIRBAND)
            com.rocketgod.mayhem.core.Airband.setBand(t.uhf == true)
            t.ident?.let { com.rocketgod.mayhem.core.Airband.pick(it) }
        }
        "ham" -> {
            if (Apps.playing() != MayhemApp.HAM) Apps.open(MayhemApp.HAM)
            com.rocketgod.mayhem.core.ham.Ham.tune(t.hz)
        }
        else -> {
            val app = when (t.app) {
                "gmrs" -> MayhemApp.GMRS; "cb" -> MayhemApp.CB; "hamplus" -> MayhemApp.HAMPLUS; "trains" -> MayhemApp.TRAINS
                "pager" -> MayhemApp.PAGER; "ais" -> MayhemApp.AIS; "aprs" -> MayhemApp.APRS; "adsb" -> MayhemApp.ADSB
                "uat" -> MayhemApp.UAT; "sondes" -> MayhemApp.SONDES; else -> null
            }
            if (app != null && Apps.playing()?.barKey() != app) Apps.open(app)
        }
    }
}

// ---- drawing -------------------------------------------------------------------------------------------------------

private val hiInk: Color get() = Glass.ink
private val mhiInk: Color get() = Glass.muted
private val lineC: Color get() = if (Palette.glass) Glass.line else Palette.line

/** A raised surface (the web's --raise), its edge washed in [c]. */
private fun Modifier.fqRaise(shape: RoundedCornerShape, c: Color? = null, k: Float = 0.28f): Modifier = this
    .clip(shape)
    .background(if (Palette.glass) Brush.linearGradient(listOf(Glass.raiseTop, Glass.raiseBottom)) else SolidColor(Palette.panel), shape)
    .border(1.dp, if (c != null) mix(c, lineC, k) else lineC, shape)
private fun Modifier.fqCtl(shape: RoundedCornerShape, edge: Color? = null): Modifier = this
    .clip(shape).background(if (Palette.glass) Glass.ctl else Palette.panel, shape).border(1.dp, edge ?: if (Palette.glass) Glass.ctlLine else Palette.line, shape)
private fun Modifier.fqWell(shape: RoundedCornerShape): Modifier = this
    .clip(shape).background(if (Palette.glass) Glass.well else Palette.paper, shape).border(1.dp, if (Palette.glass) Color(160, 190, 255).copy(alpha = 0.09f) else Palette.line, shape)
/** The inset stripe a card wears on its left edge. */
private fun Modifier.leftStripe(c: Color): Modifier = drawBehind { drawRect(c, Offset.Zero, androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height)) }

@Composable private fun T(text: String, color: Color = Palette.ink, size: TextUnit = 13.sp, weight: FontWeight = FontWeight.Normal, human: Boolean = false,
                          modifier: Modifier = Modifier, spacing: TextUnit = TextUnit.Unspecified) =
    Text(text, color = color, fontSize = size, fontWeight = weight, fontFamily = if (human) Human else Mono, modifier = modifier, letterSpacing = spacing, maxLines = 1, softWrap = false)

/** The screen: over the running app, which keeps receiving underneath. */
@Composable
fun FqScreen() {
    val ctx = LocalContext.current
    val d = rememberDims()
    FqModel.init(ctx)
    val wide = d.widthDp >= 900
    FqModel.wide = wide
    LaunchedEffect(Unit) { FqModel.open() }
    val fix by Geo.fix.collectAsState()
    LaunchedEffect(fix) { if (fix != null) FqModel.moved() }
    // recompose on a bookmark added or removed (the star)
    Bookmarks.list.collectAsState().value
    val det = FqModel.det
    val shape = RoundedCornerShape(20.dp)
    // the pane takes every touch, so nothing reaches the app underneath
    Box(Modifier.fillMaxSize().padding(bottom = 6.dp)
        // solid under the glass: the app underneath does not show through
        .then(if (Palette.glass) Modifier.clip(shape).background(Glass.ground, shape).glassPane(shape, Glass.paneDeep) else Modifier.clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape))
        .clickable(remember { MutableInteractionSource() }, indication = null) {}) {
        if (wide) Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1.05f).fillMaxHeight()) { FqMain() }
            Box(Modifier.width(1.dp).fillMaxHeight().background(lineC))
            Box(Modifier.weight(1f).fillMaxHeight()) { if (det != null) FqSide(det, wide = true) }
        } else if (det != null) FqSide(det, wide = false) else FqMain()
    }
}

@Composable
private fun FqMain() {
    val ctx = LocalContext.current
    val res = FqModel.res
    val list = rememberLazyListState()
    LaunchedEffect(FqModel.toTop) { if (FqModel.res != null || FqModel.busy) list.scrollToItem(0) }
    // a world list reads its next page as it nears the end; a short one reads it by itself, twice at most until scrolled
    LaunchedEffect(list) {
        snapshotFlow {
            val w = FqModel.res?.world; val x = FqModel.res?.scan
            val info = list.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            val more = (w != null && w.more && !w.loading) || (x != null && x.sc.left > 0 && !x.loading)
            Triple(more && info.totalItemsCount > 0 && last >= info.totalItemsCount - 4, (w?.want ?: 0) + (x?.sc?.read ?: 0), list.isScrollInProgress)
        }.collect { (near, _, scrolling) ->
            if (!near) return@collect
            if (scrolling) { FqModel.autoLoads = 0; FqModel.loadMore() }
            else if (FqModel.autoLoads < 2) { FqModel.autoLoads++; FqModel.loadMore() }
        }
    }
    Column(Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
        FqSearchBox(ctx, home = res == null)
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            if (res != null) resultsItems(res) else homeItems()
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

/** The one search box: the raised pane the eye reads as the place to type. On home the location key (and on a wide
 *  screen a close key) sit at its right end. */
@Composable
private fun FqSearchBox(ctx: Context, home: Boolean) {
    val focus = LocalFocusManager.current
    val d = rememberDims()
    var focused by remember { mutableStateOf(false) }
    val on = FqModel.pos() != null
    val shape = RoundedCornerShape(20.dp)
    Row(Modifier.fillMaxWidth().height(50.dp).fqSearchPane(shape, focused).padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(FqIcons.search, null, tint = hiInk, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (FqModel.q.isEmpty()) FqHint("Frequency, city, ZIP, agency or type")
            BasicTextField(FqModel.q, { FqModel.onInput(it) }, singleLine = true,
                textStyle = TextStyle(color = hiInk, fontSize = 16.sp, fontFamily = Mono),
                cursorBrush = SolidColor(Palette.accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { FqModel.submit(FqModel.q); focus.clearFocus() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = "Search" })
        }
        if (FqModel.q.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Box(Modifier.size(22.dp).clip(CircleShape).background(if (Palette.glass) Glass.ctl else Palette.panel)
                .clickable { FqModel.clear() }.semantics { contentDescription = "Clear" }, contentAlignment = Alignment.Center) {
                Icon(FqIcons.x, null, tint = mhiInk, modifier = Modifier.size(12.dp))
            }
        }
        if (home) {
            Spacer(Modifier.width(6.dp))
            IconBtn(FqIcons.gps, "Location", lit = if (on) Palette.ok else null) { Geo.ask(ctx); Geo.start(ctx) }
            // on a phone the bar stays in view under FQ, so another key takes you straight out
            if (d.widthDp >= 720) { Spacer(Modifier.width(6.dp)); IconBtn(FqIcons.x, "Close") { Apps.closeFq() } }
        }
    }
}
/** The search box's hint: sized to fit the box whole (never cut, never an ellipsis); on a very narrow box it runs on past
 *  the edge rather than shrink further. */
@Composable
private fun FqHint(text: String) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        val scale = LocalDensity.current.fontScale
        val fit = (maxWidth.value / (text.length * 0.66f) / scale).coerceIn(9f, 13f)
        Text(text, color = mhiInk, fontSize = fit.sp, fontFamily = Mono, maxLines = 1, softWrap = false,
            modifier = Modifier.wrapContentWidth(Alignment.Start, unbounded = true))
    }
}
/** The search box's pane: the header's glass with a brighter edge, the accent edge and glow while typing. */
private fun Modifier.fqSearchPane(shape: RoundedCornerShape, focused: Boolean): Modifier {
    val acc = Palette.accent
    val base = if (Palette.glass) this.then(if (focused) Modifier.shadow(12.dp, shape, clip = false, ambientColor = acc, spotColor = acc) else Modifier)
        .glassPane(shape, Glass.pane, 8.dp)
        else this.clip(shape).background(Palette.surface, shape)
    return base.border(if (focused) 1.5.dp else 1.dp, if (focused) acc else if (Palette.glass) Glass.lineHi else Palette.line, shape)
}
@Composable
private fun NavPane(content: @Composable RowScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp)
        .then(if (Palette.glass) Modifier.glassPane(shape, Glass.pane, 8.dp) else Modifier.clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape))
        .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}
@Composable
private fun IconBtn(icon: ImageVector, label: String, lit: Color? = null, visible: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.size(32.dp).then(if (!visible) Modifier else Modifier
        .then(if (lit != null) Modifier.clip(shape).background(mix(lit, if (Palette.glass) Glass.ctl else Palette.panel, 0.12f), shape).border(1.dp, lit.copy(alpha = 0.4f), shape) else Modifier.fqCtl(shape))
        .clickable(onClick = onClick).semantics { contentDescription = label }), contentAlignment = Alignment.Center) {
        if (visible) Icon(icon, null, tint = lit ?: hiInk, modifier = Modifier.size(15.dp))
    }
}

// ---- home ------------------------------------------------------------------------------------------------------------

private fun LazyListScope.homeItems() {
    val h = FqModel.home
    if (FqModel.recent.isNotEmpty()) item { HScroll { for (r in FqModel.recent) Chip(r) { FqModel.pick(r) } } }
    if (h != null || FqModel.busy) item { Hero(h) }
    item { CatGrid(h?.counts) }
    if (h != null && h.safety.isNotEmpty()) {
        item { SecHead("Safety", fqColor("--fam-safety"), chevron = true) { FqModel.pick("safety") } }
        items(h.safety, key = { "hs" + it.key }) { a -> AgencyCard(a, false) { FqModel.showAgency(a, h.ref) } }
    }
    if (h != null && h.airports.isNotEmpty()) {
        item { SecHead("Air", fqColor("--fam-air"), chevron = true) { FqModel.pick("air") } }
        item { HScroll(gap = 8.dp, top = 0.dp) { for (a in h.airports.take(3)) AirportCard(a, false) { FqModel.showAirport(a) } } }
    }
}

@Composable
private fun HScroll(gap: Dp = 6.dp, top: Dp = 8.dp, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = top, bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically, content = content)
}
@Composable
private fun Chip(text: String, on: Boolean = false, dot: Color? = null, icon: ImageVector? = null, count: String? = null, label: String? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    val lit = Palette.accent
    Row(Modifier.then(if (on) Modifier.clip(shape).background(Brush.verticalGradient(listOf(lit.lifted(), lit)), shape) else Modifier.fqCtl(shape))
        .clickable(onClick = onClick).then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
        .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val ink = if (on) Glass.litInk else Palette.ink
        if (icon != null) { Icon(icon, null, tint = if (on) ink else mhiInk, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(5.dp)) }
        if (dot != null) { Box(Modifier.size(7.dp).background(dot, CircleShape)); Spacer(Modifier.width(5.dp)) }
        T(text, ink, 11.5.sp, if (on) FontWeight.Bold else FontWeight.Normal)
        if (count != null) { Spacer(Modifier.width(5.dp)); T(count, if (on) ink else mhiInk, 11.5.sp, FontWeight.Bold) }
    }
}

@Composable
private fun Hero(h: Home?) {
    val shape = RoundedCornerShape(18.dp)
    val c = h?.counts
    Box(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 76.dp).fqRaise(shape)
        .drawBehind {
            // the accent glow in the top right corner
            drawCircle(Brush.radialGradient(listOf(Palette.accent.copy(alpha = 0.28f), Color.Transparent), center = Offset(size.width - 40.dp.toPx(), 40.dp.toPx()), radius = 100.dp.toPx() * 0.65f * 1.5f),
                radius = 100.dp.toPx(), center = Offset(size.width - 40.dp.toPx(), 40.dp.toPx()))
        }.padding(14.dp)) {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
                T(if (c != null) n(c.all) else "", hiInk, 34.sp, FontWeight.Bold, human = true, modifier = Modifier.weight(1f))
                Icon(FqIcons.gps, null, tint = mhiInk, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(5.dp))
                T(distLabel(FQ_NEAR_KM, Units.current), mhiInk, 11.sp)
            }
            SegBar(if (c == null) emptyList() else listOf("ps", "gov", "util", "trans", "air", "biz").filter { (c.sec[it] ?: 0) > 0 }
                .map { (c.sec[it] ?: 0).toFloat() to (if (it == "biz") FQ_BIZ_BAR else secColor(it)) }, pulse = FqModel.busy && h == null)
        }
    }
}
@Composable
private fun SegBar(parts: List<Pair<Float, Color>>, pulse: Boolean = false, track: Boolean = true) {
    val a = if (pulse) androidx.compose.animation.core.rememberInfiniteTransition(label = "fqp").animateFloat(1f, 0.35f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(550), androidx.compose.animation.core.RepeatMode.Reverse), label = "a").value else 1f
    Row(Modifier.fillMaxWidth().padding(top = 12.dp).height(8.dp).clip(RoundedCornerShape(5.dp))
        .then(if (track) Modifier.background(lineC.copy(alpha = lineC.alpha * 0.6f * a)) else Modifier), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((w, col) in parts) if (w > 0) Box(Modifier.weight(w).fillMaxHeight().background(col))
    }
}

@Composable
private fun CatGrid(c: HomeCounts?) {
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in HOME_CATS.chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (k in row) {
                val col = fqColor(k.color)
                val shape = RoundedCornerShape(16.dp)
                Column(Modifier.weight(1f).heightIn(min = 80.dp).fqRaise(shape, col, 0.30f)
                    .drawBehind { drawRect(Brush.radialGradient(listOf(col.copy(alpha = 0.10f), Color.Transparent), center = center, radius = size.maxDimension * 0.7f)) }
                    .clickable { FqModel.pick(k.q) }.padding(10.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    val gs = RoundedCornerShape(10.dp)
                    Box(Modifier.size(30.dp).clip(gs).background(col.copy(alpha = 0.16f)).border(1.dp, col.copy(alpha = 0.35f), gs), contentAlignment = Alignment.Center) {
                        Icon(k.icon, null, tint = col, modifier = Modifier.size(16.dp))
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.Bottom) {
                        T(k.label, hiInk, 12.5.sp, FontWeight.Bold, human = true, modifier = Modifier.weight(1f))
                        val v = if (c != null) k.count(c) else null
                        if (v != null) T(n(v), col, 11.sp, FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SecHead(label: String, c: Color, count: Int? = null, chevron: Boolean = false, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 16.dp, bottom = 8.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).drawBehind { drawCircle(c.copy(alpha = 0.35f), radius = size.minDimension) }.background(c, CircleShape))
        Spacer(Modifier.width(8.dp))
        T(label, hiInk, 14.sp, FontWeight.Bold, human = true)
        if (count != null) { Spacer(Modifier.width(8.dp)); T(n(count), Palette.muted, 11.sp, FontWeight.Medium) }
        if (chevron) { Spacer(Modifier.weight(1f)); Icon(FqIcons.chev, null, tint = Palette.muted, modifier = Modifier.size(14.dp)) }
    }
}
@Composable
private fun FoldRow(label: String, c: Color, count: Int, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 7.dp).fqCtl(shape).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(c, CircleShape)); Spacer(Modifier.width(8.dp))
        T(label, Palette.ink, 12.sp, FontWeight.Bold, human = true); Spacer(Modifier.width(8.dp))
        T(n(count), Palette.muted, 11.sp, FontWeight.Medium)
        Spacer(Modifier.weight(1f)); Icon(FqIcons.chev, null, tint = Palette.muted, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun Tag(text: String, c: Color?) {
    val col = c ?: mhiInk
    val shape = RoundedCornerShape(6.dp)
    Box(Modifier.clip(shape).background(col.copy(alpha = 0.14f)).border(1.dp, col.copy(alpha = 0.32f), shape).padding(horizontal = 6.dp, vertical = 2.dp)) {
        T(text, col, 9.5.sp, FontWeight.Bold, spacing = 0.6.sp)
    }
}

/** A dashed ring with a dot: an agency that only roams here, the card shows its area's radius beside it. */
@Composable
private fun Ring(c: Color) {
    Canvas(Modifier.size(11.dp)) {
        val s = size.minDimension / 24f
        drawCircle(c, 9 * s, style = Stroke(2.4f * s, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4 * s, 3 * s))))
        drawCircle(c, 2.5f * s)
    }
}

@Composable
private fun AgencyCard(a: FqAgency, freqs: Boolean = true, onClick: () -> Unit) {
    val col = secColor(colorSec(a))
    val shape = RoundedCornerShape(14.dp)
    val modes = a.modes.keys.filter { it != "other" }.sortedWith(compareBy<String> { it == "analog" }.thenByDescending { a.modes[it] ?: 0 })
    val f = if (freqs) cardFreqs(a) else emptyList()
    Column(Modifier.fillMaxWidth().padding(bottom = 7.dp).fqRaise(shape, col).leftStripe(col).clickable(onClick = onClick).padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(a.name, color = hiInk, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = Human, lineHeight = 17.sp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            if (a.fixed) T(dist(a.km), mhiInk, 11.sp)
            else Row(verticalAlignment = Alignment.CenterVertically) { Ring(mhiInk); Spacer(Modifier.width(4.dp)); T(dist(a.areaKm), mhiInk, 11.sp) }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (m in modes) Tag(MODE_TAG[m] ?: m, MODE_COLOR[m])
            }
            T("${a.freqs.size}", mhiInk, 11.sp)
        }
        if (f.isNotEmpty()) Row(Modifier.padding(top = 6.dp).horizontalScroll(rememberScrollState())) {
            f.forEachIndexed { i, hz -> if (i > 0) T("  ·  ", Palette.muted, 11.sp); T(fmtHz(hz), Palette.ink, 11.sp) }
        }
    }
}

@Composable
private fun AirportCard(a: FqAirport, chans: Boolean = true, onClick: () -> Unit) {
    val col = fqColor("--fam-air")
    val shape = RoundedCornerShape(14.dp)
    val s = if (chans) airSummary(a) else emptyList()
    Column(Modifier.width(168.dp).fqRaise(shape, col, 0.30f).leftStripe(col).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            T(a.ident, hiInk, 14.sp, FontWeight.Bold, human = true, modifier = Modifier.weight(1f))
            T(dist(a.km), mhiInk, 11.sp)
        }
        if (s.isNotEmpty()) Column(Modifier.padding(top = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (c in s) Row { T(c.type.split(' ')[0], Palette.muted, 10.5.sp, modifier = Modifier.widthIn(min = 36.dp)); Spacer(Modifier.width(8.dp)); T("%.3f".format(Locale.US, c.hz / 1e6), Palette.ink, 10.5.sp) }
        }
    }
}

// ---- results ---------------------------------------------------------------------------------------------------------

private fun LazyListScope.resultsItems(r: Results) {
    // the strip: a frequency with where it is heard, the place searched around, or the places the text could be
    when {
        r.freq != null -> item { FreqStripRow(r.freq) }
        r.place != null -> {
            item { PlaceStrip(r) }
            if (FqModel.altsShown && (r.alts.isNotEmpty() || r.agencies.isNotEmpty())) item { AltChips(r, withName = true) }
        }
        r.alts.isNotEmpty() -> item { AltChips(r, withName = false) }
    }
    val reach = r.reach?.takeIf { it.steps.size > 1 || it.close.isNotEmpty() }
    if (FqModel.busy) { if (reach != null) item { ReachChips(reach) }; item { WaitDots() }; return }
    if (r.world != null) { worldItems(r.world); return }
    val c = counts(r.agencies)
    val filter = FqModel.filter
    if (r.agencies.isNotEmpty()) item {
        HScroll {
            Chip("All", on = filter.sec == "all", count = n(c.all)) { FqModel.setSec("all") }
            for (s in SEC_ORDER.filter { (c.sec[it] ?: 0) > 0 }) Chip(n(c.sec[s]!!), on = filter.sec == s, dot = secColor(s), label = SEC_LABEL[s]) { FqModel.setSec(s) }
            for (m in MODE_CATS.filter { (c.mode[it] ?: 0) > 0 }) Chip(MODE_TAG[m] ?: m, on = filter.mode == m) { FqModel.setMode(m) }
        }
    }
    if (reach != null) item { ReachChips(reach) }
    val secs = sections(r.agencies, filter)
    val showAps = r.airports.isNotEmpty() && (filter.sec == "all" || filter.sec == "air") && filter.mode.isEmpty()
    var any = false
    fun aps() {
        any = true
        item { SecHead("Air", fqColor("--fam-air"), r.airports.size) }
        item { HScroll(gap = 8.dp, top = 0.dp) { for (a in r.airports) AirportCard(a) { FqModel.showAirport(a) } } }
    }
    var apsDone = false
    for (s in secs) {
        // airports sit with the Air section, or after Safety when there is none
        if (!apsDone && showAps && (s.sec == "air" || SEC_ORDER.indexOf(s.sec) > SEC_ORDER.indexOf("ps"))) { aps(); apsDone = true }
        any = true
        if (s.folded && s.sec !in FqModel.opened) { item { FoldRow(SEC_LABEL[s.sec] ?: s.sec, secColor(s.sec), s.agencies.size) { FqModel.fold(s.sec) } }; continue }
        item { SecHead(SEC_LABEL[s.sec] ?: s.sec, secColor(s.sec), s.agencies.size, onClick = if (s.folded) ({ FqModel.fold(s.sec) }) else null) }
        items(s.agencies.take(120), key = { "a" + s.sec + it.key }) { a -> AgencyCard(a) { FqModel.showAgency(a, r.ref) } }
    }
    if (!apsDone && showAps) aps()
    if (r.nearby.isNotEmpty() && r.freq != null && filter.sec == "all" && filter.mode.isEmpty()) {
        any = true
        // nearby frequencies by how close they are: folded at Exact, open once a closeness is picked
        val hz = reach?.hz ?: 0L
        for (b in nearBands(r.nearby, r.freq.hz, hz)) {
            val k = "near${b.hz}"; val label = closeLabel(b.hz)
            if ((k in FqModel.opened) != (hz > 0)) {
                item(key = "nh$k") { SecHead(label, Palette.muted, b.agencies.size) { FqModel.fold(k) } }
                items(b.agencies.take(80), key = { "n" + k + it.key }) { a -> AgencyCard(a) { FqModel.showAgency(a, r.ref) } }
            } else item(key = "nf$k") { FoldRow(label, Palette.muted, b.agencies.size) { FqModel.fold(k) } }
        }
    }
    if (r.chans.isNotEmpty()) { any = true; item { Group { r.chans.forEachIndexed { i, ch -> ChanRow(ch.hz, ch.name, ch.target, false, last = i == r.chans.size - 1) } } } }
    // the next tiles read as the list scrolls; a list too short to scroll reads them on a tap
    if (r.scan != null && r.scan.sc.left > 0) item(key = "smore") { Box(Modifier.fillMaxWidth().clickable { FqModel.loadMore() }) { WaitDots(14.dp) } }
    else if (!any) item {
        Row(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(FqIcons.search, null, tint = Palette.muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); T("0", Palette.muted, 16.sp, FontWeight.Bold)
        }
    }
}
/** The range chips: how far, then (a frequency typed with decimals) how close, a thin rule between the two. */
@Composable
private fun ReachChips(x: Reach) {
    val u = Units.current
    HScroll {
        for (km in x.steps) Chip(distLabel(km, u), on = x.km == km) { FqModel.setReach(km, null) }
        if (x.close.isNotEmpty()) Box(Modifier.width(1.dp).height(18.dp).background(lineC))
        for (hz in x.close) Chip(closeLabel(hz), on = x.hz == hz) { FqModel.setReach(null, hz) }
    }
}
/** A world search: the sections of the hits shown so far, nearest first, and a quiet row while the next page reads. */
private fun LazyListScope.worldItems(w: WorldRes) {
    val vis = w.hits.take(w.want); val c = worldCounts(vis)
    val filter = FqModel.filter
    item {
        HScroll {
            Chip("All", on = filter.sec == "all", count = n(c.all)) { FqModel.setSec("all") }
            for (s in SEC_ORDER.filter { (c.sec[it] ?: 0) > 0 }) Chip(n(c.sec[s]!!), on = filter.sec == s, dot = secColor(s), label = SEC_LABEL[s]) { FqModel.setSec(s) }
            for (m in MODE_CATS.filter { (c.mode[it] ?: 0) > 0 }) Chip(MODE_TAG[m] ?: m, on = filter.mode == m) { FqModel.setMode(m) }
        }
    }
    var any = false
    for (s in worldSections(vis, filter)) {
        any = true
        if (s.folded && s.sec !in FqModel.opened) { item { FoldRow(SEC_LABEL[s.sec] ?: s.sec, secColor(s.sec), s.hits.size) { FqModel.fold(s.sec) } }; continue }
        item { SecHead(SEC_LABEL[s.sec] ?: s.sec, secColor(s.sec), s.hits.size, onClick = if (s.folded) ({ FqModel.fold(s.sec) }) else null) }
        items(s.hits, key = { "w" + s.sec + worldId(it) }) { h -> WorldCard(h) { FqModel.openWorld(h) } }
    }
    if (!any && !w.more) item {
        Row(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(FqIcons.search, null, tint = Palette.muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); T("0", Palette.muted, 16.sp, FontWeight.Bold)
        }
    }
    if (w.more) item(key = "wmore") { WaitDots(14.dp) }
}
/** A world hit's card: its name, how far it is (a ring when it only roams), its modes and how many frequencies. */
@Composable
private fun WorldCard(h: FqWorldHit, onClick: () -> Unit) {
    val e = h.entry
    val air = e.t == "airport"
    val col = if (air) fqColor("--fam-air") else secColor(if (h.sec == "roam") (if (e.kind == "biz") "biz" else e.kind) else h.sec)
    val shape = RoundedCornerShape(14.dp)
    val modes = e.modes.keys.filter { it != "other" }.sortedWith(compareBy<String> { it == "analog" }.thenByDescending { e.modes[it] ?: 0 })
    Column(Modifier.fillMaxWidth().padding(bottom = 7.dp).fqRaise(shape, col).leftStripe(col).clickable(onClick = onClick).padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            if (air) Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.Bottom) {
                T(e.key, hiInk, 14.sp, FontWeight.Bold, human = true); Spacer(Modifier.width(6.dp)); T(e.name, mhiInk, 12.sp, human = true)
            } else Text(h.title, color = hiInk, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = Human, lineHeight = 17.sp, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!h.fixed) { Ring(mhiInk); Spacer(Modifier.width(4.dp)) }
                T(dist(h.km), mhiInk, 11.sp)
            }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (m in modes) Tag(MODE_TAG[m] ?: m, MODE_COLOR[m])
            }
            T("${e.freqs}", mhiInk, 11.sp)
        }
    }
}

@Composable
private fun StripBox(onClick: (() -> Unit)?, content: @Composable RowScope.() -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val a = Palette.accent
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).clip(shape).background(mix(a, if (Palette.glass) Glass.paneDeep else Palette.surface, 0.10f), shape)
        .border(1.dp, mix(a, lineC, 0.35f), shape).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}
@Composable
private fun FreqStripRow(f: FreqStrip) {
    StripBox(null) {
        Icon(FqIcons.wave, null, tint = Palette.accent, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(8.dp))
        T(if (f.exact) fmtHz(f.hz) else "${f.hz / 1_000_000} MHz", hiInk, 14.sp, FontWeight.Bold, human = true); Spacer(Modifier.width(8.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) { T(f.name, mhiInk, 11.sp) }
        if (f.exact) { Spacer(Modifier.width(8.dp)); PlayBtn(f.target) { FqModel.listen(f.target, FqModel.detailName().ifEmpty { fmtHz(f.hz) }) } }
    }
}
@Composable
private fun PlaceStrip(r: Results) {
    val p = r.place ?: return
    StripBox({ FqModel.altsShown = !FqModel.altsShown }) {
        Icon(FqIcons.pin, null, tint = Palette.accent, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(8.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) { T(placeLabel(p), hiInk, 14.sp, FontWeight.Bold, human = true) }
        if (r.world == null) { Spacer(Modifier.width(8.dp)); T(distLabel(r.reach?.km ?: placeRadius(p), Units.current), mhiInk, 11.sp) }
    }
}
@Composable
private fun AltChips(r: Results, withName: Boolean) {
    HScroll {
        r.alts.forEachIndexed { i, p -> Chip(placeLabel(p), icon = FqIcons.pin) { FqModel.alt(i) } }
        if (withName) Chip(r.q, icon = FqIcons.search) { FqModel.alt(null) }
    }
}
@Composable
private fun WaitDots(pad: Dp = 40.dp) {
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "fqw")
    Row(Modifier.fillMaxWidth().padding(vertical = pad), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        for (i in 0 until 3) {
            val a by t.animateFloat(1f, 0.35f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(550, delayMillis = i * 150),
                androidx.compose.animation.core.RepeatMode.Reverse), label = "d$i")
            Box(Modifier.size(8.dp).background(Palette.accent.copy(alpha = a), CircleShape))
        }
    }
}

@Composable
private fun PlayBtn(t: FqTarget, onClick: () -> Unit) {
    val c = appColor(t.app)
    val shape = RoundedCornerShape(9.dp)
    Box(Modifier.size(32.dp, 28.dp).clip(shape).background(c.copy(alpha = 0.14f)).border(1.dp, c.copy(alpha = 0.4f), shape).clickable(onClick = onClick)
        .semantics { contentDescription = "Listen" }, contentAlignment = Alignment.Center) {
        Icon(FqIcons.play, null, tint = c, modifier = Modifier.size(12.dp))
    }
}
@Composable
private fun Group(head: (@Composable RowScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).clip(shape).background(if (Palette.glass) Glass.paneDeep else Palette.surface, shape).border(1.dp, lineC, shape)) {
        if (head != null) {
            Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(160, 190, 255).copy(alpha = 0.06f), Color.Transparent))).padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = head)
            Box(Modifier.fillMaxWidth().height(1.dp).background(lineC))
        }
        content()
    }
}
@Composable
private fun ChanRow(hz: Long, who: String, t: FqTarget, input: Boolean, last: Boolean) {
    Row(Modifier.fillMaxWidth().graphicsAlpha(if (input) 0.5f else 1f).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        T(fmtHz(hz), hiInk, 13.5.sp, FontWeight.Bold, modifier = Modifier.width(92.dp))
        Spacer(Modifier.width(8.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) { T(who, mhiInk, 10.5.sp) }
        Spacer(Modifier.width(8.dp))
        PlayBtn(t) { FqModel.listen(t, FqModel.detailName().ifEmpty { fmtHz(hz) }) }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(Color(160, 190, 255).copy(alpha = 0.07f)))
}
private fun Modifier.graphicsAlpha(a: Float): Modifier = if (a >= 1f) this else this.graphicsLayer { alpha = a }

// ---- a detail card ---------------------------------------------------------------------------------------------------

@Composable
private fun FqSide(det: Detail, wide: Boolean) {
    val ctx = LocalContext.current
    val list = rememberLazyListState()
    val key = when (det) { is Detail.Agency -> "a" + det.a.key; is Detail.Airport -> "p" + det.ap.ident; is Detail.Wait -> "w" }
    LaunchedEffect(key) { list.scrollToItem(0) }
    FqModel.extrasVer
    val starT = FqModel.starTarget()
    val starOn = starT != null && Bookmarks.near(starT.hz) != null
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), state = list) {
        item {
            Spacer(Modifier.height(10.dp))
            NavPane {
                // the wide layout keeps the list beside the card: no way back to draw
                IconBtn(FqIcons.back, "Back", visible = !wide) { FqModel.back() }
                Spacer(Modifier.weight(1f))
                IconBtn(FqIcons.share, "Share") { FqModel.share(ctx) }
                Spacer(Modifier.width(10.dp))
                IconBtn(if (starOn) FqIcons.starOn else FqIcons.star, "Bookmark", lit = if (starOn) fqColor("--fam-air") else null) {
                    FqModel.starTarget()?.let { FqModel.star(it, FqModel.detailName()) }
                }
            }
        }
        when (det) {
            is Detail.Agency -> agencyDetail(det)
            is Detail.Airport -> airportDetail(det.ap)
            is Detail.Wait -> item { WaitDots() }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun DHead(c: Color, chips: @Composable RowScope.() -> Unit, title: String, stats: List<Pair<String, String>>, bar: (@Composable () -> Unit)? = null) {
    val shape = RoundedCornerShape(18.dp)
    Column(Modifier.fillMaxWidth().clip(shape)
        .background(Brush.linearGradient(listOf(mix(c, Color(40, 52, 78).copy(alpha = 0.9f), 0.14f), Color(18, 24, 38).copy(alpha = 0.94f))), shape)
        .border(1.dp, mix(c, lineC, 0.45f), shape).padding(14.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), content = chips)
        Text(title, color = hiInk, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = 25.sp, lineHeight = 28.sp, modifier = Modifier.padding(top = 9.dp))
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((v, l) in stats) Column(Modifier.weight(1f).fqWell(RoundedCornerShape(11.dp)).padding(horizontal = 6.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                T(v, hiInk, 17.sp, FontWeight.ExtraBold)
                T(l.uppercase(), mhiInk, 8.5.sp, spacing = 0.7.sp)
            }
        }
        bar?.invoke()
    }
}
@Composable
private fun ListenBtn(app: String) {
    val c = appColor(app)
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).height(48.dp).clip(shape).background(Brush.verticalGradient(listOf(lerp(c, Color.White, 0.36f), c)), shape)
        .clickable { FqModel.detailTarget()?.let { FqModel.listen(it, FqModel.detailName()) } }, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(FqIcons.play, null, tint = Glass.litInk, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(8.dp))
        T("LISTEN", Glass.litInk, 13.sp, FontWeight.ExtraBold, spacing = 1.sp)
    }
}

private fun LazyListScope.agencyDetail(d: Detail.Agency) {
    val a = d.a; val cs = colorSec(a); val color = secColor(cs)
    item {
        val groups = FqModel.detailGroups()
        val svc = a.rows.flatMap { FqModel.extrasOf(it)?.svc ?: emptyList() }.distinct()
        // the stat is from the device (the card it came from measured from the place searched); an agency with no fixed
        // site shows the radius of its operating area instead of a distance
        val me = FqModel.pos() ?: d.ref
        val fixedKm = nearestFixedKm(a, me)
        val kmParts = distParts(fixedKm ?: a.areaKm, Units.current)
        val kmStat = if (fixedKm != null) kmParts else kmParts.first to "area ${kmParts.second}"
        DHead(color, {
            Tag((SEC_LABEL[cs] ?: cs).uppercase(), color)
            if (a.src.isNotEmpty()) Tag(a.src, mhiInk)
            for (s in svc) Tag(s, mhiInk)
        }, a.name, listOf(n(a.freqs.size) to "freqs", n(a.sites) to "sites", n(a.calls.size) to "calls", kmStat)) {
            SegBar(MODE_ORDER_DRAW.filter { (a.modes[it] ?: 0) > 0 }.map { (a.modes[it] ?: 0).toFloat() to (MODE_COLOR[it] ?: Palette.muted) }, track = false)
        }
        listenFor(groups)?.let { ListenBtn(it.app) }
        val sites = sitesOf(a, d.ref)
        if (sites.isNotEmpty()) SiteMap(sites, d.ref, color)
    }
    val groups = FqModel.detailGroups()
    for (g in groups) item {
        Group({ Tag(MODE_TAG[g.mode] ?: g.mode, MODE_COLOR[g.mode]); Tag(g.band, null); Spacer(Modifier.weight(1f)); T("${g.rows.size}", Palette.muted, 11.sp) }) {
            g.rows.forEachIndexed { i, r -> ChanRow(r.hz, r.calls.joinToString(" · "), r.target, r.input, last = i == g.rows.size - 1) }
        }
    }
}

private fun LazyListScope.airportDetail(ap: FqAirport) {
    val air = fqColor("--fam-air")
    item {
        DHead(air, { Tag("AIR", air); Tag(ap.ident, mhiInk) }, ap.name,
            listOf("${ap.chans.size}" to "vhf", "${ap.uhf.size}" to "uhf", distParts(ap.km, Units.current)))
        if (FqModel.detailTarget() != null) ListenBtn("airband")
    }
    val by = LinkedHashMap<String, ArrayList<com.rocketgod.mayhem.core.atlas.FqAirChan>>()
    for (c in ap.chans + ap.uhf) by.getOrPut(c.type.split(' ')[0].ifEmpty { c.type }) { ArrayList() }.add(c)
    val types = by.entries.sortedWith(compareBy<Map.Entry<String, ArrayList<com.rocketgod.mayhem.core.atlas.FqAirChan>>> { airTypeRank(it.key) }.thenBy { it.value[0].hz })
    for ((type, list) in types) item {
        Group({ Tag(type, air); Spacer(Modifier.weight(1f)); T("${list.size}", Palette.muted, 11.sp) }) {
            list.forEachIndexed { i, c -> ChanRow(c.hz, c.desc, targetFor(c.hz), false, last = i == list.size - 1) }
        }
    }
}

/** The sites as dots around the reference, the nearest one lit. */
@Composable
private fun SiteMap(sites: List<FqSite>, ref: FqPos, color: Color) {
    val shape = RoundedCornerShape(16.dp)
    val accent = Palette.accent
    Canvas(Modifier.fillMaxWidth().padding(top = 10.dp).height(150.dp).clip(shape).background(Color(0xFF0B1220)).border(1.dp, lineC, shape)) {
        val W = 366f; val H = 150f; val P = 16f
        val sc = min(size.width / W, size.height / H)
        val ox = (size.width - W * sc) / 2; val oy = (size.height - H * sc) / 2
        val pts = sites.take(400)
        val cs = cos(ref.lat * Math.PI / 180)
        val xs = pts.map { it.lon * cs } + ref.lon * cs; val ys = pts.map { it.lat } + ref.lat
        var x0 = xs.min(); var x1 = xs.max(); val y0 = ys.min(); val y1 = ys.max()
        val span = maxOf(x1 - x0, (y1 - y0) * (W - 2 * P) / (H - 2 * P), 0.01)
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; x0 = cx - span / 2; x1 = cx + span / 2
        val k = (W - 2 * P) / span
        fun X(lon: Double) = ox + (P + (lon * cs - x0) * k).toFloat() * sc
        fun Y(lat: Double) = oy + (H / 2 - (lat - cy) * k).toFloat() * sc
        val grid = Color(160, 190, 255).copy(alpha = 0.07f)
        for (y in listOf(30f, 60f, 90f, 120f)) drawLine(grid, Offset(0f, oy + y * sc), Offset(size.width, oy + y * sc), 1f)
        for (x in listOf(61f, 122f, 183f, 244f, 305f)) drawLine(grid, Offset(ox + x * sc, 0f), Offset(ox + x * sc, size.height), 1f)
        drawCircle(accent, 5 * sc, Offset(X(ref.lon), Y(ref.lat)), style = Stroke(2 * sc))
        for (p in pts.drop(1)) drawCircle(color, 3.5f * sc, Offset(X(p.lon), Y(p.lat)))
        val n0 = Offset(X(pts[0].lon), Y(pts[0].lat))
        drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.55f), color.copy(alpha = 0f)), center = n0, radius = 13 * sc), 13 * sc, n0)
        drawCircle(color, 4.5f * sc, n0)
        drawCircle(Color.White, 4.5f * sc, n0, style = Stroke(1.5f * sc))
    }
}
