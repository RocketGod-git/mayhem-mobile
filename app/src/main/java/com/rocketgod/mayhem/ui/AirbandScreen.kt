package com.rocketgod.mayhem.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rocketgod.mayhem.core.Airband
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.Geo
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.airband.airMhz
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.atlas.AtlasAirport
import com.rocketgod.mayhem.core.cb.CbSnap
import com.rocketgod.mayhem.core.hamplus.HpParams
import com.rocketgod.mayhem.core.hamplus.HpTile
import com.rocketgod.mayhem.core.hamplus.HpTxRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.max
import kotlin.math.min

/** Airband names a channel by its label (the airport's name for it, or the frequency), and every transmission is AM. */
private val AIR_NAMER = object : HpNamer {
    override fun chan(hz: Long) = Airband.engine.label(hz)
    override fun name(t: HpTile) = Airband.engine.label(t.hz)
    override fun meta(r: HpTxRow) = "AM"
    override fun waiting(hold: String) = Airband.engine.label(hold.toLongOrNull() ?: 0)
}
private val AIR_NOTE = MutableStateFlow("" to 0L)
private val AIR_HOST = object : HpHost {
    override val note: StateFlow<Pair<String, Long>> get() = AIR_NOTE
    override fun note(text: String) { AIR_NOTE.value = text to System.currentTimeMillis() + 3_500 }
    override fun follow(key: String) = Airband.soloOn(key)
    override fun pref(kind: String, key: String) { if (kind == "mute") Airband.mute(key) else if (kind == "hold") Airband.soloOn(key) }
    override fun setMode(m: HpParams.Mode) {}
    override fun setAudio(on: Boolean, gain: Double) = Airband.setAudio(on, gain)
    override fun clear() = Airband.clear()
    override fun stopReplay() = Airband.engine.stopReplay()
}

/** One channel as a row draws it. */
private class AirRow(val key: String, val hz: Long, val name: String, val label: String, val open: Boolean, val sigDb: Double, val lastMs: Double, val openMs: Double, val txs: Int, val steady: Boolean)

/** The channels as rows: on the air first (the newest keyup on top), then in SCAN BAND the ones heard last, then the list's order. */
private fun airRows(s: CbSnap?, scan: Boolean): List<AirRow> {
    if (s == null) return emptyList()
    val tiles = s.tiles.associateBy { it.key }
    val rows = Airband.engine.rows(s).filter { it.inSpan }.map { c ->
        val t = tiles[c.key]
        AirRow(c.key, c.hz, Airband.engine.nameOf(c.hz), Airband.engine.label(c.hz), c.open, c.sigDb, t?.lastMs ?: 0.0, if (t?.live == true) t.openMs else 0.0, t?.txs ?: 0, c.steady)
    }
    val order = rows.withIndex().associate { it.value.key to it.index }
    return rows.sortedWith { a, b ->
        when {
            a.open != b.open -> if (a.open) -1 else 1
            a.open && b.open && a.openMs != b.openMs -> a.openMs.compareTo(b.openMs)
            scan && a.lastMs != b.lastMs -> b.lastMs.compareTo(a.lastMs)
            else -> order[a.key]!!.compareTo(order[b.key]!!)
        }
    }
}

/** The line under the rows when the airport has channels this radio's span cannot hold. */
internal fun airMissingText(n: Int): String = if (n > 0) "$n more ${if (n == 1) "channel is" else "channels are"} outside this radio's span" else ""

/**
 * Airband: every aviation voice channel inside the span at once. The waterfall on top (its controls on it, as in every
 * app), the live bar, the AIRPORT chip and its picker, MIX or SOLO, the audio, then a row a channel: its label, a live
 * level bar, when it was last heard and a mute tap. A tap opens a row's SOLO, a long press solos it at once. Talking
 * channels float to the top.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AirbandScreen(accent: Color) {
    val d = rememberDims()
    val s0 by Airband.engine.snap.collectAsState()
    val s = s0 as? CbSnap
    val view by Airband.view.collectAsState()
    val prefs by Airband.prefs.collectAsState()
    val audioOn by Airband.audioOn.collectAsState()
    val gain by Airband.gain.collectAsState()
    val fix by Geo.fix.collectAsState()
    @Suppress("UNUSED_VARIABLE") val atlas by Atlas.data.collectAsState()
    var picking by remember { mutableStateOf(false) }
    var openRow by rememberSaveable { mutableStateOf("") }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(250); value = System.currentTimeMillis() } }.value
    // the atlas arrived or changed: the airport list fills, and the nearest airport (or SCAN BAND's labels) follows
    LaunchedEffect(atlas) { Airband.atlasReady() }
    val wf = waterfallOn(MayhemApp.AIRBAND, phoneDefault = false)
    val scan = view.airport == null
    val rows = airRows(s, scan)
    val acts = HpActs({ Airband.soloOn(it) }, {}, { ids, label, k -> Airband.engine.replayTx(ids, label, k) }, { Airband.engine.replayFrom(it) }, { _, _ -> }, AIR_HOST, AIR_NAMER)
    val onAir = s?.stats?.onAir ?: 0
    val solo = prefs.hold
    fun soloPick() {
        if (solo.isNotEmpty()) return
        val r = rows.filter { it.lastMs > 0 || it.open }.sortedWith(compareByDescending<AirRow> { it.open }.thenByDescending { it.lastMs }).firstOrNull() ?: rows.firstOrNull()
        if (r != null) Airband.soloOn(r.key) else AIR_HOST.note("Airband: pick a channel to SOLO")
    }

    PacketFrame(accent, Airband.log, tag = "AIRBAND", title = "EVERY TOWER CHANNEL", roomy = true, titleRow = true, waterfall = wf, right = hpCountText(s?.tiles.orEmpty()),
        onWaterfall = { Apps.setWaterfall(MayhemApp.AIRBAND, !wf) }, retune = { Airband.retune(it) },
        lamp = {
            if (s?.replay?.active == true) Lamp("REPLAYING", Palette.accent2, blink = true)
            else if (onAir > 0) Lamp("$onAir ON AIR", Palette.ok, blink = true)
            else Lamp("LISTENING", Palette.accent2, blink = true)
        },
        controls = {
            HpLiveBar(s, now, audioOn, solo, accent, acts)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                AirportChip(view.airport, picking, accent) { picking = !picking }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
                    SegBar(listOf("MIX", "SOLO"), if (solo.isNotEmpty()) 1 else 0, accent, Modifier.fillMaxWidth()) { if (it == 0) { if (solo.isNotEmpty()) Airband.soloOn(solo) } else soloPick() }
                    Text(if (solo.isNotEmpty()) "only ${Airband.engine.label(solo.toLongOrNull() ?: 0)}" else "every open channel, the newest talker a little louder",
                        color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (picking) AirportPicker(Airband.airports(), view.airport?.icao ?: "", accent,
                if (fix == null && Geo.lastKnownPos() == null) "Turn on location to list the airports near you" else "") { id -> picking = false; Airband.pick(id.ifEmpty { Airband.SCAN }) }
            // where the span is and how many channels it holds, and the demodulators against what the device keeps up with
            val span = if (s != null && s.rate > 0) "%.3f to %.3f MHz".format(java.util.Locale.US, s.spanLo / 1e6, s.spanHi / 1e6) else "118.000 to 136.975 MHz"
            Text("AIRBAND · " + if (scan) "$span · channels show as they are heard" else "$span · ${rows.size} ${if (rows.size == 1) "channel" else "channels"}",
                color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (s != null) Text("demodulating ${s.stats.probes} now · this device keeps up with ${s.stats.cap} at once", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f), maxLines = 1)
            var dragging by remember { mutableStateOf<Float?>(null) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                ToggleBox(if (audioOn) "AUDIO ON" else "AUDIO OFF", audioOn, accent) { Airband.setAudio(!audioOn) }
                RowLabel("VOLUME")
                Slider(value = dragging ?: (gain * 100).toFloat(), onValueChange = { dragging = it; Airband.setAudio(audioOn, it / 100.0) }, onValueChangeFinished = { dragging = null },
                    valueRange = 0f..150f, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Palette.line), modifier = Modifier.weight(1f))
                Text("${(dragging ?: (gain * 100).toFloat()).toInt()}%", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
        }, body = {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                item(key = "ch:head") { HpSecHead("CHANNELS") }
                if (rows.isEmpty()) item(key = "ch:none") { EmptyState("airband", Modifier.fillMaxWidth().height(d.dp(240f)).panel(), accent, title = if (scan) "Nothing on the air yet" else null) }
                items(rows, key = { "ch:${it.key}" }) { r ->
                    AirRowLine(r, now.toDouble(), r.key in prefs.mute, solo == r.key, s?.playing?.contains(r.key) == true, openRow == r.key, accent,
                        onTap = { openRow = if (openRow == r.key) "" else r.key })
                }
                val miss = airMissingText(view.outside)
                if (miss.isNotEmpty()) item(key = "ch:miss") { Text(miss, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(d.dp(6f))) }
                item(key = "log:head") { HpSecHead("LOG") }
                hpLogItems(s, now, AIR_NAMER)
            }
        })
}

/** The AIRPORT chip: the airport picked (its code and name) or SCAN BAND. */
@Composable
private fun AirportChip(ap: AtlasAirport?, open: Boolean, accent: Color, onClick: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    Row(Modifier.clip(shape).background(if (open) accent.copy(alpha = 0.16f) else Palette.surface).border(1.dp, if (open) accent else Palette.line, shape).clickable { onClick() }
        .padding(horizontal = d.dp(9f), vertical = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Text("AIRPORT", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8f), letterSpacing = 1.sp)
        Text(ap?.icao ?: "SCAN BAND", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), maxLines = 1)
        if (ap != null) Text(ap.name, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthCap(d.dp(110f)))
        Text(if (open) "⌃" else "⌄", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f))
    }
}
private fun Modifier.widthCap(w: androidx.compose.ui.unit.Dp): Modifier = this.then(Modifier.width(w))

/** The picker: SCAN BAND, then the airports within reach, nearest first (none without a position or the atlas). */
@Composable
private fun AirportPicker(aps: List<AtlasAirport>, cur: String, accent: Color, note: String, pick: (String) -> Unit) {
    val d = rememberDims()
    @Composable
    fun row(id: String, title: String, name: String, sub: String) {
        val on = id == cur; val shape = RoundedCornerShape(d.dp(8f))
        Row(Modifier.fillMaxWidth().clip(shape).background(if (on) accent.copy(alpha = 0.12f) else Palette.panel).border(if (on) 2.dp else 1.dp, if (on) accent else Palette.line, shape)
            .clickable { pick(id) }.padding(horizontal = d.dp(10f), vertical = d.dp(7f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(title, color = if (on) accent else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), maxLines = 1)
            Text(name, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (sub.isNotEmpty()) Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        row("", "SCAN BAND", "every channel from 118.000 to 136.975 MHz in the span", "")
        for (a in aps) row(a.icao, a.icao, a.name, "${Units.fmtDist(a.km)} · ${a.freqs.size} ${if (a.freqs.size == 1) "channel" else "channels"}")
        if (note.isNotEmpty()) Text(note, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(d.dp(4f)))
    }
}

/** One channel: its label, a live level bar, when it was last heard and a mute tap. A tap opens its SOLO, a long press solos it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AirRowLine(r: AirRow, now: Double, muted: Boolean, soloed: Boolean, playing: Boolean, opened: Boolean, accent: Color, onTap: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(d.dp(8f))
    Column(Modifier.fillMaxWidth().clip(shape).background(if (r.open) Palette.ok.copy(alpha = 0.08f) else Palette.panel)
        .border(if (soloed) 2.dp else 1.dp, if (soloed) accent else if (r.open) Palette.ok.copy(alpha = 0.6f) else Palette.line, shape)
        .combinedClickable(onClick = onTap, onLongClick = { Airband.soloOn(r.key) }).padding(horizontal = d.dp(9f), vertical = d.dp(6f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(5f))) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                Text(r.name.ifEmpty { airMhz(r.hz) }, color = if (muted) Palette.muted else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), maxLines = 1)
                if (r.name.isNotEmpty()) Text(airMhz(r.hz), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), maxLines = 1)
                if (playing) Text("♪", color = Palette.ok, fontFamily = Mono, fontSize = d.sp(11f))
                if (soloed) Text("SOLO", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(8.5f), letterSpacing = 1.sp)
            }
            // the live level: the channel's power over its noise while it is open
            val lvl = if (r.open) (max(6.0, min(100.0, r.sigDb * 2.5)) / 100).toFloat() else 0f
            Box(Modifier.width(d.dp(56f)).height(d.dp(6f)).clip(RoundedCornerShape(3.dp)).background(Palette.line)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(lvl).background(Palette.ok))
            }
            val last = if (r.open) "ON AIR ${hpDur(r.openMs)}" else if (r.lastMs > 0) hpHeard(now, r.lastMs) else if (r.steady) "carrier, no voice" else "not heard yet"
            Text(last, color = if (r.open) Palette.ok else Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), maxLines = 1, modifier = Modifier.width(d.dp(84f)))
            ToggleBox(if (muted) "MUTED" else "MUTE", muted, accent) { Airband.mute(r.key) }
        }
        if (opened) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Chip(if (soloed) "BACK TO MIX" else "SOLO", soloed, accent) { Airband.soloOn(r.key) }
            if (r.txs > 0) Text("${r.txs} ${if (r.txs == 1) "transmission" else "transmissions"} heard", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        }
    }
}
