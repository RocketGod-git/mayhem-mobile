package com.rocketgod.mayhem.ui

import com.rocketgod.mayhem.core.UnitSystem
import com.rocketgod.mayhem.core.Units
import com.rocketgod.mayhem.core.crow.CrowFlash
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.rocketgod.mayhem.BuildConfig
import com.rocketgod.mayhem.core.Apps
import com.rocketgod.mayhem.core.MayhemApp
import com.rocketgod.mayhem.core.NavBar
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.SdrEngine
import com.rocketgod.mayhem.usb.HackRfOne
import com.rocketgod.mayhem.usb.RtlSdr
import com.rocketgod.mayhem.net.RtlTcp
import kotlinx.coroutines.delay
import com.rocketgod.mayhem.core.ham.Ham
import com.rocketgod.mayhem.core.ham.HamDemod.Mode as HamMode
import kotlin.math.roundToInt

/** Where Settings lands when it opens: the radio line under the digits asks for "radio". */
object SettingsNav {
    var jump by mutableStateOf<String?>(null)
    fun open(section: String) {
        RadioUi.open = false
        jump = section
        if (Apps.current.value != MayhemApp.SETTINGS) Apps.open(MayhemApp.SETTINGS)
    }
}

/** One searchable row of a Settings group: the words it answers to, and how it draws. */
private class SRow(val keys: String, val content: @Composable () -> Unit)

/** The Flights app's per-category notable-alert toggles: tap a color to silence that kind's first-seen banner. */
@Composable
private fun NotableAlertsRow() {
    val d = rememberDims()
    var tick by remember { mutableStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") tick
    Column(Modifier.fillMaxWidth().padding(horizontal = d.dp(14f), vertical = d.dp(8f))) {
        Text("Notable alerts", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f))
        Text("A banner and chime the first time each kind is heard this session. Tap a color to turn it off.",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f), modifier = Modifier.padding(top = 2.dp))
        Spacer(Modifier.height(d.dp(8f)))
        val sc = rememberScrollState()
        Row(Modifier.horizontalScroll(sc), horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            for (c in com.rocketgod.mayhem.core.AircraftNotableCat.entries) {
                val on = com.rocketgod.mayhem.core.AdsbJournal.isAlerted(c)
                val col = Color(c.colorArgb)
                val shape = RoundedCornerShape(6.dp)
                Text(c.label, color = if (on) inkOn(col) else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Black, fontSize = d.sp(9f), 
                    modifier = Modifier.clip(shape)
                        .background(if (on) col else Color.Transparent)
                        .border(1.dp, if (on) col else col.copy(alpha = 0.45f), shape)
                        .clickable { com.rocketgod.mayhem.core.AdsbJournal.setAlerted(c, !on); tick++ }
                        .padding(horizontal = d.dp(8f), vertical = d.dp(4f)))
            }
        }
    }
}

/**
 * Settings: everything that is about the radio, the bar or the app rather than the signal on screen. It opens on
 * the app it was opened from ("this app"), then the radio, and searches every row and every app's explainer. A
 * switch is a switch, a level is a slider, a choice is a segmented row; only the bias tee asks, once.
 */
@Composable
fun SettingsScreen(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val scroll = rememberScrollState()
    val tops = remember { HashMap<String, Int>() }
    val edges = remember { floatArrayOf(0f, 0f) }   // the scroll viewport's top and bottom in the window, for drag auto-scroll
    var q by remember { mutableStateOf("") }
    val over = Apps.settingsOver()
    val multi by Apps.pagerMulti.collectAsState()
    val rdsOn by SdrEngine.rdsWanted.collectAsState()
    val hdOn by SdrEngine.hdWanted.collectAsState()
    val ham by Ham.state.collectAsState()
    val opensLast by NavBar.opensOnLast.collectAsState()
    val txOn = com.rocketgod.mayhem.core.Tx.enabled.collectAsState().value
    val txProtected = com.rocketgod.mayhem.core.Tx.allowProtected.collectAsState().value
    var how by remember { mutableStateOf<MayhemApp?>(null) }
    // Every group starts folded each time Settings opens, so the page reads as a short list of headings.
    val opened = remember { mutableStateListOf<String>() }
    LaunchedEffect(SettingsNav.jump) {
        val j = SettingsNav.jump ?: return@LaunchedEffect
        // RADIO has no body: its pill (and anything sent to it) opens the RADIO panel itself
        if (j == "radio") { SettingsNav.jump = null; RadioUi.show(); return@LaunchedEffect }
        if (j !in opened) opened.add(j)
        delay(80)
        tops[j]?.let { scroll.animateScrollTo(it) }
        SettingsNav.jump = null
    }
    val term = q.trim()
    fun hit(keys: String) = term.isEmpty() || keys.contains(term, ignoreCase = true)
    // while searching, every group with a hit is open; clearing the search puts the folds back as they were
    val folds = Folds(opened, term.isNotEmpty())

    // ---- the rows, by section ----
    val appRows = when (over) {
        MayhemApp.AUDIO -> listOf(
            SRow("rds station name radiotext fm") { SwitchRow("RDS", rdsOn, "Station name and radiotext on broadcast FM") { SdrEngine.setRds(it) } },
            SRow("hd radio digital") { SwitchRow("HD Radio", hdOn, "The digital sidebands, where a station has them") { SdrEngine.setHd(it) } },
        )
        MayhemApp.HAM -> hamRows(ham)
        MayhemApp.PAGER -> listOf(
            SRow("mode single multi hunt channels") { SegRow("Mode", listOf("0" to "SINGLE", "1" to "MULTI"), if (multi) "1" else "0") { Apps.setPagerMulti(it == "1") } },
            SRow("fold repeats duplicate") { SwitchRow("Fold repeats", PagerUi.fold) { PagerUi.fold = it } },
        )
        MayhemApp.ADSB -> listOf(
            SRow("notable alerts banner chime emergency military police medevac special vip reach squawk") { NotableAlertsRow() },
        )
        MayhemApp.BTLE, MayhemApp.WLAN -> listOf(
            SRow("notable alerts banner chime surveillance flock alpr body cam drone tracker flipper intercept cctv fleet radio") { DevAlertsRow() },
        )
        else -> emptyList()
    }
    // The radio's own settings live in the RADIO panel; its heading here opens it, and a search for gain lands on it.
    val radioKeys = "radio gain lna vga amp agc bias tee ppm sample rate filter"
    val barRows = listOf(
        SRow("opens on start home last") { SegRow("Opens on", listOf("home" to "HOME", "last" to "LAST APP"), if (opensLast) "last" else "home") { NavBar.setOpensOnLast(it == "last") } },
    )
    val barKeys = "bar order apps reorder drag " + NavBar.all().joinToString(" ") { it.title + " " + it.blurb }
    val lookKeys = "look skin theme colour color waterfall palette $UNITS_KEYS " + Skin.entries.joinToString(" ") { it.title }
    val stationKeys = "station callsign call grid license name dmr aprs ssid"
    val txKeys = "transmit tx enable license dummy load protected bands gnss gps aviation adsb cellular override"
    val firmwareKeys = "evil crow firmware flash flasher crowlink stock esp32 ch340 sub-ghz cc1101 restore update board"
    val howApps = NavBar.all().sortedBy { com.rocketgod.mayhem.core.appGroupOf(it) }   // the bar's default order (web BAR_DEFAULT)
    val logKeys = "log diagnostics share save problem"
    val aboutKeys = "about version license source credits made by rocketgod pirates data sources fcc ised acma ourairports"

    val desk = d.widthDp >= 1100
    @Composable
    fun sections() {
            SearchField(q, accent) { q = it }
            Spacer(Modifier.height(d.dp(10f)))
            RadioCard(accent)
            // the essential radio controls (gain, amp, antenna power) right under the card, a tap away from any screen
            if (term.isEmpty()) GainEssentials(accent)

            if (over != null) Section("app", over.title.uppercase(), "this app", tops, folds, appRows.filter { hit(it.keys + " " + over.title) })
            if (hit(radioKeys)) SectionHead("radio", "RADIO", Radio.label.ifEmpty { null }, tops, folds, link = { RadioUi.show() }) {}

            val showBarList = hit(barKeys)
            val barShown = barRows.filter { hit(it.keys) }
            if (barShown.isNotEmpty() || showBarList) SectionHead("bar", "BAR", null, tops, folds) {
                if (barShown.isNotEmpty()) Group(barShown)
                if (showBarList) {
                    Spacer(Modifier.height(d.dp(8f)))
                    BarChecklist(accent, scroll, edges)
                    Text("Ticked apps sit in the bar along the bottom, in this order. Drag ≡ to move one.", color = Palette.muted, fontFamily = Mono,
                        fontSize = d.sp(10f), modifier = Modifier.padding(start = d.dp(4f), top = d.dp(6f)))
                }
            }

            if (hit(lookKeys)) SectionHead("look", "LOOK", null, tops, folds) { LookGroup(ctx) }
            if (hit(stationKeys)) SectionHead("station", "STATION", "for the HAM logbook, APRS and FT8", tops, folds) { StationGroup(accent) }
            if (hit(txKeys)) SectionHead("transmit", "TRANSMIT", null, tops, folds) {
                Group(listOf(SRow(txKeys) {
                    SwitchRow("Transmit", txOn, "Signal generator, Morse, OOK. Most bands need a license; use a dummy load or a rated antenna.", tint = Palette.danger) {
                        com.rocketgod.mayhem.core.Tx.setEnabled(ctx, it)
                    }
                }, SRow(txKeys) {
                    SwitchRow("Allow protected bands", txProtected, "Off: the transmit apps refuse GNSS, aviation, emergency beacon and cellular downlink frequencies. ADS-B needs this on.", tint = Palette.danger) {
                        com.rocketgod.mayhem.core.Tx.setAllowProtected(ctx, it)
                    }
                }))
            }

            if (hit(firmwareKeys)) SectionHead("firmware", "EVIL CROW", "flash CrowLink or stock firmware over USB", tops, folds) { EvilCrowFlashGroup(accent) }

            val howShown = howApps.filter { a -> hit("how it works help " + a.title + " " + a.blurb + " " + (HOW[a]?.joinToString(" ") ?: "")) }
            val tipsShown = TIPS.filter { (k, v) -> hit("tips field notes $k $v") }
            if (howShown.isNotEmpty() || tipsShown.isNotEmpty()) SectionHead("how", "HOW IT WORKS", null, tops, folds) {
                for (cat in listOf("Receive", "Analyze", "Transmit", "Tools")) {
                    val apps = howShown.filter { it.category == cat }
                    if (apps.isEmpty()) continue
                    Text(cat.uppercase(), color = tintFor(apps.first()), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 2.sp,
                        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(8f), bottom = d.dp(4f)))
                    Group(apps.map { a -> SRow(a.name) { HowRow(a, how == a, accent) { how = if (how == a) null else a } } })
                }
                if (tipsShown.isNotEmpty()) {
                    Text("TIPS", color = Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(9f), letterSpacing = 2.sp,
                        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(10f), bottom = d.dp(4f)))
                    Group(tipsShown.map { (k, v) -> SRow(k) { ValueRow(k, "", v) } })
                }
            }

            if (hit(logKeys)) SectionHead("log", "LOG", null, tops, folds) {
                Group(listOf(SRow(logKeys) {
                    SRowLayout("Diagnostics log", "What the radio and decoders are doing. Share it when reporting a problem.") {
                        SmallButton("OPEN", accent) { LogUi.open = true }
                    }
                }))
            }
            if (hit("stats users how many people installs downloads")) {
                val uri = LocalUriHandler.current
                SectionHead("stats", "STATS", "how many people use Mayhem, on every platform", tops, folds,
                    link = { runCatching { uri.openUri("https://rocketgod.dev/mayhem-stats/") } }) {}
            }
            if (hit(aboutKeys)) SectionHead("about", "ABOUT", null, tops, folds) { AboutGroup(accent) }
            Spacer(Modifier.height(d.dp(16f)))
    }

    if (desk) {
        // desktop widths: a wider page, and inside an open section the rows two to a line
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            CompositionLocalProvider(LocalSettingsPairs provides true) {
                Column(Modifier.widthIn(max = 1040.dp).fillMaxSize().padding(horizontal = 20.dp)
                    .onGloballyPositioned { val y = it.positionInWindow().y; edges[0] = y; edges[1] = y + it.size.height }
                    .verticalScroll(scroll)) { sections() }
            }
        }
    } else Column(
        Modifier.fillMaxSize().onGloballyPositioned { val y = it.positionInWindow().y; edges[0] = y; edges[1] = y + it.size.height }
            .verticalScroll(scroll),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth()) { sections() }
    }
}

// ---------------------------------------------------------------- essential radio controls at the top of Settings

/**
 * The essential radio controls kept at the top of Settings, so the amp and gain are a tap away without opening the
 * RADIO panel. Only what the attached radio has is drawn; the setters are the same ones the panel uses, so a change
 * here hands the gain over by hand (AGC off) and is saved per board exactly as it is there. Nothing shows with no radio.
 */
@Composable
private fun GainEssentials(accent: Color) {
    val d = rememberDims()
    val radio by Radio.kind.collectAsState()
    val caps = Radio.caps ?: return
    val agc by SdrEngine.agc.collectAsState()
    val lna by SdrEngine.radioLna.collectAsState()
    val vga by SdrEngine.radioVga.collectAsState()
    val amp by SdrEngine.radioAmp.collectAsState()
    val bias by SdrEngine.biasTee.collectAsState()
    val tunerAgc by SdrEngine.tunerAgc.collectAsState()
    val rtl = radio == Radio.Kind.RTLSDR
    var askBias by remember { mutableStateOf(false) }
    if (askBias) BiasTeeDialog(accent, caps.biasVolts, if (rtl) "RTL-SDR" else "HackRF",
        onConfirm = { NavBar.acceptBias(); SdrEngine.setBiasTee(true); askBias = false }, onCancel = { askBias = false })
    val shape = RoundedCornerShape(50.dp)
    @Composable
    fun chip(label: String, on: Boolean, onTap: () -> Unit) {
        val look = if (on) Modifier.clip(shape).background(accent)
                   else if (Palette.glass) Modifier.glassCtl(shape) else Modifier.clip(shape).border(1.dp, accent.copy(alpha = 0.6f), shape)
        Box(Modifier.heightIn(min = 44.dp).then(look).pressable { onTap() }.padding(horizontal = d.dp(13f), vertical = d.dp(8f)), contentAlignment = Alignment.Center) {
            Text(label, color = if (on) inkOn(accent) else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 1.sp)
        }
    }
    @Composable
    fun step(label: String, auto: Boolean, onMinus: () -> Unit, onPlus: () -> Unit) {
        Row(Modifier.heightIn(min = 44.dp).clip(shape).border(1.dp, accent.copy(alpha = 0.45f), shape), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.pressable { onMinus() }.padding(horizontal = d.dp(12f), vertical = d.dp(8f)), contentAlignment = Alignment.Center) {
                Text("−", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
            }
            Text(label, color = if (auto) Palette.muted else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), modifier = Modifier.padding(horizontal = d.dp(4f)))
            Box(Modifier.pressable { onPlus() }.padding(horizontal = d.dp(12f), vertical = d.dp(8f)), contentAlignment = Alignment.Center) {
                Text("+", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(16f))
            }
        }
    }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(top = d.dp(10f)),
        horizontalArrangement = Arrangement.spacedBy(d.dp(6f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
        chip("AGC", agc) { SdrEngine.setAgc(!agc) }
        when {
            caps.stagedGain -> {
                step("LNA $lna${if (agc) " AUTO" else ""}", agc, { SdrEngine.setRadioLna(lna - SdrEngine.LNA_STEP) }, { SdrEngine.setRadioLna(lna + SdrEngine.LNA_STEP) })
                step("VGA $vga${if (agc) " AUTO" else ""}", agc, { SdrEngine.setRadioVga(vga - SdrEngine.VGA_STEP) }, { SdrEngine.setRadioVga(vga + SdrEngine.VGA_STEP) })
            }
            caps.tunerGain -> step("GAIN ${minOf(48, vga)}${if (agc || tunerAgc) " AUTO" else ""}", agc || tunerAgc,
                { SdrEngine.setRadioVga(vga - SdrEngine.VGA_STEP) }, { SdrEngine.setRadioVga(vga + SdrEngine.VGA_STEP) })
            caps.oneGain -> {
                val g = com.rocketgod.mayhem.usb.PlutoSdr.clampGain(lna + vga)
                step("GAIN $g${if (agc || tunerAgc) " AUTO" else ""}", agc || tunerAgc, { SdrEngine.setOneGain(g - 1) }, { SdrEngine.setOneGain(g + 1) })
            }
        }
        if (caps.amp) chip(if (amp) "AMP +14" else "AMP OFF", amp) { SdrEngine.toggleRadioAmp() }
        if (caps.biasT) chip(if (rtl) "BIAS-T" else "ANT PWR", bias) {
            if (bias) SdrEngine.setBiasTee(false) else if (NavBar.biasOk) SdrEngine.setBiasTee(true) else askBias = true
        }
    }
}

// ---------------------------------------------------------------- the radio card

@Composable
private fun RadioCard(accent: Color) {
    val d = rememberDims()
    val radio by Radio.kind.collectAsState()
    val lo by SdrEngine.freqHz.collectAsState()
    val offset by SdrEngine.offsetHz.collectAsState()
    val level by SdrEngine.levelDb.collectAsState()
    val agc by SdrEngine.agc.collectAsState()
    val lna by SdrEngine.radioLna.collectAsState()
    val vga by SdrEngine.radioVga.collectAsState()
    val amp by SdrEngine.radioAmp.collectAsState()
    val bias by SdrEngine.biasTee.collectAsState()
    val muted by SdrEngine.muted.collectAsState()
    val up = radio != Radio.Kind.NONE && RadioStatus.connected
    val rtl = radio == Radio.Kind.RTLSDR
    val pluto = radio == Radio.Kind.PLUTO
    val shape = RoundedCornerShape(if (Palette.glass) 16.dp else 12.dp)
    Column(
        Modifier.fillMaxWidth()
            .then(if (Palette.glass) Modifier.raised(shape, edge = if (up) null else Palette.accent2.copy(alpha = 0.7f))
                .background(Brush.horizontalGradient(listOf((if (up) Palette.ok else Palette.accent2).copy(alpha = 0.10f), Color.Transparent)))
            else Modifier.clip(shape)
                .background(Brush.radialGradient(listOf(accent.copy(alpha = 0.20f), Color.Transparent), radius = 900f, center = androidx.compose.ui.geometry.Offset(2000f, 0f)))
                .background(Palette.surface.copy(alpha = 0.92f)).border(1.dp, Palette.line, shape))
            .padding(d.dp(if (Palette.glass) 14f else 12f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(10f))
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Box(Modifier.size(8.dp).background(if (up) Palette.ok else Palette.danger, CircleShape))
            Text(if (up) Radio.label.uppercase() else "NO RADIO", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f),
                letterSpacing = if (Palette.glass) 2.sp else 1.sp, modifier = Modifier.weight(1f))
            if (rtl && Radio.rtlTuner.isNotEmpty()) Badge(Radio.rtlTuner)
        }
        if (up) Row(Modifier.fillMaxWidth()) {
            Stat("TUNED", "%.3f".format((lo + offset) / 1e6), Modifier.weight(1f))
            Stat("RATE", "%.2f Msps".format(SdrEngine.currentRate() / 1e6), Modifier.weight(1f))
            Stat("GAIN", if (agc) "AGC" else if (rtl) "$vga dB" else if (pluto) "${com.rocketgod.mayhem.usb.PlutoSdr.clampGain(lna + vga)} dB" else "$lna/$vga dB", Modifier.weight(1f))
        }
        if (up) LevelBar(level, accent, Modifier.fillMaxWidth().height(d.dp(5f)))
        val badges = buildList {
            if (rtl && Radio.rtlHfReady) add("HF READY" to true)
            if (bias) add("BIAS-T ON" to true)
            if (!rtl && !pluto && up && amp) add("AMP +14" to true)
            if (muted) add("MUTED" to true)
        }
        if (badges.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) { for ((b, hot) in badges) Badge(b, hot) }
        if (RadioStatus.text.isNotBlank()) Text(RadioStatus.text, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(9.5f))
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    val d = rememberDims()
    Column(modifier) {
        Text(label, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp)
        Text(value, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
    }
}

@Composable
private fun Badge(text: String, hot: Boolean = false) {
    val d = rememberDims()
    val c = if (hot) Palette.accent2 else Palette.muted
    Text(text, color = c, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 1.sp, 
        modifier = Modifier.border(1.dp, if (hot) c else Palette.line, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 3.dp))
}

// ---------------------------------------------------------------- RADIO: the connected radio's own settings

/** The RADIO panel: open over whatever is running, which keeps receiving underneath. */
object RadioUi {
    var open by mutableStateOf(false)
    /** Open it; Settings closes first (it is an app here, so leaving it goes back to what it was open over). */
    fun show() {
        if (Apps.current.value == MayhemApp.SETTINGS) Apps.back()
        open = true
    }
}

/**
 * Everything the connected radio can be told besides frequency, in one place apart from Settings. Each radio lists
 * what it really has ([Radio.Caps]), and only those controls are drawn: a HackRF gets LNA, VGA, the amp, antenna power
 * and the baseband filter; an RTL-SDR gets its tuner gain, the tuner's and the RTL's AGCs, the bias tee, crystal
 * correction and, on an R820T, direct sampling. Every control applies to the radio at once.
 */
@Composable
fun RadioPanel() {
    val d = rememberDims()
    // RADIO is red all through (title, headings, switches, sliders, pickers), so it never reads as the general Settings
    val red = Palette.danger
    val radio by Radio.kind.collectAsState()
    val agc by SdrEngine.agc.collectAsState()
    val lna by SdrEngine.radioLna.collectAsState()
    val vga by SdrEngine.radioVga.collectAsState()
    val amp by SdrEngine.radioAmp.collectAsState()
    val bias by SdrEngine.biasTee.collectAsState()
    val tunerAgc by SdrEngine.tunerAgc.collectAsState()
    val rtlAgc by SdrEngine.rtlAgc.collectAsState()
    val ppm by SdrEngine.ppm.collectAsState()
    val ds by SdrEngine.directSampling.collectAsState()
    val bb by SdrEngine.bbFilterHz.collectAsState()
    val rate by SdrEngine.rateHz.collectAsState()
    // the driver's status line changes once bring-up has named the board or tuner, which is when the caps are known
    @Suppress("UNUSED_VARIABLE") val status = RadioStatus.text
    val over = Apps.playing()
    val caps = Radio.caps
    val rtl = radio == Radio.Kind.RTLSDR
    val pluto = radio == Radio.Kind.PLUTO
    var askBias by remember { mutableStateOf(false) }
    if (askBias) BiasTeeDialog(red, caps?.biasVolts ?: 4.5, if (rtl) "RTL-SDR" else "HackRF",
        onConfirm = { NavBar.acceptBias(); SdrEngine.setBiasTee(true); askBias = false }, onCancel = { askBias = false })
    // Bias tee pushes DC out the antenna port, so it is off by default and the first enable asks first.
    fun toggleBias(on: Boolean) { if (!on) SdrEngine.setBiasTee(false) else if (NavBar.biasOk) SdrEngine.setBiasTee(true) else askBias = true }

    // an opaque sheet over the app: nothing under it takes a touch while it is open
    // a red edge and a faint red wash on the sheet; the heading strip a shade stronger
    CompositionLocalProvider(LocalRadioRed provides true) {
    Column(Modifier.fillMaxSize().background(lerp(Palette.paper, red, 0.07f)).border(1.dp, red)
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        Row(Modifier.fillMaxWidth().background(lerp(Palette.surface, red, 0.14f)).padding(horizontal = d.dp(8f), vertical = d.dp(8f)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(10f))) {
            Text("RADIO", color = red, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(14f), letterSpacing = 3.sp)
            Text(if (over != null) "· ${over.title.uppercase()}" else "", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(11f), letterSpacing = 2.sp,
                modifier = Modifier.weight(1f))
            SmallButton("DONE", red) { RadioUi.open = false }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(lerp(Palette.line, red, 0.45f)))
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(top = d.dp(10f), bottom = d.dp(16f))) {
                if (caps == null) PanelCard("NO RADIO", "Plug in a HackRF, a PortaPack in HackRF mode, a PlutoSDR or an RTL-SDR, or connect to an RTL-SDR on your network below.", false)
                else {
                    val sub = if (rtl && Radio.network) "rtl_tcp · ${RtlTcp.where()} · tuner ${RtlTcp.tuner.ifEmpty { "?" }}${if (RtlTcp.gainSteps > 0) " · ${RtlTcp.gainSteps} gain steps" else ""}"
                              else if (rtl) "${RtlSdr.label} · tuner ${RtlSdr.tuner.ifEmpty { "?" }}"
                              else if (pluto) com.rocketgod.mayhem.usb.PlutoSdr.let { p -> p.hwModel.ifEmpty { p.label } + (if (p.firmware.isNotEmpty()) " · fw ${p.firmware}" else "") +
                                  " · ${mhzText(p.limits.minHz.toInt())} to %.1f GHz".format(p.limits.maxHz / 1e9) }
                              else HackRfOne.boardLabel.ifEmpty { "HackRF" } + if (HackRfOne.firmware.isNotEmpty()) " · fw ${HackRfOne.firmware}" else ""
                    PanelCard(if (rtl) "RTL-SDR" else if (pluto) "PLUTO" else "HACKRF", sub, !(rtl && Radio.network) || RtlTcp.phase.collectAsState().value == RtlTcp.Phase.STREAMING)

                    val gain = buildList {
                        add(SRow("agc") { SwitchRow("AGC", agc, "The app keeps the level right by stepping the gain${if (caps.stagedGain) " (VGA first, then LNA)" else ""}. Moving a gain by hand turns it off.") { SdrEngine.setAgc(it) } })
                        if (caps.stagedGain) {
                            add(SRow("lna") { SliderRow("LNA", lna, 0, SdrEngine.LNA_MAX, SdrEngine.LNA_STEP, "dB · 0–40 in 8s", auto = agc) { SdrEngine.setRadioLna(it) } })
                            add(SRow("vga") { SliderRow("VGA", vga, 0, SdrEngine.VGA_MAX, SdrEngine.VGA_STEP, "dB · 0–62 in 2s", auto = agc) { SdrEngine.setRadioVga(it) } })
                        }
                        if (caps.tunerGain) add(SRow("tuner gain") {
                            SliderRow("Tuner gain", minOf(48, vga), 0, 48, SdrEngine.VGA_STEP, "dB · 0–${RtlSdr.MAX_GAIN_DB}", auto = agc || tunerAgc,
                                autoText = if (tunerAgc) "TUNER AGC" else "AUTO") { SdrEngine.setRadioVga(it) }
                        })
                        if (caps.oneGain) {
                            // one gain across the chip's range, which depends on the band (read again at each retune)
                            val p = com.rocketgod.mayhem.usb.PlutoSdr
                            val (glo, ghi) = p.gainRangeDb
                            add(SRow("gain rf hardwaregain") {
                                SliderRow("Gain", p.clampGain(lna + vga), 0, ghi, 1, "dB · ${maxOf(0, glo)}–$ghi at this frequency", auto = agc || tunerAgc,
                                    autoText = if (tunerAgc) "PLUTO AGC" else "AUTO") { SdrEngine.setOneGain(it) }
                            })
                            if (caps.hwAgc) add(SRow("pluto agc hardware") { SwitchRow("Pluto AGC", tunerAgc, "The AD936x's own slow-attack automatic gain, in place of the app's") { SdrEngine.setTunerAgc(it) } })
                        }
                        if (caps.amp) add(SRow("amp") { SwitchRow("Amp", amp, "The +14 dB front-end amplifier. Strong local signals can overload it.") { if (it != amp) SdrEngine.toggleRadioAmp() } })
                        if (caps.tunerAgc) add(SRow("tuner agc") { SwitchRow("Tuner AGC", tunerAgc, "The R82xx tuner's own automatic gain, in place of the app's") { SdrEngine.setTunerAgc(it) } })
                        if (caps.rtlAgc) add(SRow("rtl agc") { SwitchRow("RTL AGC", rtlAgc, "The RTL2832U's digital AGC, which evens out the level after the converter") { SdrEngine.setRtlAgc(it) } })
                    }
                    val front = buildList {
                        if (caps.biasT) add(SRow("bias") { SwitchRow(if (rtl) "Bias tee" else "Antenna power", bias, "${caps.biasVolts} V DC out the antenna port, for an inline LNA. Off at every connect.") { toggleBias(it) } })
                        if (caps.bbFilters.isNotEmpty()) add(SRow("bb") {
                            PickRow("Baseband filter", if (bb > 0) "Set by hand" else "AUTO follows the sample rate: ${mhzText(HackRfOne.bbFilterRoundDownLt(rate))} now",
                                listOf(0 to "AUTO") + caps.bbFilters.map { it to mhzText(it) }, bb, red) { SdrEngine.setBbFilter(it) }
                        })
                    }
                    val rates = (Radio.RATE_CHOICES.filter { Radio.canSample(Radio.limits, it) } + rate).distinct().sortedDescending()
                    val samp = buildList {
                        add(SRow("rate") { PickRow("Sample rate", "Each app opens at its own rate. A change here lasts until you open another app.", rates.map { it to mspsText(it) }, rate, red) { SdrEngine.setRate(it) } })
                        if (caps.ppm) {
                            add(SRow("ppm offset crystal frequency correction") { PpmRow(ppm, red) })
                            add(SRow("ppm measure calibrate") { PpmMeasureRow(red) })
                        }
                        if (caps.directSampling) add(SRow("ds") { SwitchRow("Direct sampling", ds, "HF below 24 MHz read straight off the ADC (Q branch). Off, the dongle stops at 24 MHz.") { SdrEngine.setDirectSampling(it) } })
                    }
                    PanelSection("GAIN", gain)
                    PanelSection("FRONT END", front)
                    PanelSection("SAMPLING", samp)
                    if (rtl) Text("No offset tuning: R82xx tuners have no offset mode (librtlsdr refuses it for them too).", color = Palette.muted, fontFamily = Mono,
                        fontSize = d.sp(10f), lineHeight = d.sp(15f), modifier = Modifier.padding(start = d.dp(4f), end = d.dp(4f), top = d.dp(12f)))
                }
                RadiosSection(red)
                NetworkSection(red)
            }
        }
    }
    }
}

/**
 * RADIOS: every radio on the USB port this app drives, the one running marked IN USE with DISCONNECT (which keeps it
 * off until CONNECT or USE), the others with USE (the running one stops, then that one opens with no chooser), and ADD
 * A RADIO, which asks Android for permission to open one not yet allowed. The last one used opens on its own next time.
 */
@Composable
private fun RadiosSection(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val tick by com.rocketgod.mayhem.usb.RadioChoice.version.collectAsState()
    val kind by Radio.kind.collectAsState()
    val choice = com.rocketgod.mayhem.usb.RadioChoice
    val devs = remember(tick, kind) { choice.attached(ctx) }
    val running = choice.running
    Text("RADIOS", color = rowAccent(), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 3.sp,
        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(16f), bottom = d.dp(6f)))
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.surface).border(1.dp, lerp(Palette.line, accent, 0.22f), shape).padding(d.dp(12f)),
        verticalArrangement = Arrangement.spacedBy(d.dp(10f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
            Text(if (devs.isEmpty()) "No radio on the USB port. Plug in a HackRF, a PortaPack or an RTL-SDR."
                else "On the USB port · USE switches to it", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f), modifier = Modifier.weight(1f))
            SmallButton("ADD A RADIO", accent) { choice.onAdd?.invoke(null) }
        }
        for (dev in devs) {
            val on = running == dev.deviceName && kind != Radio.Kind.NONE
            val allowed = runCatching { com.rocketgod.mayhem.usb.HackRfUsb.hasPermission(ctx, dev) }.getOrDefault(false)
            val serial = if (allowed) runCatching { dev.serialNumber }.getOrNull() else null
            val sub = (if (serial.isNullOrEmpty()) (if (allowed) "no serial number" else "not allowed yet: USE asks") else "serial …${serial.takeLast(8)}") + if (on) " · running" else ""
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Box(Modifier.size(8.dp).background(if (on) Palette.ok else Palette.muted, CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(choice.name(dev), color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f))
                    Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f))
                }
                if (on) {
                    Text("IN USE", color = Palette.ok, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 1.sp)
                    SmallButton("DISCONNECT", accent) { choice.onDisconnect?.invoke(); choice.changed() }
                } else SmallButton("USE", accent) { choice.onUse?.invoke(dev); choice.changed() }
            }
        }
        if (kind == Radio.Kind.NONE && devs.isNotEmpty() && choice.userOff)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Text("Disconnected: the radio stays off until CONNECT or USE.", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f),
                    lineHeight = d.sp(14f), modifier = Modifier.weight(1f))
                SmallButton("CONNECT", accent) { choice.onConnect?.invoke(); choice.changed() }
            }
    }
}

/**
 * NETWORK: an RTL-SDR on another computer behind rtl_tcp, as the radio. Host and port are remembered, and so is
 * whether it is on: while it is, a radio plugged into USB is left alone, and Disconnect hands the radio back to USB.
 */
@Composable
private fun NetworkSection(accent: Color) {
    val d = rememberDims()
    val phase by RtlTcp.phase.collectAsState()
    val status by RtlTcp.status.collectAsState()
    val savedHost by RtlTcp.host.collectAsState()
    val savedPort by RtlTcp.port.collectAsState()
    // typed text lives here; it is saved as you type, but must not be rebuilt from the saved value on every keystroke
    // (that moved the cursor to the start, so a delete did nothing and new digits went in front)
    var host by remember { mutableStateOf(savedHost) }
    var port by remember { mutableStateOf(savedPort.toString()) }
    val on = phase != RtlTcp.Phase.OFF
    var howTo by remember { mutableStateOf(false) }
    if (howTo) RtlTcpHowToDialog(accent) { howTo = false }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val askLocal = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) RtlTcp.connect() else RtlTcp.localNetworkRefused()
    }
    val portOk = port.toIntOrNull()?.let { it in 1..65535 } == true
    val rows = buildList {
        add(SRow("network rtl_tcp host server ip") {
            Column(Modifier.fillMaxWidth().padding(horizontal = d.dp(14f), vertical = d.dp(8f)), verticalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                Text("rtl_tcp server", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f))
                Text("An RTL-SDR on another computer, shared with rtl_tcp. While connected, a radio on USB is left alone.",
                    color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
                    NetField(host, "Host or IP address", Modifier.weight(1f), androidx.compose.ui.text.input.KeyboardType.Uri, accent, enabled = !on) { v ->
                        host = v.filter { !it.isWhitespace() }.take(253); RtlTcp.remember(host, port.toIntOrNull() ?: savedPort)
                    }
                    NetField(port, "Port", Modifier.width(d.dp(72f)), androidx.compose.ui.text.input.KeyboardType.Number, accent, enabled = !on) { v ->
                        port = v.filter { it.isDigit() }.take(5); port.toIntOrNull()?.let { if (it in 1..65535) RtlTcp.remember(host, it) }
                    }
                    if (on) SmallButton("DISCONNECT", accent) { RtlTcp.disconnect() }
                    else SmallButton("CONNECT", if (host.isNotBlank() && portOk) accent else Palette.line) {
                        if (host.isNotBlank() && portOk) {
                            if (RtlTcp.needsLocalNetwork(ctx)) { RtlTcp.remember(host, port.toInt()); askLocal.launch(RtlTcp.LOCAL_NETWORK) }
                            else RtlTcp.connect(host, port.toInt())
                        }
                    }
                }
                if (status.isNotEmpty()) Text(status, color = when (phase) { RtlTcp.Phase.STREAMING -> Palette.ok; RtlTcp.Phase.RETRYING -> Palette.danger; else -> Palette.muted },
                    fontFamily = Mono, fontSize = d.sp(10.5f))
            }
        })
    }
    PanelSection("NETWORK", rows)
    Text("How to set up a server", color = accent, fontFamily = Mono, fontSize = d.sp(11f),
        textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(10f)).clip(RoundedCornerShape(4.dp)).clickable { howTo = true }
            .padding(horizontal = d.dp(4f), vertical = d.dp(6f)))
}

/** How to share an RTL-SDR with rtl_tcp, in four steps. */
@Composable
private fun RtlTcpHowToDialog(accent: Color, onDone: () -> Unit) {
    val cmd = "rtl_tcp -a 0.0.0.0"
    val step2 = androidx.compose.ui.text.buildAnnotatedString {
        append("2. Run ")
        pushStyle(androidx.compose.ui.text.SpanStyle(fontFamily = Mono, fontWeight = FontWeight.Bold, background = Palette.line))
        append(cmd)
        pop()
        append(" to share it on your network. It listens on port 1234.")
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        containerColor = Palette.surface,
        titleContentColor = accent,
        textContentColor = Palette.ink,
        title = { Text("Set up an rtl_tcp server", fontFamily = Mono, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. On the computer with the RTL-SDR, install the RTL-SDR tools (rtl-sdr, or the RTL-SDR Blog drivers for a Blog V4).", fontFamily = Mono, fontSize = 13.sp)
                Text(step2, fontFamily = Mono, fontSize = 13.sp)
                Text("3. Let rtl_tcp through that computer's firewall.", fontFamily = Mono, fontSize = 13.sp)
                Text("4. Enter that computer's IP address here and tap CONNECT.", fontFamily = Mono, fontSize = 13.sp)
                Text("2.4 Msps needs about 40 Mbit/s, so use a wired link or strong Wi-Fi.", fontFamily = Mono, fontSize = 12.sp, color = Palette.muted, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDone) { Text("DONE", color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold) } },
    )
}

@Composable
private fun NetField(value: String, hint: String, modifier: Modifier, kb: androidx.compose.ui.text.input.KeyboardType, accent: Color, enabled: Boolean, onChange: (String) -> Unit) {
    val d = rememberDims()
    Box(modifier.clip(RoundedCornerShape(6.dp)).border(1.dp, Palette.line, RoundedCornerShape(6.dp)).alpha(if (enabled) 1f else 0.6f)
        .padding(horizontal = d.dp(10f), vertical = d.dp(8f)), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Text(hint, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f))
        BasicTextField(value, onChange, enabled = enabled, singleLine = true, cursorBrush = SolidColor(accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = kb, autoCorrectEnabled = false),
            textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f)), modifier = Modifier.fillMaxWidth())
    }
}

private fun mhzText(hz: Int) = "%.3f".format(java.util.Locale.US, hz / 1e6).trimEnd('0').trimEnd('.') + " MHz"
private fun mspsText(hz: Int) = "%.3f".format(java.util.Locale.US, hz / 1e6).trimEnd('0').trimEnd('.') + " Msps"

@Composable
private fun PanelCard(title: String, sub: String, on: Boolean) {
    val d = rememberDims()
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().clip(shape).background(lerp(Palette.surface, Palette.danger, 0.05f)).border(1.dp, lerp(Palette.line, Palette.danger, 0.22f), shape).padding(d.dp(12f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(8f))) {
        Box(Modifier.size(8.dp).background(if (on) Palette.ok else Palette.danger, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(title, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), letterSpacing = 1.sp)
            Text(sub, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f))
        }
    }
}

@Composable
private fun PanelSection(title: String, rows: List<SRow>) {
    if (rows.isEmpty()) return
    val d = rememberDims()
    Text(title, color = rowAccent(), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f), letterSpacing = 3.sp,
        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(16f), bottom = d.dp(6f)))
    Group(rows)
}

/** A choice from a list: the current one on the right, the rest in a menu under it. */
@Composable
private fun PickRow(label: String, desc: String?, options: List<Pair<Int, String>>, selected: Int, accent: Color, onPick: (Int) -> Unit) {
    val d = rememberDims()
    var open by remember { mutableStateOf(false) }
    SRowLayout(label, desc) {
        Box {
            Text((options.firstOrNull { it.first == selected }?.second ?: "") + "  ▾", color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold,
                fontSize = d.sp(11f), 
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).clickable { open = true }
                    .padding(horizontal = d.dp(12f), vertical = d.dp(7f)))
            androidx.compose.material3.DropdownMenu(open, onDismissRequest = { open = false }, modifier = Modifier.background(Palette.surface)) {
                for ((v, l) in options) androidx.compose.material3.DropdownMenuItem(
                    text = { Text(l, color = if (v == selected) accent else Palette.ink, fontFamily = Mono, fontWeight = if (v == selected) FontWeight.Bold else FontWeight.Medium, fontSize = d.sp(12f)) },
                    onClick = { open = false; if (v != selected) onPick(v) })
            }
        }
    }
}

/** The radio's crystal correction: − and + a part per million at a time, typed, or RESET to 0. */
@Composable
private fun PpmRow(ppm: Int, accent: Color) {
    val d = rememberDims()
    var txt by remember(ppm) { mutableStateOf(ppm.toString()) }
    SRowLayout("Frequency correction", "This radio's crystal error in parts per million, saved for this radio. Most radios need 0 to 5.") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            SmallButton("−", accent) { SdrEngine.setPpm(ppm - 1) }
            BasicTextField(txt, { v ->
                    val f = v.filterIndexed { i, c -> c.isDigit() || (i == 0 && c == '-') }.take(4)
                    txt = f
                    f.toIntOrNull()?.let { SdrEngine.setPpm(it) }
                }, singleLine = true, cursorBrush = SolidColor(accent),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f), textAlign = TextAlign.Center),
                modifier = Modifier.width(d.dp(56f)).clip(RoundedCornerShape(6.dp)).border(1.dp, Palette.line, RoundedCornerShape(6.dp)).padding(vertical = d.dp(7f)))
            SmallButton("+", accent) { SdrEngine.setPpm(ppm + 1) }
            SmallButton("RESET", accent) { SdrEngine.setPpm(0); PpmUi.note = "Correction set back to 0." }
        }
    }
}

/** The last MEASURE: what was typed and what came of it, kept while the panel redraws. */
private object PpmUi {
    var known by mutableStateOf("")
    var note by mutableStateOf("")
    var busy by mutableStateOf(false)
}

/** MEASURE: the exact frequency of a steady carrier, and the correction read off it. */
@Composable
private fun PpmMeasureRow(accent: Color) {
    val d = rememberDims()
    SRowLayout("Measure correction", PpmUi.note.ifEmpty { "Type the exact frequency of a steady carrier you can hear and press MEASURE. Takes about 3 seconds." }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Box(Modifier.width(d.dp(104f)).clip(RoundedCornerShape(6.dp)).border(1.dp, Palette.line, RoundedCornerShape(6.dp)).padding(horizontal = d.dp(8f), vertical = d.dp(7f)),
                contentAlignment = Alignment.CenterStart) {
                if (PpmUi.known.isEmpty()) Text("MHz", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(13f))
                BasicTextField(PpmUi.known, { v -> PpmUi.known = v.filter { it.isDigit() || it == '.' || it == ',' }.take(14) }, singleLine = true, cursorBrush = SolidColor(accent),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                    textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f)), modifier = Modifier.fillMaxWidth())
            }
            Box(Modifier.alpha(if (PpmUi.busy) 0.5f else 1f)) {
                SmallButton("MEASURE", accent) {
                    if (PpmUi.busy) return@SmallButton
                    PpmUi.busy = true; PpmUi.note = "Measuring…"
                    val hz = PpmUi.known.trim().replaceFirst(',', '.').ifEmpty { "0" }.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { Math.round(it * 1e6) }
                    // off the UI thread, and finished even if the panel closes meanwhile
                    Thread({
                        val t = SdrEngine.measurePpm(hz)
                        android.os.Handler(android.os.Looper.getMainLooper()).post { PpmUi.note = t; PpmUi.busy = false }
                    }, "ppm-measure").start()
                }
            }
        }
    }
}

// ---------------------------------------------------------------- building blocks

@Composable
private fun SearchField(value: String, accent: Color, onChange: (String) -> Unit) {
    val d = rememberDims()
    Box(Modifier.fillMaxWidth().height(d.dp(if (Palette.glass) 48f else 42f))
        .then(if (Palette.glass) Modifier.well(RoundedCornerShape(Glass.rCtl)) else Modifier.clip(RoundedCornerShape(8.dp)).background(Palette.surface).border(1.dp, Palette.line, RoundedCornerShape(8.dp)))
        .padding(horizontal = d.dp(14f)), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) Text("Search settings and apps", color = Glass.muted, fontFamily = Mono, fontSize = d.sp(13f))
        BasicTextField(value, onChange, singleLine = true, cursorBrush = SolidColor(accent),
            textStyle = TextStyle(color = Palette.ink, fontFamily = Mono, fontSize = d.sp(13f)), modifier = Modifier.fillMaxWidth())
    }
}

/** Which Settings groups are open: the ones tapped open this visit, or every one with a hit while searching. */
private class Folds(val opened: MutableList<String>, val searching: Boolean) {
    fun isOpen(key: String) = searching || key in opened
    fun flip(key: String) { if (key in opened) opened.remove(key) else opened.add(key) }
}

/** True inside the RADIO panel, which is red all through so it never reads as the general Settings. */
private val LocalRadioRed = staticCompositionLocalOf { false }
/** Settings at desktop widths: a group's rows sit two to a line. */
private val LocalSettingsPairs = staticCompositionLocalOf { false }

/** The accent a row's switch, slider or choice takes: the theme's, or red in the RADIO panel. */
@Composable
private fun rowAccent(): Color = if (LocalRadioRed.current) Palette.danger else Palette.accent

/** A section title with its rows; nothing at all when a search leaves it empty. */
@Composable
private fun Section(key: String, title: String, sub: String?, tops: HashMap<String, Int>, folds: Folds, rows: List<SRow>) {
    if (rows.isEmpty()) return
    SectionHead(key, title, sub, tops, folds) { Group(rows) }
}

/**
 * One group as an accordion card: the heading row always shown, the body sliding open and shut beneath it. A [link]
 * group has no body: it stays folded and its heading opens what it names (RADIO opens the RADIO panel).
 */
@Composable
private fun SectionHead(key: String, title: String, sub: String?, tops: HashMap<String, Int>, folds: Folds, link: (() -> Unit)? = null,
                        content: @Composable ColumnScope.() -> Unit) {
    val d = rememberDims()
    val open = link == null && folds.isOpen(key)
    val shape = RoundedCornerShape(14.dp)
    val edge by animateColorAsState(if (open) lerp(Palette.line, Palette.accent, 0.45f) else Palette.line, label = "setEdge")
    val turn by animateFloatAsState(if (open) 0f else -90f, label = "setChevron")
    val glass = Palette.glass
    Column(Modifier.fillMaxWidth().onGloballyPositioned { tops[key] = it.positionInParent().y.roundToInt() }.padding(top = d.dp(if (glass) 10f else 8f))) {
        // Layered Glass: each group a raised card, the open one edged in the accent, its title a "Radio" style heading
        Column(Modifier.fillMaxWidth().then(if (glass) Modifier.raised(RoundedCornerShape(Glass.rCard), edge = if (open) lerp(Glass.line, Palette.accent, 0.5f) else null)
            else Modifier.clip(shape).background(Palette.surface).border(1.dp, edge, shape))) {
            Row(Modifier.fillMaxWidth().clickable { if (link != null) link() else folds.flip(key) }.padding(horizontal = d.dp(if (glass) 18f else 16f), vertical = d.dp(14f)),
                verticalAlignment = Alignment.CenterVertically) {
                if (glass) Column(Modifier.weight(1f)) {
                    // "Radio" style heading, its note on the line under it (wrapped, never cut)
                    Text(title.lowercase().replaceFirstChar { it.uppercase() }, color = Glass.inkHi, fontFamily = Human, fontWeight = FontWeight.Bold, fontSize = d.sp(17f))
                    if (sub != null) Text(sub, color = Glass.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.padding(top = d.dp(2f)))
                } else {
                    Text(title, color = Palette.accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 3.sp)
                    // the note beside a title wraps on a phone rather than being cut off
                    Text(if (sub != null) "  ·  $sub" else "", color = Glass.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
                }
                val tint = if (glass) Glass.inkHi else Palette.accent
                androidx.compose.foundation.Canvas(Modifier.size(d.dp(12f)).graphicsLayer { rotationZ = turn }) {
                    val w = size.width; val h = size.height; val sw = 2.dp.toPx()
                    drawLine(tint, androidx.compose.ui.geometry.Offset(w * 0.15f, h * 0.35f), androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.7f), sw, StrokeCap.Round)
                    drawLine(tint, androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.7f), androidx.compose.ui.geometry.Offset(w * 0.85f, h * 0.35f), sw, StrokeCap.Round)
                }
            }
            AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(Modifier.fillMaxWidth().padding(start = d.dp(10f), end = d.dp(10f), bottom = d.dp(10f))) { content() }
            }
        }
    }
}

@Composable
private fun Group(rows: List<SRow>) {
    val shape = RoundedCornerShape(12.dp)
    val red = LocalRadioRed.current
    // in RADIO the rows take a faint red wash and edge
    val glass = Palette.glass
    val bg = if (red) lerp(Palette.surface, Palette.danger, 0.05f) else if (glass) Color(8, 12, 20).copy(alpha = 0.35f) else Palette.surface
    val line = if (red) lerp(Palette.line, Palette.danger, 0.22f) else if (glass) Color(160, 190, 255).copy(alpha = 0.08f) else Palette.line
    Column(Modifier.fillMaxWidth().clip(shape).background(bg).border(1.dp, line, shape)) {
        if (LocalSettingsPairs.current && !red && rows.size > 1) {
            rows.chunked(2).forEachIndexed { i, pair ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(line))
                Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
                    Box(Modifier.weight(1f)) { pair[0].content() }
                    Box(Modifier.width(1.dp).fillMaxHeight().background(line))
                    Box(Modifier.weight(1f)) { pair.getOrNull(1)?.content?.invoke() }
                }
            }
        } else rows.forEachIndexed { i, r ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(line))
            r.content()
        }
    }
}

@Composable
private fun SRowLayout(label: String, desc: String? = null, dim: Boolean = false, control: @Composable () -> Unit) {
    val d = rememberDims()
    Row(Modifier.fillMaxWidth().heightIn(min = d.dp(52f)).padding(horizontal = d.dp(14f), vertical = d.dp(8f)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(d.dp(12f))) {
        Column(Modifier.weight(1f).alpha(if (dim) 0.5f else 1f)) {
            Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f))
            if (!desc.isNullOrBlank()) Text(desc, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f), modifier = Modifier.padding(top = 2.dp))
        }
        control()
    }
}

/** HAM's fine controls: the filter's exact edges (or width), the passband shift, the CW pitch and the volume. */
private fun hamRows(s: Ham.State): List<SRow> {
    val rows = ArrayList<SRow>()
    if (s.mode == HamMode.USB || s.mode == HamMode.LSB) {
        rows += SRow("filter low edge passband hz") { SliderRow("Filter low edge", s.pbLo.roundToInt(), 0, 5000, 50, "Hz", false) { Ham.setPassband(it.toDouble(), Ham.state.value.pbHi.coerceIn(it + 100.0, 6000.0)) } }
        rows += SRow("filter high edge passband hz") { SliderRow("Filter high edge", s.pbHi.roundToInt(), (s.pbLo.roundToInt() + 100).coerceAtMost(6000), 6000, 50, "Hz", false) { Ham.setPassband(Ham.state.value.pbLo, it.toDouble()) } }
        rows += SRow("passband shift ibs") { SliderRow("Passband shift", s.shift.roundToInt(), -600, 600, 50, "Hz", false) { Ham.setShift(it.toDouble()) } }
    } else {
        val (lo, hi, step) = when (s.mode) {
            HamMode.CW -> Triple(50, 2000, 50); HamMode.AM -> Triple(1500, 12_000, 500); HamMode.NFM -> Triple(2500, 25_000, 500); else -> Triple(25_000, 100_000, 5000)
        }
        rows += SRow("filter width bandwidth hz") { SliderRow("Filter width", s.width.roundToInt().coerceIn(lo, hi), lo, hi, step, "Hz", false) { Ham.setWidth(it.toDouble()) } }
    }
    if (s.mode == HamMode.CW) rows += SRow("cw pitch tone") {
        SegRow("CW pitch", listOf(500, 600, 700, 800).map { "$it" to "$it" }, s.pitch.roundToInt().toString()) { Ham.setPitch(it.toDouble()) }
    }
    rows += SRow("volume loudness") { SliderRow("Volume", (s.volume * 100).roundToInt(), 0, 200, 5, "%", false) { Ham.setVolume(it / 100f) } }
    return rows
}

@Composable
private fun SwitchRow(label: String, on: Boolean, desc: String? = null, tint: Color = rowAccent(), onChange: (Boolean) -> Unit) {
    SRowLayout(label, desc) {
        Switch(on, onChange, colors = SwitchDefaults.colors(
            checkedThumbColor = inkOn(tint), checkedTrackColor = tint, checkedBorderColor = tint,
            uncheckedThumbColor = Palette.ink, uncheckedTrackColor = Palette.line, uncheckedBorderColor = Palette.line))
    }
}

@Composable
private fun ValueRow(label: String, value: String, desc: String? = null) {
    val d = rememberDims()
    SRowLayout(label, desc) { if (value.isNotEmpty()) Text(value, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(12f)) }
}

@Composable
private fun SegRow(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    SRowLayout(label) { Seg(options, selected, onSelect) }
}

@Composable
private fun Seg(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(6.dp)
    val tint = rowAccent()
    Row(Modifier.clip(shape).border(1.dp, Palette.line, shape)) {
        for ((v, l) in options) {
            val on = v == selected
            Box(Modifier.background(if (on) tint else Color.Transparent).clickable { onSelect(v) }
                .padding(horizontal = d.dp(11f), vertical = d.dp(7f)), contentAlignment = Alignment.Center) {
                Text(l, color = if (on) inkOn(tint) else Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f))
            }
        }
    }
}

/** A level: its value on the right, the slider under it. Under AGC it reads AUTO; moving it takes the gain back by hand. */
@Composable
private fun SliderRow(label: String, value: Int, min: Int, max: Int, step: Int, unit: String, auto: Boolean, autoText: String = "AUTO", onChange: (Int) -> Unit) {
    val d = rememberDims()
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = dragging?.roundToInt() ?: value
    val tint = rowAccent()
    Column(Modifier.fillMaxWidth().padding(horizontal = d.dp(14f), vertical = d.dp(8f))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f), modifier = Modifier.weight(1f).alpha(if (auto) 0.5f else 1f))
            Text(if (auto && dragging == null) autoText else "$shown $unit", color = if (auto && dragging == null) Palette.accent2 else Palette.ink, fontFamily = Mono, fontSize = d.sp(12f))
        }
        Slider(
            value = (dragging ?: value.toFloat()).coerceIn(min.toFloat(), max.toFloat()),
            onValueChange = { dragging = ((it / step).roundToInt() * step).toFloat() },
            onValueChangeFinished = { dragging?.let { onChange(it.roundToInt()) }; dragging = null },
            valueRange = min.toFloat()..max.toFloat(),
            steps = ((max - min) / step - 1).coerceAtLeast(0),
            colors = SliderDefaults.colors(thumbColor = tint, activeTrackColor = if (auto) Palette.muted else tint,
                inactiveTrackColor = Palette.line, activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
            modifier = Modifier.alpha(if (auto) 0.6f else 1f)
        )
    }
}

@Composable
private fun SmallButton(label: String, accent: Color, onClick: () -> Unit) {
    val d = rememberDims()
    Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f),
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(6.dp)).clickable { onClick() }
            .padding(horizontal = d.dp(12f), vertical = d.dp(7f)))
}

// ---------------------------------------------------------------- the bar: tick to include, drag ≡ to order

@Composable
private fun BarChecklist(accent: Color, scroll: ScrollState, edges: FloatArray) {
    val d = rememberDims()
    val order by NavBar.order.collectAsState()
    val checked by NavBar.checked.collectAsState()
    val orderNow by rememberUpdatedState(order)
    val rowH = d.dp(56f)
    val slotPx = with(LocalDensity.current) { rowH.toPx() }
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragBy by remember { mutableFloatStateOf(0f) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    val target = if (dragIndex < 0) -1 else (dragIndex + (dragBy / slotPx).roundToInt()).coerceIn(0, order.lastIndex)
    // while a row is held near the top or bottom of the screen, the page scrolls under it and the row stays put
    LaunchedEffect(dragIndex) {
        if (dragIndex < 0) return@LaunchedEffect
        while (true) {
            withFrameNanos { }
            val step = when {
                fingerY < edges[0] + slotPx -> -12f
                fingerY > edges[1] - slotPx -> 12f
                else -> 0f
            }
            if (step != 0f) dragBy += scroll.dispatchRawDelta(step)
        }
    }
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape)) {
        order.forEachIndexed { i, app -> key(app) {
            val on = app in checked
            val dragging = i == dragIndex
            val room = when {
                dragIndex < 0 || dragging -> 0f
                dragIndex < target && i > dragIndex && i <= target -> -slotPx
                dragIndex > target && i < dragIndex && i >= target -> slotPx
                else -> 0f
            }
            val shiftY by animateFloatAsState(room, label = "barRoom")
            val tint = tintFor(app)
            var handleTop by remember { mutableFloatStateOf(0f) }
            Row(
                Modifier.fillMaxWidth().height(rowH).zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer { translationY = if (dragging) dragBy else shiftY; shadowElevation = if (dragging) 16f else 0f }
                    .background(if (dragging) Palette.panel else Palette.surface),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(rowH).clickable { NavBar.toggle(app) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(d.dp(22f)).clip(RoundedCornerShape(6.dp)).background(if (on) tint else Color.Transparent)
                        .border(2.dp, if (on) tint else Palette.muted, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                        if (on) Text("✓", color = inkOn(tint), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
                    }
                }
                Column(Modifier.weight(1f).clickable { NavBar.toggle(app) }) {
                    Text(app.title.uppercase(), color = if (on) tint else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(13f))
                    Text(app.blurb, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f))
                }
                Box(
                    Modifier.size(rowH).onGloballyPositioned { if (dragIndex < 0) handleTop = it.positionInWindow().y }
                        .pointerInput(app) {
                            var startY = 0f
                            detectDragGestures(
                                onDragStart = { off -> dragIndex = orderNow.indexOf(app); dragBy = 0f; startY = handleTop + off.y; fingerY = startY },
                                onDragEnd = {
                                    val from = dragIndex; val to = (from + (dragBy / slotPx).roundToInt()).coerceIn(0, orderNow.lastIndex)
                                    dragIndex = -1; dragBy = 0f
                                    if (from >= 0 && to != from) NavBar.move(from, to)
                                },
                                onDragCancel = { dragIndex = -1; dragBy = 0f },
                                onDrag = { change, amount -> change.consume(); dragBy += amount.y; fingerY += amount.y }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) { Text("≡", color = Palette.muted, fontSize = d.sp(22f)) }
            }
            if (i < order.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.line))
        } }
    }
}

// ---------------------------------------------------------------- look, station, about

@Composable
private fun LookGroup(ctx: android.content.Context) {
    val d = rememberDims()
    val cols = if (d.wide) 4 else 2
    Column(Modifier.fillMaxWidth()) {
        for (rowSkins in Skin.entries.chunked(cols)) {
            Row(Modifier.fillMaxWidth().padding(bottom = d.gap), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
                for (skin in rowSkins) SkinCard(skin, skin == Skins.current, Modifier.weight(1f)) { Skins.set(ctx, skin) }
                repeat(cols - rowSkins.size) { Box(Modifier.weight(1f)) }
            }
        }
        Text("WATERFALL", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp, modifier = Modifier.padding(start = d.dp(4f), top = d.dp(6f), bottom = d.dp(4f)))
        Group(WfPalette.entries.map { p ->
            SRow(p.title) {
                val on = Waterfalls.palette == p
                val lut = remember(p, Palette.paper, Palette.accent, Palette.accent2) { Waterfalls.lut(p, Palette.paper, Palette.accent, Palette.accent2) }
                Row(Modifier.fillMaxWidth().clickable { Waterfalls.set(ctx, p) }.heightIn(min = d.dp(48f)).padding(horizontal = d.dp(14f)),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(p.title, color = if (on) Palette.accent else Palette.ink, fontFamily = Mono, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, fontSize = d.sp(12f), modifier = Modifier.weight(1f))
                    androidx.compose.foundation.Canvas(Modifier.size(width = d.dp(110f), height = d.dp(14f)).clip(RoundedCornerShape(3.dp))) {
                        val n = 64
                        for (i in 0 until n) drawRect(Color(lut[i * 255 / (n - 1)]), androidx.compose.ui.geometry.Offset(size.width * i / n, 0f), androidx.compose.ui.geometry.Size(size.width / n + 1f, size.height))
                    }
                    Spacer(Modifier.width(d.dp(10f)))
                    Text(if (on) "●" else "○", color = if (on) Palette.accent else Palette.muted, fontFamily = Mono, fontSize = d.sp(12f))
                }
            }
        })
        Spacer(Modifier.height(d.gap))
        // every screen reads the choice as it draws, so the app redraws at once in the new units
        Group(listOf(SRow(UNITS_KEYS) {
            SRowLayout("Units", "Temperature, wind, rain, pressure, tire pressure and distances on land. Flights keep feet and knots, Ships keep knots.") {
                Seg(listOf(UnitSystem.METRIC.name to "METRIC", UnitSystem.IMPERIAL.name to "IMPERIAL"), Units.current.name) { v ->
                    UnitSystem.entries.firstOrNull { it.name == v }?.let { Units.setUnits(it) }
                }
            }
        }))
    }
}

private const val UNITS_KEYS = "units metric imperial celsius fahrenheit km miles mph psi kpa hpa inhg"

@Composable
private fun StationGroup(accent: Color) {
    val d = rememberDims()
    val st = com.rocketgod.mayhem.core.Station.info.collectAsState().value
    val gpsGrid = com.rocketgod.mayhem.core.Geo.fix.collectAsState().value?.let { com.rocketgod.mayhem.core.ham.latLonToGrid(it.first, it.second) }
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape).padding(d.dp(10f))) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
            LogField(st.call, "callsign", accent, Modifier.weight(1f), caps = true) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(call = v.uppercase().trim()) } }
            LogField(st.license, "license class", accent, Modifier.weight(1f)) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(license = v) } }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
            LogField(st.name, "name", accent, Modifier.weight(1f)) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(name = v) } }
            LogField(st.grid, gpsGrid?.let { "grid · $it from GPS" } ?: "grid square, e.g. DM04og", accent, Modifier.weight(1f), caps = true) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(grid = v.trim()) } }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
            LogField(st.dmrId, "DMR ID (radioid.net)", accent, Modifier.weight(1f)) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(dmrId = v.filter { c -> c.isDigit() }) } }
            LogField(st.aprsSsid, "APRS SSID (9 = mobile)", accent, Modifier.weight(1f)) { v -> com.rocketgod.mayhem.core.Station.update { it.copy(aprsSsid = v.filter { c -> c.isDigit() }.take(2)) } }
        }
        Text("Goes into the ADIF log (STATION_CALLSIGN, MY_GRIDSQUARE) and the logbook's distance and bearing. Nothing is sent anywhere else.",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.padding(top = d.dp(6f)))
    }
}

@Composable
private fun EvilCrowFlashGroup(accent: Color) {
    val d = rememberDims()
    val ctx = LocalContext.current
    val run by CrowFlash.state.collectAsState()
    var fw by remember { mutableStateOf(CrowFlash.Firmware.CROWLINK) }
    val shape = RoundedCornerShape(12.dp)

    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val app = ctx.applicationContext
            val name = runCatching {
                app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "backup.bin")
            kotlin.concurrent.thread(isDaemon = true) {
                val bytes = runCatching { app.contentResolver.openInputStream(uri)?.use { s -> s.readBytes() } }.getOrNull()
                CrowFlash.flashBytes(app, bytes ?: ByteArray(0), name)
            }
        }
    }

    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.surface).border(1.dp, Palette.line, shape).padding(d.dp(12f))) {
        Seg(CrowFlash.Firmware.entries.map { it.name to it.label.uppercase() }, fw.name) { v ->
            CrowFlash.Firmware.entries.firstOrNull { it.name == v }?.let { fw = it }
        }
        Text(fw.blurb, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10.5f), modifier = Modifier.padding(top = d.dp(8f)))

        Spacer(Modifier.height(d.dp(12f)))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.gap)) {
            FlashButton(if (fw == CrowFlash.Firmware.STOCK) "FLASH STOCK" else "FLASH CROWLINK", accent, !run.busy, Modifier.weight(1f)) { CrowFlash.flash(ctx, fw) }
            FlashButton("RESTORE FILE", Palette.muted, !run.busy, Modifier.weight(1f)) { runCatching { pick.launch(arrayOf("application/octet-stream", "*/*")) } }
        }

        if (run.busy || run.message.isNotEmpty()) {
            Spacer(Modifier.height(d.dp(12f)))
            if (run.busy) {
                val frac = run.pct
                Box(Modifier.fillMaxWidth().height(d.dp(8f)).clip(RoundedCornerShape(4.dp)).background(Palette.line)) {
                    if (frac != null) Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).fillMaxHeight().background(accent))
                    else Box(Modifier.fillMaxWidth().fillMaxHeight().background(accent.copy(alpha = 0.35f)))
                }
                Spacer(Modifier.height(d.dp(6f)))
            }
            Text(run.message, color = when (run.ok) { true -> Palette.ok; false -> Palette.danger; else -> Palette.ink },
                fontFamily = Mono, fontSize = d.sp(11f))
        }

        Text("Plug the Evil Crow into the USB-OTG port, then press FLASH. Writing takes about a minute; do not unplug the board until it finishes. There is no on-device backup yet, so keep a stock image if you want a way back.",
            color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9.5f), modifier = Modifier.padding(top = d.dp(10f)))
    }
}

@Composable
private fun FlashButton(label: String, accent: Color, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val d = rememberDims()
    val shape = RoundedCornerShape(10.dp)
    Box(modifier.heightIn(min = d.dp(46f)).clip(shape)
        .background(if (enabled) accent.copy(alpha = 0.14f) else Palette.line.copy(alpha = 0.4f))
        .border(1.dp, if (enabled) accent.copy(alpha = 0.6f) else Palette.line, shape)
        .then(if (enabled) Modifier.clickable { onClick() } else Modifier)
        .padding(horizontal = d.dp(12f)), contentAlignment = Alignment.Center) {
        Text(label, color = if (enabled) accent else Palette.muted, fontFamily = Mono, fontWeight = FontWeight.Bold,
            fontSize = d.sp(11.5f), letterSpacing = 1.sp, maxLines = 1)
    }
}

@Composable
private fun AboutGroup(accent: Color) {
    val d = rememberDims()
    Group(listOf(
        SRow("version") { ValueRow("Mayhem Mobile", "v${BuildConfig.VERSION_NAME}", "build ${BuildConfig.GIT_SHA} · ${BuildConfig.VERSION_CODE}") },
        SRow("web app") { LinkRow("Web app", "Same build in Chrome or Edge, over WebUSB", "https://rocketgod-git.github.io/mayhem-mobile") },
        SRow("stats users how many") { LinkRow("Stats", "How many people use Mayhem, on every platform", "https://rocketgod.dev/mayhem-stats/") },
        SRow("source") { LinkRow("Source", "github.com/RocketGod-git/mayhem-mobile", "https://github.com/RocketGod-git/mayhem-mobile") },
        SRow("upstream") { LinkRow("Upstream", "github.com/portapack-mayhem/mayhem-firmware", "https://github.com/portapack-mayhem/mayhem-firmware") },
        SRow("license") { ValueRow("License", "GPL-3.0", "Mayhem-derived") },
        SRow("made by rocketgod") { LinkRow("Made by", "RocketGod · RocketGod.dev", "https://rocketgod.dev") },
        SRow("crew pirates") { LinkRow("Crew", "The Pirates' Plunder · discord.gg/thepirates", "https://discord.gg/thepirates") },
    ))
    // the Agency Atlas's sources (Dispatch agencies, Airband airports), with the credit lines their licenses ask for
    val atlasCredits by com.rocketgod.mayhem.core.atlas.Atlas.credits.collectAsState()
    Text("DATA SOURCES", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp,
        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(12f), bottom = d.dp(6f)))
    Column(Modifier.fillMaxWidth().padding(horizontal = d.dp(14f)), verticalArrangement = Arrangement.spacedBy(d.dp(4f))) {
        for (line in com.rocketgod.mayhem.core.atlas.atlasCredits(atlasCredits)) Text(line, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10.5f))
    }
    Text("CREDITS · who wrote what this app is built from · drag to steer", color = Palette.muted, fontFamily = Mono, fontSize = d.sp(9f), letterSpacing = 2.sp,
        modifier = Modifier.padding(start = d.dp(4f), top = d.dp(12f), bottom = d.dp(6f)))
    CreditsRoll(accent)
}

@Composable
private fun LinkRow(label: String, value: String, url: String) {
    val d = rememberDims()
    val uri = LocalUriHandler.current
    Row(Modifier.fillMaxWidth().clickable { runCatching { uri.openUri(url) } }.heightIn(min = d.dp(52f)).padding(horizontal = d.dp(14f), vertical = d.dp(8f)),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Palette.ink, fontFamily = Mono, fontWeight = FontWeight.Medium, fontSize = d.sp(13f))
            Text(value, color = Palette.accent, fontFamily = Mono, fontSize = d.sp(10f))
        }
        Text("↗", color = Palette.muted, fontSize = d.sp(14f))
    }
}

// ---------------------------------------------------------------- how it works

/** What each app does, where it listens, and a tip. Shown in Settings › How it works, and searched. */
private val HOW: Map<MayhemApp, List<String>> = mapOf(
    MayhemApp.AUDIO to listOf("A general receiver: broadcast FM with RDS station names, airband AM, narrow FM, and SSB or CW.", "88–108 FM · 118–137 air · anywhere the radio reaches", "Tap the waterfall or a band chip to tune; ☆ saves a station to FAVES. RDS and HD Radio switch on here."),
    MayhemApp.HD to listOf("The digital side of hybrid FM stations, receive only: the station's name, ID, location, slogan and message (SIS, majority-voted: its checksum does not verify yet), each program's title, artist and album, album art, station logos, traffic map tiles and weather radar placed on the map, and every file in DATA. The digital audio of every program is decoded: HD1 plays the station's analog FM until its digital audio is ready, or when it drops out; the other programs are silent until then.", "88–108 MHz FM", "AUTO first finds the stations across the band, then visits the strong ones from the bottom up and stays on each until it fills in. At the top it looks again. The large-object and service-directory formats are derived from our recordings."),
    MayhemApp.HAM to listOf("Amateur radio: FM simplex and repeaters on 2 m and 70 cm, SSB and CW on HF, digital modes and a logbook.", "144–148 · 420–450 · HF below 30 MHz", "HF needs a HackRF, or an RTL-SDR Blog V3 or V4L."),
    MayhemApp.JS8 to listOf("JS8 keyboard-to-keyboard messaging on HF, receive and send. Every JS8 signal in the USB passband is decoded at all four speeds at once, Slow (3.125 baud, 30 s slots), Normal (6.25 baud, 15 s), Fast (10 baud, 10 s) and Turbo (20 baud, 6 s), each 79 tones of 8-FSK with three Costas sync blocks, the (174,87) LDPC code and the 12-bit CRC. Slots follow the device clock, and each station shows its time offset (DT), its drift across the frame and its offset in the passband. Frames join into messages by their first and last flags, directed messages with their command, heartbeat acknowledgments with the signal report, groups such as @TPP as compound frames, and text in JS8's character code or its dictionary. CHAT keeps a conversation per station and per group, GROUPS lists @ALLCALL, @HB, @TPP and any group you add, HEARD lists the stations with SNR, time, offset, grid, distance and bearing, the map places them by grid, the waterfall shows the passband with each decode marked, and INBOX keeps what was sent to you. Stations, messages, groups and follows are kept on the phone. Sending uses your callsign from Settings and the transmit gate. Directed messages, acknowledgments and text go out on the next slot boundary of the chosen speed at the chosen offset, one frame per slot, and HEARTBEAT and CQ go out in the heartbeat part of the passband, 500 to 1000 Hz.", "7.078 · 14.078 · 3.578 · 10.130 · 18.104 · 21.078 MHz USB · 160 m to 2 m", "Tap the waterfall to set the transmit offset. Sending needs a HackRF and your callsign in Settings, STATION."),
    MayhemApp.DEVICES to listOf("Finds every burst in the span and tunes to each one, wherever it lands, then decodes it: car keys, gate and garage remotes, tire sensors, weather stations, alarms and meters. A key that hops between two frequencies is followed on both.", "433.92 · 315 · 868 · 915 MHz", "Press a key fob near the antenna, or leave it listening: sensors report every minute or so."),
    MayhemApp.PROTOPIRATE to listOf("Car key fobs, one key tag per fob: the make and protocol, its serial, the button (lock, unlock, trunk, panic), the rolling counter and whether the check in the frame passed. Each fob opens to its bits, every press with its counter step and a timeline of its rolling code; a counter heard twice is flagged. Receive only.", "315 · 433.92 · 434.25 Ford · 434.42 VAG", "Press a key fob near the antenna: the button you pressed lights up on the fob."),
    MayhemApp.SAT to listOf("Tracks what is overhead, follows each pass's Doppler shift, and decodes what the satellite sends.", "145.800 ISS · 137 MHz · 437 MHz cubesats", "Passes last 5–15 minutes; an outdoor antenna helps."),
    MayhemApp.MILITARY to listOf("Military follows the bands picked together. HFGCS VOICE hears the US Air Force High Frequency Global Communications System on upper sideband, every picked frequency in the span at once, and keeps each transmission to play back. ALE reads MIL-STD-188-141 2G calls anywhere in the HF span and lists who called whom, where and when, with protected or unreadable words labeled. MIL AIR UHF is the military aviation band, 225 to 400 MHz AM, with 243.000 as GUARD.", "HFGCS 4724 · 6712 · 6739 · 8992 · 11175 · 13200 · 15016 kHz USB · ALE on any HF channel · UHF 225–400 MHz AM", "Tap the band chips to follow several at once, with HF and UHF both picked the radio takes turns and stays while anything is on the air. HF needs a HackRF, or an RTL-SDR with direct sampling or an HF upconverter, and an antenna outside."),
    MayhemApp.AIRBAND to listOf("Airband hears every aviation voice channel inside the span at once, each demodulated as AM with its own squelch on its noise floor. On open it picks the nearest airport with frequencies and centers the span on as many of its tower, ground, approach, departure, ATIS, clearance, CTAF and UNICOM channels as fit; the AIRPORT chip picks another within 150 km, or SCAN BAND for the whole band, where every channel that shows activity gets a row. MILITARY UHF switches to military aviation, 225 to 400 MHz AM, stepping through the band a window at a time and naming 243.000 as GUARD. MIX hears every open channel with the newest talker slightly louder, SOLO hears one.", "118.000–136.975 MHz · 25 kHz channels, 8.33 kHz in Europe · AM · military UHF 225.000–399.975 MHz", "A HackRF at up to 20 MS/s or an RTL-SDR at 2.4 MS/s. Long press a channel for SOLO, tap MUTE to mute it."),
    MayhemApp.ADSB to listOf("Aircraft broadcast their position, altitude and speed every second; Mayhem lists them and puts them on the map.", "1090 MHz", "Range is line of sight: a window or the roof makes the difference."),
    MayhemApp.HAMPLUS to listOf("Every FM conversation on the ham bands at once. Every channel that keys up in the span is demodulated, recorded and fingerprinted, even while you listen to one. Each channel is a tile with its band plan name, its tone, its repeater offset, a live level, the last 30 minutes of activity and its talk time, named by its CW ID when the repeater sends one. Talkers are told apart by their own radio's carrier frequency error and tone, and each conversation reads as a thread with a bubble per talker, in their own color. A repeater's input heard at the band plan offset, keyed with the output again and again, joins its tile, names the talkers on the output and shows they are nearby. Channels carrying the same audio at the same moment are marked linked and heard once, as one conversation, and a station coming back between many check-ins is marked net control. The time machine keeps every transmission's audio (about 50 minutes of air), so any transmission, any conversation, or the whole band from any moment replays, even one you were not listening to. ALL hears every channel, mixed or the newest, a tap on a tile follows only it, and mute and priority are per channel and kept. Digital channels are named by their own checks, DMR, D-STAR, Fusion, P25, NXDN, dPMR and M17, with who is talking, the talkgroup, the color code or NAC and the repeater and network the signal gives, names from radioid.net, Brandmeister and callook.info, and their voice through the app's own vocoders. Analog selcall, MDC-1200, FleetSync, DTMF and courtesy tones are read too. The log exports as CSV.", "10 m FM 29.5–29.7 · 6 m 51–54 · 2 m 144–148 · 1.25 m 222–225 · 70 cm 420–450 · BIZ: low band 30–50 · VHF 150–174 (marine DSC on channel 70) · UHF 450–470 · 900 MHz", "A HackRF at 8 MHz hears all of 2 m at once; at 20 MHz, two thirds of 70 cm. AUTO looks at every band, then stays where the voice is and never leaves a conversation while it goes on. Tap SCAN ON to move on. Tap a station's name in a bubble to name it."),
    MayhemApp.GMRS to listOf("GMRS hears every FRS and GMRS channel at once and only listens. Channels 1 to 22 and the eight repeater inputs (467.550 to 467.725 MHz) are watched together, and every keyup is opened, played, logged with its channel, time and length, and kept in the time machine to replay. Each keyup's CTCSS tone or DCS code is read; a keyup on a repeater input is paired with the repeater's output 5 MHz down, so the log names the repeater and both tones. Morse IDs are read and every callsign heard is listed; MDC-1200 and FleetSync IDs are named, and other data bursts are flagged as data with their first bytes. The MURS tab does the same for the five MURS channels.", "462.550–462.725 · 467.550–467.725 MHz · MURS 151.820–154.600", "A HackRF hears all of GMRS at 8 MS/s; an RTL-SDR hears the 15 channels at 462 MHz, and three of the five MURS ones. Tap a channel for its card."),
    MayhemApp.CB to listOf("CB Radio hears all 40 CB channels at once. Every channel that carries a voice is demodulated in its own mode, AM, FM, USB or LSB, read from the transmission itself (a carrier that moves with the voice is AM, a steady envelope is FM, energy on one side of the channel is single sideband), or set by hand on the channel's card with a clarifier for SSB. A channel opens on its modulation, not its power, so a steady unmodulated carrier from a nearby receiver, charger or computer keeps it shut and shows as a steady carrier, while a voice under one still opens it. Talkers on AM and FM are told apart by their own radio's carrier, and the time machine keeps every transmission to replay. An RTL-SDR tunes 27 MHz directly, a Blog V4 through its HF upconverter.", "26.965–27.405 MHz · channel 9 emergency · 19 highway · 36 to 40 sideband", "A HackRF at 2 MS/s or an RTL-SDR at 2.4 MS/s hears the whole band. Tap a channel for its card, its mode and the clarifier."),
    MayhemApp.AIS to listOf("Ships report their name, position, course and speed.", "161.975 and 162.025 MHz", "Anywhere near a coast, river or lake with traffic."),
    MayhemApp.APRS to listOf("Amateur packet radio: positions, weather stations and short messages.", "144.390 North America · 144.800 Europe", ""),
    MayhemApp.PAGER to listOf("Decodes pager networks: FLEX at 1600, 3200 and 6400 and POCSAG at 512, 1200 and 2400. MULTI decodes up to four channels across the span at once; tap a channel to stay on it.", "929–932 MHz in the US · varies by country", "Tune to your country's pager band; MULTI finds the carriers itself."),
    MayhemApp.ERT to listOf("Every utility meter in range, all at once. Each burst in the span is tuned to on its own and read by every meter decoder: Itron ERT (SCM, SCM+, and IDM with its interval history, tamper counters and outage flags; net-metering IDM too), Neptune R900 water meters (leak, backflow and no-use bands), Badger ORION and ORION endpoints, Master Meter Dialog3G, and European wireless M-Bus meters with their readings decoded (volume, energy, dates; encrypted ones are named, not read). Landis+Gyr Gridstream meters show their utility, uptime and position; the hopping smart-meter mesh networks get a live card per transmitter with its hop clock; IEEE 802.15.4g SUN-FSK nodes show their device and network IDs. Sensus FlexNet base stations (939.5–941.25 MHz, the 940.6 FlexNet preset) get a card each with their frames, headers and messages: each message slot's 21 data bits are read and checked, and its other 32 bits are check bits over the same data (each data word always comes with the same 32), shown as sent. Only Gridstream meters broadcast where they are, so only they go on the map.", "902–928 MHz (868.6 EU for M-Bus)", "A HackRF watches 19.2 MHz at once; an RTL-SDR 2 MHz, and the presets move it across the band."),
    MayhemApp.LORA to listOf("LoRa across the band at once: Meshtastic (decrypted on the default channels: names, positions, telemetry, text), MeshCore (adverts with names and positions, public channel messages) and LoRaWAN (device addresses, frame counters), plus any other LoRa as raw frames.", "433, 470–510, 863–870 and 902–928 MHz, by area", "Starts on the channels where you are (GPS, else the device region): MeshCore's community presets and the Meshtastic region. AREA, the band tiles and your own channel change it. A HackRF watches 20 MHz at once; an RTL-SDR one channel at a time."),
    MayhemApp.BTLE to listOf("Bluetooth Low Energy advertising: the beacons phones, trackers and wearables send.", "2.402 · 2.426 · 2.480 GHz", "Needs a HackRF: 2.4 GHz is above an RTL-SDR's range."),
    MayhemApp.WLAN to listOf("Every Wi-Fi network and client heard at 2.4 and 5 GHz, and every Zigbee, Thread and Matter (802.15.4) network, receive only: names, makers, channels, security, standards, country, WPS model and serial, the networks phones probe for. Encrypted payloads are counted, never read.", "2.412–2.472 GHz · 2.480 GHz · 5.180–5.825 GHz", "Needs a HackRF or Pluto at 20 Msps (5 GHz on a radio that reaches past 5 GHz). Only the frames centered on the tuned channel decode, so SWEEP visits every channel in turn."),
    MayhemApp.VDL2 to listOf("VDL Mode 2, the digital link that carries most airline ACARS now: their messages, plus the link frames between aircraft and ground stations by ICAO address. Every channel from 136.10 to 136.975 at once.", "136.975 common · 136.650–136.950 · 136.10", ""),
    MayhemApp.HFDL to listOf("HFDL, the HF data link aircraft use over oceans and remote land. Ground stations around the world each work several frequencies from 2.9 to 22 MHz, and the frequencies watched are picked for where you are and the hour, then for what the stations say in their squitters is in use. Every HFDL frequency inside the span is decoded at once, at all four rates, each frame checked.", "2.9–22 MHz · 16 ground stations · 300 to 1800 bps", "HF wants an antenna outdoors. A HackRF, or an RTL-SDR with direct sampling or an HF upconverter."),
    MayhemApp.ACARS to listOf("Text messages between aircraft and their airline: position reports, weather, maintenance.", "131.550 US · 131.525 / 131.725 EU · 131.450 JP", ""),
    MayhemApp.SATCOM to listOf("Inmarsat on L-band, receive only. EGC decodes the broadcasts every Inmarsat-C ship terminal hears on its region's NCS carrier: SafetyNET (NAVAREA and coastal warnings, weather, distress relays, search and rescue) and FleetNET, with the priority and the area each is meant for. Encrypted messages are flagged and not decoded. AERO decodes the ACARS that ground stations send to aircraft on a P-channel; each message also shows in Flight Msgs, marked SATCOM.", "1537.700 AMER · 1541.450 AOR-E / POR · 1537.100 IOR · Aero P-channels about 1545 to 1555 MHz", "Needs an L-band patch antenna and an LNA, aimed at the satellite for your ocean region."),
    MayhemApp.TRAINS to listOf("The railroad's radios, receive only. EOT · HOT decodes the end-of-train units (brake pipe pressure, motion, marker light, battery) and spots the head unit's commands to them; PTC 220 watches the train-control network: base stations, wayside units (and when their status changes) and locomotives. BOTH takes turns.", "457.9375 EOT · 452.9375 HOT · 457.925 DPU · 217–222 MHz PTC", "A rear unit reports about once a minute and on every brake change; a locomotive on PTC means a train is close. A HackRF hears both EOT channels or all of PTC at once."),
    MayhemApp.FLEET to listOf("Dispatch is trunked radio systems and their calls, receive only. P25 Phase 1 (C4FM and CQPSK simulcast), P25 Phase 2 TDMA, DMR, NXDN, TETRA, Motorola Type II (SmartNet), MPT 1327, EDACS (ProVoice shown, not decoded) and LTR (Standard and Passport); on DMR, Tier III and Motorola Connect Plus, Capacity Plus, Linked Capacity Plus and Capacity Max, and Hytera XPT. Every carrier in the span is found and the live ones decoded at once, and each system is named by what it sends (WACN, system, RFSS, site and NAC, the DMR color code and network, the NXDN system and site, the TETRA network and cell, the CW ID callsign). Grants resolve to MHz through the channel tables on the air. Each call granted jumps to the top while it is on the air, and its voice channel is followed when it is inside the span. Clear calls play through the app's own vocoders, and the last calls replay from memory. A Phase 2 channel is descrambled with its system's WACN, system and NAC, and each timeslot is its own call. The first call to bring audio is heard until it ends, and a priority talkgroup (then an emergency) takes over, with calls fading in and out. A receiver that cannot cover a call's channel goes to it and comes back. Encrypted means the call itself says so, with the P25 algorithm and key from the encryption sync or the call header, the DMR privacy bit and header, the NXDN cipher type and the TETRA encryption flags. An encrypted call never plays, and a call only marked protected shows PROTECTED? until its encryption sync settles it. ALL hears every system, and LOCK stays on one system or site, from its card or a call, and keeps the band scan from moving on. Mute, hold and priority are per talkgroup. DMR logical channels are placed on their carriers by matching each grant to the voice that follows it. A call shows where its unit, or a unit in its talkgroup, last reported from, with the distance and direction from you, and DMR unit positions are resolved against your own position (within about 300 km). NXDN48 and NXDN96 are read on control, traffic and conventional channels. A Type-C control channel names its system and site, its grants are followed to their traffic channels, and each call's VCALL names the talkgroup or unit and says whether it is ciphered (scramble, DES or AES are encrypted and never play); conventional channels are their own systems by RAN, and Type-D repeaters by their site. NXDN carries no channel plan on the air, so channel numbers become frequencies as they are heard, from the control channel's own number and each grant matched to the voice that follows it. Clear NXDN voice plays through the same AMBE+2 vocoder as DMR, and the 9600 bps full-rate mode through the P25 one. TETRA is read from the cell's synchronization and broadcast bursts on, giving the network (MCC, MNC), the cell (location area, color code, main carrier) and what it offers, call set-up and transmission grants (group, unit, the carrier and timeslot of the call), releases, registrations and SDS text and status messages. TETRA speech is followed onto its timeslot and carrier and played through the app's own TETRA ACELP decoder, written from EN 300 395-2 and checked against the standard's test sequences. A TETRA call set up end-to-end encrypted is marked encrypted and never plays, and a cell that encrypts its air interface (TEA) says so on its card, with its traffic marked encrypted, not decoded. A Motorola Type II (SmartNet) control channel names its system by its ID, and its grants show the unit and talkgroup on each channel number. Systems and unit positions are kept on the phone between sessions.", "VHF 136–144 · 148–174 · 220–222 · 380–420 federal in North America, TETRA 380–430 elsewhere · UHF 450–470 · T-band 470–512 · 700 · 800 · 900 MHz", "ALL BANDS looks at every band once, then stays on the band where clear voice is heard and looks at the others only now and then, when nothing clear is playing; tap bands to scan only those. A HackRF at 8 or 20 MHz hears a whole site at once. Calls with no talkgroup and no audio fold into one line under the stack, like the encrypted ones. Tap anything for all it carried."),
    MayhemApp.CELL to listOf("LTE cells and their emergency alerts, receive only. Cell reads what every LTE cell broadcasts to all phones: the MIB, SIB1 (operator, cell and tracking area IDs, band, SI schedule) and the other SIBs (access, reselection, intra and inter-frequency neighbors, NR neighbors from SIB24, CDMA2000 time from SIB8), and the warning messages: CMAS / Wireless Emergency Alerts in SIB12 and ETWS in SIB10/11, in every language sent. Paging is decoded too: every paging occasion SIB2 sets is read on P-RNTI, and each page is listed with the identity it calls (S-TMSI or IMSI, in full), its domain and how often that identity was paged, with the system information change, ETWS and CMAS flags. Phone traffic is left alone.", "AMERICAS: B71 · B29 · B12/17 · B13 · B14 · B5/26 · B2/25 · B4/66 · B30 · B41 · B48 CBRS downlinks. EUROPE · ASIA · AFRICA: B28 · B20 · B5 · B8 · B32 · B3 · B1 · B40 · B38 · B7", "SIBs and alerts need the whole carrier in the span (15.36 MS/s for a 10 MHz carrier), which only a HackRF samples; an RTL-SDR covers about 2.4 MHz, enough for cell search and the MIB from the center 1.08 MHz. Carriers send SIB12 only while an alert is active. A WEA alert area is drawn on the map with your position and whether you are inside it; the area and geo-fencing trigger formats are derived from our own recordings (their defining document is outside the specs this app is built from). Cell positions are not on the air, so cells are not mapped. AUTO sweeps the bands of the region (it follows your position, or your time zone without one, until you pick one), visits each carrier and stays for its whole SI cycle. Tuning by hand (the dial, the keypad or the waterfall) stays on that frequency; AUTO or a band scans again. MESSAGES lists every MIB and SIB as one plain line, newest first: a repeat only counts up, a changed value gets its own row, and warnings (SIB10/11/12) are red and stay pinned on top with their full text until you clear them. Tap a row or a cell for every decoded field."),
    MayhemApp.UAT to listOf("The FAA's ground towers broadcast weather to cockpits: radar, airport reports and forecasts, notices. Mayhem decodes all of it and draws it on the map, along with the aircraft that send on 978.", "978 MHz", "US only. Towers are heard line of sight, so a window or the roof helps; most traffic here is small planes below 18,000 ft."),
    MayhemApp.ATSC to listOf("Over-the-air digital TV (ATSC 1.0), receive only. Stations are found by their pilot, 309 kHz above the bottom of each 6 MHz channel. With a HackRF the whole channel is sampled at 8 MS/s and decoded in bursts through the 8VSB equalizer and trellis decoder, Reed-Solomon, the transport stream and PSIP (the channel list, the program guide, the station clock), with a picture from each subchannel's MPEG-2 video. The CPU decodes what it can and skips the rest. The tables and pictures repeat, so every view still fills in, and the share decoded is shown.", "VHF 2–13 · UHF 14–36", "AUTO steps through VHF 2–13 and UHF 14–36 and stays on each station until its channels, pictures and guide are in. An RTL-SDR finds stations by their pilot but cannot decode them. Everything heard is kept. Tap a subchannel for its guide, its streams and the raw tables."),
    MayhemApp.SONDES to listOf("Weather balloons: Vaisala RS41 decoded now (more types are on the way), found on its own: no type to pick. A card per sonde with its height, climb, temperature, humidity and pressure; MAP shows its track and where it will land.", "400–406 MHz · 1680 MHz", "Weather services launch around 00:00 and 12:00 UTC. A HackRF watches the whole 400–406 MHz band at once; an RTL-SDR steps across it and stays on a sonde once it decodes."),
    MayhemApp.PROWL to listOf("Hunts across the bands for live voice and stops on it.", "the bands you choose", "Good for finding what is busy near you."),
    MayhemApp.SPECTRUM to listOf("A bench spectrum analyzer: RBW and VBW, four traces (live, max and min hold, average), four markers with delta and peak search, channel power, occupied bandwidth, ACPR, the noise floor and a persistence display. Spans wider than the radio are swept. ZERO SPAN stays on one frequency and shows its amplitude, frequency and phase over time, with a level trigger, cursors and pulse measurements.", "any span the radio reaches", "Set the gain in RADIO: Spectrum holds it, so the levels mean the same from one minute to the next. The dBm scale is approximate."),
    MayhemApp.LIVE_EYE to listOf("A live eye diagram of the tuned signal: the symbols folded onto each other as it plays, older traces fading, with its I×Q beside it. The modulation (OOK, ASK, FSK) and the symbol rate are read the way the Analyzer reads a burst, then a clock follows the edges and shows LOCKED, HOLDING between bursts, or SEARCHING with the reason. Either can be set by hand.", "any frequency the radio reaches", "Tap the signal on the waterfall: the eye opens wide when the clock is locked, and closes as noise or a wrong rate smears it."),
    MayhemApp.DUPLEX to listOf("A scalar network analyzer on a radio that sends and receives at once, one tone stepped across the band and measured at every step. SWR (S11) reads an antenna through a return-loss bridge, for its resonance, SWR and 2:1 bandwidth. THRU (S21) measures a filter, cable or amplifier, for its insertion loss and -3 dB passband. SELF-TEST checks the analyzer with nothing on the air.", "70 MHz to 6 GHz, ham band presets from 2 m to 5 cm, needs a PlutoSDR", "Calibrate first, CAL OPEN with nothing on the bridge for SWR, CAL THRU with a plain cable for THRU, then connect the antenna or the device."),
    MayhemApp.DOPPLER to listOf("A Doppler radar on a radio that sends and receives at once: the transmitter holds one tone and the receiver hears its echoes. Anything moving turns its echo's phase, the orb traces it and the waterfall shows its speed toward or away.", "915, 2450 or 5800 MHz, needs a PlutoSDR", "An antenna on each port. Keep clear for two seconds after START while it learns what is still, then wave a hand."),
    MayhemApp.LOOKING_GLASS to listOf("Sweeps a range far wider than one view to show what is active across it.", "any range the radio reaches", "A HackRF sweeps hundreds of MHz at a time."),
    MayhemApp.SEARCH to listOf("Steps through a range and lists the frequencies that come alive; tap one to listen.", "any range", ""),
    MayhemApp.CAPTURE to listOf("Records raw IQ to a file, with a .txt sidecar, to replay or study later in SDR#, GNU Radio or similar.", "any frequency · up to the radio's sample rate", "2 Msps of 8-bit IQ is about 4 MB a second."),
    MayhemApp.TRANSMIT to listOf("Signal generator, Morse, OOK and replay. Transmitting is your responsibility: use a band you are licensed for, or a dummy load.", "a HackRF's range, 1 MHz–6 GHz", "Needs a HackRF. Leaving the app stops the transmission."),
    MayhemApp.SIGGEN to listOf("A signal generator on one radio: seventeen waveforms from a plain carrier to FSK, MSK, GFSK, chirps and noise, keyed until STOP. The spectrum, waterfall, trace and I×Q are drawn from the same generator the radio plays, and the settings move while it transmits.", "a HackRF or a Pluto, its whole range", "Use a dummy load or a cable and attenuator into the device under test. Leaving the app stops the transmission."),
    MayhemApp.TROLL to listOf("Novelty transmitters, jingles and cart sounds.", "a HackRF's range", "Needs a HackRF. Sideload build only."),
)

/** The field notes: the things people ask about. */
private val TIPS = listOf(
    "Plugging in" to "The app opens by itself when a HackRF, an RTL-SDR or a PlutoSDR is plugged in; allow the USB prompt once and tick 'always'.",
    "Nothing happens" to "Check the phone's OTG switch — OnePlus, OPPO and realme turn it off after ten idle minutes — and that the cable carries data.",
    "RTL-SDR" to "Receive only, up to 1.766 GHz and 2.4 Msps. Below 24 MHz only on an RTL-SDR Blog V3 or V4L; transmit and Bluetooth need a HackRF.",
    "Power" to "A HackRF Pro can draw more than a phone's OTG port supplies — use a powered OTG hub if the log shows all-zero IQ.",
    "Faves" to "Tap ☆ beside the digits to keep a frequency; FAVES in the top bar brings it back in its own app, as it was heard.",
    "Tuning" to "Drag the digits up or down, tap ⌨ to type a frequency, or press the waterfall and slide; the radio retunes when you lift.",
    "Mute" to "MUTE in the top bar silences Mayhem from any screen; the phone's volume buttons set how loud.",
    "Gain" to "AGC sets the gain for you. To set it by hand, tap the gain pill on any app's card, or RADIO in Settings, for gain, bias tee and everything else the radio can do.",
    "Floating window" to "Press home while an app is open and it keeps going in a small window with the waterfall and what it is hearing.",
    "Maps" to "ADS-B, AIS and APRS plot on OpenStreetMap; each map follows the traffic until you drag, and ⌖ re-arms it.",
    "Squelch and scan" to "Squelch gates audio against a tracked noise floor; SCAN in Audio hops your FAVES and holds where the squelch opens.",
    "Captures" to "Capture records signed 8-bit IQ with a .txt sidecar; share both to SDR#, GNU Radio or a drive.",
)

@Composable
private fun HowRow(app: MayhemApp, open: Boolean, accent: Color, onToggle: () -> Unit) {
    val d = rememberDims()
    val tint = tintFor(app)
    val (what, where, tip) = HOW[app] ?: listOf("", "", "")
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable { onToggle() }.heightIn(min = d.dp(48f)).padding(horizontal = d.dp(14f)), verticalAlignment = Alignment.CenterVertically) {
            Text(app.title.uppercase(), color = tint, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(12f), modifier = Modifier.width(d.dp(110f)))
            Text(app.blurb, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), modifier = Modifier.weight(1f))
            Text(if (open) "▴" else "▾", color = Palette.muted, fontSize = d.sp(12f), modifier = Modifier.padding(start = d.dp(6f)))
        }
        if (open) Column(Modifier.fillMaxWidth().padding(start = d.dp(14f), end = d.dp(14f), bottom = d.dp(12f)), verticalArrangement = Arrangement.spacedBy(d.dp(6f))) {
            Text(what, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(11f), lineHeight = d.sp(16f))
            Row(horizontalArrangement = Arrangement.spacedBy(d.dp(6f))) {
                if (where.isNotEmpty()) Badge(where)
                val needs = app == MayhemApp.BTLE || app == MayhemApp.WLAN || app == MayhemApp.TRANSMIT || app == MayhemApp.SIGGEN || app == MayhemApp.TROLL
                Badge(if (needs) "NEEDS A HACKRF" else "RTL-SDR OR HACKRF", hot = needs)
            }
            if (tip.isNotEmpty()) Text(tip, color = Palette.muted, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(15f))
            SmallButton("OPEN ${app.title.uppercase()}", accent) {
                if (Radio.blockedBecause(app).isEmpty()) Apps.open(app)
                else Notice.msg.value = "${app.title}: ${Radio.blockedBecause(app)}"
            }
        }
    }
}

// ---------------------------------------------------------------- kept from the old Settings

@Composable
private fun SkinCard(skin: Skin, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val d = rememberDims()
    val glass = Palette.glass
    val shape = RoundedCornerShape(if (glass) 14.dp else 8.dp)
    Column(
        modifier.pressable(look = Modifier.then(if (glass) Modifier.shadow(6.dp, shape, ambientColor = Color.Black, spotColor = Color.Black) else Modifier)
            .clip(shape).background(skin.paper)
            // the Layered Glass card previews its ground: the two color fields over navy
            .then(if (skin.glass) Modifier.background(Glass.ground).background(Brush.radialGradient(listOf(Color(70, 110, 255).copy(alpha = 0.3f), Color.Transparent), center = androidx.compose.ui.geometry.Offset.Zero, radius = 420f))
                .background(Brush.radialGradient(listOf(Color(150, 80, 255).copy(alpha = 0.24f), Color.Transparent), center = androidx.compose.ui.geometry.Offset(600f, 400f), radius = 420f)) else Modifier)
            .border(if (selected) 2.dp else 1.dp, if (selected) skin.accent else skin.line, shape)) { onClick() }.padding(d.dp(10f))
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            // the name wraps on a narrow phone rather than being cut off
            Text(skin.title, color = skin.ink, fontFamily = if (glass) Human else Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(if (glass) 13f else 11f), modifier = Modifier.weight(1f, fill = false))
            if (selected) Text("●", color = skin.accent, fontFamily = Mono, fontSize = d.sp(11f))
        }
        Row(Modifier.fillMaxWidth().padding(top = d.dp(8f)), horizontalArrangement = Arrangement.spacedBy(d.dp(4f))) {
            for (c in listOf(skin.surface, skin.panel, skin.line, skin.muted, skin.accent, skin.accent2))
                Box(Modifier.weight(1f).height(d.dp(14f)).clip(RoundedCornerShape(3.dp)).background(c))
        }
        Box(Modifier.fillMaxWidth().padding(top = d.dp(8f)).clip(RoundedCornerShape(4.dp)).background(skin.surface)
            .border(1.dp, skin.accent.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(vertical = d.dp(5f)), contentAlignment = Alignment.Center) {
            Text("92.3000 MHz", color = skin.accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(10f))
        }
    }
}

/** Rolling credits, PortaPack style: Mayhem's contributor lists plus the authors of every file we ported.
 *  The list is rendered twice back-to-back and the auto-scroll snaps back to 0 when it crosses the first copy's
 *  height — an endless loop with no pause. Drag or fling to steer; the loop resumes as soon as you let go. */
@Composable
private fun CreditsRoll(accent: Color) {
    val d = rememberDims()
    val scroll = rememberScrollState()
    var listHeightPx by remember { mutableStateOf(0) }
    LaunchedEffect(scroll, listHeightPx) {
        while (true) {
            if (!scroll.isScrollInProgress) {
                val max = scroll.maxValue
                if (listHeightPx > 0 && scroll.value >= listHeightPx) {
                    scroll.scrollTo(scroll.value - listHeightPx)
                } else if (max > 0 && scroll.value < max) {
                    scroll.scrollBy(1f)
                }
            }
            delay(28)
        }
    }
    Column(Modifier.fillMaxWidth().height(d.dp(240f)).panel().padding(horizontal = d.dp(12f)).verticalScroll(scroll)) {
        for (copy in 0 until 2) {
            Column(Modifier.fillMaxWidth().onGloballyPositioned { if (copy == 0) listHeightPx = it.size.height }) {
                for ((head, text) in Credits.lines) {
                    if (head) Text(text, color = accent, fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = d.sp(11f), letterSpacing = 2.sp,
                        modifier = Modifier.fillMaxWidth().padding(top = d.dp(14f), bottom = d.dp(4f)), textAlign = TextAlign.Center)
                    else Text(text, color = Palette.ink, fontFamily = Mono, fontSize = d.sp(10f), lineHeight = d.sp(14f),
                        modifier = Modifier.fillMaxWidth().padding(vertical = d.dp(2f)), textAlign = TextAlign.Center)
                }
                Box(Modifier.height(d.dp(28f)))
            }
        }
    }
}
