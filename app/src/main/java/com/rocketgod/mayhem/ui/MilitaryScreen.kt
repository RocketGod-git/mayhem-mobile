package com.rocketgod.mayhem.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.Geo
import com.rocketgod.mayhem.core.LocationGate
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.Military
import com.rocketgod.mayhem.core.atlas.Atlas
import com.rocketgod.mayhem.core.cb.CbSnap
import com.rocketgod.mayhem.core.hamplus.HpParams
import com.rocketgod.mayhem.core.hamplus.HpSnap
import com.rocketgod.mayhem.core.hamplus.HpTile
import com.rocketgod.mayhem.core.hamplus.HpTxRow
import com.rocketgod.mayhem.core.military.AleCall
import com.rocketgod.mayhem.core.military.AleSnap
import com.rocketgod.mayhem.core.military.HFGCS_FREQS
import com.rocketgod.mayhem.core.military.MIL_BANDS
import com.rocketgod.mayhem.core.military.MilBand
import com.rocketgod.mayhem.core.military.aleKind
import com.rocketgod.mayhem.core.military.khz
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val MIL_NAMER = object : HpNamer {
    override fun chan(hz: Long) = Military.label(hz)
    override fun name(t: HpTile) = Military.label(t.hz)
    override fun meta(r: HpTxRow) = if (r.hz < 30_000_000L) "USB" else "AM"
    override fun waiting(hold: String) = Military.label(hold.toLongOrNull() ?: 0)
}
private val MIL_NOTE = MutableStateFlow("" to 0L)
private val MIL_HOST = object : HpHost {
    override val note: StateFlow<Pair<String, Long>> get() = MIL_NOTE
    override fun note(text: String) { MIL_NOTE.value = text to System.currentTimeMillis() + 4_000 }
    override fun follow(key: String) {}
    override fun pref(kind: String, key: String) { if (kind == "mute") Military.toggleMute(key) }
    override fun setMode(m: HpParams.Mode) {}
    override fun setAudio(on: Boolean, gain: Double) = Military.setAudio(on, gain)
    override fun clear() = Military.clear()
    override fun stopReplay() = Military.stopReplay()
}

/** The HFGCS frequency chips' line: which of the picked ones are watched now, which the span cannot hold (web hfgcsChipsHtml). */
internal fun hfgcsNote(picked: List<Long>, watching: List<Long>, onHf: Boolean): String {
    val out = picked.filter { it !in watching }
    val now = if (watching.isNotEmpty()) "${if (onHf) "Watching now" else "Watched when the span is on HF"}, ${watching.joinToString(", ") { khz(it) }} kHz"
        else if (picked.isNotEmpty()) "None of the picked frequencies fits this span" else "Pick the HFGCS frequencies to watch"
    return now + if (out.isNotEmpty()) ". Outside this radio's span, ${out.joinToString(", ") { khz(it) }} kHz" else ""
}
/** Where the radio is now and what comes next (web milWatchHtml): the place, then what happens. */
internal fun milWatchText(w: Military.Watch): Pair<String, String> {
    if (w.kind.isEmpty()) return "NOTHING TO WATCH" to "pick a band this radio reaches"
    val where = "${if (w.kind == "hf") "HF" else "UHF"} %.3f to %.3f MHz".format(java.util.Locale.US, w.lo / 1e6, w.hi / 1e6)
    val then = when {
        w.next.isEmpty() -> "staying here"
        w.paused -> "PAUSED here, ${w.next} when resumed"
        w.held -> "staying while traffic is on the air, then ${w.next}"
        else -> "${w.next} in ${w.left} s"
    }
    return where to then
}
/** One ALE call's words (web aleCallHtml): the kind (or ON AIR), who called whom, and anything else said, unreadable words included. */
internal fun aleCallText(c: AleCall): Triple<String, String, String> {
    val kind = aleKind(c)
    fun addr(a: String) = a.ifEmpty { "?" }
    val who = when (kind) {
        "CALL" -> "TO ${c.to.joinToString(", ") { addr(it) }}${if (c.from.isNotEmpty()) " · FROM ${c.from}${if (c.sign == "TWAS") " (not taking calls)" else ""}" else " · calling station not heard"}"
        "SOUNDING" -> "${c.from}${if (c.sign == "TWAS") " · not taking calls" else ""}"
        "MESSAGE" -> "text message"
        else -> "protected or unreadable words only"
    }
    val extra = listOfNotNull(c.thru.takeIf { it.isNotEmpty() }?.let { "THRU $it" }) + c.msgs.map { "MSG \"$it\"" } +
        listOfNotNull(if (c.cmds.isNotEmpty()) "${c.cmds.size} ${if (c.cmds.size == 1) "command" else "commands"} (not decoded)" else null,
            if (c.unreadable > 0) "${c.unreadable} ${if (c.unreadable == 1) "word" else "words"} protected or unreadable" else null)
    return Triple(if (c.live) "ON AIR" else kind, who, extra.joinToString(" · "))
}
/** The ALE head (web aleHeadText). */
internal fun aleHeadText(s: AleSnap?): String {
    if (s == null) return "looking for ALE across the span"
    val n = s.calls.size
    return "${if (s.stats.readers > 0) "reading ${s.stats.readers} ${if (s.stats.readers == 1) "burst" else "bursts"} now" else "looking for ALE across the span"} · this device keeps up with ${s.stats.cap} at once · $n ${if (n == 1) "call" else "calls"} logged"
}

private const val MIL_ABOUT = "Military follows the bands picked together. HFGCS VOICE is the US Air Force High Frequency Global Communications System, heard worldwide on upper sideband at 4724, 6712, 6739, 8992, 11175, 13200 and 15016 kHz: every picked frequency inside the span is heard at once, each opening on a voice and closing when it ends, and every transmission is kept to play back. A HackRF at 20 MS/s holds all of them, a narrower radio the ones that fit, 8992 and 11175 first as they are on day and night. ALE reads MIL-STD-188-141 2G calls (8 tones, 125 baud) anywhere in the HF span, on any channel, and lists who called whom, on what frequency and when; words that are protected or too damaged to read are counted and labeled, not hidden. MIL AIR UHF is Airband's military band, 225.000 to 399.975 MHz AM, stepping through it a window at a time, with 243.000 MHz as GUARD. With HF and UHF both picked the radio takes turns, staying while anything is on the air. HF needs a radio that tunes below 24 MHz, a HackRF, or an RTL-SDR with direct sampling or an HF upconverter."

/**
 * Military: the bands to follow (HFGCS voice, ALE, military air UHF) as chips picked together, why a band is off on
 * this radio, where the radio is and what comes next, the live bar and the audio, then a section a band: the HFGCS
 * frequencies, channels and transmissions kept (time, frequency, length, PLAY), the ALE calls read, and the UHF
 * channels heard and their transmissions. Twin of web renderMilitary.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MilitaryScreen(accent: Color) {
    val d = rememberDims()
    val e = Military.engine
    val hfSnap = e.hf.snap.collectAsState().value as? CbSnap
    val uhfSnap = e.uhf.snap.collectAsState().value as? CbSnap
    val aleSnap by e.ale.snap.collectAsState()
    val on by Military.on.collectAsState()
    val picks by Military.hfPicks.collectAsState()
    val watch by Military.watch.collectAsState()
    val audioOn by Military.audioOn.collectAsState()
    val gain by Military.gain.collectAsState()
    val mute by Military.mute.collectAsState()
    val atlas by Atlas.data.collectAsState()
    var full by remember { mutableStateOf(false) }
    val now = produceState(System.currentTimeMillis()) { while (true) { delay(250); value = System.currentTimeMillis() } }.value
    LaunchedEffect(Unit) { while (true) { Military.tick(); delay(500) } }
    LaunchedEffect(atlas) { Military.atlasReady() }
    val why = Military.whyAll()
    val onHf = watch.kind == "hf"
    val live: HpSnap? = if (watch.kind == "uhf") uhfSnap else hfSnap
    val acts = HpActs({}, {}, { ids, label, k -> if (ids.isNotEmpty()) (if (watch.kind == "uhf") e.uhf else e.hf).replayTx(ids, label, k) }, {}, { _, _ -> }, MIL_HOST, MIL_NAMER)
    val onAir = (live?.stats?.onAir ?: 0) + (if (onHf) aleSnap?.readers?.count { it.locked } ?: 0 else 0)
    val heard = (hfSnap?.rows?.count { !it.live } ?: 0) + (aleSnap?.calls?.size ?: 0) + (uhfSnap?.rows?.count { !it.live } ?: 0)
    val wf = waterfallOn(MayhemApp.MILITARY, phoneDefault = false)
    val hfOk = on[MilBand.HFGCS] == true && why[MilBand.HFGCS].isNullOrEmpty()
    val aleOk = on[MilBand.ALE] == true && why[MilBand.ALE].isNullOrEmpty()
    val uhfOk = on[MilBand.UHF] == true && why[MilBand.UHF].isNullOrEmpty()
    val geoFix by Geo.fix.collectAsState()
    val noPos = geoFix == null && Geo.lastKnownPos() == null

    /** The list (the live bar, the channels, the transmissions and the calls), inline and again full screen. */
    @Composable
    fun page(modifier: Modifier) {
        LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            // the live bar scrolls with the lists, never pinned over them (as on the web)
            item(key = "live") { HpLiveBar(live, now, audioOn, "", accent, acts) }
            if (!hfOk && !aleOk && !uhfOk) item(key = "empty") { EmptyState("military", Modifier.fillMaxWidth().heightIn(min = d.dp(220f)).panel(), accent) }
            if (hfOk) {
                item(key = "hf:head") { HpSecHead("HFGCS VOICE") }
                item(key = "hf:chips") {
                    Column(verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                            for (hz in HFGCS_FREQS) Chip(khz(hz), hz in picks, accent, dim = hz !in watch.watching && hz in picks) { Military.setHf(hz) }
                        }
                        Text(hfgcsNote(picks, watch.watching, onHf), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
                    }
                }
                // one row per frequency watched, before the receiver runs too, so the rows agree with "Watching now" (web airRows)
                val rows = com.rocketgod.mayhem.core.military.milHfRows(hfSnap?.chans, hfSnap?.tiles, watch.watching)
                if (rows.isEmpty()) item(key = "hf:none") { Dim("no HFGCS frequency in this span") }
                items(rows, key = { "hf:c:${it.key}" }) { c ->
                    ChanLine(Military.label(c.hz), c.open, c.lastMs, c.key in mute, hfSnap?.playing?.contains(c.key) == true, now.toDouble(), accent) { Military.toggleMute(c.key) }
                }
                item(key = "hf:txh") { HpSecHead("HFGCS TRANSMISSIONS") }
                txItems(this, hfSnap, "hf", "every HFGCS transmission heard is kept here with its time, frequency and length, a tap on PLAY plays it", accent)
            }
            if (aleOk) {
                item(key = "ale:head") { HpSecHead("ALE CALLS") }
                item(key = "ale:stat") { Text(if (onHf) aleHeadText(aleSnap) else "ALE is read while the span is on HF", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f)) }
                val calls = (aleSnap?.live.orEmpty() + aleSnap?.calls.orEmpty()).take(200)
                if (calls.isEmpty()) item(key = "ale:none") { Dim("ALE calls heard anywhere in the HF span show here, who called whom, the frequency and the time") }
                items(calls, key = { "ale:${it.id}:${it.live}" }) { c -> AleLine(c, accent) }
            }
            if (uhfOk) {
                item(key = "uhf:head") { HpSecHead("MIL AIR UHF") }
                val here = uhfSnap?.chans?.filter { it.inSpan && (it.open || it.steady || uhfSnap.tiles.any { t -> t.key == it.key }) }.orEmpty()
                val keys = here.map { it.key }.toSet()
                val away = uhfSnap?.tiles?.filter { it.key !in keys && it.lastMs > 0 }?.sortedByDescending { it.lastMs }.orEmpty()
                if (here.isEmpty() && away.isEmpty()) item(key = "uhf:none") { Dim("nothing heard on UHF yet, the span steps through 225 to 400 MHz in ${watch.uhfWindows} ${if (watch.uhfWindows == 1) "window" else "windows"} on this radio, 243.000 is GUARD") }
                if (noPos) item(key = "uhf:geo") {
                    Text("Turn on location to name the airfields near you", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.fillMaxWidth().clickable { LocationGate.reopen(MayhemApp.MILITARY) }.padding(vertical = d.dp(4f)))
                }
                items(here, key = { "uhf:c:${it.key}" }) { c ->
                    val t = uhfSnap?.tiles?.firstOrNull { it.key == c.key }
                    ChanLine(Military.label(c.hz), c.open, t?.lastMs ?: 0.0, c.key in mute, uhfSnap?.playing?.contains(c.key) == true, now.toDouble(), accent) { Military.toggleMute(c.key) }
                }
                items(away, key = { "uhf:a:${it.key}" }) { t -> ChanLine(Military.label(t.hz), false, t.lastMs, t.key in mute, false, now.toDouble(), accent) { Military.toggleMute(t.key) } }
                item(key = "uhf:txh") { HpSecHead("UHF TRANSMISSIONS") }
                txItems(this, uhfSnap, "uhf", "every UHF transmission heard is kept here with its time, frequency and length", accent)
            }
            item(key = "about") { Text(MIL_ABOUT, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.padding(d.dp(6f))) }
        }
    }

    PacketFrame(accent, Military.log, tag = "MILITARY", title = "HFGCS · ALE · UHF AIR", roomy = true, titleRow = true, waterfall = wf,
        right = if (heard > 0) "$heard heard" else "nothing heard yet",
        onWaterfall = { Apps.setWaterfall(MayhemApp.MILITARY, !wf) }, retune = { Military.retune(it) },
        lamp = {
            if (live?.replay?.active == true) Lamp("REPLAYING", Palette.accent2, blink = true)
            else if (onAir > 0) Lamp("$onAir ON AIR", Palette.ok, blink = true)
            else Lamp(if (watch.kind.isNotEmpty()) "LISTENING" else "IDLE", Palette.accent2, blink = watch.kind.isNotEmpty())
        },
        controls = {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                for (b in MIL_BANDS) BandChip(b, on[b] == true, why[b].orEmpty(), accent) { val msg = Military.setBand(b); if (msg.isNotEmpty()) MIL_HOST.note(msg) }
            }
            for (b in MIL_BANDS) { val w = why[b].orEmpty(); if (w.isNotEmpty()) Text("${Military.NAMES[b]}, $w", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f)) }
            val (where, then) = milWatchText(watch)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(where, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
                    Text(then, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
                }
                if (watch.next.isNotEmpty()) {
                    Chip(if (watch.paused) "RESUME" else "PAUSE HERE", watch.paused, accent) { Military.togglePause() }
                    Chip("NEXT", false, accent) { Military.next() }
                }
            }
            var dragging by remember { mutableStateOf<Float?>(null) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
                ToggleBox(if (audioOn) "AUDIO ON" else "AUDIO OFF", audioOn, accent) { Military.setAudio(!audioOn) }
                RowLabel("VOLUME")
                Slider(value = dragging ?: (gain * 100).toFloat(), onValueChange = { dragging = it; Military.setAudio(audioOn, it / 100.0) }, onValueChangeFinished = { dragging = null },
                    valueRange = 0f..150f, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Palette.line), modifier = Modifier.weight(1f))
                Text("${(dragging ?: (gain * 100).toFloat()).toInt()}%", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
            }
        }, body = {
            FullWindow({ full = true }, Modifier.fillMaxWidth().weight(1f)) { page(Modifier.fillMaxSize()) }
        })
    // full screen: the same list at full height
    if (full) FullscreenPanel("MILITARY", accent, onClose = { full = false }) { page(Modifier.fillMaxWidth().weight(1f)) }
}

private fun txItems(scope: androidx.compose.foundation.lazy.LazyListScope, s: HpSnap?, eng: String, empty: String, accent: Color) {
    val rows = s?.rows.orEmpty().take(200)
    if (rows.isEmpty()) scope.item(key = "$eng:txnone") { Dim(empty) }
    scope.items(rows, key = { "$eng:tx:${it.id}" }) { r -> TxLine(r, eng, accent) }
}

@Composable
private fun Dim(text: String) {
    val d = rememberDims()
    Text(text, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(d.dp(6f)))
}

/** A band chip: its name and band, picked or not; a band this radio cannot reach dimmed, "not on this radio". */
@Composable
private fun BandChip(b: MilBand, picked: Boolean, why: String, accent: Color, onClick: () -> Unit) {
    val d = rememberDims()
    val on = picked && why.isEmpty(); val shape = RoundedCornerShape(d.dp(8f))
    Column(Modifier.heightIn(min = d.dp(44f)).pressable(look = if (Palette.glass) tileLook(on, accent, RoundedCornerShape(d.dp(14f)))
            else Modifier.clip(shape).background(if (on) accent.copy(alpha = 0.16f) else Palette.surface).border(1.dp, if (on) accent else Palette.line, shape)) { onClick() }.padding(horizontal = d.dp(10f), vertical = d.dp(5f)), verticalArrangement = Arrangement.Center) {
        Text(Military.NAMES[b].orEmpty(), color = if (why.isNotEmpty()) Palette.muted else if (on) accent else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
        Text(if (why.isNotEmpty()) "not on this radio" else Military.SUBS[b].orEmpty(), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f))
    }
}

/** A channel: its label, on the air or when last heard, and a mute tap. */
@Composable
private fun ChanLine(label: String, open: Boolean, lastMs: Double, muted: Boolean, playing: Boolean, now: Double, accent: Color, onMute: () -> Unit) {
    val d = rememberDims(); val shape = RoundedCornerShape(d.dp(if (Palette.glass) 14f else 8f))
    Row(Modifier.fillMaxWidth().then(milRow(open, shape))
        .padding(horizontal = d.dp(9f), vertical = d.dp(6f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text(label, color = if (muted) Palette.muted else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), modifier = Modifier.weight(1f))
        if (playing) Text("♪", color = Palette.ok, fontFamily = Mono, fontSize = d.sp(11f))
        Text(if (open) "ON AIR" else hpHeard(now, lastMs), color = if (open) Palette.ok else Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
        ToggleBox(if (muted) "MUTED" else "MUTE", muted, accent) { onMute() }
    }
}

/** A transmission kept: time, frequency, length, and PLAY from the time machine (or NO AUDIO KEPT). */
@Composable
private fun TxLine(r: HpTxRow, eng: String, accent: Color) {
    val d = rememberDims(); val shape = RoundedCornerShape(d.dp(if (Palette.glass) 14f else 8f))
    val name = Military.label(r.hz)
    Row(Modifier.fillMaxWidth().then(milRow(r.live, shape, wash = false))
        .padding(horizontal = d.dp(9f), vertical = d.dp(5f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Text(hpClock(r.startMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        Text(name, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.weight(1f))
        Text(if (r.live) "ON AIR" else hpDur(r.endMs - r.startMs), color = if (r.live) Palette.ok else Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
        if (r.recorded && !r.live) Chip("PLAY", false, accent) { if (!Military.replay(eng, r.id, name)) MIL_HOST.note("That audio is no longer kept") }
        else if (!r.live) Text("NO AUDIO KEPT", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(8.5f))
    }
}

/** One ALE call: when, the dial frequency, what it was, who called whom, and anything unreadable said so. */
@Composable
private fun AleLine(c: AleCall, accent: Color) {
    val d = rememberDims(); val shape = RoundedCornerShape(d.dp(if (Palette.glass) 14f else 8f))
    val (kind, who, extra) = aleCallText(c)
    Column(Modifier.fillMaxWidth().then(milRow(c.live, shape, wash = false))
        .padding(horizontal = d.dp(9f), vertical = d.dp(5f)), verticalArrangement = Arrangement.spacedBy(d.dp(2f))) {
        Row(horizontalArrangement = Arrangement.spacedBy(d.dp(8f)), verticalAlignment = Alignment.CenterVertically) {
            Text(hpClock(c.startMs), color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
            Text("${khz(Math.round(c.hz / 100.0) * 100)} kHz", color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f))
            Text(kind, color = if (c.live) Palette.ok else if (kind == "UNREADABLE") Palette.muted else accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9.5f))
        }
        Text(who, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
        if (extra.isNotEmpty()) Text(extra, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f))
    }
}

/** A row of the Military lists: raised under Layered Glass (a live one edged green with a green wash and glow), the
 *  flat panel otherwise. */
private fun milRow(live: Boolean, shape: androidx.compose.ui.graphics.Shape, wash: Boolean = true): Modifier =
    if (Palette.glass) Modifier.raised(shape, edge = if (live) Palette.ok.copy(alpha = 0.7f) else null, glow = live, elevation = 4.dp)
        .background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Palette.ok.copy(alpha = if (live && wash) 0.16f else 0f), Color.Transparent)))
    else Modifier.clip(shape).background(if (live && wash) Palette.ok.copy(alpha = 0.08f) else Palette.panel).border(1.dp, if (live) Palette.ok.copy(alpha = 0.6f) else Palette.line, shape)
